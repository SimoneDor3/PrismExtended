package com.prism.music.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class AlbumsFirstTest {
    private fun item(id: String, subtitle: String) = AlbumItem(id, id, subtitle, null)

    @Test fun singlesAndEpsGiveWayToAlbums() {
        val all = listOf(item("s", "Single • 2026"), item("y", "2024"), item("e", "EP • 2025"), item("a", "Album • 2020"))
        assertEquals(listOf("y", "a"), all.albumsFirst().map { it.id })
    }

    @Test fun anArtistWithOnlySinglesKeepsThem() {
        val all = listOf(item("s", "Single • 2026"), item("e", "EP • 2025"))
        assertEquals(all, all.albumsFirst())
    }
}
