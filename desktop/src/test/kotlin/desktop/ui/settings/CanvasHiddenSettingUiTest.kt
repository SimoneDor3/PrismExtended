package desktop.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import com.prism.music.AppContainer
import com.prism.music.ui.theme.LocalContainer
import desktop.data.DesktopSettings
import desktop.test.TestSettings
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/** 1.9.1: Settings > Player > Canvas ends with "Pause Canvas while hidden", off until it's turned on. */
class CanvasHiddenSettingUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun canvassSheetHasTheSwitchAndItIsKept() {
        val repo = TestSettings.fresh()
        fun stored() = repo.prefsNow.value[DesktopSettings.pauseCanvasHidden]
        assertNull("off as Prism comes", stored())
        rule.setContent {
            val st by repo.flow.collectAsState()
            PrismDesktopTheme(settings = st, systemDark = true) {
                CompositionLocalProvider(LocalContainer provides remember { AppContainer() }) { SettingsScreen(repo, SettingsPage.PLAYER, {}) }
            }
        }
        rule.waitForIdle()
        // At the switch: the row's middle is its info button.
        fun flip() = rule.onNode(isToggleable() and hasText("Pause Canvas while hidden")).performTouchInput { click(centerRight - Offset(30f, 0f)) }
        rule.onNodeWithText("Canvas").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Pause Canvas while hidden").performScrollTo().assertIsDisplayed()
        flip()
        rule.waitUntil(5_000) { stored() == true }
        flip()
        rule.waitUntil(5_000) { stored() != true }
        assertEquals(false, stored() == true)
    }
}
