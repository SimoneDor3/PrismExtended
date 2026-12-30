package desktop.net

import com.prism.music.data.OfflineMode
import com.prism.music.data.stream.Ipv4OnlyDns
import com.prism.music.data.stream.NetFamily
import com.prism.music.data.stream.StreamResolver
import com.prism.music.data.stream.StreamWatch
import com.prism.music.data.stream.YouTubeStreamInterceptor
import okhttp3.OkHttpClient
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit

/**
 * The desktop's HTTP clients, wired exactly as Android's AppContainer wires them (`http` and `streamHttp`): googlevideo
 * links go through Prism's own YouTubeStreamInterceptor (POST with rn, chunked ranges at line speed, IPv4 step, 5xx
 * retries) and the resolver hears how each link fared. Never fetch a stream with a plain client.
 */
class StreamHttp {
    /** The time for a party by link, from the dates of YouTube's answers (nothing is asked for it). */
    val networkTime = com.prism.music.playback.together.NetworkTime(System::currentTimeMillis, { System.nanoTime() / 1_000_000 }, sleeps = true)

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(OfflineMode.Interceptor())
        .addNetworkInterceptor(OfflineMode.Interceptor())
        .addNetworkInterceptor(networkTime)
        .build()

    @Volatile var resolver: StreamResolver? = null

    val streamHttp: OkHttpClient = run {
        val chunks = http.newBuilder().addNetworkInterceptor(NetFamily.Tag).build()
        val ipv4 = chunks.newBuilder().dns(Ipv4OnlyDns()).build()
        val watch = StreamWatch { url, code, family -> resolver?.fetched(url, code, family) }
        http.newBuilder()
            .addInterceptor(YouTubeStreamInterceptor(chunks, ipv4Client = ipv4, watch = watch))
            .addNetworkInterceptor(NetFamily.Tag)
            .build()
    }

    /** Stops every in-flight internet request on this app's clients while leaving home-network calls alone. */
    fun cancelInternetCalls() = cancelInternetCalls(http, streamHttp)

    companion object {
        /** Cancels queued and running calls to non-home hosts across [clients] (used when Offline mode turns on). */
        fun cancelInternetCalls(vararg clients: OkHttpClient) {
            val seen = IdentityHashMap<okhttp3.Dispatcher, Unit>()
            for (c in clients) {
                val d = c.dispatcher
                if (seen.put(d, Unit) != null) continue
                (d.queuedCalls() + d.runningCalls()).forEach { call ->
                    if (!OfflineMode.isHomeHost(call.request().url.host)) call.cancel()
                }
            }
        }
    }
}
