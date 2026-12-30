package desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.prism.music.data.innertube.ChartsPage
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.ArtistPage
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import desktop.data.LibraryData
import desktop.data.MusicSource
import desktop.ui.debug.FakePlayer
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.player.PlayerTestKit
import desktop.ui.state.DesktopNavigator
import desktop.ui.state.Route
import desktop.ui.state.SearchSections
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pictures of the pages at the least a window is, 900 × 600 dp (no window is shown; build/shots/window, or the folder
 * -Dprism.shots names): Home, Library, a long playlist, an artist, Search, Settings and the full player with the lyrics open
 * and closed, in the dark theme, for a person to look at. Nothing is drawn from the network.
 */
class WindowPagesShotsTest {
    private val out = File(System.getProperty("prism.shots") ?: "build/shots/window").apply { mkdirs() }
    private val dark = AppSettings().copy(themeMode = ThemeMode.DARK)

    private val songs = (1..450).map { i ->
        Song("w$i", "Made-up Song Number $i", listOf(ArtistRef("Made-up Artist ${i % 7}", "ar${i % 7}")), durationSec = 150 + i % 90)
    }

    private val source = object : MusicSource {
        override suspend fun home(forceRefresh: Boolean) = listOf(
            Shelf("Quick picks", items = songs.take(8).map { SongItem(it) }),
            Shelf("Albums for you", items = (1..6).map { AlbumItem("alb$it", "Made-up Album $it", "Album · Made-up Artist", null) }),
        )
        override suspend fun explore() = emptyList<Shelf>()
        override suspend fun moodsAndGenres() = emptyList<Shelf>()
        override suspend fun charts(country: String?) = ChartsPage(null, emptyList(), emptyList())
        override suspend fun browseMood(browseId: String, params: String?) = emptyList<Shelf>()
        override suspend fun album(id: String) = CollectionPage(id, CollectionKind.ALBUM, "Made-up Album", "Album · Made-up Artist", thumbnail = null, songs = songs.take(12))
        override suspend fun artist(id: String) = ArtistPage(
            id, "Made-up Artist", null, "A made-up artist, for a picture.", "1.2M subscribers",
            listOf(Shelf("Songs", items = songs.take(6).map { SongItem(it) }), Shelf("Albums", items = (1..5).map { AlbumItem("alb$it", "Made-up Album $it", "Album", null) })),
            null, null,
        )
        override suspend fun playlist(id: String) = CollectionPage(id, CollectionKind.PLAYLIST, "A long made-up playlist", "Playlist · ${songs.size} songs", thumbnail = null, songs = songs)
        override suspend fun library() = LibraryData(
            playlists = (1..6).map { PlaylistItem("pl$it", "Made-up Playlist $it", "Playlist", null) },
            albums = (1..4).map { AlbumItem("alb$it", "Made-up Album $it", "Album", null) },
            artists = (1..4).map { ArtistItem("ar$it", "Made-up Artist $it", "Artist", null) },
            likedSongs = songs.take(30),
        )
    }

    private val search = SearchSource {
        SearchSections(
            songs = songs.take(5), albums = (1..3).map { AlbumItem("alb$it", "Made-up Album $it", "Album · Made-up Artist", null) },
            artists = (1..3).map { ArtistItem("ar$it", "Made-up Artist $it", "Artist", null) }, playlists = listOf(PlaylistItem("pl1", "Made-up Playlist", "Playlist", null)),
        )
    }

