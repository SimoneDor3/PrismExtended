package com.prism.music.ui.player

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import coil3.request.ImageRequest
import com.prism.music.AppContainer
import com.prism.music.R
import com.prism.music.closeAfterTest
import com.prism.music.data.db.LyricsDao
import com.prism.music.data.db.LyricsEntity
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.lyrics.LyricsRepository
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LyricsPrefs
import com.prism.music.data.prefs.LyricsSource
import com.prism.music.tr
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalWindowLayout
import com.prism.music.ui.theme.PrismTheme
import com.prism.music.ui.theme.WindowLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import androidx.compose.runtime.remember
import androidx.navigation.compose.rememberNavController
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 1.9.1 review of the player's second half: each of these failed before its fix. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi", application = Application::class)
class PlayerReview191Test {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made

    @After fun close() { made.closeAfterTest() }

    private val song = Song("review191", "My Song", listOf(ArtistRef("Me")), null, 200)

    private val asked = CopyOnWriteArrayList<String>()
    private val started = CountDownLatch(1)
    private var go = CountDownLatch(0)
    private var answer: String? = null
    private val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val req = chain.request()
        asked += req.url.host
        started.countDown()
        go.await(10, TimeUnit.SECONDS)
        val body = answer?.takeIf { req.url.host == "lrclib.net" && req.url.encodedPath == "/api/get" }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (body != null) 200 else 404).message("x")
            .body((body ?: "{}").toResponseBody("application/json".toMediaType())).build()
    }).build()
    private val rows = HashMap<String, LyricsEntity>()
    private val dao = object : LyricsDao {
        override suspend fun get(songId: String, source: String) = rows["$songId|$source"]
        override suspend fun put(e: LyricsEntity) { rows["${e.songId}|${e.source}"] = e }
        override suspend fun clearMisses() {}
        override suspend fun allFor(songId: String) = rows.values.filter { it.songId == songId && it.content.isNotEmpty() }
    }

    private fun repo(vararg order: LyricsSource): LyricsRepository {
        val settings = AppSettings(lyrics = LyricsPrefs(order = order.toList()))
        return LyricsRepository(http, dao, YouTubeMusic(InnerTube(http, { settings })), { settings })
    }

    private fun state(repo: LyricsRepository) = LyricsState(repo, song, CoroutineScope(Dispatchers.Unconfined))

    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!done()) { check(System.currentTimeMillis() < until) { "never: $what" }; Thread.sleep(20) }
    }

    /** B1: "Search with another title" answered the other sources from what was saved under the old one. */
    @Test fun searchingWithAnotherTitleAsksEverySourceAgain() {
        rows["${song.id}|LRCLIB"] = LyricsEntity(song.id, "LRCLIB", false, "", System.currentTimeMillis())
        val state = state(repo(LyricsSource.APPLE))
        state.searchAgainAs("Another title", "Me", listOf(LyricsSource.APPLE, LyricsSource.LRCLIB))
        waitFor("the search") { asked.contains("lrclib.net") }
    }

    /** B3: offline, every source read "Not available for this song" and was never asked again. */
    @Test fun offlineASourceIsLeftUnanswered() {
        val repo = repo(LyricsSource.LRCLIB).apply { online = { false } }
        val state = state(repo)
        runBlocking { state.loadAuto(savedOnly = false) }
        assertTrue("worth another look once back online", state.missedOffline)
        state.probeAll(listOf(LyricsSource.LRCLIB))
        waitFor("the probe") { state.providers[LyricsSource.LRCLIB] != ProviderState.LOADING }
        assertEquals(ProviderState.UNKNOWN, state.providers[LyricsSource.LRCLIB])
    }

    /** B7: a source picked during the first look-up was overwritten when that finished. */
    @Test fun aPickedSourceSurvivesTheLookUpStillRunning() = runBlocking {
        answer = """{"trackName":"My Song","artistName":"Me","duration":200,"syncedLyrics":"[00:01.00]Hello there\n[00:04.00]General Kenobi"}"""
        go = CountDownLatch(1)
        val state = state(repo(LyricsSource.LRCLIB))
        val loading = async(Dispatchers.IO) { state.loadAuto(savedOnly = false) }
        assertTrue("the look-up is out", started.await(10, TimeUnit.SECONDS))
        state.select(LyricsSource.USER)
        go.countDown()
        loading.await()
        assertEquals(LyricsSource.USER, state.source)
    }

    /** B5: half-open like a laptop, the Lyrics button lit and nothing showed. */
    @Test fun aHalfOpenFoldableShowsTheLyricsAboveTheFold() {
        val app = RuntimeEnvironment.getApplication()
        val state = LyricsState(c.lyrics, song, c.scope).apply { loading = false }
        var lyricsAsked by mutableStateOf(false)
        compose.setContent {
            PrismTheme(AppSettings(), artworkColor = null) {
                val layout = WindowLayout(360, 640, landscape = false, tabletop = true, hinge = Rect(0f, 640f, 720f, 660f))
                val nav = rememberNavController()
                CompositionLocalProvider(
                    LocalContainer provides c, LocalWindowLayout provides layout,
                    LocalNavigator provides remember(nav) { Navigator(nav, {}) },
                ) {
                    WidePlayerContent(
                        song, isPlaying = false, buffering = false, position = mutableStateOf(0L), hasNext = false, hasPrevious = false,
                        videoMode = false, videoAvailable = false, lyricsState = state, covered = false, canvas = null, canvasSaved = false,
                        artRequest = ImageRequest.Builder(app).data(null).build(), volume = rememberPlayerVolume(),
                        pane = PlayerPane.LYRICS, onPane = {}, dismissGesture = Modifier, onMore = {}, onLyricsSource = {}, onCollapse = {},
                        tableLyrics = lyricsAsked,
                    )
                }
            }
        }
        compose.onNodeWithText(tr(R.string.no_lyrics_for_this_track)).assertDoesNotExist()
        lyricsAsked = true
        compose.onNodeWithText(tr(R.string.no_lyrics_for_this_track)).assertIsDisplayed()
    }

    private fun plain(id: String, word: String) = LyricsState(c.lyrics, Song(id, word, durationSec = 200), c.scope).apply {
        lyrics = Lyrics(LyricsSource.LRCLIB, false, List(60) { LyricLine(-1, "$word $it") })
        source = LyricsSource.LRCLIB
        loading = false
    }

    /** B6: plain lyrics of the next song opened where the last one was scrolled to. */
    @Test fun theNextSongsPlainLyricsOpenAtTheTop() {
        var shown by mutableStateOf(plain("review191a", "aye"))
        compose.setContent {
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c) {
                    LyricsPanel(shown, isPlaying = false, controlsOpen = true, onRevealControls = {}, onHideControls = {}, modifier = Modifier.fillMaxSize())
                }
            }
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(50)
        shown = plain("review191b", "bee")
        compose.onNodeWithText("bee 0").assertIsDisplayed()
    }

    /** B9: the Latin lines blinked away whenever the network came or went. */
    @Test fun romanizedLinesStayAsTheNetworkChanges() {
        @Suppress("UNCHECKED_CAST")
        val online = c.network.javaClass.getDeclaredField("_online").apply { isAccessible = true }.get(c.network) as MutableStateFlow<Boolean>
        online.value = true
        val state = LyricsState(c.lyrics, song, c.scope).apply {
            lyrics = Lyrics(LyricsSource.LRCLIB, false, listOf(LyricLine(-1, "Привет мир")))
            loading = false
        }
        var roman: List<LyricLine?>? = null
        var shown = false
        var blanked = false
        compose.setContent {
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c) {
                    val now = rememberRomanized(state)
                    SideEffect { roman = now; if (now != null) shown = true else if (shown) blanked = true }
                }
            }
        }
        compose.waitUntil(10_000) { roman != null }
        online.value = false
        compose.waitForIdle()
        online.value = true
        compose.waitForIdle()
        assertFalse("never emptied", blanked)
    }

    /** B10: "Mark a stutter" crashed for a song with a % in its title. */
    @Test fun aPercentInATitleCanBeMarked() {
        val note = stutterNote("100% Pure Love", "50 %s", "id", 65_000)
        assertTrue(note, "100% Pure Love" in note && "50 %s" in note && note.endsWith("1:05"))
    }

    /** B11: "the video skips the song's first +3.0 s". */
    @Test fun theSkippedLengthHasNoSign() {
        assertFalse(videoLagText(-3000), "+" in videoLagText(-3000))
        assertFalse(videoLagText(3000), "+" in videoLagText(3000))
    }
}
