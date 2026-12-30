package desktop.offline

import com.prism.music.data.OfflineMode
import com.prism.music.data.OfflineModeException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Am I online" on a computer (B24), in place of the phone's NetworkState (Android's validated network): a network card
 * is up with an address, and YouTube Music answers a connection ([reachable]), checked every half minute while online;
 * while not, after ten seconds, then less often (twice as long each time, up to a minute). Something that failed for
 * want of a network (a song, a page, a download: [failed]) has it look again soon: at once, or [minGapMs] after the
 * last look when failures come in a burst (one look for them all).
 * `-Dprism.offline=true` keeps it offline (checks, and trying Prism without a network on a connected PC).
 * When Offline mode (1.9.1 N3) is on, no internet probe runs and the computer counts as offline until it is turned off.
 */
class DesktopNetwork(
    private val scope: CoroutineScope,
    private val probe: () -> Boolean = ::defaultProbe,
    private val onlineEveryMs: Long = 30_000,
    private val offlineEveryMs: Long = 10_000,
    private val offlineMaxMs: Long = 60_000,
    private val minGapMs: Long = 5_000,
    initialOffline: Boolean = OfflineMode.active,
) : AutoCloseable {
    private val forced = System.getProperty("prism.offline") == "true"
    private val _offlineMode = MutableStateFlow(initialOffline)
    /** True while the user's Offline mode switch is on. */
    val offlineMode: StateFlow<Boolean> = _offlineMode
    private val _online = MutableStateFlow(!forced && !initialOffline)
    /** True while this computer reaches YouTube Music. Always false while [offlineMode] is on. */
    val online: StateFlow<Boolean> = _online
    private var job: Job? = null
    private val wake = MutableStateFlow(0)

    fun isOnline() = !_offlineMode.value && _online.value

    fun isOfflineMode(): Boolean = _offlineMode.value

    /** Plain-word offline message: names Offline mode when the switch is on. */
    fun offlineMessage(): String = OfflineMode.message(_offlineMode.value)

    /** Turns Offline mode on or off at runtime without a restart. */
    fun setOfflineMode(on: Boolean) {
        OfflineMode.active = on
        val changed = _offlineMode.value != on
        _offlineMode.value = on
        if (on) {
            _online.value = false
        } else if (changed) {
            wake.value++
        }
    }

    fun start() {
        if (job != null) return
        job = scope.launch(Dispatchers.IO) {
            var offlineWait = offlineEveryMs
            while (isActive) {
                val seen = wake.value
                if (forced || _offlineMode.value) {
                    _online.value = false
                    if (forced) awaitCancellation()
                    _offlineMode.first { !it }
                    // Waking from Offline mode: probe immediately on the next pass.
                    offlineWait = offlineEveryMs
                    continue
                }
                val lookedAt = System.currentTimeMillis()
                val ok = !forced && !_offlineMode.value && runCatching(probe).getOrDefault(false)
                _online.value = !_offlineMode.value && ok
                val wait = if (_online.value) onlineEveryMs.also { offlineWait = offlineEveryMs }
                    else offlineWait.also { offlineWait = minOf(offlineWait * 2, offlineMaxMs) }
                // Asleep till then, or till asked to look again: not before minGapMs after the last look, so a burst of
                // failures is one look. Offline mode ends either wait. (It used to wake 20 times a second to see.)
                withTimeoutOrNull(wait) {
                    combine(wake, _offlineMode) { w, off -> off || w != seen }.first { it }
                    val early = lookedAt + minGapMs - System.currentTimeMillis()
                    if (early > 0) withTimeoutOrNull(early) { _offlineMode.first { it } }
                }
            }
        }
    }

    /** Looks now, on the caller's thread (a moment; seconds when nothing answers), and says whether it's there. */
    fun lookNow(): Boolean {
        if (forced || _offlineMode.value) {
            _online.value = false
            return false
        }
        return (!forced && !_offlineMode.value && runCatching(probe).getOrDefault(false)).also {
            _online.value = !_offlineMode.value && it
        }
    }

    /** Something failed as if offline: look again soon rather than at the next check. Ignored while Offline mode is on. */
    fun recheck() { if (!_offlineMode.value) wake.value++ }

    /** Something failed: when for want of a network (no name, no connection, no answer in time), look again soon. */
    fun failed(e: Throwable) { if (!_offlineMode.value && noNetwork(e)) recheck() }

    override fun close() { job?.cancel() }

    companion object {
        /**
         * [e] (or what caused it) says the network wasn't there: a name that didn't resolve, no connection, one that
         * broke off, a timeout, a Wi-Fi sign-in page in the way (the phone's networkFailure).
         */
        fun noNetwork(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(10).any {
            it is java.net.UnknownHostException || it is java.net.SocketException || it is java.io.InterruptedIOException ||
                it is javax.net.ssl.SSLException || it is okhttp3.internal.http2.StreamResetException
        }

        fun defaultProbe(): Boolean = !OfflineMode.active && cardsUp() && reachable("music.youtube.com", 443, 3_000)

        /** A network card (not the loopback) that is up and has an address. */
        fun cardsUp(): Boolean = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().any { n ->
                n.isUp && !n.isLoopback && n.inetAddresses.toList().isNotEmpty()
            }
        }.getOrDefault(true)

        /**
         * The same check through Prism's own HTTP client, so a computer that reaches YouTube only through a proxy still
         * counts as online: a quick HEAD to YouTube Music, any answer at all.
         */
        fun throughClient(http: okhttp3.OkHttpClient): Boolean {
            if (OfflineMode.active) return false
            return runCatching {
                val quick = http.newBuilder().callTimeout(5, java.util.concurrent.TimeUnit.SECONDS).build()
                quick.newCall(okhttp3.Request.Builder().url("https://music.youtube.com/").head().build()).execute().use { true }
            }.getOrDefault(false)
        }

        /** A TCP connection to [host] opens within [timeoutMs] (its name resolving included). */
        fun reachable(host: String, port: Int, timeoutMs: Int): Boolean {
            if (OfflineMode.active && !OfflineMode.isHomeHost(host)) return false
            return runCatching {
                Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
                true
            }.getOrDefault(false)
        }
    }
}

/** True when [this] or anything in its cause chain is an [OfflineModeException]. */
fun Throwable.isOfflineModeException(): Boolean =
    generateSequence(this) { it.cause }.take(10).any { it is OfflineModeException }

/** Plain-word error message for screens: names Offline mode when it blocked the request, else [fallback]. */
fun offlineErrorMessage(e: Throwable, fallback: String): String =
    if (e.isOfflineModeException()) OfflineMode.message(true) else e.message ?: fallback
