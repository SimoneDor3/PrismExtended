package com.prism.music

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.CollectionContent
import com.prism.music.ui.screens.CollectionType
import com.prism.music.ui.screens.LiveCollection
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #843: rearranging a long playlist. A song near the top, held at the bottom edge past several screens, goes to the last
 * place (rows the finger had scrolled by leave the screen on the way, which used to end the drag), then the other way to
 * the first; the page goes no further than that and the song lands where it was shown.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h480dp-xhdpi")
class RearrangeLongPlaylistTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container

    private var listId = ""
    private val songs = (0 until 200).map { Song("s$it", "Song $it", listOf(ArtistRef("Mira Vale")), durationSec = 180) }

    @Before fun setUp() { runBlocking { c.settings.editNow { it.clear() } } }

    @After fun tearDown() { runBlocking { c.settings.editNow { it.clear() } } }

    private fun gripOf(title: String) = compose.onAllNodesWithContentDescription(tr(R.string.drag, title), useUnmergedTree = true)

    /** Holds the grip of [title], carries it to [toY] px, keeps it there for [frames], and lets go. */
    private fun drag(title: String, toY: (Float) -> Float, frames: Int) {
        val from = gripOf(title)[0].fetchSemanticsNode().boundsInRoot.center
        val to = toY(compose.onRoot().fetchSemanticsNode().size.height.toFloat())
        compose.mainClock.autoAdvance = false
        compose.onRoot().performTouchInput { down(from) }
        // As a finger does it: several moves between two frames, and never quite still while it holds.
        for (i in 0 until 10) {
            compose.onRoot().performTouchInput { for (k in 1..4) moveTo(Offset(from.x, from.y + (to - from.y) * (i * 4 + k) / 40)) }
            compose.mainClock.advanceTimeByFrame()
        }
        repeat(frames) { f ->
            compose.onRoot().performTouchInput { moveTo(Offset(from.x, to + 1)); moveTo(Offset(from.x, to)) }
            compose.mainClock.advanceTimeByFrame()
        }
        compose.onRoot().performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }

    /** The long playlist in Rearrange, scrolled so there are rows to take hold of. */
    private fun open(): LiveCollection {
        val id = c.prismLibrary.create("Long one", songs)
        listId = id
        val page = CollectionPage(id, CollectionKind.PLAYLIST, "Long one", "", thumbnail = null, songs = songs, owned = true, playlistId = id)
        val live = LiveCollection(page, c.scope, null)
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                PrismTheme(AppSettings(), artworkColor = null) { CollectionContent(CollectionType.PRISM, live, null, bottomPadding = 120.dp) {} }
            }
        }
        compose.waitForIdle()
        val mores = compose.onAllNodesWithContentDescription(tr(R.string.more))
        val topMore = (0 until mores.fetchSemanticsNodes().size).minByOrNull { mores[it].getUnclippedBoundsInRoot().top }!!
        mores[topMore].performClick()
        compose.waitForIdle()
        compose.onNodeWithText(tr(R.string.rearrange_songs)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        compose.onNodeWithText(tr(R.string.hold_a_song_or_drag_its)).assertExists()
        compose.waitForIdle()
        // Up past the page's header, so there are rows to take hold of.
        repeat(2) { compose.onRoot().performTouchInput { swipe(Offset(centerX, height * 0.7f), Offset(centerX, height * 0.3f), 600) } }
        compose.waitForIdle()
        return live
    }

    @Test fun aSongCarriedThroughTwoHundredGoesToTheEndAndBack() {
        val live = open()
        val id = listId
        val held = live.songs.value.map { it.title }.first { t ->
            gripOf(t).fetchSemanticsNodes().firstOrNull()?.boundsInRoot?.center?.y?.let { it > 300f } == true
        }
        val heldId = live.songs.value.first { it.title == held }.id

        drag(held, toY = { it - 4f }, frames = 900)
        val down = live.songs.value.map { it.id }
        assertEquals("carried to the last place", heldId, down.last())
        assertEquals("the others keep their order", songs.map { it.id } - heldId, down - heldId)
        assertEquals("and it is saved", down, c.prismLibrary.list(id)!!.songs.map { it.id })
        assertEquals("shown where it landed", 1, gripOf(held).fetchSemanticsNodes().size)

        drag(held, toY = { 4f }, frames = 900)
        val up = live.songs.value.map { it.id }
        assertEquals("carried back to the first place", heldId, up.first())
        val at = gripOf(held)[0].fetchSemanticsNode().boundsInRoot.center.y / compose.density.density
        assertTrue("the page stopped at the first song, not past it: the row is $at dp down", at < 200f)
        assertEquals(songs.map { it.id } - heldId, up - heldId)
        assertEquals(up, c.prismLibrary.list(id)!!.songs.map { it.id })
    }
}
