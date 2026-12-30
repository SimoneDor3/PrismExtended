package com.prism.music.playback

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.stream.StreamResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** A song whose scan failed (the connection dropped, say) had no level, beat or key until Prism was started again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ScanTriedAgainTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var reads = 0
    private val mix = run {
        val settings = SettingsRepository(context, CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val http = OkHttpClient()
        MixTempo(
            context, http, StreamResolver(context, http, settings, InnerTube(http, { settings.current })),
            local = { _, _ -> reads++; throw java.io.IOException("cut off") },
        )
    }

    private fun triedAgain(scan: suspend () -> Unit) = runBlocking {
        scan()
        assertEquals(1, reads)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(9))
        scan()
        assertEquals("not over and over", 1, reads)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
        scan()
        assertEquals("tried again after ten minutes", 2, reads)
        mix.forget("song1")
        scan()
        assertEquals("and at once when it's to be measured afresh", 3, reads)
    }

    @Test fun aWholeScan() = triedAgain { mix.measure("song1", network = false) }

    @Test fun aQuickScan() = triedAgain { assertEquals(MixTempo.QuickResult.FAILED, mix.quickScan("song1", network = false)) }
}
