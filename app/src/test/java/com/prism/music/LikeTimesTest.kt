package com.prism.music

import com.prism.music.data.LibraryRepository.Companion.likeTimes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** 1.9.1 audit (dataAa B1): YouTube's order of the likes, with the times Prism knows kept wherever they fit it. */
class LikeTimesTest {
    private val known = mapOf("a" to 300L, "b" to 200L, "c" to 100L)

    @Test fun likesPrismKnowsKeepTheirTimes() =
        assertEquals(listOf(300L, 200L, 100L), likeTimes(listOf("a", "b", "c"), known, 1_000))

    @Test fun aNewLikeAtTheTopIsNew() =
        assertEquals(listOf(1_000L, 300L, 200L, 100L), likeTimes(listOf("n", "a", "b", "c"), known, 1_000))

    /** #99: liked again elsewhere, it's at the top again; the others don't move. */
    @Test fun oneLikedAgainMovesUpAlone() =
        assertEquals(listOf(1_000L, 300L, 200L), likeTimes(listOf("c", "a", "b"), known, 1_000))

    @Test fun oneBetweenOthersGetsATimeBetweenThem() =
        assertEquals(listOf(300L, 299L, 200L, 100L), likeTimes(listOf("a", "n", "b", "c"), known, 1_000))

    @Test fun theFirstSyncIsNewestFirst() =
        assertEquals(listOf(1_000L, 999L, 998L), likeTimes(listOf("a", "b", "c"), emptyMap(), 1_000))

    @Test fun aTimeInTheFutureIsNotKept() =
        assertEquals(listOf(1_000L, 200L), likeTimes(listOf("a", "b"), mapOf("a" to 5_000L, "b" to 200L), 1_000))

    /** Whatever YouTube sends and Prism has: always its order, and nothing left when the same comes again. */
    @Test fun theOrderIsAlwaysYouTubes() {
        val random = Random(191)
        repeat(300) {
            val ids = (1..random.nextInt(1, 40)).map { "s$it" }.shuffled(random)
            val had = ids.filter { random.nextInt(4) > 0 }.associateWith { random.nextLong(0, 60) }
            val times = likeTimes(ids, had, 1_000)
            assertEquals(ids.size, times.size)
            assertTrue("$ids $had -> $times", times.zipWithNext().all { (newer, older) -> newer > older } && times.last() > 0)
            assertEquals(times, likeTimes(ids, ids.zip(times).toMap(), 2_000))
        }
    }
}
