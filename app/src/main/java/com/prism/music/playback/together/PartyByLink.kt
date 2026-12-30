package com.prism.music.playback.together

import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.CoroutineContext

/**
 * One time at a party by link, from "Join" to its end (phone and Windows): the songs' details, the wait for the start, and
 * this device's player kept where the clock says ([PlanGuest]). There is nobody else in it: nothing is sent anywhere.
 */
class PartyByLink(
    val plan: PartyPlan,
    scope: CoroutineScope,
    private val steer: CoroutineContext,
    /** The party's clock: the time, as well as this device knows it ([NetworkTime]). */
    private val wallMs: () -> Long,
    /** A clock nobody sets, in ns. */
    private val now: () -> Long,
    private val player: PartyPlayer,
    leads: PartyGuest.Leads,
    /** What YouTube says of these songs, those it knows; null when it didn't answer. */
    private val details: suspend (List<String>) -> List<Song>?,
    /** Prism was closed meanwhile: nothing starts by itself, "Catch up" brings it back. */
    left: Boolean,
    private val side: Side,
) {
    data class View(
        val plan: PartyPlan, val pace: PlanPace, val index: Int, val songs: List<Song>,
        /** The music here is the party's, and plays as a party's does. */
        val along: Boolean,
    )

    /** The app this is made from; called in [steer]. None of it is called once [leave] has returned. */
    interface Side {
        fun changed(v: View)
        /** The party's songs are about to take the queue's place. */
        fun loading()
        /** What is lined up is still what was last loaded here (the listener may have put on something else, from anywhere). */
        val holds: Boolean
        fun over()
    }

    private val life = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val guest = PlanGuest(plan, leads, left)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var songs = bare(plan)
    private var known = false
    @Volatile private var gone = false
    var view = View(plan, guest.pace, 0, songs, along = false)
        private set

    fun start() {
        life.launch { find() }
        life.launch(steer) { run() }
    }

    /** The songs' names and covers: tried a few times, as the party plays without them too. */
    private suspend fun find() {
        for (wait in longArrayOf(0, 5_000, 30_000, 120_000)) {
            delay(wait)
            val found = runCatching { details(plan.songs.map { it.id }.distinct()) }.getOrNull() ?: continue
            withContext(steer) { songs = named(plan, found); known = true; wake.trySend(Unit) }
            return
        }
    }

    /** Back to where everyone is. */
    fun catchUp() { life.launch(steer) { guest.catchUp(); wake.trySend(Unit) } }

    /** Someone is looking: a countdown is never late after the device slept. */
    fun touch() { wake.trySend(Unit) }

    fun leave() { gone = true; life.cancel() }

    private fun say(pace: PlanPace) {
        val along = when (pace) { PlanPace.WAITING, PlanPace.LEFT -> false; PlanPace.OVER -> view.along; else -> true }
        val v = View(plan, pace, guest.index, songs, along)
        if (v != view && !gone) { view = v; side.changed(v) }
    }

    private suspend fun run() {
        var stops = false
        var loaded = false
        var asked = 0L
        side.changed(view)
        while (life.isActive) {
            val wall = wallMs()
            if (guest.wants(wall)) {
                if (!player.ready) { say(PlanPace.LOADING); withTimeoutOrNull(READY_EVERY_MS) { wake.receive() }; continue }
                // The names come in a moment: without them a song shows up as a number for as long as it plays.
                if (!known) {
                    if (asked == 0L) asked = now()
                    if (now() - asked < NAMES_NS) { say(PlanPace.LOADING); withTimeoutOrNull(100) { wake.receive() }; continue }
                }
            }
            // A voice speaks over the music here and it plays on by itself after: nothing is asked of it meanwhile.
            if (player.held) { delay(500); continue }
            val r = player.read()
            if (loaded && !side.holds) { loaded = false; guest.away() }
            val act = guest.read(wall, now(), r, player.rough)
            if (guest.pace == PlanPace.OVER) {
                say(PlanPace.OVER)
                // (The last song may be a moment longer than the link says.)
                if (view.along && r.moving && r.songId == plan.songs.last().id && wall < plan.endMs + TAIL_MS) { delay(100); continue }
                if (!gone) side.over()
                return
            }
            say(guest.pace)
            if (gone) return
            val stop = view.along && !guest.goesOn
            if (stop != stops) { stops = stop; player.stopAtEnd(stop) }
            when (act) {
                is PartyGuest.Act.Load -> {
                    side.loading()
                    player.speed(1.0)
                    // (As they are, as for a session's guest: everyone hears the same.)
                    player.load(songs.drop(guest.index), act.positionMs, act.play)
                    loaded = true
                }
                is PartyGuest.Act.Go -> player.go(act.positionMs)
                is PartyGuest.Act.Next -> player.next(act.positionMs)
                is PartyGuest.Act.Hold -> player.hold(act.positionMs)
                else -> {}
            }
            withTimeoutOrNull(guest.nextMs(wall)) { wake.receive() }
        }
    }

    /** What outlasts Prism being closed: the party. (The queue the listener had is the saved one meanwhile.) */
    class Kept(private val dir: File) {
        private val party = File(dir, "party-link.txt")

        @Synchronized fun party(nowMs: Long): PartyPlan? = runCatching { party.readText() }.getOrNull()?.let { PartyLink.read(it, nowMs) }
        @Synchronized fun keep(plan: PartyPlan) { PartyLink.pack(plan)?.let(::write) }
        @Synchronized fun clear() { party.delete() }

        private fun write(text: String) {
            runCatching {
                dir.mkdirs()
                val t = File(dir, party.name + ".new")
                t.writeText(text)
                if (!t.renameTo(party)) { party.delete(); t.renameTo(party) }
            }
        }
    }

    companion object {
        private const val READY_EVERY_MS = 20L
        private const val NAMES_NS = 3_000_000_000L
        private const val TAIL_MS = 1_500L

        /** The songs while their names aren't known: "Song 3 of 12". */
        private fun bare(plan: PartyPlan) =
            plan.songs.mapIndexed { i, s -> Song(s.id, tr(R.string.party_link_song_of, i + 1, plan.songs.size), durationSec = s.seconds) }

        /** The party's songs in its order and at its lengths, with what is [found] about them. */
        fun named(plan: PartyPlan, found: List<Song>): List<Song> {
            val by = found.mapNotNull { it.fromPeer() }.associateBy { it.id }
            return bare(plan).map { s -> by[s.id]?.copy(durationSec = s.durationSec, isLive = false, isEpisode = false) ?: s }
        }
    }
}

