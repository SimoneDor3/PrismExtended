package desktop.ui.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import desktop.player.PlayerState
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.screens.FullPlayerView
import desktop.ui.state.FullPlayerTab
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The full player is a dark page whatever the app's theme, so the shared controls in its dark parts (the side panel) draw their
 * dark values: DJ mode's switch, off, looked on with the light theme (1.9.1). Its picture under the light theme is now the one
 * under the dark theme, and an on switch is still lit.
 */
@OptIn(ExperimentalTestApi::class)
class FullPlayerDarkPartsTest {
    private val images = PlayerTestKit.imageLoader()

    /** The switch's pixels (average red, green, blue) in the full player under [mode], with DJ mode [on]. */
    private fun switchPixels(mode: ThemeMode, on: Boolean): Triple<Double, Double, Double> {
        var out = Triple(0.0, 0.0, 0.0)
        val s = AppSettings().copy(themeMode = mode, reduceMotion = true)
        val st = PlayerState(queue = listOf(PlayerTestKit.songA, PlayerTestKit.songB), index = 0, playing = false, positionMs = 10_500, durationMs = 200_000L, djOn = on)
        runDesktopComposeUiTest(1200, 724) {
            setContent {
                CompositionLocalProvider(LocalDesktopImageLoader provides images) {
                    PrismDesktopTheme(settings = s, systemDark = mode == ThemeMode.DARK) {
                        FullPlayerView(
                            state = st, liked = false, activeTab = FullPlayerTab.UP_NEXT, onSelectTab = {}, onClose = {}, onToggleLike = {},
                            onToggleShuffle = {}, onPrevious = {}, onTogglePlay = {}, onNext = {}, onSeek = {}, onSkipTo = {}, onRemoveAt = {},
                            onMove = { _, _ -> }, lyricsLoader = LyricsLoader.None, positionNow = { 10_500 }, onDjMode = {},
                        )
                    }
                }
            }
            waitForIdle()
            val bmp = onNodeWithTag("queue_dj_switch", useUnmergedTree = true).captureToImage().asSkiaBitmap()
            var r = 0.0; var g = 0.0; var b = 0.0; var n = 0
            // Only the 44 × 26 dp track in the middle of the node's 48 dp touch area (its inner 40 × 22 dp: the edge is anti-aliased).
            // The test's density is 1, so a dp is a pixel.
            val trackW = 40; val trackH = 22
            assertTrue("the node is ${bmp.width} × ${bmp.height}", bmp.width >= trackW && bmp.height >= trackH)
            val x0 = (bmp.width - trackW) / 2; val y0 = (bmp.height - trackH) / 2
            for (y in y0 until y0 + trackH) for (x in x0 until x0 + trackW) {
                val c = bmp.getColor(x, y)
                r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF; n++
            }
            out = Triple(r / n, g / n, b / n)
            bmp.close()
        }
        return out
    }

    private fun Triple<Double, Double, Double>.luma() = 0.299 * first + 0.587 * second + 0.114 * third

    @Test fun anOffSwitchInTheSidePanelLooksTheSameUnderTheLightTheme() {
        val dark = switchPixels(ThemeMode.DARK, on = false)
        val light = switchPixels(ThemeMode.LIGHT, on = false)
        assertEquals("off switch, light theme (${light.luma()}) against dark theme (${dark.luma()})", dark.luma(), light.luma(), 12.0)
    }

    @Test fun aSwitchThatIsOnIsStillLit() {
        val off = switchPixels(ThemeMode.LIGHT, on = false)
        val on = switchPixels(ThemeMode.LIGHT, on = true)
        // The lit track is colored (the spectrum), the off one a gray.
        fun spread(p: Triple<Double, Double, Double>) = maxOf(p.first, p.second, p.third) - minOf(p.first, p.second, p.third)
        assertTrue("on: ${spread(on)} against off: ${spread(off)}", spread(on) > spread(off) + 10)
    }
}
