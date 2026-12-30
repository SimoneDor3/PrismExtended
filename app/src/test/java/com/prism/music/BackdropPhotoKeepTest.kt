package com.prism.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.prism.music.ui.screens.dropOldPhotos
import com.prism.music.ui.screens.sameOnEveryScreen
import com.prism.music.ui.screens.savePhoto
import com.prism.music.ui.theme.BackdropScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.9.1 audit: your own photo as a background: earlier pictures, rotation, size and the "every screen" switch. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BackdropPhotoKeepTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dir get() = File(context.filesDir, "backdrops").apply { mkdirs() }

    private fun file(name: String) = File(dir, name).apply { writeText("x") }

    @Test fun aPictureAnotherScreenStillShowsIsNotDeleted() {
        val shared = file("all-1.jpg")
        val old = file("all-2.jpg")
        val header = file("home-header-3.jpg")
        val oldHome = file("home-4.jpg")
        dropOldPhotos(context, "all", listOf("PHOTO|${shared.absolutePath}", "WAVES"))
        assertTrue(shared.exists())
        assertFalse(old.exists())
        // "home" must not take the header's picture with it.
        dropOldPhotos(context, "home", emptyList())
        assertTrue(header.exists())
        assertFalse(oldHome.exists())
    }

    private fun photo(width: Int, height: Int, orientation: Int? = null): Uri {
        val f = File(context.cacheDir, "in-$width-$height.jpg")
        f.outputStream().use { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it) }
        if (orientation != null) ExifInterface(f.absolutePath).apply { setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString()); saveAttributes() }
        return Uri.fromFile(f)
    }

    private fun sizeOf(f: File) = BitmapFactory.decodeFile(f.absolutePath).let { it.width to it.height }

    @Test fun aPickedPhotoIsStoredUprightAndAtMost1600() {
        val turned = savePhoto(context, photo(400, 200, ExifInterface.ORIENTATION_ROTATE_90), "player")!!
        assertEquals(200 to 400, sizeOf(turned))
        assertEquals(1600 to 800, sizeOf(savePhoto(context, photo(2400, 1200), "search")!!))
    }

    /** The screens say "Couldn't use that picture" on this null instead of doing nothing. */
    @Test fun aFileThatIsNoPictureGivesNothing() {
        val f = File(context.cacheDir, "not-a-picture.jpg").apply { writeText("hello") }
        org.junit.Assert.assertNull(savePhoto(context, Uri.fromFile(f), "player"))
    }

    @Test fun everyScreenStartsOnOnlyWhenTheScreensMatch() {
        assertTrue(sameOnEveryScreen(emptyMap()))
        assertTrue(sameOnEveryScreen(BackdropScreen.entries.associate { it.name to "WAVES" }))
        // One screen set, the others ambient: a new pick must not overwrite that screen's look unasked.
        assertFalse(sameOnEveryScreen(mapOf(BackdropScreen.HOME.name to "WAVES")))
    }
}
