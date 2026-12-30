package com.prism.music

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.prefs.CrossfadeCurve
import com.prism.music.playback.MixEngine
import com.prism.music.playback.MixState
import com.prism.music.playback.ShiftProcessor
import com.prism.music.playback.Tempo
import com.prism.music.playback.Transition
import com.prism.music.playback.TransitionFx
import com.prism.music.playback.TransitionStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration

/**
 * I451 (#896): the listener's own transition starts where they put it, 12.7 s before the end of a 200 s song, in their style.
 * On their Bluetooth speaker the ending song's second player falls 75–199 ms behind while it plays along (their #825 log),
 * and 1.9.0 then put the blend off 2 s at a time and dropped the style. The second player here falls behind the same way,
 * and its sound passes through its shift, so what the engine moves really moves.
 */
@RunWith(RobolectricTestRunner::class)
class OwnTransitionTimingTest {
    private val context = ApplicationProvider.getApplicationContext<PrismApp>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val state = MixState()
    private val prefs = context.getSharedPreferences("mix_tempo", Context.MODE_PRIVATE)

    private fun item(id: String, listedMs: Long = LISTED) = MediaItem.Builder().setMediaId(id).setUri("https://example.invalid/$id")
        .setMediaMetadata(MediaMetadata.Builder().setDurationMs(listedMs).build()).build()

    private fun now() = SystemClock.elapsedRealtime()

