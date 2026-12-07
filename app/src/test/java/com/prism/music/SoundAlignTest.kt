package com.prism.music

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import com.prism.music.playback.ShiftProcessor
import com.prism.music.playback.SoundAlign
import com.prism.music.playback.SoundAligner
import com.prism.music.playback.SoundProbe
import com.prism.music.playback.SoundRing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * #761 / #658 (1.8.9.5): "a short rewind ~14 s before the end of a fast song", with every crossfade type. Measured on the
 * A16: after a seek inside a playing song, the phone's Opus decoder plays 68–79 ms ahead of the place the player reports,
 * while the blend's second player (freshly started) is right. Their positions agreed, so the hand-over replayed ~70 ms.
 * The sound itself is compared now: these check that comparison finds the real gap, and says nothing when it can't tell.
 */
class SoundAlignTest {
    private val rate = 48_000

    /** Music-like sound at frame [g] of the song: a tone over noise that never repeats, coming and going in level. */
    private fun content(g: Long): Float {
        var h = g * -7046029254386353131L
        h = h xor (h ushr 29); h *= -4658895280553007687L; h = h xor (h ushr 32)
        val noise = ((h and 0xFFFF).toFloat() / 0xFFFF - 0.5f)
        val level = 0.5f + 0.4f * sin(2 * PI * g / rate * 1.7).toFloat()
        return (0.8f * noise * level + 0.02f * sin(2 * PI * 220.0 * g / rate).toFloat())
    }

    /** [seconds] of stereo 16-bit sound, frame k being [at] (k). */
    private fun pcm(seconds: Double, at: (Long) -> Float): ByteBuffer {
        val frames = (seconds * rate).toInt()
        val b = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        for (k in 0 until frames) {
            val s = (at(k.toLong()).coerceIn(-1f, 1f) * 32767).toInt().toShort()
            b.putShort(s); b.putShort(s)
        }
        b.flip()
        return b
    }

    /** A ring armed from a flush at [fromMs], fed [seconds] of sound whose frame k is the song's frame [first] + k. */
    private fun ring(fromMs: Long, seconds: Double, first: Long, armed: Boolean = true) = SoundRing().apply {
        this.armed = armed
        reset(fromMs * 1000, rate)
        add(pcm(seconds) { content(first + it) }, false, 2)
    }

    private fun frames(ms: Long) = ms * rate / 1000

    /**
     * The main player seeked to 183 s plays the song from 70 ms further on than it says (the A16's decoder); the second
     * player, made at 189 s, is right. The sound shows the main one 70 ms ahead: the tail is that much further behind.
     */
    @Test
    fun aMainPlayer70MsAheadOfItsPlaceIsFound() {
        val main = ring(183_000, 12.0, frames(183_070))
        val tail = ring(189_000, 5.0, frames(189_000))
        val lag = SoundAlign.lagMs(main.snapshot()!!, tail.snapshot()!!)
        assertNotNull(lag)
        assertEquals(-70.0, lag!!, 0.5)
    }

    @Test
    fun aTailAheadOfItsPlaceIsFoundTheOtherWay() {
        val main = ring(183_000, 12.0, frames(183_000))
        val tail = ring(189_000, 5.0, frames(189_040))
        assertEquals(40.0, SoundAlign.lagMs(main.snapshot()!!, tail.snapshot()!!)!!, 0.5)
    }

    /** In step: nothing (a blend in step goes on exactly as before, as Mix leaves anything under 8 ms out). */
    @Test
    fun twoInStepAreFoundInStep() {
        val main = ring(183_000, 12.0, frames(183_000))
        val tail = ring(189_000, 5.0, frames(189_000))
        assertEquals(0.0, SoundAlign.lagMs(main.snapshot()!!, tail.snapshot()!!)!!, 0.5)
    }

    @Test
    fun silenceSaysNothing() {
        val main = SoundRing().apply { armed = true; reset(183_000_000, rate); add(pcm(12.0) { 0f }, false, 2) }
        val tail = SoundRing().apply { armed = true; reset(189_000_000, rate); add(pcm(5.0) { 0f }, false, 2) }
        assertNull(SoundAlign.lagMs(main.snapshot()!!, tail.snapshot()!!))
    }

