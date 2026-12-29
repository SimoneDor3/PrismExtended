package desktop.connect

import com.prism.music.R
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.playback.together.Link
import com.prism.music.playback.together.Msg
import com.prism.music.playback.together.PartyDoor
import com.prism.music.tr
import desktop.player.PlayerState
import desktop.ui.debug.FakePlayer
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections

/**
 * B41: Listen Together between computers, and with phones, over the phone's own protocol ([Msg], [Link]) on
 * 127.0.0.1 only. Players are the fake one (no sound), volume 0.
 */
class TogetherDesktopTest {
    private fun song(id: Char, title: String) = Song(id.toString().repeat(11), title, listOf(ArtistRef("Test Artist")), durationSec = 200)
    private val songs = listOf(song('a', "First made-up song"), song('b', "Second made-up song"), song('c', "Third made-up song"))
    private val loopback = InetAddress.getLoopbackAddress() as Inet4Address
    private val closeables = ArrayList<AutoCloseable>()

    private val hostPlayer = FakePlayer(PlayerState(queue = songs, index = 0, playing = true, positionMs = 10_000, durationMs = 200_000, volume = 0f), System::nanoTime)
    private val guestPlayer = FakePlayer(PlayerState(volume = 0f), System::nanoTime)

    private fun together(player: FakePlayer, name: String, finder: ServiceFinder? = null, loopbackOk: Boolean = true) =
        DesktopTogether(
            player, { name }, home = { NetworkCard.Home(loopback, 8) }, finder = { finder }, allowLoopback = loopbackOk,
            port = 0, wrongDelayMs = 10, retryMs = 50,
        ).also { closeables += it }

    @After fun tearDown() { closeables.reversed().forEach { runCatching { it.close() } } }

