package desktop.app

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.ShellAPI
import com.sun.jna.platform.win32.WinDef.DWORD
import java.awt.Cursor
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.Insets
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.Window

// The window has no Windows frame (#875): maximizing, dragging and resizing are Prism's own.

/** A screen's whole area and what the taskbar (or another bar) takes of each side of it. */
internal data class Screen(val bounds: Rectangle, val insets: Insets = Insets(0, 0, 0, 0))

/** In Windows' own order (ABE_LEFT…ABE_BOTTOM). */
internal enum class ScreenSide { LEFT, TOP, RIGHT, BOTTOM }

/**
 * Where a maximized window goes on [screen]: all of it but the taskbar. A taskbar that hides itself takes nothing, so
 * one pixel is left on its side ([hidden]), or the pointer there couldn't bring it back.
 */
internal fun workArea(screen: Screen, hidden: ScreenSide? = null): Rectangle {
    val i = screen.insets
    fun edge(side: ScreenSide, taken: Int) = if (taken == 0 && hidden == side) 1 else taken
    val left = edge(ScreenSide.LEFT, i.left)
    val top = edge(ScreenSide.TOP, i.top)
    return Rectangle(
        screen.bounds.x + left, screen.bounds.y + top,
        screen.bounds.width - left - edge(ScreenSide.RIGHT, i.right), screen.bounds.height - top - edge(ScreenSide.BOTTOM, i.bottom),
    )
}

private fun area(r: Rectangle) = if (r.width > 0 && r.height > 0) r.width.toLong() * r.height else 0L

/** The screen most of [window] is on; the first one when it's on none. Null with no screen at all (one being plugged in again). */
internal fun screenOf(window: Rectangle, screens: List<Screen>): Screen? =
    screens.maxByOrNull { area(it.bounds.intersection(window)) }

/** Maximize and back, remembering where the window was. */
internal class WindowMaximizer {
    private var back: Rectangle? = null
    private var filled: Rectangle? = null

    /** Still where [maximize] put it (screen scaling may round a pixel or two). */
    fun isMaximized(now: Rectangle): Boolean = filled?.let {
        maxOf(Math.abs(it.x - now.x), Math.abs(it.y - now.y), Math.abs(it.width - now.width), Math.abs(it.height - now.height)) <= 2
    } == true

    fun maximize(now: Rectangle, screens: List<Screen>, hidden: ScreenSide? = null): Rectangle {
        val screen = screenOf(now, screens) ?: return now
        // (A whole screen isn't a place to go back to: that's Windows' own maximize, caught as it happened.)
        if (!isMaximized(now) && !now.contains(screen.bounds)) back = Rectangle(now)
        return workArea(screen, hidden).also { filled = it }
    }

    /** The new bounds: maximized, or back to the old size and place (centered if that screen has gone). */
    fun toggle(now: Rectangle, screens: List<Screen>, hidden: ScreenSide? = null): Rectangle {
        if (!isMaximized(now)) return maximize(now, screens, hidden)
        val screen = screenOf(now, screens) ?: return now
        val work = workArea(screen, hidden)
        val old = back?.let(::Rectangle) ?: Rectangle(-1, -1, work.width * 3 / 4, work.height * 3 / 4)
        filled = null
        if (back == null || screens.none { area(it.bounds.intersection(old)) > 0 }) {
            old.setLocation(work.x + (work.width - old.width) / 2, work.y + (work.height - old.height) / 2)
        }
        return old
    }

    /** The title bar dragged down while maximized: the old size, under the pointer where it held the bar; else null. */
    fun dragOut(now: Rectangle, pointer: Point): Rectangle? {
        if (!isMaximized(now)) return null
        val old = back ?: return null
        filled = null
        val along = ((pointer.x - now.x).toDouble() / now.width).coerceIn(0.0, 1.0)
        return Rectangle(pointer.x - (old.width * along).toInt(), now.y, old.width, old.height)
    }
}

/** An edge or corner being pulled: which sides move. */
internal enum class Grip(val dx: Int, val dy: Int, val cursor: Int) {
    TOP(0, -1, Cursor.N_RESIZE_CURSOR), BOTTOM(0, 1, Cursor.S_RESIZE_CURSOR),
    LEFT(-1, 0, Cursor.W_RESIZE_CURSOR), RIGHT(1, 0, Cursor.E_RESIZE_CURSOR),
    TOP_LEFT(-1, -1, Cursor.NW_RESIZE_CURSOR), TOP_RIGHT(1, -1, Cursor.NE_RESIZE_CURSOR),
    BOTTOM_LEFT(-1, 1, Cursor.SW_RESIZE_CURSOR), BOTTOM_RIGHT(1, 1, Cursor.SE_RESIZE_CURSOR),
}

