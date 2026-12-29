package com.prism.music.playback.together

import com.prism.music.R
import com.prism.music.connect.HttpLimits
import com.prism.music.connect.HttpRequest
import com.prism.music.connect.HttpResponse
import com.prism.music.connect.HttpServer
import com.prism.music.connect.Lan
import com.prism.music.connect.RemoteAuth
import com.prism.music.data.model.Song
import com.prism.music.data.model.hiRes
import com.prism.music.tr
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import java.net.Inet4Address
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Semaphore

/** A song a guest suggested from a browser, waiting for the host's yes or no. */
data class WebSuggestion(val id: Long, val song: Song, val by: String)

/** "Let guests suggest songs from a browser" as the host's screen shows it, while it is on. */
data class PartyWebView(
    val address: String?, val port: Int,
    /** The six digits to type on the page. */
    val code: String,
    /** What the QR code carries in place of the code: far too long to guess. */
    val invite: String,
    /** Suggestions go in the queue without asking. */
    val auto: Boolean = false,
    val waiting: List<WebSuggestion> = emptyList(),
    /** Someone kept trying wrong codes: [code] is a new one. */
    val guessed: Boolean = false,
) {
    /** The address to type into a browser; null off the network. */
    val page: String? get() = address?.let { "http://$it:$port" }
    /** The QR code's link. (What's after the # stays in the browser: it is never part of a request for a page.) */
    val link: String? get() = page?.let { "$it/#$invite" }
}

/**
 * Who may open the party's page: whoever scanned the QR code ([invite], 128 random bits) or types the six-digit [code].
 * Guessing the code costs what it does at the web remote ([RemoteAuth]): after five misses an address waits a minute, then
 * twice as long each time (up to about an hour); after twenty from anyone in ten minutes there is a new code, and codes
 * typed by anyone wait a minute. The invite is never held up by any of that, so a guesser can slow down typing but never
 * keeps out a guest who scans; and a guest who is in has a key, which no lockout touches.
 */
class WebDoor(private val now: () -> Long, private val random: SecureRandom = SecureRandom()) {
    sealed interface Knock {
        data object In : Knock
        data object Wrong : Knock
        data class Locked(val seconds: Long) : Knock
    }

    @Volatile var code: String = digits()
        private set
    val invite: String = key(16)
    /** There is a new code because of guessing, and no one has come in with it yet. */
    @Volatile var guessed = false
        private set
    private class Tries { var wrong = 0; var until = 0L }
    private val tries = LinkedHashMap<String, Tries>()
    private val recent = ArrayDeque<Long>()
    private var lockedUntil: Long? = null

    private fun digits() = (100_000 + random.nextInt(900_000)).toString()
    fun key(bytes: Int): String = ByteArray(bytes).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    @Synchronized fun knock(from: String, typed: String, scanned: String): Knock {
        if (scanned.isNotEmpty() && same(scanned, invite)) return Knock.In
        val t = now()
        fun locked(until: Long) = Knock.Locked((until - t + SECOND - 1) / SECOND)
        lockedUntil?.let { if (t < it) return locked(it) }
        val mine = tries.getOrPut(from) { Tries() }
        while (tries.size > KEPT) tries.remove(tries.keys.first())
        if (mine.wrong >= RemoteAuth.PER_ADDRESS && t < mine.until) return locked(mine.until)
        if (same(typed.filter { it in '0'..'9' }, code)) {
            tries.remove(from)
            guessed = false
            return Knock.In
        }
        // (An old QR code, from another party, is no guess.)
        if (typed.isEmpty()) return Knock.Wrong
        mine.wrong++
        if (mine.wrong >= RemoteAuth.PER_ADDRESS) mine.until = t + LOCK * (1L shl (mine.wrong - RemoteAuth.PER_ADDRESS).coerceAtMost(6))
        recent.addLast(t)
        while (t - recent.first() > WINDOW) recent.removeFirst()
        if (recent.size >= RemoteAuth.IN_ALL) {
            recent.clear()
            lockedUntil = t + LOCK
            code = digits()
            guessed = true
        }
        return Knock.Wrong
    }

    private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private companion object {
        const val SECOND = 1_000_000_000L
        const val LOCK = RemoteAuth.LOCK_MS * 1_000_000
        const val WINDOW = RemoteAuth.WINDOW_MS * 1_000_000
        const val KEPT = 300
    }
}

