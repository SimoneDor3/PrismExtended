package com.prism.music.playback

import android.content.Context
import android.os.Handler
import android.util.Pair
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * #845: how much of a music video's picture is loaded, apart from its sound (the two are separate files side by side).
 *
 * The A16 at Low, a music video tapped and the screen off 5 s later: 40 MB of picture came that nobody saw. Media3's
 * load control has one figure for the pair (the whole song ahead, within 32 MB), so the picture ran as far ahead as the
 * sound, seen or not.
 *
 * - **Seen** ([setSeen]): the picture is loaded [aheadUs] ahead and no further; the sound goes on as before.
 * - **Not seen:** nothing more of it is asked for. What is loaded plays on, so a short look away costs nothing. When
 *   that is nearly used up ([LET_GO_US]), the picture is let go: its track is taken off the player ([Selector]) and the
 *   sound plays on alone, untouched (its stream and its decoder stay). A video made ready while nobody can see it
 *   (the next in a queue) opens its sound only: not a byte of its picture.
 * - **Seen again** ([bringBack]): a picture let go is loaded from where the song is. The sound plays on meanwhile; the
 *   picture joins it once [CUSHION_US] of it is there, so it doesn't stop both a moment later.
 *
 * [setSeen] and [bringBack] are for the main thread; a picture's own work is on the player's playback thread.
 */
