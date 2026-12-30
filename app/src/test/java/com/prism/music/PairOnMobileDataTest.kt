package com.prism.music

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import com.prism.music.connect.Handoff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import java.net.InetAddress
import java.net.ServerSocket

/**
 * I450: pairing a phone on mobile data with Prism for Windows said only "Couldn't reach … on the same Wi-Fi?". A try
 * that really failed with no Wi-Fi or Ethernet now says the phone is on mobile data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PairOnMobileDataTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun networks(vararg each: List<Int>) {
        val cm = shadowOf(app.getSystemService(ConnectivityManager::class.java))
        cm.clearAllNetworks()
        each.forEachIndexed { i, transports ->
            val network = ShadowNetwork.newInstance(100 + i)
            val type = if (NetworkCapabilities.TRANSPORT_CELLULAR in transports) ConnectivityManager.TYPE_MOBILE else ConnectivityManager.TYPE_WIFI
            cm.addNetwork(network, ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, true))
            val caps = ShadowNetworkCapabilities.newInstance()
            transports.forEach { shadowOf(caps).addTransportType(it) }
            cm.setNetworkCapabilities(network, caps)
        }
    }

    /** What's said after a yes to pairing with a computer that doesn't answer (a port nothing listens on). */
    private fun said(): String = runBlocking {
        val container = lazyOf(AppContainer(app))
        val handoff = container.value.handoff
        val port = ServerSocket(0).use { it.localPort }
        val field = Handoff::class.java.getDeclaredField("_linkPair").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(handoff) as MutableStateFlow<Handoff.LinkPair?>).value =
            Handoff.LinkPair("DESK", InetAddress.getByName("127.0.0.1"), port, "123456", signIn = false)
        val heard = MutableStateFlow<String?>(null)
        val listening = CoroutineScope(Dispatchers.Unconfined).launch {
            handoff.events.collect { if (it != tr(R.string.connecting_to, "DESK")) heard.value = it }
        }
        handoff.answerLinkPair(true)
        try { withTimeout(20_000) { heard.first { it != null }!! } } finally { listening.cancel(); container.closeAfterTest() }
    }

    private val cellular = listOf(NetworkCapabilities.TRANSPORT_CELLULAR)

    @Test fun onMobileDataAloneItSaysSo() {
        networks(cellular)
        assertEquals("This phone is on mobile data. Turn on Wi-Fi and join the same network as DESK.", said())
    }

    @Test fun aVpnOverMobileDataIsStillMobileData() {
        networks(cellular, cellular + NetworkCapabilities.TRANSPORT_VPN)
        assertEquals("This phone is on mobile data. Turn on Wi-Fi and join the same network as DESK.", said())
    }

    @Test fun onWiFiTheMessageIsAsBefore() {
        networks(cellular, listOf(NetworkCapabilities.TRANSPORT_WIFI))
        assertEquals(tr(R.string.couldn_t_reach_is_prism_open, "DESK"), said())
    }
}
