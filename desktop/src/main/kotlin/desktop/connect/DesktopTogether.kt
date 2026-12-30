package desktop.connect

import com.prism.music.R
import com.prism.music.connect.ClosingServerSocket
import com.prism.music.connect.DesktopBind
import com.prism.music.connect.Lan
import com.prism.music.data.model.Song
import com.prism.music.playback.together.ClockSync
import com.prism.music.playback.together.Link
import com.prism.music.playback.together.Msg
import com.prism.music.playback.together.PartyByLink
import com.prism.music.playback.together.PartyDoor
import com.prism.music.playback.together.PartyFollowing
import com.prism.music.playback.together.PartyGuest
import com.prism.music.playback.together.PartyHosting
import com.prism.music.playback.together.PartyLink
import com.prism.music.playback.together.PartyNote
import com.prism.music.playback.together.PartyOlder
import com.prism.music.playback.together.PartyPlan
import com.prism.music.playback.together.PartyRoom
import com.prism.music.playback.together.PartyStep
import com.prism.music.playback.together.PartyVisit
import com.prism.music.playback.together.PartyWeb
import com.prism.music.playback.together.PartyWebView
import com.prism.music.playback.together.PartyWhere
import com.prism.music.playback.together.PlanPace
import com.prism.music.tr
import desktop.player.PlayerController
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first

/** Where this computer is in a Listen Together session (the phone's TogetherState). */
sealed interface TogetherState {
    data object Idle : TogetherState
    /** This computer is the session: guests join with [code]; [address] is for joining by hand. */
    data class Hosting(val code: String, val address: String?, val port: Int, val guests: List<String>, val guestsControl: Boolean,
        /** Everyone here and how each keeps up, this computer first (since 1.9.1). */
        val people: List<Msg.Person> = emptyList(),
        /** Who added which song, by its id. */
        val addedBy: Map<String, String> = emptyMap(),
        /** Someone kept guessing the code: new guests are refused until this time (wall clock, ms); 0: they aren't. */
        val newGuestsFrom: Long = 0,
        /** "Let guests suggest songs from a browser" (1.9.1): null while it's off, as each session starts. */
        val web: PartyWebView? = null,
    ) : TogetherState
    data class Joining(val hostName: String) : TogetherState
    /**
     * In someone else's session; with [listenHere] the same music plays here, in step ([inSync] false: the listener went
     * their own way). [step] and [note] say how this computer keeps up, [people] everyone; with a host on Prism 1.9.0
     * ([older]) that isn't known.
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

/** A session found on the home network. */
data class NearbySession(val name: String, val host: String, val port: Int, val key: String)

/**
 * Listen Together on the computer (B41), over the phone's own protocol ([Msg], [Link], [ClockSync] and, since 1.9.1,
 * [PartyHosting] and [PartyFollowing] are the phone's shared files): a computer hosts a session phones and other computers
 * join with its four-digit code, or joins a phone's. Everyone is kept in step by playback speed (protocol 2); with a
 * Prism 1.9.0 or older on the other side it goes as it did there (version 1).
 *
 * The session listens on the home network card only and takes guests from the home network only, at most [MAX_GUESTS]. What a
 * stranger there may do, and what guessing the code costs, is in [PartyRoom] and [PartyDoor], the phone's too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DesktopTogether(
    private val player: PlayerController,
    /** How this computer introduces itself (the account's first name, or the computer's name). */
    private val myName: () -> String,
    private val sourceTitle: () -> String = { "" },
    private val home: () -> NetworkCard.Home? = { NetworkCard.home() },
    private val finder: () -> ServiceFinder? = { null },
    /** Connections from this computer itself: only tests take them. */
    private val allowLoopback: Boolean = false,
    private val port: Int = PORT,
    private val openServer: (InetAddress, Int) -> ServerSocket = { at, p -> ClosingServerSocket(p, 50, at) },
    private val wrongDelayMs: Long = 700,
    private val retryMs: Long = 1_500,
    /** The sound device Windows plays to now, by its key and name, as last read (never waits); null: unknown. */
    val output: () -> Pair<String, String>? = { null },
    /** "Bluetooth delay" of each sound device, by its key (`party_delays`), in ms. */
    private val delays: () -> Map<String, Int> = { emptyMap() },
    /** Songs for a guest's search from a browser (YouTube Music's songs); null when it didn't answer. */
    private val searchSongs: suspend (String) -> List<Song>? = { null },
    /** Whether the explicit filter lets a song play. */
    private val mayPlay: (Song) -> Boolean = { true },
    private val webPort: Int = PartyWeb.PORT,
    /** The time parties by link go by, and a clock nobody sets, in ns. */
    private val partyClock: () -> Long = System::currentTimeMillis,
    /** What YouTube says of these songs, those it knows; null when it didn't answer. */
    private val songDetails: suspend (List<String>) -> List<Song>? = { null },
    /** Where the party by link this computer is at outlasts Prism being closed; null: it doesn't. */
    keptIn: java.io.File? = null,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Following the host happens here, one step at a time. */
    private val steer = Dispatchers.IO.limitedParallelism(1)
    private val _state = MutableStateFlow<TogetherState>(TogetherState.Idle)
    val state: StateFlow<TogetherState> = _state.asStateFlow()
    private val _nearby = MutableStateFlow<List<NearbySession>>(emptyList())
    val nearby: StateFlow<List<NearbySession>> = _nearby.asStateFlow()
    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** One-off news ("Sam joined", "Alex added Espresso"). */
    val events = _events.asSharedFlow()
    /** Said where the sessions' news is. */
    fun say(text: String) { _events.tryEmit(text) }