@OptIn(UnstableApi::class)
class PictureGate(
    private val aheadUs: () -> Long = { AHEAD_US },
    /**
     * Whether the sound may run on ahead of a picture that has enough. Not on a phone with a small heap: the two share
     * its few MB there, and a whole song of sound would leave the picture seconds ([PlayerBuffers]).
     */
    private val soundRunsAhead: Boolean = true,
) {
    @Volatile private var seen = false
    /** The player plays, so its sound must not wait for a picture that comes back. */
    @Volatile private var playing = false
    private val periods = ConcurrentHashMap<Int, PicturePeriod>()
    private val numbers = AtomicInteger()
    @Volatile private var selector: Selector? = null
    /** What the player shows pictures with, to ask whether it can show one opened after its tracks were picked. */
    @Volatile private var screens: List<Renderer> = emptyList()

    /** The player this gate's pictures play in. Main thread. */
    fun attach(player: ExoPlayer) {
        screens = (0 until player.rendererCount).map(player::getRenderer).filter { it.trackType == C.TRACK_TYPE_VIDEO }
    }

    /** As Media3 judges a track it picks: beyond what the phone promises is tried, a kind it has no decoder for isn't. */
    private fun canShow(format: Format): Boolean = screens.isEmpty() || screens.any {
        val how = runCatching { RendererCapabilities.getFormatSupport(it.capabilities.supportsFormat(format)) }.getOrDefault(C.FORMAT_HANDLED)
        how == C.FORMAT_HANDLED || how == C.FORMAT_EXCEEDS_CAPABILITIES
    }

    /** Whether someone can see the picture. */
    val isSeen: Boolean get() = seen

    /** A picture someone looks for is on its way: none of it given to the player yet, or about to be brought back. */
    val coming: Boolean get() = seen && periods.values.any { it.coming }

    /** The music videos the player has open now, and how many with their picture (tests). */
    internal val made: Int get() = periods.size
    internal val on: Int get() = periods.values.count { it.on }

    /** Someone can see the picture, or no longer. One let go comes back with [bringBack], not by this alone. */
    fun setSeen(now: Boolean) {
        if (seen == now) return
        seen = now
        periods.values.forEach { it.seenChanged() }
    }

    /** Pictures let go are loaded again from where they are now; [playing]: the player's sound is going. */
    fun bringBack(playing: Boolean) {
        if (!seen) return
        this.playing = playing
        periods.values.forEach { it.bringBack() }
    }

    /** The player plays, or no longer: a picture on its way back then has no sound to wait beside. */
    fun setPlaying(now: Boolean) {
        if (playing == now) return
        playing = now
        if (!now) periods.values.forEach { it.seenChanged() }
    }

    /** The player's track selector: Media3's own, without a picture that is let go. */
    fun selector(context: Context): DefaultTrackSelector = Selector(context).also { selector = it }

    /** The [picture] of a music video, held by this gate. */
    fun wrap(picture: MediaSource): MediaSource = PictureSource(picture)

    private inner class Selector(context: Context) : DefaultTrackSelector(context) {
        override fun selectVideoTrack(
            mappedTrackInfo: MappedTrackInfo, rendererFormatSupports: Array<out Array<out IntArray>>, mixedMimeTypeSupports: IntArray,
            params: Parameters, selectedAudioLanguage: String?,
        ): Pair<ExoTrackSelection.Definition, Int>? =
            super.selectVideoTrack(mappedTrackInfo, rendererFormatSupports, mixedMimeTypeSupports, params, selectedAudioLanguage)
                ?.takeIf { wanted(it.first.group.id) }

        /** Each of the player's items is asked about again; only those whose answer changed are touched. */
        fun askAgain() = invalidate(null)
    }

    /** [groupId] as the player has it: the merged source puts "1:" before the picture's own. Anything else isn't ours. */
    private fun wanted(groupId: String): Boolean {
        val n = groupId.substringAfter(GROUP, "").toIntOrNull() ?: return true
        return periods[n]?.on != false
    }

    private inner class PictureSource(inner: MediaSource) : WrappingMediaSource(inner) {
        override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
            PicturePeriod(numbers.incrementAndGet(), { at -> super.createPeriod(id, allocator, at) }, { super.releasePeriod(it) }).also { periods[it.number] = it }

        override fun releasePeriod(mediaPeriod: MediaPeriod) = (mediaPeriod as PicturePeriod).release()
    }

    /**
     * One music video's picture in the player. The picture's own period ([child]) is made only once it is wanted; until
     * then the player is told of a track that stands in for it, so its sound can start without it.
     */
    private inner class PicturePeriod(
        val number: Int,
        private val make: (Long) -> MediaPeriod,
        private val drop: (MediaPeriod) -> Unit,
    ) : MediaPeriod, MediaPeriod.Callback {
        /** The player should have the picture: false while it's let go. */
        @Volatile var on = false
            private set
        @Volatile private var given = false
        val coming: Boolean get() = !never && (!on || plays && !given)
        /** Its file, opened late, has no picture this phone can show: the sound plays without it. */
        @Volatile private var never = false

        // Written before [prepare] looks at [seen], read after [setSeen] wrote it: one of the two always sees the other.
        @Volatile private lateinit var handler: Handler
        private lateinit var callback: MediaPeriod.Callback
        private var released = false
        private var prerollFlags = false

        private var child: MediaPeriod? = null
        private var childReady = false
        /** What the player was told of ([getTrackGroups]); null until it was. */
        private var groups: TrackGroupArray? = null
        private var stream: PictureStream? = null

        private var positionUs = 0L
        /** It is what plays now (its buffer is used up as time goes on), not one coming up. */
        @Volatile private var plays = false
        /** Loaded far enough ahead: waits until [RESUME_US] of that is used. */
        private var enough = false
        /** Back while the sound plays: kept from the player until there's a cushion. */
        private var joining = false

        // ------------------------------------------------------------ The gate's side

        fun seenChanged() = onPlaybackThread { check(); if (seen) carryOn() }

        fun bringBack() = onPlaybackThread {
            if (on || never || !seen) return@onPlaybackThread
            // One that failed for good (its link refused every way) starts over with a new one.
            if (child?.let { c -> runCatching { c.maybeThrowPrepareError() }.isFailure } == true) dropChild()
            on = true
            // Only just let go, and the player still has it: it goes on as it was.
            if (stream != null) { carryOn(); return@onPlaybackThread }
            given = false
            joining = playing
            selector?.askAgain()
        }

        private fun onPlaybackThread(what: () -> Unit) {
            if (::handler.isInitialized) handler.post { if (!released) what() }
        }

        private fun letGo() {
            on = false
            joining = false
            selector?.askAgain()
        }

        /** Asks the player for more loading, once something that held it back is over. */
        private fun carryOn() { if (childReady && stream != null) callback.onContinueLoadingRequested(this) }

        /** How much of the picture is there ahead of the song's place; all there is: [Long.MAX_VALUE]. */
        private fun aheadNowUs(): Long {
            val to = child?.takeIf { childReady }?.bufferedPositionUs ?: return 0
            return if (to == C.TIME_END_OF_SOURCE) Long.MAX_VALUE else to - positionUs
        }

        /** Looked at as the song goes on, and when something changes: whether to join, load on, or let go. */
        private fun check() {
            if (!on) return
            if (groups == null) {
                // Still opening as the listener looks away: the sound starts without it.
                if (!seen) { dropChild(); on = false; standIn() }
                return
            }
            if (stream == null || !childReady) {
                // Still opening once more as the listener looks away: nothing more is asked for, its turn or not.
                if (!seen) { if (!childReady) dropChild(); letGo() }
                return
            }
            val ahead = aheadNowUs()
            if (joining && (!playing || ahead >= CUSHION_US)) joining = false
            if (!seen) { if (ahead < LET_GO_US) letGo() }
            else if (enough && ahead < aheadUs() - RESUME_US) { enough = false; carryOn() }
        }

        /** No more is asked for now: nobody can see it, or there's enough. */
        private fun held(): Boolean {
            if (!seen) return true
            if (!enough && aheadNowUs() >= aheadUs()) enough = true
            return enough
        }

        // ------------------------------------------------------------ The picture's own period

        private fun open(at: Long) {
            childReady = false
            enough = false
            child = make(at).also { if (prerollFlags) it.setUsesStreamPrerollFlags(); it.prepare(this, at) }
        }

        private fun dropChild() {
            child?.let(drop)
            child = null
            childReady = false
            stream?.inner = null
        }

        private fun pictureOf(c: MediaPeriod): TrackGroup? =
            c.trackGroups.let { g -> (0 until g.length).map(g::get).firstOrNull { it.type == C.TRACK_TYPE_VIDEO } }

        /** Gives [stream] the child's samples from [at]; false when the file has no picture. */
        private fun connect(at: Long): Boolean {
            val c = child ?: return false
            val s = stream ?: return false
            val group = pictureOf(c) ?: return false
            val streams = arrayOfNulls<SampleStream>(1)
            c.selectTracks(arrayOf(FixedTrackSelection(group, 0)), booleanArrayOf(false), streams, booleanArrayOf(false), at)
            s.inner = streams[0]
            enough = false
            return true
        }

        private fun disconnect() {
            val inner = stream?.inner ?: return
            // Stops its download and lets its memory go.
            child?.selectTracks(arrayOfNulls(1), booleanArrayOf(false), arrayOf(inner), booleanArrayOf(false), positionUs)
            stream?.inner = null
        }

        private fun standIn() {
            groups = TrackGroupArray(TrackGroup("$GROUP$number", STAND_IN))
            callback.onPrepared(this)
        }

        override fun onPrepared(mediaPeriod: MediaPeriod) {
            if (released || mediaPeriod !== child) return
            childReady = true
            if (groups == null) {
                val picture = pictureOf(mediaPeriod)
                groups = if (picture == null) TrackGroupArray.EMPTY else TrackGroupArray(TrackGroup("$GROUP$number", picture.getFormat(0)))
                callback.onPrepared(this)
            } else if (pictureOf(mediaPeriod)?.let { canShow(it.getFormat(0)) } != true) {
                // The player picked the stand-in; the real one its decoder would refuse, and the sound would stop with it.
                never = true
                dropChild()
                letGo()
                return
            } else if (stream != null && connect(positionUs)) callback.onContinueLoadingRequested(this)
            check()
        }

        override fun onContinueLoadingRequested(source: MediaPeriod) {
            if (released || source !== child) return
            // Opened after the player had its tracks: it's asked for nothing until it's ready, so it is seen to here.
            if (!childReady && groups != null) {
                if (seen) source.continueLoading(LoadingInfo.Builder().setPlaybackPositionUs(positionUs).build()) else check()
                return
            }
            callback.onContinueLoadingRequested(this)
            check()
        }

        // ------------------------------------------------------------ The player's side

        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            this.callback = callback
            handler = Util.createHandlerForCurrentLooper()
            this.positionUs = positionUs
            on = seen
            if (on) open(positionUs) else standIn()
        }

        fun release() {
            released = true
            periods.remove(number)
            if (::handler.isInitialized) handler.removeCallbacksAndMessages(null)
            dropChild()
        }

        override fun maybeThrowPrepareError() { if (groups == null) child?.maybeThrowPrepareError() }
        override fun getTrackGroups(): TrackGroupArray = groups ?: TrackGroupArray.EMPTY

        override fun selectTracks(
            selections: Array<out ExoTrackSelection?>, mayRetainStreamFlags: BooleanArray, streams: Array<SampleStream?>,
            streamResetFlags: BooleanArray, positionUs: Long,
        ): Long {
            this.positionUs = positionUs
            for (i in selections.indices) {
                if (streams[i] != null && (selections[i] == null || !mayRetainStreamFlags[i])) {
                    disconnect()
                    stream = null
                    plays = false
                    streams[i] = null
                }
            }
            for (i in selections.indices) {
                if (selections[i] == null || streams[i] != null) continue
                stream = PictureStream()
                streams[i] = stream
                streamResetFlags[i] = true
                if (child == null) open(positionUs) else if (childReady) connect(positionUs)
            }
            // Its sound's place is the pair's, whatever the picture's file can do: the two may never start apart.
            return positionUs
        }

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) {
            this.positionUs = positionUs
            plays = true
            if (stream?.inner != null) child?.discardBuffer(positionUs, toKeyframe)
            check()
        }

        override fun seekToUs(positionUs: Long): Long {
            this.positionUs = positionUs
            // The player waits for both after a jump, as ever.
            joining = false
            enough = false
            if (stream?.inner != null) child?.seekToUs(positionUs)
            check()
            return positionUs
        }

        override fun readDiscontinuity(): Long = child?.takeIf { stream?.inner != null }?.readDiscontinuity() ?: C.TIME_UNSET
        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters): Long = positionUs
        override fun setUsesStreamPrerollFlags() { prerollFlags = true; child?.setUsesStreamPrerollFlags() }
        override fun reevaluateBuffer(positionUs: Long) { if (stream?.inner != null) child?.reevaluateBuffer(positionUs) }

        override fun getBufferedPositionUs(): Long = if (stream?.inner != null) child!!.bufferedPositionUs else positionUs

        /** [C.TIME_END_OF_SOURCE] ("nothing to load") while held, so the player goes on with the sound. */
        override fun getNextLoadPositionUs(): Long {
            val c = child?.takeIf { stream?.inner != null } ?: return C.TIME_END_OF_SOURCE
            val next = c.nextLoadPositionUs
            return if (held() && (soundRunsAhead || !seen)) C.TIME_END_OF_SOURCE else next
        }

        override fun continueLoading(loadingInfo: LoadingInfo): Boolean {
            val c = child ?: return false
            // Its opening, which the player waits for.
            if (!childReady) return c.continueLoading(loadingInfo)
            return stream?.inner != null && !held() && c.continueLoading(loadingInfo)
        }

        override fun isLoading(): Boolean = child?.isLoading == true

        /** The picture's samples, once there are some to give. */
        private inner class PictureStream : SampleStream {
            var inner: SampleStream? = null
            override fun isReady() = !joining && inner?.isReady == true
            override fun maybeThrowError() { inner?.maybeThrowError() ?: child?.maybeThrowPrepareError() }
            override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
                val from = inner?.takeIf { !joining } ?: return C.RESULT_NOTHING_READ
                return from.readData(formatHolder, buffer, readFlags).also { if (it == C.RESULT_BUFFER_READ) given = true }
            }
            override fun skipData(positionUs: Long): Int = inner?.takeIf { !joining }?.skipData(positionUs) ?: 0
        }
    }

    companion object {
        /** How far ahead a picture that is seen is loaded: Media3's own figure for a video. */
        const val AHEAD_US = 50_000_000L
        /** The same at Low, and with Data saver on mobile data. */
        const val AHEAD_SAVING_US = 30_000_000L
        /** Loading goes on once this much of it is used: in a few larger loads, not a constant trickle. */
        internal const val RESUME_US = 10_000_000L
        /** Not seen and less than this left: let go, well before the sound would have to wait for it. */
        internal const val LET_GO_US = 5_000_000L
        internal const val CUSHION_US = 3_000_000L
        /** A stop or a start takes hold within this much ([PrismMediaSourceFactory]; Media3's own is 1 MB). */
        internal const val STEP_BYTES = 256 * 1024
        /**
         * How long the sound plays on while a picture that joins it is awaited; after that the player waits for it, sound
         * and all (Media3's own 5 s: a returning picture on a slow connection stopped the song).
         */
        const val JOIN_MS = 10 * 60_000L
        private const val GROUP = "picture#"
        /** What the player is told of before a picture's file is opened; the real one comes with its first sample. */
        private val STAND_IN: Format = Format.Builder().setId("picture").setSampleMimeType(MimeTypes.VIDEO_H264).build()

        /** How far ahead to load the picture ([aheadUs]) at [low] quality or while saving data ([saving]). */
        fun aheadUs(low: Boolean, saving: Boolean): Long = if (low || saving) AHEAD_SAVING_US else AHEAD_US

        /**
         * How near the end of what plays a picture isn't brought back: the player reads on into the next song about a
         * second before this one ends, and changing tracks then starts the sound over.
         */
        const val NEAR_END_MS = 5_000L
        fun nearEnd(positionMs: Long, durationMs: Long): Boolean = durationMs > 0 && durationMs - positionMs < NEAR_END_MS
    }
}

