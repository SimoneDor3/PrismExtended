package com.prism.music.playback

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AddToQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * 1.9.1: getting the next song ready waits while the playing one loads. Each skip waited on a thread of its own and none
 * was told to stop, so a run of quick skips on a slow connection took every background thread: the next setting saved
 * waited for one (found as a test that hung), and songs skipped past were still looked up.
 */
@RunWith(RobolectricTestRunner::class)
class PrefetchWaitsTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private var service: ServiceController<PlaybackService>? = null

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Suppress("UNCHECKED_CAST")
    private fun buffering(on: Boolean) {
        val f = c.player.javaClass.declaredFields.first { it.name == "_buffering" }.apply { isAccessible = true }
        (f.get(c.player) as MutableStateFlow<Boolean>).value = on
    }

    @After fun tearDown() {
        buffering(false)
        service?.let { runCatching { it.destroy() } }
        service = null
        PlaybackServices.running = null
        idle()
        runBlocking { withTimeoutOrNull(10_000) { c.settings.editNow { it.clear() } } }
    }

    @Test fun quickSkipsWhileASongLoadsLeaveThreadsForTheRest() {
        val s = Robolectric.buildService(PlaybackService::class.java).create().also { service = it }.get()
        idle()
        val p = s.player
        p.setMediaItems((0 until 90).map { Song("skip%07d".format(it), "Song $it").toMediaItem() }, 0, 0)
        idle()
        repeat(80) {
            buffering(true)
            p.seekToNextMediaItem()
            idle()
        }
        buffering(true)
        // The test's clock stands still, so a wait that holds its thread holds it for good.
        Thread.sleep(600)
        // The old waits held 38 threads here, and all 64 in the run that hung.
        val held = Thread.getAllStackTraces().values.count { s -> s.any { it.className.contains("PlaybackService\$prefetchNext") } }
        assertTrue("threads held by songs skipped past: $held", held <= 3)
        val saved = runBlocking {
            withTimeoutOrNull(8_000) {
                c.settings.setAddToQueue(AddToQueue.NEXT_IN_ORDER)
                c.settings.flow.first { it.behavior.addToQueue == AddToQueue.NEXT_IN_ORDER }
            }
        }
        assertNotNull("a setting is saved while the skipped songs' waits are on", saved)
    }

    @Test fun aWaitEndsWhenItsJobIsCancelledAndWhenTheSongPlays() = runBlocking {
        buffering(true)
        val scope = CoroutineScope(Dispatchers.Default)
        val cancelled = scope.launch { c.waitForPlaying("other000001") }
        delay(500)
        assertTrue("it waits while the song loads", cancelled.isActive)
        cancelled.cancel()
        assertNotNull(withTimeoutOrNull(2_000) { cancelled.join() })
        val waits = scope.async { c.waitForPlaying("other000001") }
        delay(400)
        assertTrue(waits.isActive)
        buffering(false)
        assertNotNull("over once it plays", withTimeoutOrNull(2_000) { waits.await() })
    }
}
