package com.prism.music.playback

import android.net.ConnectivityManager
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.TestHooks
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * I430 / I425 (1.9.1): "a song stops for 5 to 10 s, then goes on by itself". GitHub #812's log (1.9.0, signed out): the
 * next song's first 320 KB were saved ahead (Load ahead), and when it played, its link was refused (403) at byte 327680,
 * the first byte not saved, again and again. Live from the PC (20 Dec), YouTube refuses every link
 * asked for with some visitor ids, often only past its first part ([com.prism.music.VisitorRefusal430Test]). A song whose link is refused part-way must read on
 * from a fresh link at once, while what's loaded still plays: no stop, no error.
 */
@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class RefusedMidSong430Test {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private var service: ServiceController<PlaybackService>? = null

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun pass(ms: Long, until: () -> Boolean = { false }) {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end && !until()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            Thread.sleep(2)
        }
    }

    @Before fun fresh() {
        links.clear(); refusedFrom.clear()
    }

    @After fun tearDown() {
        service?.let { runCatching { it.destroy() } }
        service = null
        PlaybackServices.running = null
        idle()
    }

    private val cm get() = app.getSystemService(ConnectivityManager::class.java)

    private fun onWifi() {
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        shadowOf(cm).setActiveNetworkInfo(
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, android.net.NetworkInfo.State.CONNECTED,
            ),
        )
        assertTrue(!cm.isActiveNetworkMetered)
    }

    private fun asksFor(id: String) = synchronized(links) { links.filter { "id=o-$id&" in it } }

    /** Plays [id] (its start saved ahead) and returns how long it stood still once started, and the error if any. */
    private fun playSavedAhead(id: String): Pair<Long, androidx.media3.common.PlaybackException?> {
        onWifi()
        c.warmUp(id, waited = true)
        assertTrue("its first 320 KB saved ahead: ${asksFor(id)}", c.playerCache.isCached(c.songCacheKey(id), 0, 327_680))
        service = Robolectric.buildService(PlaybackService::class.java).create()
        idle()
        val s = service!!.get()
        var stoodStill = 0L
        var since = -1L
        var started = false
        s.player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                println("[430] ${SystemClock.elapsedRealtime()} playWhenReady $playWhenReady reason $reason")
            }
            override fun onPositionDiscontinuity(o: Player.PositionInfo, n: Player.PositionInfo, reason: Int) {
                println("[430] ${SystemClock.elapsedRealtime()} discontinuity ${o.positionMs} -> ${n.positionMs} reason $reason")
            }
            override fun onPlaybackStateChanged(state: Int) {
                val now = SystemClock.elapsedRealtime()
                println("[430] $now state $state at ${s.player.currentPosition} ms, buffered ${s.player.bufferedPosition} ms")
                if (state == Player.STATE_READY) {
                    if (started && since >= 0) stoodStill += now - since
                    started = true; since = -1
                } else if (state == Player.STATE_BUFFERING && started) since = now
            }
        })
        s.player.setMediaItems(listOf(Song(id, "Song", durationSec = SECONDS).toMediaItem()))
        s.player.prepare()
        s.player.play()
        // Past the first byte not saved (327680, 20.48 s in) on whatever link, or an error.
        pass(90_000) { s.player.currentPosition >= 22_000 || s.player.playerError != null }
        if (since >= 0) stoodStill += SystemClock.elapsedRealtime() - since
        assertTrue("it played on past 20.48 s: at ${s.player.currentPosition} ms", s.player.currentPosition >= 22_000 || s.player.playerError != null)
        return stoodStill to s.player.playerError
    }

    @Test(timeout = 120_000) fun aLinkRefusedPartWayIsRenewedWhileTheSongPlaysOn() {
        refuse = { url, from -> from > 0 && answerOf(url) == firstAnswerOf("r430a") }
        val (stoodStill, error) = playSavedAhead("r430a")
        val asks = asksFor("r430a")
        println("[430] stood still $stoodStill ms (test time; Robolectric plays its buffer out faster than a phone)")
        assertNull("no error: $asks", error)
        assertEquals("the refused link was asked from 327680 once, then a fresh one: $asks", 1, refusedFrom.count { it.first == firstAnswerOf("r430a") })
        assertTrue("read on from 327680 on another link: $asks", asks.any { answerOf(it) != firstAnswerOf("r430a") && "from=327680" in it })
    }

    @Test(timeout = 120_000) fun withNoRefusalASongSavedAheadNeverStandsStill() {
        refuse = { _, _ -> false }
        val (stoodStill, error) = playSavedAhead("r430b")
        assertNull(error)
        println("[430] stood still $stoodStill ms with no refusal")
        assertEquals("one link, asked twice (the saved start, then the rest): ${asksFor("r430b")}", 2, asksFor("r430b").size)
    }

    companion object {
        private const val SECONDS = 60
        private val links = java.util.Collections.synchronizedList(mutableListOf<String>())
        /** The answer each song's first link came in (its first player request). */
        private val firstAnswers = java.util.concurrent.ConcurrentHashMap<String, String>()
        private val refusedFrom = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
        private val answers = java.util.concurrent.atomic.AtomicInteger()
        @Volatile private var refuse: (String, Int) -> Boolean = { _, _ -> false }

        private fun answerOf(url: String) = url.substringAfter("&ei=").substringBefore('&')
        private fun firstAnswerOf(id: String) = firstAnswers[id]

        /** [SECONDS] of silent 8 kHz 16-bit mono WAV: 16 KB a second, so 327680 bytes is 20 s in. */
        private val WAV: ByteArray by lazy {
            val data = 8_000 * 2 * SECONDS
            val out = ByteArray(44 + data)
            ByteBuffer.wrap(out, 0, 44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + data); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(8_000); putInt(16_000); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(data)
            }
            out
        }

        private fun playable(id: String, n: Int): String {
            fun f(itag: Int, kbps: Int) = """{"itag":$itag,"mimeType":"audio/webm; codecs=\"opus\"","averageBitrate":"${kbps}000","contentLength":"${WAV.size}","approxDurationMs":"${SECONDS * 1000}",""" +
                """"url":"https://rr1---sn-test.googlevideo.com/videoplayback?id=o-$id&ei=answer$n&itag=$itag&expire=9999999999&clen=${WAV.size}&c=VISIONOS"}"""
            return """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[${f(251, 130)},${f(249, 50)}]},"videoDetails":{"lengthSeconds":"$SECONDS"}}"""
        }

        @BeforeClass @JvmStatic fun youTube() {
            TestHooks.network = Interceptor { chain ->
                val req = chain.request()
                val b = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fake")
                fun json(code: Int, text: String) = b.code(code).body(text.toResponseBody("application/json".toMediaType())).build()
                when {
                    req.url.host.endsWith("googlevideo.com") -> {
                        val url = req.url.toString()
                        val from = req.header("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toInt() ?: 0
                        links += "$url from=$from"
                        println("[430] ${SystemClock.elapsedRealtime()} ask ${answerOf(url)} from $from")
                        if (refuse(url, from)) {
                            refusedFrom += answerOf(url) to from
                            return@Interceptor b.code(403).body(ByteArray(0).toResponseBody(null)).build()
                        }
                        val to = req.header("Range")?.substringAfter('-')?.toIntOrNull() ?: (WAV.size - 1)
                        val bytes = WAV.copyOfRange(from, minOf(to, WAV.size - 1) + 1)
                        b.code(if (req.header("Range") != null) 206 else 200).header("Content-Length", "${bytes.size}")
                            .apply { if (req.header("Range") != null) header("Content-Range", "bytes $from-${from + bytes.size - 1}/${WAV.size}") }
                            .body(bytes.toResponseBody(null)).build()
                    }
                    req.url.encodedPath.endsWith("/player") -> {
                        val body = InnerTube.json.parseToJsonElement(okio.Buffer().also { req.body?.writeTo(it) }.readUtf8()).jsonObject
                        val client = body["context"]!!.jsonObject["client"]!!.jsonObject["clientName"].toString().trim('"')
                        val id = body["videoId"].toString().trim('"')
                        if (client != "VISIONOS") return@Interceptor json(200, """{"playabilityStatus":{"status":"UNPLAYABLE","reason":"nope"}}""")
                        val n = answers.incrementAndGet()
                        firstAnswers.putIfAbsent(id, "answer$n")
                        json(200, playable(id, n))
                    }
                    req.url.encodedPath.contains("visitor_id") -> json(200, """{"responseContext":{"visitorData":"v"}}""")
                    else -> json(404, "{}")
                }
            }
        }

        @AfterClass @JvmStatic fun noYouTube() {
            TestHooks.network = null
        }
    }
}
