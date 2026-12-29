package com.prism.music.playback.together

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln

/**
 * A whole party (1.9.1 N6) on a made-up clock: one host and its guests, each with a player that is slow to start, changes
 * speed a while after being asked and reads its playhead badly, on a network that holds messages back, doubles them and
 * swaps them. The rules hold all the way through: never more than 1% of speed, and no seek for less than 200 ms.
 */
class PartyFollowTest {
    private val songs = (0 until 8).map { "song$it" }
    private val lengths = songs.associateWith { 60_000L }.toMutableMap()

    /** A player as a phone's is: [startMs] from being asked to the sound, [lagMs] from a speed to hearing it. */
    private inner class Player(val startMs: Double, val lagMs: Long, val drift: Double = 0.0, val stepMs: Double = 0.0, val noiseMs: Double = 0.0, val r: Random = Random(1)) {
        var index = -1
        var pos = 0.0
        var wants = false
        var silentMs = 0.0
        var refuses = setOf<String>()
        var missing = setOf<String>()
        var canNudge = true
        var asked = 1.0
        var loads = 0; var seeks = 0; var holds = 0
        private val speeds = ArrayDeque<Pair<Double, Double>>()
        var speed = 1.0
        var extraStart = 0.0
        /** Its own copies' lengths, where they aren't the host's. */
        var own = mapOf<String, Long>()
        /** Told not to go on to the next song by itself ([PartyPlayer.stopAtEnd]). */
        var stops = false
        var ended = false
        /** What a load takes on top of a start (the network). */
        var loadMs = 0.0
        /** Where a seek really lands, past where it was asked to. */
        var landsAhead = 0.0
        var lives = setOf<String>()
        var livesSought = 0; var nexts = 0
        /** How long it was heard playing another song than the host. */
        var strayMs = 0.0
        fun length(id: String) = own[id] ?: lengths.getValue(id)
        val id get() = songs.getOrNull(index)
        val refused get() = wants && id in refuses
        val moving get() = wants && silentMs <= 0 && id != null && !refused
        private var t = 0.0

        fun play() { ended = false; if (!wants) { wants = true; silentMs = startMs + extraStart } }
        fun pause() { wants = false }
        fun seek(to: Double) { ended = false; if (id in lives) livesSought++; pos = to.coerceAtLeast(0.0) + landsAhead; if (wants) silentMs = startMs + extraStart; seeks++ }
        fun go(song: Int, at: Double, play: Boolean) { ended = false; index = song; pos = at; wants = play; silentMs = startMs * 2 + extraStart + loadMs }
        fun ask(x: Double) { asked = x; speeds.addLast(t + lagMs to x) }
        fun restoreSpeed() { if (asked != 1.0) ask(1.0) }

        fun advance(ms: Double) {
            t += ms
            while (speeds.isNotEmpty() && speeds.first().first <= t) speed = speeds.removeFirst().second
            if (!wants || id == null || refused) return
            var left = ms
            if (silentMs > 0) { silentMs -= ms; if (silentMs > 0) return; left = -silentMs; silentMs = 0.0 }
            pos += left * speed * (1 + drift)
            if (id in lives) return
            if (pos >= length(id!!)) {
                if (stops) { pos = length(id!!).toDouble(); wants = false; ended = true; return }
                pos -= length(id!!); index++; if (index >= songs.size) { index = songs.size - 1; wants = false } }
        }

        fun reading(): PlayerReading {
            var heard = pos
            if (stepMs > 0) heard = floor(pos / stepMs) * stepMs + stepMs / 2
            if (noiseMs > 0) heard += r.nextGaussian() * noiseMs
            return PlayerReading(id, heard, wants, moving, if (id == null || id in lives) 0 else length(id!!), songs.getOrNull(index + 1), ended = ended, refused = refused)
        }
    }

    private class Net(val baseMs: Double, val jitterMs: Double, val heldMs: Double = 0.0, val doubled: Boolean = false)

    private inner class Device(val player: Player, val net: Net, val joinedAt: Double, seed: Long) {
        val guest = PartyGuest(known = { it !in player.missing }, lengthOf = { lengths[it] ?: 0L }, liveOf = { it in player.lives })
        val inbox = ArrayList<Pair<Double, PartyPlace>>()
        val rnd = Random(seed)
        var nextAt = joinedAt
        var offline = false
        var rough = false
        var live = false
        /** Its connection is back, and nothing has been heard from the host yet. */
        var unheard = false
        /** How wrong its party clock is, in ms. */
        var clockError = 0.0
        var worst = 0.0
        var sum = 0.0; var n = 0
        val log = ArrayList<String>()
    }

