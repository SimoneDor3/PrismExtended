package com.prism.music.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import com.prism.music.ui.theme.LocalContainer

/**
 * #845: whether someone can see a player screen ([com.prism.music.AppContainer.playerShown]): it's up ([shown]) and its
 * activity is resumed, or the video plays in its own small window ([pip]: the activity is paused then, yet in sight).
 * Paused otherwise, another of Prism's own screens is over it (the lock screen's player, Recognize, a widget's
 * settings), or the screen is off: then loops for the songs ahead and music videos' sync measures wait.
 */
object PlayerSight {
    fun seen(shown: Boolean, state: Lifecycle.State, pip: Boolean = false): Boolean =
        pip && state.isAtLeast(Lifecycle.State.STARTED) || shown && state.isAtLeast(Lifecycle.State.RESUMED)
}

/**
 * Tells the app whether this player screen is seen ([PlayerSight.seen]); it's not, once the screen leaves. Each screen
 * speaks for itself only: one going away doesn't hide another that has taken its place (an activity made anew).
 */
@Composable
fun TellsPlayerInSight(shown: Boolean) {
    val c = LocalContainer.current
    val owner = remember { Any() }
    val state by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val seen = PlayerSight.seen(shown, state, LocalPip.current)
    LaunchedEffect(seen) { c.playerSeen(owner, seen) }
    DisposableEffect(Unit) { onDispose { c.playerSeen(owner, false) } }
}
