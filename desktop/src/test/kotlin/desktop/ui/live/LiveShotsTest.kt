package desktop.ui.live

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.MiniPlayerStyle
import com.prism.music.data.prefs.PlayerLayout
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.sync.live.LiveKind
import com.prism.music.sync.live.LiveNow
import com.prism.music.sync.live.LiveRemote
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveState
import com.prism.music.sync.live.LiveWhy
import desktop.player.PlayerState
import desktop.ui.PrismDesktopShell
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.debug.FakePlayer
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.mini.MiniPlayerContent
import desktop.ui.player.PlayerTestKit
import desktop.ui.screens.PlayerPageMemory
import desktop.ui.state.SearchSections
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pictures of the live view for a person to look at, each beside this computer's own player where it has one
 * (build/live-view; -Dprism.shots=<folder> puts them elsewhere).
 */
internal class LiveShotsTest {
    private val out = File(System.getProperty("prism.shots") ?: "build/live-view").apply { mkdirs() }
    private val images = PlayerTestKit.imageLoader()
    private val song = PlayerTestKit.songA.copy(title = "Northern Lights", thumbnail = LiveKit.song.cover)
    private val own = PlayerState(
        queue = listOf(song, PlayerTestKit.songB, PlayerTestKit.songB.copy(id = "kit-c", title = "Quiet Lantern")), index = 0, playing = true, positionMs = 10_500, durationMs = 200_000, volume = 0.4f,
    )

    private val dark = AppSettings().copy(themeMode = ThemeMode.DARK).let { it.copy(view = it.view.copy(panelPlayer = com.prism.music.data.prefs.PanelPlayer.ALWAYS)) }
    private val light = dark.copy(themeMode = ThemeMode.LIGHT)

    /** [open]: the full player, opened by a click on the bar's cover. */
    private fun shot(
        name: String, s: AppSettings = dark, state: LiveState = LiveState.Elsewhere(LiveKit.now()), here: PlayerState = PlayerState(), open: Boolean = false, lyrics: Boolean = true,
        width: Int = 1280, height: Int = 800, remote: FakeLive = FakeLive(), density: Float = 1f, then: (LiveScreens) -> Unit = {},
    ) {
        PlayerPageMemory.lyricsOpen = lyrics
        remote.state.value = state
        val player = FakePlayer(here)
        val shown = MutableStateFlow(true)
        var live: LiveScreens? = null
        val settings = if (lyrics) s else s.copy(behavior = s.behavior.copy(playerRemembersPage = true))
        val requests = androidx.compose.runtime.mutableStateOf(0)
        val scene = ImageComposeScene(width, height, Density(density)) {
            live = rememberLiveScreens(remote as LiveRemote, player.state, shown)
            CompositionLocalProvider(LocalDesktopImageLoader provides images) {
                PrismDesktopTheme(settings = settings, systemDark = settings.themeMode == ThemeMode.DARK) {
                    PrismDesktopShell(
                        player = player, searchSource = SearchSource { SearchSections() }, lyricsLoader = LyricsLoader { PlayerTestKit.lyrics }, live = live,
                        fullPlayerRequests = requests.value,
                    )
                }
            }
        }
        try {
            var t = 0L
            fun run(ms: Long) {
                val end = t + ms
                while (t < end) { Thread.sleep(12); t += 50; scene.render(t * 1_000_000L).close() }
            }
            run(600)
            if (open) { requests.value++; run(1_500) }
            live?.let(then)
            run(700)
            val file = File(out, "$name.png")
            scene.render((t + 50) * 1_000_000L).use { img -> file.writeBytes(img.encodeToData(EncodedImageFormat.PNG)!!.bytes) }
            assertTrue(file.length() > 10_000)
        } finally {
            scene.close()
            PlayerPageMemory.lyricsOpen = true
        }
    }

    private fun accent(s: AppSettings) = s.copy(accent = 0xFFE4572E.toInt())
    private fun large(s: AppSettings) = s.copy(textScale = 1.3f)
    private val also = LiveState.Also(LiveKit.now())
    private val longNames = LiveKit.now().let { it.copy(device = it.device.copy(name = "Ada's very long phone name that goes on"), song = it.song.copy(title = "A song title that is much longer than the place it has in a player bar")) }