    private inner class Party(val host: Player, vararg val devices: Device) {
        var t = 0.0
        val lead = PartyHost()
        var hostNext = 0.0
        var sent = 0
        private var latest: PartyPlace? = null
        private var joined = HashSet<Device>()

        fun ns() = (t * 1e6).toLong()

        private fun send(p: PartyPlace, to: Device) {
            if (to.offline) return
            repeat(if (to.net.doubled) 2 else 1) {
                val late = to.net.baseMs + to.rnd.nextDouble() * to.net.jitterMs + (if (to.rnd.nextInt(100) < 30) to.rnd.nextDouble() * to.net.heldMs else 0.0)
                to.inbox += t + late to p
            }
        }

        fun back(d: Device) { d.offline = false; d.unheard = true; latest?.let { send(it, d) } }

        fun run(ms: Double, measure: Boolean = false) {
            val end = t + ms
            while (t < end) {
                t += 10.0
                host.advance(10.0)
                devices.forEach { it.player.advance(10.0) }
                devices.filter { it.joinedAt <= t && joined.add(it) }.forEach { d -> latest?.let { send(it, d) } }
                if (t >= hostNext) {
                    val place = lead.read(ns(), host.reading(), host.lagMs, nudge = host.canNudge, live = host.id in host.lives)
                    if (lead.speed != host.asked) { host.ask(lead.speed); rule(lead.speed) }
                    place?.let { sent++; latest = it; devices.filter { d -> d in joined }.forEach { d -> send(it, d) } }
                    hostNext = t + lead.nextMs()
                }
                for (d in devices) {
                    if (t < d.joinedAt) continue
                    val due = d.inbox.filter { it.first <= t }.sortedBy { it.first }
                    if (due.isNotEmpty()) { d.inbox.removeAll(due); due.forEach { (_, p) -> d.unheard = false; if (d.guest.onPlace(p)) d.nextAt = t } }
                    if (t >= d.nextAt) { steer(d); d.nextAt = t + d.guest.nextMs() }
                    if (d.player.moving && d.player.id != host.id) d.player.strayMs += 10.0
                    if (measure && d.player.moving && host.moving && d.player.id == host.id) {
                        val off = d.player.pos - host.pos
                        d.worst = maxOf(d.worst, abs(off)); d.sum += off; d.n++
                    }
                }
            }
        }

        private fun rule(x: Double) = assertTrue("speed $x", abs(x - 1) <= 0.01 + 1e-12)

        private fun steer(d: Device) {
            val p = d.player
            val place = d.guest.place
            when (val a = d.guest.read(ns() + (d.clockError * 1e6).toLong(), p.reading(), p.lagMs, p.canNudge, d.rough, d.live, connected = !d.offline && !d.unheard)) {
                PartyGuest.Act.None -> {}
                is PartyGuest.Act.Load -> { p.loads++; p.restoreSpeed(); assertEquals("a live station is loaded from now", a.songId in p.lives, a.positionMs == null); p.go(songs.indexOf(a.songId), a.positionMs ?: 0.0, a.play); d.log += "${t.toLong()} load ${a.songId}" }
                is PartyGuest.Act.Go -> {
                    val to = a.positionMs
                    if (to == null) { p.play(); d.log += "${t.toLong()} play"; return }
                    if (p.wants) assertTrue("a seek for ${p.pos - place!!.positionAt(ns())} ms", abs(p.pos - place.positionAt(ns())) > 200 - d.player.stepMs / 2 - 60)
                    p.restoreSpeed(); p.seek(to); if (!p.wants) p.play(); d.log += "${t.toLong()} go"
                }
                is PartyGuest.Act.Next -> { p.nexts++; p.restoreSpeed(); p.go(p.index + 1, a.positionMs, true); p.silentMs = p.startMs; d.log += "${t.toLong()} next" }
                is PartyGuest.Act.Hold -> { p.holds++; p.restoreSpeed(); p.pause(); a.positionMs?.let { p.pos = it }; d.log += "${t.toLong()} hold" }
                is PartyGuest.Act.Speed -> { rule(a.speed); p.ask(a.speed) }
                PartyGuest.Act.Away -> { p.restoreSpeed(); d.log += "${t.toLong()} away" }
            }
            p.stops = !d.guest.goesOn
            assertEquals("the player is at the speed asked for", d.guest.speed, p.asked, 1e-9)
        }
    }

