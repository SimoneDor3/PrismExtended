package desktop.ui.homelib

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.HomeShortcut
import desktop.data.EmptyMusicSource
import desktop.data.LibraryData
import desktop.data.MusicSource
import desktop.ui.chrome.LIKED_PLAYLIST_ID
import desktop.ui.components.InteractiveBar
import desktop.ui.homelib.HomeLibKit.song
import desktop.ui.screens.HomeScreen
import desktop.ui.screens.LibraryScreen
import desktop.ui.screens.PlaylistScreen
import desktop.ui.screens.SearchScreen
import desktop.ui.screens.rememberToday
import desktop.ui.settings.HslPick
import desktop.ui.state.Route
import desktop.ui.state.SearchSections
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.LocalDate

/** The screens' review findings of 1.9.1, each as the listener met it. Made-up songs. */
class ReviewFixesUiTest {
    @get:Rule val rule = createComposeRule()

    private val songs = listOf(song(1, title = "Made-up jazz one"), song(2, title = "Made-up rock one"), song(3, title = "Made-up jazz two"))

    private fun page(list: List<Song>) = CollectionPage("pl1", CollectionKind.PLAYLIST, "Made-up list", "You", thumbnail = null, songs = list)

    @Test
    fun playFollowsThePickedGenre() {
        val played = mutableListOf<List<String>>()
        val listening = FakeListening(genres = mapOf("s1" to "jazz", "s2" to "rock", "s3" to "jazz"))
        rule.setContent {
            PrismDesktopTheme(darkTheme = false) {
                PlaylistScreen("pl1", "Made-up list", FakeSource(onPlaylist = { page(songs) }), onPlaySongs = { l, _ -> played += l.map { it.id } },
                    onNavigate = {}, listening = listening, initialGenre = "jazz")
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("playlist_play").performClick()
        assertEquals(listOf(listOf("s1", "s3")), played)
    }

    @Test
    fun aPlaylistReadAgainKeepsItsListOnScreen() {
        var version by mutableIntStateOf(0)
        val gate = CompletableDeferred<Unit>()
        var loads = 0
        val source = object : MusicSource by EmptyMusicSource {
            override suspend fun playlist(id: String): CollectionPage {
                if (++loads > 1) gate.await()
                return page(songs)
            }
        }
        rule.setContent {
            PrismDesktopTheme(darkTheme = false) {
                PlaylistScreen("pl1", "Made-up list", source, onPlaySongs = { _, _ -> }, onNavigate = {}, playlistsVersion = version)
            }
        }
        rule.waitForIdle()
        version = 1
        rule.waitForIdle()
        assertEquals(2, loads)
        rule.onNodeWithTag("playlist_track_s1").assertExists()
        rule.onNodeWithTag("playlist_loading").assertDoesNotExist()
        gate.complete(Unit)
    }

    @Test
    fun everyShortcutHasATileThatOpensItsPage() {
        val navigated = mutableListOf<Route>()
        val s = HomeLibKit.settings { copy(home = home.copy(shortcuts = HomeShortcut.entries.toList())) }
        rule.setContent {
            PrismDesktopTheme(settings = s, systemDark = false) {
                HomeScreen(
                    // With nothing at all to show, Home says so instead.
                    musicSource = FakeSource(shelves = listOf(com.prism.music.data.model.Shelf("Made-up shelf", items = listOf(com.prism.music.data.model.SongItem(songs.first()))))),
                    onPlaySongs = { _, _ -> }, onNavigate = { navigated += it },
                )
            }
        }
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("home_tile_LIKED", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        HomeShortcut.entries.forEach { rule.onNodeWithTag("home_tile_${it.name}", useUnmergedTree = true).assertExists() }
        rule.onNodeWithTag("home_tile_DOWNLOADS").performClick()
        assertEquals(Route.Downloads, navigated.last())
        rule.onNodeWithTag("home_tile_EQUALIZER").performClick()
        assertTrue(navigated.last() is Route.Settings)
    }

    @Test
    fun theLikedTileStillOpensLikedSongsWithTheSongsTabHidden() {
        val navigated = mutableListOf<Route>()
        val s = HomeLibKit.settings { copy(library = library.copy(hiddenTabs = setOf("SONGS"))) }
        rule.setContent {
            PrismDesktopTheme(settings = s, systemDark = false) {
                LibraryScreen(
                    isLoggedIn = true, musicSource = FakeSource(library = LibraryData(likedSongs = songs)), onPlaySongs = { _, _ -> },
                    onNavigate = { navigated += it }, onNewPlaylist = {}, listening = FakeListening(),
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("library_tile_liked").performClick()
        assertEquals(LIKED_PLAYLIST_ID, (navigated.last() as Route.PlaylistPage).id)
    }

    /** Typing asks once the typing pauses, not once a letter. */
    @Test
    fun searchWaitsForTheTypingToPause() {
        var query by mutableStateOf("m")
        val asked = mutableListOf<String>()
        val source = SearchSource { asked += it; SearchSections() }
        rule.mainClock.autoAdvance = false
        rule.setContent { PrismDesktopTheme { SearchScreen(query, source, onPlaySongs = { _, _ -> }) } }
        for (next in listOf("ma", "made")) {
            rule.mainClock.advanceTimeBy(100)
            query = next
        }
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals(listOf("made"), asked)
    }

    @Test
    fun todayMovesOnWhileThePageStaysOpen() {
        var day = LocalDate.of(2026, 1, 1)
        rule.mainClock.autoAdvance = false
        rule.setContent { Text(rememberToday { day }.toString(), Modifier.testTag("today")) }
        rule.onNodeWithTag("today").assertTextEquals("2026-01-01")
        day = day.plusDays(1)
        rule.mainClock.advanceTimeBy(61_000)
        rule.onNodeWithTag("today").assertTextEquals("2026-01-02")
    }

    /** Lightness all the way down and back keeps the hue: black says none. */
    @Test
    fun theColorSlidersStayWhereTheyWerePut() {
        val pick = HslPick(0xFF3366CC.toInt())
        pick.slide(360f, 1f, 0f)
        assertEquals(360f, pick.hsl[0], 0f)
        assertEquals(1f, pick.hsl[1], 0f)
        assertEquals(0xFF000000.toInt(), pick.argb)
    }

    @Test
    fun aSeekBarDragSeeksOnceOnRelease() {
        val sought = mutableListOf<Float>()
        rule.setContent { PrismDesktopTheme { InteractiveBar(0f, { sought += it }, Modifier.width(400.dp).testTag("bar"), onRelease = true) } }
        rule.onNodeWithTag("bar").performTouchInput {
            down(centerLeft)
            moveTo(center)
            moveTo(percentOffset(0.75f, 0.5f))
        }
        rule.waitForIdle()
        assertEquals(emptyList<Float>(), sought)
        rule.onNodeWithTag("bar").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(1, sought.size)
        assertEquals(0.75f, sought.single(), 0.02f)
    }
}
