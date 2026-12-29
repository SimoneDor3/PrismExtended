package com.prism.music.ui.player.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * What the phone's own lyrics ask of the live view (I379), which they share with Windows. Here the live view hands its
 * lyrics their clock and their taps itself (`desktop/ui/live`), so there is never one of these and the lyrics stay this
 * computer's player's.
 */
internal interface AwayPlayer {
    fun lyricPosition(): Long
    fun seekToLyric(ms: Long)
}

internal val LocalAwayPlayer = staticCompositionLocalOf<AwayPlayer?> { null }

@Composable
@Suppress("UNUSED_PARAMETER")
internal fun rememberAwayLyricClock(away: AwayPlayer, active: Boolean, everyMs: Long): State<Long> =
    remember(away) { mutableLongStateOf(away.lyricPosition()) }