    private val wifi = Net(2.0, 5.0, heldMs = 100.0)
    private fun device(start: Double = 200.0, lag: Long = 400, drift: Double = 0.0, step: Double = 0.0, noise: Double = 2.0, net: Net = wifi, at: Double = 0.0, seed: Long = 7) =
        Device(Player(start, lag, drift, step, noise, Random(seed)), net, at, seed)
    private fun host(noise: Double = 2.0, step: Double = 0.0) = Player(150.0, 400, 30e-6, step, noise, Random(99)).apply { index = 0; play() }

    private fun assertInStep(d: Device, within: Double = 12.0) {
        assertEquals(d.log.toString(), PartyStep.IN_STEP, d.guest.step)
        assertTrue("measured ${d.n}", d.n > 100)
        assertTrue("worst ${d.worst} ms, mean ${d.sum / d.n}; ${d.log}", d.worst <= within)
    }

    @Test fun everyoneGetsInStepAndStaysThere() {
        val a = device(start = 130.0, drift = -60e-6, seed = 1)
        val b = device(start = 420.0, lag = 900, drift = 80e-6, seed = 2)
        val late = device(start = 250.0, at = 20_000.0, seed = 3)
        val p = Party(host(), a, b, late)
        p.run(40_000.0)
        val seeks = listOf(a, b, late).map { it.player.seeks }
        p.run(15_000.0, measure = true)
        listOf(a, b, late).forEach { assertInStep(it) }
        assertEquals("no seeks once in step", seeks, listOf(a, b, late).map { it.player.seeks })
    }

    /**
     * Up to 200 ms off is taken up by speed alone, either way; well past that, one seek. (By the time a jump shows whole in the
     * mean, speed has taken up some of it: one a little over 200 ms may need no seek either.)
     */
    @Test fun onlyMoreThan200MsIsSought() {
        for ((by, seeks) in listOf(180.0 to 0, -180.0 to 0, 100.0 to 0, 300.0 to 1, -300.0 to 1)) {
            val d = device()
            val p = Party(host(), d)
            p.run(30_000.0)
            val before = d.player.seeks
            d.player.pos += by - (d.player.pos - p.host.pos)
            p.run(25_000.0)
            assertEquals("$by ms off: ${d.log}", seeks, d.player.seeks - before)
            p.run(3_000.0, measure = true)
            assertInStep(d)
        }
    }

    /** An emulator's (and some phones') playhead only moves every 280 ms: the mean still holds, without a seek. */
    @Test fun aPlayheadInBigStepsIsAveraged() {
        val d = device(step = 280.0, noise = 0.0)
        val p = Party(host(noise = 0.0, step = 280.0), d)
        p.run(45_000.0)
        val seeks = d.player.seeks
        p.run(10_000.0, measure = true)
        assertInStep(d, within = 60.0)
        assertEquals(seeks, d.player.seeks)
    }

    @Test fun theNextSongComesByItself() {
        val d = device()
        val p = Party(host(), d)
        p.run(50_000.0)
        val loads = d.player.loads
        p.run(60_000.0)
        assertEquals(1, p.host.index)
        p.run(5_000.0, measure = true)
        assertInStep(d)
        assertEquals("carried over without loading it again: ${d.log}", loads, d.player.loads)
    }

