package com.prism.music

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation.compose.rememberNavController
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.SongEntity
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.HomeSectionConfig
import com.prism.music.data.prefs.HomeSections
import com.prism.music.data.prefs.SectionStyle
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.OwnSections
import com.prism.music.ui.screens.RecapCardState
import com.prism.music.ui.screens.ReplaySection
import com.prism.music.ui.screens.attempt
import com.prism.music.ui.screens.forgetHomeLists
import com.prism.music.ui.screens.forgetYearSoFar
import com.prism.music.ui.screens.rememberRecapCard
import com.prism.music.ui.screens.yearStart
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Calendar

/** 1.9.1 review, Home: sections that fail to load, a pinned playlist's Play, another account, and two Replay details. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h2000dp", application = android.app.Application::class)
class HomeSectionsAuditTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made

    @Before fun fresh() {
        OwnSections.forget()
        forgetYearSoFar()
    }

    @After fun close() {
        OwnSections.forget()
        forgetYearSoFar()
        made.closeAfterTest()
    }

    private fun songs(n: Int) = (1..n).map { Song("song%07d".format(it), "Song $it") }

    @Suppress("UNCHECKED_CAST")
    private fun cache() = OwnSections::class.java.getDeclaredField("cache").apply { isAccessible = true }.get(OwnSections) as MutableStateFlow<Map<String, List<Song>>>

    @Test fun aPinnedPlaylistPlaysWholeAndAsItIsNow() = runBlocking {
        val list = c.prismLibrary.create("Road trip", songs(120))
        val key = HomeSections.pinKey("playlist", list)
        assertEquals("the section's preview stays short", 50, OwnSections.load(c, key)?.size)
        cache().value = mapOf(key to songs(3))
        assertEquals("Play takes every song, not the session's copy", 120, OwnSections.songs(c, key).size)
        assertEquals("the kept copy stays short", 50, cache().value[key]?.size)
    }

    @Test fun aFailedReadIsNotAnEmptySection() = runBlocking {
        val key = HomeSections.YEAR_PREFIX + "not a year"
        assertNull(OwnSections.load(c, key))
        cache().value = mapOf(key to songs(2))
        assertEquals("the copy on show stands in", 2, OwnSections.songs(c, key).size)
    }

    @Test fun aFailedReloadKeepsTheSongsOnShow() {
        val key = HomeSections.YEAR_PREFIX + "not a year"
        cache().value = mapOf(key to songs(2))
        compose.setContent {
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c) {
                    val shown by OwnSections.rememberSongs(key, refreshes = 1)
                    Column { shown.forEach { Text(it.title) } }
                }
            }
        }
        compose.waitForIdle()
        Thread.sleep(300)
        compose.waitForIdle()
        compose.onNodeWithText("Song 2").assertExists()
        assertEquals(2, cache().value[key]?.size)
    }

    @Test fun anotherSignInDropsThePinnedSongs() {
        cache().value = mapOf(HomeSections.pinKey("playlist", "PLprivate") to songs(2))
        forgetHomeLists()
        assertEquals(emptyMap<String, List<Song>>(), cache().value)
    }

    @Test fun aCanceledRunIsNotAnAnswer() = runBlocking<Unit> {
        assertNull(attempt<String> { error("offline") })
        assertEquals("ok", attempt { "ok" })
        assertThrows(CancellationException::class.java) { runBlocking { attempt<String> { throw CancellationException("new song") } } }
    }

    @Test fun theYearStartsAtMidnight() {
        val now = Calendar.getInstance().apply { set(2026, Calendar.MARCH, 3, 14, 47, 31) }.timeInMillis
        val start = Calendar.getInstance().apply { clear(); set(2026, Calendar.JANUARY, 1) }.timeInMillis
        assertEquals(start, yearStart(now))
    }

    @Test fun theReplaySectionGoesByItsNewName() {
        val now = System.currentTimeMillis()
        runBlocking {
            c.db.songs().upsertAll(listOf(SongEntity("s1", "Teardrop", "Massive Attack", "UCma", "Mezzanine", null, 330, null, primaryArtist = "Massive Attack")))
            c.db.plays().insert(PlayEventEntity(songId = "s1", timestamp = now, playedMs = 10 * 60_000L))
        }
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                    val recap: RecapCardState = rememberRecapCard(wanted = false) { now }
                    ReplaySection(HomeSectionConfig(HomeSections.REPLAY, "Replay", name = "My year", style = SectionStyle.LIST), recap, now)
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodes(androidx.compose.ui.test.hasText("My year")).fetchSemanticsNodes().isNotEmpty() }
    }
}
