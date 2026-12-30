package desktop.ui.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.CoverSize
import com.prism.music.data.prefs.DeckPart
import com.prism.music.data.prefs.PanelPlayer
import com.prism.music.data.prefs.PlayerLayout
import com.prism.music.data.prefs.ThemeMode
import desktop.player.PlayerState
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.screens.FullPlayerView
import desktop.ui.screens.PlayerPageMemory
import desktop.ui.state.FullPlayerTab
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The full player in a short window (1.9.1): at 1093 × 614 dp (a maximized window on a 1366 × 768 screen at 125%), at 900 × 600
 * (the least a window is) and at 1200 × 760 (the window it opens as), whatever the layout, the cover's size, the order of
 * what is under the title and whether the lyrics are open, the title, the progress bar, the play buttons, the row under them
 * and the output line are whole inside the window; the cover (the record, the tape) takes only the height that is left, and
 * with room it is the size it always was. The window's title bar (36 dp) is over the player, so the player has that much less.
 */
@OptIn(ExperimentalTestApi::class)
class FullPlayerShortWindowTest {
    private val images = PlayerTestKit.imageLoader()
    private val song = PlayerTestKit.songA.copy(
        album = AlbumRef("Made-up Album", "MPREb_album"), artists = listOf(ArtistRef("One Made-up", "UC1")),
    )
    private val st = PlayerState(
        queue = listOf(PlayerTestKit.songB, song, PlayerTestKit.songB.copy(id = "kit-c", title = "Quiet Lantern")), index = 1, playing = true,
        positionMs = 10_500, durationMs = 200_000L, format = "itag 251 opus 160 kbps 48 kHz", volume = 0.5f,
    )

    private class Window(val w: Int, val h: Int, val name: String)

    private val windows = listOf(
        Window(1093, 614, "1093x614"), Window(900, 600, "900x600"), Window(1200, 760, "1200x760"),
        // Half a screen (a 640 dp window is the least).
        Window(640, 520, "640x520"), Window(768, 600, "768x600"),
    )

    private fun settings(layout: PlayerLayout, size: CoverSize, reversed: Boolean = false, volume: Boolean = true): AppSettings {
        // (Volume shown is the most the deck holds; the default hides it.)
        val base = AppSettings().copy(themeMode = ThemeMode.DARK, reduceMotion = true, hideVolumeBar = !volume, coverSize = size)
        return base.copy(
            player = base.player.copy(layout = layout, deck = if (reversed) base.player.deck.reversed() else base.player.deck),
            view = base.view.copy(panelPlayer = PanelPlayer.ALWAYS),
            behavior = base.behavior.copy(playerRemembersPage = true),
        )
    }

    private fun DesktopComposeUiTest.rect(tag: String): Rect? =
        onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.boundsInRoot

