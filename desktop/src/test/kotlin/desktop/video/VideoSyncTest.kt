package desktop.video

import desktop.player.RangeServer
import com.prism.music.data.stream.StreamResolver
import org.junit.Assert.fail
import com.prism.music.playback.VideoSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** B28: the phone's matching finds how far a music video's sound runs behind the song, on made-up tones (no network). */
class VideoSyncTest {
    @Test
    fun findsTheVideosIntro() {
        val song = DesktopVideoSync.fingerprintOf(TestMedia.syncSong, VideoSync.SONG_SECONDS)!!
        val video = DesktopVideoSync.fingerprintOf(TestMedia.syncVideo, VideoSync.videoSeconds(80, 95))!!
        val lag = VideoSync.align(song.first, video.first, song.second)
        assertNotNull("the two line up", lag)
        assertTrue("3.5 s intro, found $lag ms", abs(lag!! - 3_500) <= 60)
        assertTrue(VideoSync.fits(lag, 80, 95))
    }

    @Test
    fun anotherSongDoesNotLineUp() {
        val song = DesktopVideoSync.fingerprintOf(TestMedia.syncSong, VideoSync.SONG_SECONDS)!!
        val other = DesktopVideoSync.fingerprintOf(TestMedia.syncOther, VideoSync.videoSeconds(80, 95))!!
        assertNull(VideoSync.align(song.first, other.first, song.second))
    }

    @Test
    fun tooShortToMatch() {
        // Under half a minute of sound: no fingerprint (the phone's rule).
        assertNull(DesktopVideoSync.fingerprintOf(TestMedia.syncShort, 70))
    }

    @Test
    fun aSongThatIsItsVideoNeedsNoMeasureAndNoResolverIsNotAMismatch() = runBlocking {
        val dir = File(System.getProperty("prism.data") ?: "build/test-data", "video-sync-${System.nanoTime()}").apply { mkdirs() }
        val sync = DesktopVideoSync(OkHttpClient(), { null }, File(dir, "video_sync.json"), CoroutineScope(SupervisorJob() + Dispatchers.Default))
        assertEquals(0L, sync.cached("abc", "abc"))
        assertEquals(0L, sync.lagMs("abc", "abc"))
        assertNull(sync.cached("song", "video"))
        // The network isn't up yet: no answer now, and not remembered as "doesn't line up" for a week.
        assertNull(sync.lagMs("song", "video"))
        assertTrue("${sync.last}", sync.last!!.contains("no resolver"))
        assertTrue(File(dir, "video_sync.json").let { !it.exists() || !it.readText().contains("x:song") })
    }

    @Test
    fun aRefusedSoundIsAFailureNotAMismatch() {
        val dir = File(System.getProperty("prism.data") ?: "build/test-data", "video-sync-${System.nanoTime()}").apply { mkdirs() }
        val sync = DesktopVideoSync(OkHttpClient(), { null }, File(dir, "video_sync.json"), CoroutineScope(SupervisorJob() + Dispatchers.Default))
        RangeServer(mapOf("v" to TestMedia.mp4)).use { server ->
            server.answer = { _, _, _ -> 403 }
            try {
                sync.fingerprint(StreamResolver.AnalysisStream(server.url("v", 1), TestMedia.mp4.length(), 10), 10, "song")
                fail("measured a refused sound")
            } catch (e: java.io.IOException) {
                assertTrue("${e.message}", e.message!!.contains("403"))
            }
        }
    }
}
