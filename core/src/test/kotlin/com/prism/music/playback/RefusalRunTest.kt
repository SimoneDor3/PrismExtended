package com.prism.music.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefusalRunTest {
    @Test fun stopsAfterTenAndStartsOver() {
        val r = RefusalRun()
        repeat(9) { assertFalse("song ${it + 1}", r.refused()) }
        assertTrue("the tenth", r.refused())
        assertEquals(0, r.inARow)
        repeat(9) { assertFalse(r.refused()) }
        assertTrue(r.refused())
    }

    @Test fun aSongHeardEndsTheRun() {
        val r = RefusalRun()
        assertFalse(r.over())
        repeat(2) { r.refused() }
        assertFalse("one or two don't hold Autoplay back: a lone song that won't play is followed by its songs", r.holdsAutoplay)
        r.refused()
        assertTrue(r.holdsAutoplay)
        assertTrue("held back, so it is asked again", r.over())
        repeat(9) { assertFalse(r.refused()) }
    }
}