    /** A player that plays on with the clock, and may fall behind: [slips], how long after it starts, and by how much (ms). */
    private inner class Fake(val label: String, startState: Int, val slips: List<Pair<Long, Long>> = emptyList()) {
        var items = listOf<MediaItem>()
        var index = 0
        private var base = 0L
        private var since = now()
        private var playedFrom = 0L
        var playWhenReady = true
            set(v) { hold(); field = v; if (running() && playedFrom == 0L) playedFrom = now() }
        var state = startState
            set(v) { hold(); field = v }
        var speed = 1f
            set(v) { hold(); field = v }
        var volume = 1f
        var released = false
        /** How long the player really plays the song, when that isn't its listed length. */
        var playsMs: Long? = null
        val seeks = ArrayList<Seek>()
        var onSeek: () -> Unit = {}

        fun duration(): Long = playsMs?.takeIf { index == 0 } ?: items.getOrNull(index)?.mediaMetadata?.durationMs ?: C.TIME_UNSET
        private fun running() = playWhenReady && state == Player.STATE_READY && !released
        private fun slipped() = if (playedFrom == 0L) 0L else slips.sumOf { (at, by) -> if (now() - playedFrom >= at) by else 0L }
        private fun place(): Long = if (running()) base + ((now() - since) * speed).toLong() else base
        fun position(): Long = (place() - slipped()).let { p -> duration().let { d -> if (d == C.TIME_UNSET) p else minOf(p, d) } }
        private fun hold() { base = place(); since = now() }
        private fun ended() = state == Player.STATE_READY && duration() != C.TIME_UNSET && position() >= duration()
        fun playbackState() = when { released -> Player.STATE_IDLE; ended() -> Player.STATE_ENDED; else -> state }
        fun isPlaying() = running() && !ended()
        fun moveTo(i: Int, ms: Long) { seeks += Seek(index, position(), i, ms); index = i; base = ms; since = now(); onSeek() }
        val mediaId: String? get() = items.getOrNull(index)?.mediaId

        val player: ExoPlayer = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { self, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args?.get(0)
                "toString" -> label
                "isPlaying" -> isPlaying()
                "getPlayWhenReady" -> playWhenReady
                "setPlayWhenReady" -> { playWhenReady = args!![0] as Boolean; null }
                "getPlaybackState" -> playbackState()
                "getCurrentMediaItem" -> items.getOrNull(index)
                "getCurrentMediaItemIndex" -> index
                "getMediaItemCount" -> items.size
                "getDuration" -> duration()
                "getCurrentPosition" -> position()
                "getNextMediaItemIndex" -> if (index + 1 < items.size) index + 1 else C.INDEX_UNSET
                "getMediaItemAt" -> items[args!![0] as Int]
                "getVolume" -> volume
                "setVolume" -> { volume = args!![0] as Float; null }
                "getPlaybackParameters" -> PlaybackParameters(speed)
                "setPlaybackParameters" -> { speed = (args!![0] as PlaybackParameters).speed; null }
                "getRepeatMode" -> Player.REPEAT_MODE_OFF
                "seekTo" -> {
                    if (args!!.size == 2) moveTo(args[0] as Int, args[1] as Long) else moveTo(index, args[0] as Long)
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

    private data class Seek(val fromIndex: Int, val fromMs: Long, val toIndex: Int, val toMs: Long)

    private val main = Fake("main", Player.STATE_READY)
    private val tails = ArrayList<Fake>()
    private val shifts = ArrayList<ShiftProcessor>()
    private val tailFxs = ArrayList<TransitionFx?>()
    private val mainFx = TransitionFx().apply { configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT)); flush() }
    private lateinit var engine: MixEngine

    private fun tail(shift: ShiftProcessor, fx: TransitionFx?, slips: List<Pair<Long, Long>>): ExoPlayer {
        shift.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT))
        shift.flush(AudioProcessor.StreamMetadata.Builder().setPositionOffsetUs(0).build())
        shifts += shift
        tailFxs += fx
        return Fake("tail ${tails.size}", Player.STATE_IDLE, slips).also { tails += it }.player
    }

    /** The own transition, with Crossfade off ([crossfade] null) or on (its length in ms), from [atMs] into the song. */
    private fun build(crossfade: Long? = null, tempoMatch: Boolean = false, slips: List<Pair<Long, Long>> = emptyList(), playsMs: Long = LISTED, atMs: Long = 150_000) {
        if (tempoMatch) prefs.edit()
            .putString("ending", Tempo(120.0, 5.0, 0, 200_000, 0, 198_000, fadeOutMs = 0, quietIntroMs = 0).encode())
            .putString("next", Tempo(124.0, 5.0, 0, 200_000, 0, 198_000, fadeOutMs = 0, quietIntroMs = 0).encode()).commit()
        main.items = listOf(item("ending"), item("next"), item("third"))
        main.playsMs = playsMs
        main.moveTo(0, atMs)
        main.seeks.clear()
        engine = MixEngine(
            main = main.player,
            scope = scope,
            tempo = context.container.mixTempo,
            mixMs = { crossfade },
            auto = { false },
            beatMatch = { tempoMatch },
            allowed = { _, _ -> true },
            scanFromPhone = {},
            buildTail = { tail(it, null, slips) },
            state = state,
            curve = { CrossfadeCurve.LINEAR },
            playlist = { "PL1" },
            custom = { p, a, b -> OWN.takeIf { p == "PL1" && a == "ending" && b == "next" } },
            mainFx = mainFx,
            buildFxTail = { s, fx -> tail(s, fx, slips) },
        )
        engine.start()
    }

    @Before fun clear() { prefs.edit().clear().commit(); ShadowLog.clear() }

    @After fun stop() { if (::engine.isInitialized) engine.release(); scope.cancel() }

    /** Runs on in 10 ms steps, the second player's sound passing through its shift as it plays, until [done]. */
    private fun runUntil(what: String, maxMs: Long = 60_000, done: () -> Boolean) {
        var waited = 0L
        while (!done()) {
            assertTrue("never: $what\n${mixLog()}", waited < maxMs)
            for ((i, t) in tails.withIndex()) if (t.isPlaying()) {
                val b = ByteBuffer.allocateDirect(480 * 2).order(ByteOrder.nativeOrder())
                repeat(480) { b.putShort(1000) }
                b.flip()
                shifts[i].queueInput(b)
                shifts[i].getOutput()
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); waited += 10
        }
    }

    private val handOver get() = main.seeks.firstOrNull { it.fromIndex == 0 && it.toIndex != 0 }
    private fun mixLog(): String = ShadowLog.getLogsForTag("PrismMix").joinToString("\n") { it.msg }

    /** Runs to the hand-over: where in the ending song that is. */
    private fun startsAt(): Long {
        runUntil("the hand-over") { handOver != null }
        assertEquals("next", main.mediaId)
        assertEquals("the second song comes in where it was set", OWN.inMs, handOver!!.toMs)
        return handOver!!.fromMs
    }

    private fun assertOnItsSpot() {
        val at = startsAt()
        assertTrue("started ${(LISTED - at) / 1000.0} s before the end, not 12.7\n${mixLog()}", at in OWN.outMs - 250..OWN.outMs + 250)
    }

    /** Their style's effects are on both players (dropped, it's a plain blend). */
    private fun assertInItsStyle() {
        assertNotNull("the ending song's effects\n${mixLog()}", tailFxs.last()?.asked)
        assertNotNull("the next song's effects\n${mixLog()}", mainFx.asked)
        assertFalse(mixLog(), mixLog().contains("plays as a plain blend"))
    }

    private fun runToTheEnd() {
        runUntil("the blend is done") { !engine.blending && tails.all { it.released } }
        assertEquals("next", main.mediaId)
        assertEquals(1f, main.volume)
    }

    @Test fun itStartsOnItsSpotWithCrossfadeOff() { build(); assertOnItsSpot(); assertInItsStyle(); runToTheEnd() }

    @Test fun itStartsOnItsSpotWithCrossfadeOn() { build(crossfade = 12_000); assertOnItsSpot(); assertInItsStyle(); runToTheEnd() }

    @Test fun itStartsOnItsSpotWithTempoMatchOn() {
        build(crossfade = 12_000, tempoMatch = true)
        assertOnItsSpot()
        assertInItsStyle()
        assertEquals("the own transition plays the next song at its own speed", 1f, main.speed)
        runToTheEnd()
    }

    /** Fails on 1.9.0: put off twice and the style dropped, 8.7 s before the end. */
    @Test fun onASpeakerItFallsBehindOnItStillStartsOnItsSpot() { build(slips = SPEAKER); assertOnItsSpot(); assertInItsStyle(); runToTheEnd() }

    /** The same with Crossfade and Match tempo on, as the report has it. Fails on 1.9.0 too. */
    @Test fun onThatSpeakerWithCrossfadeOnToo() {
        build(crossfade = 12_000, tempoMatch = true, slips = SPEAKER)
        assertOnItsSpot()
        assertInItsStyle()
    }

    /** It never stays in step, but it's close: at its spot, crossed over slowly, as it was after being put off twice. */
    @Test fun neverQuiteInStepItStillStartsOnItsSpot() {
        build(slips = (1L..30L).map { it * 700 to 60L })
        assertOnItsSpot()
        assertTrue(mixLog(), mixLog().contains("blending anyway, crossed over slowly"))
        assertInItsStyle()
        runToTheEnd()
    }

    /** The second player stopped to load right before the spot, over half a second behind: put off, not played twice. */
    @Test fun farBehindAtItsSpotItIsStillPutOff() {
        build(slips = listOf(4_000L to 600L, 8_000L to 600L))
        val at = startsAt()
        assertTrue("at $at ms\n${mixLog()}", at in OWN.outMs + 1_750..OWN.outMs + 2_250)
        runToTheEnd()
    }

    /** The song plays shorter than its listed length: still the same place in the music, and over before it ends. */
    @Test fun aSongShorterThanListed() {
        build(playsMs = 195_000)
        assertOnItsSpot()
        runToTheEnd()
        assertTrue("the ending song got to ${tails.last().position()} ms", tails.last().position() <= 195_000)
    }

    /** The next song isn't ready: the ending song plays on at full volume from the spot until it is. */
    @Test fun theNextSongNotReady() {
        build()
        main.onSeek = { main.state = Player.STATE_BUFFERING }
        assertOnItsSpot()
        val from = now()
        runUntil("two seconds of waiting") { now() - from >= 2_000 }
        assertEquals("the ending song isn't faded into nothing", 1f, tails.last().volume, 0.02f)
        main.state = Player.STATE_READY
        runToTheEnd()
    }

    /** Back 5 s while the two line up: lined up afresh, not with 5 s of silence in the second player. */
    @Test fun aJumpBackWhileLiningUpStartsAfresh() {
        build()
        runUntil("4 s before the spot") { main.position() >= OWN.outMs - 4_000 }
        val first = tails.size
        main.moveTo(0, main.position() - 5_000)
        main.seeks.clear()
        assertOnItsSpot()
        assertTrue("lined up with a new second player\n${mixLog()}", tails.size > first)
        assertInItsStyle()
        runToTheEnd()
    }

    /** Ahead to 1.5 s before the spot while the two line up: late, as when taken that close, and in its style. There was no blend. */
    @Test fun aJumpAheadWhileLiningUpStartsLateInItsStyle() {
        build()
        runUntil("lining up") { main.position() >= OWN.outMs - 7_800 }
        main.moveTo(0, OWN.outMs - 1_500)
        main.seeks.clear()
        val at = startsAt()
        assertTrue("at $at ms\n${mixLog()}", at in OWN.outMs + 4_500..OWN.outMs + 6_000)
        assertInItsStyle()
        runToTheEnd()
    }

    /** Paused for 3 s while the two line up: not a jump, the same second player goes on, on its spot. */
    @Test fun aPauseWhileLiningUpIsNotAJump() {
        build()
        runUntil("lining up") { main.position() >= OWN.outMs - 7_800 }
        val first = tails.size
        main.playWhenReady = false
        val from = now()
        runUntil("a pause") { now() - from >= 3_000 }
        main.playWhenReady = true
        assertOnItsSpot()
        assertEquals(mixLog(), first, tails.size)
        assertInItsStyle()
    }

    /** Jumped to 7 s before the spot on their speaker: it may start late, but there is one blend and it ends. */
    @Test fun aNearJumpOnTheirSpeakerStillBlendsOnce() {
        build(slips = SPEAKER, atMs = OWN.outMs - 7_000)
        val at = startsAt()
        assertTrue("at $at ms\n${mixLog()}", at in OWN.outMs - 250..OWN.outMs + 4_250)
        runToTheEnd()
        assertEquals("one hand-over", 1, main.seeks.count { it.fromIndex == 0 && it.toIndex == 1 })
    }

    /** Taken close to the spot, as when trying it out, but with time to get ready: on its spot. */
    @Test fun takenSevenSecondsBeforeItsSpot() { build(atMs = OWN.outMs - 7_000); assertOnItsSpot(); assertInItsStyle() }

    /** Taken too close to get ready in time: it starts late, but in their style (1.9.0 played a plain blend). */
    @Test fun takenTooCloseItStartsLateInItsStyle() {
        build(atMs = OWN.outMs - 1_000)
        val at = startsAt()
        assertTrue("at $at ms", at in OWN.outMs + 5_250..OWN.outMs + 5_750)
        assertInItsStyle()
        val first = tailFxs.last()!!.asked!!.ramps.minOf { it.atMs }
        assertTrue("its effects are placed for the new start: $first", first >= at - 1_000)
        runToTheEnd()
    }

    /** Its spot is only kept for their own transition, once the second player had time to get in step, and only when it's close. */
    @Test fun whenItsSpotIsKept() {
        assertTrue(MixEngine.staysOnItsSpot(own = true, leadMs = 9_000, d = -199))
        assertFalse("a blend of Prism's own", MixEngine.staysOnItsSpot(own = false, leadMs = 9_000, d = -199))
        assertFalse("little time to get in step", MixEngine.staysOnItsSpot(own = true, leadMs = 5_000, d = -199))
        assertFalse("far off", MixEngine.staysOnItsSpot(own = true, leadMs = 9_000, d = -600))
        assertFalse("not measured", MixEngine.staysOnItsSpot(own = true, leadMs = 9_000, d = null))
        assertEquals("time enough", 9_000, MixEngine.savedLeadMs(187_300, 160_000))
        assertEquals("taken 8 s before", 6_500, MixEngine.savedLeadMs(187_300, 179_300))
        assertEquals("taken just before", 5_000, MixEngine.savedLeadMs(187_300, 181_000))
    }

    private companion object {
        const val LISTED = 200_000L
        /** Made to leave 12.7 s before the end, over 10 s, as a bass swap. */
        val OWN = Transition(LISTED - 12_700, 5_000, 10_000, TransitionStyle.BASS_SWAP)
        /** The second player falls 100 ms behind twice, past the last moment 1.9.0 could still set it right each time. */
        val SPEAKER = listOf(3_700L to 100L, 6_100L to 100L)
    }
}
