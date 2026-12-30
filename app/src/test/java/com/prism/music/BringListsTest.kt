package com.prism.music

import com.prism.music.data.FavoriteArtist
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 1.9.1: the copy of a YouTube Music library kept in Prism (the account page, and signing out). A playlist YouTube
 * didn't give whole counts as one that couldn't be read and never shortens the copy from before; a copy cut short
 * remembers what it made, so the next one doesn't make it twice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class BringListsTest {
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c get() = made.value

    @After fun close() = made.closeAfterTest()

    private fun list(id: String, title: String) = PlaylistItem(id, title, "", null)
    private fun page(id: String, vararg songs: String) =
        CollectionPage(id, CollectionKind.PLAYLIST, id, "", thumbnail = null, songs = songs.map { Song(it, "Song $it") })
    private fun songs() = c.prismLibrary.lists.value.associate { l -> l.title to l.songs.map { it.id } }

    @Test fun aListNotGivenWholeCountsAsFailedAndNeverShortensItsCopy() = runBlocking {
        c.account.create("Sam")
        val gym = listOf(list("PL1", "Gym"))
        // The first time there's nothing to lose: what was read is kept, and said not to be all of it.
        assertEquals(0 to 1, c.account.copyLists(gym, emptySet()) { id, notAll -> notAll(); page(id, "a", "b") })
        assertEquals(mapOf("Gym" to listOf("a", "b")), songs())
        assertEquals(1 to 0, c.account.copyLists(gym, emptySet()) { id, _ -> page(id, "a", "b", "c") })
        assertEquals(mapOf("Gym" to listOf("a", "b", "c")), songs())
        // Stopped after the first page: the copy keeps its three.
        assertEquals(0 to 1, c.account.copyLists(gym, emptySet()) { id, notAll -> notAll(); page(id, "a") })
        assertEquals(mapOf("Gym" to listOf("a", "b", "c")), songs())
        // Not at the end either, but further than before: it grows.
        assertEquals(0 to 1, c.account.copyLists(gym, emptySet()) { id, notAll -> notAll(); page(id, "d", "a", "b", "c") })
        assertEquals(mapOf("Gym" to listOf("d", "a", "b", "c")), songs())
        // Whole and shorter: songs were taken off there.
        assertEquals(1 to 0, c.account.copyLists(gym, emptySet()) { id, _ -> page(id, "d") })
        assertEquals(mapOf("Gym" to listOf("d")), songs())
        assertEquals(0 to 1, c.account.copyLists(gym, emptySet()) { _, _ -> error("no connection") })
        assertEquals(mapOf("Gym" to listOf("d")), songs())
    }

    @Test fun aCopyCutShortIsntMadeTwice() = runBlocking {
        c.account.create("Sam")
        val both = listOf(list("PL1", "Gym"), list("PL2", "Calm"))
        val second = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            c.account.copyLists(both, emptySet()) { id, _ -> if (id == "PL2") { second.complete(Unit); awaitCancellation() } else page(id, "a") }
        }
        second.await()
        job.cancelAndJoin()
        assertEquals(setOf("PL1"), c.account.profile.value!!.brought.keys)
        assertEquals("not taken for finished", 0L, c.account.profile.value!!.broughtAt)
        assertEquals(2 to 0, c.account.copyLists(both, emptySet()) { id, _ -> page(id, "a") })
        assertEquals(mapOf("Gym" to listOf("a"), "Calm" to listOf("a")), songs())
        assertEquals(2, c.prismLibrary.lists.value.size)
    }

    @Test fun manyArtistsAreStarredInOneGo() {
        val prefs = c.artistPrefs
        prefs.setFavorite(FavoriteArtist("UC0", "First", null), true)
        prefs.star(listOf("1", "2", "3").map { FavoriteArtist("UC$it", "Artist $it", null) })
        assertEquals(listOf("UC3", "UC2", "UC1", "UC0"), prefs.favorites.value.map { it.id })
        assertTrue(prefs.favorites.value.all { it.at > 0 })
        prefs.reload()
        assertEquals(4, prefs.favorites.value.size)
    }
}
