package desktop.ui.live

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.prism.music.data.prefs.SettingsRepository
import desktop.canvas.LocalDesktopCanvas
import desktop.data.extras.LocalSongExtras
import desktop.sing.LocalSing
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.screens.FullPlayerView
import desktop.ui.shared.LocalSharedParts
import desktop.ui.shared.SharedParts
import desktop.ui.state.FullPlayerTab
import desktop.video.LocalMusicVideos

/**
 * The listener's own full player for the phone's song: cover, title, lyrics (looked up here, on the phone's clock), its
 * controls and what comes next there. What plays or changes this computer's own song (the music video, the canvas, Sing,
 * the song extras and the lyric tools) isn't offered.
 */
@Composable
fun LiveFullPlayer(
    away: AwayView,
    liked: Boolean,
    onToggleLike: () -> Unit,
    onClose: () -> Unit,
    lyricsLoader: LyricsLoader,
    prefs: SettingsRepository?,
    modifier: Modifier = Modifier,
    leaving: Boolean = false,
) {
    val p = away.player
    val parts = LocalSharedParts.current
    CompositionLocalProvider(
        LocalSharedParts provides remember(parts) { SharedParts(parts.lyrics, parts.translator) },
        LocalMusicVideos provides null, LocalDesktopCanvas provides null, LocalSongExtras provides null, LocalSing provides null,
    ) {
        FullPlayerView(
            state = p.state, liked = liked, activeTab = FullPlayerTab.UP_NEXT, onSelectTab = {}, onClose = onClose, onToggleLike = onToggleLike,
            onToggleShuffle = {}, onPrevious = p::previous, onTogglePlay = p::togglePlay, onNext = p::next, onSeek = p::seekTo,
            onSkipTo = p::playComing, onRemoveAt = {}, onMove = { _, _ -> },
            lyricsLoader = remember(p, lyricsLoader) { p.lyrics(lyricsLoader) }, positionNow = p::position, modifier = modifier,
            onVolumeChange = p::setVolume, prefs = prefs, leaving = leaving, away = away,
        )
    }
}
