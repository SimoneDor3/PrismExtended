package com.prism.music.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.9.1: a line of the lyrics out of focus is blurred again only when its blur changes by a step that can be seen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h800dp-mdpi")
class FocusBlurTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aLineChangeTakesAFewBlursAndEndsExactly() {
        // The A16's 2.8 pixels a dp: the next line but two, coming nearer, over the 30 frames of a line change.
        val from = 2.4f * 2.8125f; val to = 1f * 2.8125f
        val asked = (0..30).map { from + (to - from) * it / 30f }.map { if (kotlin.math.abs(it - to) < 0.001f) to else it }
        val drawn = asked.map { focusBlurStep(it, to) }
        assertEquals("a new blur every frame without the steps", 31, asked.toSet().size)
        // 4 pixels in halves: 8 steps and its end.
        assertTrue("blurs drawn: ${drawn.toSet()}", drawn.toSet().size in 2..10)
        assertEquals("it ends at the blur set", to, drawn.last(), 0f)
        assertTrue("never further than a quarter of a pixel from its place", drawn.withIndex().all { (i, px) -> kotlin.math.abs(px - (from + (to - from) * i / 30f)) <= 0.251f })
        assertEquals("a line in focus", 0f, focusBlurStep(0f, 0f), 0f)
    }

    @Test fun itsWordsAreNotDrawnAgainAsItFadesAndScrolls() {
        var alpha by mutableFloatStateOf(1f)
        var y by mutableFloatStateOf(300f)
        var blur by mutableStateOf<Dp>(2.dp)
        var words = 0
        compose.setContent {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Box(Modifier.offset { IntOffset(0, y.toInt()) }.focusBlur({ blur }, 2.dp, most = 3.dp) { alpha }) {
                    Box(Modifier.size(300.dp, 60.dp).drawBehind { words++; drawRect(Color.White) })
                }
            }
        }
        compose.onRoot().captureToImage()
        val first = words
        for (i in 1..10) { alpha = 1f - i * 0.05f; y -= 12f; blur = (2f + i * 0.05f).dp; compose.waitForIdle() }
        val shot = compose.onRoot().captureToImage()
        assertEquals("times its words were drawn", first, words)
        // And it fades by exactly its strength.
        val px = shot.toPixelMapOf(150, 180 + 30)
        assertEquals(0.5f, px, 0.02f)
    }

    /** The blur setting turned down while a line is still at the old one: its edge isn't cut where the new one would end. */
    @Test fun aBlurStrongerThanThePagesIsNotCut() {
        var most by mutableStateOf<Dp>(12.dp)
        compose.setContent {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Box(Modifier.offset { IntOffset(100, 300) }.focusBlur({ 12.dp }, 12.dp, most = most) { 1f }) {
                    Box(Modifier.size(200.dp, 60.dp).drawBehind { drawRect(Color.White, topLeft = androidx.compose.ui.geometry.Offset(-20f, -20f), size = androidx.compose.ui.geometry.Size(size.width + 40f, size.height + 40f)) })
                }
            }
        }
        fun column() = compose.onRoot().captureToImage().let { s -> (270..300).map { s.toPixelMapOf(200, it) } }
        val whole = column()
        most = 1.dp; compose.waitForIdle()
        assertEquals(whole, column())
    }

    private fun androidx.compose.ui.graphics.ImageBitmap.toPixelMapOf(x: Int, y: Int): Float =
        IntArray(1).also { readPixels(it, x, y, 1, 1) }[0].let { ((it shr 8) and 0xFF) / 255f }
}
