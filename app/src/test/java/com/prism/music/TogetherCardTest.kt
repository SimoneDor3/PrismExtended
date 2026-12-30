package com.prism.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.screens.NowPlayingCard
import com.prism.music.ui.theme.PrismTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Listen Together's card says who hears the song in a whole sentence, never cut off (1.9.1's check, on a phone). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
class TogetherCardTest {
    @get:Rule val compose = createComposeRule()

    private fun cutOff(caption: String, fontScale: Float): List<String> {
        val scale = androidx.compose.runtime.mutableFloatStateOf(fontScale)
        val text = androidx.compose.runtime.mutableStateOf(caption)
        if (!::set.isInitialized) {
            set = { c, f -> text.value = c; scale.floatValue = f }
            compose.setContent {
                PrismTheme(AppSettings(), artworkColor = null) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale.floatValue)) {
                        Box(Modifier.size(328.dp, 400.dp)) { NowPlayingCard(Song("a", "A song", listOf(ArtistRef("Somebody")), durationSec = 200), text.value) }
                    }
                }
            }
        } else set(caption, fontScale)
        compose.waitForIdle()
        val nodes = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue(nodes.isNotEmpty())
        return nodes.filter { n ->
            val out = ArrayList<TextLayoutResult>()
            n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(out)
            out.any { (0 until it.lineCount).any(it::isLineEllipsized) }
        }.map { n -> n.config[SemanticsProperties.Text].joinToString { it.text } }
    }
    private lateinit var set: (String, Float) -> Unit

    @Test fun theSentenceIsWhole() {
        for (words in listOf("Everyone in the session hears this", "Alle in der Session hören das", "Tout le monde dans la session entend ceci")) for (f in listOf(1f, 1.3f)) {
            assertEquals("$words at $f", emptyList<String>(), cutOff(words, f))
        }
    }
}
