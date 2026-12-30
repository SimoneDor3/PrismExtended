package com.prism.music

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import com.prism.music.data.db.GenreEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.HomeSections
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.tv.TvHomeOwn
import com.prism.music.ui.tv.TvOwnRow
import com.prism.music.ui.tv.rememberTvOwnRows
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 1.9.1 (#865): "Genre mixes" changed in Settings shows on Home as soon as one is back there, without a pull to refresh
 * or a new play. Read on the TV's Home, whose rows are made apart from their drawing; the phone's goes by the same two.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MixChoicesShowTest {
    @get:Rule(order = 0) val compose = createComposeRule()
    @get:Rule(order = 1) val work = OwnWorkManager()
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made

    @After fun close() { TvHomeOwn.forAccount("nobody"); made.closeAfterTest() }

    @Test fun moreGenreMixesShowOnceChosen() {
        val genres = listOf("Pop", "Rock", "Jazz", "Country", "Classical")
        runBlocking {
            for ((g, genre) in genres.withIndex()) for (i in 0 until 12) {
                val s = Song("mix${g}_$i", "Song $g $i", listOf(ArtistRef("Artist $g ${i % 6}")), durationSec = 200)
                c.db.songs().upsert(s.toEntity().copy(liked = true, likedAt = 1_000L + i))
                c.db.meta().putGenre(GenreEntity("song3:${s.id}", genre, System.currentTimeMillis()))
            }
        }
        var settings by mutableStateOf(AppSettings())
        var rows = emptyList<TvOwnRow>()
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides c) { rows = rememberTvOwnRows(c, settings, online = true, recent = emptyList()) }
        }
        fun mixes() = rows.firstOrNull { it.row.key == HomeSections.MADE_FOR_YOU }?.row?.items.orEmpty().count { "lib:genre:" in it.id }
        compose.waitUntil(30_000) { mixes() > 0 }
        assertEquals(3, mixes())
        // As Settings does: kept, and then told to the screens.
        c.settings.setGenreMixes(6)
        compose.waitUntil(30_000) { c.settings.current.behavior.genreMixes == 6 }
        // On the UI thread, as the settings flow does: a write from the test's own thread may never reach the screen in a full run.
        compose.runOnUiThread { settings = c.settings.current }
        compose.waitUntil(30_000) { mixes() == 5 }
    }
}
