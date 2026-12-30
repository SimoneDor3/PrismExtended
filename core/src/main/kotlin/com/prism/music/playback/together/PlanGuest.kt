package com.prism.music.playback.together

import kotlin.math.abs

/** How this device keeps up with a party by link. */
enum class PlanPace {
    /** Before the start; the countdown. */
    WAITING,
    /** The song is loading, or its first moments are being lined up. */
    LOADING,
    /** Where the clock says, to within a second or two. */
    TOGETHER,
    /** The sound stopped for a while here (a stall, a phone call): it lines up again with the next song, or on "Catch up". */
    BEHIND,
    /** The listener paused, skipped, sought or played something else: only "Catch up" brings it back. */
    LEFT,
    /** This song won't play here; the next one starts at its own time. */
    WONT_PLAY,
    OVER,
}

/**
 * This device's player on the clock of a party by link ([plan]), the counterpart of [PartyGuest]'s on a host's schedule.
 * Here nobody measures anything: the devices are a second or two apart and that is fine, so a song that plays is left
 * alone. It is lined up as it starts (loaded where the clock says, and put right once if the load took long), never by a
 * jump in the middle: whoever falls behind there is told, and is back at the next song's start, or at once with
 * [catchUp]. The listener comes first: what they do ends it ([PlanPace.LEFT]) until then. Used by one thread at a time.
 */
class PlanGuest(private val plan: PartyPlan, private val leads: PartyGuest.Leads = PartyGuest.Leads(), left: Boolean = false) {
    var pace = if (left) PlanPace.LEFT else PlanPace.WAITING
        private set
    /** The song that plays by the clock (the last one asked about). */
    var index = 0
        private set
    /** Whether the player may go on to its next song by itself: only when that is when the clock says, give or take. */
    var goesOn = true
        private set

    private var asked = NOBODY
    private var arrived = false
    private var askedNs = 0L
    private var before: String? = null
    private var loads = 0
    private var fixes = 0
    /** Its first moments: it may still be lined up. */
    private var landing = false
    private var movingNs = NONE
    private var silentNs = NONE
    private var strayNs = NONE
    private var jumped = false
    private var last: Pair<Long, Double>? = null
    private var refused = NOBODY
    private var again = false
    /** The clock's song isn't the one here, and it wasn't at a song's start that they parted. */
    private var drifted = false

    /** Whether the music here is the party's from now on (the player is to play as a party does before [read] asks anything of it). */
    fun wants(wallMs: Long): Boolean = pace != PlanPace.LEFT && plan.where(wallMs) is PartyWhere.On

    /** Back to where everyone is, whatever was done here. */
    fun catchUp() {
        asked = NOBODY; refused = NOBODY; loads = 0; strayNs = NONE; jumped = false; again = true
        pace = PlanPace.LOADING
    }

    /** The listener put on something else, as far as the app knows. */
    fun away() { leave() }

    /** [wallMs] the party's clock, [ns] a clock nobody sets; [rough]: the place is only known to a second or so (casting). */
    fun read(wallMs: Long, ns: Long, r: PlayerReading, rough: Boolean = false): PartyGuest.Act {
        val w = when (val w = plan.where(wallMs)) {
            is PartyWhere.Waiting -> {
                goesOn = true
                if (pace == PlanPace.LEFT) return NOTHING
                // (The clock was put right to before the start: a song of the party's that plays already falls silent.)
                val early = asked != NOBODY && r.wantsPlay && plan.songs.any { it.id == r.songId }
                pace = PlanPace.WAITING
                asked = NOBODY
                return if (early) PartyGuest.Act.Hold(null) else NOTHING
            }
            PartyWhere.Over -> { pace = PlanPace.OVER; goesOn = true; return NOTHING }
            is PartyWhere.On -> w
        }
        index = w.index
        if (pace == PlanPace.LEFT) { goesOn = true; return NOTHING }
        if (asked == NOBODY) return start(w, ns, r)
        when (strayed(w, ns, r)) {
            Stray.YES -> return leave()
            // Either it's slow to do as asked, or the listener did something: not talked over.
            Stray.MAYBE -> return NOTHING
            Stray.NO -> {}
        }
        if (asked != w.index || drifted) return move(w, ns, r)
        if (refused == w.index) { pace = PlanPace.WONT_PLAY; return NOTHING }
        if (r.refused && r.songId == id(w.index)) { refused = w.index; pace = PlanPace.WONT_PLAY; return NOTHING }
        if (r.songId != id(w.index)) {
            // (Gone on a moment early by itself: the clock is there any time now.)
            if (arrived) return NOTHING
            pace = PlanPace.LOADING
            if (ns - askedNs < LOAD_AGAIN_NS) return NOTHING
            if (loads > MAX_LOADS) { refused = w.index; pace = PlanPace.WONT_PLAY; return NOTHING }
            return load(w, ns, r)
        }
        arrived = true
        val act = onSong(w, ns, r, if (rough) ROUGH_MS else NEAR_MS)
        if (pace == PlanPace.LEFT) return act
        // How much sooner this copy ends than the clock says. (Songs' lengths are known to the second only.)
        val early = if (r.durationMs > 0) w.leftMs - (r.durationMs - r.positionMs) else 0.0
        // (The same song twice in a row is asked for: its start again would look like the listener's doing.)
        goesOn = if (w.index == plan.songs.lastIndex) r.nextId == null
            else r.nextId == id(w.index + 1) && r.nextId != r.songId && (r.durationMs > 0 || r.moving) && abs(early) <= EDGE_MS
        return act
    }

