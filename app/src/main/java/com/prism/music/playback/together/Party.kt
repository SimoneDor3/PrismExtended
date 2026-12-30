package com.prism.music.playback.together

import com.prism.music.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * The player of this device, as a Listen Together party uses it (phone and Windows each have their own). Everything here is
 * called in the party's steering context, one call at a time. Positions are what is heard: the adapter takes the output's
 * own delay ("Bluetooth delay") out of what it reads and puts it into where it seeks.
 */
interface PartyPlayer {
    fun read(): PlayerReading
    /** How long a speed asked for takes to be heard, in ms. */
    val lagMs: Long
    /** Whether this output can play at another speed than 1×. */
    val canNudge: Boolean
    /** The sound comes from elsewhere (casting): its place is only known to a second or two. */
    val rough: Boolean
    /** A live stream: its place means nothing to the others. */
    val live: Boolean
    /** It plays as a session does (its own speed, no blends): nothing is asked of a guest's player before. */
    val ready: Boolean
    /** The system has the music paused for a moment (a navigation voice), and it plays on by itself: no pause of the listener's. */
    val held: Boolean get() = false
    fun speed(x: Double)
    /** Guest: play [songs] from the first on, as the host does; with no [positionMs] (a live station) from now. */
    fun load(songs: List<Song>, positionMs: Double?, play: Boolean)
    /** Guest: seek and play; with no [positionMs] (a live station) just play. */
    fun go(positionMs: Double?)
    /** Guest: on to the next song in the queue here, and play. */
    fun next(positionMs: Double)
    /** Guest: whether to stop at the end of the song, and wait there for the host to say what comes next. */
    fun stopAtEnd(on: Boolean)
    /** Guest: pause, at [positionMs] when there is one. */
    fun hold(positionMs: Double?)
    /** Guest: what comes after the current song. */
    fun upcoming(songs: List<Song>)
}

/** At most [burst] at once, then [perSecond]: what another device may ask of this one. Used by one thread. */
internal class Bucket(private val burst: Double, private val perSecond: Double, private val clock: () -> Long) {
    private var left = burst
    private var at = clock()
    fun take(): Boolean {
        val t = clock()
        left = (left + (t - at) / 1e9 * perSecond).coerceIn(0.0, burst)
        at = t
        if (left < 1) return false
        left -= 1
        return true
    }
}

/**
 * The host's side of a session: its [seats] (guests let in), where the music is, sent as it changes, and how everyone
 * keeps up. Guests of version 1 get what Prism 1.9.0 sends (a State every 3 seconds and whenever something changes), guests
 * of version 2 a State when the queue changes and a schedule when the music does, nothing while it just plays.
 *
 * [run] is the one loop, in [steer]. With no guests it waits without waking for anything. [now] is this device's monotonic
 * clock in ns; the party clock counts from the start of the session.
 */
