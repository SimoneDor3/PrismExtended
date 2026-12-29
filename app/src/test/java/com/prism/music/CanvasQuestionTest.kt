package com.prism.music

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.prism.music.ui.player.CanvasVideosQuestion
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Use music videos?" in the player: either answer closes it. "Not now" stores the value the settings already show, so
 * nothing the player reads changes (`asks` stays true here, as it did there) and the question stayed open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CanvasQuestionTest {
    @get:Rule val compose = createComposeRule()

    private fun answered(button: String): List<Boolean> {
        val said = mutableListOf<Boolean>()
        compose.setContent { CanvasVideosQuestion(asks = true, onAnswer = { said += it }) }
        compose.onNodeWithText("Use music videos?").assertIsDisplayed()
        compose.onNodeWithText(button).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Use music videos?").assertDoesNotExist()
        return said
    }

    @Test fun notNowClosesIt() = assertEquals(listOf(false), answered("Not now"))

    @Test fun yesClosesIt() = assertEquals(listOf(true), answered("Use music videos"))

    @Test fun itWaitsWhilePanelsAreOpen() {
        var asks by mutableStateOf(false)
        compose.setContent { CanvasVideosQuestion(asks = asks, onAnswer = {}) }
        compose.onNodeWithText("Use music videos?").assertDoesNotExist()
        asks = true
        compose.waitForIdle()
        compose.onNodeWithText("Use music videos?").assertIsDisplayed()
    }
}
