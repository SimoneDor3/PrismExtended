package desktop.ui.homelib

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LibraryView
import desktop.data.LibraryData
import desktop.data.Played
import desktop.ui.homelib.HomeLibKit.song
import desktop.ui.screens.LibraryScreen
import desktop.ui.screens.PlaylistScreen
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Big playlists and libraries (1.9.1, PC optimization): the pages make only what's on screen. They made every row and cover at once,
 * and 10,000 likes took half a minute of the processor's time.
 */
class BigPagesUiTest {
    @get:Rule val rule = createComposeRule()

    private val n = 10_000
    private val songs = (1..n).map { song(it) }

    /** How many things tagged [prefix]… there are: a list that makes only what's on screen has a few dozen. */
    private fun made(prefix: String) = rule.onAllNodes(
        SemanticsMatcher("tagged $prefix") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true }, useUnmergedTree = true,
    ).fetchSemanticsNodes().size

    private fun onlyWhatShows(prefix: String) = made(prefix).let { assertTrue("$prefix: only what's on screen is made, not $it", it in 1..100) }

    private fun playlist(s: AppSettings = AppSettings(), playing: String? = null, listening: FakeListening = FakeListening()) {
        val source = FakeSource(onPlaylist = { id -> CollectionPage(id, CollectionKind.PLAYLIST, "Made-up list", "You", thumbnail = null, songs = songs) })
        rule.setContent {
            PrismDesktopTheme(settings = s, systemDark = false) {
                PlaylistScreen("pl1", "Made-up list", source, onPlaySongs = { _, _ -> }, onNavigate = {}, playingId = playing, listening = listening)
            }
        }
        rule.waitForIdle()
    }

    private fun library(s: AppSettings, data: LibraryData = LibraryData(), listening: FakeListening = FakeListening()) {
        rule.setContent {
            PrismDesktopTheme(settings = s, systemDark = false) {
                LibraryScreen(isLoggedIn = true, musicSource = FakeSource(library = data), onPlaySongs = { _, _ -> }, onNavigate = {}, listening = listening)
            }
        }
        rule.waitForIdle()
    }

    @Test fun aPlaylistOfTenThousandMakesOnlyTheRowsOnScreen() {
        playlist()
        onlyWhatShows("playlist_track_")
        // The header, the chips' place, the songs.
        rule.onNodeWithTag("playlist_list").performScrollToIndex(n + 1); rule.waitForIdle()
        rule.onNodeWithTag("playlist_track_s$n").assertIsDisplayed()
        onlyWhatShows("playlist_track_")
    }

    @Test fun thePlayingSongIsFoundFromAboveAndBelow() {
        playlist(HomeLibKit.settings { copy(behavior = behavior.copy(locatePlaying = true)) }, playing = "s6000")
        rule.onNodeWithTag("playlist_locate").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("playlist_track_s6000").assertIsDisplayed()
        assertTrue("found: the button is gone", made("playlist_locate") == 0)
        rule.onNodeWithTag("playlist_list").performScrollToIndex(n + 1); rule.waitForIdle()
        rule.onNodeWithTag("playlist_locate").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("playlist_track_s6000").assertIsDisplayed()
    }

    @Test fun aPickedGenreStaysWhileScrolling() {
        val genres = songs.associate { it.id to if (it.id.drop(1).toInt() % 2 == 0) "Rock" else "Jazz" }
        playlist(listening = FakeListening(genres = genres))
        rule.onNodeWithTag("playlist_genre_Jazz").performClick(); rule.waitForIdle()
        // Far down (the chips are let go), and back.
        rule.onNodeWithTag("playlist_list").performScrollToIndex(n / 2 + 1); rule.waitForIdle()
        rule.onNodeWithTag("playlist_track_s${n - 1}").assertIsDisplayed()
        rule.onNodeWithTag("playlist_list").performScrollToIndex(0); rule.waitForIdle()
        rule.onNodeWithTag("playlist_genre_Jazz", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("playlist_track_s1").assertIsDisplayed()
        assertTrue("still only Jazz", made("playlist_track_s2") == 0)
    }

    @Test fun aLibraryOfThousandsMakesOnlyWhatShows() {
        val albums = (1..3_000).map { AlbumItem("alb$it", "Made-up album $it", "Album · 2026", null) }
        library(HomeLibKit.settings { copy(library = library.copy(view = LibraryView.GRID, startTab = "ALBUMS")) }, LibraryData(albums = albums))
        onlyWhatShows("library_albums_item_")
        rule.onNodeWithTag("library_albums_item_alb1").assertIsDisplayed()
    }

    @Test fun aLibraryListAndTheHistoryToo() {
        val albums = (1..3_000).map { AlbumItem("alb$it", "Made-up album $it", "Album · 2026", null) }
        library(
            HomeLibKit.settings { copy(library = library.copy(view = LibraryView.LIST, startTab = "ALBUMS")) }, LibraryData(albums = albums),
            FakeListening(plays = songs.take(5_000).mapIndexed { i, s -> Played(s, i.toLong(), 200) }),
        )
        onlyWhatShows("library_albums_item_")
        // Another tab starts at its top, wherever the last one was.
        rule.onNodeWithTag("library_albums").performScrollToIndex(2_000)
        rule.onNodeWithTag("library_tab_history").performClick(); rule.waitForIdle()
        onlyWhatShows("library_history_")
        rule.onNodeWithTag("library_history_0").assertIsDisplayed()
        // And back: where it was.
        rule.onNodeWithTag("library_tab_albums").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("library_albums_item_alb2001").assertIsDisplayed()
    }
}
