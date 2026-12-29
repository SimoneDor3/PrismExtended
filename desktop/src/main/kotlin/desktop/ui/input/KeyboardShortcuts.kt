package desktop.ui.input

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

data class ShortcutActions(
    val onTogglePlay: () -> Unit = {},
    val onNext: () -> Unit = {},
    val onPrevious: () -> Unit = {},
    val onVolumeDelta: (Float) -> Unit = {},
    val onToggleLyrics: () -> Unit = {},
    val onToggleMiniPlayer: () -> Unit = {},
    val onFocusSearch: () -> Unit = {},
    val onBack: () -> Unit = {},
    val onForward: () -> Unit = {},
    val onEscape: () -> Boolean = { false },
    val onOpenSettings: () -> Unit = {},
    val onToggleAmbient: () -> Unit = {},
    val onSeekBy: (Long) -> Unit = {},
    val onToggleMute: () -> Unit = {},
)

/** How far Shift+Left and Shift+Right seek. */
const val SEEK_STEP_MS = 10_000L

/**
 * Pure shortcut dispatcher for Prism Desktop.
 * Space, `/`, M and Shift+arrows are ignored whenever a text field has focus so typing is never interrupted.
 */
fun handleDesktopKey(
    key: Key,
    type: KeyEventType,
    isCtrl: Boolean,
    isAlt: Boolean,
    isShift: Boolean,
    isTextFieldFocused: Boolean,
    actions: ShortcutActions,
): Boolean {
    if (type != KeyEventType.KeyDown) return false

    if (isCtrl && !isAlt) {
        if (isShift && key == Key.A) {
            actions.onToggleAmbient()
            return true
        }
        return when (key) {
            Key.DirectionRight -> { actions.onNext(); true }
            Key.DirectionLeft -> { actions.onPrevious(); true }
            Key.DirectionUp -> { actions.onVolumeDelta(0.05f); true }
            Key.DirectionDown -> { actions.onVolumeDelta(-0.05f); true }
            Key.L -> { actions.onToggleLyrics(); true }
            Key.M -> { actions.onToggleMiniPlayer(); true }
            Key.K -> { actions.onFocusSearch(); true }
            Key.Comma -> { actions.onOpenSettings(); true }
            else -> false
        }
    }

    if (isAlt && !isCtrl) {
        return when (key) {
            Key.DirectionLeft -> { actions.onBack(); true }
            Key.DirectionRight -> { actions.onForward(); true }
            else -> false
        }
    }

    if (!isCtrl && !isAlt && !isShift) {
        return when (key) {
            Key.Escape -> actions.onEscape()
            Key.Spacebar -> {
                if (isTextFieldFocused) false else { actions.onTogglePlay(); true }
            }
            Key.Slash -> {
                if (isTextFieldFocused) false else { actions.onFocusSearch(); true }
            }
            Key.M -> {
                if (isTextFieldFocused) false else { actions.onToggleMute(); true }
            }
            else -> false
        }
    }

    // Shift+arrows select text in a field: they seek only outside one.
    if (isShift && !isCtrl && !isAlt && !isTextFieldFocused) {
        return when (key) {
            Key.DirectionLeft -> { actions.onSeekBy(-SEEK_STEP_MS); true }
            Key.DirectionRight -> { actions.onSeekBy(SEEK_STEP_MS); true }
            else -> false
        }
    }

    return false
}

fun handleDesktopKeyEvent(
    event: KeyEvent,
    isTextFieldFocused: Boolean,
    actions: ShortcutActions,
): Boolean = handleDesktopKey(
    key = event.key,
    type = event.type,
    isCtrl = event.isCtrlPressed,
    isAlt = event.isAltPressed,
    isShift = event.isShiftPressed,
    isTextFieldFocused = isTextFieldFocused,
    actions = actions,
)
