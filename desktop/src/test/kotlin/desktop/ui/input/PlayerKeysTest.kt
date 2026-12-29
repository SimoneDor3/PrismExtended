package desktop.ui.input

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #895: which presses are mute and seek, and which are left alone. */
class PlayerKeysTest {
    private val seeks = ArrayList<Long>()
    private var mutes = 0
    private val actions = ShortcutActions(onSeekBy = { seeks += it }, onToggleMute = { mutes++ })

    private fun press(key: Key, ctrl: Boolean = false, alt: Boolean = false, shift: Boolean = false, typing: Boolean = false) =
        handleDesktopKey(key, KeyEventType.KeyDown, ctrl, alt, shift, typing, actions)

    @Test
    fun muteAndSeekOutsideATextFieldOnly() {
        assertTrue(press(Key.M))
        assertTrue(press(Key.DirectionLeft, shift = true))
        assertTrue(press(Key.DirectionRight, shift = true))
        assertFalse(press(Key.M, typing = true))
        assertFalse(press(Key.DirectionLeft, shift = true, typing = true))
        assertFalse(press(Key.DirectionRight, shift = true, typing = true))
        assertEquals(1, mutes)
        assertEquals(listOf(-10_000L, 10_000L), seeks)
        // Ctrl+M stays the mini player, a plain arrow and a capital M stay what they were.
        assertTrue(press(Key.M, ctrl = true))
        assertFalse(press(Key.M, shift = true))
        assertFalse(press(Key.DirectionRight))
        assertEquals(1, mutes)
        assertEquals(2, seeks.size)
    }
}
