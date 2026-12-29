package desktop.ui.sync

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import com.prism.music.R
import com.prism.music.tr
import desktop.sync.OnceHere

object OnceTags {
    const val CARD = "once_card"
    const val SIGN_IN = "once_sign_in"
    const val CLOSE = "once_close"
}

/** The card's lines for [n]: who is connected to Last.fm now, how many settings came, and the Spotify question last. */
fun onceLines(n: OnceHere.Note): List<String> = listOfNotNull(
    n.lastFm?.let { tr(R.string.d_once_lastfm, it, n.from) },
    n.settings?.let { tr(R.string.d_once_settings, n.from, it) },
    n.spotify?.let { tr(R.string.d_once_spotify, n.from) },
)

/**
 * What a paired phone just set up here ([OnceHere.note]), as a card that never blocks the window (at the top, away from
 * the first sync's own card): Last.fm's new connection, the settings that came, and Spotify's "Sign in", which opens this
 * computer's own sign-in page ([onSpotify]). It stays until it's answered or closed.
 */
@Composable
fun OnceOverlay(once: OnceHere, onSpotify: () -> Unit) {
    val note by once.note.collectAsState()
    val n = note ?: return
    val on = MaterialTheme.colorScheme.inverseOnSurface
    Popup(alignment = Alignment.TopEnd, offset = IntOffset(-24, 96)) {
        Surface(
            Modifier.widthIn(max = 380.dp).testTag(OnceTags.CARD), shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.inverseSurface, tonalElevation = 6.dp,
        ) {
            Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
                onceLines(n).forEach { Text(it, Modifier.padding(end = 8.dp, bottom = 4.dp), color = on) }
                Row(Modifier.align(Alignment.End)) {
                    TextButton({ once.dismiss() }, Modifier.testTag(OnceTags.CLOSE)) {
                        Text(if (n.spotify != null) tr(R.string.not_now) else tr(R.string.close), color = on)
                    }
                    if (n.spotify != null) TextButton({ once.openSpotify(); onSpotify() }, Modifier.testTag(OnceTags.SIGN_IN)) { Text(tr(R.string.sign_in), color = on) }
                }
            }
        }
    }
}
