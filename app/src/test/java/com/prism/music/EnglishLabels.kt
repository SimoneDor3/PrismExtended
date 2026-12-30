package com.prism.music

import com.prism.music.data.prefs.AppSettings

/**
 * A setting's choices keep their words from the first time they're read (Prism restarts when its language changes). A
 * test class drawn in another language that came first in a fresh test sandbox left them in that language for every class
 * after it: "Schwebend bar" in SettingsMapTest, and a dozen more failures, depending only on how many tests there were.
 * Such a class reads them in English first, in its @BeforeClass (before there's an app, so in no language's resources).
 */
internal object EnglishLabels {
    fun read() {
        val before = Strings.resources
        Strings.resources = null
        try {
            AppSettings()
            com.prism.music.ui.screens.settings.SettingsPageId.entries.forEach { it.title }
        } finally {
            Strings.resources = before
        }
    }
}
