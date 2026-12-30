package desktop.player

import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.stream.Ipv4Links
import com.prism.music.data.stream.StreamResolver
import desktop.offline.FetchRefusedException
import desktop.offline.FileFetcher
import desktop.offline.ResolverSongSource
import desktop.test.TestSettings
import desktop.video.VideoHttpSource
import desktop.video.VideoLinks
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * I430: a song (an upload, #101; "Beat It") whose every anonymous link is refused, whoever asks: two more visitors and the
 * IPv4-only step came before NewPipe and the account, and Windows' three fresh links ran out on them. The player's,
 * downloads' and music videos' readers each get to the account now, on the real resolver.
 */
class AccountOnly430Test {
    @get:Rule val tmp = TemporaryFolder()

    private val bytes = ByteArray(300_000) { (it * 31 % 251).toByte() }

    /** The links asked for bytes, each once, in order: "VISIONOS", "VISIONOS v4", "NewPipe", "ACCOUNT". */
    private val tried = Collections.synchronizedSet(LinkedHashSet<String>())
    private val ways get() = synchronized(tried) { tried.map { it.substringBefore('#') } }

    /** Which links' bytes are served (all else: 403). */
    @Volatile private var served: (String) -> Boolean = { it == "ACCOUNT" }

    private val answers = AtomicInteger()
    private val visitors = AtomicInteger()
    private lateinit var resolver: StreamResolver

    private val api = OkHttpClient.Builder().addInterceptor(Interceptor { chain -> youTube(chain.request()) }).build()
    /** The stream client: as [desktop.net.StreamHttp]'s, the resolver hears of each answer and its mark comes off. */
    private val stream = OkHttpClient.Builder().addInterceptor(Interceptor { chain -> googlevideo(chain.request()) }).build()

    private fun signedIn(): StreamResolver {
        val settings = TestSettings.fresh()
        runBlocking { settings.saveAccount("SAPISID=abc; __Secure-3PAPISID=abc", "visitor", "user||") }
        settings.setPremiumStream(false)
        val end = System.nanoTime() + 5_000_000_000
        while (!(settings.current.isLoggedIn && !settings.current.premiumStream) && System.nanoTime() < end) Thread.sleep(20)
        assertTrue(settings.current.isLoggedIn)
        resolver = StreamResolver(android.content.Context(tmp.newFolder()), api, settings, InnerTube(api, { settings.current }))
        resolver.networkNow = { "net-1" }
        return resolver
    }

    private fun json(req: Request, text: String, code: Int = 200) = Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
        .code(code).message("fake").body(text.toResponseBody("application/json".toMediaType())).build()

    private fun youTube(req: Request): Response {
        val path = req.url.encodedPath
        val body = okio.Buffer().also { req.body?.writeTo(it) }.readUtf8()
        val newPipe = path == "/sw.js" || "internalExperimentFlags" in body
        val pad = """"pad":"${"0".repeat(60)}""""
        return when {
            path == "/sw.js" -> json(req, """"INNERTUBE_CONTEXT_CLIENT_VERSION":"2.20261220.01.00"""")
            "visitor_id" in path -> json(req, """{"responseContext":{"visitorData":"v${visitors.incrementAndGet()}"},$pad}""")
            "reel" in path -> json(req, """{"playerResponse":${player("ANDROID", 0)}}""")
            path.endsWith("/player") -> json(
                req,
                when {
                    newPipe && "VISIONOS" !in body -> player("WEB", 0)
                    newPipe -> player("NewPipe", answers.incrementAndGet())
                    "VISIONOS" in body -> player("VISIONOS", answers.incrementAndGet())
                    else -> player("ACCOUNT", answers.incrementAndGet())
                },
            )
            newPipe -> json(req, "{$pad}")
            else -> json(req, "{}", 404)
        }
    }

    /** A player answer with a sound (itag 251) and a picture (137), its links saying whose they are; none with [n] 0. */
    private fun player(whose: String, n: Int): String {
        fun f(itag: Int, mime: String, more: String) = """{"itag":$itag,"mimeType":"$mime","url":"https://rr1---sn-test.googlevideo.com/videoplayback?id=o-x&ei=answer$n&itag=$itag&expire=9999999999&clen=${bytes.size}&c=$whose",""" +
            """"contentLength":"${bytes.size}","approxDurationMs":"200000","initRange":{"start":"0","end":"1"},"indexRange":{"start":"2","end":"3"},$more}"""
        val formats = if (n == 0) "" else f(251, "audio/webm; codecs=\\\"opus\\\"", """"averageBitrate":130000,"bitrate":130000,"audioSampleRate":"48000","audioChannels":2""") + "," +
            f(137, "video/mp4; codecs=\\\"avc1.640028\\\"", """"bitrate":4000000,"height":1080,"width":1920,"fps":24,"qualityLabel":"1080p"""")
        return """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[$formats]},""" +
            """"videoDetails":{"videoId":"$ID","title":"t","author":"a","channelId":"UCx","shortDescription":"d","viewCount":"1","lengthSeconds":"200","thumbnail":{"thumbnails":[{"url":"https://i.example/x.jpg","width":1,"height":1}]}}}"""
    }

    private fun googlevideo(req: Request): Response {
        val url = Ipv4Links.strip(req.url)
        val way = url.queryParameter("c") + if (Ipv4Links.isMarked(req.url)) " v4" else ""
        tried += "$way#${url.queryParameter("ei")}"
        val ok = served(way)
        resolver.fetched(url, if (ok) 206 else 403, null)
        if (!ok) return json(req, "", 403)
        val (from, to) = Regex("bytes=(\\d+)-(\\d+)").find(req.header("Range")!!)!!.destructured
        val last = minOf(to.toInt(), bytes.size - 1)
        return Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(206).message("fake")
            .header("Content-Range", "bytes $from-$last/${bytes.size}")
            .body(bytes.copyOfRange(from.toInt(), last + 1).toResponseBody(null)).build()
    }

    private fun readAll(src: ByteSource): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(20_000)
        var pos = 0L
        while (true) { val n = src.read(pos, buf, 0, buf.size); if (n < 0) break; out.write(buf, 0, n); pos += n }
        return out.toByteArray()
    }

    private val everyWay = listOf("VISIONOS", "VISIONOS", "VISIONOS", "VISIONOS v4", "NewPipe", "ACCOUNT")

    @Test(timeout = 60_000) fun aPlayingSongGetsToTheAccount() {
        val r = signedIn()
        HttpSource(stream, ResolverLinks(r, ID, r.resolve(ID))).use { assertArrayEquals(bytes, readAll(it)) }
        assertEquals(everyWay, ways)
    }

    @Test(timeout = 60_000) fun aMusicVideoGetsToTheAccount() {
        val r = signedIn()
        VideoHttpSource(stream, VideoLinks(r, ID, r.resolve(ID, withVideo = true)), chunk = 64 * 1024).use { assertArrayEquals(bytes, readAll(it)) }
        assertEquals(everyWay, ways)
    }

    private fun download(pauseMs: Long): File {
        val folder = tmp.newFolder()
        val fetcher = FileFetcher(stream, ResolverSongSource({ resolver }), refreshPauseMs = pauseMs)
        return fetcher.fetch(Song(ID, "Song", listOf(ArtistRef("Artist", null)), durationSec = 200), { File(folder, "song.webm") }, 0, AtomicBoolean(), { _, _ -> }).file
    }

    @Test(timeout = 60_000) fun aDownloadGetsToTheAccountWithoutLongPauses() {
        signedIn()
        val started = System.nanoTime()
        assertArrayEquals(bytes, download(pauseMs = 500).readBytes())
        val ms = (System.nanoTime() - started) / 1_000_000
        println("[430] download of a song only the account plays: $ms ms, $ways")
        assertEquals(everyWay, ways)
        assertTrue("$ms ms", ms < 12_000)
    }

    /** Refused every way there is, the account's too: it ends, and after no more links than there are ways. */
    @Test(timeout = 60_000) fun aSongRefusedEveryWayEnds() {
        served = { false }
        signedIn()
        try { download(pauseMs = 0); fail("nothing was served") } catch (e: FetchRefusedException) { assertEquals(403, e.code) }
        assertEquals("$ways", 6, ways.size)
        tried.clear()
        val r = signedIn()
        HttpSource(stream, ResolverLinks(r, ID, r.resolve(ID))).use {
            try { readAll(it); fail("nothing was served") } catch (e: StreamRefusedException) { assertEquals(403, e.code) }
        }
        assertEquals("$ways", 6, ways.size)
        tried.clear()
        val v = signedIn()
        VideoHttpSource(stream, VideoLinks(v, ID, v.resolve(ID, withVideo = true)), chunk = 64 * 1024).use {
            try { readAll(it); fail("nothing was served") } catch (e: java.io.IOException) { println("[430] a video refused every way: $e") }
        }
        assertTrue("$ways", ways.size <= 6)
    }

    /** A video's two chunks under way are refused on the same link: that's one refusal, so one new link. */
    @Test(timeout = 60_000) fun aVideoLinkRefusedToTwoChunksAtOnceIsRenewedOnce() {
        val file = tmp.newFile("v").apply { writeBytes(bytes) }
        RangeServer(mapOf("v" to file)).use { server ->
            val both = CountDownLatch(2)
            server.answer = { _, version, start ->
                if (version == "1" && start > 0) { both.countDown(); both.await(5, TimeUnit.SECONDS); 403 } else null
            }
            val refreshes = AtomicInteger()
            val links = object : LinkSource {
                override fun current() = StreamLink(server.url("v", 1 + refreshes.get()))
                override fun refresh(code: Int): StreamLink { refreshes.incrementAndGet(); return current() }
            }
            VideoHttpSource(OkHttpClient(), links, chunk = 32 * 1024).use { assertArrayEquals(bytes, readAll(it)) }
            assertEquals("both were asked for on the first link", 0, both.count)
            assertEquals(1, refreshes.get())
        }
    }

    private companion object { const val ID = "acc0unt0nly" }
}
