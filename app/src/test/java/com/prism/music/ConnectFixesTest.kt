package com.prism.music

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import java.io.Reader

@RunWith(RobolectricTestRunner::class)
class ConnectFixesTest {
    /** The activity's start schedules work. */
    @get:org.junit.Rule val workManager = OwnWorkManager()

    /** A download's end asks for notifications through the activity that's up; not through one that's gone. */
    @Test fun aClosedActivityIsNotAskedThrough() {
        val c = ApplicationProvider.getApplicationContext<PrismApp>().container
        val activity = Robolectric.buildActivity(PrismActivity::class.java).create()
        assertNotNull(c.notificationPrompt)
        activity.destroy()
        assertNull(c.notificationPrompt)
    }

    /** A reader gives what it has buffered, not all that was asked for. */
    @Test fun aLongTraceIsReadToTheLimit() {
        fun dribble(left: Int) = object : Reader() {
            private var n = left
            override fun read(into: CharArray, off: Int, len: Int): Int {
                if (n == 0) return -1
                val got = minOf(len, n, 7)
                into.fill('x', off, off + got)
                n -= got
                return got
            }
            override fun close() = Unit
        }
        assertEquals(100, CrashLog.readUpTo(dribble(500), 100).length)
        assertEquals(30, CrashLog.readUpTo(dribble(30), 100).length)
        assertEquals("", CrashLog.readUpTo(dribble(0), 100))
    }

    @Test fun aSwipeGoesTheWayTheTabsRun() {
        // Left to right, a swipe leftwards brings the next tab; right to left, the next one is on the left.
        assertEquals(1, swipeStep(-200f, rtl = false))
        assertEquals(-1, swipeStep(200f, rtl = false))
        assertEquals(-1, swipeStep(-200f, rtl = true))
        assertEquals(1, swipeStep(200f, rtl = true))
    }
}
