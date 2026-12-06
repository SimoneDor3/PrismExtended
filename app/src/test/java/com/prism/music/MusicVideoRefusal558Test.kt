package com.prism.music

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.stream.StreamException
import com.prism.music.data.stream.StreamResolver
import com.prism.music.data.stream.WayMemory
import com.prism.music.playback.MAX_VIDEO_REFUSAL_RETRIES
import com.prism.music.playback.VideoRetry
import com.prism.music.playback.videoRetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * GitHub #558: when YouTube refuses a music video on one client (403 on its link, LOGIN_REQUIRED, UNPLAYABLE, or
 * audio-only), Prism moves on to YouTube's other clients in [StreamResolver.AccountClients.order] instead of asking
 * the same refused client again, and gives up quickly when none works.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MusicVideoRefusal558Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var signedIn: SettingsRepository? = null

    @After fun signOut() {
        val s = signedIn ?: return
        s.logout()
        runBlocking { withTimeout(10_000) { s.flow.first { !it.isLoggedIn } } }
    }

    /** Fake YouTube where [answerFor] decides what each client returns for `/player`. */
    private inner class FakeYouTube(
        account: Boolean = true,
        private val answerFor: (client: String, videoId: String, n: Int) -> String,
    ) {
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        private val counter = AtomicInteger()

        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val text = when {
                path.endsWith("/player") -> {
                    val buf = okio.Buffer().also { req.body?.writeTo(it) }
                    val body = InnerTube.json.parseToJsonElement(buf.readUtf8()).jsonObject
                    val client = body["context"]!!.jsonObject["client"]!!.jsonObject
                    val name = client["clientName"]!!.toString().trim('"').let { n ->
                        if (n == "TVHTML5" && "deviceMake" in client) "TV_SAMSUNG"
                        else if (n == "TVHTML5" && client["clientVersion"]?.toString()?.trim('"') == InnerTube.TV_OLD_CLIENT_VERSION) "TV_OLD"
                        else n
                    }
                    val id = body["videoId"].toString().trim('"')
                    asked += "$name $id"
                    answerFor(name, id, counter.incrementAndGet())
                }
                path.contains("visitor_id") -> """{"responseContext":{"visitorData":"v"}}"""
                else -> "{}"
            }
            val ok = path.endsWith("/player") || path.contains("visitor_id")
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (ok) 200 else 404).message("fake")
                .body(text.toResponseBody("application/json".toMediaType())).build()
        }).build()

        val settings = SettingsRepository(context, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val streams: StreamResolver

        init {
            context.getSharedPreferences(WayMemory.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
            runBlocking {
                if (account) {
                    signedIn = settings
                    settings.saveAccount("SAPISID=abc; __Secure-3PAPISID=abc", "visitor", "user||")
                }
                settings.setPremiumStream(false)
                withTimeout(10_000) { settings.flow.first { it.isLoggedIn == account && !it.premiumStream } }
            }
            streams = StreamResolver(context, http, settings, InnerTube(http, { settings.current }))
            streams.networkNow = { "net-558" }
        }
    }

    private fun playable(id: String, client: String, n: Int, withVideo: Boolean = true): String {
        val audioUrl = "https://rr1---sn-test.googlevideo.com/videoplayback?id=o-$id&ei=a$n&itag=251&expire=9999999999&clen=1000&c=$client"
        val videoFormat = if (withVideo) {
            val videoUrl = "https://rr1---sn-test.googlevideo.com/videoplayback?id=o-$id&ei=v$n&itag=137&expire=9999999999&clen=5000&c=$client"
            """,{"itag":137,"mimeType":"video/mp4; codecs=\"avc1.640028\"","url":"$videoUrl","bitrate":"1500000","contentLength":"5000","height":1080,"fps":24}"""
        } else ""
        return """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[""" +
            """{"itag":251,"mimeType":"audio/webm; codecs=\"opus\"","url":"$audioUrl","averageBitrate":"130000","contentLength":"1000","approxDurationMs":"200000"}$videoFormat""" +
            """]},"videoDetails":{"lengthSeconds":"200"}}"""
    }

    private fun refused(status: String, reason: String) =
        """{"playabilityStatus":{"status":"$status","reason":"$reason"}}"""

    @Test fun musicVideoTriesNextAccountClientAfter403Refusal() {
        // #558's log: visionOS is bot-blocked, NewPipe fails, TV_SAMSUNG's link gets 403 (v6 and v4);
        // the next resolve must move on to WEB_EMBEDDED instead of asking TV_SAMSUNG again.
        val yt = FakeYouTube(account = true) { client, id, n ->
            when (client) {
                "VISIONOS" -> refused("LOGIN_REQUIRED", "Sign in to confirm you're not a bot")
                else -> playable(id, client, n)
            }
        }

        val first = yt.streams.resolve("vid558", withVideo = true)
        assertEquals("TV_SAMSUNG", first.client)
        assertNotNull(first.videoUrl)

        // First 403: IPv4 step retries TV_SAMSUNG once.
        yt.streams.invalidate("vid558", refused = true)
        assertTrue(yt.streams.hasAnotherWay("vid558"))
        val second = yt.streams.resolve("vid558", withVideo = true)
        assertEquals("TV_SAMSUNG", second.client)

        // Second 403 (IPv4 refused too): TV_SAMSUNG is recorded as refused; next resolve moves to WEB_EMBEDDED.
        yt.streams.invalidate("vid558", refused = true)
        assertTrue(yt.streams.hasAnotherWay("vid558"))
        val third = yt.streams.resolve("vid558", withVideo = true)
        assertEquals("expected next client after TV_SAMSUNG refusal, asked=${yt.asked}", "WEB_EMBEDDED_PLAYER", third.client)
        assertNotNull(third.videoUrl)
        assertEquals("TV_SAMSUNG not asked a third time", 2, yt.asked.count { it == "TV_SAMSUNG vid558" })
    }

    @Test fun musicVideoMovesPastLoginRequiredAndUnplayableClients() {
        val yt = FakeYouTube(account = true) { client, id, n ->
            when (client) {
                "VISIONOS" -> refused("LOGIN_REQUIRED", "Sign in to confirm your age")
                "TV_SAMSUNG" -> refused("UNPLAYABLE", "This video is not available")
                "WEB_EMBEDDED_PLAYER" -> playable(id, client, n)
                else -> refused("UNPLAYABLE", "nope")
            }
        }

        val resolved = yt.streams.resolve("vidAge", withVideo = true)
        assertEquals("WEB_EMBEDDED_PLAYER", resolved.client)
        assertNotNull(resolved.videoUrl)
        assertTrue("tried TV_SAMSUNG before WEB_EMBEDDED: ${yt.asked}", yt.asked.any { it.startsWith("TV_SAMSUNG") })
    }

    @Test fun musicVideoPrefersClientWithVideoFormats() {
        val yt = FakeYouTube(account = true) { client, id, n ->
            when (client) {
                "VISIONOS" -> refused("LOGIN_REQUIRED", "Sign in")
                "TV_SAMSUNG" -> playable(id, client, n, withVideo = false)
                "WEB_EMBEDDED_PLAYER" -> playable(id, client, n, withVideo = true)
                else -> refused("UNPLAYABLE", "nope")
            }
        }

        val resolved = yt.streams.resolve("vidAudioOnly", withVideo = true)
        assertEquals("WEB_EMBEDDED_PLAYER", resolved.client)
        assertNotNull("got a video URL from the client that has video formats", resolved.videoUrl)
    }

    @Test fun givesUpQuicklyWhenEveryAccountClientIsRefused() {
        val yt = FakeYouTube(account = true) { client, id, n ->
            when (client) {
                "VISIONOS" -> refused("LOGIN_REQUIRED", "Sign in to confirm you're not a bot")
                else -> playable(id, client, n)
            }
        }

        // First client: v6 + v4 both refused; remaining 4 clients: 1 refusal each (ipv4NoHelp is set after first v4 refusal).
        val seenClients = mutableListOf<String?>()
        repeat(StreamResolver.AccountClients.order.size + 1) {
            val r = yt.streams.resolve("vidDead", withVideo = true)
            seenClients += r.client
            yt.streams.invalidate("vidDead", refused = true)
        }
        assertEquals("every account client tried once after IPv4 gave up", 5, seenClients.distinct().size)

        // All account clients refused + visionOS bot-blocked: next resolve fails without re-asking any account client.
        val countBefore = yt.asked.size
        try {
            yt.streams.resolve("vidDead", withVideo = true)
            fail("expected StreamException when every client is refused")
        } catch (_: StreamException) {
            // expected
        }
        assertEquals("no refused account client asked again", countBefore, yt.asked.size)
    }

    @Test fun videoRetryAllowsSteppingThroughClientsOn403AndStopsWhenNoneLeft() {
        // 403 allows up to MAX_VIDEO_REFUSAL_RETRIES when another way exists.
        assertEquals(VideoRetry(forgetCachedSound = false, serverBusy = false), videoRetry(403, false, false, lastRetryAt = 1_000, now = 2_000, refusalTries = 0, hasAnotherWay = true))
        assertEquals(VideoRetry(forgetCachedSound = false, serverBusy = false), videoRetry(403, false, false, lastRetryAt = 1_000, now = 2_000, refusalTries = 1, hasAnotherWay = true))
        assertEquals(VideoRetry(forgetCachedSound = false, serverBusy = false), videoRetry(403, false, false, lastRetryAt = 1_000, now = 2_000, refusalTries = 2, hasAnotherWay = true))
        assertNull("stops at the refusal cap", videoRetry(403, false, false, lastRetryAt = 1_000, now = 2_000, refusalTries = MAX_VIDEO_REFUSAL_RETRIES, hasAnotherWay = true))
        assertNull("gives up at once when no other way is left", videoRetry(403, false, false, lastRetryAt = null, now = 2_000, refusalTries = 0, hasAnotherWay = false))

        // AccountClients.without drops refused clients while preserving order.
        val withoutFirst = StreamResolver.AccountClients.without(setOf(InnerTube.PlayerClient.TV_SAMSUNG))
        assertFalse(InnerTube.PlayerClient.TV_SAMSUNG in withoutFirst)
        assertEquals(InnerTube.PlayerClient.WEB_EMBEDDED, withoutFirst.first())
    }
}
