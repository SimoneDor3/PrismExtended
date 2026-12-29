package desktop.connect

import com.prism.music.R
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.playback.together.PartyLink
import com.prism.music.playback.together.PartyPlan
import com.prism.music.playback.together.PlanPace
import com.prism.music.tr
import desktop.player.PlayerState
import desktop.player.QueueStore
import desktop.player.RepeatMode
import desktop.ui.debug.FakePlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * A party by link on the computer (1.9.1, #423): the real [DesktopTogether] with the fake player (no sound) running by this
 * computer's clock, and a party's clock the test sets. (The clock's own rules are in PlanGuestTest, the link's in PartyLinkTest.)
 */
class PartyByLinkDesktopTest {
    private fun song(ch: Char, title: String, seconds: Int = 200) =
        Song(ch.toString().repeat(10) + "A", title, listOf(ArtistRef("Test Artist")), durationSec = seconds)
    private val songs = listOf(song('a', "First made-up song"), song('b', "Second made-up song"), song('c', "Third made-up song"))
    private val own = listOf(song('x', "My own song"), song('y', "My other song"), song('z', "My last song"))
    private val dir: File = Files.createTempDirectory("prism-party-link").toFile()
    private val closing = ArrayList<AutoCloseable>()
    private val scope = CoroutineScope(Dispatchers.IO)
    private val player = FakePlayer(PlayerState(queue = own, index = 1, playing = true, positionMs = 42_000, durationMs = 200_000, volume = 0f, repeat = RepeatMode.ALL), System::nanoTime)

    /** The party's clock: this computer's, from a set moment, and set by the test. */
    private val t0 = System.nanoTime()
    @Volatile private var shift = 0L
    private val base = 1_800_000_000_000L
    private fun clock() = base + shift + (System.nanoTime() - t0) / 1_000_000

    private fun together(player: desktop.player.PlayerController = this.player, known: List<Song> = songs) = DesktopTogether(
        player, { "Sam" }, home = { NetworkCard.Home(InetAddress.getLoopbackAddress() as Inet4Address, 8) }, allowLoopback = true, port = 0,
        partyClock = ::clock, songDetails = { ids -> known.filter { it.id in ids } }, keptIn = dir,
    ).also { closing += it }

    @After fun tearDown() { closing.reversed().forEach { runCatching { it.close() } }; scope.cancel(); dir.deleteRecursively() }

    private fun soon(what: String, detail: () -> Any? = { "" }, ok: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!ok()) { check(System.nanoTime() < until) { "timed out waiting for $what: ${detail()}" }; Thread.sleep(5) }
    }
    private fun party(startsIn: Long, of: List<Song> = songs): PartyPlan = PartyLink.pick(of).plan(clock() + startsIn)
    private fun at(t: DesktopTogether) = t.state.value as TogetherState.ByLink
    private fun joined(t: DesktopTogether, plan: PartyPlan) {
        t.joinByLink(plan)
        soon("playing along", { t.state.value }) { at(t).pace == PlanPace.TOGETHER }
    }
    private fun playing() = player.state.value.current?.id

    @Test fun whoComesLateHearsTheClocksSongAndLeavingBringsTheirQueueBack() {
        val t = together()
        val plan = party(-250_000)
        joined(t, plan)
        assertEquals("the second song, 50 seconds in", songs[1].id, playing())
        assertTrue("${player.positionNow()}", abs(player.positionNow() - (clock() - plan.startMs - 200_000)) < 1_500)
        assertEquals("its name is known", "Second made-up song", player.state.value.current!!.title)
        assertTrue("as a session plays: 1x, no blends", player.party && player.partyGuest)
        assertTrue(t.holdsQueue)

        t.leave()
        soon("the queue") { !t.holdsQueue }
        assertEquals("their own queue", own.map { it.id }, player.state.value.queue.map { it.id })
        assertEquals(own[1].id, playing())
        assertTrue("where it was: ${player.positionNow()}", player.positionNow() in 42_000..60_000)
        assertFalse("paused: nobody asked for it to play", player.state.value.playing)
        assertEquals(RepeatMode.ALL, player.state.value.repeat)
        assertFalse(player.party)
        assertFalse(t.holdsQueue)
        assertEquals(TogetherState.Idle, t.state.value)
    }

    @Test fun beforeTheStartTheirMusicPlaysOnAndThePartyStartsByItself() {
        val t = together()
        t.joinByLink(party(60_000))
        soon("the wait") { at(t).pace == PlanPace.WAITING && at(t).songs.isNotEmpty() }
        assertEquals("their own music goes on", own[1].id, playing())
        assertTrue(player.state.value.playing && !player.party && !t.holdsQueue)
        assertTrue(player.playQueueCalls.isEmpty())
        shift += 59_500
        t.lookAtParty()
        soon("the start") { at(t).pace == PlanPace.TOGETHER && playing() == songs[0].id }
        assertTrue("from the song's start: ${player.seeks}", player.positionNow() < 5_000)
    }

    @Test fun aLinkThatIsOpenedPlaysNothingAndKeepsTheQueue() {
        val t = together()
        t.opened.value = PartyLink.findIn("Look! " + PartyLink.of(party(-1_000)), clock())
        assertEquals(3, t.opened.value!!.plan!!.songs.size)
        Thread.sleep(300)
        assertEquals(TogetherState.Idle, t.state.value)
        assertTrue(player.playQueueCalls.isEmpty() && playing() == own[1].id)
    }

    @Test fun whoPausesHasLeftUntilTheyCatchUp() {
        val t = together()
        joined(t, party(-20_000))
        // (Past the first moments after a load, when nothing here is taken for the listener's.)
        Thread.sleep(1_600)
        player.pause()
        soon("left") { at(t).pace == PlanPace.LEFT }
        assertFalse("their own settings meanwhile", player.party)
        Thread.sleep(1_200)
        assertFalse("nothing plays by itself", player.state.value.playing)
        t.catchUp()
        soon("along again", { t.state.value }) { at(t).pace == PlanPace.TOGETHER && player.state.value.playing }
        assertTrue(abs(player.positionNow() - (clock() - at(t).plan.startMs)) < 1_500)
        t.leave()
        soon("still their own queue from before") { playing() == own[1].id }
    }

    @Test fun neverTwoSessionsAtOnce() {
        val t = together()
        assertTrue(t.host())
        val port = (t.state.value as TogetherState.Hosting).port
        t.joinByLink(party(60_000))
        assertTrue(t.state.value is TogetherState.ByLink)
        soon("the session's door is closed") { runCatching { java.net.Socket("127.0.0.1", port).close() }.isFailure }
        assertFalse("no session while at a party", t.host())
        assertTrue(t.state.value is TogetherState.ByLink)
        // Another link takes the first one's place.
        val other = party(120_000, songs.reversed())
        t.joinByLink(other)
        assertEquals(other, at(t).plan)
    }

    @Test fun musicPutOnSinceIsLeftAlone() {
        val t = together()
        joined(t, party(-20_000))
        val others = listOf(song('q', "Something else"))
        Thread.sleep(1_600)
        player.playQueue(others)
        soon("left") { at(t).pace == PlanPace.LEFT }
        assertFalse("the queue is theirs again", t.holdsQueue)
        t.leave()
        assertEquals(others[0].id, playing())
        assertTrue("and plays on", player.state.value.playing)
    }

    @Test fun itEndsByItself() {
        val t = together()
        val news = CopyOnWriteArrayList<String>()
        scope.launch { t.events.collect { news += it } }
        joined(t, party(-590_000))
        assertEquals(songs[2].id, playing())
        shift += 12_000
        t.lookAtParty()
        soon("the end") { t.state.value == TogetherState.Idle }
        soon("their queue") { playing() == own[1].id && !player.state.value.playing }
        soon("said", { news }) { tr(R.string.party_link_over) in news }
        assertNull("nothing kept", com.prism.music.playback.together.PartyByLink.Kept(dir).party(clock()))
    }

    @Test fun aSongThatWontPlayIsWaitedOutAndTheNextIsOnTime() {
        val short = listOf(song('a', "First", 4), song('e', "Not here", 5), song('c', "Third", 60))
        player.refuses = setOf(short[1].id)
        val t = together(known = short)
        t.joinByLink(party(-500, short))
        soon("the first") { playing() == short[0].id }
        soon("the one that won't play") { at(t).pace == PlanPace.WONT_PLAY }
        soon("the third, on time", { "${t.state.value} ${player.state.value}" }) { playing() == short[2].id && at(t).pace == PlanPace.TOGETHER }
        assertTrue(abs(player.positionNow() - (clock() - at(t).plan.startMs - 9_000)) < 1_500)
    }

    @Test fun prismClosedAtAPartyComesBackToItWithoutPlaying() {
        val file = File(dir, "queue.json")
        val t = together()
        val store = QueueStore(file, debounceMs = 1, isGuest = { t.holdsQueue })
        assertTrue(store.saveNow(player.keep()))
        store.watch(player, scope)
        joined(t, party(-20_000))
        Thread.sleep(200)
        t.close()
        store.close()
        assertEquals("the saved queue is still the listener's", own.map { it.id }, QueueStore(file).load()!!.songs.map { it.id })

        val later = FakePlayer(PlayerState(queue = own, index = 1, playing = false, positionMs = 42_000, durationMs = 200_000, volume = 0f), System::nanoTime)
        val t2 = together(later)
        t2.resumeParty()
        assertEquals(PlanPace.LEFT, at(t2).pace)
        Thread.sleep(1_500)
        assertFalse("nothing plays before a click", later.state.value.playing)
        assertEquals(own[1].id, later.state.value.current?.id)
        t2.catchUp()
        soon("along") { at(t2).pace == PlanPace.TOGETHER && later.state.value.current?.id == songs[0].id }
        t2.leave()
        soon("their queue") { later.state.value.current?.id == own[1].id }
        val t3 = together(later)
        t3.resumeParty()
        assertEquals("left for good", TogetherState.Idle, t3.state.value)
    }

    @Test fun prismClosedBeforeTheStartWaitsOn() {
        val t = together()
        t.joinByLink(party(60_000))
        t.close()
        val later = FakePlayer(PlayerState(volume = 0f), System::nanoTime)
        val t2 = together(later)
        t2.resumeParty()
        assertEquals(PlanPace.WAITING, at(t2).pace)
        shift += 59_800
        t2.lookAtParty()
        soon("the start") { later.state.value.current?.id == songs[0].id }
    }

    @Test fun aPartyThatIsOverCanStillBePlayed() {
        val t = together()
        t.playSongsOf(party(-9_000_000))
        soon("its songs") { playing() == songs[0].id && player.state.value.queue.map { it.title } == songs.map { it.title } }
        assertEquals(TogetherState.Idle, t.state.value)
    }

    /** The real player carries things out a moment later: the queue of before two parties in a row is still the listener's. */
    @Test fun aSecondPartyKeepsTheQueueFromBeforeTheFirst() {
        val real = desktop.player.DesktopPlayer(
            object : desktop.player.TrackOpener {
                override fun open(song: Song, startMs: Long, key: Long): desktop.player.Track = throw java.io.IOException("nothing to play here")
                override fun forget(song: Song, refused: Boolean, unavailable: Boolean) {}
            },
            desktop.player.NullOutput(paced = true, bufferFrames = 4800, speed = 1.0), initialVolume = 0f, watch = false,
        ).also { closing += it }
        real.playQueue(own, 1)
        soon("their queue") { real.state.value.current?.id == own[1].id }
        val t = together(real)
        fun ids() = real.state.value.queue.map { it.id }
        for (round in 1..5) {
            t.joinByLink(party(-10_000))
            soon("the first party") { ids() == songs.map { it.id } }
            // Something else keeps the player's thread busy as the first is left for the second.
            Thread { real.callOnPlayer { Thread.sleep(150) } }.start()
            Thread.sleep(20)
            t.joinByLink(party(-10_000, songs.reversed()))
            soon("the second party") { ids() == songs.reversed().map { it.id } }
            assertTrue("the saved queue stays the listener's", t.holdsQueue)
            t.leave()
            soon("their queue, round $round", { ids() }) { ids() == own.map { it.id } && !t.holdsQueue }
        }
    }

    /** What is kept is never older than what is said to be on: a party joined the moment the queue is back would keep the last one's songs. */
    @Test fun theQueueToKeepIsThereAsSoonAsItIsSaidToBe() {
        val real = desktop.player.DesktopPlayer(
            object : desktop.player.TrackOpener {
                override fun open(song: Song, startMs: Long, key: Long): desktop.player.Track = throw java.io.IOException("nothing to play here")
                override fun forget(song: Song, refused: Boolean, unavailable: Boolean) {}
            },
            desktop.player.NullOutput(paced = true, bufferFrames = 4800, speed = 1.0), initialVolume = 0f, watch = false,
        ).also { closing += it }
        val kept = java.util.concurrent.CopyOnWriteArrayList<Pair<List<String>, List<String>>>()
        // (Unconfined: looked at in the very moment the state changes.)
        scope.launch(Dispatchers.Unconfined) { real.state.collect { s -> kept += s.queue.map { it.id } to real.keep()?.songs.orEmpty().map { it.id } } }
        real.playQueue(own, 1)
        soon("their queue") { real.state.value.current?.id == own[1].id }
        real.partyLoad(songs, 0, false)
        soon("the party's") { real.state.value.queue.size == songs.size && real.state.value.current?.id == songs[0].id }
        real.callOnPlayer {}
        assertTrue("some were looked at", kept.size >= 2)
        for ((said, there) in kept) assertEquals(said, there)
    }

    /** Left in the very moment the party's songs are being loaded: the load is not the last word. */
    @Test fun leavingWhileItLoadsStillBringsTheirQueueBack() {
        val loading = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
        val slow = object : desktop.player.PlayerController by player {
            override fun partyLoad(songs: List<Song>, startMs: Long, play: Boolean) { loading.countDown(); go.await(); player.partyLoad(songs, startMs, play) }
        }
        val t = together(slow)
        t.joinByLink(party(-10_000))
        assertTrue(loading.await(60, java.util.concurrent.TimeUnit.SECONDS))
        t.leave()
        go.countDown()
        soon("their queue", { player.state.value }) { !t.holdsQueue && playing() == own[1].id && !player.state.value.playing }
        Thread.sleep(300)
        assertEquals(own.map { it.id }, player.state.value.queue.map { it.id })
    }

    @Test fun whoHadNothingOnHasNothingOnAgain() {
        val empty = FakePlayer(PlayerState(volume = 0f, repeat = RepeatMode.ALL), System::nanoTime)
        val file = File(dir, "queue.json")
        val t = together(empty)
        val store = QueueStore(file, debounceMs = 1, isGuest = { t.holdsQueue }).also { closing += it }
        store.watch(empty, scope)
        t.joinByLink(party(-10_000))
        soon("the party") { empty.state.value.current?.id == songs[0].id }
        t.leave()
        soon("nothing") { empty.state.value.queue.isEmpty() && !t.holdsQueue }
        assertEquals(RepeatMode.ALL, empty.state.value.repeat)
        Thread.sleep(200)
        assertNull("nor saved", QueueStore(file).load())
    }
}
