package com.prism.music.ui.player

import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.os.Build
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.prism.music.data.canvas.CanvasArtwork
import com.prism.music.ui.theme.LocalContainer

/**
 * Plays a canvas clip — silent, looping, following the transport — on a
 * TextureView. The video is scaled with an explicit transform (a TextureView
 * otherwise stretches its frames to its own bounds), and nothing is shown
 * until a real frame lands, so a slow or failed clip just leaves the still art.
 */
@OptIn(UnstableApi::class)
@Composable
fun CanvasPlayer(
    canvas: CanvasArtwork,
    /** The song's cover is saved: what plays is kept on the phone for good. */
    saved: Boolean,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
    /** Share of the height, from the bottom, over which the clip dissolves. */
    bottomFade: Float = 0f,
    /** Extra alpha from the caller (e.g. as the player collapses into a panel). */
    presentationAlpha: () -> Float = { 1f },
    onCoverChanged: (Float) -> Unit = {},
    /** Something covers the player (a sheet): the clip holds its frame meanwhile. */
    hold: Boolean = false,
    /** I397 (#862): stretch the whole moving cover to the view bounds with nothing cut off. */
    stretch: Boolean = false,
) {
    val context = LocalContext.current
    val c = LocalContainer.current
    // #384 (1.8.3): one state for every clip this player shows. It was remembered per canvas, but the player's and the
    // video view's listeners are set up once and kept writing the first song's, so the next song's clip never showed.
    val clip = remember { ClipState(canvas) }
    LaunchedEffect(canvas) { clip.show(canvas) }
    val url = clip.url
    var texture by remember { mutableStateOf<TextureView?>(null) }
    val switchedLive = remember { booleanArrayOf(false) }

    // The player is borrowed from [CanvasPlayers] and handed back when the clip leaves the screen, so opening the
    // player again picks up the same one, clip and decoder (#343: a new player each time made a new video decoder
    // and checked every rendition against the phone's decoders again, many times a minute while it was opened and
    // closed).
    val held = remember { CanvasPlayers.take(context, c, url) }
    val player = held.player
    // Where the picture sits in the view now: for a loop from a music video, by the scene playing (each has its own crop).
    val placed = remember { floatArrayOf(Float.NaN, 0f, 0f, 0f) }
    var placedBars by remember { mutableStateOf<com.prism.music.data.canvas.Bars?>(null) }
    var placedStretch by remember { mutableStateOf(stretch) }
    // [place] is kept by the views and listeners made once, so it reads the switch as it is now.
    val stretchNow by rememberUpdatedState(stretch)
    val place: (TextureView) -> Unit = { tv ->
        val loop = clip.canvas.clip
        val bars = loop?.bars ?: com.prism.music.data.canvas.Bars.NONE
        val x = loop?.let { it.cropAt(it.startMs + player.currentPosition.coerceAtLeast(0)) } ?: 0.5f
        // Only when something changed: this runs for every frame of a loop with scenes.
        if (placed[0] != x || placed[1] != clip.aspect || placed[2] != tv.width.toFloat() || placed[3] != tv.height.toFloat() || placedBars != bars || placedStretch != stretchNow) {
            placed[0] = x; placed[1] = clip.aspect; placed[2] = tv.width.toFloat(); placed[3] = tv.height.toFloat(); placedBars = bars; placedStretch = stretchNow
            tv.cropTo(clip.aspect, loop, x, stretch = stretchNow)
        }
    }
    // 1.8.7.6: Spotify's canvas plays from the recent cache only, never written to the saved store (plan D5).
    androidx.compose.runtime.SideEffect { held.source.clip = url; held.source.keep = saved && !canvas.spotify }
    DisposableEffect(held) { onDispose { CanvasPlayers.give(held) } }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                clip.videoSize(videoSize.width * videoSize.pixelWidthHeightRatio, videoSize.height)
                texture?.let(place)
            }

            override fun onPlayerError(error: PlaybackException) {
                CanvasStats.errors++; CanvasStats.lastError = error.errorCodeName
                clip.failed()
            }

            // A loop from a music video going round; it runs straight on into its start ([loopCut]).
            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION) return
                CanvasStats.rounds++
                if (CanvasFrames.on) CanvasFrames.round(System.nanoTime())
            }

            // Only the clip that is loaded now counts (a late word about the one before it is not this one's first frame).
            override fun onRenderedFirstFrame() {
                if (!CanvasPlayers.playing(player, clip.url)) return
                c.canvasClips.times.step(clip.url, "ready")
            }
        }
        player.addListener(listener)
        val frameTimes = if (CanvasFrames.on) CanvasFrames.releases().also { player.setVideoFrameMetadataListener(it) } else null
        onDispose { player.removeListener(listener); frameTimes?.let { player.clearVideoFrameMetadataListener(it) } }
    }
    LaunchedEffect(url) {
        clip.rendered = false
        placed[0] = Float.NaN
        // The same clip as last time the player was open: it carries on, no new loading or decoder.
        if (CanvasPlayers.playing(player, url)) {
            val v = player.videoSize
            clip.videoSize(v.width * v.pixelWidthHeightRatio, v.height)
            texture?.let(place)
            return@LaunchedEffect
        }
        // A new clip: nothing shows until its own size and first frame are known (not the last clip's).
        clip.aspect = 0f
        val item = MediaItem.Builder().setUri(url)
        if (url.substringBefore('?').endsWith(".m3u8")) item.setMimeType(MimeTypes.APPLICATION_M3U8)
        // 1.8.6: a loop from a music video is some seconds of a longer file, from a key frame on ([loopCut], 1.8.7.6).
        clip.canvas.clip?.let { loop ->
            val cut = loopCut(loop)
            item.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionUs(cut.startUs)
                    .setEndPositionUs(cut.endUs)
                    .setStartsAtKeyFrame(cut.startsAtKeyFrame)
                    .build()
            )
        }
        // 1.8.7: the loop's wait ([com.prism.music.data.canvas.CanvasTimes]): handed to its player now.
        c.canvasClips.times.step(url, "handed")
        // C13 (1.8.9.6): set over another clip still loaded (a song change with both songs' clips), not on a fresh player;
        // stopped first then ([loadClip]).
        switchedLive[0] = loadClip(player, item.build())
    }

    // Only decode while the app is visible; pausing the song keeps the clip moving
    // (like Apple Music) but leaving the app stops it.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var foreground by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, _ -> foreground = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    // 1.8.6: Reduce motion, battery saver and a hot phone hold the picture on its frame (decoding stops, it isn't just
    // hidden); so does a song paused for half a minute. Performance mode never gets here (it switches Canvas off).
    val reduceMotion = com.prism.music.ui.theme.LocalAppSettings.current.reduceMotion
    // #550: "Move in battery saver".
    val movesInSaver = com.prism.music.ui.theme.LocalAppSettings.current.behavior.canvas.movesInSaver
    // #779: "Keep moving when the phone is warm".
    val movesWarm = com.prism.music.ui.theme.LocalAppSettings.current.behavior.canvas.movesWarm
    val strain = rememberPhoneStrain()
    var pausedLong by remember { mutableStateOf(false) }
    LaunchedEffect(isPlaying) {
        pausedLong = false
        if (!isPlaying) { kotlinx.coroutines.delay(PAUSED_HOLD_MS); pausedLong = true }
    }
    val moves = canvasMoves(
        foreground, hold, reduceMotion, strain.value.powerSave, strain.value.hot, pausedLong, movesInSaver,
        critical = strain.value.critical, movesWarm = movesWarm,
    )
    LaunchedEffect(moves) { player.playWhenReady = moves }
    // C13 (1.8.9.6): a clip that should be moving but has drawn no frame after [CLIP_STALL_LOG_MS] says how its player
    // stands, once, in the log and in [CanvasStats.lastStall] (A16: Get Lucky's animated cover never showed in 10 to 12 s,
    // and nothing said whether it was loading, decoding or failed). Only words: nothing about the clip changes.
    LaunchedEffect(url, moves, clip.rendered) {
        if (!moves || clip.rendered) return@LaunchedEffect
        kotlinx.coroutines.delay(CLIP_STALL_LOG_MS)
        if (clip.rendered) return@LaunchedEffect
        val f = player.videoFormat
        val line = com.prism.music.data.canvas.clipStallLine(
            url, CLIP_STALL_LOG_MS, player.playbackState, player.playWhenReady,
            f?.let { "${it.sampleMimeType} ${it.width}x${it.height} ${it.codecs ?: ""}".trim() },
            player.totalBufferedDuration, player.playerError?.errorCodeName, switchedLive[0],
        )
        CanvasStats.lastStall = line
        android.util.Log.w("PrismCanvas", line)
    }

    // 1.8.6 (R2): it comes in from the cover over half a second, never pops.
    val alpha by animateFloatAsState(if (clip.rendered) 1f else 0f, tween(if (clip.rendered) 500 else 320), label = "canvasAlpha")
    val cover by rememberUpdatedState(onCoverChanged)
    // Held, the still cover shows in the clip's place (the video view is taken off screen, below).
    ReportCanvasCover(alpha = { alpha }, hold = hold, presentationAlpha = presentationAlpha, onCoverChanged = onCoverChanged)
    DisposableEffect(Unit) { onDispose { cover(0f) } }

    AndroidView(
        factory = { ctx ->
            val tv = TextureView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                isOpaque = false
                // One picture, nothing over itself: faded as it's drawn, not through a full-screen copy of it (1.9.1).
                forceHasOverlappingRendering(false)
                this.alpha = 0f
                player.setVideoTextureView(this)
                val delegate = surfaceTextureListener
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
                        delegate?.onSurfaceTextureAvailable(s, w, h)
                        place(this@apply)
                    }
                    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {
                        delegate?.onSurfaceTextureSizeChanged(s, w, h)
                        place(this@apply)
                    }
                    override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                        clip.rendered = false
                        return delegate?.onSurfaceTextureDestroyed(s) ?: true
                    }
                    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {
                        delegate?.onSurfaceTextureUpdated(s)
                        if (clip.frame()) { place(this@apply); c.canvasClips.times.shown(clip.url); CanvasStats.showing = clip.url }
                        // A loop of several scenes: each has its own crop, changed on the cut.
                        else if (clip.canvas.clip?.crops?.isNotEmpty() == true) place(this@apply)
                        CanvasStats.frames++
                        if (CanvasFrames.on) CanvasFrames.frame(System.nanoTime())
                    }
                }
                addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                    if (r - l != or - ol || b - t != ob - ot) place(this)
                }
            }
            texture = tv
            FadingFrame(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                addView(tv)
            }
        },
        update = { frame ->
            val tv = frame.getChildAt(0) as TextureView
            // Under a sheet the video view isn't drawn at all: paused, it was still a live layer (with its fade effect)
            // in the window, and dragging the ⋯ sheet over an animated cover kept sticking.
            frame.visibility = if (hold) android.view.View.INVISIBLE else android.view.View.VISIBLE
            tv.alpha = alpha * presentationAlpha()
            place(tv)
            if (Build.VERSION.SDK_INT >= 31) tv.bottomFade(bottomFade) else frame.fade = bottomFade
        },
        modifier = modifier,
    )
}