class PartyHosting(
    private val scope: CoroutineScope,
    private val steer: CoroutineContext,
    private val now: () -> Long,
    private val player: PartyPlayer,
    /** What is playing and what comes next; called in [steer]. */
    private val snapshot: () -> Msg.State,
    private val myName: () -> String,
    /** Who is here, the host first; called in [steer]. */
    private val people: (List<Msg.Person>) -> Unit,
) {
    /** This session's own name, so a guest that comes back knows its clock still holds. */
    val id: String = java.util.UUID.randomUUID().toString()
    val hostName: String get() = myName().take(32)
    private val base = now()
    fun partyNow(): Long = now() - base

    inner class Seat(val link: Link, val name: String, val version: Int, val device: String) {
        val id = ids.incrementAndGet()
        @Volatile internal var step = if (version >= 2) PartyStep.CATCHING_UP else PartyStep.IN_STEP
        @Volatile internal var note = if (version >= 2) PartyNote.LOADING else PartyNote.ROUGH
        @Volatile internal var heardNs = now()
        internal var fresh = true
        private val out = Channel<Msg>(QUEUED)
        private val behind = AtomicInteger(0)
        private val writer = scope.launch { for (m in out) { if (!link.send(m)) break; behind.decrementAndGet() } }
        private val adds = Bucket(60.0, 2.0, now)
        private val controls = Bucket(10.0, 5.0, now)
        private val all = Bucket(120.0, 40.0, now)

        /** In turn after what was sent before. A guest that stopped taking anything is let go, not waited for. */
        fun send(m: Msg) { behind.incrementAndGet(); if (!out.trySend(m).isSuccess) close() }
        fun close() { writer.cancel(); out.close(); link.close() }

        /** The last thing said, then closed. (A guest that takes nothing any more isn't waited for.) */
        fun bye(m: Msg.Bye) {
            for (i in 0 until 30) { if (behind.get() <= 0) break; Thread.sleep(10) }
            if (behind.get() <= 0) link.send(m)
            close()
        }

        /** One more song from this guest is fine. */
        fun mayAdd() = adds.take()
        fun mayControl() = controls.take()

        /** The clock's questions and the steps; false for a message that's the caller's. Called by the thread that reads [link]. */
        fun take(m: Msg): Boolean {
            heardNs = now()
            // More than any Prism sends: read that much slower (the connection itself then holds the rest back).
            if (!all.take()) Thread.sleep(50)
            when (m) {
                is Msg.Ping2 -> { val t1 = link.arrivedNs - base; link.send { Msg.Pong2(m.t0, t1, partyNow()) } }
                is Msg.Step -> {
                    val s = PartyStep.of(m.step) ?: return true
                    val n = PartyNote.of(m.note)
                    if (version >= 2 && (s != step || n != note)) { step = s; note = n; peopleDirty = true; touch() }
                }
                else -> return false
            }
            return true
        }
    }

    private val ids = AtomicInteger(0)
    val seats = CopyOnWriteArrayList<Seat>()

    /** The [seats] as they are at this moment. (Not toList: that throws when the only guest leaves halfway through it.) */
    fun here(): List<Seat> = ArrayList(seats)
    private val lead = PartyHost()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var peopleDirty = true
    @Volatile private var stateDueNs = 0L

    /** Something happened to the player (play, pause, another song, a seek): looked at now, not at the next turn. */
    fun touch() { wake.trySend(Unit) }

    /** The queue, the guests or what they may do changed: a fresh State goes out in a moment (several changes, one State). */
    fun changed() { stateDueNs = now() + STATE_AFTER_NS; touch() }

    /** The output's delay was moved. */
    fun outputChanged() { scope.launch(steer) { lead.outputChanged(); touch() } }

    /** Someone came in or left. */
    fun seatsChanged() { peopleDirty = true; changed() }

    /** The [seats] a guest called [wanted] may go by: two of one name, or of the host's, are told apart. */
    fun nameFor(wanted: String): String {
        val taken = (seats.map { it.name } + myName().take(32)).mapTo(HashSet()) { it.lowercase() }
        if (wanted.lowercase() !in taken) return wanted
        return (2..999).asSequence().map { "${wanted.take(28)} $it" }.first { it.lowercase() !in taken }
    }

    /** Whoever was in this seat before its connection dropped, if [device] was. */
    fun before(device: String): Seat? = if (device.isEmpty()) null else seats.firstOrNull { it.device == device }

    private fun everyone(here: List<Seat>): List<Msg.Person> {
        val loading = lead.place?.loading == true
        val host = Msg.Person(0, myName().take(32), (if (loading) PartyStep.CATCHING_UP else PartyStep.IN_STEP).wire, (if (loading) PartyNote.LOADING else PartyNote.NONE).wire)
        return listOf(host) + here.map { Msg.Person(it.id, it.name, it.step.wire, it.note.wire) }
    }

    suspend fun run() = withContext(steer) {
        var shown: List<Msg.Person>? = null
        var peopleNs = 0L
        var stateNs = 0L
        var said: Msg.State? = null
        var speed = 1.0
        // (The last nudge of a session that ended a moment ago may still be on.)
        player.speed(1.0)
        while (isActive) {
            // (The guests as they are now, for the whole of this turn: one who comes in meanwhile has the next.)
            val here = here()
            if (here.isEmpty()) {
                lead.outputChanged()
                if (speed != 1.0) { speed = 1.0; player.speed(1.0) }
                if (shown?.size != 1) everyone(here).let { shown = it; people(it) }
                wake.receive()
                continue
            }
            val t = now()
            val newer = here.filter { it.version >= 2 }
            val older = here.filter { it.version < 2 }
            val nudge = player.canNudge && !player.rough && newer.any { it.note != PartyNote.ADDING && it.note != PartyNote.AWAY }
            val songBefore = lead.place?.songId
            val moved = lead.read(t - base, player.read(), player.lagMs, nudge, player.rough, player.live)
            if (lead.speed != speed) { speed = lead.speed; player.speed(speed) }
            // A new song's details go out before the schedule that plays it.
            val due = stateDueNs
            if (due != 0L && t >= due || moved != null && moved.songId != songBefore || here.any { it.fresh }) {
                if (due != 0L && stateDueNs == due) stateDueNs = 0L
                val s = snapshot()
                // (Where it is and whether it plays are the schedule's to say.)
                val what = s.copy(positionMs = 0, sentAt = 0, playing = false, buffering = false)
                val news = what != said
                said = what
                stateNs = t
                for (g in here) if (g.version < 2 || news || g.fresh) g.send(s)
            } else if (older.isNotEmpty() && (moved != null || t - stateNs >= STATE_EVERY_NS)) {
                val s = snapshot()
                stateNs = t
                for (g in older) g.send(s)
            }
            for (g in newer) (moved ?: lead.place?.takeIf { g.fresh })?.let { g.send(Msg.Schedule(it)) }
            // Who keeps up how: as it changes, twice a second at most.
            val list = everyone(here)
            if ((peopleDirty || list != shown) && t - peopleNs >= PEOPLE_EVERY_NS) {
                peopleDirty = false
                peopleNs = t
                if (list != shown) { shown = list; people(list) }
                for (g in newer) g.send(Msg.People(list))
            }
            for (g in here) g.fresh = false
            // Gone without a word (its Wi-Fi went): while playing, every guest that speaks version 2 asks the time every few seconds.
            if (lead.place?.playing == true) for (g in newer) if (t - g.heardNs > SILENT_NS) g.close()
            var wait = lead.nextMs()
            stateDueNs.let { if (it != 0L) wait = minOf(wait, (it - t) / 1_000_000 + 1) }
            if (peopleDirty || list != shown) wait = minOf(wait, (peopleNs + PEOPLE_EVERY_NS - t) / 1_000_000 + 1)
            if (older.isNotEmpty()) wait = minOf(wait, (stateNs + STATE_EVERY_NS - t) / 1_000_000 + 1)
            withTimeoutOrNull(wait.coerceAtLeast(1)) { wake.receive() }
        }
    }

    private companion object {
        /** Messages waiting for one guest: a connection that's this far behind has gone. */
        const val QUEUED = 64
        const val STATE_AFTER_NS = 120_000_000L
        const val STATE_EVERY_NS = 3_000_000_000L
        const val PEOPLE_EVERY_NS = 500_000_000L
        const val SILENT_NS = 20_000_000_000L
    }
}

