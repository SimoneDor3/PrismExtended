package com.prism.music.playback

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowSystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * I106 (#673): 24-bit / 48 kHz FLAC with Lossless on. The sink's float output skips Prism's whole chain, the
 * visualizer's tee included, so the bars stood still; [VisualizerSink] taps that path itself. The fixture is a tone
 * made here (no recorded audio), as the FLAC decoder hands it to the sink: 24-bit little-endian PCM.
 *
 * The second half of the issue (the AudioTrack made again at each skip) is Media3's own rule, shown at the end:
 * `DefaultAudioSink.flush()` releases the output whatever the format, and a skip or seek always flushes.
 */
@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class HiResVisualizerTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Before fun quiet() {
        // Past anything another test fed the tap (it counts as heard for 300 ms). Robolectric's clock can start over
        // between tests while the tap keeps its last time, so "heard nothing" is checked with [VisualizerTap.framesHeard].
        ShadowSystemClock.advanceBy(Duration.ofMillis(400))
    }

    /** [seconds] of a [hz] tone, stereo, 24-bit little-endian at [rate]. */
    private fun tone24(hz: Double, seconds: Double, rate: Int = 48_000): ByteBuffer {
        val frames = (rate * seconds).toInt()
        val b = ByteBuffer.allocateDirect(frames * 6).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val v = (sin(2 * PI * hz * i / rate) * 0.5 * 8_388_607).roundToInt()
            repeat(2) { b.put(v.toByte()); b.put((v shr 8).toByte()); b.put((v shr 16).toByte()) }
        }
        b.flip()
        return b
    }

    private fun tone16(hz: Double, seconds: Double, rate: Int = 48_000): ByteBuffer {
        val frames = (rate * seconds).toInt()
        val b = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val v = (sin(2 * PI * hz * i / rate) * 0.5 * Short.MAX_VALUE).toInt().toShort()
            b.putShort(v); b.putShort(v)
        }
        b.flip()
        return b
    }

    private fun pcm(encoding: Int, rate: Int = 48_000): Format = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(encoding).setChannelCount(2).setSampleRate(rate).build()

    /** The main player's sink as [PlaybackService] builds it: the chain ends in the visualizer's tee. */
    private fun mainSink(floatOutput: Boolean, wrapped: Boolean, provider: AudioOutputProvider? = null): AudioSink {
        val inner = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(floatOutput)
            .setAudioProcessorChain(DefaultAudioSink.DefaultAudioProcessorChain(TeeAudioProcessor(VisualizerTap)))
            .apply { if (provider != null) setAudioOutputProvider(provider) }
            .build()
        return if (wrapped) VisualizerSink(inner, floatOutput) else inner
    }

    /** Hands [buffer] to [sink] the way the renderer does: the same buffer again until it is taken. */
    private fun play(sink: AudioSink, buffer: ByteBuffer, startUs: Long = 0) {
        sink.play()
        var tries = 0
        while (!sink.handleBuffer(buffer, startUs, 1)) {
            check(++tries < 200) { "the sink never took the buffer (${buffer.remaining()} bytes left)" }
        }
    }

    private fun loudestBand(): Int {
        val s = Spectrum()
        repeat(10) { s.update(16f) }
        return s.bands.indices.maxBy { s.bands[it] }
    }

    @Test fun twentyFourBitFlacWithLosslessOnReachesTheVisualizer() {
        fun band(hz: Double): Int {
            ShadowSystemClock.advanceBy(Duration.ofMillis(400))
            val sink = mainSink(floatOutput = true, wrapped = true)
            VisualizerTap.listen()
            try {
                sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_24BIT)).build())
                val before = VisualizerTap.framesHeard
                play(sink, tone24(hz, 0.6))
                // Every frame once: a buffer the sink takes over several calls isn't counted twice.
                assertEquals("frames heard at $hz Hz", 28_800L, VisualizerTap.framesHeard - before)
                assertTrue(VisualizerTap.window(FloatArray(1024)))
                assertEquals(48_000, VisualizerTap.sampleRate)
                return loudestBand()
            } finally {
                VisualizerTap.stop()
                sink.reset()
            }
        }
        val low = band(110.0)
        val high = band(5_000.0)
        assertTrue("110 Hz peaked in band $low", low < Spectrum.BANDS / 3)
        assertTrue("5 kHz peaked in band $high", high > Spectrum.BANDS * 2 / 3)
    }

    @Test fun theBareSinkSkipsTheTeeOnTheFloatPath() {
        // The cause, as 1.8.9 shipped: the same sink without the wrapper, and the bars get nothing.
        val sink = mainSink(floatOutput = true, wrapped = false)
        VisualizerTap.listen()
        try {
            sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_24BIT)).build())
            val before = VisualizerTap.framesHeard
            play(sink, tone24(440.0, 0.6))
            assertEquals(0L, VisualizerTap.framesHeard - before)
        } finally {
            VisualizerTap.stop()
            sink.reset()
        }
    }

    @Test fun nothingIsReadWithoutAVisualizerOnScreen() {
        val sink = mainSink(floatOutput = true, wrapped = true)
        sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_24BIT)).build())
        val before = VisualizerTap.framesHeard
        play(sink, tone24(440.0, 0.6))
        assertEquals(0L, VisualizerTap.framesHeard - before)
        sink.reset()
    }

    @Test fun sixteenBitStillGoesThroughTheChainOnly() {
        // 16-bit input with float output on stays on the chain, so its tee hears it and the wrapper stays out.
        assertFalse(VisualizerSink.skipsChain(true, MimeTypes.AUDIO_RAW, C.ENCODING_PCM_16BIT))
        assertFalse(VisualizerSink.skipsChain(false, MimeTypes.AUDIO_RAW, C.ENCODING_PCM_24BIT))
        assertTrue(VisualizerSink.skipsChain(true, MimeTypes.AUDIO_RAW, C.ENCODING_PCM_24BIT))
        assertTrue(VisualizerSink.skipsChain(true, MimeTypes.AUDIO_RAW, C.ENCODING_PCM_FLOAT))
        val sink = mainSink(floatOutput = true, wrapped = true)
        VisualizerTap.listen()
        try {
            sink.configure(AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_16BIT)).build())
            val before = VisualizerTap.framesHeard
            play(sink, tone16(110.0, 0.6))
            // Heard once, through the chain's tee: the wrapper adds nothing.
            assertEquals(28_800L, VisualizerTap.framesHeard - before)
            assertTrue(VisualizerTap.window(FloatArray(1024)))
            assertTrue(loudestBand() < Spectrum.BANDS / 3)
        } finally {
            VisualizerTap.stop()
            sink.reset()
        }
    }

    /** Counts the outputs (AudioTracks) the sink makes. */
    private class Counting(context: Context) : ForwardingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build()) {
        var made = 0
        override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput = super.getAudioOutput(config).also { made++ }
    }

    @Test fun sameFormatSongsBackToBackKeepOneAudioTrack() {
        // A song ending by itself into one of the same format: the sink is configured again without a flush and keeps
        // its AudioTrack (the 1.8.8.5 log on #673 shows no new track at those transitions).
        val outputs = Counting(context)
        val sink = mainSink(floatOutput = true, wrapped = true, provider = outputs)
        val config = AudioSink.AudioSinkConfig.Builder(pcm(C.ENCODING_PCM_24BIT)).build()
        sink.configure(config)
        play(sink, tone24(440.0, 0.2))
        sink.configure(config)
        play(sink, tone24(440.0, 0.2), startUs = 200_000)
        assertEquals(1, outputs.made)
        sink.reset()
    }

    @Test fun aSkipRemakesTheAudioTrackWhateverTheFormat_media3sOwnRule() {
        // I106's second half, moved out: a skip or seek makes the renderer flush the sink (MediaCodecAudioRenderer's
        // onPositionReset / onDisabled), and DefaultAudioSink.flush() always releases its output ("known AudioTrack
        // flush issues on some devices", b/143500232), even for the same format, and on the 16-bit path too. If this
        // ever fails, Media3 has started keeping the track and the item can be closed.
        for ((floatOutput, encoding) in listOf(true to C.ENCODING_PCM_24BIT, false to C.ENCODING_PCM_16BIT)) {
            val outputs = Counting(context)
            val sink = mainSink(floatOutput = floatOutput, wrapped = true, provider = outputs)
            val config = AudioSink.AudioSinkConfig.Builder(pcm(encoding)).build()
            val song = { if (encoding == C.ENCODING_PCM_16BIT) tone16(440.0, 0.2) else tone24(440.0, 0.2) }
            sink.configure(config)
            play(sink, song())
            repeat(2) {
                sink.flush()
                sink.configure(config)
                play(sink, song())
            }
            assertEquals("float output $floatOutput", 3, outputs.made)
            sink.reset()
        }
    }
}
