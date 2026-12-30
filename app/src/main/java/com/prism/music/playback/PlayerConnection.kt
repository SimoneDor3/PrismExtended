package com.prism.music.playback

import com.prism.music.R
import com.prism.music.tr
import android.content.ComponentName
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.prism.music.AppContainer
import com.prism.music.data.SongVersions
import com.prism.music.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class QueueEntry(val index: Int, val song: Song, val uid: String, /** I111: a copy the listener queued. */ val queuedMark: Boolean = false)

/** Repeat's next state, the player's and the lock screen's (1.8.3, D47) alike: off → all → one → off. */
fun nextRepeatMode(mode: Int): Int = when (mode) {
    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
    else -> Player.REPEAT_MODE_OFF
}

/** Shuffle as the listener has it: off, on, or Smart Shuffle (on, with recommendations mixed in). */
enum class ShuffleMode { OFF, SHUFFLE, SMART }

/**
 * Shuffle's button (the player's, the TV's, the browser remote's): off → shuffle → Smart Shuffle (where the queue
 * allows it) → off. With Settings → Playback → Shuffle button set to "Shuffle only" (1.8.4, D57) it's off → on → off,
 * and someone still in Smart Shuffle goes to off with the next tap.
 */
fun nextShuffle(now: ShuffleMode, button: com.prism.music.data.prefs.ShuffleButton, smartAllowed: Boolean): ShuffleMode = when (now) {
    ShuffleMode.OFF -> ShuffleMode.SHUFFLE
    ShuffleMode.SHUFFLE -> if (button == com.prism.music.data.prefs.ShuffleButton.SHUFFLE_AND_SMART && smartAllowed) ShuffleMode.SMART else ShuffleMode.OFF
    ShuffleMode.SMART -> ShuffleMode.OFF
}

/** What a new queue is, for [carryShuffle]. */
enum class StartKind {
    /** A list a song was tapped in, or played from the top: a playlist, an album, the library, Replay, a shelf. */
    LIST,
    /** One song (Search, a card): Autoplay follows it. */
    SINGLE,
    RADIO,
    /** "Play as a DJ set": DJ mode decides the order. */
    DJ_SET,
    /** Started as its music video. */
    VIDEO,
    /** A podcast episode or a live stream. */
    SPOKEN,
}

/** [StartKind] of the queue [songs] starting at [start]; [asVideo]: the first one plays as its video; [dj]: as a DJ set. */
fun startKind(source: QueueSource, songs: List<Song>, start: Int, asVideo: Boolean, dj: Boolean): StartKind {
    val first = songs.getOrNull(start)
    return when {
        dj -> StartKind.DJ_SET
        source.kind == QueueKind.RADIO -> StartKind.RADIO
        asVideo -> StartKind.VIDEO
        first?.isEpisode == true || first?.isLive == true -> StartKind.SPOKEN
        source.kind == QueueKind.SINGLE || songs.size < 2 -> StartKind.SINGLE
        else -> StartKind.LIST
    }
}

/**
 * The shuffle a new queue starts with. As always: on when its own Shuffle was pressed ([asked]), else off. With
 * Settings → Playback → "Keep shuffle on for the next list" ([keep]; 1.8.4, #416) a [StartKind.LIST] keeps what the
 * last queue had ([was]): the song it starts on plays first and the rest is shuffled. Smart Shuffle stays Smart Shuffle
 * where the new queue allows it ([smartAllowed]) and the button still offers it ([button]), plain shuffle otherwise.
 * Radios, single songs, DJ sets, videos and episodes are left alone.
 */
fun carryShuffle(
    was: ShuffleMode, keep: Boolean, kind: StartKind, asked: Boolean,
    button: com.prism.music.data.prefs.ShuffleButton, smartAllowed: Boolean,
): ShuffleMode = when {
    !keep || kind != StartKind.LIST -> if (asked) ShuffleMode.SHUFFLE else ShuffleMode.OFF
    !asked && was == ShuffleMode.OFF -> ShuffleMode.OFF
    was == ShuffleMode.SMART && button == com.prism.music.data.prefs.ShuffleButton.SHUFFLE_AND_SMART && smartAllowed -> ShuffleMode.SMART
    else -> ShuffleMode.SHUFFLE
}

/** Q3 (1.8.8.5, #604): [next] is the list already playing ([was]): the same album or playlist, by its id. */
fun sameList(was: QueueSource, next: QueueSource): Boolean =
    was.kind == next.kind && !was.originId.isNullOrBlank() && was.originId == next.originId &&
        (next.kind == QueueKind.PLAYLIST || next.kind == QueueKind.ALBUM)

/**
 * Added to the playhead to get the lyrics' time: the listener's nudge for this song, plus Settings → Lyrics → timing
 * for every song (1.8.4, #404; both positive = lyrics earlier), minus how far a music video runs behind its song.
 */
fun lyricShiftOf(songOffsetMs: Long, settingMs: Int, videoLagMs: Long): Long = songOffsetMs + settingMs - videoLagMs

/** A long list's later pages join the queue this many songs at a time (#356). */
private const val FILL_BATCH = 400
/** With this little of the song left, the song after it stays where it is while a list fills in (#356). */
private const val SOON_MS = 30_000L

/** I294: how long a tapped clean song waits for the search for its explicit copy before the clean one plays (ms). */
private const val EXPLICIT_LOOKUP_MS = 1_500L

/** Outputs that take over when they connect (not microphones, call channels or the phone's own parts). */
private val NEW_OUTPUTS = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_LINE_ANALOG,
    AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE, AudioDeviceInfo.TYPE_DOCK,
    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY,
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HEARING_AID,
    AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
)

sealed interface VideoSyncState {
    data object Off : VideoSyncState
    data object Measuring : VideoSyncState
    /** Video time minus song time. */
    data class Synced(val lagMs: Long) : VideoSyncState
    data object Unmatched : VideoSyncState
}

/**
 * UI-facing handle on playback. The service runs in-process, so once bound we
 * drive its ExoPlayer directly and mirror its state into flows for Compose.
 */
