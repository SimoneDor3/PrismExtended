package desktop.player

import com.prism.music.data.model.Song
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map

/**
 * What the desktop's screens see of the player: the queue, the song playing and the transport. The screens only ever
 * talk to this; the engine behind it (decoders, output, gapless, later two decks for Mix) is free to change.
 * Everything here is safe to call from the UI thread; nothing blocks.
 */
interface PlayerController {
    val state: StateFlow<PlayerState>

    /** Replaces the queue with [songs] and starts [startIndex] (at [startMs]). */
    fun playQueue(songs: List<Song>, startIndex: Int = 0, startMs: Long = 0)
    /**
     * A list played from a page (its Play button, or a song in it when it plays the list): [source] says which list, for
     * the Playback settings that ask (Keep shuffle on, Played songs, Albums as they are); [shuffle]: its own Shuffle.
     */
    fun playList(songs: List<Song>, startIndex: Int = 0, source: QueueSource = QueueSource.NONE, shuffle: Boolean = false) =
        playQueue(songs, startIndex)
    /** A song clicked in a list (Settings → Playback, "Clicking a song": plays the list from it, or just it, keeping the queue). */
    fun playTapped(songs: List<Song>, index: Int, source: QueueSource = QueueSource.NONE) = playList(songs, index, source)
    /** Autoplay's suggestions at the end of the queue (Add to queue's songs go in before them). */
    fun addAutoplay(songs: List<Song>) = addToQueue(songs)
    fun playNext(songs: List<Song>)
    fun addToQueue(songs: List<Song>)
    fun removeAt(index: Int)
    fun move(from: Int, to: Int)
    /** A row dragged in the queue as it's shown: with Shuffle on, in the play order. */
    fun moveShown(from: Int, to: Int) = move(from, to)
    fun skipTo(index: Int)

    fun play()
    fun pause()
    fun togglePlay() = if (state.value.playing) pause() else play()
    fun next()
    /** Back to the start of the song when it has played a few seconds, else the song before. */
    fun previous()
    fun seekTo(ms: Long)
    /** 0..1, the player's own volume (never the system's). */
    fun setVolume(volume: Float)
    /**
     * While casting (desktop.connect.DesktopCast): the player plays on as the clock with no sound of its own. Its volume,
     * and "Volume at zero pauses", are left as they are. (desktop/devices; a player without sound ignores it.)
     */
    fun setCastSilent(on: Boolean) {}
    fun setShuffle(on: Boolean)
    /**
     * Shuffle's button: off → shuffle → Smart Shuffle (where the queue allows it, and Settings → Playback → Shuffle
     * button says so) → off, as on the phone. A player without Smart Shuffle just turns shuffle on and off.
     */
    fun toggleShuffle() = setShuffle(!state.value.shuffle)
    fun setRepeat(mode: RepeatMode)

    /** The position right now (state's [PlayerState.positionMs] is updated a few times a second; this is exact). */
    fun positionNow(): Long

