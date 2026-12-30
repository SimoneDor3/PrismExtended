package desktop.ui.input

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import desktop.ui.PrismDesktopShell
import desktop.ui.debug.FakePlayer
import desktop.ui.state.DesktopNavigator
import desktop.ui.state.Route
import desktop.ui.state.SearchSections
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** #895: M mutes and brings the same volume back, Shift+Left/Right seek 10 s and stop at both ends, neither while typing. */
@OptIn(ExperimentalTestApi::class)
class PlayerKeysShellTest {
    @get:Rule
    val rule = createComposeRule()

    private val player = FakePlayer.withDemoQueue()
    private val nav = DesktopNavigator()

    private companion object {
        const val FIELD = "a_field"
    }

    private fun show() {
        rule.setContent {
            PrismDesktopTheme {
                PrismDesktopShell(
                    player = player, searchSource = SearchSource { SearchSections() }, navigator = nav,
                    // A page with a text field of its own.
                    settingsContent = { _, _ -> BasicTextField("", {}, Modifier.testTag(FIELD)) },
                )
            }
        }
    }

    private fun key(tag: String, key: Key, shift: Boolean = false) {
        rule.onNodeWithTag(tag).performKeyInput { if (shift) withKeyDown(Key.ShiftLeft) { pressKey(key) } else pressKey(key) }
        rule.waitForIdle()
    }

    @Test
    fun muteComesBackToTheSameVolumeAndSeekingStopsAtBothEnds() {
        show()
        rule.onNodeWithTag("nav_home").performSemanticsAction(SemanticsActions.RequestFocus)
        player.setVolume(0.1f)
        key("nav_home", Key.M)
        assertEquals(0f, player.state.value.volume, 0.0001f)
        key("nav_home", Key.M)
        assertEquals("the very volume it was muted at", 0.1f, player.state.value.volume, 0.0001f)

        val length = player.state.value.durationMs
        key("nav_home", Key.DirectionRight, shift = true)
        assertEquals(94_000L, player.state.value.positionMs)
        key("nav_home", Key.DirectionLeft, shift = true)
        assertEquals(84_000L, player.state.value.positionMs)
        player.seekTo(4_000)
        key("nav_home", Key.DirectionLeft, shift = true)
        assertEquals(0L, player.seeks.last())
        player.seekTo(length - 3_000)
        key("nav_home", Key.DirectionRight, shift = true)
        assertEquals(length, player.seeks.last())
    }

    @Test
    fun aTextFieldKeepsItsKeys() {
        show()
        // A field that isn't the sidebar's search.
        rule.runOnIdle { nav.navigate(Route.Settings()) }
        rule.onNodeWithTag(FIELD).performClick()
        rule.waitForIdle()
        player.setVolume(0.4f)
        val seeks = player.seeks.size
        key(FIELD, Key.M)
        key(FIELD, Key.DirectionRight, shift = true)
        key(FIELD, Key.Spacebar)
        assertEquals(0.4f, player.state.value.volume, 0.0001f)
        assertEquals(seeks, player.seeks.size)
        assertEquals(false, player.state.value.playing)
    }
}
