package com.prism.music

import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.innertube.SearchRank
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * I421 (#872): when the top search result is a video and a song with the same title and artist is among the results,
 * the song is shown first — unless the listener asked for a video on purpose ("video", "live", "clip", "official video").
 */
class SearchVideoTopTest {
    private fun song(id: String, title: String, artist: String, video: Boolean = false) =
        SongItem(Song(id, title, listOf(ArtistRef(artist)), isVideo = video))

    private val rioneSong = song("song_rione", "Rione", "Geolier", video = false)
    private val rioneVideo = song("vid_rione", "Rione", "Geolier", video = true)
    private val rioneDashVideo = song("vid_rione_dash", "Geolier - Rione (Official Video)", "Geolier", video = true)
    private val filler1 = song("f1", "Other Track 1", "Other Artist", video = false)
    private val filler2 = song("f2", "Other Track 2", "Other Artist", video = false)
    private val filler3 = song("f3", "Other Track 3", "Other Artist", video = false)

    @Test fun topVideoGivesWayToMatchingSongWithoutCard() {
        // Without a card, a video at index 0 can outscore the matching song further down the SONGS list.
        val results = listOf(
            SearchFilter.SONGS to listOf(filler1, filler2, filler3, rioneSong),
            SearchFilter.VIDEOS to listOf(rioneVideo),
        )
        val r = SearchRank.rank("geolier rione", results)
        assertEquals("matching song should beat the video as top result", "song_rione", r.top?.id)
    }

    @Test fun artistDashTitleVideoCardGivesWayToMatchingSong() {
        val results = listOf(
            SearchFilter.SONGS to listOf(rioneSong),
            SearchFilter.VIDEOS to listOf(rioneDashVideo),
        )
        assertEquals("song_rione", SearchRank.rank("geolier rione", results, card = rioneDashVideo).top?.id)
        assertEquals("song_rione", SearchRank.rank("geolie rione", results, card = rioneDashVideo).top?.id)
    }

    /** "Live", "video" and "clip" are in songs' own names too: searching for those songs doesn't ask for a video. */
    @Test fun aSongNamedLiveOrVideoStillBeatsItsVideo() {
        for ((title, artist, q) in listOf(
            Triple("Live Forever", "Oasis", "live forever oasis"),
            Triple("Video Games", "Lana Del Rey", "video games"),
            Triple("Video Killed the Radio Star", "The Buggles", "video killed the radio star"),
        )) {
            val s = song("s", title, artist)
            val v = song("v", title, artist, video = true)
            val results = listOf(SearchFilter.SONGS to listOf(s), SearchFilter.VIDEOS to listOf(v))
            assertEquals(q, "s", SearchRank.rank(q, results, card = v).top?.id)
            assertEquals("$q live video", "v", SearchRank.rank("$artist ${title.substringAfter(' ')} clip", results, card = v).top?.id)
        }
    }

    @Test fun explicitVideoSearchKeepsVideoFirst() {
        val results = listOf(
            SearchFilter.SONGS to listOf(rioneSong),
            SearchFilter.VIDEOS to listOf(rioneVideo),
        )
        for (q in listOf("geolier rione video", "geolier rione live", "geolier rione clip", "geolier rione official video")) {
            val r = SearchRank.rank(q, results, card = rioneVideo)
            assertEquals("query '$q' should keep the video as top result", "vid_rione", r.top?.id)
        }
    }
}
