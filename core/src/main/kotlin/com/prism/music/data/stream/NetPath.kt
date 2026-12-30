package com.prism.music.data.stream

import com.prism.music.core.KeyValueStore
import com.prism.music.data.innertube.InnerTube
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * GitHub #408 (1.8.7): a link that plays on mobile data and is refused (403) on one Wi-Fi. The guess, still unproven:
 * YouTube ties a link to the address that asked for it, and on that network the media leaves by another one (the API
 * request over IPv6, the stream over IPv4, or another address of a carrier's pool). What's written down to tell is only
 * an address's family, v4 or v6: an address itself is read to classify it and dropped, never logged or kept.
 */
object NetFamily {
    const val V4 = "v4"
    const val V6 = "v6"

    /** The response header [Tag] puts the connection's family in, for the stream interceptor to read. */
    const val HEADER = "X-Prism-Family"

    fun of(address: InetAddress?): String? = when (address) {
        is Inet4Address -> V4
        is Inet6Address -> V6
        else -> null
    }

    /**
     * The family of an address written as text (a link's `ip=`), without looking anything up: dotted digits are v4,
     * anything with a colon is v6. Anything else (a host name, nothing) is unknown.
     */
    fun ofLiteral(text: String?): String? = when {
        text.isNullOrBlank() -> null
        text.contains(':') -> V6
        Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(text) -> V4
        else -> null
    }

    /** The family a googlevideo link was made for (its `ip=`), or null when it doesn't say. */
    fun ofLink(url: HttpUrl): String? = ofLiteral(url.queryParameter("ip"))
    fun ofLink(url: String): String? = url.toHttpUrlOrNull()?.let(::ofLink)

    /** The family the last request on this thread went out by ([Tag] sets it); synchronous calls run on their caller's thread. */
    private val last = ThreadLocal<String?>()

    fun clearLast() = last.remove()
    fun last(): String? = last.get()

    /**
     * A network interceptor: notes which family each request's connection uses, for this thread ([last]) and on the
     * response ([HEADER]). Only the family: the address goes no further than this function.
     */
    object Tag : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val family = of(chain.connection()?.route()?.socketAddress?.address)
            if (family != null) last.set(family)
            val resp = chain.proceed(chain.request())
            return if (family == null) resp else resp.newBuilder().header(HEADER, family).build()
        }
    }

    /**
     * One part of a diagnostics line: which family the link was asked for over ([asked], the player request), which one
     * it was made for ([link], its `ip=`), and which one its bytes were fetched over ([fetched]). Unknown ones read "?".
     * "(families differ)" ends it when two known ones don't match, so a reporter's file shows it at a glance.
     */
    /** A link as it's handed out: [line] without the fetch, which hasn't happened yet. */
    fun linkLine(asked: String?, link: String?): String =
        "asked over ${asked ?: "?"}, link for ${link ?: "?"}" + if (asked != null && link != null && asked != link) " (families differ)" else ""

    fun line(asked: String?, link: String?, fetched: String?): String {
        val known = listOfNotNull(asked, link, fetched).toSet()
        return "asked over ${asked ?: "?"}, link for ${link ?: "?"}, fetched over ${fetched ?: "?"}" +
            if (known.size > 1) " (families differ)" else ""
    }
}

/** IPv4 addresses only (all of them when a host has none), so a link and its stream leave by the same family (#408). */
class Ipv4OnlyDns(private val inner: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val all = inner.lookup(hostname)
        return all.filterIsInstance<Inet4Address>().ifEmpty { all }
    }
}

/**
 * Links asked for over IPv4 only carry a mark ([PARAM]), so the stream interceptor fetches them over IPv4 too
 * ([YouTubeStreamInterceptor]), and takes the mark off before googlevideo sees it.
 */
object Ipv4Links {
    const val PARAM = "prism_v4"

    fun mark(url: String): String = url.toHttpUrlOrNull()?.newBuilder()?.setQueryParameter(PARAM, "1")?.build()?.toString() ?: url
    fun isMarked(url: HttpUrl): Boolean = url.queryParameter(PARAM) != null
    fun isMarked(url: String): Boolean = url.toHttpUrlOrNull()?.let(::isMarked) == true
    fun strip(url: HttpUrl): HttpUrl = if (isMarked(url)) url.newBuilder().removeAllQueryParameters(PARAM).build() else url
}

