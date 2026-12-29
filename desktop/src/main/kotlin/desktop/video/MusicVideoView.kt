package desktop.video

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.prism.music.R
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.model.Song
import com.prism.music.ui.components.LocalHiddenByPlayer
import com.prism.music.tr
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.delay

/** Test tags of the music video's views. */
object MusicVideoTags {
    const val SWITCH = "video_switch"
    const val SWITCH_SONG = "video_switch_song"
    const val SWITCH_VIDEO = "video_switch_video"
    const val PICTURE = "music_video"
    const val FULL_WINDOW = "music_video_full_window"
    const val TO_FULL = "music_video_to_full"
    const val TO_SMALL = "music_video_to_small"
    const val BACK = "music_video_back"
    const val NONE = "music_video_none"
}

/**
 * The player's Song / Video switch (the phone's): shown while "Song / Video" is on and the song may have a video.
 * Switching never touches the sound: the video is a picture on the player's clock.
 */
@Composable
fun VideoSwitch(videos: MusicVideos, song: Song?, ink: Color, modifier: Modifier = Modifier) {
    val on by videos.mode.collectAsState()
    val missing by videos.missing.collectAsState()
    // Found to have none while the switch was on: it stays, the way back to the cover.
    if (!videos.mayHaveVideo(song) && !(on && song != null && missing == song.id)) return
    Row(
        modifier.clip(CircleShape).background(ink.copy(alpha = 0.12f)).padding(3.dp).testTag(MusicVideoTags.SWITCH),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Segment(tr(R.string.song), !on, ink, Modifier.testTag(MusicVideoTags.SWITCH_SONG)) { videos.setMode(false) }
        Segment(tr(R.string.video), on, ink, Modifier.testTag(MusicVideoTags.SWITCH_VIDEO)) { videos.setMode(true) }
    }
}

@Composable
private fun Segment(label: String, selected: Boolean, ink: Color, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier.clip(CircleShape).background(if (selected) ink.copy(alpha = 0.22f) else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 5.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = if (selected) ink else ink.copy(alpha = 0.7f))
    }
}

/**
 * The playing song's video picture, on the player's clock plus the video's lag ([MusicVideos.Found]). [playing]: the
 * song plays, so the picture moves; paused, the frame holds and the decoder rests. The window minimized (or hidden),
 * nothing is decoded. [lyrics] shows the line being sung along the bottom ("Lyrics on music videos"); [buttons] are
 * the view's own (full window, small window, back), shown while the mouse is over the picture.
 */
@Composable
fun MusicVideoPicture(
    videos: MusicVideos,
    found: MusicVideos.Found,
    positionNow: () -> Long,
    playing: Boolean,
    modifier: Modifier = Modifier,
    lyrics: Lyrics? = null,
    reduceMotion: Boolean = false,
    buttons: List<VideoButton> = emptyList(),
    /** How far the sung line runs ahead of the picture's clock (the listener's lyrics timing). */
    lyricShiftMs: Long = 0L,
    /** Hears each frame shown (tests). */
    onFrame: ((VideoFrame) -> Unit)? = null,
) {
    val hidden = LocalHiddenByPlayer.current
    val lag by rememberUpdatedState(found.lagMs)
    val now by rememberUpdatedState(positionNow)
    val clock = { (now() + lag).coerceAtLeast(0) }
    var attempt by remember(found.videoId) { mutableIntStateOf(0) }
    val stream = remember(found.videoId, attempt) { VideoStream(videos.source(found.videoId), startMs = clock(), hardware = videos.hardware) }
    DisposableEffect(stream) { onDispose { stream.close() } }
    // A stream that gave up (the connection gone, the PC asleep) is made anew after a rest, a few times.
    LaunchedEffect(stream) {
        if (attempt >= STREAM_RETRIES) return@LaunchedEffect
        while (stream.failure == null) delay(STREAM_CHECK_MS)
        delay(STREAM_REST_MS * (attempt + 1))
        attempt++
    }
    val shown = !hidden()
    LaunchedEffect(shown) { stream.setPaused(!shown) }
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Box(modifier.background(Color.Black).hoverable(hover).testTag(MusicVideoTags.PICTURE)) {
        VideoSurface(stream, clock, running = playing && shown, modifier = Modifier.fillMaxSize(), fit = VideoFit.FIT, seen = shown, onFrame = onFrame)
        if (lyrics != null) SungLine(lyrics, positionNow = { now() + lyricShiftMs }, modifier = Modifier.align(Alignment.BottomCenter), reduceMotion = reduceMotion)
        if (hovered && buttons.isNotEmpty()) Row(
            Modifier.align(Alignment.TopEnd).padding(10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            buttons.forEach { b ->
                Box(
                    Modifier.size(32.dp).clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.55f))
                        .clickable(onClick = b.onClick).testTag(b.tag),
                    contentAlignment = Alignment.Center,
                ) { Icon(b.icon, b.label, tint = Color.White, modifier = Modifier.size(18.dp)) }
            }
        }
    }
}