    /** A steady tone matches itself every few ms: no one place stands out, so nothing is said. */
    @Test
    fun aSoundThatRepeatsSaysNothing() {
        val tone = { g: Long -> 0.3f * sin(2 * PI * 50.0 * g / rate).toFloat() }
        val main = SoundRing().apply { armed = true; reset(183_000_000, rate); add(pcm(12.0) { tone(frames(183_070) + it) }, false, 2) }
        val tail = SoundRing().apply { armed = true; reset(189_000_000, rate); add(pcm(5.0) { tone(frames(189_000) + it) }, false, 2) }
        assertNull(SoundAlign.lagMs(main.snapshot()!!, tail.snapshot()!!))
    }

    /** Two different songs: no match. */
    @Test
    fun differentSoundSaysNothing() {
        val main = ring(183_000, 12.0, frames(183_000))
        val tail = SoundRing().apply { armed = true; reset(189_000_000, rate); add(pcm(5.0) { content(frames(20_000) + it * 3) }, false, 2) }
        assertNull(SoundAlign.lagMs(main.snapshot()!!, tail.snapshot()!!))
    }

    /** Not armed, nothing is kept (the main player's probe is idle outside blends), but the places still count on. */
    @Test
    fun aRingKeepsOnlyWhileArmedAndCountsPlacesThroughout() {
        val r = SoundRing()
        r.reset(10_000_000, rate)
        r.add(pcm(2.0) { content(it) }, false, 2)
        assertNull(r.snapshot())
        r.armed = true
        r.add(pcm(2.0) { content(frames(2_000) + it) }, false, 2)
        val s = r.snapshot()!!
        assertEquals(12_000_000.0, s.firstUs, s.stepUs)
        assertEquals(2.0 * SoundRing.RATE_HZ, s.samples.size.toDouble(), 1.0)
        r.armed = false
        assertNull(r.snapshot())
    }

    /** It keeps the last few seconds only. */
    @Test
    fun aRingKeepsTheLastSecondsOnly() {
        val r = ring(0, 10.0, 0)
        val s = r.snapshot()!!
        assertEquals(SoundRing.SECONDS * SoundRing.RATE_HZ, s.samples.size.toDouble(), 1.0)
        assertEquals(4_000_000.0, s.firstUs, s.stepUs)
    }

    private fun processor(p: AudioProcessor, fromUs: Long) {
        p.configure(AudioProcessor.AudioFormat(rate, 2, C.ENCODING_PCM_16BIT))
        p.flush(AudioProcessor.StreamMetadata.Builder().setPositionOffsetUs(fromUs).build())
    }

    /** The second player's sound is kept as it came, before the shift moves it (its places are the player's own). */
    @Test
    fun theSecondPlayersSoundIsKeptBeforeItsShift() {
        val shift = ShiftProcessor()
        processor(shift, 189_000_000)
        shift.heard.armed = true
        shift.shift(100)
        shift.queueInput(pcm(2.0) { content(frames(189_000) + it) })
        shift.getOutput()
        assertEquals(100L, shift.shiftedMs)
        val s = shift.heard.snapshot()!!
        assertEquals(189_000_000.0, s.firstUs, 0.0)
        assertEquals(2.0 * SoundRing.RATE_HZ, s.samples.size.toDouble(), 1.0)
        // A seek starts it afresh, at the place sought to.
        processor(shift, 50_000_000)
        assertNull(shift.heard.snapshot())
    }

    /** The main player's probe passes the sound through untouched. */
    @Test
    fun theProbeChangesNothing() {
        val probe = SoundProbe()
        processor(probe, 0)
        probe.ring.armed = true
        val input = pcm(0.5) { content(it) }
        val copy = ByteBuffer.allocate(input.remaining()).put(input.duplicate()).flip()
        probe.queueInput(input)
        val out = probe.getOutput()
        assertEquals(copy, out)
    }

    /**
     * What Mix is told: only once two comparisons in a row agree, and only while neither player's sound has been flushed
     * since (a seek makes it stale).
     */
    @Test
    fun theAlignerAnswersOnceTwoAgreeAndForgetsOnAFlush() {
        var clock = 0L
        val main = ring(183_000, 12.0, frames(183_070))
        val tail = ring(189_000, 5.0, frames(189_000))
        val aligner = SoundAligner(main, CoroutineScope(SupervisorJob()), Dispatchers.Unconfined) { clock }
        assertNull(aligner.apart(tail))
        // Not again so soon: still the one comparison.
        clock += 100
        assertNull(aligner.apart(tail))
        clock += SoundAligner.EVERY_MS
        assertEquals(-70L, aligner.apart(tail))
        main.reset(190_000_000, rate)
        assertNull(aligner.apart(tail))
    }
}
