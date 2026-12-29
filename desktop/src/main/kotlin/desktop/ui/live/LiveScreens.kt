package desktop.ui.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveNow
import com.prism.music.sync.live.LiveRemote
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveState
import desktop.os.MediaButton
import desktop.player.PlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What this computer's windows show of the phone (1.9.1, I379): its song in the player bar and the mini player ([bar]),
 * the one line over this computer's own song ([also]), and whether it's there for the full player ([there]). One for the
 * whole app, so every window agrees. It follows [LiveRemote.state] without its flickers: a moment with nothing (between
 * two songs there, a window just back on screen) takes nothing away.
 */
@Stable
class LiveScreens(
    private val live: LiveRemote,
    /** This computer's own player: what plays here always wins. */
    private val here: StateFlow<PlayerState>,
    private val scope: CoroutineScope,
    ownShift: (String) -> Long = { 0L },
    private val time: () -> Long = LiveClock::steady,
) {
    private var state by mutableStateOf(live.state.value)
    /** The last song shown: what's drawn while it leaves. */
    private var last by mutableStateOf(live.state.value.now)
    private var playsHere by mutableStateOf(here.value.heard())

    /** The phone's song has the player bar: nothing plays here. */
    val bar: Boolean by derivedStateOf { state is LiveState.Elsewhere && !playsHere }
    /** It plays too, beside this computer's own. */
    val also: Boolean by derivedStateOf { state is LiveState.Also }
    /** Play here is bringing the music over. */
    var moving by mutableStateOf(false)
        private set
    /** There's something to show in the phone's full player. */
    val there: Boolean by derivedStateOf { state.now != null || moving }
    /** Its player; null until something has been shown. */
    val away: AwayPlayer? by derivedStateOf { if (last == null) null else player }
    private val player by lazy { AwayPlayer(live, { last!! }, scope, ::say, ownShift, time) }

    /** What didn't work, in plain words, for a moment. */
    var message by mutableStateOf<String?>(null)
        private set
    private var said = 0
    private fun say(words: String) {
        message = words
        val mine = ++said
        scope.launch { delay(SAID_MS); if (mine == said) message = null }
    }

    /** Follows the phone while one of Prism's windows shows ([shown]); hidden, what was shown waits. */
    suspend fun follow(shown: Flow<Boolean>) = coroutineScope {
        launch { here.map { it.heard() }.distinctUntilChanged().collect { playsHere = it } }
        shown.distinctUntilChanged().collectLatest { if (it) followShown() }
    }

    private suspend fun followShown() {
        // Hidden, the link lets go of the phone, and takes a moment to find it again: what was shown waits that long.
        // Seen again, only the moment between two songs is waited for.
        val since = time()
        var seen = false
        live.state.collectLatest { s ->
            val now: LiveNow? = s.now
            if (now != null) { seen = true; last = now; state = s; return@collectLatest }
            if (state.now == null) { state = s; return@collectLatest }
            val left = (if (seen) time() + GAP_MS else since + BACK_MS) - time()
            // This computer starts to play: its own song has the bar, and nothing is waited for. (Both playing, it has it.)
            if (state is LiveState.Also) delay(left) else withTimeoutOrNull(left) { here.first { it.heard() } }
            state = s
        }
    }

    /** "Play here": the phone's whole queue goes on here, from its place. [onPlaysHere]: it does now. */
    fun playHere(onPlaysHere: () -> Unit = {}) {
        if (moving) return
        moving = true
        scope.launch {
            try {
                val r = live.playHere()
                if (r is LiveResult.Failed) say(LiveWords.ofPlayHere(r, last?.device?.name.orEmpty())) else onPlaysHere()
            } finally {
                moving = false
            }
        }
    }

    // ------------------------------------------------------------ Keys

    /**
     * The keyboard's and Windows' media keys are this computer's player's, also while the phone's song has the bar. Only
     * with nothing at all to play here do they go to the phone: they'd do nothing otherwise.
     */
    val takesKeys: Boolean get() = bar && here.value.current == null

    /** A media key ([desktop.os.onMediaButton]'s for this computer's player). False: it isn't the phone's. */
    fun mediaButton(b: MediaButton): Boolean {
        val p = away
        if (p == null || !takesKeys) return false
        scope.launch {
            when (b) {
                // With nothing playing here, Windows sends the play / pause key as Play every time.
                MediaButton.PLAY -> p.togglePlay()
                MediaButton.PAUSE, MediaButton.STOP -> p.pause()
                MediaButton.NEXT -> p.next()
                MediaButton.PREVIOUS -> p.previous()
                MediaButton.FAST_FORWARD -> p.seekBy(10_000)
                MediaButton.REWIND -> p.seekBy(-10_000)
                else -> {}
            }
        }
        return true
    }

    internal companion object {
        /** Nothing shown for less than this is a gap between two songs. */
        const val GAP_MS = 1_200L
        /** Back on screen, the phone has this long to be found again. */
        const val BACK_MS = 5_000L
        /** A message stays this long. */
        const val SAID_MS = 4_000L

        private fun PlayerState.heard() = playing && current != null
    }
}

/**
 * [live]: null with the switch off (or nothing to follow), when nothing is followed, kept or drawn. [shown]: one of
 * Prism's windows is showing.
 */
@Composable
fun rememberLiveScreens(live: LiveRemote?, here: StateFlow<PlayerState>, shown: Flow<Boolean>, ownShift: (String) -> Long = { 0L }): LiveScreens? {
    if (live == null) return null
    val scope = rememberCoroutineScope()
    val screens = remember(live, here) { LiveScreens(live, here, scope, ownShift) }
    LaunchedEffect(screens, shown) { screens.follow(shown) }
    return screens
}
