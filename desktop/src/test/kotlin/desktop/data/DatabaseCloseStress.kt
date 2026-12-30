package desktop.data

import com.prism.music.data.db.SongEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.random.Random

/**
 * Closes (or swaps) a database again and again while live queries read it, in a process of its own: a query whose
 * connection is closed under it crashes the whole JVM in SQLite's native code, so [DatabaseCloseTest] runs this as a
 * child and looks at how it ended. Arguments: a folder, "close" or "swap", how many rounds, the random seed.
 */
object DatabaseCloseStress {
    private const val READERS = 6
    private const val SONGS = 3_000

    fun songs(range: IntRange) = range.map { SongEntity("song-$it", "Made-up song $it", "Made-up artist", null, null, null, 100, null, liked = true) }

    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args[0])
        val swap = args[1] == "swap"
        val rounds = args[2].toInt()
        val random = Random(args[3].toLong())
        val file = File(dir, "prism.db")
        DesktopDatabase.open(file).use { db -> db.write { it.songs().upsertAll(songs(1..SONGS)) } }
        val kept = File(dir, "kept")
        var longest = 0L
        val db = if (swap) DesktopDatabase.open(file) else null
        repeat(rounds) {
            val open = db ?: DesktopDatabase.open(file)
            val scope = CoroutineScope(Job() + Dispatchers.Default)
            // Screens that keep asking: each one's query is started again as soon as it has its answer.
            repeat(READERS) {
                scope.launch { while (isActive) if (open.live { d -> d.songs().likedIdsFlow() }.firstOrNull() == null) delay(1) }
            }
            Thread.sleep(random.nextLong(5, 25))
            val prepared = if (swap) File(dir, "prepared.db").also { p -> p.delete(); open.snapshotTo(p) } else null
            val start = System.nanoTime()
            if (prepared != null) open.replaceWith(prepared, kept) else open.close()
            longest = maxOf(longest, (System.nanoTime() - start) / 1_000_000)
            runBlocking { scope.coroutineContext.job.let { it.cancel(); it.join() } }
            kept.deleteRecursively()
        }
        db?.close()
        println("$rounds rounds, the longest took $longest ms")
        println(DONE)
    }

    const val DONE = "stress done"
}
