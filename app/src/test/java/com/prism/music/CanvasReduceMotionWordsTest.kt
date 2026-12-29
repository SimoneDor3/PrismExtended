package com.prism.music

import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.BehaviorPrefs
import com.prism.music.data.prefs.CanvasPrefs
import com.prism.music.ui.screens.settings.animatedCoversHeldWords
import com.prism.music.ui.screens.settings.canvasWords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * I367: Settings -> Player: Animated covers and Canvas rows must say why nothing moves when Reduce motion is on
 * (reusing `reduce_motion_is_on_so_it`), while staying Off / null when their own switch is off and still naming
 * battery saver when only battery saver holds them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CanvasReduceMotionWordsTest {
    private val bothOn = AppSettings(
        behavior = BehaviorPrefs(canvas = CanvasPrefs(enabled = true, covers = true, useVideos = true)),
    )
    private val bothOff = AppSettings(
        behavior = BehaviorPrefs(canvas = CanvasPrefs(enabled = true, covers = false, useVideos = false)),
    )

    @Test fun animatedCoversNamesReduceMotionWhenOnAndHeld() {
        val held = animatedCoversHeldWords(bothOn.copy(reduceMotion = true), powerSave = false)
        assertEquals(tr(R.string.reduce_motion_is_on_so_it), held)
        // Even if movesInSaver is on, Reduce motion still holds animated covers still.
        val saverAllowed = bothOn.copy(
            reduceMotion = true,
            behavior = BehaviorPrefs(canvas = CanvasPrefs(enabled = true, covers = true, useVideos = true, movesInSaver = true)),
        )
        assertEquals(tr(R.string.reduce_motion_is_on_so_it), animatedCoversHeldWords(saverAllowed, powerSave = true))
        // Off switch says nothing even with Reduce motion on.
        assertNull(animatedCoversHeldWords(bothOff.copy(reduceMotion = true), powerSave = false))
        // Battery saver alone still says battery saver.
        assertEquals(tr(R.string.canvas_still_in_saver), animatedCoversHeldWords(bothOn, powerSave = true))
        // Neither on: null.
        assertNull(animatedCoversHeldWords(bothOn, powerSave = false))
    }

    @Test fun canvasRowNamesReduceMotionWhenOnAndHeld() {
        val withReduce = canvasWords(bothOn.copy(reduceMotion = true), powerSave = false)
        assertTrue("canvas row names Reduce motion: $withReduce", withReduce.contains(tr(R.string.reduce_motion_is_on_so_it)))
        assertTrue("canvas row keeps its place: $withReduce", withReduce.startsWith(tr(R.string.settings_player_on_the_cover)))
        // Off switch still says Off even with Reduce motion on.
        assertEquals(tr(R.string.off), canvasWords(bothOff.copy(reduceMotion = true), powerSave = false))
        // Battery saver alone still says battery saver.
        val withSaver = canvasWords(bothOn, powerSave = true)
        assertTrue("canvas row names battery saver: $withSaver", withSaver.contains(tr(R.string.canvas_still_in_saver)))
        // Neither on: just the place.
        assertEquals(tr(R.string.settings_player_on_the_cover), canvasWords(bothOn, powerSave = false))
    }
}