/**
 * What the canvases did since Prism started, for Share diagnostics and the tests: times a clip went round and what
 * failed. Counted on the main thread; nothing is stored or sent.
 */
internal object CanvasStats {
    @Volatile var rounds = 0
    @Volatile var errors = 0
    @Volatile var lastError: String? = null
    /** The clip on screen last: its address (a file for a loop from a music video) and whether a frame of it showed. */
    @Volatile var showing: String? = null
    @Volatile var frames = 0
    /** "Keep lyrics showing": the sung line over the canvas now (null: none shown). */
    @Volatile var lyricLine: String? = null
    /** C13 (1.8.9.6): the last clip that drew no frame in [CLIP_STALL_LOG_MS] ([clipStallLine]). */
    @Volatile var lastStall: String? = null
}

/**
 * C13a (1.8.9.6): puts a new clip on [player], stopping it first when another clip is still loaded there. True when it
 * was set over another clip.
 *
 * Set straight over a playing clip, the player keeps the video decoder it has and only reconfigures it for the new
 * clip. On the A16 (Exynos H.264) that decoder, set up for Dance The Night's 1080 px cover, put out no frame at all of
 * Get Lucky's 360 px one in 2 of 3 switches (and in both of the 1.8.9.5 check's): "buffering" with the 10 s buffer full,
 * 30 s and more, the still cover in its place (confirmed with the stall line). Going up in size (360 to 1080) worked, because the decoder is made again there, and so
 * did a fresh player (0.5 s). Stopped first, the old decoder is let go and the new clip gets its own, as a player taken
 * back from [CanvasPlayers] always did; the same clip coming back (the player opened again) never gets here.
 */
