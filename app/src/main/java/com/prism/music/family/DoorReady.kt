package com.prism.music.family

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.prism.family.FamilyDoor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A question can be what starts Prism: Android puts it through before Prism has finished starting. It waits here for
 * that, and an answer that comes after the other app gave up is followed by a change notice, so it asks again.
 */
internal object DoorReady {
    /** The longest a question waits for Prism to start, on the slowest phones. */
    const val START_MS = 8_000L

    /** An answer this late may have missed the other app's patience ([FamilyDoor.PATIENCE_MS]). */
    private const val LATE_MS = FamilyDoor.PATIENCE_MS * 7 / 10

    /** Long enough for the late answer to be back with the other app before it asks again. */
    private const val AGAIN_MS = 300L

    fun <C : Any, A> answer(method: String, ready: () -> C?, again: () -> Unit, answer: (C) -> A?): A? {
        ready()?.let { return answer(it) }
        val asked = SystemClock.elapsedRealtime()
        val c = started(ready) ?: return null
        return answer(c).also {
            // Only for a question that found Prism starting, so a slow phone never goes round in circles.
            if (method in WATCHED && SystemClock.elapsedRealtime() - asked >= LATE_MS) main.postDelayed(again, AGAIN_MS)
        }
    }

    private val main get() = Handler(Looper.getMainLooper())

    /** Prism's own start runs on the main thread, so whatever is posted there now comes after it. */
    private fun <C : Any> started(ready: () -> C?): C? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val done = CountDownLatch(1)
        main.post { done.countDown() }
        done.await(START_MS, TimeUnit.MILLISECONDS)
        return ready()
    }

    private val WATCHED = setOf(FamilyDoor.HELLO, FamilyDoor.NOW, FamilyDoor.NEWS, FamilyDoor.LOOK, FamilyDoor.SHELF, FamilyDoor.ACTIONS)
}
