package com.prism.music.ui.player.live

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest
import com.prism.music.R
import com.prism.music.data.model.hiRes
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.BleedFit
import com.prism.music.data.prefs.CoverShape
import com.prism.music.data.prefs.CoverSize
import com.prism.music.data.prefs.DeckPart
import com.prism.music.data.prefs.LyricsBackground
import com.prism.music.data.prefs.PanelPlayer
import com.prism.music.data.prefs.PlayerBackground
import com.prism.music.data.prefs.PlayerGesture
import com.prism.music.data.prefs.PlayerLayout
import com.prism.music.data.prefs.PlayerPart
import com.prism.music.data.prefs.PlayerTitleAlign
import com.prism.music.data.prefs.drawsCover
import com.prism.music.data.prefs.shows
import com.prism.music.sync.live.LiveKind
import com.prism.music.tr
import com.prism.music.ui.KeepScreenOnWhile
import com.prism.music.ui.components.LocalCoverFill
import com.prism.music.ui.components.LocalPlayerCover
import com.prism.music.ui.player.*
import com.prism.music.ui.player.PlayerInk.inked
import com.prism.music.ui.theme.CoverShapes
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.LocalWindowLayout
import com.prism.music.ui.theme.PrismIcons
import com.prism.music.ui.theme.rememberHaptics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * The other device's song in a full player (1.9.1, I379): the listener's own player (its backdrop, cover, type, bars and
 * buttons) showing and working what plays there, with where it plays at the top and "Play here". The special layouts
 * (vinyl, cassette, immersive) fall back to the standard one, and what belongs to this phone's own playback isn't here.
 *
 * [mainUp]: this phone's own player is up too (it takes over), and has the bars and the ink.
 */
@Composable
internal fun LivePlayerScreen(live: LiveScreens, mainUp: () -> Boolean, onPlaysHere: () -> Unit) {
    val away = live.away ?: return
    CompositionLocalProvider(LocalAwayPlayer provides away) { LivePlayerContent(live, away, mainUp, onPlaysHere) }
}

/** How far the player is pulled down, and its way out: the normal player's. */
@Stable
private class Pull(private val scope: CoroutineScope, private val screenPx: Float, private val calm: Boolean) {
    val y = Animatable(0f)
    var closing by mutableStateOf(false)
    val pulled by derivedStateOf { y.value > 0f || closing }
    val far: Boolean get() = y.value > CLOSE_PX

    fun close(then: () -> Unit) {
        if (closing) return
        closing = true
        scope.launch {
            y.animateTo(screenPx, tween(if (calm) 240 else 340, easing = FastOutSlowInEasing))
            then()
        }
    }

    fun to(v: Float) { if (!closing) scope.launch { y.snapTo(v.coerceAtLeast(0f)) } }
    fun by(v: Float) { if (!closing) scope.launch { y.snapTo((y.value + v).coerceAtLeast(0f)) } }
    fun back() { if (!closing) scope.launch { y.animateTo(0f, spring()) } }
    suspend fun reset() { closing = false; y.animateTo(0f, spring()) }

    companion object { const val CLOSE_PX = 220f }
}

/** The cover as it's loaded, for the sleeve and the full-bleed picture. */
private class Art(val url: String?, val request: ImageRequest) { var loaded by mutableStateOf(false) }