/**
 * A guest's side of a version 2 session: the party clock, and this device's player kept on the host's schedule
 * ([PartyGuest]) while [listening]. It outlives a dropped connection: the clock still holds, so the music plays on in step
 * while the connection is looked for. With the new one ([connected]) the clock is measured afresh, as either device may
 * have slept meanwhile; the old one is gone by until that is done.
 *
 * [run] steers, in [steer]; [ask] asks the time, for as long as a connection lasts.
 */
class PartyFollowing(
    val party: String,
    private val steer: CoroutineContext,
    private val now: () -> Long,
    private val player: PartyPlayer,
    leads: PartyGuest.Leads,
    /** How this device keeps up changed; called in [steer]. */
    private val said: (PartyStep, PartyNote) -> Unit,
    /** The listener paused or played something else here; called in [steer]. */
    private val away: () -> Unit,
) {
    /** The party clock gone by; null until the first one is [PartyClock.ready]. */
    @Volatile private var clock: PartyClock? = null
    /** The one being measured over this connection, until it is ready. */
    @Volatile private var measured: PartyClock? = PartyClock()
    private var songs: List<Song> = emptyList()
    private val guest = PartyGuest(
        known = { id -> songs.any { it.id == id } },
        lengthOf = { id -> songs.firstOrNull { it.id == id }?.durationSec?.times(1000L) ?: 0L },
        leads = leads,
        liveOf = { id -> songs.any { it.id == id && it.isLive } },
    )
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val steps = Channel<Pair<PartyStep, PartyNote>>(Channel.CONFLATED)
    private var waiting: PartyPlace? = null
    @Volatile private var listening = false
    @Volatile private var ownWay = false
    @Volatile private var link: Link? = null
    /** Over [link] the host has said where the music is. */
    @Volatile private var heard = false
    /** The host's music runs (for [ask], which isn't in [steer]). */
    @Volatile private var runs = false
    @Volatile private var answeredNs = 0L
    private var step = PartyStep.CATCHING_UP
    private var note = PartyNote.LOADING
    /** The next thing said goes to the host whatever was said before (a new connection). */
    @Volatile private var again = true

    /** The answer to one of [ask]'s questions; called by the thread that reads the connection. */
    fun onPong(m: Msg.Pong2, arrivedNs: Long) {
        val fresh = measured
        val c = fresh ?: clock ?: return
        if (!c.onPong(m.t0, m.t1, m.t2, arrivedNs)) return
        answeredNs = now()
        if (fresh != null && fresh.ready) { clock = fresh; measured = null; wake.trySend(Unit) }
    }

    /** The host's queue ([steer]). */
    fun onState(list: List<Song>) {
        songs = list
        if (listening) upcoming()
        wake.trySend(Unit)
    }

    private fun upcoming() {
        val first = songs.firstOrNull() ?: return
        // (Only once the song itself is the one playing here; a song loaded brings what comes after it along.)
        if (guest.place?.songId == first.id && player.read().songId == first.id) player.upcoming(songs.drop(1))
    }

    /** Where the music is ([steer]): the newest one counts, whatever order they come in. */
    fun onSchedule(m: Msg.Schedule) {
        val p = m.place
        heard = true
        if (waiting.let { it == null || it.rev <= p.rev }) waiting = p
        wake.trySend(Unit)
    }

    /** Whether the music plays here ([on]), and if not, whether the listener went their [ownWay] or only adds songs ([steer]). */
    fun listen(on: Boolean, ownWay: Boolean = false) {
        this.ownWay = ownWay
        if (on) guest.rejoin()
        listening = on
        wake.trySend(Unit)
    }

    /** The output or its delay changed ([steer]). */
    fun outputChanged() { guest.outputChanged(); wake.trySend(Unit) }

    /** In by [l] (again). */
    fun connected(l: Link) { heard = false; measured = PartyClock(); link = l; again = true; wake.trySend(Unit) }
    fun dropped(l: Link) { if (link === l) link = null; wake.trySend(Unit) }

    private fun say(s: PartyStep, n: PartyNote) {
        // The connection is gone, whatever else there is to say about the music here.
        val shown = if (link == null && n != PartyNote.AWAY && n != PartyNote.ADDING) PartyNote.LOOKING else n
        if (s == step && shown == note && !again) return
        step = s; note = shown
        if (link != null) again = false
        said(s, shown)
        steps.trySend(s to shown)
    }

    suspend fun run() = withContext(steer) {
        var speed = 1.0
        var lastSong: String? = null
        var stops = false
        var by: PartyClock? = null
        // (The last nudge of a session that ended a moment ago may still be on, and its stop at the song's end.)
        player.speed(1.0)
        player.stopAtEnd(false)
        while (isActive) {
            val c = clock
            val t = c?.partyAt(now())
            if (!listening) {
                speed = 1.0
                player.speed(1.0)
                if (stops) { stops = false; player.stopAtEnd(false) }
                say(PartyStep.OUT_OF_STEP, if (ownWay) PartyNote.AWAY else PartyNote.ADDING)
                wake.receive()
                continue
            }
            if (t == null || !player.ready) {
                say(PartyStep.CATCHING_UP, PartyNote.LOADING)
                if (t == null) wake.receive() else withTimeoutOrNull(READY_EVERY_MS) { wake.receive() }
                continue
            }
            if (by !== c) { if (by != null) guest.retimed(); by = c }
            waiting?.let { w -> waiting = null; w.checked(t)?.let { if (guest.onPlace(it)) upcoming() } }
            val r = player.read()
            // (It may have gone on to the host's song by itself, with a queue from before.)
            if (r.songId != lastSong) { lastSong = r.songId; upcoming() }
            val act = guest.read(t, r, player.lagMs, player.canNudge, player.rough, player.live, connected = link != null && heard)
            runs = guest.place?.playing == true
            // The speed first: what's asked for next starts at 1×.
            if (guest.speed != speed) { speed = guest.speed; player.speed(speed) }
            if (stops == guest.goesOn) { stops = !guest.goesOn; player.stopAtEnd(stops) }
            when (act) {
                PartyGuest.Act.None, is PartyGuest.Act.Speed -> {}
                is PartyGuest.Act.Load -> player.load(songs.dropWhile { it.id != act.songId }, act.positionMs, act.play)
                is PartyGuest.Act.Go -> player.go(act.positionMs)
                is PartyGuest.Act.Next -> player.next(act.positionMs)
                is PartyGuest.Act.Hold -> player.hold(act.positionMs)
                PartyGuest.Act.Away -> { listening = false; ownWay = true; away(); continue }
            }
            say(guest.step, guest.note)
            withTimeoutOrNull(guest.nextMs()) { wake.receive() }
        }
    }

    /**
     * Asks the host the time over [l]: twenty times in the first second, then once a second while the music plays here and
     * every five otherwise (more often until the clock is sure), until the connection is closed. One that has gone quiet is
     * closed, so it's looked for anew.
     */
    suspend fun ask(l: Link) {
        answeredNs = now()
        var n = 0
        while (currentCoroutineContext().isActive) {
            val c = measured ?: clock ?: return
            if (!l.send { val t0 = now(); c.onPing(t0); Msg.Ping2(t0) }) return
            n++
            if (c.unanswered >= QUIET_ASKS && now() - answeredNs > QUIET_NS) { l.close(); return }
            delay(when {
                n < PartyClock.BURST -> PartyClock.BURST_EVERY_MS
                measured != null -> PartyClock.UNSURE_EVERY_MS
                listening && runs -> PartyClock.EVERY_MS
                else -> PartyClock.IDLE_EVERY_MS
            })
        }
    }

    /** Tells the host over [l] how this device keeps up, as it changes, a few times a second at most. */
    suspend fun tell(l: Link) {
        for ((s, n) in steps) {
            if (!l.send(Msg.Step(s.wire, n.wire))) return
            delay(TELL_EVERY_MS)
        }
    }

    private companion object {
        const val READY_EVERY_MS = 20L
        const val QUIET_ASKS = 6
        const val QUIET_NS = 6_000_000_000L
        const val TELL_EVERY_MS = 300L
    }
}
