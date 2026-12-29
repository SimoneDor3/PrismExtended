package desktop.app

import org.junit.Assume.assumeFalse
import java.awt.GraphicsEnvironment
import javax.swing.JPanel
import javax.swing.JWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.Dimension
import java.awt.Insets
import java.awt.Point
import java.awt.Rectangle

/** #875: maximize keeps off the taskbar, on whichever screen; dragging and resizing a window with no frame. */
class WindowFrameTest {
    // Taskbar at the bottom, at the left (a screen left of the first, so negative places), at the top (a scaled screen).
    private val main = Screen(Rectangle(0, 0, 1920, 1080), Insets(0, 0, 48, 0))
    private val left = Screen(Rectangle(-1600, 100, 1600, 900), Insets(0, 62, 0, 0))
    private val scaled = Screen(Rectangle(1920, 0, 2560, 1440), Insets(40, 0, 0, 0))
    private val screens = listOf(main, left, scaled)

    @Test fun maximizedFillsTheWorkAreaOfTheScreenItIsOn() {
        fun on(x: Int, y: Int) = WindowMaximizer().toggle(Rectangle(x, y, 800, 600), screens)
        assertEquals(Rectangle(0, 0, 1920, 1032), on(100, 100))
        assertEquals(Rectangle(-1538, 100, 1538, 900), on(-1200, 200))
        assertEquals(Rectangle(1920, 40, 2560, 1400), on(2200, 100))
        // Across two screens: the one with most of it.
        assertEquals(Rectangle(1920, 40, 2560, 1400), on(1620, 100))
        val right = Screen(Rectangle(0, 0, 1920, 1080), Insets(0, 0, 0, 70))
        assertEquals(Rectangle(0, 0, 1850, 1080), workArea(right))
    }

    @Test fun aTaskbarThatHidesItselfKeepsAPixel() {
        val bare = Screen(Rectangle(0, 0, 1920, 1080))
        assertEquals(Rectangle(0, 0, 1920, 1079), workArea(bare, ScreenSide.BOTTOM))
        assertEquals(Rectangle(1, 0, 1919, 1080), workArea(bare, ScreenSide.LEFT))
        assertEquals(Rectangle(0, 0, 1920, 1080), workArea(bare))
        // One that's shown already takes its own space.
        assertEquals(Rectangle(0, 0, 1920, 1032), workArea(main, ScreenSide.BOTTOM))
    }

    @Test fun backToTheOldSizeAndPlace() {
        val max = WindowMaximizer()
        val start = Rectangle(300, 200, 1200, 760)
        val full = max.toggle(start, screens)
        assertTrue(max.isMaximized(full))
        // Scaling may be a pixel off.
        assertTrue(max.isMaximized(Rectangle(full.x, full.y, full.width - 1, full.height + 1)))
        // Maximized again (Windows' own): the way back is still the first place.
        assertEquals(full, max.maximize(full, screens))
        assertEquals(start, max.toggle(full, screens))
        assertFalse(max.isMaximized(start))
        // Its screen unplugged meanwhile: centered on the one left.
        val away = WindowMaximizer()
        val there = away.toggle(Rectangle(2200, 100, 800, 600), screens)
        assertEquals(Rectangle(560, 216, 800, 600), away.toggle(there, listOf(main)))
    }

    @Test fun aWholeScreenIsNotAPlaceToGoBackTo() {
        // Windows maximized it itself, and its bounds already cover the taskbar.
        val max = WindowMaximizer()
        val start = Rectangle(300, 200, 1200, 760)
        max.toggle(max.toggle(start, screens), screens)
        val full = max.maximize(Rectangle(main.bounds), screens)
        assertEquals(Rectangle(0, 0, 1920, 1032), full)
        assertEquals(start, max.toggle(full, screens))
        // Never seen at another size: smaller, in the middle.
        val fresh = WindowMaximizer()
        assertEquals(Rectangle(240, 129, 1440, 774), fresh.toggle(fresh.maximize(Rectangle(main.bounds), screens), screens))
    }

    @Test fun withNoScreenForAMomentItStaysAsItIs() {
        val max = WindowMaximizer()
        val start = Rectangle(300, 200, 1200, 760)
        assertEquals(start, max.toggle(start, emptyList()))
        val full = max.toggle(start, screens)
        assertEquals(full, max.toggle(full, emptyList()))
        assertEquals(start, max.toggle(full, screens))
    }

    @Test fun draggedDownItComesAwayUnderThePointer() {
        val max = WindowMaximizer()
        assertNull(max.dragOut(Rectangle(10, 10, 800, 600), Point(20, 20)))
        val full = max.toggle(Rectangle(300, 200, 1200, 760), screens)
        assertEquals(Rectangle(1440 - 900, 0, 1200, 760), max.dragOut(full, Point(1440, 12)))
        assertFalse(max.isMaximized(full))
    }

    @Test fun edgesAndCornersTakeNoMoreThanTheStripsDid() {
        val zones = gripZones(1200, 760)
        assertEquals(Grip.entries.toSet(), zones.map { it.first }.toSet())
        for ((grip, z) in zones) {
            val inStrip = z.x + z.width <= GRIP_DEPTH || z.x >= 1200 - GRIP_DEPTH || z.y + z.height <= GRIP_TOP || z.y >= 760 - GRIP_DEPTH
            assertTrue("$grip $z reaches into the page", inStrip)
        }
        fun at(x: Int, y: Int) = zones.firstOrNull { it.second.contains(x, y) }?.first
        // A corner is hit well along both of its edges.
        assertEquals(Grip.BOTTOM_RIGHT, at(1185, 756))
        assertEquals(Grip.BOTTOM_RIGHT, at(1196, 745))
        assertEquals(Grip.TOP_LEFT, at(3, 15))
        assertEquals(Grip.RIGHT, at(1195, 300))
        // Under the top strip the title bar's buttons are free.
        assertNull(at(1150, 6))
        assertNull(at(1186, 10))
    }

