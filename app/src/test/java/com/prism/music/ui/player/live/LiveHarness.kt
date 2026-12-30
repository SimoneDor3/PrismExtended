package com.prism.music.ui.player.live

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.activity.ComponentActivity
import androidx.media3.exoplayer.ExoPlayer
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveDevice
import com.prism.music.sync.live.LiveKind
import com.prism.music.sync.live.LiveNow
import com.prism.music.sync.live.LiveRemote
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveSong
import com.prism.music.sync.live.LiveState
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalWindowLayout
import com.prism.music.ui.theme.PrismTheme
import com.prism.music.ui.theme.WindowLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import java.io.File

/** The other device, without one: what it shows is set, and what's asked of it is written down. */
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

/** The live view's screens put together as MainActivity does, over a [FakeLive]. */
internal abstract class LiveHarness {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    protected val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    protected val c get() = app.container
    protected val remote = FakeLive()
    protected lateinit var screens: LiveScreens
    protected val playsHere = MutableStateFlow(false)
    protected val said = mutableListOf<String>()
    protected var mainOpen by mutableStateOf(false)
    /** The switch in Settings. */
    protected var switched by mutableStateOf(true)
    protected lateinit var view: android.view.View
    private lateinit var player: ExoPlayer

    @Before fun begin() {
        runBlocking { c.settings.editNow { it.clear() } }
        player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
        here(null)
    }

    @After fun end() {
        here(null)
        c.player.testPlayer = null
        player.release()
        c.lyricOffsets.edit().clear().commit()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    /** This phone's own song. */
    @Suppress("UNCHECKED_CAST")
    protected fun here(song: Song?) {
        val f = c.player.javaClass.getDeclaredField("_current").apply { isAccessible = true }
        (f.get(c.player) as MutableStateFlow<Song?>).value = song
    }

    protected val pc = LiveDevice("pc", "Living room PC", computer = true)
    protected val coming = listOf(
        LiveSong("n1", "Paper Lanterns", "Ava Lune"), LiveSong("n2", "Slow Light", "The Harbor"), LiveSong(null, "Demo take 3", "", kind = LiveKind.FILE),
    )

    protected fun now(
        song: LiveSong = LiveSong("s1", "Northern Lights", "Ava Lune", cover), playing: Boolean = true, at: Long = 61_000, length: Long = 244_000,
        coming: List<LiveSong> = this.coming, volume: Int? = 40, buffering: Boolean = false,
        // Standing still, so that nothing under test ticks by itself.
        speed: Float = 0f,
    ) = LiveNow(pc, song, playing, buffering, LiveClock(at, LiveClock.steady(), speed, length), length, coming, volume)

    protected fun settings(look: String? = null, change: suspend (com.prism.music.data.prefs.SettingsRepository) -> Unit = {}, until: (AppSettings) -> Boolean = { true }) = runBlocking {
        look?.let { id -> c.looks.apply(com.prism.music.data.looks.BuiltInLooks.of(id)!!) }
        change(c.settings)
        withTimeout(10_000) { c.settings.flow.first(until) }
        Unit
    }

    protected fun show(window: WindowLayout = WindowLayout.PHONE, font: Float = 1f, on: Boolean = true, put: (@Composable () -> Unit) -> Unit = { compose.setContent(it) }, over: (AppSettings) -> AppSettings = { it }) {
        switched = on
        put {
            view = androidx.compose.ui.platform.LocalView.current
            val nav = Navigator(rememberNavController(), openPlayer = {})
            val stored by c.settings.flow.collectAsState()
            val s = over(stored.copy(reduceMotion = true))
            PrismTheme(s, artworkColor = null) {
                CompositionLocalProvider(
                    LocalContainer provides c, LocalNavigator provides nav, LocalWindowLayout provides window, LocalAppSettings provides s,
                    LocalDensity provides Density(LocalDensity.current.density, font),
                ) {
                    val live = rememberLiveScreens(if (switched) remote else null, playsHere) { said += it }.also { screens = it }
                    val mine by c.player.currentSong.collectAsState()
                    Box(Modifier.fillMaxSize().testTag("root").background(MaterialTheme.colorScheme.background)) {
                        Column(Modifier.align(Alignment.BottomCenter).padding(12.dp)) {
                            live.away?.let { a -> AnimatedVisibility(live.also && !live.open) { LiveAlsoPill(a.now.device.name, Modifier.padding(bottom = 8.dp - PILL_ROOM)) { live.open = true } } }
                            AnimatedVisibility((mine != null || live.mini) && !live.open && !mainOpen) { MiniPlayerSlot(live) { mainOpen = true } }
                        }
                        if (mainOpen) Box(Modifier.fillMaxSize().testTag("ownPlayer").background(MaterialTheme.colorScheme.surface))
                        AnimatedVisibility(live.open, enter = EnterTransition.None, exit = live.exit(true)) { LivePlayerScreen(live, mainUp = { mainOpen }) { mainOpen = true } }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    protected fun elsewhere(now: LiveNow = now()) { remote.state.value = LiveState.Elsewhere(now); compose.waitForIdle() }
    protected fun also(now: LiveNow = now()) { remote.state.value = LiveState.Also(now); compose.waitForIdle() }
    protected fun gone() { remote.state.value = LiveState.None; compose.waitForIdle() }
    protected fun openPlayer() { compose.runOnIdle { screens.open = true }; compose.waitForIdle() }
    protected fun there(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @OptIn(ExperimentalTestApi::class)
    protected fun waitFor(what: String, ms: Long = 8_000, until: () -> Boolean) {
        try {
            compose.waitUntil(ms) { compose.mainClock.advanceTimeBy(50); until() }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("never: $what", e)
        }
    }

    /** A cover of its own for the pictures: no network in a test. */
    protected val cover: String by lazy {
        val f = File(app.cacheDir, "live-cover.png")
        val bmp = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = LinearGradient(0f, 0f, 600f, 600f, intArrayOf(0xFF0B3D5C.toInt(), 0xFF1E8C7A.toInt(), 0xFFE7B35A.toInt()), null, Shader.TileMode.CLAMP) }
        Canvas(bmp).apply {
            drawRect(0f, 0f, 600f, 600f, paint)
            paint.shader = null; paint.color = 0xFFF6EBD2.toInt(); drawCircle(420f, 190f, 80f, paint)
            paint.color = 0xCC0A2233.toInt(); drawRect(0f, 430f, 600f, 600f, paint)
        }
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        "file://${f.absolutePath.replace('\\', '/').let { if (it.startsWith("/")) it else "/$it" }}"
    }
}
