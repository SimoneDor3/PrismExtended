package com.prism.music.family

import android.app.Application
import android.os.Looper
import com.prism.family.FamilyDoor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** A question that starts Prism itself (another Prism app on screen, Prism not running). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DoorReadyTest {
    private val main = shadowOf(Looper.getMainLooper())
    @Volatile private var prism: String? = null
    private var notices = 0

    private fun ask(method: String) = CompletableFuture.supplyAsync {
        DoorReady.answer(method, { prism }, { notices++ }) { "$it: $method" }
    }

    /** The question comes while this thread, Android's main one, is busy starting Prism for [ms]. */
    private fun askWhileStarting(method: String, ms: Long, starts: Boolean = true): String? {
        val asked = ask(method)
        val until = System.currentTimeMillis() + 5_000
        while (main.isIdle && System.currentTimeMillis() < until) Thread.sleep(5)
        assertFalse("answered before Prism had started", asked.isDone)
        ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
        if (starts) prism = "Prism"
        main.idle()
        return asked.get(5, TimeUnit.SECONDS).also { main.idleFor(1, TimeUnit.SECONDS) }
    }

    @Test fun aRunningPrismAnswersAtOnce() {
        prism = "Prism"
        assertEquals("Prism: now", ask(FamilyDoor.NOW).get(5, TimeUnit.SECONDS))
        main.idleFor(1, TimeUnit.SECONDS)
        assertEquals(0, notices)
    }

    @Test fun aQuestionThatStartsPrismWaitsForIt() {
        assertEquals("Prism: shelf", askWhileStarting(FamilyDoor.SHELF, 100))
        assertEquals("in time, so nothing to ask again", 0, notices)
    }

    @Test fun aLateAnswerIsFollowedByANotice() {
        assertEquals("Prism: shelf", askWhileStarting(FamilyDoor.SHELF, 900))
        assertEquals(1, notices)
    }

    @Test fun nobodyWaitsForNewsOfASearch() {
        assertEquals("Prism: find", askWhileStarting(FamilyDoor.FIND, 900))
        assertEquals(0, notices)
    }

    @Test fun aStartThatFailedIsNoAnswer() {
        assertNull(askWhileStarting(FamilyDoor.NOW, 900, starts = false))
    }
}
