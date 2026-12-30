package desktop.ui.player

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import com.prism.music.ui.theme.LocalIsDark
import com.prism.music.ui.theme.schemeFromSeed
import desktop.ui.theme.LocalPrismIsDark

/**
 * The full player's dark parts (its side panel) draw the shared controls in their dark values: with the light theme the
 * player is still a dark page (its backdrop and panel are), but a shared control such as [com.prism.music.ui.components.PrismSwitch]
 * asks the app's theme, and drew itself for a light page (an off switch that looked on). Under the dark theme this changes nothing.
 * Menus and dialogs are not drawn inside this: they open as light cards over the player, as they always did.
 */
@Composable
internal fun OnDarkPlayer(content: @Composable () -> Unit) {
    if (LocalIsDark.current && LocalPrismIsDark.current) { content(); return }
    val primary = MaterialTheme.colorScheme.primary
    val scheme = remember(primary) { schemeFromSeed(primary, dark = true, pureBlack = false) }
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalIsDark provides true, LocalPrismIsDark provides true, content = content)
    }
}
