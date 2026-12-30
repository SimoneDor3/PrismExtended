package com.prism.music

import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.EpisodeProgress
import com.prism.music.data.ReplayStats
import com.prism.music.data.RewindCalendar
import com.prism.music.data.db.SongPlays
import com.prism.music.data.db.mergeUploads
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.9.1 review of the data layer: the small faults that need no container. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DataAuditTest {
    private val context: android.content.Context = ApplicationProvider.getApplicationContext()

    @After fun back() { Strings.resources = null }

    @Test fun aBareRowKeepsTheAlbumAndArtistLink() {
        val known = Song("a", "T", listOf(ArtistRef("Ana", "UCa")), AlbumRef("Morning", "MPa")).toEntity()
        val kept = Song("a", "T", listOf(ArtistRef("Ana", null))).toEntity(known)
        assertEquals("UCa", kept.artistId)
        assertEquals("Morning", kept.albumTitle)
        assertEquals("MPa", kept.albumId)
        assertNull("another artist doesn't inherit the link", Song("a", "T", listOf(ArtistRef("Zed", null))).toEntity(known).artistId)
    }

    @Test fun titlesThatAreOnlyBracketsStayApart() {
        fun row(id: String, title: String) = SongPlays(id, 1, 1_000, title, "Ana", null, null, 100, null, "Ana")
        assertEquals(2, listOf(row("1", "(Intro)"), row("2", "[Outro]")).mergeUploads().size)
    }

    @Test fun aShortEpisodeHalfHeardIsNotPlayed() {
        val progress = EpisodeProgress(context)
        val episode = Song("e", "Ep", isEpisode = true)
        progress.save(episode, 50_000, 100_000)
        assertTrue(progress.played.value.isEmpty())
        assertEquals(50_000L, progress.positionOf("e"))
        progress.save(episode, 95_000, 100_000)
        assertTrue("e" in progress.played.value)
    }

    @Suppress("DEPRECATION")
    @Test fun dayAndSeasonNamesFollowALanguageChange() {
        fun speaking(word: String) = object : Resources(context.assets, context.resources.displayMetrics, context.resources.configuration) {
            override fun getString(id: Int): String = word
        }
        Strings.resources = speaking("one")
        assertEquals("one", ReplayStats.weekdays.first())
        assertEquals("one", RewindCalendar.quarters.first().first)
        Strings.resources = speaking("two")
        assertEquals("two", ReplayStats.weekdays.first())
        assertEquals("two", RewindCalendar.quarters.first().first)
    }
}
