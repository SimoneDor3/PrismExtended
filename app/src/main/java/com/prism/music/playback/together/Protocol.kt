package com.prism.music.playback.together

import com.prism.music.data.model.Song
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.InputStream
import java.net.Socket

/**
 * What phones in a Listen Together session say to each other: one JSON message per line over a
 * plain TCP connection on the local network. There's no server; the host's phone is the session.
 */
@Serializable
sealed class Msg {
    /**
     * Guest → host, first thing: who's joining and the session's code. [version] stays [BASE] whatever the guest can do:
     * Prism 1.9.0 and older only let their own version in. What it can do is in [speaks]. [device] is made up anew each
     * time Prism starts, so a guest that comes back after a dropped connection takes its own place again.
     */
    @Serializable @SerialName("hello")
    data class Hello(val name: String, val code: String, val version: Int = BASE, val speaks: Int = BASE, val device: String = "") : Msg() {
        /** The version to speak with this guest; null when it's from a newer Prism that doesn't speak ours. */
        val common: Int? get() = if (version !in BASE..VERSION) null else maxOf(version, speaks).coerceAtMost(VERSION)
    }

    /** Host → guest: you're in. From version 2 on: in the party [party], as person [you]. */
    @Serializable @SerialName("welcome")
    data class Welcome(val hostName: String, val version: Int = BASE, val party: String = "", val you: Int = 0) : Msg()

    /** Host → guest: not let in (wrong code, or a newer Prism is needed). */
    @Serializable @SerialName("denied")
    data class Denied(val reason: String) : Msg()

    /**
     * Host → guests: what's playing. [songs] starts with the current song, then what plays next,
     * in order. [positionMs] was the playhead at [sentAt] (the host's clock).
     */
    @Serializable @SerialName("state")
    data class State(
        val songs: List<Song>,
        val positionMs: Long,
        val playing: Boolean,
        val buffering: Boolean = false,
        val sentAt: Long,
        val title: String = "",
        val guests: List<String> = emptyList(),
        val canControl: Boolean = false,
        /** Who added which of [songs], by the song's id (since 1.9.1). */
        val addedBy: Map<String, String> = emptyMap(),
    ) : Msg()

    /** Guest → host: what time is it for you? ([t0] is the guest's clock.) */
    @Serializable @SerialName("ping")
    data class Ping(val t0: Long) : Msg()

    /** Host → guest: the answer, in the host's clock. */
    @Serializable @SerialName("pong")
    data class Pong(val t0: Long, val hostTime: Long) : Msg()

    /** Guest → host: put this song in the queue ([next] = right after the current one). */
    @Serializable @SerialName("add")
    data class Add(val song: Song, val next: Boolean) : Msg()

    /** Host → everyone: someone added a song. */
    @Serializable @SerialName("added")
    data class Added(val song: Song, val by: String) : Msg()

    /** Guest → host, when the host lets guests control playback: "play", "pause", "next", "previous" or "seek". */
    @Serializable @SerialName("control")
    data class Control(val action: String, val positionMs: Long = 0) : Msg()

    // Version 2 (1.9.1): everyone in one room in step. Version 1 goes by State, Ping and Pong as it always has.

    /** Guest → host: what time is it in the party? ([t0] is the guest's monotonic clock, in ns.) */
    @Serializable @SerialName("ping2")
    data class Ping2(val t0: Long) : Msg()

    /** Host → guest: the question came at [t1] and the answer left at [t2], by the party clock. */
    @Serializable @SerialName("pong2")
    data class Pong2(val t0: Long, val t1: Long, val t2: Long) : Msg()

    /** Host → guests: where the music is ([PartyPlace]). Comes after the [State] that has the song in it. */
    @Serializable @SerialName("schedule")
    data class Schedule(val rev: Long, val song: String, val positionMs: Double, val at: Long, val playing: Boolean, val loading: Boolean = false, val lengthMs: Long = 0) : Msg() {
        constructor(p: PartyPlace) : this(p.rev, p.songId, p.positionMs, p.atNs, p.playing, p.loading, p.lengthMs)
        val place: PartyPlace get() = PartyPlace(rev, song, positionMs, at, playing, loading, lengthMs)
    }

    /** Guest → host: how it keeps up ([PartyStep] and [PartyNote], as they are on the wire). */
    @Serializable @SerialName("step")
    data class Step(val step: String, val note: String = "") : Msg()

