package com.prism.music.ui.screens.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.sync.once.OnceOffers
import com.prism.music.sync.once.OnceResult
import com.prism.music.sync.once.OnceSender
import com.prism.music.tr
import com.prism.music.ui.components.PrismButton
import com.prism.music.ui.components.PrismTextButton

/** Test tags of [OnceSheet]'s buttons. */
internal object OnceTags {
    const val SEND = "once:send"
    const val NOT_NOW = "once:not-now"
    const val DONE = "once:done"
}

/**
 * What a paired computer can be given once (I378, [OnceOffers]): its Last.fm connection, the word to sign in to Spotify
 * there, and the rest of the settings. Drawn by the phone's root while the question is up: once by itself after a
 * computer paired, or from Settings → Sync. Nothing is ticked; nothing goes before Send.
 */
@Composable
fun OnceSheet(once: OnceOffers) {
    val state by once.state.collectAsState()
    if (state == OnceOffers.State.Hidden) return
    // On the screen now: only then does it count as asked.
    (state as? OnceOffers.State.Ask)?.let { LaunchedEffect(it.peer.id) { once.shown(it.peer) } }
    RowsSheet(onceTitle(state), onDismiss = { once.dismiss() }) { OnceContent(state, once::send, once::dismiss) }
}

/** The sheet's question, or whose computer it's about. */
internal fun onceTitle(state: OnceOffers.State): String = when (state) {
    OnceOffers.State.Hidden -> ""
    is OnceOffers.State.Looking -> state.peer.name
    is OnceOffers.State.Sending -> state.peer.name
    is OnceOffers.State.Told -> state.peer.name
    is OnceOffers.State.Ask -> {
        val services = listOfNotNull(
            LAST_FM.takeIf { state.lastFm?.already == false }, tr(R.string.spotify).takeIf { state.spotify?.already == false },
        )
        if (services.isEmpty()) tr(R.string.once_title_settings, state.peer.name)
        else tr(R.string.once_title, state.peer.name, android.icu.text.ListFormatter.getInstance().format(services))
    }
}

/** What [OnceSheet] holds under its title (apart, so it's tested without a sheet's window). */
@Composable
internal fun OnceContent(state: OnceOffers.State, onSend: (lastFm: Boolean, spotify: Boolean, settings: Boolean) -> Unit, onDismiss: () -> Unit) {
    when (state) {
        OnceOffers.State.Hidden -> Unit
        is OnceOffers.State.Looking -> ConnectSheetText(tr(R.string.connecting_to, state.peer.name))
        is OnceOffers.State.Sending -> ConnectSheetText(tr(R.string.connecting_to, state.peer.name))
        is OnceOffers.State.Ask -> OnceAsk(state, onSend, onDismiss)
        is OnceOffers.State.Told -> {
            onceLines(state).forEach { ConnectSheetText(it) }
            PrismButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp).testTag(OnceTags.DONE)) {
                Text(tr(R.string.done))
            }
        }
    }
}

@Composable
private fun OnceAsk(ask: OnceOffers.State.Ask, onSend: (Boolean, Boolean, Boolean) -> Unit, onDismiss: () -> Unit) {
    var lastFm by rememberSaveable(ask.peer.id, "lastfm") { mutableStateOf(false) }
    var spotify by rememberSaveable(ask.peer.id, "spotify") { mutableStateOf(false) }
    var settings by rememberSaveable(ask.peer.id, "settings") { mutableStateOf(false) }
    ask.lastFm?.let { l ->
        val there = l.there
        SwitchRow(
            LAST_FM, lastFm && !l.already, enabled = !l.already, info = tr(R.string.once_lastfm_info),
            value = when {
                l.already -> tr(R.string.once_already)
                // Someone else is connected there: said before the yes.
                there != null -> tr(R.string.once_replaces, there)
                else -> l.user
            },
        ) { lastFm = it }
    }
    ask.spotify?.let { p ->
        SwitchRow(
            tr(R.string.spotify), spotify && !p.already, enabled = !p.already, info = tr(if (p.ownApp) R.string.once_spotify_info_app else R.string.once_spotify_info),
            value = if (p.already) tr(R.string.once_already) else null,
        ) { spotify = it }
    }
    if (ask.settings > 0) SwitchRow(tr(R.string.once_settings), settings, info = tr(R.string.once_settings_info)) { settings = it }
    if (!ask.useful) ConnectSheetText(tr(R.string.once_nothing))
    PrismButton(
        onClick = { onSend(lastFm, spotify, settings) }, enabled = lastFm || spotify || settings,
        modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp).testTag(OnceTags.SEND),
    ) { Text(tr(R.string.once_send)) }
    PrismTextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp).testTag(OnceTags.NOT_NOW)) {
        Text(tr(R.string.not_now))
    }
}

/** How it went, a line for each part sent. */
internal fun onceLines(told: OnceOffers.State.Told): List<String> {
    val name = told.peer.name
    when (told.sent.problem) {
        OnceSender.Can.Old -> return listOf(tr(R.string.once_old, name))
        null -> Unit
        else -> return listOf(tr(R.string.couldn_t_reach_is_prism_open, name))
    }
    fun part(service: String, r: OnceResult?, done: String) = r?.let { if (it == OnceResult.DONE) done else tr(R.string.once_not_done, service, name) }
    return listOfNotNull(
        part(LAST_FM, told.sent.lastFm, tr(R.string.once_done_lastfm, name)),
        part(tr(R.string.spotify), told.sent.spotify, tr(R.string.once_done_spotify, name)),
        told.sent.settings?.let { tr(R.string.once_done_settings, name, it) },
    )
}
