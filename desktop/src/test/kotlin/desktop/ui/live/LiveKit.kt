package desktop.ui.live

import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveDevice
import com.prism.music.sync.live.LiveKind
import com.prism.music.sync.live.LiveNow
import com.prism.music.sync.live.LiveRemote
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveSong
import com.prism.music.sync.live.LiveState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow

/** The phone, without one: what it shows is set, and what's asked of it is written down. */
internal class FakeLive : LiveRemote {
    override val state = MutableStateFlow<LiveState>(LiveState.None)
    val asked = mutableListOf<String>()
    var answer: LiveResult = LiveResult.Done
    /** Set: Play here waits for it. */
    var moving: CompletableDeferred<LiveResult>? = null

    private fun did(what: String): LiveResult { asked += what; return answer }
    override suspend fun play() = did("play")
    override suspend fun pause() = did("pause")
    override suspend fun next() = did("next")
    override suspend fun previous() = did("previous")
    override suspend fun seekTo(ms: Long) = did("seek $ms")
    override suspend fun playComing(index: Int, song: LiveSong) = did("coming $index ${song.title}")
    override suspend fun setVolume(level: Int) = did("volume $level")
    override suspend fun playHere(): LiveResult { asked += "here"; return moving?.await() ?: answer }
}

/** Made-up songs of a made-up phone. */
internal object LiveKit {
    val phone = LiveDevice("phone", "Ada's phone", computer = false)
    val song = LiveSong("s1", "Northern Lights", "Ava Lune", "https://covers.test/live.png")
    val file = LiveSong(null, "Demo take 3", "", kind = LiveKind.FILE)
    val coming = listOf(LiveSong("n1", "Paper Lanterns", "Ava Lune", "https://covers.test/n1.png"), LiveSong("n2", "Slow Light", "The Harbor", "https://covers.test/n2.png"), file)

    /** [speed] 0: standing still, so that nothing under test moves by itself. */
    fun now(
        song: LiveSong = this.song, playing: Boolean = true, at: Long = 10_500, length: Long = 200_000, coming: List<LiveSong> = this.coming,
        volume: Int? = 40, buffering: Boolean = false, speed: Float = 0f, since: Long = LiveClock.steady(),
    ) = LiveNow(phone, song, playing, buffering, LiveClock(at, since, speed, length), length, coming, volume)
}
