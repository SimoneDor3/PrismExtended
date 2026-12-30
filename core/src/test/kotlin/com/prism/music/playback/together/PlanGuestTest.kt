package com.prism.music.playback.together

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** One device at a party by link (1.9.1 N8), against a made-up clock and a player that does what real ones do. */
class PlanGuestTest {
    private fun id(c: Char) = c.toString().repeat(10) + "A"
    private val plan = PartyPlan(1_800_000_000_000, listOf(PlannedSong(id('a'), 100), PlannedSong(id('b'), 80), PlannedSong(id('c'), 60)))

    /** The world: [wall] is the device's clock, [ns] runs evenly whatever happens to it. */
    private inner class World(start: Long, left: Boolean = false) {
        var wall = plan.startMs + start
        var ns = 1_000_000_000L
        val guest = PlanGuest(plan, left = left)
        // The player.
        var queue: List<String> = listOf("own-song-01", "own-song-02")
        var at = 0
        var pos = 40_000.0
        var play = true
        var loadMs = 800L
        var readyNs = 0L
        var held = false
        var stopped = false
        var refuses: String? = null
        /** How much longer than the plan each song really is. */
        var extraMs = 0L
        val acts = ArrayList<PartyGuest.Act>()
        /** Places the sound jumped to, in the party's songs. */
        val song: String? get() = queue.getOrNull(at)
        private fun length(id: String?) = plan.songs.firstOrNull { it.id == id }?.let { it.seconds * 1000L + extraMs } ?: 200_000L
        val moving get() = play && !held && !stopped && ns >= readyNs && song != null && song != refuses

        fun reading() = PlayerReading(song, pos, play && !stopped, moving, if (ns >= readyNs) length(song) else 0, queue.getOrNull(at + 1), stopped, song != null && song == refuses)

        fun step(ms: Long = 20) {
            wall += ms; ns += ms * 1_000_000
            if (!moving) return
            pos += ms
            if (pos >= length(song)) {
                if (!guest.goesOn || at == queue.lastIndex) { stopped = true; pos = length(song).toDouble() } else { pos -= length(song); at++ }
            }
        }
        private var nextNs = 0L
        fun catchUp() { guest.catchUp(); nextNs = 0 }
        fun run(ms: Long) {
            val until = ns + ms * 1_000_000
            while (ns < until) {
                if (ns >= nextNs) {
                    val act = guest.read(wall, ns, reading())
                    if (act != PartyGuest.Act.None) { acts += act; does(act) }
                    nextNs = ns + guest.nextMs(wall) * 1_000_000
                }
                step()
            }
        }
        private fun does(act: PartyGuest.Act) {
            when (act) {
                is PartyGuest.Act.Load -> { queue = plan.songs.map { it.id }.dropWhile { it != act.songId }; at = 0; pos = act.positionMs!!; play = act.play; stopped = false; readyNs = ns + loadMs * 1_000_000 }
                is PartyGuest.Act.Go -> { pos = act.positionMs!!; play = true; stopped = false; readyNs = ns + 150_000_000 }
                is PartyGuest.Act.Next -> { at++; pos = act.positionMs; play = true; stopped = false; readyNs = ns + 150_000_000 }
                is PartyGuest.Act.Hold -> play = false
                else -> {}
            }
        }
        val off: Double get() = (plan.where(wall) as PartyWhere.On).let { w -> assertEquals(plan.songs[w.index].id, song); pos - w.positionMs }
        fun together(why: String, within: Double = 1_000.0) {
            assertEquals(why, PlanPace.TOGETHER, guest.pace)
            assertTrue("$why: $off ms off", moving && abs(off) <= within)
        }
    }

    @Test fun beforeTheStartTheListenersMusicIsLeftAlone() {
        val w = World(-60_000)
        w.run(59_000)
        assertEquals(PlanPace.WAITING, w.guest.pace)
        assertEquals("own-song-01", w.song)
        assertFalse(w.guest.wants(w.wall))
        assertTrue(w.acts.isEmpty())
        w.run(1_100)
        assertTrue(w.guest.wants(w.wall))
        assertEquals("from its very start", PartyGuest.Act.Load(plan.songs[0].id, 0.0, true), w.acts.single())
        w.run(5_000)
        w.together("started")
    }

    @Test fun whoComesLateHearsWhatEveryoneHears() {
        val w = World(130_000)
        w.run(4_000)
        assertEquals(plan.songs[1].id, w.song)
        w.together("30 s into the second song", 300.0)
    }

