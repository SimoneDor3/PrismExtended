package com.prism.music

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.offline.Download
import com.prism.music.data.SpeedDialPin
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.HomeSectionConfig
import com.prism.music.data.prefs.HomeSections
import com.prism.music.data.prefs.PlaylistLengthFormat
import com.prism.music.download.DownloadInfo
import com.prism.music.playback.NerdStats
import com.prism.music.ui.player.PlayheadScrubber
import com.prism.music.ui.player.playedPart
import com.prism.music.ui.player.songLength
import com.prism.music.ui.player.QualityLabel
import com.prism.music.ui.screens.DownloadsInfo
import com.prism.music.ui.screens.PlayerPartsPreview
import com.prism.music.ui.screens.formatPlaylistLength
import com.prism.music.ui.screens.settings.SettingsPageId
import com.prism.music.ui.screens.speedDialMaxTiles
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 1.9.1, the A16's round 4: four small faults, each shown failing on the old code.
 *  1. "−2:31" split over two lines in the preview of "What's on the player" at the largest font;
 *  2. a downloaded song's quality lay over both times at the largest font;
 *  3. "Added to Speed dial" showed nothing where the section isn't on Home;
 *  4. with "Songs only" on, a playlist's header still gave the whole list's length;
 *  5. "Cancel" on Downloads asked under "Delete downloads", with "Cancel" as the answer that went on downloading.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
class RoundFourFaultsTest : ListeningPageHarness(SettingsPageId.SPEAKERS_TVS_BROWSER) {

