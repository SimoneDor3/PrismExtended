package com.prism.music.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import okio.GzipSink
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** #845: the bytes the diagnostics count are the network's own, by kind, and nothing in the line says what was asked for. */
class DataUseTest {
    private var metered = true
    private val use = DataUse { metered }
    private val client = OkHttpClient.Builder().addNetworkInterceptor(use).readTimeout(5, TimeUnit.SECONDS).build()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    /** Answers by path: /plain 1000 bytes, /gzip 100,000 zeros compressed, /range 206 of 300, /old a 304, /endless never ends. */
    init {
        thread(isDaemon = true) {
            while (true) {
                val s = try { server.accept() } catch (e: java.io.IOException) { return@thread }
                thread(isDaemon = true) { runCatching { s.use(::serve) } }
            }
        }
    }

    private val gzipped = Buffer().also { b -> GzipSink(b).buffer().use { it.write(ByteArray(100_000)) } }.readByteArray()

    private fun serve(s: Socket) {
        val lines = s.getInputStream().bufferedReader()
        val path = lines.readLine().split(' ')[1]
        while (lines.readLine().isNotEmpty()) Unit
        val out = s.getOutputStream()
        fun answer(head: String, body: ByteArray) { out.write("HTTP/1.1 $head\r\nConnection: close\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray()); out.write(body); out.flush() }
        when (path) {
            "/plain" -> answer("200 OK", ByteArray(1000))
            "/gzip" -> answer("200 OK\r\nContent-Encoding: gzip", gzipped)
            "/range" -> answer("206 Partial Content\r\nContent-Range: bytes 100-399/9000", ByteArray(300))
            "/refused" -> answer("403 Forbidden", ByteArray(0))
            "/endless" -> {
                out.write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 50000000\r\n\r\n".toByteArray())
                while (true) { out.write(ByteArray(1000)); out.flush() }
            }
        }
    }

    @After fun close() { server.close() }

    private fun url(path: String) = "http://127.0.0.1:${server.localPort}$path"
    private fun get(path: String, c: OkHttpClient = client) = c.newCall(Request.Builder().url(url(path)).build()).execute().use { it.body.bytes().size }

    @Test fun eachKindsBytesAreCountedAsTheyCameOverTheNetwork() {
        assertEquals("the caller still gets the body whole", 1000, get("/plain", client.countedAs(DataKind.LYRICS)))
        assertEquals("and unpacked", 100_000, get("/gzip", client.countedAs(DataKind.NEWPIPE)))
        assertEquals(300, get("/range", client.countedAs(DataKind.AUDIO)))
        assertEquals(0, get("/refused", client.countedAs(DataKind.AUDIO)))
        get("/plain")
        assertEquals(1000, use.bytes(DataKind.LYRICS, true))
        assertEquals("compressed, as it came", gzipped.size.toLong(), use.bytes(DataKind.NEWPIPE, true))
        assertEquals("a range is what it brought, not the file", 300, use.bytes(DataKind.AUDIO, true))
        assertEquals("a refusal is a request too", 2, use.requests(DataKind.AUDIO, true))
        assertEquals("unmarked, from nowhere Prism knows", 1000, use.bytes(DataKind.OTHER, true))
    }

    @Test fun aCancelledRequestCountsWhatWasReadOfIt() {
        val call = client.countedAs(DataKind.AUDIO).newCall(Request.Builder().url(url("/endless")).build())
        val r = call.execute()
        r.body.source().readByteArray(20_000)
        call.cancel()
        runCatching { r.close() }
        val counted = use.bytes(DataKind.AUDIO, true)
        assertTrue("what was read, not the 50 MB it named: $counted", counted in 20_000..40_000)
    }

    @Test fun whatACacheAnswersIsNotCounted() {
        val dir = java.nio.file.Files.createTempDirectory("datause").toFile()
        val cache = okhttp3.Cache(dir, 1_000_000)
        try {
            // The answer is kept by the client's cache: an app interceptor can't see that, a network one isn't asked.
            val c = client.newBuilder().cache(cache).addNetworkInterceptor { it.proceed(it.request()).newBuilder().header("Cache-Control", "max-age=600").build() }.build()
            assertEquals(1000, get("/plain", c))
            assertEquals(1000, get("/plain", c))
            assertEquals("the second came from the cache", 1, cache.hitCount())
            assertEquals(1000, use.bytes(DataKind.OTHER, true))
            assertEquals(1, use.requests(DataKind.OTHER, true))
        } finally {
            cache.delete()
        }
    }

    @Test fun aClientMadeFromAMarkedOneCanBeMarkedAgain() {
        get("/plain", client.countedAs(DataKind.LINKS).countedAs(DataKind.NEWPIPE))
        assertEquals(1000, use.bytes(DataKind.NEWPIPE, true))
        assertEquals(0, use.bytes(DataKind.LINKS, true))
    }

    @Test fun anUnmarkedRequestIsToldByItsAddress() {
        fun of(url: String) = DataKind.of(Request.Builder().url(url).build())
        assertEquals(DataKind.AUDIO, of("https://rr1---sn-a.googlevideo.com/videoplayback?mime=audio%2Fwebm&itag=249"))
        assertEquals(DataKind.VIDEO, of("https://rr1---sn-a.googlevideo.com/videoplayback?mime=video%2Fmp4&itag=137"))
        assertEquals(DataKind.COVERS, of("https://lh3.googleusercontent.com/abc=w544-h544"))
        assertEquals(DataKind.COVERS, of("https://i.ytimg.com/vi/x/hqdefault.jpg"))
        assertEquals(DataKind.YOUTUBE, of("https://music.youtube.com/youtubei/v1/browse"))
        assertEquals(DataKind.OTHER, of("https://api.deezer.com/search"))
        assertEquals(DataKind.OTHER, of("https://notyoutube.com/"))
    }

    @Test fun theLineSumsWhatCameSinceTheLastOneAndNamesNothing() {
        assertNull("nothing came yet", use.sinceLast())
        repeat(3) { get("/plain", client.countedAs(DataKind.COVERS)) }
        get("/range", client.countedAs(DataKind.AUDIO))
        metered = false
        get("/plain", client.countedAs(DataKind.LYRICS))
        assertEquals("metered 4 KB: covers 3 KB in 3, audio 1 KB in 1; not metered 1 KB: lyrics 1 KB in 1", use.sinceLast())
        assertNull("said already", use.sinceLast())
        get("/plain", client.countedAs(DataKind.LYRICS))
        assertEquals("not metered 1 KB: lyrics 1 KB in 1", use.sinceLast())
        val total = use.total()!!
        assertEquals("metered 4 KB: covers 3 KB in 3, audio 1 KB in 1; not metered 2 KB: lyrics 2 KB in 2", total)
        assertFalse("no address: $total", "127.0.0.1" in total || "/plain" in total)
        assertEquals("1.2 MB", DataUse.size(1_234_567))
    }
}
