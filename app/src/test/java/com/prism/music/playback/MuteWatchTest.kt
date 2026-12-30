package com.prism.music.playback

import android.content.Context
import android.media.AudioManager
import android.os.Looper
import android.provider.Settings
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.Song
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** "Pause when muted" (#157): the phone's volume at 0 pauses the music, unless it plays on a speaker or TV. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MuteWatchTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val audio = context.getSystemService(AudioManager::class.java)
    private lateinit var player: ExoPlayer
    private var watch: MuteWatch? = null
    private var casting = false

    @Before fun playing() {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 5, 0)
        player = ExoPlayer.Builder(context).build()
        player.setMediaItem(Song("mute1", "Song").toMediaItem())
        player.playWhenReady = true
        watch = MuteWatch(context, player, casting = { casting }) { true }.also { it.update() }
    }

    @After fun end() { watch?.release(); player.release() }

    private fun volume(v: Int) {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
        context.contentResolver.notifyChange(Settings.System.CONTENT_URI, null)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun mutedItPausesAndTurnedUpItPlaysOn() {
        volume(0)
        assertFalse(player.playWhenReady)
        volume(5)
        assertTrue(player.playWhenReady)
    }

    /** Casting starts with many turning the phone down: the TV went quiet with it. */
    @Test fun onASpeakerOrTvThePhonesVolumeDoesNotPause() {
        casting = true
        volume(0)
        assertTrue("paused on the TV", player.playWhenReady)
    }
}