    private fun setUi(fontScale: Float, content: @androidx.compose.runtime.Composable () -> Unit) {
        val settings = AppSettings()
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalContainer provides container, LocalDensity provides Density(d.density, fontScale), LocalAppSettings provides settings) {
                PrismTheme(settings, artworkColor = null) { content() }
            }
        }
        compose.waitForIdle()
    }

    private fun lines(node: SemanticsNode): Int {
        val out = ArrayList<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)!!.action!!(out)
        return out.first().lineCount
    }

    @Test fun thePlayersPreviewKeepsItsTimesOnOneLine() {
        // (The preview's narrowest place: an example card on a small phone.)
        setUi(2f) { Box(Modifier.width(280.dp)) { PlayerPartsPreview(AppSettings()) {} } }
        for (time in listOf("1:12", "−2:31")) {
            assertEquals("$time on one line", 1, lines(compose.onNodeWithText(time, useUnmergedTree = true).fetchSemanticsNode()))
        }
    }

    private fun quality(fontScale: Float) {
        container.nerdStats.value = NerdStats(source = "Downloaded", codec = "opus", streamBitrateKbps = 160)
        val at = mutableLongStateOf(72_000L)
        setUi(fontScale) {
            Box(Modifier.width(312.dp)) { PlayheadScrubber(at, 223_000L) { QualityLabel(Modifier.align(Alignment.Center).testTag("quality")) {} } }
        }
        val label = compose.onNodeWithTag("quality").fetchSemanticsNode()
        val from = compose.onNodeWithText("1:12").fetchSemanticsNode().boundsInRoot
        val to = compose.onNodeWithText("−2:31").fetchSemanticsNode().boundsInRoot
        assertTrue("clear of the time played: ${label.boundsInRoot} / $from", label.boundsInRoot.left >= from.right)
        assertTrue("clear of the time left: ${label.boundsInRoot} / $to", label.boundsInRoot.right <= to.left)
        assertEquals("on one line", 1, lines(label))
    }

    @Test fun theQualityKeepsClearOfBothTimesAtTheLargestFont() = quality(2f)
    @Test fun theQualityIsWholeAtTheNormalFont() {
        quality(1f)
        val out = ArrayList<TextLayoutResult>()
        compose.onNodeWithTag("quality").fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)!!.action!!(out)
        assertEquals("nothing cut off", false, out.first().isLineEllipsized(0))
    }

    /** Round 9 (tablet): after a restart the paused song has a place but no length yet; the bar was full, at 0:00. */
    @Test fun aSongNotOpenedYetKeepsItsPlaceOnTheBar() {
        val song = Song("s1", "Song", durationSec = 260)
        assertEquals("the length it came with", 260_000L, songLength(0L, song))
        assertEquals("the player's own once it has one", 261_500L, songLength(261_500L, song))
        assertEquals("a tenth played", 0.1f, playedPart(26_000L, songLength(0L, song)), 0.001f)
        assertEquals("no length at all: an empty bar", 0f, playedPart(26_000L, songLength(0L, null)), 0f)
        setUi(1f) { Box(Modifier.width(312.dp)) { PlayheadScrubber(mutableLongStateOf(26_000L), 0L) } }
        compose.onNodeWithText("0:26").assertExists()
    }

    @Test fun aPinPutsSpeedDialOnHome() {
        val c = container
        c.settings.setHomeLayout(HomeSections.initial)
        until { c.settings.current.home.layout.none { it.key == HomeSections.SPEED_DIAL } }
        val album = AlbumItem("a1", "Album", "Artist", "https://example.invalid/a.jpg", playlistId = "OLAK_a1")
        assertTrue(c.library.pinToSpeedDial(SpeedDialPin.from(album)!!, speedDialMaxTiles(3)))
        until { c.settings.current.home.layout.any { it.key == HomeSections.SPEED_DIAL && it.visible } }
        assertEquals("the rest as it was", HomeSections.initial.map { it.key }, c.settings.current.home.layout.map { it.key } - HomeSections.SPEED_DIAL)
        c.library.removeFromSpeedDial("a1")
    }

    @Test fun speedDialIsTurnedOnWhereItIs() {
        val dial = HomeSectionConfig(HomeSections.SPEED_DIAL, "Mine", visible = false)
        val before = HomeSections.initial.take(2) + dial + HomeSections.initial.drop(2)
        val now = HomeSections.withSpeedDial(before)
        assertEquals(before.map { it.key }, now.map { it.key })
        assertEquals(dial.copy(visible = true), now[2])
        assertEquals("nothing to do", now, HomeSections.withSpeedDial(now))
        assertEquals(HomeSections.SPEED_DIAL, HomeSections.withSpeedDial(HomeSections.initial).first().key)
    }

    @Test fun theHeadersLengthIsOfTheSongsShown() {
        fun shown(line: String, count: Int, sec: Int) = formatPlaylistLength(line, PlaylistLengthFormat.entries.first(), count, sec)
        assertEquals("1 view · 12 songs · 1 hr 3 min", shown("1 view • 40 tracks • 3 hours, 12 minutes", 12, 3_780))
        assertEquals("in another language too", "40 Titel · 1 hr 3 min", shown("40 Titel • 3 Stunden, 12 Minuten", 12, 3_780))
        assertEquals("no length given, none added", "12 songs", shown("40 tracks", 12, 3_780))
        assertEquals("none to play", "0 songs", shown("40 tracks • 5 hours, 43 minutes", 0, 0))
        for (line in listOf("40 Titel", "1.200 Aufrufe", "1,2 k vues", "12 Aufrufe · 40 Titel")) assertEquals("no length given in another language", line, shown(line, 12, 3_780))
        assertEquals("1.2K views", shown("1.2K views", 12, 3_780))
        assertEquals("nothing hidden: YouTube's own", "40 tracks · 3 hours, 12 minutes", formatPlaylistLength("40 tracks • 3 hours, 12 minutes", PlaylistLengthFormat.entries.first(), 40))
    }

    @Test fun stoppingDownloadsAsksInItsOwnWords() {
        setUi(1f) { DownloadsInfo(emptyList()) }
        val three = (1..3).associate { "s$it" to DownloadInfo(Song("s$it", "Song $it", emptyList()), Download.STATE_QUEUED, 0f, 0L) }
        // In the list itself too: it is published again each time the app has read a part of it, which may be now.
        @Suppress("UNCHECKED_CAST")
        (container.downloads.javaClass.getDeclaredField("_media").apply { isAccessible = true }.get(container.downloads) as MutableStateFlow<Map<String, DownloadInfo>>).update { it + three }
        container.downloadState.value = three
        compose.waitForIdle()
        compose.onNodeWithText(tr(R.string.cancel)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(trp(R.plurals.cancel_n_downloads, 3)).assertExists()
        compose.onNodeWithText(tr(R.string.delete_downloads)).assertDoesNotExist()
        compose.onNodeWithText(tr(R.string.downloads_stop_them)).assertExists()
        compose.onNodeWithText(tr(R.string.downloads_keep_going)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(tr(R.string.downloads_stop_them)).assertDoesNotExist()
        assertEquals("they go on", 3, container.downloadState.value.size)
    }

    private fun until(done: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!done()) { assertTrue("in time", System.currentTimeMillis() < end); Thread.sleep(10) }
    }
}
