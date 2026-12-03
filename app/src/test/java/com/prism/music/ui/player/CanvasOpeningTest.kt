package com.prism.music.ui.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #562 (1.8.8.5): the player opening over a canvas that is already up. The mini player's cover used to fly to the
 * player's cover and, at the end of the flight, vanish in one frame: in Full screen the canvas has the cover's place (the
 * cover is hidden over it), so the flown copy went and nothing took its place. Now no cover flies over a canvas that is up
 * for the song: the player fades in, as it does over a music video (whose player has no cover to fly to).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class CanvasOpeningTest {
    @get:Rule val compose = createComposeRule()

    @After fun clear() { CoverFlight.canvasSong = null; CoverFlight.mini = null; CoverFlight.player = null }

    @Test fun aCanvasIsUpOnlyWhenItShows() {
        assertFalse("no canvas", canvasUp(hasCanvas = false, onCover = 1f, behind = 1f))
        assertFalse("still loading", canvasUp(hasCanvas = true, onCover = 0f, behind = 0f))
        assertTrue("on the cover", canvasUp(hasCanvas = true, onCover = 0.4f, behind = 0f))
        assertTrue("full screen", canvasUp(hasCanvas = true, onCover = 0f, behind = 1f))
    }

    @Test fun theCoverFliesExceptOverItsSongsCanvas() {
        CoverFlight.canvasSong = null
        assertTrue(CoverFlight.fliesFor("a"))
        CoverFlight.canvasSong = "a"
        assertFalse("its canvas is up", CoverFlight.fliesFor("a"))
        assertTrue("another song (the canvas was the last one's)", CoverFlight.fliesFor("b"))
    }

    /** Opens a stand-in player (a white page over black) the way the app does, and samples the opening frame by frame. */
    private fun open(songId: String): Pair<Boolean, List<Float>> {
        var open by mutableStateOf(false)
        var flew = false
        compose.mainClock.autoAdvance = false
        compose.setContent {
            Box(Modifier.size(200.dp).background(Color.Black).testTag("window")) {
                Box(Modifier.size(20.dp).offset(10.dp, 170.dp).then(with(CoverFlight) { Modifier.miniCover() }))
                LaunchedEffect(open) { if (open) CoverFlight.open(songId) }
                AnimatedVisibility(open, enter = fadeIn(tween(CoverFlight.FLIGHT_MS))) {
                    Box(Modifier.fillMaxSize().background(Color.White)) {
                        Box(Modifier.size(120.dp).offset(40.dp, 20.dp).then(with(CoverFlight) { Modifier.playerCover() }))
                    }
                }
                if (CoverFlight.flying) flew = true
            }
        }
        compose.mainClock.advanceTimeByFrame()
        open = true
        val brightness = ArrayList<Float>()
        repeat((CoverFlight.FLIGHT_MS + 200) / 16) {
            compose.mainClock.advanceTimeByFrame()
            if (CoverFlight.flying) flew = true
            val px = compose.onNodeWithTag("window").captureToImage().toPixelMap()
            brightness += px[px.width - 4, 4].red
        }
        compose.mainClock.autoAdvance = true
        return flew to brightness
    }

    @Test fun overItsCanvasThePlayerFadesInAndNoCoverFlies() {
        CoverFlight.canvasSong = "a"
        val (flew, brightness) = open("a")
        assertFalse("no cover flies over the song's canvas (it vanished as it landed)", flew)
        // The player comes in over the whole opening, not in one frame: some frames part way, rising, ending fully in.
        assertTrue("starts out", brightness.first() < 0.5f)
        assertTrue("ends in: $brightness", brightness.last() > 0.98f)
        assertTrue("frames part way: $brightness", brightness.count { it in 0.1f..0.9f } >= 5)
        assertTrue("never goes back: $brightness", brightness.zipWithNext().all { (a, b) -> b >= a - 0.01f })
    }

    @Test fun withoutACanvasTheCoverStillFlies() {
        CoverFlight.canvasSong = "a"
        val (flew, _) = open("b")
        assertTrue("as before for a song whose canvas isn't up", flew)
    }
}
