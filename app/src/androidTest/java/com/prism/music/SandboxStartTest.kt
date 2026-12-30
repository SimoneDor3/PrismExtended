package com.prism.music

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.SystemClock
import android.util.Log
import androidx.javascriptengine.JavaScriptSandbox
import androidx.test.platform.app.InstrumentationRegistry
import com.prism.music.data.stream.AndroidJsEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * 1.9.1's night check: a sandbox Android ended while it started never answers, and WebView's library then refused every
 * later one until the app was restarted (no Premium quality, no songs only the account may play).
 */
class SandboxStartTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    /** Some old phones have a WebView without the sandbox: nothing to test there. */
    @Before fun aSandboxHere() = assumeTrue(JavaScriptSandbox.isSupported())

    /** The app, whose first [lost] sandbox starts never answer. */
    private class Losing(base: Context, var lost: Int) : ContextWrapper(base) {
        private val never = HashSet<ServiceConnection>()
        override fun getApplicationContext(): Context = this
        override fun bindService(service: Intent, conn: ServiceConnection, flags: Int): Boolean {
            if (lost > 0) { lost--; synchronized(never) { never += conn }; return true }
            return super.bindService(service, conn, flags)
        }
        override fun unbindService(conn: ServiceConnection) {
            if (synchronized(never) { never.remove(conn) }) return
            super.unbindService(conn)
        }
    }

    private fun answer(engine: AndroidJsEngine) = engine.open().let { cx -> try { cx.evaluate("'' + (6 * 7)", 15) } finally { cx.close() } }

    @Test fun aStartThatNeverAnswersIsLetGoAndAskedForAgain() {
        val t = SystemClock.elapsedRealtime()
        assertEquals("42", answer(AndroidJsEngine(Losing(app, 1))))
        assertTrue("within the first wait and a little", SystemClock.elapsedRealtime() - t < 12_000)
        assertEquals("the next one too", "42", answer(AndroidJsEngine(app)))
    }

    /** Skipped while the sandbox starts: the next song's opens all the same. */
    @Test fun aStartGivenUpOnDoesntBlockTheNext() {
        val engine = AndroidJsEngine(Losing(app, 1))
        val skipped = Thread { runCatching { engine.open() } }.apply { start() }
        Thread.sleep(500)
        skipped.interrupt()
        skipped.join(5_000)
        assertEquals("42", answer(engine))
    }

    /** Skipped as the sandbox answers, its answer waiting for a busy main thread: that one is let go too. */
    @Test fun aStartThatAnswersAsItsGivenUpOnDoesntBlockTheNext() {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val engine = AndroidJsEngine(app)
        repeat(3) {
            val busy = java.util.concurrent.CountDownLatch(1)
            main.post { busy.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            val skipped = Thread { runCatching { engine.open() } }.apply { start() }
            Thread.sleep(1_500)
            skipped.interrupt()
            skipped.join(5_000)
            busy.countDown()
            assertEquals("42", answer(engine))
        }
    }

    /** A new sandbox right after the last was let go, as when YouTube's player changes. */
    @Test fun oneAfterAnother() {
        val engine = AndroidJsEngine(app)
        val took = LongArray(30) { val t = SystemClock.elapsedRealtime(); assertEquals("42", answer(engine)); SystemClock.elapsedRealtime() - t }
        Log.i("SandboxStart", "30 in a row: longest ${took.max()} ms, over 4 s: ${took.count { it > 4_000 }}, ${took.joinToString()}")
    }
}
