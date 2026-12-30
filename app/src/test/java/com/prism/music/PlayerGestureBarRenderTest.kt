package com.prism.music

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.PlayerBackground
import com.prism.music.data.prefs.PlayerLayout
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.player.NowPlayingScreen
import com.prism.music.ui.player.clearsNavContrastScrim
import com.prism.music.ui.player.navBandColor
import com.prism.music.ui.player.windowNavBarColor
import androidx.compose.ui.graphics.toArgb
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * H / I385: with gesture navigation (tappableElement bottom == 0), the full player's background reaches the bottom
 * edge without a darker navigation-bar strip over the bottom rows.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h800dp-xhdpi")
class PlayerGestureBarRenderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer
    private val track = Song("s0000000001", "Northern Lights", listOf(ArtistRef("Ava Lune")), durationSec = 245)

    @Before fun setUp() {
        runBlocking { c.settings.editNow { it.clear() } }
        player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
        c.player.playQueue(listOf(track), 0, QueueSource(QueueKind.LIBRARY, "Songs"))
        c.player.refreshForTest()
    }

    @After fun tearDown() {
        c.player.testPlayer = null
        player.release()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    private fun settled(until: (AppSettings) -> Boolean) = runBlocking { withTimeout(10_000) { c.settings.flow.first(until) } }

    /**
     * Captures the player and composites [window.navigationBarColor] over the bottom [gestureBarPx] rows, matching
     * Android 10-14's NavigationBarBackgroundView when gesture navigation is active (tappableElement == 0).
     */
    private fun captureWithWindowNavBar(gestureBarPx: Int = 48): Bitmap {
        val raw = compose.onNodeWithTag("playerRoot").captureToImage().asAndroidBitmap()
        val copy = raw.copy(Bitmap.Config.ARGB_8888, true)
        @Suppress("DEPRECATION")
        val navColor = compose.activity.window.navigationBarColor
        if (AndroidColor.alpha(navColor) > 0) {
            val canvas = Canvas(copy)
            val paint = Paint().apply { color = navColor }
            canvas.drawRect(0f, (copy.height - gestureBarPx).toFloat(), copy.width.toFloat(), copy.height.toFloat(), paint)
        }
        return copy
    }

    /** Samples the left and right gutters (clear of centered captions/buttons) across [yStart]..<[yEnd]. */
    private fun avgRgb(bitmap: Bitmap, yStart: Int, yEnd: Int): Triple<Double, Double, Double> {
        var r = 0.0; var g = 0.0; var b = 0.0; var n = 0
        for (y in yStart until yEnd) {
            for (x in (8 until 32) + (bitmap.width - 32 until bitmap.width - 8)) {
                val p = bitmap.getPixel(x, y)
                r += AndroidColor.red(p)
                g += AndroidColor.green(p)
                b += AndroidColor.blue(p)
                n++
            }
        }
        return Triple(r / n, g / n, b / n)
    }

    private fun assertBottomMatchesAbove(label: String) {
        val gestureBarPx = 48
        val shot = captureWithWindowNavBar(gestureBarPx)
        val bottom = avgRgb(shot, shot.height - gestureBarPx + 4, shot.height - 4)
        val above = avgRgb(shot, shot.height - gestureBarPx - 20, shot.height - gestureBarPx - 4)
        val diff = maxOf(abs(bottom.first - above.first), abs(bottom.second - above.second), abs(bottom.third - above.third))
        assertTrue("$label: bottom rows $bottom should match background just above $above (max channel diff $diff)", diff < 6.0)
    }

    @Test fun gestureNavHasNoDarkerBottomBandAcrossPlayerLayouts() {
        // White background makes any 0x801B1B1B or 0x80F2F2F4 nav bar band unmistakably visible in pixels.
        c.settings.setPlayerBackground(PlayerBackground.WHITE)
        c.settings.setPlayerNavBand(true)
        settled { it.player.background == PlayerBackground.WHITE && it.player.navBand }

        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            PrismTheme(c.settings.current, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                    Box(Modifier.fillMaxSize().testTag("playerRoot")) { NowPlayingScreen(onCollapse = {}) }
                }
            }
        }
        compose.waitForIdle()

        for (layout in listOf(PlayerLayout.STANDARD, PlayerLayout.COVER, PlayerLayout.MINIMAL, PlayerLayout.VINYL)) {
            c.settings.setPlayerLayout(layout)
            settled { it.player.layout == layout }
            compose.waitForIdle()
            @Suppress("DEPRECATION")
            assertEquals("$layout: gesture nav leaves window navigationBarColor transparent", AndroidColor.TRANSPARENT, compose.activity.window.navigationBarColor)
            assertFalse("$layout: contrast scrim stays off for gesture nav", compose.activity.window.isNavigationBarContrastEnforced)
            assertBottomMatchesAbove(layout.name)
        }

        // Dark background (Theme) also reaches the bottom edge with no darker band under gesture navigation.
        c.settings.setPlayerBackground(PlayerBackground.THEME)
        c.settings.setPlayerLayout(PlayerLayout.STANDARD)
        settled { it.player.background == PlayerBackground.THEME && it.player.layout == PlayerLayout.STANDARD }
        compose.waitForIdle()
        @Suppress("DEPRECATION")
        assertEquals("THEME: gesture nav leaves window navigationBarColor transparent", AndroidColor.TRANSPARENT, compose.activity.window.navigationBarColor)
        assertFalse("THEME: contrast scrim stays off for gesture nav", compose.activity.window.isNavigationBarContrastEnforced)
        assertBottomMatchesAbove("THEME")
    }

    @Test fun threeButtonNavKeepsBandWhileGestureNavStaysTransparent() {
        assertEquals(navBandColor(light = false).toArgb(), windowNavBarColor(navBand = true, navButtons = true, light = false))
        assertEquals(navBandColor(light = true).toArgb(), windowNavBarColor(navBand = true, navButtons = true, light = true))
        assertEquals(AndroidColor.TRANSPARENT, windowNavBarColor(navBand = true, navButtons = false, light = false))
        assertEquals(AndroidColor.TRANSPARENT, windowNavBarColor(navBand = true, navButtons = false, light = true))
        assertEquals(AndroidColor.TRANSPARENT, windowNavBarColor(navBand = false, navButtons = true, light = false))

        assertTrue("gesture nav clears contrast scrim on API 29-34", clearsNavContrastScrim(34, navBand = true, navButtons = false))
        assertFalse("3-button nav keeps system contrast on API 29-34 when band is on", clearsNavContrastScrim(34, navBand = true, navButtons = true))
        assertTrue("API 35+ always clears system scrim (PlayerNavBand draws it)", clearsNavContrastScrim(35, navBand = true, navButtons = true))
    }
}
