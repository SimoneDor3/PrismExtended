package com.prism.music

import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.test.core.app.ApplicationProvider
import com.prism.music.playback.PlaybackService
import com.prism.music.playback.PlaybackServices
import com.prism.music.playback.sing.Sing
import com.prism.music.playback.sing.VocalStemProcessor
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.InterruptedIOException

/** What Sing holds is let go of: its networks after a while, a song's download at once, its thread with the player. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(UnstableApi::class)
class SingLetGoTest {
    private val c get() = ApplicationProvider.getApplicationContext<PrismApp>().container

    @After fun tearDown() {
        TestHooks.singEngineFails = false
        alwaysReady(false)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun soon(what: String, ok: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!ok()) { check(System.nanoTime() < until) { "timed out waiting for $what" }; idle(); Thread.sleep(2) }
    }

    /** "Get songs ready while Sing is off". */
    private fun alwaysReady(on: Boolean) {
        c.settings.setSingAlwaysReady(on)
        soon("the setting") { c.settings.current.singAlwaysReady == on }
    }

    @Test fun theNetworksGoOnlyWhenNothingNeedsThem() {
        fun go(working: Boolean, on: Boolean, busy: Boolean = false, waiting: Boolean = false) = Sing.mayRelease(working, on, busy, waiting)
        assertTrue("Sing off", go(working = false, on = false))
        assertTrue("songs got ready with Sing off, and none left", go(working = true, on = false))
        assertFalse("Sing on", go(working = true, on = true))
        assertFalse("a song in hand", go(working = true, on = false, busy = true))
        assertFalse("a song waiting", go(working = true, on = false, waiting = true))
    }

    @Test fun switchedOffTheNetworksGoWithSongsGotReadyToo() {
        alwaysReady(true)
        val sing = Sing(c)
        sing.setOn(true)
        assertFalse(sing.releasing)
        sing.setOn(false)
        assertTrue(sing.releasing)
    }

    @Test fun songsGotReadyWithSingNeverOnLetTheNetworksGo() {
        alwaysReady(true)
        TestHooks.singEngineFails = true // the engine counts as there
        val sing = Sing(c)
        sing.prepare(emptyList())
        soon("the networks' end") { sing.releasing }
    }

    /** A download that would start after Sing let go of its song (its link took a while to look up) doesn't. */
    @Test fun aLateDownloadDoesNotStart() {
        fun writer(key: String): CacheWriter {
            val bytes = ByteArray(1_000)
            val spec = DataSpec.Builder().setUri("https://example.com/$key").setKey(key).setLength(bytes.size.toLong()).build()
            return CacheWriter(CacheDataSource(c.playerCache, ByteArrayDataSource(bytes)), spec, null, null)
        }
        val sing = Sing(c)
        writer("sing-in-time").also(sing::downloading).cache()
        assertTrue(c.playerCache.isCached("sing-in-time", 0, 1_000))
        sing.letGoNow()
        assertThrows(InterruptedIOException::class.java) { writer("sing-late").also(sing::downloading).cache() }
        assertFalse(c.playerCache.isCached("sing-late", 0, 1_000))
    }

    /** The player's end is its Sing thread's too. */
    @Test fun thePlayersEndEndsItsSingThread() {
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            idle()
            val made = PlaybackService::class.java.getDeclaredField("vocalsMade").apply { isAccessible = true }.get(service.get()) as Lazy<*>
            assertTrue("the player has Sing's processor", made.isInitialized())
            val thread = VocalStemProcessor::class.java.getDeclaredField("aligner").apply { isAccessible = true }.get(made.value) as Thread
            assertTrue(thread.isAlive)
            service.destroy()
            idle()
            thread.join(5_000)
            assertFalse(thread.isAlive)
        } finally {
            PlaybackServices.running = null
        }
    }
}
