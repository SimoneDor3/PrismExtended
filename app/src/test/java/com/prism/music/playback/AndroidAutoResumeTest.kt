package com.prism.music.playback

import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import java.io.File

/**
 * 1.8.9.5 (I203, #741): Android Auto didn't bring back the last song after reconnecting. The service comes up for the car,
 * the car asks to resume ([MediaLibraryService.MediaLibrarySession.Callback.onPlaybackResumption]), and the queue saved
 * before must be what it gets; and a service that ends because the car went away must not leave an empty queue behind.
 */
@RunWith(RobolectricTestRunner::class)
class AndroidAutoResumeTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private var service: ServiceController<PlaybackService>? = null
    private val queueFile get() = File(app.filesDir, "queue.json")
    private val songs = (0 until 4).map { Song("car$it", "Car $it", durationSec = 200) }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun saved(index: Int = 2, positionMs: Long = 61_000) =
        InnerTube.json.encodeToString(SavedQueue.serializer(), SavedQueue(songs, index, positionMs, "Road trip"))

    @Before fun setUp() {
        queueFile.delete()
        File(app.filesDir, "queue-place.json").delete()
    }

    @After fun tearDown() {
        service?.let { runCatching { it.destroy() } }
        service = null
        PlaybackServices.running = null
        queueFile.delete()
        File(app.filesDir, "queue-place.json").delete()
        idle()
    }

    private fun startService(): PlaybackService {
        val s = Robolectric.buildService(PlaybackService::class.java).create()
        service = s
        idle()
        return s.get()
    }

    private fun callback(s: PlaybackService) =
        Class.forName(PlaybackService::class.java.name + "\$LibraryCallback")
            .getDeclaredConstructor(PlaybackService::class.java).apply { isAccessible = true }
            .newInstance(s) as MediaLibraryService.MediaLibrarySession.Callback

    /** The car (Android Auto's own package) asks the restarted service to resume: it gets the saved queue and place. */
    @Test fun theCarsResumeGetsTheSavedQueueAndPosition() {
        queueFile.writeText(saved())
        val s = startService()
        val gearhead = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            "com.google.android.projection.gearhead", 1, 1, 0, 0, false, Bundle.EMPTY, true,
        )
        val session = s.onGetSession(gearhead)!!
        val asked = callback(s).onPlaybackResumption(session, gearhead, true)
        val until = System.currentTimeMillis() + 15_000
        while (!asked.isDone) {
            assertTrue("timed out waiting for the resume", System.currentTimeMillis() < until)
            idle(); Thread.sleep(20)
        }
        val r = asked.get()
        assertEquals(songs.map { it.id }, r.mediaItems.map { it.mediaId })
        assertEquals(2, r.startIndex)
        assertEquals(61_000L, r.startPositionMs)
        assertTrue(r.startPositionMs != C.TIME_UNSET)
    }

    /**
     * The car started the service, nothing was restored or played, then the car left and the service ended: its last
     * save used to write an empty queue over the saved one, so the next reconnect found nothing.
     */
    @Test fun aServiceThatEndsEmptyKeepsTheSavedQueue() {
        startService()
        // The queue as the last run left it, arriving after this service came up empty.
        queueFile.writeText(saved())
        service!!.destroy()
        service = null
        PlaybackServices.running = null
        idle()
        val after = InnerTube.json.decodeFromString(SavedQueue.serializer(), queueFile.readText())
        assertEquals(songs.map { it.id }, after.songs.map { it.id })
        assertEquals(2, after.index)
    }

    /** Second read: a queue the listener cleared right before the service ends is saved cleared (not brought back). */
    @Test fun aQueueClearedByTheListenerStaysCleared() {
        val s = startService()
        s.player.setMediaItems(songs.map { it.toMediaItem() }, 1, 7_000)
        idle()
        s.player.clearMediaItems()
        service!!.destroy()
        service = null
        PlaybackServices.running = null
        idle()
        val after = InnerTube.json.decodeFromString(SavedQueue.serializer(), queueFile.readText())
        assertEquals(emptyList<String>(), after.songs.map { it.id })
    }

    /** A queue that was played and then ended with the service is still saved as it was (the usual path). */
    @Test fun aServiceThatPlayedSavesItsQueueWhenItEnds() {
        val s = startService()
        s.player.setMediaItems(songs.map { it.toMediaItem() }, 1, 7_000)
        idle()
        service!!.destroy()
        service = null
        PlaybackServices.running = null
        idle()
        val after = InnerTube.json.decodeFromString(SavedQueue.serializer(), queueFile.readText())
        assertEquals(songs.map { it.id }, after.songs.map { it.id })
        assertEquals(1, after.index)
    }
}