    @Test fun skippingSeekingPausingAndPlaying() {
        val d = device(net = Net(2.0, 5.0, 100.0, doubled = true))
        val p = Party(host(), d)
        fun settled() { p.run(25_000.0); d.worst = 0.0; d.sum = 0.0; d.n = 0; p.run(5_000.0, measure = true); assertInStep(d) }
        p.run(5_000.0)
        p.host.go(3, 0.0, true); settled()
        assertEquals("song3", d.player.id)
        p.host.seek(10_000.0); settled()
        // Quick skips: only the last one counts.
        p.host.go(4, 0.0, true); p.run(150.0); p.host.go(5, 0.0, true); p.run(150.0); p.host.go(6, 0.0, true); settled()
        assertEquals("song6", d.player.id)
        p.host.pause(); p.run(3_000.0)
        assertTrue(!d.player.wants)
        assertEquals(p.host.pos, d.player.pos, 25.0)
        assertEquals(PartyStep.IN_STEP, d.guest.step)
        val holds = d.player.holds
        p.run(20_000.0)
        assertEquals("a pause isn't asked for again and again", holds, d.player.holds)
        // A seek while paused.
        p.host.pos = 5_000.0; p.run(6_000.0)
        assertEquals(5_000.0, d.player.pos, 25.0)
        p.host.play(); settled()
    }

    /** The old song's schedule turning up after the new one's changes nothing. */
    @Test fun messagesOutOfOrderAreOldNews() {
        val g = PartyGuest(known = { true })
        assertTrue(g.onPlace(PartyPlace(5, "b", 0.0, 0, true)))
        assertTrue(!g.onPlace(PartyPlace(4, "a", 30_000.0, 0, true)))
        assertEquals("b", g.place!!.songId)
        assertTrue("the same one again is harmless", g.onPlace(PartyPlace(5, "b", 0.0, 0, true)))
        val d = device(net = Net(2.0, 400.0))
        val p = Party(host(), d)
        for (i in 1..6) { p.host.go(i, 0.0, true); p.run(200.0) }
        p.run(25_000.0); p.run(5_000.0, measure = true)
        assertEquals("song6", d.player.id)
        assertInStep(d)
    }

    @Test fun aSongThatWontPlayHereIsWaitedOut() {
        val d = device()
        d.player.refuses = setOf("song2")
        val p = Party(host(), d)
        p.run(20_000.0)
        p.host.go(2, 0.0, true); p.run(10_000.0)
        assertEquals(PartyStep.OUT_OF_STEP, d.guest.step)
        assertEquals(PartyNote.WONT_PLAY, d.guest.note)
        assertEquals("not tried again and again", 2, d.player.loads)
        p.host.go(3, 0.0, true); p.run(25_000.0); p.run(5_000.0, measure = true)
        assertInStep(d)
        // One only the host has (a file of theirs): its details never come.
        d.player.missing = setOf("song5")
        p.host.go(5, 0.0, true); p.run(10_000.0)
        assertEquals(PartyNote.WONT_PLAY, d.guest.note)
        assertTrue("silent meanwhile", !d.player.wants)
        p.host.go(6, 0.0, true); p.run(30_000.0)
        assertEquals(PartyStep.IN_STEP, d.guest.step)
    }

    @Test fun aSlowGuestCatchesUp() {
        val d = device(start = 1_500.0)
        val p = Party(host(), d)
        p.run(1_000.0)
        assertEquals(PartyStep.CATCHING_UP, d.guest.step)
        p.run(39_000.0); p.run(5_000.0, measure = true)
        assertInStep(d)
        p.host.go(1, 0.0, true); p.run(40_000.0)
        assertEquals(PartyStep.IN_STEP, d.guest.step)
        assertTrue("it learned how slow it is: ${d.log}", d.player.seeks <= 4)
    }

    /** The host's own song runs dry: everyone waits with it, and goes on with it. */
    @Test fun theHostLoads() {
        val d = device()
        val p = Party(host(), d)
        p.run(25_000.0)
        p.host.silentMs = 4_000.0
        p.run(2_000.0)
        assertEquals(PartyNote.HOST_LOADING, d.guest.note)
        assertTrue(!d.player.wants)
        p.run(28_000.0); p.run(4_000.0, measure = true)
        assertInStep(d)
    }

    @Test fun theListenerComesFirst() {
        for (what in listOf<(Player) -> Unit>({ it.pause() }, { it.go(7, 0.0, true) })) {
            val d = device()
            val p = Party(host(), d)
            p.run(20_000.0)
            what(d.player)
            val (wants, id) = d.player.wants to d.player.id
            p.run(3_000.0)
            assertEquals(PartyNote.AWAY, d.guest.note)
            assertEquals("left as the listener has it", wants to id, d.player.wants to d.player.id)
            assertEquals("at its own speed", 1.0, d.player.asked, 0.0)
            p.host.go(2, 0.0, true); p.run(5_000.0)
            assertEquals(wants, d.player.wants)
            assertNotEquals("song2", d.player.id)
            d.guest.rejoin(); d.nextAt = p.t
            p.run(25_000.0); p.run(5_000.0, measure = true)
            assertInStep(d)
        }
        // Play pressed here while the host is paused.
        val d = device()
        val p = Party(host(), d)
        p.run(20_000.0); p.host.pause(); p.run(5_000.0)
        d.player.play(); p.run(4_000.0)
        assertEquals(PartyNote.AWAY, d.guest.note)
        assertTrue(d.player.wants)
    }

