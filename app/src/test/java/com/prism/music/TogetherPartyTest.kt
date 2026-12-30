package com.prism.music

import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.playback.together.Link
import com.prism.music.playback.together.Msg
import com.prism.music.playback.together.PartyDoor
import com.prism.music.playback.together.PartyNote
import com.prism.music.playback.together.PartyStep
import com.prism.music.playback.together.Together
import com.prism.music.playback.together.TogetherState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Listen together on the phone (1.9.1 N6), the real [Together] against another device played by the test over a socket on
 * this computer: version 2 with a new Prism, and version 1, message for message, with a Prism 1.9.0 on either side.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TogetherPartyTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer
    private lateinit var together: Together
    private val closing = ArrayList<AutoCloseable>()
    private val local = InetAddress.getLoopbackAddress()

    private fun song(ch: Char, title: String) = Song(ch.toString().repeat(11), title, listOf(ArtistRef("Made-up Artist")), durationSec = 200)
    private val a = song('a', "First made-up song")
    private val b = song('b', "Second made-up song")
    private val d = song('d', "Added made-up song")

    @Before fun setUp() {
        player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
        together = Together(app, c)
        together.openServer = { ServerSocket(0, 5, local) }
    }

    @After fun tearDown() {
        together.leave()
        closing.reversed().forEach { runCatching { it.close() } }
        idle()
        c.player.testPlayer = null
        player.release()
        c.player.partySpeed = null
        c.queue.followingHost = false
        c.queue.partySource = null
        java.io.File(app.filesDir, "queue.json").delete()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))

    /** Until [ok]; the main thread's work runs meanwhile. The limit is only for a test that would hang. */
    private fun soon(what: String, ok: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!ok()) { check(System.nanoTime() < until) { "timed out waiting for $what" }; idle(); Thread.sleep(2) }
    }

    /** Another device's end of a connection, everything it was sent kept. */
    private inner class Other(socket: Socket) {
        val link = Link(socket)
        val got = CopyOnWriteArrayList<Msg>()
        @Volatile var closed = false
        init {
            closing += link
            Thread { while (true) got += link.read() ?: break; closed = true }.apply { isDaemon = true }.start()
        }
        inline fun <reified T : Msg> last(): T? = got.filterIsInstance<T>().lastOrNull()
        inline fun <reified T : Msg> count(): Int = got.filterIsInstance<T>().size
    }

    private fun hosting(): TogetherState.Hosting {
        c.player.playQueue(listOf(a, b), 0, QueueSource(QueueKind.LIBRARY, "Songs"))
        c.player.refreshForTest()
        together.host()
        soon("the session") { together.state.value is TogetherState.Hosting }
        return together.state.value as TogetherState.Hosting
    }

    private fun guest(hello: Msg.Hello): Other =
        Other(Socket(local, (together.state.value as TogetherState.Hosting).port)).also { it.link.send(hello) }

    // ------------------------------------------------------------ this phone hosts

    @Test fun aGuestOnPrism190IsServedAsBefore() {
        val h = hosting()
        val old = guest(Msg.Hello("Pixel", h.code))
        soon("in") { old.got.isNotEmpty() }
        assertEquals("what 1.9.0 is told, to the letter", Msg.Welcome((old.got[0] as Msg.Welcome).hostName), old.got[0])
        soon("what's playing") { old.last<Msg.State>() != null }
        assertEquals(listOf(a.id, b.id), old.last<Msg.State>()!!.songs.map { it.id })
        assertEquals(listOf("Pixel"), old.last<Msg.State>()!!.guests)
        old.link.send(Msg.Ping(5))
        soon("the time") { old.last<Msg.Pong>() != null }
        assertEquals(5L, old.last<Msg.Pong>()!!.t0)
        val states = old.count<Msg.State>()
        soon("another by itself, as ever") { old.count<Msg.State>() > states }
        assertTrue("nothing it doesn't know: ${old.got}", old.got.all { it is Msg.Welcome || it is Msg.State || it is Msg.Pong })
        val person = (together.state.value as TogetherState.Hosting).people.last()
        assertEquals("Pixel", person.name)
        assertEquals(PartyNote.ROUGH.wire, person.note)
    }

    @Test fun aNewGuestGetsThePartyClockAndTheSchedule() {
        val h = hosting()
        val g = guest(Msg.Hello("Sam", h.code, speaks = Msg.VERSION, device = "x"))
        soon("the schedule") { g.last<Msg.Schedule>() != null && g.last<Msg.People>() != null }
        val w = g.got[0] as Msg.Welcome
        assertEquals(2, w.version)
        assertTrue(w.party.isNotEmpty())
        assertTrue("the song's details come before its schedule", g.got.indexOfFirst { it is Msg.State } < g.got.indexOfFirst { it is Msg.Schedule })
        assertEquals(a.id, g.last<Msg.Schedule>()!!.song)
        g.link.send(Msg.Ping2(7))
        soon("the party clock") { g.last<Msg.Pong2>() != null }
        val p = g.last<Msg.Pong2>()!!
        assertEquals(7L, p.t0)
        assertTrue("from the session's start on, not since the phone was", p.t1 in 0..p.t2 && p.t2 < 3_600_000_000_000L)

        // Pausing is a new schedule; nothing more is sent while it stays paused.
        c.player.setPlaying(false)
        soon("paused") { g.last<Msg.Schedule>()?.let { !it.playing && !it.loading } == true }
        val rev = g.last<Msg.Schedule>()!!.rev
        c.player.next(); c.player.refreshForTest()
        soon("the next song") { g.last<Msg.Schedule>()!!.song == b.id }
        assertTrue(g.last<Msg.Schedule>()!!.rev > rev)

        // How it keeps up shows on the host and goes to everyone.
        val other = guest(Msg.Hello("Alex", h.code, speaks = 2, device = "y"))
        soon("both in") { (together.state.value as TogetherState.Hosting).guests.size == 2 }
        g.link.send(Msg.Step(PartyStep.IN_STEP.wire))
        soon("in step, for everyone") { other.last<Msg.People>()?.people?.any { it.name == "Sam" && it.step == PartyStep.IN_STEP.wire } == true }
        assertEquals(0, other.last<Msg.People>()!!.people.first().id)
        assertTrue((together.state.value as TogetherState.Hosting).people.any { it.name == "Sam" && it.step == PartyStep.IN_STEP.wire })
    }

    @Test fun whoAddedWhatIsSaid() {
        val h = hosting()
        val g = guest(Msg.Hello("Sam", h.code, speaks = 2, device = "x"))
        soon("in") { g.last<Msg.State>() != null }
        g.link.send(Msg.Add(d, next = true))
        soon("added") { g.last<Msg.State>()!!.songs.getOrNull(1)?.id == d.id.also { c.player.refreshForTest() } }
        assertEquals(mapOf(d.id to "Sam"), g.last<Msg.State>()!!.addedBy)
        assertEquals("Sam", (together.state.value as TogetherState.Hosting).addedBy[d.id])
        // Far more than anyone taps: the rest is left out.
        repeat(300) { g.link.send(Msg.Add(d, next = false)) }
        g.link.send(Msg.Ping2(1))
        soon("all read") { g.last<Msg.Pong2>() != null }
        soon("the queue settles") { c.player.refreshForTest(); c.player.queue.value.size > 5 }
        assertTrue("${c.player.queue.value.size} songs", c.player.queue.value.size <= 3 + 60 + 60)
    }

    @Test fun aGuestThatComesBackHasItsPlaceAgain() {
        val h = hosting()
        val g = guest(Msg.Hello("Sam", h.code, speaks = 2, device = "x"))
        soon("in") { (together.state.value as TogetherState.Hosting).guests == listOf("Sam") }
        val again = guest(Msg.Hello("Sam", h.code, speaks = 2, device = "x"))
        soon("the first connection let go") { g.closed }
        soon("in again") { again.last<Msg.Schedule>() != null }
        assertEquals(listOf("Sam"), (together.state.value as TogetherState.Hosting).guests)
        assertEquals("the same party", (g.got[0] as Msg.Welcome).party, (again.got[0] as Msg.Welcome).party)
    }

    @Test fun aNewerPrismThanThisIsToldSo() {
        val h = hosting()
        val g = guest(Msg.Hello("Sam", h.code, version = Msg.VERSION + 1))
        soon("an answer") { g.got.isNotEmpty() }
        assertTrue(g.got[0] is Msg.Denied)
        // One that also speaks version 1 is fine, at our own version.
        val fine = guest(Msg.Hello("Alex", h.code, speaks = 9))
        soon("in") { fine.got.isNotEmpty() }
        assertEquals(Msg.VERSION, (fine.got[0] as Msg.Welcome).version)
    }

    /** The speed the listener picked isn't used in a session, and is there again after it. */
    @Test fun hostingPlaysAtTheSessionsSpeed() {
        assertNull(c.player.partySpeed)
        c.player.setMusicSpeed(1.5f)
        hosting()
        soon("the session's speed") { c.player.partySpeed == 1f }
        assertEquals("the pick stays", 1.5f, c.player.musicSpeed.value)
        together.leave()
        soon("the listener's again") { c.player.partySpeed == null }
        assertEquals(1.5f, c.player.musicSpeed.value)
        c.player.setMusicSpeed(1f)
    }

    // ------------------------------------------------------------ this phone is a guest

    /** A host as the test plays it: [answer] is what it says to a hello. */
    private fun hostedBy(answer: (Msg.Hello) -> Msg): Pair<ServerSocket, CopyOnWriteArrayList<Other>> {
        val server = ServerSocket(0, 5, local)
        closing += server
        val conns = CopyOnWriteArrayList<Other>()
        Thread {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                val o = Other(s)
                while (o.got.isEmpty() && !o.closed) Thread.sleep(1)
                o.link.send(answer(o.got[0] as Msg.Hello))
                conns += o
            }
        }.apply { isDaemon = true }.start()
        return server to conns
    }

    private fun join(server: ServerSocket): String? {
        val job = CoroutineScope(Dispatchers.IO).async { together.join("127.0.0.1", server.localPort, "1234", "Sam") }
        soon("the answer") { job.isCompleted }
        return runBlocking { job.await() }
    }

    private fun guestState() = together.state.value as TogetherState.Guest

    @Test fun aHostOnPrism190IsFollowedAsBefore() {
        // (1.9.0 lets in version 1 and nothing else.)
        val (server, conns) = hostedBy { if (it.version == 1) Msg.Welcome("Sam") else Msg.Denied("no") }
        assertNull(join(server))
        soon("connected") { conns.isNotEmpty() }
        val host = conns[0]
        assertTrue(guestState().older)
        soon("a version 1 ping") { host.last<Msg.Ping>() != null }
        host.link.send(Msg.Pong(host.last<Msg.Ping>()!!.t0, 1_000))
        host.link.send(Msg.State(listOf(a, b), 12_000, playing = false, sentAt = 1_000))
        soon("the host's song") { player.currentMediaItem?.mediaId == a.id }
        assertFalse(player.playWhenReady)
        host.link.send(Msg.State(listOf(b), 0, playing = true, sentAt = 1_000))
        soon("the next one, playing") { player.currentMediaItem?.mediaId == b.id && player.playWhenReady }
        assertTrue("version 1 only: ${host.got}", host.got.all { it is Msg.Hello || it is Msg.Ping })
        assertEquals(PartyNote.ROUGH, guestState().note)
    }

    private fun newHost(party: String = "p") = hostedBy { Msg.Welcome("Sam", 2, party, 3) }

    /** Answers the guest's questions as a host whose clock reads [ahead] ns more. */
    private fun answering(o: Other, ahead: Long = 5_000_000_000_000L) {
        Thread {
            var done = 0
            while (!o.closed) {
                val asks = o.got.filterIsInstance<Msg.Ping2>()
                while (done < asks.size) { val q = asks[done++]; val t = q.t0 + ahead; o.link.send(Msg.Pong2(q.t0, t, t)) }
                Thread.sleep(1)
            }
        }.apply { isDaemon = true }.start()
    }

    @Test fun aNewHostsScheduleIsFollowed() {
        val (server, conns) = newHost()
        assertNull(join(server))
        soon("connected") { conns.isNotEmpty() }
        val host = conns[0]
        answering(host)
        host.link.send(Msg.State(listOf(a, b), 0, playing = false, sentAt = 0, addedBy = mapOf(b.id to "Jo", "not here" to "x")))
        host.link.send(Msg.Schedule(1, a.id, 30_000.0, 5_000_000_000_000L, playing = false))
        soon("the song, paused where it is") { player.currentMediaItem?.mediaId == a.id && !player.playWhenReady && player.currentPosition in 29_900..30_100 }
        soon("in step, and told the host so") { host.last<Msg.Step>()?.step == PartyStep.IN_STEP.wire }
        assertEquals(PartyStep.IN_STEP, guestState().step)
        assertEquals(mapOf(b.id to "Jo"), guestState().now!!.addedBy)
        assertEquals(1f, c.player.partySpeed)
        assertFalse(guestState().older)
        // The questions come often at first.
        assertTrue(host.count<Msg.Ping2>() >= 5)

        // Another song; an older schedule after it changes nothing; one that can't be true neither.
        host.link.send(Msg.State(listOf(b), 0, playing = true, sentAt = 0))
        host.link.send(Msg.Schedule(5, b.id, 1_000.0, 5_000_000_000_000L, playing = false))
        host.link.send(Msg.Schedule(4, a.id, 1_000.0, 5_000_000_000_000L, playing = false))
        host.link.send(Msg.Schedule(6, a.id, 1e300, Long.MIN_VALUE, playing = true))
        soon("the second song") { player.currentMediaItem?.mediaId == b.id }
        repeat(30) { idle(); Thread.sleep(5) }
        assertEquals(b.id, player.currentMediaItem?.mediaId)

        // Only adding songs: the host hears of it, the music here is the listener's.
        together.setListenHere(false)
        soon("told") { host.last<Msg.Step>()?.note == PartyNote.ADDING.wire }
        soon("the listener's own speed") { c.player.partySpeed == null }
        assertFalse(c.queue.followingHost)
        together.setListenHere(true)
        soon("along again") { c.player.partySpeed == 1f && c.queue.followingHost }

        host.link.send(Msg.Bye("over"))
        soon("over") { together.state.value == TogetherState.Idle }
        soon("everything back") { c.player.partySpeed == null && !c.queue.followingHost }
    }

    @Test fun aDroppedConnectionIsLookedForAndTheMusicStays() {
        val (server, conns) = newHost()
        assertNull(join(server))
        soon("connected") { conns.isNotEmpty() }
        answering(conns[0])
        conns[0].link.send(Msg.State(listOf(a), 0, playing = false, sentAt = 0))
        conns[0].link.send(Msg.Schedule(1, a.id, 30_000.0, 0, playing = false))
        soon("the song") { player.currentMediaItem?.mediaId == a.id }
        conns[0].link.close()
        soon("it says it's looking") { (together.state.value as? TogetherState.Guest)?.note == PartyNote.LOOKING }
        assertEquals(a.id, player.currentMediaItem?.mediaId)
        soon("back") { conns.size == 2 }
        answering(conns[1])
        soon("in step again, and says so to the new connection") { conns[1].last<Msg.Step>()?.step == PartyStep.IN_STEP.wire }
        assertNotEquals(PartyNote.LOOKING, guestState().note)
        assertNotNull(c.player.partySpeed)
    }

    /** The host's Prism was restarted: another code, so no. It ends with a message instead of trying on. */
    @Test fun aHostThatSaysNoEndsIt() {
        var n = 0
        val (server, conns) = hostedBy { if (n++ == 0) Msg.Welcome("Sam", 2, "p", 1) else Msg.Denied("That code doesn't match") }
        val said = CopyOnWriteArrayList<String>()
        val listening = CoroutineScope(Dispatchers.Unconfined)
        listening.async { together.events.collect { said += it } }
        assertNull(join(server))
        soon("connected") { conns.isNotEmpty() }
        conns[0].link.close()
        soon("the end") { together.state.value == TogetherState.Idle }
        assertTrue("$said", said.contains(tr(R.string.lost_the_connection_to, "Sam")))
        assertFalse(c.queue.followingHost)
    }

    // ------------------------------------------------------------ the guest's own queue (hands on, 21 Dec 2026: it never came back)

    private val x = song('x', "The guest's first song")
    private val y = song('y', "The guest's second song")
    private fun titles() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }

    /**
     * In the session of a host with [a] and [b]; [own]: the guest had [x] and [y] on, 40 s into the second. (Playing with an
     * [older] one only: in step, a guest starts once it could sound, and nothing sounds here.)
     */
    private fun along(own: Boolean, older: Boolean = false, again: (Int) -> Boolean = { true }): Other {
        java.io.File(app.filesDir, "queue.json").delete()
        if (own) {
            c.player.playQueue(listOf(x, y), 1, QueueSource(QueueKind.LIBRARY, "Songs"))
            player.seekTo(1, 40_000)
            c.player.refreshForTest()
        }
        var n = 0
        val (server, conns) = hostedBy { h -> if (older && h.version != 1) Msg.Denied("no") else if (again(n++)) (if (older) Msg.Welcome("Sam") else Msg.Welcome("Sam", 2, "p", 3)) else Msg.Denied("no") }
        assertNull(join(server))
        soon("connected") { conns.isNotEmpty() }
        val host = conns.last()
        if (older) {
            soon("a ping") { host.last<Msg.Ping>() != null }
            host.link.send(Msg.Pong(host.last<Msg.Ping>()!!.t0, 1_000))
        } else answering(host)
        host.link.send(Msg.State(listOf(a, b), 0, playing = older, sentAt = 1_000))
        if (!older) host.link.send(Msg.Schedule(1, a.id, 30_000.0, 5_000_000_000_000L, playing = false))
        soon("the host's songs") { titles() == listOf(a.id, b.id) && player.playWhenReady == older }
        c.player.refreshForTest()
        return host
    }

    private fun assertOwnQueueBack() {
        soon("their own queue") { titles() == listOf(x.id, y.id) }
        assertEquals("where it was", y.id, player.currentMediaItem?.mediaId)
        assertTrue("at ${player.currentPosition}", player.currentPosition in 39_000..41_000)
        assertFalse("paused", player.playWhenReady)
        assertEquals(QueueSource(QueueKind.LIBRARY, "Songs"), c.queue.source.value)
        soon("saved as theirs again") { c.queue.partySource == null }
    }

    @Test fun leavingBringsTheGuestsOwnQueueBack() {
        along(own = true)
        together.leave()
        assertOwnQueueBack()
        assertNull("they left themselves", together.lastNews.value)
    }

    @Test fun soDoesTheHostEndingIt() {
        val host = along(own = true)
        // Another song of the host's: their own queue is still the one kept.
        host.link.send(Msg.State(listOf(d, a), 0, playing = false, sentAt = 0))
        host.link.send(Msg.Schedule(2, d.id, 0.0, 5_000_000_000_000L, playing = false))
        soon("the host's next pick") { titles() == listOf(d.id, a.id) }
        host.link.send(Msg.Bye("over"))
        assertOwnQueueBack()
        assertEquals("the page says why", tr(R.string.ended_the_session, "Sam"), together.lastNews.value)
        together.host()
        assertNull("not once another starts", together.lastNews.value)
    }

    @Test fun withAHostOnPrism190Too() {
        along(own = true, older = true)
        together.leave()
        assertOwnQueueBack()
    }

    @Test fun aGuestWithNoQueueOfTheirOwnKeepsWhatPlays() {
        along(own = false, older = true)
        together.leave()
        soon("theirs now") { c.queue.partySource == null }
        repeat(20) { idle(); Thread.sleep(2) }
        assertEquals(listOf(a.id, b.id), titles())
        assertTrue("and it plays on", player.playWhenReady)
    }

    @Test fun somethingTheyPutOnMeanwhileStays() {
        along(own = true)
        c.player.playQueue(listOf(d), 0, QueueSource(QueueKind.LIBRARY, "Another"))
        soon("their pick") { titles() == listOf(d.id) }
        together.leave()
        soon("theirs") { c.queue.partySource == null }
        repeat(20) { idle(); Thread.sleep(2) }
        assertEquals(listOf(d.id), titles())
    }

    /** The host is gone for good: the music isn't cut off, and the page offers the listener's own queue. */
    @Test fun aHostThatIsGoneLeavesTheMusicAndTheQueueIsOffered() {
        val host = along(own = true, older = true, again = { it == 0 })
        host.link.close()
        soon("the end") { together.state.value == TogetherState.Idle }
        repeat(20) { idle(); Thread.sleep(2) }
        assertEquals("what plays goes on", listOf(a.id, b.id), titles())
        assertTrue(player.playWhenReady)
        assertEquals(tr(R.string.lost_the_connection_to, "Sam"), together.lastNews.value)
        assertTrue(c.queue.partyHolds)
        soon("offered") { together.ownWaits.value }
        // Hosting in between: still offered after it.
        together.host()
        soon("the session") { together.state.value is TogetherState.Hosting }
        together.leave()
        assertTrue(together.ownWaits.value && c.queue.partyHolds)
        // (Pressed twice, it is still done once.)
        together.bringQueueBack(); together.bringQueueBack()
        assertOwnQueueBack()
        assertFalse(together.ownWaits.value)
    }

    @Test fun aHostThatIsGoneAndNoQueueOfTheirOwn() {
        val host = along(own = false, older = true, again = { it == 0 })
        host.link.close()
        soon("the end") { together.state.value == TogetherState.Idle }
        soon("what plays is theirs, and saved as that") { c.queue.partySource == null }
        assertFalse("nothing to offer", together.ownWaits.value)
        assertEquals(listOf(a.id, b.id), titles())
    }

    /** Both had the same song on: nothing is loaded, only what follows changes. It is the host's queue all the same. */
    @Test fun theSameSongOnAlready() {
        java.io.File(app.filesDir, "queue.json").delete()
        c.player.playQueue(listOf(a, x, y), 0, QueueSource(QueueKind.LIBRARY, "Songs"))
        c.player.refreshForTest()
        val (server, conns) = hostedBy { if (it.version == 1) Msg.Welcome("Sam") else Msg.Denied("no") }
        assertNull(join(server))
        soon("a ping") { conns.lastOrNull()?.last<Msg.Ping>() != null }
        val host = conns.last()
        host.link.send(Msg.Pong(host.last<Msg.Ping>()!!.t0, 1_000))
        host.link.send(Msg.State(listOf(a, b), 0, playing = true, sentAt = 1_000))
        soon("the host's next song") { titles() == listOf(a.id, b.id) }
        assertTrue(c.queue.partyHolds)
        together.leave()
        soon("their own queue") { titles() == listOf(a.id, x.id, y.id) }
        assertFalse(player.playWhenReady)
    }

    // ------------------------------------------------------------ review round 2

    private fun hostingNow() = together.state.value as TogetherState.Hosting

    /** Review 1: leaving while the hello is still out: once the host does answer, nothing comes back of it. */
    @Test fun leavingWhileJoiningIsFinal() {
        val open = java.util.concurrent.atomic.AtomicBoolean(false)
        val asked = java.util.concurrent.atomic.AtomicBoolean(false)
        val (server, conns) = hostedBy { asked.set(true); while (!open.get()) Thread.sleep(5); Msg.Welcome("Sam", 2, "p", 1) }
        val job = CoroutineScope(Dispatchers.IO).async { together.join("127.0.0.1", server.localPort, "1234", "Sam") }
        soon("its hello there") { asked.get() && together.state.value is TogetherState.Joining }
        together.leave()
        open.set(true)
        soon("the answer") { job.isCompleted }
        assertNull("nothing to say: left", runBlocking { job.await() })
        soon("its connection closed") { conns.size == 1 && conns[0].closed }
        repeat(20) { idle(); Thread.sleep(5) }
        assertEquals(TogetherState.Idle, together.state.value)
        assertNull(c.player.partySpeed)
        assertFalse(c.queue.followingHost)
    }

    /** 1.9.1 audit B1: why a join failed is said on the page, which was gone while joining. */
    @Test fun aFailedJoinIsSaidAsNews() {
        val (server, _) = hostedBy { Msg.Denied("made-up reason") }
        val why = join(server)
        assertNotNull(why)
        assertEquals(TogetherState.Idle, together.state.value)
        assertEquals(why, together.lastNews.value)
    }

    /** Review 2: one session at a time: joining while hosting, or joining twice, is refused, and the first goes on. */
    @Test fun oneSessionAtATime() {
        hosting()
        val (server, conns) = newHost()
        assertEquals(tr(R.string.leave_this_session_first), join(server))
        assertTrue(together.state.value is TogetherState.Hosting)
        assertTrue("never asked", conns.isEmpty())
        together.leave()
        assertNull(join(server))
        together.host()
        assertEquals(tr(R.string.leave_this_session_first), join(server))
        repeat(20) { idle(); Thread.sleep(5) }
        assertTrue(together.state.value is TogetherState.Guest)
        assertEquals(1, conns.size)
    }

    /** Review 16: two of one name, or one with the host's, are told apart. */
    @Test fun sameNamesAreToldApart() {
        val h = hosting()
        for ((i, name) in listOf("Sam", "Sam", together.myName).withIndex()) {
            guest(Msg.Hello(name, h.code, speaks = 2, device = "d$i"))
            soon("in") { hostingNow().guests.size == i + 1 }
        }
        assertEquals(listOf("Sam", "Sam 2", "${together.myName.take(28)} 2"), hostingNow().guests)
    }

    /** Review 16: a song that's playing or coming up already stays whose it was. */
    @Test fun anAlreadyQueuedSongKeepsWhoAddedIt() {
        val h = hosting()
        val g = guest(Msg.Hello("Sam", h.code, speaks = 2, device = "x"))
        soon("in") { g.last<Msg.State>() != null }
        g.link.send(Msg.Add(b, next = false))
        g.link.send(Msg.Add(a, next = false))
        g.link.send(Msg.Add(d, next = false))
        soon("the last one added") { hostingNow().addedBy[d.id] == "Sam" }
        assertEquals(mapOf(d.id to "Sam"), hostingNow().addedBy)
    }

    /** Review 15: a guest's seek stays inside the song. */
    @Test fun aGuestsSeekStaysInsideTheSong() {
        val h = hosting()
        together.setGuestsControl(true)
        val g = guest(Msg.Hello("Sam", h.code, speaks = 2, device = "x"))
        soon("in") { g.last<Msg.State>()?.canControl == true }
        g.link.send(Msg.Control("seek", Long.MAX_VALUE / 2))
        soon("sought") { player.currentPosition > 0 }
        assertTrue("${player.currentPosition}", player.currentPosition <= 200_000)
        g.link.send(Msg.Control("seek", 150_000))
        soon("sought again") { player.currentPosition in 149_000..151_000 }
    }

    /** Review 14: lines that are no message at all end the connection once there are too many; one now and then doesn't. */
    @Test fun tooManyStrangeLinesEndTheConnection() {
        val h = hosting()
        val s = Socket(local, h.port)
        val g = Other(s).also { it.link.send(Msg.Hello("Sam", h.code, speaks = 2, device = "x")) }
        soon("in") { g.got.any { it is Msg.Welcome } }
        val out = s.getOutputStream()
        repeat(3) { out.write("{\"t\":\"from-a-newer-prism\"}\n".toByteArray()) }
        g.link.send(Msg.Ping2(1))
        soon("a newer Prism's word now and then is skipped") { g.last<Msg.Pong2>() != null }
        assertFalse(g.closed)
        // (It may close before all are written.)
        runCatching { repeat(100) { out.write("not a message\n".toByteArray()) }; out.flush() }
        soon("ended") { g.closed }
    }

    /** Review 13: a few connections from one address may wait for their hello; more are closed at once. */
    @Test fun waitingConnectionsAreCapped() {
        val h = hosting()
        val sockets = (1..PartyDoor.PER_ADDRESS + 2).map { Socket(local, h.port).also { s -> s.soTimeout = 5_000; closing += s } }
        val ended = java.util.concurrent.atomic.AtomicInteger()
        sockets.map { s -> Thread { if (runCatching { s.getInputStream().read() }.getOrDefault(0) == -1) ended.incrementAndGet() }.apply { start() } }
            .forEach { it.join(10_000) }
        assertEquals(2, ended.get())
    }

    /** Review 13: an address that keeps guessing is refused for a while, also with the right code; the code stays. */
    @Test fun anAddressThatKeepsGuessingIsRefused() {
        val h = hosting()
        val wrong = if (h.code == "1234") "4321" else "1234"
        repeat(PartyDoor.MAX_WRONG) {
            val g = guest(Msg.Hello("Guesser", wrong))
            soon("no") { g.got.isNotEmpty() }
            assertEquals(Msg.Denied(tr(R.string.that_code_doesn_t_match_check)), g.got[0])
        }
        val g = guest(Msg.Hello("Guesser", h.code))
        soon("no, for now") { g.got.isNotEmpty() }
        assertEquals(Msg.Denied(tr(R.string.that_code_doesn_t_match_check)), g.got[0])
        assertEquals(h.code, hostingNow().code)
    }

    /** Review 15: at most 32 guests, counted as each is given a seat. */
    @Test fun atMost32Guests() {
        val h = hosting()
        val all = (1..Together.MAX_GUESTS + 1).map { i ->
            guest(Msg.Hello("G$i", h.code, speaks = 2, device = "d$i")).also { g -> soon("answered") { g.got.isNotEmpty() || g.closed } }
        }
        assertEquals(Together.MAX_GUESTS, all.count { it.got.firstOrNull() is Msg.Welcome })
        assertTrue(all.last().closed)
        assertEquals(Together.MAX_GUESTS, hostingNow().guests.size)
    }

    /** Review 5: a session left and joined again before the main thread looks starts at 1×, not at the last one's nudge. */
    @Test fun aSessionJoinedAgainAtOnceStartsAt1x() {
        val (server, conns) = newHost()
        assertNull(join(server))
        soon("along") { c.player.partySpeed == 1f }
        c.player.partySpeed = 1.004f
        together.leave()
        val job = CoroutineScope(Dispatchers.IO).async { together.join("127.0.0.1", server.localPort, "1234", "Sam") }
        // (Not idled meanwhile: the main thread sees only the new session.)
        val until = System.nanoTime() + 60_000_000_000L
        while (!job.isCompleted) { check(System.nanoTime() < until); Thread.sleep(2) }
        assertNull(runBlocking { job.await() })
        soon("1x") { c.player.partySpeed == 1f }
        assertEquals(2, conns.size)
    }

    /** Review 4: a guest who only adds songs plays their own music, blends and all; hosting or playing along doesn't. */
    @Test fun aGuestWhoOnlyAddsSongsMayBlend() {
        val (server, _) = newHost()
        assertNull(join(server))
        soon("along") { together.playsAlong }
        together.setListenHere(false)
        soon("its own music") { !together.playsAlong }
        together.leave()
        assertFalse(together.playsAlong)
        hosting()
        assertTrue(together.playsAlong)
    }

    /** Review 2nd round, 9: a join left halfway leaves the scan for sessions alone (the page it was left on looks on). */
    @Test fun aJoinLeftHalfwayLeavesANewScanAlone() {
        val open = java.util.concurrent.atomic.AtomicBoolean(false)
        val asked = java.util.concurrent.atomic.AtomicBoolean(false)
        val (server, _) = hostedBy { asked.set(true); while (!open.get()) Thread.sleep(5); Msg.Welcome("Sam", 2, "p", 1) }
        val job = CoroutineScope(Dispatchers.IO).async { together.join("127.0.0.1", server.localPort, "1234", "Sam") }
        soon("its hello there") { asked.get() }
        together.scanningForTest = true
        together.leave()
        open.set(true)
        soon("the answer") { job.isCompleted }
        assertTrue("still scanning", together.scanningForTest)
        together.scanningForTest = false
    }
}
