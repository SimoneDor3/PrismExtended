package com.prism.music

import com.prism.music.data.FirstRunSetup
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.BehaviorPrefs
import com.prism.music.ui.Routes
import com.prism.music.ui.tour.FirstSteps
import com.prism.music.ui.tour.Tour
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 1.9.1 (N11): who gets the set-up. A new install only: not one that is set up or signed in, not one whose old welcome
 * screen was left half way before the update, not an updated or restored one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FirstRunSetupTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val fresh = AppSettings()

    private fun tour() = app.getSharedPreferences("tour", android.content.Context.MODE_PRIVATE)

    private fun installed(first: Long, last: Long) {
        val info = shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName)
        info.firstInstallTime = first
        info.lastUpdateTime = last
    }

    @Before fun newPhone() {
        tour().edit().clear().commit()
        installed(1_000L, 1_000L)
    }

    private fun due(settings: AppSettings = fresh, returning: Boolean = false) = FirstRunSetup.due(app, settings, returning)

    @Test fun aNewInstallIsSetUp() {
        assertTrue(due())
        assertEquals(Routes.SETUP, FirstRunSetup.start(fresh, setUp = true, root = Routes.HOME))
    }

    @Test fun anInstallThatIsSetUpOrSignedInNeverIs() {
        assertFalse(due(returning = true))
        assertEquals(Routes.HOME, FirstRunSetup.start(fresh.copy(onboarded = true), setUp = false, root = Routes.HOME))
        assertEquals(Routes.HOME, FirstRunSetup.start(fresh.copy(cookie = "SAPISID=x"), setUp = false, root = Routes.HOME))
        // Restored while a set-up was under way (Prism's own backup carries onboarded): straight in.
        assertEquals(Routes.HOME, FirstRunSetup.start(fresh.copy(onboarded = true), setUp = true, root = Routes.HOME))
    }

    @Test fun theOldWelcomeLeftHalfWayBeforeTheUpdateKeepsIt() {
        // Since 1.8.8 the first opening noted First steps; that is what an opened install looks like.
        FirstSteps.load(app, returning = false)
        assertFalse(due())
        assertEquals(Routes.WELCOME, FirstRunSetup.start(fresh, setUp = false, root = Routes.HOME))
        // Before that, only the old tour's version.
        tour().edit().clear().commit()
        Tour.markSeen(app)
        assertFalse(due())
    }

    @Test fun anUpdatedInstallThatNoteNothingIsNotSetUp() {
        installed(1_000L, 2_000L)
        assertFalse(due())
    }

    @Test fun aSetUpUnderWayGoesOn() {
        FirstSteps.load(app, returning = false)
        installed(1_000L, 2_000L)
        assertTrue("after a language change, a killed process or an update", due(fresh.copy(behavior = BehaviorPrefs(setupStep = 2))))
    }

    /** The activity asks before First steps notes that Prism was opened; asked after, nobody would be new. */
    @Test fun theActivityAsksBeforeFirstStepsNotesTheOpening() {
        val main = File("src/main/java/com/prism/music/MainActivity.kt").readText()
        val asks = main.indexOf("FirstRunSetup.due(")
        val notes = main.indexOf("FirstSteps.load(")
        assertTrue("asked ($asks) before noted ($notes)", asks in 0 until notes)
        // And the step is in the store by then, not on its way.
        val kept = main.indexOf("runBlocking { c.settings.keepSetupStep(com.prism.music.data.FirstRunSetup.LANGUAGE) }")
        assertTrue("stored ($kept) before noted ($notes)", kept in 0 until notes)
        assertTrue("the graph starts where the set-up says", "FirstRunSetup.start(settings, c.setUpDue == true, root)" in main)
        assertTrue("the first run's pages are in the graph", "firstRunPages(navController, bottomPadding, goRoot)" in main)
    }
}
