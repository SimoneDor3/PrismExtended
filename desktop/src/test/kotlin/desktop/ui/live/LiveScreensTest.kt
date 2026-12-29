package desktop.ui.live

import com.prism.music.R
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.sync.live.LiveKind
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveState
import com.prism.music.sync.live.LiveWhy
import com.prism.music.tr
import desktop.os.MediaButton
import desktop.player.PlayerState
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.player.PlayerTestKit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import androidx.compose.runtime.snapshots.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.9.1 (I379): what this computer's windows show of the phone, and what their buttons ask of it. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class LiveScreensTest {
    private val remote = FakeLive()
    private val here = MutableStateFlow(PlayerState())
    private val shown = MutableStateFlow(true)
    private val mine = PlayerState(queue = listOf(PlayerTestKit.songA), index = 0, durationMs = 200_000)

    private fun TestScope.screens(shift: (String) -> Long = { 0L }): LiveScreens {
        val s = LiveScreens(remote, here, backgroundScope, shift) { testScheduler.currentTime }
        backgroundScope.launch { s.follow(shown) }
        runCurrent()
        return s
    }

    private fun TestScope.says(state: LiveState) { remote.state.value = state; runCurrent() }
    private fun TestScope.pc(state: PlayerState) { here.value = state; runCurrent() }
    private fun TestScope.now(at: Long = 60_000, length: Long = 200_000, volume: Int? = 40, speed: Float = 1f) =
        LiveKit.now(at = at, length = length, volume = volume, speed = speed, since = testScheduler.currentTime)

    // ------------------------------------------------------------ What's shown

    @Test fun nothingPlaysAnywhere() = runTest {
        val s = screens()
        assertFalse(s.bar || s.also || s.there)
        assertNull(s.away)
    }

    @Test fun thePhonesSongHasTheBarWhileNothingPlaysHere() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        assertTrue(s.bar && s.there)
        assertEquals("Northern Lights", s.away!!.state.current!!.title)
        assertEquals("Ada's phone", s.away!!.device)
        assertEquals(listOf("Paper Lanterns", "Slow Light", "Demo take 3"), s.away!!.coming.map { it.title })
        // Paused there, it stays as long as the link says so.
        says(LiveState.Elsewhere(LiveKit.now(playing = false)))
        assertTrue(s.bar)
        assertFalse(s.away!!.state.playing)
    }

    @Test fun startingToPlayHereTakesTheBarAtOnce() = runTest {
        val s = screens()
        pc(mine)
        says(LiveState.Elsewhere(now()))
        assertTrue("paused here, the phone's song is shown", s.bar)
        // The link still says Elsewhere.
        pc(mine.copy(playing = true))
        assertFalse(s.bar)
        says(LiveState.Also(now()))
        assertTrue(s.also && !s.bar && s.there)
    }

    @Test fun betweenTwoSongsNothingFlickers() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        says(LiveState.None)
        advanceTimeBy(800)
        assertTrue(s.bar)
        says(LiveState.Elsewhere(LiveKit.now(LiveKit.coming[0])))
        advanceTimeBy(3_000)
        assertTrue(s.bar)
        assertEquals("Paper Lanterns", s.away!!.song.title)
        // Really gone: the bar goes back.
        says(LiveState.None)
        advanceTimeBy(LiveScreens.GAP_MS + 10)
        assertFalse(s.bar || s.there)
    }

    @Test fun thePhonesSongLeavesAtOnceWhenSomethingPlaysHereInTheGap() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        says(LiveState.None)
        pc(mine.copy(playing = true))
        assertFalse(s.bar || s.there)
    }

    @Test fun backOnScreenWhatWasShownWaitsForThePhone() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        // Minimized, the link lets go of the phone.
        shown.value = false; runCurrent()
        says(LiveState.None)
        advanceTimeBy(600_000)
        assertTrue(s.bar)
        shown.value = true; runCurrent()
        advanceTimeBy(2_000)
        assertTrue("it's being looked for", s.bar)
        advanceTimeBy(LiveScreens.BACK_MS)
        assertFalse("not found", s.bar)
    }

    // ------------------------------------------------------------ Its place and volume

    @Test fun itsPlaceRunsByItselfAndASeekHolds() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        val a = s.away!!
        advanceTimeBy(2_500)
        assertEquals(62_500, a.position())
        a.seekTo(120_000)
        runCurrent()
        assertEquals(listOf("seek 120000"), remote.asked)
        advanceTimeBy(500)
        assertEquals("it runs on from there", 120_500, a.position())
        says(LiveState.Elsewhere(now(at = 119_900)))
        assertEquals("its own clock counts again", 119_900, a.position())
        a.seekTo(999_000); runCurrent()
        assertEquals("seek 200000", remote.asked.last())
    }

    @Test fun aSeekThatFailedGoesBackAndSaysWhy() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now(speed = 0f)))
        remote.answer = LiveResult.Failed(LiveWhy.NO_ANSWER)
        s.away!!.seekTo(120_000); runCurrent()
        assertEquals(60_000, s.away!!.position())
        assertEquals(tr(R.string.live_no_answer, "Ada's phone"), s.message)
        advanceTimeBy(LiveScreens.SAID_MS + 10)
        assertNull(s.message)
    }

    @Test fun withItsLengthUnknownThereIsNowhereToGo() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now(length = 0)))
        val a = s.away!!
        assertFalse(a.lengthKnown)
        a.seekTo(10_000); a.seekBy(5_000); runCurrent()
        assertEquals(emptyList<String>(), remote.asked)
        advanceTimeBy(1_000)
        assertEquals("the time played still runs", 61_000, a.position())
    }

    @Test fun aRefusedVolumeGoesBackAtOnce() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        val a = s.away!!
        remote.answer = LiveResult.Failed(LiveWhy.REFUSED)
        a.setVolume(0.7f)
        assertEquals(0.7f, a.volume, 0.001f)
        runCurrent()
        assertEquals(0.4f, a.volume, 0.001f)
        // It can be asked again.
        remote.answer = LiveResult.Done
        a.setVolume(0.7f); runCurrent()
        assertEquals(listOf("volume 70", "volume 70"), remote.asked)
        assertEquals("held until its next report", 0.7f, a.volume, 0.001f)
        says(LiveState.Elsewhere(now(volume = 70)))
        advanceTimeBy(AwayPlayer.SETTLE_MS + 10)
        assertEquals(0.7f, a.volume, 0.001f)
    }

    @Test fun muteAndBack() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        s.away!!.toggleMute(); runCurrent()
        s.away!!.toggleMute(); runCurrent()
        assertEquals(listOf("volume 0", "volume 40"), remote.asked)
        // Without a volume of its own there's nothing to turn.
        says(LiveState.Elsewhere(now(volume = null)))
        s.away!!.setVolume(0.9f); runCurrent()
        assertEquals(2, remote.asked.size)
    }

    @Test fun itsOwnLyricTimingFollowsTheSong() = runTest {
        val s = screens { id -> if (id == "s1") 300L else 0L }
        says(LiveState.Elsewhere(now()))
        assertEquals(300, s.away!!.lyricShift)
        says(LiveState.Elsewhere(LiveKit.now(LiveKit.file)))
        assertEquals(0, s.away!!.lyricShift)
    }

    @Test fun lyricsWaitForTheSongsLength() = runTest {
        val lengths = mutableListOf<Int>()
        val loader = LyricsLoader { lengths += it.durationSec; Lyrics(PlayerTestKit.lyrics.source, true, PlayerTestKit.lyrics.lines) }
        val s = screens()
        says(LiveState.Elsewhere(now(length = 0)))
        val found = async { s.away!!.lyrics(loader).load(s.away!!.song) }
        advanceTimeBy(1_000)
        assertEquals(emptyList<Int>(), lengths)
        says(LiveState.Elsewhere(now()))
        Snapshot.sendApplyNotifications(); runCurrent()
        assertEquals(listOf(200), lengths)
        assertEquals(PlayerTestKit.lyrics.lines, found.await()!!.lines)
        // A station never says: not waited for longer than a moment.
        says(LiveState.Elsewhere(now(length = 0)))
        val station = async { s.away!!.lyrics(loader).load(s.away!!.song) }
        advanceTimeBy(AwayPlayer.LENGTH_WAIT_MS + 10)
        assertEquals(listOf(200, 0), lengths)
        station.await()
        // An episode has none.
        says(LiveState.Elsewhere(LiveKit.now(LiveKit.song.copy(kind = LiveKind.EPISODE))))
        assertNull(s.away!!.lyrics(loader).load(s.away!!.song))
        assertEquals(2, lengths.size)
    }

    @Test fun lyricsAreForTheSongAskedAboutWhenThePhoneMovesOn() = runTest {
        val asked = mutableListOf<Pair<String, Int>>()
        val loader = LyricsLoader { asked += it.title to it.durationSec; Lyrics(PlayerTestKit.lyrics.source, true, PlayerTestKit.lyrics.lines) }
        val s = screens()
        // A song just starting, its length not said yet, and the phone goes on to another: the first isn't looked up
        // without its length (what's found is kept).
        says(LiveState.Elsewhere(now(length = 0)))
        val first = async { s.away!!.lyrics(loader).load(s.away!!.song) }
        runCurrent()
        says(LiveState.Elsewhere(LiveKit.now(LiveKit.song.copy(id = "s2", title = "Slow Light"))))
        Snapshot.sendApplyNotifications(); runCurrent()
        assertNull(first.await())
        assertEquals(emptyList<Pair<String, Int>>(), asked)
        // A song asked about just as an episode comes on isn't taken for one, and the other way round.
        val song = s.away!!.song
        says(LiveState.Elsewhere(LiveKit.now(LiveKit.song.copy(id = "e1", kind = LiveKind.EPISODE))))
        val episode = s.away!!.song
        assertEquals(PlayerTestKit.lyrics.lines, s.away!!.lyrics(loader).load(song)!!.lines)
        assertEquals(listOf("Slow Light" to 200), asked)
        says(LiveState.Elsewhere(now()))
        assertNull(s.away!!.lyrics(loader).load(episode))
        assertEquals(1, asked.size)
    }

    // ------------------------------------------------------------ Its buttons

    @Test fun theButtonsActThere() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        val a = s.away!!
        a.togglePlay(); a.next(); a.previous(); a.playComing(1); a.playComing(9); runCurrent()
        says(LiveState.Elsewhere(LiveKit.now(playing = false)))
        a.togglePlay(); runCurrent()
        assertEquals(listOf("pause", "next", "previous", "coming 1 Slow Light", "play"), remote.asked)
        assertTrue(a.canLike)
        says(LiveState.Elsewhere(LiveKit.now(LiveKit.file)))
        assertFalse("a file on the phone has no like", a.canLike)
    }

    @Test fun whatAButtonSaysWhenItFails() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        // Gone (the screen shows it itself): nothing to say.
        remote.answer = LiveResult.Failed(LiveWhy.GONE)
        s.away!!.next(); runCurrent()
        assertNull(s.message)
        remote.answer = LiveResult.Failed(LiveWhy.REFUSED)
        s.away!!.next(); runCurrent()
        assertEquals(tr(R.string.live_not_now), s.message)
    }

    @Test fun playHereMovesThenSaysSo() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        remote.moving = CompletableDeferred()
        var movingThen: Boolean? = null
        s.playHere { movingThen = s.moving }
        s.playHere { throw AssertionError("pressed twice") }
        runCurrent()
        assertTrue(s.moving)
        // Its song is gone there before it's done here: its player stays up until the hand over.
        says(LiveState.None)
        advanceTimeBy(5_000)
        assertTrue(s.there)
        remote.moving!!.complete(LiveResult.Done); runCurrent()
        assertEquals("the caller hears first, so nothing closes in between", true, movingThen)
        assertFalse(s.moving)
        assertEquals(listOf("here"), remote.asked)
        assertNull(s.message)
    }

    @Test fun playHereThatFailsSaysWhy() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        val said = mapOf(
            LiveResult.Failed(LiveWhy.NO_ANSWER) to tr(R.string.live_no_answer, "Ada's phone"),
            LiveResult.Failed(LiveWhy.STAYS) to tr(R.string.live_stays, "Ada's phone"),
            LiveResult.Failed(LiveWhy.BUSY) to tr(R.string.live_busy),
            LiveResult.Failed(LiveWhy.OFF) to tr(R.string.live_not_now),
            LiveResult.Failed(LiveWhy.DIDNT_START, "No network") to "No network",
        )
        for ((answer, words) in said) {
            remote.answer = answer
            s.playHere { throw AssertionError("it doesn't play here") }; runCurrent()
            assertEquals(words, s.message)
            assertFalse(s.moving)
            assertTrue("the phone's song stays", s.bar)
        }
    }

    // ------------------------------------------------------------ Keys

    @Test fun mediaKeysAreThisComputersWhileItHasASong() = runTest {
        val s = screens()
        assertFalse(s.mediaButton(MediaButton.PLAY))
        pc(mine)
        says(LiveState.Elsewhere(now()))
        assertTrue(s.bar)
        assertFalse("paused here: the key plays this computer's song", s.mediaButton(MediaButton.PLAY))
        assertEquals(emptyList<String>(), remote.asked)
    }

    @Test fun mediaKeysReachThePhoneWithNothingToPlayHere() = runTest {
        val s = screens()
        says(LiveState.Elsewhere(now()))
        // Windows sends Play for its one key as long as nothing plays here.
        for (b in listOf(MediaButton.PLAY, MediaButton.NEXT, MediaButton.PREVIOUS, MediaButton.PAUSE, MediaButton.RECORD)) assertTrue(s.mediaButton(b))
        runCurrent()
        assertEquals(listOf("pause", "next", "previous", "pause"), remote.asked)
        says(LiveState.None); advanceTimeBy(LiveScreens.GAP_MS + 10)
        assertFalse(s.mediaButton(MediaButton.PLAY))
    }
}