    @Test fun backAfterALostConnection() {
        val d = device(drift = 40e-6)
        val p = Party(host(), d)
        p.run(20_000.0)
        d.offline = true
        p.run(5_000.0, measure = true)
        assertInStep(d)
        p.host.go(4, 0.0, true); p.run(10_000.0)
        p.back(d); p.run(25_000.0)
        d.worst = 0.0; d.n = 0; p.run(5_000.0, measure = true)
        assertEquals("song4", d.player.id)
        assertInStep(d)
    }

    /** Gone for longer than the song: it plays on into the next ones by itself, and is put right once it is back. */
    @Test fun aLongDropPlaysOn() {
        val d = device()
        val p = Party(host(), d)
        p.run(30_000.0)
        d.offline = true
        val loads = d.player.loads
        p.run(110_000.0)
        assertEquals("song2", d.player.id)
        assertTrue(d.player.wants)
        assertEquals(loads, d.player.loads)
        assertEquals(PartyNote.LOOKING, d.guest.note)
        assertEquals(1.0, d.player.asked, 0.0)
        p.back(d); p.run(15_000.0); p.run(5_000.0, measure = true)
        assertInStep(d)
    }

    @Test fun aVeryLongIdIsOneSongNotANewOneEveryTime() {
        val h = PartyHost()
        val r = PlayerReading("content://media/external/audio/media/" + "9".repeat(100), 1_000.0, wantsPlay = true, moving = true)
        assertEquals(PartyPlace.MAX_ID, h.read(0, r, 0, nudge = false)!!.songId.length)
        assertEquals(null, h.read(1_000_000, r.copy(positionMs = 1_001.0), 0, nudge = false))
    }

    /** A song that always lands wide isn't sought to pieces: each wait is longer than the last, and it says so. */
    @Test fun seeksBackOff() {
        val d = device()
        lengths["song0"] = 600_000
        val p = Party(host(), d)
        p.run(15_000.0)
        val before = d.player.seeks
        // Each landing is off by something else.
        val r = Random(4)
        repeat(400) { d.player.extraStart = r.nextDouble() * 3_000; d.player.pos += if (it % 10 == 0) 900.0 else 0.0; p.run(100.0) }
        assertTrue("${d.player.seeks - before} seeks in 40 s", d.player.seeks - before <= 7)
    }

    @Test fun withoutFineTuningTheSpeedIsLeftAlone() {
        val d = device(drift = 60e-6)
        d.player.canNudge = false
        val p = Party(host(), d)
        p.run(55_000.0)
        assertEquals(1.0, d.player.asked, 0.0)
        assertTrue(d.player.seeks <= 3)
        val cast = device(); cast.rough = true
        val q = Party(host(), cast)
        q.run(20_000.0)
        assertEquals(PartyStep.IN_STEP, cast.guest.step)
        assertEquals(PartyNote.ROUGH, cast.guest.note)
        assertEquals(1.0, cast.player.asked, 0.0)
    }

    /** A host whose output can't change speed: the schedule follows it, and the guests follow the schedule. */
    @Test fun aHostWithoutFineTuningIsFollowed() {
        val d = device()
        val h = Player(150.0, 400, 300e-6, 0.0, 2.0, Random(99)).apply { index = 0; canNudge = false; play() }
        val p = Party(h, d)
        p.run(40_000.0); p.run(15_000.0, measure = true)
        assertEquals(1.0, h.asked, 0.0)
        assertInStep(d, 15.0)
    }

    /** Off Wi-Fi's clock by a few ms: that much out of step, and no hunting. */
    @Test fun aClockAFewMsOffShowsNoHunting() {
        val d = device(noise = 1.0)
        d.clockError = 4.0
        val p = Party(host(), d)
        p.run(40_000.0); p.run(15_000.0, measure = true)
        assertInStep(d, 14.0)
    }

