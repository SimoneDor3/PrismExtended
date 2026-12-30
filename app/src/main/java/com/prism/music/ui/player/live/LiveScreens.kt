package com.prism.music.ui.player.live

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveNow
import com.prism.music.sync.live.LiveRemote
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveState
import com.prism.music.ui.player.playerSlideOut
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What this phone's screens show of the other device (1.9.1, I379): its song in the mini player ([mini]), the one line
 * over this phone's own ([also]), and its full player ([open]). It follows [LiveRemote.state] without its flickers: a
 * moment with nothing (between two songs there, Prism just back on screen) takes nothing away.
 */
@Stable
internal class LiveScreens(
    private val live: LiveRemote?,
    open: MutableState<Boolean>,
    private val scope: CoroutineScope,
    /** This phone plays. */
    private val playsHere: StateFlow<Boolean>,
    private val say: (String) -> Unit,
    time: () -> Long = LiveClock::steady,
) {
    private var state by mutableStateOf(live?.state?.value ?: LiveState.None)
    /** The last song shown: what's drawn while it leaves. */
    private var last by mutableStateOf(state.now)
    private val opened = open

    /** The other device's song has the mini player. */
    val mini: Boolean by derivedStateOf { state is LiveState.Elsewhere }
    /** It plays too, beside this phone's own. */
    val also: Boolean by derivedStateOf { state is LiveState.Also }
    /** The other device's full player is up. */
    var open: Boolean
        get() = opened.value && last != null
        set(v) { opened.value = v && live != null }

    /** Play here is bringing the music over. */
    var moving by mutableStateOf(false)
        private set
    /** Play here worked: its player fades into this phone's, which is up under it already. */
    var handedOver by mutableStateOf(false)
        private set

    /** Its player; null until something has been shown. */
    val away: AwayPlayer? by derivedStateOf { if (last == null) null else player }
    private val player by lazy { AwayPlayer(live!!, { last!! }, scope, say, time) }

    /** Follows the other device while Prism is on screen. */
    suspend fun follow(lifecycle: Lifecycle) {
        val live = live
        if (live == null) { opened.value = false; return }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Prism hidden, the link lets go of the other device, and takes a moment to find it again: what was shown waits.
            // Seen again, only the moment between two songs is waited for.
            val since = LiveClock.steady()
            var seen = false
            live.state.collectLatest { s ->
                val now = s.now
                if (now != null) { seen = true; last = now; state = s; return@collectLatest }
                val until = if (seen) LiveClock.steady() + GAP_MS else since + BACK_MS
                val left = until - LiveClock.steady()
                if (last == null) {
                    // Prism made anew with its player up (a rotation, say): the same time to be found, unless this phone plays.
                    state = s
                    if (opened.value) { withTimeoutOrNull(left) { playsHere.first { it } }; opened.value = false }
                    return@collectLatest
                }
                // This phone starts to play: its own song has the mini player at once. (It has it already while both play.)
                if (state is LiveState.Also) delay(left)
                else if (withTimeoutOrNull(left) { playsHere.first { it } } != null) { state = s; delay(until - LiveClock.steady()) }
                state = s
                if (!moving) opened.value = false
            }
        }
    }

    /** "Play here": the whole queue goes on here, from its place. [onPlaysHere]: bring this phone's own player up. */
    fun playHere(onPlaysHere: () -> Unit) {
        val live = live ?: return
        if (moving) return
        moving = true
        scope.launch {
            val r = try { live.playHere() } finally { moving = false }
            if (r is LiveResult.Failed) {
                say(LiveWords.ofPlayHere(r, last?.device?.name.orEmpty()))
                // It went away meanwhile.
                if (live.state.value.now == null) opened.value = false
            } else if (open) {
                handedOver = true
                onPlaysHere()
                opened.value = false
                delay(HANDOVER_MS + 100L)
                handedOver = false
            }
        }
    }

    /** How the other device's player goes: sliding down as this phone's does, or into this phone's ([handedOver]). */
    fun exit(reduceMotion: Boolean) = if (handedOver) fadeOut(tween(HANDOVER_MS)) else playerSlideOut(reduceMotion)

    companion object {
        /** Nothing shown for less than this is a gap between two songs. */
        const val GAP_MS = 700L
        /** Back on screen, the other device has this long to be found again. */
        const val BACK_MS = 5_000L
        const val HANDOVER_MS = 320
    }
}

/** [live]: null with the switch off, when nothing is followed, kept or drawn. */
@Composable
internal fun rememberLiveScreens(live: LiveRemote?, playsHere: StateFlow<Boolean>, say: (String) -> Unit): LiveScreens {
    val scope = rememberCoroutineScope()
    val open = rememberSaveable { mutableStateOf(false) }
    val sayNow by rememberUpdatedState(say)
    val screens = remember(live) { LiveScreens(live, open, scope, playsHere, { sayNow(it) }) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(screens, lifecycle) { screens.follow(lifecycle) }
    return screens
}
