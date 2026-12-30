package desktop.connect

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 1.9.1 review: the browser remote and "Available to other devices" stayed off when the network came after Prism, and
 * kept the old address on another network.
 */
class KeepOnTest {
    @Test fun aSwitchThatsOnFollowsTheNetwork() = runBlocking {
        val wanted = MutableStateFlow(true)
        val address = MutableStateFlow<String?>(null)
        val log = ArrayList<String>()
        var works = false
        // Unconfined: each change is dealt with before the line after it.
        val job = launch(Dispatchers.Unconfined) {
            DesktopConnect.keepOn(wanted, address, { log += "start ${address.value}"; works }, { log += "stop" })
        }
        fun said(what: String, vararg expected: String) { assertEquals(what, expected.toList(), log.toList()); log.clear() }
        said("no network yet")
        address.value = "10.0.0.2"
        said("the network came (the port is still taken, say)", "start 10.0.0.2")
        works = true
        address.value = "10.0.0.3"
        said("it wasn't on, so nothing to stop", "start 10.0.0.3")
        address.value = null
        address.value = "10.0.0.3"
        said("the same network after a gap: left be")
        address.value = "192.168.1.5"
        said("another network", "stop", "start 192.168.1.5")
        wanted.value = false
        said("switched off", "stop")
        address.value = "192.168.1.6"
        said("off: only stopped again", "stop")
        wanted.value = true
        said("switched on again", "start 192.168.1.6")
        job.cancel()
    }
}
