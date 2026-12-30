package com.prism.music.sync.once

import com.prism.music.core.KeyValueStore
import com.prism.music.sync.control.SyncControl
import com.prism.music.sync.control.SyncPairings
import com.prism.music.sync.control.SyncPeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The phone's question about a computer it paired with (I378): "Connect this computer to Last.fm and Spotify too?", and
 * "Copy the rest of my settings once". It comes up by itself once per computer, after the first sync that reached it, and
 * from Settings → Sync whenever the listener asks ([open]). Nothing is ticked and nothing goes before [send].
 */
class OnceOffers(
    /** Beside the pairings (the "connect_handoff" prefs): which computers were asked about. */
    private val store: KeyValueStore,
    private val pairings: SyncPairings,
    private val sender: OnceSender,
    private val mine: () -> Mine,
    /** The settings that may go ([com.prism.music.sync.OnceSettings]), as they are now. */
    private val settings: suspend () -> Map<String, String>,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** What this phone is signed in to now. */
    class Mine(val lastFm: OnceLastFm? = null, val spotify: OnceSpotify? = null)

    /** [there]: who is connected on the computer now, or null. */
    data class LastFmLine(val user: String, val there: String?) {
        val already: Boolean get() = there.equals(user, ignoreCase = true)
    }

    data class SpotifyLine(val ownApp: Boolean, val there: String?) {
        val already: Boolean get() = there != null
    }

    sealed interface State {
        data object Hidden : State
        data class Looking(val peer: SyncPeer) : State
        /** The question. [settings]: how many would go (0: not offered). */
        data class Ask(val peer: SyncPeer, val lastFm: LastFmLine?, val spotify: SpotifyLine?, val settings: Int) : State {
            /** Whether there is anything a yes would do. */
            val useful: Boolean get() = (lastFm != null && !lastFm.already) || (spotify != null && !spotify.already) || settings > 0
        }
        data class Sending(val peer: SyncPeer) : State
        data class Told(val peer: SyncPeer, val sent: OnceSender.Sent) : State
    }

    private val _state = MutableStateFlow<State>(State.Hidden)
    val state: StateFlow<State> = _state.asStateFlow()

    /** Looking at a computer, for [synced] or [open]; a newer look, or the question put away, ends it. Never a send. */
    private var looking: Job? = null

    /** The computers something is being sent to now (by id). A send ends by itself: the listener said yes to it. */
    private val sending = HashSet<String>()

    /** A computer was just paired for sync: it's asked about once it has been reached, unless it was before. */
    fun paired(peer: SyncPeer) {
        val kept = store.getString(KEY + peer.id)
        if (kept == null || waitingSince(kept) != null) store.putString(KEY + peer.id, WAITING + now())
    }

    /**
     * Follows [control]: whenever what sync does changes, the computers still to be asked about that have synced since
     * they were paired are looked for in what sync keeps, so it doesn't matter which changes were seen.
     */
    suspend fun watch(control: SyncControl) {
        control.state.collect { lookForDue(control) }
    }

    private fun due(control: SyncControl): List<SyncPeer> = pairings.peers.value.filter { p ->
        val since = waitingSince(store.getString(KEY + p.id)) ?: return@filter false
        pairings.keyFor(p.id) != null && (control.lastSynced(p) ?: return@filter false) >= since
    }

    /** Asks about one computer that is [due], when no other question is up; the others wait for the next change. */
    @Synchronized private fun lookForDue(control: SyncControl) {
        if (_state.value != State.Hidden || looking?.isActive == true) return
        if (due(control).isEmpty()) return
        looking = scope.launch(Dispatchers.IO) {
            val tried = HashSet<String>()
            while (_state.value == State.Hidden) {
                // One that can't be reached now doesn't keep the next one from its turn.
                val peer = due(control).firstOrNull { tried.add(it.id) } ?: break
                when (val c = sender.can(peer)) {
                    is OnceSender.Can.Yes -> {
                        val ask = ask(peer, c.about)
                        // Put up only if nothing else came meanwhile; it counts as asked once it's seen ([shown]).
                        if (ask.useful) putUp(ask) else asked(peer)
                    }
                    // An older Prism can't take any of it: not asked. Settings → Sync still can, once it's updated.
                    OnceSender.Can.Old -> asked(peer)
                    OnceSender.Can.Unreached -> Unit
                }
            }
        }
    }

    /** The question about a due computer, unless it was forgotten or asked about meanwhile, or another is up. */
    @Synchronized private fun putUp(ask: State.Ask) {
        if (waitingSince(store.getString(KEY + ask.peer.id)) != null) _state.compareAndSet(State.Hidden, ask)
    }

    /** The question about [peer] is on the screen: it isn't asked by itself again. */
    fun shown(peer: SyncPeer) = asked(peer)

    /** Nothing is written for one that isn't waiting (paired before this, or forgotten since). */
    private fun asked(peer: SyncPeer) {
        if (waitingSince(store.getString(KEY + peer.id)) != null) store.putString(KEY + peer.id, ASKED)
    }

    /** Settings → Sync's row for [peer]. While something is being sent there, it shows that. */
    @Synchronized fun open(peer: SyncPeer) {
        looking?.cancel()
        if (peer.id in sending) { _state.value = State.Sending(peer); return }
        val look = State.Looking(peer)
        _state.value = look
        looking = scope.launch(Dispatchers.IO) {
            val next = when (val c = sender.can(peer, now = true)) {
                is OnceSender.Can.Yes -> ask(peer, c.about)
                else -> State.Told(peer, OnceSender.Sent(problem = c))
            }
            _state.compareAndSet(look, next)
        }
    }

    private suspend fun ask(peer: SyncPeer, about: OnceAbout): State.Ask {
        val m = mine()
        return State.Ask(
            peer,
            // Only a key the computer's Prism can use (the same Last.fm app).
            m.lastFm?.takeIf { it.app == about.lastFmApp }?.let { LastFmLine(it.user, about.lastFmUser) },
            m.spotify?.let { SpotifyLine(it.clientId != null, about.spotifyUser) }
                ?.takeIf { it.already || if (it.ownApp) about.spotifyApp else about.spotifyWeb },
            if (about.settings) settings().size else 0,
        )
    }

    /** The listener's yes, to the parts they ticked. */
    @Synchronized fun send(lastFm: Boolean, spotify: Boolean, settings: Boolean) {
        val ask = _state.value as? State.Ask ?: return
        if (!lastFm && !spotify && !settings) return
        if (!sending.add(ask.peer.id)) { _state.value = State.Sending(ask.peer); return }
        _state.value = State.Sending(ask.peer)
        scope.launch(Dispatchers.IO) {
            var sent = OnceSender.Sent(problem = OnceSender.Can.Unreached)
            try {
                val m = mine()
                sent = sender.send(
                    ask.peer,
                    m.lastFm?.takeIf { lastFm && it.user == ask.lastFm?.user && !ask.lastFm.already }?.replacing(ask.lastFm?.there),
                    m.spotify?.takeIf { spotify && ask.spotify?.already == false },
                    if (settings && ask.settings > 0) this@OnceOffers.settings() else null,
                )
            } finally {
                sentTo(ask.peer, sent)
            }
        }
    }

    /** Says how it went, if the sheet still shows that send. */
    @Synchronized private fun sentTo(peer: SyncPeer, sent: OnceSender.Sent) {
        sending -= peer.id
        if ((_state.value as? State.Sending)?.peer?.id == peer.id) _state.value = State.Told(peer, sent)
    }

    /** Not now, or the answer read. A send under way goes on (the listener said yes to it). */
    @Synchronized fun dismiss() {
        looking?.cancel()
        _state.value = State.Hidden
    }

    companion object {
        /** `oo:<id>`: [WAITING] and the pairing's time, until it was asked about, then [ASKED]. Goes when the device is forgotten. */
        const val KEY = "oo:"
        const val WAITING = "wait:"
        const val ASKED = "asked"

        /** When the computer still to be asked about was paired, or null when it isn't waiting. */
        private fun waitingSince(kept: String?): Long? = kept?.takeIf { it.startsWith(WAITING) }?.removePrefix(WAITING)?.toLongOrNull()
    }
}