    private val nowNs: () -> Long = System::nanoTime
    private fun now(): Long = nowNs() / 1_000_000

    // ------------------------------------------------------------ This computer's player in a session

    /** The player as the party steers it ([steer]). */
    private val playerHere = PartyPlayerHere(player, { output()?.first?.let { delays()[it] } ?: 0 }, ::delayMoved, nowNs, ::mayTakeQueue)

    private fun delayMoved() {
        when (val s = synchronized(guard) { session }) {
            is Hosted -> s.room.party.outputChanged()
            is Visiting -> s.visit.outputChanged()
            // (To a second or two is near enough there.)
            is Linked, null -> {}
        }
    }

    private enum class Along { NO, LEADING, FOLLOWING }
    private var along = Along.NO

    /**
     * [state] from here on (under [guard]). In a session the music plays at 1×, moved by 1% at most, with no blends and no
     * silence skipped; the listener's settings are only not used, and back as soon as it ends ([PlayerController.setParty]).
     */
    private fun show(state: TogetherState) {
        _state.value = state
        val a = when {
            state is TogetherState.Hosting -> Along.LEADING
            state is TogetherState.Guest && state.listenHere && state.inSync -> Along.FOLLOWING
            state is TogetherState.ByLink && state.along -> Along.FOLLOWING
            else -> Along.NO
        }
        if (a == along) return
        along = a
        player.setParty(a != Along.NO, following = a == Along.FOLLOWING)
        playerHere.following = a == Along.FOLLOWING
        playerHere.ready = a != Along.NO
    }

    // ------------------------------------------------------------ Hosting

    /**
     * The one session there is: [Hosted] here, [Visiting] someone's, or [Linked] (a party by link); null: none. Whoever wants one takes this place first,
     * under [guard], and everything a session does later asks whether the place is still its own. So what is still under way
     * when a session ends (a connection being made, a guest coming in) can't bring it back, or touch the one after it.
     */
    private sealed interface Session
    private val guard = Any()
    private var session: Session? = null

    private fun take(s: Session, state: TogetherState): Boolean =
        synchronized(guard) { (session == null).also { if (it) { session = s; _lastNews.value = null; show(state) } } }
    private fun holds(s: Session): Boolean = synchronized(guard) { session === s }
    /** [s] is over; false when it was already. */
    private fun release(s: Session): Boolean = synchronized(guard) {
        (session === s).also { if (it) { session = null; show(TogetherState.Idle) } }
    }

    /** Guests may play, pause and skip here; stays as set for the next session. */
    @Volatile private var guestsControl = false

