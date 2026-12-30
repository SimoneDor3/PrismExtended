package desktop.ui.input

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor

/**
 * Says when any text field inside [content] has the keyboard (every one of them opens a text input session for as long
 * as it is focused), so a key that types a letter or selects text is left to the field.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun WatchTyping(onTyping: (Boolean) -> Unit, content: @Composable () -> Unit) {
    val interceptor = remember(onTyping) {
        // Focus moving from field to field can open the next session before the last one is gone, so they are counted.
        var open = 0
        PlatformTextInputInterceptor { request, next ->
            onTyping(++open > 0)
            try {
                next.startInputMethod(request)
            } finally {
                onTyping(--open > 0)
            }
        }
    }
    InterceptPlatformTextInput(interceptor, content)
}