@Composable
private fun LivePlayerContent(live: LiveScreens, away: AwayPlayer, mainUp: () -> Boolean, onPlaysHere: () -> Unit) {
    val c = LocalContainer.current
    val settings = LocalAppSettings.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val window = LocalWindowLayout.current
    val wide = window.twoPanePlayer || window.shortLandscape || window.tabletop
    val now = away.now
    val song = away.song
    val playing = now.playing
    // An episode has no lyrics, as on this phone.
    val hasLyrics = now.song.kind != LiveKind.EPISODE

    var lyricsOpen by rememberSaveable { mutableStateOf(false) }
    var queueOpen by rememberSaveable { mutableStateOf(false) }
    var showProviders by remember { mutableStateOf(false) }
    LaunchedEffect(hasLyrics) { if (!hasLyrics) lyricsOpen = false }
    val lyrics = rememberLyricsState(song, opened = lyricsOpen || wide || showProviders)
    val position = rememberAwayPosition(away)
    KeepLyricTiming(away)

    // ------------------------------------------------------------ The window's bars, the screen kept on
    val navBand = settings.player.navBand
    PlayerSystemBars(view, navBand)
    val lyricsInView = hasLyrics && (lyricsOpen || wide && !queueOpen)
    KeepScreenOnWhile(lyricsInView || playerKeepsScreenOn(settings.behavior.playerScreenOn, playerOpen = true, playing = playing), "live")

    // ------------------------------------------------------------ Down and away
    val screenPx = with(LocalDensity.current) { LocalConfiguration.current.screenHeightDp.dp.toPx() }
    val pull = remember(screenPx, settings.reduceMotion) { Pull(scope, screenPx, settings.reduceMotion) }
    val close = { pull.close { live.open = false } }
    val cover = LocalPlayerCover.current
    val shown = live.open
    // Opened again before it had gone: back to its place.
    LaunchedEffect(shown, pull) { if (shown && pull.closing) pull.reset() }
    val pulled = pull.pulled
    SideEffect { if (!mainUp()) cover.pulled = pulled }
    DisposableEffect(cover) { onDispose { if (!mainUp()) cover.pulled = false } }
    BackHandler(shown) {
        when {
            lyricsOpen && !wide -> lyricsOpen = false
            queueOpen -> queueOpen = false
            else -> close()
        }
    }

    // ------------------------------------------------------------ The picture and what's behind
    val context = LocalContext.current
    val artOf = c.covers.art(song)
    val artUrl = hiRes(artOf, 1200)
    var tries by remember(artUrl) { mutableIntStateOf(0) }
    var failed by remember(artUrl) { mutableStateOf(false) }
    LaunchedEffect(artUrl, failed, tries) { if (failed && artUrl != null && tries < COVER_RETRIES) { delay(COVER_RETRY_MS); failed = false; tries++ } }
    val hero = settings.fullBleedArtwork && fullBleedShowsIn(settings.player.layout, wide)
    val art = remember(artUrl, hero, tries) { Art(artUrl, playerCoverRequest(context, artUrl, hero)) }
    val panelUp = !wide && (lyricsOpen || queueOpen)
    val panelT = animateFloatAsState(if (panelUp) 1f else 0f, tween(UpNextPillMotion.SIZE_MS, easing = FastOutSlowInEasing), label = "collapse")
    val bg = settings.player.background.resolve(isSystemInDarkTheme())
    val onGradient = bg == PlayerBackground.GRADIENT || bg == PlayerBackground.ONE_COLOR
    val mesh = rememberArtworkMesh(artOf.takeUnless { onGradient })
    val gradient = rememberCoverGradient(artOf.takeIf { onGradient })
    val blur = rememberFullArtworkBlur(artOf, settings.player.blur)
    val sharp = rememberFullArtworkBlur(artOf.takeIf { settings.player.coverSharp && bg == PlayerBackground.BLUR }, sharp = true)
    val fullBlur by animateFloatAsState(if (panelUp) 1f else 0f, tween(360, easing = FastOutSlowInEasing), label = "fullBlur")
    val inkLight = bg == PlayerBackground.WHITE && !wide && fullBlur < 0.5f
    SideEffect { if (!mainUp()) PlayerInk.light = inkLight }
    DisposableEffect(Unit) { onDispose { if (!mainUp()) PlayerInk.light = false } }
    if (inkLight) PlayerSystemBarsDark(view, navBand)
    val statusTop = statusBarRoom().asPaddingValues().calculateTopPadding()
    var heroHeight by remember { mutableStateOf(0.dp) }
    var heroPicture by remember { mutableStateOf<ImageRequest?>(null) }
    // This song's picture, or the last one's while this one loads: the sleeve's placeholder stays out of it.
    val heroUp = heroTarget(hero, artUrl != null && (art.loaded || heroPicture != null), false)
    val heroT = animateFloatAsState(
        if (heroUp) 1f else 0f, tween(420, easing = FastOutSlowInEasing), label = "hero",
    )
    val heroShown: () -> Float = { heroT.value * (1f - panelT.value) }

    val title = tr(R.string.playing_on, now.device.name)
    Box(
        Modifier.fillMaxSize().testTag(LiveTags.PLAYER).semantics { paneTitle = title }
            .offset { IntOffset(0, pull.y.value.roundToInt()) }
            .graphicsLayer {
                val f = (pull.y.value / 1800f).coerceIn(0f, 1f)
                scaleX = 1f - f * 0.06f; scaleY = 1f - f * 0.06f
                shape = RoundedCornerShape((f * 140).dp); clip = f > 0f
            }
            .background(PlayerFallbackBackdrop),
    ) {
        PlayerGround(bg, settings, wide, covered = showProviders, mesh, gradient, blur, sharp, fullBlur, seam = if (hero) heroHeight else 0.dp)
        val lyricsGround = settings.lyricsGroundHere()
        val lyricsGroundT by animateFloatAsState(
            if (lyricsOpen && !wide && lyricsGround != LyricsBackground.PLAYER) 1f else 0f, tween(420, easing = FastOutSlowInEasing), label = "lyricsGround",
        )
        if (lyricsGroundT > 0f) LyricsBackdrop(
            lyricsGround, settings, artOf, blur, canvas = null, canvasSaved = false, isPlaying = playing,
            modifier = Modifier.fillMaxSize().graphicsLayer { alpha = lyricsGroundT }, hold = showProviders,
        )
        if (hero && artUrl != null && heroHeight > 0.dp && panelT.value < 1f) FullBleedCover(
            artUrl, art.request, last = heroPicture, fit = settings.view.bleedFit == BleedFit.FIT,
            fade = if (settings.view.bleedRoomy) HERO_FADE_ROOMY else HERO_FADE, height = heroHeight, alpha = heroShown,
            onState = {
                if (it is AsyncImagePainter.State.Success) { art.loaded = true; heroPicture = art.request }
                else if (it is AsyncImagePainter.State.Error) { failed = true; heroPicture = lastPictureWhile(heroPicture, newFailed = true) }
            },
        )
        if (!inkLight) Box(Modifier.fillMaxWidth().height(statusTop + DISMISS_STRIP).background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.32f), Color.Transparent))))

        val drag = Modifier.pointerInput(pull) {
            detectVerticalDragGestures(
                onDragEnd = { if (pull.far) pull.close { live.open = false } else pull.back() },
                onDragCancel = { pull.back() },
            ) { change, amount -> change.consume(); pull.by(amount) }
        }
        val playHere: @Composable (Modifier, Boolean) -> Unit = { m, short -> PlayHereButton(live.moving, m, short) { live.playHere(onPlaysHere) } }
        if (wide) LiveWide(away, position, lyrics, art, drag, queueOpen, { queueOpen = it }, hasLyrics, showProviders, { showProviders = true }, playHere)
        else LiveUpright(
            away, position, lyrics, art, drag, pull, close, panelT, heroShown, hero, heroUp, { if (heroHeight != it) heroHeight = it },
            lyricsOpen, { lyricsOpen = it; if (it) queueOpen = false }, queueOpen, { queueOpen = it; if (it) lyricsOpen = false },
            hasLyrics, showProviders, { showProviders = true }, playHere,
        )
        if (drawsNavBand(Build.VERSION.SDK_INT, navBand)) PlayerNavBand(inkLight, Modifier.align(Alignment.BottomCenter))
    }
    if (showProviders) LyricsProviderSheet(lyrics) { showProviders = false }
}