    private inner class Hosted(server: ServerSocket, private val home: NetworkCard.Home) : Session, PartyRoom.Host {
        /** Who added which song, oldest first (under its own lock). */
        private val addedBy = LinkedHashMap<String, String>()
        private val jobs = SupervisorJob(scope.coroutineContext[Job])
        val party = PartyHosting(scope, steer, nowNs, playerHere, { snapshot(this) }, myName) { list -> update { it.copy(people = list) } }
        val room = PartyRoom(party, server, MAX_GUESTS, { DesktopHandoff.admits(it, home.networks, allowLoopback) }, nowNs, this, wrongDelayMs)
        private var ad: Closeable? = null
        private var adFinder: ServiceFinder? = null
        private var over = false
        val names: List<String> get() = party.here().map { it.name }
        fun addedOf(songs: List<Song>) = synchronized(addedBy) { songs.mapNotNull { s -> addedBy[s.id]?.let { s.id to it } }.toMap() }

        fun open() {
            synchronized(jobs) {
                if (over) return
                adFinder = runCatching { finder() }.getOrNull()
                ad = runCatching { adFinder?.advertise(SERVICE, NAME_PREFIX + myName().take(40), room.port, emptyMap()) }.getOrNull()
            }
            room.open()
            val life = CoroutineScope(Dispatchers.IO + jobs)
            life.launch { watchPlayer(party) }
            life.launch { party.run() }
        }

        fun update(change: (TogetherState.Hosting) -> TogetherState.Hosting) {
            synchronized(guard) {
                val h = _state.value as? TogetherState.Hosting
                if (h != null && session === this@Hosted) show(change(h))
            }
        }

        override fun guests(names: List<String>) = update { it.copy(guests = names) }
        override fun code(code: String, refusedMs: Long) = update { it.copy(code = code, newGuestsFrom = System.currentTimeMillis() + refusedMs) }
        override fun news(text: String) { if (holds(this)) _events.tryEmit(text) }
        override val guestsControl get() = this@DesktopTogether.guestsControl

        override fun add(by: String, song: Song, next: Boolean) {
            if (!holds(this)) return
            // (One that's playing or coming up already stays whose it was.)
            if (!queued(song.id)) isBy(song, by)
            if (next) player.playNext(listOf(song)) else player.addToQueue(listOf(song))
        }

        /** Whether [id] is playing or still to come. */
        fun queued(id: String): Boolean {
            val s = player.state.value
            return s.current?.id == id || s.coming.any { s.queue.getOrNull(it)?.id == id }
        }

        private fun isBy(song: Song, by: String) {
            val all = synchronized(addedBy) {
                addedBy.remove(song.id)
                addedBy[song.id] = by
                while (addedBy.size > KEPT_ADDS) addedBy.remove(addedBy.keys.first())
                addedBy.toMap()
            }
            update { it.copy(addedBy = all) }
        }

        // ---- "Let guests suggest songs from a browser"

        /** What the listener wants, and the page there is (both under [jobs]). */
        private var wantsWeb = false
        @Volatile var web: PartyWeb? = null

        /** Opens or closes the page, off the caller's thread. */
        fun setWeb(on: Boolean) {
            synchronized(jobs) { wantsWeb = on && !over }
            scope.launch {
                synchronized(jobs) {
                    val want = wantsWeb && !over
                    if (want == (web != null)) return@launch
                    if (!want) { endWeb(); return@launch }
                    // On the home network card, as the session itself.
                    DesktopBind.address = home.address
                    val w = PartyWeb(webHost, ::webFile, webPort, { DesktopHandoff.admits(it, home.networks, allowLoopback) }, wrongDelayMs = wrongDelayMs)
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

        private val adding = Any()
        private val webHost = object : PartyWeb.Host {
            override fun playing() = snapshot(this@Hosted)
            override suspend fun search(query: String) = runCatching { searchSongs(query) }.getOrNull()
            override fun mayPlay(song: Song) = this@DesktopTogether.mayPlay(song)
            override fun queued(songId: String) = this@Hosted.queued(songId)
            override suspend fun add(by: String, song: Song): PartyWeb.Added = synchronized(adding) {
                when {
                    // (The page switched off while this was on its way: too late.)
                    !holds(this@Hosted) || web == null || !mayPlay(song) -> PartyWeb.Added.NO
                    this@Hosted.queued(song.id) -> PartyWeb.Added.THERE
                    else -> { add(by, song, next = false); PartyWeb.Added.YES }
                }
            }.also { if (it == PartyWeb.Added.YES) room.added(by, song) }
            override fun names() = listOf(myName()) + names
            override fun address() = home.host
            override fun language(): String = com.prism.music.Strings.activeLocale().toLanguageTag()
            // (Whether this page is still the one is asked where [endWeb]'s change is made too: the last word is that it's gone.)
            override fun changed(view: PartyWebView) = update { if (web?.invite == view.invite) it.copy(web = view) else it }
        }

        override fun control(m: Msg.Control) {
            if (!holds(this)) return
            when (m.action) {
                "play" -> player.play()
                "pause" -> player.pause()
                "next" -> player.next()
                "previous" -> player.previous()
                "seek" -> {
                    val s = player.state.value
                    val song = s.current ?: return
                    if (!song.isLive) player.seekTo(m.positionMs.coerceIn(0, s.durationMs.takeIf { it > 0 } ?: (song.durationSec * 1000L)))
                }
            }
        }

        fun close(wait: Boolean) {
            synchronized(jobs) {
                over = true
                endWeb()
                runCatching { ad?.close() }
                ad = null
                runCatching { adFinder?.close() }
                adFinder = null
            }
            room.close(tr(R.string.ended_the_session, myName()), wait)
            jobs.cancel()
        }
    }

    /** Starts a session; false (with a message in [events]) when it can't listen on the home network. */
    fun host(): Boolean {
        if (synchronized(guard) { session != null }) return false
        val h = home()
        val ss = h?.let { runCatching { openServer(it.address, port) }.getOrNull() ?: runCatching { openServer(it.address, 0) }.getOrNull() }
        if (h == null || ss == null) { _events.tryEmit(tr(R.string.couldn_t_start_a_session_on)); return false }
        val s = Hosted(ss, h)
        // (Another one was started or joined meanwhile.)
        if (!take(s, TogetherState.Hosting(s.room.door.code, h.host, s.room.port, emptyList(), guestsControl))) { s.close(wait = false); return false }
        s.open()
        return true
    }

    fun setGuestsControl(on: Boolean) {
        guestsControl = on
        val h = synchronized(guard) { session as? Hosted } ?: return
        h.update { it.copy(guestsControl = on) }
        h.party.changed()
    }

    /** Host: guests without Prism may suggest songs from a browser on this network ([PartyWeb]); off again with every new session. */
    fun setWebGuests(on: Boolean) { synchronized(guard) { session as? Hosted }?.setWeb(on) }

    private val web: PartyWeb? get() = synchronized(guard) { session as? Hosted }?.web

    /** Host: what they suggest goes in the queue without asking. */
    fun setWebAuto(on: Boolean) { web?.let { w -> scope.launch { w.auto = on } } }

    /** Host: yes or no to the suggestion [id]. */
    fun answerSuggestion(id: Long, yes: Boolean) { web?.let { w -> scope.launch { if (yes) w.approve(id) else w.decline(id) } } }

    /** Has [h] look at the player as soon as something happens there (it looks by itself only now and then). */
    private suspend fun watchPlayer(h: PartyHosting) {
        var queueWas: Any? = null
        // (The player's list is the same one until a song changes: its ids aren't listed again at every state.)
        var songs: List<Song>? = null
        var ids = emptyList<String>()
        player.state.map { s ->
            if (s.queue !== songs) { songs = s.queue; ids = s.queue.map { it.id } }
            listOf(s.current?.id, s.playing, s.buffering, s.playKey) to listOf(s.index, s.order, ids)
        }
            .distinctUntilChanged().collect { (_, queue) -> if (queue != queueWas) { queueWas = queue; h.changed() } else h.touch() }
    }

    /** What's playing here, as guests see it: the song, then what plays next (Shuffle's order when it's on). */
    internal fun snapshot(): Msg.State = snapshot(synchronized(guard) { session as? Hosted })

    private fun snapshot(h: Hosted?): Msg.State {
        val s = player.state.value
        val current = s.current
        val upcoming = if (current == null) emptyList() else s.coming.take(24).map { s.queue[it] }
        val songs = listOfNotNull(current) + upcoming
        return Msg.State(
            songs = songs,
            positionMs = player.positionNow(),
            playing = s.playing,
            buffering = s.buffering,
            sentAt = now(),
            title = sourceTitle(),
            guests = h?.names.orEmpty(),
            canControl = guestsControl,
            addedBy = h?.addedOf(songs).orEmpty(),
        )
    }

    // ------------------------------------------------------------ Finding sessions

    /** Looks for sessions on the home network ([nearby] fills in) until the result is closed. */
    fun look(): Closeable {
        val f = runCatching { finder() }.getOrNull() ?: return Closeable {}
        _nearby.value = emptyList()
        val browse = runCatching {
            f.browse(SERVICE, { s ->
                val ownHost = (_state.value as? TogetherState.Hosting)?.address
                val host = s.hosts.firstOrNull()?.hostAddress ?: return@browse
                if (host == ownHost) return@browse
                val found = NearbySession(s.name.removePrefix(NAME_PREFIX).take(40), host, s.port, s.name)
                _nearby.value = _nearby.value.filterNot { it.key == found.key } + found
            }, { name -> _nearby.value = _nearby.value.filterNot { it.key == name } })
        }.getOrNull()
        return Closeable { runCatching { browse?.close() }; runCatching { f.close() } }
    }

    // ------------------------------------------------------------ Joining

    /** Play along on this computer, or only add songs to the host's queue; stays as set for the next session. */
    @Volatile private var listenHere = true
    /** How long this computer takes to start, seek and load, learned in every session since Prism started. */
    private val leads = PartyGuest.Leads()
    private val device = java.util.UUID.randomUUID().toString()

    private inner class Visiting : Session, PartyVisit.Side {
        val visit = PartyVisit(scope, steer, nowNs, playerHere, leads, device, myName, ::dial, retryMs, listenHere, { Older() }, this)
        override fun changed(v: PartyVisit.View) {
            synchronized(guard) {
                if (session === this@Visiting)
                    show(TogetherState.Guest(v.hostName, v.now, v.listenHere, v.inSync, v.step, v.note, v.people, v.you, v.older))
            }
        }
        override fun over(news: String, byHost: Boolean) {
            if (!release(this)) return
            _lastNews.value = news
            _events.tryEmit(news)
            // (A host that is only gone: what plays goes on, and the page offers their own queue, [bringQueueBack].)
            if (byHost) giveQueueBack(evenNone = false)
            // (With none of their own, what plays is theirs now.)
            else afterSession { if (own?.songs.isNullOrEmpty()) partyKey = 0 }
        }
        override fun news(text: String) { if (holds(this)) _events.tryEmit(text) }
    }
    private val visiting: PartyVisit? get() = synchronized(guard) { session as? Visiting }?.visit

    private fun dial(host: String, port: Int): Socket? {
        // Only a device on the local network (a typed address could name anywhere).
        val at = runCatching { InetAddress.getByName(host) }.getOrNull()
        if (at == null || !Lan.isLocal(at)) return null
        return runCatching { Socket().apply { connect(InetSocketAddress(at, port), 5_000); tcpNoDelay = true } }.getOrNull()
    }

    /** Joins the session at [host]:[port] with its [code]. Returns why not, or null once in (or when left meanwhile). */
    suspend fun join(host: String, port: Int, code: String, label: String): String? = withContext(Dispatchers.IO) {
        val v = Visiting()
        if (!take(v, TogetherState.Joining(label))) return@withContext tr(R.string.leave_this_session_first)
        // (Another session may still be giving the queue back.)
        ending?.join()
        val why = if (port in 1..65535) v.visit.enter(host, port, code, label) else tr(R.string.couldn_t_reach_make_sure_both, label)
        if (why != null) { v.visit.leave(); release(v) }
        why
    }

    /** Guest: play along on this computer, or only add songs to the host's queue. */
    fun setListenHere(on: Boolean) {
        listenHere = on
        visiting?.listenHere(on)
    }

    /** Guest: back in step with the host. */
    fun resync() { visiting?.resync() }

    /** Guest: put [song] in the host's queue. */
    fun suggest(song: Song, next: Boolean) { visiting?.say(Msg.Add(song, next)) }

    /** Guest, when the host allows it: play, pause, next, previous or seek on the host. */
    fun control(action: String, positionMs: Long = 0) { visiting?.say(Msg.Control(action, positionMs)) }

    /** Ends hosting, or leaves the session. */
    fun leave() = leave(wait = false)

    private fun leave(wait: Boolean) {
        val s = synchronized(guard) { session.also { session = null; show(TogetherState.Idle) } }
        when (s) {
            is Hosted -> s.close(wait)
            is Visiting -> { s.visit.leave(wait); if (!wait) giveQueueBack(evenNone = false) }
            // (Prism is closing: the party is kept, and the listener's queue is the saved one.)
            is Linked -> { s.party.leave(); if (!wait) s.end() }
            null -> {}
        }
    }

    /** (The app may be closing: guests are told before this returns.) */
    override fun close() {
        leave(wait = true)
        player.setParty(false)
        scope.cancel()
    }

    // ------------------------------------------------------------ A party by link

    /** Songs a link is being made of ("Party by link"); null: none is. */
    val making = MutableStateFlow<List<Song>?>(null)
    /** A party link that was pasted or opened, to be answered (its plan is null when it can't be read). */
    val opened = MutableStateFlow<PartyLink.Found?>(null)

    /** [text] was pasted, or handed to Prism: the party in it is asked about (anything else, as one that can't be read). */
    fun open(text: String) { opened.value = PartyLink.findIn(text, partyNow()) ?: PartyLink.Found(null) }

    /** The time parties go by. */
    fun partyNow(): Long = partyClock()
    private val kept = keptIn?.let { PartyByLink.Kept(it) }

    /**
     * The newest [desktop.player.PlayerState.queueKey] that is a party's songs, not the listener's own queue; 0: none is. The
     * listener's stays the saved one meanwhile (desktop.player.QueueStore), so it is back after a restart too.
     */
    @Volatile private var partyKey = 0L
    val holdsQueue: Boolean get() = partyKey > 0 && player.state.value.queueKey <= partyKey

    /** The last session giving the queue back: a new one waits for that. */
    @Volatile private var ending: Job? = null
    /** What the listener had on before a party's or a host's songs came. */
    @Volatile private var own: desktop.player.ResumeInfo? = null

    /** Writes the listener's queue down at once: from the party's songs on, it stays the saved one. */
    @Volatile var saveOwn: ((desktop.player.ResumeInfo?) -> Unit)? = null

    /** A party's or a host's songs are about to take the queue's place: the listener's is kept. */
    private fun keepOwnQueue() {
        // (Loaded again after a stall: the queue is the party's already.)
        if (!holdsQueue) own = player.keep().also { o -> runCatching { saveOwn?.invoke(o) } }
    }

    /**
     * Songs of the session are about to come: in someone else's, the listener's own queue is kept first. False: it is over, so
     * they may not. [loads]: as a new queue (else both had the same song on already, and only what comes after it is the host's).
     */
    private fun mayTakeQueue(loads: Boolean): Boolean {
        val s = synchronized(guard) { session }
        if (s is Linked) return true
        if (s !is Visiting) return false
        keepOwnQueue()
        return synchronized(guard) { (session === s).also { if (it) partyKey = maxOf(partyKey, player.state.value.queueKey) + if (loads) 1 else 0 } }
    }

    /** One after the other, and after what the session was still doing: a second one finds the first done, never a newer session's songs. */
    private fun afterSession(work: suspend () -> Unit) = synchronized(guard) {
        val before = ending
        ending = scope.launch(steer) { before?.join(); work() }
    }

    /**
     * The listener's own queue comes back, paused, unless they have put on something else since. [evenNone]: also when they
     * had none, so the party's songs go; else those stay, and play on.
     */
    private fun giveQueueBack(evenNone: Boolean) {
        afterSession {
            if (!holdsQueue) return@afterSession
            if (!evenNone && own?.songs.isNullOrEmpty()) { partyKey = 0; return@afterSession }
            val was = partyKey
            player.putBack(own, was)
            // (Carried out on the player's own thread: a party joined next keeps what is there then.)
            withTimeoutOrNull(10_000) { player.state.first { it.queueKey > was } }
        }
    }

    /** The host was gone for good, and its songs still have the place of the listener's own queue ([ownWaits]): that comes back, paused. */
    fun bringQueueBack() { if (synchronized(guard) { session == null }) giveQueueBack(evenNone = false) }
    val ownWaits: Boolean get() = holdsQueue && !own?.songs.isNullOrEmpty()

    /** How the last session ended when it ended by itself, for the page; null once another starts. */
    val lastNews: StateFlow<String?> get() = _lastNews
    private val _lastNews = MutableStateFlow<String?>(null)

    private inner class Linked(plan: PartyPlan, left: Boolean) : Session, PartyByLink.Side {
        val party = PartyByLink(plan, scope, steer, ::partyNow, nowNs, playerHere, leads, songDetails, left, this)

        override fun changed(v: PartyByLink.View) = synchronized(guard) {
            if (session === this) show(TogetherState.ByLink(v.plan, v.pace, v.index, v.songs, v.along))
        }
        override fun loading() {
            keepOwnQueue()
            partyKey = maxOf(partyKey, player.state.value.queueKey) + 1
        }
        override val holds get() = holdsQueue
        override fun over() { if (release(this)) { end(); _events.tryEmit(tr(R.string.party_link_over)) } }

        /** Its place is given up: the listener's own queue comes back, paused, unless they have put on something else since. */
        fun end() {
            kept?.clear()
            giveQueueBack(evenNone = true)
        }
    }

    /**
     * Joins the party [plan]: it plays where the clock says, or waits for its start. Whatever session there was is left (who
     * asks says so first).
     */
    fun joinByLink(plan: PartyPlan) {
        leave()
        val l = Linked(plan, left = false)
        if (!take(l, TogetherState.ByLink(plan, PlanPace.WAITING, 0, emptyList(), along = false))) return
        kept?.keep(plan)
        scope.launch { ending?.join(); if (holds(l)) l.party.start() }
    }

    private val linked: PartyByLink? get() = synchronized(guard) { session as? Linked }?.party

    /** At a party by link: back to where everyone is. */
    fun catchUp() { linked?.catchUp() }
    /** Its page is open. */
    fun lookAtParty() { linked?.touch() }

    /** A party that is over: its songs, from the first. */
    fun playSongsOf(plan: PartyPlan) {
        scope.launch {
            player.playQueue(PartyByLink.named(plan, runCatching { songDetails(plan.songs.map { it.id }.distinct()) }.getOrNull().orEmpty()), 0)
        }
    }

    /** Prism was closed at a party and is open again: its wait goes on; one that is under way waits for a click. */
    fun resumeParty() {
        val now = partyNow()
        val plan = kept?.party(now) ?: return
        val where = plan.where(now)
        if (where == PartyWhere.Over) { kept.clear(); return }
        val l = Linked(plan, left = where !is PartyWhere.Waiting)
        if (take(l, TogetherState.ByLink(plan, if (where is PartyWhere.On) PlanPace.LEFT else PlanPace.WAITING, 0, emptyList(), along = false))) l.party.start()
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
            if (appliedSong == null || now() - appliedAt <= 2_000) return false
            val st = player.state.value
            val cur = st.current?.id
            val songOk = cur == appliedSong || cur in appliedNext
            val playOk = st.playing == appliedPlaying || cur == null || st.ended
            return !(songOk && playOk)
        }

        override fun follow(s: Msg.State, positionMs: Long, hostName: String) {
            val first = s.songs.firstOrNull() ?: return
            val t = now()
            val st = player.state.value
            if (st.current?.id != first.id) {
                if (!mayTakeQueue(loads = true)) return
                player.partyLoad(s.songs, if (first.isLive) 0 else positionMs, s.playing)
                lastSeekAt = t
                appliedAt = t
            } else {
                if (!mayTakeQueue(loads = false)) return
                player.putUpcoming(s.songs.drop(1))
                if (st.playing != s.playing) { if (s.playing) player.play() else player.pause(); appliedAt = t }
                val drift = player.positionNow() - positionMs
                val tolerance = if (s.playing) 650 else 1_500
                if (!first.isLive && !st.buffering && t - lastSeekAt > 2_500 && abs(drift) > tolerance) {
                    // A little ahead, since the seek itself takes a moment to come back.
                    player.seekTo(positionMs + if (s.playing) 180 else 0)
                    lastSeekAt = t
                    appliedAt = t
                }
            }
            appliedSong = first.id
            appliedNext = s.songs.drop(1).take(2).map { it.id }
            appliedPlaying = s.playing
        }
    }

    companion object {
        /** The phone's port and service, so phones and computers find and join each other. */
        const val PORT = 47312
        const val SERVICE = "_prismlisten._tcp"
        const val NAME_PREFIX = "Prism · "
        const val MAX_GUESTS = 16
        /** How many songs the host remembers who added. */
        private const val KEPT_ADDS = 200

        /** The guests' page (resources party/), its icon and Prism's Outfit font. */
        fun webFile(name: String): ByteArray? = runCatching {
            val path = if (name == "outfit.ttf") "/fonts/outfit.ttf" else "/" + PartyWeb.assetPath(name)
            DesktopTogether::class.java.getResourceAsStream(path)?.use { it.readBytes() }
        }.getOrNull()
    }
}
