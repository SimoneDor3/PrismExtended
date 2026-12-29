package com.prism.music

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.player.VideoCaptionBody
import com.prism.music.ui.player.rememberLyricsLook
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #854: the shade behind the video caption ends without an edge (over a full-bleed video the picture goes on under it,
 * where a shade that stopped dark drew a line), and stays dark behind the words over a bright picture.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w384dp-h800dp-mdpi", application = Application::class)
class VideoCaptionShadeTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made

    @After fun close() { made.closeAfterTest() }

    @Test fun theShadeFadesOutAtTheFootAndStaysDarkBehindTheWords() {
        val settings = AppSettings().let { it.copy(lyrics = it.lyrics.copy(onVideos = true)) }
        val clock = mutableLongStateOf(1_500L)
        compose.setContent {
            PrismTheme(settings, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c) {
                    // A white picture running on below the caption's foot.
                    Box(Modifier.width(384.dp).height(400.dp).background(Color.White).testTag("picture")) {
                        Box(Modifier.width(384.dp).height(300.dp), contentAlignment = Alignment.BottomCenter) {
                            VideoCaptionBody(listOf(LyricLine(1_000, "words")), null, clock, rememberLyricsLook(settings, null), controlsShown = false, onOpenLyrics = {})
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        val image = compose.onNodeWithTag("picture").captureToImage().asAndroidBitmap()
        // A column beside the words, down to the picture under the caption.
        val column = (150 until 340).map { y -> androidx.compose.ui.graphics.Color(image.getPixel(4, y)).luminance() }
        val step = column.zipWithNext { a, b -> kotlin.math.abs(a - b) }.max()
        assertTrue("no edge: the biggest step between two rows of the shade is $step", step < 0.12f)
        // 30dp up from the foot is behind the words (their bottom padding is 12dp).
        val behind = column[300 - 30 - 150]
        assertTrue("dark behind the words: $behind", behind < 0.2f)
        assertTrue("the picture is untouched under the caption", column.last() > 0.95f)
    }
}