/** The animated cover isn't looked up for another device's song: where it's the lyrics' background, the blurred cover is. */
private fun AppSettings.lyricsGroundHere(): LyricsBackground = lyricsPageBackground().let { if (it == LyricsBackground.CANVAS) LyricsBackground.BLUR else it }

// ---------------------------------------------------------------------------- Upright

@Composable
private fun LiveUpright(
    away: AwayPlayer, position: State<Long>, lyrics: LyricsState, art: Art, drag: Modifier, pull: Pull, close: () -> Unit,
    panelT: State<Float>, heroShown: () -> Float, hero: Boolean, heroUp: Boolean, onHeroHeight: (Dp) -> Unit,
    lyricsOpen: Boolean, onLyrics: (Boolean) -> Unit, queueOpen: Boolean, onQueue: (Boolean) -> Unit,
    hasLyrics: Boolean, covered: Boolean, onLyricsSource: () -> Unit, playHere: @Composable (Modifier, Boolean) -> Unit,
) {
    val c = LocalContainer.current
    val settings = LocalAppSettings.current
    val window = LocalWindowLayout.current
    val density = LocalDensity.current
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val now = away.now
    val song = away.song
    val playing = now.playing
    val compact = window.compact
    val panelOpen = lyricsOpen || queueOpen
    val p: () -> Float = { panelT.value }
    val inHeader = panelT.value >= 0.5f
    val settled = panelT.value >= 1f
    val panelFade by animateFloatAsState(if (settled) 1f else 0f, tween(200, easing = FastOutSlowInEasing), label = "panelFade")

    // The controls over the lyrics and the queue, as the listener has them: staying, going after a moment, or hidden.
    val panelPlayer = settings.view.panelPlayer
    val controlsStay = panelPlayer == PanelPlayer.ALWAYS || panelPlayer == PanelPlayer.SMALL
    var controls by remember { mutableStateOf(true) }
    var volumeHeld by remember { mutableStateOf(false) }
    LaunchedEffect(lyricsOpen, queueOpen) { if (panelOpen) controls = panelPlayer != PanelPlayer.HIDDEN }
    LaunchedEffect(lyricsOpen, controls, volumeHeld, controlsStay) {
        if (lyricsDeckHides(lyricsOpen, controls, volumeHeld, singControls = false, controlsStay, karaokeScoring = false)) { delay(5000); controls = false }
    }
    // The listener's "What's on the player"; the header over the lyrics and the queue always says which song it is.
    val on = { part: PlayerPart -> settings.shows(part) || inHeader }

    // ------------------------------------------------------------ Gestures
    var seekFlash by remember { mutableStateOf<SeekFlash?>(null) }
    LaunchedEffect(seekFlash?.at) { if (seekFlash != null) { delay(SEEK_LABEL_MS); seekFlash = null } }
    fun seek(ahead: Boolean, seconds: Int) {
        if (away.now.durationMs <= 0) return
        away.seekBy(if (ahead) seconds * 1000L else -seconds * 1000L)
        seekFlash = SeekFlash(ahead, if (seekFlash?.ahead == ahead) seekFlash!!.steps + 1 else 1, System.nanoTime(), seconds)
    }
    // One that does nothing for this song is as one set to Nothing: no buzz, and the cover stays put (#222).
    fun set(g: PlayerGesture) = if (liveDoes(g, away.now) && (hasLyrics || g != PlayerGesture.LYRICS)) g else PlayerGesture.NONE
    val setNow by rememberUpdatedState<(PlayerGesture) -> PlayerGesture> { set(it) }
    fun run(g: PlayerGesture) {
        when (g) {
            PlayerGesture.SEEK_BACK, PlayerGesture.SEEK_AHEAD -> seek(g == PlayerGesture.SEEK_AHEAD, 10)
            PlayerGesture.LIKE -> c.library.toggleLike(away.song)
            PlayerGesture.QUEUE -> onQueue(!queueOpen)
            PlayerGesture.LYRICS -> onLyrics(!lyricsOpen)
            else -> away.run(g)
        }
    }
    val runNow by rememberUpdatedState<(PlayerGesture) -> Unit> { run(it) }
    val closeQueue by rememberUpdatedState { onQueue(false) }
    val closeNow by rememberUpdatedState(close)
    val sleeve = Modifier.pointerInput(lyricsOpen, queueOpen, pull) {
        if (lyricsOpen) return@pointerInput
        var total = 0f
        detectVerticalDragGestures(
            onDragStart = { total = 0f },
            onDragEnd = {
                val up = setNow(c.settings.current.gestures.coverSwipeUp)
                when {
                    queueOpen -> if (total > 90f) { haptics.gestureEnd(); closeQueue() }
                    pull.far -> closeNow()
                    total < -90f && up != PlayerGesture.NONE -> { pull.back(); haptics.gestureEnd(); runNow(up) }
                    else -> pull.back()
                }
            },
            onDragCancel = { pull.back() },
        ) { change, amount ->
            change.consume()
            total += amount
            if (!queueOpen) pull.to(total)
        }
    }
    val step = settings.doubleTapSeekSeconds
    val taps = Modifier.coverTapsAndHolds(
        panelOpen = panelOpen, tapShowsDeck = false, coverTap = set(settings.gestures.coverTap),
        doubleTap = set(settings.gestures.coverDoubleTap.takeUnless { it == PlayerGesture.SEEK_SIDES && step <= 0 } ?: PlayerGesture.NONE),
        longPress = set(settings.gestures.coverLongPress), seekStep = step, onToggleDeck = {},
        onTapGesture = { haptics.click(); runNow(it) },
        onSeekSide = { haptics.gestureEnd(); seek(it, step) },
        onDoubleTapGesture = { haptics.gestureEnd(); runNow(it) },
        onLongPressGesture = { haptics.click(); runNow(it) },
    )
    val swipe = remember { Animatable(0f) }
    fun sideSwipe(enabled: Boolean) = Modifier.sideSwipeGesture(
        enabled = enabled,
        gesture = { toLeft -> setNow(c.settings.current.gestures.let { if (toLeft) it.coverSwipeLeft else it.coverSwipeRight }) },
        onFollow = { x -> scope.launch { swipe.snapTo(x * 0.35f) } },
        onThreshold = { haptics.threshold() },
        onRelease = { scope.launch { swipe.animateTo(0f, spring(stiffness = Spring.StiffnessMediumLow)) } },
    ) { haptics.gestureEnd(); runNow(it) }

    // ------------------------------------------------------------ Sizes
    val artTitleGap = if (compact) COMPACT_ART_TITLE_GAP else ART_TITLE_GAP
    val boxPad = if (compact) COMPACT_ART_BOX_PAD else ART_BOX_TOP_PAD
    val roomyCover = settings.coverSize != CoverSize.STANDARD
    val ownReduceMotion = c.settings.stored.collectAsState().value.reduceMotion
    val artScale by animateFloatAsState(
        pausedCoverScale(playing, settings.artShrinkOnPause, ownReduceMotion, fullWidth = settings.coverSize == CoverSize.FULL),
        spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessLow), label = "artScale",
    )
    val corners = if (settings.coverSize == CoverSize.FULL) 0.dp else settings.player.artCorners.dp
    val artShape = if (settings.shapes.player != CoverShape.ROUNDED) CoverShapes.of(settings.shapes.player, corners) else RoundedCornerShape(lerp(corners, 8.dp, panelT.value))
    val statusTop = statusBarRoom().asPaddingValues().calculateTopPadding()
    var stripPx by remember { mutableIntStateOf(0) }

    Column(Modifier.fillMaxSize().windowInsetsPadding(statusBarRoom()).navigationBarsPadding().then(sideSwipe(!panelOpen)), horizontalAlignment = Alignment.CenterHorizontally) {
        LiveStrip(now.device.name, Modifier.onSizeChanged { stripPx = it.height }.then(drag))
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = PLAYER_GUTTER), horizontalAlignment = Alignment.CenterHorizontally) {
            BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().then(if (panelOpen) Modifier else drag)
                    .padding(top = boxPad, bottom = if (compact) COMPACT_ART_BOX_PAD else if (roomyCover) ART_BOX_BOTTOM_PAD_ROOMY else ART_BOX_BOTTOM_PAD),
            ) {
                val titleStyle = playerTitleStyle(MaterialTheme.typography, settings)
                val artistStyle = playerArtistStyle(MaterialTheme.typography, settings)
                val headerHeight = playerHeaderHeight(song.title, titleStyle, song.artistText, artistStyle)
                val extra = if (settings.player.layout == PlayerLayout.COVER) maxOf(settings.coverSize.extra, CoverSize.LARGE.extra) else settings.coverSize.extra
                val fullWidth = settings.coverSize == CoverSize.FULL && settings.shapes.player == CoverShape.ROUNDED
                val (artWidth, fullArt) = coverBox(
                    maxWidth, maxHeight, extra.dp, fullWidth, titleRoom = artTitleGap + headerHeight,
                    compactMax = if (compact) (window.heightDp * COMPACT_COVER_SHARE).dp else null,
                )
                val roomHidden = compact && fullArt == 0.dp && !inHeader
                val slack = (maxHeight - fullArt - artTitleGap - headerHeight).coerceAtLeast(0.dp)
                val groupTop = slack / 2
                val bleedRoomy = hero && settings.view.bleedRoomy
                val titleDrop = if (bleedRoomy) slack - groupTop else if (compact) 0.dp else minOf(slack / 2, TITLE_DROP_MAX)
                val banner = statusTop + with(density) { stripPx.toDp() } + boxPad + groupTop + fullArt + artTitleGap / 2 + if (bleedRoomy) titleDrop + artTitleGap / 2 else 0.dp
                if (!panelOpen && stripPx > 0) SideEffect { onHeroHeight(banner) }
                val artStart = (maxWidth - artWidth) / 2
                fun artSize(): Dp = lerp(fullArt, THUMB_SIZE, p())
                fun artWidthNow(): Dp = lerp(artWidth, THUMB_SIZE, p())
                fun titleTop(): Dp = lerp(groupTop + fullArt + artTitleGap + titleDrop, 0.dp, p())

                // ---- The cover (the header's thumbnail over the lyrics and the queue)
                var flash by remember { mutableStateOf<PlayFlash?>(null) }
                Box(
                    Modifier.then(collapsedHeaderModifier(inHeader))
                        .offset { IntOffset(lerp(artStart, 0.dp, p()).roundToPx(), lerp(groupTop, 0.dp, p()).roundToPx()) }
                        .measuredBox(::artWidthNow, ::artSize).testTag("liveCover").then(sleeve).then(taps)
                        .graphicsLayer {
                            val s = artScale + (1f - artScale) * p()
                            scaleX = s; scaleY = s
                            translationX = swipe.value * (1f - p())
                        }
                        .smallCoverTaps(
                            lyricsOpen, queueOpen, settings.behavior.lyricsCoverPlays, playing,
                            onPlayPause = { flash = playFlashAfterTap(playing); away.togglePlay() }, onClose = { onLyrics(false); onQueue(false) }, name = song.title,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (settings.drawsCover(inHeader) && !roomHidden) LiveCover(
                        art, artShape, Modifier.graphicsLayer { alpha = if (heroUp) 1f - heroShown() else if (!settings.shows(PlayerPart.COVER)) p() else 1f },
                    )
                    seekFlash?.takeIf { !inHeader }?.let { f -> SeekLabel(f, Modifier.align(if (f.ahead) Alignment.CenterEnd else Alignment.CenterStart).padding(horizontal = 18.dp)) }
                    flash?.let { f ->
                        LaunchedEffect(f) { delay(700); flash = null }
                        PlayFlashSign(f, artShape, Modifier.matchParentSize())
                    }
                }

                // ---- Title, artist, like
                Row(
                    Modifier.then(collapsedHeaderModifier(inHeader)).fillMaxWidth()
                        .offset { IntOffset(0, (titleTop() - lerp(0.dp, (headerHeight - THUMB_SIZE) / 2, p())).roundToPx()) }
                        .layout { measurable, constraints ->
                            val start = lerp(0.dp, THUMB_SIZE + 12.dp, p()).roundToPx()
                            val placed = measurable.measure(constraints.offset(horizontal = -start))
                            layout(constraints.constrainWidth(placed.width + start), constraints.constrainHeight(placed.height)) { placed.placeRelative(start, 0) }
                        }
                        .height(headerHeight).then(sleeve).then(sideSwipe(lyricsOpen)).inked(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val centered = settings.player.titleAlign == PlayerTitleAlign.CENTER && !inHeader
                    val heart = now.song.id != null && on(PlayerPart.LIKE)
                    if (centered && heart) Spacer(Modifier.width(titleHeaderButtonsWidth(1)))
                    val scrolls = playerTitleScrolls(panelT.value < 0.01f, covered, settings.player.titleScroll, playing)
                    Column(
                        Modifier.weight(1f).graphicsLayer {
                            val s = 1f - 0.2f * p()
                            scaleX = s; scaleY = s
                            transformOrigin = TransformOrigin(if (centered) 0.5f else 0f, 0.5f)
                        },
                        horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
                    ) {
                        if (on(PlayerPart.TITLE)) PlayerMarquee(song.title, titleStyle, Color.White, scrolls, Modifier.testTag("liveTitle"))
                        if (on(PlayerPart.ARTIST)) PlayerMarquee(song.artistText, artistStyle, Color.White.copy(alpha = 0.6f), scrolls, delayMs = 5500)
                    }
                    if (heart) { Spacer(Modifier.width(TITLE_BUTTONS_LEAD)); LiveLike(away) }
                }

                // ---- The lyrics and the queue, under the header
                if (lyricsOpen && settled) LyricsPanel(
                    lyrics, playing && !covered, controls, onRevealControls = { controls = true }, onHideControls = { if (!controlsStay) controls = false },
                    modifier = Modifier.fillMaxSize().padding(top = HEADER_HEIGHT).graphicsLayer { alpha = panelFade }, onChangeSource = onLyricsSource,
                )
                if (queueOpen && settled) LiveQueue(
                    away, onReveal = { controls = true }, onHide = { if (!controlsStay) controls = false },
                    modifier = Modifier.fillMaxSize().padding(top = HEADER_HEIGHT + 8.dp).graphicsLayer { alpha = panelFade; translationY = (1f - panelFade) * 26.dp.toPx() },
                )
            }

            // ------------------------------------------------ The controls
            AnimatedVisibility(
                !panelOpen || controls || controlsStay,
                enter = expandVertically(tween(420, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) + fadeIn(tween(420)),
                exit = shrinkVertically(tween(420, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top) + fadeOut(tween(300)),
            ) {
                Column(Modifier.testTag("liveDeck").inked(), horizontalAlignment = Alignment.CenterHorizontally) {
                    val small = panelOpen && (panelPlayer == PanelPlayer.SMALL || compact)
                    val tight = hero && settings.view.bleedRoomy && !panelOpen
                    val parts = settings.player.deck.filter {
                        when (it) {
                            DeckPart.STRIP -> hasLyrics && !lyricsOpen && settings.lyrics.onPlayer && !small && !(compact && window.compactTight)
                            DeckPart.SCRUBBER -> settings.shows(PlayerPart.PROGRESS)
                            DeckPart.TRANSPORT -> true
                            // The volume keys are this phone's: the other device's volume has only this bar.
                            DeckPart.VOLUME -> now.volume != null && !small && !compact
                            // The way to the lyrics and the queue (there's no ⋯ menu here to have them).
                            DeckPart.BUTTONS -> !(compact && panelOpen)
                        }
                    }
                    val spacing = deckSpacing(parts, volumeShown = true, small, tight = tight || compact)
                    spacing.parts.forEachIndexed { i, part ->
                        when (part) {
                            DeckPart.STRIP -> CurrentLyricStrip(lyrics, playing && !covered, singleLine = compact) { onLyrics(true) }
                            DeckPart.SCRUBBER -> PlayheadScrubber(position, now.durationMs)
                            DeckPart.TRANSPORT -> LiveTransport(away, compact = small || tight || compact, snug = compact)
                            DeckPart.VOLUME -> LiveVolume(away) { volumeHeld = it }
                            DeckPart.BUTTONS -> ButtonsCapsule(settings.view.buttonsPill) {
                                if (hasLyrics) BottomGlyph(
                                    if (lyricsOpen) PrismIcons.LyricsFilled else PrismIcons.Lyrics, tr(if (lyricsOpen) R.string.close_lyrics else R.string.lyrics), lyricsOpen, { onLyrics(!lyricsOpen) },
                                )
                                BottomGlyph(PrismIcons.Queue, tr(R.string.up_next), queueOpen, { onQueue(!queueOpen) })
                            }
                        }
                        spacing.gaps.getOrNull(i)?.let { Spacer(Modifier.height(it)) }
                    }
                    Spacer(Modifier.height((if (small || compact) 6.dp else if (tight) 8.dp else 12.dp) + spacing.below))
                }
            }
            playHere(Modifier.padding(bottom = if (compact) 6.dp else 14.dp).inked(), compact)
        }
    }
}

// ---------------------------------------------------------------------------- Wide

/** A tablet, an unfolded foldable or a phone on its side: the cover and the controls beside the lyrics or the queue. */
@Composable
private fun LiveWide(
    away: AwayPlayer, position: State<Long>, lyrics: LyricsState, art: Art, drag: Modifier, queueOpen: Boolean, onQueue: (Boolean) -> Unit,
    hasLyrics: Boolean, covered: Boolean, onLyricsSource: () -> Unit, playHere: @Composable (Modifier, Boolean) -> Unit,
) {
    val settings = LocalAppSettings.current
    val window = LocalWindowLayout.current
    val density = LocalDensity.current
    val now = away.now
    val deck: @Composable (Boolean) -> Unit = { short ->
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (settings.shows(PlayerPart.PROGRESS)) {
                PlayheadScrubber(position, now.durationMs)
                Spacer(Modifier.height(if (short) 2.dp else 8.dp))
            }
            LiveTransport(away, compact = short, snug = short)
            if (!short && now.volume != null) { Spacer(Modifier.height(10.dp)); LiveVolume(away) {} }
            Spacer(Modifier.height(if (short) 4.dp else 14.dp))
            playHere(Modifier, short)
        }
    }
    val cover: @Composable (Dp) -> Unit = { side -> WideCover(away.song, false, now.playing, covered, null, false, art.request, side) }

    val hinge = window.hinge
    if (window.tabletop && hinge != null) {
        Column(Modifier.fillMaxSize()) {
            Box(
                Modifier.fillMaxWidth().height(with(density) { hinge.top.toDp() }).windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp).then(drag),
                contentAlignment = Alignment.Center,
            ) { cover(Dp.Unspecified) }
            Spacer(Modifier.height(with(density) { (hinge.bottom - hinge.top).toDp() }))
            Column(Modifier.fillMaxWidth().weight(1f).windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 32.dp, vertical = 8.dp)) {
                LiveStrip(now.device.name, Modifier, handle = false)
                LiveCredits(away)
                if (hasLyrics) CurrentLyricStrip(lyrics, now.playing && !covered, onClick = null)
                deck(true)
            }
        }
        return
    }
    Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        BoxWithConstraints(Modifier.weight(if (window.shortLandscape) 0.5f else 0.46f).fillMaxHeight().padding(horizontal = 24.dp)) {
            val short = maxHeight < 520.dp
            Column(Modifier.fillMaxSize()) {
                LiveStrip(now.device.name, drag, handle = !short)
                if (short) Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BoxWithConstraints(Modifier.fillMaxHeight().aspectRatio(1f, matchHeightConstraintsFirst = true), contentAlignment = Alignment.Center) { cover(minOf(maxWidth, maxHeight)) }
                    Spacer(Modifier.width(16.dp))
                    Box(Modifier.weight(1f)) { LiveCredits(away) }
                } else {
                    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { cover(minOf(maxWidth, maxHeight)) }
                    Spacer(Modifier.height(16.dp))
                    LiveCredits(away)
                }
                Spacer(Modifier.height(if (short) 4.dp else 10.dp))
                deck(short)
                Spacer(Modifier.height(if (short) 4.dp else 12.dp))
            }
        }
        Column(Modifier.weight(if (window.shortLandscape) 0.5f else 0.54f).fillMaxHeight().padding(start = 8.dp, end = 24.dp, top = 8.dp)) {
            val pane = if (queueOpen || !hasLyrics) PlayerPane.QUEUE else PlayerPane.LYRICS
            PaneTabs(
                pane, { onQueue(it == PlayerPane.QUEUE) }, Modifier.padding(bottom = 6.dp),
                panes = if (hasLyrics) listOf(PlayerPane.LYRICS, PlayerPane.QUEUE) else listOf(PlayerPane.QUEUE),
            )
            Crossfade(pane, Modifier.weight(1f).fillMaxWidth(), animationSpec = tween(220), label = "pane") { shown ->
                if (shown == PlayerPane.QUEUE) LiveQueue(away, onReveal = {}, onHide = {}, modifier = Modifier.fillMaxSize())
                else LyricsPanel(
                    lyrics, now.playing && !covered, controlsOpen = true, onRevealControls = {}, onHideControls = {}, modifier = Modifier.fillMaxSize(),
                    lyricsGround = false, onChangeSource = onLyricsSource,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------- Parts

/** The handle, and where this plays: the green dot and "Playing on Desktop". As tall as its words need. */
@Composable
private fun LiveStrip(device: String, modifier: Modifier, handle: Boolean = true) {
    Column(modifier.fillMaxWidth().heightIn(min = DISMISS_STRIP).inked(), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(6.dp))
        if (handle) {
            if (LocalAppSettings.current.player.handle) Box(Modifier.size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.6f)))
            Spacer(Modifier.height(8.dp))
        }
        LiveLine(
            tr(R.string.playing_on, device), MaterialTheme.typography.labelLarge, Color.White, dark = true, lines = 2,
            modifier = Modifier.padding(horizontal = PLAYER_GUTTER, vertical = 2.dp).testTag(LiveTags.DEVICE),
        )
    }
}

