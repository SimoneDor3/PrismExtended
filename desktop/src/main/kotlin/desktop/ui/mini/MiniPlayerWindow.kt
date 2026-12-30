package desktop.ui.mini

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.prism.music.R
import com.prism.music.tr
import desktop.player.PlayerState
import androidx.compose.runtime.rememberCoroutineScope
import com.prism.music.data.model.Song
import com.prism.music.ui.components.LocalHiddenByPlayer
import com.prism.music.ui.player.CurrentLyricStrip
import com.prism.music.ui.player.LyricsState
import com.prism.music.ui.theme.LocalContainer
import desktop.ui.live.AwayPlayer
import desktop.ui.live.LiveLine
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.shared.SharedDrawing
import desktop.ui.components.CoverArt
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.theme.PrismIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import java.io.File

const val MINI_PLAYER_WIDTH_DP = 340
const val MINI_PLAYER_HEIGHT_DP = 120

/**
 * Always-on-top mini player window matching mockup-mini-signin (top-right). With Settings → Lyrics & Sing → "Floating
 * lyrics" on (the phone's bubble, plan-desktop §3a), it carries the line being sung ([MiniLyricLine]), looked up through
 * [lyricsLoader] and timed by [positionNow].
 */
@Composable
fun MiniPlayerWindow(
    state: PlayerState,
    liked: Boolean,
    positionFile: File,
    onPrevious: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onToggleLike: () -> Unit,
    onClose: () -> Unit,
    lyricsLoader: LyricsLoader = LyricsLoader.None,
    /** The lyric line clicked: open the full player in the main window. */
    onOpenPlayer: () -> Unit = {},
    positionNow: () -> Long = { state.positionMs },
    /** The phone's song has the mini player, as it has the player bar (desktop.ui.live); [message]: what didn't work there. */
    away: AwayPlayer? = null,
    message: String? = null,
) {
    val initialPos = remember(positionFile) {
        val saved = MiniPlayerPosition.load(positionFile)
        MiniPlayerPosition.resolve(saved, MINI_PLAYER_WIDTH_DP, MINI_PLAYER_HEIGHT_DP)
    }
    val windowState = rememberWindowState(
        size = DpSize(MINI_PLAYER_WIDTH_DP.dp, MINI_PLAYER_HEIGHT_DP.dp),
        position = WindowPosition(initialPos.first.dp, initialPos.second.dp),
    )

    LaunchedEffect(windowState, positionFile) {
        snapshotFlow { windowState.position }
            .distinctUntilChanged()
            // A drag moves it many times a second: write once it rests, off the UI thread.
            .collectLatest { pos ->
                if (pos is WindowPosition.Absolute) {
                    delay(300)
                    withContext(Dispatchers.IO) { MiniPlayerPosition.save(positionFile, pos.x.value.toInt(), pos.y.value.toInt()) }
                }
            }
    }
    DisposableEffect(windowState, positionFile) {
        onDispose {
            (windowState.position as? WindowPosition.Absolute)?.let { MiniPlayerPosition.save(positionFile, it.x.value.toInt(), it.y.value.toInt()) }
        }
    }

    Window(
        onCloseRequest = onClose,
        state = windowState,
        title = tr(R.string.d_prism_mini_player),
        icon = desktop.app.AppIcon.painter,
        undecorated = true,
        transparent = true,
        resizable = false,
        alwaysOnTop = true,
    ) {
        desktop.ui.theme.PrismWindowLocals { CompositionLocalProvider(LocalHiddenByPlayer provides { windowState.isMinimized }) {
        WindowDraggableArea(Modifier.fillMaxSize()) {
            MiniPlayerContent(
                state = state,
                liked = liked,
                onPrevious = onPrevious,
                onTogglePlay = onTogglePlay,
                onNext = onNext,
                onToggleLike = onToggleLike,
                onClose = onClose,
                lyricsLoader = lyricsLoader,
                positionNow = positionNow,
                onOpenPlayer = onOpenPlayer,
                // A minimized window draws nothing: its lyric line (and the clock under it) stops.
                lyricsShown = !windowState.isMinimized,
                away = away,
                message = message,
            )
        }
        } }
    }
}

