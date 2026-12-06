package com.prism.music

import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.AppSettings
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.experimental.categories.Category
import java.util.concurrent.TimeUnit

@Category(LiveNetwork::class)
class StudioTrackI219LiveTest {
    private var settings = AppSettings()
    private val http = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
    private val ytm = YouTubeMusic(InnerTube(http, { settings }, { settings = settings.copy(visitorData = it) }))
    private fun log(msg: String) = println("[live] $msg")

    /** The official music videos YouTube gives for the two songs the reporter named: each finds its studio track. */
    @Test fun theTwoNamedSongsFindTheirStudioTrack() = runBlocking {
        val want = mapOf("Gin And Juice Snoop Dogg" to "Gin and Juice", "Choosin' Texas Ella Langley" to "Choosin' Texas")
        val artists = mapOf("Gin And Juice Snoop Dogg" to "Snoop Dogg", "Choosin' Texas Ella Langley" to "Ella Langley")
        for ((q, title) in want) {
            val videos = ytm.search(q, SearchFilter.VIDEOS).items.filterIsInstance<SongItem>().map { it.song }
                .filter { v -> v.title.equals(title, true) && v.artists.any { it.name == artists[q] } }
            org.junit.Assert.assertTrue("no official video found for $q", videos.isNotEmpty())
            for (v in videos) {
                val s = ytm.songForVideo(v)
                log("${v.id} \"${v.title}\" ${v.durationSec}s -> ${s?.let { "${it.id} ${it.album?.title} ${it.durationSec}s" }}")
                org.junit.Assert.assertTrue("${v.id} (${v.durationSec}s) found no studio track", s != null && !s.isVideo && s.title.equals(title, true))
            }
        }
    }
}
