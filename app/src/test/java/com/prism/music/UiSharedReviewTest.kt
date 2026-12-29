package com.prism.music

import android.graphics.Bitmap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.components.ColorValues
import com.prism.music.ui.components.FrostImage
import com.prism.music.ui.components.LookUndoBar
import com.prism.music.ui.components.PrismProgressBar
import com.prism.music.ui.components.PrismSlider
import com.prism.music.ui.components.ScheduleKeptBar
import com.prism.music.ui.components.SelectScope
import com.prism.music.ui.components.SelectionPlan
import com.prism.music.ui.components.SongSelection
import com.prism.music.ui.components.SwipeToQueue
import com.prism.music.ui.components.frostCache
import com.prism.music.ui.components.rememberFrost
import com.prism.music.ui.components.unlistedPick
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.9.1 code review of the shared UI: right-to-left drawing and touches, the two short-lived bars, Select many. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-mdpi", application = android.app.Application::class)
class UiSharedReviewTest {
    @get:Rule val compose = createComposeRule()
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val container by made

    @After fun close() = made.closeAfterTest()

    private fun rtl(content: @Composable () -> Unit) = compose.setContent {
        PrismTheme(AppSettings(), artworkColor = null) {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { content() }
        }
    }

    private fun SemanticsNodeInteraction.x() = fetchSemanticsNode().positionInRoot.x

    /** How colored the row across the middle of [tag] is at [at] of its width (the faint track is nearly gray). */
    private fun chroma(tag: String, at: Float): Int {
        val b: Bitmap = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val p = b.getPixel((b.width * at).toInt(), b.height / 2)
        val r = android.graphics.Color.red(p); val g = android.graphics.Color.green(p); val bl = android.graphics.Color.blue(p)
        return maxOf(r, g, bl) - minOf(r, g, bl)
    }

    @Test fun inArabicARowFollowsTheFingerToTheRight() {
        val got = mutableListOf<Boolean>()
        rtl { SwipeToQueue({ got += it }) { Box(Modifier.fillMaxWidth().height(64.dp).testTag("row")) } }
        val row = compose.onNodeWithTag("row")
        val from = row.x()
        row.performTouchInput {
            down(Offset(30f, centerY))
            moveBy(Offset(viewConfiguration.touchSlop + 1f, 0f))
            repeat(10) { moveBy(Offset(30f, 0f)) }
        }
        compose.waitForIdle()
        assertTrue("the row went with the finger", row.x() > from)
        row.performTouchInput { up() }
        compose.waitForIdle()
        assertEquals(listOf(true), got)
    }

    @Test fun inArabicAProgressLineFillsFromTheRight() {
        rtl { PrismProgressBar({ 0.3f }, Modifier.testTag("bar"), height = 12.dp) }
        assertTrue("lit on the right", chroma("bar", 0.9f) > 60)
        assertTrue("not on the left", chroma("bar", 0.1f) < 40)
    }

    @Test fun inArabicASliderLightsTheSideItsThumbCountsFrom() {
        rtl { Box(Modifier.fillMaxWidth().testTag("slider")) { PrismSlider(0.3f, {}) } }
        assertTrue("lit on the right", chroma("slider", 0.88f) > 60)
        assertTrue("not on the left", chroma("slider", 0.12f) < 40)
    }

    @Test fun inArabicAColorChannelsKnobStandsWhereItsTrackSaysItIs() {
        rtl { ColorValues(0xFFFF0000.toInt(), 0f, {}) {} }
        assertTrue("red is full, green is none", compose.onNodeWithTag("knob:R", useUnmergedTree = true).x() > compose.onNodeWithTag("knob:G", useUnmergedTree = true).x())
    }

