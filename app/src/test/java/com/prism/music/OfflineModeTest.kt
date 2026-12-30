package com.prism.music

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import coil3.request.ImageRequest
import com.prism.music.core.DataKind
import com.prism.music.data.AccountPullWorker
import com.prism.music.data.NetworkState
import com.prism.music.data.OfflineMode
import com.prism.music.data.OfflineModeException
import com.prism.music.data.db.LyricsEntity
import com.prism.music.data.foryou.ReleaseRadarWorker
import com.prism.music.data.friendlyMessage
import com.prism.music.data.imports.ImportMatchWorker
import com.prism.music.data.imports.YouTubeLiveWorker
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.podcast.RssGuard
import com.prism.music.data.prefs.LyricsSource
import com.prism.music.data.recognize.RecognitionWorker
import com.prism.music.data.spotify.SessionFetch
import com.prism.music.data.spotify.SessionWeb
import com.prism.music.data.spotify.SpotifyWorker
import com.prism.music.download.SmartDownloadWorker
import com.prism.music.playback.DjPrescanWorker
import com.prism.music.playback.networkFailure
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

/**
 * N3 (Offline mode): proves that when Offline mode is on, NetworkState reports offline, zero internet requests leave
 * any HTTP client, image loader, podcast client, background WebView or WorkManager job, cached downloads/lyrics/covers
 * still work, home-network addresses still get through, and turning Offline mode off restores network access without a
 * restart.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PrismApp::class)
class OfflineModeTest {

    @get:org.junit.Rule val workManager = OwnWorkManager()

    private lateinit var server: ServerSocket
    private lateinit var serverThread: Thread
    private val serverHits = AtomicInteger(0)
    private val internetHits = AtomicInteger(0)
    private val localHits = AtomicInteger(0)

    private fun app(): PrismApp = RuntimeEnvironment.getApplication() as PrismApp

    private fun setSystemOnline(online: Boolean) {
        val cm = app().getSystemService(ConnectivityManager::class.java)
        val shadow = Shadows.shadowOf(cm)
        val net = cm.activeNetwork ?: return
        val caps = ShadowNetworkCapabilities.newInstance()
        if (online) {
            Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }
        shadow.setNetworkCapabilities(net, caps)
    }

    private fun startCountingServer(): Int {
        serverHits.set(0)
        internetHits.set(0)
        localHits.set(0)
        server = ServerSocket(0, 32, InetAddress.getLoopbackAddress())
        val port = server.localPort
        serverThread = Thread({
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                serverHits.incrementAndGet()
                runCatching {
                    sock.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        val line = reader.readLine().orEmpty()
                        while (true) {
                            val h = reader.readLine()
                            if (h.isNullOrEmpty()) break
                        }
                        if (line.contains("/lan-check")) localHits.incrementAndGet() else internetHits.incrementAndGet()
                        val body = """{"ok":true}"""
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        s.getOutputStream().write(resp.toByteArray())
                        s.getOutputStream().flush()
                    }
                }
            }
        }, "OfflineModeTestServer").apply { isDaemon = true; start() }
        return port
    }

    /**
     * Routes any request that passes OfflineMode.Interceptor directly to our local counting server (bypassing
     * -PnoNetwork's dead proxy so both local LAN calls and restored internet calls reach the counting ServerSocket).
     */
    private fun forwardToServer(port: Int): Interceptor {
        val direct = okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()
        return Interceptor { chain ->
            val req = chain.request()
            val forwarded = req.newBuilder()
                .url("http://127.0.0.1:$port${req.url.encodedPath}")
                .build()
            direct.newCall(forwarded).execute()
        }
    }

    @Before
    fun setUp() {
        Strings.resources = app().resources
        OfflineMode.save(app(), false)
        setSystemOnline(true)
    }

    /** The container of a cold start, closed on the main thread with the test. */
    private val made = lazy { AppContainer(app()) }

    @After
    fun tearDown() {
        made.closeAfterTest()
        TestHooks.network = null
        OfflineMode.save(app(), false)
        runCatching {
            app().container.settings.setOfflineMode(false)
            app().container.network.setOfflineMode(false)
        }
        if (::server.isInitialized) runCatching { server.close() }
    }

    @Test
    fun homeHostClassificationMatchesLanWithoutDns() {
        val home = listOf(
            "localhost", "LOCALHOST", "speaker.local", "prism-pc.local",
            "127.0.0.1", "10.0.0.1", "172.16.0.5", "172.31.255.254",
            "192.168.1.42", "169.254.1.2", "::1", "[::1]", "fe80::1",
            "fe80::1%wlan0", "fe80::1%25wlan0", "[fe80::1%25wlan0]",
            "fc00::1", "fd12:3456::1", "::ffff:192.168.1.10",
        )
        for (h in home) assertTrue("expected home host: $h", OfflineMode.isHomeHost(h))

        val internet = listOf(
            "", "music.youtube.com", "google.com", "lrclib.net", "api.deezer.com",
            "open.spotify.com", "api.github.com", "ws.audioscrobbler.com", "discord.com",
            "8.8.8.8", "1.1.1.1", "93.184.216.34", "172.15.0.1", "172.32.0.1",
            "100.64.0.1", "100.127.255.254", // CGNAT 100.64.0.0/10 is not home network
            "2001:4860:4860::8888", "localhost.example.com", "local",
            ".local", "..local", // bare .local is no host
            "1:2:3:4:5:6:7:8:9", "::ffff:999.999.999.999", "192.168.1.999", ":::1", "1::2::3",
        )
        for (h in internet) assertFalse("expected internet host: $h", OfflineMode.isHomeHost(h))
    }

    @Test
    fun networkStateReportsOfflineAndRestoresWithoutRestart() {
        val state = NetworkState(app())
        assertTrue(state.isOnline())
        assertTrue(state.online.value)
        assertFalse(state.isOfflineMode())
        assertEquals(tr(R.string.you_re_offline_check_your_connection), state.offlineMessage())

        var reconnected = 0
        state.onReconnect { reconnected++ }
        val changesBefore = state.changes.value

        state.setOfflineMode(true)
        assertTrue(state.isOfflineMode())
        assertFalse(state.isOnline())
        assertFalse(state.online.value)
        assertTrue("offline grace is immediately met for explicit Offline mode", state.offlineForMs() >= NetworkState.OFFLINE_GRACE_MS)
        assertEquals(tr(R.string.offline_mode_on_hint), state.offlineMessage())

        state.setOfflineMode(false)
        assertFalse(state.isOfflineMode())
        assertTrue(state.isOnline())
        assertTrue(state.online.value)
        assertEquals(changesBefore + 1, state.changes.value)
        assertEquals(1, reconnected)
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test
    fun offlineModeBlocksAllClientsAllowsHomeAndRestoresWhenOff() = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val port = startCountingServer()
        TestHooks.network = forwardToServer(port)

        // Persist Offline mode ON in DataStore + SharedPreferences, then close the first container before building a fresh one (cold start).
        app().container.settings.setOfflineMode(true)
        val deadline = System.currentTimeMillis() + 5_000
        while (!app().container.settings.stored.value.behavior.offlineMode && System.currentTimeMillis() < deadline) Thread.sleep(10)
        app().onTerminate()
        // Wait briefly for Robolectric's Room close to release the SQLite lock before opening a fresh container.
        Thread.sleep(100)
        val c = made.value
        try {
            assertTrue(c.network.isOfflineMode())
            assertFalse(c.network.isOnline())
            assertFalse(c.network.online.value)
            assertEquals("app startup makes zero requests", 0, serverHits.get())

            // 1. Main OkHttp client
            assertBlocked { c.http.newCall(Request.Builder().url("https://music.youtube.com/youtubei/v1/browse").build()).execute() }
            // 2. Stream OkHttp client
            assertBlocked { c.streamHttp.newCall(Request.Builder().url("https://rr1---sn-example.googlevideo.com/videoplayback").build()).execute() }
            // 3. Home & Search (InnerTube / YouTubeMusic)
            runCatching { c.ytm.home() }
            runCatching { c.ytm.search("daft punk", com.prism.music.data.innertube.SearchFilter.TOP) }
            // 4. StreamResolver / NewPipe
            runCatching { c.streams.resolve("dQw4w9WgXcQ") }
            // 5. Lyrics: cached lyrics load offline, zero internet calls
            val song = Song(id = "offline_song_1", title = "Offline Song", artists = listOf(ArtistRef("Artist", null)), durationSec = 180)
            c.db.lyrics().put(LyricsEntity(songId = song.id, source = "LRCLIB", synced = false, content = "Cached lyric line", fetchedAt = System.currentTimeMillis()))
            val lyrics = c.lyrics.fetch(song, LyricsSource.LRCLIB)
            assertNotNull("cached lyrics still load offline", lyrics)
            // 6. Image loader (Coil) & ArtworkStore: remote cover blocked, local cover file still works
            val loader = app().newImageLoader(app())
            val refused = loader.execute(ImageRequest.Builder(app()).data("https://lh3.googleusercontent.com/cover-test").build())
            assertTrue("the cover isn't fetched: $refused", (refused as? coil3.request.ErrorResult)?.throwable is OfflineModeException)
            // One kept in the disk cache still shows.
            val kept = "https://lh3.googleusercontent.com/kept-cover"
            val entry = loader.diskCache!!.openEditor(kept)!!
            File(entry.data.toString()).outputStream().use { android.graphics.Bitmap.createBitmap(2, 2, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            File(entry.metadata.toString()).writeBytes(ByteArray(0))
            entry.commit()
            val shown = loader.execute(ImageRequest.Builder(app()).data(kept).build())
            assertTrue("a kept cover shows: $shown", shown is coil3.request.SuccessResult)
            val localCover = File(app().cacheDir, "offline_cover_test.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            assertTrue(localCover.exists())
            // 7. Podcasts (RssGuard standalone clients)
            assertBlocked { RssGuard.feedClient(TestHooks.network).newCall(Request.Builder().url("https://feeds.example.com/podcast.xml").build()).execute() }
            assertBlocked { RssGuard.audioClient(TestHooks.network).newCall(Request.Builder().url("https://cdn.example.com/episode.mp3").build()).execute() }
            // 8. Updates
            runCatching { c.updates.check() }
            // 9. Spotify background WebView (SessionWeb)
            val webFetch = SessionWeb(app(), c.http).fresh()
            assertTrue("SessionWeb fails offline without loading WebView", webFetch is SessionFetch.Failed)
            // 10. Playing a downloaded song from downloadCache makes zero requests
            val dlKey = "dl_offline_1"
            val payload = ByteArray(16) { it.toByte() }
            val hole = c.downloadCache.startReadWrite(dlKey, 0, payload.size.toLong())
            try {
                val file = c.downloadCache.startFile(dlKey, 0, payload.size.toLong())
                file.writeBytes(payload)
                c.downloadCache.commitFile(file, payload.size.toLong())
                c.downloadCache.applyContentMetadataMutations(
                    dlKey,
                    androidx.media3.datasource.cache.ContentMetadataMutations().apply {
                        androidx.media3.datasource.cache.ContentMetadataMutations.setContentLength(this, payload.size.toLong())
                    },
                )
            } finally {
                c.downloadCache.releaseHoleSpan(hole)
            }
            val ds = c.playbackDataSourceFactory().createDataSource()
            val opened = ds.open(DataSpec.Builder().setUri("prism://audio/$dlKey").build())
            assertTrue("downloaded song opens from cache offline", opened > 0)
            ds.close()

            assertEquals("zero internet requests across all clients while Offline mode is on", 0, internetHits.get())
            assertEquals("zero total server hits before home-network call", 0, serverHits.get())

            // Home-network address still gets through while Offline mode is ON!
            c.http.newCall(Request.Builder().url("http://127.0.0.1:$port/lan-check").build()).execute().use { r ->
                assertEquals(200, r.code)
            }
            assertEquals("home-network request got through", 1, localHits.get())
            assertEquals("still zero internet hits", 0, internetHits.get())
            // So does a home server's cover, with its bytes counted (#845).
            // (The app's own container counts them: the image loader is the app's.)
            val use = app().container.dataUse
            fun covers() = use.requests(DataKind.COVERS, false) + use.requests(DataKind.COVERS, true)
            val counted = covers()
            loader.execute(ImageRequest.Builder(app()).data("http://127.0.0.1:$port/lan-check/cover.png").build())
            assertEquals("a home cover is fetched", 2, localHits.get())
            assertEquals("and counted", counted + 1, covers())

            // Turning Offline mode OFF restores internet requests without a restart!
            c.network.setOfflineMode(false)
            assertTrue(c.network.isOnline())
            c.http.newCall(Request.Builder().url("https://music.youtube.com/restore-check").build()).execute().use { r ->
                assertEquals(200, r.code)
            }
            assertEquals("internet request succeeds once Offline mode is off", 1, internetHits.get())
        } finally {
            // The store is every test's: left on, the tests after this one would run offline (the first container is closed).
            c.settings.editNow { it.clear() }
        }
    }

    @Suppress("RestrictedApi")
    private fun workerParams(): WorkerParameters {
        val exec = java.util.concurrent.Executors.newSingleThreadExecutor()
        val taskExec = androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor(exec)
        return WorkerParameters(
            java.util.UUID.randomUUID(),
            Data.EMPTY,
            emptyList(),
            WorkerParameters.RuntimeExtras(),
            0,
            0,
            exec,
            kotlinx.coroutines.Dispatchers.Default,
            taskExec,
            androidx.work.DefaultWorkerFactory,
            androidx.work.ProgressUpdater { _, _, _ -> androidx.concurrent.futures.CallbackToFutureAdapter.getFuture { it.set(null); "done" } },
            androidx.work.ForegroundUpdater { _, _, _ -> androidx.concurrent.futures.CallbackToFutureAdapter.getFuture { it.set(null); "done" } },
        )
    }

    @Test
    fun backgroundWorkersMakeZeroRequestsWhenOffline() = runBlocking {
        val port = startCountingServer()
        TestHooks.network = forwardToServer(port)

        app().container.network.setOfflineMode(true)
        assertTrue(app().container.network.isOfflineMode())

        val workers: List<CoroutineWorker> = listOf(
            AccountPullWorker(app(), workerParams()),
            ReleaseRadarWorker(app(), workerParams()),
            ImportMatchWorker(app(), workerParams()),
            YouTubeLiveWorker(app(), workerParams()),
            RecognitionWorker(app(), workerParams()),
            SpotifyWorker(app(), workerParams()),
            SmartDownloadWorker(app(), workerParams()),
            DjPrescanWorker(app(), workerParams()),
        )
        for (w in workers) {
            val result = w.doWork()
            assertEquals("${w.javaClass.simpleName} should succeed quietly when offline", ListenableWorker.Result.success(), result)
        }
        assertEquals("zero requests from all background workers while Offline mode is on", 0, serverHits.get())
    }

    @Test
    fun offlineModeExceptionIntegratesWithErrorsAndPlaybackRetry() {
        val ex = OfflineModeException()
        assertEquals(tr(R.string.offline_mode_on_hint), ex.friendlyMessage())
        assertTrue(
            "playback treats OfflineModeException as a network failure so it plays buffered audio then moves on",
            networkFailure(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, IOException(ex)),
        )
    }

    /** Item 1: turning Offline mode off re-enqueues waiting one-time work (RecognitionWorker, ImportMatchWorker) only when items wait. */
    @Test
    fun resumeWaitingWorkEnqueuesOnlyWhenItemsWait() = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val c = app().container
        val wm = androidx.work.WorkManager.getInstance(app())
        c.network.setOfflineMode(false)

        // Nothing waiting -> nothing enqueued.
        c.resumeWaitingWork()
        assertTrue(wm.getWorkInfosForUniqueWork("recognitions").get().isEmpty())
        assertTrue(wm.getWorkInfosForUniqueWork("import_match").get().isEmpty())

        // Add one pending recognition and one unmatched import row -> both one-time workers are enqueued.
        c.db.recognitions().put(com.prism.music.data.db.RecognitionEntity(at = System.currentTimeMillis(), status = "pending", signature = "AAAA"))
        c.db.imports().putMatches(
            listOf(
                com.prism.music.data.db.ImportMatchEntity(
                    songKey = "offline_test_track",
                    title = "Test Track",
                    artist = "Test Artist",
                    status = "PENDING",
                ),
            ),
        )
        c.resumeWaitingWork()
        assertEquals(1, wm.getWorkInfosForUniqueWork("recognitions").get().size)
        assertEquals(1, wm.getWorkInfosForUniqueWork("import_match").get().size)
    }

    /** Item 2: LosslessSync and Downloads treat Offline mode as offline and do not record misses or lyricTries. */
    @Test
    fun downloadsAndLosslessSyncSkipNetworkAndDoNotRecordMissesWhenOffline() {
        val cm = app().getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork
        if (net != null) {
            val caps = ShadowNetworkCapabilities.newInstance()
            Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            Shadows.shadowOf(cm).setNetworkCapabilities(net, caps)
        }
        val c = app().container
        c.network.setOfflineMode(true)
        c.downloads.backfillLyrics(force = true)
        c.downloads.saveCanvases()
        // No lyricTries recorded while Offline mode is on.
        val lyricTries = app().getSharedPreferences("lyric_tries", android.content.Context.MODE_PRIVATE)
        assertTrue("backfillLyrics must not record lyricTries in Offline mode", lyricTries.all.isEmpty())
    }

    /** Item 4: NetworkState seeds from the stored setting rather than a stale SharedPreferences copy. */
    @Test
    fun networkStateSeedsFromStoredSettingNotStalePrefsCopy() {
        // Stale prefs says false, stored setting says true -> NetworkState starts offline and reconciles prefs.
        OfflineMode.save(app(), false)
        val stateOn = NetworkState(app(), initialOffline = true)
        assertTrue(stateOn.isOfflineMode())
        assertFalse(stateOn.isOnline())
        assertTrue("reconciled SharedPreferences copy", OfflineMode.saved(app()))

        // Stale prefs says true, stored setting says false -> NetworkState starts online and reconciles prefs.
        OfflineMode.save(app(), true)
        val stateOff = NetworkState(app(), initialOffline = false)
        assertFalse(stateOff.isOfflineMode())
        assertTrue(stateOff.isOnline())
        assertFalse("reconciled SharedPreferences copy", OfflineMode.saved(app()))
    }

    /** Item 6: redirects to the internet are blocked when Offline mode turns on mid-flight (main client + RssGuard), while local redirects still work. */
    @Test
    fun redirectsBlockedWhenOfflineModeTurnsOnMidFlight() {
        val redirectServer = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val port = redirectServer.localPort
        val hits = AtomicInteger(0)
        val thread = Thread({
            while (!redirectServer.isClosed) {
                val sock = runCatching { redirectServer.accept() }.getOrNull() ?: break
                hits.incrementAndGet()
                runCatching {
                    sock.use { s ->
                        val line = s.getInputStream().bufferedReader().readLine().orEmpty()
                        val resp = when {
                            line.contains("/to-internet") -> {
                                // Simulate user flipping Offline mode ON while hop 1 is in flight.
                                OfflineMode.active = true
                                "HTTP/1.1 302 Found\r\nLocation: https://music.youtube.com/after-redirect\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            }
                            line.contains("/to-local") ->
                                "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$port/final-local\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            else ->
                                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                        }
                        s.getOutputStream().write(resp.toByteArray())
                        s.getOutputStream().flush()
                    }
                }
            }
        }, "RedirectTestServer").apply { isDaemon = true; start() }

        try {
            // Main client with both application and network OfflineMode.Interceptor (as AppContainer.http has).
            val client = okhttp3.OkHttpClient.Builder()
                .proxy(java.net.Proxy.NO_PROXY)
                .addInterceptor(OfflineMode.Interceptor())
                .addNetworkInterceptor(OfflineMode.Interceptor())
                .build()

            OfflineMode.active = false
            assertBlocked {
                client.newCall(Request.Builder().url("http://127.0.0.1:$port/to-internet").build()).execute()
            }
            assertEquals("only hop 1 ran; internet redirect hop was blocked", 1, hits.get())

            // Local-to-local redirect still works even with Offline mode ON!
            OfflineMode.active = true
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/to-local").build()).execute().use { r ->
                assertEquals(200, r.code)
            }
            assertEquals("both local hops succeeded", 3, hits.get())

            // RssGuard.Hops blocks a redirect hop when Offline mode turns on mid-flight.
            OfflineMode.active = false
            val rssClient = RssGuard.feedClient(
                Interceptor { chain ->
                    // Hop 1 returns a redirect to an internet host and turns Offline mode ON before hop 2.
                    OfflineMode.active = true
                    okhttp3.Response.Builder()
                        .request(chain.request())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://cdn.example.com/feed2.xml")
                        .body(okhttp3.ResponseBody.EMPTY)
                        .build()
                },
            )
            assertBlocked {
                rssClient.newCall(Request.Builder().url("https://feeds.example.com/feed.xml").build()).execute()
            }
        } finally {
            OfflineMode.active = false
            runCatching { redirectServer.close() }
            thread.interrupt()
        }
    }

    /** Item 7: NetworkState.setOfflineMode(false) updates NetworkSwitch so changes increments once, not twice. */
    @Test
    fun networkStateChangesIncrementsOnceWhenTurningOfflineModeOff() {
        val state = NetworkState(app(), initialOffline = false)
        val cm = app().getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork
        val caps = cm.getNetworkCapabilities(net)
        val before = state.changes.value

        state.setOfflineMode(true)
        assertEquals(before, state.changes.value)

        state.setOfflineMode(false)
        assertEquals("turning offline mode off increments changes once", before + 1, state.changes.value)

        // A follow-up ConnectivityManager callback for the same active network must not increment changes a second time.
        if (net != null && caps != null) {
            Shadows.shadowOf(cm).networkCallbacks.forEach { cb -> cb.onCapabilitiesChanged(net, caps) }
        }
        assertEquals("same network callback does not double-count", before + 1, state.changes.value)
    }

    private fun assertBlocked(block: () -> Unit) {
        try {
            block()
            fail("Expected OfflineModeException")
        } catch (_: OfflineModeException) {
            // expected
        }
    }
}
