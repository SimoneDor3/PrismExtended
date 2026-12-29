package com.prism.music.ui.player.live

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.playback.lyricShiftOf
import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveNow
import com.prism.music.sync.live.LiveRemote
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveSong
import com.prism.music.sync.live.LiveWhy
import com.prism.music.tr
import com.prism.music.ui.components.tickWhileShown
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The other device's player as the player's own parts use it (1.9.1, "playing on your other device"): what it plays, where
 * it is, and its buttons. The parts find it in [LocalAwayPlayer]; without one they are this phone's player's, as ever.
 */
@Stable
internal class AwayPlayer(
    private val live: LiveRemote,
    private val shown: () -> LiveNow,
    private val scope: CoroutineScope,
    /** Says a line in the app's usual way. */
    private val say: (String) -> Unit,
    private val time: () -> Long = LiveClock::steady,
) {
    val now: LiveNow get() = shown()
    val song: Song by derivedStateOf { shown().let { it.song.toSong(it.durationMs) } }

    // ------------------------------------------------------------ Its place

    /** Where it was just asked to go, until its own clock says so: the knob stays where it was let go. */
    private var asked by mutableStateOf<LiveClock?>(null)
    private var askedOver: LiveClock? = null
    private var seeks = 0

    /** The clock to draw by. */
    val clock: LiveClock get() = asked?.takeIf { askedOver === shown().clock } ?: shown().clock
    fun position(): Long = clock.position(time())

    fun seekTo(ms: Long) {
        val to = if (now.durationMs > 0) ms.coerceIn(0, now.durationMs) else ms.coerceAtLeast(0)
        val mine = ++seeks
        askedOver = now.clock
        asked = now.clock.copy(positionMs = to, at = time())
        scope.launch {
            val r = live.seekTo(to)
            report(r)
            if (r is LiveResult.Done) delay(SETTLE_MS)
            if (mine == seeks) asked = null
        }
    }

    fun seekBy(ms: Long) = seekTo(position() + ms)

    /** The listener's own lyric timing, as this phone has it ([KeepLyricTiming]). */
    var lyricShift by mutableLongStateOf(0L)
    /** The lyrics' time: the song's, moved by that. */
    fun lyricPosition(): Long = position() + lyricShift
    fun seekToLyric(ms: Long) { if (now.durationMs > 0) seekTo(ms - lyricShift) }

    // ------------------------------------------------------------ Its volume

    private var held by mutableStateOf<Float?>(null)
    private var turns = 0
    private var sent = -1
    /** 0 … 1: what the finger holds, else what the device says. */
    val volume: Float get() = held ?: ((now.volume ?: 0) / 100f)

    fun dragVolume(v: Float) {
        held = v.coerceIn(0f, 1f)
        val level = (v.coerceIn(0f, 1f) * 100).roundToInt()
        if (level == sent) return
        sent = level
        val mine = ++turns
        scope.launch {
            val r = live.setVolume(level)
            report(r)
            if (r !is LiveResult.Done && mine == turns) { held = null; sent = -1 }
        }
    }

    fun releaseVolume() {
        val mine = turns
        sent = -1
        scope.launch { delay(SETTLE_MS); if (mine == turns) held = null }
    }

    // ------------------------------------------------------------ Its buttons

    fun togglePlay() { val plays = now.playing; press { if (plays) live.pause() else live.play() } }
    fun next() = press { live.next() }
    fun previous() = press { live.previous() }
    fun playComing(index: Int, song: LiveSong) = press { live.playComing(index, song) }

    private fun press(act: suspend () -> LiveResult) { scope.launch { report(act()) } }

    private var saidAt: Long? = null
    private fun report(r: LiveResult) {
        val words = LiveWords.ofButton(r, now.device.name) ?: return
        // One message for a whole drag of the volume, or for a button pressed again and again.
        val t = time()
        if (saidAt?.let { t - it < SAID_MS } == true) return
        saidAt = t
        say(words)
    }

    private companion object {
        /** Its next report has come by then: what was asked isn't held past it. */
        const val SETTLE_MS = 1_500L
        const val SAID_MS = 4_000L
    }
}

