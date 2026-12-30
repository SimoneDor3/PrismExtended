package com.prism.music

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.NoSampleRenderer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.test.core.app.ApplicationProvider
import com.prism.music.playback.MixEngine
import com.prism.music.playback.MixState
import com.prism.music.playback.PlaybackService
import com.prism.music.playback.PlaybackServices
import com.prism.music.playback.Transition
import com.prism.music.playback.TransitionStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.time.Duration

/**
 * #864: the sleep timer's "End of song" with Crossfade or Automix on. The engine moved the main player to the next song
 * before the song's end, so the player never got to the end it was told to pause at, and the music went on. Set through
 * [com.prism.music.playback.PlayerConnection] as the sleep timer sets it, against fake players that play on with the
 * clock and, as ExoPlayer does, pause at a song's end when told to.
 */
@RunWith(RobolectricTestRunner::class)
class SleepEndOfSongBlendTest {
    private val context = ApplicationProvider.getApplicationContext<PrismApp>()
    private val connection get() = context.container.player
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val state = MixState()

    private fun now() = SystemClock.elapsedRealtime()

    private inner class Fake(startState: Int, val isMain: Boolean = false) {
        var items = listOf<MediaItem>()
        var index = 0
        private var base = 0L
        private var since = now()
        var playWhenReady = true
            set(v) { hold(); field = v }
        var state = startState
            set(v) { hold(); field = v }
        var speed = 1f
            set(v) { hold(); field = v }
        var volume = 1f
        var released = false
        var repeat = Player.REPEAT_MODE_OFF
        var pauseAtEnd = false
        /** Songs the main player was moved to before their predecessor's end (a hand-over). */
        val handOvers = ArrayList<Pair<String?, Long>>()

        private fun duration() = items.getOrNull(index)?.mediaMetadata?.durationMs ?: C.TIME_UNSET
        private fun running() = playWhenReady && state == Player.STATE_READY && !released
        fun position(): Long {
            val p = if (running()) base + ((now() - since) * speed).toLong() else base
            return duration().let { d -> if (d == C.TIME_UNSET) p else minOf(p, d) }
        }
        private fun hold() { base = position(); since = now() }
        private fun ended() = !isMain && duration() != C.TIME_UNSET && position() >= duration()
        fun isPlaying() = running() && !ended()
        val mediaId get() = items.getOrNull(index)?.mediaId
        fun moveTo(i: Int, ms: Long) { index = i; base = ms; since = now() }

        /** The main player at a song's end: paused there if it was told to, else on to what's next. */
        fun step() {
            if (!isPlaying() || position() < duration()) return
            if (pauseAtEnd) {
                playWhenReady = false
                connection.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM)
            } else moveTo(if (repeat == Player.REPEAT_MODE_ONE) index else (index + 1) % items.size, 0)
        }

        val player: ExoPlayer = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { self, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.get(0)
                "toString" -> if (isMain) "main" else "tail"
                "isPlaying" -> isPlaying()
                "getPlayWhenReady" -> playWhenReady
                "setPlayWhenReady" -> { playWhenReady = args!![0] as Boolean; null }
                "getPlaybackState" -> when { released -> Player.STATE_IDLE; ended() -> Player.STATE_ENDED; else -> state }
                "getCurrentMediaItem" -> items.getOrNull(index)
                "getCurrentMediaItemIndex" -> index
                "getMediaItemCount" -> items.size
                "getDuration" -> duration()
                "getCurrentPosition" -> position()
                "getNextMediaItemIndex" -> when {
                    repeat == Player.REPEAT_MODE_ONE -> index
                    index + 1 < items.size -> index + 1
                    else -> C.INDEX_UNSET
                }
                "getMediaItemAt" -> items[args!![0] as Int]
                "getVolume" -> volume
                "setVolume" -> { volume = args!![0] as Float; null }
                "getPlaybackParameters" -> PlaybackParameters(speed)
                "setPlaybackParameters" -> { speed = (args!![0] as PlaybackParameters).speed; null }
                "getRepeatMode" -> repeat
                "getPauseAtEndOfMediaItems" -> pauseAtEnd
                "setPauseAtEndOfMediaItems" -> { pauseAtEnd = args!![0] as Boolean; null }
                "seekTo" -> {
                    if (args!!.size == 2) { handOvers += mediaId to position(); moveTo(args[0] as Int, args[1] as Long) }
                    else moveTo(index, args[0] as Long)
                    null
                }
                "setMediaItem" -> { items = listOf(args!![0] as MediaItem); index = 0; null }
                "prepare" -> { state = Player.STATE_READY; null }
                "release" -> { playWhenReady = false; released = true; null }
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    java.lang.Integer.TYPE -> 0
                    java.lang.Long.TYPE -> 0L
                    java.lang.Float.TYPE -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
    }

    private val main = Fake(Player.STATE_READY, isMain = true)
    private val tails = ArrayList<Fake>()
    private var crossfade: Long? = 6_000L
    private var automix = false
    private var saved: Transition? = null
    private var engine: MixEngine? = null

