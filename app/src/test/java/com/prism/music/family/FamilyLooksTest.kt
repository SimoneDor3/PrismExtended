package com.prism.music.family

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.database.ContentObserver
import androidx.test.core.app.ApplicationProvider
import com.prism.family.FamilyDoor
import com.prism.family.FamilyLook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The keeper of the shared Look, with two apps that hear each other through the content resolver as real ones do:
 * newest wins, nothing loops, nothing is watched without another app, a burst is one change.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FamilyLooksTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var clock = 1_000L
    private val start = mapOf(FamilyLook.MODE to "system", FamilyLook.CORNERS to "round")

    @After fun stop() = scope.cancel()

    private class Side(values: Map<String, String>) : LookSide {
        val now = MutableStateFlow(values)
        @Volatile var applied = 0
        @Volatile var watched = 0
        override suspend fun values() = now.value
        override suspend fun apply(theirs: Map<String, String>) {
            applied++
            now.value = now.value + theirs
        }
        override val changes get() = now.map {}.also { watched++ }
    }

    /** One Prism app: its own name and saved files, and the others it sees. */
    private inner class App(val pkg: String, val others: List<String>, values: Map<String, String> = start) {
        val side = Side(values)
        val front = MutableStateFlow(false)
        @Volatile var asked = 0
        @Volatile var stamps = 0
        private val context = object : ContextWrapper(app) {
            override fun getPackageName() = pkg
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = app.getSharedPreferences("$pkg.$name", mode)
        }
        fun keeper(): FamilyLooks = FamilyLooks(
            context, side, front, scope,
            others = { others },
            ask = { other -> asked++; apps[other]?.looks?.kept?.value?.let { FamilyLook.fromJson(it.toJson()) } },
            now = { stamps++; clock++ },
        )
        val looks: FamilyLooks = keeper()
        init { apps[pkg] = this }
        val kept get() = looks.kept.value
    }

    private val apps = HashMap<String, App>()

    private fun pair(a: Map<String, String> = start, b: Map<String, String> = start) =
        App("app.a", listOf("app.b"), a) to App("app.b", listOf("app.a"), b)

    private fun await(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!check()) {
            assertTrue("waited in vain for $what", System.currentTimeMillis() < until)
            Thread.sleep(10)
        }
    }

    /** Longer than a change takes to settle. */
    private fun quiet() = Thread.sleep(FamilyLooks.SETTLE_MS + 500)

    private fun observers(pkg: String) = shadowOf(app.contentResolver).getContentObservers(FamilyDoor.uri(pkg, FamilyDoor.LOOK))

    @Test fun withoutAnotherAppNothingIsWatched() {
        val alone = App("app.alone", emptyList())
        runBlocking { alone.looks.look().join() }
        assertFalse(alone.looks.installed.value)
        assertFalse(alone.looks.on.value)
        alone.side.now.value = start + (FamilyLook.MODE to "dark")
        alone.front.value = true
        quiet()
        assertEquals(0, alone.asked)
        assertEquals(0, alone.side.watched)
        assertEquals(FamilyLook(), alone.kept)
    }

    @Test fun offItListensButDoesNotFollowTheSettingsHere() {
        val (a, b) = pair()
        runBlocking { a.looks.look().join(); b.looks.look().join() }
        assertTrue(a.looks.installed.value)
        assertEquals(1, observers("app.b").size)
        a.side.now.value = start + (FamilyLook.MODE to "dark")
        quiet()
        assertEquals(0, a.side.watched)
        assertFalse(a.kept.on)
        assertEquals(0, b.side.applied)
    }

    @Test fun turningItOnInOneDoesItInBothAndNothingLoops() {
        val (a, b) = pair(a = start + (FamilyLook.MODE to "dark"))
        runBlocking { a.looks.look().join(); b.looks.look().join(); a.looks.set(true).join() }
        await("B to take A's look") { b.looks.on.value && b.side.now.value[FamilyLook.MODE] == "dark" }
        quiet()
        assertEquals("app.a", b.kept.by)
        assertEquals(a.kept, b.kept)
        assertEquals("only A stamped it", 1 to 0, a.stamps to b.stamps)
        assertEquals(0 to 1, a.side.applied to b.side.applied)

        // A change in B goes to A, and stops there.
        b.side.now.value = b.side.now.value + (FamilyLook.CORNERS to "sharp")
        await("A to take B's change") { a.side.now.value[FamilyLook.CORNERS] == "sharp" }
        quiet()
        assertEquals("app.b", a.kept.by)
        assertEquals(1 to 1, a.stamps to b.stamps)
        assertEquals(1 to 1, a.side.applied to b.side.applied)

        // Off in one is off in both, and both keep their looks.
        runBlocking { a.looks.set(false).join() }
        await("B off") { !b.looks.on.value }
        assertEquals("dark", b.side.now.value[FamilyLook.MODE])
        a.side.now.value = a.side.now.value + (FamilyLook.MODE to "light")
        quiet()
        assertEquals("dark", b.side.now.value[FamilyLook.MODE])
    }

    @Test fun theNewestWins() {
        val (a, b) = pair(a = start + (FamilyLook.MODE to "dark"), b = start + (FamilyLook.MODE to "light"))
        runBlocking { a.looks.look().join(); a.looks.set(true).join() }
        // B wasn't running: it takes the newer one when it starts, not the other way round.
        runBlocking { b.looks.look().join() }
        assertEquals("dark", b.side.now.value[FamilyLook.MODE])
        assertEquals("app.a", b.kept.by)

        // An older one is left alone.
        clock = 1
        b.side.now.value = b.side.now.value + (FamilyLook.MODE to "light")
        await("A to follow") { a.side.now.value[FamilyLook.MODE] == "light" }
        assertTrue("stamped after what it replaces, whatever the clock says", a.kept.at > 1_000)
    }

    @Test fun comingToTheFrontAsksAgain() {
        val (a, b) = pair()
        runBlocking { a.looks.look().join(); b.looks.look().join() }
        val before = a.asked
        a.front.value = true
        await("a question at the front") { a.asked > before }
    }

    @Test fun aBurstIsOneChange() {
        val (a, b) = pair()
        var told = 0
        app.contentResolver.registerContentObserver(FamilyDoor.uri("app.a", FamilyDoor.LOOK), false, object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) { told++ }
        })
        runBlocking { a.looks.look().join(); b.looks.look().join(); a.looks.set(true).join() }
        await("both on") { b.looks.on.value }
        quiet()
        told = 0
        val applied = b.side.applied
        for (i in 1..20) {
            a.side.now.value = start + (FamilyLook.TEXT to "${1f + i / 100f}")
            Thread.sleep(10)
        }
        await("B to hear") { b.side.now.value[FamilyLook.TEXT] == "1.2" }
        quiet()
        assertEquals(1, told)
        assertEquals(applied + 1, b.side.applied)
    }

    @Test fun whatItKeptIsThereAfterARestart() {
        val (a, _) = pair()
        runBlocking { a.looks.set(true).join() }
        val again = a.keeper()
        assertNotNull(again.kept.value)
        assertEquals(a.kept, again.kept.value)
        assertTrue(again.on.value)
    }
}
