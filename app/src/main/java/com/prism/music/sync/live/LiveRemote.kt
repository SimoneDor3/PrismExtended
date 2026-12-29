package com.prism.music.sync.live

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.StateFlow

/**
 * "Playing on your other device" (1.9.1, I379): what a device paired for sync plays, for the mini player and the full
 * player to draw in place of this device's own song, and its controls. Plain Kotlin, the same on the phone and on
 * Windows; [LiveLink] is the real one. Off (the `live_view` switch), hidden or with nobody there, [state] is
 * [LiveState.None] and nothing goes on the network.
 *
 * The functions act on the device [state] shows as they're called, may be called from any thread, and come back once it
 * has answered (or hasn't). Each runs to its end even when its caller goes away: a screen that closes as the music moves
 * over can't leave both devices playing.
 */
interface LiveRemote {
    val state: StateFlow<LiveState>

    suspend fun play(): LiveResult
    suspend fun pause(): LiveResult
    suspend fun next(): LiveResult
    suspend fun previous(): LiveResult
    /** While dragging it may be called as often as you like: only the last place asked is sent. */
    suspend fun seekTo(ms: Long): LiveResult
    /** Plays [song], the one at [index] of [LiveNow.coming] as it was shown ([LiveWhy.GONE] when it isn't coming any more). */
    suspend fun playComing(index: Int, song: LiveSong): LiveResult
    /** 0 to 100; as [seekTo], only the last one asked is sent. */
    suspend fun setVolume(level: Int): LiveResult
    /**
     * "Play here": its whole queue goes on here, from its place; it stops once the music really plays here. Done means it
     * plays here. Should the other device be lost just then, it may be playing there still: it's shown as [LiveState.Also]
     * if so.
     */
    suspend fun playHere(): LiveResult
}

/** What to show of the other device. */
sealed interface LiveState {
    val now: LiveNow?

    /** Nothing to show. */
    data object None : LiveState { override val now: LiveNow? get() = null }

    /**
     * Nothing plays here, and [now] plays over there: the players show it. Paused over there, it stays for
     * [LiveTimes.pausedMs] (so it can be played on), unless something plays here meanwhile.
     */
    data class Elsewhere(override val now: LiveNow) : LiveState

    /** This device plays, so its own song has the players; [now] plays over there too: one small line. */
    data class Also(override val now: LiveNow) : LiveState
}

/** The other device, as the pairing names it. [computer]: a Windows PC, else a phone. */
data class LiveDevice(val id: String, val name: String, val computer: Boolean)

/** What [device] plays. */
data class LiveNow(
    val device: LiveDevice,
    val song: LiveSong,
    val playing: Boolean,
    /** It's loading: [playing], but the clock stands still. */
    val buffering: Boolean,
    /** Where it is in the song, at any moment. */
    val clock: LiveClock,
    /** 0: not known (a live station). */
    val durationMs: Long,
    /** The next songs in the order they'll play there, at most [LiveWire.MOST_COMING]. */
    val coming: List<LiveSong>,
    /** 0 to 100 (the phone's media volume, Prism's own on Windows); null when it doesn't say. */
    val volume: Int?,
)

/** What a [LiveSong] is. */
enum class LiveKind {
    SONG, VIDEO, EPISODE, STATION,
    /** A music file on the other device: no id and no cover. */
    FILE,
}

/** A song over there. [id]: its YouTube id; null for what only that device has (a file, a feed's episode). */
data class LiveSong(val id: String?, val title: String, val artist: String, val cover: String? = null, val kind: LiveKind = LiveKind.SONG) {
    /**
     * For what draws a [Song] and for the lyrics lookup: by its id, or as a file by title and artist. To show only: a
     * file can't be played from it (its id, the same for the same title and artist, names no file here).
     */
    fun toSong(durationMs: Long = 0): Song = Song(
        id = id ?: (Song.LOCAL_PREFIX + "elsewhere-" + Integer.toHexString("$title|$artist".hashCode())),
        title = title,
        artists = if (artist.isBlank()) emptyList() else listOf(ArtistRef(artist)),
        durationSec = (durationMs / 1000).toInt(),
        thumbnail = cover,
        isVideo = kind == LiveKind.VIDEO,
        isLive = kind == LiveKind.STATION,
        isEpisode = kind == LiveKind.EPISODE,
    )
}

/**
 * A playhead that runs by itself: at [positionMs] when this device's own steady clock said [at], moving at [speed] (0:
 * standing still). Made from when the place was taken over there, without the two clocks having to agree ([LiveLag]).
 */
data class LiveClock(val positionMs: Long, val at: Long, val speed: Float, val durationMs: Long) {
    /** The place now ([time] on the clock [at] is from), never past the end. */
    fun position(time: Long = steady()): Long {
        val p = positionMs + ((time - at).coerceAtLeast(0) * speed.toDouble()).toLong()
        return if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
    }

    companion object {
        /** This device's steady clock, in ms: never set back or forward, as the wall clock is. */
        fun steady(): Long = System.nanoTime() / 1_000_000
    }
}

sealed interface LiveResult {
    data object Done : LiveResult
    /** [words]: the reason in the listener's language, when the player here gave one (Play here). */
    data class Failed(val why: LiveWhy, val words: String? = null) : LiveResult
}

enum class LiveWhy {
    /** [LiveRemote.state] shows no device. */
    NOTHING_SHOWN,
    /** It didn't answer (Play here: it goes on there, and stopped here). */
    NO_ANSWER,
    /** Its switch is off. */
    OFF,
    /** It can't: an older Prism, or its player said no. */
    REFUSED,
    /** What was asked about isn't there any more: the song left its queue, or nothing is playing. */
    GONE,
    /** A Play here is under way, here or there. */
    BUSY,
    /** Play here: the song is a file on that device. */
    STAYS,
    /** Play here: the music didn't start here, so it goes on there. */
    DIDNT_START,
}