    @Test fun theHueSliderMovesOnAGray() {
        var hue by mutableFloatStateOf(0f)
        compose.setContent { PrismTheme(AppSettings(), artworkColor = null) { ColorValues(0xFF808080.toInt(), hue, { hue = it }) {} } }
        compose.onNode(hasContentDescription("H 0°")).performTouchInput { click(Offset(width * 0.5f, centerY)) }
        compose.waitForIdle()
        assertEquals(180f, hue, 3f)
        compose.onNode(hasContentDescription("H 180°")).assertExists()
    }

    @Test fun aSecondTapOnTheFadingUndoBarUndoesNothingMore() {
        var undone = 0
        compose.setContent {
            val s by container.settings.stored.collectAsState()
            CompositionLocalProvider(LocalContainer provides container) {
                PrismTheme(s, artworkColor = null) { CompositionLocalProvider(LocalAppSettings provides s) { LookUndoBar() } }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { container.looks.offerUndo("Corners") { undone++ } }
        compose.waitUntil(5_000) { compose.onAllNodes(hasText(tr(R.string.undo))).fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.advanceTimeBy(600)
        compose.mainClock.autoAdvance = false
        val undo = compose.onNode(hasText(tr(R.string.undo)) and hasClickAction())
        undo.performClick()
        compose.mainClock.advanceTimeByFrame()
        undo.performClick()
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, undone)
    }

    @Test fun theDayAndNightBarKeepsTouchesOffThePageUnderIt() {
        var under = 0
        compose.setContent {
            val s by container.settings.stored.collectAsState()
            CompositionLocalProvider(LocalContainer provides container) {
                PrismTheme(s, artworkColor = null) {
                    CompositionLocalProvider(LocalAppSettings provides s) {
                        Box(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize().clickable { under++ })
                            ScheduleKeptBar(Modifier.align(Alignment.BottomCenter))
                        }
                    }
                }
            }
        }
        compose.runOnIdle { container.looks.keptBySchedule.value = "Night" }
        compose.waitForIdle()
        compose.onNode(hasText(tr(R.string.day_and_night_switched_to_your, "Night", "Night")), useUnmergedTree = true).performTouchInput { click() }
        compose.waitForIdle()
        assertEquals(0, under)
    }

    @Test fun aSongWithoutACoverDoesNotKeepTheLastOnesFrost() {
        val frost = FrostImage(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).asImageBitmap())
        synchronized(frostCache) { frostCache["cover:test"] = frost }
        var url by mutableStateOf<String?>("cover:test")
        var got: FrostImage? = null
        compose.setContent { got = rememberFrost(url) }
        compose.waitForIdle()
        assertEquals(frost, got)
        url = null
        compose.waitForIdle()
        assertNull(got)
        synchronized(frostCache) { frostCache.remove("cover:test") }
    }

    @Test fun allOnASearchedListKeepsWhatWasPickedBefore() {
        val songs = (0 until 5).map { Song("s$it", "S $it") }
        val selection = SongSelection()
        val scope = SelectScope().apply { this.songs = songs }
        selection.start(songs[0], scope)
        selection.toggle(songs[1])
        scope.songs = songs.drop(3) // the list searched
        selection.all()
        assertEquals(setOf("s0", "s1", "s3", "s4"), selection.picked!!.keys)
        selection.all()
        assertEquals(setOf("s0", "s1"), selection.picked!!.keys)
    }

    @Test fun aGuestSendsNeitherFilesNorEpisodes() {
        assertTrue(SelectionPlan.maySuggest(Song("abc", "A")))
        assertFalse(SelectionPlan.maySuggest(Song("local:1", "File")))
        assertFalse(SelectionPlan.maySuggest(Song("rss:1", "Episode")))
    }

    @Test fun aPickedVersionNoListHoldsStillGetsARow() {
        val pick = Song("picked", "Picked")
        assertEquals(pick, unlistedPick(pick, listOf(Song("other", "Other"))))
        assertNull("already listed", unlistedPick(pick, listOf(pick)))
        assertNull("a file has its own row", unlistedPick(Song("local:1", "File"), emptyList()))
        assertNull(unlistedPick(null, emptyList()))
    }
}
