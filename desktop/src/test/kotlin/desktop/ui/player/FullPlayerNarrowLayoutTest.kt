package desktop.ui.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.graphics.toAwtImage
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import desktop.player.PlayerState
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.screens.FullPlayerView
import desktop.ui.screens.PlayerPageMemory
import desktop.ui.state.FullPlayerTab
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The full player in a narrow window (1.9.1): the column (cover, title, deck), the lyrics and the side panel (Up next, Related,
 * About) don't all fit side by side under 844 dp, so two of the three show. The panel, once opened with the Queue button, takes the
 * lyrics' place; closing it brings the lyrics back; neither the saved lyrics choice nor the saved page is changed. From 844 dp
 * up all three sit side by side as they did. At 640 and 768 dp the play buttons, the title and the progress bar are whole and
 * nothing overlaps.
 */
@OptIn(ExperimentalTestApi::class)
class FullPlayerNarrowLayoutTest {
    private val images = PlayerTestKit.imageLoader()
    private val st = PlayerState(
        queue = listOf(PlayerTestKit.songA, PlayerTestKit.songB, PlayerTestKit.songB.copy(id = "kit-c", title = "Quiet Lantern")), index = 0, playing = true,
        positionMs = 10_500, durationMs = 200_000L, volume = 0.5f,
    )
    private val settings = AppSettings().copy(themeMode = ThemeMode.DARK, reduceMotion = true).let { it.copy(behavior = it.behavior.copy(playerRemembersPage = true)) }

    private fun DesktopComposeUiTest.rect(tag: String): Rect? =
        onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.boundsInRoot

    private fun overlap(a: Rect, b: Rect) = a.left < b.right - 0.5f && b.left < a.right - 0.5f && a.top < b.bottom - 0.5f && b.top < a.bottom - 0.5f

    private fun DesktopComposeUiTest.settle() { repeat(14) { mainClock.advanceTimeByFrame() }; Thread.sleep(30); repeat(6) { mainClock.advanceTimeByFrame() } }

