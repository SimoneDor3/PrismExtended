package desktop.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/** The start's steps done beside each other (1.9.1, PC1). */
class BesideTest {
    @Test fun givesWhatTheStepMadeOnAThreadOfItsOwn() {
        val step = Beside("step") { Thread.currentThread() }
        assertNotSame(Thread.currentThread(), step.get())
        assertEquals("step", step.get().name)
        assertSame(step.get(), step.get())
    }

    @Test fun whatItThrewIsThrownWhereItsWaitedFor() {
        val broken = IllegalStateException("no settings")
        assertSame(broken, runCatching { Beside("step") { throw broken }.get() }.exceptionOrNull())
    }

    /** What each step needs is in place before it starts: Windows' proxy for the HTTP clients, a picked restore and Offline mode for the settings. */
    @Test fun mainStartsThemOnceWhatTheyNeedIsThere() {
        val main = java.io.File("src/main/kotlin/desktop/app/Main.kt").readText().substringAfter("fun main(args: Array<String>) {")
        fun at(what: String) = main.indexOf(what).also { org.junit.Assert.assertTrue(what, it >= 0) }
        for (step in listOf("val netBeside = Beside(", "val settingsBeside = Beside(")) {
            for (first in listOf("WindowsProxy.install()", "SingleInstance.acquire(", "PendingRestore.apply(dataDir)", "initOfflineMode(dataDir)")) {
                org.junit.Assert.assertTrue("$first before $step", at(first) < at(step))
            }
        }
    }
}
