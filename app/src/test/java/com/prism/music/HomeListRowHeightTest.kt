package com.prism.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.components.SongRowLayout
import com.prism.music.ui.screens.homeListRowHeight
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.PrismTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Fault 4: Home's Quick picks (and other List-style shelves) used a fixed 64 dp row height, which clipped the artist
 * line in half at the largest font scale. Row height must stay exactly 64 dp at normal font scale and scale up with
 * larger fonts.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
class HomeListRowHeightTest {
    @get:Rule val compose = createComposeRule()

    @Test fun normalFontScaleIsExactly64DpAndLargestFontGrows() {
        assertEquals(64.dp, homeListRowHeight(1.0f))
        assertEquals(64.dp, homeListRowHeight(0.85f))
        assertTrue("1.5x font grows past 64 dp", homeListRowHeight(1.5f) > 64.dp)
        assertTrue("2.0x font gives room for two scaled lines", homeListRowHeight(2.0f) >= 96.dp)
    }

    @Test fun songRowFitsInsideScaledRowHeightAtLargestFont() {
        val song = Song("s1", "Midnight City", listOf(ArtistRef("M83")))
        val rowH = homeListRowHeight(2.0f)
        compose.setContent {
            val settings = AppSettings()
            val d = LocalDensity.current
            CompositionLocalProvider(
                LocalAppSettings provides settings,
                LocalDensity provides Density(d.density, fontScale = 2.0f),
            ) {
                PrismTheme(settings, artworkColor = null) {
                    Box(Modifier.width(330.dp).height(rowH)) {
                        SongRowLayout(song)
                    }
                }
            }
        }
        compose.waitForIdle()
        val artistBounds = compose.onNodeWithText("M83").getUnclippedBoundsInRoot()
        assertTrue(
            "artist line bottom (${artistBounds.bottom}) fits inside row height ($rowH)",
            artistBounds.bottom <= rowH,
        )
    }
}
