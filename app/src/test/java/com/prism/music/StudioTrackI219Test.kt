package com.prism.music

import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * I219 (#588, 1.8.9.5): "Choosin' Texas" (Ella Langley) kept its music video's sound: the artist's own video runs 422 s
 * for the 232 s song (190 s over, the own-channel limit was 180 s). Fixed inputs from YouTube Music, signed out, 2026-12-06.
 */
class StudioTrackI219Test {
    private fun v(id: String, title: String, sec: Int, vararg artists: String) =
        Song(id, title, artists.map { ArtistRef(it) }, durationSec = sec, isVideo = true)
    private fun s(id: String, title: String, sec: Int, album: String, vararg artists: String) =
        Song(id, title, artists.map { ArtistRef(it) }, AlbumRef(album), durationSec = sec)

    private val choosin = listOf(
        s("xukbqwRuN5w", "Choosin' Texas", 232, "Dandelion", "Ella Langley"),
        s("3sjdFsjyjiE", "Choosin' Texas", 167, "Choosin' Texas", "Deerock"),
        s("KOGU-MD_mzo", "Choosin' Texas (Acoustic Version)", 237, "Choosin' Texas (Acoustic Version)", "Franklyn Jay"),
    )

    @Test fun ownChannelVideo190SecondsLongerFindsItsSong() {
        assertEquals("xukbqwRuN5w", YouTubeMusic.pickSongForVideo(v("nUsrYVxrDwI", "Choosin' Texas", 422, "Ella Langley"), choosin)?.id)
    }

    @Test fun anotherChannelOrAnotherArtistStillRefused() {
        assertNull(YouTubeMusic.pickSongForVideo(v("x", "Choosin' Texas", 422, "Some Fan Channel"), choosin))
        // Over the own-channel limit.
        assertNull(YouTubeMusic.pickSongForVideo(v("x", "Choosin' Texas", 475, "Ella Langley"), choosin))
        // The other artist's song of the same name isn't taken for Ella's video.
        assertNull(YouTubeMusic.pickSongForVideo(v("x", "Choosin' Texas", 170, "Ella Langley"), choosin.drop(1).take(1)))
    }

    @Test fun editionTagInBracketsIsNotAnotherRecording() {
        val gin = listOf(s("1TqQvCdGSPk", "Gin and Juice", 212, "Doggystyle", "Snoop Dogg"))
        for (tag in listOf("(Explicit)", "[Explicit]", "(Clean)", "(Uncensored)", "(Explicit Version)".replace(" Version", ""))) {
            assertEquals(tag, "1TqQvCdGSPk", YouTubeMusic.pickSongForVideo(v("x", "Gin And Juice $tag", 265, "Snoop Dogg"), gin)?.id)
        }
        // And the song's own tag.
        val tagged = listOf(s("a", "Gin and Juice (Explicit)", 212, "Doggystyle", "Snoop Dogg"))
        assertEquals("a", YouTubeMusic.pickSongForVideo(v("x", "Gin And Juice", 265, "Snoop Dogg"), tagged)?.id)
    }

    @Test fun otherBracketsStillTellRecordingsApart() {
        val gin = listOf(s("1TqQvCdGSPk", "Gin and Juice", 212, "Doggystyle", "Snoop Dogg"))
        assertNull(YouTubeMusic.pickSongForVideo(v("x", "Gin And Juice (Remix)", 212, "Snoop Dogg"), gin))
        assertNull(YouTubeMusic.pickSongForVideo(v("x", "Gin And Juice (Acoustic)", 212, "Snoop Dogg"), gin))
        // A song named "Clean" keeps its name.
        assertEquals("c", YouTubeMusic.pickSongForVideo(v("x", "Clean", 200, "Taylor Swift"), listOf(s("c", "Clean", 200, "1989", "Taylor Swift")))?.id)
    }
}