    /**
     * The sleep timer (the phone's): in [minutes] the music pauses, fading out first as Settings → Playback says; 0 or
     * less turns it off. Setting one ends "End of song".
     */
    fun setSleepTimer(minutes: Int) {}
    /** The sleep timer's "End of song": the music pauses when the song playing ends ([on] false: not any more). */
    fun setSleepEndOfSong(on: Boolean) {}
    /** The song playing loads again where it is, as the same play (a version picked to play in its place, B12). */
    fun reloadCurrent(expectedSongId: String? = null) {}
    /**
     * DJ mode (the phone's, B20): the songs ahead are scanned for key and tempo and put in an order that blends, and
     * blend into each other beat-matched (Crossfade or not). For the queue it was turned on in: a new queue starts with it off.
     */
    fun setDjMode(on: Boolean) {}
    /**
     * Listen together (1.9.1): while this computer plays along in a session, songs and episodes play at 1× (moved by 1% at
     * most, [partySpeed]) at their own pitch, with no crossfade, skip blend or skipped silence. The listener's settings
     * aren't touched, only not used, and are back with [on] false. [following]: a guest; a song that won't play here stays
     * where it is ([PlayerState.skipping]), as the host decides what's next.
     */
    fun setParty(on: Boolean, following: Boolean = false) {}
    /** Listen together: the speed to play at from now on, eased in without a break in the sound. Nothing outside a session. */
    fun partySpeed(speed: Double) {}
    /** Listen together, as a guest: stop at the song's end ([PlayerState.ended]) instead of going on to the next. Off with the session. */
    fun partyStopAtEnd(on: Boolean) {}
    /** Listen together, as a guest: the host's [songs] from the first, at [startMs], playing or not; as they are, in their order, no song left out. */
    fun partyLoad(songs: List<Song>, startMs: Long, play: Boolean) { if (state.value.shuffle) setShuffle(false); playQueue(songs, 0, startMs); if (!play) pause() }
    /** Plays along with others in a session (a guest, a party by link): what comes next is theirs to say, nothing is added by itself. */
    val followsOthers: Boolean get() = false
    /** What is lined up (nothing, maybe), with its place, to be put back by [putBack]; null: not known. */
    fun keep(): ResumeInfo? = null
    /**
     * Puts back what [keep] kept (null: nothing), where it was and paused, in place of the queue there is; not when that is newer than
     * [queueKey] ([PlayerState.queueKey]): something else was put on since. The volume stays as it is.
     */
    fun putBack(kept: ResumeInfo?, queueKey: Long) {}
    /**
     * Goes up each time a song was started or a seek made, once [state] and [positionNow] say the new place. Commands are
     * carried out on the player's own thread, so until then both still say the old one.
     */
    val placed: Long get() = 0
    /** How long a [partySpeed] takes to be heard, in ms. */
    val speedLagMs: Long get() = 0
    /** The sound itself comes from elsewhere (casting): [positionNow] is only a clock. */
    val silentClock: Boolean get() = false
    /**
     * The next [n] songs in play order after the one playing (Shuffle's order when it's on), for loading ahead
     * (desktop/offline). A player that doesn't say gives none. Any thread.
     */
    fun upcoming(n: Int): List<Song> = emptyList()
    /** The same [n] songs as places in the queue, for [skipTo]. A player without a play order of its own: as queued. */
    fun ahead(n: Int): List<Int> = state.value.let { s -> if (s.index < 0 || n <= 0) emptyList() else (s.index + 1 until s.queue.size).take(n) }
}

enum class RepeatMode { OFF, ALL, ONE }

/** Shuffle's three states (the phone's ShuffleMode). */
enum class ShuffleMode { OFF, SHUFFLE, SMART }

/**
 * Smart Shuffle's recommendations (the phone's fillSmartPool): songs like [own] (the queue's own songs), none of
 * [exclude]. Called off the player's thread; it may take a while (network).
 */
fun interface SmartSource {
    fun more(own: List<Song>, exclude: Set<String>): List<Song>
}

/** Where a queue came from, as the phone's QueueSource: what kind of list, and which ([id]: an album's or playlist's). */
data class QueueSource(val kind: Kind, val id: String? = null) {
    enum class Kind { ALBUM, PLAYLIST, LIST, SINGLE, RADIO, LIBRARY, OTHER }

    /** The same album or playlist as [other] (the phone's sameList). */
    fun sameList(other: QueueSource): Boolean =
        kind == other.kind && !id.isNullOrBlank() && id == other.id && (kind == Kind.PLAYLIST || kind == Kind.ALBUM)

    /** Smart Shuffle adds to the listener's own lists, not radios (already all recommendations) or one-off lists. */
    val smartAllowed: Boolean get() = kind == Kind.PLAYLIST || kind == Kind.ALBUM || kind == Kind.LIBRARY