@Composable
fun MiniPlayerContent(
    state: PlayerState,
    liked: Boolean,
    onPrevious: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onToggleLike: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    lyricsLoader: LyricsLoader = LyricsLoader.None,
    /** The lyric line clicked: open the full player in the main window. */
    onOpenPlayer: () -> Unit = {},
    positionNow: () -> Long = { state.positionMs },
    lyricsShown: Boolean = true,
    away: AwayPlayer? = null,
    message: String? = null,
) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val song = state.current

    Box(
        modifier = modifier
            .size(MINI_PLAYER_WIDTH_DP.dp, MINI_PLAYER_HEIGHT_DP.dp)
            .clip(shapes.miniPlayer)
            .background(Brush.linearGradient(listOf(colors.miniPlayerBgStart, colors.miniPlayerBgEnd)))
            .padding(14.dp)
            .testTag("mini_player_content"),
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverArt(
                thumbnail = song?.let { desktop.data.extras.OwnCovers.artOf(it) },
                seedKey = song?.title ?: "prism-mini",
                shape = shapes.rounded(12.dp),
                modifier = Modifier.size(92.dp),
                contentDescription = song?.title ?: tr(R.string.d_cover),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = song?.title ?: tr(R.string.widget_nothing),
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium),
                    color = colors.miniPlayerOnBg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (away != null) LiveLine(
                    message ?: tr(R.string.playing_on, away.device), MaterialTheme.typography.bodySmall, colors.miniPlayerOnBg.copy(alpha = 0.72f), dark = true,
                ) else Text(
                    text = song?.artistText ?: "Prism",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.miniPlayerOnBg.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // Settings → Lyrics & Sing → "Floating lyrics" (off by default): the line being sung, the phone's strip.
                if (song != null && lyricsShown && PrismDesktopTheme.settings.lyrics.floating) {
                    Spacer(Modifier.height(4.dp))
                    MiniLyricLine(if (away == null) state else state.copy(playing = away.moves), song, lyricsLoader, positionNow, onOpenPlayer, away?.lyricShift ?: 0L)
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = PrismIcons.SkipPrevious,
                        contentDescription = tr(R.string.widget_previous),
                        tint = colors.miniPlayerOnBg,
                        modifier = Modifier.size(18.dp).clickable(onClick = onPrevious).testTag("mini_prev"),
                    )
                    Icon(
                        imageVector = if (state.playing) PrismIcons.Pause else PrismIcons.Play,
                        contentDescription = if (state.playing) tr(R.string.widget_pause) else tr(R.string.widget_play),
                        tint = colors.miniPlayerOnBg,
                        modifier = Modifier.size(18.dp).clickable(onClick = onTogglePlay).testTag("mini_play_pause"),
                    )
                    Icon(
                        imageVector = PrismIcons.SkipNext,
                        contentDescription = tr(R.string.widget_next),
                        tint = colors.miniPlayerOnBg,
                        modifier = Modifier.size(18.dp).clickable(onClick = onNext).testTag("mini_next"),
                    )
                    if (away == null || away.canLike) Icon(
                        imageVector = if (liked) PrismIcons.HeartFilled else PrismIcons.HeartOutline,
                        contentDescription = if (liked) tr(R.string.unlike) else tr(R.string.widget_like),
                        tint = if (liked) colors.likeActive else colors.miniPlayerOnBg,
                        modifier = Modifier.size(16.dp).clickable(onClick = onToggleLike).testTag("mini_like"),
                    )
                }
            }
        }

        Icon(
            imageVector = PrismIcons.Close,
            contentDescription = tr(R.string.d_close_mini_player),
            tint = colors.miniPlayerOnBg.copy(alpha = 0.65f),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(16.dp)
                .clickable(onClick = onClose)
                .testTag("mini_close"),
        )
    }
}

/**
 * The line being sung, for the mini player: the phone's current-lyric strip (PlayerLyrics.kt `CurrentLyricStrip`, as
 * Settings → Lyrics & Sing → "The line on the player" sets it: aligned, one or two lines, in the lyrics' look), at the
 * mini player's text size. Its lyrics come through [loader] (the database's cache after the full player's look-up); its
 * clock runs only while the song plays and the line is drawn.
 */
@Composable
internal fun MiniLyricLine(state: PlayerState, song: Song, loader: LyricsLoader, positionNow: () -> Long, onOpenPlayer: () -> Unit = {}, songShiftMs: Long = 0L) {
    SharedDrawing(state, positionNow, onSeek = {}, songShiftMs = songShiftMs) {
        val container = LocalContainer.current
        val scope = rememberCoroutineScope()
        val lyricsState = remember(song.id) { LyricsState(container.lyrics, song, scope) }
        LaunchedEffect(song.id, loader) {
            val found = loader.load(song)
            lyricsState.lyrics = found
            lyricsState.source = found?.source
            lyricsState.loading = false
        }
        val type = MaterialTheme.typography
        MaterialTheme(typography = type.copy(titleMedium = type.bodyMedium.copy(fontWeight = FontWeight.Medium))) {
            Box(Modifier.testTag("mini_lyric_line")) {
                CurrentLyricStrip(lyricsState, state.playing, onClick = onOpenPlayer)
            }
        }
    }
}