/** Told about each googlevideo response the stream interceptor gets: its link, its code and the family it came over. */
fun interface StreamWatch {
    fun fetched(url: HttpUrl, code: Int, family: String?)
}

/** A way of getting a song's link ([StreamResolver]'s ladder) and whether it was asked over IPv4 only. */
data class StreamWay(val name: String, val ipv4: Boolean) {
    override fun toString() = if (ipv4) "$name over IPv4 only" else name

    companion object {
        const val DIRECT = "visionOS"
        const val NEWPIPE = "NewPipe"
        const val ACCOUNT = "account:"
    }
}

/**
 * I430: how many links one song may be asked for, sized from the ways there are, for all that read one (the phone's
 * player and downloads, Windows' player, downloads and music videos). The other visitors came on top of the ways: three
 * numbers of their own ran out before NewPipe and the account, which some songs only play by (#101, "Beat It"), had a turn.
 */
object LinkTries {
    /** Visitor ids a song is refused on before it goes on to the next way ([VisitorRefusals]). */
    const val VISITORS = 3

    /** Fresh links after a refused one: the other visitors', then over IPv4 only, NewPipe's and the account's. */
    const val FRESH = VISITORS - 1 + 3
}

/**
 * I430 (1.9.1): what YouTube refuses the visionOS app's links by. Measured live on 20 Dec: it's the visitor id they were
 * asked with. About one new visitor id in four has every link refused, for every song, for as long as it was watched
 * (4 minutes, 60 asks each); the others none (240 asks). So a refused link says "another visitor id", not "another way":
 * only a song refused on [LinkTries.VISITORS] of them in a row (1.6 % by chance) goes on to the next way.
 */
internal class VisitorRefusals(private val now: () -> Long = System::currentTimeMillis) {
    private class Count(val n: Int, val at: Long)

    private val visitors = LinkedHashSet<InnerTube.VisionVisitor>()
    private val songs = HashMap<String, Count>()
    private val left = HashMap<String, MutableMap<String, Long>>()

    /**
     * [visitor]'s links are refused, those of lookups under way with it too. Handed out again since, the same id is the
     * only one YouTube has for us: that is another [InnerTube.VisionVisitor], and its links are taken as they come.
     */
    @Synchronized fun refuse(visitor: InnerTube.VisionVisitor) {
        visitors += visitor
        while (visitors.size > KEPT) visitors.remove(visitors.first())
    }

    /** Links asked for as [visitor] are refused; null: a link that has none. */
    @Synchronized fun isRefused(visitor: InnerTube.VisionVisitor?): Boolean = visitor != null && visitor in visitors

    /** [song]'s link was refused again; true while it's worth asking the same way with another visitor id. */
    @Synchronized fun askAgain(song: String): Boolean {
        val at = now()
        songs.values.removeAll { at - it.at !in 0..SONG_MS } // a time ahead of now: the clock was set back
        val n = (songs[song]?.n ?: 0) + 1
        songs[song] = Count(n, at)
        return n < LinkTries.VISITORS
    }

    /** [song] went on from the visionOS app's own links on [network]. */
    @Synchronized fun leftDirect(network: String, song: String) {
        left.getOrPut(network) { HashMap() }[song] = now()
    }

    /** Enough songs did, lately, for it to be [network]'s doing: NewPipe (~2 s a lookup, not 0.2) may go first there. */
    @Synchronized fun networkRefuses(network: String): Boolean {
        val at = now()
        val songs = left[network] ?: return false
        songs.values.removeAll { at - it !in 0..NETWORK_MS }
        return songs.size >= PER_NETWORK
    }

    /** Another network: each song starts afresh. */
    @Synchronized fun anotherNetwork() = songs.clear()

    companion object {
        const val PER_NETWORK = 3
        const val SONG_MS = 10 * 60_000L
        const val NETWORK_MS = 60 * 60_000L
        private const val KEPT = 16
    }
}