    @Test fun theBar() {
        shot("bar-own-dark", here = own, state = LiveState.None)
        shot("bar-own-light", light, here = own, state = LiveState.None)
        shot("bar-dark")
        shot("bar-light", light)
        shot("bar-accent-large-text", large(accent(light)))
        for (style in listOf(MiniPlayerStyle.SLIM, MiniPlayerStyle.PILL)) {
            shot("bar-${style.name.lowercase()}-dark", dark.copy(miniPlayerStyle = style))
            shot("bar-${style.name.lowercase()}-also-light", light.copy(miniPlayerStyle = style), state = also, here = own)
        }
        shot("bar-narrow", width = 900)
        shot("bar-narrower-large-text", large(dark), width = 760)
        shot("bar-narrow-own", here = own, state = LiveState.None, width = 900)
        shot("bar-long-names", light, state = LiveState.Elsewhere(longNames), width = 1000)
        shot("bar-wide", width = 1920, height = 1000)
        shot("bar-station", state = LiveState.Elsewhere(LiveKit.now(LiveKit.song.copy(title = "Night Radio", kind = LiveKind.STATION), length = 0)))
        shot("bar-file-no-volume", light, state = LiveState.Elsewhere(LiveKit.now(LiveKit.file, volume = null)))
        shot("also-dark", state = also, here = own)
        shot("also-light", light, state = also, here = own)
        shot("bar-moving", remote = FakeLive().apply { moving = CompletableDeferred() }) { it.playHere() }
        shot("bar-failed", light, remote = FakeLive().apply { answer = LiveResult.Failed(LiveWhy.STAYS) }) { it.playHere() }
    }

    @Test fun theFullPlayer() {
        shot("full-own-dark", here = own, state = LiveState.None, open = true)
        shot("full-dark", open = true)
        shot("full-light", light, open = true)
        shot("full-accent-large-text", large(accent(light)), open = true)
        shot("full-lyrics-closed", open = true, lyrics = false)
        shot("full-own-lyrics-closed", here = own, state = LiveState.None, open = true, lyrics = false)
        shot("full-narrow", open = true, width = 900)
        shot("full-narrow-own", here = own, state = LiveState.None, open = true, width = 900)
        shot("full-wide", open = true, width = 1920, height = 1000)
        shot("full-vinyl", dark.copy(player = dark.player.copy(layout = PlayerLayout.VINYL)), open = true)
        shot("full-edge-to-edge", dark.copy(fullBleedArtwork = true), open = true)
        shot("full-long-names", light, state = LiveState.Elsewhere(longNames), open = true, width = 1000)
        shot("full-station-nothing-next", state = LiveState.Elsewhere(LiveKit.now(LiveKit.song.copy(title = "Night Radio", kind = LiveKind.STATION), length = 0, coming = emptyList())), open = true, lyrics = false)
        shot("full-moving", open = true, remote = FakeLive().apply { moving = CompletableDeferred() }) { it.playHere() }
        shot("full-failed", open = true, remote = FakeLive().apply { answer = LiveResult.Failed(LiveWhy.NO_ANSWER) }) { it.playHere() }
    }

    @Test fun theMiniPlayer() {
        val now: LiveNow = LiveKit.now()
        for ((name, s) in listOf("dark" to dark, "light" to light)) {
            val scene = ImageComposeScene(360, 150, Density(1f)) {
                val remote = FakeLive().apply { state.value = LiveState.Elsewhere(now) }
                val live = rememberLiveScreens(androidx.compose.runtime.remember { remote }, androidx.compose.runtime.remember { MutableStateFlow(PlayerState()) }, androidx.compose.runtime.remember { MutableStateFlow(true) })!!
                val a = live.away!!
                CompositionLocalProvider(LocalDesktopImageLoader provides images) {
                    PrismDesktopTheme(settings = s) {
                        Box(Modifier.padding(8.dp)) { MiniPlayerContent(a.state, true, {}, {}, {}, {}, {}, away = a) }
                    }
                }
            }
            try {
                for (i in 0..20) { Thread.sleep(15); scene.render(i * 50_000_000L).close() }
                scene.render(1_100_000_000L).use { File(out, "mini-$name.png").writeBytes(it.encodeToData(EncodedImageFormat.PNG)!!.bytes) }
            } finally { scene.close() }
        }
    }
}