/**
 * #845: says to the [gate] whether someone can see the music video's picture: Prism on screen ([visible]) and somewhere
 * for the picture to be drawn ([shown]: the player's video view, full screen, picture in picture, the TV's video page).
 * With the screen off, Prism in the background or the player closed (or its lyrics or queue over the video) there is none.
 * Nothing polls: the player tells when its view comes or goes. Main thread.
 */
@OptIn(UnstableApi::class)
class PictureSight(
    private val gate: PictureGate,
    private val player: ExoPlayer,
    private val visible: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val shown: () -> Boolean = { player.surfaceSize.width > 0 },
    private val told: (Boolean) -> Unit = {},
) : Player.Listener {
    private var until = 0L
    private var wasShown = false
    private var recheck: Job? = null
    private fun now() = android.os.SystemClock.elapsedRealtime()

    fun start() {
        gate.attach(player)
        player.addListener(this)
        scope.launch { visible.collect { look() } }
    }

    /** A video was just asked for on screen: its view is about to be there, so the picture is loaded from the start. */
    fun expect() {
        until = now() + EXPECT_MS
        look()
    }

    fun look() {
        val here = shown()
        // The view is made anew as the video goes full screen or the phone turns.
        if (wasShown && !here) until = maxOf(until, now() + CHANGING_MS)
        wasShown = here
        if (!visible.value) until = 0
        val left = until - now()
        val seen = visible.value && (here || left > 0)
        recheck?.cancel()
        recheck = if (seen && !here) scope.launch { delay(left); look() } else null
        if (seen != gate.isSeen) {
            gate.setSeen(seen)
            told(seen)
        }
        bringBack()
    }

    private fun bringBack() {
        if (!gate.isSeen) return
        // The next song's start does it instead ([PictureGate.NEAR_END_MS]).
        // (A stall there isn't a pause: the sound is about to go on.)
        if (player.playWhenReady && player.hasNextMediaItem() && PictureGate.nearEnd(player.currentPosition, player.duration)) return
        gate.bringBack(player.isPlaying)
    }

    override fun onSurfaceSizeChanged(width: Int, height: Int) = look()
    override fun onIsPlayingChanged(isPlaying: Boolean) {
        gate.setPlaying(isPlaying)
        // Paused at the very end: there's no sound to leave alone, and no next song's start to wait for.
        if (!isPlaying) bringBack()
    }
    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = look()
    override fun onTimelineChanged(timeline: Timeline, reason: Int) = look()
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) = bringBack()

    companion object {
        /** How long a video just asked for is loaded before its view is there. */
        const val EXPECT_MS = 5_000L
        const val CHANGING_MS = 1_500L

        /** A song plays and the next one is lined up as its video: with the player up, that one's picture is wanted at its start. */
        fun videoNext(player: Player): Boolean = player.currentMediaItem.let { it != null && it.videoModeId == null } &&
            player.nextMediaItemIndex.let { it != C.INDEX_UNSET && player.getMediaItemAt(it).videoModeId != null }
    }
}
