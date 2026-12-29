package com.prism.music.playback

import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.tr
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * Song after song that won't play, in the real service with the real player (1.9.1, hands on: YouTube refused everything, and
 * Prism skipped 43 songs in 4 minutes). Files that aren't there stand for the refused songs.
 */
@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class RefusedRunServiceTest {
    private val c get() = ApplicationProvider.getApplicationContext<PrismApp>().container
    private var running: ServiceController<PlaybackService>? = null

    private fun pass(ms: Long = 20) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms)); Thread.sleep(2) }
    private fun soon(what: String, ok: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!ok()) { check(System.nanoTime() < until) { "timed out waiting for $what" }; pass() }
    }

    private val songs = (1..30).map { Song("local:gone%02d".format(it), "Gone $it", durationSec = 200) }

    private val said = java.util.Collections.synchronizedList(ArrayList<String>())
    private val ear = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).also { s -> s.launch { c.player.errors.collect { said += it } } }

    private fun started(n: Int = 30): Player {
        val s = Robolectric.buildService(PlaybackService::class.java).create().also { running = it }.get()
        pass()
        s.player.setMediaItems(songs.take(n).map { it.toMediaItem().buildUpon().setUri("file:///not/here/${it.id.takeLast(2)}.m4a").build() })
        s.player.playWhenReady = true
        s.player.prepare()
        return s.player
    }

    @After fun tearDown() {
        ear.cancel()
        running?.let { runCatching { it.destroy() } }; running = null
        PlaybackServices.running = null
        pass()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    @Test fun itStopsAfterTenAndPlayTriesAgain() {
        val p = started()
        soon("the stop") { !p.playWhenReady }
        assertEquals("the tenth song", 9, p.currentMediaItemIndex)
        repeat(300) { pass(50) }
        assertEquals("and there it stays", 9, p.currentMediaItemIndex)
        assertTrue("says so: $said", said.last() == tr(R.string.stopped_after_many_refusals))
        // Play: ten more tries.
        p.prepare(); p.play()
        soon("the next stop") { !p.playWhenReady }
        assertEquals(18, p.currentMediaItemIndex)
    }

    @Test fun aPauseBetweenTwoOfThemHolds() {
        val p = started()
        soon("the first one refused") { p.playbackState == Player.STATE_IDLE && p.playerError != null }
        p.pause()
        soon("the next song") { p.currentMediaItemIndex >= 1 }
        repeat(20) { pass() }
        assertFalse("paused by the listener, still paused", p.playWhenReady)
    }

    /** Hands on: the button said Play while Prism went from one refused song to the next, so it couldn't be stopped. */
    @Test fun thePlayersButtonPausesWhileItMovesOn() {
        val p = started()
        c.player.testPlayer = p as androidx.media3.exoplayer.ExoPlayer
        try {
            soon("the first one refused") { p.playbackState == Player.STATE_IDLE && p.playerError != null }
            c.player.refreshForTest()
            assertTrue("shown as loading, so its button is Pause", c.player.buffering.value && c.player.playAsked.value)
            c.player.togglePlay(loadingCounts = true)
            assertFalse(p.playWhenReady)
            soon("the next song") { p.currentMediaItemIndex >= 1 }
            repeat(20) { pass() }
            assertFalse("and it stays paused", p.playWhenReady)
            assertFalse("not loading any more: Play", c.player.buffering.value && c.player.playAsked.value)
            c.player.togglePlay(loadingCounts = true)
            assertTrue("Play plays", p.playWhenReady)
        } finally { c.player.testPlayer = null }
    }

    @Test fun songsNeverHeardArentRecentlyPlayed() {
        val p = started(4)
        soon("the last one") { p.currentMediaItemIndex == 3 }
        repeat(30) { pass() }
        val recent = runBlocking { songs.take(4).mapNotNull { c.db.songs().get(it.id) }.filter { it.lastPlayed > 0 } }
        assertTrue("$recent", recent.isEmpty())
    }
}
