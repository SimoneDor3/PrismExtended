package com.prism.music

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import com.prism.music.data.UpdateProgress
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.UpdateBanner
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * I411 (#872): the update box on Home vanished when tapped because × sat inside the right side of the box with no
 * separation. × gets its own 48 dp target clearly apart from the update box, and the whole rest of the box starts
 * the update.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w360dp-h640dp-xhdpi")
class UpdateBannerTapTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var made: Lazy<AppContainer>
    private val container get() = made.value

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("updates", Context.MODE_PRIVATE).edit()
            .clear()
            .putString("latest_version", "99.0.0")
            .putString("latest_url", "https://example.invalid/Prism.apk")
            .putLong("checked_at", System.currentTimeMillis())
            .commit()
        made = lazy { AppContainer(app) }
        container
    }

    @After fun tearDown() {
        made.closeAfterTest()
        RuntimeEnvironment.getApplication().getSharedPreferences("updates", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun showBanner() {
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides container, LocalNavigator provides nav) {
                    Box(Modifier.fillMaxWidth().testTag("bannerHost")) { UpdateBanner() }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test fun tappingNearDismissDoesNotDismissAndTappingBoxStartsUpdate() {
        showBanner()
        val dismiss = compose.onNodeWithContentDescription(tr(R.string.dismiss))
        val dismissBounds = dismiss.getBoundsInRoot()
        assertTrue("× has at least a 48 dp wide touch target: $dismissBounds", dismissBounds.right - dismissBounds.left >= 48.dp)
        assertTrue("× has at least a 48 dp tall touch target: $dismissBounds", dismissBounds.bottom - dismissBounds.top >= 48.dp)

        // The text column must be clearly separated from × (at least 8 dp gap, not flush against ×).
        val titleBounds = compose.onNodeWithText(tr(R.string.prism_is_available, "99.0.0"), useUnmergedTree = true).getBoundsInRoot()
        assertTrue(
            "update box text (${titleBounds.right}) should be clearly apart from × (${dismissBounds.left})",
            dismissBounds.left - titleBounds.right >= 16.dp,
        )

        // Tapping just inside the right area where the old × overlapped the box (4 dp left of the new ×) must not dismiss.
        val hostBounds = compose.onNodeWithTag("bannerHost").getBoundsInRoot()
        compose.onNodeWithTag("bannerHost").performTouchInput {
            val nearX = (dismissBounds.left - 4.dp).toPx()
            val centerY = ((dismissBounds.top + dismissBounds.bottom) / 2).toPx()
            click(Offset(nearX.coerceAtLeast(hostBounds.left.toPx() + 1f), centerY))
        }
        compose.waitForIdle()
        assertNotNull("tapping near but not on × must not dismiss the update box", container.updates.available.value)

        // Tapping the update box starts the update (NeedsPermission in Robolectric where canRequestPackageInstalls is false).
        compose.onNodeWithText(tr(R.string.prism_is_available, "99.0.0")).performClick()
        compose.waitForIdle()
        assertNotNull("starting the update keeps the banner visible", container.updates.available.value)
        assertTrue(
            "tapping the update box starts the update, got ${container.updates.progress.value}",
            container.updates.progress.value is UpdateProgress.NeedsPermission || container.updates.progress.value is UpdateProgress.Downloading,
        )
    }

    @Test fun tappingDirectlyOnDismissHidesBanner() {
        showBanner()
        compose.onNodeWithContentDescription(tr(R.string.dismiss)).performClick()
        compose.waitForIdle()
        assertNull("tapping × directly dismisses the update banner", container.updates.available.value)
    }
}