    @Test fun resizingKeepsTheOtherSidesPut() {
        val start = Rectangle(100, 100, 800, 600)
        val small = Dimension(200, 200)
        assertEquals(Rectangle(100, 100, 850, 570), resized(start, Grip.BOTTOM_RIGHT, 50, -30, small))
        assertEquals(Rectangle(60, 100, 840, 600), resized(start, Grip.LEFT, -40, 99, small))
        assertEquals(Rectangle(700, 500, 200, 200), resized(start, Grip.TOP_LEFT, 5000, 5000, small))
    }

    @Test fun theLeastSizeIs640x500OrTheScreensWorkAreaIfThatIsSmaller() {
        // 1920 × 1080 with a 48 px taskbar (the work area is 1920 × 1032), and a small screen: 1093 × 614 dp and one of 560 × 420.
        assertEquals(Dimension(640, 500), minimumWindowSize(main))
        assertEquals(Dimension(640, 500), minimumWindowSize(Screen(Rectangle(0, 0, 1093, 614), Insets(0, 0, 48, 0))))
        assertEquals(Dimension(560, 420), minimumWindowSize(Screen(Rectangle(0, 0, 560, 420))))
        assertEquals(Dimension(640, 500), minimumWindowSize(null))
        // The screen the window is on: the scaled one beside the first.
        assertEquals(Dimension(640, 500), minimumWindowSize(Rectangle(2200, 100, 1000, 700), screens))
        assertEquals(Dimension(640, 500), minimumWindowSize(Rectangle(10, 10, 1000, 700), emptyList()))
    }

    @Test fun halfAScreenIsNeverUnderTheLeast() {
        // Snapped to half of the screen (Win + arrow): 1920 px at 125% is 1536 dp, so 768 dp; at 150% 1280 dp, so 640; 1366 px at 100% is 683.
        for ((screenWidth, half) in listOf(1536 to 768, 1280 to 640, 1366 to 683)) {
            val screen = Screen(Rectangle(0, 0, screenWidth, 768), Insets(0, 0, 40, 0))
            val least = minimumWindowSize(screen)
            assertTrue("$half dp is allowed on a $screenWidth dp screen (the least is ${least.width})", least.width <= half)
            val snapped = Rectangle(0, 0, half, 728)
            assertEquals("a snapped half is not made bigger", snapped, resized(snapped, Grip.RIGHT, 0, 0, least))
        }
        // And it can't be pulled under 640 × 500.
        assertEquals(Rectangle(100, 100, 640, 500), resized(Rectangle(100, 100, 800, 600), Grip.BOTTOM_RIGHT, -5000, -5000, minimumWindowSize(main)))
    }

    @Test fun theOpeningSizeFitsTheScreenItOpensOn() {
        // The usual: 1200 × 760. A 1366 × 768 screen at 125% (1093 × 614 dp, a 40 px taskbar leaves less): clamped to its work area.
        assertEquals(Dimension(1200, 760), openingSize(main))
        // The window opens on the main screen (its corner is 0, 0), wherever Windows lists it.
        val left = Screen(Rectangle(-1093, 0, 1093, 614)); val home = Screen(Rectangle(0, 0, 1920, 1080))
        assertEquals(home, mainScreen(listOf(left, home)))
        assertEquals(left, mainScreen(listOf(left)))
        assertEquals(Dimension(1093, 574), openingSize(Screen(Rectangle(0, 0, 1093, 614), Insets(0, 0, 40, 0))))
        assertEquals(Dimension(1093, 614), openingSize(Screen(Rectangle(0, 0, 1093, 614))))
        assertEquals(Dimension(1200, 760), openingSize(null))
        // Never under the least, either (a tiny screen still gets the least that fits it).
        assertEquals(Dimension(560, 420), openingSize(Screen(Rectangle(0, 0, 560, 420))))
    }

    @Test fun screensAreOnlyAskedAgainWhenTheWindowMovedToAnother() {
        var asked = 0
        val watch = ScreenWatch { asked++; screens }
        assertEquals(screens, watch.current())
        assertEquals(1, asked)
        // Moving and resizing events on the same screen: no new question.
        repeat(50) { watch.seen(listOf("A", Rectangle(0, 0, 800, 600), 1.0)) }
        assertEquals("the first place is the one asked for", 2, asked)
        repeat(50) { watch.seen(listOf("A", Rectangle(0, 0, 800, 600), 1.0)) }
        assertEquals(2, asked)
        // Another screen or another scale: asked once more. A drag's start always asks.
        watch.seen(listOf("B", Rectangle(0, 0, 800, 600), 1.0)); assertEquals(3, asked)
        watch.seen(listOf("B", Rectangle(0, 0, 800, 600), 1.25)); assertEquals(4, asked)
        watch.refresh(); assertEquals(5, asked)
        repeat(20) { watch.current() }
        assertEquals(5, asked)
    }

    @Test fun aPressBelongsOnlyToItsOwnWindow() {
        assumeFalse(GraphicsEnvironment.isHeadless())
        val mine = JWindow()
        val other = JWindow()
        try {
            val inside = JPanel().also { mine.contentPane.add(it) }
            val elsewhere = JPanel().also { other.contentPane.add(it) }
            assertTrue(isInWindow(mine, mine))
            assertTrue(isInWindow(inside, mine))
            assertFalse(isInWindow(elsewhere, mine))
            assertFalse(isInWindow(null, mine))
        } finally {
            mine.dispose(); other.dispose()
        }
    }
}
