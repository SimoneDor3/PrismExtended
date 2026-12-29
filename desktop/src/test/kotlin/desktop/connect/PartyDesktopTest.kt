package desktop.connect

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.playback.together.Link
import com.prism.music.playback.together.Msg
import com.prism.music.playback.together.PartyHosting
import com.prism.music.playback.together.PartyNote
import com.prism.music.playback.together.PartyPlayer
import com.prism.music.playback.together.PartyStep
import com.prism.music.playback.together.PlayerReading
import desktop.player.PlayerState
import desktop.ui.debug.FakePlayer
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

/**
 * Listen Together's version 2 on the computer (1.9.1 N6): everyone in step by playback speed, over 127.0.0.1, with the
 * fake player (no sound) running by this computer's clock; and version 1 with a Prism 1.9.0 host. The limits on waiting are
 * only for a test that would hang.
 */
class PartyDesktopTest {
    private fun song(id: Char, title: String) = Song(id.toString().repeat(11), title, listOf(ArtistRef("Test Artist")), durationSec = 900)
    private val songs = listOf(song('a', "First made-up song"), song('b', "Second made-up song"), song('c', "Third made-up song"))
    private val loopback = InetAddress.getLoopbackAddress() as Inet4Address
    private val closing = ArrayList<AutoCloseable>()

    private val hostPlayer = FakePlayer(PlayerState(queue = songs, index = 0, playing = true, positionMs = 10_000, durationMs = 900_000, volume = 0f), System::nanoTime)
    private val guestPlayer = FakePlayer(PlayerState(volume = 0f), System::nanoTime)

    private fun together(player: FakePlayer, name: String, delays: Map<String, Int> = emptyMap(), retryMs: Long = 50) = DesktopTogether(
        player, { name }, home = { NetworkCard.Home(loopback, 8) }, allowLoopback = true, port = 0, wrongDelayMs = 10, retryMs = retryMs,
        output = { "made-up" to "Made-up headphones" }, delays = { delays },
    ).also { closing += it }

    @After fun tearDown() { closing.reversed().forEach { runCatching { it.close() } } }

