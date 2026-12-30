package com.prism.music.playback.together

import com.prism.music.data.model.Song
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.zip.CRC32

/** One song of a party by link: its YouTube id and how long it is, in whole seconds. */
data class PlannedSong(val id: String, val seconds: Int)

/** Where a party by link is at some moment. */
sealed interface PartyWhere {
    /** It starts in [inMs]. */
    data class Waiting(val inMs: Long) : PartyWhere
    /** Song [index] is at [positionMs], and has [leftMs] to go. */
    data class On(val index: Int, val positionMs: Long, val leftMs: Long) : PartyWhere
    data object Over : PartyWhere
}

/**
 * A listening party by link (1.9.1, #423): songs, and when the first of them starts ([startMs], UTC). There is nothing else
 * to it: no server and no connection. Everybody who has the link knows from the clock alone what is playing now ([where]).
 */
data class PartyPlan(val startMs: Long, val songs: List<PlannedSong>) {
    /** Where each song starts, from the party's start; and at the end, how long all of it is. */
    private val starts: LongArray = LongArray(songs.size + 1).also { for (i in songs.indices) it[i + 1] = it[i] + songs[i].seconds * 1000L }

    val lengthMs: Long get() = starts.last()
    val endMs: Long get() = startMs + lengthMs

    fun where(nowMs: Long): PartyWhere {
        val at = nowMs - startMs
        if (at < 0) return PartyWhere.Waiting(-at)
        if (at >= lengthMs) return PartyWhere.Over
        val found = starts.binarySearch(at)
        // (Between two starts: the one before.)
        val i = if (found >= 0) found else -found - 2
        return PartyWhere.On(i, at - starts[i], starts[i + 1] - at)
    }
}

/**
 * A party as a link: an ordinary YouTube Music link to its first song, with everything else after the #, which browsers
 * never send anywhere. Someone without Prism gets that song.
 *
 * What's after the # is base64url of: the version (1 byte), the start in seconds since 1970, UTC (5), how many songs (1), each
 * song's id (8: YouTube's ids are 64 bits) and length in seconds (2), and a CRC-32 of all that (4). No names, titles,
 * account or device. It comes from strangers: whatever isn't exactly that is no party ([read] is null).
 */
object PartyLink {
    const val MIN_SONGS = 2
    const val MAX_SONGS = 50
    /** The longest song that fits, a little over 18 hours. */
    const val MAX_SECONDS = 65_535
    private const val VERSION = 1
    private const val HEAD = 7
    private const val PER_SONG = 10
    private const val CHECK = 4
    private const val MARK = "prism-party"
    /** 1 December 2026: no link is older than Prism 1.9.1. */
    private const val FIRST_START_S = 1_796_083_200L
    /** One that starts later than this from now isn't anybody's party. */
    private const val MAX_AHEAD_MS = 366L * 24 * 3600 * 1000
    /** The most of a message that is looked through. */
    const val MAX_TEXT = 20_000

    /** Another way of writing the same song's id would be another song's: only YouTube's own way goes in. */
    private fun bits(id: String): Long? {
        if (id.length != 11) return null
        val b = runCatching { Base64.getUrlDecoder().decode(id) }.getOrNull()?.takeIf { it.size == 8 } ?: return null
        return ByteBuffer.wrap(b).long.takeIf { idOf(it) == id }
    }

