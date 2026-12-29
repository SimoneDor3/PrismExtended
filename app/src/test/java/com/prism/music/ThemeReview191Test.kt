package com.prism.music

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ColorSource
import com.prism.music.ui.theme.BLURRED_COVER_TAG
import com.prism.music.ui.theme.Backdrop
import com.prism.music.ui.theme.BackdropLayer
import com.prism.music.ui.theme.ClassicIcons
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 1.9.1 review of the shared interface parts: each of these failed before its fix. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ThemeReview191Test {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made

    @After fun close() { made.closeAfterTest() }

    /** B1: Modifier.blur does nothing before Android 12, so the cover sat sharp behind every page. */
    @Test @Config(sdk = [30]) fun beforeAndroid12TheNowPlayingBackgroundIsBlurredInSoftware() {
        compose.setContent {
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c) {
                    BackdropLayer(Backdrop.ARTWORK, photo = null, dim = 0.5f, motion = false, modifier = Modifier.fillMaxSize())
                }
            }
        }
        compose.onNodeWithTag(BLURRED_COVER_TAG).assertExists()
    }

    /** B2: the Classic icons' Search was registered under other names, so it was never shown. */
    @Test fun classicIconsHaveTheirOwnSearch() {
        assertNotNull(ClassicIcons.find("Search"))
        assertNotNull(ClassicIcons.find("SearchBold"))
    }

    /** B3: the accent still faded with Reduce motion on. */
    @Test fun withReducedMotionTheAccentChangesAtOnce() {
        var settings by mutableStateOf(AppSettings(colorSource = ColorSource.CUSTOM, accent = Color.Red.toArgb(), reduceMotion = true))
        var primary = Color.Unspecified
        compose.setContent {
            PrismTheme(settings, artworkColor = null) {
                val now = MaterialTheme.colorScheme.primary
                SideEffect { primary = now }
            }
        }
        compose.mainClock.autoAdvance = false
        settings = settings.copy(accent = Color.Blue.toArgb())
        Snapshot.sendApplyNotifications()
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        val atOnce = primary
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(primary, atOnce)
    }
}
