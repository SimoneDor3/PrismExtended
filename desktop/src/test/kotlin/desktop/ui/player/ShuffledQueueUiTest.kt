package desktop.ui.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import desktop.player.QueueModel
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.random.Random

/** I409: with Shuffle on, the queue panel is the play order, and each row's controls act on that row. */
@OptIn(ExperimentalTestApi::class)
class ShuffledQueueUiTest {
    @get:Rule val rule = createComposeRule()

    private val model = QueueModel(Random(7))
    private var shown by mutableStateOf(0)

    private fun song(n: Int) = Song("s$n", "Song $n", durationSec = 100)

    private fun panel(shuffle: Boolean) {
        model.set((0 until 7).map(::song), 3, shuffle)
        rule.setContent {
            PrismDesktopTheme(settings = AppSettings(), systemDark = true) {
                shown.let {
                    QueuePanel(
                        model.entries.map { e -> e.song }, model.index, onSkipTo = {}, onRemoveAt = { i -> model.removeAt(i); shown++ },
                        onMove = { from, to -> model.moveShown(from, to); shown++ },
                        order = if (model.shuffle) model.playOrder() else emptyList(),
                    )
                }
            }
        }
    }

    /** The songs' names, top to bottom, as the panel shows them. */
    private fun rows(): List<String> {
        rule.waitForIdle()
        return model.entries.indices.mapNotNull { i ->
            rule.onAllNodesWithTag("queue_item_$i").fetchSemanticsNodes().firstOrNull()?.let { it.positionInRoot.y to model.entries[i].song.id }
        }.sortedBy { it.first }.map { it.second }
    }

    private fun playing() = model.playOrder().map { model.entries[it].song.id }

    private fun drag(index: Int, rows: Int) {
        rule.onNodeWithTag("queue_drag_$index", useUnmergedTree = true).performMouseInput {
            moveTo(center)
            press()
            repeat(4) { moveBy(Offset(0f, rows * 58.dp.toPx() / 4)) }
            release()
        }
        rule.waitForIdle()
    }

    @Test fun shuffledItShowsWhatReallyPlaysNext() {
        panel(shuffle = true)
        assertEquals(playing(), rows())
        assertEquals("s3", rows().first())
        // Play next is the next row, Add to queue the last.
        model.insertNext(listOf(song(20))); model.add(listOf(song(21))); shown++
        assertEquals(playing(), rows())
        assertEquals("s20", rows()[1])
        assertEquals("s21", rows().last())
        // × takes the row it's on.
        val gone = model.playOrder()[2]
        val goneId = model.entries[gone].song.id
        val before = rows()
        rule.onNodeWithTag("queue_remove_$gone").performClick()
        assertEquals(before - goneId, rows())
        // A row dragged two down lands there, in what plays; the list behind stays.
        val list = model.entries.map { it.song.id }
        val order = playing()
        drag(model.playOrder()[1], 2)
        val want = order.toMutableList().apply { add(3, removeAt(1)) }
        assertEquals(want, rows())
        assertEquals(want, playing())
        assertEquals(list, model.entries.map { it.song.id })
    }

    /** The next song begins while a row is held: the row goes back to its place, and letting go moves nothing. */
    @Test fun aSongChangingUnderADragEndsIt() {
        panel(shuffle = true)
        val held = model.playOrder()[1]
        fun top(i: Int) = rule.onNodeWithTag("queue_item_$i").fetchSemanticsNode().positionInRoot.y
        val places = model.playOrder().associateWith(::top)
        rule.onNodeWithTag("queue_drag_$held", useUnmergedTree = true).performMouseInput { moveTo(center); press(); repeat(4) { moveBy(Offset(0f, 30f)) } }
        rule.waitForIdle()
        val order = model.playOrder()
        // The held one itself is what plays now.
        model.moveTo(held); rule.runOnIdle { shown++ }
        rule.waitForIdle()
        assertEquals(order.map { model.entries[it].song.id }, rows())
        val apart = order.map(::top).zipWithNext { a, b -> b - a }
        assertTrue("rows apart: $apart, before: $places", apart.all { it > 0 })
        rule.onRoot().performMouseInput { release() }
        rule.waitForIdle()
        assertEquals(order, model.playOrder())
        assertEquals(apart, order.map(::top).zipWithNext { a, b -> b - a })
    }

    @Test fun aDropAlwaysHasAPlace() {
        assertEquals(-1, queueDropTarget(-1, 2, 5, 0))
        assertEquals(0, queueDropTarget(0, 3, 1, 0))
        assertEquals(4, queueDropTarget(2, 9, 5, 1))
        assertEquals(0, queueDropTarget(1, -3, 5, 3))
    }

    @Test fun inOrderItIsTheListAndDraggingMovesIt() {
        panel(shuffle = false)
        assertEquals((0 until 7).map { "s$it" }, rows())
        drag(4, 2)
        assertEquals(listOf("s0", "s1", "s2", "s3", "s5", "s6", "s4"), rows())
        rule.onNodeWithTag("queue_remove_4").performClick()
        assertEquals(listOf("s0", "s1", "s2", "s3", "s6", "s4"), rows())
    }
}
