package com.prism.music.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * #761 / #658: a player's reported place can be tens of ms off the sound it really plays. Measured on the A16 (1.8.9.5):
 * after a seek inside a playing song, the phone's Opus decoder (c2.android.opus.decoder) hands its sound on with
 * timestamps 68–79 ms behind it, while a freshly made player (Mix's second one) is right to within a few ms. The two
 * players then read as in step while their sound is ~70 ms apart, and the blend's hand-over played that much of the
 * ending song again: "a short rewind" 14 s before the end.
 *
 * So the sound itself is compared: each player's decoded sound is kept, a few seconds of it, against the place the
 * player gives it (a [SoundRing]), and [SoundAlign.lagMs] finds how far apart the two are for the same reported place.
 */
class Sound(
    /** Mono, about [SoundRing.RATE_HZ] samples a second. */
    val samples: FloatArray,
    /** The reported place of [samples]' first one (µs). */
    val firstUs: Double,
    /** The time between two samples (µs). */
    val stepUs: Double,
) {
    val endUs: Double get() = firstUs + samples.size * stepUs
}

/**
 * The last [SECONDS] of a player's decoded sound, mono and thinned to about [RATE_HZ], each sample at the place the
 * player gives it: where its sound was last flushed to ([reset], a seek or a new song) plus the frames since. Only kept
 * while [armed] (the frames are counted either way, so the places stay right); written on the playback thread, read
 * ([snapshot]) on any.
 */
class SoundRing {
    @Volatile var armed = false
        set(v) {
            if (v == field) return
            synchronized(this) { validFrom = Long.MAX_VALUE } // armed: kept from the next whole sample on ([add])
            field = v
        }

    private var rate = 48_000
    private var every = 6
    private var firstUs = 0L
    /** Thinned samples since [reset] (stored or not), and the first of them still stored. */
    private var count = 0L
    private var validFrom = 0L
    private var acc = 0f
    private var accN = 0
    /** How many thinned samples are kept (0 until the first [reset]); the room itself is only made once armed. */
    private var capacity = 0
    private var data = FloatArray(0)

    /** A flush: from here the sound starts at [positionOffsetUs], at [sampleRate]. */
    @Synchronized
    fun reset(positionOffsetUs: Long, sampleRate: Int) {
        rate = sampleRate.coerceAtLeast(1)
        every = (rate / RATE_HZ.toDouble()).roundToInt().coerceAtLeast(1)
        capacity = (SECONDS * rate / every).toInt()
        if (data.isNotEmpty() && data.size != capacity) data = FloatArray(capacity)
        firstUs = if (positionOffsetUs == C.TIME_UNSET) 0 else positionOffsetUs
        count = 0; validFrom = if (armed) 0 else Long.MAX_VALUE; acc = 0f; accN = 0
        resets++
    }

    /** How many times the sound has been flushed: a measurement from before the last one no longer holds. */
    @Volatile var resets = 0L
        private set

    /** Reads [buffer]'s frames (not moving its position): 16-bit or float PCM, [channels] of them. */
    fun add(buffer: ByteBuffer, float: Boolean, channels: Int) {
        if (channels <= 0) return
        val b = buffer.duplicate().order(ByteOrder.nativeOrder())
        val sampleBytes = if (float) 4 else 2
        val frames = b.remaining() / (sampleBytes * channels)
        val keep = armed
        synchronized(this) {
            if (capacity == 0) return
            if (!keep) {
                // Only counted (the places stay right), nothing read: the main player's ring is idle most of the time.
                val all = accN + frames
                count += all / every
                accN = all % every
                acc = 0f
                return
            }
            var i = b.position()
            if (data.size != capacity) { data = FloatArray(capacity); validFrom = Long.MAX_VALUE }
            if (validFrom == Long.MAX_VALUE) validFrom = count + if (accN == 0) 0 else 1
            for (f in 0 until frames) {
                var s = 0f
                for (c in 0 until channels) {
                    s += if (float) b.getFloat(i) else b.getShort(i) / 32768f
                    i += sampleBytes
                }
                acc += s / channels
                if (++accN == every) {
                    data[(count % data.size).toInt()] = acc / every
                    count++; acc = 0f; accN = 0
                }
            }
        }
    }

    /** What's kept now, oldest first; null when there's too little to compare (under a second). */
    @Synchronized
    fun snapshot(): Sound? {
        if (data.size != capacity || validFrom == Long.MAX_VALUE) return null
        val from = maxOf(validFrom, count - data.size)
        val n = (count - from).toInt()
        if (n < RATE_HZ) return null
        val out = FloatArray(n) { data[((from + it) % data.size).toInt()] }
        val step = every * 1_000_000.0 / rate
        return Sound(out, firstUs + from * step, step)
    }

    companion object {
        const val RATE_HZ = 8_000
        const val SECONDS = 6.0
    }
}

/** The main player's [SoundRing], first in its chain (it passes the sound on untouched). */
@UnstableApi
class SoundProbe : BaseAudioProcessor() {
    val ring = SoundRing()
    private var float = false
    private var channels = 2

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) return AudioProcessor.AudioFormat.NOT_SET
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        float = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        channels = inputAudioFormat.channelCount
        ring.reset(streamMetadata.positionOffsetUs, inputAudioFormat.sampleRate)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val n = inputBuffer.remaining()
        if (n == 0) return
        ring.add(inputBuffer, float, channels)
        replaceOutputBuffer(n).put(inputBuffer).flip()
    }
}