    @Test fun aSlowLoadIsPutRightOnceAndThenLeftAlone() {
        val w = World(20_000).apply { loadMs = 5_000 }
        w.run(8_000)
        w.together("after a slow load", 300.0)
        assertEquals("loaded, then sought once: ${w.acts}", 2, w.acts.size)
        w.run(60_000)
        assertEquals("nothing more in the middle: ${w.acts}", 2, w.acts.size)
    }

    @Test fun songsFollowEachOtherWithoutAGap() {
        val w = World(0)
        w.run(230_000)
        assertEquals("the player went on by itself: ${w.acts}", 1, w.acts.size)
        w.together("the last song")
        w.run(11_000)
        assertEquals(PlanPace.OVER, w.guest.pace)
    }

    /** A copy that is 5 s longer, or shorter, than the link says: every song starts at its own time all the same. */
    @Test fun aSongOfAnotherLengthDoesNotMoveTheNextOne() {
        for (extra in listOf(5_000L, -5_000L, 700L, -700L)) {
            val w = World(0).apply { extraMs = extra }
            w.run(102_000)
            w.together("$extra ms longer, the second song", 1_000.0)
            w.run(80_000)
            w.together("$extra ms longer, the third song", 1_500.0)
        }
    }

    @Test fun aStallIsNotJumpedOverInTheMiddle() {
        val w = World(0)
        w.run(20_000)
        val before = w.acts.size
        val was = w.off
        w.held = true
        w.run(8_000)
        assertEquals("it says so", PlanPace.BEHIND, w.guest.pace)
        w.held = false
        w.run(60_000)
        assertEquals(PlanPace.BEHIND, w.guest.pace)
        assertEquals("no jump in the middle", before, w.acts.size)
        assertEquals(was - 8_000, w.off, 100.0)
        // The next song: in its place, at its time.
        w.run(14_000)
        w.together("at the next song's start")
        assertEquals(plan.songs[1].id, w.song)
    }

    @Test fun catchUpGoesThereAtOnce() {
        val w = World(0)
        w.run(20_000)
        w.held = true; w.run(8_000); w.held = false
        w.run(3_000)
        assertEquals(PlanPace.BEHIND, w.guest.pace)
        w.catchUp()
        w.run(2_000)
        w.together("caught up", 300.0)
        assertTrue("sought, not loaded again: ${w.acts}", w.acts.last() is PartyGuest.Act.Go)
    }

    @Test fun whoPausesIsLeftAloneUntilTheyCatchUp() {
        val w = World(0)
        w.run(20_000)
        w.play = false
        w.run(3_000)
        assertEquals(PlanPace.LEFT, w.guest.pace)
        assertEquals(PartyGuest.Act.Away, w.acts.last())
        w.run(100_000)
        assertFalse("not at the next song either", w.play)
        assertEquals(PlanPace.LEFT, w.guest.pace)
        assertFalse(w.guest.wants(w.wall))
        w.catchUp()
        w.run(3_000)
        w.together("back", 300.0)
        assertEquals(plan.songs[1].id, w.song)
    }

    @Test fun whoSkipsSeeksOrPlaysSomethingElseHasLeft() {
        val doings: Map<String, World.() -> Unit> = mapOf(
            "skips" to { at++; pos = 0.0 },
            "seeks ahead" to { pos += 30_000 },
            "seeks back" to { pos -= 15_000 },
            "plays something else" to { queue = listOf("own-song-03"); at = 0; pos = 0.0 },
            "empties the queue" to { queue = emptyList(); at = 0 },
        )
        for ((what, does) in doings) {
            val w = World(0)
            w.run(20_000)
            w.together(what)
            w.does()
            w.run(3_000)
            assertEquals(what, PlanPace.LEFT, w.guest.pace)
            val acts = w.acts.size
            w.run(90_000)
            assertEquals("$what: left alone", acts, w.acts.size)
            w.catchUp()
            w.run(3_000)
            w.together("$what, then back", 300.0)
        }
    }

    @Test fun aSongThatWontPlayIsWaitedOutAndTheNextStartsOnTime() {
        val w = World(0).apply { refuses = plan.songs[1].id }
        w.run(103_000)
        assertEquals(PlanPace.WONT_PLAY, w.guest.pace)
        w.run(75_000)
        assertEquals("nothing starts early", plan.songs[1].id, w.song)
        w.run(4_000)
        assertEquals(plan.songs[2].id, w.song)
        w.together("the song after it")
    }

