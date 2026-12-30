package desktop.ui.connect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.data.model.formatDuration
import com.prism.music.data.model.songCount
import com.prism.music.playback.together.PartyLink
import com.prism.music.playback.together.PartyPlan
import com.prism.music.playback.together.PartyWhere
import com.prism.music.playback.together.PlanPace
import com.prism.music.playback.together.countdownWords
import com.prism.music.playback.together.planWords
import com.prism.music.playback.together.startWords
import com.prism.music.tr
import com.prism.music.ui.components.ChoiceFlow
import com.prism.music.ui.screens.settings.LinkRow
import desktop.connect.DesktopTogether
import desktop.connect.TogetherState
import desktop.ui.settings.StateLine
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.delay

/** What was playing next, as a party's songs: the one playing first. */
internal fun lineUpOf(s: desktop.player.PlayerState): List<Song> = listOfNotNull(s.current) + s.coming.mapNotNull { s.queue.getOrNull(it) }

private fun sizeWords(plan: PartyPlan) = songCount(plan.songs.size) + " · " + formatDuration((plan.lengthMs / 1000).toInt())

private fun startsAt(plan: PartyPlan, together: DesktopTogether) =
    tr(R.string.party_link_starts_at, startWords(plan.startMs, together.partyNow(), locale = com.prism.music.Strings.activeLocale()))

/** Where [plan] is, looked at again every second while it shows. */
@Composable
private fun whereNow(plan: PartyPlan, together: DesktopTogether): PartyWhere {
    val where by produceState(plan.where(together.partyNow()), plan) {
        while (true) {
            value = plan.where(together.partyNow())
            // (On the second, so a countdown never skips one.)
            delay((value as? PartyWhere.Waiting)?.inMs?.let { (it - 1) % 1000 + 1 } ?: 1_000)
        }
    }
    return where
}

/**
 * A party by link's questions, over any screen (1.9.1, #423): making a link ([DesktopTogether.making]), and answering one
 * that was pasted or opened ([DesktopTogether.opened]). Nothing plays before "Join". [copy] puts a link on the clipboard.
 */
@Composable
internal fun PartyLinkDialogs(together: DesktopTogether, background: (() -> Unit) -> Unit, copy: (String) -> Unit) {
    val making by together.making.collectAsState()
    val opened by together.opened.collectAsState()
    making?.let { songs -> MakeParty(together, songs, copy) { together.making.value = null } }
    if (making == null) opened?.let { o -> androidx.compose.runtime.key(o) { AnswerParty(together, o.plan, background) { together.opened.value = null } } }
}

@Composable
private fun Words(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MakeParty(together: DesktopTogether, songs: List<Song>, copy: (String) -> Unit, done: () -> Unit) {
    val picked = remember(songs) { PartyLink.pick(songs) }
    val zone = ZoneId.systemDefault()
    /** Minutes from now; -1: the time picked. */
    var minutes by remember { mutableStateOf(5) }
    val soon = remember { Instant.ofEpochMilli(together.partyNow() + 60 * 60_000L).atZone(zone) }
    val clock = rememberTimePickerState(soon.hour, 0, is24Hour = hours24(com.prism.music.Strings.activeLocale()))
    AlertDialog(
        onDismissRequest = done,
        title = { Text(tr(R.string.party_link_title)) },
        text = {
            Words {
                if (!picked.enough) { Text(tr(R.string.party_link_too_few)); return@Words }
                Text(picked.songs.first().title, style = MaterialTheme.typography.titleMedium, maxLines = 2)
                Text(sizeWords(remember(picked) { picked.plan(0) }))
                if (picked.leftOut > 0) Text(tr(R.string.party_link_left_out, picked.leftOut))
                if (picked.tooMany > 0) Text(tr(R.string.party_link_too_many, PartyLink.MAX_SONGS))
                Text(tr(R.string.party_link_starts), style = MaterialTheme.typography.titleSmall)
                ChoiceFlow(listOf(0, 5, 15, 30, -1), { it == minutes }, { m ->
                    when (m) { 0 -> tr(R.string.party_link_now); -1 -> tr(R.string.party_link_pick_time); else -> tr(R.string.party_link_in_minutes, m) }
                }) { minutes = it }
                if (minutes < 0) TimeInput(clock)
            }
        },
        confirmButton = {
            if (picked.enough) TextButton({
                // (Counted from the moment it is copied, not from when this was opened.)
                val now = together.partyNow()
                val plan = picked.plan(if (minutes >= 0) now + minutes * 60_000L else PartyLink.nextTime(now, clock.hour, clock.minute, zone))
                PartyLink.of(plan)?.let { link ->
                    copy(link)
                    together.say(tr(R.string.d_party_copied))
                    // Whoever sends it is asked to join as everyone else is.
                    together.opened.value = PartyLink.Found(plan)
                }
                done()
            }) { Text(tr(R.string.copy_link)) }
        },
        dismissButton = { TextButton(done) { Text(tr(R.string.cancel)) } },
    )
}

/** Whether [locale] writes the time with 24 hours. */
internal fun hours24(locale: java.util.Locale): Boolean =
    (java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT, locale) as? java.text.SimpleDateFormat)?.toPattern()?.contains('H') ?: true

