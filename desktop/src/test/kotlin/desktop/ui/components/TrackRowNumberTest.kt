package desktop.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import desktop.test.TestSettings
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.compose.ui.unit.sp
import org.junit.Test

/**
 * The row numbers of a long list (1.9.1): "400" stood on two lines in a 24 dp column. Now every number is on one line, up to
 * 9999, the column is as wide as the list's longest number needs so the titles stay lined up in one column, and a list under
 * 100 is as it was (24 dp).
 */
@OptIn(ExperimentalTestApi::class)
class TrackRowNumberTest {
    private fun song(i: Int) = Song("n$i", "Made-up Song $i", listOf(ArtistRef("Made-up Artist")), durationSec = 180)

    private data class Seen(val widths: List<Float>, val heights: List<Float>)

    /** The numbers' boxes for the rows [indexes] of a list of [size] rows (0 = the size isn't given to the rows). */
    private fun numbers(indexes: List<Int>, size: Int): Seen {
        var seen = Seen(emptyList(), emptyList())
        runDesktopComposeUiTest(700, 900) {
            setContent {
                PrismDesktopTheme(settings = TestSettings.fresh().current, systemDark = true) {
                    Column(Modifier.width(660.dp)) {
                        indexes.forEach { i -> TrackRow(index = i, song = song(i), onClick = {}, listSize = size) }
                    }
                }
            }
            waitForIdle()
            val boxes = onAllNodesWithTag("track_row_number", useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
            seen = Seen(boxes.map { it.width }, boxes.map { it.height })
        }
        return seen
    }

    @Test fun aLongListsNumbersStayOnOneLine() {
        // Without the list's size each row goes by its own number: 400 is three digits, 10000 five.
        val one = numbers(listOf(0), 0).heights.single()
        val seen = numbers(listOf(8, 98, 99, 399, 999, 9_998, 9_999), 0)
        assertEquals(7, seen.heights.size)
        seen.heights.forEachIndexed { n, h -> assertEquals("row $n's number is on one line", one, h, 0.5f) }
    }

    @Test fun theTitlesStayInOneColumnInAList() {
        val indexes = listOf(0, 8, 9, 98, 99, 100, 398, 399, 999)
        val seen = numbers(indexes, 1_000)
        assertEquals("one width for every number of the list", 1, seen.widths.map { Math.round(it) }.toSet().size)
        assertTrue("wide enough for 4 digits: ${seen.widths}", seen.widths.first() > 24f)
        seen.heights.forEach { assertEquals(seen.heights.first(), it, 0.5f) }
    }

    @Test fun aListUnderAHundredIsAsItWas() {
        val seen = numbers(listOf(0, 9, 48), 49)
        assertEquals(listOf(24f, 24f, 24f), seen.widths.map { Math.round(it).toFloat() })
    }

    @Test fun digitsFollowTheLongestNumber() {
        assertEquals(1, trackNumberDigits(2, 9))
        assertEquals(2, trackNumberDigits(0, 99))
        assertEquals(3, trackNumberDigits(0, 100))
        assertEquals(4, trackNumberDigits(0, 1_000))
        assertEquals(5, trackNumberDigits(0, 12_345))
        // Not told the size: the row's own number.
        assertEquals(3, trackNumberDigits(399, 0))
    }

    @Test fun aNumbersWidthIsMeasuredOncePerStyleAndScaling() {
        val resolver = androidx.compose.ui.text.font.createFontFamilyResolver()
        val style = androidx.compose.ui.text.TextStyle(fontSize = 13.sp)
        val one = androidx.compose.ui.unit.Density(1f)
        val a = trackNumberWidth(4, style, one, resolver, androidx.compose.ui.unit.LayoutDirection.Ltr)
        // Again (a thousand rows ask): the same width, from the keeper.
        repeat(1_000) { assertEquals(a, trackNumberWidth(4, style, one, resolver, androidx.compose.ui.unit.LayoutDirection.Ltr)) }
        assertTrue("4 digits are wider than 3 (${a.value})", a > trackNumberWidth(3, style, one, resolver, androidx.compose.ui.unit.LayoutDirection.Ltr))
        // A larger font scale (the same dp size, wider text): its own width, not the other's.
        val big = trackNumberWidth(4, style, androidx.compose.ui.unit.Density(1f, fontScale = 2f), resolver, androidx.compose.ui.unit.LayoutDirection.Ltr)
        assertTrue("font scale 2 is wider (${big.value} against ${a.value})", big > a)
    }
}