private const val STREAM_RETRIES = 4
private const val STREAM_CHECK_MS = 500L
private const val STREAM_REST_MS = 3_000L

/** The line sung over the small window: [song]'s lyrics, looked up only while it shows and the setting [on] is. */
@Composable
fun rememberVideoLyrics(videos: MusicVideos, song: Song?, on: Boolean, loader: desktop.ui.lyrics.LyricsLoader): Lyrics? {
    val where by videos.where.collectAsState()
    val wanted = song.takeIf { on && where == MusicVideos.Where.SMALL_WINDOW }
    val lyrics by produceState<Pair<String, Lyrics?>?>(null, wanted?.id, loader) { value = wanted?.let { it.id to loader.load(it) } }
    return lyrics?.takeIf { it.first == wanted?.id }?.second
}

/** One of the video's own buttons. */
class VideoButton(val icon: ImageVector, val label: String, val tag: String, val onClick: () -> Unit)

/** The buttons of the video in the player: fill the window, or a small window kept on top. */
fun playerVideoButtons(videos: MusicVideos): List<VideoButton> = listOf(
    VideoButton(PrismIcons.named("Fullscreen"), tr(R.string.full_screen), MusicVideoTags.TO_FULL) { videos.show(MusicVideos.Where.FULL_WINDOW) },
    VideoButton(PrismIcons.OpenInNew, tr(R.string.picture_in_picture), MusicVideoTags.TO_SMALL) { videos.show(MusicVideos.Where.SMALL_WINDOW) },
)

/** "No music video for this song", where the picture would be. */
@Composable
fun NoMusicVideo(ink: Color, modifier: Modifier = Modifier) {
    Box(modifier.testTag(MusicVideoTags.NONE), contentAlignment = Alignment.Center) {
        Text(tr(R.string.no_music_video_for_this_song), style = MaterialTheme.typography.bodyMedium, color = ink)
    }
}

/**
 * The video filling the player's window (its "Full screen"): black around it, the line being sung along the bottom
 * when "Lyrics on music videos" is on, and Esc (or the button) back to the player.
 */
@Composable
fun FullWindowVideo(
    videos: MusicVideos,
    found: MusicVideos.Found,
    positionNow: () -> Long,
    playing: Boolean,
    lyrics: Lyrics?,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
    lyricShiftMs: Long = 0L,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Box(
        modifier.fillMaxSize().background(Color.Black).testTag(MusicVideoTags.FULL_WINDOW).focusRequester(focus).focusable()
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && e.key == Key.Escape) { videos.show(MusicVideos.Where.PLAYER); true } else false
            },
    ) {
        MusicVideoPicture(
            videos, found, positionNow, playing, Modifier.fillMaxSize(), lyrics, reduceMotion,
            buttons = listOf(
                VideoButton(PrismIcons.OpenInNew, tr(R.string.picture_in_picture), MusicVideoTags.TO_SMALL) { videos.show(MusicVideos.Where.SMALL_WINDOW) },
                VideoButton(PrismIcons.named("FullscreenExit"), tr(R.string.exit_full_screen), MusicVideoTags.BACK) { videos.show(MusicVideos.Where.PLAYER) },
            ),
            lyricShiftMs = lyricShiftMs,
        )
    }
}

/**
 * The video in a small window of its own, kept on top of the others (Picture-in-picture): it stays while Prism's
 * window is minimized or the full player is closed. Closing it puts the video back in the player.
 */
@Composable
fun SmallVideoWindow(videos: MusicVideos, positionNow: () -> Long, playing: Boolean, lyrics: Lyrics?, reduceMotion: Boolean, lyricShiftMs: Long = 0L) {
    val on by videos.mode.collectAsState()
    val where by videos.where.collectAsState()
    val found by videos.video.collectAsState()
    val f = found
    // Above the return: the window is gone while the next song's video is looked up, its place and size are not.
    val state = rememberWindowState(size = DpSize(480.dp, 270.dp), position = WindowPosition(Alignment.BottomEnd))
    if (!on || where != MusicVideos.Where.SMALL_WINDOW || f == null) return
    Window(
        onCloseRequest = { videos.show(MusicVideos.Where.PLAYER) },
        state = state,
        title = tr(R.string.music_video_3),
        icon = desktop.app.AppIcon.painter,
        alwaysOnTop = true,
    ) {
        desktop.ui.theme.PrismWindowLocals {
            // Its own window: Prism's window being minimized doesn't hide it.
            androidx.compose.runtime.CompositionLocalProvider(LocalHiddenByPlayer provides { state.isMinimized }) {
                MusicVideoPicture(
                    videos, f, positionNow, playing, Modifier.fillMaxSize(), lyrics, reduceMotion,
                    buttons = listOf(VideoButton(PrismIcons.Close, tr(R.string.close), MusicVideoTags.BACK) { videos.show(MusicVideos.Where.PLAYER) }),
                    lyricShiftMs = lyricShiftMs,
                )
            }
        }
    }
}
