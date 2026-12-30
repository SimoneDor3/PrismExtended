package desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import desktop.data.EmptyMusicSource
import desktop.data.FakeLibraryActions
import desktop.data.LibraryActionResult
import desktop.data.LibraryActions
import desktop.data.MusicSource
import desktop.player.PlayerController
import desktop.player.RepeatMode
import desktop.player.problems
import desktop.signin.SignInController
import desktop.signin.SignInStrings
import desktop.ui.about.AboutScreen
import desktop.ui.chrome.BottomPlayerBar
import desktop.ui.chrome.UpdateBanner
import desktop.app.DesktopUpdates
import desktop.ui.chrome.DesktopSidebar
import desktop.ui.chrome.joinedPageCorner
import desktop.ui.chrome.DesktopTitleBar
import desktop.ui.components.AddToPlaylistDialog
import desktop.ui.components.DeletePlaylistDialog
import desktop.ui.components.PlaylistNameDialog
import desktop.ui.components.SongActions
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import desktop.ui.input.ShortcutActions
import desktop.data.queuePanelHidden
import desktop.data.setQueuePanelHidden
import desktop.ui.input.handleDesktopKeyEvent
import desktop.ui.state.WithPlayhead
import desktop.ui.state.seenState
import desktop.ui.state.steadyState
import desktop.ui.live.AwayView
import desktop.ui.live.LiveAlsoLine
import desktop.ui.live.LiveFullPlayer
import desktop.ui.live.LiveScreens
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.screens.AlbumScreen
import desktop.ui.screens.ArtistScreen
import desktop.ui.screens.ExploreScreen
import desktop.ui.screens.FullPlayerView
import desktop.ui.shared.DesktopScreenBackdrop
import desktop.ui.shared.SharedDrawing
import desktop.ui.shared.backdropScreenOf
import desktop.ui.screens.HomeScreen
import desktop.ui.screens.MixScreen
import desktop.ui.screens.LibraryScreen
import desktop.ui.screens.MoodScreen
import desktop.ui.screens.PlaceholderSectionScreen
import desktop.ui.screens.PlaylistScreen
import desktop.ui.screens.SearchScreen
import desktop.ui.signin.SignInScreen
import desktop.ui.signin.BringLibraryCard
import desktop.ui.signin.StartupNotice
import desktop.data.backup.LibraryImporter
import desktop.ui.state.DesktopNavigator
import desktop.ui.state.FullPlayerTab
import desktop.ui.state.Route
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.tour.desktopTourAnchor
import desktop.foryou.withHolidays

/**
 * Root desktop shell combining the custom title bar, sidebar, page router, bottom player bar,
 * full-player overlay, and keyboard shortcuts.
 */
