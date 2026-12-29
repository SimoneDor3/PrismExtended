package desktop.app

import com.prism.music.R
import com.prism.music.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.file.Path

/** Where [openFiles]' notices go (the window's status toast, wired by the shell); same name as desktop/finish-m9's stub. */
@Volatile
internal var openFilesNoticeSink: ((String) -> Unit)? = null

/** The run's offline and local files part, set once in Main (desktop/offline, B25). */
@Volatile
internal var openFilesTarget: desktop.offline.Offline? = null

/** Files that arrive within [quietMs] of each other open together, in path order; one batch keeps its own order. */
internal class FileGather(private val scope: CoroutineScope, private val quietMs: Long = 1_000, private val open: (List<Path>) -> Unit) {
    private val batches = ArrayList<List<Path>>()
    private var waiting: Job? = null

    @Synchronized
    fun add(paths: List<Path>) {
        batches += paths
        waiting?.cancel()
        waiting = scope.launch {
            delay(quietMs)
            open(take())
        }
    }

    @Synchronized
    private fun take(): List<Path> {
        val all = if (batches.size == 1) batches[0] else batches.flatten().sortedBy { it.toString().lowercase() }
        batches.clear()
        return all
    }
}

/**
 * Opens local audio files passed on the command line, dropped onto the window, or handed off from a second Prism
 * (B49): desktop/offline's real one (B25), replacing desktop/finish-m9's stub. Folders open to the songs in them; what
 * Prism can play plays from the first; when none of it can, a notice says so.
 */
fun openFiles(paths: List<Path>) {
    if (paths.isEmpty()) return
    val target = openFilesTarget ?: return
    target.openFiles(paths) {
        val words = tr(R.string.d_offline_nothing_to_play)
        openFilesNoticeSink?.invoke(words) ?: target.notice(words)
    }
}
