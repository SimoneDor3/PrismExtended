package com.prism.music.data.stream

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * YouTube's players as EJS prepared them, kept in [dir] (I419, 1.9.1). Preparing one takes about 230 MB and several seconds
 * on a phone; what comes out (4 MB) loads in milliseconds and needs no EJS. In the background Android kept killing the
 * sandbox while it prepared the player again for each song, so nothing that needs unlocking would start.
 *
 * Blocking; [PlayerJsSolver] calls it under its own lock. A file it can't read or write is as if it weren't there.
 */
class KeptPlayers(private val dir: File, private val now: () -> Long = System::currentTimeMillis) {
    /** A kept player without its code: its signature timestamp and which of [PlayerJsSolver.VARIANTS] it was. */
    class Head(val id: String, val sts: Int, val variant: Int)

    /** [id]'s, as prepared by the EJS [ejs] stands for; null: not kept. */
    fun head(id: String, ejs: String): Head? = file(id, ejs)?.takeIf { it.isFile }?.let { f ->
        runCatching { f.bufferedReader().use { it.readLine() } }.getOrNull()?.let { headOf(id, it) }
    }

    /** [id]'s prepared code; null when it isn't kept whole (the file is then let go). */
    fun code(id: String, ejs: String): String? {
        val f = file(id, ejs)?.takeIf { it.isFile } ?: return null
        val text = runCatching { f.readText() }.getOrNull()
        val end = text?.indexOf('\n') ?: -1
        val length = if (end > 0) text!!.substring(0, end).split(' ').getOrNull(2)?.toIntOrNull() else null
        if (length == null || length == 0 || text!!.length - end - 1 != length) {
            f.delete()
            return null
        }
        return text.substring(end + 1)
    }

    /** Keeps [code]; false when it couldn't be. Only the latest [KEEP] stay. */
    fun keep(id: String, ejs: String, sts: Int, variant: Int, code: String): Boolean {
        val f = file(id, ejs) ?: return false
        var part: File? = null
        // Whole or not at all, also with two of Prism's processes at it: written aside under a name of its own, then put in place.
        val kept = runCatching {
            dir.mkdirs()
            val aside = File.createTempFile(id, PART, dir).also { part = it }
            aside.writeText("$sts $variant ${code.length}\n$code")
            Files.move(aside.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            f.setLastModified(now())
        }.isSuccess
        if (!kept) part?.delete()
        val (parts, players) = dir.listFiles().orEmpty().filter { it != f }.partition { it.name.endsWith(PART) }
        players.sortedByDescending { it.lastModified() }.drop(if (kept) KEEP - 1 else KEEP).forEach { it.delete() }
        parts.filter { now() - it.lastModified() > PART_FOR_MS }.forEach { it.delete() }
        return kept
    }

    fun forget(id: String, ejs: String) { file(id, ejs)?.delete() }

    /** The newest one but [id], no older than [FOR_MS]: YouTube goes on taking a player's links for days after the next one. */
    fun other(id: String, ejs: String): Head? = dir.listFiles().orEmpty()
        .filter { it.name.endsWith("-$ejs.js") && !it.name.startsWith("$id-") && now() - it.lastModified() < FOR_MS }
        .sortedByDescending { it.lastModified() }
        .firstNotNullOfOrNull { head(it.name.substringBefore('-'), ejs) }

    private fun headOf(id: String, line: String): Head? {
        val parts = line.split(' ').mapNotNull { it.toIntOrNull() }
        return if (parts.size == 3 && parts[1] in PlayerJsSolver.VARIANTS.indices) Head(id, parts[0], parts[1]) else null
    }

    private fun file(id: String, ejs: String): File? = if (ID.matches(id)) File(dir, "$id-$ejs.js") else null

    companion object {
        private val ID = Regex("[0-9a-fA-F]{8}")
        private const val PART = ".part"
        private const val PART_FOR_MS = 60 * 60_000L
        const val KEEP = 2
        const val FOR_MS = 7 * 24 * 60 * 60_000L
    }
}
