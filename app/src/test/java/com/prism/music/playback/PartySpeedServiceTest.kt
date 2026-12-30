package com.prism.music.playback

import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * Listen together (1.9.1 N6) in the playback service: at the session's speed and own pitch with no silence skipped, and all
 * of the listener's choices back after it, also when the service (or Prism) was closed in the middle of one.
 */
@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class PartySpeedServiceTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private var running: ServiceController<PlaybackService>? = null

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun started(): PlaybackService {
        val s = Robolectric.buildService(PlaybackService::class.java).create().also { running = it }.get()
        idle()
        return s
    }

    private fun stopped() { running?.let { runCatching { it.destroy() } }; running = null; PlaybackServices.running = null; idle() }

    @After fun tearDown() {
        c.player.partySpeed = null
        c.player.setMusicSpeed(1f); c.player.setMusicPitch(0); c.player.setEpisodeSpeed(1f)
        c.queue.followingHost = false
        c.queue.refusedHere = null
        stopped()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    private fun PlaybackService.plays(vararg songs: Song) { player.setMediaItems(songs.map { it.toMediaItem() }); idle() }
    private val PlaybackService.speed get() = player.playbackParameters.speed
    private val PlaybackService.pitch get() = player.playbackParameters.pitch
    private val one = Song("party000001", "One", durationSec = 20)
    private val two = Song("party000002", "Two", durationSec = 20)

    @Test fun theListenersSpeedAndPitchWaitAndComeBack() {
        val s = started()
        s.plays(one, two)
        c.player.setMusicSpeed(1.25f); c.player.setMusicPitch(3); idle()
        assertEquals(1.25f, s.speed)
        val pitch = s.pitch
        assertTrue(pitch > 1.1f)

        c.player.partySpeed = 1f; idle()
        assertEquals(1f, s.speed)
        assertEquals(1f, s.pitch)
        c.player.partySpeed = 1.004f; idle()
        assertEquals(1.004f, s.speed)
        assertEquals("its pitch isn't moved", 1f, s.pitch)
        // The next song plays at the session's too, and a pick made meanwhile waits for its end.
        s.player.seekToNextMediaItem(); idle()
        assertEquals(1.004f, s.speed)
        c.player.setMusicSpeed(1.5f); idle()
        assertEquals(1.004f, s.speed)

        c.player.partySpeed = null; idle()
        assertEquals(1.5f, s.speed)
        assertEquals(pitch, s.pitch)
    }

    @Test fun episodesTooAndTheirSilenceIsntSkipped() {
        runBlocking { c.settings.setSkipSilenceEpisodes(true); c.settings.flow.first { it.sound.skipSilenceEpisodes } }
        val s = started()
        s.plays(one.copy(id = "party000003", isEpisode = true))
        c.player.setEpisodeSpeed(1.5f); idle()
        assertEquals(1.5f, s.speed)
        assertTrue(s.player.skipSilenceEnabled)
        c.player.partySpeed = 1f; idle()
        assertEquals(1f, s.speed)
        assertFalse(s.player.skipSilenceEnabled)
        c.player.partySpeed = null; idle()
        assertEquals(1.5f, s.speed)
        assertTrue(s.player.skipSilenceEnabled)
    }

    /** The service goes and comes back in a session: still in it. Prism closed in one: nothing of it is left behind. */
    @Test fun closedInTheMiddle() {
        runBlocking { c.settings.setMusicDefaults(1.25f, 0); c.settings.flow.first { it.sound.musicSpeed == 1.25f } }
        c.player.setMusicSpeed(1.25f)
        started().plays(one)
        c.player.partySpeed = 1.003f
        stopped()
        val again = started()
        again.plays(one)
        assertEquals(1.003f, again.speed)
        stopped()
        // Prism starts anew: what's stored is all there is, and it's the listener's own.
        assertEquals("the setting wasn't touched", 1.25f, c.settings.current.sound.musicSpeed)
        val fresh = PlayerConnection(app, c)
        assertNull(fresh.partySpeed)
        c.player.partySpeed = null
        val s = started()
        s.plays(one)
        assertEquals(1.25f, s.speed)
    }

    /** A song that won't play here: a guest waits it out where it is; anyone else moves on to the next, as before. */
    @Test fun aGuestDoesntMoveOnFromASongThatWontPlay() {
        val s = started()
        s.plays(one, two)
        val broken = androidx.media3.exoplayer.ExoPlaybackException.createForSource(java.io.IOException("made up"), PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        c.player.partySpeed = 1f
        c.queue.followingHost = true
        repeat(8) { s.onPlayerError(broken); shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10)) }
        assertEquals(one.id, s.player.currentMediaItem?.mediaId)
        assertEquals(one.id, c.queue.refusedHere)
        assertEquals(Player.STATE_IDLE, s.player.playbackState)

        c.queue.followingHost = false
        c.player.partySpeed = null
        repeat(8) { if (s.player.currentMediaItem?.mediaId == one.id) { s.onPlayerError(broken); shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10)) } }
        assertEquals(two.id, s.player.currentMediaItem?.mediaId)
    }

    /** Review 8: a guest told to stop at the song's end does, and is moved on when the host says; the sleep timer's is kept apart. */
    @Test fun aGuestStopsAtTheSongsEndWhenTold() {
        val s = started()
        s.plays(one, two)
        c.player.partySpeed = 1f
        c.player.partyStops = true
        idle()
        assertTrue(s.player.pauseAtEndOfMediaItems)
        c.player.partyNext(5_000)
        idle()
        assertEquals(two.id, s.player.currentMediaItem?.mediaId)
        assertTrue("${s.player.currentPosition}", s.player.currentPosition in 4_900..5_100)
        assertTrue(s.player.playWhenReady)
        c.player.partySpeed = null
        idle()
        assertFalse("after the session it goes on by itself again", s.player.pauseAtEndOfMediaItems)
        c.player.setSleepEndOfSong(true)
        c.player.partySpeed = 1f
        c.player.partyStops = true
        c.player.partyStops = false
        idle()
        assertTrue("the sleep timer's stop stays", s.player.pauseAtEndOfMediaItems)
        c.player.setSleepEndOfSong(false)
        idle()
        assertFalse(s.player.pauseAtEndOfMediaItems)
    }

    /** Review 2nd round, 10: waiting at the song's end is over once anything moves it from there. */
    @Test fun waitingAtTheEndIsOverOnceItMoves() {
        val s = started()
        s.plays(one, two)
        c.player.partySpeed = 1f
        c.player.partyStops = true
        fun stoppedAtTheEnd() { c.player.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM); assertTrue(c.player.partyStopped) }
        stoppedAtTheEnd()
        c.player.follow(listOf(two), 1_000, "Made-up host", playing = false)
        idle()
        assertFalse("another song, loaded paused", c.player.partyStopped)
        stoppedAtTheEnd()
        c.player.seekTo(3_000)
        idle()
        assertFalse("sought while paused", c.player.partyStopped)
        stoppedAtTheEnd()
        c.player.partySpeed = null
        assertFalse("the session is over", c.player.partyStopped)
    }

    /** Review 3rd round, 3: at the end of the last song there's nowhere to go: it still waits there. A seek by a few seconds moves it. */
    @Test fun theLastSongsEndStaysTheEnd() {
        val s = started()
        s.plays(one)
        c.player.partySpeed = 1f
        c.player.partyStops = true
        c.player.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)
        c.player.partyNext(0)
        idle()
        assertTrue("no next song: still at the end", c.player.partyStopped)
        c.player.seekBy(-5_000)
        idle()
        assertFalse(c.player.partyStopped)
    }
}