    private fun idOf(bits: Long): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteBuffer.allocate(8).putLong(bits).array())

    /** Whether [song] can go in: from YouTube, with a length everyone's clock can count. (No files, feeds, stations or episodes.) */
    fun takes(song: Song): Boolean = !song.isLocal && !song.isRss && !song.isLive && !song.isEpisode && !song.isUpload &&
        !song.unavailable && song.durationSec in 1..MAX_SECONDS && bits(song.id) != null

    /** What of [songs] goes in a party, and how many don't ([leftOut]: can't be in one; [tooMany]: past the [MAX_SONGS]). */
    class Picked(val songs: List<Song>, val leftOut: Int, val tooMany: Int) {
        val enough: Boolean get() = songs.size >= MIN_SONGS
        fun plan(startMs: Long) = PartyPlan(startMs / 1000 * 1000, songs.map { PlannedSong(it.id, it.durationSec) })
    }

    fun pick(songs: List<Song>): Picked {
        val fine = songs.filter(::takes)
        return Picked(fine.take(MAX_SONGS), songs.size - fine.size, (fine.size - MAX_SONGS).coerceAtLeast(0))
    }

    /** What goes after the #; null for a plan that fits in none. */
    fun pack(plan: PartyPlan): String? {
        if (plan.songs.size !in MIN_SONGS..MAX_SONGS || plan.startMs % 1000 != 0L || plan.startMs < 0) return null
        val b = ByteBuffer.allocate(HEAD + PER_SONG * plan.songs.size + CHECK)
        val start = plan.startMs / 1000
        b.put(VERSION.toByte()).put((start shr 32).toByte()).putInt(start.toInt()).put(plan.songs.size.toByte())
        for (s in plan.songs) {
            if (s.seconds !in 1..MAX_SECONDS) return null
            b.putLong(bits(s.id) ?: return null).putShort(s.seconds.toShort())
        }
        b.putInt(checkOf(b.array(), b.position()))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b.array())
    }

    private fun checkOf(b: ByteArray, size: Int): Int = CRC32().apply { update(b, 0, size) }.value.toInt()

    /** The party in [packed], or null when that is anything else. [nowMs]: the time now, for a start that can be meant. */
    fun read(packed: String, nowMs: Long): PartyPlan? {
        if (packed.length > (HEAD + PER_SONG * MAX_SONGS + CHECK) * 4 / 3 + 2) return null
        val raw = runCatching { Base64.getUrlDecoder().decode(packed) }.getOrNull() ?: return null
        if (raw.size < HEAD + CHECK) return null
        val b = ByteBuffer.wrap(raw)
        if (b.get().toInt() != VERSION) return null
        val start = (b.get().toLong() and 0xff shl 32) or (b.getInt().toLong() and 0xffffffffL)
        val count = b.get().toInt() and 0xff
        if (count !in MIN_SONGS..MAX_SONGS || raw.size != HEAD + PER_SONG * count + CHECK) return null
        if (checkOf(raw, raw.size - CHECK) != ByteBuffer.wrap(raw, raw.size - CHECK, CHECK).int) return null
        val songs = List(count) { PlannedSong(idOf(b.getLong()), b.getShort().toInt() and 0xffff) }
        if (songs.any { it.seconds == 0 } || start < FIRST_START_S || start * 1000 - nowMs > MAX_AHEAD_MS) return null
        return PartyPlan(start * 1000, songs)
    }

    /** The link to send; null when [plan] fits in none. */
    fun of(plan: PartyPlan): String? = pack(plan)?.let { "https://music.youtube.com/watch?v=${plan.songs[0].id}#$MARK=$it" }

    /** (An app that passes a link on may write the # and the = its own way.) */
    private val inText = Regex("https?://(?:[A-Za-z0-9-]+\\.)*(?:youtube\\.com|youtu\\.be)/[^\\s#]*?(?:#|%23)$MARK(?:=|%3D)([A-Za-z0-9_-]*)", RegexOption.IGNORE_CASE)

    /** A link that says it is a party ([plan] null: it can't be read, as it was cut short, or made by a newer Prism). */
    class Found(val plan: PartyPlan?)

    /** The party link in [text], a link or a whole message; null when there's none. */
    fun findIn(text: String?, nowMs: Long): Found? =
        inText.find(text.orEmpty().take(MAX_TEXT))?.let { Found(read(it.groupValues[1], nowMs)) }

    /**
     * The next time a clock in [zone] shows [hour]:[minute], after [nowMs]. On the night the clocks change, a time that is
     * skipped is the one an hour on, and one that comes twice the first of the two still to come.
     */
    fun nextTime(nowMs: Long, hour: Int, minute: Int, zone: ZoneId): Long {
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        val at = LocalTime.of(hour, minute)
        return (0L..2L).asSequence().flatMap { d ->
            val t = LocalDateTime.of(today.plusDays(d), at)
            val z = t.atZone(zone)
            sequenceOf(z.withEarlierOffsetAtOverlap(), z.withLaterOffsetAtOverlap()).map { it.toInstant().toEpochMilli() }
        }.first { it > nowMs }
    }
}
