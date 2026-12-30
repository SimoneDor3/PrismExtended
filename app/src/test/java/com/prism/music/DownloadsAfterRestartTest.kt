package com.prism.music

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import com.prism.music.download.PrismDownloadService
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.net.UnknownHostException

/** 1.9.1 audit: the download list as Prism finds it when it starts, and what becomes of it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@OptIn(UnstableApi::class)
class DownloadsAfterRestartTest {
    private val app = RuntimeEnvironment.getApplication()
    private val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val made = lazy {
        // On Wi-Fi, but YouTube doesn't answer.
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        TestHooks.network = Interceptor { chain ->
            asked += okio.Buffer().also { chain.request().body?.writeTo(it) }.readUtf8()
            throw UnknownHostException("offline (test)")
        }
        AppContainer(app)
    }
    private val container by made
    private val index by lazy { DefaultDownloadIndex(container.databaseProvider) }

    @After fun clear() {
        TestHooks.network = null
        if (made.isInitialized()) runCatching { container.db.clearAllTables() }
        made.closeAfterTest()
    }

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!ok()) {
            assertTrue("never: $what", System.currentTimeMillis() < end)
            idle()
        }
    }

    private fun idle() { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }

    private fun json(song: Song) = InnerTube.json.encodeToString(Song.serializer(), song)
    private fun download(id: String, state: Int, data: String = json(Song(id, "Title"))) = Download(
        DownloadRequest.Builder(id, Uri.parse("prism://audio/$id")).setData(data.toByteArray()).build(),
        state, 1L, 1L, -1L, Download.STOP_REASON_NONE,
        if (state == Download.STATE_FAILED) Download.FAILURE_REASON_UNKNOWN else Download.FAILURE_REASON_NONE,
    )
    /** In the list since before this start of Prism: call before anything uses [AppContainer.downloads]. */
    private fun was(id: String, state: Int, data: String = json(Song(id, "Title"))) = index.putDownload(download(id, state, data))
    private fun state(id: String): Int? = index.getDownload(id)?.state

    /** Smart Downloads' worker, started by itself, saw an empty list and fetched songs that were there. */
    @Test fun theListCanBeWaitedFor() {
        was("song", Download.STATE_COMPLETED)
        runBlocking { container.downloads.awaitLoaded() }
        assertEquals(Download.STATE_COMPLETED, container.downloads.downloads.value["song"]?.state)
    }

    /** Whether the download service was told to go on since the last look. */
    private fun toldToGoOn(): Boolean = generateSequence { shadowOf(app).nextStartedService }
        .toList().any { it.action == DownloadService.ACTION_RESUME_DOWNLOADS && it.component?.className == PrismDownloadService::class.java.name }

    /** A download cut off by Prism closing stood still until another one was started. */
    @Test fun anUnfinishedDownloadGoesOnWhenPrismOpens() {
        was("done", Download.STATE_COMPLETED)
        was("half", Download.STATE_QUEUED)
        container.visible.value = true
        assertTrue("Media3 starts out paused", container.downloads.manager.downloadsPaused)
        until("the downloads go on") { toldToGoOn() }
    }

    @Test fun nothingUnfinishedStartsNothing() {
        was("done", Download.STATE_COMPLETED)
        was("failed", Download.STATE_FAILED)
        container.visible.value = true
        runBlocking { container.downloads.awaitLoaded() }
        repeat(25) { idle(); assertFalse("no service for a list that's done", toldToGoOn()) }
    }

    /** The six hours between tries went by "(403)", which isn't in the text in every language (Japanese: （403）). */
    @Test fun aRefusedDownloadWaitsItsTurnInEveryLanguage() {
        app.getSharedPreferences("download_failures", 0).edit()
            .putString("song", "YouTube がダウンロード リンクを拒否しました（403）。").putString("vpic:song", "YouTube がダウンロード リンクを拒否しました（403）。").commit()
        val now = System.currentTimeMillis()
        app.getSharedPreferences("download_auto_retry", 0).edit().putLong("song", now).putLong("vpic:song", now).commit()
        was("song", Download.STATE_FAILED)
        was("vpic:song", Download.STATE_FAILED)
        val downloads = container.downloads
        runBlocking { downloads.awaitLoaded() }
        downloads.retryFailed(auto = true)
        repeat(25) { idle() }
        assertEquals("not by itself yet", listOf(Download.STATE_FAILED, Download.STATE_FAILED), listOf(state("song"), state("vpic:song")))
        downloads.retryFailed()
        until("\"Try again\" does") { state("song") != Download.STATE_FAILED && state("vpic:song") != Download.STATE_FAILED }
    }

    /** A music video's parts never had their refusal noted, so they were asked for again at every start and reconnect. */
    @Test fun aRefusedVideoPartIsNoted() {
        val downloads = container.downloads
        runBlocking { downloads.awaitLoaded() }
        val listeners = DownloadManager::class.java.getDeclaredField("listeners").apply { isAccessible = true }.get(downloads.manager) as Iterable<*>
        fun tell(d: Download, e: Exception?) = listeners.toList().forEach { (it as DownloadManager.Listener).onDownloadChanged(downloads.manager, d, e) }
        val refused = HttpDataSource.InvalidResponseCodeException(403, "Forbidden", null, emptyMap(), DataSpec(Uri.EMPTY), ByteArray(0))
        tell(download("vpic:song", Download.STATE_FAILED), refused)
        assertTrue("${downloads.failures.value}", "403" in downloads.failures.value["vpic:song"].orEmpty())
        tell(download("vpic:song", Download.STATE_COMPLETED), null)
        assertTrue("here now", downloads.failures.value.isEmpty())
    }

    /** A music video saved while videos play as their songs: its download is kept as songA's. */
    private fun videoKeptAsItsSong() {
        app.getSharedPreferences("download_standins", 0).edit().putString("vidA", "songA").commit()
        was("songA", Download.STATE_COMPLETED)
    }

    @Test fun deletingTheSongDeletesTheVideoThatCameDownAsIt() {
        videoKeptAsItsSong()
        val part = """{"song":${json(Song("vidA", "Video", isVideo = true))},"videoId":"vidA"}"""
        was("vpic:vidA", Download.STATE_COMPLETED, part)
        was("vaud:vidA", Download.STATE_COMPLETED, part)
        was("vpic:other", Download.STATE_COMPLETED, part.replace("vidA", "other"))
        val downloads = container.downloads
        runBlocking { downloads.awaitLoaded() }
        assertEquals(setOf("vidA", "other"), downloads.videos.value.keys)
        downloads.removeMany(listOf("songA"))
        until("all of it is gone") { listOf("songA", "vpic:vidA", "vaud:vidA").all { state(it) == null } }
        assertEquals("another song's video stays", Download.STATE_COMPLETED, state("vpic:other"))
    }

    /** Only the picture was saved: offline the video had no sound, as the song's isn't timed to it. */
    @Test fun aVideoKeptAsItsSongIsSavedWithItsOwnSound() {
        videoKeptAsItsSong()
        val before = container.settings.current.let { it.radioSongsOnly to it.songsEverywhere }
        container.settings.setRadioSongsOnly(true)
        container.settings.setSongsEverywhere(true)
        until("songs, not videos") { container.settings.current.let { it.radioSongsOnly && it.songsEverywhere } }
        try {
            val downloads = container.downloads
            runBlocking { downloads.awaitLoaded() }
            downloads.downloadVideo(Song("vidA", "Video", isVideo = true))
            until("the picture and its sound") { state("vpic:vidA") != null && state("vaud:vidA") != null }
            assertEquals("the video's own", "vidA", index.getDownload("vaud:vidA")!!.request.customCacheKey)
        } finally {
            container.settings.setRadioSongsOnly(before.first)
            container.settings.setSongsEverywhere(before.second)
            until("as before") { container.settings.current.let { it.radioSongsOnly to it.songsEverywhere } == before }
        }
    }

    /** A kept playlist whose read failed was left alone for an hour, as if it had been read. */
    @Test fun aKeptPlaylistThatCouldntBeReadIsDueAgain() {
        container.keptPlaylists.set("PLtest", keep = true)
        until("it's asked for") { asked.any { "PLtest" in it } }
        repeat(10) { idle() }
        val reads = app.getSharedPreferences("kept_playlists", 0).all
        container.keptPlaylists.set("PLtest", keep = false)
        assertTrue("not noted as read: $reads", reads.isEmpty())
    }
}