@Composable
fun PrismDesktopShell(
    player: PlayerController,
    searchSource: SearchSource,
    lyricsLoader: LyricsLoader = LyricsLoader.None,
    musicSource: MusicSource = EmptyMusicSource,
    isLoggedIn: Boolean = false,
    onSignIn: () -> Unit = {},
    navigator: DesktopNavigator = remember { DesktopNavigator() },
    darkTheme: Boolean = false,
    onToggleTheme: () -> Unit = {},
    onToggleMiniPlayer: () -> Unit = {},
    onMinimize: () -> Unit = {},
    onToggleMaximize: () -> Unit = {},
    onClose: () -> Unit = {},
    initialFullPlayerOpen: Boolean = false,
    /** Counts asks from outside (the mini player's lyric line) to open the full player; each new value opens it. */
    fullPlayerRequests: Int = 0,
    titleBarWrapper: @Composable (@Composable () -> Unit) -> Unit = { it() },
    modifier: Modifier = Modifier,
    /** The sign-in (from the phone or a backup); null shows the sign-in page as a placeholder. */
    signIn: SignInController? = null,
    /** Brings a phone backup's library into this computer's database; null when there is no database this run. */
    libraryImporter: LibraryImporter? = null,
    /** A line across the top at start: the library couldn't be opened (from a newer Prism, or unreadable). */
    startupNotice: String? = null,
    /** GitHub's latest release, offered across the top when it is newer; null in tests and checks. */
    updates: DesktopUpdates? = null,
    /** Quits Prism (the update's installer is open and needs Prism's files). */
    onQuit: () -> Unit = {},
    /** Library write actions (likes, playlists); defaults to an in-memory fake for tests without a DB. */
    libraryActions: LibraryActions? = null,
    /** Made for you on Home and its mix pages (desktop.foryou). */
    forYou: desktop.foryou.ForYouHome = desktop.foryou.ForYouHome.None,
    /** "Start radio" for the song playing (in the full player's Up next); null hides it. */
    onStartRadio: ((com.prism.music.data.model.Song) -> Unit)? = null,
    /** YouTube Music's Related for a song (the full player's Related tab); null hides the tab. */
    relatedSource: (suspend (com.prism.music.data.model.Song) -> com.prism.music.data.model.Related)? = null,
    /** The title bar's theme menu (theme mode, Look code, reset); null keeps the plain toggle. */
    themeMenu: desktop.ui.chrome.ThemeMenuActions? = null,
    /** Settings (desktop.ui.settings): draws the page with this key (null: the first) and opens another; null shows a placeholder. */
    settingsContent: (@Composable (page: String?, onPage: (String) -> Unit) -> Unit)? = null,
    /** This computer's plays, likes, genres and bios, for Home, Library, Search and the album, artist and playlist pages. */
    listening: desktop.data.ListeningData = desktop.data.ListeningData.None,
    /** The settings, for what the full player changes itself (right-hand time, edge to edge, full window view). */
    playerPrefs: com.prism.music.data.prefs.SettingsRepository? = null,
    /** The sound device's name under the full player's controls (desktop.os.OutputDeviceName); null shows none. */
    outputDevice: (() -> String?)? = null,
    /** Search's recent searches (kept in the data folder by Main; in memory by default). */
    recentSearches: desktop.data.RecentSearches = remember { desktop.data.RecentSearches.inMemory() },
    /** Home's holiday mixes and New from your artists (none by default). */
    homeExtras: desktop.foryou.HomeExtras = desktop.foryou.HomeExtras.None,
    /** Replay: this computer's plays, Rewind, milestones (desktop.replay); none shows its empty page. */
    replay: desktop.replay.Replay = desktop.replay.Replay.None,
    /** Library's Spotify playlists and Uploads (B6, B9); none by default. */
    libraryExtras: desktop.ui.screens.LibraryExtras = desktop.ui.screens.LibraryExtras.None,
    /** Podcasts (YouTube + RSS, episode progress, speed); null hides Podcasts entry points. */
    podcasts: desktop.podcasts.DesktopPodcasts? = null,
    /** Smart playlists and tags on the desktop database; null hides Smart playlists and tag editing. */
    ownLibrary: desktop.library.OwnLibrary? = null,
    /**
     * Sync 1b: Prism's playlists kept in the YouTube account, read again after each account read. Its mirrors stay in the
     * sidebar: the desktop has no list of Prism's own (non-smart) playlists yet, so the mirror is how they show here.
     */
    playlistMirror: com.prism.music.data.PrismPlaylistMirror? = null,
    // desktop/finish-m9 (B49): links and files handed in from CLI, single-instance handoff, or drag-and-drop.
    incomingArgs: kotlinx.coroutines.flow.Flow<List<String>>? = null,
    /** Resolves a single YouTube video id to a [Song] when a watch/youtu.be link is opened. */
    resolveVideo: (suspend (String) -> Song?)? = null,
    /** One page of a watch queue, for links that name a list; null plays such a link's song alone. */
    watchNext: (suspend (videoId: String?, listId: String?, continuation: String?) -> com.prism.music.data.model.NextResult)? = null,
    /** The songs of a `watch_videos` link's ids. */
    watchVideos: (suspend (List<String>) -> List<Song>)? = null,
    // desktop/finish-m9 (B42): Blend controller; null hides Blend entry points.
    blends: desktop.blend.DesktopBlends? = null,
    // desktop/finish-m9 (B46): First steps / What's new store; null disables auto-start in tests.
    tourStore: desktop.ui.tour.DesktopTourStore? = null,
    /** Counts external requests to open What's new (e.g. from Settings → Backup & about). */
    whatsNewRequests: Int = 0,
    /** What the paired phone plays (desktop.ui.live); null with the switch off. */
    live: LiveScreens? = null,
) {
    // Everything here but the playhead; the player bar, the full player and the Ambient screen, which draw it, take [ticking] by themselves.
    val playerState by player.steadyState()
    val ticking = player.seenState()
    val sleepActions = remember(player) { desktop.ui.player.SleepTimerActions.of(player) }
    val account = signIn?.account?.collectAsState()?.value
    // With a sign-in controller the account decides: Library, the sidebar's playlists and every "Sign in" follow it.
    val signedIn = if (signIn != null) account != null else isLoggedIn
    val openSignIn: () -> Unit = if (signIn != null) ({ navigator.navigate(Route.SignIn) }) else onSignIn
    val colors = PrismDesktopTheme.colors
    val scope = rememberCoroutineScope()

    val fallbackActions = remember { FakeLibraryActions(signedIn = signedIn) }
    fallbackActions.signedIn = signedIn
    val actions = libraryActions ?: fallbackActions

    var searchQuery by remember { mutableStateOf("") }
    var isSearchFocused by remember { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }

    var fullPlayerOpen by remember { mutableStateOf(initialFullPlayerOpen) }
    var fullPlayerTab by remember { mutableStateOf(FullPlayerTab.UP_NEXT) }
    // The full player open is the phone's (desktop.ui.live), not this computer's own.
    var fullPlayerTheirs by remember { mutableStateOf(false) }
    // "Play here" done with the phone's player open: this computer's own takes its place, without flying in.
    var handedOver by remember { mutableStateOf(false) }
    val liveNow by rememberUpdatedState(live)
    /** Opens the full player of what the player bar shows ([theirs]: the phone's). */
    fun openFullPlayer(tab: FullPlayerTab, theirs: Boolean = liveNow?.bar == true) {
        fullPlayerTab = tab
        fullPlayerTheirs = theirs
        fullPlayerOpen = true
    }
    // The phone's song is gone: its player closes.
    val liveThere = live?.there == true
    LaunchedEffect(liveThere) { if (!liveThere && fullPlayerTheirs) fullPlayerOpen = false }
    // The song's video filling the window (the full player's "Full screen"): Esc and closing the player take it back into the player.
    val musicVideos = desktop.video.LocalMusicVideos.current
    fun leaveFullVideo(): Boolean {
        if (musicVideos == null || !musicVideos.mode.value || musicVideos.where.value != desktop.video.MusicVideos.Where.FULL_WINDOW) return false
        musicVideos.show(desktop.video.MusicVideos.Where.PLAYER)
        return true
    }
    LaunchedEffect(fullPlayerOpen) { if (!fullPlayerOpen) { handedOver = false; leaveFullVideo() } }
    // desktop/finish-m9: Ambient / desk screen (B50).
    var ambientOpen by remember { mutableStateOf(false) }
    // desktop/finish-m9 (B46): First steps closing card and What's new dialog.
    var tourClosingOpen by remember { mutableStateOf(false) }
    var whatsNewOpen by remember { mutableStateOf(false) }
    LaunchedEffect(whatsNewRequests) { if (whatsNewRequests > 0) whatsNewOpen = true }
    LaunchedEffect(tourStore) {
        if (tourStore != null) {
            when {
                tourStore.shouldShowFirstSteps() -> {
                    desktop.ui.tour.DesktopFirstSteps.start { end ->
                        tourStore.markFirstStepsDone()
                        if (end == desktop.ui.tour.DesktopCoachEnd.FINISHED) tourClosingOpen = true
                    }
                }
                tourStore.shouldShowWhatsNew() -> {
                    whatsNewOpen = true
                }
            }
        }
    }
    // Player → Cover animation, opening and closing: the full player stays a moment as its cover flies back into the bar.
    val shellSettings = PrismDesktopTheme.settings
    var playerShownOpen by remember { mutableStateOf(initialFullPlayerOpen) }
    var playerLeaving by remember { mutableStateOf(false) }
    LaunchedEffect(fullPlayerOpen) {
        val back = shellSettings.view.coverFlight && shellSettings.view.coverFlightBack && !shellSettings.reduceMotion
        try {
            if (playerShownOpen && !fullPlayerOpen && back) { playerLeaving = true; delay(desktop.ui.screens.COVER_FLIGHT_MS.toLong()) }
        } finally { playerLeaving = false; playerShownOpen = fullPlayerOpen }
    }
    val likedIds by actions.likedIds.collectAsState()
    val playlistsVersion by actions.playlistsVersion.collectAsState()
    var volumeBeforeMute by remember { mutableFloatStateOf(0.65f) }
    var sidebarPlaylists by remember { mutableStateOf<List<PlaylistItem>>(emptyList()) }

    var statusMessage by remember { mutableStateOf<String?>(null) }
    var addToPlaylistSong by remember { mutableStateOf<Song?>(null) }
    var newPlaylistOpen by remember { mutableStateOf(false) }
    var newPlaylistFirstSong by remember { mutableStateOf<Song?>(null) }
    var renameTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var deleteTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var tagTarget by remember { mutableStateOf<Song?>(null) }
    var newSmartOpen by remember { mutableStateOf(false) }

    // desktop/offline: its notices (a lyrics save, files that won't open) show in the status line.
    val offlineNotices = desktop.offline.LocalOffline.current
    LaunchedEffect(offlineNotices) { offlineNotices?.notices?.collect { statusMessage = it } }
    // What the player has to say (a song that won't play, explicit songs left out), as the phone's messages.
    LaunchedEffect(player) { player.state.problems().collect { statusMessage = it } }

    LaunchedEffect(statusMessage) {
        if (statusMessage != null) {
            delay(3_500)
            statusMessage = null
        }
    }

    // desktop/finish-m9 (B49): route openFiles() notices to the window's status toast and dispatch links/files.
    androidx.compose.runtime.DisposableEffect(Unit) {
        desktop.app.openFilesNoticeSink = { msg -> statusMessage = msg }
        onDispose { desktop.app.openFilesNoticeSink = null }
    }

    val connect = desktop.connect.LocalConnect.current
    val handedFiles = remember(scope) { desktop.app.FileGather(scope, open = { desktop.app.openFiles(it) }) }
    fun openLaunchTarget(target: desktop.app.LaunchTarget) {
        when (target) {
            is desktop.app.LaunchTarget.Song -> {
                statusMessage = com.prism.music.tr(com.prism.music.R.string.d_link_opening)
                scope.launch {
                    val list = target.listId
                    val watch = if (list != null && watchNext != null) desktop.app.loadWatchList(target.videoId, list, watchNext) else null
                    if (watch != null) {
                        player.playList(watch.songs, watch.start, playlistSource(list!!.removePrefix("VL")))
                    } else {
                        val song = runCatching { resolveVideo?.invoke(target.videoId) }.getOrNull()
                            ?: Song(id = target.videoId, title = target.videoId)
                        player.playQueue(listOf(song), 0)
                    }
                    openFullPlayer(fullPlayerTab, theirs = false)
                    val more = watch?.rest?.invoke().orEmpty()
                    // Only while the link's list is still what plays.
                    val queued = player.state.value.queue.map { it.id }.toSet()
                    if (more.isNotEmpty() && watch != null && watch.songs.all { it.id in queued }) player.addToQueue(more)
                }
            }
            is desktop.app.LaunchTarget.Videos -> scope.launch {
                val songs = runCatching { watchVideos?.invoke(target.videoIds) }.getOrNull().orEmpty()
                if (songs.isNotEmpty()) {
                    player.playQueue(songs, 0)
                    openFullPlayer(fullPlayerTab, theirs = false)
                }
            }
            is desktop.app.LaunchTarget.Playlist -> {
                fullPlayerOpen = false
                navigator.navigate(Route.PlaylistPage(target.listId))
                // prism://play?list= starts it too (W4, 1.9.0 check: it only opened the page).
                if (target.autoPlay) scope.launch {
                    val songs = runCatching { musicSource.playlist(target.listId).songs }.getOrNull().orEmpty()
                    if (songs.isNotEmpty()) player.playList(songs, 0, playlistSource(target.listId))
                }
            }
            is desktop.app.LaunchTarget.Album -> {
                fullPlayerOpen = false
                navigator.navigate(Route.Album(target.browseId))
            }
            is desktop.app.LaunchTarget.Podcast -> {
                fullPlayerOpen = false
                navigator.navigate(Route.Podcast(target.browseId))
            }
            is desktop.app.LaunchTarget.Artist -> {
                fullPlayerOpen = false
                navigator.navigate(Route.Artist(target.channelId))
            }
            is desktop.app.LaunchTarget.PrismRoute -> {
                target.replayLink?.let { replay.open(it) }
                if (target.openPlayer) {
                    openFullPlayer(fullPlayerTab)
                } else if (target.route != null) {
                    fullPlayerOpen = false
                    navigator.navigate(target.route)
                }
            }
            // (Explorer starts one Prism per selected file, each handing over its own: gathered into one queue.)
            is desktop.app.LaunchTarget.Files -> handedFiles.add(target.paths)
            // (Asked about first, over any screen: desktop.ui.connect.ConnectOverlays.)
            is desktop.app.LaunchTarget.Party -> connect?.together?.open(target.text)
        }
    }

    LaunchedEffect(incomingArgs) {
        incomingArgs?.collect { argList ->
            desktop.app.LaunchLinks.parseArgs(argList).forEach(::openLaunchTarget)
        }
    }

    // The account read again by itself (desktop.data.AccountPull): when the window comes back to the front, and every
    // 15 minutes, so what the phone changed shows up here without a restart.
    val accountPull = remember { desktop.data.AccountPull() }
    var pullTick by remember { mutableIntStateOf(0) }
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    // The window's width in dp (0 until it is known): a narrow window gets the sidebar as its icon rail.
    val windowWidthDp = with(androidx.compose.ui.platform.LocalDensity.current) { androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width.toDp() }
    LaunchedEffect(windowFocused, signedIn) { if (signedIn && windowFocused && accountPull.onFocus()) pullTick++ }
    LaunchedEffect(signedIn) {
        while (signedIn) { delay(60_000); if (accountPull.onTimer()) pullTick++ }
    }
    LaunchedEffect(signedIn, account, musicSource, playlistsVersion, pullTick) {
        if (signedIn) {
            accountPull.pulled()
            // A read that fails keeps the last list (as on the phone), rather than emptying the sidebar.
            runCatching { musicSource.library() }.getOrNull()?.let { sidebarPlaylists = it.playlists }
            // Likes in line with the account, the phone's way (likes made here and not landed yet stay).
            runCatching { actions.syncLiked() }.getOrNull()?.let { statusMessage = it }
            // Sync 1b: mirrors of Prism's playlists changed on another device come in (switch on only).
            playlistMirror?.accountRead()
        } else {
            sidebarPlaylists = emptyList()
        }
    }

    val currentId = playerState.current?.id
    val isCurrentLiked = currentId != null && currentId in likedIds

    fun handleResult(res: LibraryActionResult, onSuccess: () -> Unit = {}) {
        when (res) {
            LibraryActionResult.SignInRequired -> openSignIn()
            is LibraryActionResult.Failed -> statusMessage = res.message
            is LibraryActionResult.Done -> {
                res.message?.let { statusMessage = it }
                onSuccess()
            }
            is LibraryActionResult.Created -> {
                res.message?.let { statusMessage = it }
                onSuccess()
            }
        }
    }

    // As on the phone, a like works signed out too: it is kept here and reaches the account after signing in.
    fun toggleLikeFor(song: Song) {
        scope.launch { handleResult(actions.toggleLike(song)) }
    }

    fun toggleLike() {
        val song = playerState.current ?: return
        toggleLikeFor(song)
    }

    val songActions = SongActions(
        enabled = true,
        signedIn = signedIn,
        likedIds = likedIds,
        onPlayNext = { player.playNext(listOf(it)) },
        onAddToQueue = { player.addToQueue(listOf(it)) },
        onToggleLike = ::toggleLikeFor,
        onAddToPlaylist = { song ->
            if (signedIn) addToPlaylistSong = song else openSignIn()
        },
        onEditTags = ownLibrary?.let { { song -> tagTarget = song } },
        onSignIn = openSignIn,
        onMessage = { statusMessage = it },
    )

    fun cycleRepeat() {
        val next = when (playerState.repeat) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        player.setRepeat(next)
    }

    fun toggleMute() {
        // The player's own, not the composed state: the key's actions are remembered.
        val volume = player.state.value.volume
        if (volume > 0.001f) {
            volumeBeforeMute = volume
            player.setVolume(0f)
        } else {
            // Back to the very volume it was muted at (the start's 0.65 if it was turned to nothing some other way).
            player.setVolume(volumeBeforeMute.takeIf { it > 0.001f } ?: 0.65f)
        }
    }

    // Any page asked for (the sidebar, a link, the tray's "About Prism") shows that page, not the full player over it.
    val navigations = navigator.navigations
    LaunchedEffect(navigations) { if (navigations > 0) fullPlayerOpen = false }
    // The mini player's lyric line: open the player as the bar's Lyrics button does.
    LaunchedEffect(fullPlayerRequests) {
        if (fullPlayerRequests > 0) openFullPlayer(FullPlayerTab.UP_NEXT)
    }

    fun focusSearch() {
        fullPlayerOpen = false
        if (navigator.current !is Route.Search) {
            navigator.navigate(Route.Search(searchQuery))
        }
        runCatching { searchFocusRequester.requestFocus() }
    }

    val shortcutActions = remember(player, navigator, onToggleMiniPlayer) {
        // This computer's player, unless it has nothing at all to play and the bar shows the phone's (LiveScreens.takesKeys).
        fun theirs() = liveNow?.takeIf { it.takesKeys }?.away
        ShortcutActions(
            onTogglePlay = { theirs()?.togglePlay() ?: player.togglePlay() },
            onNext = { theirs()?.next() ?: player.next() },
            onPrevious = { theirs()?.previous() ?: player.previous() },
            onVolumeDelta = { delta ->
                theirs()?.let { it.setVolume(it.volume + delta) } ?: player.setVolume((player.state.value.volume + delta).coerceIn(0f, 1f))
            },
            onToggleLyrics = { if (fullPlayerOpen) fullPlayerOpen = false else openFullPlayer(FullPlayerTab.UP_NEXT) },
            onToggleMiniPlayer = onToggleMiniPlayer,
            onFocusSearch = ::focusSearch,
            onBack = {
                if (fullPlayerOpen) fullPlayerOpen = false else navigator.back()
            },
            onForward = {
                if (!fullPlayerOpen) navigator.forward()
            },
            onOpenSettings = {
                fullPlayerOpen = false
                if (navigator.current !is Route.Settings) navigator.navigate(Route.Settings())
            },
            onEscape = {
                when {
                    desktop.ui.tour.DesktopCoach.run != null -> { desktop.ui.tour.DesktopCoach.skip(); true }
                    ambientOpen -> { ambientOpen = false; true }
                    // Only while the video is really there to leave (the phone's player and a song without one draw none).
                    fullPlayerOpen && !fullPlayerTheirs && musicVideos?.video?.value != null && leaveFullVideo() -> true
                    fullPlayerOpen -> { fullPlayerOpen = false; true }
                    else -> false
                }
            },
            onToggleAmbient = { ambientOpen = !ambientOpen },
            onSeekBy = { delta ->
                theirs()?.let { if (it.lengthKnown) it.seekBy(delta) } ?: run {
                    val length = player.state.value.durationMs
                    if (length > 0) player.seekTo((player.positionNow() + delta).coerceIn(0L, length))
                }
            },
            onToggleMute = { theirs()?.toggleMute() ?: toggleMute() },
        )
    }

    // Any text field with the keyboard, not the sidebar's search alone. (The page below isn't indented for this.)
    var typing by remember { mutableStateOf(false) }
    // Keys only come while something inside has the focus: as Prism opens, and after what had it is gone (the full player
    // closed), the shell takes it, so the shortcuts work without a click first.
    val shellFocus = remember { FocusRequester() }
    var focusInside by remember { mutableStateOf(false) }
    var focusOnAPart by remember { mutableStateOf(false) }
    LaunchedEffect(focusInside, windowFocused) {
        if (focusInside || !windowFocused) return@LaunchedEffect
        // A window coming back gives the focus to what had it before; only what is still without one a moment later is for the shell.
        delay(100)
        runCatching { shellFocus.requestFocus() }
    }
    desktop.ui.input.WatchTyping({ typing = it }) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .onFocusChanged { focusInside = it.hasFocus; focusOnAPart = it.hasFocus && !it.isFocused }
            .focusRequester(shellFocus)
            .background(colors.windowGradientEnd)
            .drawBehind {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(colors.windowGradientStart, colors.windowGradientMid, colors.windowGradientEnd),
                        center = Offset(size.width * 0.75f, -size.height * 0.1f),
                        radius = size.maxDimension * 1.1f,
                    )
                )
            }
            .onPreviewKeyEvent { event ->
                handleDesktopKeyEvent(event, isSearchFocused || typing, shortcutActions)
            }
            // Never a stop of its own for Tab: it can't take the focus from something inside.
            .focusProperties { canFocus = !focusOnAPart }
            .focusable(),
    ) {
        if (ambientOpen) {
            WithPlayhead(ticking) { now -> desktop.ui.player.AmbientScreen(
                state = now,
                lyricsLoader = lyricsLoader,
                positionNow = { player.positionNow() },
                onExit = { ambientOpen = false },
                modifier = Modifier.fillMaxSize(),
            ) }
            return@Column
        }
        titleBarWrapper {
            DesktopTitleBar(
                canGoBack = fullPlayerOpen || navigator.canGoBack,
                canGoForward = !fullPlayerOpen && navigator.canGoForward,
                onBack = {
                    if (fullPlayerOpen) fullPlayerOpen = false else navigator.back()
                },
                onForward = { navigator.forward() },
                isDark = darkTheme,
                onToggleTheme = onToggleTheme,
                onToggleMiniPlayer = onToggleMiniPlayer,
                onMinimize = onMinimize,
                onToggleMaximize = onToggleMaximize,
                onClose = onClose,
                onDarkSurface = fullPlayerOpen,
                modifier = if (fullPlayerOpen) Modifier.background(colors.fullPlayerBg) else Modifier,
                themeMenu = themeMenu,
            )
        }

        if (updates != null && !fullPlayerOpen) {
            val update by updates.available.collectAsState()
            val progress by updates.progress.collectAsState()
            update?.let { u ->
                UpdateBanner(
                    u, progress,
                    onUpdate = { updates.install(u, onHandedOver = onQuit) },
                    onWhatsNew = { updates.openPage(u) },
                    onNotNow = { updates.dismiss() },
                )
            }
        }

        var noticeShown by remember(startupNotice) { mutableStateOf(startupNotice != null) }
        if (startupNotice != null && noticeShown && !fullPlayerOpen) {
            StartupNotice(startupNotice, onDismiss = { noticeShown = false })
        }

        // The page's background (Screen backgrounds) behind the sidebar, the page and the player bar, as the phone's reaches
        // under its rail and bars; they frost it (DesktopScreenBackdrop). The full player draws its own, so none behind it.
        val theirs = live?.away
        val playerShown = (fullPlayerOpen || playerLeaving) && !(fullPlayerTheirs && theirs == null)
        val theirView = theirs?.let {
            AwayView(it, live.moving) {
                // Their player open as the music comes over: this computer's own takes its place.
                live.playHere { if (fullPlayerTheirs && fullPlayerOpen) { handedOver = true; fullPlayerTheirs = false } }
            }
        }
        val theirLiked = theirs?.song?.id?.let { it in likedIds } == true
        // The song played last (this week), for the Ambient frost when nothing plays yet.
        val lastPlayed by produceState<com.prism.music.data.model.Song?>(null, listening) {
            value = runCatching { listening.plays(System.currentTimeMillis() - 7 * 24 * 3_600_000L).maxByOrNull { it.at }?.song }.getOrNull()
        }
        Box(Modifier.weight(1f)) { SharedDrawing(playerState, { player.positionNow() }, { player.seekTo(it) }, lastPlayed) {
        DesktopScreenBackdrop(if (playerShown) null else backdropScreenOf(navigator.current)) {
        Column(Modifier.fillMaxSize()) {
        if (playerShown && fullPlayerTheirs && theirView != null) {
            LiveFullPlayer(
                theirView, theirLiked, onToggleLike = { toggleLikeFor(theirView.player.song) }, onClose = { fullPlayerOpen = false },
                lyricsLoader = lyricsLoader, prefs = playerPrefs, leaving = playerLeaving && !fullPlayerOpen, modifier = Modifier.weight(1f),
            )
        } else if (playerShown) {
            WithPlayhead(ticking) { now -> FullPlayerView(
                state = now,
                liked = isCurrentLiked,
                activeTab = fullPlayerTab,
                onSelectTab = { fullPlayerTab = it },
                onClose = { fullPlayerOpen = false },
                onToggleLike = ::toggleLike,
                onToggleShuffle = { player.toggleShuffle() },
                onPrevious = { player.previous() },
                onTogglePlay = { player.togglePlay() },
                onNext = { player.next() },
                onSeek = { player.seekTo(it) },
                onSkipTo = { player.skipTo(it) },
                onRemoveAt = { player.removeAt(it) },
                onMove = { from, to -> player.moveShown(from, to) },
                lyricsLoader = lyricsLoader,
                positionNow = { player.positionNow() },
                modifier = Modifier.weight(1f),
                onStartRadio = onStartRadio?.let { start -> { playerState.current?.let(start) } },
                relatedLoader = relatedSource,
                onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                onOpenArtist = { artist ->
                    fullPlayerOpen = false
                    navigator.navigate(Route.Artist(artist.id, artist.title))
                },
                onCycleRepeat = ::cycleRepeat,
                onVolumeChange = { player.setVolume(it) },
                onOpenAlbum = { id, title ->
                    fullPlayerOpen = false
                    navigator.navigate(Route.Album(id, title))
                },
                onAddToPlaylist = playerState.current?.let { song -> { if (signedIn) addToPlaylistSong = song else openSignIn() } },
                prefs = playerPrefs,
                outputDevice = outputDevice,
                leaving = playerLeaving && !fullPlayerOpen,
                sleep = sleepActions,
                onMessage = { statusMessage = it },
                onDjMode = { player.setDjMode(it) },
                onOpenAmbient = { ambientOpen = true },
                flyIn = !handedOver,
            ) }
        } else {
            Row(Modifier.weight(1f).fillMaxWidth()) {
                DesktopSidebar(
                    currentRoute = navigator.current,
                    searchQuery = searchQuery,
                    searchFocusRequester = searchFocusRequester,
                    onSearchQueryChange = { q ->
                        searchQuery = q
                        if (navigator.current is Route.Search) {
                            navigator.replace(Route.Search(q))
                        }
                    },
                    onSearchSubmit = { q ->
                        val link = desktop.app.LaunchLinks.parseLink(q)
                        if (link != null) {
                            searchQuery = ""
                            openLaunchTarget(link)
                        } else {
                            recentSearches.add(q, com.prism.music.data.HistoryPause.paused(shellSettings.behavior))
                            navigator.navigate(Route.Search(q))
                        }
                    },
                    onSearchFocusChanged = { isSearchFocused = it },
                    onNavigate = { route ->
                        navigator.navigate(route)
                    },
                    playlists = sidebarPlaylists,
                    accountName = account?.let { it.name.ifBlank { SignInStrings.SIGNED_IN } },
                    forceRail = desktop.ui.chrome.sidebarForcedRail(windowWidthDp),
                )

                Box(Modifier.weight(1f).fillMaxHeight().joinedPageCorner()) {
                    when (val route = navigator.current) {
                        Route.Home -> HomeScreen(
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                            onNavigate = { navigator.navigate(it) },
                            forYou = forYou,
                            listening = listening,
                            accountName = account?.name,
                            nowPlaying = playerState.current,
                            onStartRadio = onStartRadio,
                            extras = homeExtras,
                            replay = replay,
                            ownSongs = remember(ownLibrary) { { id: String -> ownLibrary?.songsOf(id) } },
                            newEpisodes = podcasts?.let { p ->
                                { title ->
                                    desktop.ui.podcasts.NewEpisodesSection(
                                        title, p,
                                        onPlayEpisode = { ep -> player.playList(listOf(ep), 0, desktop.player.QueueSource(desktop.player.QueueSource.Kind.OTHER, ep.podcastId ?: ep.id)) },
                                        onNavigate = { navigator.navigate(it) },
                                    )
                                }
                            },
                        )
                        is Route.Mix -> MixScreen(
                            mixId = route.id,
                            initialTitle = route.title,
                            forYou = remember(forYou, homeExtras) { forYou.withHolidays(homeExtras.holidays) },
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, playlistSource(route.id)) },
                            onNavigate = { navigator.navigate(it) },
                            onPlayTapped = { songs, i -> player.playTapped(songs, i, playlistSource(route.id)) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, playlistSource(route.id), shuffle = true) },
                        )
                        Route.Explore -> ExploreScreen(
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                            onNavigate = { navigator.navigate(it) },
                        )
                        Route.Library -> LibraryScreen(
                            isLoggedIn = signedIn,
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, LIBRARY_SOURCE) },
                            onPlayTapped = { songs, i -> player.playTapped(songs, i, LIBRARY_SOURCE) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, LIBRARY_SOURCE, shuffle = true) },
                            onNavigate = { navigator.navigate(it) },
                            onSignIn = openSignIn,
                            songActions = songActions,
                            playlistsVersion = playlistsVersion,
                            listening = listening,
                            extras = libraryExtras,
                            ownLibrary = ownLibrary,
                            onNewSmartPlaylist = ownLibrary?.let { { newSmartOpen = true } },
                            onOpenPodcasts = podcasts?.let { { navigator.navigate(Route.Podcasts) } },
                            onOpenBlend = blends?.let { { navigator.navigate(Route.Blend) } },
                            onNewPlaylist = {
                                if (signedIn) {
                                    newPlaylistFirstSong = null
                                    newPlaylistOpen = true
                                } else {
                                    openSignIn()
                                }
                            },
                        )
                        Route.Uploads -> libraryExtras.uploads?.let { uploads ->
                            desktop.ui.screens.UploadsScreen(
                                uploads = uploads,
                                isLoggedIn = signedIn,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, LIBRARY_SOURCE) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, LIBRARY_SOURCE) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, LIBRARY_SOURCE, shuffle = true) },
                                onNavigate = { navigator.navigate(it) },
                                pickFile = libraryExtras.pickUpload,
                                onSignIn = openSignIn,
                                songActions = songActions,
                            )
                        }
                        // desktop/offline: Downloads (B22) and your music folders (B25).
                        Route.Downloads -> desktop.offline.LocalOffline.current?.let { off ->
                            desktop.ui.offline.DownloadsScreen(
                                downloads = off.downloads,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, LIBRARY_SOURCE) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, LIBRARY_SOURCE) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, LIBRARY_SOURCE, shuffle = true) },
                                onNavigate = { navigator.navigate(it) },
                                songActions = songActions,
                            )
                        } ?: PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.downloads), subtitle = "", tag = "screen_downloads")
                        Route.LocalFiles -> desktop.offline.LocalOffline.current?.takeIf { it.local != null }?.let { off ->
                            desktop.ui.offline.LocalFilesScreen(
                                library = off.local!!,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, LIBRARY_SOURCE) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, LIBRARY_SOURCE) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, LIBRARY_SOURCE, shuffle = true) },
                                songActions = songActions,
                                rescan = off::rescanLocal,
                            )
                        } ?: PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.local_files), subtitle = "", tag = "screen_local_files")
                        Route.Replay -> desktop.replay.ui.ReplayPage(
                            onPlaySongs = { songs, startIndex -> player.playQueue(songs, startIndex) },
                            onNavigate = { navigator.navigate(it) },
                            replay = replay,
                        )
                        is Route.Search -> SearchScreen(
                            query = route.query.ifEmpty { searchQuery },
                            searchSource = searchSource,
                            onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                            onNavigate = { navigator.navigate(it) },
                            songActions = songActions,
                            musicSource = musicSource,
                            listening = listening,
                            signedIn = signedIn,
                            recentSearches = recentSearches,
                            onSearchFor = { q -> searchQuery = q; navigator.navigate(Route.Search(q)) },
                        )
                        is Route.Album -> AlbumScreen(
                            albumId = route.id,
                            initialTitle = route.title,
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, albumSource(route.id)) },
                            onNavigate = { navigator.navigate(it) },
                            songActions = songActions,
                            playingId = playerState.current?.id,
                            listening = listening,
                            onPlayTapped = { songs, i -> player.playTapped(songs, i, albumSource(route.id)) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, albumSource(route.id), shuffle = true) },
                            onSetHomeLayout = playerPrefs?.let { p -> { layout -> p.setHomeLayout(layout) } },
                        )
                        is Route.Artist -> ArtistScreen(
                            artistId = route.id,
                            initialTitle = route.title,
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, artistSource(route.id)) },
                            onNavigate = { navigator.navigate(it) },
                            songActions = songActions,
                            listening = listening,
                            onPlayTapped = { songs, i -> player.playTapped(songs, i, tapSource(songs, artistSource(route.id))) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, artistSource(route.id), shuffle = true) },
                        )
                        is Route.PlaylistPage -> if (desktop.spotify.SpotifyShelf.isShelf(route.id) && libraryExtras.spotify != null) {
                            // A Spotify playlist (B6): its songs from the shelf; opening it keeps it in step with Spotify.
                            val spotify = libraryExtras.spotify
                            val shelfLists by spotify.pageLists.collectAsState()
                            LaunchedEffect(route.id) { spotify.opened(route.id) }
                            desktop.ui.screens.LocalPlaylistScreen(
                                playlistId = route.id,
                                initialTitle = route.title,
                                load = { spotify.page(route.id) ?: error(com.prism.music.tr(com.prism.music.R.string.d_collection_playlist_error)) },
                                version = shelfLists.firstOrNull { it.id == route.id }.hashCode(),
                                musicSource = musicSource,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, LIBRARY_SOURCE) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, LIBRARY_SOURCE) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, LIBRARY_SOURCE, shuffle = true) },
                                onNavigate = { navigator.navigate(it) },
                                songActions = songActions,
                                playingId = playerState.current?.id,
                                listening = listening,
                            )
                        } else PlaylistScreen(
                            playlistId = route.id,
                            initialTitle = route.title,
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, playlistSource(route.id)) },
                            onPlayTapped = { songs, i -> player.playTapped(songs, i, playlistSource(route.id)) },
                            onShuffleSongs = { songs -> player.playList(songs, 0, playlistSource(route.id), shuffle = true) },
                            initialGenre = route.genre,
                            onSetHomeLayout = playerPrefs?.let { p -> { layout -> p.setHomeLayout(layout) } },
                            onNavigate = { navigator.navigate(it) },
                            songActions = songActions,
                            playlistsVersion = playlistsVersion,
                            playingId = playerState.current?.id,
                            listening = listening,
                            onRemoveFromPlaylist = { playlistId, song, setVideoId, onRemoved ->
                                scope.launch {
                                    handleResult(actions.removeFromPlaylist(playlistId, song, setVideoId)) {
                                        onRemoved()
                                    }
                                }
                            },
                            onRenamePlaylist = { playlistId, currentTitle ->
                                if (signedIn) renameTarget = playlistId to currentTitle else openSignIn()
                            },
                            onDeletePlaylist = { playlistId, currentTitle ->
                                if (signedIn) deleteTarget = playlistId to currentTitle else openSignIn()
                            },
                        )
                        is Route.Mood -> MoodScreen(
                            browseId = route.browseId,
                            params = route.params,
                            title = route.title,
                            musicSource = musicSource,
                            onPlaySongs = { songs, startIndex -> player.playTapped(songs, startIndex, tapSource(songs)) },
                            onNavigate = { navigator.navigate(it) },
                        )
                        Route.About -> AboutScreen()
                        Route.Podcasts -> if (podcasts != null) {
                            desktop.ui.podcasts.PodcastsScreen(
                                podcasts = podcasts,
                                signedIn = signedIn,
                                currentSongId = playerState.current?.id,
                                onPlayEpisode = { ep -> player.playList(listOf(ep), 0, desktop.player.QueueSource(desktop.player.QueueSource.Kind.OTHER, ep.podcastId ?: ep.id)) },
                                onNavigate = { navigator.navigate(it) },
                            )
                        } else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.podcasts), subtitle = "", tag = "screen_podcasts")
                        is Route.Podcast -> if (podcasts != null) {
                            desktop.ui.podcasts.PodcastShowScreen(
                                showId = route.id,
                                initialTitle = route.title,
                                podcasts = podcasts,
                                currentSongId = playerState.current?.id,
                                onPlayEpisode = { ep -> player.playList(listOf(ep), 0, desktop.player.QueueSource(desktop.player.QueueSource.Kind.OTHER, route.id)) },
                                onNavigate = { navigator.navigate(it) },
                                onBack = { if (!navigator.back()) navigator.navigate(Route.Podcasts) },
                            )
                        } else PlaceholderSectionScreen(title = route.title.ifBlank { com.prism.music.tr(com.prism.music.R.string.podcast) }, subtitle = "", tag = "screen_podcast_show")
                        is Route.PodcastGenre -> if (podcasts != null) {
                            desktop.ui.podcasts.PodcastGenreScreen(
                                genreId = route.id,
                                initialTitle = route.title,
                                podcasts = podcasts,
                                onNavigate = { navigator.navigate(it) },
                            )
                        } else PlaceholderSectionScreen(title = route.title.ifBlank { com.prism.music.tr(com.prism.music.R.string.podcasts) }, subtitle = "", tag = "screen_podcast_genre")
                        is Route.SmartPlaylist -> if (ownLibrary != null) {
                            desktop.ui.library.SmartPlaylistScreen(
                                listId = route.id,
                                initialTitle = route.title,
                                own = ownLibrary,
                                currentSongId = playerState.current?.id,
                                songActions = songActions,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, playlistSource(route.id)) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, playlistSource(route.id)) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, playlistSource(route.id), shuffle = true) },
                                onNavigate = { navigator.navigate(it) },
                                onBack = { if (!navigator.back()) navigator.navigate(Route.Library) },
                            )
                        } else PlaceholderSectionScreen(title = route.title.ifBlank { com.prism.music.tr(com.prism.music.R.string.smart_playlist) }, subtitle = "", tag = "screen_smart_playlist")
                        is Route.TagPage -> if (ownLibrary != null) {
                            desktop.ui.library.TagScreen(
                                tag = route.tag,
                                own = ownLibrary,
                                onRenamed = { name -> if (navigator.current == route) navigator.replace(Route.TagPage(name)) },
                                songActions = songActions,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, LIBRARY_SOURCE) },
                                onPlayTapped = { songs, i -> player.playTapped(songs, i, LIBRARY_SOURCE) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, LIBRARY_SOURCE, shuffle = true) },
                                onNavigate = { navigator.navigate(it) },
                                onBack = { if (!navigator.back()) navigator.navigate(Route.Library) },
                            )
                        } else PlaceholderSectionScreen(title = route.tag, subtitle = "", tag = "screen_tag")
                        is Route.Settings -> if (settingsContent != null) {
                            settingsContent(route.page) { navigator.navigate(Route.Settings(it)) }
                        } else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.settings), subtitle = "", tag = "screen_settings")
                        Route.SignIn -> if (signIn != null) SignInScreen(signIn, extra = {
                            if (libraryImporter != null || startupNotice != null) BringLibraryCard(libraryImporter, signIn.pickBackup)
                        }) else PlaceholderSectionScreen(
                            title = SignInStrings.SIGN_IN,
                            subtitle = SignInStrings.TITLE,
                            tag = "screen_signin",
                        )
                        // desktop/finish-m9 (B42): Blend hub and saved Blend detail.
                        Route.Blend -> if (blends != null) {
                            desktop.ui.blend.BlendScreen(
                                blends = blends,
                                onNavigate = { navigator.navigate(it) },
                            )
                        } else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.blend), subtitle = "", tag = "screen_blend")
                        is Route.BlendDetail -> if (blends != null) {
                            desktop.ui.blend.BlendDetailScreen(
                                who = route.who,
                                blends = blends,
                                onPlaySongs = { songs, startIndex -> player.playList(songs, startIndex, playlistSource("blend:${route.who}")) },
                                onShuffleSongs = { songs -> player.playList(songs, 0, playlistSource("blend:${route.who}"), shuffle = true) },
                                onBack = { if (!navigator.back()) navigator.navigate(Route.Blend) },
                            )
                        } else PlaceholderSectionScreen(title = com.prism.music.tr(com.prism.music.R.string.blend), subtitle = "", tag = "screen_blend_detail")
                        // desktop/finish-m9 (B46): Desktop Guide.
                        Route.Guide -> desktop.ui.tour.DesktopGuideScreen(
                            onTakeFirstSteps = {
                                navigator.navigate(Route.Home)
                                desktop.ui.tour.DesktopFirstSteps.start { end ->
                                    tourStore?.markFirstStepsDone()
                                    if (end == desktop.ui.tour.DesktopCoachEnd.FINISHED) tourClosingOpen = true
                                }
                            },
                            onOpenWhatsNew = { whatsNewOpen = true },
                            onShowMe = { topic ->
                                topic.showMeStep?.invoke()?.let { step ->
                                    desktop.ui.tour.DesktopCoach.start(listOf(step), label = topic.title)
                                }
                            },
                        )
                    }

                    (statusMessage ?: live?.message)?.let { StatusToast(it, Modifier.align(Alignment.BottomCenter)) }
                }
            }
        }

            // The phone's song has the bar: so do its buttons.
            val inBar = theirView?.takeIf { live.bar }
            val bar = inBar?.player
            if (!playerShown) WithPlayhead(ticking) { now -> BottomPlayerBar(
                state = bar?.state ?: now,
                liked = if (bar != null) theirLiked else isCurrentLiked,
                lyricsActive = fullPlayerOpen,
                queueActive = fullPlayerOpen && fullPlayerTab == FullPlayerTab.UP_NEXT,
                onToggleLike = { if (bar != null) toggleLikeFor(bar.song) else toggleLike() },
                onToggleShuffle = { player.toggleShuffle() },
                onPrevious = { bar?.previous() ?: player.previous() },
                onTogglePlay = { bar?.togglePlay() ?: player.togglePlay() },
                onNext = { bar?.next() ?: player.next() },
                onCycleRepeat = ::cycleRepeat,
                onSeek = { bar?.seekTo(it) ?: player.seekTo(it) },
                onVolumeChange = { bar?.setVolume(it) ?: player.setVolume(it) },
                onToggleMute = { bar?.toggleMute() ?: toggleMute() },
                onOpenLyrics = { openFullPlayer(FullPlayerTab.UP_NEXT) },
                // Asked for by name: the side panel comes back if it was put away.
                onOpenQueue = {
                    if (playerPrefs?.queuePanelHidden == true) playerPrefs.setQueuePanelHidden(false)
                    openFullPlayer(FullPlayerTab.UP_NEXT)
                },
                // Player → Reopen on the last page: the side panel's last tab, else Up next.
                onOpenFullPlayer = { openFullPlayer(desktop.ui.screens.PlayerPageMemory.tabFor(shellSettings)) },
                modifier = Modifier.desktopTourAnchor(desktop.ui.tour.DesktopTourAnchor.PLAYER_BAR),
                sleep = sleepActions.takeIf { bar == null },
                away = inBar,
                above = theirs?.takeIf { live.also }?.let { t -> { LiveAlsoLine(t.device) { openFullPlayer(FullPlayerTab.UP_NEXT, theirs = true) } } },
            ) }
        } // Column
        } // DesktopScreenBackdrop
        // Over the full player, what its buttons (or a like) say.
        if (playerShown) (live?.message ?: statusMessage)?.let { StatusToast(it, Modifier.align(Alignment.BottomCenter)) }
        // desktop/finish-m9 (B46): Coach tour spotlight overlay.
        desktop.ui.tour.DesktopCoach.run?.let { activeRun ->
            desktop.ui.tour.DesktopCoachLayer(
                run = activeRun,
                state = desktop.ui.tour.DesktopTourState(
                    route = navigator.current,
                    fullPlayerOpen = fullPlayerOpen,
                    playing = playerState.playing,
                ),
                actions = desktop.ui.tour.DesktopCoachActions(
                    navigate = { navigator.navigate(it) },
                    setFullPlayerOpen = { fullPlayerTheirs = false; fullPlayerOpen = it },
                ),
            )
        }
        } } // SharedDrawing, Box
    }
    } // WatchTyping

    if (tourClosingOpen) {
        desktop.ui.tour.DesktopFirstStepsClosingDialog(
            onOpenGuide = {
                tourClosingOpen = false
                navigator.navigate(Route.Guide)
            },
            onDone = { tourClosingOpen = false },
        )
    }

    if (whatsNewOpen) {
        desktop.ui.tour.DesktopWhatsNewDialog(
            onDismiss = {
                whatsNewOpen = false
                tourStore?.markWhatsNewSeen()
            },
        )
    }

    addToPlaylistSong?.let { song ->
        AddToPlaylistDialog(
            song = song,
            playlists = sidebarPlaylists,
            onSelectPlaylist = { playlist ->
                addToPlaylistSong = null
                scope.launch { handleResult(actions.addToPlaylist(playlist.id, song)) }
            },
            onNewPlaylist = {
                addToPlaylistSong = null
                newPlaylistFirstSong = song
                newPlaylistOpen = true
            },
            onDismiss = { addToPlaylistSong = null },
        )
    }

    if (newPlaylistOpen) {
        val firstSong = newPlaylistFirstSong
        PlaylistNameDialog(
            title = com.prism.music.tr(com.prism.music.R.string.new_playlist),
            confirmLabel = com.prism.music.tr(com.prism.music.R.string.create),
            subtitle = firstSong?.let { com.prism.music.tr(com.prism.music.R.string.d_playlist_adds_song, it.title) },
            onConfirm = { name ->
                newPlaylistOpen = false
                newPlaylistFirstSong = null
                scope.launch { handleResult(actions.createPlaylist(name, firstSong)) }
            },
            onDismiss = {
                newPlaylistOpen = false
                newPlaylistFirstSong = null
            },
        )
    }

    renameTarget?.let { (playlistId, currentTitle) ->
        PlaylistNameDialog(
            title = com.prism.music.tr(com.prism.music.R.string.d_playlist_rename_title),
            confirmLabel = com.prism.music.tr(com.prism.music.R.string.save),
            initialName = currentTitle,
            onConfirm = { newTitle ->
                renameTarget = null
                scope.launch { handleResult(actions.renamePlaylist(playlistId, newTitle)) }
            },
            onDismiss = { renameTarget = null },
        )
    }

    deleteTarget?.let { (playlistId, currentTitle) ->
        DeletePlaylistDialog(
            playlistTitle = currentTitle,
            onConfirm = {
                deleteTarget = null
                scope.launch {
                    handleResult(actions.deletePlaylist(playlistId)) {
                        if (navigator.current is Route.PlaylistPage) {
                            if (!navigator.back()) navigator.navigate(Route.Library)
                        }
                    }
                }
            },
            onDismiss = { deleteTarget = null },
        )
    }

    if (ownLibrary != null) {
        tagTarget?.let { song ->
            desktop.ui.library.TagPickerDialog(
                own = ownLibrary,
                songs = listOf(song),
                title = song.title,
                onDismiss = { tagTarget = null },
            )
        }
        if (newSmartOpen) {
            desktop.ui.library.SmartEditorDialog(
                own = ownLibrary,
                listId = null,
                currentSongId = playerState.current?.id,
                onSaved = { id ->
                    newSmartOpen = false
                    navigator.navigate(Route.SmartPlaylist(id, ownLibrary.playlists.list(id)?.title.orEmpty()))
                },
                onDismiss = { newSmartOpen = false },
            )
        }
    }
}

