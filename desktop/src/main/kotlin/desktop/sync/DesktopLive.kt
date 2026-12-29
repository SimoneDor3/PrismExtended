package desktop.sync

import com.prism.music.connect.HandoffLocal
import com.prism.music.connect.HandoffSnapshot
import com.prism.music.data.model.Song
import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveLocal
import com.prism.music.sync.live.LiveWire
import desktop.player.PlayerController
import desktop.player.PlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** This computer's player for the live view ([com.prism.music.sync.live.LiveLink]). The volume is Prism's own, never Windows'. */
class DesktopLive(
    private val player: PlayerController,
    private val handoff: HandoffLocal,
    scope: CoroutineScope,
    private val startMs: Long = START_MS,
    private val clock: () -> Long = LiveClock::steady,
) : LiveLocal {
    override val playing: StateFlow<Boolean> = player.state.map { it.playing && it.current != null }
        .stateIn(scope, SharingStarted.Eagerly, player.state.value.let { it.playing && it.current != null })

    /** The player says where it is five times a second: only what isn't just the song playing on counts (a seek, a stall). */
    override val changes: Flow<Any?> = flow {
        var told: PlayerState? = null
        var place = LiveClock(0, 0, 0f, 0)
        player.state.collect { s ->
            val t = clock()
            if (told?.let { same(it, s) } == true && abs(place.position(t) - s.positionMs) <= LiveWire.JUMP_MS) return@collect
            told = s
            place = LiveClock(s.positionMs, t, if (s.playing && !s.buffering) s.speed else 0f, s.durationMs)
            emit(Unit)
        }
    }

    /** [a] and [b] tell the same but for the place. (A song moved in the play order moves in the queue too.) */
    private fun same(a: PlayerState, b: PlayerState) = a.index == b.index && a.playing == b.playing && a.buffering == b.buffering &&
        a.durationMs == b.durationMs && a.volume == b.volume && a.speed == b.speed && a.shuffle == b.shuffle && a.playKey == b.playKey &&
        a.smartPicks == b.smartPicks && a.queue == b.queue

    override suspend fun now(): LiveLocal.Now? {
        val s = player.state.value
        val song = s.current ?: return null
        return LiveLocal.Now(
            song, s.playing, s.buffering, player.positionNow(), s.durationMs, s.speed, (s.volume * 100 + 0.5f).toInt(),
            coming = player.ahead(LiveWire.MOST_COMING).mapNotNull { s.queue.getOrNull(it) },
        )
    }

    override suspend fun playComing(pick: (List<Song>) -> Int?): Boolean {
        val queue = player.state.value.queue
        val ahead = player.ahead(LiveWire.MOST_COMING).filter { it in queue.indices }
        player.skipTo(pick(ahead.map { queue[it] })?.let(ahead::getOrNull) ?: return false)
        return true
    }

    override suspend fun setVolume(level: Int) = player.setVolume(level / 100f)

    /**
     * The player starts in its own time: here only once this queue has taken over ([PlayerState.queueKey]: the one before
     * may fade out first, and move on to a song that's in this one too) and is heard. Not heard in time, it's stopped; what
     * the listener picked here since, in this queue or another, plays on.
     */
    override suspend fun takeOver(s: HandoffSnapshot, from: String): String? {
        if (s.index !in s.songs.indices) return ""
        val before = player.state.value
        val ids = s.songs.mapTo(HashSet()) { it.id }
        // Which of the new queues is this one: the first with no other songs in it (one asked for just before may still
        // come first). One started here after it isn't, whatever songs they share.
        var mine: Long? = null
        fun ours(p: PlayerState): Boolean {
            if (mine == null && p.queueKey != before.queueKey && p.queue.isNotEmpty() && p.queue.all { it.id in ids }) mine = p.queueKey
            return p.queueKey == mine && p.current?.id in ids
        }
        handoff.takeOver(s, from)?.let { return it }
        if (withTimeoutOrNull(startMs) { player.state.first { ours(it) && it.playing && !it.buffering && !it.skipping } } != null) return null
        val p = player.state.value
        // (It never took over, all its songs filtered out, say: what played here before plays on.)
        if (if (ours(p)) p.pickKey == before.pickKey else p.queueKey == before.queueKey && !before.playing) player.pause()
        return ""
    }

    private companion object {
        /** As long as the phone waits for a song to start (Handoff.START_WAIT_MS). */
        const val START_MS = 12_000L
    }
}
