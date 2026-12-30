package com.prism.music.family

import com.prism.family.FamilyDoor
import com.prism.family.FamilyLook
import com.prism.music.ThemeLooksPageHarness
import com.prism.music.data.Backup
import com.prism.music.data.looks.BuiltInLooks
import com.prism.music.data.looks.Look
import com.prism.music.data.prefs.Corners
import com.prism.music.data.prefs.FontChoice
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.ui.theme.IconWeight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The table between Prism's Look settings and the shared words, on the app's real settings, Looks and Undo. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FamilySharedLookTest : ThemeLooksPageHarness() {
    private val side by lazy { PrismLookSide(container.settings, container.looks) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() = scope.cancel()

    private suspend fun look() = container.settings.lookValuesOf(container.settings.prefsLatest())
    private suspend fun settings() = container.settings.storedOf(container.settings.prefsLatest())

    @Test fun hearingItsOwnLookChangesNothing() = runBlocking {
        for (l in BuiltInLooks.all) {
            container.looks.apply(l, quiet = true)
            val kept = look()
            side.apply(side.values())
            assertEquals(l.name, kept, look())
        }
    }

    @Test fun anotherAppSayingALookGivesThatLook() = runBlocking {
        val said = BuiltInLooks.all.map { container.looks.apply(it, quiet = true); it.name to side.values() }
        for ((name, words) in said.reversed()) {
            side.apply(words)
            val now = side.values()
            for ((key, word) in words) assertEquals("$name $key", word, now[key])
            val kept = look()
            side.apply(words)
            assertEquals("$name twice", kept, look())
        }
    }

    @Test fun finerSettingsThanTheWordsStay() = runBlocking {
        // A corner slider set by hand and liquid glass in its regular kind are both said in coarser words.
        container.settings.applyLook(look() + mapOf("corner_scale" to "f:1.3", "liquid_glass" to "b:1", "glass_kind" to "s:REGULAR"))
        val words = side.values()
        assertEquals("extra", words[FamilyLook.CORNERS])
        assertEquals("frosted", words[FamilyLook.GLASS])
        val kept = look()
        side.apply(words)
        assertEquals(kept, look())
        // A different word does set it, and the hand-set scale gives way.
        side.apply(words + (FamilyLook.CORNERS to "sharp"))
        assertEquals(Corners.SHARP, settings().corners)
        assertNull(settings().shapes.cornerScale)
        assertTrue(settings().liquidGlass)
    }

    @Test fun eachWordSetsItsSetting() = runBlocking {
        val theirs = mapOf(
            FamilyLook.MODE to "light", FamilyLook.BLACK to "1", FamilyLook.LIGHT to "white", FamilyLook.COLOR to "wallpaper",
            FamilyLook.ACCENT to "#123456", FamilyLook.SPECTRUM to "CUSTOM", FamilyLook.STOPS to "#FF0000,#00FF00",
            FamilyLook.FONT to "SERIF", FamilyLook.TEXT to "1.1", FamilyLook.CORNERS to "subtle", FamilyLook.ICONS to "bold",
            FamilyLook.GLASS to "clear", FamilyLook.LESS_MOTION to "1",
        )
        side.apply(theirs)
        assertEquals(theirs, side.values())
        assertEquals(IconWeight.BOLD.name, container.looks.currentIcons().weight)
        // Colors of the listener's own leave the light white, as the door shows it.
        await { stored.lightStyle == com.prism.music.data.prefs.LightStyle.WHITE && stored.spectrumPreset == "CUSTOM" }
        assertTrue(DoorLook.colors(container).isNotEmpty())
        assertTrue(DoorLook.colors(container).all { c -> (c ushr 24) == 0xFF && (c shr 16 and 0xFF) == (c and 0xFF) && (c shr 8 and 0xFF) == (c and 0xFF) })
    }

    @Test fun whatPrismCannotHaveOrDoesNotKnowIsSkipped() = runBlocking {
        side.apply(mapOf(FamilyLook.FONT to "SERIF"))
        val kept = look()
        side.apply(mapOf(FamilyLook.FONT to "CUSTOM", FamilyLook.SPECTRUM to "NOT_YET_MADE", FamilyLook.TEXT to "1.0"))
        assertEquals(kept, look())
        // Too big for Prism's slider: as big as it goes.
        side.apply(mapOf(FamilyLook.TEXT to "2.0"))
        assertEquals(1.25f, settings().textScale, 0.001f)
        // The phone's own font is nothing to pass on.
        container.settings.applyLook(look() + (Look.FONT_CHOICE to "s:${FontChoice.SYSTEM.name}"))
        assertNull(side.values()[FamilyLook.FONT])
        // And another app's change doesn't take it away, while the rest is taken.
        side.apply(mapOf(FamilyLook.FONT to "SERIF", FamilyLook.CORNERS to "sharp"))
        assertEquals(FontChoice.SYSTEM, settings().fontChoice)
        assertEquals("sharp", side.values()[FamilyLook.CORNERS])
    }

    @Test fun undoTakesTheirLookBackAndThatGoesOut() {
        var theirs: FamilyLook? = null
        val keeper = FamilyLooks(
            RuntimeEnvironment.getApplication(), side, MutableStateFlow(false), scope,
            others = { listOf("app.other") }, ask = { theirs },
        )
        theirs = FamilyLook().changed("app.other", now = System.currentTimeMillis(), on = true, values = mapOf(FamilyLook.CORNERS to "sharp", FamilyLook.MODE to "light"))
        runBlocking { keeper.look().join() }
        await("their look") { stored.corners == Corners.SHARP && stored.themeMode == ThemeMode.LIGHT }
        await("a step in History") { container.looks.steps.value.isNotEmpty() }
        assertEquals("app.other", keeper.kept.value.by)
        container.looks.undo()
        await("Undo") { stored.corners == Corners.ROUND && stored.themeMode == ThemeMode.SYSTEM }
        await("it to go out") { keeper.kept.value.values[FamilyLook.CORNERS] == "round" }
        assertEquals(container.app.packageName, keeper.kept.value.by)
    }

    @Test fun theDoorAnswersTheKeptLookAndItsColors() {
        val answer = FamilyLook.fromJson(DoorLook.look(container).getString(FamilyDoor.LOOK_DOC))!!
        assertEquals(false, answer.on)
        val colors = DoorLook.colors(container)
        assertTrue(colors.size >= 2)
        assertArrayEquals(colors, DoorLook.colors(container))
        assertTrue(colors.all { it ushr 24 == 0xFF })
    }

    @Test fun itIsNotBackedUp() = assertNull(Backup.prefsPart(FamilyLooks.PREFS))
}
