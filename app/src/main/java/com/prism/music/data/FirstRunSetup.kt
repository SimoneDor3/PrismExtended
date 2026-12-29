package com.prism.music.data

import android.content.Context
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.Routes
import com.prism.music.ui.tour.FirstSteps

/**
 * A new install's set-up (1.9.1): language, look, music, then the artist picker and First steps as before. Installs that
 * were there before never see it: not after an update, not after a restore, and not when the old welcome screen was left
 * half way. Those not set up yet get the welcome screen they had.
 */
object FirstRunSetup {
    const val LANGUAGE = 1
    const val LOOK = 2
    const val MUSIC = 3
    const val STEPS = 3

    /**
     * Whether this run starts on the set-up. [returning]: Prism was set up (or signed in) before. A set-up under way has
     * its step stored and goes on; otherwise only a first opening of a first install starts one. Ask before
     * [FirstSteps.load], which notes that Prism was opened.
     */
    fun due(context: Context, settings: AppSettings, returning: Boolean): Boolean {
        if (returning) return false
        if (settings.behavior.setupStep > 0) return true
        return FirstSteps.neverOpened(context) && !updated(context)
    }

    /** Android has put a newer APK over this install: it was there before. */
    private fun updated(context: Context): Boolean =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).let { it.lastUpdateTime != it.firstInstallTime } }.getOrDefault(true)

    /** The page Prism opens on: the set-up, the welcome screen (not set up, but not new either), or [root]. */
    fun start(settings: AppSettings, setUp: Boolean, root: String): String = when {
        settings.onboarded || settings.isLoggedIn -> root
        setUp -> Routes.SETUP
        else -> Routes.WELCOME
    }
}
