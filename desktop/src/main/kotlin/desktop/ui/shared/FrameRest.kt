package desktop.ui.shared

import kotlinx.coroutines.delay
import java.awt.GraphicsEnvironment
import java.util.concurrent.locks.LockSupport
import kotlin.math.roundToInt

/**
 * Rests between the frames of what moves without end (1.9.1: the lyrics, a video's picture, a turning record). Every frame
 * asked for draws the whole window again; on a 144 Hz screen the full player did that 144 times a second, a processor
 * core's worth of work and 40% of the graphics card.
 */
internal object FrameRest {
    /**
     * How long to rest (ms) after a frame so that the next one falls on every second or third frame of a screen of [hz],
     * near 70 a second: 72 on 144 Hz, 80 on 240. 0 up to about 100 Hz: there every frame counts.
     */
    fun restMs(hz: Int): Long {
        val every = (hz / 70f).roundToInt()
        if (every < 2) return 0
        // Past the frame before it by a quarter, so a wait a millisecond longer still lands on the same one.
        return ((every - 1 + 0.25f) * 1000f / hz).roundToInt().toLong()
    }

    /** Whether every frame of this screen counts (up to about 100 Hz). */
    fun everyFrame(): Boolean = restMs(fastestHz()) == 0L

    /** The rest for the fastest screen there is (a slower one beside it still gets each of its frames), or null for none. */
    fun between(hz: Int = fastestHz()): (suspend () -> Unit)? = restMs(hz).takeIf { it > 0 }?.let { ms -> rests.getOrPut(ms) { { rest(ms) } } }

    // One for each length: a new one each time would start every movement again.
    private val rests = java.util.concurrent.ConcurrentHashMap<Long, suspend () -> Unit>()

    // When the last frame was that something rested after, and for how long (the window's thread only).
    private var lastNs = System.nanoTime() - 60_000 * MS
    private var stepMs = 0L

    /**
     * After a frame: until [ms] past the last frame anything rested after. All that moves wakes together that way; each
     * by its own time, the lyrics would take the even frames and the record beside them the odd ones, and every one be drawn.
     */
    private suspend fun rest(ms: Long) {
        val now = System.nanoTime()
        if (now - lastNs > ms * MS / 2) lastNs = now
        stepMs = ms
        // (Twice at most: another's frame may have come while this waited.)
        repeat(2) { if (!untilNext()) return }
    }

    /** Until [stepMs] past the last frame; false if that has gone by already. */
    private suspend fun untilNext(): Boolean {
        val left = lastNs + stepMs * MS - System.nanoTime()
        if (left <= 0) return false
        sleep((left + MS - 1) / MS)
        return true
    }

    /** [sleep], and then until the frame the others wake for, if anything else is moving: a video's next picture comes with it. */
    suspend fun sleepAndJoin(ms: Long) {
        sleep(ms)
        // (Once: held for longer, a picture of a fast video would miss its turn.)
        if (System.nanoTime() - lastNs < 3 * stepMs * MS) untilNext()
    }

    private var hzRead: Long? = null
    private var hz = 0

    /** The fastest screen's frames a second; asked of Windows once in a while (a window being resized asks at every step). */
    @Synchronized
    private fun fastestHz(): Int {
        val now = System.nanoTime()
        if (hzRead.let { it == null || now - it > HZ_KEPT_NS }) {
            hzRead = now
            // (0: not known, or no screen at all.)
            hz = runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.maxOf { it.displayMode.refreshRate } }.getOrDefault(0)
        }
        return hz
    }

    /** A [delay] of [ms] that is about that long: Windows lets a thread wait in steps of 15.6 ms unless told otherwise. */
    suspend fun sleep(ms: Long) {
        fine()
        delay(ms)
    }

    private val until = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
    private var keeper: Thread? = null

    /**
     * Waits are counted to the millisecond in Prism for the next second. Java asks Windows for that while any thread sleeps
     * for a time that isn't a whole number of 10 ms, so one thread does, only while something moves: it costs power.
     */
    private fun fine() {
        val now = System.nanoTime()
        // Set first, then woken: the keeper looks again after each wake, so it never goes to sleep on an old time.
        val before = until.getAndSet(now + KEEP_NS)
        if (before - now <= FINE_SLEEP_MS * MS) LockSupport.unpark(thread())
    }

    @Synchronized
    private fun thread(): Thread = keeper ?: Thread({
        while (true) {
            if (until.get() - System.nanoTime() > 0) Thread.sleep(FINE_SLEEP_MS) else LockSupport.park(this)
        }
    }, "prism-fine-waits").apply { isDaemon = true; keeper = this; start() }

    private const val MS = 1_000_000L
    private const val KEEP_NS = 1_000_000_000L
    private const val HZ_KEPT_NS = 5_000_000_000L
    private const val FINE_SLEEP_MS = 503L
}
