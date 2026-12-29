package com.prism.music

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.prism.music.data.stream.AndroidJsEngine
import com.prism.music.data.stream.KeptPlayers
import com.prism.music.data.stream.PlayerJsSolver
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.File

/**
 * I419 (1.9.1): YouTube's player today, unlocked in this phone's own WebView sandbox: prepared once, kept, and the same
 * answers from the kept copy without EJS. The log's "PrismKept" lines say how long each took.
 */
@Live
class KeptPlayerDeviceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val sig = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".repeat(2).take(106)

    private fun timed(what: String, solver: PlayerJsSolver, id: String): Pair<String?, String?> {
        val t = android.os.SystemClock.elapsedRealtime()
        return solver.solve(id, sig, "ZdZIqFPQK-Ty8wId").also {
            Log.i("PrismKept", "$what: ${android.os.SystemClock.elapsedRealtime() - t} ms")
        }
    }

    @Test fun theKeptPlayerAnswersAsTheOnePreparedJustNow() {
        val dir = File(context.cacheDir, "player-js-test").apply { deleteRecursively() }
        val http = OkHttpClient()
        try {
            val plain = PlayerJsSolver(http, AndroidJsEngine(context))
            val id = plain.currentPlayer().first
            val asBefore = timed("prepared, not kept", plain, id)
            plain.close()

            val first = PlayerJsSolver(http, AndroidJsEngine(context), KeptPlayers(dir))
            first.currentPlayer()
            assertEquals(asBefore, timed("prepared and kept", first, id))
            assertEquals(1, dir.listFiles()!!.size)
            first.close()

            val again = PlayerJsSolver(http, AndroidJsEngine(context), KeptPlayers(dir))
            assertEquals(id, again.currentPlayer().first)
            repeat(5) { i ->
                assertEquals(asBefore, timed("kept, fresh sandbox $i", again, id))
                assertEquals(asBefore, timed("kept, same sandbox $i", again, id))
                again.close()
            }
            assertNotEquals(sig, asBefore.first)
            assertNotEquals("ZdZIqFPQK-Ty8wId", asBefore.second)
        } finally { dir.deleteRecursively() }
    }
}
