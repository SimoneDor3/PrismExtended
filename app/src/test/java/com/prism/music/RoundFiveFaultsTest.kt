package com.prism.music

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.db.GenreEntity
import com.prism.music.data.db.MetaDao
import com.prism.music.data.db.MotionArtEntity
import com.prism.music.data.meta.MetaRepository
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.download.PrismDownloadService
import com.prism.music.playback.VideoSync
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Collections

/** What the fifth round on the Galaxy A16 found for 1.9.1 (21 Dec 2026), besides the video's sound (PictureData845Test). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoundFiveFaultsTest {
    private val c get() = ApplicationProvider.getApplicationContext<PrismApp>().container

    /** An album downloaded with Offline mode on: its songs failed one by one while the page said they wait. */
    @Test fun downloadsWaitInOfflineModeAlsoWhenTheirServiceComesUp() {
        val looper = shadowOf(Looper.getMainLooper())
        c.visible.value = true
        val downloads = c.downloads
        c.network.setOfflineMode(true)
        val service = Robolectric.buildService(PrismDownloadService::class.java)
        try {
            val until = System.nanoTime() + 20_000_000_000L
            while (!downloads.manager.downloadsPaused) { check(System.nanoTime() < until) { "never held" }; looper.idle(); Thread.sleep(5) }
            // (Everything that holds or lets go at the start has had its turn.)
            repeat(20) { looper.idle(); Thread.sleep(5) }
            // As in a Prism just opened: Media3 keeps what it knows of the manager for as long as the process lives.
            (androidx.media3.exoplayer.offline.DownloadService::class.java.getDeclaredField("downloadManagerHelpers").apply { isAccessible = true }.get(null) as MutableMap<*, *>).clear()
            service.create()
            assertTrue("held again before anything else runs", downloads.manager.downloadsPaused)
            looper.idle()
            assertTrue("still held", downloads.manager.downloadsPaused)
            c.network.setOfflineMode(false)
            while (downloads.manager.downloadsPaused) { check(System.nanoTime() < until) { "never let go" }; looper.idle(); Thread.sleep(5) }
        } finally {
            c.network.setOfflineMode(false)
            looper.idle()
            runCatching { service.destroy() }
            c.visible.value = false
        }
    }

    private val dao = object : MetaDao {
        val g: MutableMap<String, GenreEntity> = Collections.synchronizedMap(HashMap())
        override suspend fun genre(key: String) = g[key]
        override suspend fun genres(keys: List<String>) = keys.mapNotNull { g[it] }
        override suspend fun putGenre(e: GenreEntity) { g[e.key] = e }
        override suspend fun clearGenresBefore(before: Long) {}
        override suspend fun motion(key: String): MotionArtEntity? = null
        override suspend fun putMotion(e: MotionArtEntity) {}
    }

    /** 31 MB an hour of "other" data after opening long playlists: every artist's 200 songs on iTunes. */
    @Test fun onMobileDataAPlaylistsArtistsArentLookedUpOnITunes() = runBlocking {
        val asked = Collections.synchronizedList(ArrayList<String>())
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            asked += chain.request().url.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("""{"data":[],"results":[]}""".toResponseBody()).build()
        }.build()
        val metered = MutableStateFlow(true)
        val meta = MetaRepository(http, dao, metered = metered)
        val songs = listOf(Song("id1", "A song", listOf(ArtistRef("Made-up Artist"))))
        val lists = { asked.count { "itunes" in it && "limit=200" in it } }
        val got = HashMap<String, String>()
        meta.resolveGenres(songs) { got.putAll(it) }
        assertEquals("$asked", 0, lists())
        assertEquals("a genre all the same", 1, got.size)
        assertFalse("asked again another time", "it1:made-up artist" in dao.g)
        metered.value = false
        meta.resolveGenres(songs) {}
        assertEquals("on Wi-Fi", 1, lists())
    }

    /** A video measured against its song ran on for 5 minutes with nobody looking: only its download could be stopped. */
    @Test fun measuringAVideoStopsPartWay() {
        class Stopped : RuntimeException()
        var asked = 0
        val stopped = runCatching { VideoSync.bandFeatures(FloatArray(11_025 * 60), 11_025) { if (++asked == 3) throw Stopped() } }.exceptionOrNull()
        assertTrue("$stopped", stopped is Stopped)
        assertEquals("looked at every 5 s of it, not at every step", 3, asked)
    }
}
