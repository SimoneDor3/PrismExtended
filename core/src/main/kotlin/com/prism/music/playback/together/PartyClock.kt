package com.prism.music.playback.together

import kotlin.math.abs

/**
 * Listen Together, protocol 2: a guest's estimate of the party clock (the host's monotonic clock, counted from the start
 * of the session). NTP-style: each exchange carries four nanosecond stamps, the [BEST] fastest round trips of the last
 * [KEPT] are believed (a phone in Wi-Fi power save holds answers back one way only, so slow ones lie), and once those span
 * [FIT_SPAN_NS] a line through them follows the two clocks' drift. Measured on emulators in the 1.9.0 trial.
 *
 * A stall (answers seconds late, all of them one way) says little about the time: nothing further than [NEAR_NS] from the
 * fastest round trip seen is believed, and until [READY] of them agree that closely, and fast enough, it isn't [ready].
 *
 * Only monotonic clocks go in, never the wall clock. The answers come from another device: one that can't be true (not
 * asked for, answered twice, out of order, a round trip longer than [MAX_RTT_NS]) is dropped.
 * [onPong] is called by the thread that reads the connection, [partyAt] by the one that steers the player.
 */
class PartyClock {
    private class Sample(val atNs: Long, val offsetNs: Long, val rttNs: Long)
    /** party = local + [offsetNs] + ([slope] × (local − [baseNs])). */
    private class Fit(val baseNs: Long, val offsetNs: Long, val slope: Double)

    private val asked = ArrayDeque<Long>()
    private val samples = ArrayDeque<Sample>()
    @Volatile private var fit: Fit? = null

    /** Exchanges believed so far (at most [KEPT] are held). */
    @Volatile var count = 0
        private set

    /** Enough exchanges to steer by; once so, it stays so. */
    @Volatile var ready = false
        private set

    /** Questions sent since the last believable answer: a connection that has gone quiet. */
    val unanswered: Int @Synchronized get() = asked.size

    /** A question goes out at [t0] (this device's clock). */
    @Synchronized fun onPing(t0: Long) {
        asked.addLast(t0)
        while (asked.size > MAX_ASKED) asked.removeFirst()
    }

    /**
     * The answer to the question sent at [t0]: it reached the host at [t1], left it at [t2] (party clock) and came back at
     * [t3] (this device's clock). False when it is dropped.
     */
    @Synchronized fun onPong(t0: Long, t1: Long, t2: Long, t3: Long): Boolean {
        // Asked for, once. Older questions still open were lost, or their answers come too late to be of use.
        if (t0 !in asked) return false
        if (t1 !in 0..MAX_PARTY_NS || t2 !in t1..MAX_PARTY_NS || t2 - t1 > MAX_RTT_NS) return false
        val rtt = (t3 - t0) - (t2 - t1)
        if (t3 < t0 || rtt < 0 || rtt > MAX_RTT_NS) return false
        while (asked.isNotEmpty() && asked.first() <= t0) asked.removeFirst()
        samples.addLast(Sample(t0 + (t3 - t0) / 2, ((t1 - t0) + (t2 - t3)) / 2, rtt))
        while (samples.size > KEPT) samples.removeFirst()
        count++
        fit = fitted()
        if (!ready) {
            val fastest = samples.minOf { it.rttNs }
            // (After a whole window of slow ones that is how this network is: it goes by those, up to a second.)
            ready = samples.count { it.rttNs - fastest <= NEAR_NS } >= READY && fastest <= (if (count >= KEPT) SLOW_NS else FAST_NS)
        }
        return true
    }

