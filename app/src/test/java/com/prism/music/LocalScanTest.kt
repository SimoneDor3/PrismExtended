package com.prism.music

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.prism.music.data.local.LocalLossless
import com.prism.music.data.local.LocalMusic
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.FileNotFoundException

/** The phone's music read again while it's in use (1.9.1 audit, dataBb B11 to B14): covers and the list stay, and follow the files. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, shadows = [LocalScanTest.Covers::class])
class LocalScanTest {
    class FileRow(val id: Long, val title: String, val albumId: Long, val modified: Long = 1)

    /** Android's list of music files. */
    class Media : ContentProvider() {
        @Volatile var rows: List<FileRow> = emptyList()
        /** Called before each answer; may throw. */
        @Volatile var answer: () -> Unit = {}
        @Volatile var asked = 0
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
            asked++
            answer()
            return MatrixCursor(projection!!).apply {
                rows.forEach { r ->
                    val row = mapOf(
                        "_id" to r.id, "title" to r.title, "artist" to "Nova", "album" to "Album ${r.albumId}", "album_id" to r.albumId,
                        "duration" to 200_000L, "track" to 1, "year" to 2020, "date_added" to 1L, "mime_type" to "audio/mpeg",
                        "_size" to 5_000_000L, "relative_path" to "Music/", "volume_name" to "external_primary", "date_modified" to r.modified,
                    )
                    addRow(projection.map { row.getValue(it) })
                }
            }
        }
        // Android has no artwork for these: their covers are in the files.
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = throw FileNotFoundException("$uri")
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    /** The cover in each file, by its address. */
    @Implements(MediaMetadataRetriever::class)
    class Covers {
        private var uri: Uri? = null
        @Implementation fun setDataSource(context: Context, uri: Uri) { this.uri = uri }
        @Implementation fun getEmbeddedPicture(): ByteArray? {
            read++
            check(uri !in broken)
            return covers[uri]
        }
        @Implementation fun extractMetadata(key: Int): String? = null
        @Implementation fun release() {}
        companion object {
            val covers = HashMap<Uri?, ByteArray>()
            val broken = HashSet<Uri?>()
            @Volatile var read = 0
        }
    }

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Job() + Dispatchers.IO)
    private lateinit var media: Media
    private val music by lazy { LocalMusic(app, scope) }

    @Before fun start() {
        media = Robolectric.buildContentProvider(Media::class.java).create("media").get()
        shadowOf(app).grantPermissions(LocalLossless.permission)
        Covers.covers.clear()
        Covers.broken.clear()
        Covers.read = 0
    }
    @After fun stop() = scope.cancel()

    private fun uri(id: Int) = Uri.parse("content://media/external/audio/media/$id")
    private fun cover(id: Int, bytes: String?) { if (bytes == null) Covers.covers.remove(uri(id)) else Covers.covers[uri(id)] = bytes.toByteArray() }
    private fun scan() = runBlocking { music.scan() }
    private fun shown(id: Int): String? = music.track("local:$id")?.song?.thumbnail?.let { File(Uri.parse(it).path!!).readText() }

    /** B11: every file copied to the phone made all the other covers go and come back. */
    @Test fun coversStayWhileTheFilesAreReadAgain() {
        media.rows = listOf(FileRow(1, "One", 11), FileRow(2, "Two", 12))
        cover(1, "cover one"); cover(2, "cover two"); cover(3, "cover three")
        scan()
        assertEquals("cover one", shown(1))
        val seen = ArrayList<List<LocalMusic.Track>>()
        val watch = scope.launch(Dispatchers.Unconfined) { music.tracks.collect { seen += it } }
        media.rows = listOf(FileRow(3, "Three", 13)) + media.rows
        scan()
        watch.cancel()
        assertEquals("cover three", shown(3))
        assertTrue(seen.size > 1)
        seen.forEach { list -> list.filter { it.song.id != "local:3" }.forEach { assertNotNull("${it.song.title} without its cover", it.song.thumbnail) } }
    }

    /** B12: a cover was read once per number, for good: a tag editor's new cover, or another file under the number, never showed. */
    @Test fun aChangedFilesCoverIsReadAgain() {
        media.rows = listOf(FileRow(1, "One", 11), FileRow(2, "Two", 0), FileRow(3, "Three", 0))
        cover(1, "old one"); cover(2, "old two")
        scan()
        assertEquals("old one", shown(1)); assertEquals("old two", shown(2)); assertNull(shown(3))
        val read = Covers.read
        scan()
        assertEquals("unchanged files aren't opened again", read, Covers.read)
        cover(1, "new one"); cover(2, null); cover(3, "new three")
        media.rows = listOf(FileRow(1, "One", 11, modified = 2), FileRow(2, "Two", 0, modified = 2), FileRow(3, "Three", 0, modified = 2))
        scan()
        assertEquals("new one", shown(1)); assertNull(shown(2)); assertEquals("new three", shown(3))
        assertArrayEquals("new one".toByteArray(), runBlocking { music.fullArt(11) }!!.readBytes())
    }

    /** A cover from before 1.9.1 shows until its file was read again, also when the file can't be. */
    @Test fun aCoverFromBeforeStaysUntilThereIsABetterOne() {
        val dir = File(app.filesDir, "artwork/local").apply { mkdirs() }
        File(dir, "a11.jpg").writeText("kept one"); File(dir, "a12.jpg").writeText("kept two")
        media.rows = listOf(FileRow(1, "One", 11), FileRow(2, "Two", 12))
        cover(1, "today's one"); Covers.broken += uri(2)
        scan()
        assertEquals("today's one", shown(1)); assertEquals("kept two", shown(2))
    }

    /** B13: a question Android didn't answer counted as "no music": the page went empty. */
    @Test fun aScanWithoutAnAnswerKeepsTheList() {
        media.rows = listOf(FileRow(1, "One", 11))
        scan()
        assertEquals(1, music.tracks.value.size)
        media.answer = { throw IllegalStateException("the media store is busy") }
        scan()
        assertEquals("the list stays", 1, music.tracks.value.size)
        assertEquals("the folders too", 1, music.folders.value.size)
        assertTrue(music.scanned.value)
        media.answer = {}
        media.rows = emptyList()
        scan()
        assertTrue("really gone", music.tracks.value.isEmpty())
    }

    /** B13: unanswered right at the start, Android is asked once more before the page says there's no music. */
    @Test fun aFirstScanWithoutAnAnswerIsTriedOnceMore() {
        media.rows = listOf(FileRow(1, "One", 11))
        media.answer = { if (media.asked == 1) throw IllegalStateException("not ready") }
        scan()
        assertFalse(music.scanned.value)
        val end = System.currentTimeMillis() + 15_000
        while (!music.scanned.value && System.currentTimeMillis() < end) Thread.sleep(50)
        assertEquals(1, music.tracks.value.size)
    }

    /** B14: a scan while a file played forgot which one, so a file that wouldn't decode was skipped, not streamed instead. */
    @Test fun aScanKeepsWhichFileASongPlaysFrom() {
        fun file(id: Int) = LocalLossless.Track(uri(id), "Hotel California", "Eagles", 391_000L, "audio/alac", 45_000_000L)
        val song = Song("eagles1", "Hotel California", listOf(ArtistRef("Eagles")), durationSec = 391)
        val files = LocalLossless(app).apply { use(listOf(file(7))) }
        assertEquals(file(7), files.match(song))
        files.use(listOf(file(8), file(7)))
        assertTrue("still known", files.setAside(song.id))
        assertEquals("the other copy plays", file(8), files.match(song))
        files.use(emptyList())
        assertFalse("its file is gone", files.setAside(song.id))
    }
}
