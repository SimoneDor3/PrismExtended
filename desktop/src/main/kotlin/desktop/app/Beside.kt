package desktop.app

import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/**
 * A step of the start that needs nothing from the ones after it, done on a thread of its own beside them (1.9.1, PC1).
 * [get] waits for it; whatever it threw is thrown there, as if it had been done in place.
 */
internal class Beside<T>(name: String, step: () -> T) {
    private val task = FutureTask(step)

    init { Thread(task, name).apply { isDaemon = true }.start() }

    fun get(): T = try {
        task.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }
}
