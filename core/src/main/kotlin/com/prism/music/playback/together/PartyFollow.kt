package com.prism.music.playback.together

import kotlin.math.abs

/**
 * What a player says of itself, read in one go on its own thread. [positionMs] is what is heard: the player's position
 * less the output's own delay ("Bluetooth delay").
 */
data class PlayerReading(
    val songId: String?,
    val positionMs: Double,
    /** It is meant to play (it may still be loading). */
    val wantsPlay: Boolean,
    /** Sound is going out now. */
    val moving: Boolean,
    val durationMs: Long = 0,
    /** The song it goes on to by itself. */
    val nextId: String? = null,
    /** It came to the end of its queue. */
    val ended: Boolean = false,
    /** It gave up on [songId]. */
    val refused: Boolean = false,
)

/** How a device keeps up, as the party screen says it. [wire] is how it goes over the network. */
enum class PartyStep(val wire: String) {
    IN_STEP("in"), CATCHING_UP("catching"), OUT_OF_STEP("out");

    companion object { fun of(wire: String): PartyStep? = entries.firstOrNull { it.wire == wire } }
}

/** Why, where the step alone doesn't say it. */
enum class PartyNote(val wire: String) {
    NONE(""),
    /** This device's song is still loading. */
    LOADING("loading"),
    /** The host's is: everyone waits for it. */
    HOST_LOADING("host"),
    /** This song won't play on this device. */
    WONT_PLAY("refused"),
    /** The listener paused or played something else here. */
    AWAY("away"),
    /** Only adding songs to the queue. */
    ADDING("adding"),
    /** Its sound can't be fine-tuned (casting, a live stream, an older Prism). */
    ROUGH("rough"),
    /** The same, because lossless playback is on. */
    LOSSLESS("lossless"),
    /** The connection dropped; it is being looked for. */
    LOOKING("looking");

    companion object { fun of(wire: String): PartyNote = entries.firstOrNull { it.wire == wire } ?: NONE }
}

/**
 * The host's side: says where the music is ([PartyPlace]) as the listener plays, pauses, skips and seeks there, and keeps
 * the host's own player on that schedule with everyone else's. The host's listener leads, so its player is never sought: a
 * jump there, whoever made it, is a new schedule.
 *
 * A start isn't known to the millisecond as it happens, so a first schedule goes out at once (guests can load by it) and is
 * corrected twice in the first seconds, once the sound is running. Used by one thread at a time.
 */
class PartyHost {
    private val keeper = StepKeeper()
    var place: PartyPlace? = null
        private set
    private var rev = 0L
    private var anchoredNs = 0L
    private var corrections = 0
    private var stalledNs = NONE
    private var farNs = NONE
    private var shiftedNs = 0L

    /** The speed to play at from now on. */
    val speed: Double get() = keeper.speed

    /**
     * A new schedule to send, or null. [ns] the party clock; a speed asked for is heard [lagMs] later; [nudge]: someone is
     * keeping step, and this output can change speed. [rough]: its place is only known to a second or so (casting);
     * [live]: its place means nothing to anyone else.
     */
    fun read(ns: Long, r: PlayerReading, lagMs: Long, nudge: Boolean, rough: Boolean = false, live: Boolean = false): PartyPlace? {
        val moved = look(ns, r, lagMs, nudge, rough, live)
        // How long it is here, and whether the next song follows by itself: a guest may only go on by itself when it does.
        val length = if (live || r.nextId == null) 0L else r.durationMs.coerceAtLeast(0)
        val p = place ?: return moved
        if (!p.playing || p.lengthMs == length) return moved
        return p.copy(rev = ++rev, lengthMs = length).also { place = it }
    }

