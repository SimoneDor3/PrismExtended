package com.prism.music

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performSemanticsAction
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.HomeSectionConfig
import com.prism.music.data.prefs.HomeSections
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.ui.components.OpenWindows
import com.prism.music.ui.screens.AddSectionSheet
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * I442 (#888, Android 16, 1080x2214): Customize Home -> "Add a section" and "Pinned playlists" used a plain
 * `ModalBottomSheet` (which opens partially expanded and lacks `KeepFlingsOffSheet`), so dragging fought the sheet
 * instead of scrolling the list. Switching them to `PrismSheet` opens them fully expanded (`skipPartiallyExpanded`)
 * with `KeepFlingsOffSheet` attached.
 *
 * What Robolectric can prove: the sheet opens fully expanded (not stuck at half height), counts as an open window,
 * scrolls its LazyColumn to bottom items via semantics, and still dismisses.
 * What Robolectric can't prove: real finger-drag pointer-input nested scroll inside Material 3's popup window on
 * Android 16 (see `SheetFlingTest` KDoc).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h738dp-xxhdpi", application = android.app.Application::class)
class CatalogueSheetsScrollTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val container by made

    @After fun close() { made.closeAfterTest() }

    @Test fun addSectionSheetOpensFullyExpandedScrollsAndDismisses() {
        var open by mutableStateOf(true)
        val many = (1..25).map { i -> HomeSectionConfig(key = "${HomeSections.YT_PREFIX}sec_$i", title = "YouTube Section $i") }
        compose.setContent {
            val settings = AppSettings(themeMode = ThemeMode.DARK)
            CompositionLocalProvider(LocalContainer provides container, LocalAppSettings provides settings) {
                PrismTheme(settings, artworkColor = null) {
                    if (open) AddSectionSheet(available = many, notLoaded = false, onDismiss = { open = false }, onAdd = {})
                }
            }
        }
        compose.waitForIdle()

        // On 1080x2214 (w360dp-h738dp-xxhdpi), half-screen is ~1107px. A plain ModalBottomSheet opens
        // PartiallyExpanded with its heading near/below ~45% of screen height (~990px+). PrismSheet skips
        // partial expansion so the sheet opens to the top of the screen (heading near the top).
        val titleTop = compose.onNode(hasText(tr(R.string.add_a_section))).fetchSemanticsNode().boundsInWindow.top
        val screenHeightPx = RuntimeEnvironment.getApplication().resources.displayMetrics.heightPixels
        assertTrue(
            "AddSectionSheet should open fully expanded, not partially expanded (titleTop=$titleTop, screenHeight=$screenHeightPx)",
            titleTop < screenHeightPx * 0.25f,
        )
        assertTrue("PrismSheet registers in OpenWindows", OpenWindows.count >= 1)

        // Scrolling the list reaches items near the bottom.
        compose.onNode(hasScrollAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 3_000f) }
        compose.waitForIdle()
        assertTrue(
            "bottom section becomes visible after scrolling",
            compose.onAllNodes(hasText("YouTube Section 25")).fetchSemanticsNodes().isNotEmpty(),
        )

        // Sheet can still be dismissed.
        compose.onNode(hasText(tr(R.string.add_a_section))).fetchSemanticsNode()
        open = false
        compose.waitForIdle()
        assertFalse(open)
    }

    @Test fun pinPlaylistsSheetOpensFullyExpandedAndScrolls() {
        val many = (1..25).map { i -> com.prism.music.data.prefs.PinnedPlaylist("pl_$i", "Playlist $i", null) }
        var open by mutableStateOf(true)
        compose.setContent {
            val settings = AppSettings(themeMode = ThemeMode.DARK, home = com.prism.music.data.prefs.HomePrefs(playlists = many))
            CompositionLocalProvider(LocalContainer provides container, LocalAppSettings provides settings) {
                PrismTheme(settings, artworkColor = null) {
                    if (open) com.prism.music.ui.screens.PinPlaylistsSheet(onDismiss = { open = false })
                }
            }
        }
        compose.waitForIdle()

        val titleTop = compose.onNode(hasText(tr(R.string.pinned_playlists))).fetchSemanticsNode().boundsInWindow.top
        val screenHeightPx = RuntimeEnvironment.getApplication().resources.displayMetrics.heightPixels
        assertTrue(
            "PinPlaylistsSheet should open fully expanded (titleTop=$titleTop, screenHeight=$screenHeightPx)",
            titleTop < screenHeightPx * 0.25f,
        )
        compose.onNode(hasScrollAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 3_000f) }
        compose.waitForIdle()
        assertTrue(
            "bottom playlist becomes visible after scrolling",
            compose.onAllNodes(hasText("Playlist 25")).fetchSemanticsNodes().isNotEmpty(),
        )
    }
}
