package com.prism.music.connect

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.playback.PrepareGate
import com.prism.music.playback.PrismMediaSourceFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 1.8.9 (I84): while casting, the phone's own player turns its audio track off ([Cast.soundHere]) so it decodes
 * nothing, AND [PrepareGate] caps how many periods Media3 may prepare at once to at most 2 (current + next).
 * Without [PrepareGate], disabling audio makes Media3 treat every prepared period as fully buffered and run ahead
 * through the whole queue (up to 100 songs) after every seek or skip.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class CastNoRunAheadTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private val opened = ConcurrentHashMap.newKeySet<String>()
    private var player: ExoPlayer? = null
    private lateinit var fake: FakeRenderer
    private val signal = Object()

    private fun wake() = synchronized(signal) { signal.notifyAll() }

    /** I41: what Cast told the service about the phone's own sound (who holds audio focus is decided there). */
    private val soundHere = mutableListOf<Boolean>()

    private val hooks = object : Cast.Hooks {
        override fun beforeCasting() = wake()
        override fun afterCasting() = wake()
        override fun remoteChanged() = wake()
        override fun phoneSoundChanged(here: Boolean) { soundHere += here; wake() }
    }

    private fun audioOff(p: Player) = C.TRACK_TYPE_AUDIO in p.trackSelectionParameters.disabledTrackTypes

    /** Waits until ExoPlayer's internal playback thread has processed every message posted so far. */
    private fun syncPlayback() {
        val p = player ?: return
        val looper = p.playbackLooper
        if (looper == Looper.getMainLooper() || !looper.thread.isAlive) return
        val latch = CountDownLatch(1)
        if (Handler(looper).post { latch.countDown() }) {
            latch.await(5, TimeUnit.SECONDS)
        }
    }

    /**
     * Advances Robolectric's clock by one step and synchronizes with ExoPlayer's playback thread instead of counting
     * wall-clock time or sleeping blindly. When [waitForEvent] is true, briefly waits on [signal] so async IO or loader
     * threads wake the test immediately as soon as state changes.
     */
    private fun step(waitForEvent: Boolean = false) {
        shadowOf(Looper.getMainLooper()).idleFor(STEP_MS, TimeUnit.MILLISECONDS)
        syncPlayback()
        shadowOf(Looper.getMainLooper()).idle()
        if (waitForEvent) {
            synchronized(signal) { signal.wait(EVENT_WAIT_MS) }
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun waitFor(what: String, maxSteps: Int = MAX_WAIT_STEPS, ok: () -> Boolean) {
        var steps = 0
        while (!ok()) {
            assertTrue("timed out waiting for $what after $steps steps (opened=$opened)", steps < maxSteps)
            step(waitForEvent = true)
            steps++
        }
    }

    /**
     * Advances [ms] of virtual clock in deterministic steps, syncing ExoPlayer's playback thread on every step. Songs are
     * opened on loader threads of their own, though: it then goes on until no song has been opened for [QUIET_MS] of real
     * time, so one opened too many is still seen however fast the clock ran.
     */
    private fun idleFor(ms: Long) {
        val steps = ((ms + STEP_MS - 1) / STEP_MS).toInt().coerceAtLeast(1)
        repeat(steps) { step(waitForEvent = false) }
        var seen = opened.size
        var since = System.nanoTime()
        while (System.nanoTime() - since < TimeUnit.MILLISECONDS.toNanos(QUIET_MS)) {
            step(waitForEvent = true)
            if (opened.size != seen) { seen = opened.size; since = System.nanoTime() }
        }
    }

    private fun buildPlayer(gate: PrepareGate?): ExoPlayer {
        val dsf = DataSource.Factory { RecordingWavDataSource(SILENT_WAV_60S, opened, ::wake) }
        val renderers = RenderersFactory { _, _, _, _, _ -> arrayOf(SilentAudioRenderer()) }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 500, 1_000)
            .build()
        return ExoPlayer.Builder(app, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(PrismMediaSourceFactory(dsf, dsf, prepareGate = gate))
            .build().apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) = wake()
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = wake()
                    override fun onIsPlayingChanged(isPlaying: Boolean) = wake()
                })
            }
    }

    private fun queue(count: Int = 20): List<MediaItem> =
        (0 until count).map { i ->
            MediaItem.Builder()
                .setMediaId("song$i")
                .setUri("prism://audio/song$i")
                .build()
        }

    @Before fun setUp() {
        opened.clear()
        soundHere.clear()
        fake = FakeRenderer()
    }

    @After fun tearDown() {
        c.cast.disconnect(keepPlaying = true)
        player?.let { p ->
            c.cast.detach(p)
            p.release()
        }
        player = null
        c.cast.prepareGate.setGated(false)
        fake.close()
    }

    @Test fun whileCastingAudioIsOffAndAtMostTwoSongsOpenEvenAfterSeek() {
        val p = buildPlayer(c.cast.prepareGate).also { player = it }
        // A video's track type turned off elsewhere (a live stream's) must be preserved across cast start & stop.
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()
        c.cast.attach(p, hooks)
        p.setMediaItems(queue(20))
        p.prepare()
        p.play()
        waitFor("initial playback ready") { p.playbackState == Player.STATE_READY && "song0" in opened }
        assertFalse(audioOff(p))

        val r = Describe.fetch(c.http, fake.location)!!
        c.cast.connect(r)
        waitFor("casting") { c.cast.state.value is CastState.Casting }

        assertTrue("phone audio track must be disabled while casting", audioOff(p))
        assertEquals("the service is told the phone's sound is off (audio focus let go)", listOf(false), soundHere)
        assertEquals(0f, p.volume)
        assertTrue("prepare gate must be engaged while casting", c.cast.prepareGate.isGated)
        assertTrue(C.TRACK_TYPE_VIDEO in p.trackSelectionParameters.disabledTrackTypes)

        // Let ExoPlayer run ahead as far as it wants: the gate must hold it at current + next (<= 2 songs).
        idleFor(1_200)
        assertTrue("expected at most 2 songs opened while casting, got ${opened.size}: $opened", opened.size <= 2)
        assertTrue("unexpected songs opened: $opened", opened.all { it == "song0" || it == "song1" })

        // Seeking drops prepared periods ahead and used to trigger a fresh 20-song burst.
        p.seekTo(5_000)
        idleFor(1_200)
        assertTrue("expected at most 2 songs opened after seek, got ${opened.size}: $opened", opened.size <= 2)
        assertTrue("unexpected songs opened after seek: $opened", opened.all { it == "song0" || it == "song1" })

        // Advancing to song1 lets the new next song (song2) prepare, while song3..song19 stay held back.
        p.seekToNextMediaItem()
        waitFor("song2 opened after advancing to song1") { "song2" in opened }
        idleFor(800)
        assertEquals("song1", p.currentMediaItem?.mediaId)
        assertTrue("expected at most 3 songs opened after advancing once, got ${opened.size}: $opened", opened.size <= 3)
        assertTrue("unexpected songs opened after next: $opened", opened.all { it in setOf("song0", "song1", "song2") })

        // Stopping cast restores local audio, volume, and ungates normal preparing.
        c.cast.disconnect(keepPlaying = true)
        assertEquals(CastState.Idle, c.cast.state.value)
        assertFalse("phone audio track must come back on disconnect", audioOff(p))
        assertEquals("and that it's back", listOf(false, true), soundHere)
        assertEquals(1f, p.volume)
        assertFalse("prepare gate must disengage on disconnect", c.cast.prepareGate.isGated)
        assertTrue(C.TRACK_TYPE_VIDEO in p.trackSelectionParameters.disabledTrackTypes)
        waitFor("held periods released after ungating") { c.cast.prepareGate.heldCount == 0 }
    }

    /** Proves the test setup genuinely reproduces Media3's run-ahead when the gate is absent. */
    @Test fun withoutPrepareGateDisablingAudioRunsAheadThroughTheQueue() {
        val p = buildPlayer(gate = null).also { player = it }
        p.setMediaItems(queue(20))
        p.prepare()
        p.play()
        waitFor("initial playback ready") { p.playbackState == Player.STATE_READY && "song0" in opened }

        Cast.soundHere(p, on = false)
        p.seekTo(5_000)
        waitFor("ungated run-ahead opens more than 2 songs") { opened.size > 2 }
        assertTrue("expected Media3 to run ahead without gate, opened=${opened.size}", opened.size > 2)
    }

    @Test fun queueEditWhileCastingLetsNewNextPrepareWithoutRunAhead() {
        val p = buildPlayer(c.cast.prepareGate).also { player = it }
        c.cast.attach(p, hooks)
        p.setMediaItems(queue(20))
        p.prepare()
        p.play()
        waitFor("initial playback ready") { p.playbackState == Player.STATE_READY && "song0" in opened }

        val r = Describe.fetch(c.http, fake.location)!!
        c.cast.connect(r)
        waitFor("casting") { c.cast.state.value is CastState.Casting }
        waitFor("next song prepared") { "song1" in opened }
        idleFor(600)
        assertEquals(setOf("song0", "song1"), opened.toSet())

        // Move song10 right after song0: song10 becomes the new next and prepares, nothing further opens.
        p.moveMediaItem(10, 1)
        waitFor("moved next song10 opened") { "song10" in opened }
        idleFor(800)
        assertEquals("only song0, old next song1, and new next song10 should have opened", setOf("song0", "song1", "song10"), opened.toSet())
    }

    /** The switch itself: only the audio track type, and nothing changes when it's already so. */
    @Test fun theSwitchOnlyTouchesTheSound() {
        val p = buildPlayer(c.cast.prepareGate).also { player = it }
        p.setMediaItem(MediaItem.fromUri("https://example.invalid/a.m4a"))
        val before = p.trackSelectionParameters
        Cast.soundHere(p, on = true)
        assertTrue("already on: left alone", before === p.trackSelectionParameters)
        Cast.soundHere(p, on = false)
        assertEquals(setOf(C.TRACK_TYPE_AUDIO), p.trackSelectionParameters.disabledTrackTypes)
        val off = p.trackSelectionParameters
        Cast.soundHere(p, on = false)
        assertTrue("already off: left alone", off === p.trackSelectionParameters)
        Cast.soundHere(p, on = true)
        assertTrue(p.trackSelectionParameters.disabledTrackTypes.isEmpty())
    }

    internal class RecordingWavDataSource(
        private val wav: ByteArray,
        private val opened: MutableSet<String>,
        private val onOpen: () -> Unit,
    ) : BaseDataSource(/* isNetwork= */ false) {
        private var uri: Uri? = null
        private var pos = 0
        private var remaining = 0

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            dataSpec.uri.lastPathSegment?.let { opened += it; onOpen() }
            transferInitializing(dataSpec)
            val start = dataSpec.position.toInt().coerceIn(0, wav.size)
            pos = start
            remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                minOf(dataSpec.length.toInt(), wav.size - start)
            } else {
                wav.size - start
            }
            transferStarted(dataSpec)
            return remaining.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (remaining == 0) return C.RESULT_END_OF_INPUT
            val n = minOf(length, remaining)
            System.arraycopy(wav, pos, buffer, offset, n)
            pos += n
            remaining -= n
            bytesTransferred(n)
            return n
        }

        override fun getUri(): Uri? = uri

        override fun close() {
            if (uri != null) {
                uri = null
                transferEnded()
            }
        }
    }

    /** Minimal audio renderer for Robolectric: accepts PCM audio and paces reads to the clock. */
    internal class SilentAudioRenderer : BaseRenderer(C.TRACK_TYPE_AUDIO) {
        private val buf = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        private var ended = false

        override fun getName(): String = "SilentAudioRenderer"

        override fun supportsFormat(format: Format): Int =
            if (MimeTypes.isAudio(format.sampleMimeType)) RendererCapabilities.create(C.FORMAT_HANDLED)
            else RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)

        override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
            ended = false
        }

        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            while (!ended) {
                buf.clear()
                when (readSource(formatHolder, buf, /* readFlags= */ 0)) {
                    C.RESULT_BUFFER_READ -> {
                        if (buf.isEndOfStream) ended = true
                        else if (buf.timeUs > positionUs + 100_000L) return
                    }
                    C.RESULT_FORMAT_READ -> Unit
                    else -> return
                }
            }
        }

        override fun isReady(): Boolean = true
        override fun isEnded(): Boolean = ended
    }

    companion object {
        private const val STEP_MS = 20L
        private const val EVENT_WAIT_MS = 10L
        private const val QUIET_MS = 400L
        private const val MAX_WAIT_STEPS = 2_000

        /** Shared 60 s silent 8 kHz 16-bit mono WAV (~960 KB). */
        internal val SILENT_WAV_60S: ByteArray by lazy { silentWav(60) }

        internal fun silentWav(seconds: Int): ByteArray {
            val sampleRate = 8_000
            val channels = 1
            val bitsPerSample = 16
            val dataBytes = sampleRate * channels * (bitsPerSample / 8) * seconds
            val out = ByteArray(44 + dataBytes)
            val bb = ByteBuffer.wrap(out, 0, 44).order(ByteOrder.LITTLE_ENDIAN)
            bb.put("RIFF".toByteArray(Charsets.US_ASCII))
            bb.putInt(36 + dataBytes)
            bb.put("WAVE".toByteArray(Charsets.US_ASCII))
            bb.put("fmt ".toByteArray(Charsets.US_ASCII))
            bb.putInt(16)
            bb.putShort(1) // PCM
            bb.putShort(channels.toShort())
            bb.putInt(sampleRate)
            bb.putInt(sampleRate * channels * (bitsPerSample / 8))
            bb.putShort((channels * (bitsPerSample / 8)).toShort())
            bb.putShort(bitsPerSample.toShort())
            bb.put("data".toByteArray(Charsets.US_ASCII))
            bb.putInt(dataBytes)
            return out
        }
    }
}
