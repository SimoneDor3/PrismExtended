package com.prism.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.screens.settings.SettingsPageScaffold
import com.prism.music.ui.screens.settings.SettingsTags
import com.prism.music.ui.screens.settings.SwitchRow
import com.prism.music.ui.screens.settings.searchRowScrollDelta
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
 * Fault 9: opening "Animated covers" from settings search landed the row behind the mini player because the page only
 * scrolled to the top of its tall "Cover" group. Every row found by search must end up in the free part of the page.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi", application = android.app.Application::class)
class SettingsSearchLandingTest {
    @get:Rule val compose = createComposeRule()

    @Test fun searchRowScrollDeltaBringsRowClearOfMiniPlayerAndTopBar() {
        // Row behind mini player (free viewport 160..460, row at 440..510 -> scroll down 50).
        assertEquals(50f, searchRowScrollDelta(440f, 510f, 160f, 460f), 0.01f)
        // Row already in free viewport -> no scroll.
        assertEquals(0f, searchRowScrollDelta(200f, 260f, 160f, 460f), 0.01f)
        // Row clipped under top bar -> scroll up.
        assertEquals(-40f, searchRowScrollDelta(120f, 180f, 160f, 460f), 0.01f)
    }

    @Test fun openingAnimatedCoversFromSearchLandsAboveMiniPlayer() {
        val miniPlayerBottomPadding = 180.dp
        compose.setContent {
            val settings = AppSettings()
            CompositionLocalProvider(LocalAppSettings provides settings) {
                PrismTheme(settings, artworkColor = null) {
                    SettingsPageScaffold(
                        title = "Player",
                        bottomPadding = miniPlayerBottomPadding,
                        showBack = false,
                        find = "Cover",
                        findRow = "Animated covers",
                        preview = { Box(Modifier.fillMaxWidth().height(72.dp)) },
                        previewHeight = 140.dp,
                    ) {
                        group("Layout") {
                            SwitchRow("Row A", false) {}
                            SwitchRow("Row B", false) {}
                        }
                        group("Cover") {
                            SwitchRow("Cover size", false) {}
                            SwitchRow("Cover corners", false) {}
                            SwitchRow("Cover shape", false) {}
                            SwitchRow("Edge to edge", false) {}
                            SwitchRow("How the cover fits", false) {}
                            SwitchRow("More room for the picture", false) {}
                            SwitchRow("Shrink when paused", false) {}
                            SwitchRow("Animated covers", false) {}
                            SwitchRow("Canvas", false) {}
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        val listBounds = compose.onNodeWithTag(SettingsTags.PAGE_LIST).getUnclippedBoundsInRoot()
        val rowBounds = compose.onNodeWithText("Animated covers").getUnclippedBoundsInRoot()
        val freeBottom = listBounds.bottom - miniPlayerBottomPadding
        assertTrue(
            "Animated covers bottom (${rowBounds.bottom}) must be above the mini player ($freeBottom)",
            rowBounds.bottom <= freeBottom,
        )
        assertTrue(
            "Animated covers top (${rowBounds.top}) must be below the top bar",
            rowBounds.top >= listBounds.top + 56.dp,
        )
    }
}
