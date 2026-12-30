package com.prism.music.sync

import com.prism.music.sync.SyncRunnerTest.MapKind
import com.prism.music.sync.SyncRunnerTest.Wire
import com.prism.music.sync.control.MemorySyncPairings
import com.prism.music.sync.control.SyncPeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Review S-2: the app's data and one sync store are read into each other one at a time ([SyncStore.oneAtATime]), whichever
 * engine does it. Each test stops a scan right after it read the app's rows and lets something come in at that moment.
 */
class SyncOneAtATimeTest {
    /** A kind whose next [rows], once [armed], waits for [go] after it has read the app's data. */
    private class SlowKind(override val name: String) : RegisterKind {
        val data = LinkedHashMap<String, String>()
        val armed = AtomicBoolean(false)
        val reading = CountDownLatch(1)
        val go = CountDownLatch(1)
        override fun rows(): Map<String, String> {
            val read = synchronized(data) { HashMap(data) }
            if (armed.compareAndSet(true, false)) { reading.countDown(); go.await(20, TimeUnit.SECONDS) }
            return read
        }
        override fun applyIncoming(changed: Map<String, String?>) = synchronized(data) {
            for ((k, v) in changed) if (v == null) data.remove(k) else data[k] = v
        }
        fun now(id: String) = synchronized(data) { data[id] }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun end() = scope.cancel()

    private val phonePeer = SyncPeer("phone", "Phone")
    private val pcPeer = SyncPeer("pc", "PC")
    private fun pairs(peer: SyncPeer) = MemorySyncPairings().apply { pair(peer.id, "made-up-key"); mark(peer) }

    /** Waits until [landed], a second at most: with one lock it can't land before the scan is done, so it never does here. */
    private fun giveItTime(landed: () -> Boolean) {
        val until = System.currentTimeMillis() + 1_000
        while (!landed() && System.currentTimeMillis() < until) Thread.sleep(5)
    }

    /**
     * The phone's exchange runs on the engine it started with. The Looks switch changes (the engine is built again), and
     * the computer's own request makes the new engine scan while the first one takes the computer's edit in.
     */
    @Test
    fun aScanOnANewEngineNeverUndoesAnEditTheOldOneTakesIn() = runBlocking {
        var gate = true
        val albums = SlowKind(SyncKinds.ALBUM)
        val pcAlbums = MapKind(SyncKinds.ALBUM)
        val phone = SyncRunner(MemorySyncStorage(), listOf(albums), pairs(pcPeer), scope, debounceMs = 60_000, gate = { gate })
        val pc = SyncRunner(MemorySyncStorage(), listOf(pcAlbums), pairs(phonePeer), scope, debounceMs = 60_000)
        val toPc = Wire(phonePeer) { pc }
        phone.transport = toPc
        albums.data["MPREb_x"] = "\"old\""
        assertEquals(1, phone.syncAll())
        pcAlbums.data["MPREb_x"] = "\"new\""
        val store = phone.engine()!!.store
        val before = phone.engine()!!

        var served: Job? = null
        phone.transport = SyncTransport { peer, bytes ->
            val back = toPc.exchange(peer, bytes)
            if (served == null) {
                gate = false
                albums.armed.set(true)
                val hello = pc.engine()!!.hello(SyncRunner.peerKeyOf("made-up-key"))
                served = scope.launch(Dispatchers.IO) { phone.serve(pcPeer, SyncRunner.encode(SyncRequest(hello.device, hello = hello))) }
                assertTrue(albums.reading.await(10, TimeUnit.SECONDS))
            }
            back
        }
        val exchange = scope.async(Dispatchers.IO) { phone.exchangeWith(pcPeer, scanFirst = false) }
        assertTrue(albums.reading.await(10, TimeUnit.SECONDS))
        giveItTime { store.value(SyncKinds.ALBUM, "MPREb_x") == "\"new\"" }
        albums.go.countDown()
        withTimeout(20_000) { assertTrue(exchange.await()); served!!.join() }

        assertTrue("the engine was built again", phone.engine() !== before)
        assertEquals("the computer's edit still wins", "\"new\"", store.value(SyncKinds.ALBUM, "MPREb_x"))
        assertEquals("\"new\"", albums.now("MPREb_x"))
    }