    private fun look(ns: Long, r: PlayerReading, lagMs: Long, nudge: Boolean, rough: Boolean, live: Boolean): PartyPlace? {
        val id = r.songId.orEmpty().take(PartyPlace.MAX_ID)
        val p = place
        if (id.isEmpty()) return if (p != null && p.songId.isEmpty()) null else set(ns, "", 0.0, playing = false)
        if (!r.wantsPlay || r.ended) {
            stalledNs = NONE
            val same = p != null && p.songId == id && !p.playing && !p.loading && abs(p.positionMs - r.positionMs) <= SAME_PLACE_MS
            return if (same) null else set(ns, id, r.positionMs, playing = false)
        }
        if (!r.moving) {
            // Meant to play and silent: loading. Mid-song it gets a moment first (a song's own start is told at once).
            if (p == null || p.songId != id) return set(ns, id, r.positionMs, playing = false, loading = true)
            if (!p.playing) return null
            if (stalledNs == NONE) { stalledNs = ns; return null }
            return if (ns - stalledNs < STALL_NS) null else set(ns, id, r.positionMs, playing = false, loading = true)
        }
        stalledNs = NONE
        if (p == null || p.songId != id || !p.playing) return set(ns, id, r.positionMs, playing = true)
        val off = r.positionMs - p.positionAt(ns)
        // A live stream's place means nothing to the others: it plays, that's all.
        if (live) return null
        // A jump: the listener sought (or the sound stalled). Seen twice: one reading alone can be off by itself. (More so
        // before the first corrections: the schedule itself was made from one.)
        val far = when { rough -> ROUGH_FAR_MS; corrections < CORRECT_AT_NS.size -> EARLY_FAR_MS; else -> StepKeeper.SEEK_MS }
        if (abs(off) > far) {
            if (farNs == NONE) { farNs = ns; return null }
            if (ns - farNs >= FAR_NS) return set(ns, id, r.positionMs, playing = true)
            return null
        }
        farNs = NONE
        if (rough) return null
        keeper.add(ns, off, lagMs)
        if (corrections < CORRECT_AT_NS.size) {
            if (ns - anchoredNs < CORRECT_AT_NS[corrections] || !keeper.settled) return null
            corrections++
            val by = keeper.error(ns) ?: return null
            return if (abs(by) <= CORRECT_MS) null else shift(ns, p, by)
        }
        if (keeper.decide(ns, lagMs, nudge) is StepKeeper.Verdict.Far) return set(ns, id, r.positionMs, playing = true)
        // This player can't be moved (its output plays at 1× only): the schedule follows it instead.
        if (!nudge && ns - shiftedNs >= SHIFT_EVERY_NS) keeper.error(ns, lagMs)?.let { if (abs(it) > StepKeeper.START_MS) return shift(ns, p, it) }
        return null
    }

    /** The music is [byMs] further on than said: the same schedule, put right. The readings start afresh. */
    private fun shift(ns: Long, p: PartyPlace, byMs: Double): PartyPlace {
        shiftedNs = ns
        keeper.reset()
        return p.copy(rev = ++rev, positionMs = p.positionMs + byMs).also { place = it }
    }

    private fun set(ns: Long, id: String, positionMs: Double, playing: Boolean, loading: Boolean = false): PartyPlace {
        keeper.reset()
        anchoredNs = ns
        corrections = 0
        farNs = NONE
        stalledNs = NONE
        return PartyPlace(++rev, id, positionMs, ns, playing, loading).also { place = it }
    }

    /** The output's delay was moved: where this device is has to be worked out afresh. */
    fun outputChanged() { keeper.reset() }

    /** When to look again without anything happening in between. */
    fun nextMs(): Long = when {
        place?.playing != true -> if (place?.loading == true) 250 else IDLE_MS
        corrections < CORRECT_AT_NS.size || farNs != NONE || stalledNs != NONE -> 100
        else -> keeper.nextMs()
    }

    private companion object {
        const val NONE = Long.MIN_VALUE
        const val SAME_PLACE_MS = 20.0
        /** Corrections smaller than this aren't worth everyone moving for. */
        const val CORRECT_MS = 3.0
        val CORRECT_AT_NS = longArrayOf(600_000_000L, 2_000_000_000L)
        const val STALL_NS = 300_000_000L
        const val FAR_NS = 150_000_000L
        const val EARLY_FAR_MS = 500.0
        const val ROUGH_FAR_MS = 1_000.0
        const val SHIFT_EVERY_NS = 5_000_000_000L
        /** Paused: whatever happens next wakes the loop; this is only a look in case nothing did. */
        const val IDLE_MS = 5_000L
    }
}

