package com.prism.music

import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import com.prism.music.data.prefs.AppSettings
import com.prism.music.playback.PauseOnDuckFocus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 1.8.9.5 (I41, #627): "Pause for navigation voice" — on a transient may-duck focus loss,
 * Prism pauses and resumes when focus returns with the setting on, lowers volume with it off,
 * and preserves call / permanent-loss / delayed-focus / manual-pause behavior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PauseOnDuckFocusTest {

    private class FakeControls(
        override var playWhenReady: Boolean = true,
        override var playbackState: Int = Player.STATE_READY,
    ) : PauseOnDuckFocus.Controls {
        var pauses = 0
        var plays = 0
        var lowered = false
        var listener: Player.Listener? = null

        override fun pause() {
            pauses++
            playWhenReady = false
            listener?.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        }

        override fun play() {
            plays++
            playWhenReady = true
            listener?.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS)
        }

        override fun setDucked(ducked: Boolean) {
            lowered = ducked
        }

        fun userPause() {
            playWhenReady = false
            listener?.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        }

        fun userPlay() {
            playWhenReady = true
            listener?.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        }
    }

    private class FakeFocusPort(var nextResult: Int = AudioManager.AUDIOFOCUS_REQUEST_GRANTED) : PauseOnDuckFocus.FocusPort {
        var requests = 0
        var abandons = 0
        var lastWillPauseWhenDucked: Boolean? = null
        var onChange: ((Int) -> Unit)? = null

        override fun request(willPauseWhenDucked: Boolean, onChange: (Int) -> Unit): Int {
            requests++
            lastWillPauseWhenDucked = willPauseWhenDucked
            this.onChange = onChange
            return nextResult
        }

        override fun abandon() {
            abandons++
        }
    }

    private fun make(
        settingOn: () -> Boolean,
        playing: Boolean = true,
        requestResult: Int = AudioManager.AUDIOFOCUS_REQUEST_GRANTED,
    ): Triple<PauseOnDuckFocus, FakeControls, FakeFocusPort> {
        val controls = FakeControls(playWhenReady = playing)
        val port = FakeFocusPort(requestResult)
        val focus = PauseOnDuckFocus(port, settingOn, controls)
        controls.listener = focus
        focus.sync()
        return Triple(focus, controls, port)
    }

    @Test fun defaultIsOff() {
        assertFalse(AppSettings().behavior.pauseOnDuck)
    }

    @Test fun mayDuckPausesWithSettingOnAndResumesOnGain() {
        val (focus, controls, port) = make(settingOn = { true })
        assertEquals(1, port.requests)
        assertEquals(true, port.lastWillPauseWhenDucked)
        assertTrue(controls.playWhenReady)

        focus.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertFalse("must pause on may-duck loss", controls.playWhenReady)
        assertFalse("must not duck volume when pausing", controls.lowered)
        assertEquals(1, controls.pauses)

        focus.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue("must resume when focus returns", controls.playWhenReady)
        assertEquals(1, controls.plays)
    }

    @Test fun mayDuckLowersWithSettingOffAndRestoresOnGain() {
        val (focus, controls, port) = make(settingOn = { false })
        assertEquals(false, port.lastWillPauseWhenDucked)

        focus.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertTrue("must keep playing when setting is off", controls.playWhenReady)
        assertTrue("must lower volume when setting is off", controls.lowered)
        assertEquals(0, controls.pauses)

        focus.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(controls.playWhenReady)
        assertFalse("volume must restore on focus gain", controls.lowered)
    }

    @Test fun transientLossForCallPausesAndResumes() {
        val (focus, controls, _) = make(settingOn = { true })
        focus.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertFalse(controls.playWhenReady)

        focus.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue(controls.playWhenReady)
    }

    @Test fun permanentLossPausesAndDoesNotResume() {
        val (focus, controls, port) = make(settingOn = { true })
        focus.onFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertFalse(controls.playWhenReady)
        assertTrue(port.abandons >= 1)

        focus.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse("permanent loss must not auto-resume", controls.playWhenReady)
    }

    @Test fun delayedFocusHoldsUntilGain() {
        val (focus, controls, _) = make(settingOn = { true }, requestResult = AudioManager.AUDIOFOCUS_REQUEST_DELAYED)
        assertFalse("delayed focus pauses until granted", controls.playWhenReady)

        focus.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertTrue("delayed focus resumes on gain", controls.playWhenReady)
    }

    @Test fun alreadyPausedStaysPausedAfterMayDuckAndGain() {
        val (focus, controls, _) = make(settingOn = { true }, playing = false)
        focus.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertFalse(controls.playWhenReady)

        focus.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse("must not start playing if user had paused", controls.playWhenReady)
    }

    @Test fun manualPauseCancelsPendingResume() {
        val (focus, controls, port) = make(settingOn = { true })
        focus.onFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertFalse(controls.playWhenReady)

        controls.userPause()
        assertTrue(port.abandons >= 1)

        focus.onFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse("manual pause must cancel auto-resume", controls.playWhenReady)
    }

    @Test fun platformRequestSetsWillPauseWhenDuckedAndKeepsMusicAttributes() {
        val req = PauseOnDuckFocus.PlatformFocus.buildRequest(
            willPauseWhenDucked = true,
            handler = Handler(Looper.getMainLooper()),
            onChange = {},
        )
        assertTrue(req.willPauseWhenDucked())
        assertTrue(req.acceptsDelayedFocusGain())
        assertEquals(AudioManager.AUDIOFOCUS_GAIN, req.focusGain)
        assertEquals(AudioAttributes.USAGE_MEDIA, req.audioAttributes.usage)
        assertEquals(AudioAttributes.CONTENT_TYPE_MUSIC, req.audioAttributes.contentType)
    }
}
