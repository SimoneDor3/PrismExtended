package com.prism.music

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasText
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.db.GenreEntity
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
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #823: a playlist's genres are worked out once. Opened again, the chips show what was worked out (not another round of
 * lookups), until its songs change: then only the new ones are asked about.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w800dp-h2000dp-xhdpi")
class PlaylistGenresKeptTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container

    private fun song(i: Int) = Song("kept823-$i", "Song $i", listOf(ArtistRef("Kept Artist")), durationSec = 180)
    private val songs = (0 until 5).map(::song)

    /** What the database knows: each song's own genre, and nothing to ask iTunes or Deezer about the artist. */
    private fun stored(genres: Map<String, String>) = runBlocking {
        val dao = c.db.meta()
        genres.forEach { (id, g) -> dao.putGenre(GenreEntity("song3:$id", g, System.currentTimeMillis())) }
        dao.putGenre(GenreEntity("it1:kept artist", "", System.currentTimeMillis()))
        dao.putGenre(GenreEntity("artistx1:kept artist", "", System.currentTimeMillis()))
    }

    @Before fun setUp() {
        runBlocking { c.settings.editNow { it.clear() } }
        // Online: offline, a guessed genre is asked again next time.
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        org.robolectric.Shadows.shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        org.robolectric.Shadows.shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    @After fun tearDown() { runBlocking { c.settings.editNow { it.clear() } } }

    private fun shows(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun until(text: String) = compose.waitUntil(10_000) { shows(text) }

    @Test fun openingAgainShowsTheSameChipsUntilTheSongsChange() {
        stored(songs.mapIndexed { i, s -> s.id to if (i < 3) "Rock" else "Jazz" }.toMap())
        fun page(list: List<Song>) = LiveCollection(
            CollectionPage("PRkept823", CollectionKind.PLAYLIST, "Kept", "", thumbnail = null, songs = list, owned = true, playlistId = "PRkept823"), c.scope, null,
        )
        var live by mutableStateOf<LiveCollection?>(page(songs))
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                PrismTheme(AppSettings(), artworkColor = null) { live?.let { CollectionContent(CollectionType.PRISM, it, null, bottomPadding = 0.dp) {} } }
            }
        }
        val rock3 = "Rock · 3"
        val jazz2 = "Jazz · 2"
        until(rock3)
        until(jazz2)
        compose.waitForIdle()
        Thread.sleep(500) // the last of the first visit's lookups
        compose.waitForIdle()

        live = null
        compose.waitForIdle()
        // Anything worked out again would read this.
        stored(songs.associate { it.id to "Pop" })
        live = page(songs)
        compose.waitForIdle()
        check(shows(rock3) && shows(jazz2)) { "the kept chips show at once" }

        // A song added: it alone is asked about.
        live = null
        compose.waitForIdle()
        val more = songs + song(5)
        stored(mapOf(song(5).id to "Jazz"))
        live = page(more)
        until("Jazz · 3")
        check(shows(rock3))
    }

    /** A lookup nobody answered is only a guess: not kept as worked out, so the next visit asks again. */
    @Test fun aGuessIsNotKeptAsWorkedOut() = runBlocking {
        val dao = c.db.meta()
        fun by(id: String, artist: String) = Song(id, "A title", listOf(ArtistRef(artist)), durationSec = 180)
        val known = by("settled823-a", "Answered Artist"); val unasked = by("settled823-b", "Unasked Artist"); val guessed = by("settled823-c", "Unknown Artist")
        for (s in listOf(known, unasked)) dao.putGenre(GenreEntity("song3:${s.id}", "Rock", System.currentTimeMillis()))
        dao.putGenre(GenreEntity("it1:answered artist", "", System.currentTimeMillis()))
        dao.putGenre(GenreEntity("artistx1:answered artist", "", System.currentTimeMillis()))
        val all = listOf(known, unasked, guessed)
        org.junit.Assert.assertEquals(setOf(known.id), c.meta.settled(all))
        org.junit.Assert.assertEquals(setOf(known.id), c.meta.extrasSettled(all))
    }

    /** 1.9.1: the first, still empty frame of a page turned "Group by genre" off for good. */
    @Test fun anEmptyFirstFrameKeepsGroupByGenre() {
        c.library.setSort("playlist:PRempty:genre", "on")
        val live = LiveCollection(CollectionPage("PRempty", CollectionKind.PLAYLIST, "Empty", "", thumbnail = null, songs = emptyList(), owned = true, playlistId = "PRempty"), c.scope, null)
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                PrismTheme(AppSettings(), artworkColor = null) { CollectionContent(CollectionType.PRISM, live, null, bottomPadding = 0.dp) {} }
            }
        }
        compose.waitForIdle()
        org.junit.Assert.assertEquals("on", c.library.sortOf("playlist:PRempty:genre"))
        c.library.setSort("playlist:PRempty:genre", null)
    }

    /** 1.9.1: switching "Show genres" on showed no chips until the page was opened again. */
    @Test fun switchingGenresOnShowsTheChipsAtOnce() {
        stored(songs.associate { it.id to "Rock" })
        val live = LiveCollection(CollectionPage("PRswitch", CollectionKind.PLAYLIST, "Switch", "", thumbnail = null, songs = songs, owned = true, playlistId = "PRswitch"), c.scope, null)
        var settings by mutableStateOf(AppSettings().let { it.copy(behavior = it.behavior.copy(playlistGenres = false)) })
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                PrismTheme(settings, artworkColor = null) { CollectionContent(CollectionType.PRISM, live, null, bottomPadding = 0.dp) {} }
            }
        }
        compose.waitForIdle()
        settings = AppSettings()
        until("Rock · 5")
    }
}