object SoundAlign {
    /** How far either way the two sounds are looked for, the stretch compared, and the least of it that will do (µs). */
    const val SEARCH_US = 250_000.0
    const val WINDOW_US = 1_000_000.0
    const val MIN_WINDOW_US = 600_000.0
    /**
     * A match this good or better (1 is the same sound), and better by this much than any other place more than 10 ms
     * away. Measured on Gata Only (a looped beat, 1.8.9.5): the true place 0.97–0.998, the best other one 0.68 at most.
     */
    const val MIN_MATCH = 0.85
    const val MIN_MARGIN = 0.15

    /**
     * How far [tail]'s sound is from [main]'s for the same reported place (ms): positive when the tail's sound at a place is
     * the main player's from that much later (the tail is really that much ahead of what it reports, against the main
     * player). Null when they can't be told apart for sure: too little in common, near silence, or no clear match.
     */
    fun lagMs(main: Sound, tail: Sound): Double? {
        if (abs(main.stepUs - tail.stepUs) > 1e-6) return null
        val step = tail.stepUs
        val end = minOf(tail.endUs, main.endUs - SEARCH_US)
        val start = maxOf(tail.firstUs, main.firstUs + SEARCH_US, end - WINDOW_US)
        if (end - start < MIN_WINDOW_US) return null
        val t0 = ((start - tail.firstUs) / step).toInt()
        val n = ((end - start) / step).toInt() / COARSE * COARSE
        val t = FloatArray(n) { tail.samples[t0 + it] }
        if (energy(t) < n * QUIET * QUIET) return null
        // The main player's sound from SEARCH_US before the tail's stretch to SEARCH_US after it.
        val searchSteps = (SEARCH_US / step).toInt() / COARSE * COARSE
        val m0 = ((tail.firstUs + t0 * step - SEARCH_US - main.firstUs) / step).roundToInt()
        if (m0 < 0 || m0 + 2 * searchSteps + n > main.samples.size) return null
        val m = FloatArray(2 * searchSteps + n) { main.samples[m0 + it] }
        // Coarse first, both thinned by COARSE (averaged, so nothing between the steps is missed), then the samples
        // themselves around the best coarse place.
        val tc = thin(t)
        val mc = thin(m)
        val coarse = DoubleArray(2 * searchSteps / COARSE + 1) { k -> match(tc, mc, k) }
        val best = coarse.indices.maxByOrNull { coarse[it] } ?: return null
        val apart = (10_000 / step / COARSE).toInt()
        val other = coarse.indices.filter { abs(it - best) > apart }.maxOfOrNull { coarse[it] } ?: -1.0
        if (coarse[best] - other < MIN_MARGIN) return null
        var bestAt = best * COARSE
        var bestMatch = -1.0
        for (k in maxOf(0, best * COARSE - COARSE)..minOf(2 * searchSteps, best * COARSE + COARSE)) {
            val c = match(t, m, k)
            if (c > bestMatch) { bestMatch = c; bestAt = k }
        }
        if (bestMatch < MIN_MATCH) return null
        // Between samples: a parabola through the best and its two neighbours.
        var frac = 0.0
        if (bestAt in 1 until 2 * searchSteps) {
            val a = match(t, m, bestAt - 1)
            val c = match(t, m, bestAt + 1)
            val d = a - 2 * bestMatch + c
            if (d < 0) frac = (0.5 * (a - c) / d).coerceIn(-0.5, 0.5)
        }
        val mainUs = main.firstUs + (m0 + bestAt + frac) * step
        return (mainUs - (tail.firstUs + t0 * step)) / 1000.0
    }

