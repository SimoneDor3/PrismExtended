package desktop.ui.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveNow
import com.prism.music.sync.live.LiveRemote
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveWhy
import com.prism.music.tr
import com.prism.music.ui.components.LocalHiddenByPlayer
import desktop.player.PlayerState
import desktop.ui.lyrics.LyricsLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/**
 * The phone's player as this computer's own player bar, full player and mini player draw it (1.9.1, "playing on your
 * other device"): its song as a [PlayerState] ([state]), where it is ([position]), and its buttons, which act there.
 */
@Stable
class AwayPlayer internal constructor(
    private val live: LiveRemote,
    private val shown: () -> LiveNow,
    private val scope: CoroutineScope,
    /** Says a line in plain words. */
    private val say: (String) -> Unit,
    /** The listener's own lyric timing for a song, as this computer has it (from the phone, by sync). */
    private val ownShift: (String) -> Long = { 0L },
    private val time: () -> Long = LiveClock::steady,
) {
    val now: LiveNow get() = shown()
    val device: String get() = shown().device.name
    val song: Song by derivedStateOf { shown().let { it.song.toSong(it.durationMs) } }
    val coming: List<Song> by derivedStateOf { shown().coming.map { it.toSong() } }

    /** A file or a feed's episode of the phone's has no YouTube id: it can't be liked. */
    val canLike: Boolean get() = shown().song.id != null
    /** Its length isn't known (a live station, or a song just starting): there's no place in it to go to. */
    val lengthKnown: Boolean get() = shown().durationMs > 0
    val hasVolume: Boolean get() = shown().volume != null

    /**
     * For what draws this computer's own [PlayerState]. Its place is the one its clock started from, so it changes with a
     * seek and not with every moment: the moving one is [position].
     */
    val state: PlayerState by derivedStateOf {
        val n = shown()
        PlayerState(
            queue = listOf(song), index = 0, playing = n.playing, buffering = n.buffering, positionMs = clock.positionMs,
            durationMs = n.durationMs, volume = volume, speed = clock.speed.takeIf { it > 0f } ?: 1f,
        )
    }

    // ------------------------------------------------------------ Its place

    /** Where it was just asked to go, until its own clock says so: the knob stays where it was let go. */
    private var asked by mutableStateOf<LiveClock?>(null)
    private var askedOver: LiveClock? = null
    private var seeks = 0

    /** The clock to draw by. It stands still while the phone is paused, or loading. */
    val clock: LiveClock get() = asked?.takeIf { askedOver === shown().clock } ?: shown().clock
    val moves: Boolean get() = shown().playing && clock.speed != 0f
    fun position(): Long = clock.position(time())

    fun seekTo(ms: Long) {
        if (!lengthKnown) return
        val to = ms.coerceIn(0, now.durationMs)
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

    /** The song's own lyric timing (Settings' for every song is added where the lyrics are drawn). */
    val lyricShift: Long by derivedStateOf { shown().song.id?.let(ownShift) ?: 0L }

    /**
     * Its lyrics, looked up here by [loader]. The lookup goes by the song's length too, and keeps what it finds: a song just
     * starting says its length a moment later, so it's waited for, but not longer than [LENGTH_WAIT_MS].
     * Nothing once the phone has gone on to another song: that one is asked for by itself.
     */
    fun lyrics(loader: LyricsLoader) = LyricsLoader { asked ->
        if (asked.isEpisode) return@LyricsLoader null
        if (asked.durationSec == 0) {
            withTimeoutOrNull(LENGTH_WAIT_MS) { snapshotFlow { lengthKnown || song.id != asked.id }.first { it } }
            if (song.id != asked.id) return@LyricsLoader null
        }
        loader.load(song.takeIf { it.id == asked.id } ?: asked)
    }

    // ------------------------------------------------------------ Its volume

    private var held by mutableStateOf<Float?>(null)
    private var turns = 0
    private var sent = -1
    private var beforeMute = 0.5f
    /** 0 to 1: where it was just put, else what the phone says. */
    val volume: Float get() = held ?: ((shown().volume ?: 0) / 100f)

    fun setVolume(v: Float) {
        if (!hasVolume) return
        val to = v.coerceIn(0f, 1f)
        held = to
        val level = (to * 100).roundToInt()
        if (level == sent) return
        sent = level
        val mine = ++turns
        scope.launch {
            val r = live.setVolume(level)
            report(r)
            // Not taken: back at once. Taken: its next report has come by then.
            if (r is LiveResult.Done) delay(SETTLE_MS)
            if (mine == turns) { held = null; sent = -1 }
        }
    }

    fun toggleMute() {
        if (volume > 0.001f) { beforeMute = volume; setVolume(0f) } else setVolume(beforeMute)
    }

    // ------------------------------------------------------------ Its buttons

    fun togglePlay() { if (now.playing) pause() else play() }
    fun play() = press { live.play() }
    fun pause() = press { live.pause() }
    fun next() = press { live.next() }
    fun previous() = press { live.previous() }
    /** Plays the song at [index] of what comes next, as it's shown now. */
    fun playComing(index: Int) { now.coming.getOrNull(index)?.let { s -> press { live.playComing(index, s) } } }

    private fun press(act: suspend () -> LiveResult) { scope.launch { report(act()) } }

    private var saidAt: Long? = null
    private fun report(r: LiveResult) {
        val words = LiveWords.ofButton(r, device) ?: return
        // One message for a whole drag of the volume, or for a button pressed again and again.
        val t = time()
        if (saidAt?.let { t - it < LiveScreens.SAID_MS } == true) return
        saidAt = t
        say(words)
    }

    internal companion object {
        /** Its next report has come by then: what was asked isn't held past it. */
        const val SETTLE_MS = 1_500L
        const val LENGTH_WAIT_MS = 4_000L
    }
}

/** What a button that didn't work says, in plain words (the phone's). */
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
 * The phone's playhead, four times a second while it moves and the window isn't minimized. Read it where it's drawn: only
 * that is drawn again.
 */
@Composable
internal fun rememberAwayPosition(away: AwayPlayer): State<Long> {
    val pos = remember(away) { mutableLongStateOf(away.position()) }
    val clock = away.clock
    val runs = away.moves && !LocalHiddenByPlayer.current()
    // A new song, a seek, or back on screen: its place is right from the first frame.
    remember(away, clock, runs) { pos.longValue = away.position() }
    if (runs) LaunchedEffect(away, clock) { while (true) { delay(TICK_MS); pos.longValue = away.position() } }
    return pos
}

private const val TICK_MS = 250L
