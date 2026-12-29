package com.prism.music

import android.app.Application
import com.prism.music.data.canvas.Bars
import com.prism.music.data.looks.LookLabels
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ImmersiveArt
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.ui.player.stretchTransform
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** I397 (#862): "Stretch" for Immersive artwork (still and moving covers, Looks, backup, older/newer Looks). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImmersiveStretchTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun repo() = SettingsRepository(context, CoroutineScope(SupervisorJob() + Dispatchers.Default))

    @Test fun stretchChoiceExistsAndDefaultIsUnchanged() {
        assertEquals(ImmersiveArt.ZOOMED, AppSettings().immersiveArt)
        assertTrue(ImmersiveArt.STRETCH in ImmersiveArt.entries)
        assertEquals("Stretch", ImmersiveArt.STRETCH.label)
        assertEquals("Stretch", LookLabels.value("immersive_art", "s:STRETCH"))
    }

    @Test fun stretchTransformFillsBoundsWithoutCropping() {
        // Without black bars: identity matrix (TextureView stretches full frame to its bounds).
        val id = stretchTransform(1080f, 2400f, Bars.NONE)
        assertEquals(1f, id[0], 0.001f)
        assertEquals(1f, id[1], 0.001f)
        assertEquals(0f, id[2], 0.001f)
        assertEquals(0f, id[3], 0.001f)

        // With 10% top and 10% bottom bars: active 80% stretches to 100% height, shifted up by 10%.
        val barred = stretchTransform(1000f, 2000f, Bars(top = 0.1f, bottom = 0.1f))
        assertEquals(1f, barred[0], 0.001f)
        assertEquals(1.25f, barred[1], 0.001f)
        assertEquals(0f, barred[2], 0.001f)
        assertEquals(-250f, barred[3], 0.01f)
    }

    @Test fun looksAndBackupHandleStretchAndOlderOrNewerValues(): Unit = runBlocking {
        val r = repo()
        // A Look with STRETCH round-trips.
        r.applyLook(mapOf("immersive_art" to "s:STRETCH"))
        val applied = withTimeout(5_000) { r.flow.first { it.immersiveArt == ImmersiveArt.STRETCH } }
        assertEquals(ImmersiveArt.STRETCH, applied.immersiveArt)
        assertEquals("s:STRETCH", r.forBackup(settings = true, accounts = false)["immersive_art"])

        // A backup restore brings STRETCH back.
        val snap = r.forBackup(settings = true, accounts = false)
        r.setImmersiveArt(ImmersiveArt.WHOLE)
        withTimeout(5_000) { r.flow.first { it.immersiveArt == ImmersiveArt.WHOLE } }
        r.fromBackup(snap, settings = true, accounts = false)
        withTimeout(5_000) { r.flow.first { it.immersiveArt == ImmersiveArt.STRETCH } }

        // A Look from an older Prism (without immersive_art) opens with the default.
        assertEquals(ImmersiveArt.ZOOMED, r.previewLook(emptyMap()).immersiveArt)
        assertEquals(ImmersiveArt.FILL, r.previewLook(mapOf("immersive_art" to "s:FILL")).immersiveArt)

        // A Look from a newer Prism (with an unknown value) opens cleanly and falls back to default.
        assertEquals(ImmersiveArt.ZOOMED, r.previewLook(mapOf("immersive_art" to "s:FUTURE_MODE")).immersiveArt)
    }
}