class PlayerConnection(private val context: Context, private val c: AppContainer) : Player.Listener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var service: PlaybackService? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private val pending = mutableListOf<(ExoPlayer) -> Unit>()

    val player: ExoPlayer? get() = service?.player ?: testPlayer

    /** Tests only: a player to drive when the playback service isn't running (it has no notification, autoplay or effects). */
    @androidx.annotation.VisibleForTesting
    internal var testPlayer: ExoPlayer? = null

    private val _current = MutableStateFlow<Song?>(null)
    val currentSong: StateFlow<Song?> = _current
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying
    private val _buffering = MutableStateFlow(false)
    val buffering: StateFlow<Boolean> = _buffering
    private val _playAsked = MutableStateFlow(false)
    /** [playWhenReady], followed: asked to play, heard yet or still loading. */
    val playAsked: StateFlow<Boolean> = _playAsked
    private val _queue = MutableStateFlow<List<QueueEntry>>(emptyList())
    val queue: StateFlow<List<QueueEntry>> = _queue
    private val _index = MutableStateFlow(0)
    val currentIndex: StateFlow<Int> = _index
    private val _shuffle = MutableStateFlow(false)
    val shuffle: StateFlow<Boolean> = _shuffle
    /** Queue indices in the order they'll actually play after the current one (follows shuffle). */
    private val _upNext = MutableStateFlow<List<Int>>(emptyList())
    val upNext: StateFlow<List<Int>> = _upNext
    private val _played = MutableStateFlow<List<Int>>(emptyList())
    /** Queue indices already played (before the current song in play order), oldest first. */
    val played: StateFlow<List<Int>> = _played
    private val _repeat = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeat
    private val _videoMode = MutableStateFlow(false)
    val videoMode: StateFlow<Boolean> = _videoMode
    private val _videoAvailable = MutableStateFlow(false)
    val videoAvailable: StateFlow<Boolean> = _videoAvailable
    private val _hasNext = MutableStateFlow(false)
    val hasNext: StateFlow<Boolean> = _hasNext
    private val _hasPrevious = MutableStateFlow(false)
    val hasPrevious: StateFlow<Boolean> = _hasPrevious
    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val errors = _errors.asSharedFlow()
    private val _sleepAt = MutableStateFlow(0L)
    val sleepAt: StateFlow<Long> = _sleepAt
    private val _output = MutableStateFlow<AudioDeviceInfo?>(null)
    /** The output picked in Prism's device sheet; null follows the system (e.g. newly connected headphones). */
    val preferredOutput: StateFlow<AudioDeviceInfo?> = _output

    init {
        context.getSystemService(AudioManager::class.java)?.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            private var primed = false
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (primed) AudioDiagnostics.log("device", "added: ${addedDevices.joinToString { AudioDiagnostics.describe(it) }}")
                // The callback reports existing devices once on registration; after that, a new output (headphones
                // plugged in, earbuds connected) takes over like it would elsewhere, which following the system does by
                // itself. So only an output the listener picked is let go, and only for a real new output: earbuds also
                // add their microphone and call channels, and AirPods add and drop entries with ear detection and the
                // case. Each of those used to re-point the player at "follow the system" (when it already was), and on
                // Bluetooth every such re-route is a moment's gap.
                if (primed && _output.value != null && addedDevices.any { it.isSink && it.type in NEW_OUTPUTS }) {
                    setOutput(null, "a new output was connected")
                }
                primed = true
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                AudioDiagnostics.log("device", "removed: ${removedDevices.joinToString { AudioDiagnostics.describe(it) }}")
                if (removedDevices.any { it.id == _output.value?.id }) setOutput(null, "the picked output went away")
            }
        }, android.os.Handler(android.os.Looper.getMainLooper()))
    }

    // ------------------------------------------------------------ Lyric timing

    private val _videoSync = MutableStateFlow<VideoSyncState>(VideoSyncState.Off)
    /** How the lyrics are lined up with the current music video. */
    val videoSync: StateFlow<VideoSyncState> = _videoSync
    private val _lyricOffset = MutableStateFlow(0L)
    /** The listener's own nudge for this song (and mode), in ms; positive shows lyrics earlier. */
    val lyricOffset: StateFlow<Long> = _lyricOffset
    private val _lyricShift = MutableStateFlow(0L)
    /** Added to the playhead to get the lyrics' time ([lyricShiftOf]: this song's offset, Settings' for all, less any video lag). */
    val lyricShift: StateFlow<Long> = _lyricShift
    /** Settings → Lyrics → timing (#404), as last read: for every song, on top of [lyricOffset]. */
    private var lyricsSettingMs = 0

    init {
        // A change applies at once, while the song plays: every reader of the lyrics' time goes through [lyricShift].
        scope.launch {
            c.settings.flow.map { it.behavior.lyricsOffsetMs }.distinctUntilChanged().collect { lyricsSettingMs = it; updateShift() }
        }
    }
    private var syncKey: String? = null
    private var syncJob: kotlinx.coroutines.Job? = null

    /** The playhead in the song's (lyrics') timeline. */
    val lyricPosition: Long get() = (castTime()?.ms ?: position) + _lyricShift.value

    /** Whether the lyrics' time moves on now: the TV's while a Prism TV plays (I250), else this player's. Main thread. */
    val lyricMoving: Boolean get() = castTime()?.moving ?: (player?.isPlaying == true)

    /** How fast the lyrics' time moves on (the song's speed). Main thread. */
    val lyricSpeed: Float get() = castTime()?.rate ?: (player?.playbackParameters?.speed ?: 1f)

    /**
     * 1.8.9.5 I250: while a Prism TV plays, the lyrics go by the TV's place, smooth between its reports. The phone's own
     * player has its sound off then (I84), and Media3 moves its playhead in one-second steps: the lyrics stuttered.
     */
    private fun castTime() = if (c.castingNow) c.cast.lyricPlace(_current.value?.id) else null

    /**
     * I250: a Prism TV playing on counts as playing while this muted player is loading (a seek, a song's start), so the
     * lyrics (and the play button) don't stop then.
     */
    private fun castPlays(p: Player) = p.playWhenReady && castTime()?.moving == true

    /** The Prism TV's clock started or stopped (I250): [isPlaying] again. Main thread. */
    internal fun castClockMoved() {
        val p = player ?: return
        val (playing, _) = shownPlayState(p.playbackState, p.isPlaying, p.playWhenReady, c.mixState.carrying.value.let { it != null && it == p.currentMediaItem?.mediaId })
        _isPlaying.value = playing || castPlays(p)
    }

    fun seekToLyric(ms: Long) = seekTo((ms - _lyricShift.value).coerceAtLeast(0))

    private fun offsetKey(): String? {
        val song = _current.value ?: return null
        return song.id + if (player?.currentMediaItem?.videoModeId != null) ":video" else ""
    }

    fun setLyricOffset(ms: Long) {
        val key = offsetKey() ?: return
        c.lyricOffsets.edit().apply { if (ms == 0L) remove(key) else putLong(key, ms) }.apply()
        com.prism.music.sync.SyncSignal.changed()
        _lyricOffset.value = ms
        updateShift()
    }

    /** Drops the saved audio offset of a song that isn't playing, after its lyrics were timed anew. */
    fun forgetLyricOffset(songId: String) {
        if (!c.lyricOffsets.contains(songId)) return
        c.lyricOffsets.edit().remove(songId).apply()
        com.prism.music.sync.SyncSignal.changed()
    }

    private fun updateLyricTiming() {
        val song = _current.value
        val vid = player?.currentMediaItem?.videoModeId
        _lyricOffset.value = offsetKey()?.let { c.lyricOffsets.getLong(it, 0L) } ?: 0L
        val key = if (song != null && vid != null && vid != song.id) "${song.id}|$vid" else null
        if (key != syncKey) {
            syncKey = key
            syncJob?.cancel()
            if (key == null || song == null || vid == null) _videoSync.value = VideoSyncState.Off
            else {
                val known = c.videoSync.cached(song.id, vid)
                if (known != null) _videoSync.value = VideoSyncState.Synced(known)
                else {
                    _videoSync.value = VideoSyncState.Measuring
                    syncJob = scope.launch {
                        // #845: only while something wants the answer (the video or its lyrics seen); stopped when that
                        // ends, and asked again when it's back. The A16 measured one for six minutes, its screen off.
                        var lag: Long?
                        do {
                            c.syncWantedNow.first { it }
                            val stopped = java.util.concurrent.atomic.AtomicBoolean()
                            lag = c.videoSync.lagMs(song.id, vid) { c.syncWanted().also { if (!it) stopped.set(true) } }
                        } while (lag == null && stopped.get() && syncKey == key && !c.videoSync.settled(song.id, vid))
                        if (syncKey == key) {
                            _videoSync.value = lag?.let { VideoSyncState.Synced(it) } ?: VideoSyncState.Unmatched
                            updateShift()
                        }
                    }
                }
            }
        }
        updateShift()
    }

    /** Measures the current music video against the song again. */
    fun resyncVideo() {
        val song = _current.value ?: return
        val vid = player?.currentMediaItem?.videoModeId ?: return
        c.videoSync.forget(song.id, vid)
        syncKey = null
        updateLyricTiming()
    }

    private fun updateShift() {
        val lag = (_videoSync.value as? VideoSyncState.Synced)?.lagMs ?: 0L
        _lyricShift.value = lyricShiftOf(_lyricOffset.value, lyricsSettingMs, lag)
    }

    private val _episodeSpeed = MutableStateFlow(1f)
    /** Podcast episodes' playback speed (music always plays at 1×). */
    val episodeSpeed: StateFlow<Float> = _episodeSpeed

    fun setEpisodeSpeed(speed: Float) {
        _episodeSpeed.value = speed
        service?.episodeSpeed = speed
    }

    private val _musicSpeed = MutableStateFlow(1f)
    /**
     * Songs' playback speed (1.7.4, the Speed button under the player; 1.7.8's Speed & pitch sheet): for this session,
     * starting from Settings' default each time Prism starts.
     */
    val musicSpeed: StateFlow<Float> = _musicSpeed

    fun setMusicSpeed(speed: Float) {
        speedTouched = true
        _musicSpeed.value = speed.coerceIn(0.5f, 2f)
        service?.musicSpeed = _musicSpeed.value
    }

    private val _musicPitch = MutableStateFlow(0)
    /** Songs' pitch in semitones (1.7.8, R12), apart from Sing's key; for this session, as [musicSpeed]. */
    val musicPitch: StateFlow<Int> = _musicPitch

    fun setMusicPitch(semitones: Int) {
        speedTouched = true
        _musicPitch.value = semitones.coerceIn(-12, 12)
        service?.musicPitch = _musicPitch.value
    }

    /**
     * Listen together plays along on this phone at this speed (1, or within 1% of it); null when it doesn't. Kept here as
     * well, so a service started afresh in the middle of a session has it ([PlaybackService.partySpeed]).
     */
    var partySpeed: Float? = null
        set(v) { field = v; if (v == null) partyStops = false; service?.partySpeed = v }

    /** Listen together, as a guest: the song's end is waited at for the host to say what comes next (no going on by itself). */
    var partyStops = false
        set(v) { if (!v) partyStopped = false; if (field != v) { field = v; withPlayer { it.pauseAtEndOfMediaItems = v || _sleepEndOfSong.value } } }

    /** It waits there now; anything that moves it from there (another song, a seek, the session's end) says it doesn't. */
    var partyStopped = false
        private set

    /** Listen together, as a guest: on to the next song of the queue, at [positionMs]. */
    fun partyNext(positionMs: Long) = withPlayer { p ->
        val next = p.nextMediaItemIndex
        if (next !in 0 until p.mediaItemCount) return@withPlayer
        partyStopped = false
        p.seekTo(next, positionMs)
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
    }

    /** Whether the phone's output can play at a speed other than 1× (lossless and float output can't, #510). */
    val speedPlays: Boolean get() = service?.speedPlays ?: true

    /** The sheet was used before Settings' defaults were read: those don't overwrite the listener's pick. */
    private var speedTouched = false

    init {
        scope.launch {
            val s = c.settings.flow.first().sound
            if (!speedTouched) {
                _musicSpeed.value = s.musicSpeed; _musicPitch.value = s.musicPitch
                service?.let { it.musicSpeed = s.musicSpeed; it.musicPitch = s.musicPitch }
            }
        }
    }

    fun setOutput(device: AudioDeviceInfo?, reason: String = "picked in the device sheet") {
        // Picking one of the phone's own outputs while casting brings the music back here, playing on.
        if (device != null && c.cast.casting) c.cast.disconnect(keepPlaying = true)
        // Already there: nothing to re-route (a re-route is a gap on Bluetooth).
        if (device?.id == _output.value?.id) return
        AudioDiagnostics.log("route", "player pointed at ${AudioDiagnostics.describe(device)} ($reason; was ${AudioDiagnostics.describe(_output.value)})")
        _output.value = device
        player?.setPreferredAudioDevice(device)
    }

    fun connect() {
        if (controllerFuture != null) return
        val token = SessionToken(context, ComponentName(context, PlaybackServices.target(context)))
        controllerFuture = MediaController.Builder(context, token).buildAsync()
    }

    /** The listener is leaving Prism and wants the music to end with it (I441): stopped, the queue and place kept. */
    fun stopForLeaving() { service?.stopForLeaving() }

    internal fun attach(s: PlaybackService) {
        service = s
        s.episodeSpeed = _episodeSpeed.value
        s.musicSpeed = _musicSpeed.value
        s.musicPitch = _musicPitch.value
        s.partySpeed = partySpeed
        // #864: a service started afresh has a new player, which hasn't been told to stop at the song's end.
        s.player.pauseAtEndOfMediaItems = _sleepEndOfSong.value || partyStops
        partyStopped = false
        // The new player goes by the output picked in the device sheet too, or it plays elsewhere than the sheet says.
        _output.value?.let { s.player.setPreferredAudioDevice(it) }
        s.player.addListener(this)
        refresh()
        // #610: the hand-over's end (the next song playing, or the blend over) is the engine's to say, not a player event.
        carryJob?.cancel()
        carryJob = scope.launch { c.mixState.carrying.drop(1).collect { refresh() } }
        runPending(s.player)
    }

    private fun runPending(p: ExoPlayer) {
        pending.toList().forEach { it(p) }
        pending.clear()
    }

    /** Tests only: [p] comes up as the service's player would, and what waited for it runs. */
    @androidx.annotation.VisibleForTesting
    internal fun attachForTest(p: ExoPlayer) { testPlayer = p; runPending(p) }

    /** Follows [MixState.carrying] while a service is attached (#610). */
    private var carryJob: kotlinx.coroutines.Job? = null

    internal fun detach() {
        carryJob?.cancel()
        carryJob = null
        service?.player?.removeListener(this)
        service = null
        listsTimeline = null // its play order holds on to the player
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
    }

    /**
     * Starts the playback service (not just binds to it) so it keeps running as
     * a media service — with its notification and system media controls — after
     * the app leaves the screen.
     */
    private fun ensureStarted() {
        runCatching { context.startService(android.content.Intent(context, PlaybackServices.target(context))) }
    }

    /**
     * 1.8.8 review: commands asked while a new queue waits on its fade-out ([startQueue]), run in order once it has
     * started; null when none is waiting. (A seek asked right after a new queue went to the song fading out.)
     */
    private var heldForQueue: MutableList<(ExoPlayer) -> Unit>? = null

    /** Tests only: what a new queue waits on before it starts (the service's [PlaybackService.newQueueFade]). */
    @androidx.annotation.VisibleForTesting
    internal var testQueueFade: ((() -> Unit) -> Unit)? = null

    private fun withPlayer(block: (ExoPlayer) -> Unit) {
        heldForQueue?.let { it += block; return }
        val p = player
        if (p != null) block(p) else {
            pending += block
            connect()
        }
    }

    fun reportError(msg: String) {
        _errors.tryEmit(msg)
    }

    /** A Radio button's "Radio started", said by the service when the radio's first songs are in. */
    val radioNotice = RadioNotice()

    // ------------------------------------------------------------ Commands

    private val _showPlayer = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Asks the UI to bring the full player up. */
    val showPlayer = _showPlayer.asSharedFlow()

    private var playToken = 0

    /**
     * [rest]: for a long list started from its first page (#356), gives the next page's songs each time it's asked, null
     * when there are no more. They join the queue behind the songs playing ([fillQueue]).
     */
    fun playQueue(listed: List<Song>, startIndex: Int = 0, source: QueueSource, shuffle: Boolean = false, rest: (suspend () -> List<Song>?)? = null) {
        if (listed.isEmpty()) return
        // I6: a file of the phone's remembered under an id it no longer has plays from where it is now.
        val songs = c.localMusic.relinked(listed)
        // "No repeats this session" (#159): a radio starts without what's been heard, on the song it starts on.
        if (source.kind == QueueKind.RADIO && c.settings.current.behavior.autoplayNoRepeats) {
            val (kept, at) = c.sessionHeard.radioStart(songs, startIndex)
            if (kept.size < songs.size) { startFiltered(kept, at, source, shuffle, rest); return }
        }
        startFiltered(songs, startIndex, source, shuffle, rest)
    }

    private fun startFiltered(songs: List<Song>, startIndex: Int, source: QueueSource, shuffle: Boolean, rest: (suspend () -> List<Song>?)?) {
        // I169: tracks YouTube greys out are left out of a queued list, but the one tapped still tries to play (the stream
        // resolver can often play them), and a list with nothing else in it plays as it is.
        if (songs.any { it.unavailable } && songs.any { !it.unavailable }) {
            val (kept, at) = OfflineQueue.withoutGreyed(songs, startIndex, shuffle) ?: return
            if (kept.size < songs.size) {
                val availRest = rest?.let { r -> suspend { r()?.filter { !it.unavailable } } }
                startFiltered(kept, at, source, shuffle, availRest)
                return
            }
        }
        // C5 (I124, I177): with no network only what plays without one goes in the queue, so play, shuffle and skip never
        // land on a song that would wait for a stream that can't come. Later pages of a long list are filtered the same way.
        // When none of them is on the phone the queue starts as it always did (the player says it's offline), rather
        // than not starting at all.
        if (songs.any { !c.availableOffline(it.id) } && songs.any { c.availableOffline(it.id) } && !c.network.isOnline()) {
            val (kept, at) = OfflineQueue.playable(songs, startIndex) { c.availableOffline(it.id) } ?: return
            val offlineRest = rest?.let { r -> suspend { r()?.filter { c.availableOffline(it.id) } } }
            startFiltered(kept, at, source, shuffle, offlineRest)
            return
        }
        // #216: with the explicit filter on, explicit songs don't go in (a tapped one gives way to the next that may play).
        val mode = c.settings.current.behavior.explicitContent
        if (mode != com.prism.music.data.prefs.ExplicitContent.SHOW && songs.any { it.explicit }) {
            val (kept, at) = com.prism.music.data.ExplicitFilter.queue(mode, songs, startIndex) ?: run { reportError(tr(R.string.explicit_none_left)); return }
            if (!shuffle && songs.getOrNull(startIndex)?.explicit == true) reportError(tr(R.string.explicit_skipped))
            startFiltered(kept, at, source, shuffle, rest)
            return
        }
        source.page?.let { c.recentCollections.played(it) }
        val token = ++playToken
        val first = if (shuffle) songs.indices.random() else startIndex.coerceIn(0, songs.lastIndex)
        val tapped = songs[first]
        // I294 (#810): a clean song tapped plays as its explicit copy (same recording) when the switch is on and YouTube
        // has one: one search, kept for the session. A copy found before starts at once; otherwise the lookup gets
        // EXPLICIT_LOOKUP_MS, and when it's slower the clean copy plays (nothing waits on a slow network).
        if (SongVersions.looksForExplicit(tapped, c.settings.current.behavior.preferExplicit, mode, c.network.isOnline(), c.availableOffline(tapped.id))) {
            if (explicitCopies.containsKey(tapped.id)) {
                startResolved(withCopy(songs, first, explicitCopies[tapped.id]), first, source, shuffle, rest, token)
                return
            }
            scope.launch {
                val copy = kotlinx.coroutines.withTimeoutOrNull(EXPLICIT_LOOKUP_MS) {
                    SongVersions.preferringExplicit(tapped, true, mode, true, false) { s -> explicitSearch(s) }
                }
                if (token != playToken) return@launch
                startResolved(withCopy(songs, first, copy?.takeIf { it.id != tapped.id }), first, source, shuffle, rest, token)
            }
            return
        }
        startResolved(songs, first, source, shuffle, rest, token)
    }

    private fun withCopy(songs: List<Song>, at: Int, copy: Song?): List<Song> =
        if (copy == null) songs else songs.toMutableList().also { it[at] = copy }

    /** I294: songs' explicit copies found this session (a song with none is kept as null, so it's asked once). */
    private val explicitCopies = HashMap<String, Song?>()

    /** One search of YouTube Music for [song]'s other recordings; keeps what it gives. Null when it didn't answer (asked again next time). */
    private suspend fun explicitSearch(song: Song): List<Song>? {
        val found = withContext(Dispatchers.IO) {
            runCatching { c.ytm.search("${song.title} ${song.primaryArtist}".trim(), com.prism.music.data.innertube.SearchFilter.SONGS).items }.getOrNull()
        }?.filterIsInstance<com.prism.music.data.model.SongItem>()?.map { it.song } ?: return null
        if (explicitCopies.size > 300) explicitCopies.clear()
        explicitCopies[song.id] = SongVersions.explicitSibling(song, found)
        return found
    }

    /** [startFiltered]'s rest: the song to start on is settled ([first] in [songs], with its token). */
    private fun startResolved(songs: List<Song>, first: Int, source: QueueSource, shuffle: Boolean, rest: (suspend () -> List<Song>?)?, token: Int) {
        val tapped = songs[first]
        val everywhere = songsEverywhere()
        // #383: a playlist's videos, as YouTube pairs them with their songs (one request), for when each comes up.
        val pairsFrom = playlistToPair(everywhere, source, c.settings.current.isLoggedIn)
        // Live streams play as they are: they have no "song version" to swap in.
        // I238: a song on the phone starts from its file at once, not after a lookup of its song or video that weak data
        // makes slow (the lookup waits up to 4 s). A video saved on the phone keeps its own way in below.
        val onPhone = c.availableOffline(tapped.id) && !c.downloads.videoSaved(tapped.id)
        // A stream played once and fully cached counts as on the phone too: a song already known for the video needs no
        // network, so it still plays in the video's place, as before I238 (1.8.9.5 check: the video came back as itself).
        // With no network only a song that's on the phone itself may take the place of the video that is.
        val known = if (onPhone && tapped.isVideo) c.plays.songFor(tapped)?.takeIf { c.network.isOnline() || c.availableOffline(it.id) } else null
        // I296 (#810): with "Open videos as songs" a video tapped (a shuffled start too) plays as its song, without its picture.
        val asSong = c.settings.current.behavior.videoAsSong
        if (playsAsItself(tapped, shuffle, everywhere, asSong, onPhone, known != null)) {
            if (pairsFrom != null) scope.launch { pairPlaylist(pairsFrom, tapped.id, source.title) }
            startQueue(songs, first, source, shuffle, null, rest = rest)
            return
        }
        // With the Song / Video switch off the player is audio only (#48): a music video plays as its song, or as
        // the video's sound when it has no song, never with its picture (there'd be no switch to turn it off).
        // "Songs, not videos" everywhere (#80) plays it as its song too, and so does a shuffled start.
        // On mobile data with "No videos on mobile data" (#281) too, unless the picture's kept on the phone.
        val audioOnly = videoAudioOnly(c.settings.current.showVideoSwitch, everywhere, shuffle, asSong, VideoOnData.off(c) && !c.downloads.videoSaved(tapped.id))
        // A music video or live performance opens as the song it's of, already showing the video
        // (the Song button then plays the track itself). With no song to match, the video plays as it is.
        if (!audioOnly) _showPlayer.tryEmit(Unit)
        scope.launch {
            // The playlist's own pairing first (a playlist from Home: Prism's title search missed half of #383's).
            val started = android.os.SystemClock.elapsedRealtime()
            // With the song already known the playlist's pairing is for later rows only: nothing waits for it (I238).
            var paired = false
            if (pairsFrom != null) {
                if (known == null) paired = pairPlaylist(pairsFrom, tapped.id, source.title)
                else scope.launch { pairPlaylist(pairsFrom, tapped.id, source.title) }
            }
            // I320 (#588): when pairPlaylist already queried YouTube's watch queue for this video and found no pairing,
            // skip the redundant next() round-trip in songForVideo so the remaining timeout goes straight to search.
            val song = songFor(tapped, (4_000 - (android.os.SystemClock.elapsedRealtime() - started)).coerceAtLeast(500), usePairing = !paired)
            if (token != playToken) return@launch
            val list = if (song == null) songs else songs.toMutableList().also { it[first] = song }
            startQueue(list, first, source, shuffle, tapped.id.takeUnless { audioOnly }, rest = rest)
        }
    }

    /**
     * Holds a place for a queue still being looked up (a long press's Play or Shuffle, #356). [stillStarting] says no
     * once something else was played or the queue stopped meanwhile: that wins, and the lookup's songs aren't played.
     * The queue playing carries on as it was until there's a new one ([fillQueue] included): the lookup may come to nothing.
     */
    fun queueStarting(): Int = ++playToken
    fun stillStarting(token: Int) = token == playToken

    /** The job adding a long list's later pages to the queue (#356). */
    private var fill: kotlinx.coroutines.Job? = null

    private fun stopFill() {
        fill?.cancel()
        fill = null
        c.queue.filling = false
    }

    /**
     * Adds what [rest] gives to the queue behind the playing song: the rest of a long list, started from its first page
     * so nothing waits on the whole of it (#356). Songs the queue started with ([have]) aren't added twice and the
     * explicit filter applies as it did to them. Stops by itself when the queue is replaced, whoever replaces it: what's
     * started here, a car, a watch or a spoken request. Added a batch at a time, as each one makes the player rebuild
     * its timeline and the UI re-read the whole queue.
     */
    private fun fillQueue(rest: suspend () -> List<Song>?, source: QueueSource, have: List<Song>) {
        stopFill()
        c.queue.filling = true
        val mode = c.settings.current.behavior.explicitContent
        val seen = have.mapTo(HashSet()) { it.id }
        var job: kotlinx.coroutines.Job? = null
        // Not by [playToken], which moves as soon as anything is asked for, even what then fails to load: Prism's own
        // new queues end this with [stopFill], and what replaces the queue from outside changes its source.
        fun wanted() = job?.isActive == true && c.queue.source.value == source
        job = scope.launch {
            try {
                val waiting = ArrayList<Song>()
                while (true) {
                    val page = try {
                        withContext(Dispatchers.IO) { rest() }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // What came so far stays; the queue just ends sooner than the list.
                        AudioDiagnostics.log("queue", "the rest of \"${source.title}\" didn't load: ${e.message}")
                        null
                    } ?: break
                    if (!wanted()) return@launch
                    page.filterTo(waiting) { com.prism.music.data.ExplicitFilter.plays(mode, it) && seen.add(it.id) }
                    if (waiting.size >= FILL_BATCH) { addFilled(waiting); waiting.clear() }
                }
                if (wanted() && waiting.isNotEmpty()) addFilled(waiting)
            } finally {
                if (fill === job) { fill = null; c.queue.filling = false }
            }
            // The list is all in: only now can autoplay tell the queue is nearly over.
            if (wanted()) service?.maybeAutoplay()
        }
        fill = job
    }

    /** [songs] at the end of the queue (before autoplay's suggestions), and shuffled in among what's still to come. */
    private suspend fun addFilled(songs: List<Song>) {
        val items = withContext(Dispatchers.Default) { songs.map { it.toMediaItem() } }
        val p = player ?: return
        val auto = c.queue.autoplayStart.value
        val at = if (auto in 0..p.mediaItemCount) auto else p.mediaItemCount
        p.addMediaItems(at, items)
        if (auto >= 0) c.queue.autoplayStart.value = auto + items.size
        if (!p.shuffleModeEnabled) return
        val order = p.shuffleOrder as? HistoryShuffleOrder ?: return
        val playing = p.currentMediaItemIndex
        val ahead = playOrder(p).let { o -> o.drop(o.indexOf(playing) + 1) }
        // What the listener lined up with Play next stays next; so does a next song that's about to start (its stream
        // is ready, and a crossfade may be under way).
        val queued = ahead.takeWhile(p.queuedTest(c.queue.userQueued.value, ahead)).size
        val soon = p.duration > 0 && p.duration - p.currentPosition < SOON_MS
        p.setShuffleOrder(order.scattered((at until at + items.size).toList(), playing, keep = queued + if (soon) 1 else 0))
    }

    /** Settings → Playback → "Songs, not videos" → Everywhere (#80). */
    fun songsEverywhere(): Boolean = c.settings.current.let { it.radioSongsOnly && it.songsEverywhere }

    /**
     * #383 (1.8.3): the playlist's watch queue, asked once, with YouTube's own song for each of its music videos: kept
     * with the other pairings ([com.prism.music.data.meta.PlaysAs]), so each video plays as its song when it comes up
     * (signed out YouTube pairs nothing there, and the title search alone missed many: Telugu film songs whose videos
     * are a label's uploads). 1.8.7: YouTube's own pairing stands over a title search's from earlier.
     */
    private suspend fun pairPlaylist(playlistId: String, startId: String, title: String): Boolean {
        val pairs = kotlinx.coroutines.withTimeoutOrNull(2_500) {
            runCatching { withContext(Dispatchers.IO) { c.ytm.next(startId, playlistId).videoSongs() } }.getOrNull()
        } ?: return false
        c.plays.learnAll(pairs.toList(), com.prism.music.data.meta.PairSource.PLAYLIST)
        AudioDiagnostics.log("queue", "\"$title\": YouTube pairs ${pairs.size} of its videos with their songs")
        return true
    }

    companion object {
        /**
         * I296 (1.8.9.6, #810): a tapped item plays as it is (not swapped for its song) when it isn't a music video, is live
         * or an episode, is on the phone with no known song, or the start is shuffled (unless Songs everywhere, or "Open
         * videos as songs" is on).
         */
        internal fun playsAsItself(tapped: Song, shuffle: Boolean, everywhere: Boolean, videoAsSong: Boolean, onPhone: Boolean, songKnown: Boolean): Boolean =
            (shuffle && !everywhere && !videoAsSong) || !tapped.isVideo || tapped.isLive || tapped.isEpisode || (onPhone && !songKnown)

        /** I296: a video swapped for its song plays audio only: Song / Video switch off, Songs everywhere, shuffled, "Open videos as songs", or no videos on mobile data. */
        internal fun videoAudioOnly(showVideoSwitch: Boolean, everywhere: Boolean, shuffle: Boolean, videoAsSong: Boolean, noVideoOnData: Boolean): Boolean =
            !showVideoSwitch || everywhere || shuffle || videoAsSong || noVideoOnData

        /** The playlist whose pairing is asked for ([pairPlaylist]): Everywhere, signed in, a playlist queue. */
        internal fun playlistToPair(everywhere: Boolean, source: QueueSource, signedIn: Boolean): String? =
            source.originId?.removePrefix("VL")?.takeIf { everywhere && signedIn && source.kind == QueueKind.PLAYLIST && it.isNotBlank() }
    }

    /**
     * The song a music video plays as: the pairing [com.prism.music.data.meta.PlaysAs] knows (kept on the phone since
     * 1.8.7, whoever learned it), else the one [YouTubeMusic.songForVideo] finds, kept there; the video becomes the song's
     * counterpart (its Video button). Null when the listener picked a version for the video (it plays as itself, with the
     * pick), when there's none, or it took longer than [timeoutMs].
     */
    suspend fun songFor(video: Song, timeoutMs: Long = 8_000, usePairing: Boolean = true): Song? =
        c.plays.songForVideo(video) {
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                runCatching { kotlinx.coroutines.withContext(Dispatchers.IO) { c.ytm.songForVideo(video, usePairing = usePairing) } }.getOrNull()
            }
        }?.also { c.queue.counterparts[it.id] = video.id }

    private fun startQueue(songs: List<Song>, startIndex: Int, source: QueueSource, shuffle: Boolean, startVideo: String?, startMs: Long = 0, rest: (suspend () -> List<Song>?)? = null) {
        stopFill()
        // Before the player starts: autoplay would otherwise see a short first page as a queue nearly over.
        c.queue.filling = rest != null
        val token = playToken
        // DJ mode is for the queue it was turned on in; "Play as a DJ set" turns it on for the new one.
        val dj = djNext && !shuffle
        djNext = false
        c.dj.setOn(false)
        // A new queue starts as plain shuffle (or none); Smart Shuffle is turned on per queue. With "Keep shuffle on for
        // the next list" (#416) a list takes over what the queue before it had, Smart Shuffle too ([carryShuffle], below).
        val wasSmart = c.queue.smartShuffle.value
        // Q3 (1.8.8.5, #604): a song tapped on the page of the list playing shuffled keeps it shuffled, from that song.
        val sameList = sameList(c.queue.source.value, source)
        // I24 (1.8.8.5): with "Next, in the order added", the songs the listener queued that haven't played stay, right
        // after the new list's first song (they used to go with the old queue).
        val kept = keptQueued()
        c.queue.smartShuffle.value = false
        c.queue.smartPicks.value = emptySet()
        c.queue.source.value = source
        c.queue.autoplayContinuation = null
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        ensureStarted()
        // 1.8.8: with "Blend when I skip" on, the song playing fades out over 200 ms before the new queue takes over.
        // Whatever is asked after this (a seek into the new queue, say) waits for it to start, and then runs in order.
        startOrHold { p -> startNow(p, songs, startIndex, source, shuffle, startVideo, startMs, rest, dj, wasSmart, token, sameList, kept) }
    }

    /** I24: the listener's queued songs still to come that a new list keeps ([QueueEdit.keptForNewList]); none as Prism comes. */
    private fun keptQueued(): List<Song> {
        if (c.settings.current.behavior.addToQueue != com.prism.music.data.prefs.AddToQueue.NEXT_IN_ORDER) return emptyList()
        val p = player ?: return emptyList()
        if (p.mediaItemCount == 0) return emptyList()
        val queued = c.queue.userQueued.value
        if (queued.isEmpty()) return emptyList()
        val order = playOrder(p)
        val ahead = order.drop(order.indexOf(p.currentMediaItemIndex) + 1)
        return QueueEdit.keptForNewList(ahead, p.queuedTest(queued, ahead)).mapNotNull { p.getMediaItemAt(it).toSong() }
    }

    /** [start] on the player, after the service's fade-out when it makes one; later commands are held until it has run. */
    private fun startOrHold(start: (ExoPlayer) -> Unit) {
        val p = player
        val fade = testQueueFade ?: service?.let { s -> { action: () -> Unit -> s.newQueueFade(action) } }
        if (p == null || fade == null) { withPlayer(start); return }
        // A new queue overtaking one still waiting (its fade-out cut short): what was asked after that one runs now,
        // on the player as it is (as it always did), before this queue starts.
        heldForQueue?.let { release(it, p) }
        val held = mutableListOf<(ExoPlayer) -> Unit>()
        heldForQueue = held
        var started = false
        try {
            fade {
                started = true
                try { start(player ?: p) } finally { release(held, p) }
            }
        } catch (e: Throwable) {
            // The fade failed without starting the queue: nothing stays held behind it.
            if (!started) release(held, p)
            throw e
        }
    }

    /** Runs what [held] kept, in order, once (and no longer holds what comes next behind it). */
    private fun release(held: MutableList<(ExoPlayer) -> Unit>, p: ExoPlayer) {
        if (heldForQueue === held) heldForQueue = null
        while (held.isNotEmpty()) {
            val block = held.removeAt(0)
            runCatching { block(player ?: p) }.onFailure { e -> AudioDiagnostics.log("queue", "a command after a new queue failed: $e") }
        }
    }

    /** [startQueue]'s change of queue on the player itself (kept apart so a fade-out can come first). */
    private fun startNow(
        p: ExoPlayer, songs: List<Song>, startIndex: Int, source: QueueSource, shuffle: Boolean, startVideo: String?, startMs: Long,
        rest: (suspend () -> List<Song>?)?, dj: Boolean, wasSmart: Boolean, token: Int, sameList: Boolean = false,
        kept: List<Song> = emptyList(),
    ) {
        run {
            // Whatever Autoplay was still finding was for the queue going now: this one asks for its own, below.
            service?.dropAutoplay()
            val start = startIndex.coerceIn(0, songs.lastIndex)
            val was = when { !p.shuffleModeEnabled -> ShuffleMode.OFF; wasSmart -> ShuffleMode.SMART; else -> ShuffleMode.SHUFFLE }
            val prefs = c.settings.current.behavior
            val mode = carryShuffle(
                was, prefs.keepShuffle || sameList, startKind(source, songs, start, asVideo = startVideo != null, dj = dj), asked = shuffle,
                prefs.shuffleButton, c.queue.smartAllowed(),
            )
            val shuffled = mode != ShuffleMode.OFF
            p.shuffleModeEnabled = shuffled
            // 1.8.8.5 check: a queued song kept (I24) that's on the new list too plays once, as queued: the list's later
            // copy is left out, or, when the list starts on it, the queued copy goes. It used to play twice.
            val keep = kept.filter { it.id != songs[start].id }
            val listed = if (keep.isEmpty()) songs.indices.toList()
                else QueueEdit.listBesideKept(songs.map { it.id }, start, keep.mapTo(HashSet()) { it.id }, shuffled)
            val list = listed.map { songs[it] }
            val first = listed.indexOf(start)
            // #845: the player opens on it, so its picture is loaded with its sound.
            if (startVideo != null) service?.expectPicture()
            p.setMediaItems(list.mapIndexed { i, s -> s.toMediaItem(if (i == first) startVideo else null) }, first, startMs.coerceAtLeast(0))
            // The song it starts on first, the rest in a new order.
            if (shuffled) reshuffle(p)
            // I24: the listener's queued songs next, in their order, then the list.
            if (keep.isNotEmpty()) insertQueued(p, p.currentMediaItemIndex + 1, keep)
            p.prepare()
            p.play()
            if (mode == ShuffleMode.SMART) {
                c.queue.smartShuffle.value = true
                // Its picks now: the service's Smart Shuffle collector never saw it go off and on again above.
                c.queue.smartStarted.value++
            }
            service?.maybeAutoplay()
            if (dj) c.dj.setOn(true)
            // The list's later pages don't bring a kept song in again either.
            if (rest != null && token == playToken) fillQueue(rest, source, songs + keep)
        }
    }

    private var djNext = false

    /** Plays [songs] as a DJ set (DJ mode on): from the first, then in the order that blends best (album/playlist menus). */
    fun playDjSet(songs: List<Song>, source: QueueSource) {
        djNext = true
        playQueue(songs, 0, source)
    }

    /** DJ mode on or off for the queue playing (the queue's switch). */
    fun setDjMode(on: Boolean) = withPlayer { p ->
        if (on && p.shuffleModeEnabled) p.shuffleModeEnabled = false
        c.dj.setOn(on)
    }

    /** Plays a lone song; autoplay then continues with similar music. */
    fun playSingle(song: Song) = playQueue(listOf(song), 0, QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id))

    /**
     * A lone song tapped in a list of results (Search's Songs chip, 1.8.8.5 check C50): [playSingle] as Prism comes; with
     * "Plays it now, keeps your queue" ([playTapped]) it plays now and the queue that was coming carries on after it.
     */
    fun playTappedSingle(song: Song) = playTapped(listOf(song), 0, QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id))

    /** [playSingle] from [startMs] in (a recognized song carrying on from what was heard, #215); 0 is the start. */
    fun playSingleFrom(song: Song, startMs: Long) {
        // The explicit filter (#216) has its say the usual way.
        if (startMs <= 0 || (song.explicit && c.settings.current.behavior.explicitContent != com.prism.music.data.prefs.ExplicitContent.SHOW)) { playSingle(song); return }
        ++playToken
        startQueue(listOf(song), 0, QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id), shuffle = false, startVideo = null, startMs = startMs)
    }

    /**
     * Plays [song] from its best part (its most replayed stretch, or its chorus), then on as [playSingle] would.
     * Without one it plays from the start, and says so.
     */
    fun playFromBestPart(song: Song) {
        val token = ++playToken
        scope.launch {
            val start = kotlinx.coroutines.withTimeoutOrNull(5_000) { runCatching { c.bestParts.startMs(song) }.getOrNull() }
            if (token != playToken) return@launch
            if (start == null) reportError(tr(R.string.prism_doesn_t_know_a_best, song.title))
            startQueue(listOf(song), 0, QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id), shuffle = false, startVideo = null, startMs = start ?: 0)
        }
    }

    /**
     * Plays [song] and then a radio of songs like it (YouTube Music's), whether or not Autoplay is on. The song playing
     * now carries on where it is, the radio lined up after it (#292: it started again from the top). [announce]: say
     * "Radio started" once its songs are in ([radioNotice]; the Radio buttons, 1.8.8).
     */
    fun playRadio(song: Song, announce: Boolean = false) {
        val source = QueueSource(QueueKind.RADIO, tr(R.string.radio, song.title), seedId = song.id)
        // Said only for a radio that gets going: not when the explicit filter leaves its first song out ([playable]).
        fun asked() { if (announce) radioNotice.asked(source) }
        val p = player
        if (p == null || p.mediaItemCount == 0 || heldForQueue != null) { asked(); playQueue(listOf(song), 0, source); return }
        val other = p.currentMediaItem?.mediaId != song.id
        // A video goes through playQueue, which finds its song version first (and so starts the queue afresh).
        if (other && song.isVideo && !song.isLive && !song.isEpisode) { asked(); playQueue(listOf(song), 0, source); return }
        val start = if (other) c.localMusic.relinked(listOf(song)).let { playable(it) ?: return }.first() else null
        asked()
        ++playToken
        stopFill()
        // I197 (#731): "Just played" is what was heard before, in the order heard: shuffled, that's the play order up to
        // the song playing, not the queue's places before it. From another song's menu, the one playing joins it too.
        val order = playOrder(p)
        val now = order.indexOf(p.currentMediaItemIndex).coerceAtLeast(0)
        val heard = order.take(if (other) now + 1 else now).map { p.getMediaItemAt(it) }
        p.shuffleModeEnabled = false
        if (start != null) {
            p.setMediaItems(heard + start.toMediaItem(), heard.size, 0)
        } else {
            val at = p.currentMediaItemIndex
            if (at + 1 < p.mediaItemCount) p.removeMediaItems(at + 1, p.mediaItemCount)
            if (at > 0) p.removeMediaItems(0, at)
            if (heard.isNotEmpty()) p.addMediaItems(0, heard)
        }
        // As a new queue would be: this song and the radio to follow, in order. I197 (#731): what was played before it
        // stays where it is, under "Just played".
        djNext = false
        c.dj.setOn(false)
        c.queue.smartShuffle.value = false
        c.queue.smartPicks.value = emptySet()
        c.queue.source.value = source
        c.queue.autoplayContinuation = null
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        if (!p.isPlaying) { ensureStarted(); if (p.playbackState == Player.STATE_IDLE) p.prepare(); p.play() }
        // An autoplay load still out for the old queue is dropped: the radio asks now rather than wait on it.
        service?.dropAutoplay()
        service?.maybeAutoplay()
    }

    /**
     * A song tapped in a list (Q2, 1.8.8.5, #453). As Prism comes, the list plays from it ([playQueue]); with "Plays it
     * now, keeps your queue" and something playing, it plays now and what was coming carries on after it.
     */
    fun playTapped(songs: List<Song>, index: Int, source: QueueSource) {
        val song = songs.getOrNull(index)?.let { c.localMusic.relinked(listOf(it)).first() }
        val p = player
        val keeps = c.settings.current.behavior.tapSong == com.prism.music.data.prefs.TapSong.KEEPS_THE_QUEUE
        // Nothing playing (or the player not up yet): there's no queue to keep, so the list plays as it always did.
        if (song == null || !keeps || p == null || p.mediaItemCount == 0 || heldForQueue != null) {
            // I96 (1.8.9): with "Keep the order", a song already played of the list playing shuffled just plays again.
            val played = song?.let { playedAgain(it, source) }
            if (played != null) skipTo(played) else playQueue(songs, index, source)
            return
        }
        val allowed = playable(listOf(song)) ?: return
        val chosen = allowed.first()
        // I320 (#588): with "Songs, not videos: Everywhere", swap a known video for its song before jumping to it
        // (the song goes through the explicit filter too).
        val mode = c.settings.current.behavior.explicitContent
        val toPlay = if (songsEverywhere() && com.prism.music.data.meta.PlaysAsRules.canSwap(chosen)) {
            c.plays.songFor(chosen)
                ?.takeIf { c.network.isOnline() || c.availableOffline(it.id) }
                ?.takeIf { com.prism.music.data.ExplicitFilter.plays(mode, it) }
                ?.also { c.queue.counterparts[it.id] = chosen.id } ?: chosen
        } else chosen
        if (p.currentMediaItem?.mediaId.let { it == toPlay.id || it == chosen.id }) {
            if (!p.isPlaying) { if (p.playbackState == Player.STATE_IDLE) p.prepare(); p.play() }
            return
        }
        ++playToken
        if (toPlay.id != chosen.id) {
            // The tapped video is further down the queue: it goes (its song plays now, the rest keeps its order),
            // or its song would play again later as the video.
            val order = playOrder(p)
            order.drop(order.indexOf(p.currentMediaItemIndex) + 1)
                .filter { p.getMediaItemAt(it).mediaId == chosen.id }.sortedDescending().forEach { removeAt(it) }
        }
        // It plays at once: straight after the song heard, blend or not, so that the player's own next is it.
        putNext(p, listOf(toPlay), p.currentMediaItemIndex)
        val next = p.nextMediaItemIndex
        if (next != C.INDEX_UNSET) skipTo(next)
    }

    /**
     * I96: the queue index of [song] among the songs already played, when a tap on it keeps the shuffled order ("Keep the
     * order", [source] is the list playing and it's shuffled); null when the tap should start the list as ever.
     */
    private fun playedAgain(song: Song, source: QueueSource): Int? {
        val p = player ?: return null
        if (c.settings.current.behavior.playedTap != com.prism.music.data.prefs.PlayedTap.KEEP_ORDER) return null
        if (heldForQueue != null || !p.shuffleModeEnabled || !sameList(c.queue.source.value, source)) return null
        val order = playOrder(p)
        val now = order.indexOf(p.currentMediaItemIndex)
        return order.take(now.coerceAtLeast(0)).lastOrNull { p.getMediaItemAt(it).mediaId == song.id }
    }

    fun playNext(song: Song) = playNext(listOf(song), null)

    fun addToQueue(song: Song) = addToQueue(listOf(song), null)

    /** Songs the listener adds go in at [at]; autoplay's suggestions (after them) move along. */
    private fun insertQueued(p: ExoPlayer, at: Int, songs: List<Song>) {
        p.addMediaItems(at, songs.map { it.toMediaItem().withQueuedMark(true) })
        val auto = c.queue.autoplayStart.value
        if (auto >= at) c.queue.autoplayStart.value = auto + songs.size
        c.queue.userQueued.value = c.queue.userQueued.value + songs.map { it.id }
    }

    /**
     * #216: [songs] without the explicit ones when the filter is on (saying so when some were left out); null, having
     * said so, when none is left.
     */
    private fun playable(songs: List<Song>): List<Song>? {
        val avail = songs.filter { !it.unavailable }.ifEmpty { songs }
        val mode = c.settings.current.behavior.explicitContent
        val kept = avail.filter { com.prism.music.data.ExplicitFilter.plays(mode, it) }
        if (kept.isEmpty()) { reportError(tr(R.string.explicit_none_left)); return null }
        if (kept.size < avail.size) reportError(tr(R.string.explicit_skipped))
        return kept
    }

    /**
     * With nothing on, [songs] become the queue: one song as a single (its radio follows), several (songs picked with
     * Select many, which come with no [source], #476: only the first used to play) in their order.
     */
    private fun startWith(songs: List<Song>, source: QueueSource?) {
        if (source == null && songs.size == 1) playSingle(songs.first())
        else playQueue(songs, 0, source ?: QueueSource(QueueKind.OTHER, ""))
    }

    /** Songs (one, or a whole album or playlist) straight after the current song, or played, with nothing on. */
    fun playNext(songs: List<Song>, source: QueueSource?) {
        if (songs.isEmpty()) return
        val allowed = playable(songs) ?: return
        if (allowed.size < songs.size) return playNext(allowed, source)
        withPlayer { p ->
            if (p.mediaItemCount == 0) startWith(songs, source) else putNext(p, songs)
        }
    }

    /**
     * The song the queue goes on from: the one playing, or during a skip-blend ("Blend when I skip") the one picked, which
     * the screen already shows while the player is still on the one it leaves. 1.9.1 check: songs added in those seconds
     * went in after the song being left, in front of the one picked, so the player's move jumped past them.
     */
    private fun queueFrom(p: ExoPlayer): Int =
        (testBlendTarget ?: service?.blendTarget())?.takeIf { it in 0 until p.mediaItemCount } ?: p.currentMediaItemIndex

    /** Tests: the place [PlaybackService.blendTarget] would give. */
    internal var testBlendTarget: Int? = null

    /** Shuffled, the [count] songs just put in at [at] play straight after [after], wherever their queue index puts them. */
    private fun playAfter(p: ExoPlayer, after: Int, at: Int, count: Int) {
        if (!p.shuffleModeEnabled) return
        val o = p.shuffleOrder as? HistoryShuffleOrder ?: return
        val placed = o.following(after, (at until at + count).toList())
        if (!placed.sameOrderAs(o)) p.setShuffleOrder(placed)
    }

    /** [songs] straight after the current song (the one at [from]) in the order they play. */
    private fun putNext(p: ExoPlayer, songs: List<Song>, from: Int = queueFrom(p)) {
        // #368: a song already coming up moves up (it used to go in a second time). Next already: nothing moves,
        // so a stream or a blend being got ready for it carries on.
        val order = playOrder(p)
        val playing = p.currentMediaItemIndex
        // Going back with a blend, the song being left is ahead of the one picked: it's still heard, so it never moves.
        val coming = order.drop(order.indexOf(from) + 1)
        val ahead = coming.filter { it != playing }
        val aheadIds = ahead.map { p.getMediaItemAt(it).mediaId }
        val ids = songs.map { it.id }
        if (coming.take(ids.size).map { p.getMediaItemAt(it).mediaId } == ids) {
            c.queue.userQueued.value = c.queue.userQueued.value + ids
            coming.take(ids.size).forEach { markIfCopied(p, it) }
            return
        }
        val moving = QueueEdit.copiesMovingUp(aheadIds, ids).map { ahead[it] }.sortedDescending()
        moving.forEach { removeAt(it) }
        val after = from - moving.count { it < from }
        insertQueued(p, after + 1, songs)
        if (from != playing) playAfter(p, after, after + 1, songs.size)
    }

    /**
     * Songs after what's queued, before autoplay's suggestions (they used to land after those, so a song added
     * to the queue could be a long way off). Played, with nothing on.
     */
    fun addToQueue(songs: List<Song>, source: QueueSource?) {
        if (songs.isEmpty()) return
        val allowed = playable(songs) ?: return
        if (allowed.size < songs.size) return addToQueue(allowed, source)
        withPlayer { p ->
            if (p.mediaItemCount == 0) {
                startWith(songs, source)
            } else {
                val auto = c.queue.autoplayStart.value
                val cur = queueFrom(p)
                val nextInOrder = c.settings.current.behavior.addToQueue == com.prism.music.data.prefs.AddToQueue.NEXT_IN_ORDER
                // Q1: the song the add plays straight after (the listener's last queued song coming next, else the playing one).
                val after = if (!nextInOrder) cur else playOrder(p).let { o ->
                    val ahead = o.drop(o.indexOf(cur) + 1)
                    QueueEdit.nextInOrderAfter(ahead, cur, p.queuedTest(c.queue.userQueued.value, ahead))
                }
                val at = when {
                    // Q1 (1.8.8.5): next, after the listener's own songs that come next, in the order added.
                    nextInOrder -> (after + 1).coerceIn(cur + 1, p.mediaItemCount)
                    auto < 0 -> p.mediaItemCount
                    auto > cur -> minOf(auto, p.mediaItemCount)
                    // Already into autoplay's songs: after anything else queued, before the next suggestion.
                    else -> {
                        var i = cur + 1
                        val mine = p.queuedTest(c.queue.userQueued.value, (cur + 1 until p.mediaItemCount).toList())
                        while (i < p.mediaItemCount && mine(i)) i++
                        i
                    }
                }
                val playing = p.currentMediaItemIndex
                val lastInOrder = playOrder(p).last()
                insertQueued(p, at, songs)
                // 1.8.8.5 check: shuffled, placed in the play order itself, straight after [after] (it is below [at], so
                // its index didn't move): by the queue index alone, with the playing song last in the queue a second add
                // went to the end of the order, and with it below the queued songs (after a tap) in front of them.
                if (nextInOrder) playAfter(p, after, at, songs.size)
                // During a skip-blend, straight after the song being left reads as Play next: the end of the order instead.
                else if (cur != playing && at == playing + 1) playAfter(p, if (lastInOrder >= at) lastInOrder + songs.size else lastInOrder, at, songs.size)
            }
        }
    }

    /**
     * Listen Together, and a TV playing along with a phone: plays [songs] in order from the one at [index] (the current
     * one first by default), from [positionMs].
     */
    fun follow(songs: List<Song>, positionMs: Long?, title: String, playing: Boolean, index: Int = 0) {
        if (songs.isEmpty()) return
        partyStopped = false
        ++playToken
        stopFill()
        // DJ mode is for the queue it was turned on in: it would sort the host's songs its own way here.
        djNext = false
        c.dj.setOn(false)
        val source = QueueSource(QueueKind.OTHER, title)
        c.queue.source.value = source
        c.queue.autoplayContinuation = null
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        ensureStarted()
        withPlayer { p ->
            // (A service that only came up now has put the saved queue's back.)
            c.queue.source.value = source
            p.shuffleModeEnabled = false
            p.repeatMode = Player.REPEAT_MODE_OFF
            p.setMediaItems(songs.map { it.toMediaItem() }, index.coerceIn(0, songs.lastIndex), positionMs?.coerceAtLeast(0) ?: androidx.media3.common.C.TIME_UNSET)
            p.prepare()
            p.playWhenReady = playing
        }
    }

    /** A navigation voice has the music paused for a moment. */
    val heldForVoice: Boolean get() = service?.heldForVoice == true

    /** The queue there is, saved now: a party by link's songs are about to take its place. (With no player yet, the saved one is it.) */
    fun saveLineUp() {
        val s = service
        if (s != null) s.saveQueue(now = true)
        else player?.let { p -> runCatching { writeAtomically(java.io.File(context.filesDir, "queue.json"), queueTextOf(p, c.queue)()) } }
    }

    /** Whether the saved queue [text] has anything in it. */
    fun hasSongs(text: String?): Boolean =
        text != null && runCatching { com.prism.music.data.innertube.InnerTube.json.decodeFromString(SavedQueue.serializer(), text).songs.isNotEmpty() }.getOrDefault(false)

    /**
     * Puts the saved queue ([text], [saveLineUp]) back where it was, paused (a party by link that has ended or was left); null:
     * there was none. [source]: what it was started from, when that is still known.
     */
    fun bringBack(text: String?, source: QueueSource?) {
        val q = text?.let { runCatching { com.prism.music.data.innertube.InnerTube.json.decodeFromString(SavedQueue.serializer(), it) }.getOrNull() } ?: SavedQueue(emptyList(), 0, 0, "")
        val token = ++playToken
        stopFill()
        withPlayer { p ->
            // (Something else was asked for before the player was there.)
            if (token != playToken) return@withPlayer
            partyStopped = false
            djNext = false
            c.dj.setOn(false)
            c.queue.source.value = source ?: QueueSource(QueueKind.OTHER, q.title)
            c.queue.autoplayContinuation = null
            p.playWhenReady = false
            if (q.songs.isEmpty()) {
                p.stop()
                p.clearMediaItems()
                p.shuffleModeEnabled = q.shuffle
                p.repeatMode = q.repeat.coerceIn(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL)
                return@withPlayer
            }
            p.setMediaItems(queueItems(q.songs, q.marked.toSet()), q.index.coerceIn(0, q.songs.lastIndex), q.positionMs.coerceAtLeast(0))
            val shuffled = q.shuffle && q.shuffleOrder.size == q.songs.size && q.shuffleOrder.sorted() == q.songs.indices.toList()
            if (shuffled) p.setShuffleOrder(HistoryShuffleOrder(q.shuffleOrder.toIntArray()) { p.currentMediaItemIndex })
            p.shuffleModeEnabled = shuffled
            p.repeatMode = q.repeat.coerceIn(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL)
            c.queue.autoplayStart.value = q.autoplayStart.takeIf { it in 0..q.songs.size } ?: -1
            c.queue.userQueued.value = q.queued.toSet()
            c.queue.smartPicks.value = q.smartPicks.toSet()
            p.prepare()
        }
    }

    /**
     * First steps (1.8.8, plan-tour.md D12): [song] in the mini player, paused, as if it had been tapped and paused at
     * once (its Play plays it, then autoplay as after any song tapped).
     */
    fun cue(song: Song) {
        ++playToken
        stopFill()
        djNext = false
        c.dj.setOn(false)
        c.queue.source.value = QueueSource(QueueKind.SINGLE, tr(R.string.autoplay), seedId = song.id)
        c.queue.autoplayContinuation = null
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        ensureStarted()
        withPlayer { p ->
            p.setMediaItems(listOf(song.toMediaItem()), 0, 0)
            p.prepare()
            p.playWhenReady = false
        }
    }

    /**
     * Prism Connect handoff: another device's playback continues here, the whole queue from the same song and place,
     * in the same play order ([order]: queue indices as they play; null when not shuffled) and repeat mode. What comes
     * back says whether it's heard yet, and gives it up; null when there's nothing to play.
     */
    fun takeOver(songs: List<Song>, index: Int, positionMs: Long, playing: Boolean, order: List<Int>?, repeat: Int, title: String): TakeOver? {
        if (songs.isEmpty()) return null
        val asked = TakeOver(++playToken)
        stopFill()
        djNext = false
        c.dj.setOn(false)
        c.queue.smartShuffle.value = false
        c.queue.smartPicks.value = emptySet()
        c.queue.source.value = QueueSource(QueueKind.OTHER, title)
        c.queue.autoplayContinuation = null
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        ensureStarted()
        withPlayer { p ->
            if (asked.over) return@withPlayer
            asked.begin()
            val start = index.coerceIn(0, songs.lastIndex)
            p.setMediaItems(songs.map { it.toMediaItem() }, start, positionMs.coerceAtLeast(0))
            p.repeatMode = repeat.coerceIn(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL)
            val shuffled = order != null && order.size == songs.size && order.sorted() == songs.indices.toList()
            if (shuffled) p.setShuffleOrder(HistoryShuffleOrder(order!!.toIntArray()) { p.currentMediaItemIndex })
            p.shuffleModeEnabled = shuffled
            p.prepare()
            p.playWhenReady = playing
            service?.maybeAutoplay()
        }
        return asked
    }

    /** One [takeOver], until it's heard or given up (the device it came from plays on until then). Main thread. */
    inner class TakeOver internal constructor(private val token: Int) {
        /** The player has it (it may still be coming up, or fading another song out). */
        private var begun = false
        private var begunAt = 0L
        internal var over = false

        internal fun begin() { begun = true; begunAt = android.os.SystemClock.elapsedRealtime() }

        /** Something else was asked to play here since. */
        val overtaken: Boolean get() = token != playToken

        /**
         * Its own music is heard, never the song from before: a new queue leaves the player loading until its song is
         * ready. A Prism TV playing that song counts too (this muted player may load on), once it has said so itself: not
         * one still playing the song from before, nor because Play was pressed here ([castPlays]).
         */
        fun heard(): Boolean = begun && !overtaken && player?.let {
            it.isPlaying || it.playWhenReady && c.castingNow && c.cast.saidToPlay(it.currentMediaItem?.mediaId, begunAt)
        } == true

        /** It won't start here any more, now or later; false when it's heard after all. What was asked since is left alone. */
        fun giveUp(): Boolean {
            if (heard()) return false
            over = true
            if (begun && !overtaken) player?.pause()
            return true
        }
    }

    /** Listen Together: makes what plays after the current song match the host's. */
    fun replaceUpcoming(songs: List<Song>) = withPlayer { p ->
        val idx = p.currentMediaItemIndex
        val have = (idx + 1 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId }
        if (have == songs.map { it.id }) return@withPlayer
        if (idx + 1 < p.mediaItemCount) p.removeMediaItems(idx + 1, p.mediaItemCount)
        p.addMediaItems(songs.map { it.toMediaItem() })
    }

    /** The listener wants it playing (it may still be buffering). */
    val playWhenReady: Boolean get() = player?.playWhenReady ?: false

    fun setPlaying(playing: Boolean) = withPlayer { p ->
        if (playing) {
            ensureStarted()
            if (p.playbackState == Player.STATE_IDLE) p.prepare()
            p.play()
        } else { p.pause(); service?.listenerPaused() }
    }

    /** Takes everything that plays after the current song out of the queue (shuffled: by the play order, not the list's). */
    fun clearUpcoming() = withPlayer { p ->
        stopFill()
        val order = playOrder(p)
        takeOut(p, order.drop(order.indexOf(p.currentMediaItemIndex) + 1))
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
    }

    /** Stops and empties the queue, so the mini player goes (#59: swiped down). */
    fun stop() = withPlayer { p ->
        ++playToken
        stopFill()
        p.stop()
        p.clearMediaItems()
        c.queue.autoplayStart.value = -1
        c.queue.autoplayContinuation = null
        c.queue.userQueued.value = emptySet()
    }

    /** [loadingCounts]: pressed where it shows that the song is loading (or the next one, after one that won't play): that's stopped then. */
    fun togglePlay(loadingCounts: Boolean = false) = withPlayer { p ->
        if (loadingCounts && !p.isPlaying && p.playWhenReady && _buffering.value) { p.pause(); service?.listenerPaused(); return@withPlayer }
        if (!p.isPlaying) ensureStarted()
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0, 0)
        val play = !p.isPlaying
        // With "Fade on pause and play" (A5) the service fades it; else at once.
        if (service?.gentle(play) != true) { if (play) p.play() else { p.pause(); service?.listenerPaused() } }
    }

    /**
     * I412 (#868): resumes a saved queue from the Quick Settings tile when the player is gone or empty after hours
     * idle. Binds via [withPlayer] (safe from a tile on Android 12+; Media3 promotes the service to the foreground
     * once playback starts).
     */
    internal fun resumeSaved(resumption: Resumption) = withPlayer { p ->
        if (p.mediaItemCount == 0) {
            c.queue.source.value = QueueSource(QueueKind.OTHER, resumption.title)
            p.setMediaItems(queueItems(resumption.songs, resumption.marked), resumption.index, resumption.positionMs)
        }
        ensureStarted()
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0, 0)
        if (service?.gentle(true) != true) p.play()
    }

    // 1.8.8 (plan-mix §2.3a item 1): Prism's own skips go through the service's skip path first ("Blend when I skip"),
    // as the notification's, the car's and the headset's do; with it off (or not taken over) they are today's.
    fun next() = withPlayer { p -> if (service?.skipBlend(SkipKind.NEXT) != true) p.seekToNext() }
    fun previous() = withPlayer { p -> if (service?.skipBlend(SkipKind.PREVIOUS) != true) p.seekToPrevious() }
    /** The song before, wherever this one is (#481: Previous held): the player's own previous item, so shuffle's order. */
    fun previousSong() = withPlayer { p ->
        val before = p.previousMediaItemIndex
        if (before == C.INDEX_UNSET || service?.skipBlend(SkipKind.PREVIOUS, before) != true) p.seekToPreviousMediaItem()
    }

    /** Calls [done] once the player is reached (after commands asked for before it, such as a widget's), at once if it is. */
    fun afterPending(done: () -> Unit) = withPlayer { done() }
    // 1.8.8.5 check: during a skip-blend the player shows the chosen song (Q0), so a seek is in that song: the blend ends
    // on it at the place asked for. It used to move the song being left, and the blend then landed near the chosen song's start.
    fun seekTo(ms: Long) = withPlayer { p -> partyStopped = false; if (service?.blendSeek { _, _ -> ms } != true) p.seekTo(ms) }
    /** Moves the playhead by [ms] (negative goes back), kept inside the song. */
    fun seekBy(ms: Long) = withPlayer { p ->
        partyStopped = false
        if (service?.blendSeek { pos, length -> insideSong(pos + ms, length) } == true) return@withPlayer
        p.seekTo(insideSong(p.currentPosition + ms, p.duration))
    }
    private fun insideSong(ms: Long, length: Long): Long {
        val end = length.takeIf { it > 0 } ?: Long.MAX_VALUE
        return ms.coerceIn(0, (end - 1_000).coerceAtLeast(0))
    }
    fun skipTo(picked: Int) = withPlayer { p ->
        var index = picked
        // Shuffled, the song picked plays next in the order, so Previous comes back to the one playing now (and the
        // listener's queued songs, after the playing one, follow it).
        // Q3 (1.8.8.5, #604): a song already played starts the queue again from it, every other song after it in a
        // fresh order (it used to be followed by only the songs not yet heard, so the queue soon ran out).
        if (p.shuffleModeEnabled) (p.shuffleOrder as? HistoryShuffleOrder)?.let {
            val order = playOrder(p)
            val played = order.indexOf(index).let { at -> at >= 0 && at < order.indexOf(p.currentMediaItemIndex) }
            // I96 (1.8.9): with "Keep the order", a played song just plays again and the order goes on from there.
            // I231 (1.8.9.5, #767): with "Tapping ahead skips the songs above it", they're passed over, not left to play after.
            if (!played) p.setShuffleOrder(
                if (c.settings.current.behavior.queueTapSkips) {
                    // The listener's own queued songs aren't passed over with "Next, in the order added" (as unshuffled).
                    val inOrder = c.settings.current.behavior.addToQueue == com.prism.music.data.prefs.AddToQueue.NEXT_IN_ORDER
                    val queued = if (inOrder) p.queuedTest(c.queue.userQueued.value, order.drop(order.indexOf(p.currentMediaItemIndex) + 1)) else { _: Int -> false }
                    it.skippingTo(p.currentMediaItemIndex, index, queued)
                } else it.playingNext(p.currentMediaItemIndex, index),
            )
            else if (c.settings.current.behavior.playedTap == com.prism.music.data.prefs.PlayedTap.NEW_SHUFFLE) {
                p.setShuffleOrder(HistoryShuffleOrder.shuffled(p.mediaItemCount, index) { p.currentMediaItemIndex })
                service?.freshOrder = true
            }
        }
        // I313 (1.9.0, #829): unshuffled with "Tapping ahead skips the songs above it" on, the tapped song plays now in
        // place and every song above it, the listener's queued ones too, counts as skipped (nothing is carried along).
        // Queued songs passed over leave "Next in queue" (unless another added copy of the song is still to come).
        else if (c.settings.current.behavior.queueTapSkips) {
            val now = p.currentMediaItemIndex
            if (now >= 0 && index in (now + 1) until p.mediaItemCount && c.queue.userQueued.value.isNotEmpty()) {
                val stillComing = (index + 1 until p.mediaItemCount).mapNotNull { i -> p.getMediaItemAt(i).takeIf { it.queuedMark }?.mediaId }.toHashSet()
                val drop = (now + 1 until index).map { p.getMediaItemAt(it).mediaId }.filter { it in c.queue.userQueued.value && it !in stillComing }
                if (drop.isNotEmpty()) c.queue.userQueued.value = c.queue.userQueued.value - drop.toSet()
            }
        }
        // Q1 (1.8.8.5): with "Next, in the order added", the listener's queued songs between the playing song and the one
        // tapped follow it, in their order, instead of being left behind.
        else if (c.settings.current.behavior.addToQueue == com.prism.music.data.prefs.AddToQueue.NEXT_IN_ORDER) {
            val ahead = (p.currentMediaItemIndex + 1 until p.mediaItemCount).toList()
            val carry = QueueEdit.carriedOnJump(p.currentMediaItemIndex, index, p.queuedTest(c.queue.userQueued.value, ahead))
            for (k in carry.asReversed()) {
                // Out from before the tapped song, in straight after it (which moves one place up each time).
                p.moveMediaItem(k, index)
                index--
            }
            val auto = c.queue.autoplayStart.value
            if (carry.isNotEmpty() && auto in 1..picked) c.queue.autoplayStart.value = auto - carry.count { it < auto }
        }
        // 1.8.8: blended into, while it plays ("Blend when I skip").
        if (service?.skipBlend(SkipKind.JUMP, index) == true) return@withPlayer
        p.seekToDefaultPosition(index)
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
    }
    fun removeAt(index: Int) = withPlayer {
        // N1: a stale index (the web remote, a held skip-blend queue) is a no-op, as removeMediaItem's own was before 1.8.9.
        if (index !in 0 until it.mediaItemCount) return@withPlayer
        // I111 review: an added copy taken out takes its song out of "Next in queue" too (unless another added copy of
        // it is still to come: N2, a played one's mark doesn't count), or the list's own copy of it would show there in
        // its place.
        val gone = it.getMediaItemAt(index)
        if (gone.queuedMark && !copyComing(it, index)) c.queue.userQueued.value = c.queue.userQueued.value - gone.mediaId
        it.removeMediaItem(index)
        val auto = c.queue.autoplayStart.value
        if (auto > index) c.queue.autoplayStart.value = auto - 1
    }

    /**
     * Takes the song at [index] out (a swipe in the queue, #149) and returns how to put it back where it was, or null
     * when there's nothing there. The item itself goes back, so it keeps everything it was queued with.
     */
    fun removeForUndo(index: Int): (() -> Unit)? {
        val p = player ?: return null
        if (index !in 0 until p.mediaItemCount) return null
        val item = p.getMediaItemAt(index)
        val wasAuto = c.queue.autoplayStart.value.let { it in 0..index }
        // The queue shows the play order (shuffled, the shuffled one): Undo puts the song back in its place there, after
        // the song it followed (or before the one that followed it), on its side of the playing song, as the queue is
        // when Undo is tapped ([QueueEdit.undoSpot]; Reddit, 1.8.0 and 1.8.1.1). The songs are known by their ids.
        val order = playOrder(p)
        val pos = order.indexOf(index)
        val ahead = pos > order.indexOf(p.currentMediaItemIndex)
        val playedAfter = order.getOrNull(pos - 1)?.takeIf { pos > 0 }?.let { p.getMediaItemAt(it).mediaId }
        val playedBefore = order.getOrNull(pos + 1)?.takeIf { pos >= 0 }?.let { p.getMediaItemAt(it).mediaId }
        // I242: the playing song with nothing after it: the player goes back to the first song, so "on its side of the
        // playing song" would put it back at the top. Its place is the end.
        val wasLast = index == p.currentMediaItemIndex && playedBefore == null
        removeAt(index)
        return {
            withPlayer { q ->
                val now = playOrder(q)
                val spot = if (wasLast) now.size else QueueEdit.undoSpot(
                    now.map { q.getMediaItemAt(it).mediaId }, now.indexOf(q.currentMediaItemIndex), playedAfter, playedBefore, ahead,
                    near = pos.coerceAtLeast(0),
                )
                val shuffled = q.shuffleModeEnabled
                // In order, its place in the play order is its place in the list; shuffled, it goes back where it was in
                // the list and its place in the play order is set below.
                val at = if (shuffled) index.coerceAtMost(q.mediaItemCount) else now.getOrNull(spot) ?: q.mediaItemCount
                q.addMediaItem(at, item)
                // I111 review: an added copy put back is the listener's again.
                if (item.queuedMark) c.queue.userQueued.value = c.queue.userQueued.value + item.mediaId
                val auto = c.queue.autoplayStart.value
                // Back among the songs it was with: before autoplay's suggestions, or one of them.
                if (auto >= 0 && (auto > at || auto == at && !wasAuto)) c.queue.autoplayStart.value = auto + 1
                if (shuffled) {
                    val placed = now.map { if (it >= at) it + 1 else it }.toMutableList().apply { add(spot.coerceIn(0, size), at) }
                    q.setShuffleOrder(HistoryShuffleOrder(placed.toIntArray()) { q.currentMediaItemIndex })
                }
            }
        }
    }
    fun move(from: Int, to: Int) = withPlayer { it.moveMediaItem(from, to) }

    // ---- Editing several songs at once (R11, #159): what the queue's selection and its rows' ⋯ menus do.

    /** [indices] in the order they play now (the queue lists them that way, shuffled or not). */
    private fun inPlayOrder(p: ExoPlayer, indices: Collection<Int>): List<Int> {
        val order = playOrder(p)
        return indices.distinct().filter { it in 0 until p.mediaItemCount }.sortedBy { order.indexOf(it).let { at -> if (at < 0) Int.MAX_VALUE else at } }
    }

    /**
     * Moves the songs at [indices] one after another into place, [to] giving each one's place in a running copy of the
     * queue's order ([list], the songs' original indices) once it's out. The songs moved are the listener's from then on;
     * autoplay's suggestions start again at the first of theirs that stayed.
     */
    private fun shift(p: ExoPlayer, indices: List<Int>, to: (MutableList<Int>, Int) -> Int) {
        val plan = QueueEdit.plan(p.mediaItemCount, indices, c.queue.autoplayStart.value, to)
        plan.moves.forEach { (from, at) -> p.moveMediaItem(from, at) }
        c.queue.autoplayStart.value = plan.autoplayStart
    }

    /** Whether an added copy of the song at [index] other than itself is still to come. */
    private fun copyComing(p: ExoPlayer, index: Int): Boolean {
        val id = p.getMediaItemAt(index).mediaId
        val order = playOrder(p)
        return order.drop(order.indexOf(p.currentMediaItemIndex) + 1).any { i ->
            i != index && p.getMediaItemAt(i).let { it.mediaId == id && it.queuedMark }
        }
    }

    /** I111: a song made "queued" where another copy of it is coming too needs the mark, or it would read as the list's. */
    private fun markIfCopied(p: ExoPlayer, index: Int) {
        val item = p.getMediaItemAt(index)
        if (!item.queuedMark && index != p.currentMediaItemIndex && copyAhead(p, index)) p.replaceKeepingOrder(index, item.withQueuedMark(true))
    }

    /** N4: another copy of the song at [index], marked or not, is still to come (the id alone can't tell the two apart). */
    private fun copyAhead(p: ExoPlayer, index: Int): Boolean {
        val id = p.getMediaItemAt(index).mediaId
        val order = playOrder(p)
        return order.drop(order.indexOf(p.currentMediaItemIndex) + 1).any { i -> i != index && p.getMediaItemAt(i).mediaId == id }
    }

    /** I113 (1.8.9): the song at [index], dragged across "Next in queue"'s edge, joins it ([on]) or leaves it. */
    fun setQueued(index: Int, on: Boolean) = withPlayer { p ->
        if (index !in 0 until p.mediaItemCount || index == p.currentMediaItemIndex) return@withPlayer
        val item = p.getMediaItemAt(index)
        if (on) {
            c.queue.userQueued.value = c.queue.userQueued.value + item.mediaId
            markIfCopied(p, index)
        } else {
            if (item.queuedMark) p.replaceKeepingOrder(index, item.withQueuedMark(false))
            // Another added copy still coming keeps the id: this one reads as the list's beside it.
            if (!copyComing(p, index)) c.queue.userQueued.value = c.queue.userQueued.value - item.mediaId
        }
    }

    /** The songs at [indices] play straight after the current one, in the order they're in now. */
    fun moveNext(indices: Collection<Int>) = withPlayer { p ->
        val cur = queueFrom(p)
        val picked = inPlayOrder(p, indices).filter { it != cur && it != p.currentMediaItemIndex }
        if (picked.isEmpty()) return@withPlayer
        c.queue.userQueued.value = c.queue.userQueued.value + picked.map { p.getMediaItemAt(it).mediaId }
        picked.forEach { markIfCopied(p, it) }
        if (p.shuffleModeEnabled) {
            // Each one straight after the current song, last first, so they end up in their order.
            picked.asReversed().forEach { moveInPlayOrder(it, cur, after = true) }
            return@withPlayer
        }
        var anchor = cur
        shift(p, picked) { list, s -> (list.indexOf(anchor) + 1).also { anchor = s } }
    }

    /** The songs at [indices] go to the end of what's queued, before autoplay's suggestions. */
    fun moveToEnd(indices: Collection<Int>) = withPlayer { p ->
        val cur = p.currentMediaItemIndex
        val picked = inPlayOrder(p, indices).filter { it != cur }
        if (picked.isEmpty()) return@withPlayer
        if (p.shuffleModeEnabled) {
            picked.forEach { s -> playOrder(p).lastOrNull { it != s }?.let { last -> moveInPlayOrder(s, last, after = true) } }
            return@withPlayer
        }
        val auto = c.queue.autoplayStart.value
        shift(p, picked) { list, _ ->
            // Before autoplay's first suggestion that stays one (its place in the running copy), or the very end.
            if (auto < 0) list.size else list.indices.firstOrNull { i -> list[i] >= auto && list[i] !in picked } ?: list.size
        }
    }

    /** Takes the songs at [indices] out (never the current one). */
    fun removeMany(indices: Collection<Int>) = withPlayer { p ->
        val cur = p.currentMediaItemIndex
        takeOut(p, indices.filter { it != cur && it in 0 until p.mediaItemCount })
    }

    /**
     * What [removeAt] does for each of [indices], at once: neighbors go together and the lists are made again after the last
     * of them (one at a time, clearing a queue of 1,000 songs froze Prism).
     */
    private fun takeOut(p: ExoPlayer, indices: Collection<Int>) {
        val going = indices.toHashSet()
        if (going.isEmpty()) return
        val notComing = going.mapNotNullTo(HashSet()) { i -> p.getMediaItemAt(i).takeIf { it.queuedMark }?.mediaId }
        if (notComing.isNotEmpty()) {
            val order = playOrder(p)
            for (i in order.drop(order.indexOf(p.currentMediaItemIndex) + 1)) {
                if (i !in going) p.getMediaItemAt(i).let { if (it.queuedMark) notComing -= it.mediaId }
            }
            c.queue.userQueued.value = c.queue.userQueued.value - notComing
        }
        val sorted = going.sortedDescending()
        takingOut = true
        try {
            var to = sorted.first() + 1
            for ((n, i) in sorted.withIndex()) {
                val next = sorted.getOrNull(n + 1)
                if (next == i - 1) continue
                p.removeMediaItems(i, to)
                if (next != null) to = next + 1
            }
        } finally {
            takingOut = false
            if (refreshDue) refresh()
        }
        val auto = c.queue.autoplayStart.value
        c.queue.autoplayStart.value = auto - going.count { it < auto }
    }

    /** While [takeOut] is at it, [refresh] waits ([refreshDue]) for its end. */
    private var takingOut = false
    private var refreshDue = false

    /** Takes out every song that plays after the one at [index] (the queue's "Clear everything after this"). */
    fun clearAfter(index: Int) = withPlayer { p ->
        val order = playOrder(p)
        val at = order.indexOf(index)
        if (at < 0) return@withPlayer
        stopFill()
        removeMany(order.drop(at + 1))
    }

    /** The songs at [indices], for adding them to a playlist. */
    fun songsAt(indices: Collection<Int>): List<Song> = player?.let { p ->
        inPlayOrder(p, indices).mapNotNull { p.getMediaItemAt(it).toSong() }
    } ?: emptyList()

    /**
     * Shuffled, a song dragged in the queue: the queue shows the play order then, so the song moves there, to just after
     * (or before) [beside], and the songs themselves stay where they are in the list behind it.
     */
    fun moveInPlayOrder(index: Int, beside: Int, after: Boolean) = withPlayer { p ->
        if (!p.shuffleModeEnabled) return@withPlayer
        val order = p.shuffleOrder as? HistoryShuffleOrder ?: HistoryShuffleOrder(playOrder(p).toIntArray()) { p.currentMediaItemIndex }
        p.setShuffleOrder(order.placed(index, beside, after))
    }

    /** The queue's indices in the order they'll play (shuffled or not). */
    private fun playOrder(p: ExoPlayer): List<Int> {
        val t = p.currentTimeline
        if (t.isEmpty) return emptyList()
        val out = mutableListOf<Int>()
        var i = t.getFirstWindowIndex(p.shuffleModeEnabled)
        while (i != C.INDEX_UNSET && out.size < t.windowCount) {
            out += i
            i = t.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, p.shuffleModeEnabled)
        }
        return out
    }
    /**
     * Shuffle's button (the player's, the TV's and the browser remote's all come here): off → shuffle → Smart Shuffle
     * (where the queue allows it) → off, or off → on → off with "Shuffle only" (D57): [nextShuffle].
     */
    fun toggleShuffle() = withPlayer {
        // #374: in DJ mode Shuffle deals a new DJ set; DJ mode stays on and its order stays the order (no Media3 shuffle).
        if (c.dj.onNow) {
            if (it.shuffleModeEnabled) it.shuffleModeEnabled = false
            c.dj.newSet()
            return@withPlayer
        }
        val now =when { !it.shuffleModeEnabled -> ShuffleMode.OFF; c.queue.smartShuffle.value -> ShuffleMode.SMART; else -> ShuffleMode.SHUFFLE }
        when (nextShuffle(now, c.settings.current.behavior.shuffleButton, c.queue.smartAllowed())) {
            ShuffleMode.SHUFFLE -> { reshuffle(it); it.shuffleModeEnabled = true }
            ShuffleMode.SMART -> c.queue.smartShuffle.value = true
            ShuffleMode.OFF -> { c.queue.smartShuffle.value = false; it.shuffleModeEnabled = false }
        }
    }

    /**
     * A fresh random order every time shuffle is pressed (the player otherwise keeps reusing its old one),
     * with the current song first so everything else is still ahead of it.
     */
    private fun reshuffle(p: ExoPlayer) {
        val n = p.mediaItemCount
        if (n < 2) return
        val cur = p.currentMediaItemIndex.coerceIn(0, n - 1)
        p.setShuffleOrder(HistoryShuffleOrder.shuffled(n, cur) { p.currentMediaItemIndex })
    }
    fun cycleRepeat() = withPlayer { it.repeatMode = nextRepeatMode(it.repeatMode) }

    private val _videoLoading = MutableStateFlow(false)
    /** True from tapping the video button until its first frame shows. */
    val videoLoading: StateFlow<Boolean> = _videoLoading

    /**
     * Runs [meanwhile] with [songId] stopped, if it's the song playing now, then starts it again where it was: its
     * sound changed (another version was picked), and what the player had loaded of the old one mustn't play on.
     */
    suspend fun reloadIfCurrent(songId: String, meanwhile: suspend () -> Unit) {
        val p = player
        if (p == null || p.currentMediaItem?.mediaId != songId) { meanwhile(); return }
        val at = p.currentPosition
        val play = p.playWhenReady
        p.stop()
        meanwhile()
        if (p.currentMediaItem?.mediaId != songId) return
        p.seekTo(at)
        p.prepare()
        p.playWhenReady = play
    }

    fun setVideoMode(enabled: Boolean) {
        val s = service ?: return
        if (enabled && c.cast.casting) {
            _errors.tryEmit(tr(R.string.videos_play_on_this_phone_while))
            return
        }
        // #281: asked for some way other than the button (a gesture, the web remote).
        if (enabled && _videoOffOnData.value) {
            _errors.tryEmit(tr(R.string.videos_are_off_on_mobile_data))
            return
        }
        _videoLoading.value = enabled
        // An episode's picture is that episode's own choice; only music turns "keep playing videos" on.
        if (s.player.currentMediaItem?.toSong()?.isEpisode != true || !enabled) s.videoWanted = enabled
        scope.launch {
            s.setVideoMode(enabled)?.let { _errors.tryEmit(it); _videoLoading.value = false }
            if (!enabled) _videoLoading.value = false
            refresh()
        }
    }

    override fun onRenderedFirstFrame() {
        _videoLoading.value = false
    }

    /** #305: a cover was picked (or put back) for a song or an album: the queue's songs it shows on take it up. */
    fun refreshCovers(shows: (Song) -> Boolean) = withPlayer { service?.refreshCovers(shows) }

    suspend fun videoIdFor(song: Song): String? = service?.videoIdFor(song)?.id ?: if (song.isVideo) song.id else null

    /** 1.8.8 Mix it yourself: a small player for the transition editor's Listen ([MixPreview]); null with no service. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun previewPlayer(item: androidx.media3.common.MediaItem, fx: TransitionFx): ExoPlayer? = service?.buildPreviewPlayer(item, fx)

    private val _sleepEndOfSong = MutableStateFlow(false)
    /** The sleep timer is set to pause when the current song ends. */
    val sleepEndOfSong: StateFlow<Boolean> = _sleepEndOfSong

    fun setSleepEndOfSong(on: Boolean) {
        _sleepEndOfSong.value = on
        if (on) _sleepAt.value = 0
        withPlayer {
            it.pauseAtEndOfMediaItems = on || partyStops
            // #864: a crossfade coming up is dropped now, or planned again.
            service?.songEndChanged()
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        // The timer's wait stands still while the phone sleeps: one whose end went by in the meantime is over, not still to come.
        if (playWhenReady && _sleepAt.value in 1..System.currentTimeMillis()) _sleepAt.value = 0
        // (The sleep timer's end of the song is the listener's own pause, in a session too.)
        partyStopped = !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && partyStops && !_sleepEndOfSong.value
        // Paused at the end of the song for the sleep timer: done; playing on from here goes on as usual.
        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && _sleepEndOfSong.value) setSleepEndOfSong(false)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun setSleepTimer(minutes: Int) {
        if (_sleepEndOfSong.value) setSleepEndOfSong(false)
        _sleepAt.value = if (minutes <= 0) 0 else System.currentTimeMillis() + minutes * 60_000L
        if (minutes > 0) scope.launch {
            val target = _sleepAt.value
            // A5: the music fades out over the last seconds instead of stopping mid-note.
            val fadeMs = c.settings.current.sound.sleepFadeSeconds * 1000L
            kotlinx.coroutines.delay((minutes * 60_000L - fadeMs).coerceAtLeast(0))
            if (_sleepAt.value != target) return@launch
            if (fadeMs > 0 && player?.isPlaying == true) {
                val from = android.os.SystemClock.elapsedRealtime()
                while (_sleepAt.value == target) {
                    val f = ((android.os.SystemClock.elapsedRealtime() - from).toFloat() / fadeMs).coerceIn(0f, 1f)
                    NormalizerProcessor.fadeVolume = (1 - f) * (1 - f)
                    if (f >= 1f) break
                    kotlinx.coroutines.delay(100)
                }
            }
            if (_sleepAt.value == target) {
                player?.pause()
                service?.listenerPaused()
                _sleepAt.value = 0
                kotlinx.coroutines.delay(400) // what's already queued for the speaker plays out silent
            }
            NormalizerProcessor.fadeVolume = 1f
        }
    }

    // The player may only be asked on its own thread (main). Asked from anywhere else (Compose's test clock can run a frame
    // on a worker, which made QuickPicksPlayingTest fail now and then), these give the last value read on that thread.
    @Volatile private var lastPosition = 0L
    @Volatile private var lastDuration = 0L
    @Volatile private var lastBuffered = 0L

    val position: Long get() {
        val p = player ?: return 0
        return if (android.os.Looper.myLooper() == p.applicationLooper) p.currentPosition.also { lastPosition = it } else lastPosition
    }
    val duration: Long get() {
        val p = player
        val d = when {
            p == null -> 0L
            android.os.Looper.myLooper() == p.applicationLooper -> p.duration.also { lastDuration = it }
            else -> lastDuration
        }
        return d.takeIf { it > 0 } ?: ((_current.value?.durationSec ?: 0) * 1000L)
    }
    /** C3 (1.8.8.5): how long the player has [id] (its file as it plays) when it's the song on now; else null. */
    fun playedLengthOf(id: String): Long? {
        val p = player ?: return null
        if (android.os.Looper.myLooper() != p.applicationLooper || p.currentMediaItem?.mediaId != id) return null
        return p.duration.takeIf { it > 0 && it != C.TIME_UNSET }
    }

    /**
     * Q0 (1.8.8.5): the playhead the player shows. During a skip-blend the player shows the chosen song while the main
     * player is still on the one fading out, so the place and length come from the chosen song's own player ([shownTime]).
     */
    val shownPosition: Long get() = shown().first
    val shownDuration: Long get() = shown().second

    private fun shown(): Pair<Long, Long> {
        val blend = c.mixState.blend.value
        val main = position to duration
        if (blend == null) return main
        val onMain = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()
        val head = if (onMain) runCatching { c.mixState.headTime?.invoke() }.getOrNull() else null
        val songMs = queue.value.firstOrNull { it.song.id == blend.toId }?.song?.durationSec?.let { it * 1000L }
        return shownTime(_current.value?.id, blend, main, head, songMs)
    }

    val bufferedPosition: Long get() {
        val p = player ?: return 0
        return if (android.os.Looper.myLooper() == p.applicationLooper) p.bufferedPosition.also { lastBuffered = it } else lastBuffered
    }

    // ------------------------------------------------------------ State mirroring

    /** A finger is on the progress bar: the player's controls don't hide by themselves meanwhile. */
    var scrubbing by androidx.compose.runtime.mutableStateOf(false)

    /** A test's player has no service to say it changed. */
    internal fun refreshForTest() = refresh()
    /** The service moves on from a song that won't play, or no longer. */
    internal fun movingOnChanged() = refresh()

    /**
     * The queue's songs as read from their items, each once: every player event comes to [refresh], also each step of a
     * fade's volume, and a long queue's JSON read again each time kept the main thread busy for a whole crossfade.
     */
    private var songsRead = java.util.IdentityHashMap<MediaItem, Song?>()
    /** What the lists were last made from: a timeline never changes, any change to the queue or its order is a new one. */
    private var listsTimeline: Timeline? = null
    private var listsIndex = C.INDEX_UNSET
    private var listsShuffled = false

    /** Tests only: how many songs were read from their items' JSON. */
    @androidx.annotation.VisibleForTesting
    internal var songReads = 0

    private fun songOf(item: MediaItem): Song? {
        if (!songsRead.containsKey(item)) { songsRead[item] = item.toSong(); songReads++ }
        return songsRead[item]
    }

    private fun refresh() {
        if (takingOut) { refreshDue = true; return }
        refreshDue = false
        val p = player ?: return
        val item = p.currentMediaItem
        val song = item?.let { songOf(it) }
        val changed = song?.id != _current.value?.id
        val wasLive = _current.value?.isLive == true
        if (changed) _videoFailedFor.value = null
        _current.value = song
        // #610: at a crossfade's hand-over the next song loads while Mix's second player plays the ending one: playing.
        val (playing, loading) = shownPlayState(p.playbackState, p.isPlaying, p.playWhenReady, c.mixState.carrying.value.let { it != null && it == item?.mediaId })
        _isPlaying.value = playing || castPlays(p)
        _buffering.value = loading || p.playbackState == Player.STATE_IDLE && p.playWhenReady && service?.movingOn == true
        _playAsked.value = p.playWhenReady
        _index.value = p.currentMediaItemIndex
        _shuffle.value = p.shuffleModeEnabled
        _repeat.value = p.repeatMode
        _videoMode.value = item?.videoModeId != null
        _hasNext.value = p.hasNextMediaItem()
        _hasPrevious.value = p.hasPreviousMediaItem()
        refreshLists(p)
        if (song != null && (changed || song.isLive != wasLive)) checkVideo(song)
        updateLyricTiming()
    }

    /** [queue], [upNext] and [played], when what they're made from has changed. */
    private fun refreshLists(p: ExoPlayer) {
        val tl = p.currentTimeline
        val index = p.currentMediaItemIndex
        val shuffled = p.shuffleModeEnabled
        val newQueue = tl !== listsTimeline
        if (!newQueue && index == listsIndex && shuffled == listsShuffled) return
        listsTimeline = tl
        listsIndex = index
        listsShuffled = shuffled
        if (newQueue) {
            // Keys stay stable when items move (id + occurrence), so a dragged row keeps its gesture.
            val seen = HashMap<String, Int>()
            val kept = java.util.IdentityHashMap<MediaItem, Song?>()
            _queue.value = (0 until p.mediaItemCount).mapNotNull { i ->
                val mi: MediaItem = p.getMediaItemAt(i)
                val n = seen.merge(mi.mediaId, 1, Int::plus) ?: 1
                songOf(mi).also { kept[mi] = it }?.let { QueueEntry(i, it, "${mi.mediaId}#$n", mi.queuedMark) }
            }
            songsRead = kept
        }
        _upNext.value = buildList {
            if (tl.isEmpty || index !in 0 until tl.windowCount) return@buildList
            var i = tl.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, shuffled)
            while (i != C.INDEX_UNSET && size < tl.windowCount) { add(i); i = tl.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, shuffled) }
        }
        // Before the current song in play order, oldest first (#68: the queue only went forward).
        _played.value = buildList {
            if (tl.isEmpty || index !in 0 until tl.windowCount) return@buildList
            var i = tl.getPreviousWindowIndex(index, Player.REPEAT_MODE_OFF, shuffled)
            while (i != C.INDEX_UNSET && size < tl.windowCount) { add(i); i = tl.getPreviousWindowIndex(i, Player.REPEAT_MODE_OFF, shuffled) }
        }.asReversed()
    }

    /** Called when a music video failed to load; the button stays usable so it can be tried again. */
    internal fun onVideoFailed(songId: String) {
        _videoLoading.value = false
        _videoFailedFor.value = songId
    }

    private val _videoFailedFor = MutableStateFlow<String?>(null)
    /**
     * The song (playing now) whose music video didn't load, so its song plays instead; null once another song plays.
     * The TV's video screen says so rather than showing only the cover.
     */
    val videoFailedFor: StateFlow<String?> = _videoFailedFor

    private val _videoOffOnData = MutableStateFlow(false)
    /** #281: the song playing has no video for now, because videos are off on mobile data ([VideoOnData]). */
    val videoOffOnData: StateFlow<Boolean> = _videoOffOnData

    /** #281: the network or the setting changed, so the Video button may have too. */
    internal fun recheckVideo() {
        _current.value?.let { checkVideo(it) }
    }

    /**
     * Finds the song's music video as it starts (and warms it up), so the
     * button is ready. Greyed out only when there definitely isn't a video;
     * if YouTube couldn't be reached, it stays tappable to try again.
     */
    private fun checkVideo(song: Song) {
        _videoLoading.value = false
        val saved = c.downloads.downloadedVideoId(song.id)
        // #281: nothing's looked up or warmed up either: that's data too.
        _videoOffOnData.value = VideoOnData.stops(VideoOnData.off(c), saved != null)
        if (_videoOffOnData.value) { _videoAvailable.value = false; return }
        // A live stream carries its own picture (the same HLS stream), so there's nothing to look up.
        if (song.isLive) { _videoAvailable.value = true; return }
        if (saved == null && song.id in c.queue.noVideo) { _videoAvailable.value = false; return }
        val known = if (song.isVideo || (song.isEpisode && !song.isRss) || c.hasRssVideo(song)) song.id else saved ?: c.queue.counterparts[song.id]
        _videoAvailable.value = known != null
        val s = service ?: return
        if (known != null) { s.prefetchVideo(song, known); return }
        scope.launch {
            val found = s.videoIdFor(song)
            // (Mobile data began while it was looked up: off, until [recheckVideo] says otherwise.)
            if (_current.value?.id != song.id || _videoOffOnData.value) return@launch
            _videoAvailable.value = found.id != null || found.lookupFailed
            found.id?.let { s.prefetchVideo(song, it) }
        }
    }

    private val _jumps = MutableStateFlow(0)
    /** Moves on with every seek or jump of the playhead (the web remote sends its new place at once). */
    val jumps: StateFlow<Int> = _jumps

    override fun onEvents(player: Player, events: Player.Events) {
        refresh()
        if (events.contains(Player.EVENT_POSITION_DISCONTINUITY)) _jumps.value++
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        refresh()
    }
}
