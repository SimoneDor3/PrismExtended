package com.prism.music.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether the phone can reach the internet right now, and over what. Offline, Prism shows what it saved (playlists,
 * covers, downloads) instead of waiting on requests that can't go anywhere; on mobile data, data saver applies.
 */
class NetworkState(context: Context, initialOffline: Boolean = OfflineMode.saved(context)) {
    private val appContext = context.applicationContext
    private val cm = context.getSystemService(ConnectivityManager::class.java)

    private val _offlineMode = MutableStateFlow(initialOffline.also { OfflineMode.save(appContext, it) })
    /** True while the user's Offline mode switch is on. */
    val offlineMode: StateFlow<Boolean> = _offlineMode

    private val _online = MutableStateFlow(!_offlineMode.value && read().first)
    /** A network with internet access (see [read]), always false while [offlineMode] is on. */
    val online: StateFlow<Boolean> = _online
    /** When [online] last went false ([android.os.SystemClock.elapsedRealtime]); offline from the start, since then. */
    @Volatile private var lostAtMs = android.os.SystemClock.elapsedRealtime() - if (_offlineMode.value) OFFLINE_GRACE_MS else 0L

    /**
     * C27 (1.8.9.6): how long the phone has been without a network as far as the callbacks say, 0 while [online]. A
     * moment's loss (a handover from Wi-Fi to mobile data, a flap) stays under [OFFLINE_GRACE_MS]; playback acts on
     * being offline (failing a stream at once, moving on to a song on the phone) only past it.
     */
    fun offlineForMs(now: Long = android.os.SystemClock.elapsedRealtime()): Long =
        if (_online.value) 0L else (now - lostAtMs).coerceAtLeast(0L)
    private val _metered = MutableStateFlow(read().second)
    /** On mobile data (or another network that charges by use). */
    val metered: StateFlow<Boolean> = _metered

    /**
     * A network with internet that isn't stuck behind a sign-in page counts as online. Android's own check
     * (VALIDATED) isn't required: it fails on some networks that work fine, and Prism would act offline there.
     */
    private fun read(): Pair<Boolean, Boolean> = of(cm?.getNetworkCapabilities(cm.activeNetwork))

    private fun of(caps: NetworkCapabilities?): Pair<Boolean, Boolean> {
        caps ?: return false to true
        return (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) to
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** [block] runs (on a background thread) each time the phone gets back online. */
    fun onReconnect(block: () -> Unit) { listeners += block }

    private val switch = NetworkSwitch()
    private val _changes = MutableStateFlow(0)
    /**
     * 1.8.7: goes up each time the phone moves to another network or comes back online (not for the first network
     * seen, nor for changes within one network). Playback lifts its blocks on songs that failed on the old one.
     */
    val changes: StateFlow<Int> = _changes

    init {
        // The default network's own capabilities, as the callback hands them over: activeNetwork can lag behind it (seen
        // after Android's system restarted: the phone was back on mobile data, Prism stayed "offline").
        runCatching {
            cm?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = update(of(caps), network)
                override fun onLost(network: Network) = update(false to true, null)
                override fun onAvailable(network: Network) = update(of(cm.getNetworkCapabilities(network)), network)
            })
        }
    }

    /** Turns Offline mode on or off at runtime without a restart. */
    fun setOfflineMode(on: Boolean) {
        OfflineMode.save(appContext, on)
        val changed = _offlineMode.value != on
        _offlineMode.value = on
        if (on) {
            synchronized(switch) { switch.seen(null, false) }
            lostAtMs = android.os.SystemClock.elapsedRealtime() - OFFLINE_GRACE_MS
            _online.value = false
        } else if (changed) {
            val activeNet = cm?.activeNetwork
            val (sysOnline, sysMetered) = of(cm?.getNetworkCapabilities(activeNet))
            val back = sysOnline && !_online.value
            if (synchronized(switch) { switch.seen(activeNet, sysOnline) }) _changes.value++
            _online.value = sysOnline
            _metered.value = sysMetered
            if (back) listeners.forEach { runCatching { it() } }
        }
    }

    fun isOfflineMode(): Boolean = _offlineMode.value

    /** Plain-word offline message: names Offline mode when the switch is on. */
    fun offlineMessage(): String = OfflineMode.message(_offlineMode.value)

    private fun update(state: Pair<Boolean, Boolean>, network: Network?) {
        val effective = !_offlineMode.value && state.first
        if (synchronized(switch) { switch.seen(network, effective) }) _changes.value++
        update(state)
    }

    private fun update(state: Pair<Boolean, Boolean>) {
        val (sysOnline, metered) = state
        val online = !_offlineMode.value && sysOnline
        val back = online && !_online.value
        if (!online && _online.value) lostAtMs = android.os.SystemClock.elapsedRealtime()
        _online.value = online
        _metered.value = metered
        if (back) listeners.forEach { runCatching { it() } }
    }

    /** True when it's worth trying the network (a fresh check, as the callback can lag a moment behind). */
    fun isOnline(): Boolean = !_offlineMode.value && read().first

    companion object {
        /** C27: a network gone for less than this may be a handover or a flap; playback rides it out first. */
        const val OFFLINE_GRACE_MS = 5_000L
    }
}

/**
 * Tells a move to another network from the callbacks of one ([NetworkState.changes]): true when the phone is online now
 * and was offline before, or on another network. The first network seen only sets where it starts.
 */
internal class NetworkSwitch {
    private var known = false
    private var current: Any? = null

    fun seen(network: Any?, online: Boolean): Boolean {
        val was = current
        val wasKnown = known
        known = true
        current = if (online) network else null
        return online && wasKnown && was != network
    }
}
