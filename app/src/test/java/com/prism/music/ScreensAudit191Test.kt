package com.prism.music

import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.Shadows.shadowOf
import android.net.NetworkCapabilities
import android.net.ConnectivityManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.navigation.compose.rememberNavController
import com.prism.music.data.PrismAccount
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.Period
import com.prism.music.data.ReplayBuckets
import com.prism.music.ui.screens.ReplayTimeline
import com.prism.music.ui.screens.SearchScreen
import com.prism.music.ui.screens.StoryAudio
import com.prism.music.ui.screens.TimelineChart
import com.prism.music.ui.screens.daysCovered
import com.prism.music.ui.screens.forgetByName
import com.prism.music.ui.screens.keptAll
import com.prism.music.ui.screens.loadReplayStory
import com.prism.music.ui.screens.speedText
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import org.junit.After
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
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The 1.9.1 audit's findings in the screens (screens4). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w400dp-h800dp")
class ScreensAudit191Test {
    @get:Rule val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
    /** While above zero, a browse request hangs that long (or until the test ends) instead of failing at once. */
    @Volatile private var hangMs = 0L
    private val done = CountDownLatch(1)
    private val made = lazy {
        TestHooks.network = Interceptor { chain ->
            val url = chain.request().url.toString()
            asked += url
            if (hangMs > 0 && "/browse" in url) done.await(hangMs, TimeUnit.MILLISECONDS)
            throw IOException("offline (test)")
        }
        AppContainer(app)
    }
    private val c by made
    @After fun close() {
        done.countDown()
        TestHooks.network = null
        made.closeAfterTest()
    }

    // B2: signing out of YouTube left the listener signed out of Spotify too.
    @Test fun signingOutOfYouTubeKeepsTheSpotifySignIn() {
        // Java's own store: Robolectric's never drops a cookie that is set again as expired.
        val jar = java.net.CookieManager(null, java.net.CookiePolicy.ACCEPT_ALL)
        fun set(host: String, cookie: String) = jar.put(java.net.URI(host), mapOf("Set-Cookie" to listOf(cookie)))
        fun read(host: String) = jar.get(java.net.URI("$host/"), emptyMap())["Cookie"].orEmpty().joinToString("; ")
        set("https://music.youtube.com", "SID=made-up; Domain=.youtube.com; Path=/")
        set("https://music.youtube.com", "__Host-GAPS=made-up; Path=/; Secure")
        set("https://accounts.google.com", "SAPISID=made-up; Path=/")
        set("https://open.spotify.com", "sp_dc=made-up; Path=/")
        assertTrue("SID=" in read("https://music.youtube.com") && "SAPISID=" in read("https://accounts.google.com"))
        var tries = 0
        assertTrue(forgetByName(::read, ::set))
        assertEquals("", read("https://music.youtube.com"))
        assertEquals("", read("https://accounts.google.com"))
        assertTrue("sp_dc=" in read("https://open.spotify.com"))
        // A store that keeps them says so, and everything goes after all.
        assertFalse(forgetByName({ "SID=made-up" }) { _, _ -> tries++ })
        assertTrue(tries > 0)
    }

    // B3: the story's music took no audio focus and went on off the screen.
    @Test fun theStorysMusicIsMusicAndStopsOffTheScreen() {
        val audio = StoryAudio(app, c)
        try {
            assertEquals(C.USAGE_MEDIA, audio.player.audioAttributes.usage)
            audio.player.play()
            audio.onScreen(false)
            assertFalse(audio.player.playWhenReady)
            audio.onScreen(true)
            assertTrue(audio.player.playWhenReady)
        } finally {
            audio.player.release()
        }
    }

