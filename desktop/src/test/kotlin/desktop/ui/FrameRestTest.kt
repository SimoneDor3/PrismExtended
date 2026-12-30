package desktop.ui.shared

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.9.1: what moves without end draws about 70 times a second on a fast screen, not with each of its frames. */
class FrameRestTest {
    @Test
    fun aFastScreenGetsEverySecondOrThirdFrameAndASlowOneAll() {
        for (hz in listOf(0, 30, 59, 60, 75, 90, 100)) { assertEquals("$hz", 0L, FrameRest.restMs(hz)); assertNull(FrameRest.between(hz)) }
        for ((hz, every) in listOf(120 to 2, 144 to 2, 165 to 2, 240 to 3, 360 to 5)) {
            val frame = 1000f / hz
            val rest = FrameRest.restMs(hz)
            // It wakes after the frame before, with a millisecond and a half to spare before its own.
            assertTrue("$hz: $rest", rest > (every - 1) * frame && rest + 1.5f < every * frame)
        }
        assertSame(FrameRest.between(144), FrameRest.between(144))
    }

    @Test
    fun waitsAreAboutAsLongAsTheySay() = runBlocking {
        FrameRest.sleep(5); delay(30)
        val took = List(40) { val from = System.nanoTime(); FrameRest.sleep(5); (System.nanoTime() - from) / 1e6 }.sorted()
        // Windows' own step is 15.6 ms (on a busy computer some are longer: the quick half counts).
        assertTrue("median ${took[20]}", took[20] < 11.0)
    }

    /** Two that move, started at different times: they come to share their frames, instead of taking turns at all of them. */
    @Test
    fun whatMovesTogetherSharesItsFrames() = runBlocking {
        val clock = BroadcastFrameClock()
        val rest = FrameRest.between(144)!!
        var asked = 0
        withContext(clock) {
            val movers = List(2) { i ->
                launch { delay(i * 7L); while (isActive) { rest(); withFrameNanos { } } }
            }
            val from = System.nanoTime()
            var tick = 0
            while (System.nanoTime() - from < 1_500_000_000L) {
                FrameRest.sleep(1)
                val due = ((System.nanoTime() - from) / 6_944_444L).toInt()
                if (due == tick) continue
                tick = due
                if (clock.hasAwaiters) { asked++; clock.sendFrame(System.nanoTime()) }
            }
            movers.forEach { it.cancel() }
        }
        // 216 screen frames went by: about half are asked for.
        assertTrue("$asked", asked in 60..135)
    }
}
