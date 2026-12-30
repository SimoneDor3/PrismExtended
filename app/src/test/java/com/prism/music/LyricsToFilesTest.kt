package com.prism.music

import android.app.Activity
import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import com.prism.music.data.db.LyricsEntity
import com.prism.music.data.local.EmbeddedLyrics
import com.prism.music.data.local.LocalMusic
import com.prism.music.data.local.LyricsTags
import com.prism.music.data.local.LyricsToFiles
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.LyricsSource
import com.prism.music.ui.components.LyricsToFilesHost
import com.prism.music.ui.theme.LocalContainer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Lyrics saved into the listener's own files (1.9.1 audit, dataBb B1, B2, B6, B10): whatever goes wrong, a song's file
 * is its old self or the whole new one, with its audio, cover and every other tag. Real small files, over a stand-in
 * for Android's media store.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LyricsToFilesTest {
    /** Android's media store, for the few files a test puts in it. */
    class Media : ContentProvider() {
        val files = HashMap<Uri, File>()
        /** Called as a file is opened for reading. */
        @Volatile var opened: () -> Unit = {}
        override fun onCreate() = true
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            check(mode == "r") { "written through $mode" }
            opened()
            return ParcelFileDescriptor.open(files[uri] ?: throw FileNotFoundException("$uri"), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun getType(uri: Uri) = "audio/mpeg"
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
        /** Android's permission question, as something that can be launched. */
        override fun call(authority: String, method: String, arg: String?, extras: Bundle?) = Bundle().apply {
            putParcelable("result", PendingIntent.getActivity(RuntimeEnvironment.getApplication(), 0, Intent("ask"), PendingIntent.FLAG_IMMUTABLE))
        }
    }

    /** One moment of a save: the song's file, and Prism's working copies. */
    private class Moment(val song: ByteArray, val work: Map<String, ByteArray>)

    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val compose = createComposeRule()

    private val app = RuntimeEnvironment.getApplication()
    private val made = lazy { AppContainer(app) }
    private val c by made
    @After fun close() = made.closeAfterTest()

    private lateinit var media: Media
    @Before fun media() { media = Robolectric.buildContentProvider(Media::class.java).create("media").get() }

    private val work = File(app.filesDir, "lyrics-tags")
    private val text = "[00:00.10]Far light\n[00:00.30]Hafenlicht über dem Wasser"

    /** Called as a song's file is opened to be written; may throw. */
    @Volatile private var onOpen: (Uri) -> Unit = {}
    /** Called before each piece is written into it, and after the last; may throw. */
    @Volatile private var onWrite: (Uri) -> Unit = {}

    private fun uri(id: Int) = Uri.parse("content://media/external/audio/media/$id")

    /** Puts a song with [bytes] in the phone's music. */
    private fun put(id: Int, bytes: ByteArray): File {
        val f = tmp.newFile().apply { writeBytes(bytes) }
        media.files[uri(id)] = f
        shadowOf(app.contentResolver).registerOutputStreamSupplier(uri(id)) {
            onOpen(uri(id))
            val to = FileOutputStream(f)
            object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()))
                override fun write(b: ByteArray, off: Int, len: Int) {
                    var at = off
                    while (at < off + len) {
                        onWrite(uri(id))
                        val n = minOf(1500, off + len - at)
                        to.write(b, at, n)
                        at += n
                    }
                    onWrite(uri(id))
                }
                override fun close() = to.close()
            }
        }
        return f
    }

    private fun item(id: Int, kind: LyricsTags.Kind) =
        LyricsToFiles.Item(LyricsToFiles.Target(Song("local:$id", "Lantern", listOf(ArtistRef("Nova"))), uri(id), kind), text)

    private fun files() = LyricsToFiles(app, c)
    private fun write(vararg items: LyricsToFiles.Item) = runBlocking { files().write(items.toList()) }
    private fun recover() = runBlocking { files().recover() }
    private fun copies() = work.listFiles().orEmpty().map { it.name }
    private fun res(name: String) = javaClass.getResource("/lyrics-tags/$name")!!.readBytes()

    // ---- what's in a file, besides its lyrics ----

    private fun u32(b: ByteArray, p: Int) = (0..3).fold(0) { v, i -> (v shl 8) or (b[p + i].toInt() and 0xFF) }
    private fun safe(b: ByteArray, p: Int) = (0..3).fold(0) { v, i -> (v shl 7) or (b[p + i].toInt() and 0x7F) }
    private fun bytes(v: Int, bits: Int) = (3 downTo 0).map { (v shr (it * bits) and ((1 shl bits) - 1)).toByte() }.toByteArray()
    private fun ByteArray.part(from: Int, n: Int) = String(this, from, n, Charsets.ISO_8859_1)

    /** An ID3v2 tag's frames as "name + flags + content", in order. */
    private fun frames(b: ByteArray, plain: Boolean = false): List<String> {
        val end = 10 + safe(b, 6)
        val out = ArrayList<String>()
        var p = 10
        while (p + 10 <= end && b[p].toInt() != 0) {
            val n = if (b[3].toInt() == 4 && !plain) safe(b, p + 4) else u32(b, p + 4)
            out += b.part(p, 4) + b.part(p + 8, 2 + n)
            p += 10 + n
        }
        return out
    }

    /** [b] (2.4) with its sizes as some taggers write them: plain, not syncsafe. Read the other way, its first frame ends on a zero. */
    private fun withPlainSizes(b: ByteArray): ByteArray {
        val all = listOf("PRIV\u0000\u0000" + "Tagger\u0000" + "\u0000".repeat(300)) + frames(b)
        var body = ByteArray(0)
        for (f in all) {
            val raw = f.toByteArray(Charsets.ISO_8859_1)
            body += raw.copyOf(4) + bytes(raw.size - 6, 8) + raw.copyOfRange(4, raw.size)
        }
        body += ByteArray(20)
        return b.copyOf(6) + bytes(body.size, 7) + body + b.copyOfRange(10 + safe(b, 6), b.size)
    }

    /** A FLAC's comments may stand before or after its cover. */
    private fun List<String>.inAnyBlockOrder(kind: LyricsTags.Kind) = if (kind == LyricsTags.Kind.FLAC) sorted() else this

    /** Everything a listener would miss: the audio, and every tag but the lyrics and empty padding. */
    private fun rest(b: ByteArray, kind: LyricsTags.Kind, plain: Boolean = false): List<String> {
        val out = ArrayList<String>()
        when (kind) {
            LyricsTags.Kind.MP3 -> {
                frames(b, plain).filterNotTo(out) { it.startsWith("USLT") }
                out += b.part(10 + safe(b, 6), b.size - 10 - safe(b, 6))
            }
            LyricsTags.Kind.FLAC -> {
                var p = 4
                do {
                    val last = b[p] < 0
                    val type = b[p].toInt() and 0x7F
                    val n = u32(b, p) and 0xFFFFFF
                    if (type == 4) {
                        fun le(q: Int) = Integer.reverseBytes(u32(b, q))
                        var q = p + 8 + le(p + 4)
                        val count = le(q)
                        q += 4
                        repeat(count) { b.part(q + 4, le(q)).let { if (!it.startsWith("LYRICS=")) out += it }; q += 4 + le(q) }
                    } else if (type != 1) out += "$type:" + b.part(p + 4, n)
                    p += 4 + n
                } while (!last)
                out += b.part(p, b.size - p)
            }
            LyricsTags.Kind.M4A -> {
                fun walk(from: Int, end: Int, inTags: Boolean) {
                    var p = from
                    while (p + 8 <= end) {
                        val n = u32(b, p)
                        val name = b.part(p + 4, 4)
                        if (inTags) { if (name != "\u00A9lyr") out += b.part(p, n) }
                        else when (name) {
                            "mdat" -> out += b.part(p, n)
                            "moov", "udta" -> walk(p + 8, p + n, false)
                            "meta" -> walk(p + 12, p + n, false)
                            "ilst" -> walk(p + 8, p + n, true)
                        }
                        p += n
                    }
                }
                walk(0, b.size, false)
            }
        }
        assertTrue("audio and tags found", out.size > 1)
        return out
    }

    private fun lyricsIn(f: File) = java.io.RandomAccessFile(f, "r").use { EmbeddedLyrics.read(it.channel) }

    private fun moment(song: File) = Moment(song.readBytes(), work.listFiles().orEmpty().associate { it.name to it.readBytes() })
    private fun goBackTo(m: Moment, song: File) {
        song.writeBytes(m.song)
        work.deleteRecursively()
        work.mkdirs()
        m.work.forEach { (name, bytes) -> File(work, name).writeBytes(bytes) }
    }
    private fun watched(song: File, run: () -> Unit): List<Moment> {
        val seen = ArrayList<Moment>()
        media.opened = { seen += moment(song) }
        onWrite = { seen += moment(song) }
        run()
        media.opened = {}
        onWrite = {}
        return seen
    }

    /** B1: a save into [old], then Prism killed at each of its steps: the file is whole again after the next start. */
    private fun savedAndKilledAnywhere(name: String, old: ByteArray, kind: LyricsTags.Kind, plain: Boolean = false) {
        val song = put(1, old)
        val moments = ArrayList(watched(song) { assertEquals("$name saved", 1, write(item(1, kind))) })
        val new = song.readBytes()
        File("build/lyrics-files").apply { mkdirs() }.resolve(name).writeBytes(new)
        assertEquals("$name: the lyrics", text, lyricsIn(song))
        assertEquals("$name: audio, cover and other tags", rest(old, kind, plain).inAnyBlockOrder(kind), rest(new, kind).inAnyBlockOrder(kind))
        assertTrue("$name: no copies left", copies().isEmpty())

        // Killed while tidying up (the note goes first, then the copies), and just before the note was in place.
        val last = moments.last()
        val note = last.work.keys.single { it.endsWith(".uri") }
        var left = last.work - note
        while (left.isNotEmpty()) { moments += Moment(last.song, left); left = left - left.keys.first() }
        moments += Moment(old, last.work - note + (note.removeSuffix(".uri") + ".tmp" to last.work.getValue(note)))
        // Cut off at just the size the original had.
        if (new.size > old.size) moments += Moment(new.copyOf(old.size), last.work)
        assertTrue("$name: some moments have the file cut short", moments.count { it.song.size < old.size } >= 3)
        for ((i, m) in moments.withIndex()) {
            goBackTo(m, song)
            recover()
            val now = song.readBytes()
            assertTrue("$name: whole after a kill at step $i (${m.song.size} bytes then, ${now.size} now)", now.contentEquals(old) || now.contentEquals(new))
            assertTrue("$name: no copies left after step $i", copies().isEmpty())
        }

        // Killed once more while the original goes back.
        goBackTo(moments.first { it.song.size in 1 until old.size && note in it.work }, song)
        val again = watched(song) { recover() }
        assertTrue(again.size > 4)
        for ((i, m) in again.withIndex()) {
            goBackTo(m, song)
            recover()
            assertArrayEquals("$name: the original after a second kill at step $i", old, song.readBytes())
        }
    }

    @Test fun mp3With23Tag() = savedAndKilledAnywhere("v23.mp3", res("v23.mp3"), LyricsTags.Kind.MP3)
    @Test fun mp3With24Tag() = savedAndKilledAnywhere("v24.mp3", res("v24.mp3"), LyricsTags.Kind.MP3)

    /** B6: read as syncsafe, the first frame of 128 bytes or more ended the tag early, and the cover after it was lost. */
    @Test fun mp3With24TagOfPlainSizes() =
        savedAndKilledAnywhere("plain24.mp3", withPlainSizes(res("v24.mp3")), LyricsTags.Kind.MP3, plain = true)

    @Test fun flac() = savedAndKilledAnywhere("song.flac", res("song.flac"), LyricsTags.Kind.FLAC)
    @Test fun m4aWithTagsInFront() = savedAndKilledAnywhere("front.m4a", res("front.m4a"), LyricsTags.Kind.M4A)
    @Test fun m4aWithTagsAtTheEnd() = savedAndKilledAnywhere("end.m4a", res("end.m4a"), LyricsTags.Kind.M4A)

    /** B6: what comes after a frame with a wrong size would have been dropped. */
    @Test fun aTagThatCantBeFollowedIsLeftAlone() {
        // The title says it's empty, and its text starts with a zero, as padding does.
        val broken = res("v24.mp3").also { it[17] = 0; it[20] = 0 }
        val song = put(1, broken)
        assertEquals(0, write(item(1, LyricsTags.Kind.MP3)))
        assertArrayEquals(broken, song.readBytes())
        assertTrue(copies().isEmpty())
    }

    /** B1: the original stays with Prism until it's really back, over as many starts as that takes. */
    @Test fun anOriginalThatCantGoBackIsKept() {
        val old = res("v23.mp3")
        val song = put(1, old)
        // The storage goes away in the middle of the write, and stays away.
        onOpen = { if (song.length() < old.size) throw FileNotFoundException("no permission") }
        onWrite = { if (song.length() > 4000) throw IOException("no space left") }
        assertEquals(0, write(item(1, LyricsTags.Kind.MP3)))
        assertTrue("cut short", song.length() < old.size)
        recover()
        recover()
        // A later save of another song doesn't take the copy away either.
        onWrite = {}
        onOpen = { if (it == uri(1)) throw FileNotFoundException("no permission") }
        put(2, res("v24.mp3"))
        assertEquals(1, write(item(2, LyricsTags.Kind.MP3)))
        assertTrue("still cut short", song.length() < old.size)
        assertTrue("kept: ${copies()}", work.listFiles().orEmpty().any { it.length() == old.size.toLong() })
        onOpen = {}
        recover()
        assertArrayEquals(old, song.readBytes())
        assertTrue(copies().isEmpty())
    }

    @Test fun aFileThatMayNotBeWrittenStaysAndLeavesNothingBehind() {
        val old = res("song.flac")
        val song = put(1, old)
        onOpen = { throw FileNotFoundException("no permission") }
        assertEquals(0, write(item(1, LyricsTags.Kind.FLAC)))
        assertArrayEquals(old, song.readBytes())
        assertTrue(copies().isEmpty())
    }

    /** A cut-short song the listener copied anew since isn't given the old copy. */
    @Test fun aFileReplacedSinceIsNotOverwritten() {
        val old = res("v23.mp3")
        val song = put(1, old)
        onOpen = { if (song.length() < old.size) throw FileNotFoundException("no permission") }
        onWrite = { if (song.length() > 4000) throw IOException("no space left") }
        assertEquals(0, write(item(1, LyricsTags.Kind.MP3)))
        onOpen = {}
        onWrite = {}
        val theirs = res("song.flac")
        song.writeBytes(theirs)
        recover()
        assertArrayEquals(theirs, song.readBytes())
    }

    /** What an older Prism left behind, before the note held both sizes. */
    @Test fun aSaveCutShortBeforeAnUpdateIsPutRight() {
        val old = res("v23.mp3")
        val song = put(1, old.copyOf(3000))
        work.mkdirs()
        File(work, "backup-0").writeBytes(old)
        File(work, "backup-0.uri").writeText("${uri(1)}\n${old.size + 400}")
        recover()
        assertArrayEquals(old, song.readBytes())
        assertTrue(copies().isEmpty())
    }

    /** B2: a second save came in while the first was half done: each song keeps its own audio. */
    @Test fun twoSavesAtOnceKeepTheirOwnAudio() {
        val a = res("v23.mp3")
        val b = res("v23.mp3").also { for (i in it.size - 2000 until it.size) it[i] = (it[i] + 1).toByte() }
        val first = put(1, a)
        val second = put(2, b)
        val saver = files()
        val saved = AtomicInteger()
        var other: Thread? = null
        onWrite = { uri ->
            if (uri == uri(1) && other == null && first.length() > 0) {
                other = thread { saved.addAndGet(runBlocking { saver.write(listOf(item(2, LyricsTags.Kind.MP3))) }) }.also { it.join(1500) }
            }
        }
        saved.addAndGet(runBlocking { saver.write(listOf(item(1, LyricsTags.Kind.MP3))) })
        other!!.join(20_000)
        assertEquals(rest(a, LyricsTags.Kind.MP3), rest(first.readBytes(), LyricsTags.Kind.MP3))
        assertEquals(rest(b, LyricsTags.Kind.MP3), rest(second.readBytes(), LyricsTags.Kind.MP3))
        assertEquals(text, lyricsIn(first))
        assertEquals(text, lyricsIn(second))
        assertEquals(2, saved.get())
        assertTrue(copies().isEmpty())
    }

    /** A file still cut short holds the lyrics at its start: it isn't done, it's written again (and put back first). */
    @Test fun lyricsIntoAFileAnEarlierSaveLeftCutShort() {
        val old = res("song.flac")
        val song = put(1, old)
        onOpen = { if (song.length() < old.size) throw FileNotFoundException("no permission") }
        onWrite = { if (song.length() >= old.size / 2) throw IOException("no space left") }
        assertEquals(0, write(item(1, LyricsTags.Kind.FLAC)))
        assertTrue("cut short", song.length() < old.size)
        assertEquals("with the lyrics at its start", text, lyricsIn(song))
        onOpen = {}
        onWrite = {}

        val ready = runBlocking { files().firstReady(listOf(item(1, LyricsTags.Kind.FLAC).target), 10) { text } }
        assertEquals(0, ready.held)
        assertEquals(listOf(uri(1)), ready.items.map { it.target.uri })
        assertEquals(1, write(*ready.items.toTypedArray()))
        assertEquals(text, lyricsIn(song))
        assertEquals(rest(old, LyricsTags.Kind.FLAC).sorted(), rest(song.readBytes(), LyricsTags.Kind.FLAC).sorted())
        assertTrue(copies().isEmpty())
    }

    /** B10: in a big library the next save goes on where the last one stopped, and looks no further than it needs to. */
    @Test fun theNextSaveGoesOnWhereTheLastOneStopped() {
        // Each kind of file is recognized as holding what was written into it.
        val kinds = listOf("v23.mp3" to LyricsTags.Kind.MP3, "v24.mp3" to LyricsTags.Kind.MP3, "song.flac" to LyricsTags.Kind.FLAC, "end.m4a" to LyricsTags.Kind.M4A)
        val done = kinds.mapIndexed { i, (name, kind) -> put(i, res(name)).also { assertEquals(name, 1, write(item(i, kind))) } }
        val untouched = put(9, res("v23.mp3"))
        val targets = (100 until 400).map { i ->
            media.files[uri(i)] = if (i < 150) done[i % done.size] else untouched
            item(i, LyricsTags.Kind.MP3).target
        }
        val asked = AtomicInteger()
        val ready = runBlocking { files().firstReady(targets, 10) { asked.incrementAndGet(); if (it.uri == uri(151)) null else text } }
        assertEquals(50, ready.held)
        assertEquals((150..160).filter { it != 151 }.map(::uri), ready.items.map { it.target.uri })
        assertTrue("${asked.get()} looked up", asked.get() < 100)
    }

    /** B2: the second request's permission question waits for the first one's answer, and each song gets its own lyrics. */
    @Test fun requestsAreAskedAboutOneAtATime() {
        val songs = (1..2).map { Song("local:$it", "Song $it", listOf(ArtistRef("Nova")), durationSec = 100) }
        val phone = songs.mapIndexed { i, s -> put(i + 1, res("v23.mp3")).also { it.setLastModified(1) } to LocalMusic.Track(s, uri(i + 1), 0, 0, 0, 0, "audio/mpeg", 1) }
        c.localMusic.setTracksForTest(phone.map { it.second })
        runBlocking { songs.forEach { c.db.lyrics().put(LyricsEntity(it.id, LyricsSource.LRCLIB.name, true, "[00:01.00]Words of ${it.title}", System.currentTimeMillis())) } }
        val launched = ArrayList<Int>()
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) { launched += requestCode }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides c, LocalActivityResultRegistryOwner provides owner) { LyricsToFilesHost() }
        }
        fun settle() { compose.waitForIdle(); shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(25) }
        fun until(what: String, done: () -> Boolean) {
            val end = System.currentTimeMillis() + 15_000
            while (!done() && System.currentTimeMillis() < end) settle()
            assertTrue(what, done())
        }
        settle()
        compose.runOnIdle { songs.forEach { c.lyricsToFiles.request(listOf(it)) } }
        until("the first question") { launched.isNotEmpty() }
        repeat(40) { settle() }
        assertEquals("one question at a time", 1, launched.size)
        compose.runOnIdle { registry.dispatchResult(launched[0], ActivityResult(Activity.RESULT_OK, null)) }
        until("the second question") { launched.size == 2 }
        until("the first song's lyrics") { lyricsIn(phone[0].first)?.contains("Words of Song 1") == true }
        assertFalse(lyricsIn(phone[1].first)?.contains("Words") == true)
        compose.runOnIdle { registry.dispatchResult(launched[1], ActivityResult(Activity.RESULT_OK, null)) }
        until("the second song's lyrics") { lyricsIn(phone[1].first)?.contains("Words of Song 2") == true }
        // The writes end before the container closes.
        until("no copies left") { copies().isEmpty() }
    }
}
