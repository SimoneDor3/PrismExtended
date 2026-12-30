package desktop.sync

import com.prism.music.connect.HandoffSnapshot
import com.prism.music.data.model.Song
import desktop.connect.DesktopHandoff
import desktop.player.DesktopPlayer
import desktop.player.NullOutput
import desktop.player.PlayerController
import desktop.player.PlayerState
import desktop.player.PlayerTest
import desktop.player.TestMedia
import desktop.signin.connect.PairingStore
import desktop.ui.debug.FakePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** This computer's player behind the live view ([DesktopLive]). The link between the two devices: LiveLinkTest. */
class DesktopLiveTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir: File = Files.createTempDirectory("prism-live").toFile()
    private val closing = ArrayList<DesktopPlayer>()

    @After fun tearDown() { closing.forEach { it.close() }; scope.cancel(); dir.deleteRecursively() }

    private fun songs(n: Int) = List(n) { Song("song-00000$it", "Song $it", durationSec = 20) }
    private fun handoff(p: PlayerController) = DesktopHandoff(p, PairingStore(dir), "Prism on TEST-PC", home = { null })
    private fun live(p: PlayerController, startMs: Long = 2_000) = DesktopLive(p, handoff(p), scope, startMs)

    private fun until(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) { check(System.currentTimeMillis() < end) { "timed out: $what" }; Thread.sleep(10) }
    }

    @Test fun saysWhatPlays() = runBlocking {
        val p = FakePlayer()
        val live = live(p)
        assertNull(live.now())
        assertFalse(live.playing.value)
        p.playQueue(songs(30), 4, 7_000)
        p.setVolume(0.35f)
        until("playing") { live.playing.value }
        val n = live.now()!!
        assertEquals("Song 4", n.song.title)
        assertTrue(n.playing)
        assertEquals(35, n.volume)
        assertEquals((5..24).map { "Song $it" }, n.coming.map { it.title })
        live.setVolume(80)
        assertEquals(0.8f, p.state.value.volume, 0.001f)
        p.pause()
        until("paused") { !live.playing.value }
        assertTrue(live.playComing { coming -> coming.indexOfFirst { it.title == "Song 9" } })
        assertEquals(9, p.state.value.index)
        assertFalse(live.playComing { null })
    }

    /** Shuffled: the coming songs are the ones that play next, the one picked is that one, and the order goes along whole. */
    @Test fun shuffledItsOwnOrderIsTold() = runBlocking {
        val sound = TestMedia.chirpWebm()
        val list = songs(12)
        val p = DesktopPlayer(PlayerTest.FileOpener(list.associate { it.id to sound }), NullOutput(paced = true), initialVolume = 0f, watch = false).also { closing += it }
        p.playQueue(list, 3)
        p.setShuffle(true)
        until("shuffled") { p.state.value.shuffle && p.state.value.current != null }
        // A song on, so one has been played in the shuffled order.
        p.next()
        until("the next song") { p.state.value.current?.title != "Song 3" }
        val order = p.playOrder()
        val at = order.indexOf(p.state.value.index)
        assertNotEquals("shuffled", list.indices.toList(), order)
        val live = live(p)
        assertEquals(order.drop(at + 1).map { list[it].title }, live.now()!!.coming.map { it.title })
        val s = handoff(p).snapshot()!!
        assertEquals("a permutation of the queue", list.indices.toList(), s.order.sorted())
        assertEquals("what comes, in its order", order.drop(at), s.order.dropWhile { it != s.index })
        assertTrue(live.playComing { 2 })
        until("the one picked") { p.state.value.index == order[at + 3] }
    }

    /** A player whose state is set by hand; [queues] counts what it was asked to play. */
    private class ByHand(start: PlayerState, val quiet: FakePlayer = FakePlayer()) : PlayerController by quiet {
        override val state = MutableStateFlow(start)
        var queues = 0
        override fun playQueue(songs: List<Song>, startIndex: Int, startMs: Long) { queues++ }
        override fun pause() { state.value = state.value.copy(playing = false) }
        override fun ahead(n: Int): List<Int> = emptyList()
        override fun positionNow(): Long = state.value.positionMs
    }

    /** The song taken over plays here already: that isn't it yet. Nor is the next song of the queue from before. */
    @Test fun theSongFromBeforeIsntTheOneTakenOver() = runBlocking {
        val mine = List(3) { Song("other-0000$it", "Other $it") }
        val p = ByHand(PlayerState(queue = songs(3), index = 1, playing = true, playKey = 7))
        val s = HandoffSnapshot(songs(3), 1, 5_000, playing = true)
        val r = scope.async { live(p, startMs = 1_000).takeOver(s, "Pixel") }
        until("asked") { p.queues == 1 }
        delay(200)
        assertFalse("the same song, but not a new listen of it", r.isCompleted)
        p.state.value = PlayerState(queue = songs(3), index = 2, playing = true, playKey = 8)
        delay(200)
        assertFalse("the song before ended by itself, and the next one is in both queues", r.isCompleted)
        p.state.value = PlayerState(queue = mine, index = 1, playing = true, playKey = 9, queueKey = 1)
        delay(200)
        assertFalse("a new queue, but not this one", r.isCompleted)
        p.state.value = PlayerState(queue = songs(3), index = 1, playing = true, playKey = 10, queueKey = 2)
        assertNull(r.await())
    }

    /** Not heard in time, it doesn't start later; what the listener picked here meanwhile plays on. */
    @Test fun givenUpItsStopped() = runBlocking {
        val s = HandoffSnapshot(songs(3), 1, 5_000, playing = true)
        val p = ByHand(PlayerState())
        val r = scope.async { live(p, startMs = 300).takeOver(s, "Pixel") }
        until("asked") { p.queues == 1 }
        p.state.value = PlayerState(queue = songs(3), index = 1, playing = true, buffering = true, playKey = 1, queueKey = 1)
        assertEquals("", r.await())
        assertFalse(p.state.value.playing)
        val q = ByHand(PlayerState())
        val t = scope.async { live(q, startMs = 300).takeOver(s, "Pixel") }
        until("asked") { q.queues == 1 }
        q.state.value = PlayerState(queue = listOf(Song("picked-0001", "Picked")), index = 0, playing = true, playKey = 2, queueKey = 1)
        assertEquals("", t.await())
        assertTrue(q.state.value.playing)
        for (bad in listOf(s.copy(index = 3), s.copy(index = -1), s.copy(songs = emptyList()))) assertEquals("", live(q).takeOver(bad, "Pixel"))
        assertEquals("never asked for", 1, q.queues)
    }

    /** A song of this queue that the listener picks while it's waited for plays on at the end of the wait, loaded or not; one skipped to by itself doesn't. */
    @Test fun aSongPickedInItMeanwhilePlaysOn() = runBlocking {
        val s = HandoffSnapshot(songs(3), 1, 5_000, playing = true)
        for (picked in listOf(true, false)) {
            val p = ByHand(PlayerState())
            val r = scope.async { live(p, startMs = 300).takeOver(s, "Pixel") }
            until("asked") { p.queues == 1 }
            p.state.value = PlayerState(queue = songs(3), index = 1, playing = true, buffering = true, playKey = 1, queueKey = 1)
            p.state.value = p.state.value.copy(index = 2, playKey = 2, pickKey = if (picked) 1 else 0)
            assertEquals("", r.await())
            assertEquals(picked, p.state.value.playing)
        }
        // Nor is another queue started here meanwhile this one, whatever songs they share: heard or loading, it plays on.
        for (loading in listOf(false, true)) {
            val p = ByHand(PlayerState())
            val r = scope.async { live(p, startMs = 300).takeOver(s, "Pixel") }
            until("asked") { p.queues == 1 }
            p.state.value = PlayerState(queue = songs(3), index = 1, playing = true, buffering = true, playKey = 1, queueKey = 1)
            delay(100)
            p.state.value = PlayerState(queue = songs(2), index = 1, playing = true, buffering = loading, playKey = 2, queueKey = 2)
            assertEquals("", r.await())
            assertTrue(p.state.value.playing)
        }
        // It never took over (every song of it filtered out, say): what played here before plays on.
        val p = ByHand(PlayerState(queue = songs(3), index = 0, playing = true))
        assertEquals("", live(p, startMs = 100).takeOver(s, "Pixel"))
        assertTrue(p.state.value.playing)
    }

    /** The real player's counts: a queue as it takes over (after the fade-out, when there's one), a pick only for the listener's own. */
    @Test fun theRealPlayerTellsQueuesAndPicksApart() = runBlocking {
        val sound = TestMedia.chirpWebm()
        val list = songs(4)
        val p = DesktopPlayer(PlayerTest.FileOpener(list.associate { it.id to sound }), NullOutput(paced = true), initialVolume = 0f, watch = false).also { closing += it }
        fun keys() = p.state.value.let { it.queueKey to it.pickKey }
        p.playQueue(list, 0)
        until("playing") { p.state.value.playing && !p.state.value.buffering }
        assertEquals(1L to 0L, keys())
        p.next(); until("next") { p.state.value.index == 1 }
        p.skipTo(3); until("picked") { p.state.value.index == 3 }
        p.previous(); until("previous") { p.state.value.index == 2 }
        assertEquals(1L to 3L, keys())
        until("heard") { !p.state.value.buffering }
        p.seekTo((p.state.value.durationMs - 300).coerceAtLeast(0))
        until("the next by itself") { p.state.value.index == 3 }
        assertEquals("nobody picked it", 1L to 3L, keys())
        p.playQueue(list, 0)
        until("again") { p.state.value.index == 0 }
        assertEquals(2L to 3L, keys())
    }

    /** On the real player every queue started is a new listen, also of the very song that plays. */
    @Test fun everyQueueStartedIsANewListen() = runBlocking {
        val sound = TestMedia.chirpWebm()
        val list = songs(3)
        val p = DesktopPlayer(PlayerTest.FileOpener(list.associate { it.id to sound }), NullOutput(paced = true), initialVolume = 0f, watch = false).also { closing += it }
        p.playQueue(list, 1)
        until("playing") { p.state.value.playing && !p.state.value.buffering && p.state.value.current != null }
        val key = p.state.value.playKey
        assertNull(live(p, startMs = 8_000).takeOver(HandoffSnapshot(list, 1, 9_000, playing = true), "Pixel"))
        assertEquals(key + 1, p.state.value.playKey)
        assertTrue("${p.positionNow()}", p.positionNow() >= 8_900)
        assertEquals(emptyList<Int>(), p.ahead(0))
        assertEquals("a player without an order of its own", emptyList<Int>(), FakePlayer().apply { playQueue(list, 0) }.ahead(-1))
    }

    /** Five times a second the place moves: no news. A seek, a stall, a pause, a volume, the next song: each is, once. */
    @Test fun onlyRealChangesWakeAWatch() = runBlocking {
        val time = java.util.concurrent.atomic.AtomicLong(50_000)
        val p = ByHand(PlayerState(queue = songs(3), index = 0, playing = true, durationMs = 200_000, positionMs = 1_000))
        val woken = java.util.concurrent.atomic.AtomicInteger()
        val live = DesktopLive(p, handoff(p), scope, clock = time::get)
        val job = scope.async(Dispatchers.Unconfined) { live.changes.collect { woken.incrementAndGet() } }
        until("the first") { woken.get() == 1 }
        fun tick(ms: Long, change: (PlayerState) -> PlayerState = { it.copy(positionMs = it.positionMs + ms) }) { time.addAndGet(ms); p.state.value = change(p.state.value) }
        repeat(300) { tick(200) }
        assertEquals("a minute of playing", 1, woken.get())
        fun news(what: String, n: Int, act: () -> Unit) { val before = woken.get(); act(); assertEquals(what, before + n, woken.get()) }
        news("a seek", 1) { tick(200) { it.copy(positionMs = 120_000) }; repeat(20) { tick(200) } }
        news("loading, and over", 2) { tick(200) { it.copy(buffering = true) }; repeat(20) { time.addAndGet(200) }; tick(200) { it.copy(buffering = false) }; repeat(20) { tick(200) } }
        news("standing still without a word", 1) { repeat(8) { tick(200) { it.copy(positionMs = it.positionMs + 1) } } }
        news("a volume", 1) { tick(200) { it.copy(volume = 0.3f, positionMs = it.positionMs + 200) } }
        news("a pause", 1) { tick(200) { it.copy(playing = false) } }
        news("the next song", 1) { tick(200) { it.copy(index = 1, positionMs = 0, playKey = 1) } }
        news("a song added", 1) { tick(200) { it.copy(queue = it.queue + Song("added-00001", "Added")) } }
        job.cancel()
    }

    /** Taking over is done when it's heard, not when it's asked for; a song that never starts is a no. */
    @Test fun takenOverOnlyOnceHeard() = runBlocking {
        val state = MutableStateFlow(PlayerState())
        val p = object : PlayerController by FakePlayer() {
            override val state = state
            override fun playQueue(songs: List<Song>, startIndex: Int, startMs: Long) {
                state.value = PlayerState(queue = songs, index = startIndex, playing = true, buffering = true, positionMs = startMs, playKey = state.value.playKey + 1, queueKey = state.value.queueKey + 1)
            }
        }
        val s = HandoffSnapshot(songs(3), 1, 5_000, playing = true)
        val live = live(p, startMs = 600)
        assertEquals("never started", "", live.takeOver(s, "Pixel"))
        val r = scope.async { live(p, startMs = 5_000).takeOver(s, "Pixel") }
        delay(300)
        assertFalse("still loading", r.isCompleted)
        state.value = state.value.copy(buffering = false)
        assertNull(r.await())
    }
}