    // B5: right to left the bars ran the other way from their labels.
    @Test fun rightToLeftTheFirstBarIsOnTheRight() {
        val zone = ZoneId.systemDefault()
        fun at(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
        val buckets = ReplayBuckets.edges(at(LocalDate.of(2026, 11, 2)), at(LocalDate.of(2026, 11, 9)), ReplayBuckets.Unit.DAY, zone)
        val week = ReplayTimeline(ReplayBuckets.Unit.DAY, buckets, buckets.indices.map { if (it == 0) 600_000L else 0L }, at(LocalDate.of(2026, 11, 9)))
        compose.setContent {
            PrismTheme(AppSettings(themeMode = ThemeMode.LIGHT), artworkColor = null) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Box(Modifier.testTag("chart").background(Color.White)) { TimelineChart(week, Modifier.width(300.dp).height(200.dp)) }
                }
            }
        }
        compose.waitForIdle()
        val pixels = compose.onNodeWithTag("chart").captureToImage().toPixelMap()
        // Only the one bar is full height, so near the top nothing else is drawn.
        val y = pixels.height / 10
        val bar = (0 until pixels.width).filter { pixels[it, y].toArgb() != Color.White.toArgb() }
        assertTrue("a bar is drawn", bar.isNotEmpty())
        assertTrue("on the right", bar.first() > pixels.width / 2)
    }

    // B6: "1,25x" came out as "1,x" where the decimal mark is a comma.
    @Test fun speedsReadRightWithACommaForTheDecimalMark() {
        val was = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            assertEquals("1×", speedText(1f))
            assertEquals("1,25×", speedText(1.25f))
        } finally {
            java.util.Locale.setDefault(was)
        }
    }

    // B7: "Keep a copy" signed out even when playlists couldn't be read.
    @Test fun aCopyThatMissedSomethingIsNotKept() {
        assertFalse(keptAll(null))
        assertFalse(keptAll(PrismAccount.Brought(1, 0, 0, failed = 1)))
        assertTrue(keptAll(PrismAccount.Brought(2, 1, 0, failed = 0)))
    }

    // B8: the story's 5 s limit on the artist's page didn't hold while the request hung.
    @Test fun aHangingArtistPageDoesNotHoldTheStory() = runBlocking {
        c.db.songs().upsert(Song("aaaaaaaaaaa", "Made up", listOf(ArtistRef("Somebody", "UCmadeup")), durationSec = 200).toEntity())
        c.db.plays().insert(PlayEventEntity(songId = "aaaaaaaaaaa", timestamp = System.currentTimeMillis() - 1_000, playedMs = 180_000))
        hangMs = 30_000
        val t0 = System.nanoTime()
        val story = loadReplayStory(c, Period.ALL)
        val took = (System.nanoTime() - t0) / 1_000_000
        assertEquals("Somebody", story.artists.first().artistName)
        assertTrue("took $took ms", took < 20_000)
    }

    // B9: "Try again" after a failed search did nothing.
    @Test fun tryAgainSearchesAgain() {
        // Online, or the search looks on the phone only.
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        val container = c
        compose.setContent {
            PrismTheme(AppSettings(), artworkColor = null) {
                val nav = rememberNavController()
                CompositionLocalProvider(LocalContainer provides container, LocalNavigator provides remember(nav) { Navigator(nav, {}) }) {
                    SearchScreen(bottomPadding = 0.dp)
                }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("made up song")
        compose.waitForIdle()
        compose.onNodeWithText(tr(R.string.search_for, "made up song")).performClick()
        val again = tr(R.string.try_again)
        compose.waitUntil(20_000) { compose.onAllNodesWithText(again).fetchSemanticsNodes().isNotEmpty() }
        fun searches() = synchronized(asked) { asked.count { "/search?" in it } }
        val before = searches()
        compose.onNodeWithText(again).performClick()
        compose.waitUntil(20_000) { searches() > before }
    }

    // B11: "Refresh now" said done when nothing was read.
    @Test fun aSpotifyRefreshThatDidNotHappenSaysSo() = runBlocking {
        assertFalse(c.spotify.refreshPlaylistsNow().await())
    }

    // B14: seven days with the 25-hour one were "the 8 days before".
    @Test fun daysAreCountedByTheCalendar() {
        val zone = ZoneId.of("Europe/London")
        fun at(d: LocalDate) = d.atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals(1, daysCovered(at(LocalDate.of(2026, 10, 25)), at(LocalDate.of(2026, 10, 26)) - 1, zone))
        assertEquals(7, daysCovered(at(LocalDate.of(2026, 10, 22)), at(LocalDate.of(2026, 10, 29)) - 1, zone))
    }
}
