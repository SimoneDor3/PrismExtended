package com.prism.music

import android.os.Looper
import androidx.work.WorkManager
import com.prism.music.data.looks.BuiltInLooks
import com.prism.music.data.looks.Look
import com.prism.music.data.looks.LookIcons
import com.prism.music.data.looks.LookSchedule
import com.prism.music.data.looks.LookStore
import com.prism.music.data.looks.codeBody
import com.prism.music.data.prefs.EqPresetStore
import com.prism.music.data.prefs.EqSettings
import com.prism.music.data.prefs.SavedEq
import com.prism.music.data.prefs.SettingsRepository
import com.prism.music.data.recognize.RecognitionWorker
import com.prism.music.data.recognize.Recognizer
import com.prism.music.data.recognize.Shazam
import com.prism.music.data.recognize.ShazamSignature
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowAudioRecord
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The 1.9.1 check's fixes in stored settings, Looks and song recognition. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], application = android.app.Application::class)
class PrefsAuditTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private suspend fun freshSettings() = SettingsRepository(app, scope).also { s -> s.editNow { it.clear() } }

    private fun sha1(bytes: ByteArray) = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun aSharedLooksNumbersStayWithinTheSliders(): Unit = runBlocking {
        val settings = freshSettings()
        val low = settings.previewLook(
            mapOf("text_scale" to "f:0.01", "corner_scale" to "f:-1.0", "lyrics_scale" to "f:0.0", "player_art_corners" to "i:-9", "player_blur" to "f:-2.0", "backdrop_dim" to "f:-1.0"),
        )
        assertEquals(0.85f, low.textScale)
        assertEquals(0f, low.shapes.cornerScale)
        assertEquals(0.75f, low.lyrics.scale)
        assertEquals(0, low.player.artCorners)
        assertEquals(0.5f, low.player.blur)
        assertEquals(0f, low.backdropDim)
        val high = settings.previewLook(mapOf("surface_tint_strength" to "f:99.0", "mesh_speed" to "f:99.0", "mesh_intensity" to "f:99.0"))
        assertEquals(3f, high.surfaceTintStrength)
        assertEquals(1f, high.meshSpeed)
        assertEquals(2f, high.meshIntensity)
    }

    @Test fun signingOutForgetsTheVisitorId(): Unit = runBlocking {
        val settings = freshSettings()
        settings.saveAccount("SAPISID=x", "visitor-of-the-account", "sync")
        settings.logout()
        settings.editNow { }
        val after = settings.storedOf(settings.prefsLatest())
        assertEquals("", after.cookie)
        assertEquals("", after.visitorData)
        assertEquals(0L, after.behavior.accountSavedAt)
    }

    @Test fun everyButtonUntickedStaysUnticked(): Unit = runBlocking {
        val settings = freshSettings()
        settings.setSessionButtons(emptyList())
        settings.editNow { }
        assertTrue(settings.storedOf(settings.prefsLatest()).sessionButtons.isEmpty())
    }

    @Test fun resetEverythingCoversThePlayersSettings(): Unit = runBlocking {
        val settings = freshSettings()
        val shipped = settings.storedOf(settings.prefsLatest())
        settings.setHideVolumeBar(true)
        settings.setFullBleedArtwork(true)
        settings.resetLook()
        settings.editNow { }
        val after = settings.storedOf(settings.prefsLatest())
        assertEquals(shipped.hideVolumeBar, after.hideVolumeBar)
        assertEquals(shipped.fullBleedArtwork, after.fullBleedArtwork)
    }

    /** The delegate keeps one store for the process: dropped, so this test's own file is read. */
    private fun dropStore() {
        val delegate = Class.forName("com.prism.music.data.prefs.SettingsKt").getDeclaredField("dataStore\$delegate").apply { isAccessible = true }.get(null)
        delegate.javaClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(delegate, null)
    }

    @Test fun aDamagedSettingsFileDoesNotStopTheStart() {
        val file = File(app.filesDir, "datastore/prism_settings.preferences_pb")
        file.parentFile!!.mkdirs()
        val bad = byteArrayOf(10, 127, 1, 2)
        file.writeBytes(bad)
        dropStore()
        try {
            SettingsRepository(app, scope)
            assertTrue(File(file.path + ".damaged").readBytes().contentEquals(bad))
        } finally {
            dropStore()
        }
    }

    @Test fun aCodeCopiedFromAForumStillReads() {
        assertEquals("abc", codeBody("abc这个主题"))
        assertEquals("a_b-c", codeBody("""a\_b\-c"""))
        val (preset, code) = generateSequence(1) { it + 1 }.map { SavedEq("Car ${"?>~".repeat(it % 4)}$it", List(10) { 1f }) }
            .map { it to EqPresetStore.code(it) }.first { (_, c) -> c.substringAfter(':').any { it == '_' || it == '-' } }
        val pasted = code.replace("_", "\\_").replace("-", "\\-") + "这个主题"
        assertEquals(preset.name, EqPresetStore.parse(pasted)?.name)
    }

    @Test fun savingAPresetWithOtherCapitalsKeepsItsOutput() {
        val store = EqPresetStore(app)
        store.save("Car", EqSettings())
        store.bind("bt:car", "Car")
        store.save("car", EqSettings())
        assertEquals("car", store.outputs.value["bt:car"])
    }

    @Test fun anOwnLyricsFontIsNoChangeToALook(): Unit = runBlocking {
        val settings = freshSettings()
        val looks = LookStore(app, settings, scope)
        val neon = BuiltInLooks.of("neon")!!
        looks.apply(neon)
        withTimeout(5_000) { looks.currentId.first { it == "neon" } }
        settings.setLyricsFont("CUSTOM")
        settings.editNow { }
        delay(300)
        assertEquals("neon", looks.currentId.value)
        assertNull(looks.edits(neon))
    }

    @Test fun undoingALookPutsBackTheIconsAndTheOwnFont(): Unit = runBlocking {
        val settings = freshSettings()
        val looks = LookStore(app, settings, scope)
        val font = File(app.filesDir, "fonts/app.font").apply { parentFile!!.mkdirs(); writeText("mine") }
        val theirs = "theirs".toByteArray()
        File(app.filesDir, "looks/assets").mkdirs()
        File(app.filesDir, "looks/assets/${sha1(theirs)}").writeBytes(theirs)
        val before = looks.currentIcons()
        looks.apply(Look("shared", "Shared", mapOf(Look.FONT_CHOICE to "s:CUSTOM"), LookIcons(weight = "THIN"), font = sha1(theirs)))
        withTimeout(5_000) { looks.steps.first { it.isNotEmpty() } }
        assertEquals("theirs", font.readText())
        assertEquals("THIN", looks.currentIcons().weight)
        looks.undo()
        withTimeout(5_000) { while (looks.currentIcons() != before || font.readText() != "mine") delay(20) }
    }

    @Test fun aFailedDayAndNightSwitchDoesNotEndTheApp(): Unit = runBlocking {
        val settings = freshSettings()
        val font = "theirs".toByteArray()
        File(app.filesDir, "looks/assets").mkdirs()
        File(app.filesDir, "looks/assets/${sha1(font)}").writeBytes(font)
        // A file where the fonts' folder goes: the Look's font can't be written.
        File(app.filesDir, "fonts").run { deleteRecursively(); writeText("") }
        File(app.filesDir, "looks/my-a.json").writeText("""{"id":"my-a","name":"A","values":{"font_choice":"s:CUSTOM"},"font":"${sha1(font)}"}""")
        val on = kotlinx.serialization.json.Json { encodeDefaults = true }.encodeToString(LookSchedule.serializer(), LookSchedule(on = true, day = "my-a", night = "my-a"))
        File(app.filesDir, "looks/schedule.json").writeText(on)
        var uncaught: Throwable? = null
        val watched = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> uncaught = e })
        LookStore(app, settings, watched)
        delay(1_500)
        assertNull(uncaught)
        File(app.filesDir, "fonts").delete()
    }

    @Test fun aMicrophoneThatNeverStartsEndsTheListening() {
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInShortArray(audioData: ShortArray, offsetInShorts: Int, sizeInShorts: Int, isBlocking: Boolean) = android.media.AudioRecord.ERROR_INVALID_OPERATION
        })
        val made = lazy { AppContainer(app) }
        try {
            val recognizer = made.value.recognizer
            recognizer.start(pausePrism = false)
            var tries = 0
            while (recognizer.state.value is Recognizer.State.Listening && tries++ < 300) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val state = recognizer.state.value
            recognizer.cancel()
            assertTrue("$state", state is Recognizer.State.Failed)
        } finally {
            made.closeAfterTest()
            ShadowAudioRecord.clearSource()
        }
    }

    @Test fun aCanceledAskDropsItsRequest(): Unit = runBlocking {
        val started = CountDownLatch(1)
        val dropped = CountDownLatch(1)
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            started.countDown()
            val end = System.currentTimeMillis() + 10_000
            while (!chain.call().isCanceled() && System.currentTimeMillis() < end) Thread.sleep(10)
            if (chain.call().isCanceled()) dropped.countDown()
            throw java.io.IOException("stub")
        }.build()
        val ask = launch(Dispatchers.IO) { Shazam(http).recognizeCancellable(ShazamSignature.of(ShortArray(16_000))) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        withTimeout(2_000) { ask.cancelAndJoin() }
        assertTrue(dropped.await(2, TimeUnit.SECONDS))
    }

    @Test fun aFingerprintKeptDuringARunGetsItsOwnRun() {
        runCatching { WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        RecognitionWorker.schedule(app)
        RecognitionWorker.schedule(app)
        assertEquals(2, WorkManager.getInstance(app).getWorkInfosForUniqueWork("recognitions").get(10, TimeUnit.SECONDS).size)
    }
}
