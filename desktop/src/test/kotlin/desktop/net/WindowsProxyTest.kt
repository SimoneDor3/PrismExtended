package desktop.net

import com.prism.music.data.podcast.RssGuard
import com.prism.music.data.stream.NewPipeDownloader
import desktop.offline.DesktopNetwork
import desktop.player.FfmpegAudioDecoder
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * #867: a proxy as the only way out. The names below don't exist, so a request arrives only if it went through the
 * proxy (a small one on this computer). Windows' own settings are never touched: the test hands in its own.
 */
class WindowsProxyTest {
    private class FakeProxy : AutoCloseable {
        val asked = CopyOnWriteArrayList<String>()
        private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        init {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        socket.use { s ->
                            val input = s.getInputStream().bufferedReader()
                            val first = input.readLine() ?: return@use
                            while (!input.readLine().isNullOrEmpty()) Unit
                            asked += first.substringBeforeLast(" HTTP/")
                            val answer = when {
                                first.startsWith("CONNECT") -> "HTTP/1.1 502 No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                else -> "HTTP/1.1 200 OK\r\nContent-Length: 9\r\nConnection: close\r\n\r\n" +
                                    if (first.startsWith("HEAD")) "" else "via proxy"
                            }
                            s.getOutputStream().write(answer.toByteArray())
                            s.getOutputStream().flush()
                        }
                    }
                }
            }
        }

        override fun close() = server.close()
    }

    private val before: ProxySelector? = ProxySelector.getDefault()
    private val proxy = FakeProxy()
    @Volatile private var windows = WindowsProxy.Settings()

    @Before fun selector() = ProxySelector.setDefault(WindowsProxy(settings = { windows }))

    @After fun restore() {
        ProxySelector.setDefault(before)
        proxy.close()
    }

    private fun on(server: String = "127.0.0.1:${proxy.port}") { windows = WindowsProxy.Settings(server, "<local>") }

    private fun get(net: StreamHttp, url: String) = runCatching {
        net.http.newCall(Request.Builder().url(url).build()).execute().use { it.body.string() }
    }.getOrNull()

    @Test fun theAppsClientsGoThroughTheProxyAndFollowAChange() {
        val net = StreamHttp()
        // No proxy: as before, and the made-up name isn't found.
        assertEquals(null, get(net, "http://music.example.test/a"))
        assertTrue(proxy.asked.isEmpty())
        // Switched on while running: the same clients now go through it.
        on()
        assertEquals("via proxy", get(net, "http://music.example.test/a"))
        assertEquals("via proxy", net.streamHttp.newCall(Request.Builder().url("http://stream.example.test/s").build()).execute().use { it.body.string() })
        val newPipe = NewPipeDownloader(net.http).execute(org.schabi.newpipe.extractor.downloader.Request.newBuilder().get("http://pipe.example.test/p").build())
        assertEquals("via proxy", newPipe.responseBody())
        DesktopNetwork.throughClient(net.http)
        assertTrue(proxy.asked.toString(), "CONNECT music.youtube.com:443" in proxy.asked)
        // And off again.
        windows = WindowsProxy.Settings()
        assertEquals(null, get(net, "http://music.example.test/a"))
    }

    @Test fun thisComputerAndTheHomeNetworkNeverGoThroughIt() {
        on()
        FakeProxy().use { home ->
            assertEquals("via proxy", get(StreamHttp(), "http://127.0.0.1:${home.port}/remote"))
            assertEquals(listOf("GET /remote"), home.asked.toList())
        }
        assertTrue(proxy.asked.isEmpty())
        val selector = ProxySelector.getDefault()
        listOf("localhost", "192.168.1.20", "10.0.0.5", "172.20.1.1", "169.254.3.3", "100.93.171.18", "[::1]", "[fe80::1]", "nas", "tv.local", "nas.home", "[::ffff:100.93.171.18]", "[::ffff:192.168.1.4]")
            .forEach { assertEquals(it, listOf(Proxy.NO_PROXY), selector.select(URI("http://$it:8080/"))) }
        listOf("music.youtube.com", "172.32.0.1", "8.8.8.8", "[2001:4860::1]").forEach {
            assertEquals(it, Proxy.Type.HTTP, selector.select(URI("https://$it/")).single().type())
        }
    }

    @Test fun podcastsMayLookUpAProxyWithAPrivateName() {
        on("localhost:${proxy.port}")
        val client = WindowsProxy.lookingUpTheProxy(RssGuard.feedClient())
        runCatching { client.newCall(RssGuard.feedRequest(RssGuard.feedAddress("https://feeds.example.test/rss"))).execute().close() }
        assertEquals(listOf("CONNECT feeds.example.test:443"), proxy.asked.toList())
        // Only as the proxy: a feed that names it, or any name on this network, is still refused.
        assertTrue(runCatching { client.dns.lookup("localhost") }.isFailure)
    }

    @Test fun ffmpegGoesThroughItToo() {
        on()
        assertEquals("http://127.0.0.1:${proxy.port}", WindowsProxy.httpProxyFor("http://radio.example.test/a b.mp3"))
        assertEquals(null, WindowsProxy.httpProxyFor("http://127.0.0.1:9/a.mp3"))
        on("[fd00::1]:8080")
        assertEquals("http://[fd00::1]:8080", WindowsProxy.httpProxyFor("http://radio.example.test/a.mp3"))
        on()
        runCatching { FfmpegAudioDecoder("http://radio.example.test/a.mp3", "a").close() }
        assertTrue(proxy.asked.toString(), "GET http://radio.example.test:80/a.mp3" in proxy.asked)
        runCatching { FfmpegAudioDecoder("https://secure.example.test/b.mp3", "b").close() }
        assertTrue(proxy.asked.toString(), "CONNECT secure.example.test:443" in proxy.asked)
    }

    @Test fun windowsProxyBoxAndExceptions() {
        fun to(server: String, scheme: String) = WindowsProxy.parse(server, scheme).let { p ->
            (p.address() as InetSocketAddress?)?.let { "${p.type()} ${it.hostString}:${it.port}" } ?: "DIRECT"
        }
        assertEquals("HTTP 127.0.0.1:7890", to("127.0.0.1:7890", "https"))
        assertEquals("HTTP proxy.corp:80", to("http://proxy.corp", "http"))
        val each = "http=h:1;https=s:2;socks=k:3"
        assertEquals("HTTP s:2", to(each, "https"))
        assertEquals("HTTP h:1", to(each, "http"))
        assertEquals("DIRECT", to(each, "socket"))
        assertEquals("SOCKS k:3", to("socks=k:3", "https"))
        assertEquals("SOCKS k:3", to("socks=k:3", "socket"))
        assertEquals("DIRECT", to("127.0.0.1:7890", "socket"))
        assertEquals("DIRECT", to("http=h:1", "https"))
        assertTrue(WindowsProxy.bypassed("intra", "<local>"))
        assertTrue(WindowsProxy.bypassed("a.corp.example", "other.test;*.corp.example"))
        assertTrue(!WindowsProxy.bypassed("music.youtube.com", "<local>;*.corp.example;music.youtube"))
    }

    /** Auto-detection is ticked on most computers: a network slow to say it has no proxy mustn't hold every connection up. */
    @Test fun autoDetectionIsLookedForOnceAndNeverHoldsConnectionsUp() {
        val pac = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("auto", 8)))
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val go = java.util.concurrent.CountDownLatch(1)
        var answer = listOf(Proxy.NO_PROXY)
        val java = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> { asked.incrementAndGet(); go.await(); return answer }
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) = Unit
        }
        var now = 0L
        val selector = WindowsProxy(settings = { WindowsProxy.Settings(autoDetect = true) }, java = java, clock = { now })
        val youtube = URI("https://music.youtube.com/")
        // The network doesn't answer: direct after a moment, not after its own seconds.
        val from = System.nanoTime()
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(youtube))
        assertTrue((System.nanoTime() - from) / 1_000_000 < WindowsProxy.DETECT_WAIT_MS + 2_000)
        assertEquals(1, asked.get())
        go.countDown()
        fun waitFor(what: String, ok: () -> Boolean) {
            val until = System.currentTimeMillis() + 5_000
            while (!ok()) { assertTrue(what, System.currentTimeMillis() < until); Thread.sleep(10) }
        }
        fun known() = WindowsProxy::class.java.getDeclaredField("found").apply { isAccessible = true }.get(selector)
        waitFor("it has no proxy") { known() == false }
        // From then on nothing is asked for each connection.
        repeat(20) { assertEquals(listOf(Proxy.NO_PROXY), selector.select(youtube)) }
        assertEquals(1, asked.get())
        // Another network, with one: noticed at the next look, and used.
        answer = pac
        now += WindowsProxy.DETECT_AGAIN_MS + 1
        selector.select(youtube)
        waitFor("it has one now") { known() == true }
        assertEquals(pac, selector.select(youtube))
    }

    /** Nothing set at all: direct, and Java isn't asked. */
    @Test fun withNothingSetJavaIsNotAsked() {
        val java = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = error("asked")
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) = Unit
        }
        assertEquals(listOf(Proxy.NO_PROXY), WindowsProxy(settings = { WindowsProxy.Settings() }, java = java).select(URI("https://music.youtube.com/")))
    }

    @Test fun aSetupScriptIsJavasAndWindowsSettingsRead() {
        val java = object : ProxySelector() {
            val answer = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("pac", 8)))
            override fun select(uri: URI?) = answer
            override fun connectFailed(uri: URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) = Unit
        }
        val selector = WindowsProxy(settings = { WindowsProxy.Settings(script = "http://wpad/x.pac") }, java = java)
        assertEquals(java.answer, selector.select(URI("https://music.youtube.com/")))
        assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI("socket://music.youtube.com:443")))
        // Read only: whatever this computer has, reading it works.
        assertNotNull(WindowsProxy.readWindows())
    }
}
