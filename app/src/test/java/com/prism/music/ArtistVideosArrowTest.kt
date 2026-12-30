package com.prism.music

import android.app.Application
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.Routes
import com.prism.music.ui.screens.shelfItems
import com.prism.music.ui.screens.shelfMoreRoute
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 1.9.1 I410 (#872 point 6): tapping the arrow on an artist's Videos shelf (whose `moreBrowseId` is a `VL...`
 * playlist id) must open the playlist screen, not an empty BrowseScreen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp", application = Application::class)
class ArtistVideosArrowTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @After fun close() = made.closeAfterTest()

    @Test fun videosCarouselShelfArrowRoutesVlIdToPlaylist() {
        val videosShelf = Shelf(
            title = "Video",
            items = listOf(
                SongItem(Song("v1", "Official Video", listOf(ArtistRef("Artist", "UCartist")), isVideo = true)),
            ),
            moreBrowseId = "VLOLAK5uy_videos",
        )
        lateinit var navController: NavHostController

        compose.setContent {
            navController = rememberNavController()
            val nav = Navigator(navController, openPlayer = {})
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                    NavHost(navController, startDestination = "host") {
                        composable("host") {
                            LazyColumn {
                                shelfItems(videosShelf, open = {})
                            }
                        }
                        composable("playlist/{id}") { Text("Playlist") }
                        composable("browse/{id}?params={params}&title={title}") { Text("Browse") }
                    }
                }
            }
        }

        compose.onNodeWithText("Video").performClick()
        compose.waitForIdle()

        val entry = navController.currentBackStackEntry
        assertEquals("VL... moreBrowseId must route to playlist", "playlist/{id}", entry?.destination?.route)
        assertEquals("VLOLAK5uy_videos", entry?.arguments?.getString("id"))
    }

    @Test fun shelfMoreRouteRoutesVlToPlaylistAndOthersToBrowse() {
        val videosShelf = Shelf(
            title = "Videos",
            items = listOf(SongItem(Song("v1", "Clip", isVideo = true))),
            moreBrowseId = "VLOLAK5uy_videos",
        )
        assertEquals(Routes.playlist("VLOLAK5uy_videos"), shelfMoreRoute(videosShelf))

        val albumsShelf = Shelf(
            title = "Albums",
            items = emptyList(),
            moreBrowseId = "MPADUCartist",
            moreParams = "ggMIegYIAhoCAQI%3D",
        )
        assertEquals(
            Routes.browse("MPADUCartist", "ggMIegYIAhoCAQI%3D", "Albums"),
            shelfMoreRoute(albumsShelf),
        )

        // #872: the artist page's own top songs, in a language that doesn't call them songs; a live list is never them.
        val live = Shelf("Live performances", items = listOf(SongItem(Song("l1", "Live"))))
        val brani = Shelf("Brani", items = listOf(SongItem(Song("s1", "Uno"))))
        fun sections(vararg shelves: Shelf) = com.prism.music.ui.screens.ArtistSections(com.prism.music.data.model.ArtistPage("UC", "Band", null, null, null, shelves.toList(), null, null))
        assertEquals(brani, sections(live, brani).topSongs)
        assertEquals("Top songs", sections(brani, Shelf("Top songs", items = brani.items)).topSongs?.title)
        assertNull(sections(live).topSongs)

        val noMoreShelf = Shelf(title = "Songs", items = emptyList(), moreBrowseId = null)
        assertNull(shelfMoreRoute(noMoreShelf))
    }
}
