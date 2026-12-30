package desktop.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** #875: the resize strips lie over the page without taking its clicks. No window is shown. */
@OptIn(ExperimentalTestApi::class)
class ResizeGripsUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun thePageUnderThemStillGetsItsClicks() {
        val window = java.awt.Window(null as java.awt.Frame?)
        var clicks = 0
        rule.setContent {
            Box(Modifier.fillMaxSize().clickable { clicks++ }.testTag("page"))
            ResizeGrips(window, maximized = false)
        }
        // The middle, and just inside the strips along the edges.
        rule.onNodeWithTag("page").performMouseInput { click(center) }
        rule.onNodeWithTag("page").performMouseInput { click(Offset(width - 12f, height / 2f)) }
        rule.onNodeWithTag("page").performMouseInput { click(Offset(width - 30f, 6f)) }
        // The close button's own corner.
        rule.onNodeWithTag("page").performMouseInput { click(Offset(width - 14f, 10f)) }
        rule.waitForIdle()
        assertEquals(4, clicks)
        // On a strip the click is the window's.
        rule.onRoot().performMouseInput { click(Offset(width - 3f, height / 2f)) }
        rule.waitForIdle()
        assertEquals(4, clicks)
        assertEquals(1, rule.onAllNodesWithTag("grip_RIGHT").fetchSemanticsNodes().size)
        window.dispose()
    }
}
