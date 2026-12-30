package desktop.sync

import desktop.connect.NetworkCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch

/** 1.9.1 (PC1): listing Windows' network cards takes 100 ms and more; the start doesn't wait for it. */
class HomeFlowTest {
    @Test fun theFirstLookIsntOnTheCallersThread() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val go = CountDownLatch(1)
            var looked: Thread? = null
            val card = NetworkCard.Home(InetAddress.getByName("192.168.1.40") as Inet4Address, 24)
            val flow = DesktopSyncLink.homeFlow(scope, { looked = Thread.currentThread(); go.await(5, java.util.concurrent.TimeUnit.SECONDS); card }, pollMs = 60_000)
            assertNull(flow.value)
            go.countDown()
            // And it's there as soon as it's known, not a poll later.
            assertEquals(card.address, runBlocking { withTimeout(10_000) { flow.first { it != null } } }!!.address)
            assertNotSame(Thread.currentThread(), looked)
        } finally { scope.cancel() }
    }
}
