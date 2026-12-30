package com.prism.music.sync.live

import com.prism.music.connect.HandoffSnapshot
import com.prism.music.connect.RemoteKey
import com.prism.music.data.model.Song
import com.prism.music.playback.together.fromPeer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What two devices say for the live view, as JSON inside a session of the sync link (sealed, between paired devices, after
 * the session's account check; its frames start with [com.prism.music.sync.link.SyncRounds.LIVE]). The caller asks
 * ([Ask]), the other side answers ([Say]). Everything that comes in is checked here: what can't be from a Prism ends the
 * session it came on ([LiveBadMessage]).
 */
object LiveWire {
    /** Answered as soon as [Say.seq] isn't [Ask.since], else after [LiveTimes.holdMs]. */
    const val WATCH = "watch"
    /** A button: [Ask.key], with [Ask.value] or [Ask.song]. Under one [Ask.id] it's done once, however often it's asked. */
    const val DO = "do"
    /** Play here: what you play ([Say.snapshot]); go on playing for now. */
    const val TAKE = "take"
    /** It plays here now ([Ask.id]: the [TAKE]'s): stop. Done once, as [DO]. */
    const val TAKEN = "taken"
    /** It plays here (again), to a device whose watch ended with [Say.idle]: watch on. [GONE]: nobody's looking there now. */
    const val HERE = "here"

    // DO's keys beside the remote's own ([KEYS]).
    const val VOLUME = "VOLUME"
    const val PICK = "PICK"
    /** The remote's keys that mean the same when they come late or twice (no toggle, no "louder"). */
    val KEYS: Map<String, RemoteKey> =
        listOf(RemoteKey.PLAY, RemoteKey.PAUSE, RemoteKey.NEXT, RemoteKey.PREVIOUS, RemoteKey.SEEK_TO).associateBy { it.name }

    // [Say.no]: why not.
    const val OFF = "off"
    const val UNKNOWN = "unknown"
    const val GONE = "gone"
    const val BUSY = "busy"
    const val STAYS = "stays"
    const val FAILED = "failed"

    @Serializable
    data class Ask(
        val op: String, val since: Long = 0, val id: String = "", val key: String = "",
        /** A place (ms) or a volume (0 to 100); for [PICK], the song's place among the coming ones. */
        val value: Long = 0,
        val song: SongOut? = null,
    )

    /**
     * [now]: null when nothing is loaded. [no]: a refusal, then nothing else counts. [idle]: nothing plays and nobody's
     * looking here, so there's nothing to watch: this side says when there is ([HERE], or a watch of its own).
     */
    @Serializable
    data class Say(val seq: Long = 0, val now: NowOut? = null, val no: String? = null, val snapshot: HandoffSnapshot? = null, val idle: Boolean = false)

    @Serializable
    data class SongOut(val id: String? = null, val title: String = "", val artist: String = "", val cover: String? = null, val kind: String = LiveKind.SONG.name)

    /** [positionMs] was the place when the sender's own steady clock said [at] (from a start of its own: no time of day). */
    @Serializable
    data class NowOut(
        val song: SongOut, val playing: Boolean, val buffering: Boolean = false,
        val positionMs: Long = 0, val at: Long = 0, val speed: Float = 1f, val durationMs: Long = 0,
        val volume: Int = -1, val coming: List<SongOut> = emptyList(),
    )

    const val MOST_COMING = 20
    private const val MOST_TITLE = 300
    private const val MOST_ARTIST = 200
    private const val MOST_COVER = HandoffSnapshot.MAX_COVER
    const val MOST_MS = HandoffSnapshot.MAX_MS
    /** A request, and an answer without a queue. */
    const val MOST_ASK = 8 * 1024
    const val MOST_SAY = 256 * 1024
    /** A whole queue (2,000 songs), as the handoff's longest line. */
    const val MOST_SNAPSHOT = 4 * 1024 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(a: Ask): ByteArray = json.encodeToString(Ask.serializer(), a).toByteArray()
    fun encode(s: Say): ByteArray = json.encodeToString(Say.serializer(), s).toByteArray()

    fun ask(b: ByteArray): Ask {
        if (b.size > MOST_ASK) bad("a request of ${b.size} bytes")
        val a = runCatching { json.decodeFromString(Ask.serializer(), b.decodeToString()) }.getOrNull() ?: bad("not a request")
        if (a.op in listOf(DO, TAKE, TAKEN) && (a.id.length !in 8..40 || !a.id.all { it in '0'..'9' || it in 'a'..'f' })) bad("a request's id")
        when (a.key) {
            VOLUME -> if (a.value !in 0..100) bad("a volume")
            RemoteKey.SEEK_TO.name -> if (a.value !in 0..MOST_MS) bad("a place")
        }
        return a.copy(song = a.song?.let(::song))
    }

    /** An answer, checked. [queue]: one to [TAKE], the only one that may carry a queue. */
    fun say(b: ByteArray, queue: Boolean = false): Say {
        if (b.size > if (queue) MOST_SNAPSHOT else MOST_SAY) bad("an answer of ${b.size} bytes")
        val s = runCatching { json.decodeFromString(Say.serializer(), b.decodeToString()) }.getOrNull() ?: bad("not an answer")
        if (s.seq < 0) bad("a count")
        if (s.idle && s.now?.playing == true) bad("idle, and playing")
        return s.copy(now = s.now?.let(::now), snapshot = s.snapshot?.takeIf { queue }?.also(::queue))
    }

    /** Before anything is done with a queue: its sizes and places. Its songs are then made safe by [HandoffSnapshot.cleaned]. */
    private fun queue(q: HandoffSnapshot) {
        if (q.songs.size > HandoffSnapshot.MAX_SONGS || q.order.size > q.songs.size) bad("a queue of ${q.songs.size} songs")
        if (q.index !in q.songs.indices || q.positionMs !in 0..MOST_MS) bad("a place in a queue")
    }

    private fun now(n: NowOut): NowOut {
        if (n.positionMs !in 0..MOST_MS || n.durationMs !in 0..MOST_MS || n.at !in 0..(1L shl 52)) bad("a time")
        if (!(n.speed in 0.1f..10f)) bad("a speed")
        if (n.volume !in -1..100 || n.coming.size > MOST_COMING) bad("a number")
        return n.copy(song = song(n.song), coming = n.coming.map(::song))
    }

    /** A real YouTube id or none, a cover only from the hosts Prism loads covers from ([fromPeer]), text of a sensible length. */
    private fun song(s: SongOut): SongOut {
        val kind = LiveKind.entries.firstOrNull { it.name == s.kind } ?: LiveKind.SONG
        val title = text(s.title, MOST_TITLE)
        val artist = text(s.artist, MOST_ARTIST)
        val id = s.id ?: return SongOut(null, title, artist, null, kind.name)
        val cover = s.cover?.takeIf { it.length <= MOST_COVER }
        val known = Song(id, title, thumbnail = cover).fromPeer() ?: bad("a song's id")
        return SongOut(id, title, artist, known.thumbnail, kind.name)
    }

    private fun text(s: String, most: Int): String {
        val clean = if (s.any { it.isISOControl() }) s.filterNot { it.isISOControl() } else s
        // Never half of a pair (an emoji cut in two).
        return if (clean.length <= most) clean else clean.take(if (clean[most - 1].isHighSurrogate()) most - 1 else most)
    }

    /** [s] as it may leave this device: what isn't YouTube's (a file, a feed's episode) goes by title and artist alone. */
    fun out(s: Song): SongOut {
        val kind = when {
            s.isLocal -> LiveKind.FILE
            s.isLive -> LiveKind.STATION
            s.isEpisode -> LiveKind.EPISODE
            s.isVideo -> LiveKind.VIDEO
            else -> LiveKind.SONG
        }
        val known = s.copy(thumbnail = s.thumbnail?.takeIf { it.length <= MOST_COVER }).fromPeer()
        return SongOut(known?.id, text(s.title, MOST_TITLE), text(s.artists.joinToString(", ") { it.name }, MOST_ARTIST), known?.thumbnail, kind.name)
    }

    /** What plays here ([LiveLocal.now]) as it's told, taken when this device's clock said [at]. */
    fun out(n: LiveLocal.Now, at: Long): NowOut = NowOut(
        song = out(n.song), playing = n.playing, buffering = n.buffering,
        positionMs = n.positionMs.coerceIn(0, MOST_MS), at = at, speed = n.speed.takeIf { it in 0.1f..10f } ?: 1f,
        durationMs = n.durationMs.coerceIn(0, MOST_MS), volume = n.volume?.coerceIn(0, 100) ?: -1,
        coming = n.coming.take(MOST_COMING).map(::out),
    )

    fun shown(s: SongOut): LiveSong = LiveSong(s.id, s.title, s.artist, s.cover, LiveKind.valueOf(s.kind))
    fun out(s: LiveSong): SongOut = SongOut(s.id, s.title, s.artist, kind = s.kind.name)

    /** The same song, as far as either side can tell. */
    fun same(a: SongOut, b: SongOut): Boolean = if (a.id != null || b.id != null) a.id == b.id else a.title == b.title && a.artist == b.artist

    /**
     * Whether [b] is news to someone told [a]: anything but the time passing, so also a place that isn't where the clock
     * would have it (a seek, a stall).
     */
    fun moved(a: NowOut?, b: NowOut?): Boolean {
        if (a == null || b == null) return a !== b
        if (a.copy(positionMs = 0, at = 0) != b.copy(positionMs = 0, at = 0)) return true
        val due = LiveClock(a.positionMs, a.at, if (a.playing && !a.buffering) a.speed else 0f, a.durationMs).position(b.at)
        return kotlin.math.abs(b.positionMs - due) > JUMP_MS
    }

    /** A place this far from where the clock has it is a seek or a stall. */
    const val JUMP_MS = 1_000L

    private fun bad(what: String): Nothing = throw LiveBadMessage(what)
}

/** A message no Prism sends: the session it came on ends. ([message] says what was wrong, never what was sent.) */
class LiveBadMessage(message: String) : Exception("live view: $message")

/**
 * When something happened over there, on this device's clock, from answers that each say when they were made on the other
 * one's: the two clocks' difference is taken from the quickest of the last few answers, so neither a wrong clock nor one
 * slow answer moves the playhead. One per session.
 */
class LiveLag {
    private val lags = ArrayDeque<Long>()

    /** [there]: the other side's clock when it answered; [got]: this one's when the answer came. */
    fun here(there: Long, got: Long): Long {
        lags.addLast(got - there)
        if (lags.size > 8) lags.removeFirst()
        return there + lags.min()
    }
}