    @Test fun whoPlaysSomethingElseWhileASongWontPlayIsNotTalkedOver() {
        val w = World(0).apply { refuses = plan.songs[1].id }
        w.run(103_000)
        w.queue = listOf("own-song-03", "own-song-04"); w.at = 0; w.pos = 0.0
        w.run(90_000)
        assertEquals("own-song-03", w.song)
        assertEquals(PlanPace.LEFT, w.guest.pace)
    }

    /** The device's clock is set while the party is on: nothing jumps in the middle, the next song's start puts it right. */
    @Test fun aClockSetMeanwhileJumpsNothing() {
        for (by in listOf(-7_000L, 7_000L, 100_000L, 3_600_000L * -1)) {
            val w = World(0)
            w.run(40_000)
            val acts = w.acts.size
            w.wall += by
            w.run(5_000)
            // (Before the start again: the party's song falls silent, once.)
            val early = plan.where(w.wall) is PartyWhere.Waiting
            assertEquals("$by: nothing jumps: ${w.acts}", acts + if (early) 1 else 0, w.acts.size)
            assertEquals("$by", !early, w.play)
            when (val at = plan.where(w.wall)) {
                is PartyWhere.On -> {
                    assertEquals("$by", PlanPace.BEHIND, w.guest.pace)
                    w.run(at.leftMs + 4_000)
                    w.together("$by: at the next song's start")
                }
                else -> { assertEquals("$by", PlanPace.WAITING, w.guest.pace); w.run((at as PartyWhere.Waiting).inMs + 4_000); w.together("$by: from the start") }
            }
        }
    }

    /** Prism was closed and is opened again in the middle: it says where everyone is, and starts nothing by itself. */
    @Test fun openedAgainInTheMiddleItWaitsForATap() {
        val w = World(50_000, left = true).apply { play = false }
        w.run(60_000)
        assertEquals(PlanPace.LEFT, w.guest.pace)
        assertFalse(w.play)
        assertTrue(w.acts.isEmpty())
        w.catchUp()
        w.run(3_000)
        w.together("back in", 300.0)
        w.run(200_000)
        assertEquals(PlanPace.OVER, w.guest.pace)
    }

    @Test fun theSameSongTwiceInARowIsPlayedTwice() {
        val twice = PartyPlan(plan.startMs, listOf(plan.songs[0], plan.songs[0], plan.songs[1]))
        val g = PlanGuest(twice)
        fun reading(pos: Double) = PlayerReading(id('a'), pos, true, true, 100_000, id('a'))
        g.read(twice.startMs, 0, reading(0.0))
        for (s in 1..98) g.read(twice.startMs + s * 1000L, s * 1_000_000_000L, reading(s * 1000.0))
        assertEquals(PlanPace.TOGETHER, g.pace)
        assertFalse("never by itself: its start again would look like a seek back", g.goesOn)
        assertEquals(PartyGuest.Act.None, g.read(twice.startMs + 99_900, 99_900_000_000, reading(99_900.0)))
        assertTrue(g.read(twice.startMs + 100_100, 100_100_000_000, reading(99_990.0)) is PartyGuest.Act.Next)
        assertEquals(1, g.index)
    }

    /** Joined in the last seconds of a song whose copy here is over already: silence, then the next one at its time. */
    @Test fun joinedAtTheVeryEndOfAShorterCopy() {
        val w = World(95_000).apply { extraMs = -6_000 }
        w.run(4_500)
        assertEquals("the next one hasn't begun", plan.songs[0].id, w.song)
        assertTrue("${w.guest.pace}", w.guest.pace != PlanPace.LEFT)
        w.run(5_000)
        w.together("the next song")
        assertTrue(w.off >= -500)
    }

    /** The listener's own music is never paused because of the clock. */
    @Test fun aClockPutRightWhileWaitingLeavesTheirMusicAlone() {
        val w = World(-60_000)
        w.run(1_000)
        w.wall -= 300_000
        w.run(2_000)
        assertTrue(w.acts.isEmpty() && w.play && w.song == "own-song-01")
    }

    @Test fun musicFromElsewhereIsTheListenersAtOnce() {
        val w = World(20_000)
        w.run(1_000)
        w.queue = listOf("own-song-01", "own-song-02"); w.at = 0; w.pos = 0.0
        w.guest.away()
        val acts = w.acts.size
        w.run(200_000)
        assertEquals(acts, w.acts.size)
        assertTrue(w.guest.goesOn)
    }
}
