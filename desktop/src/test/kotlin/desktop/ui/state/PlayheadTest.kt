package desktop.ui.state

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.prism.music.ui.components.LocalHiddenByPlayer
import desktop.player.PlayerState
import desktop.ui.debug.FakePlayer
import desktop.ui.player.PlayerTestKit
import desktop.ui.resting.RestingScene
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.9.1 (PC3): who is composed again as the song plays on, and who isn't. */
internal class PlayheadTest {
    private val playing = PlayerState(queue = listOf(PlayerTestKit.songA, PlayerTestKit.songB), index = 0, durationMs = 200_000, positionMs = 3_000, playing = true)

    @Test fun onlyThePlayheadIsLeftOut() {
        assertTrue(playing.sameButPlayhead(playing.copy(positionMs = 9_000, blendProgress = 0.4f)))
        for (other in listOf(playing.copy(playing = false), playing.copy(index = 1), playing.copy(volume = 0.2f), playing.copy(buffering = true), playing.copy(queue = playing.queue.reversed()), playing.copy(speed = 1.5f), playing.copy(sleepAtMs = 5)))
            assertFalse("$other", playing.sameButPlayhead(other))
        val paused = playing.copy(playing = false)
        assertFalse("a paused song's place moves only by a seek", paused.sameButPlayhead(paused.copy(positionMs = 9_000)))
    }

    /** What stands above the windows (the tray, the theme) and around the pages isn't made again five times a second. */
    @Test fun theSteadyStateSkipsThePlayhead() {
        lateinit var scene: RestingScene
        val player = FakePlayer(playing, runsBy = { scene0?.now?.times(1_000_000L) ?: 0L })
        var made = 0
        var seen = PlayerState()
        scene = RestingScene(100, 100) { val s by player.steadyState(); seen = s; made++ }
        scene0 = scene
        scene.use {
            scene.run(200)
            made = 0
            scene.run(10_000) { if (scene.now % 208 == 0L) player.setVolume(player.state.value.volume) }
            assertEquals("made again in ten seconds of music", 0, made)
            player.next()
            scene.run(32)
            assertEquals(1, seen.index)
            player.pause()
            scene.run(32)
            assertFalse(seen.playing)
            player.seekTo(50_000)
            scene.run(32)
            assertEquals(50_000L, seen.positionMs)
        }
    }

    @Test fun theSeenStateFollowsThePlayheadOnlyWhileSeen() {
        lateinit var scene: RestingScene
        val player = FakePlayer(playing, runsBy = { scene0?.now?.times(1_000_000L) ?: 0L })
        var hidden by mutableStateOf(false)
        var made = 0
        val places = ArrayList<Long>()
        scene = RestingScene(100, 100) {
            CompositionLocalProvider(LocalHiddenByPlayer provides { hidden }) { WithPlayhead(player.seenState()) { s -> made++; places += s.positionMs } }
        }
        scene0 = scene
        val tick = { if (scene.now % 208 == 0L) player.setVolume(player.state.value.volume) }
        scene.use {
            scene.run(200)
            made = 0
            scene.run(2_080, each = tick)
            assertEquals(10, made)
            hidden = true
            scene.run(208, each = tick)
            made = 0
            scene.run(20_800, each = tick)
            assertEquals("minimized", 0, made)
            hidden = false
            places.clear()
            scene.run(16)
            assertEquals("right the first time it's drawn", player.state.value.positionMs, places.first())
        }
    }

    private var scene0: RestingScene? = null
}