    private fun soon(what: String, detail: () -> Any? = { "" }, ok: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!ok()) { check(System.nanoTime() < until) { "timed out waiting for $what: ${detail()}" }; Thread.sleep(5) }
    }

    private fun hosting(t: DesktopTogether) = t.state.value as TogetherState.Hosting
    private fun guestOf(t: DesktopTogether) = t.state.value as TogetherState.Guest

    private fun joined(host: DesktopTogether, guest: DesktopTogether) {
        assertTrue(host.host())
        val h = hosting(host)
        assertNull(runBlocking { guest.join("127.0.0.1", h.port, h.code, "Sam") })
    }

    /** How far the guest's player is past the host's, in ms: read again until nothing came between the readings. */
    private fun apart(): Long {
        while (true) {
            val h1 = hostPlayer.positionNow(); val g = guestPlayer.positionNow(); val h2 = hostPlayer.positionNow()
            if (h2 - h1 in 0..2) return g - h1
        }
    }

    @Test fun twoComputersAreInStepByAtMostOnePercentOfSpeed() {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        joined(host, guest)
        soon("the guest in step", { guestOf(guest) }) { guestOf(guest).step == PartyStep.IN_STEP && abs(apart()) <= 15 }
        assertFalse(guestOf(guest).older)
        soon("everyone told", { hosting(host).people }) { hosting(host).people.size == 2 && hosting(host).people.all { it.step == PartyStep.IN_STEP.wire } }
        soon("the guest too", { guestOf(guest).people }) { guestOf(guest).people.map { it.name } == listOf("Sam", "Alex") }
        assertEquals("the guest knows which one it is", "Alex", guestOf(guest).people.single { it.id == guestOf(guest).you }.name)
        assertTrue("both play as a session does", hostPlayer.party && guestPlayer.party && guestPlayer.partyGuest && !hostPlayer.partyGuest)

        // A pause, then the next song: along each time, from one load per song.
        hostPlayer.pause()
        // (Within 20 ms counts as the same place: a pause isn't followed by a seek for less.)
        soon("paused at the same place", { apart() }) { !guestPlayer.state.value.playing && abs(apart()) <= 21 }
        hostPlayer.play(); hostPlayer.next()
        soon("the next song, in step", { apart() }) {
            guestPlayer.state.value.current?.id == songs[1].id && guestPlayer.state.value.playing && guestOf(guest).step == PartyStep.IN_STEP && abs(apart()) <= 15
        }
        val speeds = synchronized(guestPlayer.partySpeeds) { guestPlayer.partySpeeds.toList() } + synchronized(hostPlayer.partySpeeds) { hostPlayer.partySpeeds.toList() }
        assertTrue("never more than 1%: $speeds", speeds.all { it in 0.99..1.01 })

        guest.leave()
        soon("the guest's own settings again") { !guestPlayer.party && guestPlayer.state.value.speed == 1f }
        host.leave()
        soon("the host's too") { !hostPlayer.party && hostPlayer.state.value.speed == 1f }
    }

    /** "Bluetooth delay": headphones that sound 120 ms late are played 120 ms ahead. */
    @Test fun aLateSoundDeviceIsPlayedAhead() {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex", delays = mapOf("made-up" to 120, "another" to -300))
        joined(host, guest)
        soon("120 ms ahead, in step", { "${apart()} ${guestOf(guest).step}" }) { guestOf(guest).step == PartyStep.IN_STEP && abs(apart() - 120) <= 15 }
    }

    @Test fun aSongTheGuestCantPlayIsSaidAndTheNextOneIsInStep() {
        guestPlayer.refuses = setOf(songs[1].id)
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        joined(host, guest)
        soon("in step") { guestOf(guest).step == PartyStep.IN_STEP }
        hostPlayer.next()
        soon("the host sees it won't play there", { hosting(host).people }) {
            hosting(host).people.any { it.name == "Alex" && it.step == PartyStep.OUT_OF_STEP.wire && it.note == PartyNote.WONT_PLAY.wire }
        }
        assertEquals(songs[1].id, hostPlayer.state.value.current?.id)
        assertTrue("the host plays on", hostPlayer.state.value.playing)
        hostPlayer.next()
        soon("in step again", { guestOf(guest) }) {
            guestPlayer.state.value.current?.id == songs[2].id && guestOf(guest).step == PartyStep.IN_STEP && guestOf(guest).note == PartyNote.NONE && abs(apart()) <= 15
        }
    }

    @Test fun whoAddedWhatIsKnownToEveryone() {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        joined(host, guest)
        soon("in step") { guestOf(guest).step == PartyStep.IN_STEP }
        val extra = song('d', "Fourth made-up song")
        guest.suggest(extra, next = true)
        soon("the guest's list says so") { guestOf(guest).now?.addedBy == mapOf(extra.id to "Alex") }
        assertEquals(mapOf(extra.id to "Alex"), hosting(host).addedBy)
        soon("it's next on the guest too") { guestPlayer.state.value.queue.getOrNull(guestPlayer.state.value.index + 1)?.id == extra.id }
        assertEquals("without starting the song over", 1, guestPlayer.playQueueCalls.size)
    }

    /** The only guest leaving in the very moment the host looks at who is there: no crash. */
    @Test fun theOnlyGuestMayLeaveAtAnyMoment() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        closing += AutoCloseable { scope.cancel() }
        val silent = object : PartyPlayer {
            override fun read() = PlayerReading(null, 0.0, wantsPlay = false, moving = false)
            override val lagMs = 0L
            override val canNudge = true
            override val rough = false
            override val live = false
            override val ready = true
            override fun speed(x: Double) {}
            override fun load(songs: List<Song>, positionMs: Double?, play: Boolean) {}
            override fun go(positionMs: Double?) {}
            override fun next(positionMs: Double) {}
            override fun stopAtEnd(on: Boolean) {}
            override fun hold(positionMs: Double?) {}
            override fun upcoming(songs: List<Song>) {}
        }
        val h = PartyHosting(scope, kotlinx.coroutines.Dispatchers.IO, System::nanoTime, silent, { Msg.State(emptyList(), 0, playing = false, sentAt = 0) }, { "Sam" }) {}
        val server = ServerSocket(0, 5, loopback).also { closing += it }
        val seat = h.Seat(Link(java.net.Socket(loopback, server.localPort)).also { closing += it }, "Alex", 2, "x")
        val going = java.util.concurrent.atomic.AtomicBoolean(true)
        val comesAndGoes = Thread { while (going.get()) { h.seats += seat; h.seats -= seat } }.apply { isDaemon = true; start() }
        try { repeat(2_000_000) { assertTrue(h.here().size <= 1) } } finally { going.set(false); comesAndGoes.join() }
    }

    // ------------------------------------------------------------ a host the test plays itself

    private class Other(val link: Link) {
        val got = CopyOnWriteArrayList<Msg>()
        @Volatile var closed = false
        init { Thread { while (true) got += link.read() ?: break; closed = true }.apply { isDaemon = true }.start() }
    }

    private fun hostedBy(answer: (Msg.Hello) -> Msg): Pair<ServerSocket, CopyOnWriteArrayList<Other>> {
        val server = ServerSocket(0, 5, loopback)
        closing += server
        val conns = CopyOnWriteArrayList<Other>()
        Thread {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                val o = Other(Link(s)).also { closing += it.link }
                while (o.got.isEmpty() && !o.closed) Thread.sleep(1)
                (o.got.firstOrNull() as? Msg.Hello)?.let { o.link.send(answer(it)); conns += o }
            }
        }.apply { isDaemon = true }.start()
        return server to conns
    }

    @Test fun aHostOnPrism190IsFollowedWithVersion1() {
        // (1.9.0 lets in version 1 and nothing else.)
        val (server, conns) = hostedBy { if (it.version == 1) Msg.Welcome("Pixel") else Msg.Denied("no") }
        val guest = together(guestPlayer, "Alex")
        assertNull(runBlocking { guest.join("127.0.0.1", server.localPort, "1234", "Pixel") })
        soon("connected") { conns.isNotEmpty() }
        val host = conns[0]
        assertTrue(guestOf(guest).older)
        soon("a version 1 ping") { host.got.any { it is Msg.Ping } }
        host.link.send(Msg.Pong(host.got.filterIsInstance<Msg.Ping>().last().t0, 1_000))
        host.link.send(Msg.State(songs, 12_000, playing = false, sentAt = 1_000))
        soon("the host's song") { guestPlayer.state.value.current?.id == songs[0].id && !guestPlayer.state.value.playing }
        host.link.send(Msg.State(songs.drop(1), 0, playing = true, sentAt = 1_000))
        soon("the next one, playing") { guestPlayer.state.value.current?.id == songs[1].id && guestPlayer.state.value.playing }
        assertTrue("version 1 only: ${host.got}", host.got.all { it is Msg.Hello || it is Msg.Ping })
        assertTrue("its speed is never moved", guestPlayer.partySpeeds.all { it == 1.0 })
    }

    @Test fun aDroppedConnectionIsLookedForWhileTheMusicPlaysOn() {
        val (server, conns) = hostedBy { Msg.Welcome("Pixel", 2, "p", 1) }
        val guest = together(guestPlayer, "Alex")
        assertNull(runBlocking { guest.join("127.0.0.1", server.localPort, "1234", "Pixel") })
        soon("connected") { conns.isNotEmpty() }
        val ahead = 7_000_000_000_000L
        fun answering(o: Other) = Thread {
            var done = 0
            while (!o.closed) {
                val asks = o.got.filterIsInstance<Msg.Ping2>()
                while (done < asks.size) { val q = asks[done++]; val t = q.t0 + ahead; o.link.send(Msg.Pong2(q.t0, t, t)) }
                Thread.sleep(1)
            }
        }.apply { isDaemon = true }.start()
        answering(conns[0])
        conns[0].link.send(Msg.State(songs, 0, playing = true, sentAt = 0))
        conns[0].link.send(Msg.Schedule(1, songs[0].id, 30_000.0, System.nanoTime() + ahead, playing = true))
        soon("in step", { guestOf(guest) }) { conns[0].got.filterIsInstance<Msg.Step>().lastOrNull()?.step == PartyStep.IN_STEP.wire }
        conns[0].link.close()
        soon("back, as the same device") { conns.size == 2 }
        assertTrue("it plays on meanwhile", guestPlayer.state.value.playing)
        assertEquals((conns[0].got[0] as Msg.Hello).device, (conns[1].got[0] as Msg.Hello).device)
        answering(conns[1])
        soon("in step, said to the new connection", { guestOf(guest) }) { conns[1].got.filterIsInstance<Msg.Step>().lastOrNull()?.step == PartyStep.IN_STEP.wire }
        assertEquals("the song was never loaded again", 1, guestPlayer.playQueueCalls.size)
    }

    // The guest's own queue (hands on, 21 Dec 2026: it never came back).

    private val own = listOf("own-one", "own-two").map { Song(it, "Made-up $it", durationSec = 200) }
    private var me = guestPlayer
    private val saved = CopyOnWriteArrayList<List<String>>()
    private fun ids() = me.state.value.queue.map { it.id }

    private fun along(withOwn: Boolean, again: Boolean = true): Pair<DesktopTogether, Other> {
        if (withOwn) me = FakePlayer(PlayerState(queue = own, index = 1, positionMs = 40_000, durationMs = 200_000, volume = 0f, queueKey = 3), System::nanoTime)
        var n = 0
        val (server, conns) = hostedBy { if (n++ == 0 || again) Msg.Welcome("Pixel", 2, "p", 1) else Msg.Denied("no") }
        val guest = together(me, "Alex", retryMs = 5)
        guest.saveOwn = { saved += it?.songs.orEmpty().map { s -> s.id } }
        assertNull(runBlocking { guest.join("127.0.0.1", server.localPort, "1234", "Pixel") })
        soon("connected") { conns.isNotEmpty() }
        conns[0].link.send(Msg.State(songs, 0, playing = true, sentAt = 0))
        Thread {
            var done = 0
            while (!conns[0].closed) {
                val asks = conns[0].got.filterIsInstance<Msg.Ping2>()
                while (done < asks.size) { val q = asks[done++]; conns[0].link.send(Msg.Pong2(q.t0, q.t0, q.t0)) }
                Thread.sleep(1)
            }
        }.apply { isDaemon = true }.start()
        conns[0].link.send(Msg.Schedule(1, songs[0].id, 30_000.0, System.nanoTime(), playing = true))
        soon("the host's songs", ::ids) { ids() == songs.map { it.id } && me.state.value.playing }
        assertTrue("never saved as theirs", guest.holdsQueue)
        if (withOwn) assertEquals("written down before the host's came, once", listOf(own.map { it.id }), saved)
        return guest to conns[0]
    }

    private fun assertOwnQueueBack(guest: DesktopTogether) {
        soon("their own queue", ::ids) { ids() == own.map { it.id } }
        val s = me.state.value
        assertEquals(1, s.index)
        assertTrue("at ${me.positionNow()}", me.positionNow() in 39_000..41_000)
        assertFalse("paused", s.playing)
        assertFalse("saved as theirs again", guest.holdsQueue)
    }

    @Test fun leavingBringsTheGuestsOwnQueueBack() { val (g, _) = along(true); g.leave(); assertOwnQueueBack(g) }

    @Test fun soDoesTheHostEndingIt() {
        val (g, host) = along(true)
        host.link.send(Msg.Bye("over"))
        assertOwnQueueBack(g)
        assertEquals(com.prism.music.tr(com.prism.music.R.string.ended_the_session, "Pixel"), g.lastNews.value)
    }

    @Test fun aGuestWithNoQueueOfTheirOwnKeepsWhatPlays() {
        val (g, _) = along(false)
        g.leave()
        soon("theirs now") { !g.holdsQueue }
        assertEquals(songs.map { it.id }, ids())
        assertTrue("and it plays on", me.state.value.playing)
    }

    @Test fun aHostThatIsGoneLeavesTheMusicAndTheQueueIsOffered() {
        val (g, host) = along(true, again = false)
        host.link.close()
        soon("the end") { g.state.value == TogetherState.Idle }
        Thread.sleep(50)
        assertEquals(songs.map { it.id }, ids())
        assertTrue(me.state.value.playing && g.ownWaits)
        g.bringQueueBack()
        assertOwnQueueBack(g)
        assertFalse(g.ownWaits)
    }

    @Test fun aHostThatIsGoneAndNoQueueOfTheirOwn() {
        val (g, host) = along(false, again = false)
        host.link.close()
        soon("the end") { g.state.value == TogetherState.Idle }
        soon("what plays is theirs, and saved as that") { !g.holdsQueue }
        assertEquals(songs.map { it.id }, ids())
        assertFalse(g.ownWaits)
    }

    /** A host that stays away: the session ends, the listener's settings are back and what plays goes on. */
    @Test fun aHostThatStaysAwayEndsTheSession() {
        val (server, conns) = hostedBy { Msg.Welcome("Pixel", 2, "p", 1) }
        val guest = together(guestPlayer, "Alex", retryMs = 5)
        assertNull(runBlocking { guest.join("127.0.0.1", server.localPort, "1234", "Pixel") })
        soon("connected") { conns.isNotEmpty() }
        soon("in a session") { guestPlayer.party }
        server.close()
        conns[0].link.close()
        soon("the end") { guest.state.value == TogetherState.Idle }
        soon("the listener's settings") { !guestPlayer.party }
    }

    /** Review 18: the goodbyes go to every guest at once, and closing waits a second at most however many are stuck. */
    @Test fun goodbyesGoToAllAtOnce() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        closing += AutoCloseable { scope.cancel() }
        val h = PartyHosting(scope, kotlinx.coroutines.Dispatchers.IO, System::nanoTime, PartyPlayerHere(guestPlayer, { 0 }, {}, System::nanoTime),
            { Msg.State(emptyList(), 0, playing = false, sentAt = 0) }, { "Sam" }) {}
        val host = object : com.prism.music.playback.together.PartyRoom.Host {
            override fun guests(names: List<String>) {}
            override fun code(code: String, refusedMs: Long) {}
            override fun news(text: String) {}
            override val guestsControl = false
            override fun add(by: String, song: Song, next: Boolean) {}
            override fun control(m: Msg.Control) {}
        }
        val room = com.prism.music.playback.together.PartyRoom(h, ServerSocket(0, 5, loopback), 16, { true }, System::nanoTime, host)
        val server = ServerSocket(0, 50, loopback).also { closing += it }
        val ends = (1..6).map {
            val near = java.net.Socket().also { s -> s.receiveBufferSize = 1024; s.connect(InetSocketAddress(loopback, server.localPort)); closing += s }
            val far = server.accept().also { s -> s.sendBufferSize = 1024; closing += s }
            near to far
        }
        // Each guest's connection is full: nothing more goes out to it until it reads, which it never does.
        val stuck = ends.map { (_, far) ->
            val link = Link(far)
            Thread { link.send(Msg.Denied("x".repeat(8 * 1024 * 1024))) }.apply { isDaemon = true; start() }
            h.Seat(link, "Guest", 2, "").also { h.seats += it }
        }
        Thread.sleep(200)
        val t0 = System.nanoTime()
        room.close("over", wait = true)
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue("closed in $tookMs ms", tookMs < 3_000)
        assertTrue(h.seats.isEmpty())
        assertEquals(6, stuck.size)
    }

    /** Review 5: a session left and joined again at once starts at 1×, whatever the last one asked for at its end. */
    @Test fun aNewSessionStartsAt1x() {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        joined(host, guest)
        soon("in step") { guestOf(guest).step == PartyStep.IN_STEP }
        guestPlayer.partySpeed(0.992)
        guest.leave()
        val h = hosting(host)
        assertNull(runBlocking { guest.join("127.0.0.1", h.port, h.code, "Sam") })
        soon("1x", { guestPlayer.state.value.speed }) { guestPlayer.party && guestPlayer.state.value.speed == 1f }
    }

    private fun quietHost() = object : com.prism.music.playback.together.PartyRoom.Host {
        override fun guests(names: List<String>) {}
        override fun code(code: String, refusedMs: Long) {}
        override fun news(text: String) {}
        override val guestsControl = false
        override fun add(by: String, song: Song, next: Boolean) {}
        override fun control(m: Msg.Control) {}
    }

    /**
     * Review 3rd round, 1: three addresses that keep sending wrong codes hold no place or thread a newcomer can't have: a
     * guest let in before comes back, and once everyone new may join again a newcomer gets in too. The door's clock is the
     * test's; the wrong codes' slow answer is real.
     */
    @Test fun guessersCantFillTheDoor() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        closing += AutoCloseable { scope.cancel() }
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000_000L)
        val h = PartyHosting(scope, kotlinx.coroutines.Dispatchers.IO, System::nanoTime, PartyPlayerHere(guestPlayer, { 0 }, {}, System::nanoTime),
            { Msg.State(emptyList(), 0, playing = false, sentAt = 0) }, { "Sam" }) {}
        val room = com.prism.music.playback.together.PartyRoom(h, ServerSocket(0, 200, loopback), 16, { true }, { clock.get() }, quietHost(), wrongDelayMs = 700)
        room.open()
        closing += AutoCloseable { room.close("over") }
        fun hello(from: String, code: String, device: String): Msg? = runCatching {
            java.net.Socket().use { s ->
                s.bind(InetSocketAddress(from, 0))
                s.connect(InetSocketAddress(loopback, room.port), 2_000)
                s.soTimeout = 4_000
                val l = Link(s)
                l.send(Msg.Hello("Made-up", code, speaks = 2, device = device))
                l.read()
            }
        }.getOrNull()
        // (A few tries in three seconds, as a guest's Prism tries again.)
        fun getsIn(code: () -> String, device: String): Boolean {
            val until = System.nanoTime() + 3_000_000_000L
            while (System.nanoTime() < until) { if (hello("127.0.0.1", code(), device) is Msg.Welcome) return true; Thread.sleep(20) }
            return false
        }
        val first = room.door.code
        assertTrue(hello("127.0.0.1", first, "known") is Msg.Welcome)
        val going = java.util.concurrent.atomic.AtomicBoolean(true)
        val guessers = listOf("127.0.0.2", "127.0.0.3", "127.0.0.4").flatMap { from ->
            (1..30).map { Thread { while (going.get()) if (hello(from, "0000", "") == null) Thread.sleep(5) }.apply { isDaemon = true; start() } }
        }
        try {
            soon("the guessing seen") { room.door.code != first }
            Thread.sleep(1_500)
            assertTrue("a guest let in before comes back", getsIn({ first }, "known"))
            // Half a minute on: everyone new may join again; the guessers' own addresses are still refused.
            clock.addAndGet(31_000_000_000L)
            assertTrue("a newcomer gets in", getsIn({ room.door.code }, "new"))
        } finally {
            going.set(false)
            guessers.forEach { it.join(10_000) }
        }
    }

    /** Review 3rd round, 4: leaving again, waiting, waits for the goodbye already on its way. */
    @Test fun leavingAgainWaitsForTheGoodbye() {
        val server = ServerSocket(0, 5, loopback).also { closing += it }
        Thread {
            val s = runCatching { server.accept() }.getOrNull() ?: return@Thread
            val l = Link(s).also { closing += it }
            if (l.read() is Msg.Hello) l.send(Msg.Welcome("Sam"))
            while (l.read() != null) Unit
        }.apply { isDaemon = true; start() }
        val slow = java.util.concurrent.atomic.AtomicBoolean(false)
        var dialed: java.net.Socket? = null
        fun slowSocket(): java.net.Socket = object : java.net.Socket() {
            override fun getOutputStream(): java.io.OutputStream {
                val out = super.getOutputStream()
                return object : java.io.OutputStream() {
                    override fun write(b: Int) { if (slow.get()) Thread.sleep(300); out.write(b) }
                    override fun write(b: ByteArray, off: Int, len: Int) { if (slow.get()) Thread.sleep(300); out.write(b, off, len) }
                    override fun flush() = out.flush()
                    override fun close() = out.close()
                }
            }
        }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        closing += AutoCloseable { scope.cancel() }
        val visit = com.prism.music.playback.together.PartyVisit(
            scope, kotlinx.coroutines.Dispatchers.IO, System::nanoTime, PartyPlayerHere(guestPlayer, { 0 }, {}, System::nanoTime),
            com.prism.music.playback.together.PartyGuest.Leads(), "d", { "Alex" },
            { host, port -> slowSocket().also { it.connect(InetSocketAddress(host, port), 2_000); dialed = it } },
            50, false,
            { object : com.prism.music.playback.together.PartyOlder { override fun strayed() = false; override fun follow(s: Msg.State, positionMs: Long, hostName: String) {} } },
            object : com.prism.music.playback.together.PartyVisit.Side { override fun changed(v: com.prism.music.playback.together.PartyVisit.View) {}; override fun over(news: String, byHost: Boolean) {}; override fun news(text: String) {} },
        )
        assertNull(visit.enter("127.0.0.1", server.localPort, "1234", "Sam"))
        slow.set(true)
        visit.leave()
        val t0 = System.nanoTime()
        visit.leave(wait = true)
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue("waited for it: $tookMs ms", tookMs >= 250)
        assertTrue("and it's closed", dialed!!.isClosed)
    }
}
