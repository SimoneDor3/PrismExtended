package com.prism.music.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.playback.together.PartyWebView
import com.prism.music.playback.together.WebSuggestion
import com.prism.music.tr
import com.prism.music.ui.components.Artwork
import com.prism.music.ui.components.PrismFilledTonalButton
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalUi

/**
 * The host's side of "Let guests suggest songs from a browser" ([web] null: it's off): the switch, how friends get in (the
 * QR code, the address and the guest code), "Add suggestions without asking", and what waits for a yes or a no.
 */
@Composable
internal fun WebGuests(web: PartyWebView?) {
    val c = LocalContainer.current
    Toggle(tr(R.string.party_web_switch), null, web != null, info = tr(R.string.party_web_info)) { c.together.setWebGuests(it) }
    web ?: return
    WebGuestsWayIn(web)
    Toggle(tr(R.string.party_web_auto), null, web.auto) { c.together.setWebAuto(it) }
    if (web.waiting.isNotEmpty()) {
        Text(
            tr(R.string.party_web_waiting, web.waiting.size), Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        web.waiting.forEach { s -> Suggestion(s) { yes -> c.together.answerSuggestion(s.id, yes) } }
    }
}

@Composable
private fun WebGuestsWayIn(web: PartyWebView) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val link = web.link
        if (link == null) {
            Text(tr(R.string.connect_to_wi_fi_to_use), style = MaterialTheme.typography.bodyMedium)
            return@Column
        }
        Box(Modifier.size(196.dp).clip(RoundedCornerShape(18.dp)).background(Color.White)) { QrCode(link, Modifier.fillMaxSize()) }
        Text(
            tr(R.string.party_web_scan), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        Text(web.page.orEmpty(), style = MaterialTheme.typography.titleMedium)
        Text("${tr(R.string.party_web_code)}: ${web.code.take(3)} ${web.code.drop(3)}", style = MaterialTheme.typography.titleMedium)
        if (web.guessed) Text(
            tr(R.string.party_web_new_code), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

@Composable
private fun Suggestion(s: WebSuggestion, answer: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Artwork(s.song.thumbnail, Modifier.size(44.dp), LocalUi.current.smallArt, size = 120)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(s.song.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(s.song.artistText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(tr(R.string.party_web_from, s.by), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        // (Several songs may wait: a screen reader says which one each button is about.)
        val add = tr(R.string.add)
        val no = tr(R.string.party_web_no_button)
        Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrismTextButton(onClick = { answer(false) }, Modifier.semantics { contentDescription = "$no: ${s.song.title}" }) { Text(no) }
            PrismFilledTonalButton(onClick = { answer(true) }, Modifier.semantics { contentDescription = "$add: ${s.song.title}" }) { Text(add) }
        }
    }
}