    /** Host → guests: who is here and how each keeps up, the host first. */
    @Serializable @SerialName("people")
    data class People(val people: List<Person>) : Msg()

    @Serializable
    data class Person(val id: Int, val name: String, val step: String, val note: String = "")

    /** Either way: leaving (or, from the host, the session's over). */
    @Serializable @SerialName("bye")
    data class Bye(val reason: String = "") : Msg()

    companion object {
        const val VERSION = 2
        /** What Prism 1.9.0 and older speak, and what every Hello says first. */
        const val BASE = 1
    }
}

private val videoId = Regex("[A-Za-z0-9_-]{11}")
private val imageHosts = listOf(".googleusercontent.com", ".ggpht.com", ".ytimg.com")

/**
 * A song as another phone described it, made safe to play and show: a real YouTube id (or null),
 * pictures only from YouTube's own image servers, text and a length of a sensible size, and live only where it can be.
 */
fun Song.fromPeer(): Song? {
    if (!videoId.matches(id)) return null
    val thumb = thumbnail?.takeIf { t ->
        if (t.length > MAX_LINK) return@takeIf false
        val u = runCatching { java.net.URI(t) }.getOrNull()
        u?.scheme == "https" && u.host?.lowercase()?.let { h -> imageHosts.any { h.endsWith(it) } } == true
    }
    return copy(
        title = title.take(300),
        artists = artists.take(10).map { it.copy(name = it.name.take(200), id = it.id?.take(MAX_ID)) },
        album = album?.let { it.copy(title = it.title.take(300), id = it.id?.take(MAX_ID)) },
        durationSec = durationSec.coerceIn(0, MAX_SECONDS),
        thumbnail = thumb,
        // A live station has no length, and is neither an episode nor someone's upload.
        isLive = isLive && durationSec <= 0 && !isEpisode && !isUpload,
        podcastId = podcastId?.take(MAX_ID),
    )
}
private const val MAX_ID = 100
private const val MAX_LINK = 2_000
/** A week, as a handoff's queue allows (HandoffSnapshot.MAX_MS). */
private const val MAX_SECONDS = 7 * 24 * 3600

/** A guest's name as it introduced itself, made safe to show; empty when it said none. */
internal fun guestName(said: String): String = said.filterNot { it.isISOControl() }.trim().take(32).trim()

/**
 * A host's state as another device sent it, made safe to use and show. The first song is the one playing: when that one
 * can't play here (a file, a feed's episode), none are kept, or the next one would be taken for it.
 */
fun Msg.State.cleaned(): Msg.State {
    val safe = if (songs.firstOrNull()?.fromPeer() == null) emptyList() else songs.take(25).mapNotNull { it.fromPeer() }
    val ids = safe.mapTo(HashSet()) { it.id }
    return copy(
        songs = safe, guests = guests.take(50).map { it.take(32) }, title = title.take(200),
        addedBy = addedBy.entries.asSequence().filter { it.key in ids }.associate { it.key to it.value.take(32) },
    )
}

fun Msg.People.cleaned(): List<Msg.Person> = people.take(50).map { it.copy(name = it.name.take(32)) }

object Wire {
    val json = Json { classDiscriminator = "t"; ignoreUnknownKeys = true; encodeDefaults = true }

    fun encode(m: Msg): String = json.encodeToString(Msg.serializer(), m)

    /** Null for anything that isn't a message this version understands. */
    fun decode(line: String): Msg? = runCatching { json.decodeFromString(Msg.serializer(), line) }.getOrNull()

    /** The longest line read; anything longer is dropped (no one needs a megabyte of queue). */
    const val MAX_LINE = 512 * 1024
}

/**
 * Reads lines of at most [max] bytes (UTF-8). Returns null at the end of the stream. An over-long line is skipped
 * whole, or ends the reading ([endOnTooLong]: null, as at the end).
 */
internal class LineReader(private val input: InputStream, @Volatile var max: Int = Wire.MAX_LINE) {
    private val buf = java.io.ByteArrayOutputStream()
    @Volatile var endOnTooLong = false
    /** An over-long line was skipped; false ends the reading. */
    var onSkipped: () -> Boolean = { true }

