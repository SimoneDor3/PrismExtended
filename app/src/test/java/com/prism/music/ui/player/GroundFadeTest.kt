package com.prism.music.ui.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.PlayerBackground
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * 1.9.1: the blurred cover fades in over the player's background (the lyrics or the queue opening) without a full-screen
 * picture of its own: some 10 MB on a 1080 x 2340 phone, which Android kept for about 10 s. (That the mesh going needs
 * none either can't be seen here, a plain canvas always asks for one: measured on a phone.)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-mdpi")
class GroundFadeTest {
    @get:Rule val compose = createComposeRule()

    /** Counts the off-screen pictures drawing asks for. */
    private class Counting(b: Bitmap) : Canvas(b) {
        var layers = 0
        override fun saveLayer(l: Float, t: Float, r: Float, b: Float, paint: Paint?): Int { layers++; return super.saveLayer(l, t, r, b, paint) }
        override fun saveLayer(bounds: RectF?, paint: Paint?): Int { layers++; return super.saveLayer(bounds, paint) }
        override fun saveLayerAlpha(l: Float, t: Float, r: Float, b: Float, alpha: Int): Int { layers++; return super.saveLayerAlpha(l, t, r, b, alpha) }
        override fun saveLayerAlpha(bounds: RectF?, alpha: Int): Int { layers++; return super.saveLayerAlpha(bounds, alpha) }
    }

    private fun picture(seed: Int, size: Int) = kotlin.random.Random(seed).let { r ->
        val few = Bitmap.createBitmap(IntArray(36) { (0xFF shl 24) or (r.nextInt(30, 200) shl 16) or (r.nextInt(30, 200) shl 8) or r.nextInt(30, 200) }, 6, 6, Bitmap.Config.ARGB_8888)
        Bitmap.createScaledBitmap(few, size, size, true).asImageBitmap()
    }

    /** The blurred cover as it was made up to 1.9.0. */
    @androidx.compose.runtime.Composable
    private fun AsItWas(cover: androidx.compose.ui.graphics.ImageBitmap) = Box(Modifier.fillMaxSize().background(PlayerFallbackBackdrop)) {
        androidx.compose.foundation.Image(
            androidx.compose.ui.graphics.painter.BitmapPainter(cover), null, contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = 1.15f; scaleY = 1.15f },
        )
        val black = androidx.compose.ui.graphics.Color.Black
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(0f to black.copy(alpha = 0.34f), 0.55f to black.copy(alpha = 0.48f), 1f to black.copy(alpha = 0.64f)))
        }
    }

    private lateinit var view: android.view.View

    private fun drawn(): Pair<Bitmap, Int> {
        compose.waitForIdle()
        val b = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        val c = Counting(b)
        compose.runOnUiThread { view.draw(c) }
        return b to c.layers
    }

    private fun settle() = repeat(14) { compose.mainClock.advanceTimeBy(120); Thread.sleep(20); compose.waitForIdle() }

    /** Not in one go once it's in: that isn't dithered, and its soft colors showed as bands on a phone. */
    @Test fun atRestTheBlurredCoverIsDrawnExactlyAsItWas() {
        val cover = picture(5, 128)
        var isNow by mutableStateOf(true)
        compose.setContent {
            view = LocalView.current
            if (isNow) FullArtworkBlurBackdrop(cover) else AsItWas(cover)
        }
        settle()
        val now = drawn().first
        isNow = false
        assertTrue("the same picture", now.sameAs(drawn().first))
    }

    /** In one go (as it fades), the cover and its darkening look as they did drawn one over the other. */
    @Test fun theBlurredCoverInOneGoLooksAsItDid() {
        val cover = picture(5, 128)
        var oneGo by mutableStateOf(true)
        compose.setContent {
            view = LocalView.current
            if (oneGo) FullArtworkBlurBackdrop(cover, alpha = 0.9999f) else AsItWas(cover)
        }
        settle()
        val now = drawn().first
        oneGo = false
        val was = drawn().first
        // Rounded once instead of twice, so a step or two apart here and there, but no lighter, darker or tinted.
        var most = 0; var sum = 0L; var shift = 0L; var n = 0
        for (y in 0 until now.height) for (x in 0 until now.width) {
            val a = now.getPixel(x, y); val b = was.getPixel(x, y)
            for (sh in intArrayOf(16, 8, 0)) { val d = ((a shr sh) and 0xFF) - ((b shr sh) and 0xFF); most = maxOf(most, abs(d)); sum += abs(d); shift += d; n++ }
        }
        println("in one go: mean ${sum / n.toDouble()}, shift ${shift / n.toDouble()}, largest $most")
        assertTrue("${sum / n.toDouble()} off on average", sum / n.toDouble() <= 1.0)
        assertTrue("shifted by ${shift / n.toDouble()}", abs(shift / n.toDouble()) <= 0.5)
        assertTrue("a pixel is $most off", most <= 6)
    }

    @Test fun theBlurredCoverComingInAsksForNoPictureOfItsOwnAndLooksTheSame() {
        var open by mutableFloatStateOf(0f)
        val mesh = ArtworkMesh(picture(1, 32)); val cover = picture(2, 128)
        compose.setContent {
            view = LocalView.current
            Box(Modifier.fillMaxSize().background(PlayerFallbackBackdrop)) {
                PlayerGround(PlayerBackground.MESH, AppSettings(meshSpeed = 0f), wide = false, covered = false, mesh, null, cover, null, open, seam = 0.dp)
            }
        }
        settle()
        val closed = drawn().first
        open = 1f; settle()
        val opened = drawn().first
        for (at in listOf(0.2f, 0.5f, 0.8f)) {
            open = at
            val (now, layers) = drawn()
            // (The one is the mesh's; it was two with the cover's.)
            assertTrue("$layers off-screen pictures at $at", layers <= 1)
            // As two pictures drawn one over the other: the mesh going, then the blurred cover coming.
            val base = PlayerFallbackBackdrop
            var most = 0f
            for (y in 0 until now.height step 7) for (x in 0 until now.width step 7) {
                val a = closed.getColor(x, y); val b = opened.getColor(x, y); val n = now.getColor(x, y)
                fun want(m: Float, l: Float, g: Float) = l * at + (1 - at) * (m * (1 - at) + g * at)
                most = maxOf(most, abs(n.red() - want(a.red(), b.red(), base.red)), abs(n.green() - want(a.green(), b.green(), base.green)), abs(n.blue() - want(a.blue(), b.blue(), base.blue)))
            }
            assertTrue("at $at a pixel is ${most * 255} off", most * 255 <= 3f)
        }
    }

    /** Below Android 12 the mesh is drawn in parts, its darkening over it: it fades as one picture, no brighter than before. */
    @Test @Config(sdk = [30]) fun aMeshDrawnInPartsFadesAsOnePicture() {
        var a by mutableFloatStateOf(1f)
        val mesh = ArtworkMesh(picture(1, 32))
        compose.setContent {
            Box(Modifier.fillMaxSize().background(PlayerFallbackBackdrop)) { ArtworkMeshBackdrop(mesh, alpha = { a }) }
        }
        fun shot() = compose.onRoot().captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
        settle()
        val whole = shot()
        a = 0.5f; compose.waitForIdle()
        val half = shot()
        val base = PlayerFallbackBackdrop
        var most = 0f
        for (y in 0 until half.height step 7) for (x in 0 until half.width step 7) {
            val w = whole.getColor(x, y); val h = half.getColor(x, y)
            most = maxOf(most, abs(h.red() - (w.red() + base.red) / 2), abs(h.green() - (w.green() + base.green) / 2), abs(h.blue() - (w.blue() + base.blue) / 2))
        }
        assertTrue("a pixel is ${most * 255} off", most * 255 <= 2f)
    }
}
