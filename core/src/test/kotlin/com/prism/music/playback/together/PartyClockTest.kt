package com.prism.music.playback.together

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.ln

/**
 * The party clock (1.9.1 N6), on made-up clocks and networks (the 1.9.0 trial's): nothing here waits for real time. The
 * guest's clock is wrong by seconds and runs fast or slow; the network holds answers back as Wi-Fi does.
 */
class PartyClockTest {
    /** One way on the network, in ms: up and down. */
    private fun interface Net { fun delays(r: Random): Pair<Double, Double> }

    private fun exp(r: Random, mean: Double) = -mean * ln(1 - r.nextDouble())
    private val clean = Net { r -> 1.5 + exp(r, 0.4) to 1.5 + exp(r, 0.4) }
    /** Phone Wi-Fi: 5% sent again, and 30% of the answers held for the next beacon (power save, one way only). */
    private val wifi = Net { r ->
        1.5 + exp(r, 1.5) + (if (r.nextInt(100) < 5) 10 + 50 * r.nextDouble() else 0.0) to
            1.5 + exp(r, 1.5) + (if (r.nextInt(100) < 30) 102.4 * r.nextDouble() else 0.0)
    }
    private val bad = Net { r ->
        3 + exp(r, 8.0) + (if (r.nextInt(100) < 15) 20 + 130 * r.nextDouble() else 0.0) to
            3 + exp(r, 8.0) + (if (r.nextInt(100) < 50) 204.8 * r.nextDouble() else 0.0)
    }

    /** A guest whose clock is [skewMs] on and [ppm] fast, against true time in ms. */
    private class Guest(val skewMs: Double, val ppm: Double) {
        val clock = PartyClock()
        fun local(trueMs: Double): Long = ((skewMs + trueMs * (1 + ppm * 1e-6)) * 1e6).toLong()
        fun party(trueMs: Double): Long = (trueMs * 1e6).toLong()

        fun exchange(at: Double, net: Net, r: Random): Boolean {
            val (up, down) = net.delays(r)
            val t0 = local(at)
            clock.onPing(t0)
            return clock.onPong(t0, party(at + up), party(at + up + 0.3), local(at + up + 0.3 + down))
        }

        /** How wrong it is at [trueMs], in ms. */
        fun error(trueMs: Double): Double = (clock.partyAt(local(trueMs))!! - party(trueMs)) / 1e6
    }

    private fun burst(g: Guest, net: Net, r: Random, from: Double = 1_000.0): Double {
        var at = from
        repeat(PartyClock.BURST) { g.exchange(at, net, r); at += PartyClock.BURST_EVERY_MS }
        return at
    }

    @Test fun aClockWrongBySecondsIsRightAfterTheFirstBurst() {
        for (seed in 1L..20L) {
            val r = Random(seed)
            val g = Guest(3_742.5, 80.0)
            val at = burst(g, wifi, r)
            assertTrue(g.clock.ready)
            assertTrue("seed $seed: ${g.error(at)} ms", abs(g.error(at)) < 3.0)
        }
        val g = Guest(-12_345.0, -150.0)
        val at = burst(g, clean, Random(5))
        assertTrue("${g.error(at)} ms", abs(g.error(at)) < 0.6)
    }

    /** Answers held back one way only pull an average off by many ms; the fastest round trips don't. */
    @Test fun powerSaveOnOneSideDoesntPullItOff() {
        val held = Net { r -> 2 + exp(r, 1.0) to 2 + exp(r, 1.0) + (if (r.nextInt(100) < 60) 102.4 * r.nextDouble() else 0.0) }
        for (seed in 1L..20L) {
            val r = Random(seed)
            val g = Guest(0.0, 0.0)
            var sum = 0.0; var n = 0
            var at = 0.0
            repeat(60) {
                val (up, down) = held.delays(Random(seed * 1000 + it))
                sum += (up - down) / 2; n++
                g.exchange(at, held, r); at += 1_000
            }
            assertTrue("the plain average would be well off (${sum / n} ms)", abs(sum / n) > 5)
            assertTrue("seed $seed: ${g.error(at)} ms", abs(g.error(at)) < 2.0)
        }
    }

    @Test fun aClockThatRunsFastIsFollowedForTenMinutes() {
        for ((net, limit) in listOf(wifi to 4.0, bad to 12.0)) for (ppm in listOf(80.0, -150.0)) {
            val r = Random(11)
            val g = Guest(3_742.5, ppm)
            var at = burst(g, net, r)
            var worst = 0.0
            repeat(600) { i ->
                g.exchange(at, net, r)
                at += PartyClock.EVERY_MS
                if (i > 30) worst = maxOf(worst, abs(g.error(at)))
            }
            assertTrue("$ppm ppm: worst $worst ms", worst < limit)
            assertTrue("a guest clock $ppm ppm fast reads as ${g.clock.driftPpm}", g.clock.driftPpm * -ppm > 0)
        }
    }

