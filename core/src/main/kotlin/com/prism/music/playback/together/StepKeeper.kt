package com.prism.music.playback.together

import kotlin.math.abs
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Keeps one player on the schedule by its playback speed: never more than [MAX_NUDGE] (1%) either way, nothing at all
 * while it is within the dead band ([QUIET_MS] to [START_MS]), and a seek only when it is more than [SEEK_MS] away.
 *
 * It is fed how far the player is from where it should be ([add]; positive: ahead). One reading can be far off (an
 * emulator's playhead moves in steps of 280 ms), so it goes by the mean of the last few seconds. The speed it asked for
 * meanwhile is taken out of each reading first: what is already on its way isn't corrected twice, however long the player
 * takes to make a new speed heard. No clock of its own and no Android: the party clock comes in, a decision comes out.
 * Used by one thread at a time.
 */
class StepKeeper {
    sealed interface Verdict {
        /** Not enough readings, or nothing to change. */
        data object Stay : Verdict
        data class Speed(val speed: Double) : Verdict
        /** More than [SEEK_MS] off, by the mean: only a seek gets there in good time. */
        data class Far(val byMs: Double) : Verdict
    }

    private class Reading(val atNs: Long, val baseMs: Double)
    private class Leg(val fromNs: Long, val speed: Double, val movedBefore: Double)

    private val readings = ArrayDeque<Reading>()
    private val legs = ArrayDeque<Leg>()
    private var decidedNs = Long.MIN_VALUE

    /** The speed asked for now. */
    var speed = 1.0
        private set

    /** Starts afresh (a seek, another song): the readings so far say nothing about what comes. The speed is 1 again. */
    fun reset() {
        readings.clear()
        legs.clear()
        speed = 1.0
        decidedNs = Long.MIN_VALUE
    }

    /** The readings so far say nothing about what comes (the schedule moved), but the speed asked for stays till the next decision. */
    fun forget() {
        readings.clear()
        decidedNs = Long.MIN_VALUE
    }

    /** How far the speeds asked for have moved the player by [ns], in ms. */
    private fun movedBy(ns: Long): Double {
        val leg = legs.lastOrNull { it.fromNs <= ns } ?: return 0.0
        return leg.movedBefore + (leg.speed - 1) * (ns - leg.fromNs) / 1e6
    }

    /** The player is [errorMs] ahead of the schedule at [ns]; a speed asked for is heard [lagMs] later. */
    fun add(ns: Long, errorMs: Double, lagMs: Long) {
        turnedBack(ns)
        readings.addLast(Reading(ns, errorMs - movedBy(ns - lagMs * 1_000_000)))
        val keep = if (noisy) LONG_WINDOW_NS else WINDOW_NS
        while (readings.size > 1 && ns - readings.first().atNs > keep) readings.removeFirst()
        while (legs.size > 1 && legs[1].fromNs < ns - LEGS_KEPT_NS) legs.removeFirst()
    }

    /** Time went back (a party clock measured afresh): the window starts anew, and the speed asked for counts from here. */
    private fun turnedBack(ns: Long) {
        if (readings.isNotEmpty() && ns < readings.last().atNs) { readings.clear(); decidedNs = Long.MIN_VALUE }
        if (decidedNs != Long.MIN_VALUE && ns < decidedNs) decidedNs = Long.MIN_VALUE
        if (legs.isNotEmpty() && ns < legs.last().fromNs) { legs.clear(); if (speed != 1.0) legs.addLast(Leg(ns, speed, 0.0)) }
    }

    val size: Int get() = readings.size
    private val spanNs: Long get() = if (readings.isEmpty()) 0 else readings.last().atNs - readings.first().atNs

    /** Enough readings for a mean that says something. */
    val settled: Boolean get() = readings.size >= MIN_READINGS && spanNs >= MIN_SPAN_NS

    /** How far off the player is at [ns] (ms ahead), by the mean; null with nothing to go by. With [lagMs] 0: once every speed asked for has been heard. */
    fun error(ns: Long, lagMs: Long = 0): Double? =
        if (readings.isEmpty()) null else readings.sumOf { it.baseMs } / readings.size + movedBy(ns - lagMs * 1_000_000)

    /** How much the readings scatter, in ms. */
    val scatter: Double get() {
        if (readings.size < 2) return 0.0
        val mean = readings.sumOf { it.baseMs } / readings.size
        return sqrt(readings.sumOf { (it.baseMs - mean) * (it.baseMs - mean) } / (readings.size - 1))
    }
    private val noisy: Boolean get() = scatter > NOISY_MS

    /** What to do at [ns]. Without [canNudge] (an output that plays at 1× only) the speed stays. */
    fun decide(ns: Long, lagMs: Long, canNudge: Boolean): Verdict {
        turnedBack(ns)
        if (!settled) return Verdict.Stay
        val now = error(ns, lagMs) ?: return Verdict.Stay
        if (abs(now) > SEEK_MS) return Verdict.Far(now)
        if (decidedNs != Long.MIN_VALUE && ns - decidedNs < EVERY_NS) return Verdict.Stay
        decidedNs = ns
        if (!canNudge) return if (speed == 1.0) Verdict.Stay else ask(ns, 1.0)
        val left = error(ns) ?: return Verdict.Stay
        val off = abs(left)
        val wanted = if (off <= (if (speed != 1.0) QUIET_MS else START_MS)) 1.0 else {
            // Taken up over [TAKE_UP_MS], in steps of [NUDGE_STEP] (each change of speed costs the player a little work).
            val n = (round(off / TAKE_UP_MS / NUDGE_STEP) * NUDGE_STEP).coerceIn(NUDGE_STEP, MAX_NUDGE)
            if (left > 0) 1 - n else 1 + n
        }
        return if (abs(wanted - speed) < NUDGE_STEP / 2) Verdict.Stay else ask(ns, wanted)
    }

    private fun ask(ns: Long, wanted: Double): Verdict {
        val moved = movedBy(ns)
        speed = wanted.coerceIn(1 - MAX_NUDGE, 1 + MAX_NUDGE)
        legs.addLast(Leg(ns, speed, moved))
        return Verdict.Speed(speed)
    }

    /** When to look again: often while there is something to take up or the readings scatter, else twice a second. */
    fun nextMs(): Long = when {
        !settled || noisy -> 100
        speed != 1.0 -> 250
        else -> 500
    }

    companion object {
        const val MAX_NUDGE = 0.01
        const val QUIET_MS = 2.0
        const val START_MS = 6.0
        const val SEEK_MS = 200.0
        private const val NUDGE_STEP = 0.001
        private const val TAKE_UP_MS = 4_000.0
        private const val MIN_READINGS = 4
        private const val MIN_SPAN_NS = 300_000_000L
        private const val WINDOW_NS = 3_000_000_000L
        private const val LONG_WINDOW_NS = 6_000_000_000L
        private const val LEGS_KEPT_NS = 20_000_000_000L
        private const val EVERY_NS = 1_000_000_000L
        private const val NOISY_MS = 20.0
    }
}
