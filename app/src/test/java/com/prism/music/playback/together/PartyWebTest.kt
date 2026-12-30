package com.prism.music.playback.together

import com.prism.music.R
import com.prism.music.connect.HttpLimits
import com.prism.music.connect.RemoteApi
import com.prism.music.connect.RemoteAuth
import com.prism.music.connect.RemoteServer
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.tr
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The party's page for guests without Prism (1.9.1 N7), over real HTTP on this computer: who gets in, what they can ask for
 * and how much of it, and what the host answers. Run on the phone's code and on Windows' copy of it. (A guest at another
 * address is one that connects from 127.0.0.2, .3…)
 */
class PartyWebTest {
    private val second = 1_000_000_000L
    private val clock = AtomicLong(1_000 * second)

    private fun song(id: String, title: String = "Song $id", explicit: Boolean = false, art: String? = null) =
        Song(id.padEnd(11, '_'), title, listOf(ArtistRef("Made-up Artist")), durationSec = 200, explicit = explicit, thumbnail = art)

    private inner class FakeHost : PartyWeb.Host {
        val queue = CopyOnWriteArrayList(listOf(song("now"), song("next")))
        val by = ConcurrentHashMap<String, String>()
        val views = CopyOnWriteArrayList<PartyWebView>()
        @Volatile var results: (String) -> List<Song>? = { q -> List(5) { song("$q$it") } }
        @Volatile var hidesExplicit = false
        val adds = AtomicInteger()
        /** How often it was asked to add one, there already or not. */
        val asks = AtomicInteger()
        val searches = AtomicInteger()
        override fun playing() = Msg.State(queue.toList(), 61_234, playing = true, sentAt = 5, title = "My secret playlist", guests = listOf("Prism Guest"), addedBy = by.toMap())
        override suspend fun search(query: String): List<Song>? { searches.incrementAndGet(); return results(query) }
        override fun mayPlay(song: Song) = !(hidesExplicit && song.explicit)
        override fun queued(songId: String) = queue.any { it.id == songId }
        override suspend fun add(by: String, song: Song): PartyWeb.Added {
            asks.incrementAndGet()
            if (queued(song.id)) return PartyWeb.Added.THERE
            adds.incrementAndGet(); queue += song; this.by[song.id] = by
            return PartyWeb.Added.YES
        }
        override fun names() = listOf("Host Name", "Prism Guest")
        override fun address() = "192.168.1.40"
        override fun language() = "en"
        override fun changed(view: PartyWebView) { views += view }
    }

    private val host = FakeHost()
    private val closing = ArrayList<AutoCloseable>()
    private val root = listOf("src/main", "../app/src/main").first { File(it, "assets/party").isDirectory }
    private fun asset(name: String) = File(root, if (name == "outfit.ttf") "res/font/outfit.ttf" else "assets/${PartyWeb.assetPath(name)}").takeIf { it.isFile }?.readBytes()

    private fun web(limits: HttpLimits = PartyWeb.LIMITS) =
        PartyWeb(host, ::asset, port = 0, now = clock::get, wrongDelayMs = 0, limits = limits).also { closing += AutoCloseable { it.close() }; assertTrue(it.start()) }

    @After fun tearDown() { closing.reversed().forEach { runCatching { it.close() } } }

    private class Answer(val status: Int, val headers: Map<String, String>, val body: String) {
        val json get() = Json.parseToJsonElement(body).jsonObject
        val text get() = json["text"]?.jsonPrimitive?.content
    }