/** The queue's source for an album page (Keep shuffle on, Played songs, Albums as they are). */
private fun albumSource(id: String) = desktop.player.QueueSource(desktop.player.QueueSource.Kind.ALBUM, id)
private fun playlistSource(id: String) = desktop.player.QueueSource(desktop.player.QueueSource.Kind.PLAYLIST, id)
private fun artistSource(id: String) = desktop.player.QueueSource(desktop.player.QueueSource.Kind.OTHER, id)
/** Liked songs, History and the rest of Library (the phone's QueueKind.LIBRARY: Smart Shuffle can add to them). */
private val LIBRARY_SOURCE = desktop.player.QueueSource(desktop.player.QueueSource.Kind.LIBRARY)

/**
 * A song clicked in a list that isn't an album's or a playlist's page (Home, Search, Explore...), as the phone's
 * playTapped and playTappedSingle: one song on its own plays as a single (Autoplay follows it), more as [list].
 */
internal fun tapSource(songs: List<com.prism.music.data.model.Song>, list: desktop.player.QueueSource = desktop.player.QueueSource.NONE) =
    if (songs.size == 1) desktop.player.QueueSource(desktop.player.QueueSource.Kind.SINGLE, songs[0].id) else list

/** One line for a moment at the foot of the page: what was done, or why it wasn't. */
@Composable
private fun StatusToast(text: String, modifier: Modifier) {
    val colors = PrismDesktopTheme.colors
    Surface(
        shape = PrismDesktopTheme.shapes.pill,
        color = colors.chipActiveBg,
        contentColor = colors.chipActiveText,
        shadowElevation = 6.dp,
        modifier = modifier.padding(bottom = 16.dp).testTag("library_status_message"),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
    }
}