    /** A first exchange takes back an item this device had deleted; a scan at that moment doesn't delete it again. */
    @Test
    fun aScanNeverDeletesWhatAFirstExchangeTakesBack() {
        val albums = SlowKind(SyncKinds.ALBUM)
        val store = SyncStore.open(MemorySyncStorage(), newDeviceId = { "phone" })
        val engine = SyncEngine(store, listOf(albums))
        val theirs = SyncStore.open(MemorySyncStorage(), newDeviceId = { "pc" }).put(SyncKinds.ALBUM, "MPREb_x", "{}")
        Thread.sleep(5)
        store.put(SyncKinds.ALBUM, "MPREb_x", "{}", after = theirs.stamp)
        store.delete(SyncKinds.ALBUM, "MPREb_x")

        albums.armed.set(true)
        val scan = thread { engine.scan() }
        assertTrue(albums.reading.await(10, TimeUnit.SECONDS))
        val seed = thread { Seeding.prepare(store, listOf(albums), SyncBatch("pc", listOf(theirs), emptyMap())) }
        giveItTime { store.value(SyncKinds.ALBUM, "MPREb_x") != null }
        albums.go.countDown()
        scan.join(20_000); seed.join(20_000)

        assertEquals("{}", albums.now("MPREb_x"))
        assertEquals("taken back, and still so after the scan", "{}", store.value(SyncKinds.ALBUM, "MPREb_x"))
    }

    /** A first exchange's last step puts a list in the winner's order; a scan at that moment doesn't put the old one back. */
    @Test
    fun aScanNeverUndoesTheOrderAFirstExchangeSettles() {
        val lists = MapKind(SyncKinds.PLAYLIST).apply { data["prism:a"] = "{}" }
        val armed = AtomicBoolean(false)
        val reading = CountDownLatch(1)
        val go = CountDownLatch(1)
        val inner = SyncRunnerTest.ListOf(SyncKinds.PLAYLIST_SONG, SyncKinds.PLAYLIST).apply { data["prism:a"] = listOf("s1", "s2", "s3") }
        val songs = object : ListKind by inner {
            override fun lists(): Map<String, List<Member>> {
                val read = inner.lists()
                if (armed.compareAndSet(true, false)) { reading.countDown(); go.await(20, TimeUnit.SECONDS) }
                return read
            }
        }
        val store = SyncStore.open(MemorySyncStorage(), newDeviceId = { "phone" })
        val engine = SyncEngine(store, listOf(lists, songs))
        engine.scan()
        val won = listOf("s3", "s1", "s2")
        fun held() = OrderedLists.members(store, SyncKinds.PLAYLIST_SONG, "prism:a").map { it.id }

        armed.set(true)
        val scan = thread { engine.scan() }
        assertTrue(reading.await(10, TimeUnit.SECONDS))
        val settle = thread { Seeding.settle(store, listOf(lists, songs), listOf(Seeding.Settle(SyncKinds.PLAYLIST_SONG, "prism:a", won))) }
        giveItTime { held() == won }
        go.countDown()
        scan.join(20_000); settle.join(20_000)

        assertEquals(won, held())
        assertEquals(won, synchronized(inner.data) { inner.data["prism:a"] })
    }

    /** Both devices start exchanges at once, again and again, while the switch builds the engines anew: none stands still. */
    @Test
    fun bothSidesAtOnceWhileTheEnginesAreBuiltAgainNeverStandStill() = runBlocking {
        val gate = java.util.concurrent.atomic.AtomicBoolean(true)
        fun kinds() = listOf(MapKind(SyncKinds.ALBUM), MapKind(SyncKinds.SETTING))
        val phoneKinds = kinds()
        val pcKinds = kinds()
        val phone = SyncRunner(MemorySyncStorage(), phoneKinds, pairs(pcPeer), scope, debounceMs = 60_000, gate = { gate.get() })
        val pc = SyncRunner(MemorySyncStorage(), pcKinds, pairs(phonePeer), scope, debounceMs = 60_000, gate = { gate.get() })
        phone.transport = Wire(phonePeer) { pc }
        pc.transport = Wire(pcPeer) { phone }
        withTimeout(60_000) {
            repeat(60) { n ->
                synchronized(phoneKinds[0].data) { phoneKinds[0].data["MPREb_p$n"] = "{}" }
                synchronized(pcKinds[0].data) { pcKinds[0].data["MPREb_c$n"] = "{}" }
                listOf(
                    scope.async(Dispatchers.IO) { phone.syncAll() },
                    scope.async(Dispatchers.IO) { pc.syncAll() },
                    scope.async(Dispatchers.IO) { gate.set(n % 2 == 0); phone.engine(); pc.engine() },
                ).awaitAll()
            }
            gate.set(true)
            repeat(2) { phone.syncAll(); pc.syncAll() }
        }
        assertEquals(120, phoneKinds[0].data.size)
        assertEquals(phoneKinds[0].data, pcKinds[0].data)
    }
}
