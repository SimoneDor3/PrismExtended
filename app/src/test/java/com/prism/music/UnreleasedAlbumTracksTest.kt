package com.prism.music

import com.prism.music.data.innertube.Parser
import com.prism.music.data.model.SongItem
import com.prism.music.playback.OfflineQueue
import com.prism.music.ui.screens.isCollectionRowDimmed
import com.prism.music.ui.screens.playableCollectionSongs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.8.9.5 I169: album songs that aren't out yet (marked GREY_OUT or disabled in YouTube Music's album browse) are
 * parsed with `unavailable = true`, shown dimmed on the album page, and left out of the queue.
 */
class UnreleasedAlbumTracksTest {
    private fun parseRow(json: String): SongItem {
        val obj = Json.parseToJsonElement(json).jsonObject
        val item = Parser.responsive(obj) as? SongItem
        assertNotNull("Expected SongItem for $json", item)
        return item!!
    }

    @Test
    fun greyedOutAlbumTrackIsMarkedUnavailableDimmedAndNotQueued() {
        val released = parseRow(
            """
            {
              "playlistItemData": {"videoId": "vidReleased1"},
              "flexColumns": [
                {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Lead Single", "navigationEndpoint": {"watchEndpoint": {"videoId": "vidReleased1"}}}]}}},
                {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Artist"}]}}}
              ],
              "fixedColumns": [
                {"musicResponsiveListItemFixedColumnRenderer": {"text": {"runs": [{"text": "3:20"}]}}}
              ]
            }
            """.trimIndent(),
        ).song

        val unreleasedWithId = parseRow(
            """
            {
              "musicItemRendererDisplayPolicy": "MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT",
              "playlistItemData": {"videoId": "vidUnreleased2"},
              "index": {"runs": [{"text": "2"}]},
              "flexColumns": [
                {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Coming Soon"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Artist"}]}}}
              ],
              "fixedColumns": [
                {"musicResponsiveListItemFixedColumnRenderer": {"text": {"runs": [{"text": "4:05"}]}}}
              ]
            }
            """.trimIndent(),
        ).song

        val unreleasedNoId = parseRow(
            """
            {
              "musicItemRendererDisplayPolicy": "MUSIC_ITEM_RENDERER_DISPLAY_POLICY_GREY_OUT",
              "index": {"runs": [{"text": "3"}]},
              "flexColumns": [
                {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Mystery Bonus"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer": {"text": {"runs": [{"text": "Artist"}]}}}
              ],
              "fixedColumns": [
                {"musicResponsiveListItemFixedColumnRenderer": {"text": {"runs": [{"text": "2:55"}]}}}
              ]
            }
            """.trimIndent(),
        ).song

        assertFalse(released.unavailable)
        assertTrue(unreleasedWithId.unavailable)
        assertTrue(unreleasedNoId.unavailable)
        assertEquals("vidUnreleased2", unreleasedWithId.id)
        assertTrue(unreleasedNoId.id.startsWith("unreleased:"))

        // Dimmed online: only unreleased tracks are dimmed.
        assertFalse(isCollectionRowDimmed(released, ready = null))
        assertTrue(isCollectionRowDimmed(unreleasedWithId, ready = null))
        assertTrue(isCollectionRowDimmed(unreleasedNoId, ready = null))

        // Queuing: only released tracks enter the queue.
        val albumTracks = listOf(released, unreleasedWithId, unreleasedNoId)
        val queued = playableCollectionSongs(albumTracks, ready = null)
        assertEquals(listOf("vidReleased1"), queued.map { it.id })

        // PlayerConnection's filter skips unavailable tracks too.
        val (kept, at) = OfflineQueue.playable(albumTracks, startIndex = 1) { !it.unavailable }!!
        assertEquals(listOf("vidReleased1"), kept.map { it.id })
        assertEquals(0, at)
    }
}