internal fun loadClip(player: Player, item: MediaItem): Boolean {
    val over = player.currentMediaItem != null && player.playbackState != Player.STATE_IDLE
    if (over) player.stop()
    player.setMediaItem(item)
    player.prepare()
    return over
}

/** C13 (1.8.9.6): how long a clip that should move may show no frame before its player's state is logged. */
internal const val CLIP_STALL_LOG_MS = 5_000L

/** The part of a kept file a loop plays, in the file's own time, and whether it starts on a key frame. */
internal data class LoopCut(val startUs: Long, val endUs: Long, val startsAtKeyFrame: Boolean)

/**
 * 1.8.7.6 (#528, "it freezes for about a second and then resumes"): how a loop from a music video is cut from its kept
 * file. Every loop starts on a key frame ([com.prism.music.data.canvas.ClipRepository.loopIn]), but its time is kept in
 * whole milliseconds, rounded down, so the start asked for fell a fraction of a millisecond before the key frame's own
 * time. The player then started from the key frame before that one and decoded up to two seconds of frames nobody sees,
 * and said so ("the start isn't a key frame"), which made it empty the decoder and start it again at every restart: on
 * the A16 the picture stood still about 0.4 s each time round (frames are 33 ms apart inside the loop) and the loop's
 * first 0.3 s were skipped.
 *
 * Now the start is asked for [KEY_SLACK_US] past the millisecond, which lands on the key frame itself (its time lies
 * within that millisecond, give or take one for the two times it is worked out from), and the player is told the loop
 * starts on a key frame, so going round runs straight on with the same decoder, as an animated cover does.
 */
