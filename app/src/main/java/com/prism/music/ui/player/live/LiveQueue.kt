package com.prism.music.ui.player.live

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.player.ControlsOnScroll
import com.prism.music.ui.player.Heading
import com.prism.music.ui.player.QueueRow
import com.prism.music.ui.player.scrollReveals
import com.prism.music.ui.theme.LocalAppSettings

/** What comes next on the other device, in the queue's own rows. To look at, and to play one there: nothing is moved or taken out. */
@Composable
internal fun LiveQueue(away: AwayPlayer, onReveal: () -> Unit, onHide: () -> Unit, modifier: Modifier = Modifier) {
    val now = away.now
    val settings = LocalAppSettings.current
    val reveal by rememberUpdatedState(onReveal)
    val hide by rememberUpdatedState(onHide)
    val controls = remember { ControlsOnScroll(onHide = { hide() }, onReveal = { reveal() }) }
    controls.reveals = scrollReveals(settings)
    LazyColumn(modifier.testTag(LiveTags.QUEUE).nestedScroll(controls), contentPadding = PaddingValues(bottom = 24.dp)) {
        item(key = "heading") { Heading(tr(R.string.live_up_next, now.device.name), Modifier.padding(top = 6.dp, bottom = 8.dp)) }
        if (now.coming.isEmpty()) item(key = "empty") {
            Text(
                tr(R.string.live_nothing_next), Modifier.fillMaxWidth().padding(vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.55f),
            )
        }
        // By place: the same song can come twice.
        itemsIndexed(now.coming, key = { i, _ -> i }) { i, s ->
            QueueRow(remember(s) { s.toSong() }, isCurrent = false, onClick = { away.playComing(i, s) }, onRemove = null, position = i)
        }
    }
}
