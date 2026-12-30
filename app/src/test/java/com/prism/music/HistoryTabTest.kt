package com.prism.music

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import androidx.compose.ui.unit.dp
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.db.toEntity
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.LibraryScreen
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Library → History (#469): a search through the whole of this phone's history (not only the 300 plays shown first),
 * and taking one play out of it, with Undo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h800dp", application = Application::class)
class HistoryTabTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @org.junit.Before fun setUpBind() {
        val app = RuntimeEnvironment.getApplication()
        org.robolectric.Shadows.shadowOf(app).setComponentNameAndServiceForBindService(
            android.content.ComponentName(app, com.prism.music.playback.PlaybackService::class.java),
            android.os.Binder(),
        )
    }

    @org.junit.After fun close() {
        // The shuffle's queue is still on its way to the player: its answer came in the next test, before that one was set up.
        repeat(10) { org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
        made.closeAfterTest()
    }

    private val now = System.currentTimeMillis()
    private val filler = Song("fill", "Filler tune", listOf(ArtistRef("Someone")), album = AlbumRef("Padding"), durationSec = 200)
    private val halo = Song("halo", "Halo", listOf(ArtistRef("Beyoncé")), album = AlbumRef("I Am... Sasha Fierce"), durationSec = 260)

    /** 340 plays of a filler song, and before them (beyond the first 300 shown) [haloPlays] of Halo. */
    private fun seed(haloPlays: Int = 3) = runBlocking {
        c.db.songs().upsertAll(listOf(filler.toEntity(), halo.toEntity()))
        repeat(haloPlays) { c.db.plays().insert(PlayEventEntity(songId = halo.id, timestamp = now - 3_600_000L * (400 + it * 30), playedMs = 200_000, source = "LIBRARY")) }
        repeat(340) { c.db.plays().insert(PlayEventEntity(songId = filler.id, timestamp = now - 60_000L * (it + 1), playedMs = 120_000)) }
    }

    private fun show() {
        val s = AppSettings().let { it.copy(library = it.library.copy(startTab = "HISTORY")) }
        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            PrismTheme(s, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) { LibraryScreen(bottomPadding = 0.dp) }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Filler tune").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun typingFiltersTheWholeHistory() {
        seed()
        show()
        // Not among the 300 plays shown first.
        compose.waitForIdle()
        assert(compose.onAllNodesWithText("Halo").fetchSemanticsNodes().isEmpty())
        // Without capitals or the accent, by the artist.
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("BEYONCE")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Halo").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Filler tune").fetchSemanticsNodes().isEmpty() }
    }

    /** Halo and Jóga by turns, Halo last: no two plays in a row fold into one. */
    private fun seedTurns() = runBlocking {
        val joga = Song("joga", "Jóga", listOf(ArtistRef("Björk")), durationSec = 300)
        c.db.songs().upsertAll(listOf(halo.toEntity(), joga.toEntity()))
        for (i in 9 downTo 0) c.db.plays().insert(PlayEventEntity(songId = if (i % 2 == 0) halo.id else joga.id, timestamp = now - 60_000L * (i + 1), playedMs = 120_000))
    }

    private fun events() = runBlocking { c.db.plays().events(0, Long.MAX_VALUE) }

    private fun showTurns() {
        val s = AppSettings().let { it.copy(library = it.library.copy(startTab = "HISTORY")) }
        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            PrismTheme(s, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) { LibraryScreen(bottomPadding = 0.dp) }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Halo").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun theRowsMenuOffersRemoveFromHistory() {
        seedTurns()
        showTurns()
        compose.onAllNodesWithContentDescription("More")[0].performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Remove from history").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun removingAPlayShowsUndoAndUndoPutsItBack() {
        seedTurns()
        showTurns()
        val before = events()
        val latest = before.maxBy { it.timestamp }
        compose.onAllNodesWithContentDescription("More")[0].performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Remove from history").fetchSemanticsNodes().isNotEmpty() }
        // Low in the sheet, which is a window of its own (a touch there doesn't reach it under Robolectric): its click action.
        compose.onAllNodesWithText("Remove from history")[0].performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        // That play only: the song's other plays stay.
        compose.waitUntil(5_000) { events().size == before.size - 1 }
        assertEquals(before - latest, events())
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Undo")[0].performClick()
        compose.waitUntil(5_000) { events().size == before.size }
        assertEquals("the same rows back", before, events())
    }

    /** u/JaguarOld648 (1.8.8.5): History can be shuffled, from a button beside its search. */
    @Test fun historyShuffles() {
        seedTurns()
        showTurns()
        compose.onNode(androidx.compose.ui.test.hasTestTag("historyShuffle")).performClick()
        compose.waitUntil(5_000) { c.queue.source.value?.title == "History" }
    }

    /** I437 (#678): History Shuffle reads the whole history from the DB, not only the 300 rows loaded on screen. */
    @Test fun historyShuffleIncludesPlaysBeyond300Rows() {
        seed()
        show()
        // Halo is older than the 340 filler plays, so it is not among the 300 rows shown on screen.
        assert(compose.onAllNodesWithText("Halo").fetchSemanticsNodes().isEmpty())
        compose.onNode(androidx.compose.ui.test.hasTestTag("historyShuffle")).performClick()
        compose.waitUntil(5_000) { c.queue.source.value.title == "History" }
        val exo = androidx.media3.exoplayer.ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            c.player.attachForTest(exo)
            val queuedIds = (0 until exo.mediaItemCount).map { exo.getMediaItemAt(it).mediaId }.toSet()
            assertEquals("both recent and older (>300) songs are shuffled", setOf(filler.id, halo.id), queuedIds)
        } finally {
            c.player.detach()
            exo.release()
        }
    }

    /** I437 (#678): History Shuffle with a search active shuffles all matching songs beyond 300 rows. */
    @Test fun historyShuffleWithSearchIncludesAllMatchingBeyond300Rows() {
        runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            val matching = (0 until 320).map { i -> Song("m$i", "Alpha $i", listOf(ArtistRef("Alpha Artist")), durationSec = 200) }
            c.db.songs().upsertAll((matching + filler).map { it.toEntity() })
            c.db.runInTransaction {
                runBlocking {
                    matching.forEachIndexed { i, s -> c.db.plays().insert(PlayEventEntity(songId = s.id, timestamp = now - 60_000L * (i + 1), playedMs = 120_000)) }
                    c.db.plays().insert(PlayEventEntity(songId = filler.id, timestamp = now, playedMs = 120_000))
                }
            }
        }
        show()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("alpha")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Alpha 0").fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(androidx.compose.ui.test.hasTestTag("historyShuffle")).performClick()
        compose.waitUntil(5_000) { c.queue.source.value.title == "History" }
        val exo = androidx.media3.exoplayer.ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            c.player.attachForTest(exo)
            val queuedIds = (0 until exo.mediaItemCount).map { exo.getMediaItemAt(it).mediaId }.toSet()
            assertEquals("all 320 matching songs are shuffled", 320, queuedIds.size)
            assert("m319" in queuedIds)
            assert(filler.id !in queuedIds)
        } finally {
            c.player.detach()
            exo.release()
        }
    }

    @Test fun nothingFoundSaysWhatWasTyped() {
        seed()
        show()
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("zzqx")
        compose.waitUntil(10_000) { compose.onAllNodes(hasText("zzqx", substring = true)).fetchSemanticsNodes().size >= 2 }
    }

    /** I435 (#882): "Remove all plays of this song" removes every play of that song (not just one row) with Undo. */
    @Test fun removingAllPlaysOfSongRemovesEveryPlayAndUndoRestoresAll() {
        seedTurns()
        showTurns()
        val before = events()
        val haloCount = before.count { it.songId == halo.id }
        assert(haloCount > 1)
        compose.onAllNodesWithContentDescription("More")[0].performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Remove all plays of this song").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Remove all plays of this song")[0].performScrollTo().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        compose.waitUntil(5_000) { events().none { it.songId == halo.id } }
        assertEquals(before.filter { it.songId != halo.id }, events())
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Undo")[0].performClick()
        compose.waitUntil(5_000) { events().size == before.size }
        assertEquals(before, events())
    }
}
