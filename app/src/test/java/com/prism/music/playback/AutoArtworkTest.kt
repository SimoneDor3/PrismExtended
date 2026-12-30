package com.prism.music.playback

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import com.prism.music.R
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Pictures for Android Auto ([ArtworkProvider]): everything goes to the car as a JPEG (YouTube's PNG mix covers were
 * left blank), and Prism's own tiles (Downloads had none, and the car drew a warning sign) draw with their corners
 * filled. The tiles are written to app/build/auto-tiles/ to look at.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class AutoArtworkTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun Bitmap.bytes(format: Bitmap.CompressFormat) = ByteArrayOutputStream().also { compress(format, 95, it) }.toByteArray()

    private fun isJpeg(b: ByteArray) = b.size > 2 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()

    @Test
    fun aJpegIsPassedOnAsItIs() {
        val jpeg = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }.bytes(Bitmap.CompressFormat.JPEG)
        assertArrayEquals(jpeg, asJpeg(jpeg))
    }

    @Test
    fun aPngBecomesAJpegOnAnOpaqueGround() {
        // A see-through PNG (as YouTube's "Liked Music" picture can be) goes on near-black, not on black-or-garbage.
        val png = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.TRANSPARENT) }.bytes(Bitmap.CompressFormat.PNG)
        val out = asJpeg(png)
        assertNotNull(out)
        assertTrue(isJpeg(out!!))
        val back = BitmapFactory.decodeByteArray(out, 0, out.size)
        assertEquals(40, back.width)
        assertTrue(Color.red(back.getPixel(20, 20)) < 40)
    }

    @Test
    fun somethingThatIsntAPictureGivesNothing() {
        assertNull(asJpeg("<html>Bad Request</html>".toByteArray()))
    }

    @Test
    fun prismsTilesDrawWithTheirCornersFilled() {
        val dir = File("build/auto-tiles").apply { mkdirs() }
        val tiles = mapOf(
            "ic_auto_downloads" to R.drawable.ic_auto_downloads,
            "ic_auto_liked" to R.drawable.ic_auto_liked,
            "ic_auto_playlist" to R.drawable.ic_auto_playlist,
            "ic_auto_shuffle" to R.drawable.ic_auto_shuffle,
            "ic_auto_dj" to R.drawable.ic_auto_dj,
            // I262 / I271: Made for you, Library and Library's Local files.
            "ic_auto_foryou" to R.drawable.ic_auto_foryou,
            "ic_auto_library" to R.drawable.ic_auto_library,
            "ic_auto_local" to R.drawable.ic_auto_local,
        )
        for ((name, id) in tiles) {
            val d = ContextCompat.getDrawable(context, id)!!
            val bitmap = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888)
            d.setBounds(0, 0, 288, 288)
            d.draw(Canvas(bitmap))
            val jpeg = asJpeg(bitmap.bytes(Bitmap.CompressFormat.PNG))!!
            assertTrue(isJpeg(jpeg))
            File(dir, "$name.jpg").writeBytes(jpeg)
            val back = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            // The corner (outside the rounded square) takes the tile's color, so no black corners in the car.
            val corner = back.getPixel(1, 1); val edge = back.getPixel(144, 4)
            val channels = listOf<(Int) -> Int>({ Color.red(it) }, { Color.green(it) }, { Color.blue(it) })
            assertTrue("$name corner", channels.all { f -> kotlin.math.abs(f(corner) - f(edge)) < 24 })
        }
    }

    private fun provider() = org.robolectric.Robolectric.buildContentProvider(ArtworkProvider::class.java).create().get()
    private val kept get() = File(context.cacheDir, "auto_art2").apply { mkdirs() }

    /** Audit B6: only YouTube's own picture servers, not any name that ends the same. */
    @Test
    fun onlyTheRealPictureServersAreRead() {
        val provider = provider()
        // Both already kept, so nothing goes to the network.
        fun opens(url: String): Boolean {
            val name = java.security.MessageDigest.getInstance("SHA-1").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
            File(kept, "$name.jpg").writeBytes(byteArrayOf(1))
            return provider.openFile(ArtworkProvider.contentUri(url), "r")?.also { it.close() } != null
        }
        assertTrue(opens("https://i.ytimg.com/x.jpg"))
        assertTrue(opens("https://lh3.googleusercontent.com/x"))
        assertEquals(false, opens("https://evilytimg.com/x.jpg"))
    }

    /** Audit B6: the pictures kept for the car have a limit, and the oldest go first. */
    @Test
    fun theKeptPicturesHaveALimit() {
        val files = (1..3).map { n ->
            File(kept, "old$n.jpg").also { f ->
                java.io.RandomAccessFile(f, "rw").use { it.setLength(15L * 1024 * 1024) }
                f.setLastModified(1_700_000_000_000L + n * 60_000L)
            }
        }
        provider().openFile(ArtworkProvider.contentUri(ArtworkProvider.RES + "ic_auto_library"), "r")!!.close()
        assertEquals("the oldest went", false, files[0].exists())
        assertTrue("the newest stayed", files[2].exists())
        val left = kept.listFiles().orEmpty()
        assertTrue(left.sumOf { it.length() } <= ArtworkProvider.CACHE_BYTES)
        assertTrue("and the one just made", left.any { it.name != "old2.jpg" && it.name != "old3.jpg" })
    }

    /** #900: the car colors a tab icon by its see-through parts; the filled tiles came out as four white squares. */
    @Test
    fun theRootsTabsAreWhiteLinesOnNothing() {
        val provider = org.robolectric.Robolectric.buildContentProvider(ArtworkProvider::class.java).create().get()
        val dir = File("build/auto-tiles").apply { mkdirs() }
        for (name in listOf("home", "foryou", "recent", "library").map { "ic_auto_tab_$it" }) {
            val uri = ArtworkProvider.contentUri(ArtworkProvider.RES + name)
            assertEquals("$name type", "image/png", provider.getType(uri))
            val bytes = java.io.FileInputStream(provider.openFile(uri, "r")!!.fileDescriptor).use { it.readBytes() }
            File(dir, "$name.png").writeBytes(bytes)
            val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            val pixels = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
            for ((x, y) in listOf(0 to 0, b.width - 1 to 0, 0 to b.height - 1, b.width - 1 to b.height - 1)) assertEquals("$name corner", 0, Color.alpha(b.getPixel(x, y)))
            val drawn = pixels.filter { Color.alpha(it) > 200 }
            assertTrue("$name is drawn as lines: ${drawn.size} of ${pixels.size}", drawn.size > pixels.size / 50 && drawn.size < pixels.size / 3)
            assertTrue("$name is white", drawn.all { Color.red(it) > 240 && Color.green(it) > 240 && Color.blue(it) > 240 })
        }
        assertEquals("a tile stays a JPEG", "image/jpeg", provider.getType(ArtworkProvider.contentUri(ArtworkProvider.RES + "ic_auto_library")))
    }
}