internal const val GRIP_DEPTH = 8
/** Thinner along the top, where the title bar's buttons are. */
internal const val GRIP_TOP = 4
/** How far a corner reaches along each of its edges. */
internal const val GRIP_CORNER = 20

/**
 * The strips that resize a [width] × [height] window (dp). A corner is an L along its two edges, no deeper than they
 * are, so it is easy to hit and takes no more from the buttons beside it.
 */
internal fun gripZones(width: Int, height: Int): List<Pair<Grip, Rectangle>> {
    val c = GRIP_CORNER
    val d = GRIP_DEPTH
    val t = GRIP_TOP
    val right = width - d
    val bottom = height - d
    return listOf(
        Grip.TOP to Rectangle(c, 0, width - 2 * c, t),
        Grip.BOTTOM to Rectangle(c, bottom, width - 2 * c, d),
        Grip.LEFT to Rectangle(0, c, d, height - 2 * c),
        Grip.RIGHT to Rectangle(right, c, d, height - 2 * c),
        Grip.TOP_LEFT to Rectangle(0, 0, c, t), Grip.TOP_LEFT to Rectangle(0, 0, d, c),
        Grip.TOP_RIGHT to Rectangle(width - c, 0, c, t), Grip.TOP_RIGHT to Rectangle(right, 0, d, c),
        Grip.BOTTOM_LEFT to Rectangle(0, bottom, c, d), Grip.BOTTOM_LEFT to Rectangle(0, height - c, d, c),
        Grip.BOTTOM_RIGHT to Rectangle(width - c, bottom, c, d), Grip.BOTTOM_RIGHT to Rectangle(right, height - c, d, c),
    )
}

/**
 * The smallest the main window goes, in dp (a window's bounds are in dp too: Java scales them by Windows' scaling). 640 dp
 * is half of a 1280 dp screen: half of 1920 × 1080 is 768 dp at 125% and 640 dp at 150%, of 1366 × 768 it is 683 dp.
 */
internal const val MIN_WINDOW_WIDTH = 640
internal const val MIN_WINDOW_HEIGHT = 500

/** The size Prism opens at, in dp. */
internal const val OPENING_WIDTH = 1200
internal const val OPENING_HEIGHT = 760

/** Of [all] screens, the one a window opens in the middle of: Windows' main screen, whose corner is always 0, 0. */
internal fun mainScreen(all: List<Screen>): Screen? = all.firstOrNull { it.bounds.x == 0 && it.bounds.y == 0 } ?: all.firstOrNull()

/** The opening size on [screen]: 1200 × 760 dp, or the screen's work area if that is smaller (1366 × 768 at 125% has 1093 × 614 dp). */
internal fun openingSize(screen: Screen?): Dimension {
    val work = screen?.let { workArea(it) } ?: return Dimension(OPENING_WIDTH, OPENING_HEIGHT)
    return Dimension(minOf(OPENING_WIDTH, work.width.coerceAtLeast(1)), minOf(OPENING_HEIGHT, work.height.coerceAtLeast(1)))
}

/**
 * The screens, asked of Windows once and kept: [screens] is not cheap and the window asks about them on every move and resize.
 * They are asked again at the start of a drag ([refresh]) and when the window is found on another screen or one whose size or
 * scaling changed ([seen]), which is what a plugged-in or changed display looks like from the window.
 */
internal class ScreenWatch(private val ask: () -> List<Screen> = ::screens) {
    private var known: List<Screen>? = null
    private var where: Any? = null

    /** How many times Windows was asked (for the tests). */
    var asked = 0
        private set

    fun current(): List<Screen> = known ?: refresh()

    fun refresh(): List<Screen> = ask().also { known = it; asked++ }

    /** The window is on [place] now (its screen, size and scaling as one value): asked again only if that is not where it was. */
    fun seen(place: Any?) {
        if (place != where) { where = place; if (known != null) refresh() }
    }
}

/** Where [window] is, for [ScreenWatch.seen]: its screen's id, bounds and scaling. */
internal fun placeOf(window: Window): Any? = runCatching {
    val c = window.graphicsConfiguration
    listOf(c.device.iDstring, c.bounds, c.defaultTransform.scaleX)
}.getOrNull()

/**
 * The smallest size of the main window on [screen]: 640 × 500 dp, and never larger than the screen's work area (a small
 * screen's own size is then the least it can be). With no screen known, the plain 640 × 500.
 */
