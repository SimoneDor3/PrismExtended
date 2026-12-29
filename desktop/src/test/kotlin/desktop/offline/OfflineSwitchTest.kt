package desktop.offline

import com.prism.music.R
import com.prism.music.data.OfflineLibrary
import com.prism.music.data.OfflineMode
import com.prism.music.data.OfflineModeException
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.tr
import desktop.app.DesktopUpdates
import desktop.data.DesktopSettings
import desktop.data.EmptyMusicSource
import desktop.data.LibraryRemote
import desktop.data.MusicSource
import desktop.data.YouTubeLibraryActions
import desktop.net.StreamHttp
import desktop.player.Track
import desktop.player.TrackOpener
import desktop.podcasts.DesktopPodcasts
import desktop.podcasts.PodcastSource
import desktop.services.BackgroundJobs
import desktop.spotify.SpotifyCookieJar
import desktop.spotify.SpotifyWebSession
import desktop.spotify.WebCookie
import desktop.ui.components.DesktopImageLoader
import desktop.video.FfmpegInputs
import desktop.web.BrowserWindow
import desktop.web.WebBrowser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies Offline mode (1.9.1 N3) on Windows: every HTTP client blocks internet hosts while allowing home-network
 * addresses, cold start sends nothing before settings load, DesktopNetwork makes no probe, on/off works without a
 * restart, FFmpeg refuses remote internet URLs, Spotify web browser does not launch, background jobs wait without
 * counting as failed, and user-facing errors name Offline mode.
 */
class OfflineSwitchTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before
    fun setUp() {
        OfflineMode.active = false
    }

    @After
    fun tearDown() {
        OfflineMode.active = false
        scope.cancel()
    }

    private fun startLocalHttpServer(hits: AtomicInteger): ServerSocket {
        val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        Thread({
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                hits.incrementAndGet()
                runCatching {
                    sock.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                        s.getOutputStream().flush()
                    }
                }
            }
        }, "offline-switch-test-server").apply { isDaemon = true; start() }
        return server
    }

    private fun assertBlocksInternetAllowsHome(label: String, client: OkHttpClient, homePort: Int) {
        OfflineMode.active = true
        try {
            client.newCall(Request.Builder().url("https://music.youtube.com/").build()).execute().use {
                fail("$label: expected OfflineModeException for internet host")
            }
        } catch (_: OfflineModeException) {
            // expected
        }
        client.newCall(Request.Builder().url("http://127.0.0.1:$homePort/ping").build()).execute().use { r ->
            assertEquals("$label: home host must pass while offline mode is on", 200, r.code)
        }
    }

    @Test
    fun streamHttpClientsBlockInternetAndAllowHomeHost() {
        val hits = AtomicInteger()
        startLocalHttpServer(hits).use { server ->
            val net = StreamHttp()
            assertBlocksInternetAllowsHome("StreamHttp.http", net.http, server.localPort)
            assertBlocksInternetAllowsHome("StreamHttp.streamHttp", net.streamHttp, server.localPort)
            assertEquals(2, hits.get())
        }
    }

    @Test
    fun coldStartWithOfflineModePersistedBlocksBeforeSettingsRead() {
        val dataDir = tmp.newFolder("cold-start")
        // Simulate previous run turning Offline mode on and persisting it.
        val ctx = DesktopSettings.prefsContext(dataDir)
        OfflineMode.save(ctx, true)

        // Simulate fresh process start: active starts false until initOfflineMode runs.
        OfflineMode.active = false
        assertTrue(DesktopSettings.initOfflineMode(dataDir))
        assertTrue("OfflineMode.active must be true before any client is built", OfflineMode.active)

        val net = StreamHttp()
        try {
            net.http.newCall(Request.Builder().url("https://music.youtube.com/").build()).execute().use {
                fail("expected OfflineModeException on cold start")
            }
        } catch (_: OfflineModeException) {
            // expected
        }
    }

    @Test
    fun desktopNetworkMakesNoProbeWhenOfflineModeIsOnAndRecoversWithoutRestart() {
        val probes = AtomicInteger()
        OfflineMode.active = true
        val net = DesktopNetwork(
            scope,
            probe = { probes.incrementAndGet(); true },
            onlineEveryMs = 100,
            offlineEveryMs = 50,
            minGapMs = 50,
            initialOffline = true,
        )
        net.start()
        assertFalse(net.isOnline())
        assertTrue(net.isOfflineMode())
        assertFalse("lookNow must return false without probing", net.lookNow())
        net.recheck()
        net.failed(java.net.UnknownHostException("music.youtube.com"))
        Thread.sleep(300)
        assertEquals("DesktopNetwork must not probe while Offline mode is on", 0, probes.get())
        assertFalse(DesktopNetwork.reachable("music.youtube.com", 443, 500))

        // Turning Offline mode off brings online state back without a restart.
        net.setOfflineMode(false)
        val deadline = System.currentTimeMillis() + 2_000
        while (!net.isOnline() && System.currentTimeMillis() < deadline) Thread.sleep(25)
        assertTrue("expected online after turning Offline mode off", net.isOnline())
        assertTrue("expected probe to run once Offline mode turned off", probes.get() >= 1)

        // Turning Offline mode back on immediately marks offline and stops probing.
        net.setOfflineMode(true)
        assertFalse(net.isOnline())
        val afterOff = probes.get()
        Thread.sleep(300)
        assertEquals("no further probes after turning Offline mode back on", afterOff, probes.get())
        net.close()
    }

    @Test
    fun imageLoaderBlocksInternetWhenOfflineModeIsOn() = runBlocking {
        val net = StreamHttp()
        val loader = DesktopImageLoader(net.http, cacheDir = tmp.newFolder("covers"))
        OfflineMode.active = true
        val bmp = loader.load("https://lh3.googleusercontent.com/test-cover=w226-h226")
        assertNull("internet cover must not load while Offline mode is on", bmp)
    }

    @Test
    fun ffmpegInputsBlocksInternetUrlsWhenOfflineModeIsOn() {
        OfflineMode.active = true
        try {
            FfmpegInputs.check("https://manifest.googlevideo.com/api/manifest/hls_playlist/test.m3u8")
            fail("expected OfflineModeException for internet URL")
        } catch (_: OfflineModeException) {
            // expected
        }
        // Home-network URL and local file paths still pass.
        assertTrue(FfmpegInputs.check("http://127.0.0.1:8080/live.m3u8"))
        assertFalse(FfmpegInputs.check("C:\\Music\\track.mp3"))
    }

    @Test
    fun spotifyWebSessionDoesNotOpenBrowserWhenOfflineModeIsOn() = runBlocking {
        OfflineMode.active = true
        val opened = AtomicInteger()
        val fakeBrowser = object : WebBrowser {
            override val available = true
            override suspend fun open(visible: Boolean): BrowserWindow? {
                opened.incrementAndGet()
                return null
            }
        }
        val plainProtector = object : desktop.signin.Protector {
            override fun protect(plain: ByteArray) = plain
            override fun unprotect(sealed: ByteArray) = sealed
        }
        val jar = SpotifyCookieJar(File(tmp.root, "cookies.bin"), plainProtector)
        jar.save(listOf(WebCookie("sp_dc", "tok", ".spotify.com", "/", true, true, -1.0, null)))
        val session = SpotifyWebSession(jar, fakeBrowser, StreamHttp().http)
        val fetch = session.fresh()
        assertTrue("expected Failed when offline, got $fetch", fetch is com.prism.music.data.spotify.SessionFetch.Failed)
        val signIn = session.signIn()
        assertTrue("expected Failed when offline, got $signIn", signIn is SpotifyWebSession.SignIn.Failed)
        assertEquals("browser must never launch while Offline mode is on", 0, opened.get())
    }

    @Test
    fun backgroundJobsWaitWithoutCountingAsFailedWhenOfflineModeIsOn() = runBlocking {
        OfflineMode.active = true
        val runs = AtomicInteger()
        val jobs = BackgroundJobs(File(tmp.root, "jobs.properties"), now = { 10_000L })
        jobs.daily("test_sync") { runs.incrementAndGet() }
        val done = jobs.runDue()
        assertTrue("no job should run while Offline mode is on", done.isEmpty())
        assertEquals(0, runs.get())
        assertEquals(null, jobs.lastRunOf("test_sync"))

        // Turning Offline mode off runs the waiting job immediately (it was not marked failed/delayed).
        OfflineMode.active = false
        val after = jobs.runDue()
        assertEquals(listOf("test_sync"), after)
        assertEquals(1, runs.get())
    }

    @Test
    fun updatesAndAccountSyncWaitWhileOfflineModeIsOn() = runBlocking {
        OfflineMode.active = true
        val updateCalls = AtomicInteger()
        val fakeNet = object : DesktopUpdates.Net {
            override fun latest(etag: String?): Pair<String, String?>? {
                updateCalls.incrementAndGet()
                return null
            }
            override fun download(url: String): Pair<InputStream, Long?> = error("no")
        }
        val updates = DesktopUpdates(fakeNet, scope, dir = tmp.newFolder("updates"), current = "1.9.0")
        val job = updates.start()
        Thread.sleep(150)
        job.cancel()
        assertEquals("update check must not call GitHub while Offline mode is on", 0, updateCalls.get())
        try {
            updates.checkNow()
            fail("expected OfflineModeException from checkNow")
        } catch (_: OfflineModeException) {
            // expected
        }

        val likedCalls = AtomicInteger()
        val fakeRemote = object : LibraryRemote {
            override suspend fun like(videoId: String, liked: Boolean) = Unit
            override suspend fun likedSongs(): com.prism.music.data.innertube.YouTubeMusic.LikedRead {
                likedCalls.incrementAndGet()
                return com.prism.music.data.innertube.YouTubeMusic.LikedRead(emptyList(), true)
            }
            override suspend fun addToPlaylist(playlistId: String, videoId: String) = false
            override suspend fun createPlaylist(title: String, videoIds: List<String>) = null
            override suspend fun editPlaylist(playlistId: String, title: String) = Unit
            override suspend fun removeFromPlaylist(playlistId: String, videoId: String, setVideoId: String?) = Unit
            override suspend fun deletePlaylist(playlistId: String) = Unit
        }
        val actions = YouTubeLibraryActions(fakeRemote, database = null, isSignedIn = { true }, scope = scope)
        assertNull(actions.syncLiked())
        assertEquals("account sync must not call YouTube while Offline mode is on", 0, likedCalls.get())
    }

    @Test
    fun desktopDownloadsHoldWithoutFailingAndResumeWhenOfflineModeTurnsOff() {
        val song = Song("ytHold1", "Held Song", listOf(ArtistRef("Artist", null)), durationSec = 180)
        val started = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val hits = AtomicInteger()
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        Thread({
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                val attempt = hits.incrementAndGet()
                Thread {
                    runCatching {
                        sock.use { s ->
                            val r = s.getInputStream().bufferedReader()
                            while (true) {
                                val line = r.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            if (attempt == 1) {
                                started.countDown()
                                allowFinish.await(2, TimeUnit.SECONDS)
                            }
                            val body = ByteArray(1024) { 7 }
                            s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            s.getOutputStream().write(body)
                            s.getOutputStream().flush()
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }, "hold-offline-server").apply { isDaemon = true; start() }

        server.use { srv ->
            val src = SongSource { _, _ -> RemoteAudio("http://127.0.0.1:${srv.localPort}/audio.webm", 1024, "audio/webm", 251, 128) }
            val dl = DesktopDownloads(tmp.newFolder("dl"), FileFetcher(StreamHttp().http, src), scope)
            try {
                dl.download(song)
                assertTrue("download should start", started.await(3, TimeUnit.SECONDS))
                dl.holdOffline(true)
                allowFinish.countDown()
                assertTrue("workers should stop when held offline", dl.awaitIdle(3_000))
                assertEquals("held download must stay QUEUED, not FAILED", DownloadState.QUEUED, dl.stateOf(song.id))

                dl.holdOffline(false)
                val deadline = System.currentTimeMillis() + 5_000
                while (dl.stateOf(song.id) != DownloadState.DONE && System.currentTimeMillis() < deadline) Thread.sleep(25)
                assertEquals("resumed download must finish", DownloadState.DONE, dl.stateOf(song.id))
            } finally {
                dl.close()
            }
        }
    }

    /** Every start says the switch is off: that isn't it being turned off, so failed downloads aren't all tried again. */
    @Test
    fun aStartWithTheSwitchOffRetriesNothing() {
        val song = Song("ytNoRetry1", "Failed Song", listOf(ArtistRef("Artist", null)), durationSec = 180)
        val asked = AtomicInteger()
        val src = SongSource { _, _ -> asked.incrementAndGet(); throw java.net.UnknownHostException("made-up.example") }
        val dl = DesktopDownloads(tmp.newFolder("no-retry"), FileFetcher(StreamHttp().http, src), scope)
        try {
            dl.download(song)
            val deadline = System.currentTimeMillis() + 5_000
            while (dl.stateOf(song.id) != DownloadState.FAILED && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertEquals(DownloadState.FAILED, dl.stateOf(song.id))
            assertTrue(dl.awaitIdle(3_000))
            val before = asked.get()
            dl.holdOffline(false)
            assertTrue(dl.awaitIdle(3_000))
            assertEquals("nothing was held", before, asked.get())
            // Turned on and off again, it is.
            dl.holdOffline(true); dl.holdOffline(false)
            while (asked.get() == before && System.currentTimeMillis() < deadline + 5_000) Thread.sleep(10)
            assertTrue("tried again", asked.get() > before)
        } finally {
            dl.close()
        }
    }

    @Test
    fun offlineModeMessageNamesOfflineModeOnOpenerAndMusicSource() = runBlocking {
        val song = Song("ytMsg1", "Missing Song", listOf(ArtistRef("Artist", null)), durationSec = 180)
        val innerCalls = AtomicInteger()
        val opener = OfflineTrackOpener(
            inner = object : TrackOpener {
                override fun open(song: Song, startMs: Long, key: Long): Track {
                    innerCalls.incrementAndGet()
                    error("should not be called while Offline mode is on")
                }
            },
            fileFor = { null },
            offline = { true },
            offlineMode = { true },
        )
        try {
            opener.open(song, 0, 1)
            fail("expected OfflineModeException")
        } catch (e: OfflineModeException) {
            assertEquals(tr(R.string.offline_mode_on_hint), e.message)
        }
        assertEquals(0, innerCalls.get())

        val source = OfflineMusicSource(
            inner = object : MusicSource by EmptyMusicSource {
                override suspend fun playlist(id: String): CollectionPage = error("should not call")
            },
            kept = OfflineLibrary(android.content.Context(tmp.newFolder("kept"))),
            songsHere = { emptyList() },
            online = { false },
            offlineMode = { true },
        )
        try {
            source.playlist("PLmissing")
            fail("expected OfflineModeException")
        } catch (e: OfflineModeException) {
            assertEquals(tr(R.string.offline_mode_on_hint), e.message)
        }
    }

    @Test
    fun desktopPodcastsClientsBlockInternetWhenOfflineModeIsOn() = runBlocking {
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None)
        OfflineMode.active = true
        val res = runCatching { podcasts.rss.add("https://example.invalid/feed.xml") }
        assertTrue("expected failure in offline mode", res.isFailure)
    }
}
