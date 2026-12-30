package desktop.connect

import com.prism.music.data.model.Song
import desktop.player.PlayerController
import desktop.player.PlayerState
import desktop.ui.debug.FakePlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review 7: this computer's player as a session steers it ([PartyPlayerHere]). The player does what it's asked on a thread of
 * its own, so until it has, it still reads the place before; that isn't taken for where it was sent.
 */
class PartyPlayerHereTest {
    private var ns = 0L
    private val songs = listOf("a", "b", "c").map { Song(it.repeat(11), "Made-up $it", durationSec = 200) }
    private val fake = FakePlayer(PlayerState(queue = songs, index = 0, playing = true, positionMs = 60_000, durationMs = 200_000, volume = 0f)) { ns }
    /** What it was asked, not done until [carryOut]. */
    private val waiting = ArrayList<() -> Unit>()
    private val slow = object : PlayerController by fake {
        override fun seekTo(ms: Long) { waiting += { fake.seekTo(ms) } }
        override fun skipTo(index: Int) { waiting += { fake.skipTo(index) } }
    }
    private fun carryOut() { waiting.forEach { it() }; waiting.clear() }
    private val here = PartyPlayerHere(slow, { 0 }, {}, { ns })
    private fun later(ms: Long) { ns += ms * 1_000_000 }

    @Test fun aSeekBackIsWaitedForTillItIsDone() {
        assertTrue(here.read().moving)
        here.go(30_000.0)
        later(20)
        // Still at a minute: further on than where it was sent, but that's the old place.
        assertFalse("not taken for the seek's sound", here.read().moving)
        later(20)
        assertFalse(here.read().moving)
        carryOut()
        later(20)
        val r = here.read()
        assertTrue(r.moving)
        assertEquals(30_020.0, r.positionMs, 1.0)
    }

    @Test fun aSeekToTheVeryEndIsNotWaitedForForEver() {
        here.go(199_990.0)
        later(5)
        assertFalse(here.read().moving)
        carryOut()
        assertTrue("there: nothing more to wait for", here.read().moving)
    }

    @Test fun theNextSongIsTwoStepsAndItsOwnSong() {
        here.next(1_000.0)
        carryOut()
        later(20)
        assertTrue(here.read().moving)
        assertEquals(songs[1].id, here.read().songId)
        // One step done of two: the place it reads is the song's start, not where it was sent.
        here.next(1_000.0)
        val skip = waiting.first()
        waiting.clear()
        skip()
        assertFalse(here.read().moving)
    }

    @Test fun neverHeardThereIsNotWaitedForForEver() {
        here.go(30_000.0)
        later(21_000)
        assertTrue(here.read().moving)
    }
}