    companion object { val NONE = QueueSource(Kind.OTHER) }
}

data class PlayerState(
    val queue: List<Song> = emptyList(),
    val index: Int = -1,
    val playing: Boolean = false,
    /** Loading or waiting for data while it should be playing. */
    val buffering: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val volume: Float = 1f,
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.OFF,
    /** The last problem, in words for the listener (from Prism's own messages), or null. */
    val error: String? = null,
    /** What is playing, for Stats for nerds: "itag 251 opus 160 kbps 48 kHz", or null. */
    val format: String? = null,
    /**
     * Goes up each time a song starts as a new listen: another song, or the same one again (Repeat one coming round,
     * picked again, played again after the queue ended). Not on a seek, Previous back to the start, a retry or the
     * output reopening: those are the same listen, as on the phone (a new play there is a media item transition).
     */
    val playKey: Long = 0,
    /** Goes up each time a new queue takes over ([PlayerController.playQueue] and its like), as it does: not while the one before fades out. */
    val queueKey: Long = 0,
    /** Goes up each time the listener picks a song of the queue (a click, Next, Previous); not when songs follow by themselves. */
    val pickKey: Long = 0,
    /** The song playing came to its end, and nothing follows by itself. */
    val ended: Boolean = false,
    /** A song that won't play is waiting to be skipped: nothing is heard meanwhile. */
    val skipping: Boolean = false,
    /** How fast the song plays (Settings → Playback's speed; the episode speed for episodes; 1 for live): the lyric clock runs at it. */
    val speed: Float = 1f,
    /** When the sleep timer pauses (wall-clock ms), or 0 with none set. */
    val sleepAtMs: Long = 0,
    /** The sleep timer pauses when the song playing ends. */
    val sleepEndOfSong: Boolean = false,
    /**
     * Songs left in play order, the playing one included (with Shuffle on, [index] is the queue's own place, not the
     * play order's); -1 when the player doesn't say ([songsLeft] then counts from [index]).
     */
    val remaining: Int = -1,
    /** The play order as queue indices with Shuffle on; empty when it's the queue's own. */
    val order: List<Int> = emptyList(),
    /** Smart Shuffle is on: shuffle with recommendations slipped in (the shuffle button's third state). */
    val smartShuffle: Boolean = false,
    /** The queue indices of Smart Shuffle's picks (marked in the queue). */
    val smartPicks: Set<Int> = emptySet(),
    /** A crossfade into the next song is planned: where it starts in the song playing (ms); -1 with none. */
    val crossfadeAtMs: Long = -1,
    /** A blend is being heard (a crossfade, a skip's): how far it is (0..1); -1 with none. */
    val blendProgress: Float = -1f,
    /** Why the last two songs didn't blend with Crossfade on (null once one does): Crossfade's ⓘ says so. */
    val mixWhy: MixWhy? = null,
    /** DJ mode is on ([PlayerController.setDjMode]), and how far it has got reading the songs ahead (null while off). */
    val djOn: Boolean = false,
    val djProgress: com.prism.music.playback.DjProgress? = null,
) {
    val current: Song? get() = queue.getOrNull(index)

    /** The queue's places in the order they play: [order], or the queue's own. */
    val places: List<Int> get() = if (order.size == queue.size) order else queue.indices.toList()

    /** The places still to come after the playing one, in the order they play. */
    val coming: List<Int> get() = places.let { p -> p.indexOf(index).let { at -> if (at < 0) emptyList() else p.subList(at + 1, p.size) } }

    /** Songs left to play, the playing one included: [remaining], or counted from [index] when that isn't known. */
    val songsLeft: Int get() = if (remaining >= 0) remaining else if (index < 0) 0 else (queue.size - index).coerceAtLeast(0)
}

/** Each thing that went wrong ([PlayerState.error]), once, as it comes. */
fun Flow<PlayerState>.problems(): Flow<String> = map { it.error }.distinctUntilChanged().filterNotNull()
