package com.prism.music

import com.prism.music.core.KeyValueStore
import com.prism.music.core.MemoryStore
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.AudioQuality
import com.prism.music.data.prefs.BehaviorPrefs
import com.prism.music.data.prefs.CoreSettings
import com.prism.music.data.prefs.CurrentSettings
import com.prism.music.data.prefs.DownloadQuality
import com.prism.music.data.stream.JsEngine
import com.prism.music.data.stream.StreamPlatform
import com.prism.music.data.stream.StreamResolver
import com.prism.music.download.estimatedSongBytes
import com.prism.music.download.smartSongEstimate
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * N4 (Download quality): verifies that "Same as streaming" is the default and tracks streaming quality, that High,
 * Normal and Low override streaming quality in StreamResolver (for Downloads and Smart Downloads), and that size
 * estimates match each choice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DownloadQualityTest {

    @Before
    fun setUp() {
        Strings.resources = RuntimeEnvironment.getApplication().resources
        CoreWiring.install()
    }

    @Test
    fun defaultIsSameAsStreamingAndFollowsStreamingQuality() {
        val d = AppSettings()
        assertEquals(DownloadQuality.SAME_AS_STREAMING, d.behavior.downloadQuality)
        assertNull(DownloadQuality.SAME_AS_STREAMING.audioQuality)

        for (streaming in AudioQuality.entries) {
            assertEquals(streaming, DownloadQuality.SAME_AS_STREAMING.effective(streaming))
        }
    }

    @Test
    fun explicitDownloadQualityOverridesStreamingQuality() {
        for (streaming in AudioQuality.entries) {
            assertEquals(AudioQuality.HIGH, DownloadQuality.HIGH.effective(streaming))
            assertEquals(AudioQuality.NORMAL, DownloadQuality.NORMAL.effective(streaming))
            assertEquals(AudioQuality.LOW, DownloadQuality.LOW.effective(streaming))
        }
    }

    @Test
    fun sizeEstimatesFollowEffectiveDownloadQuality() {
        // With streaming = HIGH, switching download quality to LOW reduces estimated bytes and increases song count.
        val highBytes = estimatedSongBytes(210, DownloadQuality.HIGH.effective(AudioQuality.LOW))
        val normalBytes = estimatedSongBytes(210, DownloadQuality.NORMAL.effective(AudioQuality.HIGH))
        val lowBytes = estimatedSongBytes(210, DownloadQuality.LOW.effective(AudioQuality.HIGH))
        assertTrue("HIGH > NORMAL > LOW bytes", highBytes > normalBytes && normalBytes > lowBytes)

        val sameAsLow = smartSongEstimate(5f, DownloadQuality.SAME_AS_STREAMING.effective(AudioQuality.LOW))
        val explicitLow = smartSongEstimate(5f, DownloadQuality.LOW.effective(AudioQuality.HIGH))
        val explicitHigh = smartSongEstimate(5f, DownloadQuality.HIGH.effective(AudioQuality.LOW))
        assertEquals(explicitLow, sameAsLow)
        assertTrue("LOW fits more songs in 5 GB than HIGH", explicitLow > explicitHigh)
    }

    @Test
    fun streamResolverHonorsDownloadQualityOverrideAndDefaultsToStreaming() {
        // Synthetic player response with three clear audio streams: HIGH (251 ~160k), NORMAL (140 ~128k), LOW (249 ~55k).
        val playerJson = """
            {
              "playabilityStatus": { "status": "OK" },
              "streamingData": {
                "expiresInSeconds": "21540",
                "adaptiveFormats": [
                  { "itag": 251, "url": "https://example.invalid/audio251", "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 160000, "contentLength": "4000000" },
                  { "itag": 140, "url": "https://example.invalid/audio140", "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 128000, "contentLength": "3200000" },
                  { "itag": 249, "url": "https://example.invalid/audio249", "mimeType": "audio/webm; codecs=\"opus\"", "bitrate": 55000, "contentLength": "1400000" }
                ]
              }
            }
        """.trimIndent()

        val fakeHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(playerJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        var currentSettings = AppSettings(audioQuality = AudioQuality.HIGH, lossless = false, behavior = BehaviorPrefs(downloadQuality = DownloadQuality.SAME_AS_STREAMING))
        val settings = object : CurrentSettings {
            override val current: CoreSettings get() = currentSettings
        }
        val platform = object : StreamPlatform {
            override fun isMetered(): Boolean = false
            override fun networkId(): String = "wifi"
            override fun store(name: String): KeyValueStore = MemoryStore()
            override val jsEngine: JsEngine = object : JsEngine {
                override fun open() = throw UnsupportedOperationException("not needed for direct URLs")
                override fun ejs(name: String) = throw UnsupportedOperationException("not needed for direct URLs")
            }
        }
        val innerTube = com.prism.music.data.innertube.InnerTube(fakeHttp, { currentSettings })
        val resolver = StreamResolver(platform, fakeHttp, settings, innerTube)

        // Streaming = HIGH, DownloadQuality = SAME_AS_STREAMING -> picks 251 (HIGH)
        assertEquals(251, resolver.resolve("song_dq_1", qualityOverride = DownloadQuality.SAME_AS_STREAMING.audioQuality).itag)
        // Streaming = HIGH, DownloadQuality = NORMAL -> picks 140 (NORMAL)
        assertEquals(140, resolver.resolve("song_dq_1", qualityOverride = DownloadQuality.NORMAL.audioQuality).itag)
        // Streaming = HIGH, DownloadQuality = LOW -> picks 249 (LOW)
        assertEquals(249, resolver.resolve("song_dq_1", qualityOverride = DownloadQuality.LOW.audioQuality).itag)

        // Streaming = LOW, DownloadQuality = SAME_AS_STREAMING -> follows streaming (249)
        currentSettings = currentSettings.copy(audioQuality = AudioQuality.LOW)
        assertEquals(249, resolver.resolve("song_dq_1", qualityOverride = DownloadQuality.SAME_AS_STREAMING.audioQuality).itag)
        // Streaming = LOW, DownloadQuality = HIGH -> overrides streaming (251)
        assertEquals(251, resolver.resolve("song_dq_1", qualityOverride = DownloadQuality.HIGH.audioQuality).itag)
    }
}