/**
 * A guest's side: follows the host's schedule ([place]) with this device's player. It loads the song the host plays,
 * starts and seeks aiming at where the music will be once the sound is out (the [leads] learned on this device), then
 * leaves it to [StepKeeper]: speed within 1%, and another seek only when more than 200 ms off, each wait longer than the
 * last, so a connection that can't keep up isn't sought to pieces.
 *
 * The listener comes first: pausing or playing something else here ends the steering ([PartyNote.AWAY]) until [rejoin].
 * A song this device gave up on is waited out, and it joins in again at the next. The host says what comes next: this
 * player goes on to its next song by itself only where that is sure to be at the same moment, or with the connection gone
 * ([goesOn]); else it stops at its song's end and waits. Used by one thread at a time.
 */
class PartyGuest(
    /** Whether the host's queue, as last sent, has this song for us to play. */
    private val known: (String) -> Boolean,
    private val lengthOf: (String) -> Long = { 0L },
    private val leads: Leads = Leads(),
    /** A live station by the host's queue: its place is each device's own, so it is never sought. */
    private val liveOf: (String) -> Boolean = { false },
) {
    /** How long this device takes from being asked to being heard, in ms, learned from where it lands. */
    class Leads(var start: Double = 150.0, var seek: Double = 180.0, var load: Double = 900.0) {
        internal val lessons = HashSet<Any>()
    }

    sealed interface Act {
        data object None : Act
        /** Play [songId] (and the host's queue after it) from [positionMs]; null: a live station, from now. */
        data class Load(val songId: String, val positionMs: Double?, val play: Boolean) : Act
        /** Seek to [positionMs] and play; null: just play (a live station). */
        data class Go(val positionMs: Double?) : Act
        /** On to this player's next song, from [positionMs]. */
        data class Next(val positionMs: Double) : Act
        /** Pause, at [positionMs] when there is one. */
        data class Hold(val positionMs: Double?) : Act
        data class Speed(val speed: Double) : Act
        /** The listener went their own way. */
        data object Away : Act
    }

    private enum class Kind { START, SEEK, LOAD }

    private val keeper = StepKeeper()
    var place: PartyPlace? = null
        private set
    var step = PartyStep.CATCHING_UP
        private set
    var note = PartyNote.LOADING
        private set
    /** The speed asked for (1 unless it is taking something up). */
    val speed: Double get() = keeper.speed

    private var asked: String? = null
    private var wantPlay: Boolean? = null
    private var arrived = false
    private var askedNs = NONE
    private var loads = 0
    private var landing: Kind? = null
    private var movingNs = NONE
    private var strayNs = NONE
    private var unknownNs = NONE
    private var tries = 0
    private var seekNotBefore = NONE
    private var steadyNs = NONE
    private val refused = LinkedHashSet<String>()
    /** Whether this player may go on to its next song by itself when this one ends. */
    var goesOn = false
        private set

    /** A schedule came in. False: it is old news. (The same one again, after a reconnection, is harmless.) */
    fun onPlace(p: PartyPlace): Boolean {
        val was = place
        if (was != null && p.rev < was.rev) return false
        if (was == null || was.songId != p.songId || was.playing != p.playing) { tries = 0; seekNotBefore = NONE; unknownNs = NONE }
        // Sought on the host: straight after it, however often this device had to seek before.
        else if (abs(was.positionAt(p.atNs) - p.positionMs) > StepKeeper.SEEK_MS) { tries = 0; seekNotBefore = NONE }
        // The same music put right by a little, or sought: what has been read so far was against the old one.
        if (was?.copy(rev = p.rev, lengthMs = p.lengthMs) != p) { keeper.forget(); steadyNs = NONE }
        place = p
        return true
    }

    /** Back with the host, whatever was played here. */
    fun rejoin() {
        asked = null; wantPlay = null; arrived = false; loads = 0; landing = null; strayNs = NONE; tries = 0; seekNotBefore = NONE
        refused.clear()
        goesOn = false
        keeper.reset()
        say(PartyStep.CATCHING_UP, PartyNote.LOADING)
    }

    /** The party clock was measured afresh, so every moment kept here is by the old one. (What plays, and the speed asked for, stay.) */
    fun retimed() {
        askedNs = NONE; movingNs = NONE; strayNs = NONE; unknownNs = NONE; steadyNs = NONE; seekNotBefore = NONE
        keeper.forget()
    }

    /** The output or its delay changed: where this device is has to be worked out afresh. */
    fun outputChanged() { keeper.forget(); steadyNs = NONE; seekNotBefore = NONE; tries = 0 }

    private fun say(s: PartyStep, n: PartyNote = PartyNote.NONE): Act { step = s; note = n; return Act.None }

    /**
     * [partyNs] the party clock now; a speed asked for is heard [lagMs] later; [canNudge]: this output can change speed;
     * [rough]: its place is only followed to a second or two (casting). [live]: only the song and play/pause are.
     * [connected]: the host is there to say what comes next.
     */
    fun read(partyNs: Long, r: PlayerReading, lagMs: Long, canNudge: Boolean, rough: Boolean = false, live: Boolean = false, connected: Boolean = true): Act {
        if (r.songId != null && r.durationMs > 0) { lengthId = r.songId; lengthMs = r.durationMs }
        val p = place ?: return Act.None
        if (note == PartyNote.AWAY) { goesOn = true; return Act.None }
        val act = follow(partyNs, p, r, lagMs, canNudge, rough, live, connected)
        goesOn = !connected || act == Act.Away || p.playing && step == PartyStep.IN_STEP && asked == p.songId && r.songId == p.songId &&
            r.nextId != null && p.lengthMs > 0 && abs(r.durationMs - p.lengthMs) <= SAME_LENGTH_MS
        return act
    }

    private fun follow(partyNs: Long, p: PartyPlace, r: PlayerReading, lagMs: Long, canNudge: Boolean, rough: Boolean, live: Boolean, connected: Boolean): Act {
        when (strayed(partyNs, p, r)) {
            Stray.YES -> { keeper.reset(); say(PartyStep.OUT_OF_STEP, PartyNote.AWAY); return Act.Away }
            // Either it is slow to do as it was asked, or the listener did something: not talked over.
            Stray.MAYBE -> return Act.None
            Stray.NO -> {}
        }
        if (p.songId.isEmpty()) return (if (r.wantsPlay) hold(partyNs, null) else Act.None).also { say(PartyStep.IN_STEP) }
        if (r.refused && r.songId == p.songId) refuse(p.songId)
        if (p.songId in refused) return waitItOut(partyNs, r)
        return if (r.songId == p.songId) onSong(partyNs, p, r, lagMs, canNudge, rough, live || liveOf(p.songId), connected) else elsewhere(partyNs, p, r, connected)
    }

    private var lengthId: String? = null
    private var lengthMs = 0L
    /** How long [id] is: as this player has it, else as the host's queue says; 0 when neither does. */
    private fun length(id: String): Long = if (id == lengthId) lengthMs else lengthOf(id)

    private enum class Stray { NO, MAYBE, YES }

    /** The listener paused, played or picked something else here: not what was last asked of the player, and for a while. */
    private fun strayed(ns: Long, p: PartyPlace, r: PlayerReading): Stray {
        val want = wantPlay
        if (want == null || !arrived || r.refused || r.songId == null) { strayNs = NONE; return Stray.NO }
        // (It goes on to its next song by itself, a little before the host says so or a little after.)
        if (r.songId != asked && (r.songId == p.songId || asked == p.songId && lastEdge(ns, p) || overdue(ns, p))) asked = r.songId
        if (r.songId == asked && (r.wantsPlay == want || r.ended)) { strayNs = NONE; return Stray.NO }
        if (askedNs != NONE && ns - askedNs < GRACE_NS) { strayNs = NONE; return Stray.MAYBE }
        if (strayNs == NONE) strayNs = ns
        return if (ns - strayNs >= STRAY_NS) Stray.YES else Stray.MAYBE
    }

    private fun refuse(id: String) {
        refused += id
        while (refused.size > MAX_REFUSED) refused.remove(refused.first())
    }

    private fun waitItOut(ns: Long, r: PlayerReading): Act {
        val act = if (r.wantsPlay && !r.refused) hold(ns, null) else Act.None
        say(PartyStep.OUT_OF_STEP, PartyNote.WONT_PLAY)
        return act
    }

    /** This device is on another song than the host. */
    private fun elsewhere(ns: Long, p: PartyPlace, r: PlayerReading, connected: Boolean): Act {
        // The host's song is long over and nothing came after it, as the connection is gone: on with what comes here.
        if (!connected && arrived && r.songId != null && (overdue(ns, p) || asked == r.songId && lastEdge(ns, p))) {
            if (!overdue(ns, p)) return Act.None
            keeperAside(); say(PartyStep.CATCHING_UP, PartyNote.LOOKING); return Act.None }
        if (arrived && r.songId != null && p.playing) {
            val at = p.positionAt(ns)
            // The host is on our next song and this one is over, or nearly: it goes on by itself in a moment where it may
            // ([goesOn]), and is moved on where it doesn't.
            if (r.nextId == p.songId && at < EDGE_MS && (r.ended || r.wantsPlay && r.durationMs > 0 && r.durationMs - r.positionMs <= EDGE_MS))
                return if (goesOn && !r.ended && r.durationMs - r.positionMs <= MOMENT_MS) Act.None else next(ns, p.songId, at.coerceAtLeast(0.0) + leads.start)
        }
        // A moment ahead: it went on to the next song by itself, and the host is about to say the same. If it doesn't, this
        // player waits there for it, silent.
        if (asked == r.songId && asked != p.songId && arrived && lastEdge(ns, p)) {
            if (p.positionAt(ns) <= endOf(p) + MOMENT_MS) return Act.None
            val act = if (r.wantsPlay) hold(ns, 0.0) else Act.None
            say(PartyStep.CATCHING_UP, PartyNote.HOST_LOADING)
            return act
        }
        if (!known(p.songId)) {
            // Its details come in the same breath; a song only the host has (a file of theirs) never has any.
            if (unknownNs == NONE) unknownNs = ns
            if (ns - unknownNs < UNKNOWN_NS) { say(PartyStep.CATCHING_UP, PartyNote.LOADING); return Act.None }
            refuse(p.songId)
            return waitItOut(ns, r)
        }
        if (asked == p.songId && !arrived && askedNs != NONE && ns - askedNs < LOAD_AGAIN_NS) { say(PartyStep.CATCHING_UP, PartyNote.LOADING); return Act.None }
        if (asked != p.songId) loads = 0
        if (++loads > MAX_LOADS) { refuse(p.songId); return waitItOut(ns, r) }
        asked = p.songId
        arrived = false
        askedNs = ns
        wantPlay = p.playing
        landing = Kind.LOAD
        movingNs = NONE
        keeper.reset()
        say(PartyStep.CATCHING_UP, PartyNote.LOADING)
        if (liveOf(p.songId)) { landing = null; return Act.Load(p.songId, null, p.playing) }
        return Act.Load(p.songId, (p.positionAt(ns) + if (p.playing) leads.load else 0.0).coerceAtLeast(0.0), p.playing)
    }

    /** On to this player's own next song, [id]. (It is got ready already: how long it takes is no lesson for a load.) */
    private fun next(ns: Long, id: String, at: Double): Act {
        asked = id
        askedNs = ns
        wantPlay = true
        keeper.reset()
        movingNs = NONE
        steadyNs = NONE
        landing = null
        say(PartyStep.CATCHING_UP)
        return Act.Next(at)
    }

    /** Where the host's song ends: as long as it is there, else as this player has it. */
    private fun endOf(p: PartyPlace): Long = if (p.lengthMs > 0) p.lengthMs else length(p.songId)

    /** Whether the host's song is within a moment of its end (it goes on to the next any time now). */
    private fun lastEdge(ns: Long, p: PartyPlace): Boolean {
        val length = endOf(p)
        return length > 0 && p.playing && p.positionAt(ns) in (length - EDGE_MS)..(length + EDGE_MS)
    }

    private fun overdue(ns: Long, p: PartyPlace): Boolean {
        val length = endOf(p)
        return length > 0 && p.playing && p.positionAt(ns) > length + EDGE_MS
    }

    /** Nothing to keep step with: at its own speed, and what was read is of no use. */
    private fun keeperAside() { keeper.reset(); steadyNs = NONE; landing = null }

    private fun onSong(ns: Long, p: PartyPlace, r: PlayerReading, lagMs: Long, canNudge: Boolean, rough: Boolean, live: Boolean, connected: Boolean): Act {
        asked = p.songId
        arrived = true
        // It was as the host has it already: from here on, anything else is the listener's doing.
        if (wantPlay == null && r.wantsPlay == p.playing) wantPlay = p.playing
        loads = 0
        if (!p.playing) return stand(ns, p, r, live)
        val target = p.positionAt(ns)
        val length = length(p.songId)
        // The last moment of the song: the next one puts it right.
        val last = length > 0 && target >= length - LAST_MS
        if (live) {
            landing = null
            if (!r.wantsPlay && !r.ended || r.ended && (askedNs == NONE || ns - askedNs >= LOAD_AGAIN_NS)) { wantPlay = true; askedNs = ns; keeper.reset(); say(PartyStep.CATCHING_UP, PartyNote.LOADING); return Act.Go(null) }
            say(if (r.moving) PartyStep.IN_STEP else PartyStep.CATCHING_UP, if (r.moving) PartyNote.ROUGH else PartyNote.LOADING)
            return Act.None
        }
        if (!r.wantsPlay || r.ended) {
            if (!last) return go(ns, target, Kind.START)
            // This copy is over, the host's isn't (or its next song is about to be said): waited for, silent.
            if (!connected && r.ended && r.nextId != null && target >= endOf(p)) return next(ns, r.nextId, 0.0)
            say(PartyStep.CATCHING_UP, PartyNote.HOST_LOADING)
            return Act.None
        }
        if (!r.moving) {
            keeper.forget()
            movingNs = NONE
            steadyNs = NONE
            // (A song loading from scratch, or the sound ran out here: the seek after it aims afresh.)
            say(PartyStep.CATCHING_UP, PartyNote.LOADING)
            return Act.None
        }
        if (rough) {
            landing = null
            say(PartyStep.IN_STEP, PartyNote.ROUGH)
            val wide = !last && abs(r.positionMs - target) > ROUGH_MS
            if (!wide) return Act.None.also { if (!last) tries = 0 }
            if (tries > MAX_TRIES) { say(PartyStep.OUT_OF_STEP); return Act.None }
            return if (seekNotBefore == NONE || ns >= seekNotBefore) go(ns, target, Kind.SEEK) else Act.None
        }
        // A playhead needs a moment after a start before it says where the sound is.
        if (movingNs == NONE) movingNs = ns
        if (ns - movingNs < RUN_IN_NS) return Act.None
        keeper.add(ns, r.positionMs - target, lagMs)
        if (!keeper.settled) return Act.None
        val off = keeper.error(ns, lagMs) ?: return Act.None
        landing?.let { learn(it, off); landing = null }
        when {
            abs(off) <= (if (step == PartyStep.IN_STEP) OUT_MS else IN_MS) -> {
                if (steadyNs == NONE) steadyNs = ns
                if (ns - steadyNs > STEADY_NS) tries = 0
                say(PartyStep.IN_STEP)
            }
            canNudge -> { steadyNs = NONE; say(PartyStep.CATCHING_UP) }
            else -> { steadyNs = NONE; say(PartyStep.CATCHING_UP, PartyNote.LOSSLESS) }
        }
        return when (val v = keeper.decide(ns, lagMs, canNudge)) {
            StepKeeper.Verdict.Stay -> Act.None
            is StepKeeper.Verdict.Speed -> Act.Speed(v.speed)
            is StepKeeper.Verdict.Far -> when {
                last -> Act.None
                // Every seek lands wide (a copy that is another recording, a player that can't seek there): it stays as it is,
                // and is said as it is, until the next song or until the host seeks.
                tries > MAX_TRIES -> { say(PartyStep.OUT_OF_STEP); Act.None }
                seekNotBefore != NONE && ns < seekNotBefore -> {
                    // Time after time it lands wide: said as it is.
                    if (tries > 3) say(PartyStep.OUT_OF_STEP, PartyNote.LOADING)
                    Act.None
                }
                else -> go(ns, target, Kind.SEEK)
            }
        }
    }

    /** The host is paused, or its song is loading: so is this one, at the same place. */
    private fun stand(ns: Long, p: PartyPlace, r: PlayerReading, live: Boolean): Act {
        landing = null
        say(if (p.loading) PartyStep.CATCHING_UP else PartyStep.IN_STEP, if (p.loading) PartyNote.HOST_LOADING else PartyNote.NONE)
        val aside = !live && !p.loading && abs(r.positionMs - p.positionMs) > SAME_PLACE_MS && !(r.ended && p.positionMs >= r.durationMs - EDGE_MS)
        // (Asked once per schedule for the place: a player that can't land there to the millisecond isn't asked for ever.)
        if (r.wantsPlay) { placedRev = p.rev; return hold(ns, if (aside) p.positionMs.coerceAtLeast(0.0) else null) }
        if (aside && placedRev != p.rev) { placedRev = p.rev; return hold(ns, p.positionMs.coerceAtLeast(0.0)) }
        return Act.None
    }
    private var placedRev = 0L

    private fun hold(ns: Long, at: Double?): Act {
        wantPlay = false
        askedNs = ns
        keeper.reset()
        movingNs = NONE
        return Act.Hold(at)
    }

    private fun go(ns: Long, target: Double, kind: Kind): Act {
        wantPlay = true
        askedNs = ns
        keeper.reset()
        movingNs = NONE
        landing = kind
        steadyNs = NONE
        seekNotBefore = ns + WAITS_NS[tries.coerceAtMost(WAITS_NS.lastIndex)]
        tries++
        say(PartyStep.CATCHING_UP)
        return Act.Go((target + if (kind == Kind.START) leads.start else leads.seek).coerceAtLeast(0.0))
    }

    /**
     * It came out [off] ms ahead of where it was aimed: the next aim is that much shorter (or longer). The first time all
     * of it counts, for a start also as a seek's and the other way round (a slow device is slow at both); after that half,
     * as each lands a little differently. A load waits for the network: what it took says nothing of a start or a seek.
     */
    private fun learn(kind: Kind, off: Double) {
        if (abs(off) > MAX_LESSON_MS) return
        for (k in Kind.entries) {
            if ((k == Kind.LOAD) != (kind == Kind.LOAD)) continue
            val by = -off * when { k in leads.lessons -> if (k == kind) 0.5 else 0.0; else -> 1.0 }
            when (k) {
                Kind.START -> leads.start = (leads.start + by).coerceIn(0.0, MAX_LEAD_MS)
                Kind.SEEK -> leads.seek = (leads.seek + by).coerceIn(0.0, MAX_LEAD_MS)
                Kind.LOAD -> leads.load = (leads.load + by).coerceIn(0.0, MAX_LEAD_MS)
            }
        }
        leads.lessons += kind
    }

    /** When to look again without anything happening in between. */
    fun nextMs(): Long {
        val p = place ?: return IDLE_MS
        return when {
            note == PartyNote.AWAY -> IDLE_MS
            // (Paused, the listener's own Play is looked for now and then; the host's wakes the loop.)
            !p.playing || note == PartyNote.WONT_PLAY -> 1_000
            !arrived || note == PartyNote.LOADING -> 100
            else -> keeper.nextMs()
        }
    }

    companion object {
        private const val NONE = Long.MIN_VALUE
        /** In step within this much; said to be catching up again past [OUT_MS]. */
        const val IN_MS = 50.0
        const val OUT_MS = 70.0
        private const val SAME_PLACE_MS = 20.0
        /** Two copies of a song this close in length end together; in step, one may follow the other by itself. */
        private const val SAME_LENGTH_MS = 100L
        private const val MOMENT_MS = 1_000.0
        private const val EDGE_MS = 3_000.0
        private const val LAST_MS = 1_500.0
        private const val ROUGH_MS = 1_500.0
        private const val RUN_IN_NS = 300_000_000L
        private const val GRACE_NS = 1_500_000_000L
        private const val STRAY_NS = 500_000_000L
        private const val UNKNOWN_NS = 3_000_000_000L
        private const val LOAD_AGAIN_NS = 8_000_000_000L
        private const val MAX_LOADS = 3
        /** Seeks in a row that didn't bring it in step. */
        private const val MAX_TRIES = 6
        private const val MAX_REFUSED = 50
        private const val STEADY_NS = 5_000_000_000L
        private const val MAX_LESSON_MS = 5_000.0
        private const val MAX_LEAD_MS = 3_000.0
        private const val IDLE_MS = 5_000L
        private val WAITS_NS = longArrayOf(1_500_000_000L, 3_000_000_000L, 6_000_000_000L, 12_000_000_000L, 20_000_000_000L)
    }
}
