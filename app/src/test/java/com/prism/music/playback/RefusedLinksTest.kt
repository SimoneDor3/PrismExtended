package com.prism.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** #845: how often a refused song is asked for again ([RefusedLinks]). */
class RefusedLinksTest {
    private var now = 0L
    private val told = mutableListOf<String>()
    private val links = RefusedLinks(now = { now }) { id, code, count -> told += "$id $code $count" }

    private fun refuse(id: String, loaded: Long = 0) = links.refused(id, 403, loaded, IOException("no"))

    @Test fun eachRefusalIsToldAndTheLastOneEndsIt() {
        repeat(RefusedLinks.MAX - 1) { assertTrue(refuse("a")); assertFalse(links.spent("a")) }
        assertFalse(refuse("a"))
        assertTrue(links.spent("a"))
        assertFalse("still, at its turn", refuse("a"))
        assertEquals((1..RefusedLinks.MAX + 1).map { "a 403 $it" }, told)
        assertTrue("another song has its own tries", refuse("b"))
    }

    @Test fun findingNoLinkCountsButIsntARefusalToTell() {
        refuse("a")
        repeat(RefusedLinks.MAX - 2) { assertTrue(links.refused("a", null, 0, IOException("none"))) }
        assertFalse(links.refused("a", null, 0, IOException("none")))
        assertTrue(links.spent("a"))
        assertEquals(listOf("a 403 1"), told)
    }

    @Test fun aLinkThatWorkedForAWhileStartsTheCountOver() {
        repeat(RefusedLinks.MAX - 1) { refuse("a", 1_000) }
        assertTrue("more of it came since", refuse("a", 2_000))
        assertEquals("a 403 1", told.last())
        refuse("a", 2_000)
        assertEquals("a 403 2", told.last())
    }

    /** A link that stops after its first part, then one that gives nothing, over and over: that ends too. */
    @Test fun aLittleAndNothingInTurnStillAddUp() {
        val more = (1..RefusedLinks.MAX).map { refuse("a", if (it % 2 == 1) 1_000_000 else 0) }
        assertEquals(List(RefusedLinks.MAX - 1) { true } + false, more)
    }

    @Test fun laterOrOnAnotherNetworkASongIsTriedAgain() {
        repeat(RefusedLinks.MAX) { refuse("a"); refuse("b"); refuse("c") }
        links.clear()
        assertFalse(links.spent("a"))
        repeat(RefusedLinks.MAX) { refuse("a"); refuse("b") }
        links.forgive("b")
        assertTrue(links.spent("a"))
        assertFalse(links.spent("b"))
        now += RefusedLinks.FORGIVEN_MS + 1
        assertFalse(links.spent("a"))
        assertTrue(refuse("a"))
    }

    @Test fun thePlayersReportIsKnownByItsCause() {
        val e = IOException("no")
        links.refused("a", 403, 0, e)
        assertEquals("a", links.songOf(RuntimeException(e)))
        assertNull(links.songOf(RuntimeException(IOException("no"))))
    }
}