/** How a party by link goes, in words; [startsIn]: how long until it starts, as the countdown says it. */
fun planWords(pace: PlanPace, startsIn: String): String = when (pace) {
    PlanPace.WAITING -> tr(R.string.party_link_starts_in, startsIn)
    PlanPace.LOADING -> tr(R.string.party_loading)
    PlanPace.TOGETHER -> tr(R.string.party_link_together)
    PlanPace.BEHIND -> tr(R.string.party_link_behind)
    PlanPace.LEFT -> tr(R.string.party_link_left)
    PlanPace.WONT_PLAY -> tr(R.string.party_wont_play)
    PlanPace.OVER -> tr(R.string.party_link_over)
}

/** "4:05", "1:04:05": [ms] to go, every second begun counting whole, so it is at 0:01 until the start. */
fun countdownWords(ms: Long): String {
    val s = (ms + 999) / 1000
    val h = s / 3600
    return if (h > 0) "%d:%02d:%02d".format(java.util.Locale.ROOT, h, s / 60 % 60, s % 60) else "%d:%02d".format(java.util.Locale.ROOT, s / 60, s % 60)
}

/** [ms] as a time of day in [zone], with the date when that isn't today. */
fun startWords(ms: Long, nowMs: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault(), locale: java.util.Locale = java.util.Locale.getDefault(), clock24: Boolean? = null): String {
    val at = java.time.Instant.ofEpochMilli(ms).atZone(zone)
    val sameDay = at.toLocalDate() == java.time.Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val short = java.time.format.FormatStyle.SHORT
    val time = when (clock24) {
        true -> java.time.format.DateTimeFormatter.ofPattern("HH:mm", locale)
        false -> java.time.format.DateTimeFormatter.ofPattern("h:mm a", locale)
        null -> java.time.format.DateTimeFormatter.ofLocalizedTime(short).withLocale(locale)
    }.format(at)
    return if (sameDay) time else java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM).withLocale(locale).format(at) + ", " + time
}
