package com.prism.music

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.LyricWord
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.tv.LocalTvFocusMemory
import com.prism.music.ui.tv.LocalTvScreen
import com.prism.music.ui.tv.TvFocusMemory
import com.prism.music.ui.tv.TvLyrics
import com.prism.music.ui.tv.TvLyricsScreen
import com.prism.music.ui.tv.TvNow
import com.prism.music.ui.tv.TvTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** #842: the TV's lyrics follow the phone's "Show only the translation". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi", application = android.app.Application::class)
class TvLyricsTranslateOnlyTest {
    @get:Rule val compose = createComposeRule()

    private val now = TvNow("A song", "An artist", null, null, 0.2f, "0:20", "3:00", playing = true, hasLyrics = true)

    private fun line(i: Int, text: String) =
        LyricLine(i * 4_000L, text, i * 4_000L + 3_500, listOf(LyricWord(i * 4_000L, i * 4_000L + 3_000, text)))

    /** Line one is sung; two rests; three has no translation; four's translation says the same as the line. */
    private val lines = listOf(line(0, "Uno"), line(1, "Dos"), line(2, "Tres"), line(3, "Cuatro"))
    private val translations = listOf("One", "Two", null, "cuatro")

    private fun show(translateOnly: Boolean, translate: Boolean = true) {
        val settings = AppSettings().let { it.copy(lyrics = it.lyrics.copy(translate = translate, translateOnly = translateOnly)) }
        val clock = mutableLongStateOf(1_000L)
        compose.setContent {
            TvTheme(settings) {
                val memory = remember { TvFocusMemory() }
                CompositionLocalProvider(LocalTvFocusMemory provides memory, LocalTvScreen provides "lyrics") {
                    TvLyricsScreen(now, TvLyrics(lines, 0, null), clock, translations = translations)
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle()
    }

    private fun count(text: String) = compose.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().size

    @Test fun theTranslationTakesTheLinesPlace() {
        show(translateOnly = true)
        // The sung line and a resting one: the translation, with the original gone and not repeated under it.
        assertEquals(1, count("One"))
        assertEquals(0, count("Uno"))
        assertEquals(1, count("Two"))
        assertEquals(0, count("Dos"))
    }

    @Test fun aLineWithoutATranslationShowsTheOriginal() {
        show(translateOnly = true)
        assertEquals(1, count("Tres"))
        // A translation that says the same as the line isn't one.
        assertEquals(1, count("Cuatro"))
        assertEquals(0, count("cuatro"))
    }

    @Test fun offTheTranslationSitsUnderTheLineAsBefore() {
        show(translateOnly = false)
        assertEquals(1, count("Dos"))
        assertEquals(1, count("Two"))
    }

    /** As on the phone: with translations off the stored "only" does nothing. */
    @Test fun onlyWithoutTranslationsOnDoesNothing() {
        show(translateOnly = true, translate = false)
        assertEquals(1, count("Dos"))
        assertEquals(1, count("Two"))
    }
}
