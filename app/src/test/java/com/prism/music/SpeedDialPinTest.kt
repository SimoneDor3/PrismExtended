package com.prism.music

import android.app.Application
import com.prism.music.data.LibraryRepository
import com.prism.music.data.SpeedDialPin
import com.prism.music.data.currentSpeedDialPins
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.ui.screens.speedDialMaxTiles
import com.prism.music.ui.screens.speedDialTiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** I399: pinning songs, albums, artists and playlists to Speed dial. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SpeedDialPinTest {
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @org.junit.After fun close() = made.closeAfterTest()

    private fun album(id: String) = AlbumItem(id, "Album $id", "Artist", "https://example.invalid/$id.jpg", playlistId = "OLAK_$id")
    private val youtube: List<BrowseItem> = (1..9).map { album("y$it") }
    private val mine: List<BrowseItem> = (1..9).map { album("m$it") }

    @Test fun pinnedTilesLeadInOrderPinnedAlsoWithYoutubeOnly() {
        val song = Song("s1", "Pinned Song", listOf(ArtistRef("Band", "UC1")), thumbnail = "https://example.invalid/s1.jpg", durationSec = 180)
        val artist = ArtistItem("UC2", "Pinned Artist", "Artist", "https://example.invalid/ar.jpg")
        val playlist = PlaylistItem("PL1", "Pinned Playlist", "Playlist", "https://example.invalid/pl.jpg")
        val alb = album("y5")

        val max = speedDialMaxTiles(3)
        assertTrue(c.library.pinToSpeedDial(SpeedDialPin.fromSong(song), max))
        assertTrue(c.library.pinToSpeedDial(SpeedDialPin.from(artist)!!, max))
        assertTrue(c.library.pinToSpeedDial(SpeedDialPin.from(playlist)!!, max))
        assertTrue(c.library.pinToSpeedDial(SpeedDialPin.from(alb)!!, max))

        val pinned = c.library.speedDialPinned.value.map { it.toBrowseItem() }
        // Default mode: pinned tiles come first, in the exact order pinned, and y5 is not duplicated.
        val tiles = speedDialTiles(youtube, mine, emptyList(), youtubeOnly = false, pinned = pinned)
        assertEquals(listOf("s1", "UC2", "PL1", "y5"), tiles.take(4).map { it.id })
        assertEquals(1, tiles.count { it.id == "y5" })

        // With "YouTube Music's only" on: pinned tiles still lead.
        val ytOnly = speedDialTiles(youtube, mine, emptyList(), youtubeOnly = true, pinned = pinned)
        assertEquals(listOf("s1", "UC2", "PL1", "y5"), ytOnly.take(4).map { it.id })
        assertEquals(1, ytOnly.count { it.id == "y5" })

        // With "Your plays first" on: pinned tiles still lead.
        val yours = speedDialTiles(youtube, mine, emptyList(), youtubeOnly = false, yoursFirst = true, pinned = pinned)
        assertEquals(listOf("s1", "UC2", "PL1", "y5"), yours.take(4).map { it.id })
    }

    @Test fun removedTilePinnedAgainShowsAndSurvivesReloadAndOffline() {
        val alb = album("y3")
        c.library.removeFromSpeedDial("y3")
        assertTrue("y3" in c.library.speedDialRemoved.value)

        // Pinning a previously removed tile brings it back.
        assertTrue(c.library.pinToSpeedDial(SpeedDialPin.from(alb)!!, speedDialMaxTiles(3)))
        assertFalse("y3" in c.library.speedDialRemoved.value)

        // Reloading LibraryRepository restores the pin with everything needed to draw and open it offline.
        val reloaded = LibraryRepository(c)
        assertEquals(1, reloaded.speedDialPinned.value.size)
        val restored = reloaded.speedDialPinned.value.first().toBrowseItem() as AlbumItem
        assertEquals("y3", restored.id)
        assertEquals("Album y3", restored.title)
        assertEquals("https://example.invalid/y3.jpg", restored.thumbnail)
        assertEquals("OLAK_y3", restored.playlistId)

        // With no connection (empty youtube, mine, more): pinned tile still shows.
        val offline = speedDialTiles(emptyList(), emptyList(), emptyList(), youtubeOnly = false, pinned = listOf(restored))
        assertEquals(listOf("y3"), offline.map { it.id })

        // Removed, it's gone for good, also where YouTube or the most played would bring it in.
        reloaded.removeFromSpeedDial("y3")
        assertTrue(reloaded.speedDialPinned.value.isEmpty())
        val after = speedDialTiles(youtube, listOf(alb), listOf(alb), youtubeOnly = false, removed = reloaded.speedDialRemoved.value)
        assertFalse("y3" in after.map { it.id })
    }

    @Test fun podcastEpisodesAreNotPinned() {
        val episode = Song("e1", "Episode", listOf(ArtistRef("Show")), isEpisode = true)
        assertEquals(null, SpeedDialPin.from(SongItem(episode)))
        assertEquals("s1", SpeedDialPin.from(SongItem(Song("s1", "Song")))?.id)
    }

    @Test fun aPinnedPlaylistFollowsItsNameAndGoesWithIt() {
        val max = speedDialMaxTiles(3)
        val mineId = c.prismLibrary.create("Road trip")
        c.library.pinToSpeedDial(SpeedDialPin.from(c.prismLibrary.list(mineId)!!.item())!!, max)
        c.library.pinToSpeedDial(SpeedDialPin.from(PlaylistItem("VLPL1", "Old name", "Playlist", "https://example.invalid/old.jpg"))!!, max)
        c.library.pinToSpeedDial(SpeedDialPin.from(PlaylistItem("VLPL2", "Someone's", "Playlist", null))!!, max)

        // Renamed: the tiles go by the names now; one that's not in the library keeps what was pinned.
        c.prismLibrary.rename(mineId, "Summer", "")
        val youtube = listOf(PlaylistItem("PL1", "New name", "", "https://example.invalid/new.jpg"))
        fun shown() = currentSpeedDialPins(c.library.speedDialPinned.value, youtube, c.prismLibrary.lists.value)
        assertEquals(listOf("Summer", "New name", "Someone's"), shown().map { it.title })
        assertEquals("https://example.invalid/new.jpg", shown()[1].thumbnail)
        assertEquals("Playlist", shown()[1].subtitle)
        assertEquals("VLPL1", shown()[1].id)

        // Gone from the list without the phone deleting it (another device did): no tile.
        assertEquals(listOf("VLPL1", "VLPL2"), currentSpeedDialPins(c.library.speedDialPinned.value, youtube, emptyList()).map { it.id })

        // Deleted: unpinned, and nothing is kept away for good.
        c.prismLibrary.delete(mineId)
        assertEquals(listOf("VLPL1", "VLPL2"), c.library.speedDialPinned.value.map { it.id })
        c.prismLibrary.createFolder("Weekend", "PL1")
        c.library.playlistDeleted("VLPL1")
        assertTrue("out of its folder too", c.prismLibrary.folders.value.single().playlists.isEmpty())
        assertEquals(listOf("VLPL2"), LibraryRepository(c).speedDialPinned.value.map { it.id })
        assertTrue(c.library.speedDialRemoved.value.isEmpty())
    }

    @Test fun respectsMaxTilesLimit() {
        val max = speedDialMaxTiles(3)
        assertEquals(27, max)
        assertEquals(45, speedDialMaxTiles(5))
        assertEquals(54, speedDialMaxTiles(6))
        for (i in 1..max) {
            assertTrue("pin $i should succeed", c.library.pinToSpeedDial(SpeedDialPin.from(album("p$i"))!!, max))
        }
        c.library.removeFromSpeedDial("overflow")
        assertFalse("pin past maxTiles should be refused", c.library.pinToSpeedDial(SpeedDialPin.from(album("overflow"))!!, max))
        assertEquals(max, c.library.speedDialPinned.value.size)
        assertTrue("refused, a tile removed before stays away", "overflow" in c.library.speedDialRemoved.value)
    }
}
