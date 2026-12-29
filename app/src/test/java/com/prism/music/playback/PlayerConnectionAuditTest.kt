package com.prism.music.playback

import android.media.AudioDeviceInfo
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.NetworkState
import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.shadows.AudioDeviceInfoBuilder
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Duration

/** 1.9.1 audit, B6, B7, B9 and B10, in [PlayerConnection]. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class PlayerConnectionAuditTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private var running: ServiceController<PlaybackService>? = null
    private lateinit var player: ExoPlayer

    private val one = Song("audit000001", "One", durationSec = 200)
    private val two = Song("audit000002", "Two", durationSec = 200)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun started(): PlaybackService {
        val s = Robolectric.buildService(PlaybackService::class.java).create().also { running = it }.get()
        idle()
        return s
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flowOf(owner: Any, type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }.get(owner) as MutableStateFlow<T>

    @Before fun setUp() {
        runBlocking { c.settings.editNow { it.clear() } }
        player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
        player.addListener(c.player)
    }

    @After fun tearDown() {
        c.player.setSleepTimer(0)
        c.player.setOutput(null)
        c.dj.setOn(false)
        c.queue.counterparts.remove(one.id)
        player.removeListener(c.player)
        c.player.testPlayer = null
        player.release()
        running?.let { runCatching { it.destroy() } }; running = null
        PlaybackServices.running = null
        idle()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    /** B6: the output picked in the device sheet is the new player's too when the service starts again. */
    @Test fun aNewPlayerGoesByThePickedOutput() {
        val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
        val s = started()
        val real = s.player
        val pointedAt = ArrayList<AudioDeviceInfo?>()
        val seen = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
            if (method.name == "setPreferredAudioDevice") pointedAt += args[0] as AudioDeviceInfo?
            try { method.invoke(real, *(args ?: emptyArray())) } catch (e: InvocationTargetException) { throw e.targetException }
        } as ExoPlayer
        c.player.detach()
        c.player.setOutput(speaker)
        val field = PlaybackService::class.java.getDeclaredField("player").apply { isAccessible = true }
        field.set(s, seen)
        try {
            c.player.attach(s)
            assertEquals(listOf<AudioDeviceInfo?>(speaker), pointedAt)
            // None picked: the player is left to follow the system.
            c.player.setOutput(null)
            pointedAt.clear()
            c.player.detach()
            c.player.attach(s)
            assertTrue("$pointedAt", pointedAt.isEmpty())
        } finally {
            c.player.detach()
            field.set(s, real)
            c.player.attach(s)
        }
    }

    /** B7: a sleep timer whose end went by while the phone slept (its wait stood still) doesn't stop the music next morning. */
    @Test fun aSleepTimerOfLastNightIsOver() {
        player.setMediaItems(listOf(one.toMediaItem(), two.toMediaItem()))
        player.pause()
        c.player.setSleepTimer(1)
        flowOf<Long>(c.player, PlayerConnection::class.java, "_sleepAt").value = System.currentTimeMillis() - 8 * 3_600_000L
        idle()
        player.play()
        assertEquals(0L, c.player.sleepAt.value)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(2))
        assertTrue("still playing", player.playWhenReady)
    }

    @Test fun aSleepTimerStillToComeStays() {
        player.setMediaItems(listOf(one.toMediaItem(), two.toMediaItem()))
        player.play()
        c.player.setSleepTimer(1)
        idle()
        val at = c.player.sleepAt.value
        player.pause()
        player.play()
        assertEquals(at, c.player.sleepAt.value)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61))
        assertFalse("its end pauses", player.playWhenReady)
        assertEquals(0L, c.player.sleepAt.value)
    }

    /** B9: DJ mode is for the queue it was turned on in, not for a host's songs, a queue put back or First steps' song. */
    @Test fun djModeEndsWithItsQueue() {
        val saved = """{"songs":[{"id":"audit000001","title":"One"},{"id":"audit000002","title":"Two"}],"index":0,"positionMs":0,"title":"Before"}"""
        assertTrue(c.player.hasSongs(saved))
        val others = mapOf<String, () -> Unit>(
            "follow" to { c.player.follow(listOf(one, two), 0, "Made-up host", playing = false) },
            "bringBack" to { c.player.bringBack(saved, null) },
            "bringBack, nothing there" to { c.player.bringBack(null, null) },
            "cue" to { c.player.cue(one) },
        )
        for ((name, start) in others) {
            c.dj.setOn(true)
            start()
            assertFalse(name, c.dj.onNow || c.dj.on.value)
        }
    }

    /** B10: a video found after mobile data began doesn't bring the Video button back. */
    @Test fun aVideoFoundLateStaysOffOnMobileData() {
        val online = flowOf<Boolean>(c.network, NetworkState::class.java, "_online")
        val metered = flowOf<Boolean>(c.network, NetworkState::class.java, "_metered")
        val was = online.value to metered.value
        c.settings.setDataSaver(true)
        c.settings.setNoVideoOnData(true)
        runBlocking { withTimeout(10_000) { c.settings.flow.first { it.dataSaver && it.behavior.noVideoOnData } } }
        try {
            metered.value = false
            val s = started()
            // On Wi-Fi: the look for its video begins (and waits for the main thread).
            s.player.setMediaItems(listOf(one.toMediaItem()))
            assertFalse(c.player.videoOffOnData.value)
            online.value = true
            metered.value = true
            c.player.recheckVideo()
            assertTrue(c.player.videoOffOnData.value)
            c.queue.counterparts[one.id] = "auditvideo1"
            idle()
            assertFalse("the button stays gray", c.player.videoAvailable.value)
            // Back on Wi-Fi it's there.
            metered.value = false
            c.player.recheckVideo()
            assertTrue(c.player.videoAvailable.value)
        } finally {
            online.value = was.first
            metered.value = was.second
        }
    }
}
