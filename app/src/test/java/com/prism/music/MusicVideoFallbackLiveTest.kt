package com.prism.music

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.stream.StreamResolver
import com.prism.music.data.stream.WayMemory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/**
 * Live against YouTube (#558): a public music video resolves with a video stream, and after a simulated refusal on the
 * first way it still resolves through YouTube's other ways.
 */
@Category(LiveNetwork::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MusicVideoFallbackLiveTest {
    @Test fun publicMusicVideoResolvesAndFallsBackAfterRefusal() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences(WayMemory.PREFS, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        val http = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
        val settings = SettingsRepository(context, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val resolver = StreamResolver(context, http, settings, InnerTube(http, { settings.current }))

        // Bohemian Rhapsody (Queen) — stable public music video.
        val first = resolver.resolve("fJ9rUzIMcZQ", withVideo = true)
        assertNotNull("first resolve has videoUrl", first.videoUrl)

        // Simulate 403 refusal on the first way (and its IPv4 step) so the resolver moves on to another way.
        resolver.invalidate("fJ9rUzIMcZQ", refused = true)
        val ipv4 = resolver.resolve("fJ9rUzIMcZQ", withVideo = true)
        assertNotNull("IPv4 step has videoUrl", ipv4.videoUrl)

        resolver.invalidate("fJ9rUzIMcZQ", refused = true)
        val fallback = resolver.resolve("fJ9rUzIMcZQ", withVideo = true)
        assertNotNull("fallback way has videoUrl", fallback.videoUrl)
    }
}
