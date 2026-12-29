package com.prism.music

import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.AppUpdate
import com.prism.music.data.ArtworkStore
import com.prism.music.data.ModelStore
import com.prism.music.data.UpdateChecker
import com.prism.music.data.UpdateProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

/** 1.9.1 review of the data layer: what downloads leave on the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DataAuditFilesTest {
    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()

    private fun answering(body: () -> ResponseBody, asked: () -> Unit = {}) = OkHttpClient.Builder().addInterceptor { chain ->
        asked()
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fake").body(body()).build()
    }.build()

    @Test fun aSmallOriginalIsFetchedOnce() = runBlocking {
        val cover = ByteArrayOutputStream().also {
            Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it)
        }.toByteArray()
        var requests = 0
        val http = answering({ cover.toResponseBody("image/jpeg".toMediaType()) }) { requests++ }
        val left = File(context.filesDir, "artwork").apply { mkdirs() }.resolve("abc.1.2.tmp").apply { writeText("half") }
        val url = "https://lh3.googleusercontent.com/small=w544-h544"
        val store = ArtworkStore(context, http)
        assertFalse("a save cut off by the app's end is cleared", left.exists())
        assertTrue(store.save(url))
        assertTrue(store.save(url))
        assertTrue(ArtworkStore(context, http).save(url))
        assertEquals(1, requests)
    }

    @Test fun aCutOffModelDownloadTakesNoSpace() = runBlocking {
        val cut = object : ResponseBody() {
            override fun contentType() = "application/zip".toMediaType()
            override fun contentLength() = 1_000L
            override fun source() = object : okio.Source {
                private var sent = false
                override fun read(sink: okio.Buffer, byteCount: Long): Long {
                    if (sent) throw java.io.IOException("connection lost")
                    sent = true
                    sink.write(ByteArray(10))
                    return 10
                }
                override fun timeout() = okio.Timeout.NONE
                override fun close() {}
            }.buffer()
        }
        val model = ModelStore.Model.JAPANESE
        assertFalse(ModelStore(context, answering({ cut })).download(model))
        assertFalse(File(context.filesDir, "models/${model.file}.part").exists())
    }

    @Test fun anUpdateThatDoesntCheckOutIsDeleted() {
        shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
        val apk = File(context.cacheDir, "updates").apply { mkdirs() }.resolve("Prism-99.0.0.apk").apply { writeText("not an app") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val updates = UpdateChecker(context, OkHttpClient(), scope)
            updates.install(AppUpdate("99.0.0", "https://example.invalid/Prism.apk"))
            val until = System.currentTimeMillis() + 5_000
            while (updates.progress.value !is UpdateProgress.Failed && System.currentTimeMillis() < until) Thread.sleep(10)
            assertTrue("${updates.progress.value}", updates.progress.value is UpdateProgress.Failed)
            assertFalse(apk.exists())
        } finally {
            scope.cancel()
        }
    }
}