    private fun shot(
        name: String, route: Route = Route.Home, fullPlayer: Boolean = false, lyricsOpen: Boolean = true, scrollNotches: Int = 0,
        w: Int = 900, h: Int = 600, light: Boolean = false,
    ) {
        desktop.ui.screens.PlayerPageMemory.lyricsOpen = lyricsOpen
        val base = if (light) dark.copy(themeMode = ThemeMode.LIGHT) else dark
        val settings = base.copy(behavior = base.behavior.copy(playerRemembersPage = true), reduceMotion = true)
        val player = FakePlayer.withDemoQueue().apply { play() }
        val scene = ImageComposeScene(w, h, Density(1f)) { Page(settings, player, route, fullPlayer) }
        try {
            var t = 0L
            var last: Image? = null
            while (t < 2_500) {
                // Scrolled down the page (the mouse wheel over its middle) to show what is below the top.
                if (t == 1_500L) if (scrollNotches > 0) scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Scroll, androidx.compose.ui.geometry.Offset(600f, 300f), scrollDelta = androidx.compose.ui.geometry.Offset(0f, scrollNotches.toFloat()))
                last?.close(); last = scene.render(t * 1_000_000L); Thread.sleep(15); t += 50
            }
            File(out, "$name.png").apply { writeBytes(last!!.encodeToData(EncodedImageFormat.PNG)!!.bytes); assertTrue(length() > 5_000) }
            last!!.close()
        } finally {
            scene.close()
            desktop.ui.screens.PlayerPageMemory.lyricsOpen = true
        }
    }

    @Composable
    private fun Page(settings: AppSettings, player: FakePlayer, route: Route, fullPlayer: Boolean) {
        androidx.compose.runtime.CompositionLocalProvider(desktop.ui.components.LocalDesktopImageLoader provides PlayerTestKit.imageLoader()) {
            PrismDesktopTheme(settings = settings, systemDark = settings.themeMode == ThemeMode.DARK) {
                PrismDesktopShell(
                    player = player, searchSource = search, musicSource = source, navigator = DesktopNavigator(route),
                    lyricsLoader = LyricsLoader { PlayerTestKit.lyrics }, initialFullPlayerOpen = fullPlayer, darkTheme = settings.themeMode == ThemeMode.DARK,
                    settingsContent = { page, onPage ->
                        desktop.ui.settings.SettingsScreen(
                            prefs = desktop.test.TestSettings.fresh(), page = desktop.ui.settings.SettingsPage.of(page) ?: desktop.ui.settings.SettingsPage.LOOKS,
                            onPage = { onPage(it.key) },
                        )
                    },
                )
            }
        }
    }

    /** The pages and the full player at each size a window can be, for a person to look at (640 × 520 is just over the least). */
    @Test fun picturesAtEachSize() {
        for ((w, h) in listOf(640 to 520, 768 to 600, 900 to 600, 1093 to 614)) {
            val n = "${w}x$h"
            shot("$n-home", Route.Home, w = w, h = h)
            shot("$n-library", Route.Library, w = w, h = h)
            shot("$n-playlist", Route.PlaylistPage("pl1", "A long made-up playlist"), scrollNotches = 14, w = w, h = h)
            if (w == 900) {
                // Far down the list: the rows numbered 3 digits (the row numbers stood on two lines before 1.9.1).
                shot("$n-playlist-400", Route.PlaylistPage("pl1", "A long made-up playlist"), scrollNotches = 1_700, w = w, h = h)
                shot("$n-artist", Route.Artist("ar1", "Made-up Artist"), scrollNotches = 8, w = w, h = h)
            }
            shot("$n-search", Route.Search("made"), w = w, h = h)
            shot("$n-settings", Route.Settings(), w = w, h = h)
            shot("$n-settings-player", Route.Settings("player"), w = w, h = h)
            shot("$n-player-lyrics", fullPlayer = true, lyricsOpen = true, w = w, h = h)
            shot("$n-player-no-lyrics", fullPlayer = true, lyricsOpen = false, w = w, h = h)
        }
        shot("player-1200x760", fullPlayer = true, lyricsOpen = true, w = 1200, h = 760)
        shot("player-light-1200x760", fullPlayer = true, lyricsOpen = true, w = 1200, h = 760, light = true)
        shot("player-light-900x600", fullPlayer = true, lyricsOpen = true, light = true)
    }
}
