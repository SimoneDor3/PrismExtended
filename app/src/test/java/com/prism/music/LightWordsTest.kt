package com.prism.music

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Light" is three words: the light of a lamp (Your light), the opposite of dark, and thin letters. One text stood for all
 * three, so the theme read "光" in Japanese and "Licht" in German (1.9.1's check, in 1.9.0 too).
 */
class LightWordsTest {
    private val res = File("src/main/res")
    private val languages = res.listFiles { f -> f.name.startsWith("values-") && File(f, "strings.xml").exists() }!!.sortedBy { it.name }

    private fun words(dir: File): Map<String, String> =
        Regex("<string name=\"(light|dark|thin|regular|bold|theme_light|weight_light)\">([^<]*)</string>")
            .findAll(File(dir, "strings.xml").readText()).associate { it.groupValues[1] to it.groupValues[2] }

    @Test fun theThemeAndTheWeightHaveWordsOfTheirOwnInEveryLanguage() {
        assertEquals(31, languages.size)
        for (dir in languages) {
            val w = words(dir)
            assertTrue(dir.name, w.size == 7)
            // Dutch "licht" is all three; Swedish "ljus" is the lamp's and the theme's.
            if (dir.name !in setOf("values-nl", "values-sv")) assertNotEquals("${dir.name}: the theme", w["light"], w["theme_light"])
            if (dir.name != "values-nl") assertNotEquals("${dir.name}: the weight", w["light"], w["weight_light"])
            assertEquals("${dir.name}: the weights apart", 4, setOf(w["thin"], w["weight_light"], w["regular"], w["bold"]).size)
            assertNotEquals("${dir.name}: light and dark", w["dark"], w["theme_light"])
        }
    }

    @Test fun theChoicesUseThem() {
        val prefs = File("src/main/java/com/prism/music/data/prefs/Settings.kt").readText()
        assertTrue(prefs.contains("SYSTEM(tr(R.string.system)), LIGHT(tr(R.string.theme_light))"))
        assertTrue("no weight or theme says the lamp's word", !prefs.contains("LIGHT(tr(R.string.light)"))
    }
}