internal fun loopCut(loop: com.prism.music.data.canvas.VideoClip): LoopCut {
    val startMs = (loop.startMs - loop.fileStartMs).coerceAtLeast(0)
    val endUs = (loop.endMs - loop.fileStartMs).coerceAtLeast(1) * 1000
    // From the file's own start nothing is cut (and nothing needs finding).
    val startUs = if (startMs == 0L) 0L else (startMs * 1000 + KEY_SLACK_US).coerceAtMost(endUs - 1)
    return LoopCut(startUs, endUs, startsAtKeyFrame = true)
}

/**
 * How far past a loop's millisecond its start is asked for: more than the millisecond or two its key frame can lie
 * after it, less than the 16.7 ms to the next frame at 60 frames a second, so the key frame is the one found.
 */
internal const val KEY_SLACK_US = 5_000L

/** A paused song's canvas keeps moving this long, then holds its frame (plan-canvas §11a R7). */
internal const val PAUSED_HOLD_MS = 30_000L

/**
 * Whether a canvas moves now (1.8.6). It holds its frame while the app is away or a sheet covers it (as before), with
 * Reduce motion on (until 1.8.6 animated covers ignored it), in battery saver, while the phone is hot, and once the song
 * has been paused for [PAUSED_HOLD_MS].
 *
 * #550 (1.8.8.5): [movesInSaver] ("Move in battery saver") lets it move in battery saver. Heat and Reduce motion still
 * hold it (Performance mode switches Canvas off before it gets here).
 *
 * #779: [movesWarm] ("Keep moving when the phone is warm") lets it move while the phone is [hot] but not [critical].
 */
internal fun canvasMoves(
    foreground: Boolean, hold: Boolean, reduceMotion: Boolean, powerSave: Boolean, hot: Boolean, pausedLong: Boolean,
    movesInSaver: Boolean = false,
    critical: Boolean = false,
    movesWarm: Boolean = false,
): Boolean = foreground && !hold && !reduceMotion && !heldBySaver(powerSave, movesInSaver) && !heldByHeat(hot, critical, movesWarm) && !pausedLong

/** #779: heat holds Canvas still now: always when [critical], else while [hot] with "Keep moving when warm" off. */
internal fun heldByHeat(hot: Boolean, critical: Boolean, movesWarm: Boolean): Boolean = critical || (hot && !movesWarm)

/** #550: battery saver holds Canvas still now (it is on, and "Move in battery saver" is off). */
internal fun heldBySaver(powerSave: Boolean, movesInSaver: Boolean): Boolean = powerSave && !movesInSaver

/**
 * D89/I153/I202 (1.8.9.5): why Canvas is held still now (null when nothing holds it). Shown on the player menu's
 * Canvas row so a paused loop isn't taken for a bug.
 */