/** The cover in the listener's shape; a song without one has the app's own made cover. */
@Composable
private fun LiveCover(art: Art, shape: Shape, modifier: Modifier) {
    val away = LocalAwayPlayer.current ?: return
    Box(
        modifier.fillMaxSize().shadow(if (art.loaded || art.url == null) 10.dp else 0.dp, CoverShapes.shadowOf(shape)).clip(shape).background(Color.Black.copy(alpha = 0.18f)),
        contentAlignment = Alignment.Center,
    ) {
        if (art.url == null) LocalCoverFill(away.song)
        else if (!art.loaded) Icon(PrismIcons.Song, null, tint = Color.White.copy(alpha = 0.35f), modifier = Modifier.size(40.dp))
        PlayerCoverImage(art.url, art.request, onLoaded = { art.loaded = true }, modifier = Modifier.fillMaxSize())
    }
}

@Composable
private fun LiveLike(away: AwayPlayer) {
    val library = LocalContainer.current.library
    val liked by library.likedIds.collectAsState()
    val on = away.song.id in liked
    CircleGlyph(if (on) PrismIcons.HeartFilled else PrismIcons.Heart, tr(if (on) R.string.remove_from_liked else R.string.widget_like), on) { library.toggleLike(away.song) }
}

/** Title, artist and like beside or under a wide player's cover. */
@Composable
private fun LiveCredits(away: AwayPlayer) {
    val settings = LocalAppSettings.current
    val song = away.song
    val scrolls = playerTitleScrolls(open = true, covered = false, setting = settings.player.titleScroll, playing = away.now.playing)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            val type = MaterialTheme.typography.titleLarge
            if (settings.shows(PlayerPart.TITLE)) PlayerMarquee(song.title, type.copy(fontSize = 22.sp, lineHeight = 28.sp), Color.White, scrolls, Modifier.testTag("liveTitle"))
            if (settings.shows(PlayerPart.ARTIST)) PlayerMarquee(song.artistText, type.copy(fontSize = 17.sp, lineHeight = 22.sp), Color.White.copy(alpha = 0.6f), scrolls, delayMs = 5500)
        }
        if (away.now.song.id != null && settings.shows(PlayerPart.LIKE)) { Spacer(Modifier.width(10.dp)); LiveLike(away) }
    }
}

