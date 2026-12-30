package com.prism.music.ui.player.live

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.prefs.PlayerGesture
import com.prism.music.sync.live.LiveNow
import com.prism.music.tr
import com.prism.music.ui.player.MiniPlayer
import com.prism.music.ui.player.MiniPlayerCard
import com.prism.music.ui.theme.GlassSurface
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalIsDark

internal object LiveTags {
    const val MINI = "liveMiniPlayer"
    const val ALSO = "liveAlso"
    const val PLAYER = "livePlayer"
    const val DEVICE = "liveDevice"
    const val PLAY_HERE = "livePlayHere"
    const val QUEUE = "liveQueue"
}

/** The split light's green, a little deeper on a light page. */
internal fun liveDot(dark: Boolean): Color = if (dark) Color(0xFF3DDC97) else Color(0xFF12A565)

/** The green dot and [text] ("Playing on Desktop"). */
@Composable
internal fun LiveLine(text: String, style: TextStyle, color: Color, dark: Boolean, modifier: Modifier = Modifier, dot: Dp = 7.dp, lines: Int = 1) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(dot).background(liveDot(dark), CircleShape))
        Spacer(Modifier.width(6.dp))
        Text(text, style = style, color = color, maxLines = lines, overflow = TextOverflow.Ellipsis)
    }
}

/** The mini player's place: the other device's song while it has it, else this phone's own. */
@Composable
internal fun MiniPlayerSlot(live: LiveScreens, modifier: Modifier = Modifier, bare: Boolean = false, onOpen: () -> Unit) {
    val away = live.away
    if (away == null) { MiniPlayer(modifier, bare, onOpen); return }
    // On its way out with no song here, it keeps the one it had.
    val mine by LocalContainer.current.player.currentSong.collectAsState()
    if (live.mini || mine == null) LiveMiniPlayer(away, modifier, bare) { live.open = true } else MiniPlayer(modifier, bare, onOpen)
}

/** The other device's song in the listener's own mini player; its buttons and swipes act there. */
@Composable
internal fun LiveMiniPlayer(away: AwayPlayer, modifier: Modifier = Modifier, bare: Boolean = false, onOpen: () -> Unit) {
    val library = LocalContainer.current.library
    val now = away.now
    // Without its length, which comes a moment later and isn't another song.
    val song = remember(now.song) { now.song.toSong() }
    MiniPlayerCard(
        song, now.playing, rememberAwayPosition(away), length = { away.now.durationMs }, modifier = modifier, bare = bare,
        mark = Modifier.testTag(LiveTags.MINI),
        line = {
            LiveLine(
                tr(R.string.playing_on, now.device.name), MaterialTheme.typography.bodySmall, MaterialTheme.colorScheme.onSurfaceVariant,
                dark = LocalIsDark.current, dot = 6.dp,
            )
        },
        onOpen = onOpen, onPlayPause = away::togglePlay, onPrevious = away::previous, onNext = away::next,
        does = { liveDoes(it, away.now) && it != PlayerGesture.SEEK_SIDES },
        onGesture = { g ->
            when (g) {
                PlayerGesture.OPEN, PlayerGesture.QUEUE, PlayerGesture.LYRICS -> onOpen()
                PlayerGesture.LIKE -> library.toggleLike(away.song)
                else -> away.run(g)
            }
        },
    )
}

/** Whether [g] does anything for what another device plays ([now]): a file can't be liked, nor a station moved. The rest only make sense here. */
internal fun liveDoes(g: PlayerGesture, now: LiveNow): Boolean = when (g) {
    PlayerGesture.NEXT, PlayerGesture.PREVIOUS, PlayerGesture.PLAY_PAUSE, PlayerGesture.OPEN, PlayerGesture.QUEUE, PlayerGesture.LYRICS -> true
    PlayerGesture.SEEK_BACK, PlayerGesture.SEEK_AHEAD, PlayerGesture.SEEK_SIDES -> now.durationMs > 0
    PlayerGesture.LIKE -> now.song.id != null
    else -> false
}

/** The gestures that are simply the other player's buttons. */
internal fun AwayPlayer.run(g: PlayerGesture) {
    when (g) {
        PlayerGesture.NEXT -> next()
        PlayerGesture.PREVIOUS -> previous()
        PlayerGesture.PLAY_PAUSE -> togglePlay()
        PlayerGesture.SEEK_BACK -> seekBy(-10_000L)
        PlayerGesture.SEEK_AHEAD -> seekBy(10_000L)
        else -> {}
    }
}

/**
 * Over this phone's own mini player while the other device plays too, in the manner of Listen Together's line: 34 dp to
 * look at, in 48 dp to touch, so it brings [PILL_ROOM] of the room around it along.
 */
@Composable
internal fun LiveAlsoPill(device: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(Modifier.clickable(touch, indication = null, onClickLabel = tr(R.string.open_the_player), onClick = onClick).padding(vertical = PILL_ROOM)) {
            GlassSurface(Modifier.testTag(LiveTags.ALSO), shape = RoundedCornerShape(17.dp), elevation = 4.dp) {
                LiveLine(
                    tr(R.string.live_playing_too, device), MaterialTheme.typography.labelLarge, MaterialTheme.colorScheme.onSurface, dark = LocalIsDark.current,
                    modifier = Modifier.indication(touch, LocalIndication.current).heightIn(min = 34.dp).padding(horizontal = 14.dp),
                )
            }
        }
    }
}

/** Over and under [LiveAlsoPill], and part of it to the touch. */
internal val PILL_ROOM = 7.dp
