package com.prism.music

import com.prism.music.data.model.Song
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 1.9.1 check: a link opened in Offline mode played as "Loading…" and stayed so in Speed dial and Replay. */
class LinkedSongTest {
    private val real = Song("a", "Real title")
    private fun of(online: Boolean, fetched: List<Song>?, saved: Song?) =
        runBlocking { linkedSong("a", "Loading…", online, { fetched ?: error("no internet") }, { saved }) }

    @Test fun youTubesDetailsComeFirst() = assertEquals("Real title", of(true, listOf(Song("b", "Other"), real), Song("a", "Old title"))?.title)

    @Test fun offlineThePhonesOwnDetailsAreUsed() = assertEquals("Real title", of(false, null, real)?.title)

    @Test fun offlineAnUnknownSongDoesNotPlay() = assertNull(of(false, null, null))

    @Test fun onlineWithoutDetailsItStillPlays() = assertEquals("Loading…", of(true, null, null)?.title)

    /** Kept as "Loading…" by an earlier version: it may still be on the phone, so it plays as before. */
    @Test fun anOldStandInStillPlays() = assertEquals("Loading…", of(false, null, Song("a", "Loading…"))?.title)

    /** The player asked for by a link that couldn't play is let go of, also when the screen starts after the miss, and only once. */
    @Test fun aMissIsToldOnceEvenToAScreenThatStartsLater() = runBlocking {
        val missed = LinkMissed(); var closed = 0
        missed.tell()
        val first = launch { missed.watch { closed++ } }
        yield(); yield()
        assertEquals(1, closed)
        first.cancel()
        val second = launch { missed.watch { closed++ } }
        yield(); yield()
        assertEquals("a new screen isn't told of the old miss", 1, closed)
        missed.tell()
        yield(); yield()
        assertEquals(2, closed)
        second.cancel()
    }
}
