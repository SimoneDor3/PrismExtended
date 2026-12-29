package com.prism.music

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.stream.StreamResolver
import com.prism.music.data.stream.YouTubeStreamInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.TimeUnit

/**
 * I430 / I425 (1.9.1), live against YouTube, signed out. What came of it (20 Dec): refusals go by the visitor id a link was
 * asked with ([refusalsPerVisitor]), not by the song or at random. The first look: a song's link read the way the phone reads it after Load ahead
 * saved its first 320 KB (bytes 0..327679 first, the rest from 327680 a moment later), beside the same link read
 * straight through. GitHub #812's log had every such link refused at byte 327680.
 */
@Category(LiveNetwork::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StreamStall430LiveTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val http = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
    /** As the phone's streamHttp: googlevideo's links go through the interceptor, in 1 MiB chunks. */
    private val streamHttp = http.newBuilder().addInterceptor(YouTubeStreamInterceptor(http)).build()
    private val time = SimpleDateFormat("HH:mm:ss.SSS")

    /** The songs of #812's log. */
    private val songs = listOf("ehi6ctTHnKc", "QdjNZCuMhSA", "RuLK5kA-Umc", "jS_47ws4LXI", "c7D0F2ACkuk")

    private fun log(line: String) = println("[430 live] ${time.format(Date())} $line")

    /** Reads [range] of [url] (up to [max] bytes); the code and the bytes read, or the failure. */
    private fun read(url: String, range: String, max: Long): String {
        val req = Request.Builder().url(url).header("Range", "bytes=$range").build()
        return runCatching {
            streamHttp.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@use "HTTP ${r.code}"
                val src = r.body.source()
                var got = 0L
                val buf = okio.Buffer()
                while (got < max) {
                    val n = src.read(buf, minOf(65_536L, max - got))
                    if (n < 0) break
                    got += n
                    buf.clear()
                }
                "HTTP ${r.code}, $got bytes"
            }
        }.getOrElse { "failed: ${it.javaClass.simpleName}: ${it.message}" }
    }

    private fun visionOsLink(tube: InnerTube, id: String, itag: Int): String? {
        val res = tube.visionOsPlayer(id)
        val formats = (res["streamingData"] as? JsonObject)?.get("adaptiveFormats") as? JsonArray
            ?: return null.also { log("$id visionOS: no formats, ${res["playabilityStatus"]}") }
        return formats.mapNotNull { it as? JsonObject }
            .firstOrNull { it["itag"]?.jsonPrimitive?.content == itag.toString() }?.get("url")?.jsonPrimitive?.content
    }

    private fun newPipeLink(id: String, itag: Int): String? =
        StreamInfo.getInfo(ServiceList.YouTube, "https://www.youtube.com/watch?v=$id").audioStreams
            .firstOrNull { it.itag == itag && it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }?.content

    /** A refused [url] asked again as it was, after each pause: does a refusal pass? */
    private fun again(url: String, range: String): String =
        listOf(1_000L, 3_000L, 6_000L).joinToString("; ") { ms -> Thread.sleep(ms); "+${ms / 1000} s ${read(url, range, 65_536)}" }

    private fun describe(url: String): String {
        val u = url.toHttpUrl()
        return "c=${u.queryParameter("c")} clen=${u.queryParameter("clen")} pot=${u.queryParameter("pot") != null} " +
            "ratebypass=${u.queryParameter("ratebypass")} sabr=${u.queryParameter("sabr")}"
    }

    @Test fun aLinkReadAfterItsFirst320KbAndStraightThrough() {
        val repo = SettingsRepository(context, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val tube = InnerTube(http, { repo.current }, repo::setVisitorData)
        runBlocking { tube.post("browse", buildJsonObject { put("browseId", "FEmusic_home") }) }
        StreamResolver(context, http, repo, tube) // NewPipe.init
        for (id in songs) for (itag in listOf(251, 140)) for (way in listOf("visionOS", "NewPipe")) {
            fun link() = runCatching { if (way == "visionOS") visionOsLink(tube, id, itag) else newPipeLink(id, itag) }
                .onFailure { log("$id $way itag $itag: no link ($it)") }.getOrNull()
            // As after Load ahead: the first 320 KB, then the rest from there a few seconds later.
            link()?.let { url ->
                log("$id $way itag $itag ${describe(url)}")
                log("  prebuffer 0-327679: ${read(url, "0-327679", 327_680)}")
                Thread.sleep(3_000)
                val then = read(url, "327680-", 1_500_000)
                log("  then 327680-: $then")
                if ("HTTP 403" in then || "403" in then) log("  same link again: ${again(url, "327680-")}")
            }
            // A fresh link read straight through, past its first 1 MiB chunk.
            link()?.let { url ->
                val r = read(url, "0-", 1_500_000)
                log("  fresh link, straight 0-: $r")
                if ("403" in r) log("  same link again from 1048576: ${again(url, "1048576-")}")
            }
            // A fresh link asked first from 327680 (no earlier request on it).
            link()?.let { url ->
                val r = read(url, "327680-", 300_000)
                log("  fresh link, first ask 327680-: $r")
                if ("403" in r) log("  same link again: ${again(url, "327680-")}")
            }
        }
    }

    /**
     * Are refusals random, or a song's own? 25 songs, [ROUNDS] fresh links each way and format, round by round (so one
     * song's links are asked minutes apart), each asked for a little from 320 KB and from 1 MiB on. Printed per song.
     */
    @Test fun refusalsPerSongOnFreshLinks() {
        val repo = SettingsRepository(context, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val tube = InnerTube(http, { repo.current }, repo::setVisitorData)
        runBlocking { tube.post("browse", buildJsonObject { put("browseId", "FEmusic_home") }) }
        StreamResolver(context, http, repo, tube) // NewPipe.init
        val radio = runBlocking { com.prism.music.data.innertube.YouTubeMusic(tube).next("c7D0F2ACkuk", "RDAMVMc7D0F2ACkuk").songs.map { it.id } }
        log("${radio.size} songs from the radio")
        val ids = (songs + "kOn-HdEg6AQ" + radio).distinct().take(25)
        val outcome = java.util.TreeMap<String, StringBuilder>()
        fun ask(id: String, way: String, itag: Int, link: String?) {
            val o = outcome.getOrPut("$way $itag $id") { StringBuilder() }
            if (link == null) { o.append('-'); return }
            val at320 = read(link, "327680-", 32_768)
            val at1M = if ("403" in at320) "" else read(link, "1048576-", 32_768)
            o.append(when { "403" in at320 -> 'R'; "403" in at1M -> 'r'; "206" in at320 && ("206" in at1M || "416" in at1M) -> '.'; else -> '?' })
        }
        repeat(ROUNDS) { round ->
            log("round ${round + 1}, ${ids.size} songs")
            for ((n, id) in ids.withIndex()) {
                for (itag in listOf(251, 140)) ask(id, "visionOS", itag, runCatching { visionOsLink(tube, id, itag) }.getOrNull())
                if (n < 20) ask(id, "NewPipe", 251, runCatching { newPipeLink(id, 251) }.getOrNull())
            }
        }
        log("done; R refused at 320 KB, r refused at 1 MiB, . served, - no link, ? something else")
        outcome.forEach { (k, v) -> log("$k $v") }
    }

    /**
     * Is it the visitor id? Each [InnerTube] asks for its own once and keeps it. Six of them ask for the same song in
     * turn, tick by tick, beside one made anew each tick. After a kept one's refusal: at once a fresh link from the same
     * visitor, and one from a new visitor.
     */
    @Test fun refusalsPerVisitor() {
        val repo = SettingsRepository(context, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        fun tube() = InnerTube(http, { repo.current }, repo::setVisitorData)
        val ids = songs + "kOn-HdEg6AQ"
        fun ask(t: InnerTube, id: String): Char {
            val link = runCatching { visionOsLink(t, id, 251) }.getOrNull() ?: return '-'
            val r = read(link, "327680-", 32_768)
            return if ("403" in r) 'R' else if ("206" in r) '.' else '?'
        }
        val kept = List(6) { tube() }
        val seen = List(6) { StringBuilder() }
        val fresh = StringBuilder()
        val again = StringBuilder()
        val anew = StringBuilder()
        repeat(TICKS) { tick ->
            val started = System.currentTimeMillis()
            val id = ids[tick % ids.size]
            kept.forEachIndexed { i, t ->
                val o = ask(t, id)
                seen[i].append(o)
                if (o == 'R') { again.append(ask(t, id)); anew.append(ask(tube(), id)) }
            }
            fresh.append(ask(tube(), id))
            Thread.sleep((4_000 - (System.currentTimeMillis() - started)).coerceAtLeast(0))
        }
        seen.forEachIndexed { i, o -> log("visitor ${i + 1} $o") }
        log("a new one $fresh")
        log("after a refusal, the same visitor: $again")
        log("after a refusal, a new visitor:    $anew")
    }

    /** The resolver itself: 24 starts (a visitor id each), three songs each; a refusal is told as the player tells it. */
    @Test fun theResolverGoesOnAsAnotherVisitor() {
        val repo = SettingsRepository(context, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val starts = (1..24).map {
            context.getSharedPreferences(com.prism.music.data.stream.WayMemory.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
            val streams = StreamResolver(context, http, repo, InnerTube(http, { repo.current }, repo::setVisitorData))
            streams.networkNow = { "live-net" }
            songs.take(3).joinToString(" ") { id ->
                val o = StringBuilder()
                for (n in 1..6) {
                    val t = System.nanoTime()
                    val url = streams.resolve(id).audioUrl
                    val ms = (System.nanoTime() - t) / 1_000_000
                    val clean = com.prism.music.data.stream.Ipv4Links.strip(url.toHttpUrl())
                    val refused = "403" in read(clean.toString(), "327680-", 32_768)
                    o.append(if (refused) "R" else ".").append(if (com.prism.music.data.stream.Ipv4Links.isMarked(url)) "(v4)" else "").append("${ms}ms ")
                    if (!refused) break
                    streams.fetched(clean, 403, null)
                    streams.invalidate(id, refused = true)
                }
                o.toString().trim()
            }
        }
        starts.forEachIndexed { i, o -> log("start ${i + 1}: $o") }
        org.junit.Assert.assertTrue("every song ends on a link that's served", starts.all { it.count { c -> c == '.' } == 3 })
    }

    private companion object { const val ROUNDS = 4; const val TICKS = 60 }
}
