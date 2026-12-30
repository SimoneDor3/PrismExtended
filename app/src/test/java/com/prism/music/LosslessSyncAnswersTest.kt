package com.prism.music

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** 1.9.1 audit: a sync that couldn't ask YouTube Music, or a scan without the files, isn't an answer about them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LosslessSyncAnswersTest {
    private val app = RuntimeEnvironment.getApplication()
    private val made = lazy { AppContainer(app) }
    private val container by made
    private val links get() = app.getSharedPreferences("lossless_links", 0)
    private val misses get() = app.getSharedPreferences("lossless_misses", 0)

    /** The phone's media store, with [files] (id to MIME type) in it. */
    class FakeMedia : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
            val columns = projection ?: arrayOf(MediaStore.Audio.Media._ID)
            return MatrixCursor(columns).apply {
                for ((id, mime) in files) if (args != null && mime in args) addRow(columns.map { c ->
                    when (c) {
                        MediaStore.Audio.Media._ID -> id
                        MediaStore.Audio.Media.TITLE -> "Song $id"
                        MediaStore.Audio.Media.ARTIST -> "Artist"
                        MediaStore.Audio.Media.DURATION -> 200_000L
                        MediaStore.Audio.Media.MIME_TYPE -> mime
                        MediaStore.Audio.Media.SIZE -> 8_000_000L
                        MediaStore.Audio.Media.DISPLAY_NAME -> "song$id"
                        MediaStore.Audio.Media.DATE_MODIFIED -> 1L
                        "bitrate" -> 320_000L
                        "samplerate" -> 44_100
                        else -> null
                    }
                })
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

        companion object { @Volatile var files: Map<Long, String> = emptyMap() }
    }

    private fun uri(id: Long) = "${MediaStore.Audio.Media.EXTERNAL_CONTENT_URI}/$id"

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!ok()) {
            assertTrue("never: $what", System.currentTimeMillis() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    private fun kinds(lossless: Boolean, own: Boolean) {
        container.settings.setLossless(lossless)
        container.settings.setLosslessLocal(lossless)
        container.settings.setOwnLossyFiles(own)
        until("settings") { container.settings.current.let { it.lossless == lossless && it.losslessLocal == lossless && it.sound.ownLossyFiles == own } }
    }

    @Before fun media() { Robolectric.buildContentProvider(FakeMedia::class.java).create("media") }

    @After fun clear() {
        // The settings store is shared with the JVM's other tests.
        val d = com.prism.music.data.prefs.AppSettings()
        if (made.isInitialized()) runCatching {
            container.settings.setLossless(d.lossless)
            container.settings.setLosslessLocal(d.losslessLocal)
            container.settings.setOwnLossyFiles(d.sound.ownLossyFiles)
            until("as it was") { container.settings.current.let { it.lossless == d.lossless && it.losslessLocal == d.losslessLocal && it.sound.ownLossyFiles == d.sound.ownLossyFiles } }
        }
        made.closeAfterTest()
        FakeMedia.files = emptyMap()
    }

    /** A lookup that failed put the file off for a week, and with the connection gone each of up to 300 was tried. */
    @Test fun aLookupThatFailedIsTriedAgainAtTheNextSync() {
        FakeMedia.files = (1L..5L).associateWith { "audio/flac" }
        val asked = AtomicInteger()
        container.losslessSync.lookUpForTest = { asked.incrementAndGet(); throw IOException("no connection") }
        kinds(lossless = true, own = false)
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_AUDIO)
        runBlocking { container.losslessSync.sync() }
        assertTrue("none is put off: ${misses.all}", misses.all.isEmpty())
        // Prism's own sync may have come by as well: three each time.
        assertTrue("stops asking after three: $asked", asked.get() > 0 && asked.get() % 3 == 0)

        container.losslessSync.lookUpForTest = { t -> if (t.title == "Song 5") null else Song("id ${t.title}", t.title) }
        runBlocking { container.losslessSync.sync() }
        assertEquals("all but one are found", (1L..4L).map(::uri).toSet(), links.all.keys)
        assertEquals("the one YouTube Music doesn't have waits a week", setOf(uri(5)), misses.all.keys)
        assertEquals((1..4).map { "id Song $it" }.toSet(), container.losslessSync.songs.value.keys)
    }

    /** With the card out (or the scan failed), every match was thrown away and looked up anew afterwards. */
    @Test fun matchesStayWhileNoFileOfTheirKindIsThere() {
        val song = InnerTube.json.encodeToString(Song.serializer(), Song("a", "A"))
        links.edit().putString(uri(8), song).putString(uri(9), song).commit()
        misses.edit().putLong(uri(7), 1L).commit()
        FakeMedia.files = mapOf(1L to "audio/mpeg")
        kinds(lossless = true, own = true)
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_AUDIO)
        runBlocking { container.losslessSync.sync(lookUp = false) }
        assertEquals("the scan ran", listOf("audio/mpeg"), container.localLossless.tracks.map { it.mime })
        assertEquals("kept", setOf(uri(8), uri(9)), links.all.keys)
        assertTrue(misses.contains(uri(7)))
        assertFalse("but not shown", "a" in container.losslessSync.songs.value)

        // Lossless files are there: one that isn't has been deleted.
        FakeMedia.files = mapOf(1L to "audio/mpeg", 9L to "audio/flac")
        runBlocking { container.losslessSync.sync(lookUp = false) }
        assertEquals(setOf(uri(9)), links.all.keys)
        assertFalse(misses.contains(uri(7)))
        assertTrue("a" in container.losslessSync.songs.value)
    }
}
