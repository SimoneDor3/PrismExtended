package com.prism.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.prism.music.ui.screens.storyTaps
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Rewind's "tap to go on, hold to pause": letting go of a hold stays on the slide (C54 of 1.9.1's check). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class StoryTapsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aHoldPausesAndLettingGoStaysOnTheSlide() {
        val seen = ArrayList<String>()
        compose.setContent {
            Box(Modifier.size(300.dp, 600.dp).testTag("story").storyTaps(Unit, false, hold = { seen += if (it) "pause" else "play" }) { back -> seen += if (back) "back" else "on" })
        }
        val story = compose.onNodeWithTag("story")
        story.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(3_000)
        story.performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(listOf("pause", "play"), seen)
        seen.clear()
        story.performTouchInput { down(center); up() }
        compose.waitForIdle()
        story.performTouchInput { down(Offset(5f, centerY)); up() }
        compose.waitForIdle()
        assertEquals(listOf("on", "back"), seen.filter { it == "on" || it == "back" })
    }
}