/**
 * Which way last worked on each network after the usual one was refused (#408), tried first there next time and
 * forgotten when it's refused, and after [KEEP_MS] (I430), so the usual way gets another try. Keyed by the resolver's opaque network id; at most [cap] networks, the least recently
 * used going first. Kept in [prefs] (never in a backup: Backup's PREFS_PARTS maps [PREFS] to null).
 */
class WayMemory(private val prefs: KeyValueStore?, private val cap: Int = CAP, private val now: () -> Long = System::currentTimeMillis) {
    private class Kept(val way: StreamWay, val at: Long, val since: Long)

    private val ways = LinkedHashMap<String, Kept>(16, 0.75f, true)

    init {
        // Oldest first, by when each was written: the access order starts as it was.
        prefs?.all()?.toList()
            ?.mapNotNull { (k, v) -> decode(v)?.let { k to it } }
            ?.sortedBy { it.second.at }
            ?.forEach { (k, kept) -> ways[k] = kept }
        trim()
    }

    @Synchronized fun get(network: String): StreamWay? {
        val kept = ways[network] ?: return null
        if (now() - kept.since in 0..KEEP_MS) return kept.way
        forget(network)
        return null
    }

    @Synchronized fun worked(network: String, way: StreamWay) {
        val kept = Kept(way, now(), if (get(network) == way) ways.getValue(network).since else now())
        ways[network] = kept
        prefs?.putString(network, encode(kept))
        trim()
    }

    /** [way] was refused on [network]: forgotten there if it's the one remembered (whether or not over IPv4 only). */
    @Synchronized fun refused(network: String, way: StreamWay): Boolean {
        if (get(network)?.name != way.name) return false
        forget(network)
        return true
    }

    private fun forget(network: String) {
        ways.remove(network)
        prefs?.remove(network)
    }

    @Synchronized fun size() = ways.size

    private fun trim() {
        while (ways.size > cap) {
            val oldest = ways.keys.first()
            forget(oldest)
        }
    }

    companion object {
        const val PREFS = "stream_ways"
        const val CAP = 20
        const val KEEP_MS = 6 * 60 * 60_000L

        private fun encode(k: Kept) = "${k.way.name}|${if (k.way.ipv4) 4 else 0}|${k.at}|${k.since}"

        /** Up to 1.9.0 a way was kept without [Kept.since]; NewPipe was then kept after one refusal, so it isn't believed. */
        private fun decode(text: String): Kept? {
            val parts = text.split('|')
            if (parts.size !in 3..4 || parts[0].isBlank()) return null
            if (parts.size == 3 && parts[0] == StreamWay.NEWPIPE) return null
            val at = parts[2].toLongOrNull() ?: 0L
            return Kept(StreamWay(parts[0], parts[1] == "4"), at, parts.getOrNull(3)?.toLongOrNull() ?: at)
        }
    }
}

/**
 * The links handed out lately ([StreamResolver.resolve]): which song and way each came from, which family it was asked
 * over, and whether its bytes have been fetched yet. At most [cap] links; the oldest go first.
 */
internal class LinkBook(private val cap: Int = 64) {
    /** [formats]: the lookup the link came from, so a link given up on forgets that lookup only (#514). */
    class Entry(val songId: String, val way: StreamWay, val asked: String?, val remember: Boolean, val formats: Any? = null) {
        @Volatile var fetched = false
    }

    private val links = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > cap
    }

    /** Notes [url]'s link; false when it was noted already (its first note, and whether it's been fetched, stay). */
    @Synchronized fun note(url: String, entry: Entry): Boolean {
        val key = url.toHttpUrlOrNull()?.let(::keyOf) ?: return false
        if (links.containsKey(key)) return false
        links[key] = entry
        return true
    }
    @Synchronized fun find(url: HttpUrl): Entry? = links[keyOf(url)]

    companion object {
        /** A link's identity, whatever range and request number a fetch adds to it: its answer, format and expiry. */
        fun keyOf(url: HttpUrl): String =
            "${url.host}|${url.queryParameter("ei") ?: url.queryParameter("id")}|${url.queryParameter("itag")}|${url.queryParameter("expire")}"
    }
}
