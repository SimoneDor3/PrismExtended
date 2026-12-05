package com.prism.music.debug

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** 1.8.8.5: after a skip, the recorder waits for a reading of the new song before placing its sound. */
@RunWith(RobolectricTestRunner::class)
class OutputRecorderTest {
    @Test
    fun aReadingOfTheSongBeforeASkipIsNotTakenForTheNewOne() {
        // Skipped 25 s into a song: the new one's first piece is at 0.2 s; the player still says 25.3 s.
        assertFalse(OutputRecorder.readingIsOfTheNewPlace(25_300_000, 200_000))
        // A seek back from 4:30 to 1:00.
        assertFalse(OutputRecorder.readingIsOfTheNewPlace(270_000_000, 60_000_000))
    }

    @Test
    fun aReadingNearTheNewPlaceIsTaken() {
        assertTrue(OutputRecorder.readingIsOfTheNewPlace(200_000, 200_000))
        // The first piece is queued ahead of what is heard (the audio track's buffer).
        assertTrue(OutputRecorder.readingIsOfTheNewPlace(60_000_000 - 1_500_000, 60_000_000))
        // Read a little after the flush.
        assertTrue(OutputRecorder.readingIsOfTheNewPlace(1_000_000, 200_000))
    }

    @Test
    fun noReadingIsTakenBeforeTheFirstPieceAfterTheFlush() {
        assertFalse(OutputRecorder.readingIsOfTheNewPlace(0, Long.MIN_VALUE))
    }
}