/**
 * The party's page for guests without Prism (1.9.1 N7, phone and Windows): a browser on the same Wi-Fi sees what's playing
 * and what's next, searches for songs and suggests them; the host says yes or no, or lets them in by themselves ([auto]).
 *
 * It is a server of its own, with its own port, threads, code and keys: nothing of the web remote can be reached from here,
 * and a key of one means nothing to the other. It lives from [start] to [close] (the switch, or the party's end), and what
 * it knows is only in memory. Everything a guest can make the host do is bounded, by the guest's key and by its address, so
 * a guest that forgets its cookie starts no fresh count. A song is suggested by an id this page's own search gave that
 * guest, and goes in as this side knows it.
 */
class PartyWeb(
    private val host: Host,
    /** The page's files by name. */
    private val asset: (String) -> ByteArray?,
    port: Int = PORT,
    allow: (InetAddress) -> Boolean = Lan::isLocal,
    private val now: () -> Long = System::nanoTime,
    /** A wrong code is answered this much later. */
    private val wrongDelayMs: Long = 700,
    limits: HttpLimits = LIMITS,
) {
    /** The party's side; called from this server's threads. */
    interface Host {
        /** What is playing and what comes next. */
        fun playing(): Msg.State
        /** The host's own search for songs; null when it didn't answer. */
        suspend fun search(query: String): List<Song>?
        /** Whether the host's explicit filter lets [song] play. */
        fun mayPlay(song: Song): Boolean
        /** Whether [songId] is playing or still to come. */
        fun queued(songId: String): Boolean
        /** Puts [song] in the queue as a guest's of the party, unless it's there already or can't be; looked at and done in one go. */
        suspend fun add(by: String, song: Song): Added
        /** Names that are taken: the host's and the guests' with Prism. */
        fun names(): Collection<String>
        /** This device's address on the local network. */
        fun address(): String?
        /** The language Prism is in, as a web page says it ("de", "pt-BR"). */
        fun language(): String
        fun changed(view: PartyWebView)
    }
    enum class Added { YES, THERE, NO }

    private enum class Fate { ASKING, WAITING, ADDED, NO }
    private class Asked(val id: Long, val song: Song, val guest: Guest, val from: String, val at: Long, @Volatile var fate: Fate)

    /** What one guest, or one address, has used up. */
    private class Spent(now: () -> Long) {
        val all = Bucket(60.0, 5.0, now)
        var searched: Long? = null
        var suggested: Long? = null
    }
    private inner class Guest(val name: String, val from: String) {
        val spent = Spent(now)
        var seen = now()
        /** Songs the search gave this guest, the last ones. */
        val offered = LinkedHashMap<String, Song>()
    }

    private val door = WebDoor(now)
    private val http = HttpServer("prism-party-web", port, maxBody = MAX_BODY, allow = { it is Inet4Address && allow(it) }, limits = limits, handler = ::handle)
    private val json = Json { ignoreUnknownKeys = true }

    // Under [guard]; the host is never called while it is held.
    private val guard = Any()
    private var closed = false
    /** By the hash of their key. */
    private val guests = LinkedHashMap<String, Guest>()
    private val addresses = object : LinkedHashMap<String, Spent>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Spent>) = size > KEPT_ADDRESSES
    }
    private val asked = ArrayList<Asked>()
    private var ids = 0L
    private val searches = Bucket(SEARCH_BURST, SEARCHES_PER_SECOND, now)
    private var answering = 0

    private val searching = Semaphore(SEARCHES_AT_ONCE)
    private val telling = Any()

    /** Suggestions go in without asking. (What waits already still does.) */
    @Volatile var auto = false
        set(on) { field = on; changed() }

    val port: Int get() = http.port
    /** (Also this page's own name: no two are alike.) */
    val invite: String get() = door.invite
    val running: Boolean get() = http.running

    fun start(): Boolean = http.start().also { if (it) changed() }

    /** Over: the port is closed, every connection cut, every key worthless. */
    fun close() {
        synchronized(guard) { closed = true; guests.clear(); asked.clear() }
        http.stop()
    }

    fun view(): PartyWebView {
        val address = host.address()
        return synchronized(guard) {
            PartyWebView(address, http.port, door.code, door.invite, auto, asked.filter { it.fate == Fate.WAITING }.map { WebSuggestion(it.id, it.song, it.guest.name) }, door.guessed)
        }
    }

    /** (One at a time, so the last one told is the last one made.) */
    private fun changed() = synchronized(telling) { if (http.running) host.changed(view()) }

    // ------------------------------------------------------------ The host's answers

    /** The host's yes to suggestion [id]. */
    suspend fun approve(id: Long) {
        val a = synchronized(guard) { asked.firstOrNull { it.id == id && it.fate == Fate.WAITING }?.also { it.fate = Fate.ASKING } } ?: return
        try {
            a.fate = if (host.add(a.guest.name, a.song) == Added.NO) Fate.NO else Fate.ADDED
        } finally {
            if (a.fate == Fate.ASKING) a.fate = Fate.WAITING
            changed()
        }
    }

    /** The host's no. */
    fun decline(id: Long) {
        synchronized(guard) { asked.firstOrNull { it.id == id && it.fate == Fate.WAITING } ?: return }.fate = Fate.NO
        changed()
    }

    // ------------------------------------------------------------ What a browser asks

    private val security = mapOf(
        "Content-Security-Policy" to "default-src 'none'; img-src 'self' https://*.ytimg.com https://*.googleusercontent.com https://*.ggpht.com; " +
            "style-src 'self'; script-src 'self'; font-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
        "X-Frame-Options" to "DENY",
        "X-Content-Type-Options" to "nosniff",
        "Referrer-Policy" to "no-referrer",
        "Cache-Control" to "no-store",
    )

    private fun handle(req: HttpRequest, res: HttpResponse) {
        if (!Lan.hostIsLocalName(req.header("host"))) { res.text(403, "Open the party by the address on the host's screen", security); return }
        val from = PartyDoor.placeOf(req.remote)
        if (!synchronized(guard) { spentBy(from).all.take() }) return slow(res)
        val path = req.path
        if (!path.startsWith("/api/")) { page(path, res); return }
        val change = req.method == "POST"
        if (req.method != "GET" && !change) { res.text(405, "", security + ("Allow" to "GET, POST")); return }
        if (change && req.header("x-prism") != "1") { res.json(403, """{"error":"header"}""", security); return }
        val key = req.cookie(COOKIE)?.takeIf { k -> k.length == KEY_LENGTH && k.all { it in '0'..'9' || it in 'a'..'f' } }?.let(RemoteAuth::hash)
        when {
            path == "/api/hello" && !change -> { hello(key, res); return }
            path == "/api/join" && change -> { join(from, key, body(req), res); return }
        }
        val guest = synchronized(guard) { guests[key]?.also { it.seen = now() } }
            ?: run { res.json(401, """{"error":"join"}""", security); return }
        if (!synchronized(guard) { guest.spent.all.take() }) return slow(res)
        when {
            path == "/api/state" && !change -> res.json(200, state(guest), security)
            path == "/api/search" && change -> search(guest, from, body(req).str("q").trim().take(MAX_QUERY), res)
            path == "/api/suggest" && change -> suggest(guest, from, body(req).str("id"), res)
            path == "/api/leave" && change -> {
                synchronized(guard) { guests.remove(key) }
                res.json(200, """{"ok":true}""", security + ("Set-Cookie" to "$COOKIE=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict"))
            }
            else -> res.json(404, """{"error":"unknown"}""", security)
        }
    }

    private fun body(req: HttpRequest): JsonObject =
        runCatching { json.parseToJsonElement(req.bodyText) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
    private fun JsonObject.str(k: String): String = (this[k] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /** (Under [guard].) */
    private fun spentBy(from: String): Spent = addresses.getOrPut(from) { Spent(now) }

    /** An answer that isn't what was asked for, with why in plain words. */
    private fun no(res: HttpResponse, status: Int, error: String, text: Int, headers: Map<String, String> = emptyMap()) =
        res.json(status, buildJsonObject { put("error", error); put("text", tr(text)) }.toString(), security + headers)
    private fun slow(res: HttpResponse) = no(res, 429, "slow", R.string.party_web_slow)

    private fun page(path: String, res: HttpResponse) {
        val name = if (path == "/") "index.html" else path.removePrefix("/")
        val type = FILES[name] ?: run { res.text(404, "", security); return }
        val bytes = asset(name) ?: run { res.text(404, "", security); return }
        res.send(200, type, bytes, security)
    }

    private fun hello(key: String?, res: HttpResponse) {
        val isIn = synchronized(guard) { key != null && key in guests }
        val language = host.language()
        res.json(200, buildJsonObject {
            put("in", isIn)
            put("lang", language)
            put("dir", if (language.substringBefore('-') in RIGHT_TO_LEFT) "rtl" else "ltr")
            putJsonObject("words") { for ((k, id) in WORDS) put(k, tr(id)) }
        }.toString(), security)
    }

    private fun join(from: String, before: String?, body: JsonObject, res: HttpResponse) {
        val code = door.code
        val knock = door.knock(from, body.str("code").take(20), body.str("invite").take(64))
        if (door.code != code) changed()
        when (knock) {
            is WebDoor.Knock.Locked -> no(res, 429, "locked", R.string.party_web_locked, mapOf("Retry-After" to knock.seconds.toString()))
            WebDoor.Knock.Wrong -> {
                // (A few wait at a time, the rest hear at once: guessers can't hold the threads. What stops them is the door.)
                val waits = synchronized(guard) { (answering < ANSWERING).also { if (it) answering++ } }
                if (waits) try { Thread.sleep(wrongDelayMs) } finally { synchronized(guard) { answering-- } }
                no(res, 403, "code", R.string.party_web_wrong)
            }
            WebDoor.Knock.In -> {
                val taken = host.names()
                val key = door.key(KEY_LENGTH / 2)
                val fine = synchronized(guard) {
                    if (closed) return@synchronized false
                    if (before != null) guests.remove(before)
                    // One device is a few browsers at most: the one longest quiet makes room for its next.
                    val here = guests.entries.filter { it.value.from == from }
                    if (here.size >= GUESTS_PER_ADDRESS) guests.remove(here.minBy { it.value.seen }.key)
                    // With everyone here, one who hasn't looked for ten minutes gives up the place.
                    if (guests.size >= MAX_GUESTS) guests.entries.minBy { it.value.seen }.takeIf { now() - it.value.seen > QUIET }?.let { guests.remove(it.key) }
                    if (guests.size >= MAX_GUESTS) return@synchronized false
                    guests[RemoteAuth.hash(key)] = Guest(nameFor(webGuestName(body.str("name")).ifEmpty { tr(R.string.a_guest) }, taken), from)
                    true
                }
                if (!fine) return no(res, 403, "full", R.string.party_web_full)
                changed()
                // (The key is good for this party only, whatever the browser makes of the date.)
                res.json(200, """{"ok":true}""", security + ("Set-Cookie" to "$COOKIE=$key; Path=/; Max-Age=86400; HttpOnly; SameSite=Strict"))
            }
        }
    }

    /** [wanted], told apart from everyone who has that name already. (Under [guard].) */
    private fun nameFor(wanted: String, taken: Collection<String>): String {
        val all = (taken + guests.values.map { it.name }).mapTo(HashSet()) { it.lowercase() }
        if (wanted.lowercase() !in all) return wanted
        return (2..999).asSequence().map { n -> "${cut(wanted, MAX_NAME - 4).trim()} $n" }.first { it.lowercase() !in all }
    }

    // ------------------------------------------------------------ What's playing

    private val lookGuard = Any()
    private var lookedAt = 0L
    private var looked: Msg.State? = null

    /** (Everyone's pages ask every few seconds: the player is looked at once a second for all of them.) */
    private fun playing(): Msg.State = synchronized(lookGuard) {
        looked?.takeIf { now() - lookedAt < LOOK_EVERY } ?: host.playing().also { looked = it; lookedAt = now() }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.song(s: Song, size: Int) {
        put("title", s.title.take(300))
        put("artist", s.artistText.take(300))
        // Pictures only from YouTube's own servers (a file's own cover, or a podcast's, isn't shown).
        s.fromPeer()?.thumbnail?.let { put("art", hiRes(it, size) ?: it) }
    }

    /** What's playing, what's next and what became of this guest's own suggestions. Nothing else about the host. */
    private fun state(guest: Guest): String {
        val s = playing()
        val mine = synchronized(guard) { asked.filter { it.guest === guest }.takeLast(MINE_SHOWN).reversed().map { it.song to it.fate } }
        return buildJsonObject {
            put("name", guest.name)
            s.songs.firstOrNull()?.let { now -> putJsonObject("now") { song(now, 544); s.addedBy[now.id]?.let { put("by", it) } } }
            putJsonArray("next") { s.songs.drop(1).take(NEXT_SHOWN).forEach { n -> addJsonObject { song(n, 120); s.addedBy[n.id]?.let { put("by", it) } } } }
            putJsonArray("mine") {
                mine.forEach { (m, fate) -> addJsonObject { song(m, 120); put("fate", when (fate) { Fate.ADDED -> "added"; Fate.NO -> "no"; else -> "waiting" }) } }
            }
        }.toString()
    }

    // ------------------------------------------------------------ Searching and suggesting

    private fun soon(last: Long?, every: Long) = last != null && now() - last < every

    private fun search(guest: Guest, from: String, query: String, res: HttpResponse) {
        if (query.isEmpty()) { res.json(200, """{"songs":[]}""", security); return }
        val may = synchronized(guard) {
            val address = spentBy(from)
            if (soon(guest.spent.searched, SEARCH_EVERY) || soon(address.searched, SEARCH_EVERY) || !searches.take()) return@synchronized false
            guest.spent.searched = now(); address.searched = now()
            true
        }
        if (!may || !searching.tryAcquire()) return slow(res)
        val found = try {
            runBlocking { withTimeoutOrNull(SEARCH_MS) { host.search(query) } }
        } catch (e: Exception) { null } finally { searching.release() }
        found ?: return no(res, 503, "search", R.string.party_web_no_answer)
        val songs = found.mapNotNull { it.fromPeer() }.filter { host.mayPlay(it) }.distinctBy { it.id }.take(RESULTS)
        synchronized(guard) {
            for (s in songs) { guest.offered.remove(s.id); guest.offered[s.id] = s }
            while (guest.offered.size > OFFERED) guest.offered.remove(guest.offered.keys.first())
        }
        res.json(200, buildJsonObject {
            putJsonArray("songs") { songs.forEach { s -> addJsonObject { put("id", s.id); song(s, 120) } } }
        }.toString(), security)
    }

    private fun suggest(guest: Guest, from: String, id: String, res: HttpResponse) {
        val song = synchronized(guard) { guest.offered[id] }?.takeIf { host.mayPlay(it) } ?: return no(res, 404, "search", R.string.party_web_again)
        var refused: (() -> Unit)? = null
        var undo = {}
        val mine = synchronized(guard) {
            val address = spentBy(from)
            val open = asked.filter { it.fate == Fate.WAITING || it.fate == Fate.ASKING }
            refused = when {
                closed -> ({ res.json(401, """{"error":"join"}""", security) })
                // (One that went in this moment may not show in the queue yet.)
                asked.any { it.song.id == id && (it.fate == Fate.WAITING || it.fate == Fate.ASKING || it.fate == Fate.ADDED && now() - it.at < JUST) } ->
                    ({ no(res, 409, "already", R.string.party_web_already) })
                open.count { it.guest === guest } >= WAITING_EACH || open.count { it.from == from } >= WAITING_EACH -> ({ no(res, 429, "waiting", R.string.party_web_enough) })
                open.size >= WAITING_ALL -> ({ no(res, 429, "waiting", R.string.party_web_many) })
                soon(guest.spent.suggested, SUGGEST_EVERY) || soon(address.suggested, SUGGEST_EVERY) -> ({ slow(res) })
                else -> null
            }
            if (refused != null) return@synchronized null
            val was = guest.spent.suggested to address.suggested
            guest.spent.suggested = now(); address.suggested = now()
            val a = Asked(++ids, song, guest, from, now(), Fate.ASKING)
            asked += a
            // (What was answered long ago is forgotten.)
            val done = asked.filter { it.fate == Fate.ADDED || it.fate == Fate.NO }
            if (done.size > KEPT_DONE) asked.removeAll(done.take(done.size - KEPT_DONE).toSet())
            // A song that's in the queue already costs nothing.
            undo = { asked.remove(a); guest.spent.suggested = was.first; address.suggested = was.second }
            a
        }
        refused?.let { it(); return }
        mine ?: return
        var fate = Fate.WAITING
        var there = false
        try {
            if (host.queued(id)) there = true
            else if (auto) when (runBlocking { host.add(guest.name, song) }) {
                Added.YES -> fate = Fate.ADDED
                Added.THERE -> there = true
                Added.NO -> fate = Fate.NO
            }
        } catch (e: Exception) {
            // (The host didn't take it now: it waits for a yes like any other.)
        } finally {
            synchronized(guard) { if (there) undo() else mine.fate = fate }
        }
        if (there) return no(res, 409, "queued", R.string.party_web_queued)
        changed()
        res.json(200, """{"fate":"${when (fate) { Fate.ADDED -> "added"; Fate.NO -> "no"; else -> "waiting" }}"}""", security)
    }

    companion object {
        const val PORT = 47326
        const val COOKIE = "prism_party"
        const val MAX_NAME = 24
        const val MAX_GUESTS = 30
        const val GUESTS_PER_ADDRESS = 3
        const val WAITING_EACH = 5
        const val WAITING_ALL = 100
        const val NEXT_SHOWN = 20
        const val SEARCHES_AT_ONCE = 3
        private const val SECOND = 1_000_000_000L
        const val SUGGEST_EVERY = 10 * SECOND
        const val SEARCH_EVERY = 2 * SECOND
        /** Everyone's searches together: a few at once, then about one a second. */
        const val SEARCH_BURST = 6.0
        const val SEARCHES_PER_SECOND = 1.0
        private const val SEARCH_MS = 12_000L
        private const val QUIET = 600 * SECOND
        private const val JUST = 5 * SECOND
        private const val LOOK_EVERY = SECOND
        private const val KEY_LENGTH = 64
        private const val MAX_BODY = 2 * 1024
        private const val MAX_QUERY = 100
        private const val RESULTS = 20
        private const val OFFERED = 100
        private const val MINE_SHOWN = 20
        private const val KEPT_DONE = 300
        private const val KEPT_ADDRESSES = 500
        private const val ANSWERING = 4
        val LIMITS = HttpLimits(connections = 48, perAddress = 8, maxHead = 8 * 1024, requestMs = 6_000, wholeMs = 20_000)

        /** Every file the page has; nothing else is served. */
        private val FILES = mapOf(
            "index.html" to "text/html; charset=utf-8", "party.css" to "text/css; charset=utf-8", "party.js" to "text/javascript; charset=utf-8",
            "icon.svg" to "image/svg+xml", "outfit.ttf" to "font/ttf",
        )
        private val RIGHT_TO_LEFT = setOf("ar", "fa", "he", "iw", "ur")

        /** The page's words, in the host's language. */
        private val WORDS = mapOf(
            "title" to R.string.party_web_title, "name" to R.string.your_name, "code" to R.string.party_web_code, "join" to R.string.join_2,
            "leave" to R.string.leave, "now" to R.string.widget_now_playing, "nothing" to R.string.nothing_playing_yet, "next" to R.string.up_next,
            "by" to R.string.party_added_by, "find" to R.string.search_songs_hint, "none" to R.string.party_web_no_songs, "suggest" to R.string.party_web_suggest,
            "mine" to R.string.party_web_mine, "waiting" to R.string.party_web_waits, "added" to R.string.added_to_queue, "no" to R.string.party_web_declined,
            "gone" to R.string.party_web_gone,
        )

        /** Where the page's files are among Prism's assets (its icon and font are the web remote's). */
        fun assetPath(name: String): String = if (name == "icon.svg") "remote/icon.svg" else "party/$name"

        /** At most [n] characters, never half of one. */
        private fun cut(s: String, n: Int): String = if (s.length <= n) s else s.take(if (s[n - 1].isHighSurrogate()) n - 1 else n)

        /**
         * A name as it was typed on the page, made safe to show anywhere: no control characters, none that turn the
         * direction of the text around it or can't be seen (but the joiners some scripts and emoji need), one line, at most
         * [MAX_NAME] long; empty when nothing to see is left.
         */
        fun webGuestName(said: String): String {
            val b = StringBuilder()
            var i = 0
            while (i < said.length && i < 200) {
                val c = said.codePointAt(i)
                i += Character.charCount(c)
                when (Character.getType(c).toByte()) {
                    Character.CONTROL -> if (c in 9..13 && b.isNotEmpty() && !b.endsWith(' ')) b.append(' ')
                    Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR -> if (b.isNotEmpty() && !b.endsWith(' ')) b.append(' ')
                    Character.FORMAT -> if (c == 0x200C || c == 0x200D) b.appendCodePoint(c)
                    Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED -> Unit
                    else -> b.appendCodePoint(c)
                }
            }
            val name = cut(b.toString().trim(), MAX_NAME).trim()
            return if (name.any { it.isLetterOrDigit() || it.isSurrogate() || it.code in 0x2190..0x2BFF }) name else ""
        }
    }
}