    private fun item(id: String) = MediaItem.Builder().setMediaId(id).setUri("https://example.invalid/$id")
        .setMediaMetadata(MediaMetadata.Builder().setDurationMs(DUR).build()).build()

    private fun start(atMs: Long = 150_000) {
        main.items = listOf(item("one"), item("two"), item("three"))
        main.moveTo(0, atMs)
        connection.testPlayer = main.player
        engine = MixEngine(
            main = main.player, scope = scope, tempo = context.container.mixTempo, mixMs = { crossfade }, auto = { false },
            beatMatch = { false }, allowed = { _, _ -> true }, scanFromPhone = {},
            buildTail = { Fake(Player.STATE_IDLE).also { tails += it }.player }, state = state,
            playlist = { "PL" }, custom = { _, from, _ -> saved.takeIf { from == "one" } }, automix = { automix },
        ).also { it.start() }
    }

    private fun run(ms: Long) {
        var left = ms
        while (left > 0) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); main.step(); left -= 10 }
    }

    private fun runUntil(what: String, maxMs: Long = 60_000, done: () -> Boolean) {
        var waited = 0L
        while (!done()) { assertTrue("never: $what", waited < maxMs); run(10); waited += 10 }
    }

    /** Plays on past the song's end: it has to have stopped there, whole, with nothing of a blend left. */
    private fun assertStopsAtTheEndOf(id: String) {
        runUntil("the song's end") { !main.playWhenReady || main.mediaId != id }
        assertEquals("still on the song that ended: ${main.handOvers}", id, main.mediaId)
        assertEquals("at its very end", DUR, main.position())
        assertFalse("the timer is done", connection.sleepEndOfSong.value)
        assertFalse(main.pauseAtEnd)
        assertAllNormal()
        run(10_000)
        assertFalse("it stays stopped", main.isPlaying())
    }

    private fun assertAllNormal() {
        assertTrue("no second player left", tails.all { it.released })
        assertEquals(1f, main.volume)
        assertEquals(1f, main.speed)
        assertNull(state.mark.value)
        assertNull(state.blend.value)
    }

    @Before fun clear() {
        context.getSharedPreferences("mix_tempo", Context.MODE_PRIVATE).edit().clear().commit()
        connection.setSleepTimer(0)
    }

    @After fun stop() {
        connection.setSleepEndOfSong(false)
        engine?.release()
        connection.testPlayer = null
        scope.cancel()
    }

    @Test fun withCrossfadeTheSongPlaysToItsEndAndStops() {
        start()
        connection.setSleepEndOfSong(true)
        assertStopsAtTheEndOf("one")
        assertTrue("no second player was ever made", tails.isEmpty())
        assertNull("the listener asked for it: no refusal to explain", state.why.value)
    }

    @Test fun withAutomixTheSongPlaysToItsEndAndStops() {
        automix = true
        start()
        connection.setSleepEndOfSong(true)
        assertStopsAtTheEndOf("one")
        assertTrue(tails.isEmpty())
    }

    @Test fun theListenersOwnTransitionWaitsToo() {
        crossfade = null
        saved = Transition(outMs = 185_000, inMs = 0, lengthMs = 5_000, style = TransitionStyle.SMOOTH)
        start()
        connection.setSleepEndOfSong(true)
        assertStopsAtTheEndOf("one")
    }

    @Test fun aBlendAlreadyPlannedIsDropped() {
        start()
        runUntil("the second player is made") { tails.isNotEmpty() }
        connection.setSleepEndOfSong(true)
        run(200)
        assertAllNormal()
        assertStopsAtTheEndOf("one")
        assertEquals("none made again", 1, tails.size)
    }

    /** The ending song's scan landing then plans nothing either (it moves a blend that's coming). */
    @Test fun aScanLandingMeanwhilePlansNoBlend() {
        start()
        runUntil("the second player is made") { tails.isNotEmpty() }
        connection.setSleepEndOfSong(true)
        context.getSharedPreferences("mix_tempo", Context.MODE_PRIVATE).edit()
            .putString("one", com.prism.music.playback.Tempo(120.0, 5.0, 0, 196_000, 0, 195_000, fadeOutMs = 0, quietIntroMs = 0).encode()).commit()
        assertStopsAtTheEndOf("one")
        assertEquals("none made again", 1, tails.size)
    }

    @Test fun aBlendBeingLinedUpIsDropped() {
        start()
        runUntil("the second player plays along") { tails.any { it.isPlaying() } }
        connection.setSleepEndOfSong(true)
        run(200)
        assertAllNormal()
        assertStopsAtTheEndOf("one")
    }

    /** Once the next song is the one shown and heard, "this song" is that one: the blend finishes, and it stops at its end. */
    @Test fun setDuringABlendItStopsAtTheEndOfTheSongComingIn() {
        start()
        runUntil("the hand-over") { main.mediaId == "two" }
        connection.setSleepEndOfSong(true)
        runUntil("the blend is done") { tails.all { it.released } && main.volume == 1f }
        main.moveTo(1, 150_000)
        assertStopsAtTheEndOf("two")
    }

    @Test fun withRepeatOneItStopsOnceAndCrossfadeStaysOut() {
        main.repeat = Player.REPEAT_MODE_ONE
        start()
        connection.setSleepEndOfSong(true)
        assertStopsAtTheEndOf("one")
        assertTrue(tails.isEmpty())
    }

    /** Repeat one kept the blend away by itself; switched off again, End of song still has to. */
    @Test fun withRepeatOneSwitchedOffAgainItStillStops() {
        main.repeat = Player.REPEAT_MODE_ONE
        start()
        connection.setSleepEndOfSong(true)
        run(5_000)
        main.repeat = Player.REPEAT_MODE_OFF
        assertStopsAtTheEndOf("one")
    }

    @Test fun turnedOffAgainTheBlendIsPlannedAfresh() {
        start()
        runUntil("the second player is made") { tails.isNotEmpty() }
        val at = state.mark.value!!.startMs
        connection.setSleepEndOfSong(true)
        run(1_000)
        assertNull("no crossfade mark on the bar meanwhile", state.mark.value)
        assertAllNormal()
        connection.setSleepEndOfSong(false)
        runUntil("the blend") { main.mediaId == "two" }
        assertEquals(2, tails.size)
        assertTrue("where it would have been ($at): ${main.handOvers}", main.handOvers.single().second in at - 200..at + 600)
        assertNotNull(state.into.value)
    }

    @Test fun turnedOffLateTheBlendIsShorterNotLost() {
        start(atMs = 185_000)
        connection.setSleepEndOfSong(true)
        runUntil("too near the blend at 194 s to get ready for it") { main.position() >= 190_000 }
        assertTrue("nothing planned meanwhile", tails.isEmpty())
        connection.setSleepEndOfSong(false)
        runUntil("the blend") { main.mediaId == "two" }
        assertEquals("one", main.handOvers.single().first)
        assertTrue("after its usual 194 s, before the end: ${main.handOvers}", main.handOvers.single().second in 194_500..198_600)
    }

    @Test fun playedOnAfterwardsTheNextSongsBlendAgain() {
        start()
        connection.setSleepEndOfSong(true)
        assertStopsAtTheEndOf("one")
        main.playWhenReady = true
        runUntil("on to the next song") { main.mediaId == "two" }
        main.moveTo(1, 150_000)
        runUntil("a blend again") { main.mediaId == "three" }
        assertEquals("two", main.handOvers.last().first)
        assertTrue(main.handOvers.last().second < DUR)
    }

    // ------------------------------------------------------------------ The real player

    /** Android may stop the service and start it again: the new player is told too (the player still shows the timer as set). */
    @Test fun aNewPlaybackServicesPlayerIsToldToo() {
        fun service() = Robolectric.buildService(PlaybackService::class.java).create()
        val first = service()
        connection.setSleepEndOfSong(true)
        assertTrue(PlaybackServices.playerForTest!!.pauseAtEndOfMediaItems)
        first.destroy()
        assertTrue("still set, as the player shows", connection.sleepEndOfSong.value)
        val second = service()
        try {
            assertTrue("the new player stops at the song's end", second.get().player.pauseAtEndOfMediaItems)
            connection.setSleepEndOfSong(false)
            assertFalse(second.get().player.pauseAtEndOfMediaItems)
        } finally { second.destroy() }
    }

    /** Media3's own part, which the fake above copies: repeat one pauses at the song's end too, for the sleep timer's reason. */
    @Test fun exoPlayerPausesAtTheEndWithRepeatOne() {
        // ExoPlayer wants a renderer; one that plays nothing leaves the song to its clock.
        val noSound = object : NoSampleRenderer() {
            override fun getName() = "none"
            override fun render(positionUs: Long, elapsedRealtimeUs: Long) = Unit
        }
        val player = ExoPlayer.Builder(context) { _, _, _, _, _ -> arrayOf<Renderer>(noSound) }.build()
        try {
            val reasons = ArrayList<Int>()
            player.addListener(object : Player.Listener {
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { if (!playWhenReady) reasons += reason }
            })
            connection.testPlayer = player
            player.setMediaSource(SilenceMediaSource(2_000_000))
            player.repeatMode = Player.REPEAT_MODE_ONE
            connection.setSleepEndOfSong(true)
            player.prepare()
            player.play()
            val until = System.nanoTime() + 20_000_000_000L
            while (player.playWhenReady && System.nanoTime() < until) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
                Thread.sleep(2)
            }
            assertEquals(listOf(Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM), reasons)
            assertTrue("at the end, not round again: ${player.currentPosition}", player.currentPosition >= 1_990)
        } finally {
            connection.testPlayer = null
            player.release()
        }
    }

    private companion object { const val DUR = 200_000L }
}