internal fun canvasHeldReason(
    performancePaused: Boolean,
    powerSave: Boolean,
    hot: Boolean,
    movesInSaver: Boolean = false,
    critical: Boolean = false,
    movesWarm: Boolean = false,
): String? = when {
    performancePaused -> com.prism.music.tr(com.prism.music.R.string.performance_mode)
    heldBySaver(powerSave, movesInSaver) -> com.prism.music.tr(com.prism.music.R.string.canvas_held_battery_saver)
    heldByHeat(hot, critical, movesWarm) -> com.prism.music.tr(com.prism.music.R.string.canvas_held_hot)
    else -> null
}

/** The phone asking to be spared: battery saver on, or running hot (Android 10+ says so; "severe" and up counts). */
internal data class PhoneStrain(val powerSave: Boolean = false, val hot: Boolean = false, val critical: Boolean = false)

internal fun isHot(thermalStatus: Int): Boolean = thermalStatus >= 3 // PowerManager.THERMAL_STATUS_SEVERE

internal fun isCritical(thermalStatus: Int): Boolean = thermalStatus >= 4 // PowerManager.THERMAL_STATUS_CRITICAL

/** Battery saver and heat, read now and again when they change (Canvas; and #336's Smoother scrolling reads [PhoneStrain.powerSave]). */
@Composable
internal fun rememberPhoneStrain(): androidx.compose.runtime.State<PhoneStrain> {
    val context = LocalContext.current.applicationContext
    val state = remember { mutableStateOf(PhoneStrain()) }
    DisposableEffect(context) {
        val power = context.getSystemService(android.os.PowerManager::class.java)
        fun read() {
            val thermalStatus = if (Build.VERSION.SDK_INT >= 29 && power != null) power.currentThermalStatus else 0
            state.value = PhoneStrain(powerSave = power?.isPowerSaveMode == true, hot = isHot(thermalStatus), critical = isCritical(thermalStatus))
        }
        read()
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: android.content.Intent?) = read()
        }
        androidx.core.content.ContextCompat.registerReceiver(
            context, receiver, android.content.IntentFilter(android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val thermal = if (Build.VERSION.SDK_INT >= 29 && power != null) android.os.PowerManager.OnThermalStatusChangedListener { read() }.also { power.addThermalStatusListener(it) } else null
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
            if (Build.VERSION.SDK_INT >= 29 && thermal != null) power?.removeThermalStatusListener(thermal)
        }
    }
    return state
}

/**
 * What a [CanvasPlayer] knows about the clip it shows now (#384, 1.8.3): one object for every clip, so the listeners set
 * up once (the player's, the video view's) always reach the current clip's state.
 */
internal class ClipState(first: CanvasArtwork) {
    var canvas by mutableStateOf(first); private set
    var url by mutableStateOf(first.url); private set
    var rendered by mutableStateOf(false)
    var aspect by mutableFloatStateOf(0f)

    /** The song's clip changed: start over with it. */
    fun show(next: CanvasArtwork) {
        if (next == canvas) return
        // The same clip under another song (an album's one video for all its tracks): it plays on as it is; resetting
        // here would hide it for good, since nothing loads again to show it.
        if (next.url == canvas.url) { canvas = next; return }
        canvas = next; url = next.url; rendered = false; aspect = 0f
    }

    fun videoSize(width: Float, height: Int) { aspect = if (width > 0 && height > 0) width / height else 0f }

    /** A frame landed: the clip shows once its size is known. True when it has just become visible. */
    fun frame(): Boolean {
        if (rendered || aspect <= 0f) return false
        rendered = true
        return true
    }

    /** The clip couldn't play: its other rendition, else the still cover stays. */
    fun failed() {
        val alt = canvas.fallbackUrl
        if (alt != null && alt != url) url = alt else rendered = false
    }
}

/**
 * The animated covers' players, kept between uses (#343, 1.8.1.1): a clip leaving the screen (the player closing) hands
 * its player back paused and without a surface, and the next one to show takes it, with its clip and decoder still
 * there. One kept at a time, let go after [IDLE_RELEASE_MS] unused. Main thread only.
 */
@OptIn(UnstableApi::class)
internal object CanvasPlayers {
    /** What the player's data source reads, set by whichever [CanvasPlayer] holds it now. */
    class Source { @Volatile var clip: String = ""; @Volatile var keep: Boolean = false }
    class Held(val player: ExoPlayer, val source: Source)

    private const val IDLE_RELEASE_MS = 30_000L
    /** The player can show the clip twice at once (behind everything and in the lyrics' ground): two kept at most. */
    private const val KEPT = 2
    private val parked = ArrayList<Held>(KEPT)
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val letGo = Runnable { parked.forEach { it.player.release() }; parked.clear() }

