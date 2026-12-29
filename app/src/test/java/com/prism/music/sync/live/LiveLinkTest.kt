package com.prism.music.sync.live

import com.prism.music.connect.HandoffLocal
import com.prism.music.connect.HandoffSnapshot
import com.prism.music.connect.LinkKeys
import com.prism.music.connect.RemoteKey
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.sync.control.MemorySyncPairings
import com.prism.music.sync.control.SyncIdentity
import com.prism.music.sync.link.SyncAccountGate
import com.prism.music.sync.link.SyncConversation
import com.prism.music.sync.link.SyncDiscovery
import com.prism.music.sync.link.SyncException
import com.prism.music.sync.link.SyncFound
import com.prism.music.sync.link.SyncHandler
import com.prism.music.sync.link.SyncHome
import com.prism.music.sync.link.SyncIds
import com.prism.music.sync.link.SyncLimits
import com.prism.music.sync.link.SyncLinkTransport
import com.prism.music.sync.link.SyncNode
import com.prism.music.sync.link.SyncRounds
import com.prism.music.sync.link.SyncServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import com.prism.music.sync.control.SyncPeer as Marked

/**
 * "Playing on your other device" (1.9.1, I379): a phone and a computer, each with its own [LiveLink] over the real sync
 * link on loopback, and players that only count. Plain JVM: the phone's build and the desktop's both run it.
 */
class LiveLinkTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val home = InetAddress.getByName("127.0.0.1")
    private val key = LinkKeys.hex(LinkKeys.nonce() + LinkKeys.nonce())
    private val net = Net()
    private val devices = ArrayList<Device>()
    private val times = LiveTimes(
        answerMs = 1_000, lineMs = 1_500, gapMs = 20, graceMs = 400, hideMs = 100, findMs = 1_000,
        againMs = listOf(100, 200, 400), healthyMs = 300, quietMs = 60_000, tellMs = 2_500,
    )

    @After fun tearDown() {
        devices.forEach { it.node.close() }
        devices.forEach { it.app.cancel() }
        scope.cancel()
    }

    /** Announcements reach every browser, at 127.0.0.1. */
    private class Net {
        val ads = CopyOnWriteArrayList<SyncFound>()
        val browsers = CopyOnWriteArrayList<Pair<(SyncFound) -> Unit, (String) -> Unit>>()
        fun discovery() = object : SyncDiscovery {
            override fun announce(name: String, port: Int, attrs: Map<String, String>): Closeable {
                val f = SyncFound(name, listOf(InetAddress.getByName("127.0.0.1")), port, attrs)
                ads += f; browsers.forEach { it.first(f) }
                return Closeable { ads.remove(f); browsers.forEach { it.second(f.name) } }
            }
            override fun browse(onFound: (SyncFound) -> Unit, onLost: (String) -> Unit): Closeable {
                val b = onFound to onLost
                browsers += b; ads.forEach(onFound)
                return Closeable { browsers.remove(b) }
            }
        }
    }

    /** A device whose player makes no sound: it counts by its own clock ([off]: how far that is from the other's). */
    private inner class Device(
        override val device: String, kind: String, peer: String, peerName: String, val off: Long = 0,
        on: Boolean = true, shown: Boolean = true, live: Boolean = true, times: LiveTimes = this@LiveLinkTest.times,
        /** In place of the live view's answers. */
        answers: ((LiveLink) -> SyncHandler)? = null,
        account: SyncIdentity = SyncIdentity.SignedOut,
        /** More devices paired with it. */
        others: List<String> = emptyList(),
    ) : HandoffLocal {
        /** Its app's own scope. */
        val app = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        override val name = "Prism on $device"
        val on = MutableStateFlow(on)
        val shown = MutableStateFlow(shown)
        val playing = MutableStateFlow(false)
        /** Read while this is on, it says stopped: the instant in which a player stops and goes on, which no collector is told of. */
        @Volatile var blinks = false
        @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
        private val heard = object : StateFlow<Boolean> by playing { override val value get() = !blinks && this@Device.playing.value }
        private val changed = MutableStateFlow(0)
        /** What was done to this player from outside. */
        val log = CopyOnWriteArrayList<String>()
        @Volatile var queue: List<Song> = emptyList()
        @Volatile var index = 0
        @Volatile var level = 50
        @Volatile private var from = 0L
        @Volatile private var since = 0L
        /** How [takeOver] goes: what it says ([starts]), after how long. */
        @Volatile var startMs = 0L
        @Volatile var starts: String? = null
        /** The next button takes this long (a volume: every one). */
        @Volatile var slowMs = 0L
        @Volatile var volumeMs = 0L
        /** Stepping aside, it fades out this long, and plays until it's silent. */
        @Volatile var fadeMs = 0L
        /** Runs while its queue is read. */
        @Volatile var reading: () -> Unit = {}
        /** How often its player was asked what plays. */
        val reads = AtomicInteger()

        fun clock() = LiveClock.steady() + off
        fun place() = if (playing.value) from + clock() - since else from
        private fun at(ms: Long) { from = ms; since = clock() }
        private fun tell() { synchronized(changed) { changed.value++ } }

        fun start(songs: List<Song> = queue, at: Int = 0, ms: Long = 0) { queue = songs; index = at; at(ms); playing.value = true; tell() }
        fun stop() { at(place()); playing.value = false; tell() }
        fun go(i: Int) { index = i; at(0); tell() }
        fun seek(ms: Long) { at(ms); tell() }

        private val player = object : LiveLocal {
            override val playing get() = heard
            override val changes: Flow<Any?> = changed
            override suspend fun now() = queue.getOrNull(index).also { reads.incrementAndGet() }?.let {
                LiveLocal.Now(it, heard.value, false, place(), 200_000, volume = level, coming = queue.drop(index + 1))
            }
            override suspend fun playComing(pick: (List<Song>) -> Int?): Boolean {
                val i = index + 1 + (pick(queue.drop(index + 1)) ?: return false)
                log += "pick $i"
                this@Device.playing.value = true; go(i)
                return true
            }
            override suspend fun setVolume(level: Int) { delay(volumeMs); log += "volume $level"; this@Device.level = level; tell() }
            override suspend fun takeOver(s: HandoffSnapshot, from: String): String? {
                log += "take from $from"
                delay(startMs)
                starts?.let { return it }
                start(s.songs, s.index, s.positionMs)
                log += "heard"
                return null
            }
        }
        override fun takeOver(s: HandoffSnapshot, from: String): String? = error("the live view takes over through its own")
        override fun snapshot() = if (queue.isEmpty()) null else HandoffSnapshot(queue, index, place(), playing.value).also { reading() }
        override fun stepAside() { Thread.sleep(fadeMs); log += "aside"; stop() }
        override fun remote(key: RemoteKey, value: Long): String? {
            val wait = slowMs
            slowMs = 0
            Thread.sleep(wait)
            log += if (key == RemoteKey.SEEK_TO) "$key $value" else "$key"
            when (key) {
                RemoteKey.PLAY -> if (!playing.value) { at(from); playing.value = true; tell() }
                RemoteKey.PAUSE -> stop()
                RemoteKey.NEXT -> go(index + 1)
                RemoteKey.PREVIOUS -> go(index - 1)
                RemoteKey.SEEK_TO -> seek(value)
                else -> error("not for the live view: $key")
            }
            return null
        }
        override fun secretFor(device: String): String? = null
        override fun savePairing(device: String, name: String, secret: String) = Unit
        override fun forget(device: String) = Unit
        override fun showCode(code: String?, from: String) = Unit

        val pairings = MemorySyncPairings().apply { pair(peer, key); mark(Marked(peer, peerName)); others.forEach { pair(it, key); mark(Marked(it, it)) } }
        val node = SyncNode(
            { device }, kind, pairings, MutableStateFlow(SyncHome(home, 8)), { net.discovery() }, scope,
            SyncLimits(connectMs = 1_000), port = 0, allowLoopback = true, browseAlways = kind == SyncIds.KIND_COMPUTER,
        )
        val gate = SyncAccountGate({ account }, pairings)
        val link = LiveLink(node, gate, pairings, this, player, this.on, this.shown, app, computers = kind == SyncIds.KIND_PHONE, times, ::clock)

        /** Live view requests that came in, and sessions (each starts with its account check). */
        val asked = AtomicInteger()
        val sessions = AtomicInteger()
        @Volatile var syncMs = 0L
        val sync = SyncLinkTransport(node, gate, scope, findMs = 4_000)

        init {
            devices += this
            val answering = answers?.invoke(link) ?: link
            val counted = SyncHandler { p, b -> asked.incrementAndGet(); answering.onRequest(p, b) }
            val all = SyncRounds.handler({ _, b -> delay(syncMs); "$device:".toByteArray() + b }, gate, if (live) counted else null)
            node.handler = SyncHandler { p, b ->
                if (b.firstOrNull() == '{'.code.toByte()) sessions.incrementAndGet()
                all.onRequest(p, b)
            }
            node.start()
            if (live) link.start()
        }

        val state get() = link.state.value
        val sees get() = state.now
    }

    private fun phone(off: Long = 0, on: Boolean = true, shown: Boolean = true, times: LiveTimes = this.times) =
        Device("phone-1", SyncIds.KIND_PHONE, "pc-1", "My PC", off, on, shown, times = times)
    private fun computer(off: Long = 0, on: Boolean = true, shown: Boolean = true, live: Boolean = true, answers: ((LiveLink) -> SyncHandler)? = null) =
        Device("pc-1", SyncIds.KIND_COMPUTER, "phone-1", "Pixel", off, on, shown, live, answers = answers)

    private fun songs(tag: String, n: Int = 5) = List(n) { Song(tag.repeat(10) + it, "Song $tag$it", listOf(ArtistRef("Artist $tag")), durationSec = 200) }

    private fun until(what: String, ms: Long = 8_000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) { if (System.nanoTime() > end) throw AssertionError("timed out: $what"); Thread.sleep(5) }
    }

    private fun took(block: () -> Unit): Long { val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1_000_000 }

    /** A session from [d] to its other device, by hand. */
    private fun <T> raw(d: Device, check: Boolean = true, block: suspend (SyncConversation) -> T): T = runBlocking {
        val other = d.pairings.peers.value.single().id
        fun there() = d.node.peers().value.firstOrNull() ?: d.node.lastKnown(other)
        // (A hidden phone doesn't look by itself.)
        val look = scope.launch { d.node.peers().collect {} }
        until("found") { there() != null }
        d.node.session(there()!!) { c -> look.cancel(); if (check) d.gate.call(other, c); block(c) }
    }
    private fun frame(json: String) = byteArrayOf(SyncRounds.LIVE) + json.toByteArray()
    private suspend fun SyncConversation.say(json: String) = LiveWire.say(exchange(frame(json)).drop(1).toByteArray(), queue = true)

    private fun closeAll() {
        devices.forEach { it.shown.value = false; it.node.close(); it.app.cancel() }
        devices.clear()
    }

    // ------------------------------------------------------------ Seeing

    @Test fun aChangeReachesTheWatcherAtOnce() {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"), at = 1, ms = 30_000)
        until("shown") { phone.sees?.playing == true }
        val now = (phone.state as LiveState.Elsewhere).now
        assertEquals(LiveDevice("pc-1", "My PC", computer = true), now.device)
        assertEquals("Song a1", now.song.title)
        assertEquals(listOf("Song a2", "Song a3", "Song a4"), now.coming.map { it.title })
        assertEquals(50, now.volume)
        assertFalse(now.buffering)
        // The watch is held 25 s: what follows comes from its being answered, not from asking again.
        fun within(what: String, act: () -> Unit, seen: () -> Boolean) {
            Thread.sleep(150)
            act()
            val ms = took { until(what, 3_000, seen) }
            assertTrue("$what took $ms ms", ms < 1_000)
        }
        within("the next song", { pc.go(2) }) { phone.sees?.song?.title == "Song a2" }
        within("a seek", { pc.seek(90_000) }) { phone.sees!!.clock.position(phone.clock()) > 89_000 }
        within("a pause", { pc.stop() }) { phone.sees?.playing == false }
        assertTrue("paused over there, it stays to be played on", phone.state is LiveState.Elsewhere)
        assertTrue("${pc.asked.get()} requests", pc.asked.get() < 12)
        // The other way round, a phone's music on the computer.
        phone.start(songs("b"))
        until("the computer sees the phone") { (pc.state as? LiveState.Elsewhere)?.now?.song?.title == "Song b0" }
        assertEquals(LiveDevice("phone-1", "Pixel", computer = false), pc.sees!!.device)
    }

    /** Both watch, held, and buttons are pressed: sync's rounds go both ways at their own pace, and the other way round. */
    @Test fun aHeldWatchAndSyncNeverWaitForEachOther() = runBlocking {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"))
        until("both watch") { phone.sees != null && phone.asked.get() > 0 }
        assertEquals(LiveResult.Done, phone.link.setVolume(30))
        repeat(3) {
            val ms = took {
                runBlocking {
                    assertEquals("pc-1:hi", phone.sync.exchange(Marked("pc-1", "My PC"), "hi".toByteArray()).decodeToString())
                    assertEquals("phone-1:yo", pc.sync.exchange(Marked("phone-1", "Pixel"), "yo".toByteArray()).decodeToString())
                }
            }
            assertTrue("two rounds took $ms ms", ms < 1_500)
        }
        assertTrue("${pc.node.connections} connections", pc.node.connections <= SyncServer.MAX_LINKS_PER_ADDRESS)
        // A sync round that takes its time holds nothing up here.
        pc.syncMs = 3_000
        val round = scope.async { phone.sync.exchange(Marked("pc-1", "My PC"), "slow".toByteArray()) }
        delay(200)
        pc.go(3)
        val ms = took { until("seen while sync is busy") { phone.sees?.song?.title == "Song a3" } }
        assertTrue("$ms ms", ms < 1_000)
        assertEquals(LiveResult.Done, phone.link.pause())
        assertFalse(round.isCompleted)
        assertEquals("pc-1:slow", round.await().decodeToString())
    }

    @Test fun whatPlaysHereAlwaysWins() {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"))
        until("elsewhere") { phone.state is LiveState.Elsewhere }
        phone.start(songs("b"))
        until("also") { phone.state is LiveState.Also }
        assertEquals("Song a0", phone.sees?.song?.title)
        phone.stop()
        until("back to the other one") { phone.state is LiveState.Elsewhere }
        pc.stop()
        until("paused there, still shown") { phone.sees?.playing == false }
        phone.start()
        until("gone once something plays here") { phone.state == LiveState.None }
        phone.stop()
        Thread.sleep(200)
        assertEquals("and it doesn't come back for a song paused there", LiveState.None, phone.state)
        assertEquals("nobody was told to do anything", emptyList<String>(), phone.log + pc.log)
    }

    /** Stopped and started again in a blink: what was read in between never stays. */
    @Test fun aBlinkBetweenTwoSongsIsPutRight() {
        val phone = phone(); val pc = computer()
        phone.start(songs("b")); pc.start(songs("a"))
        until("also") { phone.state is LiveState.Also && pc.state is LiveState.Also }
        phone.blinks = true
        pc.go(1)
        until("the next one") { phone.sees?.song?.title == "Song a1" }
        phone.blinks = false
        until("it still plays here", 1_000) { phone.state is LiveState.Also }
    }

    /** The same, read for the answer to a watch: the device isn't taken for idle, and goes on being shown. */
    @Test fun aBlinkIsNotIdle() {
        val phone = phone(shown = false, times = times.copy(holdMs = 300)); val pc = computer()
        phone.start(songs("b"))
        until("shown") { pc.sees?.playing == true }
        phone.blinks = true
        until("seen in the blink") { pc.sees?.playing == false }
        Thread.sleep(700)
        phone.blinks = false
        until("shown again") { pc.sees?.playing == true }
    }

    @Test fun bothStartingAtOnceOnlyShowEachOther() {
        val phone = phone(); val pc = computer()
        repeat(3) {
            scope.launch { phone.start(songs("b")) }
            scope.launch { pc.start(songs("a")) }
            until("both see both") { phone.state is LiveState.Also && pc.state is LiveState.Also }
            Thread.sleep(300)
            assertTrue(phone.playing.value && pc.playing.value)
            val asked = phone.asked.get() + pc.asked.get()
            Thread.sleep(500)
            assertEquals("no round and round", asked, phone.asked.get() + pc.asked.get())
            phone.stop(); pc.stop()
            until("both know") { phone.sees?.playing != true && pc.sees?.playing != true }
        }
        assertEquals(emptyList<String>(), phone.log + pc.log)
    }

    /** The two clocks disagree by an hour: the place is right all the same, and runs by itself. */
    @Test fun thePlaceIsRightWithClocksAnHourApart() {
        for (off in listOf(3_600_000L, -3_600_000L)) {
            val phone = phone(); val pc = computer(off)
            pc.start(songs("a"), ms = 30_000)
            until("shown") { phone.sees?.playing == true }
            val asked = pc.asked.get()
            repeat(4) {
                val apart = phone.sees!!.clock.position(phone.clock()) - pc.place()
                assertTrue("$apart ms apart", kotlin.math.abs(apart) < 400)
                Thread.sleep(250)
            }
            assertTrue("without asking", pc.asked.get() - asked <= 1)
            closeAll()
        }
    }

    // ------------------------------------------------------------ The controls

    @Test fun everyControlWorks() = runBlocking {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"))
        until("shown") { phone.sees?.playing == true }
        suspend fun press(what: String, r: suspend () -> LiveResult, done: () -> Boolean) { assertEquals(what, LiveResult.Done, r()); until(what) { done() } }
        press("pause", { phone.link.pause() }) { !pc.playing.value && phone.sees?.playing == false }
        press("play", { phone.link.play() }) { pc.playing.value && phone.sees?.playing == true }
        press("next", { phone.link.next() }) { phone.sees?.song?.title == "Song a1" }
        press("previous", { phone.link.previous() }) { phone.sees?.song?.title == "Song a0" }
        press("seek", { phone.link.seekTo(60_000) }) { phone.sees!!.clock.position(phone.clock()) in 59_500..65_000 }
        press("volume", { phone.link.setVolume(80) }) { phone.sees?.volume == 80 }
        val coming = phone.sees!!.coming
        press("a coming song", { phone.link.playComing(2, coming[2]) }) { phone.sees?.song?.title == "Song a3" }
        assertEquals(listOf("PAUSE", "PLAY", "NEXT", "PREVIOUS", "SEEK_TO 60000", "volume 80", "pick 3"), pc.log)
        // The queue moved on since it was drawn: by the song, not by its old place; and one that's gone isn't played.
        pc.go(0); until("back") { phone.sees?.song?.title == "Song a0" }
        assertEquals(LiveResult.Done, phone.link.playComing(0, coming[2]))
        assertEquals("pick 3", pc.log.last())
        assertEquals(LiveResult.Failed(LiveWhy.GONE), phone.link.playComing(0, coming[0]))
        // One session for them all, beside the watch's.
        assertTrue("${pc.sessions.get()} sessions", pc.sessions.get() <= 3)
    }

    @Test fun whileDraggingOnlyTheLastPlaceIsSent() = runBlocking {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"))
        until("shown") { phone.sees != null }
        pc.slowMs = 300
        // One after another from one thread, as a screen does.
        val all = (1..30).map { i -> async { phone.link.seekTo(i * 1_000L) }.also { delay(5) } }
        all.forEach { assertEquals(LiveResult.Done, it.await()) }
        assertEquals("SEEK_TO 30000", pc.log.last())
        assertTrue("sent ${pc.log}", pc.log.size <= 15)
    }

    /** The first answer comes too late, so it's asked again under the same id: one song on, not two. */
    @Test fun aButtonAskedTwiceIsDoneOnce() = runBlocking {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"))
        until("shown") { phone.sees != null }
        pc.slowMs = times.answerMs + 400
        assertEquals(LiveResult.Done, phone.link.next())
        Thread.sleep(300)
        assertEquals(listOf("NEXT"), pc.log)
        raw(phone) { c -> repeat(3) { assertNull(c.say("""{"op":"do","id":"0123456789ab","key":"NEXT"}""").no) } }
        assertEquals(listOf("NEXT", "NEXT"), pc.log)
    }

    /** Its session is dropped halfway through: it's done once all the same, and asked again it's answered as done. */
    @Test fun aButtonWhoseSessionIsDroppedIsDoneAndAnswered() = runBlocking {
        val pc = computer(shown = false)
        pc.start(songs("a"))
        pc.volumeMs = 300
        val from = com.prism.music.sync.link.SyncPeer("phone-1", "Pixel")
        val ask = """{"op":"do","id":"0123456789ab","key":"VOLUME","value":80}""".toByteArray()
        val first = scope.launch { pc.link.onRequest(from, ask) }
        delay(100)
        first.cancel()
        assertNull("not a failure kept", LiveWire.say(pc.link.onRequest(from, ask)).no)
        assertEquals(listOf("volume 80"), pc.log)
    }

    /** The app goes away with buttons still in line, or one is pressed after it: nobody waits for ever. */
    @Test fun everyButtonIsAnswered() = runBlocking {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"))
        until("shown") { phone.sees != null }
        pc.slowMs = 900
        val all = List(4) { async { phone.link.next() } }
        delay(100)
        phone.app.cancel()
        val results = kotlinx.coroutines.withTimeoutOrNull(3_000) { all.map { it.await() } }
        assertEquals(List(4) { LiveResult.Failed(LiveWhy.NO_ANSWER) }, results)
    }

    /** A volume dragged over there: about four answers a second, and the last one always comes. */
    @Test fun aDraggedVolumeIsToldAFewTimesASecond() {
        val phone = phone(times = times.copy(gapMs = LiveTimes().gapMs)); val pc = computer()
        pc.start(songs("a"))
        until("shown") { phone.sees != null }
        Thread.sleep(300)
        val before = pc.asked.get()
        val ms = took { repeat(100) { pc.level = it % 90; pc.seek(pc.place()); Thread.sleep(10) } }
        pc.level = 93; pc.seek(pc.place())
        until("the last one") { phone.sees?.volume == 93 }
        val told = pc.asked.get() - before
        assertTrue("$told answers in $ms ms", told <= ms / 250 + 3)
    }

    // ------------------------------------------------------------ Play here

    private fun onlyOnePlays() = assertEquals("exactly one plays", 1, devices.count { it.playing.value })

    @Test fun playHereBothWays() = runBlocking {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"), at = 1, ms = 40_000)
        until("shown") { phone.state is LiveState.Elsewhere }
        phone.startMs = 400
        val r = scope.async { phone.link.playHere() }
        delay(250)
        assertTrue("there until it's heard here", pc.playing.value)
        assertEquals(LiveResult.Done, r.await())
        onlyOnePlays()
        assertTrue(phone.playing.value && phone.index == 1 && phone.place() in 40_000..43_000)
        assertEquals(listOf("take from My PC", "heard"), phone.log)
        assertEquals(listOf("aside"), pc.log)
        until("its own player again") { phone.state == LiveState.None }
        until("the computer shows the phone now") { (pc.state as? LiveState.Elsewhere)?.now?.playing == true }
        assertEquals(LiveResult.Done, pc.link.playHere())
        onlyOnePlays()
        assertTrue(pc.playing.value)
    }

    @Test fun playHereThatDoesntStartLeavesItThere() = runBlocking {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"))
        until("shown") { phone.state is LiveState.Elsewhere }
        phone.starts = "No connection"
        assertEquals(LiveResult.Failed(LiveWhy.DIDNT_START, "No connection"), phone.link.playHere())
        phone.starts = ""
        assertEquals(LiveResult.Failed(LiveWhy.DIDNT_START), phone.link.playHere())
        onlyOnePlays()
        assertTrue(pc.playing.value && pc.log.isEmpty())
        assertTrue("still shown", phone.state is LiveState.Elsewhere)
    }

    /**
     * It plays here, but no answer comes, and the other one plays on: it may never have heard of it, or be fading out. It
     * plays on here too, and shows. (Until 20 Dec it stopped here when the other one said it played: see the next test.)
     */
    @Test fun playHereWithoutAnAnswerPlaysOnHere() = runBlocking {
        val phone = phone()
        val pc = computer(answers = { link -> SyncHandler { p, b -> if ("\"taken\"" in b.decodeToString()) { delay(times.answerMs + 100); error("lost") } else link.onRequest(p, b) } })
        pc.start(songs("a"))
        until("shown") { phone.state is LiveState.Elsewhere }
        assertEquals(LiveResult.Done, phone.link.playHere())
        assertTrue(phone.playing.value && pc.playing.value)
        until("shown as also playing") { phone.state is LiveState.Also }
    }

    /** The answer is lost while the other one fades out, still playing as far as it says. (Both went silent.) */
    @Test fun playHereWithItsAnswerLostDuringTheFade() = runBlocking {
        val phone = phone(times = times.copy(tellMs = 300))
        val pc = computer(answers = { link ->
            SyncHandler { p, b ->
                if ("\"taken\"" in b.decodeToString()) { scope.launch { link.onRequest(p, b) }; delay(times.answerMs + 100); error("lost") }
                link.onRequest(p, b)
            }
        })
        pc.fadeMs = 2_500
        pc.start(songs("a"))
        until("shown") { phone.state is LiveState.Elsewhere }
        assertEquals(LiveResult.Done, phone.link.playHere())
        assertTrue("it's fading out", pc.playing.value)
        until("silent there") { !pc.playing.value }
        onlyOnePlays()
        assertTrue(phone.playing.value)
    }

    /** This one's queue is being read for another device while a whole Play here goes by on it: that queue isn't its music any more. */
    @Test fun aQueueReadBeforeAWholePlayHereIsntGivenAway() = runBlocking {
        val phone = phone(); val pc = computer()
        phone.start(songs("b")); pc.start(songs("a"))
        until("shown") { pc.state is LiveState.Also }
        val reading = java.util.concurrent.CountDownLatch(1)
        val read = java.util.concurrent.CountDownLatch(1)
        pc.reading = { pc.reading = {}; reading.countDown(); read.await() }
        raw(phone) { c ->
            val take = scope.async { c.say("""{"op":"take","id":"dddddddd"}""") }
            reading.await()
            assertEquals(LiveResult.Done, pc.link.playHere())
            read.countDown()
            assertEquals(LiveWire.BUSY, take.await().no)
            assertEquals(LiveWire.GONE, c.say("""{"op":"taken","id":"dddddddd"}""").no)
        }
        assertFalse("aside" in pc.log)
        assertTrue(pc.playing.value)
        onlyOnePlays()
    }

    private suspend fun never(): ByteArray { CompletableDeferred<Unit>().await(); error("never") }

    /** The answer to "it plays here now" is lost once: asked again, it's the same one, and one device plays. */
    @Test fun playHereWithALostAnswer() = runBlocking {
        val phone = phone()
        val told = AtomicInteger()
        val pc = computer(answers = { link ->
            SyncHandler { p, b -> link.onRequest(p, b).also { if ("\"taken\"" in b.decodeToString() && told.getAndIncrement() == 0) never() } }
        })
        pc.start(songs("a"))
        until("shown") { phone.state is LiveState.Elsewhere }
        assertEquals(LiveResult.Done, phone.link.playHere())
        onlyOnePlays()
        assertTrue(phone.playing.value)
        assertEquals(2, told.get())
        assertEquals(listOf("aside"), pc.log)
    }

    /** It stopped there and everything after that was lost: it plays on here. (It stopped here too: silence on both.) */
    @Test fun playHereWhoseEveryAnswerIsLostPlaysOnHere() = runBlocking {
        val phone = phone()
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        val pc = computer(shown = false, answers = { link ->
            SyncHandler { p, b ->
                if (gone.get()) never()
                link.onRequest(p, b).also { if ("\"taken\"" in b.decodeToString()) { gone.set(true); never() } }
            }
        })
        pc.start(songs("a"))
        until("shown") { phone.state is LiveState.Elsewhere }
        assertEquals(LiveResult.Done, phone.link.playHere())
        assertTrue("it was told, and stopped", !pc.playing.value)
        onlyOnePlays()
        assertTrue(phone.playing.value)
    }

    /** "It plays here now" is on its way when the time for saying it is up: its answer is waited for. */
    @Test fun playHereAnsweredAtTheLastMoment() = runBlocking {
        val phone = phone(times = times.copy(tellMs = 500))
        val pc = computer(answers = { link -> SyncHandler { p, b -> if ("\"taken\"" in b.decodeToString()) delay(800); link.onRequest(p, b) } })
        pc.start(songs("a"))
        until("shown") { phone.state is LiveState.Elsewhere }
        assertEquals(LiveResult.Done, phone.link.playHere())
        Thread.sleep(600)
        onlyOnePlays()
        assertTrue(phone.playing.value)
    }

    @Test fun playHereWhoseQueueIsLostOnTheWayIsAskedAgain() = runBlocking {
        val phone = phone()
        val takes = AtomicInteger()
        val pc = computer(answers = { link ->
            SyncHandler { p, b -> link.onRequest(p, b).also { if ("\"take\"" in b.decodeToString() && takes.getAndIncrement() == 0) never() } }
        })
        pc.start(songs("a"))
        until("shown") { phone.state is LiveState.Elsewhere }
        assertEquals(LiveResult.Done, phone.link.playHere())
        assertEquals(2, takes.get())
        onlyOnePlays()
        assertTrue(phone.playing.value)
        assertEquals(listOf("aside"), pc.log)
    }

    @Test fun theSwitchTurnedOffDuringPlayHereLeavesOnePlaying() = runBlocking {
        for (here in listOf(true, false)) {
            val phone = phone(); val pc = computer()
            pc.start(songs("a"))
            until("shown") { phone.state is LiveState.Elsewhere }
            phone.startMs = 300
            val r = scope.async { phone.link.playHere() }
            until("on its way") { phone.log.isNotEmpty() }
            (if (here) phone else pc).on.value = false
            assertEquals(LiveResult.Failed(LiveWhy.NO_ANSWER), r.await())
            onlyOnePlays()
            assertTrue("it never stopped there", pc.playing.value)
            closeAll()
        }
    }

    /** Both play, and Play here is pressed on both at about the same time: never silence on both. */
    @Test fun playHerePressedOnBothAtOnce() = runBlocking {
        val phone = phone(); val pc = computer()
        for (apart in listOf(0L, 0L, 5L, 20L, 60L)) {
            phone.startMs = 30; pc.startMs = 30
            phone.start(songs("b")); pc.start(songs("a"))
            until("both see both") { phone.state is LiveState.Also && pc.state is LiveState.Also }
            val a = scope.async { phone.link.playHere() }
            delay(apart)
            val b = scope.async { pc.link.playHere() }
            val done = listOf(a.await(), b.await())
            assertTrue("silence on both: $done", phone.playing.value || pc.playing.value)
            if (LiveResult.Done in done) onlyOnePlays()
        }
    }

    /** A queue given away counts until it's taken, until a newer one is, or until Play here is pressed on this side. */
    @Test fun aQueueGivenAwayBeforeAPlayHereHereCountsNoMore() = runBlocking {
        val phone = phone(); val pc = computer()
        phone.start(songs("b"))
        until("shown") { pc.state is LiveState.Elsewhere }
        pc.start(songs("a"))
        raw(phone) { c ->
            assertNull(c.say("""{"op":"take","id":"aaaaaaaa"}""").no)
            assertNull(c.say("""{"op":"take","id":"bbbbbbbb"}""").no)
            assertEquals("the one before", LiveWire.GONE, c.say("""{"op":"taken","id":"aaaaaaaa"}""").no)
            pc.starts = ""
            assertEquals(LiveResult.Failed(LiveWhy.DIDNT_START), pc.link.playHere())
            assertEquals("from before Play here", LiveWire.GONE, c.say("""{"op":"taken","id":"bbbbbbbb"}""").no)
            assertFalse("aside" in pc.log)
            assertNull(c.say("""{"op":"take","id":"cccccccc"}""").no)
            assertNull("the newest", c.say("""{"op":"taken","id":"cccccccc"}""").no)
            assertTrue("aside" in pc.log)
        }
    }

    @Test fun aScreenThatClosesDoesntCutPlayHereShort() = runBlocking {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"))
        until("shown") { phone.state is LiveState.Elsewhere }
        phone.startMs = 400
        val screen = CoroutineScope(Dispatchers.IO)
        screen.launch { phone.link.playHere() }
        until("on its way") { phone.log.isNotEmpty() }
        screen.cancel()
        until("moved over") { phone.playing.value && !pc.playing.value }
    }

    @Test fun whatCantMoveStays() = runBlocking {
        val phone = phone(); val pc = computer()
        pc.start(listOf(Song(Song.LOCAL_PREFIX + "C:/x.flac", "My recording")) + songs("a"))
        until("shown") { phone.state is LiveState.Elsewhere }
        assertNull(phone.sees!!.song.id)
        assertEquals(LiveResult.Failed(LiveWhy.STAYS), phone.link.playHere())
        assertTrue(pc.playing.value && !phone.playing.value)
        // While music comes here, none is given away from here; and "it plays there now" counts only for what was given.
        pc.go(1); until("a song") { phone.sees?.song?.title == "Song a0" }
        phone.startMs = 600
        val r = scope.async { phone.link.playHere() }
        until("on its way") { phone.log.isNotEmpty() }
        raw(pc) { c ->
            assertEquals(LiveWire.BUSY, c.say("""{"op":"take","id":"0123456789ab"}""").no)
            assertEquals(LiveWire.GONE, c.say("""{"op":"taken","id":"0123456789ab"}""").no)
        }
        assertEquals(LiveResult.Done, r.await())
        onlyOnePlays()
        assertTrue(phone.playing.value)
    }

    // ------------------------------------------------------------ When it asks, and when not

    /** A Prism 1.9.0 at the other end: asked once, nothing shown, and sync as ever. */
    @Test fun anOlderPrismIsAskedOnceAndSyncGoesOn() = runBlocking {
        val phone = phone(); val pc = computer(live = false)
        pc.start(songs("a"))
        until("tried") { pc.sessions.get() > 0 }
        Thread.sleep(1_500)
        assertEquals("one session, then quiet", 1, pc.sessions.get())
        assertEquals(LiveState.None, phone.state)
        assertEquals(LiveResult.Failed(LiveWhy.NOTHING_SHOWN), phone.link.pause())
        assertEquals("pc-1:hi", phone.sync.exchange(Marked("pc-1", "My PC"), "hi".toByteArray()).decodeToString())
        assertEquals("phone-1:yo", pc.sync.exchange(Marked("phone-1", "Pixel"), "yo".toByteArray()).decodeToString())
        // Nor when music starts here: it never asked.
        val sessions = pc.sessions.get()
        repeat(2) { phone.start(songs("b")); Thread.sleep(300); phone.stop(); Thread.sleep(100) }
        assertEquals("nothing new", sessions, pc.sessions.get())
        // In the very session the question was asked in, too.
        raw(phone) { c ->
            val e = runCatching { c.exchange(frame("""{"op":"watch"}""")) }.exceptionOrNull() as SyncException
            assertEquals(SyncException.Reason.REMOTE, e.reason)
            assertEquals("pc-1:on", c.exchange(byteArrayOf(SyncRounds.DATA) + "on".toByteArray()).drop(1).toByteArray().decodeToString())
        }
    }

    @Test fun theSwitchOffOnEitherSide() = runBlocking {
        val phone = phone(); val pc = computer(on = false)
        pc.start(songs("a")); phone.start(songs("b"))
        until("asked") { pc.asked.get() > 0 }
        Thread.sleep(1_000)
        assertEquals("a no, once", 1, pc.asked.get())
        assertEquals("off: it asks for nothing", 0, phone.asked.get())
        assertEquals(LiveState.None to LiveState.None, phone.state to pc.state)
        raw(phone) { c ->
            for (ask in listOf(""""op":"watch"""", """"op":"do","id":"0123456789ab","key":"NEXT"""", """"op":"take","id":"0123456789ab"""")) {
                val say = c.say("{$ask}")
                assertEquals(LiveWire.OFF, say.no)
                assertNull(say.now); assertNull(say.snapshot)
            }
        }
        assertEquals(emptyList<String>(), pc.log)
        // On there now: it asks here, and that's word enough to ask it again.
        pc.on.value = true
        until("both see each other") { phone.state is LiveState.Also && pc.state is LiveState.Also }
        // Off here: gone at once, and what's held here for the other ends with a no.
        phone.on.value = false
        until("gone") { phone.state == LiveState.None }
        until("there too") { pc.state == LiveState.None }
        assertEquals(LiveResult.Failed(LiveWhy.NOTHING_SHOWN), phone.link.play())
    }

    @Test fun hiddenItAsksForNothing() {
        val phone = phone(shown = false); val pc = computer(shown = false)
        pc.start(songs("a"))
        Thread.sleep(600)
        assertEquals("never shown, never asked", 0, pc.sessions.get() + phone.sessions.get())
        assertFalse("nor looked for", phone.node.browsing)
        phone.shown.value = true
        until("shown") { phone.sees != null }
        // A screen turned round isn't a hidden app.
        val sessions = pc.sessions.get()
        phone.shown.value = false; Thread.sleep(30); phone.shown.value = true
        Thread.sleep(300)
        assertEquals(sessions, pc.sessions.get())
        phone.shown.value = false
        until("hidden") { phone.state == LiveState.None }
        val asked = pc.asked.get()
        repeat(3) { pc.go(it + 1); Thread.sleep(150) }
        assertEquals("nothing asked while hidden", asked to sessions, pc.asked.get() to pc.sessions.get())
        assertFalse(phone.node.browsing)
        phone.shown.value = true
        val ms = took { until("back") { phone.sees?.song?.title == "Song a3" } }
        assertTrue("$ms ms", ms < 2_000)
    }

    /**
     * Paused and out of sight there, it's left alone: no sessions, no requests, nothing held, until it plays again (then
     * at once), is opened, or is announced anew. On the code before it was asked every 25 s (here: 300 ms).
     */
    @Test fun anIdleDeviceIsLeftAloneUntilItShowsItself() {
        val short = times.copy(holdMs = 300)
        val phone = phone(times = short)
        val pc = Device("pc-1", SyncIds.KIND_COMPUTER, "phone-1", "Pixel", shown = false, times = short)
        pc.queue = songs("a")
        until("asked") { pc.asked.get() > 0 }
        fun quiet(what: String) {
            until("$what: the session is closed") { pc.node.connections == 0 }
            val before = pc.asked.get() to pc.sessions.get()
            Thread.sleep(1_200)
            assertEquals(what, before, pc.asked.get() to pc.sessions.get())
        }
        quiet("idle from the start")
        assertEquals("a song that only lies there", LiveState.None, phone.state)
        repeat(2) { n ->
            val ms = took { pc.start(songs("a"), at = n); until("seen again") { phone.sees?.song?.title == "Song a$n" && phone.sees?.playing == true } }
            assertTrue("$ms ms", ms < 2_000)
            Thread.sleep(400)
            pc.stop()
            until("paused") { phone.sees?.playing == false }
            quiet("paused")
            assertTrue("still there to be played on", phone.state is LiveState.Elsewhere)
        }
        // Its controls work without a watch, and what they start shows.
        assertEquals(LiveResult.Done, runBlocking { phone.link.play() })
        until("playing") { phone.sees?.playing == true }
        pc.stop()
        until("paused") { phone.sees?.playing == false }
        quiet("paused from afar")
        // Opened there: watched again, and held for as long as it's open.
        val asked = pc.asked.get()
        pc.shown.value = true
        until("watched again") { pc.asked.get() > asked + 2 }
        pc.shown.value = false
        quiet("closed again")
    }

    /** It plays again, but nobody's looking here any more: it's told so once, and then keeps it to itself. */
    @Test fun aDeviceNobodyWatchesAnyMoreIsToldOnce() {
        val short = times.copy(holdMs = 300, lineMs = 100)
        val phone = phone(times = short)
        val pc = Device("pc-1", SyncIds.KIND_COMPUTER, "phone-1", "Pixel", shown = false, times = short)
        pc.queue = songs("a")
        until("left alone") { pc.asked.get() > 0 && pc.node.connections == 0 }
        phone.shown.value = false
        Thread.sleep(300)
        pc.start()
        until("told") { phone.asked.get() == 1 }
        Thread.sleep(200)
        pc.stop(); pc.start()
        Thread.sleep(400)
        assertEquals("not again", 1, phone.asked.get())
        assertEquals(1, pc.sessions.get())
        // Back on screen there, it's found by itself.
        phone.shown.value = true
        until("shown") { phone.sees?.playing == true }
    }

    /** Unpaired, it's forgotten here at once: paired again later, it isn't told of music it didn't ask about since. */
    @Test fun anUnpairedDeviceIsToldNothing() {
        val short = times.copy(holdMs = 300, lineMs = 100)
        val phone = phone(times = short)
        val pc = Device("pc-1", SyncIds.KIND_COMPUTER, "phone-1", "Pixel", shown = false, times = short)
        pc.queue = songs("a")
        until("left alone") { pc.asked.get() > 0 && pc.node.connections == 0 }
        pc.pairings.forget("phone-1")
        until("not listening") { net.ads.size == 1 }
        pc.pairings.apply { pair("phone-1", key); mark(Marked("phone-1", "Pixel")) }
        until("listening again") { net.ads.size == 2 }
        pc.start()
        Thread.sleep(600)
        assertEquals(0, phone.asked.get())
        // Looked at from there again, it is.
        phone.shown.value = false; Thread.sleep(250); phone.shown.value = true
        until("shown") { phone.sees?.playing == true }
    }

    /**
     * Unpaired there while it fades out for this one, it has stopped all the same: the music plays on here, not nowhere.
     * (Paired with another too, so it goes on listening and does answer.)
     */
    @Test fun unpairedWhileItStepsAsideTheMusicPlaysOnHere() {
        val phone = phone()
        val pc = Device("pc-1", SyncIds.KIND_COMPUTER, "phone-1", "Pixel", others = listOf("tablet-1"))
        pc.start(songs("a"))
        until("shown") { phone.sees?.playing == true }
        pc.fadeMs = 600
        val r = scope.async { phone.link.playHere() }
        until("heard here") { "heard" in phone.log }
        Thread.sleep(200)
        pc.pairings.forget("phone-1")
        runBlocking { r.await() }
        assertTrue("it stopped there", "aside" in pc.log)
        assertTrue("it plays on here", phone.playing.value)
        assertFalse("aside" in phone.log)
    }

    /** Resting on an idle phone, a computer hears it announced anew (Prism started there, or it came home) and asks again. */
    @Test fun aNewAnnouncementEndsTheRest() {
        val short = times.copy(holdMs = 300)
        val pc = Device("pc-1", SyncIds.KIND_COMPUTER, "phone-1", "Pixel", times = short)
        val phone = phone(shown = false, times = short)
        phone.queue = songs("b")
        until("at rest") { phone.asked.get() > 0 && phone.node.connections == 0 }
        Thread.sleep(500)
        val before = phone.asked.get()
        phone.node.announceAgain()
        until("asked again", 2_000) { phone.asked.get() > before }
        until("at rest again") { phone.node.connections == 0 }
        Thread.sleep(500)
        assertEquals("once", before + 1, phone.asked.get())
        assertEquals(LiveState.None, pc.state)
    }

    @Test fun aPausedSongGoesOutOfSightInItsTime() {
        val short = times.copy(holdMs = 200, pausedMs = 900)
        val phone = phone(times = short)
        val pc = Device("pc-1", SyncIds.KIND_COMPUTER, "phone-1", "Pixel", shown = false, times = short)
        pc.start(songs("a"))
        until("shown") { phone.sees?.playing == true }
        Thread.sleep(300)
        pc.stop()
        until("paused") { phone.sees?.playing == false }
        val ms = took { until("out of sight") { phone.state == LiveState.None } }
        assertTrue("$ms ms", ms in 500..1_500)
    }

    /** A break is bridged for [LiveTimes.graceMs]: the song stays up, its clock running, then goes. */
    @Test fun aBreakIsBridgedForAMoment() {
        val phone = phone(times = times.copy(graceMs = 1_000)); val pc = computer()
        pc.start(songs("a"))
        until("shown") { phone.sees?.playing == true }
        pc.shown.value = false
        pc.node.close()
        Thread.sleep(500)
        assertEquals("still there", true, phone.sees?.playing)
        val ms = took { until("gone") { phone.state == LiveState.None } }
        assertTrue("$ms ms", ms in 100..2_000)
    }

    /** Two computers play: the one shown stays shown while it plays, then the other one is. */
    @Test fun oneOfTwoDevicesPlayingIsShown() = runBlocking {
        val phone = Device("phone-1", SyncIds.KIND_PHONE, "pc-1", "My PC", others = listOf("pc-2"))
        val pc = computer()
        val laptop = Device("pc-2", SyncIds.KIND_COMPUTER, "phone-1", "Pixel")
        pc.start(songs("a"))
        until("the first") { phone.sees?.device?.id == "pc-1" }
        laptop.start(songs("c"))
        until("both are watched") { laptop.asked.get() > 1 }
        Thread.sleep(150)
        assertEquals("it doesn't jump", "pc-1", phone.sees?.device?.id)
        pc.stop()
        until("the other one") { phone.sees?.device?.id == "pc-2" }
        assertEquals("Song c0", phone.sees?.song?.title)
        // Its controls go to the one shown.
        assertEquals(LiveResult.Done, phone.link.next())
        assertEquals(listOf("NEXT"), laptop.log)
        assertEquals(emptyList<String>(), pc.log)
    }

    /** Signed in to another account there: the pairing is held back, and nothing of the live view passes either way. */
    @Test fun aPairingHeldBackByTheAccountCheckShowsNothing() {
        val phone = Device("phone-1", SyncIds.KIND_PHONE, "pc-1", "My PC", account = SyncIdentity.Known("one"))
        val pc = Device("pc-1", SyncIds.KIND_COMPUTER, "phone-1", "Pixel", account = SyncIdentity.Known("another"))
        pc.start(songs("a")); phone.start(songs("b"))
        until("held back") { "pc-1" in phone.pairings.suspended.value || "phone-1" in pc.pairings.suspended.value }
        Thread.sleep(800)
        assertEquals("no live view request got through", 0, pc.asked.get() + phone.asked.get())
        assertEquals(LiveState.None to LiveState.None, phone.state to pc.state)
        assertTrue("${pc.sessions.get()} + ${phone.sessions.get()} sessions", pc.sessions.get() + phone.sessions.get() <= 4)
    }

    /** A device this one isn't paired with (it has a key, not this one's): no session, no request, nothing shown. */
    @Test fun aDeviceThatIsntPairedGetsNothing() {
        val pc = computer()
        pc.start(songs("a"))
        val stranger = Device("phone-9", SyncIds.KIND_PHONE, "pc-1", "My PC")
        stranger.start(songs("b"))
        Thread.sleep(1_200)
        assertEquals(0, pc.sessions.get() + pc.asked.get() + stranger.asked.get())
        assertEquals(LiveState.None to LiveState.None, stranger.state to pc.state)
    }

    @Test fun aDeviceThatGoesAwayAndComesBack() {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"))
        until("shown") { phone.sees != null }
        pc.shown.value = false
        pc.node.close()
        until("gone") { phone.state == LiveState.None }
        // Away: after a few tries it isn't looked for any more.
        Thread.sleep(6_000)
        assertFalse(phone.node.browsing)
        Thread.sleep(1_500)
        assertFalse(phone.node.browsing)
        // (It asks after the phone as it opens; that's how the phone knows.)
        val again = computer()
        again.start(songs("c"))
        until("back") { phone.sees?.song?.title == "Song c0" }
    }

    /** Dropped sessions leave their watches held over there; the next one takes the place, so they never pile up. */
    @Test fun openedAgainAndAgainItNeverFillsTheLink() = runBlocking {
        val phone = phone(); val pc = computer(shown = false)
        pc.start(songs("a"))
        repeat(6) {
            phone.shown.value = true
            until("shown") { phone.sees != null }
            Thread.sleep(50)
            phone.shown.value = false
            until("hidden") { phone.state == LiveState.None }
            assertTrue("${pc.node.connections} connections", pc.node.connections <= 2)
        }
        assertEquals("pc-1:hi", phone.sync.exchange(Marked("pc-1", "My PC"), "hi".toByteArray()).decodeToString())
    }

    /** Unpaired here while the other one's watch is held here: what plays next isn't told. */
    @Test fun aDeviceForgottenMeanwhileHearsNothingMore() = runBlocking {
        val phone = phone(shown = false); val pc = computer(shown = false)
        // (Another pairing, so that the computer goes on listening.)
        pc.pairings.apply { pair("phone-2", "cd".repeat(32)); mark(Marked("phone-2", "Tablet")) }
        pc.start(songs("a"))
        raw(phone) { c ->
            val seq = c.say("""{"op":"watch"}""").seq
            val held = scope.async { c.say("""{"op":"watch","since":$seq}""") }
            delay(200)
            pc.pairings.forget("phone-1")
            pc.go(2)
            val say = held.await()
            assertEquals(LiveWire.OFF, say.no)
            assertNull(say.now)
            assertTrue("and the session is over", runCatching { c.say("""{"op":"watch"}""") }.isFailure)
        }
    }

    // ------------------------------------------------------------ What no Prism sends

    /** A paired device that asks again at once, on two sessions: each answer waits its turn, and the first doesn't. */
    @Test fun oneThatAsksWithoutWaitingIsMadeToWait() {
        val slow = times.copy(gapMs = 200)
        val phone = phone(shown = false)
        val pc = Device("pc-1", SyncIds.KIND_COMPUTER, "phone-1", "Pixel", shown = false, times = slow)
        pc.start(songs("a"))
        val first = raw(phone) { c -> took { runBlocking { c.say("""{"op":"watch"}""") } } }
        assertTrue("the first in $first ms", first < 200)
        val asked = pc.asked.get(); val reads = pc.reads.get()
        val ms = took {
            val end = System.nanoTime() + 1_500_000_000
            val two = List(2) { Thread { raw(phone) { c -> while (System.nanoTime() < end) c.say("""{"op":"watch"}""") } }.apply { start() } }
            two.forEach { it.join() }
        }
        val answers = pc.asked.get() - asked
        assertTrue("$answers answers in $ms ms", answers <= ms / 200 + 3)
        assertTrue("${pc.reads.get() - reads} looks at the player for $answers answers", pc.reads.get() - reads <= 3 * answers)
    }

    @Test fun aBadMessageEndsItsSessionOnly() = runBlocking {
        val phone = phone(); val pc = computer()
        pc.start(songs("a"))
        until("shown") { phone.sees != null }
        for (junk in listOf(frame("junk"), frame("""{"op":"do","id":"x"}"""), frame(" ".repeat(LiveWire.MOST_ASK + 1)), byteArrayOf(SyncRounds.LIVE))) {
            raw(phone) { c ->
                assertTrue(runCatching { c.exchange(junk) }.isFailure)
                assertTrue("that session is over", runCatching { c.exchange(frame("""{"op":"watch"}""")) }.isFailure)
            }
        }
        // Without its account check a session gets nothing at all.
        raw(phone, check = false) { c -> assertTrue(runCatching { c.exchange(frame("""{"op":"watch"}""")) }.isFailure) }
        raw(phone) { c ->
            assertEquals("a later Prism's question: no, and the session goes on", LiveWire.UNKNOWN, c.say("""{"op":"dance"}""").no)
            assertEquals("Song a0", c.say("""{"op":"watch"}""").now?.song?.title)
        }
        pc.go(1)
        until("the phone's own watch goes on") { phone.sees?.song?.title == "Song a1" }
        assertEquals("pc-1:hi", phone.sync.exchange(Marked("pc-1", "My PC"), "hi".toByteArray()).decodeToString())
    }

    /** One good answer and then nonsense, every time: the waits grow all the same (they started over at each good one). */
    @Test fun oneGoodAnswerDoesntStartTheWaitsOver() {
        val phone = phone(times = times.copy(againMs = listOf(100, 200, 60_000)))
        val pc = computer(shown = false, answers = { link -> SyncHandler { p, b -> if ("\"since\"" in b.decodeToString()) "junk".toByteArray() else link.onRequest(p, b) } })
        pc.start(songs("a"))
        until("asked") { pc.asked.get() > 0 }
        Thread.sleep(2_000)
        assertTrue("${pc.sessions.get()} sessions", pc.sessions.get() <= 3)
    }

    /** It says "something changed" at once, for ever, and nothing has: that session is over, and the waits grow. */
    @Test fun newNumbersWithNothingNewAreNoNews() {
        val phone = phone(times = times.copy(againMs = listOf(100, 200, 60_000)))
        val count = AtomicInteger()
        val song = LiveWire.NowOut(LiveWire.SongOut("a".repeat(11), "t"), playing = false)
        val pc = computer(shown = false, answers = { SyncHandler { _, _ -> LiveWire.encode(LiveWire.Say(count.incrementAndGet().toLong(), song)) } })
        until("asked") { pc.asked.get() > 0 }
        Thread.sleep(2_000)
        assertTrue("${pc.asked.get()} requests", pc.asked.get() <= 15)
        assertEquals(LiveState.None, phone.state)
    }

    @Test fun badAnswersShowNothingAndAreNoStorm() {
        for (junk in listOf("junk", """{"seq":1,"now":{"song":{"id":"../..","title":"t"},"playing":true}}""", """{"seq":0}""", " ".repeat(LiveWire.MOST_SAY + 1))) {
            val phone = phone(times = times.copy(againMs = listOf(100, 1_000, 60_000)))
            val pc = computer(shown = false, answers = { SyncHandler { _, _ -> junk.toByteArray() } })
            until("asked") { pc.asked.get() > 0 }
            Thread.sleep(800)
            assertEquals(LiveState.None, phone.state)
            assertTrue("${pc.sessions.get()} sessions", pc.sessions.get() in 1..2)
            assertTrue("${pc.asked.get()} requests", pc.asked.get() in 1..8)
            closeAll()
        }
    }
}