    /** Runs [body] with the player at [w] × [h] (its 36 dp title bar taken off) and the saved lyrics choice [lyricsOpen]. */
    private fun at(w: Int, h: Int, lyricsOpen: Boolean = true, body: DesktopComposeUiTest.() -> Unit) {
        PlayerPageMemory.lyricsOpen = lyricsOpen
        try {
            runDesktopComposeUiTest(w, h - 36) {
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(LocalDesktopImageLoader provides images) {
                        PrismDesktopTheme(settings = settings, systemDark = true) {
                            FullPlayerView(
                                state = st, liked = true, activeTab = FullPlayerTab.UP_NEXT, onSelectTab = {}, onClose = {}, onToggleLike = {},
                                onToggleShuffle = {}, onPrevious = {}, onTogglePlay = {}, onNext = {}, onSeek = {}, onSkipTo = {}, onRemoveAt = {},
                                onMove = { _, _ -> }, lyricsLoader = LyricsLoader { PlayerTestKit.lyrics }, positionNow = { 10_500 },
                            )
                        }
                    }
                }
                settle()
                body()
            }
        } finally {
            PlayerPageMemory.lyricsOpen = true
        }
    }

    private fun DesktopComposeUiTest.picture(name: String) {
        val dir = System.getProperty("prism.shots") ?: "build/shots/narrow"
        File(dir).mkdirs()
        runCatching { javax.imageio.ImageIO.write(onNodeWithTag("full_player_view").captureToImage().toAwtImage(), "png", File(dir, "$name.png")) }
    }

    /** What must be whole in the window: the play button, the title and the progress bar inside the column, the column inside the window. */
    private fun DesktopComposeUiTest.assertWhole(w: Int, h: Int, label: String) {
        val view = (h - 36).toFloat()
        val column = rect("full_player_column")!!
        for (tag in listOf("full_player_title", "full_player_progress", "full_player_play_pause", "full_player_deck")) {
            val r = rect(tag)
            assertNotNull("$label: $tag", r)
            assertTrue("$label: $tag $r is outside the window ($w x $view)", r!!.left >= -0.5f && r.right <= w + 0.5f && r.top >= -0.5f && r.bottom <= view + 0.5f)
            assertTrue("$label: $tag $r is wider than the column $column", r.left >= column.left - 0.5f && r.right <= column.right + 0.5f)
        }
        val play = rect("full_player_play_pause")!!
        val deck = rect("full_player_deck")!!
        assertTrue("$label: the play button $play is outside its deck $deck", play.bottom <= deck.bottom + 0.5f)
    }

    /** The panel's tabs in the first window looked at. */
    private var tabWidths: List<Float>? = null

    @Test fun at640And768TheLyricsAndTheColumnShowAndTheQueueButtonSwapsTheLyricsForThePanel() {
        for ((w, h) in listOf(640 to 520, 768 to 600, 843 to 600)) {
            at(w, h) {
                val label = "${w}x$h"
                // Lyrics open (the saved choice): the column and the lyrics; no panel.
                assertNotNull("$label lyrics", rect("full_player_lyrics"))
                assertEquals("$label: no panel yet", 0, onAllNodesWithTag("full_player_panel", useUnmergedTree = true).fetchSemanticsNodes().size)
                assertWhole(w, h, label)
                val column = rect("full_player_column")!!
                val lyrics = rect("full_player_lyrics")!!
                assertTrue("$label: the lyrics ($lyrics) have room (200 dp at least)", lyrics.width >= 200f)
                assertFalse("$label: the column and the lyrics overlap", overlap(column, lyrics))
                picture("$label-lyrics")

                // The Queue button: the panel takes the lyrics' place.
                onNodeWithTag("full_player_button_queue", useUnmergedTree = true).performClick()
                settle()
                val panel = rect("full_player_panel")
                assertNotNull("$label: the panel came", panel)
                assertEquals("$label: the lyrics gave their place up", 0, onAllNodesWithTag("full_player_lyrics", useUnmergedTree = true).fetchSemanticsNodes().size)
                assertFalse("$label: the column and the panel overlap", overlap(column, panel!!))
                assertTrue("$label: the panel ($panel) is inside the window", panel.right <= w + 0.5f && panel.bottom <= (h - 36) + 0.5f && panel.left >= column.right - 0.5f)
                assertTrue("$label: the panel is at least as wide as the lyrics were (${panel.width} against ${lyrics.width})", panel.width >= 200f)
                assertEquals("$label: the saved lyrics choice is untouched", true, PlayerPageMemory.lyricsOpen)
                assertWhole(w, h, "$label (panel)")
                assertEquals("$label: the column is where it was", column, rect("full_player_column"))
                // The close button stands at the panel's end (16 dp of padding), and "Up next" has its whole width.
                assertEquals("$label: the close button is at the panel's end", panel.right - 16f, rect("full_player_panel_close")!!.right, 1.5f)
                val tabs = FullPlayerTab.entries.mapNotNull { rect("queue_tab_${it.name.lowercase()}") }
                val own = tabs.map { it.width }.also { if (tabWidths == null) tabWidths = it }
                assertEquals("$label: every name keeps its own width, however wide the window", tabWidths, own)
                picture("$label-panel")

                // Closing it brings the lyrics back.
                onNodeWithTag("full_player_panel_close", useUnmergedTree = true).performClick()
                settle()
                assertNotNull("$label: the lyrics are back", rect("full_player_lyrics"))
                assertEquals("$label: the panel went", 0, onAllNodesWithTag("full_player_panel", useUnmergedTree = true).fetchSemanticsNodes().size)
                assertEquals("$label: the saved lyrics choice is untouched", true, PlayerPageMemory.lyricsOpen)
            }
        }
    }

    @Test fun theLyricsButtonAlsoGivesThePlaceBackAndTheQueueButtonTogglesThePanel() {
        at(768, 600) {
            onNodeWithTag("full_player_button_queue", useUnmergedTree = true).performClick(); settle()
            assertNotNull(rect("full_player_panel"))
            // Queue again: closes it.
            onNodeWithTag("full_player_button_queue", useUnmergedTree = true).performClick(); settle()
            assertEquals(0, onAllNodesWithTag("full_player_panel", useUnmergedTree = true).fetchSemanticsNodes().size)
            assertNotNull(rect("full_player_lyrics"))
            // The Lyrics button with the panel open: the lyrics come back, the panel goes.
            onNodeWithTag("full_player_button_queue", useUnmergedTree = true).performClick(); settle()
            onNodeWithTag("full_player_button_lyrics", useUnmergedTree = true).performClick(); settle()
            assertNotNull(rect("full_player_lyrics"))
            assertEquals(0, onAllNodesWithTag("full_player_panel", useUnmergedTree = true).fetchSemanticsNodes().size)
            assertEquals("Lyrics still open", true, PlayerPageMemory.lyricsOpen)
        }
    }

    @Test fun withTheLyricsClosedTheColumnIsInTheMiddleAndThePanelOpensBesideIt() {
        at(640, 520, lyricsOpen = false) {
            assertWhole(640, 520, "closed")
            val column = rect("full_player_column")!!
            assertEquals("the column is in the middle", (640f - column.width) / 2, column.left, 1f)
            onNodeWithTag("full_player_button_queue", useUnmergedTree = true).performClick(); settle()
            val panel = rect("full_player_panel")!!
            assertFalse(overlap(rect("full_player_column")!!, panel))
            assertEquals(false, PlayerPageMemory.lyricsOpen)
            onNodeWithTag("full_player_panel_close", useUnmergedTree = true).performClick(); settle()
            assertEquals(0, onAllNodesWithTag("full_player_panel", useUnmergedTree = true).fetchSemanticsNodes().size)
        }
    }

    @Test fun fromAWiderWindowAllThreeSitSideBySide() {
        // 844 dp holds the column (380), the lyrics (200) and the panel (264); 900 and 1000+ as before.
        for ((w, h) in listOf(844 to 600, 900 to 600, 1000 to 640, 1200 to 760)) {
            at(w, h) {
                val column = rect("full_player_column")!!
                val lyrics = rect("full_player_lyrics")
                val panel = rect("full_player_panel")
                assertNotNull("${w}x$h lyrics", lyrics)
                assertNotNull("${w}x$h panel", panel)
                assertFalse(overlap(column, lyrics!!)); assertFalse(overlap(column, panel!!)); assertFalse(overlap(lyrics, panel))
                assertTrue("${w}x$h: the lyrics are ${lyrics.width} wide", lyrics.width >= 195f)
                assertEquals("${w}x$h: no close button, the panel stays", 0, onAllNodesWithTag("full_player_panel_close", useUnmergedTree = true).fetchSemanticsNodes().size)
            }
        }
    }
}
