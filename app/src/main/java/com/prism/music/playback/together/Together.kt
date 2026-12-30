package com.prism.music.playback.together

import com.prism.music.R
import com.prism.music.tr
import android.app.Application
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Player
import com.prism.music.AppContainer
import com.prism.music.connect.Lan
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.coroutines.resume
import kotlin.math.abs

/** Where Prism is in a Listen Together session. */
sealed interface TogetherState {
    data object Idle : TogetherState

    /** This phone is the session: guests join it with [code]. [address] is for joining by hand. */
    data class Hosting(val code: String, val address: String?, val port: Int, val guests: List<String>, val guestsControl: Boolean,
        /** Everyone here and how each keeps up, this phone first (since 1.9.1). */
        val people: List<Msg.Person> = emptyList(),
        /** Who added which song, by its id (the last [KEPT_ADDS]). */
        val addedBy: Map<String, String> = emptyMap(),
        /** Someone kept guessing the code: new guests are refused until this time (wall clock, ms); 0: they aren't. */
        val newGuestsFrom: Long = 0,
        /** "Let guests suggest songs from a browser" (1.9.1): null while it's off, as each session starts. */
        val web: PartyWebView? = null,
    ) : TogetherState

    data class Joining(val hostName: String) : TogetherState

    /**
     * In someone else's session. [now] is what they're playing. With [listenHere] the same music
     * plays on this phone, kept in step with theirs; [inSync] goes false when the listener pauses
     * or plays something else here, until they resync. [step] and [note] say how this phone keeps up, [people] everyone;
     * with a host on Prism 1.9.0 or older ([older]) that isn't known: the music is only put right when it's well off.
     */
    data class Guest(
        val hostName: String, val now: Msg.State?, val listenHere: Boolean, val inSync: Boolean,
        val step: PartyStep = PartyStep.CATCHING_UP, val note: PartyNote = PartyNote.NONE,
        val people: List<Msg.Person> = emptyList(), val you: Int = 0, val older: Boolean = false,
    ) : TogetherState

    /**
     * At a party by link (1.9.1, #423): no host and nobody to see, only [plan] and the clock. [songs] is what it plays, song
     * [index] now; [along]: the music here is the party's (not while it waits for the start, or the listener has left it).
     */
    data class ByLink(val plan: PartyPlan, val pace: PlanPace, val index: Int, val songs: List<Song>, val along: Boolean) : TogetherState
}

/** How many songs the host remembers who added. */
private const val KEPT_ADDS = 200

/** A session found on the local network. */
data class NearbySession(val name: String, val host: String, val port: Int, val key: String)

/**
 * Listen Together: phones on the same Wi-Fi (or one's hotspot) listen to the same thing. One phone
 * hosts; it advertises the session on the local network and lets in whoever has its four-digit
 * code. Guests either play the music themselves, kept in step with the host's playhead, or just
 * add songs to the host's queue (party mode). There's no server, account or internet relay:
 * phones talk to each other directly, and only while a session is open.
 *
 * Since 1.9.1 (protocol 2) everyone in one room is kept in step by playback speed: [PartyHosting] and [PartyFollowing], shared
 * with the Windows app. With a Prism 1.9.0 or older on the other side it goes as it did there (version 1: a jump when
 * more than 650 ms off). The players are steered on the main thread; connections are read on IO threads.
 */