    private fun connect(port: Int, from: Int = 1) = Socket().apply {
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.$from"), 0))
        connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 5_000)
        soTimeout = 15_000
    }

    private val header = mapOf("X-Prism" to "1")
    private fun request(port: Int, method: String, path: String, headers: Map<String, String> = header, body: String = "", from: Int = 1, hostName: String = "127.0.0.1:$port"): Answer =
        connect(port, from).use { s ->
            val b = body.toByteArray()
            val head = "$method $path HTTP/1.1\r\nHost: $hostName\r\n" + headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } +
                (if (b.isNotEmpty()) "Content-Length: ${b.size}\r\n" else "") + "\r\n"
            s.getOutputStream().apply { write(head.toByteArray() + b); flush() }
            val text = s.getInputStream().readBytes().toString(Charsets.UTF_8)
            val top = text.substringBefore("\r\n\r\n").lines()
            Answer(top.first().split(' ')[1].toInt(), top.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }, text.substringAfter("\r\n\r\n"))
        }

    /** A browser at the party: its key and its address. */
    private inner class Browser(val web: PartyWeb, val from: Int, val key: String) {
        val cookie = header + ("Cookie" to "${PartyWeb.COOKIE}=$key")
        fun get(path: String) = request(web.port, "GET", path, cookie, from = from)
        fun post(path: String, body: String) = request(web.port, "POST", path, cookie, body, from)
        fun search(q: String) = post("/api/search", """{"q":"$q"}""")
        fun suggest(id: String) = post("/api/suggest", """{"id":"${id.padEnd(11, '_')}"}""")
        fun fates() = get("/api/state").json["mine"]!!.jsonArray.map { it.jsonObject["fate"]!!.jsonPrimitive.content }
    }

    private fun join(web: PartyWeb, name: String = "Sam", from: Int = 1, code: String? = null): Answer = request(
        web.port, "POST", "/api/join", header, if (code == null) """{"invite":"${web.invite}","name":${RemoteServer.q(name)}}""" else """{"code":"$code","name":${RemoteServer.q(name)}}""", from,
    )
    private fun guest(web: PartyWeb, name: String = "Sam", from: Int = 1): Browser {
        val a = join(web, name, from)
        assertEquals(a.body, 200, a.status)
        val cookie = a.headers["set-cookie"]!!
        assertTrue(cookie, cookie.contains("HttpOnly") && cookie.contains("SameSite=Strict"))
        return Browser(web, from, cookie.substringAfter("${PartyWeb.COOKIE}=").substringBefore(';'))
    }
    private fun waiting() = host.views.last().waiting

    // ------------------------------------------------------------ Who gets in

    private val guestDoors = listOf("GET" to "/api/state", "POST" to "/api/search", "POST" to "/api/suggest", "POST" to "/api/leave")

    @Test fun everyDoorNeedsAKeyTheHeaderAndThisDevicesAddress() {
        val w = web()
        val g = guest(w)
        for ((method, path) in guestDoors) {
            assertEquals("$path without a key", 401, request(w.port, method, path, body = "{}").status)
            assertEquals("$path with a made-up key", 401, request(w.port, method, path, header + ("Cookie" to "${PartyWeb.COOKIE}=${"0".repeat(64)}"), "{}").status)
            assertEquals("$path by another name", 403, request(w.port, method, path, g.cookie, "{}", hostName = "evil.example.com").status)
            if (method == "POST") assertEquals("$path without the header", 403, request(w.port, method, path, g.cookie - "X-Prism", """{"q":"a","id":"b"}""").status)
        }
        for ((method, path) in listOf("GET" to "/", "GET" to "/party.js", "GET" to "/api/hello", "POST" to "/api/join")) {
            assertEquals("$path by another name", 403, request(w.port, method, path, hostName = "evil.example.com:${w.port}").status)
        }
        assertEquals("coming in without the header", 403, request(w.port, "POST", "/api/join", emptyMap(), """{"invite":"${w.invite}"}""").status)
        assertEquals("still in after all that", 200, g.get("/api/state").status)
        assertEquals(0, host.searches.get())
        assertEquals(405, request(w.port, "DELETE", "/api/state", g.cookie).status)
    }

    @Test fun onlyTheNetworkItIsForIsServed() {
        val w = PartyWeb(host, ::asset, port = 0, allow = { it.hostAddress != "127.0.0.2" }, now = clock::get, wrongDelayMs = 0)
        closing += AutoCloseable { w.close() }
        assertTrue(w.start())
        assertEquals(200, request(w.port, "GET", "/", from = 1).status)
        assertTrue("not a word to anyone else", runCatching { request(w.port, "GET", "/", from = 2) }.isFailure)
    }

    @Test fun thePageIsServedWithItsLocksOnAndNothingElseIs() {
        val w = web()
        for (f in listOf("/", "/party.js", "/party.css", "/icon.svg", "/outfit.ttf")) {
            val a = request(w.port, "GET", f)
            assertEquals(f, 200, a.status)
            val csp = a.headers["content-security-policy"]!!
            assertTrue(csp, csp.startsWith("default-src 'none'") && !csp.contains("unsafe"))
            assertEquals("DENY", a.headers["x-frame-options"])
            assertEquals("nosniff", a.headers["x-content-type-options"])
        }
        for (f in listOf("/remote.js", "/remote.css", "/index.html/..", "/../remote/remote.js", "/%2e%2e%2fremote%2fremote.js", "/..%5cremote%5cremote.js")) assertEquals(f, 404, request(w.port, "GET", f).status)
        // Nothing from outside but covers, nothing written as markup, nothing inline (the policy would stop it).
        val html = asset("index.html")!!.decodeToString()
        val js = asset("party.js")!!.decodeToString()
        val all = html + js + asset("party.css")!!.decodeToString()
        assertFalse(Regex("https?://|innerHTML|outerHTML|insertAdjacent|document\\.write|eval\\(").containsMatchIn(all))
        assertFalse(Regex("\\son\\w+=|\\sstyle=|<style|<script>").containsMatchIn(html))
        // Every word the page asks for is there.
        val hello = request(w.port, "GET", "/api/hello").json
        val words = hello["words"]!!.jsonObject.keys
        val asked = Regex("data-word=\"(\\w+)\"").findAll(html).map { it.groupValues[1] } + Regex("words\\.(\\w+)").findAll(js).map { it.groupValues[1] }
        assertEquals(emptySet<String>(), asked.toSet() - words)
        assertEquals("ltr", hello["dir"]!!.jsonPrimitive.content)
        assertEquals("false", hello["in"]!!.jsonPrimitive.content)
    }

    private class Phone : RemoteApi {
        val done = CopyOnWriteArrayList<String>()
        override fun phoneName() = "Phone"
        override fun state(): String { done += "state"; return "{}" }
        override fun control(action: String, value: Long?): Boolean { done += action; return true }
        override fun queue(action: String, index: Int, to: Int): Boolean { done += action; return true }
        override fun search(query: String): String { done += "search"; return "{}" }
        override fun play(song: JsonObject, mode: String): Boolean { done += "play"; return true }
        override fun lyrics(): String { done += "lyrics"; return "{}" }
        override fun art(id: String): Pair<String, ByteArray>? { done += "art"; return null }
        override fun awaitChange(seen: Long, timeoutMs: Long) = 0L
    }

    @Test fun aGuestsKeyIsWorthlessAtTheRemoteAndTheOtherWayRound() {
        val kept = ConcurrentHashMap<String, String>()
        val auth = RemoteAuth(object : RemoteAuth.Store {
            override fun all(): Map<String, String> = HashMap(kept)
            override fun put(key: String, value: String) { kept[key] = value }
            override fun remove(key: String) { kept.remove(key) }
        })
        val phone = Phone()
        val remote = RemoteServer(auth, phone, ::asset, port = 0, wrongDelayMs = 0)
        assertTrue(remote.start())
        closing += AutoCloseable { remote.stop() }
        val w = web()
        val g = guest(w)
        val remoteKey = (auth.pair(auth.code, "Laptop", "x") as RemoteAuth.PairResult.Paired).token
        // Each key under either cookie's name.
        for (name in listOf(PartyWeb.COOKIE, RemoteServer.COOKIE)) {
            for (path in listOf("/api/state", "/api/events", "/api/lyrics", "/api/search?q=a", "/api/art?id=a"))
                assertEquals("$path with a guest's key", 401, request(remote.port, "GET", path, header + ("Cookie" to "$name=${g.key}")).status)
            for (path in listOf("/api/control", "/api/queue", "/api/play", "/api/forget"))
                assertEquals("$path with a guest's key", 401, request(remote.port, "POST", path, header + ("Cookie" to "$name=${g.key}"), """{"action":"next"}""").status)
            for ((method, path) in guestDoors)
                assertEquals("$path with a remote's key", 401, request(w.port, method, path, header + ("Cookie" to "$name=$remoteKey"), "{}").status)
        }
        assertEquals(emptyList<String>(), phone.done)
        // A guest's way in opens nothing there either, and the remote's doors aren't here.
        assertEquals(403, request(remote.port, "POST", "/api/pair", header, """{"code":"${host.views.last().code}"}""").status)
        for (path in listOf("/api/control", "/api/queue", "/api/play", "/api/pair", "/api/forget")) assertEquals("$path isn't here", 404, g.post(path, "{}").status)
        for (path in listOf("/api/events", "/api/lyrics", "/api/art?id=a")) assertEquals("$path isn't here", 404, g.get(path).status)
    }

    private fun wrongFor(code: String) = if (code == "111111") "222222" else "111111"

    @Test fun guessingIsSlowedAndStoppedButTheQrCodeAlwaysLetsGuestsIn() {
        val w = web()
        val inBefore = guest(w, "Early", from = 9)
        fun code() = w.view().code
        // Typed right, it lets in as many as come.
        assertEquals(200, join(w, "Typed", from = 8, code = code().let { "${it.take(3)} ${it.drop(3)}" }).status)
        assertEquals(200, join(w, "Typed too", from = 7, code = code()).status)
        repeat(RemoteAuth.PER_ADDRESS) { assertEquals(403, join(w, from = 2, code = wrongFor(code())).status) }
        val locked = join(w, from = 2, code = code())
        assertEquals("even the right code now", 429, locked.status)
        assertEquals("60", locked.headers["retry-after"])
        assertEquals("not for another address", 200, join(w, "Other", from = 6, code = code()).status)
        assertEquals("and the QR code works from the locked one", 200, join(w, "Scanned", from = 2).status)
        clock.addAndGet(61 * second)
        assertEquals(403, join(w, from = 2, code = wrongFor(code())).status)
        assertEquals("twice as long", "120", join(w, from = 2, code = code()).headers["retry-after"])
        // Many addresses at once: a new code, and typing waits a minute for everyone.
        val first = code()
        for (i in 20..40) join(w, from = i, code = wrongFor(first))
        assertNotEquals(first, code())
        assertTrue("the host is told", host.views.last().guessed && host.views.last().code == code())
        assertEquals(429, join(w, from = 50, code = code()).status)
        assertEquals("scanning still works", 200, join(w, "Scanned 2", from = 50).status)
        assertEquals("who was in still is", 200, inBefore.get("/api/state").status)
        clock.addAndGet(61 * second)
        assertEquals("never for good", 200, join(w, "Later", from = 51, code = code()).status)
        assertFalse(host.views.last().guessed)
        // An old QR code isn't a guess.
        repeat(10) { assertEquals(403, request(w.port, "POST", "/api/join", header, """{"invite":"${"ab".repeat(16)}"}""", from = 52).status) }
        assertEquals(200, join(w, "Typed at last", from = 52, code = code()).status)
    }

    @Test fun namesAreMadeSafeAndToldApart() {
        assertEquals("Sam", PartyWeb.webGuestName(" \u202ES\u200Ba\u0000m\u2066\uFEFF\n"))
        assertEquals("Sam Jo", PartyWeb.webGuestName("Sam\r\n\t Jo"))
        assertEquals("", PartyWeb.webGuestName("\u202E\u2069\u200D \u0007"))
        assertEquals(24, PartyWeb.webGuestName("x".repeat(500)).length)
        assertEquals("a".repeat(23), PartyWeb.webGuestName("a".repeat(23) + "\uD83D\uDE00"))
        assertEquals("\uD83D\uDE00", PartyWeb.webGuestName("\uD83D\uDE00\uDE00"))
        val w = web()
        fun name(said: String, from: Int) = guest(w, said, from).get("/api/state").json["name"]!!.jsonPrimitive.content
        assertEquals("Sam", name("Sam", 1))
        assertEquals("sam 2", name("sam", 2))
        assertEquals("nobody passes for the host", "Host Name 2", name("Host\u200B Name", 3))
        assertEquals("<img src=x onerror=alert(1)>".take(24), name("<img src=x onerror=alert(1)>", 4))
        assertEquals(tr(R.string.a_guest), name("\u202E", 5))
    }

    @Test fun thirtyGuestsAndOneDeviceIsNotAllOfThem() {
        val w = web()
        val first = guest(w, "First", from = 100)
        // One that joins again and again (its cookies cleared) keeps three places at most.
        val again = List(8) { clock.addAndGet(second); guest(w, "Again", from = 101) }
        assertEquals(3, again.count { it.get("/api/state").status == 200 })
        assertEquals(200, first.get("/api/state").status)
        for (i in 0 until PartyWeb.MAX_GUESTS - 4) guest(w, "G$i", from = 110 + i)
        val full = join(w, "One more", from = 200)
        assertEquals(403, full.status)
        assertEquals(tr(R.string.party_web_full), full.text)
        // Ten minutes later the one who hasn't looked for longest makes room.
        clock.addAndGet(601 * second)
        assertEquals(200, first.get("/api/state").status)
        guest(w, "One more", from = 200)
        assertEquals(200, first.get("/api/state").status)
    }

    // ------------------------------------------------------------ What they see

    @Test fun onlyWhatsPlayingAndWhatsNextIsTold() {
        host.queue.clear()
        host.queue += song("now", "<img src=x onerror=alert(1)>", art = "https://i.ytimg.com/vi/x/hqdefault.jpg")
        host.queue += song("local", "A file").copy(id = "local:12", thumbnail = "content://media/external/audio/albumart/12")
        host.queue += song("odd", "Odd cover", art = "https://tracker.example.com/a.jpg")
        repeat(40) { host.queue += song("n$it") }
        host.by["now".padEnd(11, '_')] = "Jo"
        val w = web()
        val a = guest(w).get("/api/state")
        assertEquals(setOf("name", "now", "next", "mine"), a.json.keys)
        val now = a.json["now"]!!.jsonObject
        assertEquals("as it is, for the page to show as text", "<img src=x onerror=alert(1)>", now["title"]!!.jsonPrimitive.content)
        assertEquals("Jo", now["by"]!!.jsonPrimitive.content)
        assertTrue(now["art"]!!.jsonPrimitive.content.startsWith("https://i.ytimg.com/"))
        val next = a.json["next"]!!.jsonArray
        assertEquals(PartyWeb.NEXT_SHOWN, next.size)
        for (n in next) assertTrue((n.jsonObject.keys - setOf("title", "artist", "art", "by")).isEmpty())
        assertNull(next[0].jsonObject["art"]); assertNull(next[1].jsonObject["art"])
        for (secret in listOf("secret playlist", "Host Name", "Prism Guest", "61234", "content:", "tracker", "local:12", w.view().code, w.invite)) assertFalse(secret, a.body.contains(secret))
        // The search tells an id besides, and nothing more.
        for (s in guest(w, "Jo", from = 2).search("a").json["songs"]!!.jsonArray) assertEquals(setOf("id", "title", "artist"), s.jsonObject.keys)
    }

    // ------------------------------------------------------------ Suggesting

    @Test fun theHostSaysYesOrNoAndTheGuestSeesIt() = runBlocking {
        val w = web()
        val g = guest(w)
        g.search("a")
        assertEquals("waiting", g.suggest("a0").json["fate"]!!.jsonPrimitive.content)
        clock.addAndGet(10 * second)
        g.suggest("a1")
        assertEquals(listOf("Sam" to "Song a0", "Sam" to "Song a1"), waiting().map { it.by to it.song.title })
        assertEquals("nothing goes in by itself", 0, host.adds.get())
        assertEquals(listOf("waiting", "waiting"), g.fates())
        val yes = waiting()[0].id
        w.approve(yes)
        w.approve(yes)
        w.decline(yes)
        assertEquals("answered once", 1, host.asks.get())
        w.decline(waiting()[0].id)
        assertEquals(listOf("no", "added"), g.fates())
        assertEquals("Sam", host.by["a0".padEnd(11, '_')])
        assertEquals(1, host.adds.get())
        assertTrue(waiting().isEmpty())
        // Another guest sees the song, whose it is, and nothing of the other's suggestions.
        clock.addAndGet(2 * second)
        val other = guest(w, "Jo", from = 2).get("/api/state").json
        assertEquals("Sam", other["next"]!!.jsonArray.last().jsonObject["by"]!!.jsonPrimitive.content)
        assertTrue(other["mine"]!!.jsonArray.isEmpty())
    }

    @Test fun aSongIsWhatTheHostsOwnSearchSaysAndOnlyForWhoSearched() {
        val w = web()
        val g = guest(w)
        val other = guest(w, "Jo", from = 2)
        assertEquals("never searched for", 404, g.suggest("a0").status)
        g.search("a")
        assertEquals("another guest's search", 404, other.suggest("a0").status)
        g.post("/api/suggest", """{"id":"${"a0".padEnd(11, '_')}","title":"Something else","song":{"id":"evil"},"thumbnail":"http://evil"}""")
        assertEquals("Song a0", waiting().single().song.title)
        assertNull(waiting().single().song.thumbnail)
    }

    @Test fun aSongInTheQueueOrSuggestedIsntAddedTwice() = runBlocking {
        host.results = { listOf(song("next"), song("x"), song("y")) }
        val w = web()
        val g = guest(w)
        val jo = guest(w, "Jo", from = 2)
        g.search("a"); jo.search("a")
        val there = g.suggest("next")
        assertEquals(409, there.status)
        assertEquals(tr(R.string.party_web_queued), there.text)
        assertEquals("that cost nothing", 200, g.suggest("x").status)
        assertEquals(tr(R.string.party_web_already), jo.suggest("x").text)
        // The host puts it in meanwhile: a yes changes nothing.
        host.queue += song("x")
        w.approve(waiting().single().id)
        assertEquals(1, host.queue.count { it.title == "Song x" })
        assertEquals(listOf("added"), g.fates())
        // It has played and gone from the queue: it may be suggested again.
        host.queue.removeIf { it.title == "Song x" }
        clock.addAndGet(10 * second)
        assertEquals(200, jo.suggest("x").status)
    }

    @Test fun withoutAskingTheyGoStraightIn() {
        val w = web()
        val g = guest(w)
        g.search("a")
        g.suggest("a0")
        w.auto = true
        assertTrue(host.views.last().auto)
        assertEquals("what waited still does", 1, waiting().size)
        clock.addAndGet(10 * second)
        assertEquals("added", g.suggest("a1").json["fate"]!!.jsonPrimitive.content)
        assertEquals("Song a1", host.queue.last().title)
        assertEquals("still one per ten seconds", 429, g.suggest("a2").status)
        assertEquals(1, host.adds.get())
    }

    @Test fun explicitSongsStayOutWhenTheHostHidesThem() {
        host.results = { listOf(song("clean"), song("dirty", explicit = true)) }
        val w = web()
        val g = guest(w)
        assertEquals(2, g.search("a").json["songs"]!!.jsonArray.size)
        host.hidesExplicit = true
        assertEquals("found before, hidden since", 404, g.suggest("dirty").status)
        clock.addAndGet(2 * second)
        val found = g.search("a")
        assertEquals(1, found.json["songs"]!!.jsonArray.size)
        assertFalse(found.body.contains("dirty"))
    }

    // ------------------------------------------------------------ How much

    @Test fun oneSuggestionInTenSecondsAndFiveWaitingAlsoAfterClearingCookies() {
        val w = web()
        var g = guest(w)
        g.search("a")
        assertEquals(200, g.suggest("a0").status)
        clock.addAndGet(9 * second)
        val soon = g.suggest("a1")
        assertEquals(429, soon.status)
        assertEquals(tr(R.string.party_web_slow), soon.text)
        // Cookies cleared: another guest to the page, the same device to the host.
        g = guest(w)
        g.search("a")
        assertEquals("a new key starts no new count", 429, g.suggest("a1").status)
        // The same guest at another address: the key counts too.
        val elsewhere = Browser(w, 3, g.key)
        clock.addAndGet(second)
        assertEquals(200, g.suggest("a1").status)
        assertEquals("another address starts no new count", 429, elsewhere.suggest("a2").status)
        for (i in 2..4) { clock.addAndGet(10 * second); assertEquals(200, g.suggest("a$i").status) }
        clock.addAndGet(10 * second)
        g = guest(w); g.search("b")
        val sixth = g.suggest("b0")
        assertEquals("five wait at that address", 429, sixth.status)
        assertEquals(tr(R.string.party_web_enough), sixth.text)
        assertEquals(5, waiting().size)
        // Someone else isn't held up by it.
        val jo = guest(w, "Jo", from = 2)
        clock.addAndGet(second); jo.search("c")
        assertEquals(200, jo.suggest("c0").status)
        w.decline(waiting().first().id)
        assertEquals(200, g.suggest("b0").status)
    }

    @Test fun fiveWaitForOneGuestWhateverItsAddress() {
        host.results = { q -> List(8) { song("$q$it") } }
        val w = web()
        val key = guest(w).also { it.search("a") }.key
        for (i in 0..4) { assertEquals(200, Browser(w, 3 + i, key).suggest("a$i").status); clock.addAndGet(10 * second) }
        assertEquals(tr(R.string.party_web_enough), Browser(w, 9, key).suggest("a5").text)
    }

    @Test fun aHundredWaitInAll() {
        val w = web()
        val guests = List(21) { guest(w, "G$it", from = 60 + it) }
        for ((i, g) in guests.withIndex()) { clock.addAndGet(2 * second); assertEquals(200, g.search("s$i-").status) }
        for (n in 0 until 5) { clock.addAndGet(10 * second); for ((i, g) in guests.take(20).withIndex()) assertEquals(200, g.suggest("s$i-$n").status) }
        val full = guests.last().suggest("s20-0")
        assertEquals(429, full.status)
        assertEquals(tr(R.string.party_web_many), full.text)
        assertEquals(PartyWeb.WAITING_ALL, waiting().size)
    }

    @Test fun searchesAreFewForEachAndForAll() {
        val w = web()
        val g = guest(w)
        assertEquals(200, g.search("a").status)
        assertEquals("one in two seconds", 429, g.search("b").status)
        assertEquals("also with a new key", 429, guest(w).search("b").status)
        clock.addAndGet(2 * second)
        assertEquals(200, g.search("b").status)
        assertEquals("nor with the same key at another address", 429, Browser(w, 3, g.key).search("b").status)
        clock.addAndGet(60 * second)
        // Everyone at once: no more than the host's own few.
        val guests = List(20) { guest(w, "G$it", from = 60 + it) }
        val before = host.searches.get()
        val ok = guests.count { it.search("x").status == 200 }
        assertEquals(PartyWeb.SEARCH_BURST.toInt(), ok)
        assertEquals("the rest never reached YouTube Music", ok, host.searches.get() - before)
        clock.addAndGet(60 * second)
        // And only so many running at a time, however slow they are.
        val go = CountDownLatch(1)
        val running = CountDownLatch(PartyWeb.SEARCHES_AT_ONCE)
        host.results = { running.countDown(); go.await(10, TimeUnit.SECONDS); emptyList() }
        val slow = guests.take(PartyWeb.SEARCHES_AT_ONCE).map { thread { it.search("y") } }
        assertTrue(running.await(10, TimeUnit.SECONDS))
        assertEquals(429, guests[5].search("y").status)
        assertEquals("the page goes on meanwhile", 200, guests[5].get("/api/state").status)
        go.countDown(); slow.forEach { it.join() }
        clock.addAndGet(2 * second)
        host.results = { null }
        val none = guests[6].search("z")
        assertEquals(503, none.status)
        assertEquals(tr(R.string.party_web_no_answer), none.text)
    }

    @Test fun oneAddressCantAskForever() {
        val w = web()
        val g = guest(w)
        val statuses = List(70) { g.get("/api/state").status }
        assertTrue(statuses.toString(), statuses.take(50).all { it == 200 } && statuses.last() == 429)
        assertEquals("another one can", 200, guest(w, "Jo", from = 2).get("/api/state").status)
        clock.addAndGet(20 * second)
        assertEquals(200, g.get("/api/state").status)
        // Without a key the address counts; with one at many addresses the key does.
        assertEquals(429, List(70) { request(w.port, "GET", "/api/hello", from = 3).status }.last())
        val spread = List(70) { Browser(w, 60 + it % 7, g.key).get("/api/state").status }
        assertTrue(spread.toString(), spread.take(50).all { it == 200 } && spread.last() == 429)
    }

    @Test fun longRequestsAreRefused() {
        val w = web()
        assertEquals(413, request(w.port, "POST", "/api/join", header, "x".repeat(3_000)).status)
        connect(w.port).use { s ->
            runCatching { s.getOutputStream().write(("GET / HTTP/1.1\r\nHost: 127.0.0.1\r\nX: " + "x".repeat(9_000) + "\r\n\r\n").toByteArray()) }
            val said = runCatching { s.getInputStream().readBytes().decodeToString() }.getOrDefault("")
            assertFalse(said.take(200), said.contains("200 OK"))
        }
        assertEquals(400, request(w.port, "POST", "/api/join", header + ("Content-Length" to "-5")).status)
    }

    @Test fun slowConnectionsAreCutAndKeepNobodyOut() {
        val w = web(HttpLimits(connections = 12, perAddress = 4, maxHead = 8 * 1024, requestMs = 1_500, wholeMs = 3_000))
        // One address holds as many as it may, saying nothing or a byte at a time.
        val held = List(4) { connect(w.port, from = 2).also { s -> closing += s; s.getOutputStream().write('G'.code) } }
        Thread.sleep(200)
        connect(w.port, from = 2).use { s ->
            s.soTimeout = 700
            assertEquals("no more from there, at once", -1, runCatching { s.getInputStream().read() }.getOrElse { if (it is java.net.SocketTimeoutException) 0 else -1 })
        }
        assertEquals("everyone else is served", 200, request(w.port, "GET", "/api/hello", from = 3).status)
        val t = System.nanoTime()
        val trickle = thread { runCatching { while (true) { held[0].getOutputStream().write('E'.code); Thread.sleep(100) } } }
        for (s in held) runCatching { while (s.getInputStream().read() >= 0) Unit }
        assertTrue("cut however it trickles", System.nanoTime() - t < 6 * second)
        trickle.join(5_000)
        assertFalse(trickle.isAlive)
        Thread.sleep(100)
        assertEquals("its places are free again", 200, request(w.port, "GET", "/api/hello", from = 2).status)
    }

    /**
     * Not a test: the page with a made-up party, to look at in a browser, for as many seconds as PRISM_PARTY_PAGE says or
     * until build/party-web/stop is there. Its address and code are in build/party-web/page.txt.
     */
    @Test fun pageForABrowser() {
        val seconds = System.getenv("PRISM_PARTY_PAGE")?.toLongOrNull()
        org.junit.Assume.assumeTrue(seconds != null)
        val dir = File("../build/party-web").apply { mkdirs() }
        val stop = File(dir, "stop").apply { delete() }
        val art = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"
        host.queue.clear()
        host.queue += listOf(
            song("now", "A made-up song with quite a long name", art = art), song("n1", "Next made-up song", art = art), song("n2", "<img src=x onerror=\"window.hit=1\">"), song("n3", "Third made-up song", art = art),
        )
        host.by["now".padEnd(11, '_')] = "Jo"; host.by["n1".padEnd(11, '_')] = "Kim"
        host.results = { q ->
            if (q == "none") emptyList() else listOf(song("r1", "$q, the first", art = art), song("r2", "<b>$q</b><script>window.hit=1</script>"), song("r3", "$q, a title far too long for one line of a phone's screen", art = art), song("n1", "Next made-up song", art = art))
        }
        val w = PartyWeb(host, ::asset, port = 0)
        closing += AutoCloseable { w.close() }
        assertTrue(w.start())
        File(dir, "page.txt").writeText("http://127.0.0.1:${w.port}/ ${w.invite} ${w.view().code}")
        val until = System.currentTimeMillis() + seconds!! * 1_000
        var answered = 0L
        while (System.currentTimeMillis() < until && !stop.exists()) {
            Thread.sleep(200)
            // The second one waiting is turned down, and the first let in.
            val waiting = w.view().waiting
            if (waiting.size == 2 && answered == 0L) { answered = waiting[0].id; runBlocking { w.approve(waiting[0].id) }; w.decline(waiting[1].id) }
        }
    }

    // ------------------------------------------------------------ The end

    @Test fun leavingEndsTheKeyAndTheSuggestionStays() {
        val w = web()
        val g = guest(w)
        g.search("a"); g.suggest("a0")
        assertEquals(200, g.post("/api/leave", "{}").status)
        assertEquals(401, g.get("/api/state").status)
        assertEquals("Sam", waiting().single().by)
        runBlocking { w.approve(waiting().single().id) }
        assertEquals(1, host.adds.get())
    }

    @Test fun closedMeansClosed() {
        val w = web()
        val g = guest(w)
        val port = w.port
        val open = connect(port).also { closing += it }
        open.getOutputStream().write('G'.code)
        Thread.sleep(100)
        val told = host.views.size
        open.soTimeout = 2_000
        w.close()
        assertFalse(w.running)
        assertTrue("nobody listens there", runCatching { connect(port).close() }.isFailure)
        ServerSocket().use { it.reuseAddress = true; it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)) }
        assertEquals("open connections went with it", -1, runCatching { open.getInputStream().read() }.getOrElse { if (it is java.net.SocketTimeoutException) 0 else -1 })
        assertEquals("and the host hears no more of it", told, host.views.size)
        // Another party's page: another code, and the old key opens nothing.
        val next = web()
        assertNotEquals(w.invite, next.invite)
        assertEquals(401, Browser(next, 1, g.key).get("/api/state").status)
        assertEquals(403, request(next.port, "POST", "/api/join", header, """{"invite":"${w.invite}"}""").status)
    }
}