    private fun id(i: Int): String? = plan.songs.getOrNull(i)?.id

    private fun leave(): PartyGuest.Act { pace = PlanPace.LEFT; goesOn = true; return PartyGuest.Act.Away }

    private enum class Stray { NO, MAYBE, YES }

    private fun strayed(w: PartyWhere.On, ns: Long, r: PlayerReading): Stray {
        val song = when {
            // Nothing there yet; or the listener emptied the queue.
            r.songId == null -> !arrived
            // It's waited out, silent; anything else that plays is the listener's.
            refused == asked -> r.songId == id(asked) || r.songId == before || !r.wantsPlay
            r.refused -> r.songId == id(asked) || r.songId == id(asked + 1) || r.songId == before
            // The clock was set meanwhile: the party's songs play on until the next one starts.
            drifted -> plan.songs.any { it.id == r.songId }
            r.songId == id(asked) -> true
            // Still loading: what played before is still there.
            !arrived -> r.songId == before
            // On to the next by itself, around its time.
            r.songId == id(asked + 1) -> w.index == asked + 1 || w.index == asked && w.leftMs <= EDGE_MS * 2
            else -> false
        }
        if (song && (r.wantsPlay || r.ended || r.refused || refused == asked || r.songId == null)) { strayNs = NONE; return Stray.NO }
        if (ns - askedNs < GRACE_NS) return Stray.MAYBE
        if (strayNs == NONE) strayNs = ns
        return if (ns - strayNs >= STRAY_NS) Stray.YES else Stray.MAYBE
    }

    /** The clock is on another song than the last one asked for. */
    private fun move(w: PartyWhere.On, ns: Long, r: PlayerReading): PartyGuest.Act {
        // In the middle of a song already (the device's clock was set, say): nothing jumps, the next song's start puts it right.
        if (w.positionMs > START_MS && refused != asked) { drifted = true; goesOn = true; pace = PlanPace.BEHIND; return NOTHING }
        val follows = asked == w.index - 1 && arrived && refused != asked && !drifted
        // (The same song twice in a row can't be told apart: asked for.)
        if (follows && id(asked) != id(w.index)) {
            if (r.songId == id(w.index)) {
                begun(w, ns)
                arrived = true
                return NOTHING
            }
            // Its last moment: it goes on by itself, without a gap.
            if (goesOn && r.moving && r.nextId == id(w.index) && r.durationMs - r.positionMs in 0.0..EDGE_MS && w.positionMs <= EDGE_MS) return NOTHING
        }
        if (follows && r.nextId == id(w.index)) {
            before = r.songId
            begun(w, ns)
            return PartyGuest.Act.Next(w.positionMs + leads.start)
        }
        loads = 0
        return load(w, ns, r)
    }

    private fun start(w: PartyWhere.On, ns: Long, r: PlayerReading): PartyGuest.Act {
        loads = 0
        // Only moved within the song, or paused: no need to load it again. (Not when what comes after it isn't the party's.)
        val here = again && r.songId == id(w.index) && !r.refused && !r.ended && r.nextId == id(w.index + 1)
        again = false
        drifted = false
        if (!here) return load(w, ns, r)
        begun(w, ns)
        arrived = true
        return PartyGuest.Act.Go(w.positionMs + if (r.wantsPlay) leads.seek else leads.start)
    }

