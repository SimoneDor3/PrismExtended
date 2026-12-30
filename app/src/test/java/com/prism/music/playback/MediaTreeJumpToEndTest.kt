package com.prism.music.playback

import android.app.Application
import com.prism.music.AppContainer
import com.prism.music.closeAfterTest
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** I394 (#861 point 8): Android Auto "Jump to the end" on long lists (> 50 songs). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaTreeJumpToEndTest {
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @org.junit.After fun close() = made.closeAfterTest()

    private fun songs(n: Int): List<Song> = (1..n).map { i ->
        Song("s$i", "Song $i", listOf(ArtistRef("Artist")))
    }

    @Test fun shortListHasNoJumpToEndRow() = runBlocking {
        val listId = c.prismLibrary.create("Short", songs(50))
        val items = MediaTree(c).children(MediaTree.PRISM_LIST + listId)
        assertFalse(items.any { it.mediaId.startsWith(MediaTree.END) })
        // Shuffle + DJ + 50 songs
        assertEquals(52, items.size)
    }

    @Test fun longListHasJumpToEndOpeningReversedAndPlayingInRealOrder() = runBlocking {
        val list = songs(65)
        val listId = c.prismLibrary.create("Long", list)
        val folderId = MediaTree.PRISM_LIST + listId
        val tree = MediaTree(c)

        val items = tree.children(folderId)
        val jump = items.firstOrNull { it.mediaId == MediaTree.END + folderId }
        assertNotNull("long list should have a Jump to the end row", jump)
        assertEquals("Jump to the end", jump!!.mediaMetadata.title.toString())
        assertTrue(jump.mediaMetadata.isBrowsable == true)
        assertFalse(jump.mediaMetadata.isPlayable == true)
        // Jump row sits right at the top (after Shuffle and DJ).
        assertEquals(2, items.indexOf(jump))

        // Opening Jump to the end lists the songs from the last row up.
        val reversed = tree.children(jump.mediaId)
        assertEquals(list.asReversed().map { it.id }, reversed.map { it.mediaId })

        // Tapping a song from Jump to the end resolves to its real place in the forward list.
        val folder = tree.folderOf("s65")
        assertNotNull(folder)
        assertEquals(list.map { it.id }, folder!!.second.map { it.id })
        assertEquals(64, folder.second.indexOfFirst { it.id == "s65" })

        // Works even if Jump to the end is opened on a fresh tree before the parent folder.
        val fresh = MediaTree(c)
        assertEquals(list.asReversed().map { it.id }, fresh.children(MediaTree.END + folderId).map { it.mediaId })
        assertEquals(list.map { it.id }, fresh.folderOf("s60")!!.second.map { it.id })
    }
}
