package com.prism.music.ui.screens

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.data.model.formatDuration
import com.prism.music.data.model.songCount
import com.prism.music.playback.together.PartyLink
import com.prism.music.playback.together.PartyPlan
import com.prism.music.playback.together.PartyWhere
import com.prism.music.playback.together.PlanPace
import com.prism.music.playback.together.TogetherState
import com.prism.music.playback.together.countdownWords
import com.prism.music.playback.together.planWords
import com.prism.music.playback.together.startWords
import com.prism.music.tr
import com.prism.music.ui.components.Artwork
import com.prism.music.ui.components.Eyebrow
import com.prism.music.ui.components.PrismButton
import com.prism.music.ui.components.PrismFilledTonalButton
import com.prism.music.ui.components.PrismOutlinedButton
import com.prism.music.ui.components.PrismSheet
import com.prism.music.ui.components.featureInk
import com.prism.music.ui.components.featurePane
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.PrismIcons
import kotlinx.coroutines.delay

/** When a party starts, as this phone writes times. */
@Composable
internal fun partyStart(ms: Long): String {
    val c = LocalContainer.current
    val context = LocalContext.current
    return startWords(ms, c.together.partyNow(), locale = context.resources.configuration.locales[0], clock24 = android.text.format.DateFormat.is24HourFormat(context))
}

/** Where [plan] is, looked at again every second while it shows. */
@Composable
private fun whereNow(plan: PartyPlan): PartyWhere {
    val c = LocalContainer.current
    val where by produceState(plan.where(c.together.partyNow()), plan) {
        while (true) {
            value = plan.where(c.together.partyNow())
            // (On the second, so a countdown never skips one.)
            delay((value as? PartyWhere.Waiting)?.inMs?.let { (it - 1) % 1000 + 1 } ?: 1_000)
        }
    }
    return where
}

private fun sizeWords(plan: PartyPlan) = songCount(plan.songs.size) + " · " + formatDuration((plan.lengthMs / 1000).toInt())

/**
 * What is sent: what it is and when it starts, by this phone's clock with its time zone (whoever gets it may be in
 * another), then the link. On its own a long link says nothing.
 */
internal fun partyMessage(context: Context, plan: PartyPlan, link: String, nowMs: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String {
    val locale = context.resources.configuration.locales[0]
    val time = startWords(plan.startMs, nowMs, zone, locale, android.text.format.DateFormat.is24HourFormat(context))
    val zoneName = java.time.format.DateTimeFormatter.ofPattern("z", locale).format(java.time.Instant.ofEpochMilli(plan.startMs).atZone(zone))
    return "${tr(R.string.app_name)}: ${tr(R.string.party_link_title)}\n${tr(R.string.party_link_starts_at, "$time $zoneName")}\n$link"
}

/** Sends [plan]'s link with the phone's own share sheet. */
private fun sendLink(context: Context, plan: PartyPlan, nowMs: Long) {
    val link = PartyLink.of(plan) ?: return
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, partyMessage(context, plan, link, nowMs))
    context.startActivity(Intent.createChooser(send, tr(R.string.party_link_send)))
}

/** The sheets of a party by link, over whatever is open: making one ([com.prism.music.playback.together.Together.making]) and answering one that was opened. */
@Composable
internal fun PartyLinkSheets(onJoined: () -> Unit) {
    val c = LocalContainer.current
    val making by c.together.making.collectAsState()
    val opened by c.together.opened.collectAsState()
    making?.let { songs -> PrismSheet({ c.together.making.value = null }) { close -> PartySheet { MakeParty(songs, close) } } }
    // (One at a time: what was made is answered once its sheet is gone.)
    if (making == null) opened?.let { o ->
        androidx.compose.runtime.key(o) {
            PrismSheet({ if (c.together.opened.value === o) c.together.opened.value = null }) { close -> PartySheet { AnswerParty(o.plan, close, onJoined) } }
        }
    }
}

@Composable
internal fun PartySheet(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp), content = content,
)

@Composable
private fun Title(text: String) = Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)

@Composable
private fun Line(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** When it starts: minutes from now, or a time of day. */
internal sealed interface PartyStart {
    data class In(val minutes: Int) : PartyStart
    data class At(val hour: Int, val minute: Int) : PartyStart
}

/** Party by link: what goes in it, and when it starts. */
@Composable
internal fun ColumnScope.MakeParty(songs: List<Song>, close: (then: () -> Unit) -> Unit) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val picked = remember(songs) { PartyLink.pick(songs) }
    var start by remember { mutableStateOf<PartyStart>(PartyStart.In(5)) }
    var details by remember { mutableStateOf(false) }
    val dark = com.prism.music.ui.theme.LocalIsDark.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Title(tr(R.string.party_link_title))
        InfoMark(details, tr(R.string.party_link_title)) { details = !details }
    }
    InfoText(details, tr(R.string.party_link_info))
    if (!picked.enough) {
        Line(tr(R.string.party_link_too_few))
        return
    }
    val zone = java.time.ZoneId.systemDefault()
    fun startMs(s: PartyStart, now: Long = c.together.partyNow()) = when (s) {
        is PartyStart.In -> now + s.minutes * 60_000L
        is PartyStart.At -> PartyLink.nextTime(now, s.hour, s.minute, zone)
    }
    val first = picked.songs.first()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Artwork(first.thumbnail, Modifier.size(56.dp), LocalUi.current.smallArt, size = 160)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(first.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Line(sizeWords(remember(picked) { picked.plan(0) }))
        }
    }
    if (picked.leftOut > 0) Line(tr(R.string.party_link_left_out, picked.leftOut))
    if (picked.tooMany > 0) Line(tr(R.string.party_link_too_many, PartyLink.MAX_SONGS))
    Text(tr(R.string.party_link_starts), style = MaterialTheme.typography.titleSmall)
    val at = start as? PartyStart.At
    val options = listOf(PartyStart.In(0), PartyStart.In(5), PartyStart.In(15), PartyStart.In(30), at ?: PartyStart.At(-1, 0))
    val chosen = at?.let { partyStart(startMs(it)) }
    com.prism.music.ui.components.ChoiceFlow(options, { it == start }, { o ->
        when {
            o is PartyStart.In && o.minutes == 0 -> tr(R.string.party_link_now)
            o is PartyStart.In -> tr(R.string.party_link_in_minutes, o.minutes)
            else -> chosen ?: tr(R.string.party_link_pick_time)
        }
    }) { o ->
        if (o is PartyStart.In) start = o
        else {
            val t = java.time.Instant.ofEpochMilli(startMs(start)).atZone(zone)
            com.prism.music.ui.components.pickTimeOfDay(context, dark, t.hour, t.minute) { h, m -> start = PartyStart.At(h, m) }
        }
    }
    PrismButton(onClick = {
        // (Counted from the moment it is sent, not from when this was opened.)
        val plan = picked.plan(startMs(start))
        close {
            sendLink(context, plan, c.together.partyNow())
            // Whoever sends it is asked to join as everyone else is.
            c.together.opened.value = PartyLink.Found(plan)
        }
    }, Modifier.fillMaxWidth()) {
        Icon(PrismIcons.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(tr(R.string.party_link_send))
    }
}

