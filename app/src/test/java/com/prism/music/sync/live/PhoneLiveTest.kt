package com.prism.music.sync.live

import android.content.ComponentName
import android.media.AudioManager
import android.os.Looper
import android.provider.Settings
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.connect.HLink
import com.prism.music.connect.HMsg
import com.prism.music.connect.HandoffExpect
import com.prism.music.connect.HandoffLocal
import com.prism.music.connect.HandoffPeer
import com.prism.music.connect.HandoffRequest
import com.prism.music.connect.HandoffResult
import com.prism.music.connect.HandoffSnapshot
import com.prism.music.connect.LinkKeys
import com.prism.music.connect.Renderer
import com.prism.music.connect.RendererKind
import com.prism.music.connect.TvCast
import com.prism.music.connect.TvWhere
import com.prism.music.data.model.Song
import com.prism.music.playback.HistoryShuffleOrder
import com.prism.music.playback.PlaybackServices
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The phone behind the live view (1.9.1): [PhoneLive] and, through it, the real take-over
 * ([com.prism.music.connect.Handoff.takeOver], [com.prism.music.playback.PlayerConnection.takeOver]), on a real player
 * whose sound is played by hand: [ready] says whether its song is loaded, and a new queue unloads it, as Media3's does.
 */
@RunWith(RobolectricTestRunner::class)
class PhoneLiveTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var real: ExoPlayer
    private lateinit var player: ExoPlayer
    @Volatile private var ready = false

    private fun songs(n: Int, tag: String) = List(n) { Song(tag.repeat(10) + it, "Song $tag$it", durationSec = 200) }
    private val playlist = QueueSource(QueueKind.PLAYLIST, "A playlist", originId = "PLtest")

    @Before fun setUp() {
        real = ExoPlayer.Builder(app).build()
        real.setShuffleOrder(HistoryShuffleOrder(IntArray(0)) { real.currentMediaItemIndex })
        player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
            when (method.name) {
                "prepare" -> null
                "getPlaybackState" -> if (ready) Player.STATE_READY else Player.STATE_BUFFERING
                "isPlaying" -> ready && real.playWhenReady
                else -> {
                    if (method.name == "setMediaItems") ready = false
                    try { method.invoke(real, *(args ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
                }
            }
        } as ExoPlayer
        c.player.testPlayer = player
        c.handoff.startWaitMs = 1_000
    }

    @After fun tearDown() {
        c.player.testQueueFade = null
        c.player.testPlayer = null
        real.release()
        scope.cancel()
    }

    /** [block] off the main thread, as the link's requests come, with the main thread (and its clock) going on meanwhile. */
    private fun <T> away(block: suspend () -> T): T {
        val f = CompletableFuture.supplyAsync { runBlocking { block() } }
        val end = System.nanoTime() + 20_000_000_000
        while (!f.isDone) { check(System.nanoTime() < end) { "stuck" }; run(); Thread.sleep(2) }
        return f.get()
    }
    private fun run(ms: Long = 20) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    private fun until(what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!cond()) { if (System.nanoTime() > end) throw AssertionError("timed out: $what"); run(); Thread.sleep(2) }
    }
    private fun loaded(on: Boolean = true) { ready = on; c.player.refreshForTest() }

    private fun live(handoff: HandoffLocal = c.handoff) = PhoneLive(app, c.player, handoff, scope)
    private fun snapshot(songs: List<Song>, index: Int = 0) = HandoffSnapshot(songs, index, 5_000, playing = true, title = "From afar")

    // ------------------------------------------------------------ What it tells

    @Test fun whatCountsAsPlaying() {
        val live = live()
        c.player.refreshForTest(); run()
        assertFalse("nothing there", live.playing.value)
        c.player.playQueue(songs(3, "a"), 0, playlist)
        loaded(false)
        until("a song just picked, loading") { live.playing.value }
        player.playWhenReady = false
        loaded(false)
        until("paused before it's loaded") { !live.playing.value }
        player.playWhenReady = true
        loaded(false)
        until("and on again") { live.playing.value }
        loaded()
        until("heard") { live.playing.value }
        player.playWhenReady = false
        loaded()
        until("paused") { !live.playing.value }
        loaded(false)
        run(100)
        assertFalse("paused and loading: only made ready", live.playing.value)
    }

    @Test fun whatItTells() {
        val live = live()
        assertNull("nothing loaded", away { live.now() })
        val list = songs(30, "a")
        c.player.playQueue(list, 4, playlist)
        loaded()
        val audio = app.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
        val n = away { live.now() }!!
        assertEquals(list[4].id, n.song.id)
        assertTrue(n.playing && !n.buffering)
        assertEquals(200_000, n.durationMs)
        assertEquals(100, n.volume)
        assertEquals(list.subList(5, 5 + LiveWire.MOST_COMING).map { it.id }, n.coming.map { it.id })
        loaded(false)
        assertTrue(away { live.now() }!!.buffering)
    }

    @Test fun aComingSongIsPlayedByItsPlaceInThePlayOrder() {
        val live = live()
        val list = songs(6, "a")
        c.player.playQueue(list, 0, playlist)
        player.setShuffleOrder(HistoryShuffleOrder(intArrayOf(0, 5, 3, 1, 4, 2)) { player.currentMediaItemIndex })
        player.shuffleModeEnabled = true
        loaded()
        assertEquals(listOf(5, 3, 1, 4, 2).map { list[it].id }, away { live.now() }!!.coming.map { it.id })
        assertTrue(away { live.playComing { coming -> coming.indexOfFirst { it.id == list[1].id } } })
        assertEquals(list[1].id, player.currentMediaItem?.mediaId)
        assertFalse("none picked", away { live.playComing { null } })
        assertFalse("none there", away { live.playComing { 40 } })
        assertEquals(list[1].id, player.currentMediaItem?.mediaId)
    }

    @Test fun theVolumeIsThePhonesOwn() {
        val live = live()
        val audio = app.getSystemService(AudioManager::class.java)
        val most = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        for ((asked, set) in listOf(0 to 0, 100 to most, 50 to (50 * most + 50) / 100, 400 to most, -3 to 0)) {
            away { live.setVolume(asked) }
            assertEquals("$asked", set, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        }
    }

    /** The volume keys are listened for while a device watches and something plays, and not otherwise. */
    @Test fun theVolumeIsListenedForOnlyWhilePlaying() {
        val live = live()
        val observers = { shadowOf(app.contentResolver).getContentObservers(Settings.System.CONTENT_URI).size }
        val before = observers()
        c.player.playQueue(songs(3, "a"), 0, playlist)
        player.playWhenReady = false
        loaded()
        until("paused") { !live.playing.value }
        val watch = scope.launch { live.changes.collect {} }
        run(200); Thread.sleep(100)
        assertEquals("paused", before, observers())
        player.playWhenReady = true
        loaded()
        until("playing") { observers() == before + 1 }
        player.playWhenReady = false
        loaded()
        until("paused again") { observers() == before }
        player.playWhenReady = true
        loaded()
        until("playing again") { observers() == before + 1 }
        watch.cancel()
        until("nobody watches") { observers() == before }
    }

    // ------------------------------------------------------------ Taking over

    /** It plays here already: the take-over is done once its own song is heard, not while the old one still counts as playing. */
    @Test fun theSongFromBeforeIsntTheOneTakenOver() {
        val list = songs(3, "b")
        // Another song playing here, and the very song that's taken over.
        for (before in listOf(songs(3, "a"), list)) {
            c.player.playQueue(before, 0, playlist)
            player.playWhenReady = true
            loaded()
            assertTrue(c.player.isPlaying.value)
            val why = away { live().takeOver(snapshot(list), "My PC") }
            assertNotNull("it never loaded", why)
            assertFalse("and won't start later", player.playWhenReady)
        }
        c.player.playQueue(songs(3, "a"), 0, playlist)
        loaded()
        val done = CompletableFuture.supplyAsync { runBlocking { live().takeOver(snapshot(list, 1), "My PC") ?: "heard" } }
        until("taken in") { player.currentMediaItem?.mediaId == list[1].id }
        assertFalse(done.isDone)
        loaded()
        until("done") { done.isDone }
        assertEquals("heard", done.get())
        assertTrue(player.playWhenReady)
    }

    /** The player isn't up yet, and comes up after the take-over was given up: it stays silent. */
    @Test fun aTakeOverGivenUpNeverStarts() {
        shadowOf(app).declareComponentUnbindable(ComponentName(app, PlaybackServices.target(app)))
        c.player.testPlayer = null
        assertNotNull(away { live().takeOver(snapshot(songs(3, "b")), "My PC") })
        c.player.attachForTest(player)
        run(200)
        assertEquals(0, player.mediaItemCount)
        assertFalse(player.playWhenReady)
        // Up in time, it plays.
        c.player.testPlayer = null
        c.queue.source.value = playlist
        val done = CompletableFuture.supplyAsync { runBlocking { live().takeOver(snapshot(songs(3, "b")), "My PC") ?: "heard" } }
        until("asked") { c.queue.source.value != playlist }
        c.player.attachForTest(player)
        assertEquals(3, player.mediaItemCount)
        loaded()
        until("done") { done.isDone }
        assertEquals("heard", done.get())
    }

    /** The listener picks something here meanwhile: that plays, and isn't stopped for the take-over it replaced. */
    @Test fun whatIsPickedMeanwhilePlaysOn() {
        val done = CompletableFuture.supplyAsync { runBlocking { live().takeOver(snapshot(songs(3, "b")), "My PC") ?: "heard" } }
        until("taken in") { player.mediaItemCount == 3 }
        c.player.playQueue(songs(2, "a"), 0, playlist)
        player.playWhenReady = true
        loaded()
        until("over") { done.isDone }
        assertTrue(done.get() != "heard")
        assertTrue(player.playWhenReady)
        assertEquals(songs(2, "a")[0].id, player.currentMediaItem?.mediaId)
    }

    // ------------------------------------------------------------ The older handoff, through the same take-over

    private val key = LinkKeys.hex(LinkKeys.nonce() + LinkKeys.nonce())

    /** The other device, playing [queue]. */
    private inner class Tablet(var queue: HandoffSnapshot?) : HandoffLocal {
        override val name = "Tablet"
        override val device = "tablet-1"
        @Volatile var aside = 0
        override fun secretFor(device: String) = key
        override fun savePairing(device: String, name: String, secret: String) = Unit
        override fun forget(device: String) = Unit
        override fun showCode(code: String?, from: String) = Unit
        override fun snapshot() = queue
        override fun takeOver(s: HandoffSnapshot, from: String): String? = null
        override fun stepAside() { aside++ }
    }

    /** This phone's own handoff, paired with it. */
    private val mine = object : HandoffLocal by c.handoff {
        override val device = "phone-1"
        override fun secretFor(device: String) = key
        override fun kindOf(device: String): String? = null
    }

    /** [caller] asks [receiver] for [what], over a real link. */
    private fun ask(caller: HandoffLocal, receiver: HandoffLocal, what: HandoffRequest) = CompletableFuture.supplyAsync {
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val t = thread { runCatching { server.accept().use { s -> HLink(s).use { HandoffPeer(receiver).serve(it) } } } }
            HLink(Socket(InetAddress.getLoopbackAddress(), server.localPort)).use { HandoffPeer(caller).request(it, what, HandoffExpect()) { null } }.also { t.join(5_000) }
        }
    }
    private fun <T> CompletableFuture<T>.done(): T { until("answered") { isDone }; return get() }

    /** Moved here from a tablet, and brought here from it: the tablet stops only once its song is heard here. */
    @Test fun aMoveOrABringIsDoneOnceHeardHere() {
        val list = songs(3, "b")
        for (move in listOf(true, false)) for (heard in listOf(true, false)) {
            val what = "move $move, heard $heard"
            val tablet = Tablet(snapshot(list, 1))
            c.player.playQueue(songs(3, "a"), 0, playlist)
            player.playWhenReady = true
            loaded()
            val r = if (move) ask(tablet, mine, HandoffRequest.Move) else ask(mine, tablet, HandoffRequest.Pull)
            until("$what: taken in") { player.currentMediaItem?.mediaId == list[1].id }
            if (heard) {
                run(200); Thread.sleep(100)
                assertFalse("$what: not before it's heard", r.isDone)
                assertEquals(what, 0, tablet.aside)
                loaded()
            }
            val got = r.done()
            assertTrue("$what: $got", if (heard) got is HandoffResult.Done else got is HandoffResult.Failed)
            assertEquals(what, if (heard) 1 else 0, tablet.aside)
            assertEquals("$what: given up, it won't start later", heard, player.playWhenReady)
        }
    }

    /**
     * Casting to a Prism TV, whose sound it is: this phone's muted player may load on while the TV plays the song already.
     * That's heard; the TV still on the song from before isn't.
     */
    @Test fun whileATvPlaysItsSoundCounts() {
        val list = songs(3, "b"); val before = songs(3, "a")
        c.player.playQueue(before, 0, playlist)
        player.playWhenReady = true
        loaded()
        onATv { _, says ->
            says(before[0].id, 30_000)
            val tablet = Tablet(snapshot(list, 1))
            val r = ask(tablet, mine, HandoffRequest.Move)
            until("taken in") { player.currentMediaItem?.mediaId == list[1].id }
            says(before[0].id, 30_200)
            run(200); Thread.sleep(100)
            assertFalse("the TV is still on the song from before", r.isDone)
            says(list[1].id, 5_000)
            assertFalse("loading here", player.isPlaying)
            val got = r.done()
            assertTrue("$got", got is HandoffResult.Done)
            assertEquals(1, tablet.aside)
            assertTrue(player.playWhenReady)
        }
    }

    /** Paused on the TV, or already on that very song: Play pressed here isn't the TV's word that it plays what was taken over. */
    @Test fun aTvIsHeardOnlyOnceItSaysSo() {
        val list = songs(3, "b"); val before = songs(3, "a")
        c.player.playQueue(before, 0, playlist)
        loaded()
        player.playWhenReady = false
        onATv { tv, says ->
            val tablet = Tablet(snapshot(list, 1))
            val r = ask(tablet, mine, HandoffRequest.Move)
            until("taken in") { player.currentMediaItem?.mediaId == list[1].id && player.playWhenReady }
            loaded(false)
            // (As the app's player tells it: a new song, then Play.)
            tv.onMediaItemTransition(androidx.media3.common.Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
            tv.onPlayWhenReadyChanged()
            run(400); Thread.sleep(200); run(200); Thread.sleep(100)
            assertFalse("the TV hasn't said a word", r.isDone)
            assertEquals(0, tablet.aside)
            says(list[1].id, 5_000)
            val got = r.done()
            assertTrue("$got", got is HandoffResult.Done)
            assertEquals(1, tablet.aside)
        }
    }

    /** Casting to a Prism TV that says where it is. */
    private fun onATv(block: (tv: TvCast, says: (String, Long) -> Unit) -> Unit) {
        val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val phoneLink = HLink(Socket(InetAddress.getLoopbackAddress(), server.localPort))
            val tvLink = HLink(server.accept()).also { l -> thread(isDaemon = true) { runCatching { while (l.read() != null) Unit } } }
            val tv = TvCast(
                c, Renderer("prism:tv", "Living room TV", "Prism", "", "prism://127.0.0.1:1", null, kind = RendererKind.PRISM_TV),
                phoneLink, main, { player }, lost = {}, changed = {},
            ).also { it.took(TvCast.build(player, 1, 0)) }
            fun says(id: String, ms: Long) { tv.onMessage(HMsg.Where(TvWhere(id, ms, true, false, 200_000, 50, seq = 1_000))); loaded(false) }
            try {
                c.cast.playAlongForTest(tv)
                block(tv, ::says)
            } finally {
                c.cast.disconnect(keepPlaying = true)
                main.cancel(); phoneLink.close(); tvLink.close()
            }
        }
    }

    @Test fun aPlaceOutsideTheQueueIsRefused() {
        for (s in listOf(snapshot(emptyList()), snapshot(songs(2, "b"), 2), snapshot(songs(2, "b"), -1))) assertEquals("", away { live().takeOver(s, "My PC") })
        assertEquals(0, player.mediaItemCount)
    }
}