    /** A kept player, the one already on [url] if there is one, else a new one. */
    fun take(context: Context, c: com.prism.music.AppContainer, url: String): Held {
        (parked.firstOrNull { it.source.clip == url } ?: parked.lastOrNull())?.let {
            parked.remove(it)
            // Kept for another clip (Next: the last song's canvas went while this one's was looked up): stopped first, so
            // the new video view gets no frame of the old clip, nor a "first frame" word about it that reaches the app
            // after the new clip is set and is taken for its first frame (A16, 1.8.6: the last song's frame was kept as
            // the new loop's restart picture and stood over it each time it went round).
            if (it.source.clip != url) it.player.stop()
            return it
        }
        val source = Source()
        // Clips come from the phone when they've played before (or were saved), else stream and are kept.
        val sources = DefaultMediaSourceFactory(c.canvasStore.playerSourceFactory({ source.clip }) { source.keep })
        val side = com.prism.music.data.canvas.canvasMaxSide(context)
        val player = ExoPlayer.Builder(context.applicationContext).setMediaSourceFactory(sources)
            // A clip of a few seconds, looping, mostly read from the phone: a few seconds ahead is plenty. With the
            // player's defaults (50 s, up to 128 MB for video) it kept loading further loops of the same clip and
            // held ~50 MB of it in memory (heap dump on the budget emulator, 1.7.6).
            .setLoadControl(
                androidx.media3.exoplayer.DefaultLoadControl.Builder()
                    .setBufferDurationsMs(4_000, 10_000, 1_000, 2_000)
                    .setTargetBufferBytes(8 * 1024 * 1024)
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .build()
            )
            .build().apply {
                volume = 0f
                repeatMode = Player.REPEAT_MODE_ONE
                // Always the same rendition (H.264, the best up to canvasMaxSide), so what was kept last
                // time, or saved ahead by CanvasStore (which picks the same one), is what plays.
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .setMaxVideoSize(side, side)
                    .clearViewportSizeConstraints()
                    .setPreferredVideoMimeType(MimeTypes.VIDEO_H264)
                    .setForceHighestSupportedBitrate(true)
                    .build()
            }
        return Held(player, source)
    }

    fun give(held: Held) {
        held.player.playWhenReady = false
        held.player.clearVideoSurface()
        if (parked.size >= KEPT) { held.player.release(); return }
        parked += held
        // Let go once nothing has taken them back for a while (each hand-back starts the wait again).
        main.removeCallbacks(letGo)
        main.postDelayed(letGo, IDLE_RELEASE_MS)
    }

    /** The player has [url] loaded (not failed or stopped): showing it again needs nothing new. */
    fun playing(player: Player, url: String): Boolean = loadedAlready(player.currentMediaItem?.localConfiguration?.uri?.toString(), player.playbackState, player.playerError != null, url)

    internal fun loadedAlready(current: String?, state: Int, failed: Boolean, url: String): Boolean =
        current == url && !failed && state != Player.STATE_IDLE
}

/**
 * Crop the video into the view (a TextureView stretches by default): centred for an animated cover; for a loop from a
 * music video ([loop]) its black bars are cut off first and the crop sits where the loop says ([VideoClip.cropX]).
 */
internal fun TextureView.cropTo(clipAspect: Float, loop: com.prism.music.data.canvas.VideoClip? = null, cropX: Float? = null, stretch: Boolean = false) {
    if (width <= 0 || height <= 0 || clipAspect <= 0f) { setTransform(Matrix()); return }
    val bars = loop?.bars ?: com.prism.music.data.canvas.Bars.NONE
    val t = if (stretch) stretchTransform(width.toFloat(), height.toFloat(), bars)
        else cropTransform(width.toFloat(), height.toFloat(), clipAspect, bars, cropX ?: loop?.cropX ?: 0.5f)
    val m = Matrix()
    m.setScale(t[0], t[1])
    m.postTranslate(t[2], t[3])
    setTransform(m)
}

/**
 * I397 (#862): scale (x, y) and shift (x, y) that stretch the active picture inside [bars] to fill the whole view with
 * nothing cut off. Without bars, this is the identity transform (a TextureView already stretches its frame to its bounds).
 */