    /** How alike [t] is to [m] from [at] on (1: the same sound). */
    private fun match(t: FloatArray, m: FloatArray, at: Int): Double {
        var dot = 0.0
        var e = 0.0
        var te = 0.0
        for (i in t.indices) {
            val x = t[i]
            val y = m[at + i]
            dot += x * y
            e += y * y
            te += x * x
        }
        return if (e <= 0 || te <= 0) 0.0 else dot / sqrt(e * te)
    }

    private fun thin(x: FloatArray) = FloatArray(x.size / COARSE) { i ->
        var s = 0f
        for (j in 0 until COARSE) s += x[i * COARSE + j]
        s / COARSE
    }

    private fun energy(x: FloatArray): Double = x.fold(0.0) { e, v -> e + v * v }

    private const val COARSE = 4
    /** About -50 dBFS: near silence, nothing to line up by. */
    private const val QUIET = 0.003
}

/**
 * [MixEngine]'s soundApart: compares the main player's sound ([main], a [SoundProbe]'s) with a tail's ([ShiftProcessor.heard])
 * on [work], every [EVERY_MS] at most, and answers at once with what was last found. A lag is only given once two
 * comparisons in a row agree to within [AGREE_MS], and only while neither player's sound has been flushed since.
 * Called on the main thread.
 */
class SoundAligner(
    private val main: SoundRing,
    private val scope: CoroutineScope,
    private val work: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private class Found(val tail: SoundRing, val mainResets: Long, val tailResets: Long, val lagMs: Double?, val before: Double?)

    @Volatile private var last: Found? = null
    private var job: Job? = null
    private var startedAt = Long.MIN_VALUE

    fun apart(tail: SoundRing): Long? {
        val now = clock()
        if (job?.isActive != true && (startedAt == Long.MIN_VALUE || now - startedAt >= EVERY_MS)) {
            startedAt = now
            // Read before the sound is: a flush in between leaves this comparison stale, never wrongly current.
            val mainResets = main.resets
            val tailResets = tail.resets
            job = scope.launch(work) {
                val m = main.snapshot()
                val t = tail.snapshot()
                val lag = if (m != null && t != null) SoundAlign.lagMs(m, t) else null
                val prev = last?.takeIf { it.tail === tail && it.mainResets == mainResets && it.tailResets == tailResets }
                last = Found(tail, mainResets, tailResets, lag, prev?.lagMs)
            }
        }
        val f = last ?: return null
        if (f.tail !== tail || f.mainResets != main.resets || f.tailResets != tail.resets) return null
        val a = f.lagMs ?: return null
        val b = f.before ?: return null
        return if (abs(a - b) <= AGREE_MS) a.roundToLong() else null
    }

    companion object {
        const val EVERY_MS = 250L
        const val AGREE_MS = 4.0
    }
}
