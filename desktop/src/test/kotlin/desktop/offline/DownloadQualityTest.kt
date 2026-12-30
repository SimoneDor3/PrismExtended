package desktop.offline

import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.AudioQuality
import com.prism.music.data.prefs.BehaviorPrefs
import com.prism.music.data.prefs.DownloadQuality
import com.prism.music.data.stream.ResolvedStream
import com.prism.music.data.stream.StreamResolver
import desktop.data.DesktopDatabase
import desktop.net.StreamHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies Download quality (1.9.1 N4) on Windows: SAME_AS_STREAMING behaves as today (null override),
 * explicit choices override streaming quality for downloads and Smart Downloads, Load ahead cache keeps
 * streaming quality, and size estimates (SmartSpace and SmartDownloads) use DownloadQuality.effective.
 */
class DownloadQualityTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() = scope.cancel()

    private fun song(id: String, durationSec: Int = 210) =
        Song(id, "Song $id", listOf(ArtistRef("Artist", null)), durationSec = durationSec)

    @Test
    fun smartSpaceEstimateFollowsDownloadQuality() {
        val dir = tmp.newFolder("space")
        val net = StreamHttp()
        val dl = DesktopDownloads(dir, FileFetcher(net.http, SongSource { _, _ -> error("no") }), scope)
        val network = DesktopNetwork(scope, probe = { false }, initialOffline = true)
        val offline = Offline(dl, network, OfflineCovers(tmp.newFolder("cov"), net.http), dataDir = dir)
        try {
            val highStreaming = AppSettings(audioQuality = AudioQuality.HIGH, offlineGb = 2f)
            val sameAsStreaming = SmartSpace.info(offline, highStreaming)
            val explicitHigh = SmartSpace.info(
                offline,
                highStreaming.copy(behavior = BehaviorPrefs(downloadQuality = DownloadQuality.HIGH)),
            )
            val explicitLow = SmartSpace.info(
                offline,
                highStreaming.copy(behavior = BehaviorPrefs(downloadQuality = DownloadQuality.LOW)),
            )
            val explicitNormal = SmartSpace.info(
                offline,
                highStreaming.copy(behavior = BehaviorPrefs(downloadQuality = DownloadQuality.NORMAL)),
            )

            assertEquals("SAME_AS_STREAMING must match streaming quality", explicitHigh, sameAsStreaming)
            assertNotEquals("LOW download quality must change the song count estimate", explicitHigh, explicitLow)
            assertNotEquals("NORMAL download quality must change the song count estimate", explicitHigh, explicitNormal)

            val expectedLowSongs = (2f * CacheRoom.GB / SmartPlan.estimatedSongBytes(210, AudioQuality.LOW)).toLong()
            assertTrue(
                "expected '%,d' in '$explicitLow'".format(expectedLowSongs),
                "%,d".format(expectedLowSongs) in explicitLow,
            )
        } finally {
            offline.close()
        }
    }

    @Test
    fun downloadQualityEffectiveTracksStreamingOrOverrides() {
        assertEquals(AudioQuality.HIGH, DownloadQuality.SAME_AS_STREAMING.effective(AudioQuality.HIGH))
        assertEquals(AudioQuality.NORMAL, DownloadQuality.SAME_AS_STREAMING.effective(AudioQuality.NORMAL))
        assertEquals(AudioQuality.LOW, DownloadQuality.SAME_AS_STREAMING.effective(AudioQuality.LOW))

        assertEquals(AudioQuality.HIGH, DownloadQuality.HIGH.effective(AudioQuality.LOW))
        assertEquals(AudioQuality.NORMAL, DownloadQuality.NORMAL.effective(AudioQuality.HIGH))
        assertEquals(AudioQuality.LOW, DownloadQuality.LOW.effective(AudioQuality.HIGH))
    }

    @Test
    fun resolverSongSourcePassesDownloadQualityPerChoiceAndNullForCache() {
        val net = StreamHttp()
        val settings = desktop.test.TestSettings.fresh()
        val resolver = StreamResolver(android.content.Context(tmp.newFolder("ctx")), net.http, settings, InnerTube(net.http, { settings.current }))
        val seen = CopyOnWriteArrayList<Pair<String, AudioQuality?>>()
        var choice = DownloadQuality.SAME_AS_STREAMING
        val source = ResolverSongSource(
            resolver = { resolver },
            downloadQuality = { choice },
            resolveWith = { _, id, q ->
                seen += id to q
                ResolvedStream(id, "http://127.0.0.1/a.webm", 251, "audio/webm", "opus", 128, 48000, 2, 1024, "test", Long.MAX_VALUE)
            },
        )

        val expected = mapOf(
            DownloadQuality.SAME_AS_STREAMING to null,
            DownloadQuality.HIGH to AudioQuality.HIGH,
            DownloadQuality.NORMAL to AudioQuality.NORMAL,
            DownloadQuality.LOW to AudioQuality.LOW,
        )
        for ((dq, want) in expected) {
            choice = dq
            seen.clear()
            source.link(song("dl_${dq.name}"), 0, forDownload = true)
            assertEquals("download with $dq", listOf("dl_${dq.name}" to want), seen.toList())

            seen.clear()
            source.link(song("cache_${dq.name}"), 0, forDownload = false)
            assertEquals("cache with $dq must keep streaming quality (null override)", listOf("cache_${dq.name}" to null), seen.toList())
        }
    }

    @Test
    fun desktopDownloadsDistinguishesDownloadsFromCacheForQuality() {
        val seen = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        Thread({
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    sock.use { s ->
                        val r = s.getInputStream().bufferedReader()
                        while (true) {
                            val line = r.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val body = ByteArray(256) { 3 }
                        s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        s.getOutputStream().write(body)
                        s.getOutputStream().flush()
                    }
                }
            }
        }, "dl-quality-server").apply { isDaemon = true; start() }

        server.use { srv ->
            val src = object : SongSource {
                override fun link(song: Song, refusedCode: Int): RemoteAudio = link(song, refusedCode, true)
                override fun link(song: Song, refusedCode: Int, forDownload: Boolean): RemoteAudio {
                    seen += song.id to forDownload
                    return RemoteAudio("http://127.0.0.1:${srv.localPort}/${song.id}.webm", 256, "audio/webm", 251, 128)
                }
            }
            val dl = DesktopDownloads(tmp.newFolder("dlq"), FileFetcher(StreamHttp().http, src), scope)
            try {
                dl.download(song("user1"), smart = false)
                dl.download(song("smart1"), smart = true)
                dl.cache(song("cache1"))
                assertTrue(dl.awaitIdle(5_000))
                val byId = seen.toMap()
                assertEquals(true, byId["user1"])
                assertEquals(true, byId["smart1"])
                assertEquals(false, byId["cache1"])
            } finally {
                dl.close()
            }
        }
    }

    @Test
    fun smartDownloadsPlanUsesDownloadQualityForSizing() = runBlocking {
        val dbDir = tmp.newFolder("db")
        val db = DesktopDatabase.open(File(dbDir, "prism.db"))
        val dlDir = tmp.newFolder("smartdl")
        val dl = DesktopDownloads(dlDir, FileFetcher(StreamHttp().http, SongSource { _, _ -> error("no") }), scope)
        dl.holdOffline(true) // keep queued without hitting network
        try {
            // Seed 60 liked songs (each 210s: ~3.9 MB at HIGH, ~1.4 MB at LOW).
            // At 0.25 GB * 0.70 = ~183 MB budget: HIGH fits ~46 songs, LOW fits all 60.
            db.write { d ->
                repeat(60) { i ->
                    d.songs().upsert(
                        com.prism.music.data.db.SongEntity(
                            id = "s$i", title = "Song $i", artistName = "Artist", artistId = null,
                            albumTitle = null, albumId = null, durationSec = 210, thumbnail = null,
                            liked = true, likedAt = 1_000L + i,
                        )
                    )
                }
            }
            var currentSettings = AppSettings(
                smartDownloads = true,
                offlineGb = 0.25f,
                audioQuality = AudioQuality.HIGH,
                behavior = BehaviorPrefs(downloadQuality = DownloadQuality.HIGH),
            )
            val smart = DesktopSmartDownloads(
                database = db,
                downloads = dl,
                settings = { currentSettings },
                radio = { emptyList() },
                blocked = { false },
                prefs = android.content.FilePrefs(File(tmp.root, "smart.json")),
                mayFetch = { true },
            )
            val highPlan = smart.run(force = true)!!
            currentSettings = currentSettings.copy(behavior = BehaviorPrefs(downloadQuality = DownloadQuality.LOW))
            val lowPlan = smart.run(force = true)!!

            assertTrue(
                "LOW download quality (${lowPlan.target.size} songs) must fit more songs than HIGH (${highPlan.target.size} songs)",
                lowPlan.target.size > highPlan.target.size,
            )
            assertEquals(60, lowPlan.target.size)
        } finally {
            dl.close()
            db.close()
        }
    }
}
