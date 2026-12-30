package desktop.ui.components

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class LoadResultTest {
    @Test
    fun aFailureIsAResult() = runBlocking<Unit> {
        assertEquals("made up", loadResult<Int> { throw IOException("made up") }.exceptionOrNull()?.message)
    }

    /** A blocking request notices the stop only when it ends: its failure must not reach the page. */
    @Test
    fun aStoppedLoadWritesNothing() = runBlocking<Unit> {
        val started = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        var written: Result<Int>? = null
        val job = launch {
            written = loadResult<Int> {
                withContext(NonCancellable) { started.complete(Unit); answer.await() }
                throw IOException("made up")
            }
        }
        started.await()
        job.cancel()
        answer.complete(Unit)
        job.join()
        assertNull(written)
    }
}
