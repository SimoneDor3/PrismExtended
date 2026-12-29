package com.prism.music

import android.os.Looper
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.Song
import com.prism.music.playback.PlaybackService
import com.prism.music.playback.PlaybackServices
import com.prism.music.playback.queueItems
import com.prism.music.ui.tv.TvSettingAction
import com.prism.music.ui.tv.tvSoundRows
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/**
 * I441 (#887, Fire TV): leaving with Back can stop the music (off by default). Only Back on the TV's Home does it:
 * another app or the screensaver over Prism, a recreated screen, and Back from another place or page do not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class TvStopOnBackTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private var service: ServiceController<PlaybackService>? = null
    private var screen: ActivityScenario<TvActivity>? = null
    private val title = "Stop the music when you leave with Back"

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Before fun setUp() = runBlocking {
        // The screen's own controller has no service to reach here; the test builds the service itself.
        shadowOf(app as android.app.Application).declareComponentUnbindable(android.content.ComponentName(app, PlaybackServices.target(app)))
        app.container.settings.editNow { it.clear() }
        app.container.settings.setOnboarded(true)
        app.container.settings.setTvWelcomed()
        withTimeout(5_000) { app.container.settings.stored.first { it.tv.welcomed } }
        Unit
    }

    @After fun tearDown() {
        screen?.let { runCatching { it.close() } }
        service?.let { runCatching { it.destroy() } }
        PlaybackServices.running = null
        runBlocking { app.container.settings.editNow { it.clear() } }
        idle()
    }

    private fun row() = tvSoundRows(app.container.settings.current, app.container.settings).firstOrNull { it.setting.title == title }

    private fun turnOn() {
        val row = row()
        assertNotNull("the TV's Sound settings have the row", row)
        assertEquals("off as it comes", false, row!!.setting.on)
        (row.action as TvSettingAction.Flip).set(true)
        runBlocking { withTimeout(5_000) { app.container.settings.stored.first { s -> tvSoundRows(s, app.container.settings).any { it.setting.title == title && it.setting.on == true } } } }
        idle()
    }

    private fun playing(): PlaybackService {
        val s = Robolectric.buildService(PlaybackService::class.java).create()
        service = s
        idle()
        s.get().player.setMediaItems(queueItems(listOf(Song("tvback00001", "A made-up song", durationSec = 200)), emptySet()))
        s.get().player.prepare()
        s.get().player.play()
        idle()
        assertNotEquals(Player.STATE_IDLE, s.get().player.playbackState)
        return s.get()
    }

    private fun open(): ActivityScenario<TvActivity> = ActivityScenario.launch(TvActivity::class.java).also { screen = it; compose.waitForIdle() }

    private fun back(scenario: ActivityScenario<TvActivity>) {
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        idle()
    }

    @Test fun backOnHomeStopsTheMusicAndLeaves() {
        turnOn()
        val s = playing()
        val scenario = open()
        var finishing = false
        scenario.onActivity { a ->
            a.onBackPressedDispatcher.onBackPressed()
            finishing = a.isFinishing
        }
        idle()
        assertTrue("Prism is left", finishing)
        assertEquals(Player.STATE_IDLE, s.player.playbackState)
        assertFalse(s.player.playWhenReady)
        assertEquals("the queue is kept", 1, s.player.mediaItemCount)
    }

    @Test fun asItComesBackLeavesAndTheMusicPlaysOn() {
        val s = playing()
        back(open())
        assertNotEquals(Player.STATE_IDLE, s.player.playbackState)
        assertTrue(s.player.playWhenReady)
    }

    @Test fun anotherAppOrARecreatedScreenDoesNotStopIt() {
        turnOn()
        val s = playing()
        val scenario = open()
        scenario.moveToState(Lifecycle.State.CREATED) // Home, the screensaver, another app
        idle()
        scenario.moveToState(Lifecycle.State.RESUMED)
        scenario.recreate() // rotation, language, font
        compose.waitForIdle()
        assertNotEquals(Player.STATE_IDLE, s.player.playbackState)
        assertTrue(s.player.playWhenReady)
    }

    @Test fun backFromAnotherPlaceOnlyGoesHome() {
        turnOn()
        val s = playing()
        val scenario = open()
        compose.onNodeWithTag("tv_nav/LIBRARY", useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        compose.onNodeWithTag("tv_place/LIBRARY").assertExists()
        compose.waitForIdle()
        back(scenario)
        compose.waitForIdle()
        var finishing = true
        scenario.onActivity { finishing = it.isFinishing }
        assertFalse(finishing)
        assertTrue(s.player.playWhenReady)
    }
}