class Together(private val app: Application, private val c: AppContainer) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<TogetherState>(TogetherState.Idle)
    val state: StateFlow<TogetherState> = _state.asStateFlow()
    private val _nearby = MutableStateFlow<List<NearbySession>>(emptyList())
    val nearby: StateFlow<List<NearbySession>> = _nearby.asStateFlow()
    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** One-off news for a toast ("Sam joined", "Alex added Espresso"). */
    val events = _events.asSharedFlow()

    private val nsd: NsdManager? by lazy { app.getSystemService(NsdManager::class.java) }

    /** How this phone introduces itself: the account's first name, or the phone's model. */
    val myName: String get() = c.displayName(first = true).ifBlank { Build.MODEL ?: tr(R.string.app_name) }

    // ------------------------------------------------------------ This phone's player in a session

    private val nowNs: () -> Long = SystemClock::elapsedRealtimeNanos

    /** "Bluetooth delay" of the output the music goes to now, in ms. */
    private fun outputDelay(): Int = c.headphoneEq.output.value?.let { c.settings.current.behavior.partyDelays[it.key] } ?: 0

    private val player = object : PartyPlayer {
        override fun read(): PlayerReading {
            val pc = c.player
            val p = pc.player ?: return PlayerReading(null, 0.0, wantsPlay = false, moving = false)
            val id = p.currentMediaItem?.mediaId
            // (On Repeat one, or with the sleep timer waiting for the song's end, the next song doesn't follow by itself.)
            val alone = p.repeatMode == Player.REPEAT_MODE_ONE || pc.sleepEndOfSong.value
            val next = p.nextMediaItemIndex.takeIf { !alone && it in 0 until p.mediaItemCount }?.let { p.getMediaItemAt(it).mediaId }
            return PlayerReading(
                songId = id,
                positionMs = (p.currentPosition - outputDelay()).toDouble(),
                wantsPlay = p.playWhenReady,
                moving = p.isPlaying,
                durationMs = p.duration.takeIf { it > 0 } ?: 0,
                nextId = next,
                ended = p.playbackState == Player.STATE_ENDED || pc.partyStopped,
                refused = id != null && c.queue.refusedHere == id && p.playbackState == Player.STATE_IDLE,
            )
        }
        // A new speed goes in where the sound is made and is heard once what's buffered has played (measured on emulators).
        override val lagMs get() = 400L
        override val canNudge get() = c.player.speedPlays
        override val rough get() = c.castingNow
        override val live get() = c.player.currentSong.value?.isLive == true
        override val ready get() = c.player.partySpeed != null
        override fun speed(x: Double) { if (c.player.partySpeed != null) c.player.partySpeed = x.toFloat() }
        override val held get() = c.player.heldForVoice
        override fun load(songs: List<Song>, positionMs: Double?, play: Boolean) {
            c.queue.refusedHere = null
            val title = if (_state.value is TogetherState.ByLink) tr(R.string.party_link_title) else tr(R.string.listening_with, hostName)
            if (!mayTakeQueue(title)) return
            c.player.follow(songs, positionMs?.let { (it + outputDelay()).toLong().coerceAtLeast(0) }, title, play)
        }
        override fun go(positionMs: Double?) {
            positionMs?.let { c.player.seekTo((it + outputDelay()).toLong().coerceAtLeast(0)) }
            if (!c.player.playWhenReady || c.player.player?.playbackState == Player.STATE_IDLE) c.player.setPlaying(true)
        }
        override fun next(positionMs: Double) = c.player.partyNext((positionMs + outputDelay()).toLong().coerceAtLeast(0))
        override fun stopAtEnd(on: Boolean) { c.player.partyStops = on }
        override fun hold(positionMs: Double?) {
            c.player.setPlaying(false)
            positionMs?.let { c.player.seekTo((it + outputDelay()).toLong().coerceAtLeast(0)) }
        }
        override fun upcoming(songs: List<Song>) = lineUp(songs, hostName)
    }
    private val hostName: String get() = (_state.value as? TogetherState.Guest)?.hostName.orEmpty()

    /** This phone's music is the session's: it hosts, or plays along (not a guest who only adds songs, or went their own way). */
    val playsAlong: Boolean get() = along(_state.value)
    private fun along(s: TogetherState) = s is TogetherState.Hosting || s is TogetherState.Guest && s.listenHere && s.inSync || s is TogetherState.ByLink && s.along

    init {
        // In a session the music plays at 1× (moved by 1% at most), with no blends and no silence skipped; what the
        // listener picked is only not used, and back as soon as it ends ([PlaybackService.partySpeed]).
        scope.launch(Dispatchers.Main) {
            _state.map(::along).distinctUntilChanged().collect { on -> c.player.partySpeed = if (on) 1f else null }
        }
    }

    /** While a session lasts: another output, or its delay moved, and where this phone is has to be worked out afresh. */
    private suspend fun watchOutput(changed: () -> Unit) {
        combine(c.headphoneEq.output, c.settings.flow) { o, s -> o?.key to (o?.let { s.behavior.partyDelays[it.key] } ?: 0) }
            .distinctUntilChanged().drop(1).collect { changed() }
    }

    // ------------------------------------------------------------ Hosting

    /** Tests listen on this computer only. */
    @androidx.annotation.VisibleForTesting
    internal var openServer: (Int) -> ServerSocket = { port -> ServerSocket(port) }

    /** Tests of the page: a session as it would look. */
    @androidx.annotation.VisibleForTesting
    internal fun showForTest(state: TogetherState, news: String? = null) { _lastNews.value = news; _state.value = state }

    /**
     * The one session there is: [Hosted] here, or [Visiting] someone's; null: none. Whoever wants one takes this place first,
     * under [guard], and everything a session does later asks whether the place is still its own. So what is still under way
     * when a session ends (a connection being made, a guest coming in) can't bring it back, or touch the one after it.
     */
    private sealed interface Session
    private val guard = Any()
    private var session: Session? = null

    private fun take(s: Session): Boolean = synchronized(guard) { (session == null).also { if (it) { session = s; _lastNews.value = null } } }
    private fun holds(s: Session): Boolean = synchronized(guard) { session === s }
    private fun show(s: Session, state: () -> TogetherState) = synchronized(guard) { if (session === s) _state.value = state() }
    /** [s] is over; false when it was already. */
    private fun release(s: Session): Boolean = synchronized(guard) {
        (session === s).also { if (it) { session = null; _state.value = TogetherState.Idle } }
    }

    /** Guests may play, pause and skip here; stays as set for the next session. */
    @Volatile private var guestsControl = false

    private inner class Hosted : Session, PartyRoom.Host {
        val jobs = SupervisorJob(scope.coroutineContext[Job])
        @Volatile var room: PartyRoom? = null
        /** Who added which song, oldest first (main thread). */
        val addedBy = LinkedHashMap<String, String>()
        private var registration: NsdManager.RegistrationListener? = null
        private var over = false

        fun update(change: (TogetherState.Hosting) -> TogetherState.Hosting) {
            synchronized(guard) {
                val h = _state.value as? TogetherState.Hosting
                if (h != null && session === this@Hosted) _state.value = change(h)
            }
        }

        override fun guests(names: List<String>) = update { it.copy(guests = names) }
        override fun code(code: String, refusedMs: Long) = update { it.copy(code = code, newGuestsFrom = System.currentTimeMillis() + refusedMs) }
        override fun news(text: String) { if (holds(this)) _events.tryEmit(text) }
        override val guestsControl get() = this@Together.guestsControl

        override fun add(by: String, song: Song, next: Boolean) {
            scope.launch(Dispatchers.Main) {
                if (!holds(this@Hosted)) return@launch
                // (One that's playing or coming up already stays whose it was.)
                if (!queued(song.id)) isBy(song, by)
                if (next) c.player.playNext(song) else c.player.addToQueue(song)
            }
        }

        /** Whether [id] is playing or still to come (main thread). */
        fun queued(id: String): Boolean {
            val queue = c.player.queue.value
            return playingNow()?.id == id || c.player.upNext.value.any { queue.getOrNull(it)?.song?.id == id }
        }

        private fun isBy(song: Song, by: String) {
            addedBy.remove(song.id)
            addedBy[song.id] = by
            while (addedBy.size > KEPT_ADDS) addedBy.remove(addedBy.keys.first())
            val now = addedBy.toMap()
            update { it.copy(addedBy = now) }
        }

        // ---- "Let guests suggest songs from a browser"

        /** What the listener wants, and the page there is (both under [jobs]). */
        private var wantsWeb = false
        @Volatile var web: PartyWeb? = null

        /** Opens or closes the page, off the main thread. */
        fun setWeb(on: Boolean) {
            synchronized(jobs) { wantsWeb = on && !over }
            scope.launch {
                synchronized(jobs) {
                    val want = wantsWeb && !over
                    if (want == (web != null)) return@launch
                    if (!want) { endWeb(); return@launch }
                    val w = PartyWeb(webHost, ::webFile, webPort, webAllows)
                    web = w
                    if (!w.start()) { web = null; wantsWeb = false; news(tr(R.string.couldn_t_start_try_switching_it)) }
                }
            }
        }

        private fun endWeb() {
            val w = web ?: return
            web = null
            w.close()
            update { it.copy(web = null) }
        }

        private val webHost = object : PartyWeb.Host {
            override fun playing() = runBlocking(Dispatchers.Main) { snapshot(this@Hosted) }
            override suspend fun search(query: String) = searchSongs(query)
            override fun mayPlay(song: Song) = com.prism.music.data.ExplicitFilter.plays(c.settings.current.behavior.explicitContent, song)
            override fun queued(songId: String) = runBlocking(Dispatchers.Main) { this@Hosted.queued(songId) }
            override suspend fun add(by: String, song: Song): PartyWeb.Added = withContext(Dispatchers.Main) {
                when {
                    // (The page switched off while this was on its way: too late.)
                    !holds(this@Hosted) || web == null || !mayPlay(song) -> PartyWeb.Added.NO
                    this@Hosted.queued(song.id) -> PartyWeb.Added.THERE
                    else -> {
                        isBy(song, by)
                        c.player.addToQueue(song)
                        PartyWeb.Added.YES
                    }
                }
            }.also { if (it == PartyWeb.Added.YES) room?.added(by, song) }
            override fun names() = listOf(myName) + room?.party?.here()?.map { it.name }.orEmpty()
            override fun address() = localAddress()
            override fun language(): String = app.resources.configuration.locales[0].toLanguageTag()
            // (Whether this page is still the one is asked where [endWeb]'s change is made too: the last word is that it's gone.)
            override fun changed(view: PartyWebView) = update { if (web?.invite == view.invite) it.copy(web = view) else it }
        }

        override fun control(m: Msg.Control) {
            scope.launch(Dispatchers.Main) {
                if (!holds(this@Hosted)) return@launch
                val pc = c.player
                when (m.action) {
                    "play" -> pc.setPlaying(true)
                    "pause" -> pc.setPlaying(false)
                    "next" -> pc.next()
                    "previous" -> pc.previous()
                    "seek" -> {
                        val song = pc.currentSong.value ?: return@launch
                        val length = pc.player?.duration?.takeIf { it > 0 } ?: (song.durationSec * 1000L)
                        if (!song.isLive) pc.seekTo(m.positionMs.coerceIn(0, length))
                    }
                }
            }
        }

        fun register(port: Int) = synchronized(jobs) { if (!over) registration = advertise(port) }

        fun close() {
            synchronized(jobs) { over = true; endWeb(); registration?.let { l -> runCatching { nsd?.unregisterService(l) } }; registration = null }
            room?.close(tr(R.string.ended_the_session, myName))
            jobs.cancel()
        }
    }

    fun host() {
        val h = Hosted()
        if (!take(h)) return
        stopDiscovery()
        scope.launch {
            val ss = runCatching { openServer(PORT) }.getOrNull() ?: runCatching { openServer(0) }.getOrNull()
            if (ss == null) { if (release(h)) _events.tryEmit(tr(R.string.couldn_t_start_a_session_on)); return@launch }
            val party = PartyHosting(scope, Dispatchers.Main, nowNs, player, { snapshot(h) }, { myName }) { list -> h.update { it.copy(people = list) } }
            val room = PartyRoom(party, ss, MAX_GUESTS, { Lan.isLocal(it) || Lan.sameNetwork(it, Lan.ownNetworks()) }, nowNs, h)
            h.room = room
            show(h) { TogetherState.Hosting(room.door.code, localAddress(), room.port, emptyList(), guestsControl) }
            // (Left again meanwhile.)
            if (!holds(h)) { h.close(); return@launch }
            room.open()
            h.register(room.port)
            val life = CoroutineScope(Dispatchers.IO + h.jobs)
            life.launch { watchPlayer(party) }
            life.launch { watchOutput { party.outputChanged() } }
            life.launch { party.run() }
        }
    }

    fun setGuestsControl(on: Boolean) {
        guestsControl = on
        val h = synchronized(guard) { session as? Hosted } ?: return
        h.update { it.copy(guestsControl = on) }
        h.room?.party?.changed()
    }

    /** Host: guests without Prism may suggest songs from a browser on this Wi-Fi ([PartyWeb]); off again with every new session. */
    fun setWebGuests(on: Boolean) { synchronized(guard) { session as? Hosted }?.setWeb(on) }

    private val web: PartyWeb? get() = synchronized(guard) { session as? Hosted }?.web

    /** Host: what they suggest goes in the queue without asking. */
    fun setWebAuto(on: Boolean) { web?.let { w -> scope.launch { w.auto = on } } }

    /** Host: yes or no to the suggestion [id]. */
    fun answerSuggestion(id: Long, yes: Boolean) { web?.let { w -> scope.launch { if (yes) w.approve(id) else w.decline(id) } } }

    /** The host's own search, as the web remote asks it (but a guest's words never bring the host's account in). */
    private suspend fun searchSongs(query: String): List<Song>? = searchForTest?.invoke(query) ?: runCatching {
        c.ytm.search(query, SearchFilter.SONGS, others = true).items.filterIsInstance<SongItem>().map { it.song }
    }.getOrNull()

    private fun webFile(name: String): ByteArray? = runCatching {
        if (name == "outfit.ttf") app.resources.openRawResource(R.font.outfit).use { it.readBytes() }
        else app.assets.open(PartyWeb.assetPath(name)).use { it.readBytes() }
    }.getOrNull()

    /** Tests: songs in place of YouTube Music's, the port, and who may connect. */
    @androidx.annotation.VisibleForTesting internal var searchForTest: ((String) -> List<Song>?)? = null
    @androidx.annotation.VisibleForTesting internal var webPort = PartyWeb.PORT
    @androidx.annotation.VisibleForTesting internal var webAllows: (java.net.InetAddress) -> Boolean = Lan::isLocal

    /** Has [h] look at the player as soon as something happens there (it looks by itself only now and then). */
    private suspend fun watchPlayer(h: PartyHosting) = coroutineScope {
        val pc = c.player
        launch { merge(pc.currentSong.map { 0 }, pc.isPlaying.map { 1 }, pc.jumps.map { 2 }, pc.buffering.map { 3 }).collect { h.touch() } }
        launch { merge(pc.currentSong.map { 0 }, pc.queue.map { 1 }, pc.upNext.map { 2 }).collect { h.changed() } }
    }

    /** The song playing here (main thread). */
    private fun playingNow(): Song? = c.player.queue.value.getOrNull(c.player.currentIndex.value)?.song ?: c.player.currentSong.value

    /** What's playing here and what comes next, as far as guests are told (main thread). */
    private fun snapshot(h: Hosted): Msg.State {
        val pc = c.player
        val queue = pc.queue.value
        val upcoming = pc.upNext.value.asSequence().mapNotNull { queue.getOrNull(it)?.song }.take(24).toList()
        val songs = listOfNotNull(playingNow()) + upcoming
        return Msg.State(
            songs = songs,
            positionMs = pc.position,
            playing = pc.playWhenReady,
            buffering = pc.buffering.value,
            sentAt = SystemClock.elapsedRealtime(),
            title = c.queue.source.value.title,
            guests = h.room?.party?.here()?.map { it.name }.orEmpty(),
            canControl = guestsControl,
            addedBy = songs.mapNotNull { s -> h.addedBy[s.id]?.let { s.id to it } }.toMap(),
        )
    }

    private fun advertise(port: Int): NsdManager.RegistrationListener? {
        val manager = nsd ?: return null
        val info = NsdServiceInfo().apply {
            serviceName = "$NAME_PREFIX$myName"
            serviceType = SERVICE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) { Log.w(TAG, "advertising failed: $error") }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        return listener.takeIf { runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }.isSuccess }
    }

    // ------------------------------------------------------------ Finding sessions

    private open class QuietDiscovery : NsdManager.DiscoveryListener {
        override fun onServiceFound(info: NsdServiceInfo) = Unit
        override fun onServiceLost(info: NsdServiceInfo) = Unit
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, error: Int) = Unit
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
    }

    private var discovery: NsdManager.DiscoveryListener? = null
    private val resolveLock = Mutex()

    /** Starts looking for sessions on this network ([nearby] fills in); stop with [stopDiscovery]. */
    fun startDiscovery() {
        val manager = nsd ?: return
        if (discovery != null) return
        _nearby.value = emptyList()
        val listener = object : QuietDiscovery() {
            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceType.contains(SERVICE_LABEL) && !(_state.value is TogetherState.Hosting && info.serviceName.endsWith(myName))) resolve(info)
            }
            // (These come on several threads at once, as do the sessions found.)
            override fun onServiceLost(info: NsdServiceInfo) { _nearby.update { all -> all.filterNot { it.key == info.serviceName } } }
            override fun onStartDiscoveryFailed(type: String, error: Int) { discovery = null }
        }
        discovery = listener
        runCatching { manager.discoverServices(SERVICE, NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure { discovery = null }
    }

    /** Tests: a scan as it would be under way. */
    @androidx.annotation.VisibleForTesting
    internal var scanningForTest: Boolean
        get() = discovery != null
        set(on) { discovery = if (on) QuietDiscovery() else null }

    fun stopDiscovery() {
        discovery?.let { l -> runCatching { nsd?.stopServiceDiscovery(l) } }
        discovery = null
    }

    /** Android resolves one service at a time, so they queue up here. */
    private fun resolve(info: NsdServiceInfo) {
        val manager = nsd ?: return
        scope.launch {
            resolveLock.withLock {
                val resolved = withTimeoutOrNull(6_000) {
                    suspendCancellableCoroutine<NsdServiceInfo?> { cont ->
                        runCatching {
                            @Suppress("DEPRECATION")
                            manager.resolveService(info, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(i: NsdServiceInfo, error: Int) { if (cont.isActive) cont.resume(null) }
                                override fun onServiceResolved(i: NsdServiceInfo) { if (cont.isActive) cont.resume(i) }
                            })
                        }.onFailure { if (cont.isActive) cont.resume(null) }
                    }
                } ?: return@withLock
                val host = addressOf(resolved) ?: return@withLock
                val found = NearbySession(resolved.serviceName.removePrefix(NAME_PREFIX), host, resolved.port, resolved.serviceName)
                _nearby.update { all -> all.filterNot { it.key == found.key } + found }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun addressOf(i: NsdServiceInfo): String? {
        val all = if (Build.VERSION.SDK_INT >= 34) i.hostAddresses else listOfNotNull(i.host)
        return (all.firstOrNull { it is Inet4Address } ?: all.firstOrNull())?.hostAddress
    }

    // ------------------------------------------------------------ Joining

    /** Play along on this phone, or only add songs to the host's queue; stays as set for the next session. */
    @Volatile private var listenHere = true
    /** How long this phone takes to start, seek and load, learned in every session since Prism started. */
    private val leads = PartyGuest.Leads()
    private val device = java.util.UUID.randomUUID().toString()

    private inner class Visiting : Session, PartyVisit.Side {
        val visit = PartyVisit(scope, Dispatchers.Main, nowNs, player, leads, device, { myName }, ::dial, RETRY_MS, listenHere, { Older() }, this)
        override fun changed(v: PartyVisit.View) = show(this) {
            c.queue.followingHost = v.listenHere && v.inSync
            TogetherState.Guest(v.hostName, v.now, v.listenHere, v.inSync, v.step, v.note, v.people, v.you, v.older)
        }
        override fun over(news: String, byHost: Boolean) {
            if (!release(this)) return
            c.queue.followingHost = false
            _lastNews.value = news
            _events.tryEmit(news)
            // (A host that is only gone: what plays goes on, and the page offers their own queue, [bringQueueBack].)
            if (byHost) giveQueueBack(evenNone = false) else offerQueueBack()
        }
        override fun news(text: String) { if (holds(this)) _events.tryEmit(text) }
    }
    /** The host was gone for good, and its songs still have the place of the listener's own queue ([QueueState.partyHolds]): it is offered. */
    val ownWaits: StateFlow<Boolean> get() = _ownWaits
    private val _ownWaits = MutableStateFlow(false)

    /** That one comes back, paused. */
    fun bringQueueBack() { if (synchronized(guard) { session == null }) giveQueueBack(evenNone = false) }

    /** How the last session ended when it ended by itself, for the page; null once another starts. */
    val lastNews: StateFlow<String?> get() = _lastNews
    private val _lastNews = MutableStateFlow<String?>(null)

    /** What comes next is the host's. (Both had the same song on already: nothing was loaded, and the queue may still be the listener's.) */
    private fun lineUp(songs: List<Song>, hostName: String) {
        val holds = c.queue.partyHolds
        if (!mayTakeQueue(tr(R.string.listening_with, hostName), load = false)) return
        if (!holds) c.queue.partySource?.let { c.queue.source.value = it }
        c.player.replaceUpcoming(songs)
    }

    /** Songs of the session are about to come: in someone else's, the listener's own queue is saved first. False: it is over, so they may not. */
    private fun mayTakeQueue(title: String, load: Boolean = true): Boolean {
        val s = synchronized(guard) { session }
        if (s is Linked) return true
        if (s !is Visiting) return false
        if (c.queue.partyHolds && !load) return true
        saveOwnQueue()
        return synchronized(guard) { (session === s).also { if (it) c.queue.partySource = com.prism.music.playback.QueueSource(com.prism.music.playback.QueueKind.OTHER, title) } }
    }

    private val visiting: PartyVisit? get() = synchronized(guard) { session as? Visiting }?.visit

    private fun dial(host: String, port: Int): Socket? =
        runCatching { Socket().apply { connect(InetSocketAddress(host, port), 5_000); tcpNoDelay = true } }.getOrNull()

    /** Joins the session at [host]:[port] with its [code]. Returns why not, or null once in (or when left meanwhile). */
    suspend fun join(host: String, port: Int, code: String, label: String): String? = withContext(Dispatchers.IO) {
        val v = Visiting()
        if (!take(v)) return@withContext tr(R.string.leave_this_session_first)
        show(v) { TogetherState.Joining(label) }
        // (Another session may still be giving the queue back.)
        ending?.join()
        val why = v.visit.enter(host, port, code, label)
        if (why != null) {
            v.visit.leave()
            // Said on the page too (the screen that asked left it while joining), unless another session took over.
            synchronized(guard) { if (release(v)) _lastNews.value = why }
            return@withContext why
        }
        // (Left meanwhile: a scan started since is someone else's.)
        if (!holds(v)) return@withContext null
        stopDiscovery()
        v.visit.life.launch { watchOutput { v.visit.outputChanged() } }
        null
    }

    /** Guest: play along on this phone, or only add songs to the host's queue. */
    fun setListenHere(on: Boolean) {
        listenHere = on
        if (on) c.queue.refusedHere = null
        visiting?.listenHere(on)
    }

    /** Guest: back in step with the host. */
    fun resync() {
        val v = visiting ?: return
        c.queue.refusedHere = null
        v.resync()
    }

    /** Guest: put [song] in the host's queue. */
    fun suggest(song: Song, next: Boolean) { visiting?.say(Msg.Add(song, next)) }

    /** Guest, when the host allows it: play, pause, next, previous or seek on the host. */
    fun control(action: String, positionMs: Long = 0) { visiting?.say(Msg.Control(action, positionMs)) }

    /** Prism was swiped away with nothing playing on: a session this phone hosts is over (its ports close), one it's a guest of isn't touched. */
    fun endHosting() {
        val hosted = synchronized(guard) { (session as? Hosted)?.also { session = null; _state.value = TogetherState.Idle } }
        hosted?.close()
    }

    /** Ends hosting, or leaves the session (also one that's only starting). */
    fun leave() {
        val s = synchronized(guard) { session.also { session = null; _state.value = TogetherState.Idle } }
        when (s) {
            is Hosted -> s.close()
            is Visiting -> { s.visit.leave(); c.queue.followingHost = false; giveQueueBack(evenNone = false) }
            is Linked -> { s.party.leave(); s.end() }
            null -> {}
        }
    }

    // ------------------------------------------------------------ The listener's own queue meanwhile

    /** What the listener's queue, saved as a party's or a host's songs came, was started from. */
    private var ownSource: com.prism.music.playback.QueueSource? = null
    /** The last session giving the queue back: a new one waits for that. */
    @Volatile private var ending: Job? = null

    /** A party's or a host's songs are about to take the queue's place: the listener's is saved (main thread). */
    private fun saveOwnQueue() {
        // (Loaded again after a stall: the queue is the party's already.)
        if (c.queue.partyHolds) return
        ownSource = c.queue.source.value.takeIf { c.player.player != null }
        c.player.saveLineUp()
    }

    private fun savedQueue(): String? = runCatching { java.io.File(app.filesDir, "queue.json").readText() }.getOrNull()

    /** One after the other: a second one finds the first done, never a newer session's songs. */
    private fun afterSession(work: suspend () -> Unit) = synchronized(guard) {
        val before = ending
        ending = scope.launch(Dispatchers.Main) { before?.join(); work() }
    }

    /** The host is only gone: what plays goes on. With a queue of their own waiting, the page offers it; else what plays is theirs now. */
    private fun offerQueueBack() {
        if (c.queue.partySource == null) return
        afterSession {
            val any = c.queue.partyHolds && withContext(Dispatchers.IO) { c.player.hasSongs(savedQueue()) }
            if (any) _ownWaits.value = true else c.queue.partySource = null
        }
    }

    /**
     * The listener's own queue comes back, paused, unless they have put on something else since. [evenNone]: also when they
     * had none, so the party's songs go; else those stay, and play on.
     */
    private fun giveQueueBack(evenNone: Boolean, first: () -> Unit = {}) {
        c.queue.refusedHere = null
        // (None of a host's songs ever came: nothing to give back, or to wait for.)
        if (!evenNone && c.queue.partySource == null) return
        afterSession {
            _ownWaits.value = false
            val held = c.queue.partySource != null
            if (evenNone && c.queue.partyHolds) c.player.setPlaying(false)
            val text = withContext(Dispatchers.IO) { first(); if (held) savedQueue() else null }
            if (!held) return@afterSession
            val any = evenNone || c.player.hasSongs(text)
            val back = kotlinx.coroutines.CompletableDeferred<Unit>()
            c.player.afterPending { if (any && c.queue.partyHolds) c.player.bringBack(text, ownSource); c.queue.partySource = null; back.complete(Unit) }
            // (The player may still be coming up: a party joined next must find the listener's queue there again, or its
            // songs would be saved as theirs.)
            withTimeoutOrNull(10_000) { back.await() }
        }
    }

    // ------------------------------------------------------------ A party by link

    /** Songs a link is being made of ("Party by link", from the queue or a playlist's menu); null: none is. */
    val making = MutableStateFlow<List<Song>?>(null)
    /** A party link that was opened, to be answered (its plan is null when it can't be read). */
    val opened = MutableStateFlow<PartyLink.Found?>(null)

    /** The time parties go by. */
    fun partyNow(): Long = clockForTest?.invoke() ?: c.networkTime.now()
    @androidx.annotation.VisibleForTesting internal var clockForTest: (() -> Long)? = null
    @androidx.annotation.VisibleForTesting internal var detailsForTest: ((List<String>) -> List<Song>?)? = null

    private val kept = PartyByLink.Kept(app.noBackupFilesDir)
    private suspend fun detailsOf(ids: List<String>): List<Song>? = detailsForTest?.invoke(ids) ?: runCatching { c.ytm.queue(ids) }.getOrNull()

    private inner class Linked(plan: PartyPlan, left: Boolean) : Session, PartyByLink.Side {
        val party = PartyByLink(plan, scope, Dispatchers.Main, ::partyNow, nowNs, player, leads, ::detailsOf, left, this)

        override fun changed(v: PartyByLink.View) = show(this) {
            c.queue.followingHost = v.along
            TogetherState.ByLink(v.plan, v.pace, v.index, v.songs, v.along)
        }
        // (The player may still be coming up: nothing else can have been put on.)
        override val holds get() = c.queue.partyHolds || c.player.player == null
        override fun loading() {
            saveOwnQueue()
            c.queue.partySource = com.prism.music.playback.QueueSource(com.prism.music.playback.QueueKind.OTHER, tr(R.string.party_link_title))
        }
        override fun over() { if (release(this)) { end(); _events.tryEmit(tr(R.string.party_link_over)) } }

        /** Its place is given up: the listener's own queue comes back, paused, unless they have put on something else since. */
        fun end() {
            c.queue.followingHost = false
            giveQueueBack(evenNone = true) { kept.clear() }
        }
    }

    /**
     * Joins the party [plan]: it plays where the clock says, or waits for its start. Whatever session there was is left (who
     * asks says so first).
     */
    fun joinByLink(plan: PartyPlan) {
        leave()
        val l = Linked(plan, left = false)
        if (!take(l)) return
        stopDiscovery()
        show(l) { TogetherState.ByLink(plan, PlanPace.WAITING, 0, emptyList(), along = false) }
        scope.launch { ending?.join(); if (holds(l)) { kept.keep(plan); l.party.start() } }
    }

    private val linked: PartyByLink? get() = synchronized(guard) { session as? Linked }?.party

    /** At a party by link: back to where everyone is. */
    fun catchUp() { c.queue.refusedHere = null; linked?.catchUp() }
    /** Its page is open. */
    fun lookAtParty() { linked?.touch() }

    /** A party that is over: its songs, from the first. */
    fun playSongsOf(plan: PartyPlan) {
        scope.launch {
            val songs = PartyByLink.named(plan, detailsOf(plan.songs.map { it.id }.distinct()).orEmpty())
            withContext(Dispatchers.Main) { c.player.playQueue(songs, 0, com.prism.music.playback.QueueSource(com.prism.music.playback.QueueKind.PLAYLIST, tr(R.string.party_link_title))) }
        }
    }

    /** Prism was closed at a party and is open again: its wait goes on; one that is under way waits for a tap. */
    fun resumeParty() {
        scope.launch {
            ending?.join()
            val now = partyNow()
            val plan = kept.party(now) ?: return@launch
            val l = Linked(plan, left = plan.where(now) !is PartyWhere.Waiting)
            // (One that ended meanwhile ends here.)
            if (take(l)) l.party.start()
        }
    }

    // ------------------------------------------------------------ Following a host on Prism 1.9.0 or older (version 1)

    private inner class Older : PartyOlder {
        private var appliedSong: String? = null
        private var appliedNext: List<String> = emptyList()
        private var appliedPlaying = false
        private var appliedAt = 0L
        private var lastSeekAt = 0L

        /** (Not within 2 s of what was last done here.) */
        override fun strayed(): Boolean {
            if (appliedSong == null || SystemClock.elapsedRealtime() - appliedAt <= 2_000) return false
            val p = c.player.player ?: return false
            val cur = c.player.currentSong.value?.id
            val songOk = cur == appliedSong || cur in appliedNext
            val playOk = p.playWhenReady == appliedPlaying || p.playbackState == Player.STATE_ENDED || p.playbackState == Player.STATE_IDLE
            return !(songOk && playOk)
        }

        override fun follow(s: Msg.State, positionMs: Long, hostName: String) {
            val pc = c.player
            val target = s.songs.firstOrNull() ?: return
            val now = SystemClock.elapsedRealtime()
            val p = pc.player
            if (p == null || pc.currentSong.value?.id != target.id) {
                val title = tr(R.string.listening_with, hostName)
                if (!mayTakeQueue(title)) return
                pc.follow(s.songs, positionMs.takeUnless { target.isLive }, title, s.playing)
                lastSeekAt = now
                appliedAt = now
            } else {
                lineUp(s.songs.drop(1), hostName)
                if (p.playWhenReady != s.playing) { pc.setPlaying(s.playing); appliedAt = now }
                val drift = p.currentPosition - positionMs
                val tolerance = if (s.playing) 650 else 1_500
                if (!target.isLive && p.playbackState == Player.STATE_READY && now - lastSeekAt > 2_500 && abs(drift) > tolerance) {
                    // A little ahead, since the seek itself takes a moment to come back.
                    pc.seekTo(positionMs + if (s.playing) 180 else 0)
                    lastSeekAt = now
                    appliedAt = now
                }
            }
            appliedSong = target.id
            appliedNext = s.songs.drop(1).take(2).map { it.id }
            appliedPlaying = s.playing
        }
    }

    // ------------------------------------------------------------ Network

    /** This phone's address on the local network (Wi-Fi or its own hotspot), for joining by hand. */
    private fun localAddress(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { i -> listOf("wlan", "swlan", "ap", "eth").indexOfFirst { i.name.startsWith(it) }.let { if (it < 0) 9 else it } }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    }.getOrNull()

    companion object {
        private const val TAG = "PrismTogether"
        const val PORT = 47312
        /** More would be a crowd, not a room (each is a connection this phone keeps up). */
        const val MAX_GUESTS = 32
        private const val RETRY_MS = 1_500L
        private const val SERVICE_LABEL = "_prismlisten"
        private const val SERVICE = "$SERVICE_LABEL._tcp"
        private const val NAME_PREFIX = "Prism · "
    }
}
