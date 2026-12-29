package com.prism.music.playback.together

import okhttp3.Interceptor
import okhttp3.Response
import kotlin.math.abs

/**
 * The time for a party by link: this device's own clock, put right when the network says it is off by more than 2 seconds.
 * The network's time comes from the `Date` of answers YouTube gives anyway (nothing is ever asked for it), counted on by a
 * clock that nobody sets ([monotonicMs], which must go on while the device sleeps). So a listener who puts the device's
 * clock right later changes nothing here.
 */
class NetworkTime(
    private val wallMs: () -> Long, private val monotonicMs: () -> Long,
    /** [monotonicMs] may stand still while the device sleeps (Windows): what it was set by before says nothing after that. */
    private val sleeps: Boolean = false,
) : Interceptor {
    /** The true time less [monotonicMs], as the last answers had it. */
    private val seen = ArrayDeque<Long>()
    private var correcting = false
    private var between: Long? = null

    private fun slept() {
        if (!sleeps) return
        val now = wallMs() - monotonicMs()
        if (between.let { it != null && now - it > OFF_MS }) seen.clear()
        between = now
    }

    @Synchronized fun now(): Long {
        slept()
        val wall = wallMs()
        // (One answer alone could be wrong: another has to say the same.)
        val middle = seen.sorted().getOrNull(seen.size / 2) ?: return wall
        if (seen.count { abs(it - middle) <= OFF_MS } < ENOUGH) return wall
        val network = monotonicMs() + middle
        val off = abs(network - wall)
        // (A clock right on the limit isn't believed one moment and put right the next.)
        correcting = off > if (correcting) OFF_MS - 500 else OFF_MS
        return if (correcting) network else wall
    }

    /** An answer dated [dateMs] (whole seconds, cut off) to a question asked at [askedMs] and answered by [gotMs] ([monotonicMs]). */
    @Synchronized fun onDate(dateMs: Long, askedMs: Long, gotMs: Long) {
        slept()
        // (A slow one says too little; no server lives before Prism.)
        if (gotMs - askedMs !in 0..SLOW_MS || dateMs < EARLIEST_MS) return
        seen.addLast(dateMs + 500 - (askedMs + (gotMs - askedMs) / 2))
        while (seen.size > KEPT) seen.removeFirst()
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val asked = monotonicMs()
        val r = chain.proceed(chain.request())
        val url = r.request.url
        // (A kept copy's date, `Age`, is when it was made.)
        if (url.isHttps && HOSTS.any { url.host == it || url.host.endsWith(".$it") } && r.header("Age") == null)
            r.headers.getDate("Date")?.let { onDate(it.time, asked, monotonicMs()) }
        return r
    }

    companion object {
        const val OFF_MS = 2_000L
        private const val SLOW_MS = 1_500L
        private const val ENOUGH = 2
        private const val KEPT = 5
        private const val EARLIEST_MS = 1_796_083_200_000L
        private val HOSTS = listOf("youtube.com", "youtubei.googleapis.com")
    }
}
