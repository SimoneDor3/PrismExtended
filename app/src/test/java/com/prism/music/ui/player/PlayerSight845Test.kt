package com.prism.music.ui.player

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.prism.music.AppContainer
import com.prism.music.closeAfterTest
import com.prism.music.ui.theme.LocalContainer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * #845, second read: the player counts as seen only while its own screen is up and resumed. Prism's other screens
 * (the lock screen's player, Recognize, a widget's settings) kept the app "visible" with the player behind them, so
 * loops and music videos' sync measures went on that nobody could see. A video in its own small window is seen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerSight845Test {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @org.junit.After fun close() = made.closeAfterTest()

    @Test fun seenOnlyWhileUpAndResumed() {
        assertTrue(PlayerSight.seen(shown = true, state = Lifecycle.State.RESUMED))
        assertFalse("another of Prism's screens over it", PlayerSight.seen(shown = true, state = Lifecycle.State.STARTED))
        assertFalse("the screen off", PlayerSight.seen(shown = true, state = Lifecycle.State.CREATED))
        assertFalse("the player closed", PlayerSight.seen(shown = false, state = Lifecycle.State.RESUMED))
    }

    @Test fun aVideoInItsSmallWindowIsSeen() {
        assertTrue(PlayerSight.seen(shown = false, state = Lifecycle.State.STARTED, pip = true))
        assertFalse("the screen off", PlayerSight.seen(shown = true, state = Lifecycle.State.CREATED, pip = true))
    }

    /** A player screen tells the app as its activity pauses and resumes, and as it closes. */
    @Test fun thePlayerScreenTellsTheAppWhenItIsSeen() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.currentState = Lifecycle.State.RESUMED
        val shown = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides c, androidx.lifecycle.compose.LocalLifecycleOwner provides owner) {
                TellsPlayerInSight(shown.value)
            }
        }
        compose.waitForIdle()
        assertTrue("up and resumed", c.playerShown.value)
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        assertFalse("paused: the lock screen's player over it", c.playerShown.value)
        compose.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertTrue("back", c.playerShown.value)
        shown.value = false
        compose.waitForIdle()
        assertFalse("closed", c.playerShown.value)
    }

    /** Third read, 4: an activity made anew overlaps the old one; the old one leaving hid the new one's player. */
    @Test fun oneScreenLeavingDoesntHideTheOneThatTookItsPlace() {
        fun screen() = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this).also { it.currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        val old = screen()
        val new = screen()
        val oldUp = mutableStateOf(true)
        val newUp = mutableStateOf(false)
        val newShown = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides c) {
                if (oldUp.value) CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides old) { TellsPlayerInSight(true) }
                if (newUp.value) CompositionLocalProvider(androidx.lifecycle.compose.LocalLifecycleOwner provides new) { TellsPlayerInSight(newShown.value) }
            }
        }
        compose.waitForIdle()
        assertTrue(c.playerShown.value)
        newUp.value = true
        compose.waitForIdle()
        oldUp.value = false
        compose.waitForIdle()
        assertTrue("the new one is still seen", c.playerShown.value)
        newShown.value = false
        compose.waitForIdle()
        assertFalse("until it goes too", c.playerShown.value)
    }
}