    private fun fitted(): Fit {
        val best = samples.sortedBy { it.rttNs }.take(BEST).let { b -> b.filter { it.rttNs - b.first().rttNs <= NEAR_NS } }
        val at0 = best.first().atNs
        val off0 = best.first().offsetNs
        val span = best.maxOf { it.atNs } - best.minOf { it.atNs }
        val meanAt = best.sumOf { (it.atNs - at0).toDouble() } / best.size
        if (span < FIT_SPAN_NS || best.size < MIN_FIT) {
            val sorted = best.map { it.offsetNs - off0 }.sorted()
            val mid = sorted.size / 2
            val median = if (sorted.size % 2 == 1) sorted[mid].toDouble() else (sorted[mid - 1] + sorted[mid]) / 2.0
            return Fit(at0 + meanAt.toLong(), off0 + median.toLong(), 0.0)
        }
        val meanOff = best.sumOf { (it.offsetNs - off0).toDouble() } / best.size
        var top = 0.0; var bottom = 0.0
        for (s in best) {
            val x = (s.atNs - at0) - meanAt
            top += x * ((s.offsetNs - off0) - meanOff)
            bottom += x * x
        }
        // Real clocks are within 100 ppm of each other; more than [MAX_DRIFT] is noise (or a made-up clock).
        val slope = if (bottom > 0) (top / bottom).coerceIn(-MAX_DRIFT, MAX_DRIFT) else 0.0
        return Fit(at0 + meanAt.toLong(), off0 + meanOff.toLong(), slope)
    }

    /** The party clock when this device's clock says [localNs]; null before the first answer. */
    fun partyAt(localNs: Long): Long? = fit?.let { f -> localNs + f.offsetNs + (f.slope * (localNs - f.baseNs)).toLong() }

    /** The drift being followed, in parts per million (diagnostics and tests). */
    val driftPpm: Double get() = (fit?.slope ?: 0.0) * 1e6

    companion object {
        const val KEPT = 40
        const val BEST = 10
        const val READY = 5
        /** Exchanges in quick succession on joining, and how far apart; then one a second. */
        const val BURST = 20
        const val BURST_EVERY_MS = 50L
        const val EVERY_MS = 1_000L
        /** Nothing to keep in step (paused, or not playing here): only to notice a connection that has gone. */
        const val IDLE_EVERY_MS = 5_000L
        /** Not steered by yet: asked more often than [EVERY_MS] after the burst. */
        const val UNSURE_EVERY_MS = 250L
        private const val NEAR_NS = 50_000_000L
        private const val FAST_NS = 300_000_000L
        private const val SLOW_NS = 1_000_000_000L
        private const val MIN_FIT = 6
        private const val MAX_ASKED = 64
        private const val FIT_SPAN_NS = 20_000_000_000L
        private const val MAX_RTT_NS = 10_000_000_000L
        private const val MAX_DRIFT = 500e-6
        /** A session a year long: anything above isn't a party clock. */
        const val MAX_PARTY_NS = 366L * 24 * 3600 * 1_000_000_000L
    }
}

/**
 * Where the music is meant to be (protocol 2's schedule): song [songId] is at [positionMs] at party time [atNs], and runs
 * on from there while [playing]; otherwise it stands at [positionMs] ([loading]: the host's song is still loading).
 * [lengthMs]: the song is this long on the host, and the next of its queue follows by itself; 0 when that isn't so or isn't
 * known.
 * [rev] goes up with every new one, so one that arrives late or twice changes nothing.
 */
data class PartyPlace(val rev: Long, val songId: String, val positionMs: Double, val atNs: Long, val playing: Boolean, val loading: Boolean = false, val lengthMs: Long = 0) {
    fun positionAt(partyNs: Long): Double = if (playing) positionMs + (partyNs - atNs) / 1e6 else positionMs

    /** One from another device, checked against the party clock now; null when it can't be true. */
    fun checked(partyNs: Long): PartyPlace? = takeIf {
        rev > 0 && songId.length <= MAX_ID && positionMs.isFinite() && positionMs in -MAX_AHEAD_MS..MAX_POSITION_MS &&
            lengthMs in 0..MAX_POSITION_MS.toLong() && atNs in -MAX_AWAY_NS..PartyClock.MAX_PARTY_NS && abs(partyNs - atNs) <= MAX_AWAY_NS
    }

    companion object {
        const val MAX_ID = 64
        private const val MAX_POSITION_MS = 48.0 * 3600 * 1000
        /** A position can be a little before the song's start: its sound is still on the way to a Bluetooth speaker. */
        private const val MAX_AHEAD_MS = 10_000.0
        private const val MAX_AWAY_NS = 48L * 3600 * 1_000_000_000L
    }
}
