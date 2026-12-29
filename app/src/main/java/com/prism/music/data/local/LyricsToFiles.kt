package com.prism.music.data.local

import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import com.prism.music.AppContainer
import com.prism.music.data.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Saves synced lyrics into your own music files (#16): Local files, and the lossless files Prism plays in place of
 * songs. Each song's best lyrics (saved, or found now) go into the file's tag ([LyricsTags]), so any player shows them.
 * Android asks once, for all of them, before files that other apps made can be changed. Prism's own downloads live
 * in its storage rather than as files, so there's nothing there to tag.
 */
class LyricsToFiles(private val context: Context, private val c: AppContainer) {
    class Target(val song: Song, val uri: Uri, val kind: LyricsTags.Kind)
    class Item(val target: Target, val text: String)

    private val _requests = MutableSharedFlow<List<Song>?>(extraBufferCapacity = 64)
    /** Asks for lyrics to be saved into these songs' files (null: every music file). The app's root carries it out. */
    val requests = _requests.asSharedFlow()

    fun request(songs: List<Song>?) { _requests.tryEmit(songs) }

    /** The files [songs] play from that can take lyrics (FLAC, MP3 and M4A); null: all of them. */
    fun targets(songs: List<Song>?): List<Target> {
        val local = c.localMusic.tracks.value.associateBy { it.song.id }
        fun of(s: Song): Target? {
            if (s.isLocal) {
                val t = local[s.id] ?: return null
                return LyricsTags.kindOf(t.mime)?.let { Target(s, t.uri, it) }
            }
            val t = c.localLossless.match(s) ?: return null
            return LyricsTags.kindOf(t.mime)?.let { Target(s, t.uri, it) }
        }
        val all = songs ?: (local.values.map { it.song } + c.downloads.downloads.value.values.filter { it.lossless }.mapNotNull { it.song })
        return all.mapNotNull(::of).distinctBy { it.uri }
    }

    /** What [prepare] found: the files to write, and how many hold those very lyrics already. */
    class Ready(val items: List<Item>, val held: Int)

    /** Each file's lyrics text: saved ones, or looked up now when online (a few at a time). Files without any are left out. */
    suspend fun prepare(targets: List<Target>, max: Int): Ready {
        val online = c.network.isOnline()
        val s = c.settings.current
        // Settings → Lyrics & Sing → Your music files (1.7.9.2, Reddit): word timings and the translation, when asked for.
        val to = s.lyrics.translateTo.ifBlank { com.prism.music.ui.player.defaultTranslateTarget() }
        return firstReady(targets, max) { t ->
            val l = runCatching { c.lyrics.best(t.song, fetch = online) }.getOrNull()
                ?.takeIf { it.lines.any { line -> !line.isGap && line.text.isNotBlank() } } ?: return@firstReady null
            // Kept translations come back without the network (1.7.8); a song already in that language gets none.
            val translations = if (!s.lyrics.fileTranslation) null else runCatching {
                c.translator.translate(l.lines.map { if (it.isGap) "" else it.text }, to).takeUnless { it.sameLanguage }?.translations
            }.getOrNull()
            LyricsTags.text(l, words = s.lyrics.fileWords, translations = translations)
        }
    }

    /**
     * Goes through [targets] in order until [max] files are ready to write, and no further. Files that hold their text
     * already are only counted, so in a big library the next save goes on where the last one stopped. A file an earlier
     * save left cut short holds its lyrics at the start and nothing after: it's written again, its original back first.
     */
    internal suspend fun firstReady(targets: List<Target>, max: Int, textOf: suspend (Target) -> String?): Ready = coroutineScope {
        val gate = Semaphore(4)
        val items = ArrayList<Item>()
        var held = 0
        // Once for the whole run: it reads the notes and the files they're about.
        val cut = withContext(Dispatchers.IO) { unfinished() }.toHashSet()
        for (some in targets.chunked(32)) {
            if (items.size >= max) break
            some.map { t ->
                async(Dispatchers.IO) { gate.withPermit { textOf(t)?.let { Item(t, it) to (t.uri !in cut && holds(t.uri, it)) } } }
            }.awaitAll().filterNotNull().forEach { (item, has) -> if (has) held++ else if (items.size < max) items += item }
        }
        Ready(items, held)
    }

    private fun holds(uri: Uri, text: String): Boolean = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { EmbeddedLyrics.holds(java.io.FileInputStream(it.fileDescriptor).channel, text) }
    }.getOrNull() == true

    /**
     * Android's own "allow Prism to modify these files?" (Android 11+), for every file at once, and for any that an
     * earlier save left cut short: only with the listener's yes can their originals go back.
     */
    suspend fun writeRequest(items: List<Item>): IntentSender? = if (Build.VERSION.SDK_INT < 30) null else withContext(Dispatchers.IO) {
        MediaStore.createWriteRequest(context.contentResolver, (items.map { it.target.uri } + unfinished()).distinct()).intentSender
    }

    /** The request whose permission question is open. Here, so they're still known when the screen is made anew. */
    var asked: Ready? = null

    /** One save (or [recover]) at a time: another's half-written file looks just like one that was cut short. */
    private val lock = Mutex()

    /** Writes each file's lyrics in, on the app's own scope (it carries on if the screen that asked goes). How many changed. */
    suspend fun write(items: List<Item>): Int = withContext(c.scope.coroutineContext + Dispatchers.IO) {
        lock.withLock {
            runCatching { putBack() }
            items.count(::save)
        }
    }

    private fun save(item: Item): Boolean {
        val uri = item.target.uri
        val s = Save(UUID.randomUUID().toString())
        try {
            context.contentResolver.openInputStream(uri)?.use { input -> s.original.outputStream().use { input.copyTo(it) } } ?: return false
            if (!LyricsTags.write(s.original, s.new, item.target.kind, item.text)) return false
            // The new file has to hold exactly the old one's audio, or it doesn't go back.
            if (!LyricsTags.audioIntact(s.original, s.new, item.target.kind)) return false
            // Only a whole copy can be put back, and a file that changed meanwhile keeps its change.
            if (sizeOf(uri) != s.original.length()) return false
            // Until the new file is fully back in place, the original is kept (with where it goes), so a failed or
            // cut-short write can be put right, here or later ([recover]). The note is there whole or not at all.
            s.draft.writeText("$uri\n${s.new.length()}\n${s.original.length()}")
            if (!s.draft.renameTo(s.note)) return false
            val ok = runCatching { put(s.new, uri) }.getOrDefault(false)
            // Not even opened (no permission) counts as put back: the original's still there.
            if (ok || restore(uri, s.original) || runCatching { sizeOf(uri) == s.original.length() && startsLike(uri, s.original) }.getOrDefault(false)) s.note.delete()
            return ok
        } catch (e: Exception) {
            Log.w("PrismLyricsTags", "Couldn't save lyrics into $uri: $e")
            return false
        } finally {
            if (!s.note.exists()) s.files.forEach { it.delete() }
        }
    }

    private val work get() = File(context.filesDir, "lyrics-tags").apply { mkdirs() }

    /** One file's save in [work]: the original, the new file, and the note (its address and both sizes) that's there while the song's own file may be cut short. */
    private inner class Save(val name: String) {
        val original = File(work, name)
        val new = File(work, "$name.new")
        val draft = File(work, "$name.tmp")
        val note = File(work, "$name.uri")
        val files = listOf(draft, new, original)
    }

    private fun sizeOf(uri: Uri): Long = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1

    /** Writes [file] over [uri]'s. True once all of it is there. */
    private fun put(file: File, uri: Uri): Boolean {
        context.contentResolver.openOutputStream(uri, "wt")?.use { o ->
            file.inputStream().use { it.copyTo(o) }
            // Onto the storage itself before the other copy goes.
            runCatching { (o as? java.io.FileOutputStream)?.fd?.sync() }
        } ?: return false
        return sizeOf(uri) == file.length()
    }

    private fun restore(uri: Uri, original: File): Boolean = runCatching { put(original, uri) }
        .onFailure { Log.w("PrismLyricsTags", "Couldn't put $uri back: $it") }.getOrDefault(false)

    /**
     * A write that was cut short (Prism closed mid-way) left its original behind: if the file isn't the size the new
     * one should have been, the original goes back. Runs at launch and before each batch. An original that can't go back
     * yet (its storage is out, or Android asks for permission again) is kept for the next time.
     */
    suspend fun recover() = withContext(Dispatchers.IO) { lock.withLock { putBack() } }

    /** A save whose note is still there, with where its original goes; null when the song's file was never touched. */
    private inner class Left(val save: Save, val uri: Uri, val newSize: Long) {
        /** The song's file is whole: the new one or the original. Throws when it can't be read now. */
        fun whole(): Boolean {
            val size = sizeOf(uri)
            if (size < 0) throw java.io.IOException("no size")
            // The new file can be cut short at just the original's size (without the new one there's nothing to tell by).
            return size == newSize || size == save.original.length() && (save.new.length() != newSize || startsLike(uri, save.original))
        }
        /** What's there is the start of the new file or of the original, so nobody else has put another file there since. */
        fun ours(): Boolean = save.new.length() != newSize || startsLike(uri, save.new) || startsLike(uri, save.original)
    }

    private fun left(): List<Left> = work.listFiles { f -> f.name.endsWith(".uri") }.orEmpty().mapNotNull { note ->
        val save = Save(note.name.removeSuffix(".uri"))
        val lines = note.readText().lines()
        val size = lines.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
        // The third line is there since 1.9.1.
        val whole = save.original.exists() && lines.getOrNull(2)?.toLongOrNull().let { it == null || it == save.original.length() }
        if (whole && lines[0].isNotBlank()) Left(save, Uri.parse(lines[0]), size) else null
    }

    private fun putBack() {
        val kept = left().filterNot { l -> runCatching { l.whole() || l.ours() && restore(l.uri, l.save.original) }.getOrDefault(false) }.map { it.save }
        val keep = kept.flatMapTo(HashSet()) { it.files + it.note }
        // Notes first: a copy without one was never written over its song.
        work.listFiles().orEmpty().filter { it !in keep }.sortedByDescending { it.name.endsWith(".uri") }.forEach { it.delete() }
    }

    /** Files still cut short from an earlier save, that are there to be put right. None while a save is running. */
    private fun unfinished(): List<Uri> {
        if (!lock.tryLock()) return emptyList()
        try {
            return runCatching { left().filter { l -> runCatching { !l.whole() && l.ours() }.getOrDefault(false) }.map { it.uri } }.getOrDefault(emptyList())
        } finally {
            lock.unlock()
        }
    }

    private fun startsLike(uri: Uri, file: File): Boolean =
        (context.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException(uri.toString())).buffered(1 shl 16).use { a ->
            file.inputStream().buffered(1 shl 16).use { b ->
                var x = a.read()
                while (x >= 0 && x == b.read()) x = a.read()
                x < 0
            }
        }
}
