package desktop.ui.settings

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.prism.music.R
import com.prism.music.Strings
import com.prism.music.data.OfflineMode
import com.prism.music.data.prefs.DownloadQuality
import com.prism.music.tr
import desktop.test.TestSettings
import desktop.ui.settings.pages.DownloadsDataPage
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Verifies the Offline mode and Download quality rows on Desktop Settings -> Downloads & data:
 * rows display, toggle/pick updates settings, desktop wording uses computer (not phone),
 * Settings search indexes both rows, and Reset this page restores defaults.
 */
class DownloadsDataSettingsUiTest {
    @get:Rule val rule = createComposeRule()

    @After
    fun tearDown() {
        OfflineMode.active = false
    }

    @Test
    fun offlineModeAndDownloadQualityRowsWorkAndReset() {
        Strings.withLanguage("en") {
            val repo = TestSettings.fresh()
            rule.setContent {
                val s by repo.flow.collectAsState()
                var page by remember { mutableStateOf(SettingsPage.DOWNLOADS_DATA) }
                PrismDesktopTheme(settings = s) {
                    SettingsScreen(prefs = repo, page = page, onPage = { page = it })
                }
            }
            rule.waitForIdle()

            // Both rows are shown on Downloads & data.
            rule.onNodeWithText("Offline mode").assertIsDisplayed()
            rule.onNodeWithText("Download quality").assertIsDisplayed()

            // Offline mode info uses computer wording, not phone.
            val info = tr(R.string.offline_mode_info)
            assertTrue("expected computer wording in '$info'", "computer" in info.lowercase())
            assertFalse("must not say phone in '$info'", "phone" in info.lowercase())

            // Toggle Offline mode on.
            rule.onNodeWithText("Offline mode").performClick()
            val deadline = System.currentTimeMillis() + 3_000
            while (!repo.current.behavior.offlineMode && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertTrue(repo.current.behavior.offlineMode)

            // Pick a Download quality choice.
            rule.onNodeWithText("Download quality").performClick()
            rule.waitForIdle()
            rule.onNodeWithText(DownloadQuality.LOW.label).performClick()
            val qDeadline = System.currentTimeMillis() + 3_000
            while (repo.current.behavior.downloadQuality != DownloadQuality.LOW && System.currentTimeMillis() < qDeadline) Thread.sleep(20)
            assertEquals(DownloadQuality.LOW, repo.current.behavior.downloadQuality)

            // Settings search finds both rows on Downloads & data.
            val offlineHits = SettingsSearch.find("Offline mode")
            assertTrue("expected Offline mode in search", offlineHits.any { it.page == SettingsPage.DOWNLOADS_DATA && it.title == "Offline mode" })
            val qualityHits = SettingsSearch.find("Download quality")
            assertTrue("expected Download quality in search", qualityHits.any { it.page == SettingsPage.DOWNLOADS_DATA && it.title == "Download quality" })

            // Reset this page restores both settings to their defaults.
            runBlocking { resetKeys(repo, DownloadsDataPage.keys) }
            val rDeadline = System.currentTimeMillis() + 3_000
            while ((repo.current.behavior.offlineMode || repo.current.behavior.downloadQuality != DownloadQuality.SAME_AS_STREAMING) && System.currentTimeMillis() < rDeadline) {
                Thread.sleep(20)
            }
            assertFalse(repo.current.behavior.offlineMode)
            assertEquals(DownloadQuality.SAME_AS_STREAMING, repo.current.behavior.downloadQuality)
        }
    }
}