    private fun soon(what: String = "it", ms: Long = 6_000, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!ok()) { check(System.currentTimeMillis() < until) { "timed out waiting for $what" }; Thread.sleep(10) }
    }

    private fun hosting(t: DesktopTogether) = t.state.value as TogetherState.Hosting

    private fun events(t: DesktopTogether): MutableList<String> {
        val list = Collections.synchronizedList(ArrayList<String>())
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        scope.launchCollect(t, list)
        closeables += AutoCloseable { scope.cancel() }
        return list
    }

    @Test fun aComputerHostsAndAnotherPlaysAlongInStep() = runBlocking {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        val heard = events(host)
        assertTrue(host.host())
        val h = hosting(host)
        assertEquals(4, h.code.length)
        assertEquals("127.0.0.1", h.address)

        assertNull(guest.join("127.0.0.1", h.port, h.code, "Sam"))
        soon("the guest to play along") { guestPlayer.state.value.current?.id == songs[0].id }
        assertEquals(songs.map { it.id }, guestPlayer.state.value.queue.map { it.id })
        assertTrue(guestPlayer.state.value.playing)
        assertTrue(guestPlayer.state.value.positionMs >= 10_000)
        soon("the host to list the guest") { hosting(host).guests == listOf("Alex") }
        soon("the join news") { heard.contains(tr(R.string.joined, "Alex")) }
        val g = guest.state.value as TogetherState.Guest
        assertEquals("Sam", g.hostName)

        // The host pauses, then skips: the guest follows.
        hostPlayer.pause()
        soon("the guest to pause") { !guestPlayer.state.value.playing }
        hostPlayer.play(); hostPlayer.next()
        soon("the guest to move on") { guestPlayer.state.value.current?.id == songs[1].id }
        assertTrue(guestPlayer.state.value.playing)
    }

    /** With Shuffle on, guests get what really plays next; and a guest's own Shuffle gives way to the host's order. */
    @Test fun aShuffledHostSendsItsPlayOrder() = runBlocking {
        val queue = List(5) { Song("$it".repeat(11), "Song $it", listOf(ArtistRef("Test Artist")), durationSec = 200) }
        val shuffled = FakePlayer(PlayerState(queue = queue, index = 1, playing = true, volume = 0f, shuffle = true, order = listOf(3, 1, 4, 0, 2)))
        val host = together(shuffled, "Sam")
        assertEquals(listOf("1", "4", "0", "2"), host.snapshot().songs.map { it.id.take(1) })
        assertTrue(host.host())
        val guest = together(guestPlayer, "Alex")
        guestPlayer.playQueue(listOf(queue[1], queue[3]), 0, 0)
        guestPlayer.setShuffle(true)
        assertNull(guest.join("127.0.0.1", hosting(host).port, hosting(host).code, "Sam"))
        soon("the guest to follow the host's order") { guestPlayer.state.value.queue.map { it.id.take(1) } == listOf("1", "4", "0", "2") }
        assertFalse(guestPlayer.state.value.shuffle)
    }

    @Test fun aGuestAddsSongsAndControlsOnlyWhenAllowed() = runBlocking {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        val heard = events(host)
        host.host()
        val h = hosting(host)
        assertNull(guest.join("127.0.0.1", h.port, h.code, "Sam"))
        soon("the guest to be in") { hosting(host).guests.size == 1 }

        val extra = song('d', "Fourth made-up song")
        guest.suggest(extra, next = true)
        soon("the song in the host's queue") { hostPlayer.state.value.queue.getOrNull(1)?.id == extra.id }
        soon("the news") { heard.contains(tr(R.string.added_2, "Alex", extra.title)) }
        // Not a YouTube id: never reaches the queue.
        guest.suggest(Song("../../etc", "Made-up bad song", emptyList()), next = false)
        Thread.sleep(300)
        assertFalse(hostPlayer.state.value.queue.any { it.id == "../../etc" })

        guest.control("pause")
        Thread.sleep(400)
        assertTrue("guests can't control until the host says so", hostPlayer.state.value.playing)
        host.setGuestsControl(true)
        guest.control("pause")
        soon("the host to pause") { !hostPlayer.state.value.playing }
    }

    @Test fun aGuestWhoGoesTheirOwnWayStopsBeingSteeredUntilResync() = runBlocking {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        host.host()
        val h = hosting(host)
        guest.join("127.0.0.1", h.port, h.code, "Sam")
        soon("the guest to play along") { guestPlayer.state.value.current?.id == songs[0].id }
        // Past the phone's grace after a step (a pause within it is taken for the step still landing), the listener pauses.
        Thread.sleep(2_600)
        guestPlayer.pause()
        soon("out of step", ms = 9_000) { (guest.state.value as? TogetherState.Guest)?.inSync == false }
        assertFalse("not steered while out of step", guestPlayer.state.value.playing)
        guest.resync()
        soon("back in step") { guestPlayer.state.value.playing && (guest.state.value as TogetherState.Guest).inSync }

        guest.setListenHere(false)
        assertFalse((guest.state.value as TogetherState.Guest).listenHere)
    }

    @Test fun leavingAndEndingAreHeardOnBothSides() = runBlocking {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        val hostHeard = events(host)
        val guestHeard = events(guest)
        host.host()
        var h = hosting(host)
        guest.join("127.0.0.1", h.port, h.code, "Sam")
        soon("in") { hosting(host).guests.size == 1 }
        guest.leave()
        assertEquals(TogetherState.Idle, guest.state.value)
        soon("the host to see them go") { hosting(host).guests.isEmpty() && hostHeard.contains(tr(R.string.left_2, "Alex")) }

        h = hosting(host)
        guest.join("127.0.0.1", h.port, h.code, "Sam")
        soon("in again") { hosting(host).guests.size == 1 }
        host.leave()
        assertEquals(TogetherState.Idle, host.state.value)
        soon("the guest told it's over") { guest.state.value == TogetherState.Idle && guestHeard.contains(tr(R.string.ended_the_session, "Sam")) }
    }

    @Test fun wrongCodesAreRefusedAndAnAddressThatKeepsGuessingIsLockedOut() {
        val host = together(hostPlayer, "Sam")
        host.host()
        val h = hosting(host)
        val wrong = if (h.code == "1234") "4321" else "1234"
        // A phone's hello, as the phone's own Link sends it.
        fun hello(code: String, version: Int = Msg.BASE): Msg? = Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", h.port), 2_000)
            s.soTimeout = 4_000
            val link = Link(s)
            link.send(Msg.Hello("Guesser", code, version))
            link.read()
        }
        assertEquals(Msg.Denied(tr(R.string.both_phones_need_the_latest_prism)), hello(h.code, version = Msg.VERSION + 1))
        repeat(PartyDoor.MAX_WRONG) { assertEquals(Msg.Denied(tr(R.string.that_code_doesn_t_match_check)), hello(wrong)) }
        assertEquals("the right code is refused too while locked out", Msg.Denied(tr(R.string.that_code_doesn_t_match_check)), hello(h.code))
        assertTrue(hosting(host).guests.isEmpty())
    }

    @Test fun aPhoneJoinsWithItsOwnProtocolAndGetsWhatsPlaying() {
        val host = together(hostPlayer, "Sam")
        host.host()
        val h = hosting(host)
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", h.port), 2_000)
            s.soTimeout = 4_000
            val link = Link(s)
            link.send(Msg.Hello("Pixel", h.code))
            assertEquals(Msg.Welcome("Sam"), link.read())
            link.send(Msg.Ping(5))
            var state: Msg.State? = null
            var pong: Msg.Pong? = null
            while (state == null || pong == null) {
                when (val m = link.read()) {
                    is Msg.State -> state = m
                    is Msg.Pong -> pong = m
                    null -> error("closed")
                    else -> Unit
                }
            }
            assertEquals(5L, pong!!.t0)
            assertEquals(songs.map { it.id }, state!!.songs.map { it.id })
            assertTrue(state!!.playing)
            assertEquals(listOf("Pixel"), state!!.guests)
            assertFalse(state!!.canControl)
        }
    }

    @Test fun onlyTheHomeNetworkMayJoin() = runBlocking {
        // A session that takes no loopback guests stands in for one asked by an address off the home network.
        val host = together(hostPlayer, "Sam", loopbackOk = false)
        val guest = together(guestPlayer, "Alex")
        host.host()
        val h = hosting(host)
        assertEquals(tr(R.string.couldn_t_reach_make_sure_both, "Sam"), guest.join("127.0.0.1", h.port, h.code, "Sam"))
        assertTrue(hosting(host).guests.isEmpty())
        assertEquals(TogetherState.Idle, guest.state.value)
    }

    /** Review #2: connections that never say hello are capped (per address and in all), not held open for seconds each. */
    @Test fun idleConnectionsAreCappedAtTheGate() {
        val host = together(hostPlayer, "Sam")
        host.host()
        val h = hosting(host)
        val sockets = (1..PartyDoor.PER_ADDRESS + 3).map { Socket().apply { connect(InetSocketAddress("127.0.0.1", h.port), 2_000); soTimeout = 1_500 } }
        closeables += AutoCloseable { sockets.forEach { it.close() } }
        // The ones past the cap are closed at once (end of stream); the rest are held, waiting for a hello.
        val ended = sockets.count { s -> runCatching { s.getInputStream().read() }.getOrDefault(0) == -1 }
        assertEquals(3, ended)
    }

    /**
     * Review #2 and 13: guesses sent all at once are counted as they come; from one address only the first few count at all,
     * so it can't change the code for everyone ([PartyDoor] counts what many addresses do).
     */
    @Test fun guessesAllAtOnceCantGetPastTheLimit() {
        val host = together(hostPlayer, "Sam")
        host.host()
        val h = hosting(host)
        val wrong = (0..9999).map { it.toString().padStart(4, '0') }.filter { it != h.code }
        val answers = java.util.concurrent.ConcurrentLinkedQueue<Msg?>()
        // Three at a time (the door's cap from one address), twelve in all.
        repeat(4) { round ->
            (0 until 3).map { i ->
                Thread {
                    answers += runCatching {
                        Socket().use { s ->
                            s.connect(InetSocketAddress("127.0.0.1", h.port), 2_000)
                            s.soTimeout = 4_000
                            val link = Link(s)
                            link.send(Msg.Hello("Guesser", wrong[round * 3 + i]))
                            link.read()
                        }
                    }.getOrNull()
                }.apply { start() }
            }.forEach { it.join(6_000) }
        }
        assertEquals(12, answers.size)
        assertTrue("$answers", answers.all { it == Msg.Denied(tr(R.string.that_code_doesn_t_match_check)) })
        assertEquals("one address can't change the code for everyone", h.code, hosting(host).code)
        // That address is refused for now, with the right code too.
        val guest = together(guestPlayer, "Alex")
        assertEquals(tr(R.string.that_code_doesn_t_match_check), runBlocking { guest.join("127.0.0.1", h.port, h.code, "Sam") })
    }

    /** Review #3: closing (the app quitting) still tells guests the session is over before it goes. */
    @Test fun closingTellsGuestsTheSessionIsOver() = runBlocking {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        val guestHeard = events(guest)
        host.host()
        val h = hosting(host)
        guest.join("127.0.0.1", h.port, h.code, "Sam")
        soon("in") { hosting(host).guests.size == 1 }
        host.close()
        soon("told it's over") { guestHeard.contains(tr(R.string.ended_the_session, "Sam")) }
        assertEquals(TogetherState.Idle, guest.state.value)
    }

    /** Review #7: a typed address off the local network is never connected to. */
    @Test fun aTypedAddressOffTheLocalNetworkIsNotTried() = runBlocking {
        val guest = together(guestPlayer, "Alex")
        val started = System.currentTimeMillis()
        assertEquals(tr(R.string.couldn_t_reach_make_sure_both, "Far"), guest.join("203.0.113.5", DesktopTogether.PORT, "1234", "Far"))
        assertTrue("refused without trying", System.currentTimeMillis() - started < 1_000)
        assertEquals(TogetherState.Idle, guest.state.value)
    }

    /** Review #9: party mode (not playing along here): the guest only adds songs, and its own player is left alone. */
    @Test fun inPartyModeAGuestOnlyAddsSongs() = runBlocking {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        guest.setListenHere(false)
        host.host()
        val h = hosting(host)
        assertNull(guest.join("127.0.0.1", h.port, h.code, "Sam"))
        soon("what's playing there") { (guest.state.value as? TogetherState.Guest)?.now?.songs?.firstOrNull()?.id == songs[0].id }
        assertFalse((guest.state.value as TogetherState.Guest).listenHere)
        val extra = song('e', "Fifth made-up song")
        guest.suggest(extra, next = false)
        soon("added at the end there") { hostPlayer.state.value.queue.lastOrNull()?.id == extra.id }
        Thread.sleep(500)
        assertTrue("nothing plays here", guestPlayer.state.value.queue.isEmpty())
    }

    @Test fun anAddressTypedByHandIsReadWithOrWithoutItsPort() {
        assertEquals("192.168.1.5" to DesktopTogether.PORT, desktop.ui.settings.pages.hostAndPort(" 192.168.1.5 "))
        assertEquals("192.168.1.5" to 50000, desktop.ui.settings.pages.hostAndPort("192.168.1.5:50000"))
        assertEquals("192.168.1.5:99999" to DesktopTogether.PORT, desktop.ui.settings.pages.hostAndPort("192.168.1.5:99999"))
    }

    @Test fun sessionsAreAdvertisedAndFoundOnTheHomeNetworkOnly() {
        val finder = FakeFinder()
        val host = together(hostPlayer, "Sam", finder = finder)
        host.host()
        val h = hosting(host)
        val ad = finder.ads.single()
        assertEquals(DesktopTogether.SERVICE, ad.first)
        assertEquals("Prism · Sam", ad.second)
        assertEquals(h.port.toString(), ad.third["port"])
        host.leave()
        assertTrue(finder.ads.isEmpty())

        val looker = together(guestPlayer, "Alex", finder = finder)
        val look = looker.look()
        finder.appear(DesktopTogether.SERVICE, "Prism · Jo", 47312, emptyMap(), "192.168.1.20")
        assertEquals(listOf(NearbySession("Jo", "192.168.1.20", 47312, "Prism · Jo")), looker.nearby.value)
        finder.leave(DesktopTogether.SERVICE, "Prism · Jo")
        assertTrue(looker.nearby.value.isEmpty())
        look.close()
        assertEquals(0, finder.browsing)
    }

    // ------------------------------------------------------------ review round 2

    /** A host the test plays: it says hello back only once [open]. */
    private class SilentHost : AutoCloseable {
        val server = java.net.ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        @Volatile var open = false
        val links = java.util.concurrent.CopyOnWriteArrayList<Link>()
        val closed = java.util.concurrent.CopyOnWriteArrayList<Link>()
        init {
            Thread {
                while (true) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    val l = Link(s).also { links += it }
                    Thread {
                        if (l.read() !is Msg.Hello) return@Thread
                        while (!open) Thread.sleep(5)
                        l.send(Msg.Welcome("Sam", 2, "p", 1))
                        while (l.read() != null) Unit
                        closed += l
                    }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }
        }
        override fun close() { server.close(); links.forEach { it.close() } }
    }

    /** Review 1: leaving while the hello is still out: once the host does answer, nothing comes back of it. */
    @Test fun leavingWhileJoiningIsFinal() {
        val silent = SilentHost().also { closeables += it }
        val guest = together(guestPlayer, "Alex")
        val joining = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { guest.join("127.0.0.1", silent.server.localPort, "1234", "Sam") }
        soon("asked") { silent.links.isNotEmpty() && guest.state.value is TogetherState.Joining }
        guest.leave()
        silent.open = true
        assertNull("nothing to say: left", runBlocking { joining.await() })
        soon("the connection closed") { silent.closed.size == 1 }
        assertEquals(TogetherState.Idle, guest.state.value)
        assertFalse(guestPlayer.party)
    }

    /** Review 1: leaving while a dropped connection is looked for: no new one is made, and it stays left. */
    @Test fun leavingWhileLookingIsFinal() {
        val silent = SilentHost().also { closeables += it; it.open = true }
        val guest = together(guestPlayer, "Alex")
        assertNull(runBlocking { guest.join("127.0.0.1", silent.server.localPort, "1234", "Sam") })
        silent.links.single().close()
        soon("looking") { (guest.state.value as? TogetherState.Guest)?.note == com.prism.music.playback.together.PartyNote.LOOKING }
        guest.leave()
        Thread.sleep(500) // ten times the time to the first new try
        assertEquals(1, silent.links.size)
        assertEquals(TogetherState.Idle, guest.state.value)
    }

    /** Review 2: one session at a time: hosting while joining, or joining twice, is refused, and the first goes on. */
    @Test fun oneSessionAtATime() {
        val silent = SilentHost().also { closeables += it }
        val guest = together(guestPlayer, "Alex")
        val joining = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { guest.join("127.0.0.1", silent.server.localPort, "1234", "Sam") }
        soon("asked") { silent.links.isNotEmpty() }
        assertFalse(guest.host())
        assertEquals(tr(R.string.leave_this_session_first), runBlocking { guest.join("127.0.0.1", silent.server.localPort, "1234", "Sam") })
        assertEquals(1, silent.links.size)
        silent.open = true
        assertNull(runBlocking { joining.await() })
        assertTrue(guest.state.value is TogetherState.Guest)
        guest.leave()
        val host = together(hostPlayer, "Sam")
        assertTrue(host.host())
        assertFalse("hosting twice", host.host())
    }

    /** Review 16 and 17: two of one name, or one with the host's, are told apart; and the host's own name is the host's. */
    @Test fun sameNamesAreToldApart() = runBlocking {
        val host = together(hostPlayer, "Sam")
        host.host()
        val h = hosting(host)
        val alex = together(guestPlayer, "Alex")
        val alex2 = together(FakePlayer(PlayerState(volume = 0f)), "Alex")
        val sam = together(FakePlayer(PlayerState(volume = 0f)), "Sam")
        assertNull(alex.join("127.0.0.1", h.port, h.code, "Sam"))
        assertNull(alex2.join("127.0.0.1", h.port, h.code, "Sam"))
        assertNull(sam.join("127.0.0.1", h.port, h.code, "Sam"))
        soon("all in") { hosting(host).guests.size == 3 }
        assertEquals(listOf("Alex", "Alex 2", "Sam 2"), hosting(host).guests)
        soon("everyone's list") { hosting(host).people.size == 4 }
        assertEquals("Sam", hosting(host).people.first().name)
    }

    /** Review 16: a song that's playing or coming up already stays whose it was. */
    @Test fun anAlreadyQueuedSongKeepsWhoAddedIt() = runBlocking {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        host.host()
        val h = hosting(host)
        assertNull(guest.join("127.0.0.1", h.port, h.code, "Sam"))
        soon("in") { hosting(host).guests.size == 1 }
        guest.suggest(songs[1], next = false)
        guest.suggest(songs[0], next = false)
        val extra = song('d', "Fourth made-up song")
        guest.suggest(extra, next = false)
        soon("the last one added") { hosting(host).addedBy[extra.id] == "Alex" }
        assertEquals(mapOf(extra.id to "Alex"), hosting(host).addedBy)
    }

    /** Review 15: a guest's seek stays inside the song; a live station isn't sought. */
    @Test fun aGuestsSeekStaysInsideTheSong() = runBlocking {
        val host = together(hostPlayer, "Sam")
        val guest = together(guestPlayer, "Alex")
        host.host()
        host.setGuestsControl(true)
        val h = hosting(host)
        assertNull(guest.join("127.0.0.1", h.port, h.code, "Sam"))
        soon("in") { hosting(host).guests.size == 1 }
        guest.control("seek", Long.MAX_VALUE / 2)
        guest.control("seek", -5)
        guest.control("seek", 150_000)
        soon("all three") { hostPlayer.seeks.size == 3 }
        assertEquals(listOf(200_000L, 0L, 150_000L), hostPlayer.seeks.toList())
    }

    /** Review 14: lines that are no message at all end the connection once there are too many; one now and then doesn't. */
    @Test fun tooManyStrangeLinesEndTheConnection() {
        val host = together(hostPlayer, "Sam")
        host.host()
        val h = hosting(host)
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", h.port), 2_000)
            val link = Link(s)
            link.send(Msg.Hello("Pixel", h.code, speaks = 2, device = "x"))
            val got = java.util.concurrent.CopyOnWriteArrayList<Msg>()
            val ended = java.util.concurrent.atomic.AtomicBoolean(false)
            Thread { while (true) got += link.read() ?: break; ended.set(true) }.apply { isDaemon = true; start() }
            soon("in") { got.any { it is Msg.Welcome } }
            val out = s.getOutputStream()
            repeat(3) { out.write("{\"t\":\"from-a-newer-prism\"}\n".toByteArray()) }
            link.send(Msg.Ping2(1))
            soon("a newer Prism's word now and then is skipped") { got.any { it is Msg.Pong2 } }
            assertFalse(ended.get())
            // (It may close before all are written.)
            runCatching { repeat(100) { out.write("not a message\n".toByteArray()) }; out.flush() }
            soon("ended") { ended.get() }
        }
    }

    /** Review 2nd round, 6: a guest's app closing tells the host and lets the connection go there and then. */
    @Test fun aGuestClosingLetsItsConnectionGo() = runBlocking {
        val host = together(hostPlayer, "Sam")
        val guest = DesktopTogether(guestPlayer, { "Alex" }, home = { NetworkCard.Home(loopback, 8) }, allowLoopback = true, port = 0, wrongDelayMs = 10, retryMs = 50)
        host.host()
        val h = hosting(host)
        assertNull(guest.join("127.0.0.1", h.port, h.code, "Sam"))
        soon("in") { hosting(host).guests.size == 1 }
        guest.close()
        soon("gone from the host at once", ms = 3_000) { hosting(host).guests.isEmpty() }
    }

    /** Review 2nd round, 4: guessing from many addresses holds new guests back for a while, and the host's screen says until when. */
    @Test fun theHostSeesWhenNewGuestsMayJoinAgain() {
        val host = together(hostPlayer, "Sam")
        host.host()
        val h = hosting(host)
        val wrong = if (h.code == "1234") "4321" else "1234"
        fun hello(from: String): Msg? = Socket().use { s ->
            s.bind(InetSocketAddress(from, 0))
            s.connect(InetSocketAddress("127.0.0.1", h.port), 2_000)
            s.soTimeout = 4_000
            val link = Link(s)
            link.send(Msg.Hello("Guesser", wrong))
            link.read()
        }
        val before = System.currentTimeMillis()
        for (from in listOf("127.0.0.2", "127.0.0.3")) repeat(PartyDoor.MAX_WRONG) { hello(from) }
        soon("said") { hosting(host).newGuestsFrom > 0 }
        assertTrue(hosting(host).newGuestsFrom in before + 29_000..System.currentTimeMillis() + 30_000)
        assertTrue(hosting(host).code != h.code)
    }
}

private fun kotlinx.coroutines.CoroutineScope.launchCollect(t: DesktopTogether, into: MutableList<String>) =
    launch(kotlinx.coroutines.Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { t.events.collect { into += it } }