/** The other device's player, over the player's parts drawn for it. Null: they are this phone's. */
internal val LocalAwayPlayer = staticCompositionLocalOf<AwayPlayer?> { null }

/** What a button that didn't work says, in plain words. */
internal object LiveWords {
    /** Play here: the player's own reason when it gave one. */
    fun ofPlayHere(r: LiveResult.Failed, device: String): String = r.words?.takeIf { it.isNotBlank() } ?: when (r.why) {
        LiveWhy.NO_ANSWER -> tr(R.string.live_no_answer, device)
        LiveWhy.STAYS -> tr(R.string.live_stays, device)
        LiveWhy.BUSY -> tr(R.string.live_busy)
        else -> tr(R.string.live_not_now)
    }

    /** The other buttons: null for nothing to say (done, or what was asked about is gone, which the screen shows itself). */
    fun ofButton(r: LiveResult, device: String): String? = when ((r as? LiveResult.Failed)?.why) {
        null, LiveWhy.GONE, LiveWhy.NOTHING_SHOWN -> null
        LiveWhy.NO_ANSWER -> tr(R.string.live_no_answer, device)
        else -> tr(R.string.live_not_now)
    }
}

/**
 * The other device's playhead, four times a second while it moves and Prism is on screen. Read it where it's drawn, as
 * [com.prism.music.ui.player.rememberPositionState].
 */
@Composable
internal fun rememberAwayPosition(away: AwayPlayer): State<Long> {
    val pos = remember(away) { mutableLongStateOf(away.position()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val clock = away.clock
    LaunchedEffect(away, clock, lifecycle) {
        pos.longValue = away.position()
        if (clock.speed != 0f) lifecycle.tickWhileShown(250) { pos.longValue = away.position() }
    }
    return pos
}

/**
 * Lyric timing for the other device's song as this phone has it: its own, and Settings' for every song (there's no video
 * here to lag). Read when the song or either of them changes, so the lyrics' clock only adds it.
 */
@Composable
internal fun KeepLyricTiming(away: AwayPlayer) {
    val offsets = LocalContainer.current.lyricOffsets
    val id = away.now.song.id
    val own = remember(id) { mutableLongStateOf(id?.let { offsets.getLong(it, 0L) } ?: 0L) }
    DisposableEffect(id) {
        val watch = SharedPreferences.OnSharedPreferenceChangeListener { p, key -> if (id != null && (key == null || key == id)) own.longValue = p.getLong(id, 0L) }
        offsets.registerOnSharedPreferenceChangeListener(watch)
        onDispose { offsets.unregisterOnSharedPreferenceChangeListener(watch) }
    }
    val shift = lyricShiftOf(own.longValue, LocalAppSettings.current.behavior.lyricsOffsetMs, videoLagMs = 0L)
    SideEffect { away.lyricShift = shift }
}

/**
 * The lyrics' time on the other device ([com.prism.music.ui.player.rememberLyricClock]'s for this phone's): its clock runs
 * by itself, so it's only read, each frame or every [everyMs], and only while it moves.
 */
@Composable
internal fun rememberAwayLyricClock(away: AwayPlayer, active: Boolean, everyMs: Long): State<Long> {
    val time = remember(away) { mutableLongStateOf(away.lyricPosition()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val clock = away.clock
    val rest = com.prism.music.ui.components.LocalFrameRest.current
    LaunchedEffect(away, clock, away.lyricShift, active, everyMs, lifecycle, rest) {
        time.longValue = away.lyricPosition()
        if (!active || clock.speed == 0f) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                if (everyMs > 0) { delay(everyMs); time.longValue = away.lyricPosition() }
                else { rest?.invoke(); withFrameNanos { time.longValue = away.lyricPosition() } }
            }
        }
    }
    return time
}
