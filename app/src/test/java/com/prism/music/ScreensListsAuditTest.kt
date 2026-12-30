package com.prism.music

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import androidx.navigation.compose.rememberNavController
import androidx.work.WorkManager
import com.prism.music.data.FavoriteArtist
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.MoodItem
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.EqSettings
import com.prism.music.download.DownloadInfo
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.AlbumKind
import com.prism.music.ui.screens.EqGraph
import com.prism.music.ui.screens.HeadphonePicker
import com.prism.music.ui.screens.PickArtistsScreen
import com.prism.music.ui.screens.albumKindInForce
import com.prism.music.ui.screens.dayBefore
import com.prism.music.ui.screens.rememberFromSongs
import com.prism.music.ui.screens.shownQueue
import com.prism.music.ui.screens.startingGenres
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import okhttp3.Interceptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.net.UnknownHostException
import java.util.Calendar
import java.util.TimeZone

/** 1.9.1's audit of Library, the artist picker, the equalizer and headphone correction. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h800dp", application = Application::class)
class ScreensListsAuditTest {
    @get:Rule(order = 0) val workManager = OwnWorkManager()
    @get:Rule(order = 1) val compose = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private val made = lazy {
        TestHooks.network = Interceptor { throw UnknownHostException("offline (test)") }
        AppContainer(app)
    }
    private val c by made

    @After fun close() { TestHooks.network = null; made.closeAfterTest() }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) = compose.setContent {
        val settings = AppSettings()
        PrismTheme(settings, artworkColor = null) {
            val nav = rememberNavController()
            CompositionLocalProvider(
                LocalContainer provides c, LocalAppSettings provides settings,
                LocalNavigator provides androidx.compose.runtime.remember(nav) { Navigator(nav, {}) },
                content = content,
            )
        }
    }

    @Test fun aCorrectionThatDidNotComeLeavesTheListUsable() {
        File(app.filesDir, "autoeq").apply { mkdirs() }.resolve("INDEX.md")
            .writeText("- [Sony WH-1000XM4](./oratory1990/over-ear/Sony%20WH-1000XM4) by oratory1990\n")
        var picks = 0
        show { HeadphonePicker("Sony", onDismiss = {}) { _, failed -> picks++; failed() } }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("Sony WH-1000XM4")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Sony WH-1000XM4").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Sony WH-1000XM4").performClick()
        compose.waitForIdle()
        assertEquals("the row can be tapped again", 2, picks)
    }

    @Test fun theEqualizerRunsLeftToRightInRightToLeftLanguages() {
        val moved = mutableListOf<Int>()
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                EqGraph(EqSettings(), Modifier.size(360.dp, 240.dp).testTag("graph")) { band, _ -> moved += band }
            }
        }
        compose.onNodeWithTag("graph").performTouchInput {
            down(Offset(width * 0.05f, height * 0.8f))
            moveTo(Offset(width * 0.05f, height * 0.5f))
            moveTo(Offset(width * 0.05f, height * 0.2f))
            up()
        }
        compose.waitForIdle()
        assertTrue("dragged: $moved", moved.isNotEmpty())
        assertEquals("the left edge is the lowest band", setOf(0), moved.toSet())
    }

    @Test fun aStoredAlbumFilterDoesNotHideEverythingWhenThereAreNoChips() {
        assertEquals(AlbumKind.ALL, albumKindInForce(AlbumKind.SINGLES, setOf(true)))
        assertEquals(AlbumKind.ALL, albumKindInForce(AlbumKind.ALBUMS, emptySet()))
        assertEquals(AlbumKind.SINGLES, albumKindInForce(AlbumKind.SINGLES, setOf(true, false)))
    }

    @Test fun thereAreStartingGenresInAnyLanguage() {
        fun genre(title: String) = MoodItem("FEmusic_moods_and_genres_category", title, title, 0)
        val german = listOf("Schlager", "Klassik", "Jazz", "Metal").map(::genre)
        assertEquals(german.take(3), startingGenres(german))
        val english = listOf("Jazz", "Pop", "Rock").map(::genre)
        assertEquals(english.drop(1), startingGenres(english))
    }

    @Test fun aPlaylistThatDidNotComeStopsSpinningAndIsReadAgainBackOnline() {
        var online by mutableStateOf(false)
        var loaded: Map<String, List<Song>> = emptyMap()
        val song = Song("aaaaaaaaaaa", "One", listOf(ArtistRef("Somebody")))
        compose.setContent {
            loaded = rememberFromSongs(listOf("PL1"), online) { if (online) listOf(song) else null }
        }
        compose.waitForIdle()
        assertEquals("a failed read is done, not loading", mapOf("PL1" to emptyList<Song>()), loaded)
        online = true
        compose.waitForIdle()
        assertEquals(mapOf("PL1" to listOf(song)), loaded)
    }

    @Test fun theDownloadsCardListsOnlyAScreenfulMovingOnesFirst() {
        fun info(i: Int, state: Int) = DownloadInfo(Song("s$i", "Song $i", emptyList()), state, 0f, 0L)
        val active = (1..50).map { info(it, androidx.media3.exoplayer.offline.Download.STATE_QUEUED) } +
            info(51, androidx.media3.exoplayer.offline.Download.STATE_DOWNLOADING)
        val shown = shownQueue(active)
        assertEquals(20, shown.size)
        assertEquals("s51", shown.first().song?.id)
    }

    @Test fun yesterdayIsTheDayBeforeAcrossAClockChange() {
        val was = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            fun midnight(month: Int, day: Int) = Calendar.getInstance().apply { clear(); set(2026, month, day) }.timeInMillis
            // Clocks went forward on 8 March: that day had 23 hours, so 24 hours back from the 9th is the 7th.
            assertEquals(midnight(Calendar.MARCH, 8), dayBefore(midnight(Calendar.MARCH, 9)))
            assertEquals(midnight(Calendar.NOVEMBER, 1), dayBefore(midnight(Calendar.NOVEMBER, 2)))
        } finally {
            TimeZone.setDefault(was)
        }
    }

    @Test fun backFromTheArtistPickerKeepsThePicksLikeDone() {
        c.artistPrefs.setFavorite(FavoriteArtist("UC1", "Daft Punk"), true)
        var done = false
        show { PickArtistsScreen(onboarding = false, bottomPadding = 0.dp) { done = true } }
        compose.waitForIdle()
        compose.onNodeWithText("Daft Punk").performClick()
        compose.waitForIdle()
        compose.onNode(hasContentDescription(tr(R.string.back))).performClick()
        compose.waitForIdle()
        assertTrue(done)
        val work = WorkManager.getInstance(app).getWorkInfosForUniqueWork("release_radar_now").get()
        assertEquals("Release Radar is asked to look again", 1, work.size)
    }

    @Test fun theArtistPickerSaysItIsOffline() {
        c.network.setOfflineMode(true)
        show { PickArtistsScreen(onboarding = false, bottomPadding = 0.dp) {} }
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText(tr(R.string.you_re_offline_check_your_connection))).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