internal fun minimumWindowSize(screen: Screen?): Dimension {
    val work = screen?.let { workArea(it) } ?: return Dimension(MIN_WINDOW_WIDTH, MIN_WINDOW_HEIGHT)
    return Dimension(minOf(MIN_WINDOW_WIDTH, work.width.coerceAtLeast(1)), minOf(MIN_WINDOW_HEIGHT, work.height.coerceAtLeast(1)))
}

/** The minimum for the window as it is now: on the screen most of it is on. */
internal fun minimumWindowSize(window: Rectangle, screens: List<Screen>): Dimension = minimumWindowSize(screenOf(window, screens))

/** [start] with [grip] pulled by ([dx], [dy]); never smaller than [min], the far side staying put. */
internal fun resized(start: Rectangle, grip: Grip, dx: Int, dy: Int, min: Dimension = Dimension(MIN_WINDOW_WIDTH, MIN_WINDOW_HEIGHT)): Rectangle {
    val width = if (grip.dx == 0) start.width else maxOf(min.width, start.width + dx * grip.dx)
    val height = if (grip.dy == 0) start.height else maxOf(min.height, start.height + dy * grip.dy)
    return Rectangle(
        if (grip.dx < 0) start.x + start.width - width else start.x,
        if (grip.dy < 0) start.y + start.height - height else start.y,
        width, height,
    )
}

internal fun screens(): List<Screen> = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map {
    val config = it.defaultConfiguration
    Screen(config.bounds, Toolkit.getDefaultToolkit().getScreenInsets(config))
}

/** The side a taskbar that hides itself is on, or null. */
internal fun hiddenTaskbar(): ScreenSide? = runCatching {
    val data = ShellAPI.APPBARDATA()
    data.cbSize = DWORD(data.size().toLong())
    val state = Shell32.INSTANCE.SHAppBarMessage(DWORD(ShellAPI.ABM_GETSTATE.toLong()), data).toLong()
    if (state and 1L == 0L) return null // ABS_AUTOHIDE
    Shell32.INSTANCE.SHAppBarMessage(DWORD(ShellAPI.ABM_GETTASKBARPOS.toLong()), data)
    ScreenSide.entries.getOrNull(data.uEdge.toInt())
}.getOrNull()

private fun pointer(): Point? = MouseInfo.getPointerInfo()?.location

/** The title bar's drag, in place of Compose's WindowDraggableArea: a maximized window comes away at its old size. */
internal fun Modifier.titleBarDrag(window: Window, maximizer: WindowMaximizer): Modifier = pointerInput(window, maximizer) {
    var hold: Point? = null
    detectDragGestures(
        onDragStart = {
            hold = pointer()?.let { at ->
                maximizer.dragOut(window.bounds, at)?.let { window.bounds = it }
                Point(window.x - at.x, window.y - at.y)
            }
        },
    ) { change, _ ->
        change.consume()
        val at = pointer()
        val from = hold
        if (at != null && from != null) window.setLocation(at.x + from.x, at.y + from.y)
    }
}

/** The resize strips, over everything else in the window; none while it's maximized. */
@Composable
internal fun ResizeGrips(window: Window, maximized: Boolean, watch: ScreenWatch = remember { ScreenWatch() }) {
    if (maximized) return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        gripZones(maxWidth.value.toInt(), maxHeight.value.toInt()).forEach { (grip, at) ->
            Box(
                Modifier.offset(at.x.dp, at.y.dp).size(at.width.dp, at.height.dp)
                    .testTag("grip_${grip.name}")
                    .pointerHoverIcon(PointerIcon(Cursor.getPredefinedCursor(grip.cursor)))
                    .pointerInput(window, grip) {
                        var start: Rectangle? = null
                        var from: Point? = null
                        var least = Dimension(MIN_WINDOW_WIDTH, MIN_WINDOW_HEIGHT)
                        // The screens are asked once as the drag starts, not at every move of it.
                        detectDragGestures(onDragStart = { start = window.bounds; from = pointer(); least = minimumWindowSize(window.bounds, watch.refresh()) }) { change, _ ->
                            change.consume()
                            val s = start ?: return@detectDragGestures
                            val f = from ?: return@detectDragGestures
                            val now = pointer() ?: return@detectDragGestures
                            window.bounds = resized(s, grip, now.x - f.x, now.y - f.y, least)
                            window.validate()
                        }
                    },
            )
        }
    }
}

/** Whether [component] is [window] or sits in it (a dialog or another window of Prism's isn't). */
internal fun isInWindow(component: java.awt.Component?, window: java.awt.Window): Boolean =
    component === window || (component != null && javax.swing.SwingUtilities.getWindowAncestor(component) === window)
