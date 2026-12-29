package desktop.player

import com.prism.music.data.model.Song
import desktop.data.writeWhole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * I433: keeps the Windows desktop's queue (songs, shuffle order, current song, position, repeat, volume) in a small
 * JSON file in the app's data folder (`queue.json`), written debounced on changes and flushed on close, so quitting
 * and opening Prism again brings the queue back paused where it left off.
 *
 * A radio's queue is kept as the plain list of its songs. A Listen Together guest's queue or a party by link's ([isGuest]) and a live
 * station (`song.isLive`) aren't saved: the listener's own queue from before them stays in the file.
 */
class QueueStore(
    private val file: File,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val isGuest: () -> Boolean = { false },
) : AutoCloseable {

    @Serializable
    internal data class SavedQueue(
        val version: Int = VERSION,
        val songs: List<Song>,
        val index: Int,
        val positionMs: Long,
        val shuffle: Boolean = false,
        val order: List<Int> = emptyList(),
        val repeat: String = RepeatMode.OFF.name,
        val volume: Float = 1f,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private var lastWritten: SavedQueue? = null
    private var hadQueue = false
    private var closed = false
    private var watchJob: Job? = null
    private var debounceJob: Job? = null
    @Volatile private var watchedPlayer: PlayerController? = null

    /** Reads the last saved queue from disk, or null if absent, empty, or unreadable. */
    fun load(): ResumeInfo? {
        if (!file.isFile) return null
        val saved = runCatching {
            json.decodeFromString(SavedQueue.serializer(), file.readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        if (saved.songs.isEmpty()) return null
        val index = saved.index.coerceIn(0, saved.songs.lastIndex)
        if (saved.songs[index].isLive) return null
        val order = saved.order.takeIf { it.size == saved.songs.size && it.toSet() == saved.songs.indices.toSet() }
            ?: saved.songs.indices.toList()
        val repeat = RepeatMode.entries.firstOrNull { it.name == saved.repeat } ?: RepeatMode.OFF
        val info = ResumeInfo(
            songs = saved.songs,
            index = index,
            positionMs = saved.positionMs.coerceAtLeast(0L),
            shuffle = saved.shuffle,
            order = order,
            repeat = repeat,
            volume = saved.volume.coerceIn(0f, 1f),
        )
        synchronized(lock) {
            lastWritten = saved
            hadQueue = true
        }
        return info
    }

    /**
     * Watches [player]'s state in [scope] and writes changes after [debounceMs]. Call [close] at shutdown to flush
     * the latest queue and position immediately.
     */
    fun watch(
        player: PlayerController,
        scope: CoroutineScope,
    ) {
        watchedPlayer = player
        watchJob?.cancel()
        watchJob = scope.launch(Dispatchers.IO) {
            var lastKey: StructuralKey? = null
            var lastPosBucket = -1L
            var lastPlaying = false
            player.state.collect { s ->
                if (closed) return@collect
                if (isGuest()) return@collect
                if (!canPersist(s.queue, s.index)) return@collect
                if (s.queue.isEmpty() && !hadQueue) return@collect
                val key = StructuralKey(s.queue, s.index, s.shuffle, s.order, s.repeat, s.volume)
                val posBucket = s.positionMs / POSITION_STEP_MS
                val structuralChanged = key != lastKey
                val pausedNow = lastPlaying && !s.playing
                val posChanged = posBucket != lastPosBucket
                lastPlaying = s.playing
                if (!structuralChanged && !pausedNow && !posChanged) return@collect
                lastKey = key
                lastPosBucket = posBucket
                scheduleSave(scope)
            }
        }
    }

    private fun scheduleSave(scope: CoroutineScope) {
        synchronized(lock) {
            if (closed) return
            debounceJob?.cancel()
            debounceJob = scope.launch(Dispatchers.IO) {
                delay(debounceMs)
                flushFromPlayer()
            }
        }
    }

    /** Writes [info] right now (skips guest and live-station queues). Returns true if written. */
    fun saveNow(info: ResumeInfo?): Boolean {
        if (isGuest()) return false
        if (info == null || info.songs.isEmpty()) {
            synchronized(lock) {
                if (hadQueue && file.exists()) {
                    runCatching { file.delete() }
                    lastWritten = null
                    hadQueue = false
                }
            }
            return false
        }
        if (!canPersist(info.songs, info.index)) return false
        val index = info.index.coerceIn(0, info.songs.lastIndex)
        val saved = SavedQueue(
            songs = info.songs,
            index = index,
            positionMs = info.positionMs.coerceAtLeast(0L),
            shuffle = info.shuffle,
            order = if (info.shuffle) info.order else emptyList(),
            repeat = info.repeat.name,
            volume = info.volume.coerceIn(0f, 1f),
        )
        synchronized(lock) {
            hadQueue = true
            if (saved == lastWritten) return false
            writeWhole(file, json.encodeToString(SavedQueue.serializer(), saved))
            lastWritten = saved
            return true
        }
    }

    private fun flushFromPlayer() {
        val player = watchedPlayer ?: return
        val info = snapshotOf(player)
        runCatching { saveNow(info) }
    }

    private fun snapshotOf(player: PlayerController): ResumeInfo? {
        if (player is DesktopPlayer) {
            val base = player.resumeInfo ?: return null
            if (base.songs.isEmpty()) return null
            return base.copy(positionMs = player.positionNow().coerceAtLeast(0L))
        }
        val s = player.state.value
        if (s.queue.isEmpty()) return null
        return ResumeInfo(
            songs = s.queue,
            index = s.index.coerceIn(0, s.queue.lastIndex),
            positionMs = player.positionNow().coerceAtLeast(0L),
            shuffle = s.shuffle,
            order = if (s.shuffle) s.places else emptyList(),
            repeat = s.repeat,
            volume = s.volume,
        )
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            debounceJob?.cancel()
            debounceJob = null
            watchJob?.cancel()
            watchJob = null
        }
        flushFromPlayer()
    }

    private data class StructuralKey(
        val queue: List<Song>,
        val index: Int,
        val shuffle: Boolean,
        val order: List<Int>,
        val repeat: RepeatMode,
        val volume: Float,
    )

    companion object {
        const val FILE_NAME = "queue.json"
        const val VERSION = 1
        const val DEFAULT_DEBOUNCE_MS = 2_000L
        private const val POSITION_STEP_MS = 5_000L

        /** True when this queue can be saved and resumed later (not a live station). */
        fun canPersist(songs: List<Song>, index: Int): Boolean {
            if (songs.isEmpty()) return true
            val current = songs.getOrNull(index.coerceIn(0, songs.lastIndex))
            if (current?.isLive == true) return false
            if (songs.all { it.isLive }) return false
            return true
        }
    }
}
