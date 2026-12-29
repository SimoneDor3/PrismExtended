package desktop.canvas

import com.prism.music.data.canvas.CanvasArtwork
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

/** B29: the desktop's Canvas follows the song playing through the phone's own rules, with no network (every ask: 404). */
class DesktopCanvasTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val asked = CopyOnWriteArrayList<String>()
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        asked += chain.request().url.toString()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("no")
            .body("".toResponseBody(null)).build()
    }.build()
    private var settings = AppSettings()
    private fun canvasOn(covers: Boolean = true, videos: Boolean = true, enabled: Boolean = true) {
        settings = settings.copy(behavior = settings.behavior.copy(canvas = settings.behavior.canvas.copy(enabled = enabled, covers = covers, useVideos = videos)))
    }

    @After fun end() = scope.cancel()

    private fun until(ms: Long = 5_000, what: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(10)
    }

    @Test
    fun aSongsLoopShowsWhenItHasNoAnimatedCover() {
        canvasOn(covers = false)
        val canvas = DesktopCanvas(http, tmp.root, { settings }, scope)
        val loop = CanvasArtwork(url = "loop-of-a")
        canvas.loops = { song, hasCover, _ -> if (song.id == "a" && !hasCover) loop else null }
        canvas.follow(Song("a", "Made-up song"))
        until { canvas.shown.value != null }
        assertEquals(loop, canvas.shown.value)
        // The next song has none: the still cover.
        canvas.follow(Song("b", "Another"))
        until { canvas.following?.id == "b" }
        Thread.sleep(200)
        assertNull(canvas.shown.value)
    }

    @Test
    fun liveStationsFilesAndEpisodesGetNoCanvasAndAskNothing() {
        canvasOn()
        val canvas = DesktopCanvas(http, tmp.root, { settings }, scope)
        var loopsAsked = 0
        canvas.loops = { _, _, _ -> loopsAsked++; CanvasArtwork(url = "x") }
        for (s in listOf(Song("l", "Radio", isLive = true), Song(Song.LOCAL_PREFIX + "f", "File"), Song("e", "Ep", isEpisode = true))) {
            canvas.follow(s)
            Thread.sleep(100)
            assertNull(canvas.shown.value)
        }
        assertEquals(0, loopsAsked)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun canvasOffShowsNothing() {
        canvasOn(enabled = false)
        val canvas = DesktopCanvas(http, tmp.root, { settings }, scope)
        canvas.loops = { _, _, _ -> CanvasArtwork(url = "x") }
        canvas.follow(Song("a", "Made-up song"))
        Thread.sleep(300)
        assertNull(canvas.shown.value)
        assertTrue("nothing asked of the network", asked.isEmpty())
    }

    @Test
    fun performanceModeTurnsCanvasOff() {
        canvasOn()
        settings = settings.copy(performanceMode = true)
        // Prism hands Canvas the settings it draws with (Main.kt: settingsRepo.current.effective()).
        val canvas = DesktopCanvas(http, tmp.root, { settings.effective() }, scope)
        var loopsAsked = 0
        canvas.loops = { _, _, _ -> loopsAsked++; CanvasArtwork(url = "x") }
        canvas.follow(Song("a", "Made-up song"))
        Thread.sleep(300)
        assertNull(canvas.shown.value)
        assertEquals(0, loopsAsked)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun aSongsCoverSwitchedOffIsKeptAndLooksAgain() {
        canvasOn(covers = false)
        val canvas = DesktopCanvas(http, tmp.root, { settings }, scope)
        val song = Song("a", "Made-up song")
        canvas.setCoverHidden(song, true)
        assertTrue(canvas.coverHidden(song))
        // Kept in the data folder, as the phone keeps it in its prefs.
        val again = DesktopCanvas(http, tmp.root, { settings }, scope)
        assertTrue(again.coverHidden(song))
        again.setCoverHidden(song, false)
        assertTrue(!again.coverHidden(song))
    }

    private fun spotifyOn(on: Boolean = true) {
        settings = settings.copy(behavior = settings.behavior.copy(canvas = settings.behavior.canvas.copy(spotifyFirst = on)))
    }

    @Test
    fun spotifysCanvasComesFirstWhileItsSwitchIsOnAndSignedIn() {
        canvasOn(covers = false); spotifyOn()
        val canvas = DesktopCanvas(http, tmp.root, { settings }, scope)
        canvas.loops = { _, _, _ -> CanvasArtwork(url = "prism-loop") }
        var signedIn = true
        val asked = CopyOnWriteArrayList<String>()
        canvas.connectSpotify({ song -> asked += song.id; "https://canvaz.scdn.co/made-up/${song.id}.mp4" }) { signedIn }
        canvas.follow(Song("a", "Made-up song"))
        until { canvas.shown.value != null }
        assertEquals(CanvasArtwork("https://canvaz.scdn.co/made-up/a.mp4", spotify = true), canvas.shown.value)
        // Signed out (or the switch off): Spotify isn't asked, Prism's own shows.
        signedIn = false
        canvas.follow(Song("b", "Another"))
        until { canvas.shown.value?.url == "prism-loop" }
        assertEquals("prism-loop", canvas.shown.value?.url)
        assertEquals(listOf("a"), asked.toList())
        signedIn = true; spotifyOn(false)
        canvas.follow(Song("c", "A third"))
        until { canvas.shown.value?.url == "prism-loop" }
        assertEquals(listOf("a"), asked.toList())
    }

    @Test
    fun aSlowSpotifyLetsPrismsCanvasShowThenTakesOver() {
        canvasOn(covers = false); spotifyOn()
        val canvas = DesktopCanvas(http, tmp.root, { settings }, scope)
        canvas.loops = { _, _, _ -> CanvasArtwork(url = "prism-loop") }
        canvas.connectSpotify({ kotlinx.coroutines.delay(SPOTIFY_WAIT_MS + 800); "https://canvaz.scdn.co/made-up/late.mp4" }) { true }
        canvas.follow(Song("a", "Made-up song"))
        until(SPOTIFY_WAIT_MS + 3_000) { canvas.shown.value?.url == "prism-loop" }
        assertEquals("prism-loop", canvas.shown.value?.url)
        val end = System.currentTimeMillis() + SPOTIFY_WAIT_MS + 5_000
        while (canvas.shown.value?.spotify != true && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals(CanvasArtwork("https://canvaz.scdn.co/made-up/late.mp4", spotify = true), canvas.shown.value)
    }

    /** "Pause Canvas while hidden" (1.9.1): no song's canvas is looked for until the window is back, then the playing song's is. */
    @Test
    fun whileItMayNotLookNothingIsAskedAndTheSongPlayingIsLookedUpAfterwards() {
        canvasOn(covers = false)
        val canvas = DesktopCanvas(http, tmp.root, { settings }, scope)
        val loopsAsked = CopyOnWriteArrayList<String>()
        canvas.loops = { song, _, _ -> loopsAsked += song.id; CanvasArtwork(url = "loop-of-${song.id}") }
        val songs = listOf("a", "b", "c").map { Song(it, "Made-up $it") }
        val player = desktop.ui.debug.FakePlayer(desktop.player.PlayerState(queue = songs, index = 0, playing = true))
        val looks = kotlinx.coroutines.flow.MutableStateFlow(true)
        scope.launch { followPlayer(canvas, player, kotlinx.coroutines.flow.flowOf(settings), looks) }
        until { canvas.shown.value?.url == "loop-of-a" }
        assertEquals("loop-of-a", canvas.shown.value?.url)
        // Hidden and back with the same song: its canvas is still up, and isn't looked up again.
        looks.value = false; Thread.sleep(200)
        assertEquals("loop-of-a", canvas.shown.value?.url)
        looks.value = true; Thread.sleep(200)
        assertEquals(listOf("a"), loopsAsked.toList())
        // Two songs go by while it's hidden: neither is asked for, and the first one's canvas isn't left up for them.
        looks.value = false; Thread.sleep(100)
        player.next(); Thread.sleep(200)
        assertNull(canvas.shown.value)
        player.next(); Thread.sleep(200)
        assertEquals("nothing asked while hidden", listOf("a"), loopsAsked.toList())
        looks.value = true
        until { canvas.shown.value?.url == "loop-of-c" }
        assertEquals("loop-of-c", canvas.shown.value?.url)
        assertEquals("only the song playing", listOf("a", "c"), loopsAsked.toList())
    }
}
