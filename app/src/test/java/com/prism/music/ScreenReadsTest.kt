package com.prism.music

import androidx.camera.core.CameraSelector
import com.prism.music.ui.screens.bindAnyCamera
import com.prism.music.ui.screens.readSection
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** 1.9.1 audit: an artist page's sections that failed or were left part-way, and scanning without a back camera. */
@RunWith(RobolectricTestRunner::class)
class ScreenReadsTest {
    @Test fun onlyARealAnswerCounts() = runBlocking {
        assertEquals("a" to true, readSection("") { "a" })
        assertEquals("" to false, readSection("") { throw IOException("no network") })
        // Left part-way, also when the read swallows the cancellation itself: nothing after it runs.
        var answered: Pair<String, Boolean>? = null
        val job: Job = launch { answered = readSection("") { currentCoroutineContext().cancel(); "half" } }
        job.join()
        assertNull(answered)
        var cancelled = false
        try { readSection("") { throw CancellationException("left") } } catch (e: CancellationException) { cancelled = true }
        assertTrue(cancelled)
    }

    @Test fun withoutABackCameraTheFrontOneIsUsed() {
        val tried = mutableListOf<CameraSelector>()
        assertTrue(bindAnyCamera { tried += it; require(it == CameraSelector.DEFAULT_FRONT_CAMERA) })
        assertEquals(listOf(CameraSelector.DEFAULT_BACK_CAMERA, CameraSelector.DEFAULT_FRONT_CAMERA), tried)
        assertFalse(bindAnyCamera { error("no camera") })
    }
}
