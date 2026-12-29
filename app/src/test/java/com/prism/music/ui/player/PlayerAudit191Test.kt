package com.prism.music.ui.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult
import com.prism.music.AppContainer
import com.prism.music.closeAfterTest
import com.prism.music.data.canvas.CanvasArtwork
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LyricsBackground
import com.prism.music.data.prefs.PlayerBackground
import com.prism.music.data.prefs.PlayerGesture
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.9.1 audit of the player: each of these failed before its fix. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xxxhdpi", application = Application::class)
class PlayerAudit191Test {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    private var player: ExoPlayer? = null

    @After fun close() { player?.release(); made.closeAfterTest() }

    private val song = Song("audit191", "Title", durationSec = 200)

    private fun settle() = repeat(14) { compose.mainClock.advanceTimeBy(500); Thread.sleep(20); compose.waitForIdle() }

    private fun solid(color: Int, size: Int) = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    /** B7: leaving Immersive switched off the view's "keep the screen on", which the player holds for its lyrics. */
    @Test fun leavingImmersiveLeavesThePlayersOwnKeepScreenOn() {
        var immersive by mutableStateOf(true)
        lateinit var view: View
        val lyrics = LyricsState(c.lyrics, song, c.scope)
        compose.setContent {
            view = LocalView.current
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c) {
                    if (immersive) ImmersivePlayer(
                        song, canvas = null, canvasSaved = false, isPlaying = false, lyricsState = lyrics, covered = false,
                        onExit = {}, onLyricsTiming = {}, onLyricsSource = {}, onSongOptions = {}, onCollapse = {},
                    )
                }
            }
        }
        fun windowKeepsOn() = compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
        compose.runOnIdle {
            assertTrue("the screen stays on in immersive mode", windowKeepsOn())
            view.keepScreenOn = true // the player's own, for the lyrics
        }
        immersive = false
        compose.runOnIdle {
            assertTrue("the player's hold is left alone", view.keepScreenOn)
            assertTrue("immersive mode lets its own go", !windowKeepsOn())
        }
    }

    /** B10: a song with no cover kept the last song's blurred colors behind the player. */
    @Test fun aSongWithNoCoverDropsTheLastSongsColors() {
        var mesh by mutableStateOf<ArtworkMesh?>(ArtworkMesh(solid(android.graphics.Color.RED, 32).asImageBitmap()))
        compose.setContent { PrismTheme(AppSettings(), artworkColor = null) { ArtworkMeshBackdrop(mesh, Modifier.fillMaxSize()) } }
        fun red(): Float {
            val shot = compose.onRoot().captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
            return shot.getColor(shot.width / 2, shot.height / 4).red()
        }
        settle()
        assertTrue("the first cover's color shows: ${red()}", red() > 0.5f)
        mesh = null
        settle()
        assertTrue("its color is gone: ${red()}", red() < 0.2f)
    }

    /** B11: one dropped request and the blurred cover stayed missing for the whole song. */
    @Test fun theBlurredCoverIsAskedForAgain() {
        var asked = 0
        val app = RuntimeEnvironment.getApplication()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(app).components {
                add(Interceptor { chain: Interceptor.Chain ->
                    (if (asked++ == 0) ErrorResult(null, chain.request, java.io.IOException("dropped"))
                    else SuccessResult(solid(android.graphics.Color.RED, 64).asImage(), chain.request, DataSource.MEMORY)) as ImageResult
                })
            }.build(),
        )
        var image: ImageBitmap? = null
        compose.setContent { image = rememberFullArtworkBlur("https://example.com/audit191-blur.jpg") }
        settle()
        Thread.sleep(300); settle()
        assertNotNull("made on the second try (asked $asked times)", image)
    }

    /** B12: a swipe the system took away left the card off center; and on a sharp screen a small slip skipped. */
    @Test fun theMiniPlayersSidewaysSwipeGoesBackWhenCancelledAndTakesARealSwipe() {
        val done = mutableListOf<PlayerGesture>()
        compose.setContent {
            val settings = AppSettings()
            PrismTheme(settings, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalAppSettings provides settings) {
                    MiniPlayerCard(
                        song, playing = false, position = mutableStateOf(0L), length = { 1000L },
                        onOpen = {}, onPlayPause = {}, onPrevious = {}, onNext = {}, onGesture = { done += it },
                        mark = Modifier.testTag("mini"),
                    )
                }
            }
        }
        fun left() = compose.onNodeWithText("Title", useUnmergedTree = true).getUnclippedBoundsInRoot().left
        settle()
        val rest = left()
        compose.onNodeWithTag("mini").performTouchInput {
            down(center)
            repeat(8) { moveBy(Offset(-20.dp.toPx(), 0f)) }
            cancel()
        }
        settle()
        assertEquals("back in the middle", rest.value, left().value, 0.5f)
        // Some 40 dp past the slop (160 px here: over the old 140 px mark).
        fun swipe(dp: Int) {
            compose.onNodeWithTag("mini").performTouchInput {
                down(center)
                moveBy(Offset(-viewConfiguration.touchSlop, 0f))
                moveBy(Offset(-dp.dp.toPx(), 0f))
                up()
            }
            settle()
        }
        swipe(40)
        assertEquals("a small slip does nothing", emptyList<PlayerGesture>(), done)
        swipe(90)
        assertEquals(listOf(PlayerGesture.NEXT), done)
    }

    /** C7: the blurred cover is left unmade only when nothing shows it, the lyrics page's own background counted. */
    @Test fun theBlurredCoverIsMadeForTheLyricsPagesOwnBackground() {
        assertTrue(showsCoverBlur(PlayerBackground.BLACK, LyricsBackground.BLUR))
        assertTrue(showsCoverBlur(PlayerBackground.GRADIENT, LyricsBackground.CANVAS))
        assertTrue(showsCoverBlur(PlayerBackground.MESH, LyricsBackground.PLAYER))
        assertFalse(showsCoverBlur(PlayerBackground.BLACK, LyricsBackground.PLAYER))
    }

    /** B13: "Stretch" changed while a clip played was undone by the next frame, placed the old way. */
    @Test fun stretchChangedWhileAClipPlaysStays() {
        val app = RuntimeEnvironment.getApplication()
        val url = "file:///data/canvas/clips/audit191.mp4"
        val real = ExoPlayer.Builder(app).build().also { player = it }
        // The canvas takes this parked player, so its listener can be told the video's size (nothing is decoded here).
        val listeners = mutableListOf<Player.Listener>()
        val spy = java.lang.reflect.Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
            if (method.name == "addListener") listeners += args[0] as Player.Listener
            try { method.invoke(real, *(args ?: emptyArray())) } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
        } as ExoPlayer
        CanvasPlayers.give(CanvasPlayers.Held(spy, CanvasPlayers.Source().apply { clip = url }))
        var stretch by mutableStateOf(false)
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            PrismTheme(AppSettings(), artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c) {
                    CanvasPlayer(CanvasArtwork(url), saved = false, isPlaying = false, modifier = Modifier.fillMaxSize(), stretch = stretch)
                }
            }
        }
        compose.waitForIdle()
        fun find(v: View): TextureView? = v as? TextureView ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        val tv = requireNotNull(find(view.rootView)) { "no video view" }
        compose.runOnIdle { listeners.forEach { it.onVideoSizeChanged(VideoSize(1920, 1080)) } }
        fun placed() = FloatArray(9).also { tv.getTransform(Matrix()).getValues(it) }
        val cropped = compose.runOnIdle { placed() }
        stretch = true
        val stretched = compose.runOnIdle { placed() }
        assertTrue("a wide video in a tall view is cropped, then stretched", !cropped.contentEquals(stretched))
        compose.runOnIdle { tv.surfaceTextureListener!!.onSurfaceTextureSizeChanged(SurfaceTexture(0), tv.width, tv.height) }
        assertArrayEquals("still stretched after the view's own call", stretched, compose.runOnIdle { placed() }, 0.001f)
    }
}
