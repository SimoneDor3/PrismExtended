package desktop.ui.live

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.theme.LocalIsDark
import desktop.ui.components.accessibleButtonSemantics
import desktop.ui.components.desktopFocusRing
import desktop.ui.theme.PrismDesktopTheme

/** The live view's test tags. */
object LiveTags {
    /** "Playing on (phone)". */
    const val LINE = "live_line"
    /** "(Phone) is playing too". */
    const val ALSO = "live_also"
    const val PLAY_HERE = "live_play_here"
    const val MESSAGE = "live_message"
}

/** The phone's player as the player bar and the full player draw it: its buttons, and "Play here" ([moving]: under way). */
class AwayView(val player: AwayPlayer, val moving: Boolean, val onPlayHere: () -> Unit)

/** The green dot and "Playing on (phone)", where the artist's name stands for this computer's own song. */
@Composable
internal fun LiveLine(
    text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier, dark: Boolean = LocalIsDark.current, dot: Dp = 6.dp, tag: String = LiveTags.LINE,
) {
    Row(modifier.testTag(tag), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(dot).background(if (dark) Color(0xFF3DDC97) else Color(0xFF12A565), CircleShape))
        Text(text, style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** "Play here", in the theme's own filled button; while the music moves it says so and can't be pressed again. */
@Composable
internal fun PlayHereButton(moving: Boolean, bg: Color, ink: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val shape = PrismDesktopTheme.shapes.pill
    val label = if (moving) tr(R.string.live_moving) else tr(R.string.live_play_here)
    Row(
        modifier.clip(shape).desktopFocusRing(shape).accessibleButtonSemantics(label)
            .background(bg).clickable(enabled = !moving, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp).testTag(LiveTags.PLAY_HERE),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (moving) CircularProgressIndicator(Modifier.size(12.dp), color = ink, strokeWidth = 1.5.dp)
        Text(label, style = MaterialTheme.typography.labelMedium, color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Over this computer's own player bar while the phone plays too: one small line, which opens the phone's player. */
@Composable
internal fun LiveAlsoLine(device: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val colors = PrismDesktopTheme.colors
    val shape = PrismDesktopTheme.shapes.pill
    Box(modifier.fillMaxWidth().padding(top = 6.dp), contentAlignment = Alignment.Center) {
        LiveLine(
            tr(R.string.live_playing_too, device), MaterialTheme.typography.labelMedium, colors.navText, tag = LiveTags.ALSO,
            modifier = Modifier.widthIn(max = 520.dp).clip(shape).desktopFocusRing(shape).border(1.dp, colors.chipBorder, shape)
                .clickable(onClickLabel = tr(R.string.open_the_player), role = androidx.compose.ui.semantics.Role.Button, onClick = onClick).padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
}
