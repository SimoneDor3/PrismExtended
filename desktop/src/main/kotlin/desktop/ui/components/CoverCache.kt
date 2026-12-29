package desktop.ui.components

import androidx.compose.ui.graphics.ImageBitmap
import com.prism.music.data.model.hiRes
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** How large a cover is asked for and kept: by the size of its slot on screen, in a few steps so slots share pictures. */
object CoverSizes {
    /** Rows; tiles and cards; large tiles and headers; the player's cover; a cover that fills the window. */
    private val STEPS = intArrayOf(128, 256, 384, 640, 1200)

    /** No cover is kept larger than this. */
    val MAX = STEPS.last()

    /** The player's cover: the size a downloaded song's cover is kept at. */
    const val PLAYER = 640

    /** The size to load for a slot [slotPx] wide or high (the larger): the first step that fills it. */
    fun step(slotPx: Int): Int = STEPS.firstOrNull { it >= slotPx } ?: MAX

    /**
     * [url] asking Google's picture server for [px], by the phone's rule ([hiRes]): its links carry their size, and
     * lists come with 60 or 120 px ones (W6). Any other link, a video's frame (see [VideoCovers]) or a file stays as it is.
     */
    fun sized(url: String, px: Int): String = if (isGoogle(url)) hiRes(url, px) ?: url else url

    private fun isGoogle(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return HOSTS.any { host == it || host.endsWith(".$it") }
    }

    private val HOSTS = listOf("googleusercontent.com", "ggpht.com")
}

/** Decoded pictures, at most [maxBytes] of pixels together: the ones used longest ago go first. Any thread. */
internal class BitmapCache(private val maxBytes: Long) {
    private val map = LinkedHashMap<String, ImageBitmap>(64, 0.75f, true)

    @get:Synchronized var bytes = 0L
        private set

    @get:Synchronized val keys: List<String> get() = map.keys.toList()

    @Synchronized operator fun get(key: String): ImageBitmap? = map[key]

    /** Keeps [image], unless it alone is over the budget. */
    @Synchronized operator fun set(key: String, image: ImageBitmap) {
        map.remove(key)?.let { bytes -= sizeOf(it) }
        if (sizeOf(image) > maxBytes) return
        map[key] = image
        bytes += sizeOf(image)
        val eldest = map.entries.iterator()
        while (bytes > maxBytes) {
            bytes -= sizeOf(eldest.next().value)
            eldest.remove()
        }
    }

    @Synchronized fun clear() { map.clear(); bytes = 0L }

    companion object {
        fun sizeOf(image: ImageBitmap): Long = image.width * image.height * 4L
    }
}

/**
 * Covers as they came from the network, kept in [dir] across restarts: one file per link, named by the link's hash, at
 * most [maxBytes] together (the ones used longest ago go first). A file is written beside and moved into place, so a
 * half-written one is never read. Any thread; everything here touches the disk.
 */
internal class CoverDiskCache(private val dir: File, private val maxBytes: Long) {
    /** File name to size, the one used longest ago first; read from [dir] on first use. Guarded by this. */
    private var index: LinkedHashMap<String, Long>? = null
    private var total = 0L

    @get:Synchronized val bytes: Long get() { files(); return total }

    /** [url]'s picture, or null when it isn't kept (or is over [max] bytes, which nothing here writes). */
    fun read(url: String, max: Long): ByteArray? {
        val file = fileFor(url)
        if (!synchronized(this) { files().containsKey(file.name) }) return null
        if (file.length() !in 1..max) { remove(url); return null }
        // One that can't be read just now (a virus scanner has it open) stays for the next time.
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        synchronized(this) { files()[file.name] } // An access-ordered map: reading moves it to the newest end.
        // The order after a restart comes from the files' times; to the hour is enough, without a write for every cover shown.
        val now = System.currentTimeMillis()
        if (now - file.lastModified() > TOUCH_MS) file.setLastModified(now)
        return bytes
    }

    /** Keeps [bytes] for [url]; a full disk or a folder that can't be written only means it isn't kept. */
    fun write(url: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > maxBytes) return
        val file = fileFor(url)
        synchronized(this) { files() } // Read first: it clears temporary files a crash left, and must not take this one.
        runCatching {
            dir.mkdirs()
            val tmp = File.createTempFile("cover", TMP, dir)
            try {
                tmp.writeBytes(bytes)
                synchronized(this) {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    val files = files()
                    total += bytes.size - (files.put(file.name, bytes.size.toLong()) ?: 0L)
                    evict(files)
                }
            } finally { tmp.delete() }
        }
    }

    /** Lets [url]'s picture go (a damaged file). */
    @Synchronized fun remove(url: String) {
        val file = fileFor(url)
        if (file.delete() || !file.exists()) files().remove(file.name)?.let { total -= it }
    }

    fun fileFor(url: String): File =
        File(dir, MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) } + EXT)

    /** The oldest files go until the rest fit; one that can't be deleted now (being read) is tried again next time. */
    private fun evict(files: LinkedHashMap<String, Long>) {
        val eldest = files.entries.iterator()
        while (total > maxBytes && eldest.hasNext()) {
            val (name, size) = eldest.next()
            val file = File(dir, name)
            if (file.delete() || !file.exists()) { total -= size; eldest.remove() }
        }
    }

    private fun files(): LinkedHashMap<String, Long> = index ?: LinkedHashMap<String, Long>(64, 0.75f, true).also { map ->
        val (left, kept) = dir.listFiles().orEmpty().filter { it.isFile && (it.name.endsWith(EXT) || it.name.endsWith(TMP)) }
            .partition { it.name.endsWith(TMP) }
        left.forEach { it.delete() }
        kept.map { Triple(it.name, it.length(), it.lastModified()) }.sortedBy { it.third }.forEach { (name, size, _) -> map[name] = size; total += size }
        index = map
        evict(map)
    }

    private companion object {
        const val EXT = ".img"
        const val TMP = ".tmp"
        const val TOUCH_MS = 60 * 60 * 1000L
    }
}
