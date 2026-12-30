package desktop.player

import com.prism.music.data.model.Song
import com.prism.music.data.prefs.CrossfadeCurve
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The player in a Listen together session (1.9.1 N6, [PlayerController.setParty]): 1× and its own pitch, nudged in place by
 * 1% at most, no blends, and the listener's settings back afterwards. Volume 0, a stand-in output at 4× real time.
 */
class PartyPlayerTest {
    @Volatile private var prefs = PlayerPrefs(spatial = false)
    private val players = ArrayList<DesktopPlayer>()
    @After fun close() = players.forEach { it.close() }

    private fun player(opener: TrackOpener, songForVideo: (Song) -> Song? = { null }) = DesktopPlayer(
        opener, NullOutput(paced = true, bufferFrames = 4800, speed = 4.0), initialVolume = 0f, skipAfterFailureMs = 100,
        tickMs = 50, watch = false, prefs = { prefs }, songForVideo = songForVideo,
    ).also { players += it; assertEquals("tests are silent", 0f, it.engine.volume) }

    private fun await(what: String, cond: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!cond()) { if (System.nanoTime() > until) throw AssertionError("timed out waiting for: $what"); Thread.sleep(5) }
    }

    private fun song(id: String, seconds: Int = 32) = Song(id, "Made-up $id", durationSec = seconds)
    private val left = Triple(0.5f, 0f, 32.0)
    private val right = Triple(0f, 0.5f, 32.0)
    private val crossfade = MixSettings(on = true, seconds = 3, auto = false, keepAlbums = false, curve = CrossfadeCurve.EQUAL_POWER, skipBlend = true)

    private fun bothHeard(pcm: FloatArray) = (0 until pcm.size / 2).count { pcm[2 * it] > 1e-4f && pcm[2 * it + 1] > 1e-4f }

    @Test fun theListenersSpeedPitchAndBlendsWaitAndComeBack() {
        prefs = PlayerPrefs(spatial = false, speed = 1.5f, semitones = 3, skipSilence = true, mix = crossfade)
        val p = player(CrossfadePlayerTest.SideOpener(mapOf("a" to left, "b" to right, "c" to left)))
        val cap = PlayerTest.Capture(p.engine).also { p.engine.taps += it }
        p.playQueue(listOf(song("a"), song("b"), song("c")))
        await("the listener's own 1.5x") { p.state.value.playing && p.state.value.speed == 1.5f }

        p.setParty(true)
        await("1x") { p.state.value.speed == 1f }
        // Near the first song's end: it runs out and the next one starts, with no blend; a skip doesn't blend either.
        p.seekTo(27_000)
        await("no blend planned, then the next song") { p.state.value.index == 1 && p.positionNow() > 500 }
        assertEquals(-1L, p.state.value.crossfadeAtMs)
        p.next()
        await("the third song") { p.state.value.index == 2 && p.positionNow() > 500 }
        // (At 1.5x before the session only the first song was heard, so anything heard together came in it.)
        assertEquals("no two songs heard at once", 0, bothHeard(cap.samples()))
        assertEquals("the settings themselves weren't touched", 1.5f, prefs.speed)

        p.setParty(false)
        await("the listener's 1.5x again") { p.state.value.speed == 1.5f }
        p.previous(); p.skipTo(0)
        await("the first song") { p.state.value.index == 0 && p.positionNow() > 300 }
        p.seekTo(25_000)
        await("its blend is planned again") { p.state.value.crossfadeAtMs > 0 }
    }

    /** The nudge is made in what plays: no seek, nothing loaded again, no gap, and the song's time runs by just that much. */
    @Test fun aNudgeIsHeardInPlace() {
        val opener = CrossfadePlayerTest.SideOpener(mapOf("a" to Triple(0.5f, 0.5f, 200.0)))
        val p = player(opener)
        val cap = PlayerTest.Capture(p.engine).also { p.engine.taps += it }
        p.partySpeed(1.01) // no session: nothing
        p.playQueue(listOf(song("a", 200)))
        await("playing") { p.state.value.playing && p.positionNow() > 300 }
        p.setParty(true, following = true)
        p.partySpeed(1.01)
        await("a while at it") { cap.frames() > 48000 * 24 }
        val blocks = synchronized(cap) { cap.blocks.toList() }
        val a = blocks.first { it.first >= 48000 * 12 }; val z = blocks.last()
        assertEquals("1% faster", 1.01, (z.third - a.third) / 1e6 / ((z.first - a.first) / 48000.0), 0.001)
        assertEquals("opened once", listOf("a@0"), opener.opens.toList())
        val pcm = cap.samples()
        val quiet = (4800 until pcm.size / 2 - 4800).count { pcm[2 * it] < 0.3f }
        assertEquals("no gap in the sound", 0, quiet)
        assertTrue("it knows when a nudge is heard", p.speedLagMs in 1..60_000)
        p.setParty(false)
        val from = cap.frames()
        await("more") { cap.frames() > from + 48000 * 12 }
        val late = synchronized(cap) { cap.blocks.filter { it.first >= from + 48000 * 6 } }
        assertEquals("1x again", 1.0, (late.last().third - late.first().third) / 1e6 / ((late.last().first - late.first().first) / 48000.0), 0.001)
    }

    /** A guest's song that won't play stays where it is: the host says what's next. The host's own goes on as ever. */
    @Test fun aGuestsFailingSongIsWaitedOut() {
        fun broken() = CrossfadePlayerTest.SlowOpener(CrossfadePlayerTest.SideOpener(mapOf("b" to right)), broken = setOf("a"))
        val guest = player(broken())
        guest.setParty(true, following = true)
        guest.playQueue(listOf(song("a"), song("b")))
        await("it says it won't play") { guest.state.value.skipping }
        assertEquals(0, guest.state.value.index)
        assertNull("no message of its own: the session says it", guest.state.value.error)
        // (Longer than the skip would have taken, by the player's own clock of ticks: it would have moved on by now.)
        Thread.sleep(600)
        assertEquals("still there", 0, guest.state.value.index)
        guest.playQueue(listOf(song("b")))
        await("the host's next song plays") { guest.state.value.current?.id == "b" && guest.positionNow() > 200 }
        assertFalse(guest.state.value.skipping)

        val host = player(broken())
        host.setParty(true)
        host.playQueue(listOf(song("a"), song("b")))
        await("the host skips it") { host.state.value.index == 1 && host.positionNow() > 200 }
    }

    /** Review 6: everyone hears the same thing, so a music video plays as itself in a session, whatever "Songs everywhere" says. */
    @Test fun aVideoPlaysAsItselfInASession() {
        prefs = PlayerPrefs(spatial = false, songsEverywhere = true)
        val opener = CrossfadePlayerTest.SideOpener(mapOf("vid" to left, "aud" to right))
        val p = player(opener) { v -> if (v.id == "vid") song("aud") else null }
        p.setParty(true, following = true)
        p.playQueue(listOf(song("vid").copy(isVideo = true)))
        await("the video") { p.positionNow() > 300 }
        assertEquals(listOf("vid@0"), opener.opens.toList())
        p.setParty(false)
        p.playQueue(listOf(song("vid").copy(isVideo = true)))
        await("the song in its place, out of the session") { opener.opens.any { it.startsWith("aud@") } }
    }

    /** Review 6: a guest goes by the host's order, so its Repeat waits; the listener's choice shows all along and is back after. */
    @Test fun aGuestsRepeatWaitsAndComesBack() {
        val p = player(CrossfadePlayerTest.SideOpener(mapOf("a" to Triple(0.5f, 0f, 4.0), "b" to right)))
        p.setRepeat(RepeatMode.ONE)
        p.setParty(true, following = true)
        p.playQueue(listOf(song("a", 4), song("b")))
        await("on to the next song at the first one's end, as the host's order has it") { p.state.value.index == 1 }
        assertEquals("the listener's choice still shows", RepeatMode.ONE, p.state.value.repeat)
        p.setRepeat(RepeatMode.ALL)
        await("the listener's new choice shows") { p.state.value.repeat == RepeatMode.ALL }
        p.setRepeat(RepeatMode.ONE)
        p.setParty(false)
        p.playQueue(listOf(song("a", 4), song("b")))
        await("played once") { p.positionNow() > 3_000 }
        await("and again: Repeat one is back") { p.positionNow() in 1..2_000 }
        assertEquals(0, p.state.value.index)
        assertEquals(RepeatMode.ONE, p.state.value.repeat)
    }

    /** Review 6: the host's song that wouldn't play here is let go when the session ends: paused, and Play tries it again. */
    @Test fun aSongWaitedOutIsLetGoAfterTheSession() {
        var broken = true
        val opener = object : TrackOpener {
            val inner = CrossfadePlayerTest.SideOpener(mapOf("a" to left, "b" to right))
            override fun open(song: Song, startMs: Long, key: Long): Track {
                if (broken && song.id == "a") throw java.io.IOException("made-up failure")
                return inner.open(song, startMs, key)
            }
            override fun forget(song: Song, refused: Boolean, unavailable: Boolean) {}
        }
        val guest = player(opener)
        guest.setParty(true, following = true)
        guest.playQueue(listOf(song("a"), song("b")))
        await("waited out") { guest.state.value.skipping }
        guest.setParty(false)
        await("let go") { !guest.state.value.skipping }
        assertFalse("paused", guest.state.value.playing)
        assertEquals("where it was", 0, guest.state.value.index)
        broken = false
        guest.play()
        await("Play opens it again") { guest.state.value.playing && guest.positionNow() > 200 }
        assertEquals(0, guest.state.value.index)
    }

    /** Review 8: a guest told to stop at the song's end waits there, silent; a host isn't told so, and goes on. */
    @Test fun aGuestStopsAtTheSongsEnd() {
        val p = player(CrossfadePlayerTest.SideOpener(mapOf("a" to Triple(0.5f, 0f, 4.0), "b" to right)))
        p.setParty(true, following = true)
        p.partyStopAtEnd(true)
        p.playQueue(listOf(song("a", 4), song("b")))
        await("at its end") { p.state.value.ended }
        assertEquals(0, p.state.value.index)
        assertFalse(p.state.value.playing)
        p.partyStopAtEnd(false)
        p.skipTo(1)
        await("on when told") { p.state.value.index == 1 && p.positionNow() > 200 }

        val host = player(CrossfadePlayerTest.SideOpener(mapOf("a" to Triple(0.5f, 0f, 4.0), "b" to right)))
        host.setParty(true)
        host.partyStopAtEnd(true)
        host.playQueue(listOf(song("a", 4), song("b")))
        await("the host goes on") { host.state.value.index == 1 && host.positionNow() > 200 }
    }

    /** Review 7: [PlayerController.placed] says when a start or seek asked for has been carried out and is what it reads. */
    @Test fun whatWasAskedIsCountedOnceItIsDone() {
        val p = player(CrossfadePlayerTest.SideOpener(mapOf("a" to Triple(0.5f, 0f, 60.0))))
        val before = p.placed
        p.playQueue(listOf(song("a", 60)))
        p.seekTo(30_000)
        await("both done") { p.placed == before + 2 }
        assertTrue(p.positionNow() >= 30_000)
    }

    /** Review 2nd round, 7: a guest loads the host's song paused without a moment of it heard, with the pause fade on too. */
    @Test fun aSongLoadedPausedIsNeverHeard() {
        prefs = PlayerPrefs(spatial = false, pauseFade = true)
        val p = player(CrossfadePlayerTest.SideOpener(mapOf("a" to Triple(0.5f, 0.5f, 60.0))))
        val cap = PlayerTest.Capture(p.engine).also { p.engine.taps += it }
        p.setParty(true, following = true)
        val here = desktop.connect.PartyPlayerHere(p, { 0 }, {}, System::nanoTime)
        here.load(listOf(song("a", 60)), 5_000.0, play = false)
        await("loaded") { p.state.value.current?.id == "a" && !p.state.value.buffering }
        Thread.sleep(500)
        assertFalse(p.state.value.playing)
        val loud = cap.samples().count { kotlin.math.abs(it) > 1e-3f }
        assertEquals("nothing heard", 0, loud)
        here.go(5_000.0)
        await("then it plays") { p.positionNow() > 5_300 }
    }

    /** Review 2nd round, 8: a guest plays the host's queue as it is, an explicit song too (as the phone does), whatever its own filter. */
    @Test fun aGuestPlaysTheHostsExplicitSong() {
        prefs = PlayerPrefs(spatial = false, explicit = com.prism.music.data.prefs.ExplicitContent.SKIP)
        val p = player(CrossfadePlayerTest.SideOpener(mapOf("x" to left, "b" to right)))
        p.setParty(true, following = true)
        desktop.connect.PartyPlayerHere(p, { 0 }, {}, System::nanoTime).load(listOf(song("x").copy(explicit = true), song("b")), 0.0, play = true)
        await("playing") { p.state.value.playing && p.positionNow() > 300 }
        assertEquals("x", p.state.value.current?.id)
        assertNull(p.state.value.error)
    }

    /** Review 3rd round, 2: a guest's player takes the host's queue in its order, even with Shuffle just turned on and "Keep shuffle on". */
    @Test fun theHostsQueueIsNeverShuffledHere() {
        prefs = PlayerPrefs(spatial = false, keepShuffle = true)
        val ids = listOf("a", "b", "c", "d", "e", "f")
        val p = player(CrossfadePlayerTest.SideOpener(ids.associateWith { left }))
        p.setParty(true, following = true)
        p.playQueue(ids.map { song(it) })
        await("playing") { p.state.value.playing }
        // Shuffle asked for while the player is busy: on by the time the load is carried out, not yet in what it shows.
        val busy = Thread { p.callOnPlayer { Thread.sleep(400) } }.apply { start() }
        Thread.sleep(100)
        p.setShuffle(true)
        desktop.connect.PartyPlayerHere(p, { 0 }, {}, System::nanoTime).load(ids.map { song(it) }, 0.0, play = true)
        busy.join()
        await("the host's first song") { p.state.value.current?.id == "a" && p.state.value.queueKey > 1 && !p.state.value.buffering }
        assertFalse(p.state.value.shuffle)
        assertEquals(listOf(1, 2, 3, 4, 5), p.state.value.coming)
    }

    /** A party by link (#423) takes the queue's place: the listener's comes back as it was, order and all, paused. */
    @Test fun theListenersQueueIsPutBackAsItWas() {
        val ids = listOf("a", "b", "c", "d", "e")
        val p = player(CrossfadePlayerTest.SideOpener(ids.associateWith { left } + mapOf("x" to right, "y" to right)))
        assertNull("nothing on", p.keep())
        p.playQueue(ids.map { song(it) }, 2)
        p.setShuffle(true); p.setRepeat(RepeatMode.ALL)
        await("playing") { p.state.value.shuffle && p.state.value.repeat == RepeatMode.ALL && p.positionNow() > 1_000 }
        val order = p.playOrder()
        val kept = p.keep()!!
        assertTrue("${kept.positionMs}", kept.positionMs >= 1_000)
        val key = p.state.value.queueKey
        p.setParty(true, following = true)
        p.partyLoad(listOf(song("x"), song("y")), 0, play = true)
        await("the party's song") { p.state.value.current?.id == "x" && p.positionNow() > 300 }
        assertEquals("one newer", key + 1, p.state.value.queueKey)
        p.setParty(false)
        p.putBack(kept, key + 1)
        await("their own again") { p.state.value.current?.id == "c" }
        assertEquals(ids, p.state.value.queue.map { it.id })
        assertEquals(order, p.playOrder())
        assertEquals(RepeatMode.ALL, p.state.value.repeat)
        assertFalse(p.state.value.playing)
        await("where it was") { p.positionNow() in kept.positionMs - 50..kept.positionMs + 50 }
        // Something put on since stays.
        p.playQueue(listOf(song("y")))
        await("the listener's choice") { p.state.value.current?.id == "y" }
        p.putBack(kept, key + 1)
        assertEquals("y", p.callOnPlayer { p.state.value.current?.id })
        // Asked for more queues than there were: the one put back is newer than all of them.
        val far = p.state.value.queueKey + 3
        p.putBack(kept, far)
        await("their own once more") { p.state.value.current?.id == "c" }
        assertEquals(far + 1, p.state.value.queueKey)
    }
}