    /** A guest's copy that ends early: silent until the host's is over, never the next song ahead of everyone. */
    @Test fun aShorterCopyWaitsForTheHost() {
        for (shorter in listOf(400L, 6_000L)) {
            val d = device()
            d.player.own = mapOf("song0" to 60_000L - shorter)
            val p = Party(host(), d)
            p.run(60_100.0 - shorter)
            val loads = d.player.loads
            p.run(shorter - 200.0)
            assertEquals("song0", p.host.id); assertEquals("song0", d.player.id)
            assertTrue("silent", !d.player.moving)
            if (shorter > 1_000) assertEquals(PartyNote.HOST_LOADING, d.guest.note)
            p.run(1_500.0)
            assertEquals("song1", d.player.id)
            assertTrue(d.player.moving)
            assertEquals("its own next song, not loaded again", loads, d.player.loads)
            p.run(20_000.0); p.run(4_000.0, measure = true)
            assertInStep(d)
            assertEquals("the next song was never heard early", 0.0, d.player.strayMs, 350.0)
        }
        // One that is longer is moved on with the host, not heard out.
        val long = device()
        long.player.own = mapOf("song0" to 62_500L)
        val q = Party(host(), long)
        q.run(61_200.0)
        assertEquals("song1", q.host.id); assertEquals("song1", long.player.id)
        // With the connection gone it goes on by itself, also when the end came before anyone knew.
        val gone = device()
        gone.player.own = mapOf("song0" to 55_000L)
        val r = Party(host(), gone)
        r.run(57_000.0)
        assertTrue(!gone.player.moving)
        gone.offline = true
        r.run(10_000.0)
        assertEquals("song1", gone.player.id); assertTrue(gone.player.moving)
        r.back(gone); r.run(25_000.0); r.run(4_000.0, measure = true)
        assertInStep(gone)
    }

    /** It went on by itself, rightly, but the host stopped at the very end: silent a moment later, not the next song alone. */
    @Test fun aHostThatDoesntGoOnIsntLeftBehind() {
        val g = PartyGuest(known = { true })
        val s = 1_000_000_000L
        g.onPlace(PartyPlace(1, "a", 0.0, 0, true, lengthMs = 60_000))
        fun on(ns: Long, pos: Double) = g.read(ns, PlayerReading("a", pos, true, true, 60_000, "b"), 0, true)
        on(0, 0.0)
        for (i in 1..590) on(i * s / 10, i * 100.0)
        assertTrue(g.goesOn)
        var held: PartyGuest.Act? = null
        for (i in 1..30) { val a = g.read(60 * s + i * s / 10, PlayerReading("b", i * 100.0, held == null, held == null, 60_000, "c"), 0, true); if (a != PartyGuest.Act.None) { assertEquals(null, held); held = a; assertTrue("after ${i * 100} ms", i in 10..13) } }
        assertEquals(PartyGuest.Act.Hold(0.0), held)
        assertEquals(PartyNote.HOST_LOADING, g.note)
    }

    /** The first song took 4 s to come over the network: the next seek isn't aimed 4 s ahead for it. */
    @Test fun aSlowLoadIsNoLessonForASeek() {
        val d = device()
        lengths["song0"] = 600_000
        d.player.loadMs = 4_000.0
        val p = Party(host(), d)
        p.run(60_000.0)
        for (to in listOf(100_000.0, 30_000.0)) {
            val before = d.player.seeks
            p.host.seek(to); p.run(3_000.0)
            assertEquals("${d.log}", 1, d.player.seeks - before)
            assertTrue("${d.player.pos - p.host.pos} ms off after the first seek", abs(d.player.pos - p.host.pos) < 200)
            p.run(25_000.0)
        }
    }

