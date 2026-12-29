package desktop.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.Rectangle

/** The window's least size (1.9.1): 640 × 500 dp, not the 200 × 200 pixels it was, however an edge or a corner is pulled. */
class WindowLeastSizeTest {
    @Test fun theWindowIsNeverDraggedBelow640x500() {
        val start = Rectangle(100, 100, 1200, 760)
        // Pulled in from the right and the bottom: it stops at 640 × 500, the top left staying put.
        assertEquals(Rectangle(100, 100, 640, 500), resized(start, Grip.BOTTOM_RIGHT, -5000, -5000))
        // From the left and the top: the far (right, bottom) sides stay put.
        assertEquals(Rectangle(660, 360, 640, 500), resized(start, Grip.TOP_LEFT, 5000, 5000))
        // Along one edge only that side is held; a side already smaller (an old window) isn't pulled out by an edge it didn't touch.
        assertEquals(Rectangle(100, 100, 640, 500), resized(Rectangle(100, 100, 1200, 500), Grip.RIGHT, -999, 40))
        // The default: no more a 200 × 200 window.
        assertEquals(640, resized(start, Grip.RIGHT, -10_000, 0).width)
    }
}
