package com.prism.music.data

import android.content.Context
import com.prism.music.R
import com.prism.music.tr
import okhttp3.Response
import java.net.UnknownHostException

/**
 * Thrown at the network layer when Offline mode is on and a client tries to reach an internet address.
 * Extends [UnknownHostException] so playback retries ([com.prism.music.playback.networkFailure]) and error screens
 * treat it as an offline connection failure without extra special cases.
 */
class OfflineModeException(message: String = "Offline mode is on") : UnknownHostException(message)

/**
 * Network-level enforcement for Offline mode (N3).
 *
 * When [active] is true, [Interceptor] blocks every outbound request except addresses on the home network
 * ([isHomeHost]: loopback, RFC 1918, link-local, IPv6 ULA, `localhost`, and `<name>.local` mDNS names), without ever
 * triggering a DNS lookup.
 */
object OfflineMode {
    private const val PREFS = "offline_mode"
    private const val KEY = "on"

    /** Process-wide mirror of Offline mode for clients that live outside a single container (Coil, RssGuard, WebViews). */
    @Volatile var active: Boolean = false

    /** Synchronous read for cold start, before DataStore finishes its first read. */
    fun saved(context: Context): Boolean = runCatching {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false)
    }.getOrDefault(false)

    /** Synchronous write kept in step with DataStore so a restart with Offline mode on leaks nothing at startup. */
    fun save(context: Context, on: Boolean) {
        active = on
        runCatching { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply() }
    }

    /** Plain-word offline message: names Offline mode and where to turn it off when the switch is on. */
    fun message(offlineMode: Boolean): String =
        if (offlineMode) tr(R.string.offline_mode_on_hint) else tr(R.string.you_re_offline_check_your_connection)

    /**
     * Whether [host] names a device on the home network (casting, paired sync, web remote, Listen Together).
     * Parses IPv4 and IPv6 strictly in pure code so no hostname or malformed literal ever reaches DNS.
     * Supports IPv6 zone IDs (`%wlan0` or URL-encoded `%25wlan0`), rejects bare `.local`, and blocks CGNAT `100.64.0.0/10`.
     */
    fun isHomeHost(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]").removeSuffix(".").lowercase()
        if (h.isEmpty()) return false
        if (h == "localhost") return true
        if (h.endsWith(".local")) {
            val label = h.removeSuffix(".local")
            return label.isNotEmpty() && !label.startsWith('.') && !label.endsWith('.')
        }
        parseIpv4(h)?.let { return isHomeIpv4(it) }
        val v6 = stripZone(h)
        parseIpv6(v6)?.let { return isHomeIpv6(it) }
        return false
    }

    private fun stripZone(host: String): String {
        val pct25 = host.indexOf("%25")
        if (pct25 >= 0) return host.substring(0, pct25)
        val pct = host.indexOf('%')
        return if (pct >= 0) host.substring(0, pct) else host
    }

    private fun parseIpv4(host: String): ByteArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun isHomeIpv4(b: ByteArray): Boolean {
        val b0 = b[0].toInt() and 0xff
        val b1 = b[1].toInt() and 0xff
        return b0 == 127 || // 127.0.0.0/8 loopback
            b0 == 10 || // 10.0.0.0/8 RFC 1918
            (b0 == 172 && b1 in 16..31) || // 172.16.0.0/12 RFC 1918
            (b0 == 192 && b1 == 168) || // 192.168.0.0/16 RFC 1918
            (b0 == 169 && b1 == 254) // 169.254.0.0/16 link-local (100.64.0.0/10 CGNAT stays blocked)
    }

    private fun parseIpv6(host: String): ByteArray? {
        if (!host.contains(':')) return null
        val doubleColon = host.indexOf("::")
        if (doubleColon >= 0 && host.indexOf("::", doubleColon + 2) >= 0) return null

        val leftStr = if (doubleColon >= 0) host.substring(0, doubleColon) else host
        val rightStr = if (doubleColon >= 0) host.substring(doubleColon + 2) else ""
        if ((leftStr.startsWith(':') || leftStr.endsWith(':')) || (rightStr.startsWith(':') || rightStr.endsWith(':'))) return null

        val left = if (leftStr.isEmpty()) emptyList() else leftStr.split(':')
        val right = if (rightStr.isEmpty()) emptyList() else rightStr.split(':')

        val groups = IntArray(8)
        var embeddedV4: ByteArray? = null
        val rightTokens = if (right.isNotEmpty() && right.last().contains('.')) {
            embeddedV4 = parseIpv4(right.last()) ?: return null
            right.dropLast(1)
        } else if (doubleColon < 0 && left.isNotEmpty() && left.last().contains('.')) {
            embeddedV4 = parseIpv4(left.last()) ?: return null
            emptyList()
        } else {
            right
        }
        val leftTokens = if (doubleColon < 0 && embeddedV4 != null) left.dropLast(1) else left

        val v4Groups = if (embeddedV4 != null) 2 else 0
        val total = leftTokens.size + rightTokens.size + v4Groups
        if (doubleColon >= 0) {
            if (total >= 8) return null
        } else {
            if (total != 8) return null
        }

        fun parseGroup(s: String): Int? {
            if (s.isEmpty() || s.length > 4 || !s.all { it in '0'..'9' || it in 'a'..'f' }) return null
            return s.toIntOrNull(16)
        }

        for (i in leftTokens.indices) {
            groups[i] = parseGroup(leftTokens[i]) ?: return null
        }
        val rightStart = 8 - v4Groups - rightTokens.size
        for (i in rightTokens.indices) {
            groups[rightStart + i] = parseGroup(rightTokens[i]) ?: return null
        }
        if (embeddedV4 != null) {
            groups[6] = ((embeddedV4[0].toInt() and 0xff) shl 8) or (embeddedV4[1].toInt() and 0xff)
            groups[7] = ((embeddedV4[2].toInt() and 0xff) shl 8) or (embeddedV4[3].toInt() and 0xff)
        }

        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[i * 2] = (groups[i] ushr 8).toByte()
            out[i * 2 + 1] = (groups[i] and 0xff).toByte()
        }
        return out
    }

    private fun isHomeIpv6(b: ByteArray): Boolean {
        val b0 = b[0].toInt() and 0xff
        val b1 = b[1].toInt() and 0xff
        // ::1 loopback
        if ((0 until 15).all { b[it].toInt() == 0 } && b[15].toInt() == 1) return true
        // fe80::/10 link-local
        if (b0 == 0xfe && (b1 and 0xc0) == 0x80) return true
        // fc00::/7 unique local
        if ((b0 and 0xfe) == 0xfc) return true
        // ::ffff:a.b.c.d IPv4-mapped
        if ((0 until 10).all { b[it].toInt() == 0 } && b[10] == (-1).toByte() && b[11] == (-1).toByte()) {
            return isHomeIpv4(b.copyOfRange(12, 16))
        }
        return false
    }

    /** OkHttp interceptor placed on every client (application + network); blocks internet hosts while allowing home-network traffic. */
    class Interceptor(private val isOffline: () -> Boolean = { active }) : okhttp3.Interceptor {
        override fun intercept(chain: okhttp3.Interceptor.Chain): Response {
            val request = chain.request()
            if (isOffline() && !isHomeHost(request.url.host)) throw OfflineModeException()
            return chain.proceed(request)
        }
    }
}
