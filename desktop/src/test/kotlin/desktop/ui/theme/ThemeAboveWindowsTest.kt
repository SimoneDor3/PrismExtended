package desktop.ui.theme

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ColorSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Main.kt draws the theme at the app level, above the windows, where nothing window-only exists yet. A theme that
 * reads the window's size there stops the packaged app at start ("Failed to launch JVM"), which UI tests miss because
 * they always draw inside a window-like surface. These compose it the app's way.
 */
class ThemeAboveWindowsTest {

    /** A tree with nothing in it, like `application { }`'s own composition (no window owner). */
    private class NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    @Test
    fun theThemeDrawsAboveTheWindowsWithNoWindowToMeasure() = runBlocking {
        val clock = BroadcastFrameClock()
        withContext(clock) {
            val recomposer = Recomposer(coroutineContext)
            val job = launch { recomposer.runRecomposeAndApplyChanges() }
            var reached = false
            val composition = Composition(NoNodes(), recomposer)
            composition.setContent {
                PrismDesktopTheme(settings = AppSettings(), systemDark = true, inWindow = false) { reached = true }
            }
            composition.dispose()
            recomposer.cancel()
            job.cancel()
            assertTrue("the app-level theme should draw its content", reached)
        }
    }

    /** `application { }`'s own clock (skiko's YieldFrameClock): no screen to wait for, a frame is there as soon as it's asked for. */
    private object NoScreen : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R { yield(); return onFrame(System.nanoTime()) }
    }

    /**
     * 1.9.1 (PC3): a new accent, above the windows. How often the theme is made for it, and the primary color at the end.
     * The fade is 900 ms of real time.
     */
    private fun newAccent(seen: Boolean): Pair<Int, Color> = runBlocking {
        var settings by mutableStateOf(AppSettings().copy(colorSource = ColorSource.CUSTOM, accent = 0xFF1E88E5.toInt()))
        var made = 0
        var primary = Color.Unspecified
        withContext(NoScreen) {
            val recomposer = Recomposer(coroutineContext)
            val job = launch { recomposer.runRecomposeAndApplyChanges() }
            val composition = Composition(NoNodes(), recomposer)
            composition.setContent {
                PrismDesktopTheme(settings = settings, systemDark = true, inWindow = false, seen = seen) {
                    primary = androidx.compose.material3.MaterialTheme.colorScheme.primary; made++
                }
            }
            delay(200)
            made = 0
            settings = settings.copy(accent = 0xFFD81B60.toInt())
            Snapshot.sendApplyNotifications()
            val until = System.currentTimeMillis() + 1_500
            while (System.currentTimeMillis() < until) { Snapshot.sendApplyNotifications(); delay(4) }
            composition.dispose()
            recomposer.cancel()
            job.cancel()
        }
        made to primary
    }

    @Test
    fun aNewAccentFadesInAtAScreensPaceAboveTheWindows() {
        val (made, _) = newAccent(seen = true)
        assertTrue("it fades: made $made times in 900 ms", made >= 15)
        assertTrue("but no more often than a screen shows it: $made times in 900 ms", made <= 130)
    }

    @Test
    fun aNewAccentIsSimplyThereWithNoWindowToSee() {
        val (made, primary) = newAccent(seen = false)
        assertTrue("made $made times", made in 1..4)
        assertEquals("the same color as after a fade", newAccent(seen = true).second, primary)
    }

    @Test
    fun eachWindowGetsPrismsTextSizeAndItsOwnSize() {
        val settings = AppSettings().copy(textScale = 1.3f)
        var fontScale = 0f
        var widthDp = 0
        var night = 0
        val scene = ImageComposeScene(width = 900, height = 600, density = Density(1f)) {
            PrismDesktopTheme(settings = settings, systemDark = true, inWindow = false) {
                // A window puts its own density back (Windows' scaling, no Prism text size), as Window() does.
                CompositionLocalProvider(LocalDensity provides Density(1.5f, 1f)) {
                    PrismWindowLocals {
                        fontScale = LocalDensity.current.fontScale
                        widthDp = LocalConfiguration.current.screenWidthDp
                        night = LocalConfiguration.current.uiMode
                    }
                }
            }
        }
        try {
            scene.render()
        } finally {
            scene.close()
        }
        assertEquals(1.3f, fontScale, 0.001f)
        assertEquals(600, widthDp) // 900 px at 1.5x
        assertEquals(android.content.res.Configuration.UI_MODE_NIGHT_YES, night)
    }
}