    /** The first answers come after a stall of seconds, all of it one way: not steered by until quick ones agree. */
    @Test fun aStallAtTheStartIsntBelieved() {
        for (seed in 1L..20L) {
            val r = Random(seed)
            val g = Guest(3_742.5, 80.0)
            // Asked every 50 ms; nothing comes back until 3 s have passed, then everything at once.
            val asked = (0 until 40).map { 1_000.0 + it * 50 }
            asked.forEach { g.clock.onPing(g.local(it)) }
            for (at in asked) {
                val back = maxOf(at + 4, 4_000.0 + r.nextDouble())
                g.clock.onPong(g.local(at), g.party(at + 2), g.party(at + 2.3), g.local(back))
                assertFalse("believed with answers ${back - at} ms old", g.clock.ready && abs(g.error(back)) > 30)
            }
            assertFalse("only slow ones so far", g.clock.ready)
            val at = burst(g, wifi, r, from = 4_100.0)
            assertTrue(g.clock.ready)
            assertTrue("seed $seed: ${g.error(at)} ms", abs(g.error(at)) < 3.0)
            // Once it is steered by it stays so, whatever comes.
            g.exchange(at + 1_000, Net { 900.0 to 900.0 }, r)
            assertTrue(g.clock.ready)
        }
    }

    /** A network that is just slow (a third of a second each way) is gone by in the end; one of seconds never. */
    @Test fun aSlowNetworkIsGoneByInTheEnd() {
        val r = Random(2)
        val slow = Guest(0.0, 0.0)
        var at = 0.0
        repeat(PartyClock.KEPT - 1) { slow.exchange(at, Net { 250 + exp(it, 3.0) to 250 + exp(it, 3.0) }, r); at += 1_000 }
        assertFalse(slow.clock.ready)
        repeat(2) { slow.exchange(at, Net { 250.0 to 250.0 }, r); at += 1_000 }
        assertTrue(slow.clock.ready)
        val hopeless = Guest(0.0, 0.0)
        repeat(200) { hopeless.exchange(at, Net { 10.0 to 2_000.0 }, r); at += 3_000 }
        assertFalse(hopeless.clock.ready)
    }

    /** A dropped connection: the last estimate still holds a minute later. */
    @Test fun itHoldsForAMinuteWithoutAnswers() {
        val r = Random(3)
        val g = Guest(500.0, 100.0)
        var at = burst(g, wifi, r)
        repeat(60) { g.exchange(at, wifi, r); at += 1_000 }
        assertTrue("${g.error(at + 60_000)} ms", abs(g.error(at + 60_000)) < 5.0)
    }

    @Test fun anAnswerThatCantBeTrueIsDropped() {
        val c = PartyClock()
        assertNull(c.partyAt(5))
        assertFalse("never asked", c.onPong(100, 1, 2, 200))
        c.onPing(100)
        assertFalse("left before it came", c.onPong(100, 50, 40, 200))
        assertFalse("from before the session", c.onPong(100, -1, 40, 200))
        assertFalse("back before it was sent", c.onPong(100, 1, 2, 99))
        assertFalse("held longer than the round trip", c.onPong(100, 1, 1_000, 200))
        assertFalse("centuries on", c.onPong(100, Long.MAX_VALUE - 1, Long.MAX_VALUE, 200))
        assertEquals(0, c.count)
        assertTrue(c.onPong(100, 1_000, 1_010, 200))
        assertFalse("twice", c.onPong(100, 1_000, 1_010, 200))
        assertEquals(1, c.count)
        // Out of order: the later answer came first, the earlier one is of no use.
        c.onPing(1_000); c.onPing(2_000)
        assertTrue(c.onPong(2_000, 3_000, 3_010, 2_100))
        assertFalse(c.onPong(1_000, 2_000, 2_010, 2_200))
        assertEquals(0, c.unanswered)
    }

    /** Made-up stamps from a hostile host can't make it overflow, or drift faster than a real clock could. */
    @Test fun wildStampsStayBounded() {
        val r = Random(9)
        val c = PartyClock()
        var t = 1_000_000_000L
        repeat(200) {
            c.onPing(t)
            val t1 = (r.nextDouble() * PartyClock.MAX_PARTY_NS).toLong()
            c.onPong(t, t1, t1 + 1_000, t + 5_000_000)
            t += 1_000_000_000L
        }
        assertTrue(abs(c.driftPpm) <= 500.0001)
        val a = c.partyAt(t)!!; val b = c.partyAt(t + 1_000_000_000L)!!
        assertEquals(1_000_000_000.0, (b - a).toDouble(), 500_001.0)
    }

    @Test fun aQuietConnectionShows() {
        val c = PartyClock()
        repeat(8) { c.onPing(it * 1_000L + 1) }
        assertEquals(8, c.unanswered)
        repeat(500) { c.onPing(it * 1_000L + 100_000) }
        assertTrue("bounded", c.unanswered <= 64)
    }

    @Test fun aScheduleThatCantBeTrueIsRefused() {
        val now = 60_000_000_000L
        val ok = PartyPlace(1, "a", 1_000.0, now, true)
        assertEquals(ok, ok.checked(now))
        assertEquals(3_000.0, ok.positionAt(now + 2_000_000_000L), 1e-6)
        assertEquals(1_000.0, ok.copy(playing = false).positionAt(now + 2_000_000_000L), 0.0)
        for (wrong in listOf(
            ok.copy(rev = 0), ok.copy(songId = "x".repeat(65)), ok.copy(positionMs = Double.NaN), ok.copy(positionMs = Double.POSITIVE_INFINITY),
            ok.copy(positionMs = -60_000.0), ok.copy(positionMs = 1e12), ok.copy(atNs = Long.MAX_VALUE), ok.copy(atNs = Long.MIN_VALUE),
            ok.copy(lengthMs = -1), ok.copy(lengthMs = Long.MAX_VALUE),
            ok.copy(atNs = now + 100L * 3600 * 1_000_000_000L),
        )) assertNull("$wrong", wrong.checked(now))
    }
}