internal fun stretchTransform(viewW: Float, viewH: Float, bars: com.prism.music.data.canvas.Bars): FloatArray {
    val across = (1f - bars.left - bars.right).takeIf { it > 0.1f } ?: 1f
    val down = (1f - bars.top - bars.bottom).takeIf { it > 0.1f } ?: 1f
    val left = if (across == 1f) 0f else bars.left
    val top = if (down == 1f) 0f else bars.top
    val sx = 1f / across
    val sy = 1f / down
    return floatArrayOf(sx, sy, -left * sx * viewW, -top * sy * viewH)
}

/**
 * Scale (x, y) and shift (x, y) that take a frame stretched over the whole view (what a TextureView draws) to one that
 * keeps its shape and covers the view with the picture inside [bars]. Across, the part that doesn't fit is shared out
 * by [cropX] (0 keeps the picture's left edge, 0.5 its middle, 1 its right edge); up and down it is centred.
 */
internal fun cropTransform(viewW: Float, viewH: Float, aspect: Float, bars: com.prism.music.data.canvas.Bars, cropX: Float): FloatArray {
    val across = (1f - bars.left - bars.right).takeIf { it > 0.1f } ?: 1f
    val down = (1f - bars.top - bars.bottom).takeIf { it > 0.1f } ?: 1f
    val left = if (across == 1f) 0f else bars.left
    val top = if (down == 1f) 0f else bars.top
    val pictureAspect = aspect * across / down
    // The whole frame's size on screen, so that the picture inside the bars just covers the view.
    val frameH: Float
    val frameW: Float
    if (pictureAspect > viewW / viewH) { frameH = viewH / down; frameW = frameH * aspect } else { frameW = viewW / across; frameH = frameW / aspect }
    val spareX = (across * frameW - viewW).coerceAtLeast(0f)
    val spareY = (down * frameH - viewH).coerceAtLeast(0f)
    return floatArrayOf(frameW / viewW, frameH / viewH, -(left * frameW + spareX * cropX.coerceIn(0f, 1f)), -(top * frameH + spareY / 2f))
}

/** What each view's fade was last made for (height, share, inset): it's asked for on every update, made only on a change. */
private val bottomFades = java.util.WeakHashMap<android.view.View, Triple<Int, Float, Float>>()

/** Dissolve the bottom edge on the view's own node (a Compose mask can't reach video frames). */
@RequiresApi(31)
internal fun android.view.View.bottomFade(fraction: Float, inset: Float = 0f) {
    if (fraction <= 0.001f || height <= 0) { if (bottomFades.remove(this) != null) setRenderEffect(null); return }
    val made = Triple(height, fraction, inset)
    if (bottomFades.put(this, made) == made) return
    val h = height.toFloat()
    val gradient = LinearGradient(0f, h * (1f - inset - fraction), 0f, h * (1f - inset), android.graphics.Color.BLACK, android.graphics.Color.TRANSPARENT, Shader.TileMode.CLAMP)
    setRenderEffect(RenderEffect.createBlendModeEffect(RenderEffect.createOffsetEffect(0f, 0f), RenderEffect.createShaderEffect(gradient), BlendMode.DST_IN))
}

/** Pre-API-31 bottom fade: draw the child into a layer and mask it. */
internal class FadingFrame(context: Context) : FrameLayout(context) {
    /** The fade asked for (Android 12+ draws it as a render effect instead of [fade]). */
    var wanted = 0f
    /** I267: the fade ends this share of the height above the bottom (a letterboxed video's bottom edge is above the frame's). */
    var wantedInset = 0f
    /** I267: set by the video surface; called when the frame is laid out again, to work the fade out for the new size. */
    var refit: (() -> Unit)? = null
    var inset = 0f
        set(v) { if (v != field) { field = v; invalidate() } }
    var fade = 0f
        set(v) { if (v != field) { field = v; invalidate() } }
    private val paint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }

    override fun dispatchDraw(canvas: Canvas) {
        if (fade <= 0.001f) { super.dispatchDraw(canvas); return }
        val h = height.toFloat()
        paint.shader = LinearGradient(0f, h * (1f - inset - fade), 0f, h * (1f - inset), android.graphics.Color.BLACK, android.graphics.Color.TRANSPARENT, Shader.TileMode.CLAMP)
        val layer = canvas.saveLayer(0f, 0f, width.toFloat(), h, null)
        super.dispatchDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), h, paint)
        canvas.restoreToCount(layer)
    }
}
