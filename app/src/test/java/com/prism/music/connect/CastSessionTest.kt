package com.prism.music.connect

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.playback.PrismMediaSourceFactory
import com.prism.music.playback.toMediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 1.9.1 (casting audit): what the listener does while a speaker is still being talked to. A slow speaker is a
 * [FakeRenderer] held in one of its answers ([FakeRenderer.before]); the songs are files on the phone, sent as they are.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class CastSessionTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var fake: FakeRenderer
    private var player: ExoPlayer? = null
    private val held = CopyOnWriteArrayList<CountDownLatch>()
    private val events = CopyOnWriteArrayList<String>()
    private val listening = CoroutineScope(Dispatchers.Unconfined)

    private val hooks = object : Cast.Hooks {
        override fun beforeCasting() = Unit
        override fun afterCasting() = Unit
        override fun remoteChanged() = Unit
    }

    /** The phone's own files, as the media store hands them out. */
    class Files : ContentProvider() {
        private val file by lazy { File.createTempFile("song", ".mp3").apply { writeBytes(ByteArray(4_096)); deleteOnExit() } }
        override fun onCreate() = true
        override fun getType(uri: Uri) = "audio/mpeg"
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    @Before fun setUp() {
        fake = FakeRenderer()
        Robolectric.setupContentProvider(Files::class.java, "media")
        listening.launch { c.cast.events.collect { events += it } }
    }

    @After fun tearDown() {
        fake.before = {}
        held.forEach { it.countDown() }
        listening.cancel()
        c.cast.disconnect(keepPlaying = true)
        player?.let { p ->
            c.cast.detach(p)
            p.release()
        }
        player = null
        c.cast.prepareGate.setGated(false)
        fake.close()
    }

    /** The app's clock and the renderer's (a real one) go on about equally fast. */
    private fun step() {
        shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
        player?.playbackLooper?.let { looper ->
            val done = CountDownLatch(1)
            if (looper.thread.isAlive && Handler(looper).post { done.countDown() }) done.await(5, TimeUnit.SECONDS)
        }
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(15)
    }

    private fun waitFor(what: String, seconds: Int = 30, ok: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds.toLong())
        while (!ok()) {
            assertTrue("timed out waiting for $what (${c.cast.state.value}, renderer: ${fake.actions})", System.nanoTime() < until)
            step()
        }
    }

    private fun settle(steps: Int = 40) = repeat(steps) { step() }

    private fun count(action: String) = fake.actions.count { it == action }

    /** Waits for the phone to have asked the renderer how it's doing [times] more times. */
    private fun polls(times: Int) {
        val from = count("GetTransportInfo")
        waitFor("$times more polls") { count("GetTransportInfo") >= from + times }
    }

    /** The renderer's next [action] stays unanswered until the latch opens; the ones after it are answered as always. */
    private fun hold(action: String): CountDownLatch {
        val open = CountDownLatch(1).also { held += it }
        fake.before = { a -> if (a == action) { fake.before = {}; open.await(20, TimeUnit.SECONDS) } }
        return open
    }

    private fun file(n: Int, seconds: Int = 60) =
        Song("local:$n", "Song $n", listOf(ArtistRef("Artist", null)), durationSec = seconds).toMediaItem()

    private fun play(items: List<MediaItem>, seconds: Int = 60): ExoPlayer {
        val wav = if (seconds == 60) CastNoRunAheadTest.SILENT_WAV_60S else CastNoRunAheadTest.silentWav(seconds)
        val opened = ConcurrentHashMap.newKeySet<String>()
        val dsf = DataSource.Factory { CastNoRunAheadTest.RecordingWavDataSource(wav, opened) {} }
        val p = ExoPlayer.Builder(app, RenderersFactory { _, _, _, _, _ -> arrayOf(CastNoRunAheadTest.SilentAudioRenderer()) })
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(15_000, 30_000, 500, 1_000).build())
            .setMediaSourceFactory(PrismMediaSourceFactory(dsf, dsf, prepareGate = c.cast.prepareGate))
            .build()
        player = p
        c.cast.attach(p, hooks)
        p.setMediaItems(items)
        p.prepare()
        p.play()
        waitFor("the phone playing") { p.playbackState == Player.STATE_READY }
        return p
    }

    private fun connect() = c.cast.connect(Describe.fetch(c.http, fake.location)!!)

    /** B1: stopped and the queue cleared on the phone: the speaker stops too, it doesn't play on by itself. */
    @Test fun clearingTheQueueStopsTheSpeaker() {
        val p = play(listOf(file(1), file(2)))
        connect()
        waitFor("the speaker playing") { fake.state == "PLAYING" }
        p.clearMediaItems()
        waitFor("the speaker told to stop") { "Stop" in fake.actions }
        assertEquals(CastState.Idle, c.cast.state.value)
        assertFalse(p.playWhenReady)
        waitFor("the speaker stopped") { fake.state == "STOPPED" }
    }

    /** B2: paused on the phone while the song is on its way: the speaker doesn't start it, nor the phone again. */
    @Test fun pausedWhileASongIsOnItsWayStaysPaused() {
        val p = play(listOf(file(1), file(2)))
        val answer = hold("SetAVTransportURI")
        connect()
        waitFor("the song on its way") { "SetAVTransportURI" in fake.actions }
        p.pause()
        settle(5)
        answer.countDown()
        polls(8)
        assertFalse("${fake.actions}", "Play" in fake.actions)
        assertEquals("STOPPED", fake.state)
        assertFalse(p.playWhenReady)
        // And play starts it.
        p.play()
        waitFor("the speaker playing") { fake.state == "PLAYING" }
        assertEquals(1, count("SetAVTransportURI"))
    }

    /** B5: a song it can't play, and no other form of it: said once, not again with every look at the speaker. */
    @Test fun aSongThatCantBeSentIsSaidOnce() {
        fake.cantPlay = true
        play(listOf(file(1), file(2)))
        connect()
        waitFor("the listener told") { events.isNotEmpty() }
        polls(6)
        assertEquals("$events", 1, events.size)
        assertEquals(1, count("SetAVTransportURI"))
    }

    /** B6: skipping while the next song is being lined up isn't the speaker refusing to: songs are lined up after it too. */
    @Test fun skippingWhileTheNextIsLinedUpKeepsGapless() {
        val p = play(listOf(file(1), file(2), file(3), file(4)))
        val answer = hold("SetNextAVTransportURI")
        connect()
        waitFor("the next on its way") { "SetNextAVTransportURI" in fake.actions }
        p.seekToNextMediaItem()
        settle(5)
        answer.countDown()
        waitFor("the song skipped to") { count("SetAVTransportURI") == 2 && fake.state == "PLAYING" }
        waitFor("the one after it lined up") { fake.nextUri?.contains("local_3") == true }
    }

    /** B7: moved within the song while it's on its way: the speaker starts from there. */
    @Test fun seekingWhileASongIsOnItsWayReachesTheSpeaker() {
        val p = play(listOf(file(1), file(2)))
        val answer = hold("SetAVTransportURI")
        connect()
        waitFor("the song on its way") { "SetAVTransportURI" in fake.actions }
        p.seekTo(30_000)
        settle(5)
        answer.countDown()
        waitFor("the speaker at the phone's place") { fake.positionMs >= 29_000 }
        polls(4)
        assertTrue("the phone stays there: ${p.currentPosition}", p.currentPosition >= 29_000)
        assertEquals(1, count("SetAVTransportURI"))
    }

    /** B8: the same song twice in a row plays twice on the speaker. */
    @Test fun theSameSongTwiceInARowPlaysTwice() {
        val p = play(listOf(file(1, seconds = 6), file(1, seconds = 6), file(2, seconds = 6)), seconds = 6)
        connect()
        waitFor("the first") { fake.state == "PLAYING" }
        waitFor("the second") { count("SetAVTransportURI") == 2 }
        assertEquals(1, p.currentMediaItemIndex)
        waitFor("the speaker playing it") { fake.state == "PLAYING" && fake.positionMs < 5_000 }
        settle(20)
        assertEquals("sent once", 2, count("SetAVTransportURI"))
        assertEquals(1, p.currentMediaItemIndex)
    }

    /** B10: stopped while it's still connecting: nothing plays on the speaker a moment later. */
    @Test fun stoppedWhileConnectingNothingIsSent() {
        val p = play(listOf(file(1), file(2)))
        val answer = hold("GetVolume")
        connect()
        waitFor("connecting") { "GetVolume" in fake.actions }
        c.cast.disconnect()
        answer.countDown()
        settle()
        assertEquals(CastState.Idle, c.cast.state.value)
        assertFalse(c.cast.casting)
        assertFalse("${fake.actions}", "SetAVTransportURI" in fake.actions)
        assertTrue("the phone plays on", p.playWhenReady)
        assertEquals(1f, p.volume)
    }

    /** B10: picked, stopped and picked again: one session, and the first one's end doesn't take it down. */
    @Test fun pickedAgainWhileConnectingPlaysOnce() {
        play(listOf(file(1), file(2)))
        val answer = hold("GetVolume")
        connect()
        waitFor("connecting") { "GetVolume" in fake.actions }
        c.cast.disconnect()
        connect()
        waitFor("the speaker playing") { fake.state == "PLAYING" }
        answer.countDown()
        polls(3)
        assertTrue(c.cast.state.value is CastState.Casting)
        assertEquals("PLAYING", fake.state)
        assertEquals(1, count("SetAVTransportURI"))
        assertTrue("its files are still served", c.cast.server.port > 0)
    }

    /** B14: the output picker closed as soon as it opened: the Wi-Fi lock for finding speakers isn't kept. */
    @Test fun aSearchStoppedAtOnceKeepsNoLock() {
        val wifi = shadowOf(app.getSystemService(WifiManager::class.java))
        val before = wifi.activeLockCount
        c.cast.startDiscovery()
        // The main thread is busy (this one): the search waits for it, its lock held.
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (wifi.activeLockCount == before && System.nanoTime() < until) Thread.sleep(10)
        assertEquals(before + 1, wifi.activeLockCount)
        c.cast.stopDiscovery()
        waitFor("the lock let go") { wifi.activeLockCount == before }
    }

    private class SlowTv(override val device: String, secret: String, phone: String) : HandoffLocal {
        override val name = "Bedroom TV"
        override val isTv = true
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val followed = CountDownLatch(1)
        val ended = CountDownLatch(1)
        private val secrets = ConcurrentHashMap(mapOf(phone to secret))

        override fun secretFor(device: String): String? = secrets[device]
        override fun savePairing(device: String, name: String, secret: String) { secrets[device] = secret }
        override fun forget(device: String) { secrets.remove(device) }
        override fun showCode(code: String?, from: String) = Unit
        override fun snapshot(): HandoffSnapshot? = null
        override fun takeOver(s: HandoffSnapshot, from: String): String? = null
        override fun stepAside() = Unit
        override fun followStart(from: String): String? { asked.countDown(); answer.await(20, TimeUnit.SECONDS); return null }
        override fun follow(link: HLink, first: FollowState, from: String) {
            followed.countDown()
            try {
                while (true) if ((link.read() ?: break) is HMsg.FollowEnd) break
            } finally {
                ended.countDown()
            }
        }
    }

    /** B9: stopped while a Prism TV is still answering: the connection it then makes is closed, not left playing along. */
    @Test fun stoppedWhileATvAnswersItsConnectionIsClosed() {
        val id = "tv-slow-test"
        val secret = LinkKeys.hex(LinkKeys.nonce() + LinkKeys.nonce())
        c.handoff.savePairing(id, "Bedroom TV", secret)
        val tv = SlowTv(id, secret, c.handoff.device)
        held += tv.answer
        val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val serving = thread { runCatching { server.accept().use { s -> HLink(s).use { HandoffPeer(tv).serve(it) } } } }
        try {
            val p = play(listOf("aaaaaaaaaaa", "bbbbbbbbbbb").map { Song(it, "Song $it", listOf(ArtistRef("Artist", null)), durationSec = 60).toMediaItem() })
            c.cast.connectTv(PrismDevice(name = "Bedroom TV", host = "127.0.0.1", port = server.localPort, id = id, key = id, paired = true, tv = true))
            waitFor("the TV asked") { tv.asked.count == 0L }
            c.cast.disconnect()
            tv.answer.countDown()
            waitFor("the TV let go", seconds = 10) { tv.ended.count == 0L || (!serving.isAlive && tv.followed.count > 0L) }
            settle(10)
            assertEquals(CastState.Idle, c.cast.state.value)
            assertFalse(c.cast.toPrismTv)
            assertTrue("the phone plays on", p.playWhenReady)
            assertEquals(1f, p.volume)
        } finally {
            tv.answer.countDown()
            c.handoff.forget(id)
            runCatching { server.close() }
            serving.join(3_000)
        }
    }
}