    /** The player at [win] (less its title bar) in [s]: the bounds of what the test looks at. */
    private fun measured(s: AppSettings, lyricsOpen: Boolean, win: Window, sleeping: Boolean = false): Map<String, Rect?> {
        var out = emptyMap<String, Rect?>()
        PlayerPageMemory.lyricsOpen = lyricsOpen
        try {
            runDesktopComposeUiTest(win.w, win.h - 36) {
                // (The lyrics, the progress bar and the visualizer never stop animating: the clock is moved by hand.)
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(LocalDesktopImageLoader provides images) {
                        PrismDesktopTheme(settings = s, systemDark = true) {
                            FullPlayerView(
                                state = if (sleeping) st.copy(sleepAtMs = System.currentTimeMillis() + 600_000L) else st, liked = true, activeTab = FullPlayerTab.UP_NEXT, onSelectTab = {}, onClose = {},
                                onToggleLike = {}, onToggleShuffle = {}, onPrevious = {}, onTogglePlay = {}, onNext = {}, onSeek = {}, onSkipTo = {},
                                onRemoveAt = {}, onMove = { _, _ -> }, lyricsLoader = LyricsLoader { PlayerTestKit.lyrics }, positionNow = { 10_500 },
                                onAddToPlaylist = {}, onStartRadio = {}, outputDevice = { "Made-up Speakers" },
                            )
                        }
                    }
                }
                // The output device's name is read off the UI thread: frames go by until its line is there.
                var tries = 0
                while ((rect("full_player_output")?.bottom ?: 0f) <= 0f && tries++ < 300) { mainClock.advanceTimeByFrame(); Thread.sleep(10) }
                repeat(12) { mainClock.advanceTimeByFrame() }
                out = listOf(
                    "full_player_title", "full_player_deck", "full_player_play_pause", "full_player_output", "full_player_column",
                    "full_player_progress", "full_player_buttons_pill", "full_player_buttons_apart",
                ).plus(PlayerLayout.entries.map { "full_player_cover_${it.name.lowercase()}" }).associateWith { rect(it) }
            }
        } finally {
            PlayerPageMemory.lyricsOpen = true
        }
        return out
    }

    private fun cover(m: Map<String, Rect?>): Rect? = m.filterKeys { it.startsWith("full_player_cover_") }.values.filterNotNull().firstOrNull()

    /** Every combination's measures and what is wrong with them, if anything; the table goes to build/short-window-table.txt. */
    private fun survey(combos: List<Triple<PlayerLayout, CoverSize, Boolean>>, deckReversed: Boolean = false, volume: Boolean = true, tableFile: String = "build/short-window-table.txt"): List<String> {
        val problems = ArrayList<String>()
        val table = StringBuilder()
        for ((layout, size, open) in combos) for (win in windows) {
            val view = (win.h - 36).toFloat()
            val m = measured(settings(layout, size, deckReversed, volume), open, win)
            val deck = m["full_player_deck"]; val play = m["full_player_play_pause"]; val out = m["full_player_output"]
            val title = m["full_player_title"]; val cov = cover(m)
            val buttons = m["full_player_buttons_pill"] ?: m["full_player_buttons_apart"]
            val name = "${layout.name} ${size.name} lyrics=${if (open) "open" else "closed"} ${win.name}"
            fun r(x: Float?) = x?.let { "%.1f".format(it) }
            table.append("$name: cover=${cov?.let { "${r(it.width)}x${r(it.height)}@${r(it.top)}" }} title=${r(title?.top)}-${r(title?.bottom)} deck=${r(deck?.top)}-${r(deck?.bottom)} play=${r(play?.bottom)} buttons=${r(buttons?.bottom)} output=${r(out?.bottom)} view=$view\n")
            if (deck == null || play == null || out == null || title == null || buttons == null) { problems += "$name: a part is missing (deck=$deck play=$play out=$out title=$title buttons=$buttons)"; continue }
            // Whole inside the window, with at least 12 of the column's 24 dp under it.
            // (With the cover at its least and still no room, the column scrolls: the deck is then in the window, not 12 dp clear of it.)
            val tight = cov != null && cov.width <= 120.5f
            if (deck.bottom > (if (tight) view else view - 11.5f)) problems += "$name: the deck ends at ${deck.bottom} of $view"
            if (play.bottom > deck.bottom + 0.5f || buttons.bottom > deck.bottom + 0.5f || out.bottom > deck.bottom + 0.5f) problems += "$name: the play button, the row or the output line is outside the deck"
            if (title.top < 0f || title.bottom > deck.top + 0.5f) problems += "$name: the title is cut or over the deck"
            if (cov != null) {
                val natural = if (layout == PlayerLayout.LYRICS && open) 96f else PlayerLook.coverSide(layout, size, open).value
                if (cov.top < 0f || cov.bottom > title.top + 0.5f) problems += "$name: the cover is cut or over the title"
                // It is as big as the room leaves, never over its own size and never under 120 dp.
                val other = cov.top + (deck.bottom - cov.bottom)
                val room = view - 12f - other
                val expect = minOf(natural, maxOf(120f, room))
                if (Math.abs(cov.width - expect) > 1.5f) problems += "$name: the cover is ${cov.width} wide, the room says $expect (its own size is $natural)"
            }
        }
        File(tableFile).apply { parentFile.mkdirs() }.appendText(table.toString())
        return problems
    }

    private val shapes = listOf(PlayerLayout.STANDARD, PlayerLayout.COVER, PlayerLayout.LYRICS, PlayerLayout.VINYL, PlayerLayout.CASSETTE, PlayerLayout.MINIMAL)

    @Test
    fun everyLayoutAndCoverSizeFitsTheShortWindows() {
        File("build/short-window-table.txt").delete()
        val combos = shapes.flatMap { l -> CoverSize.entries.flatMap { c -> listOf(true, false).map { Triple(l, c, it) } } }
        val problems = survey(combos)
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun theOrderUnderTheTitleDoesNotMatter() {
        val problems = survey(listOf(PlayerLayout.STANDARD, PlayerLayout.VINYL, PlayerLayout.LYRICS).flatMap { l -> listOf(true, false).map { Triple(l, CoverSize.LARGE, it) } }, deckReversed = true)
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun withRoomTheCoverIsItsOwnSize() {
        // 1200 × 760 with the default deck (no volume bar), and bigger windows with it: the cover is the size it has always been.
        for (layout in listOf(PlayerLayout.STANDARD, PlayerLayout.VINYL, PlayerLayout.CASSETTE)) {
            val own = PlayerLook.coverSide(layout, CoverSize.STANDARD, true).value
            val opening = cover(measured(settings(layout, CoverSize.STANDARD, volume = false), lyricsOpen = true, win = windows[2]))!!
            assertEquals("$layout at 1200 × 760", own, opening.width, 0.5f)
            assertEquals("$layout at 1200 × 760", own, opening.height, 0.5f)
            val big = cover(measured(settings(layout, CoverSize.STANDARD), lyricsOpen = true, win = Window(1400, 900, "1400x900")))!!
            assertEquals("$layout at 1400 × 900", own, big.width, 0.5f)
        }
    }

    @Test
    fun theOpeningWindowsTableForComparingWithTheOldCode() {
        // The default deck at 1200 × 760: what each layout drew before this change (the table is kept in build/ for a diff).
        File("build/short-window-default.txt").delete()
        val combos = listOf(PlayerLayout.STANDARD, PlayerLayout.LYRICS, PlayerLayout.VINYL, PlayerLayout.CASSETTE, PlayerLayout.MINIMAL).flatMap { l -> listOf(true, false).map { Triple(l, CoverSize.STANDARD, it) } }
        val problems = survey(combos, volume = false, tableFile = "build/short-window-default.txt")
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun theCoverKeepsItsSizeWhileTheSleepBadgeAndLyricsComeAndGo() {
        // One composition at 900 × 600: the sleep badge and the lyric line under the title come (the song's lyrics arrive after the
        // picture is first drawn), go and come again. The cover shrinks at most once, never grows back by itself, and grows when
        // the window gets taller.
        val gate = kotlinx.coroutines.CompletableDeferred<com.prism.music.data.lyrics.Lyrics?>()
        val sleepAt = androidx.compose.runtime.mutableStateOf(0L)
        val height = androidx.compose.runtime.mutableStateOf(600 - 36)
        val widths = ArrayList<Pair<String, Float>>()
        var lineSeen = false
        PlayerPageMemory.lyricsOpen = false
        try {
            runDesktopComposeUiTest(900, 1000) {
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(LocalDesktopImageLoader provides images) {
                        PrismDesktopTheme(settings = settings(PlayerLayout.STANDARD, CoverSize.STANDARD), systemDark = true) {
                            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.size(900.dp, height.value.dp)) {
                                FullPlayerView(
                                    state = st.copy(sleepAtMs = sleepAt.value), liked = true, activeTab = FullPlayerTab.UP_NEXT, onSelectTab = {}, onClose = {},
                                    onToggleLike = {}, onToggleShuffle = {}, onPrevious = {}, onTogglePlay = {}, onNext = {}, onSeek = {}, onSkipTo = {},
                                    onRemoveAt = {}, onMove = { _, _ -> }, lyricsLoader = LyricsLoader { gate.await() }, positionNow = { 10_500 },
                                    onAddToPlaylist = {}, onStartRadio = {}, outputDevice = { "Made-up Speakers" },
                                )
                            }
                        }
                    }
                }
                fun settle(until: () -> Boolean = { true }) {
                    var tries = 0
                    repeat(12) { mainClock.advanceTimeByFrame() }
                    while (!until() && tries++ < 300) { mainClock.advanceTimeByFrame(); Thread.sleep(10) }
                    repeat(6) { mainClock.advanceTimeByFrame() }
                }
                fun width(step: String) { widths += step to cover(listOf("full_player_cover_standard").associateWith { rect(it) })!!.width }
                settle { rect("full_player_cover_standard") != null }
                width("plain")
                // The badge and the lyric line come together.
                sleepAt.value = System.currentTimeMillis() + 600_000L
                gate.complete(PlayerTestKit.lyrics)
                settle { rect("full_player_lyric_line") != null }
                lineSeen = rect("full_player_lyric_line") != null
                width("badge and line")
                // The badge goes, comes again: the cover holds its size.
                sleepAt.value = 0L; settle(); width("badge gone")
                sleepAt.value = System.currentTimeMillis() + 600_000L; settle(); width("badge again")
                // A taller window: it grows, to its own size at the most.
                height.value = 1000 - 36; settle(); width("taller")
            }
        } finally {
            PlayerPageMemory.lyricsOpen = true
        }
        val w = widths.toMap()
        assertTrue("the lyric line came ($widths)", lineSeen)
        assertTrue("shrunk to fit ($widths)", w.getValue("badge and line") in 120f..340f)
        val shrinks = widths.zipWithNext().count { (a, b) -> b.second < a.second - 0.5f }
        assertTrue("the cover shrank $shrinks times: $widths", shrinks <= 1)
        assertEquals("badge gone: no growing back ($widths)", w.getValue("badge and line"), w.getValue("badge gone"), 0.5f)
        assertEquals("badge again ($widths)", w.getValue("badge and line"), w.getValue("badge again"), 0.5f)
        assertTrue("taller grows it ($widths)", w.getValue("taller") > w.getValue("badge again") + 1f)
        // (In a window under 1000 dp the cover is held to the column less 80 dp: 300.)
        assertEquals("taller: its own size ($widths)", minOf(PlayerLook.coverSide(PlayerLayout.STANDARD, CoverSize.STANDARD, false).value, 300f), w.getValue("taller"), 1f)
    }

    @Test
    fun aChangeOfDensityStartsTheCoverFromItsOwnSizeAgain() {
        // The same 900 × 564 dp window at density 1, then 2 (the window moved to a screen with another scaling): the cover is
        // the same number of dp, not the pixels it had shrunk to before.
        val density = androidx.compose.runtime.mutableStateOf(1f)
        val dp = ArrayList<Pair<Float, Float>>()
        PlayerPageMemory.lyricsOpen = false
        try {
            runDesktopComposeUiTest(1800, 1128) {
                mainClock.autoAdvance = false
                setContent {
                    CompositionLocalProvider(
                        LocalDesktopImageLoader provides images,
                        androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.value),
                    ) {
                        PrismDesktopTheme(settings = settings(PlayerLayout.STANDARD, CoverSize.STANDARD), systemDark = true) {
                            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.size(900.dp, 564.dp)) {
                                FullPlayerView(
                                    state = st, liked = true, activeTab = FullPlayerTab.UP_NEXT, onSelectTab = {}, onClose = {}, onToggleLike = {},
                                    onToggleShuffle = {}, onPrevious = {}, onTogglePlay = {}, onNext = {}, onSeek = {}, onSkipTo = {}, onRemoveAt = {},
                                    onMove = { _, _ -> }, lyricsLoader = LyricsLoader { PlayerTestKit.lyrics }, positionNow = { 10_500 },
                                    onAddToPlaylist = {}, onStartRadio = {}, outputDevice = { "Made-up Speakers" },
                                )
                            }
                        }
                    }
                }
                for (d in listOf(1f, 2f, 1f)) {
                    density.value = d
                    var tries = 0
                    repeat(14) { mainClock.advanceTimeByFrame() }
                    while ((rect("full_player_cover_standard")?.width ?: 0f) <= 0f && tries++ < 300) { mainClock.advanceTimeByFrame(); Thread.sleep(10) }
                    repeat(8) { mainClock.advanceTimeByFrame() }
                    dp += d to rect("full_player_cover_standard")!!.width / d
                }
            }
        } finally {
            PlayerPageMemory.lyricsOpen = true
        }
        assertEquals("the same dp at both densities: $dp", dp[0].second, dp[1].second, 1f)
        assertEquals("and back: $dp", dp[0].second, dp[2].second, 1f)
    }
}