@Composable
private fun LiveTransport(away: AwayPlayer, compact: Boolean, snug: Boolean) {
    val now = away.now
    TransportButtons(
        now.playing, now.buffering, previousEnabled = true, nextEnabled = now.coming.isNotEmpty(), compact = compact, episode = now.song.kind == LiveKind.EPISODE,
        skips = LocalAppSettings.current.shows(PlayerPart.PREV_NEXT), snug = snug,
        onPlayPause = away::togglePlay, onPrevious = away::previous, onPreviousSong = away::previous, onNext = away::next,
        onSeekBy = { if (away.now.durationMs > 0) away.seekBy(it) },
    )
}

@Composable
private fun LiveVolume(away: AwayPlayer, onHeld: (Boolean) -> Unit) {
    val cover = if (LocalAppSettings.current.volumeMatchesProgress) LocalContainer.current.covers.art(away.song) else null
    VolumeBar(away.volume, { onHeld(true); away.dragVolume(it) }, { away.releaseVolume(); onHeld(false) }, cover)
}

/** "Play here": the one clear button. While the music comes over it says so and can't be pressed again. */
@Composable
private fun PlayHereButton(moving: Boolean, modifier: Modifier, short: Boolean, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    Button(
        { haptics.click(); onClick() }, modifier.heightIn(min = if (short) 40.dp else 46.dp).testTag(LiveTags.PLAY_HERE), enabled = !moving, shape = LocalUi.current.button,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.White, contentColor = Color.Black,
            disabledContainerColor = Color.White.copy(alpha = 0.18f), disabledContentColor = Color.White,
        ),
        elevation = null, contentPadding = PaddingValues(horizontal = 24.dp, vertical = if (short) 6.dp else 10.dp),
    ) {
        Row(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (moving) CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
            else Icon(PrismIcons.Play, null, Modifier.size(18.dp))
            Text(tr(if (moving) R.string.live_moving else R.string.live_play_here), Modifier.weight(1f, fill = false), textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
