package com.prism.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.prism.music.ui.player.steadyOffscreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.9.1: the lyrics' off-screen picture stays one size while the height they are shown at changes (every size cost its own, for some 10 s). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h800dp-mdpi")
class SteadyOffscreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun thePictureKeepsItsSizeAndTheContentTheHeightItIsShownAt() {
        var tall by mutableStateOf<Dp>(400.dp)
        val pictures = LinkedHashSet<IntSize>()
        var content = IntSize.Zero
        var outer = IntSize.Zero
        compose.setContent {
            Box(Modifier.requiredSize(300.dp, tall).onGloballyPositioned { outer = it.size }) {
                Box(
                    Modifier.fillMaxSize().steadyOffscreen(800) { drawContent() }.onGloballyPositioned { at ->
                        content = at.size
                        // What it is drawn on: the room around the content.
                        at.parentCoordinates?.let { pictures += it.size }
                    },
                )
            }
        }
        for (h in listOf(400, 460, 533, 700, 590)) {
            tall = h.dp
            compose.waitForIdle()
            assertEquals(IntSize(300, h), outer)
            assertEquals("lines have the height they are shown at", IntSize(300, h), content)
        }
        assertEquals("one picture for all of them", setOf(IntSize(300, 800)), pictures)
        // Taller than the window (split screen being dragged): never cut off.
        tall = 900.dp
        compose.waitForIdle()
        assertEquals(IntSize(300, 900), content)
    }

    @Test fun insideAScrollingPageItIsAsTallAsItsContent() {
        var content = IntSize.Zero
        compose.setContent {
            Box(Modifier.requiredSize(300.dp, 400.dp).verticalScroll(rememberScrollState())) {
                Box(Modifier.onGloballyPositioned { content = it.size }.steadyOffscreen(800) { drawContent() }) { Box(Modifier.requiredSize(300.dp, 1000.dp)) }
            }
        }
        compose.waitForIdle()
        assertEquals(IntSize(300, 1000), content)
    }
}