/** A party link that was opened: what it is, and "Join". Nothing plays before that. */
@Composable
internal fun ColumnScope.AnswerParty(plan: PartyPlan?, close: (then: () -> Unit) -> Unit, onJoined: () -> Unit) {
    val c = LocalContainer.current
    val state by c.together.state.collectAsState()
    Title(tr(R.string.party_link_title))
    if (plan == null) {
        Line(tr(R.string.party_link_bad))
        return
    }
    Line(sizeWords(plan))
    val where = whereNow(plan)
    val there = (state as? TogetherState.ByLink)?.plan == plan
    when (where) {
        is PartyWhere.Waiting -> {
            Text(tr(R.string.party_link_starts_at, partyStart(plan.startMs)), style = MaterialTheme.typography.titleMedium)
            Line(tr(R.string.party_link_starts_in, countdownWords(where.inMs)))
            Line(tr(R.string.party_link_waits))
        }
        is PartyWhere.On -> Text(tr(R.string.party_link_is_on) + " · " + tr(R.string.party_link_song_of, where.index + 1, plan.songs.size), style = MaterialTheme.typography.titleMedium)
        PartyWhere.Over -> {
            Text(tr(R.string.party_link_over), style = MaterialTheme.typography.titleMedium)
            PrismButton(onClick = { close { c.together.playSongsOf(plan) } }, Modifier.fillMaxWidth()) { Text(tr(R.string.party_link_play_songs)) }
            return
        }
    }
    val elsewhere = state != TogetherState.Idle && !there
    if (elsewhere) Line(tr(R.string.party_link_switch))
    if (!there) Line(tr(R.string.party_link_queue_back))
    PrismButton(onClick = { close { if (!there) c.together.joinByLink(plan); onJoined() } }, Modifier.fillMaxWidth()) {
        Text(if (there) tr(R.string.open_listen_together) else if (elsewhere) tr(R.string.party_link_leave_and_join) else tr(R.string.join_2))
    }
}

/** The Listen together page while at a party by link: the countdown or the song, "Catch up", and "Leave". */
@Composable
internal fun ByLinkView(s: TogetherState.ByLink, now: @Composable (Song?, String) -> Unit, next: @Composable (List<Song>) -> Unit) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val ink = featureInk()
    val where = whereNow(s.plan)
    // (After the phone slept, the party is looked at as soon as its page is.)
    LaunchedEffect(Unit) { c.together.lookAtParty() }
    val waiting = where as? PartyWhere.Waiting
    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Column(
            Modifier.fillMaxWidth().featurePane(LocalUi.current.card).padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Eyebrow(tr(R.string.party_link_title), color = ink.copy(alpha = 0.8f))
            if (waiting != null) {
                Text(countdownWords(waiting.inMs), color = ink, style = MaterialTheme.typography.displayMedium.copy(fontWeight = FontWeight.Light))
                Text(tr(R.string.party_link_starts_at, partyStart(s.plan.startMs)), color = ink, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                Text(tr(R.string.party_link_waits), color = ink.copy(alpha = 0.85f), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
            } else {
                Text(tr(R.string.party_link_song_of, s.index + 1, s.plan.songs.size), color = ink, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                Text(planWords(s.pace, ""), color = ink, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            }
        }
        if (s.pace == PlanPace.LEFT || s.pace == PlanPace.BEHIND) PrismButton(onClick = { c.together.catchUp() }, Modifier.fillMaxWidth()) {
            Icon(PrismIcons.Sync, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(tr(R.string.party_link_catch_up))
        }
        if (waiting == null) now(s.songs.getOrNull(s.index), tr(R.string.everyone_in_the_session_hears_this))
        val coming = s.songs.drop(if (waiting == null) s.index + 1 else 0)
        if (coming.isNotEmpty()) next(coming)
        PrismFilledTonalButton(onClick = { sendLink(context, s.plan, c.together.partyNow()) }, Modifier.fillMaxWidth()) {
            Icon(PrismIcons.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(tr(R.string.party_link_send))
        }
        PrismOutlinedButton(onClick = { c.together.leave() }, Modifier.fillMaxWidth()) { Text(tr(R.string.leave)) }
    }
}