    /** The next line; [beforeByte] is called before each byte is waited for (it may throw, to give up). */
    fun readLine(beforeByte: (() -> Unit)? = null): String? {
        buf.reset()
        var tooLong = false
        while (true) {
            beforeByte?.invoke()
            val b = input.read()
            if (b < 0) return if (buf.size() > 0 && !tooLong) buf.toString(Charsets.UTF_8.name()) else null
            if (b == '\n'.code) {
                if (tooLong) { tooLong = false; buf.reset(); if (!onSkipped()) return null; continue }
                return buf.toString(Charsets.UTF_8.name())
            }
            if (!tooLong) {
                buf.write(b)
                if (buf.size() > max) {
                    if (endOnTooLong) return null
                    tooLong = true; buf.reset()
                }
            }
        }
    }
}

/**
 * One connection between two phones: messages out with [send], in with [read]. [clock] is this device's monotonic clock, in ns.
 * A line now and then that isn't a message it knows is skipped (a newer Prism may have more to say); too many end the connection.
 */
class Link(private val socket: Socket, private val clock: () -> Long = System::nanoTime) : Closeable {
    private val strange = Bucket(STRANGE, STRANGE_PER_SECOND, clock)
    private val reader = LineReader(socket.getInputStream().buffered()).apply { onSkipped = { strange.take() } }
    private val writer = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)

    val remote: String get() = socket.inetAddress?.hostAddress ?: "?"

    /** When the message [read] gave last came in, by [clock]: before any time spent on reading it. */
    @Volatile var arrivedNs = 0L
        private set

    /** False if the connection has gone. Safe to call from any thread. */
    fun send(m: Msg): Boolean = send { m }

    /** The same, with [m] made the moment it goes out: after any message still being written (for one that says the time). */
    fun send(m: () -> Msg): Boolean = synchronized(writer) {
        runCatching { writer.write(Wire.encode(m())); writer.write("\n"); writer.flush() }.isSuccess
    }

    /** The next message, skipping a few lines it doesn't understand; null once the connection closes. Blocks. */
    fun read(): Msg? {
        while (true) {
            val line = runCatching { reader.readLine() }.getOrNull() ?: return null
            arrivedNs = clock()
            Wire.decode(line)?.let { return it }
            if (!strange.take()) { close(); return null }
        }
    }

    /**
     * The first message: whole, in one line of at most [FIRST_LINE] bytes, within [withinMs] however it trickles in; null
     * when it isn't. Blocks for no longer than that.
     */
    fun first(withinMs: Long): Msg? {
        val until = clock() + withinMs * 1_000_000
        val (max, ends) = reader.max to reader.endOnTooLong
        reader.max = FIRST_LINE
        reader.endOnTooLong = true
        val line = runCatching {
            reader.readLine {
                val left = (until - clock()) / 1_000_000
                if (left <= 0) throw java.net.SocketTimeoutException()
                socket.soTimeout = left.toInt()
            }
        }.getOrNull()
        arrivedNs = clock()
        runCatching { socket.soTimeout = 0 }
        reader.max = max
        reader.endOnTooLong = ends
        return line?.let(Wire::decode)
    }

    /** From here on no line longer than [max] bytes is taken: one ends the connection. */
    fun shortLines(max: Int) { reader.max = max; reader.endOnTooLong = true }

    override fun close() { runCatching { socket.close() } }

    private companion object {
        const val FIRST_LINE = 4 * 1024
        const val STRANGE = 30.0
        const val STRANGE_PER_SECOND = 0.5
    }
}

/**
 * The guest's estimate of the host's clock, NTP-style: each ping's round trip halves into the
 * offset; the sample with the shortest trip is trusted most (it had the least room for delay).
 */
class ClockSync {
    private var bestRtt = Long.MAX_VALUE
    private var bestAt = 0L
    /** Host clock minus guest clock, in ms. */
    @Volatile var offset = 0L
        private set
    @Volatile var samples = 0
        private set

    /** [t1] is the guest's clock when the pong arrived. */
    fun onPong(p: Msg.Pong, t1: Long) {
        val rtt = (t1 - p.t0).coerceAtLeast(0)
        // Old samples age out, so a changing network (or a drifting clock) is followed.
        val stale = t1 - bestAt > 60_000
        if (rtt <= bestRtt || stale) {
            bestRtt = rtt
            bestAt = t1
            offset = p.hostTime - (p.t0 + rtt / 2)
        }
        samples++
    }

    /** Where the host's playhead is now, by the guest's clock [now]. */
    fun hostPosition(s: Msg.State, now: Long): Long =
        if (s.playing && !s.buffering) s.positionMs + (now + offset - s.sentAt).coerceAtLeast(0) else s.positionMs
}
