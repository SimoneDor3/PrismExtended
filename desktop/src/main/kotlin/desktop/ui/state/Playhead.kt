package desktop.ui.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.prism.music.ui.components.LocalHiddenByPlayer
import desktop.player.PlayerController
import desktop.player.PlayerState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged

// The player says where it is five times a second while music plays. Everything that collects its state is composed again
// each time, and a window composed again is drawn again: also one that is minimized (Compose doesn't look), and the app
// level above the windows, which is there in the tray too. So only what draws the playhead takes those.

/** Whether this and [other] differ in nothing but how far the song (or a blend) has got by playing on. A paused song's place counts: it only changes by a seek. */
fun PlayerState.sameButPlayhead(other: PlayerState): Boolean = this === other || still() == other.still()

private fun PlayerState.still() = copy(positionMs = if (playing) 0 else positionMs, blendProgress = -1f)

/** The player's state each time something other than the playhead changes (its place is then the one it had at that change). */
fun StateFlow<PlayerState>.withoutPlayhead(): Flow<PlayerState> = distinctUntilChanged { a, b -> a.sameButPlayhead(b) }

/** [withoutPlayhead] for what never draws the playhead: the tray, the theme, the pages, the mini player (its lyric line asks for the place itself). */
@Composable
fun PlayerController.steadyState(): State<PlayerState> {
    val changes = remember(this) { state.withoutPlayhead() }
    return changes.collectAsState(state.value)
}

/**
 * The player's whole state, playhead and all, for what draws it. While its window can't be seen ([LocalHiddenByPlayer])
 * only [withoutPlayhead]'s changes arrive; seen again, it is right from the first frame.
 */
@Composable
fun PlayerController.seenState(): State<PlayerState> {
    val hidden = LocalHiddenByPlayer.current()
    val shown = remember(this) { mutableStateOf(state.value) }
    remember(this, hidden) { shown.value = state.value }
    LaunchedEffect(this, hidden) { (if (hidden) state.withoutPlayhead() else state).collect { shown.value = it } }
    return shown
}

/** [content] with [state]'s value, composed again by itself: what's around it isn't, five times a second. */
@Composable
fun WithPlayhead(state: State<PlayerState>, content: @Composable (PlayerState) -> Unit) = content(state.value)
