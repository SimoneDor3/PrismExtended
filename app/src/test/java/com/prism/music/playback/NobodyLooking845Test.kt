package com.prism.music.playback

import android.net.ConnectivityManager
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.TestHooks
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController

/**
 * #845, the A16's third reading: with the player closed and the screen off, 37.9 MB an hour of Canvas and video came in
 * that nobody could see: loops for the songs ahead, and a music video's sync measure that ran for nearly five minutes.
 * Neither fetches anything now until the player is up on a screen that's on; then both go ahead.
 */
@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class NobodyLooking845Test {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private var service: ServiceController<PlaybackService>? = null

    private fun pass(ms: Long, until: () -> Boolean = { false }) {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end && !until()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            Thread.sleep(2)
        }
    }

    /** [ms] of real time (Load ahead's own wait is real time), the main thread kept going. */
    private fun real(ms: Long, until: () -> Boolean = { false }) {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end && !until()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            Thread.sleep(20)
        }
    }

    @Before fun fresh() { requests.clear(); bytes.clear(); gate = java.util.concurrent.CountDownLatch(1); gateUsed.set(false) }

    /** Bytes read of the googlevideo answers for ids holding [tag]. */
    private fun total(tag: String) = bytes.filterKeys { tag in it }.values.sumOf { it.get() }

    private val callers = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())

    @After fun tearDown() {
        service?.let { runCatching { it.destroy() } }
        service = null
        PlaybackServices.running = null
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun wifi() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        shadowOf(cm).setActiveNetworkInfo(
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, android.net.NetworkInfo.State.CONNECTED,
            ),
        )
        assertTrue(!cm.isActiveNetworkMetered)
    }

    /** Canvas on, with loops from music videos (as on the A16). */
    private fun loopsOn() {
        c.settings.setCanvasEnabled(true)
        c.settings.setCanvasUseVideos(true)
        c.settings.setCanvasFillsBackground(true)
        pass(10_000) { c.settings.current.behavior.canvas.let { it.enabled && it.useVideos && it.fillsBackground } }
        assertTrue(c.settings.current.behavior.canvas.useVideos)
    }

    private fun asksAbout(word: String) = synchronized(requests) { requests.filter { word in it } }

    private fun song(id: String) = Song(id, "Title $id", listOf(ArtistRef("Artist $id")), durationSec = 200)

    @Test(timeout = 120_000) fun withThePlayerClosedAndTheScreenOffNoLoopIsFetchedForTheSongsAhead() {
        wifi(); loopsOn()
        c.visible.value = false
        c.canvasAhead.ahead(listOf(song("cv845a"), song("cv845b")))
        // Load ahead's own wait is 8 s; then a song's loop is looked for and fetched.
        real(15_000)
        assertEquals("asked about the songs ahead: ${asksAbout("cv845")}", emptyList<String>(), asksAbout("cv845"))
    }

    @Test(timeout = 120_000) fun withThePlayerUpTheLoopsAheadAreLookedFor() {
        wifi(); loopsOn()
        c.visible.value = true
        c.playerShown.value = true
        c.canvasAhead.ahead(listOf(song("cv845c")))
        real(20_000) { asksAbout("cv845c").isNotEmpty() }
        assertTrue("its loop is looked for: $requests", asksAbout("cv845c").isNotEmpty())
    }

    @Test(timeout = 120_000) fun thePlayerComingUpLooksForTheLoopsThatWaited() {
        wifi(); loopsOn()
        c.visible.value = false
        c.canvasAhead.ahead(listOf(song("cv845d")))
        real(11_000)
        assertEquals(emptyList<String>(), asksAbout("cv845d"))
        c.visible.value = true
        c.playerShown.value = true
        c.canvasAhead.ahead(listOf(song("cv845d")))
        real(20_000) { asksAbout("cv845d").isNotEmpty() }
        assertTrue("$requests", asksAbout("cv845d").isNotEmpty())
    }

    /** Someone who watches music videos: songs are measured against theirs ahead, but only while the player shows. */
    @Test(timeout = 120_000) fun withThePlayerClosedAndTheScreenOffNoMusicVideoIsMeasured() {
        wifi()
        service = Robolectric.buildService(PlaybackService::class.java).create()
        shadowOf(Looper.getMainLooper()).idle()
        c.videoSync.noteWatched()
        c.visible.value = false
        service!!.get().prefetchVideo(song("vs845song"), "vs845video")
        // The measure waits ~3 s for the song to be under way (it isn't the player's), then fetches both.
        pass(20_000)
        val fetched = asksAbout("googlevideo").filter { "vs845" in it }
        assertEquals("fetched for the video's sync: $fetched", emptyList<String>(), fetched)
    }

    @Test(timeout = 120_000) fun withThePlayerUpAMusicVideoIsMeasuredAhead() {
        wifi()
        service = Robolectric.buildService(PlaybackService::class.java).create()
        shadowOf(Looper.getMainLooper()).idle()
        c.videoSync.noteWatched()
        c.visible.value = true
        c.playerShown.value = true
        service!!.get().prefetchVideo(song("vs845song2"), "vs845video2")
        pass(30_000) { asksAbout("googlevideo").any { "vs845video2" in it } }
        assertTrue("$requests", asksAbout("googlevideo").any { "vs845video2" in it })
    }

    /** The player going out of sight (the screen off) stops a measure under way: nothing more is fetched for it. */
    @Test(timeout = 120_000) fun aMeasureUnderWayStopsWhenThePlayerGoesOutOfSight() {
        wifi()
        service = Robolectric.buildService(PlaybackService::class.java).create()
        shadowOf(Looper.getMainLooper()).idle()
        c.videoSync.noteWatched()
        c.visible.value = true
        c.playerShown.value = true
        service!!.get().prefetchVideo(song("vs845song3"), "vs845video3")
        fun began() = asksAbout("googlevideo").any { "845song3" in it || "845video3" in it }
        pass(20_000) { began() }
        assertTrue("it began: $requests", began())
        c.visible.value = false
        // Looked at every 64 KB of each answer (16 reads here): a few seconds' grace, then nothing more comes in.
        real(4_000)
        val atStop = total("845song3") + total("845video3")
        real(4_000)
        val after = total("845song3") + total("845video3") - atStop
        println("#845 video sync stopped after $atStop bytes; $after more after that")
        assertEquals("nothing more fetched once it stopped", 0L, after)
        assertTrue("not remembered as unmatched: asked again when the player shows", c.videoSync.cached("vs845song3", "vs845video3") == null)
    }

    /** A caller that goes away (cancelled) no longer counts: with nobody else waiting, the measure stops. */
    @Test(timeout = 120_000) fun aCallerThatWentAwayDoesntKeepAMeasureGoing() {
        wifi()
        val job = callers.launch { c.videoSync.lagMs("vs845slow4song", "vs845slow4video") }
        real(20_000) { total("slow4") > 0 }
        assertTrue("it began: $requests", total("slow4") > 0)
        job.cancel()
        // Reads here take 120 ms, so a 64 KB look comes within ~2 s.
        real(4_000)
        val atStop = total("slow4")
        real(4_000)
        assertEquals("nothing more fetched once its caller went away (stopped after $atStop bytes)", atStop, total("slow4"))
    }

    /** Another caller still waiting keeps it going when one goes away. */
    @Test(timeout = 120_000) fun oneCallerGoingAwayLeavesItForTheOther() {
        wifi()
        val a = callers.launch { c.videoSync.lagMs("vs845slow5song", "vs845slow5video") }
        val b = callers.launch { c.videoSync.lagMs("vs845slow5song", "vs845slow5video") }
        try {
            real(20_000) { total("slow5") > 0 }
            a.cancel()
            real(3_000)
            val then = total("slow5")
            real(3_000)
            assertTrue("still fetched for the caller waiting: $then, then ${total("slow5")}", total("slow5") > then)
        } finally { b.cancel() }
    }

    /**
     * A caller that comes once a measure has stopped (its other half still winding down) gets a new measure, not the
     * stopped one's empty answer: the video's sync was otherwise never asked again while the player stayed up.
     */
    @Test(timeout = 120_000) fun aCallerAfterAMeasureStoppedStartsANewOne() {
        wifi()
        var seen = true
        val a = callers.launch { c.videoSync.lagMs("vs845gate6slowsong", "vs845gate6video") { seen } }
        try {
            // The video's answer holds after its first 4 KB (gate), so that half is still under way when the song's stops.
            real(20_000) { total("gate6slowsong") > 0 && total("gate6video") > 0 }
            assertTrue("both began: $requests", total("gate6slowsong") > 0 && total("gate6video") > 0)
            seen = false
            // The song's half stops at its next 64 KB look (its reads take 120 ms): once nothing more comes in, it has.
            var last = -1L
            for (i in 0 until 40) { val now = total("gate6slowsong"); if (now == last) break; last = now; real(600) }
            val asked = asksAbout("googlevideo").count { "gate6" in it }
            val b = callers.async { c.videoSync.lagMs("vs845gate6slowsong", "vs845gate6video") }
            real(15_000) { asksAbout("googlevideo").count { "gate6" in it } > asked || b.isCompleted }
            assertTrue(
                "a new measure was started for the new caller: ${asksAbout("googlevideo").filter { "gate6" in it }}",
                asksAbout("googlevideo").count { "gate6" in it } > asked,
            )
            b.cancel()
        } finally { gate.countDown(); a.cancel() }
    }

    /**
     * Third read, 2: the clean-up of files left by a closed app ran beside the first measure and could take its new file.
     * The folder here is slow to list: it waits for a measure's file to turn up, 5 s at most.
     */
    @Test(timeout = 120_000) fun theCleanUpAtTheStartNeverTakesANewMeasuresFile() {
        wifi()
        val folder = java.io.File(app.cacheDir, "sync845").apply { mkdirs() }
        java.io.File(folder, "sync_left.part").writeText("old")
        val seen = java.util.concurrent.atomic.AtomicReference<List<String>>()
        val slow = object : java.io.File(folder.path) {
            override fun listFiles(filter: java.io.FileFilter?): Array<java.io.File>? {
                val end = System.nanoTime() + 5_000_000_000
                while (System.nanoTime() < end && (list()?.size ?: 0) < 2) Thread.sleep(20)
                return super.listFiles(filter).also { l -> seen.set(l.orEmpty().map { it.name }) }
            }
        }
        val there = object : android.content.ContextWrapper(app) { override fun getCacheDir(): java.io.File = slow }
        val sync = VideoSync(there, c.streamHttp, c.streams, callers)
        val job = callers.launch { sync.lagMs("vs845slow8song", "vs845slow8video") }
        try {
            real(20_000) { total("slow8") > 0 }
            assertTrue("the measure goes ahead: $requests", total("slow8") > 0)
            real(8_000) { seen.get() != null }
            assertEquals("only what was left before is taken", listOf("sync_left.part"), seen.get())
            assertTrue("and it's gone", !java.io.File(folder, "sync_left.part").exists())
        } finally { job.cancel() }
    }

    /** A measure that failed (the network) is asked again, even with the player still up. */
    @Test(timeout = 120_000) fun aMeasureThatFailedIsAskedAgainWhileThePlayerShows() {
        wifi()
        service = Robolectric.buildService(PlaybackService::class.java).create()
        shadowOf(Looper.getMainLooper()).idle()
        c.videoSync.noteWatched()
        c.visible.value = true
        c.playerShown.value = true
        val s = service!!.get()
        fun tries() = asksAbout("googlevideo").count { "845video7fail" in it }
        s.prefetchVideo(song("vs845song7"), "vs845video7fail")
        pass(30_000) { tries() >= 1 }
        assertEquals("$requests", 1, tries())
        // The song's half reads on to its end (~1.5 s), then the failed measure ends.
        real(5_000)
        s.prefetchVideo(song("vs845song7"), "vs845video7fail")
        pass(30_000) { tries() >= 2 }
        assertTrue("asked again: $requests", tries() >= 2)
    }

    @Test(timeout = 120_000) fun aRefusedDownloadIsNotRememberedAsNoMatch() {
        wifi()
        val asked = callers.async { c.videoSync.lagMs("vs845refusedsong", "vs845refusedvideo") }
        real(30_000) { asked.isCompleted }
        assertTrue("$requests", asksAbout("googlevideo").any { "845refused" in it })
        assertTrue(asked.isCompleted)
        assertTrue("may be asked again", !c.videoSync.settled("vs845refusedsong", "vs845refusedvideo"))
    }

    /** Playing [id] as its video [video], its lyrics going by how far the video runs behind it. */
    private fun playingAsVideo(id: String, video: String): PlaybackService {
        val s = service!!.get()
        s.player.setMediaItem(song(id).toMediaItem(video))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(VideoSyncState.Measuring, c.player.videoSync.value)
        return s
    }

    private fun serviceUp() {
        wifi()
        service = Robolectric.buildService(PlaybackService::class.java).create()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Fourth round, Fault 1: the measure for a video that plays ran for six minutes with the screen off. */
    @Test(timeout = 120_000) fun theVideoPlayingIsntMeasuredForNobody() {
        serviceUp()
        c.visible.value = false; c.playerShown.value = false
        playingAsVideo("vs845song9", "vs845video9")
        real(5_000)
        assertEquals("$requests", emptyList<String>(), asksAbout("googlevideo").filter { "845song9" in it || "845video9" in it })
        // Its lyrics over other apps (or in the car, on the lock screen) want it.
        val owner = Any()
        c.lyricsSeen(owner, true)
        real(20_000) { total("845video9") > 0 }
        assertTrue("measured for the lyrics: $requests", total("845video9") > 0)
        // They go: it stops.
        c.lyricsSeen(owner, false)
        real(4_000)
        val atStop = total("845song9") + total("845video9")
        real(3_000)
        assertEquals("nothing more fetched once it stopped", atStop, total("845song9") + total("845video9"))
        val asked = asksAbout("googlevideo").count { "845video9" in it }
        assertEquals("it isn't said not to line up", VideoSyncState.Measuring, c.player.videoSync.value)
        // The player opened on it: asked again by itself.
        c.visible.value = true; c.playerShown.value = true
        real(20_000) { asksAbout("googlevideo").count { "845video9" in it } > asked }
        assertTrue("asked again: $requests", asksAbout("googlevideo").count { "845video9" in it } > asked)
        c.visible.value = false; c.playerShown.value = false
        real(2_000)
    }

    /** The picture alone being seen (picture in picture) is enough. */
    @Test fun whatWantsTheVideosSync() {
        c.visible.value = false; c.playerShown.value = false; c.pictureSeen.value = false
        assertTrue(!c.syncWanted())
        c.visible.value = true
        assertTrue("Prism on screen, its player closed", !c.syncWanted())
        c.playerShown.value = true
        assertTrue(c.syncWanted())
        c.playerShown.value = false; c.pictureSeen.value = true
        assertTrue(c.syncWanted())
        c.pictureSeen.value = false; c.visible.value = false
        val a = Any(); val b = Any()
        c.lyricsSeen(a, true); c.lyricsSeen(b, true); c.lyricsSeen(a, false)
        assertTrue("still shown by the other", c.syncWanted())
        c.lyricsSeen(b, false)
        assertTrue(!c.syncWanted())
    }

    /** The playback service's own player: a video with nobody looking has its sound only, and its picture once asked for on screen. */
    @Test(timeout = 120_000) fun theServicesPlayerKeepsThePictureForSomeoneWhoLooks() {
        serviceUp()
        c.visible.value = false; c.playerShown.value = false
        val s = playingAsVideo("pg845song", "pg845video")
        s.player.prepare()
        real(3_000) { s.pictures.made > 0 }
        assertEquals("one video, its picture not wanted", 1 to 0, s.pictures.made to s.pictures.on)
        // A picture that comes back has longer than Media3's 5 s to join the sound before the sound waits for it.
        val decoder = (0 until s.player.rendererCount).map { s.player.getRenderer(it) }.first { it.trackType == androidx.media3.common.C.TRACK_TYPE_VIDEO }
        val release = decoder.javaClass.getDeclaredField("videoFrameReleaseControl").apply { isAccessible = true }.get(decoder)!!
        val joins = release.javaClass.getDeclaredField("allowedJoiningTimeMs").apply { isAccessible = true }.getLong(release)
        assertEquals(PictureGate.JOIN_MS, joins)
        c.visible.value = true
        shadowOf(Looper.getMainLooper()).idle()
        s.expectPicture()
        real(3_000) { s.pictures.on == 1 }
        assertEquals("asked for on screen", 1, s.pictures.on)
        assertTrue(c.pictureSeen.value)
        c.visible.value = false
        real(3_000) { !s.pictures.isSeen }
        assertTrue("the screen off: seen ${s.pictures.isSeen}, told ${c.pictureSeen.value}, on screen ${c.visible.value}, service ${PlaybackServices.running}", !s.pictures.isSeen && !c.pictureSeen.value)
    }

    /** The car's or the notification's lyrics are of the song that plays: none plays, none are shown. */
    @Test(timeout = 120_000) fun theCarsLyricsEndWithTheQueue() {
        serviceUp()
        c.settings.setCarLyricsOnPhone(true)
        try {
            pass(10_000) { c.settings.current.carLyricsOnPhone }
            val s = service!!.get()
            s.player.setMediaItem(song("cl845song").toMediaItem())
            real(3_000)
            val lyrics = PlaybackService::class.java.getDeclaredField("carLyrics").apply { isAccessible = true }.get(s)
            CarLyrics::class.java.getDeclaredField("lyrics").apply { isAccessible = true }.set(
                lyrics,
                com.prism.music.data.lyrics.Lyrics(com.prism.music.data.prefs.LyricsSource.LRCLIB, true, listOf(com.prism.music.data.lyrics.LyricLine(0, "a line"))),
            )
            real(5_000) { c.lyricsShown.value }
            assertTrue("shown while its song plays", c.lyricsShown.value)
            s.player.clearMediaItems()
            real(2_000)
            assertTrue("still said to be shown", !c.lyricsShown.value)
        } finally {
            c.settings.setCarLyricsOnPhone(false)
            pass(10_000) { !c.settings.current.carLyricsOnPhone }
        }
    }

    /** The web remote switched off with a page open: its lyrics are gone at once, and an old page's wait ends nothing later. */
    @Test(timeout = 120_000) fun theWebRemoteSwitchedOffShowsNoLyrics() {
        c.webRemote.awaitChange(0, 0)
        assertTrue("a page is open", c.lyricsShown.value)
        c.webRemote.setEnabled(false)
        assertTrue("it's off", !c.lyricsShown.value)
        c.webRemote.awaitChange(0, 0)
        assertTrue(c.lyricsShown.value)
        c.webRemote.setEnabled(false)
    }

    /** A song plays with the player up and the next one is lined up as its video: its picture is there when it starts. */
    @Test(timeout = 120_000) fun theNextSongsVideoIsLoadedWhileThePlayerIsUp() {
        serviceUp()
        c.visible.value = true; c.playerShown.value = false
        val s = service!!.get()
        s.player.setMediaItems(listOf(song("nv845a").toMediaItem(), song("nv845b").toMediaItem("nv845bv")))
        real(500)
        assertTrue("the player is closed", !s.pictures.isSeen)
        c.playerShown.value = true
        real(500)
        assertTrue("wanted for the next one", s.pictures.isSeen)
        s.player.removeMediaItem(1)
        real(2_500)
        assertTrue("no video next", !s.pictures.isSeen)
        s.player.addMediaItem(song("nv845b").toMediaItem("nv845bv"))
        real(500)
        assertTrue(s.pictures.isSeen)
        c.playerShown.value = false
        real(2_500)
        assertTrue("the player closed", !s.pictures.isSeen)
        c.visible.value = false
    }

    companion object {
        /** Every request, its address and body. */
        private val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        /** Song or video id -> bytes of googlevideo answers read by the app. */
        private val bytes = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
        /** The first answer for a "gate" video holds after its first 4 KB until this opens. */
        @Volatile private var gate = java.util.concurrent.CountDownLatch(1)
        private val gateUsed = java.util.concurrent.atomic.AtomicBoolean(false)

        /** [n] bytes for [id], 4 KB at a time with a pause between (a phone's Wi-Fi, not a test's memory), counted as read. */
        private fun slowBody(id: String, n: Int): okhttp3.ResponseBody {
            val count = bytes.getOrPut(id) { java.util.concurrent.atomic.AtomicLong() }
            val held = "gate" in id && "video" in id && gateUsed.compareAndSet(false, true)
            val pause = if ("slow" in id) 120L else 30L
            val source = object : okio.Source {
                var left = n.toLong()
                override fun read(sink: okio.Buffer, byteCount: Long): Long {
                    if (left <= 0) return -1
                    if (held && left < n) gate.await(60, java.util.concurrent.TimeUnit.SECONDS)
                    Thread.sleep(pause)
                    val k = minOf(byteCount, left, 4_096L)
                    sink.write(ByteArray(k.toInt()))
                    left -= k
                    count.addAndGet(k)
                    return k
                }
                override fun timeout() = okio.Timeout.NONE
                override fun close() {}
            }
            return source.buffer().asResponseBody(null, n.toLong())
        }

        private const val LENGTH = 400_000

        private fun playable(id: String): String {
            fun f(itag: Int, mime: String, kbps: Int) = """{"itag":$itag,"mimeType":"$mime","averageBitrate":"${kbps}000","contentLength":"$LENGTH","approxDurationMs":"200000",""" +
                """"url":"https://rr1---sn-test.googlevideo.com/videoplayback?id=o-$id&ei=e$id&itag=$itag&expire=9999999999&clen=$LENGTH&c=VISIONOS"}"""
            val opus = "audio/webm; codecs=\\\"opus\\\""
            val aac = "audio/mp4; codecs=\\\"mp4a.40.5\\\""
            return """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[""" +
                """${f(251, opus, 130)},${f(249, opus, 50)},${f(139, aac, 48)}]},"videoDetails":{"lengthSeconds":"200"}}"""
        }

        @BeforeClass @JvmStatic fun youTube() {
            TestHooks.network = Interceptor { chain ->
                val req = chain.request()
                val body = runCatching { okio.Buffer().also { req.body?.writeTo(it) }.readUtf8() }.getOrDefault("")
                requests += "${req.url} $body"
                val b = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fake")
                fun json(code: Int, text: String) = b.code(code).body(text.toResponseBody("application/json".toMediaType())).build()
                when {
                    req.url.host.endsWith("googlevideo.com") -> {
                        val range = req.header("Range")?.substringAfter("bytes=")
                        val from = range?.substringBefore('-')?.toIntOrNull() ?: 0
                        val to = range?.substringAfter('-')?.toIntOrNull()?.coerceAtMost(LENGTH - 1) ?: (LENGTH - 1)
                        val id = req.url.queryParameter("id").orEmpty().removePrefix("o-")
                        if ("refused" in id) return@Interceptor json(403, "")
                        if ("fail" in id) throw java.io.IOException("the network dropped")
                        b.code(if (range != null) 206 else 200).header("Content-Length", "${to - from + 1}")
                            .apply { if (range != null) header("Content-Range", "bytes $from-$to/$LENGTH") }
                            .body(slowBody(id, to - from + 1)).build()
                    }
                    req.url.encodedPath.endsWith("/player") -> {
                        val o = runCatching { InnerTube.json.parseToJsonElement(body).jsonObject }.getOrNull()
                        val client = o?.get("context")?.jsonObject?.get("client")?.jsonObject?.get("clientName")?.toString()?.trim('"')
                        val id = o?.get("videoId")?.toString()?.trim('"').orEmpty()
                        json(200, if (client == "VISIONOS") playable(id) else """{"playabilityStatus":{"status":"UNPLAYABLE","reason":"nope"}}""")
                    }
                    req.url.encodedPath.contains("visitor_id") -> json(200, """{"responseContext":{"visitorData":"v"}}""")
                    else -> json(404, "{}")
                }
            }
        }

        @AfterClass @JvmStatic fun internetBack() { TestHooks.network = null }
    }
}
