package desktop.player

import com.prism.music.data.db.TransitionEntity
import com.prism.music.playback.Transition
import com.prism.music.playback.TransitionStyle

/**
 * Mix it yourself's saved transitions (milestone 5, B21), as the phone's TransitionStore keeps them: rows of the
 * database's `transitions` table by playlist ([TransitionEntity], the same columns), so a backup carries them between a
 * phone and a computer either way (desktop.data.backup.BackupLibrary reads and writes them there).
 *
 * The player asks [cached] on its thread: from memory, for the playlist playing. With [loadOn] the playlist's rows are
 * read there, not on the asking thread (the player's never waits on the database): until they're in, it has none.
 */
class TransitionBook(
    private val rows: Rows,
    /** Where a playlist's rows are read when first asked ([cached]); null: at once, on the caller's thread. */
    private val loadOn: java.util.concurrent.Executor? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /** Where the rows live: the database's table ([forDatabase]), or a list in tests. Calls block. */
    interface Rows {
        fun forPlaylist(playlistId: String): List<TransitionEntity>
        fun get(playlistId: String, from: String, to: String): TransitionEntity?
        fun put(e: TransitionEntity)
        fun delete(playlistId: String, from: String, to: String)
        fun used(playlistId: String, from: String, to: String, at: Long) {}
    }

    private class Loaded(val playlistId: String, val rows: Map<Pair<String, String>, TransitionEntity>)
    @Volatile private var loaded: Loaded? = null
    /** The playlist being read on [loadOn] now. */
    private val loading = java.util.concurrent.atomic.AtomicReference<String?>(null)

    /** Whether [l] is [playlistId]'s rows (by either of its ids). */
    private fun isFor(l: Loaded?, playlistId: String) = l != null && l.playlistId in ids(playlistId)

    /**
     * The transition saved for [from] into [to] in [playlistId], or null: from memory after the playlist's first read
     * (with [loadOn], null until that read is done).
     */
    fun cached(playlistId: String, from: String, to: String): Transition? {
        val l = loaded
        if (isFor(l, playlistId)) return l!!.rows[from to to]?.let(::toTransition)
        val on = loadOn ?: return reload(playlistId).rows[from to to]?.let(::toTransition)
        if (loading.getAndSet(playlistId) != playlistId) on.execute {
            runCatching { reload(playlistId) }
            loading.compareAndSet(playlistId, null)
        }
        return null
    }

    private fun reload(playlistId: String): Loaded {
        val all = ids(playlistId).flatMap { runCatching { rows.forPlaylist(it) }.getOrDefault(emptyList()) }
        return Loaded(playlistId, all.sortedBy { it.changedAt }.associateBy { it.fromId to it.toId }).also { loaded = it }
    }

    fun get(playlistId: String, from: String, to: String): Transition? =
        ids(playlistId).mapNotNull { rows.get(it, from, to) }.maxByOrNull { it.changedAt }?.let(::toTransition)

    /** Saves [t] (a change in the editor: saved at once, as on the phone). */
    @Synchronized
    fun save(playlistId: String, from: String, to: String, t: Transition) {
        val old = rows.get(playlistId, from, to)
        rows.put(TransitionEntity(playlistId, from, to, t.outMs, t.inMs, t.lengthMs, t.style.key, t.snap, now(), old?.usedAt ?: 0))
        loaded?.takeIf { isFor(it, playlistId) }?.let { reload(it.playlistId) }
    }

    /** Back to automatic: the row goes. */
    @Synchronized
    fun reset(playlistId: String, from: String, to: String) {
        for (id in ids(playlistId)) rows.delete(id, from, to)
        loaded?.takeIf { isFor(it, playlistId) }?.let { reload(it.playlistId) }
    }

    /** [from] ran into [to] by its saved transition (the phone's yearly prune leaves it). */
    fun used(playlistId: String, from: String, to: String) {
        // The row may be kept under either id (with or without "VL").
        val at = now()
        for (id in ids(playlistId)) runCatching { rows.used(id, from, to, at) }
    }

    companion object {
        /** A playlist is known by its YouTube id with and without "VL" (the phone keeps either): both are read. */
        fun ids(playlistId: String): List<String> =
            listOf(playlistId, if (playlistId.startsWith("VL")) playlistId.removePrefix("VL") else "VL$playlistId").distinct()

        fun toTransition(e: TransitionEntity) = Transition(e.outMs, e.inMs, e.lengthMs, TransitionStyle.of(e.style), e.snap)

        /** The database's `transitions` table. */
        fun forDatabase(db: desktop.data.DesktopDatabase) = TransitionBook(loadOn = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "prism-transitions").apply { isDaemon = true }
        }, rows = object : Rows {
            override fun forPlaylist(playlistId: String) = db.read { it.transitions().forPlaylist(playlistId) }
            override fun get(playlistId: String, from: String, to: String) = db.read { it.transitions().get(playlistId, from, to) }
            override fun put(e: TransitionEntity) { db.write { it.transitions().put(e) } }
            override fun delete(playlistId: String, from: String, to: String) { db.write { it.transitions().delete(playlistId, from, to) } }
            override fun used(playlistId: String, from: String, to: String, at: Long) { db.write { it.transitions().used(playlistId, from, to, at) } }
        })
    }
}
