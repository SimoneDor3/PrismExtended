package com.prism.music

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.CollectionContent
import com.prism.music.ui.screens.CollectionType
import com.prism.music.ui.screens.LiveCollection
import com.prism.music.ui.screens.filterPlaylistSongs
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** I395 (#860): "Songs only" filter on playlists hides music videos, remembers its state, and offers to show everything when empty. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h2000dp", application = Application::class)
class PlaylistSongsOnlyTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @org.junit.After fun close() = made.closeAfterTest()

    // (The settings are kept on disk from one test to the next.)
    @org.junit.Before fun plain() {
        c.settings.setPlaylistSongsOnly(false)
        c.settings.setExplicitContent(com.prism.music.data.prefs.ExplicitContent.SHOW)
        val until = System.currentTimeMillis() + 5_000
        while (c.settings.current.behavior.playlistSongsOnly || c.settings.current.behavior.explicitContent != com.prism.music.data.prefs.ExplicitContent.SHOW) {
            assertTrue("settings put back", System.currentTimeMillis() < until)
            Thread.sleep(10)
        }
    }

    private val song1 = Song("s1", "First Song", listOf(ArtistRef("Artist")), durationSec = 200)
    private val song2 = Song("s2", "Second Song", listOf(ArtistRef("Artist")), durationSec = 210)
    private val video1 = Song("v1", "Music Video One", listOf(ArtistRef("Artist")), durationSec = 220, isVideo = true)
    private val video2 = Song("v2", "Music Video Two", listOf(ArtistRef("Artist")), durationSec = 230, isVideo = true)

    @Test fun filterHidesVideosOnlyWhenEnabled() {
        val all = listOf(song1, video1, song2, video2)
        assertEquals(all, filterPlaylistSongs(all, songsOnly = false))
        assertEquals(listOf(song1, song2), filterPlaylistSongs(all, songsOnly = true))
        assertEquals(emptyList<Song>(), filterPlaylistSongs(listOf(video1, video2), songsOnly = true))
        assertFalse("off by default", AppSettings().behavior.playlistSongsOnly)
    }

    @Test fun playlistMenuTogglesSongsOnlyAndKeepsUnderlyingPlaylistIntact() {
        val page = CollectionPage("PLtest", CollectionKind.PLAYLIST, "Mix", "", thumbnail = null, songs = listOf(song1, video1, song2), owned = true, secondSubtitle = "3 songs")
        val live = LiveCollection(page, c.scope, null)
        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            val s by c.settings.flow.collectAsState(AppSettings())
            PrismTheme(s, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                    CollectionContent(CollectionType.PLAYLIST, live, null, bottomPadding = 0.dp) {}
                }
            }
        }
        compose.waitForIdle()
        // Off by default: songs and videos both show.
        compose.onNodeWithText("First Song").assertExists()
        compose.onNodeWithText("Music Video One").assertExists()
        compose.onNodeWithText("Second Song").assertExists()

        // Turn on "Songs only" from the sort/filter menu.
        compose.onNodeWithTag("collectionSortButton").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("songsOnlyMenu").performClick()
        compose.waitUntil(5_000) { c.settings.current.behavior.playlistSongsOnly }
        compose.waitForIdle()

        compose.onNodeWithText("First Song").assertExists()
        compose.onNodeWithText("Second Song").assertExists()
        compose.onNodeWithText("Music Video One").assertDoesNotExist()
        // The header and the offline line count what's shown.
        assertTrue(compose.onAllNodesWithText("2 songs", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("3 songs", substring = true).fetchSemanticsNodes().isEmpty())
        // Nothing is removed from the playlist itself.
        assertEquals(3, live.songs.value.size)
        assertTrue(live.songs.value.any { it.id == "v1" })
    }

    /** The header's number is the songs "Songs only" shows, and a list emptied by something else doesn't blame the videos. */
    @Test fun numbersAndTheEmptyMessageGoByWhatIsShown() {
        c.settings.setPlaylistSongsOnly(true)
        c.settings.setExplicitContent(com.prism.music.data.prefs.ExplicitContent.HIDE)
        val page = CollectionPage("PLmix", CollectionKind.PLAYLIST, "Mix", "", thumbnail = null, songs = listOf(song1.copy(explicit = true), video1))
        val live = LiveCollection(page, c.scope, null)
        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            val s by c.settings.flow.collectAsState(AppSettings())
            PrismTheme(s, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                    CollectionContent(CollectionType.PLAYLIST, live, null, bottomPadding = 0.dp) {}
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("First Song").fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithText("Music Video One").fetchSemanticsNodes().isEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("songsOnlyShowAll").assertDoesNotExist()
    }

    @Test fun videoOnlyPlaylistShowsPlainEmptyMessageAndShowEverythingButton() {
        c.settings.setPlaylistSongsOnly(true)
        val page = CollectionPage("PLvids", CollectionKind.PLAYLIST, "Videos", "", thumbnail = null, songs = listOf(video1, video2))
        val live = LiveCollection(page, c.scope, null)
        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            val s by c.settings.flow.collectAsState(AppSettings())
            PrismTheme(s, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                    CollectionContent(CollectionType.PLAYLIST, live, null, bottomPadding = 0.dp) {}
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Show everything").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("No songs here").assertExists()
        compose.onNodeWithText("Music Video One").assertDoesNotExist()

        compose.onNodeWithTag("songsOnlyShowAll").performClick()
        compose.waitUntil(5_000) { !c.settings.current.behavior.playlistSongsOnly }
        compose.waitForIdle()

        compose.onNodeWithText("Music Video One").assertExists()
        compose.onNodeWithText("Music Video Two").assertExists()
    }
}