@Composable
private fun AnswerParty(together: DesktopTogether, plan: PartyPlan?, background: (() -> Unit) -> Unit, done: () -> Unit) {
    val state by together.state.collectAsState()
    val where = plan?.let { whereNow(it, together) }
    val there = plan != null && (state as? TogetherState.ByLink)?.plan == plan
    val elsewhere = state != TogetherState.Idle && !there
    AlertDialog(
        onDismissRequest = done,
        title = { Text(tr(R.string.party_link_title)) },
        text = {
            Words {
                if (plan == null) { Text(tr(R.string.party_link_bad)); return@Words }
                Text(sizeWords(plan))
                when (where) {
                    is PartyWhere.Waiting -> {
                        Text(startsAt(plan, together), style = MaterialTheme.typography.titleMedium)
                        Text(tr(R.string.party_link_starts_in, countdownWords(where.inMs)))
                        Text(tr(R.string.d_party_waits))
                    }
                    is PartyWhere.On -> Text(tr(R.string.party_link_is_on) + " · " + tr(R.string.party_link_song_of, where.index + 1, plan.songs.size), style = MaterialTheme.typography.titleMedium)
                    else -> { Text(tr(R.string.party_link_over), style = MaterialTheme.typography.titleMedium); return@Words }
                }
                if (elsewhere) Text(tr(R.string.party_link_switch))
                if (!there) Text(tr(R.string.party_link_queue_back))
            }
        },
        confirmButton = {
            when {
                plan == null || there && where != PartyWhere.Over -> TextButton(done) { Text(tr(R.string.close)) }
                where == PartyWhere.Over -> TextButton({ together.playSongsOf(plan); done() }) { Text(tr(R.string.party_link_play_songs)) }
                else -> TextButton({ background { together.joinByLink(plan) }; done() }) { Text(if (elsewhere) tr(R.string.party_link_leave_and_join) else tr(R.string.join_2)) }
            }
        },
        dismissButton = { if (plan != null && !(there && where != PartyWhere.Over)) TextButton(done) { Text(tr(R.string.cancel)) } },
    )
}

/** "Party by link" on the page, outside any session: make one of the queue, or paste one a friend sent. */
@Composable
internal fun PartyLinkRows(together: DesktopTogether, lineUp: () -> List<Song>) {
    var pasting by remember { mutableStateOf(false) }
    LinkRow(tr(R.string.party_link_title), info = tr(R.string.party_link_about) + "\n" + tr(R.string.party_link_info), action = true) {
        together.making.value = lineUp()
    }
    LinkRow(tr(R.string.d_party_paste), action = true) { pasting = true }
    if (pasting) PasteParty(together) { pasting = false }
}

@Composable
private fun PasteParty(together: DesktopTogether, done: () -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = done,
        title = { Text(tr(R.string.d_party_paste)) },
        text = { OutlinedTextField(text, { text = it.take(PartyLink.MAX_TEXT) }, label = { Text(tr(R.string.party_link_title)) }, singleLine = true) },
        confirmButton = {
            TextButton({
                together.open(text)
                done()
            }, enabled = text.isNotBlank()) { Text(tr(R.string.open)) }
        },
        dismissButton = { TextButton(done) { Text(tr(R.string.cancel)) } },
    )
}

/** The page at a party by link: the countdown or the song, "Catch up", the link again, and "Leave". */
@Composable
internal fun ByLinkRows(together: DesktopTogether, s: TogetherState.ByLink, background: (() -> Unit) -> Unit, copy: (String) -> Unit) {
    // (After the computer slept, the party is looked at as soon as its page is.)
    LaunchedEffect(Unit) { together.lookAtParty() }
    val waiting = whereNow(s.plan, together) as? PartyWhere.Waiting
    if (waiting != null) {
        LinkRow(tr(R.string.party_link_starts_in, countdownWords(waiting.inMs)), value = startsAt(s.plan, together), action = true) {}
        StateLine(tr(R.string.d_party_waits))
    } else {
        LinkRow(tr(R.string.party_link_song_of, s.index + 1, s.plan.songs.size), value = s.songs.getOrNull(s.index)?.let { listOf(it.title, it.artistText).filter(String::isNotBlank).joinToString(" · ") }, action = true) {}
        StateLine(planWords(s.pace, ""))
        if (s.pace == PlanPace.LEFT || s.pace == PlanPace.BEHIND) LinkRow(tr(R.string.party_link_catch_up), action = true) { together.catchUp() }
    }
    LinkRow(tr(R.string.copy_link), action = true) { PartyLink.of(s.plan)?.let { copy(it); together.say(tr(R.string.d_party_copied)) } }
    LinkRow(tr(R.string.leave), action = true) { background { together.leave() } }
}
