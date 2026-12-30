package com.prism.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.offline.Download
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.NavHostController
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.PlayerTimes
import com.prism.music.download.DownloadInfo
import com.prism.music.sync.control.PendingSyncControl
import com.prism.music.sync.control.SyncPeer
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.DownloadsInfo
import com.prism.music.ui.screens.SettingsIndex
import com.prism.music.ui.screens.SmartDownloadsOffer
import com.prism.music.ui.screens.TimesSample
import com.prism.music.ui.screens.settings.SettingsPageId
import com.prism.music.ui.screens.settings.SettingsSearchResults
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 1.9.1, the A16's round 3: five small faults, each shown failing on the old code.
 *  1. two quick taps on a page's ← popped Home too (the page area went blank);
 *  2. Settings' search offered "Show what plays on your other device" with nothing paired, a row that isn't on its page;
 *  3. the player preview's "−2:31" wrapped at the largest font;
 *  4. Manage downloads said "Downloading 64…" while Offline mode held them;
 *  5. Home offered "Download songs before you need them?" while Offline mode was on.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
class RoundThreeFaultsTest : ListeningPageHarness(SettingsPageId.SPEAKERS_TVS_BROWSER) {

    private fun setUi(settings: AppSettings = AppSettings(), fontScale: Float = 1f, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalContainer provides container, LocalDensity provides Density(d.density, fontScale), LocalAppSettings provides settings) {
                PrismTheme(settings, artworkColor = null) { content() }
            }
        }
        compose.waitForIdle()
    }

    private fun offline() = AppSettings().let { it.copy(onboarded = true, behavior = it.behavior.copy(offlineMode = true)) }
    private fun online() = AppSettings().copy(onboarded = true)

    // ------------------------------------------------------------------ 1. Back twice

    private lateinit var controller: NavHostController
    private fun pages() = setUi {
        controller = rememberNavController()
        val nav = Navigator(controller, openPlayer = {})
        CompositionLocalProvider(LocalNavigator provides nav) {
            NavHost(controller, "home") {
                composable("home") { Box { androidx.compose.material3.Text("Home page") } }
                composable("settings") { Box { androidx.compose.material3.Text("Settings page") } }
                composable("about") { Box { androidx.compose.material3.Text("About page") } }
            }
        }
    }

    @Test fun twoQuickTapsOnBackLeaveTheStartPage() {
        pages()
        compose.runOnIdle { controller.navigate("settings") }
        compose.waitForIdle()
        compose.onNodeWithText("Settings page").assertIsDisplayed()
        // Two taps before the first one's animation is over.
        compose.runOnIdle { val nav = Navigator(controller, openPlayer = {}); nav.back(); nav.back() }
        compose.waitForIdle()
        assertEquals("Home is still the page", "home", controller.currentBackStackEntry?.destination?.route)
        compose.onNodeWithText("Home page").assertIsDisplayed()
    }

    @Test fun backAtTheStartPageDoesNothingAndASinglePopStillWorks() {
        pages()
        compose.runOnIdle { controller.navigate("settings"); controller.navigate("about") }
        compose.waitForIdle()
        compose.runOnIdle { Navigator(controller, openPlayer = {}).back() }
        compose.waitForIdle()
        assertEquals("settings", controller.currentBackStackEntry?.destination?.route)
        compose.runOnIdle { Navigator(controller, openPlayer = {}).back() }
        compose.waitForIdle()
        assertEquals("home", controller.currentBackStackEntry?.destination?.route)
        compose.runOnIdle { assertFalse("nothing before Home", Navigator(controller, openPlayer = {}).back()) }
        compose.waitForIdle()
        assertEquals("home", controller.currentBackStackEntry?.destination?.route)
        // Android's own Back (the system gesture) still goes through the controller as before.
        compose.runOnIdle { controller.navigate("settings") }
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(controller.popBackStack()) }
        compose.waitForIdle()
        assertEquals("home", controller.currentBackStackEntry?.destination?.route)
    }

    /** A page that closes itself as it opens (not settled yet) still goes, and never past the start page. */
    @Test fun aPageThatClosesItselfGoesEvenBeforeItHasSettled() {
        pages()
        compose.runOnIdle {
            controller.navigate("settings")
            // Straight away, in the same frame: the page isn't RESUMED yet.
            assertFalse("not settled yet", controller.currentBackStackEntry?.lifecycle?.currentState == androidx.lifecycle.Lifecycle.State.RESUMED)
            assertTrue(Navigator(controller, openPlayer = {}).leave())
        }
        compose.waitForIdle()
        assertEquals("home", controller.currentBackStackEntry?.destination?.route)
        compose.runOnIdle { assertFalse("nothing before Home", Navigator(controller, openPlayer = {}).leave()) }
        compose.waitForIdle()
        assertEquals("home", controller.currentBackStackEntry?.destination?.route)
    }

    // ------------------------------------------------------------------ 2. Search matches the page

    private val liveView get() = tr(R.string.live_view)
    private fun search() = setUi { SettingsSearchResults("other device", SettingsIndex.search("other device"), AppSettings()) {} }

    @Test fun searchDoesNotOfferTheOtherDeviceRowWithNothingPaired() {
        container.sync = PendingSyncControl(container.handoff.syncPairings)
        search()
        assertEquals(0, compose.onAllNodesWithText(liveView).fetchSemanticsNodes().size)
    }

    @Test fun searchOffersTheOtherDeviceRowOnceOneIsPaired() {
        container.sync = PendingSyncControl(container.handoff.syncPairings)
        val pc = SyncPeer("pc-1", "Prism on DESK")
        container.handoff.savePairing(pc.id, pc.name, "ab".repeat(32))
        container.handoff.syncSetup.paired(pc)
        search()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(liveView).fetchSemanticsNodes().isNotEmpty() }
    }

    // ------------------------------------------------------------------ 3. The preview's time on one line

    @Test fun thePreviewsTimeStaysOnOneLineAtTheLargestFont() {
        setUi(fontScale = 2f) { Box(Modifier.width(80.dp)) { TimesSample(PlayerTimes.BOTH) } }
        val node = compose.onNodeWithText("−2:31").fetchSemanticsNode()
        val out = ArrayList<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)!!.action!!(out)
        assertEquals("−2:31 on one line", 1, out.first().lineCount)
    }

    // ------------------------------------------------------------------ 4. Manage downloads in Offline mode

    private fun queueSixtyFour() {
        container.downloadState.value = (1..64).associate { "s$it" to DownloadInfo(Song("s$it", "Song $it", emptyList()), Download.STATE_QUEUED, 0f, 0L) }
    }

    @Test fun manageDownloadsSaysWhyNothingMovesInOfflineMode() {
        setUi(offline()) { DownloadsInfo(emptyList()) }
        queueSixtyFour()
        compose.waitForIdle()
        compose.onNodeWithText(tr(R.string.downloads_wait_offline)).assertExists()
        assertEquals("not \"Downloading 64…\"", 0, compose.onAllNodesWithText(tr(R.string.downloading_4, 64)).fetchSemanticsNodes().size)
    }

    @Test fun manageDownloadsStillSaysDownloadingWithOfflineModeOff() {
        setUi(online()) { DownloadsInfo(emptyList()) }
        // The app's own first read of the (empty) downloads can land after these were put in, and clear them.
        compose.waitUntil(10_000) {
            queueSixtyFour()
            compose.onAllNodesWithText(tr(R.string.downloading_4, 64)).fetchSemanticsNodes().size == 1
        }
        assertEquals(0, compose.onAllNodesWithText(tr(R.string.downloads_wait_offline)).fetchSemanticsNodes().size)
    }

    // ------------------------------------------------------------------ 5. Home's offer, not in Offline mode

    @Test fun homeDoesNotOfferDownloadsInOfflineMode() {
        setUi(offline()) { SmartDownloadsOffer(false) {} }
        assertEquals(0, compose.onAllNodesWithText(tr(R.string.smart_downloads_offer_title)).fetchSemanticsNodes().size)
    }

    @Test fun homeOffersDownloadsWithOfflineModeOff() {
        setUi(online()) { SmartDownloadsOffer(false) {} }
        compose.onNodeWithText(tr(R.string.smart_downloads_offer_title)).assertIsDisplayed()
    }

    /** A phone's window draws no "Tabs on a tablet", and with no widget placed there is no widgets group. */
    @Test fun searchDoesNotOfferRowsThatAreNotOnThePage() {
        val tablet = tr(R.string.tabs_on_a_tablet)
        setUi { SettingsSearchResults(tablet, SettingsIndex.search(tablet), AppSettings()) {} }
        // The words searched for are on no row: the one result would have been it.
        compose.onNodeWithText(tr(R.string.no_settings_match, tablet)).assertExists()
    }
}