    private fun load(w: PartyWhere.On, ns: Long, r: PlayerReading): PartyGuest.Act {
        before = r.songId
        drifted = false
        loads++
        begun(w, ns)
        // (From the very start of the song when the clock is there: nothing of it is cut off.)
        return PartyGuest.Act.Load(id(w.index)!!, if (w.positionMs < FROM_START_MS) 0.0 else w.positionMs + leads.load, play = true)
    }

    private fun begun(w: PartyWhere.On, ns: Long) {
        asked = w.index
        askedNs = ns
        arrived = false
        landing = true
        fixes = 0
        jumped = false
        // (Until its length is known: joined at its very end, a shorter copy is over at once.)
        goesOn = false
        moved()
        pace = PlanPace.LOADING
    }

    /** The place was just changed from here: what was read before it says nothing. */
    private fun moved() { last = null; movingNs = NONE; silentNs = NONE; strayNs = NONE }

    private fun onSong(w: PartyWhere.On, ns: Long, r: PlayerReading, near: Double): PartyGuest.Act {
        // Over a little before the clock says so: the next one starts when it does.
        if (r.ended) return NOTHING
        if (!r.moving) {
            movingNs = NONE
            last = null
            if (silentNs == NONE) silentNs = ns
            if (!landing && ns - silentNs > SILENT_NS) pace = PlanPace.BEHIND
            return NOTHING
        }
        silentNs = NONE
        // A playhead needs a moment after a start before it says where the sound is.
        if (movingNs == NONE) movingNs = ns
        if (ns - movingNs < RUN_IN_NS) return NOTHING
        val off = r.positionMs - w.positionMs
        // The place moved by more than time did: the listener's doing. (A stall only ever makes it move by less.)
        last?.let { (t, at) ->
            val by = (r.positionMs - at) - (ns - t) / 1e6
            if (by > near / 2 || r.positionMs < at - near / 2) jumped = true
        }
        last = ns to r.positionMs
        if (landing) {
            if (abs(off) > near / 2 && fixes < MAX_FIXES && w.leftMs > LAST_MS && !jumped) {
                fixes++
                moved()
                askedNs = ns
                return PartyGuest.Act.Go(w.positionMs + leads.seek)
            }
            landing = false
        }
        if (abs(off) <= near) { jumped = false; pace = PlanPace.TOGETHER; return NOTHING }
        if (jumped) return leave()
        pace = PlanPace.BEHIND
        return NOTHING
    }

    /** When to look again without anything happening in between. */
    fun nextMs(wallMs: Long): Long = when (val w = plan.where(wallMs)) {
        is PartyWhere.Waiting -> w.inMs.coerceIn(1, WAIT_MS)
        PartyWhere.Over -> WAIT_MS
        is PartyWhere.On -> when {
            pace == PlanPace.LEFT -> minOf(WAIT_MS, w.leftMs + 1)
            pace == PlanPace.LOADING || landing || strayNs != NONE -> 100
            else -> minOf(EVERY_MS, w.leftMs + 1)
        }
    }

    private companion object {
        val NOTHING = PartyGuest.Act.None
        const val NOBODY = -1
        const val NONE = Long.MIN_VALUE
        /** "A second or two apart": within this it is where everyone is. */
        const val NEAR_MS = 2_000.0
        /** The same where the place is only known to a second or so. */
        const val ROUGH_MS = 4_000.0
        /** A start further off than half that is put right, once or twice. */
        const val MAX_FIXES = 2
        const val LAST_MS = 5_000L
        /** A song may end this much before or after the clock says and still lead into the next by itself. */
        const val EDGE_MS = 1_000.0
        /** A song has only just started. */
        const val START_MS = 10_000L
        const val FROM_START_MS = 600L
        const val RUN_IN_NS = 300_000_000L
        const val SILENT_NS = 3_000_000_000L
        const val GRACE_NS = 1_500_000_000L
        const val STRAY_NS = 500_000_000L
        const val LOAD_AGAIN_NS = 15_000_000_000L
        const val MAX_LOADS = 2
        const val EVERY_MS = 1_000L
        /** Waiting: often enough for a clock that was set meanwhile, or a phone that slept. */
        const val WAIT_MS = 10_000L
    }
}
