package com.prism.music.core

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicLongArray

/** What a request's bytes are for, as the diagnostics log names it (#845). */
enum class DataKind(val label: String) {
    AUDIO("audio"), COVERS("covers"), YOUTUBE("YouTube Music"), LINKS("links"), NEWPIPE("NewPipe"), LYRICS("lyrics"),
    VIDEO("canvas and video"), DOWNLOADS("downloads"), OTHER("other");

    companion object {
        /** The kind a request was marked with ([countedAs]), else what its address says. The address goes no further. */
        fun of(request: Request): DataKind {
            request.tag(DataKind::class.java)?.let { return it }
            val host = request.url.host
            return when {
                host.endsWith("googlevideo.com") -> if (request.url.queryParameter("mime")?.startsWith("video") == true) VIDEO else AUDIO
                host.endsWith("googleusercontent.com") || host.endsWith("ggpht.com") || host.endsWith("ytimg.com") -> COVERS
                host == "youtube.com" || host.endsWith(".youtube.com") || host.endsWith("youtubei.googleapis.com") -> YOUTUBE
                else -> OTHER
            }
        }
    }
}

/**
 * #845: how many bytes came over the network for each [DataKind], on metered networks and others. A network interceptor,
 * so what a cache answers isn't counted, a range counts as what it brought, and a cancelled request as what was read of
 * it. Answers' bodies only, as they came (still compressed). Only sums are kept: no address, id or title. One atomic
 * add for each read (8 KB or so).
 */
class DataUse(
    /** Read once for each answer: keep it cheap. */
    @Volatile var metered: () -> Boolean = { false },
) : Interceptor {
    private val bytes = AtomicLongArray(CELLS)
    private val requests = AtomicLongArray(CELLS)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val cell = cell(DataKind.of(request), metered())
        requests.incrementAndGet(cell)
        return response.newBuilder().body(Counted(response.body, cell)).build()
    }

    private inner class Counted(private val inner: ResponseBody, private val cell: Int) : ResponseBody() {
        private val source = object : ForwardingSource(inner.source()) {
            override fun read(sink: Buffer, byteCount: Long): Long =
                super.read(sink, byteCount).also { if (it > 0) bytes.addAndGet(cell, it) }
        }.buffer()

        override fun contentType() = inner.contentType()
        override fun contentLength() = inner.contentLength()
        override fun source() = source
    }

    fun bytes(kind: DataKind, metered: Boolean): Long = bytes[cell(kind, metered)]
    fun requests(kind: DataKind, metered: Boolean): Long = requests[cell(kind, metered)]

    private val saidBytes = LongArray(CELLS)
    private val saidRequests = LongArray(CELLS)

    /** What came since the last call, as one line; null when nothing did. */
    @Synchronized fun sinceLast(): String? {
        val b = LongArray(CELLS) { i -> bytes[i].let { now -> (now - saidBytes[i]).also { saidBytes[i] = now } } }
        val r = LongArray(CELLS) { i -> requests[i].let { now -> (now - saidRequests[i]).also { saidRequests[i] = now } } }
        return text(b, r)
    }

    /** Everything since Prism started; null when nothing came yet. */
    fun total(): String? = text(LongArray(CELLS) { bytes[it] }, LongArray(CELLS) { requests[it] })

    companion object {
        private val KINDS = DataKind.entries
        private val CELLS = KINDS.size * 2
        private fun cell(kind: DataKind, metered: Boolean) = kind.ordinal + if (metered) 0 else KINDS.size

        /** "metered 1.5 MB: audio 1.2 MB in 2, covers 340 KB in 21; not metered 80 KB: …", the biggest first. */
        private fun text(bytes: LongArray, requests: LongArray): String? = listOf("metered" to true, "not metered" to false)
            .mapNotNull { (name, metered) ->
                val used = KINDS.filter { requests[cell(it, metered)] > 0 || bytes[cell(it, metered)] > 0 }.sortedByDescending { bytes[cell(it, metered)] }
                if (used.isEmpty()) return@mapNotNull null
                "$name ${size(used.sumOf { bytes[cell(it, metered)] })}: " +
                    used.joinToString { "${it.label} ${size(bytes[cell(it, metered)])} in ${requests[cell(it, metered)]}" }
            }.ifEmpty { null }?.joinToString("; ")

        fun size(bytes: Long): String =
            if (bytes >= 1_000_000) "%.1f MB".format(Locale.US, bytes / 1e6) else "${(bytes + 999) / 1000} KB"
    }
}

/** This client with its requests marked as [kind]; one marked already (a client made from another) keeps its first mark. */
fun OkHttpClient.countedAs(kind: DataKind): OkHttpClient = newBuilder().apply {
    // First of all: the stream interceptor makes its own requests out of the one it's given, marks and all.
    interceptors().add(0, Interceptor { chain ->
        val r = chain.request()
        chain.proceed(if (r.tag(DataKind::class.java) != null) r else r.newBuilder().tag(DataKind::class.java, kind).build())
    })
}.build()
