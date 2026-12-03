package com.prism.music.debug

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Debug builds only (1.8.8.1, #610): one player's sound as a 32-bit float WAV, each piece placed where it reaches the
 * speaker on the recording's clock ([place]), so two players' files line up and can be added together on the PC.
 * Pieces that follow on within [TOLERANCE_MS] are written straight after each other (the clock estimate wobbles by a few
 * ms); while the song goes on, swings up to [SETTLE_MS] are too unless they hold ([SETTLE_PIECES], 1.8.8.5: the A16
 * swings ±40 ms piece to piece). A bigger jump is kept as an event: "back" (the same song time heard again: a repeat) or "gap" (silence mid-song).
 * The file starts at its first piece ([startUs], on the recording's clock).
 */
class OutputTrack(val file: File, val rate: Int, val channels: Int) {
    private val raf = RandomAccessFile(file, "rw").apply { setLength(0); write(header(0)) }

    /** Where the file's first frame is, on the recording's clock (µs); null until the first piece. */
    var startUs: Long? = null
        private set
    /** Frames written in all (the file's length). */
    var frames = 0L
        private set
    private var lastEnd: Long? = null
    private var lastMediaEndUs: Long? = null
    /** The clock estimate's lead over the written end (frames), for the last few pieces of a song going on. */
    private val drifts = ArrayDeque<Long>()
    val events = ArrayList<String>()

    /**
     * [samples] (interleaved, full scale ±1) reach the speaker at [atUs] on the recording's clock; they are the song from
     * [mediaUs] to [mediaEndUs] (as long as they are, at 1×).
     */
    @Synchronized
    fun place(atUs: Long, samples: FloatArray, mediaUs: Long, mediaEndUs: Long = mediaUs + samples.size / channels * 1_000_000L / rate) {
        val start = startUs ?: atUs.also { startUs = it }
        val count = samples.size / channels
        if (count == 0) return
        var at = ((atUs - start) * rate / 1_000_000.0).roundToLong()
        val end = lastEnd
        val songOn = lastMediaEndUs?.let { abs(mediaUs - it) / 1000 <= TOLERANCE_MS } == true
        if (end != null && songOn && abs(at - end) * 1000 / rate <= SETTLE_MS) {
            // The song goes on: write straight after the last piece, whatever the clock estimate's swing (±40 ms on the
            // A16). Only a drift that holds for SETTLE_PIECES pieces running is real: a stall (gap) or the clock moved back.
            drifts.addLast(at - end)
            if (drifts.size > SETTLE_PIECES) drifts.removeFirst()
            val tol = TOLERANCE_MS * rate / 1000
            val whenS = (start + end * 1_000_000.0 / rate) / 1e6
            at = end
            if (drifts.size == SETTLE_PIECES) {
                val low = drifts.min(); val high = drifts.max()
                if (low > tol) {
                    events += "%.3f s: gap %d ms (nothing from this player, held %d pieces)".format(whenS, low * 1000 / rate, SETTLE_PIECES)
                    at = end + low; drifts.clear()
                } else if (high < -tol) {
                    events += "%.3f s: clock back %d ms (estimate moved, held %d pieces; written over)".format(whenS, -high * 1000 / rate, SETTLE_PIECES)
                    at = (end + high).coerceAtLeast(0); drifts.clear()
                }
            }
        } else if (end != null) {
            drifts.clear()
            val jumpMs = (at - end) * 1000 / rate
            val whenS = (start + end * 1_000_000.0 / rate) / 1e6
            when {
                abs(jumpMs) <= TOLERANCE_MS -> at = end
                jumpMs > 0 -> events += "%.3f s: gap %d ms (nothing from this player)".format(whenS, jumpMs)
                else -> { events += "%.3f s: clock back %d ms (estimate moved; written over)".format(whenS, -jumpMs) }
            }
            // Heard on without a break, the song should go on where it was: back is a stretch heard again.
            val mediaEnd = lastMediaEndUs
            if (abs(jumpMs) <= TOLERANCE_MS && mediaEnd != null) {
                val songMs = (mediaUs - mediaEnd) / 1000
                if (abs(songMs) > TOLERANCE_MS) events += "%.3f s: song %s %d ms (from %.3f s to %.3f s)".format(
                    whenS, if (songMs < 0) "went back" else "skipped ahead", abs(songMs), mediaEnd / 1e6, mediaUs / 1e6,
                )
            }
        }
        if (at < 0) return
        val bytes = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) bytes.putFloat(s)
        raf.seek(HEADER + at * channels * 4)
        raf.write(bytes.array())
        lastEnd = at + count
        lastMediaEndUs = mediaEndUs
        frames = maxOf(frames, at + count)
    }

    /** Seconds into this file at [atUs] on the recording's clock (0 before its first piece). */
    @Synchronized
    fun fileSeconds(atUs: Long): Double = startUs?.let { ((atUs - it) / 1e6).coerceAtLeast(0.0) } ?: 0.0

    @Synchronized
    fun close() {
        raf.seek(0)
        raf.write(header(frames))
        raf.setLength(HEADER + frames * channels * 4)
        raf.close()
    }

    /** A canonical WAV header for [frameCount] frames of 32-bit float. */
    private fun header(frameCount: Long): ByteArray {
        val data = frameCount * channels * 4
        return ByteBuffer.allocate(HEADER.toInt()).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt((36 + data).toInt()); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(3); putShort(channels.toShort()); putInt(rate)
            putInt(rate * channels * 4); putShort((channels * 4).toShort()); putShort(32)
            put("data".toByteArray()); putInt(data.toInt())
        }.array()
    }

    companion object {
        /**
         * [samples] (interleaved, [channels]) as heard at [speed]: as many frames as they last then, by straight lines
         * between frames (the key moves with it; the recording is for levels and timing, not for listening at other speeds).
         */
        fun stretch(samples: FloatArray, channels: Int, speed: Float): FloatArray {
            if (kotlin.math.abs(speed - 1f) < 1e-4f || samples.isEmpty()) return samples
            val n = samples.size / channels
            val m = (n / speed).roundToLong().toInt().coerceAtLeast(1)
            return FloatArray(m * channels) { i ->
                val f = i / channels; val ch = i % channels
                val x = (f * speed.toDouble()).coerceAtMost(n - 1.0)
                val a = x.toInt(); val b = minOf(a + 1, n - 1); val w = (x - a).toFloat()
                samples[a * channels + ch] * (1 - w) + samples[b * channels + ch] * w
            }
        }

        const val HEADER = 44L
        /** Pieces this close to following on are written as following on. */
        const val TOLERANCE_MS = 25L
        /** While the song goes on, clock swings up to this are written as following on, unless they hold. */
        const val SETTLE_MS = 250L
        /** How many pieces running a drift must hold to count as a gap or the clock moving back. */
        const val SETTLE_PIECES = 3
    }
}
