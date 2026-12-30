package com.prism.music.sync.live

import android.content.Context
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.prism.music.connect.HandoffSnapshot
import com.prism.music.connect.HandoffLocal
import com.prism.music.data.model.Song
import com.prism.music.playback.PlayerConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

/** The phone's player for the live view ([LiveLink]). The player is asked on its own thread, the main one. */
class PhoneLive(
    private val context: Context,
    private val player: PlayerConnection,
    private val handoff: HandoffLocal,
    scope: CoroutineScope,
) : LiveLocal {
    private val audio: AudioManager? get() = context.getSystemService(AudioManager::class.java)

    /** A song just picked counts while it loads; one only made ready (paused) doesn't. */
    private fun plays(playing: Boolean, loading: Boolean, asked: Boolean) = playing || (loading && asked)

    override val playing: StateFlow<Boolean> = combine(player.isPlaying, player.buffering, player.playAsked, ::plays)
        .flowOn(Dispatchers.Main.immediate).stateIn(scope, SharingStarted.Eagerly, false)

    override val changes: Flow<Any?> = merge(
        player.currentSong, player.isPlaying, player.buffering, player.playAsked, player.queue, player.upNext, player.jumps,
        player.musicSpeed, player.episodeSpeed, volumes(),
    )

    /** The phone's volume keys, heard as [com.prism.music.playback.MuteWatch] hears them, and only while something plays. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun volumes(): Flow<Any?> = playing.flatMapLatest { if (it) volumeKeys() else emptyFlow() }

    private fun volumeKeys(): Flow<Any?> = callbackFlow {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { trySend(Unit) }
        }
        runCatching { context.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, observer) }
        awaitClose { runCatching { context.contentResolver.unregisterContentObserver(observer) } }
    }

    private fun coming(): List<Pair<Int, Song>> {
        val queue = player.queue.value
        return player.upNext.value.take(LiveWire.MOST_COMING).mapNotNull { i -> queue.getOrNull(i)?.let { i to it.song } }
    }

    override suspend fun now(): LiveLocal.Now? = withContext(Dispatchers.Main) {
        val song = player.currentSong.value ?: return@withContext null
        val loading = player.buffering.value
        LiveLocal.Now(
            song, plays(player.isPlaying.value, loading, player.playWhenReady), loading, player.position, player.duration,
            speed = player.player?.playbackParameters?.speed ?: 1f,
            volume = audio?.let { a -> a.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / a.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) },
            coming = coming().map { it.second },
        )
    }

    override suspend fun playComing(pick: (List<Song>) -> Int?): Boolean = withContext(Dispatchers.Main) {
        val coming = coming()
        val at = pick(coming.map { it.second })?.let { coming.getOrNull(it)?.first } ?: return@withContext false
        player.skipTo(at)
        true
    }

    override suspend fun setVolume(level: Int) {
        val a = audio ?: return
        val max = a.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        // Refused in Do Not Disturb on some phones: the volume then stays as it is.
        runCatching { a.setStreamVolume(AudioManager.STREAM_MUSIC, (level.coerceIn(0, 100) * max + 50) / 100, 0) }
    }

    /** The handoff's own waits until it's heard, and says why when Android won't let it start. */
    override suspend fun takeOver(s: HandoffSnapshot, from: String): String? =
        if (s.index !in s.songs.indices) "" else withContext(Dispatchers.IO) { handoff.takeOver(s, from) }
}
