package com.prism.music.playback

import android.content.Context
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player

/**
 * Settings → Playback → "Pause for navigation voice" (1.8.9.5, I41 #627, off by default):
 * when another app (Google Maps, Waze, Android Auto navigation, voice assistant) requests
 * transient duckable audio focus (`AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK`), Prism pauses the
 * music and resumes once focus returns instead of lowering the volume.
 *
 * Media3's built-in `AudioFocusManager` only pauses on duck when `contentType == SPEECH`,
 * which would mislabel music to the platform (spatialization, Dolby, EQ, Android Auto).
 * So while this setting is on, `PlaybackService` passes `handleAudioFocus = false` to
 * ExoPlayer (keeping `USAGE_MEDIA` + `CONTENT_TYPE_MUSIC`) and hands audio focus to this
 * class, which requests focus with `setWillPauseWhenDucked(true)` and
 * `setAcceptsDelayedFocusGain(true)`. When the setting is off, this class is not attached
 * and ExoPlayer handles audio focus natively as before.
 */
class PauseOnDuckFocus(
    private val focus: FocusPort,
    private val pauseOnDuck: () -> Boolean,
    private val controls: Controls,
) : Player.Listener {

    /** What [PauseOnDuckFocus] needs from the player. */
    interface Controls {
        val playWhenReady: Boolean
        val playbackState: Int
        fun pause()
        fun play()
        /** Called only if a may-duck focus loss arrives while [pauseOnDuck] is false (default ducking). */
        fun setDucked(ducked: Boolean) {}
    }

    /** Thin seam over Android's [AudioManager] focus API (swapped out in unit tests). */
    interface FocusPort {
        fun request(willPauseWhenDucked: Boolean, onChange: (Int) -> Unit): Int
        fun abandon()
    }

    private var hasFocus = false
    private var resumeOnGain = false
    private var ducked = false
    /** The `playWhenReady` our own [Controls.pause] / [Controls.play] is about to report. */
    private var expectPlayWhenReady: Boolean? = null
    private var released = false

    /** Synchronizes focus with the player's current state (call right after attaching). */
    fun sync() {
        if (released) return
        if (controls.playWhenReady && activeState(controls.playbackState)) {
            requestFocus()
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (released) return
        if (expectPlayWhenReady == playWhenReady) {
            expectPlayWhenReady = null
            return
        }
        expectPlayWhenReady = null
        if (playWhenReady) {
            resumeOnGain = false
            if (activeState(controls.playbackState)) requestFocus()
        } else {
            // The listener paused manually (or playback was stopped): do not auto-resume on next gain.
            resumeOnGain = false
            clearDuck()
            abandonFocus()
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (released) return
        if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
            resumeOnGain = false
            clearDuck()
            abandonFocus()
        } else if (controls.playWhenReady && !hasFocus && !resumeOnGain) {
            requestFocus()
        }
    }

    /** Handles an [AudioManager.OnAudioFocusChangeListener] callback. */
    fun onFocusChange(focusChange: Int) {
        if (released) return
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                clearDuck()
                if (resumeOnGain) {
                    resumeOnGain = false
                    if (!controls.playWhenReady && activeState(controls.playbackState)) {
                        expectPlayWhenReady = true
                        controls.play()
                        AudioDiagnostics.log("state", "playing on: audio focus returned")
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                resumeOnGain = false
                clearDuck()
                abandonFocus()
                if (controls.playWhenReady) {
                    expectPlayWhenReady = false
                    controls.pause()
                    AudioDiagnostics.log("state", "paused: audio focus lost")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasFocus = false
                clearDuck()
                if (controls.playWhenReady) {
                    resumeOnGain = true
                    expectPlayWhenReady = false
                    controls.pause()
                    AudioDiagnostics.log("state", "paused: transient audio focus loss")
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (pauseOnDuck()) {
                    hasFocus = false
                    clearDuck()
                    if (controls.playWhenReady) {
                        resumeOnGain = true
                        expectPlayWhenReady = false
                        controls.pause()
                        AudioDiagnostics.log("state", "paused: navigation voice (may-duck focus loss)")
                    }
                } else {
                    if (!ducked) {
                        ducked = true
                        controls.setDucked(true)
                    }
                }
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        resumeOnGain = false
        clearDuck()
        abandonFocus()
    }

    private fun requestFocus() {
        if (hasFocus) return
        when (focus.request(willPauseWhenDucked = pauseOnDuck(), onChange = ::onFocusChange)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                hasFocus = true
                resumeOnGain = false
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                hasFocus = false
                resumeOnGain = true
                if (controls.playWhenReady) {
                    expectPlayWhenReady = false
                    controls.pause()
                }
            }
            else -> {
                hasFocus = false
                resumeOnGain = false
                if (controls.playWhenReady) {
                    expectPlayWhenReady = false
                    controls.pause()
                }
            }
        }
    }

    private fun abandonFocus() {
        hasFocus = false
        focus.abandon()
    }

    private fun clearDuck() {
        if (ducked) {
            ducked = false
            controls.setDucked(false)
        }
    }

    private fun activeState(state: Int): Boolean =
        state != Player.STATE_IDLE && state != Player.STATE_ENDED

    /** Real Android [AudioManager] implementation (API 26+, matches Prism's `minSdk = 26`). */
    class PlatformFocus(context: Context, private val handler: Handler = Handler(Looper.getMainLooper())) : FocusPort {
        private val audioManager = context.getSystemService(AudioManager::class.java)
        private var currentRequest: AudioFocusRequest? = null

        override fun request(willPauseWhenDucked: Boolean, onChange: (Int) -> Unit): Int {
            val am = audioManager ?: return AudioManager.AUDIOFOCUS_REQUEST_FAILED
            val req = buildRequest(willPauseWhenDucked, handler, onChange)
            currentRequest = req
            return runCatching { am.requestAudioFocus(req) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        }

        override fun abandon() {
            val req = currentRequest ?: return
            currentRequest = null
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }

        companion object {
            internal fun buildRequest(
                willPauseWhenDucked: Boolean,
                handler: Handler,
                onChange: (Int) -> Unit,
            ): AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    PlatformAudioAttributes.Builder()
                        .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                        .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setWillPauseWhenDucked(willPauseWhenDucked)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener({ change -> onChange(change) }, handler)
                .build()
        }
    }
}