    /** A copy that lands ahead however early it is aimed: left as it is after a few tries, and said so; tried again for the next. */
    @Test fun aCopyThatAlwaysLandsAheadIsntSoughtForEver() {
        val d = device()
        songs.forEach { lengths[it] = 600_000 }
        d.player.landsAhead = 1_200.0
        val p = Party(host(), d)
        // (Loads land right; something puts it off, and every seek is in vain.)
        p.run(20_000.0); d.player.pos += 1_500.0
        p.run(90_000.0)
        val seeks = d.player.seeks
        assertTrue("$seeks seeks", seeks in 3..8)
        p.run(180_000.0)
        assertEquals("no more of them", seeks, d.player.seeks)
        assertEquals(PartyStep.OUT_OF_STEP, d.guest.step)
        p.host.seek(5_000.0); p.run(2_000.0)
        assertTrue("the host sought: tried again", d.player.seeks > seeks)
        d.player.landsAhead = 0.0
        p.host.go(1, 0.0, true); p.run(30_000.0); p.run(4_000.0, measure = true)
        assertInStep(d)
    }

    @Test fun aLiveStationIsNeverSought() {
        val d = device()
        d.player.lives = setOf("song2")
        val p = Party(host().apply { lives = setOf("song2") }, d)
        p.run(20_000.0)
        val seeks = d.player.seeks
        p.host.go(2, 0.0, true); p.run(20_000.0)
        assertEquals(PartyStep.IN_STEP, d.guest.step)
        p.host.pause(); p.run(5_000.0)
        assertTrue(!d.player.wants)
        p.host.play(); p.run(20_000.0)
        assertTrue("playing again", d.player.moving)
        assertEquals("${d.log}", 0, d.player.livesSought)
        assertEquals(seeks, d.player.seeks)
        assertEquals(PartyStep.IN_STEP, d.guest.step)
    }

    /** The party clock measured afresh (the device slept, a new connection): an hour back or on, and in step again. */
    @Test fun aClockMeasuredAfreshIsTakenUp() {
        for (off in listOf(3_600_000.0, -20_000.0, 40.0)) {
            val d = device()
            songs.forEach { lengths[it] = 7_200_000 }
            val p = Party(host(), d)
            p.t = 10_000_000.0 // (so the clock can read an hour less)
            d.clockError = off
            p.run(40_000.0)
            d.player.pos = p.host.pos + off.coerceAtLeast(-p.host.pos)
            d.clockError = 0.0
            d.guest.retimed(); d.nextAt = p.t
            p.run(25_000.0); p.run(4_000.0, measure = true)
            assertInStep(d)
        }
    }

    /** Time going back leaves nothing of the old time in the keeper: what it asks for next goes by the new readings alone. */
    @Test fun theKeeperCopesWithTimeGoingBack() {
        val k = StepKeeper()
        val s = 1_000_000_000L
        fun feed(from: Long, off: Double): StepKeeper.Verdict? { var v: StepKeeper.Verdict? = null; for (i in 0..10) { k.add(from + i * s / 5, off, 0); val d = k.decide(from + i * s / 5, 0, true); if (d is StepKeeper.Verdict.Speed) v = d }; return v }
        assertTrue((feed(1_000 * s, 60.0) as StepKeeper.Verdict.Speed).speed < 1)
        assertTrue("behind now: faster, at once", (feed(10 * s, -60.0) as StepKeeper.Verdict.Speed).speed > 1)
        assertEquals("and how far off it is goes by the new readings", -60.0 + (k.speed - 1) * 2_000, k.error(12 * s)!!, 25.0)
    }

    /** Already playing the host's song when it came in: the listener's pause counts here too. */
    @Test fun aPauseCountsWhereNothingHadToBeAsked() {
        val d = device()
        d.player.go(0, 0.0, true)
        val p = Party(host(), d)
        p.run(10_000.0)
        assertEquals(0, d.player.loads)
        d.player.pause(); p.run(3_000.0)
        assertTrue(!d.player.wants)
        assertEquals(PartyNote.AWAY, d.guest.note)
    }

    /** Steady playing sends nothing but the start and its two corrections, and looks twice a second at most. */
    @Test fun itIsQuietOnceInStep() {
        val d = device(noise = 1.0)
        val p = Party(host(noise = 1.0), d)
        p.run(20_000.0)
        val sent = p.sent
        assertTrue("$sent schedules", sent in 1..4)
        p.run(20_000.0)
        assertEquals(sent, p.sent)
        assertTrue(d.guest.nextMs() >= 250)
        assertTrue(p.lead.nextMs() >= 250)
        p.host.pause(); p.run(2_000.0)
        assertTrue(d.guest.nextMs() >= 1_000)
        assertTrue(p.lead.nextMs() >= 1_000)
    }
}
