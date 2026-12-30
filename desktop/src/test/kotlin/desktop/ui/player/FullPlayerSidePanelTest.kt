package desktop.ui.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import desktop.data.queuePanelHidden
import desktop.player.PlayerState
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.screens.FullPlayerView
import desktop.ui.screens.PlayerPageMemory
import desktop.ui.state.FullPlayerTab
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** #895: the full player's side panel can be put away, the player then in the middle; it is remembered. */
@OptIn(ExperimentalTestApi::class)
class FullPlayerSidePanelTest {
    private val images = PlayerTestKit.imageLoader()
    private val st = PlayerState(
        queue = listOf(PlayerTestKit.songA, PlayerTestKit.songB), index = 0, playing = true,
        positionMs = 10_500, durationMs = 200_000L, volume = 0.5f,
    )
    private val look = AppSettings().copy(themeMode = ThemeMode.DARK, reduceMotion = true).let { it.copy(behavior = it.behavior.copy(playerRemembersPage = true)) }
    private val prefs = desktop.test.TestSettings.fresh()

    private fun DesktopComposeUiTest.rect(tag: String): Rect? =
        onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.boundsInRoot

    private fun DesktopComposeUiTest.settle() { repeat(14) { mainClock.advanceTimeByFrame() }; Thread.sleep(30); repeat(6) { mainClock.advanceTimeByFrame() } }

    private fun at(width: Int, body: DesktopComposeUiTest.(reopen: () -> Unit) -> Unit) {
        PlayerPageMemory.lyricsOpen = false
        try {
            runDesktopComposeUiTest(width, 760) {
                mainClock.autoAdvance = false
                var shown by mutableStateOf(true)
                setContent {
                    CompositionLocalProvider(LocalDesktopImageLoader provides images) {
                        PrismDesktopTheme(settings = look, systemDark = true) {
                            if (shown) FullPlayerView(
                                state = st, liked = true, activeTab = FullPlayerTab.UP_NEXT, onSelectTab = {}, onClose = {}, onToggleLike = {},
                                onToggleShuffle = {}, onPrevious = {}, onTogglePlay = {}, onNext = {}, onSeek = {}, onSkipTo = {}, onRemoveAt = {},
                                onMove = { _, _ -> }, lyricsLoader = LyricsLoader { PlayerTestKit.lyrics }, positionNow = { 10_500 }, prefs = prefs,
                            )
                        }
                    }
                }
                settle()
                body { shown = false; settle(); shown = true; settle() }
            }
        } finally {
            PlayerPageMemory.lyricsOpen = true
        }
    }

    private fun DesktopComposeUiTest.click(tag: String) { onNodeWithTag(tag, useUnmergedTree = true).performClick(); settle() }

    @Test
    fun theButtonPutsThePanelAwayAndItStaysAway() = at(1280) { reopen ->
        assertNotNull("shown as before until used", rect("full_player_panel"))
        onNodeWithContentDescription("Hide the side panel", useUnmergedTree = true).assertExists()

        click("full_player_panel_toggle")
        assertNull(rect("full_player_panel"))
        val column = rect("full_player_column")!!
        assertEquals("the player is in the middle $column", 640f, (column.left + column.right) / 2, 2f)
        assertEquals(true, prefs.queuePanelHidden)

        reopen()
        assertNull("remembered", rect("full_player_panel"))
        onNodeWithContentDescription("Show the side panel", useUnmergedTree = true).assertExists()

        // Asking for the queue brings it back.
        click("full_player_button_queue")
        assertNotNull(rect("full_player_panel"))
        assertEquals(false, prefs.queuePanelHidden)
    }

    @Test
    fun aNarrowWindowIsAsItWas() = at(800) {
        assertNull(rect("full_player_panel_toggle"))
        assertNull(rect("full_player_panel"))
        click("full_player_button_queue")
        assertNotNull(rect("full_player_panel"))
    }
}
