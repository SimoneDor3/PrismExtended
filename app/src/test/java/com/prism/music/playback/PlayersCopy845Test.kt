package com.prism.music.playback

import android.net.ConnectivityManager
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.TestHooks
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AudioQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
import org.robolectric.android.controller.ServiceController
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * #845, the A16's third reading: at Low, audio came to about 2.5 copies of each song. The player loads five minutes
 * ahead, so it holds the next song open while the one before plays, and Media3's cache keeps the part it hasn't loaded
 * yet locked to it. The next song's scan then saved it "whole" for itself: the cache's locked part came again from the
 * network and wasn't kept, nothing new was saved, so the scan fetched its own smallest file on top. The scan now waits
 * for the player's own copy and reads that; nothing is fetched for it.
 */
@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class PlayersCopy845Test {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container

    private fun pass(ms: Long, until: () -> Boolean = { false }) {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end && !until()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            Thread.sleep(2)
        }
    }

    private var service: ServiceController<PlaybackService>? = null

    @Before fun fresh() {
        fetched.clear(); asked.clear()
        gate = java.util.concurrent.CountDownLatch(1)
        ShadowLog.clear()
    }

    @After fun tearDown() {
        gate.countDown()
        service?.let { runCatching { it.destroy() } }
        service = null
        PlaybackServices.running = null
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** [ms] of real time (the scans and saves run on their own threads), the main thread kept going. */
    private fun real(ms: Long, until: () -> Boolean = { false }) {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end && !until()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            Thread.sleep(20)
        }
    }

    private val saves = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())

    private fun scannedFromPlayers(id: String) = ShadowLog.getLogsForTag("PrismMix").any { "from the player's own copy" in it.msg && id in it.msg }

    /** Bytes that still came for [id] over [ms] once [grace] has passed: what was fetched after something stopped it. */
    private fun cameAfter(id: String, grace: Long = 1_500, ms: Long = 2_500): Long {
        real(grace)
        val at = bytesOf(id)
        real(ms)
        return bytesOf(id) - at
    }

    private fun wifiAtLow() {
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
        c.settings.setLossless(false)
        c.settings.setAudioQuality(AudioQuality.LOW)
        fun set() = c.settings.current.let { !it.lossless && it.audioQuality == AudioQuality.LOW }
        pass(10_000) { set() }
        assertTrue(set())
        assertTrue(!cm.isActiveNetworkMetered)
    }

    /** The player's read of song [id], as its loader holds it: opened from the start, [first] bytes in, then paused. */
    private class PlayerRead(val source: DataSource, val id: String) {
        private val buf = ByteArray(16 * 1024)
        fun read(bytes: Long) {
            var left = bytes
            while (left > 0) {
                val n = source.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (n == C.RESULT_END_OF_INPUT) return
                left -= n
            }
        }
        fun toTheEnd() { try { read(Long.MAX_VALUE) } finally { source.close() } }
    }

    private fun playerReadsAhead(id: String, first: Long): PlayerRead {
        val s = c.playbackDataSourceFactory().createDataSource()
        s.open(DataSpec.Builder().setUri("prism://audio/$id").setKey(id).build())
        return PlayerRead(s, id).also { it.read(first) }
    }

    private fun bytesOf(id: String) = fetched[id]?.get() ?: 0L
    private fun copies(id: String) = bytesOf(id).toDouble() / SONG.size

    /**
     * The A16's case: the next song is read ahead by the player (held part-way, as its loader waits for room) when its
     * scan comes. It's fetched once all told: the player's copy, which the scan reads once it's whole.
     */
    @Test(timeout = 120_000) fun theNextSongsScanReadsThePlayersOwnCopyAndFetchesNothing() {
        wifiAtLow()
        val id = "p845next"
        val player = playerReadsAhead(id, 400_000)
        val scan = runBlocking(Dispatchers.IO) {
            val job = async { c.mixTempo.measure(id, network = true, peak = true, upNext = true) }
            // The scan has a while to do what it does while the player holds the song...
            withTimeoutOrNull(8_000) { job.join() }
            // ...then the player loads on to the song's end, as it does when there's room in its buffer.
            player.toTheEnd()
            withTimeoutOrNull(60_000) { job.join() }
            job
        }
        println("#845 bytes per song: ${bytesOf(id)} of ${SONG.size} (%.2f copies); asked for: ${asked[id]}".format(copies(id)))
        assertTrue("the scan is over", scan.isCompleted)
        assertTrue("whole on the phone: ${asked[id]}", c.availableOffline(id))
        assertEquals("fetched once, the player's own copy: ${asked[id]}", SONG.size.toLong(), bytesOf(id))
        assertEquals("only the player's file was asked for: ${asked[id]}", setOf("249"), asked[id].orEmpty().map { it.substringBefore(' ') }.toSet())
        assertTrue(
            "the scan read the player's copy: ${ShadowLog.getLogsForTag("PrismMix").map { it.msg }}",
            ShadowLog.getLogsForTag("PrismMix").any { "from the player's own copy" in it.msg && id in it.msg },
        )
    }

    /** The song that plays now is the player's too: its scan (Crossfade's ending, the waveform bar) takes its copy. */
    @Test(timeout = 120_000) fun thePlayingSongsScanTakesThePlayersCopyToo() {
        wifiAtLow()
        val id = "p845now"
        val player = playerReadsAhead(id, 100_000)
        runBlocking(Dispatchers.IO) {
            val job = async { c.mixTempo.measure(id, network = true, edges = true, wave = true, upNext = true) }
            withTimeoutOrNull(3_000) { job.join() }
            player.toTheEnd()
            withTimeoutOrNull(60_000) { job.join() }
        }
        assertEquals("${asked[id]}", SONG.size.toLong(), bytesOf(id))
    }

    /** A song whose copy never comes whole (the listener went elsewhere) isn't scanned, and nothing is fetched for it. */
    @Test(timeout = 120_000) fun withNoCopyComingTheScanGivesUpAndFetchesNothing() {
        wifiAtLow()
        val id = "p845gone"
        val before = MixTempo.playersCopyWaitMs
        MixTempo.playersCopyWaitMs = 3_000
        try {
            runBlocking(Dispatchers.IO) { c.mixTempo.measure(id, network = true, peak = true, upNext = true) }
        } finally { MixTempo.playersCopyWaitMs = before }
        assertEquals("nothing fetched: ${asked[id]}", 0L, bytesOf(id))
        assertTrue(c.mixTempo.loudness(id) == null)
    }

    /** Further up the queue (on screen), at Low: saved as the player would stream it, once, and played from there. */
    @Test(timeout = 120_000) fun aSongFurtherAheadAtLowIsSavedOnceAndPlayedFromThatCopy() {
        wifiAtLow()
        val id = "p845later"
        runBlocking(Dispatchers.IO) { c.mixTempo.measure(id, network = true, peak = true, ahead = true) }
        assertTrue("whole on the phone: ${asked[id]}", c.availableOffline(id))
        playerReadsAhead(id, 0).toTheEnd()
        assertEquals("${asked[id]}", SONG.size.toLong(), bytesOf(id))
    }

    /**
     * Second read, 1: the next song's wait for the player's copy held up the playing song's own scan behind it (up to
     * 20 minutes), so Crossfade had no ending for the playing song. Each waits on its own now.
     */
    @Test(timeout = 180_000) fun theNextSongsWaitDoesntHoldUpThePlayingSongsScan() {
        wifiAtLow()
        c.settings.setMix(true)
        pass(10_000) { c.settings.current.mix.on }
        assertTrue(c.settings.current.mix.on)
        val now = "p845play"
        // The playing song is still loading when the scans line up; the next song's copy never comes whole here.
        val player = playerReadsAhead(now, 100_000)
        val before = MixTempo.playersCopyWaitMs
        MixTempo.playersCopyWaitMs = 90_000
        try {
            service = Robolectric.buildService(PlaybackService::class.java).create()
            shadowOf(Looper.getMainLooper()).idle()
            val s = service!!.get()
            s.player.setMediaItems(listOf(Song(now, "Now", durationSec = 75), Song("p845wait", "Next", durationSec = 75)).map { it.toMediaItem() })
            shadowOf(Looper.getMainLooper()).idle()
            s.scanAhead(s.player.currentMediaItem, s.player.getMediaItemAt(1))
            // The scans start once the song is under way (at most a minute of the player's time) and wait for the copies.
            pass(120_000)
            real(3_000)
            assertTrue("not whole yet", !c.availableOffline(now))
            player.toTheEnd()
            // Its own wait looks every second; behind the next song's it would be the whole 90 s.
            real(20_000) { scannedFromPlayers(now) }
            assertTrue("the playing song was scanned while the next one waited: ${ShadowLog.getLogsForTag("PrismMix").map { it.msg }}", scannedFromPlayers(now))
        } finally { MixTempo.playersCopyWaitMs = before }
    }

    /**
     * Second read, 2: a stream whose length isn't given (no clen, no Content-Length) counts as whole once the player has
     * read it to its end: the cache learns the length there, so its scan doesn't wait out the 20 minutes.
     */
    @Test(timeout = 120_000) fun aStreamOfUnknownLengthReadToItsEndIsScannedFromThePlayersCopy() {
        wifiAtLow()
        val id = "p845nolen"
        assertTrue("the fake gives no length", c.streams.resolve(id).contentLength <= 0)
        val before = MixTempo.playersCopyWaitMs
        MixTempo.playersCopyWaitMs = 15_000
        try {
            val player = playerReadsAhead(id, 100_000)
            runBlocking(Dispatchers.IO) {
                val job = async { c.mixTempo.measure(id, network = true, peak = true, upNext = true) }
                withTimeoutOrNull(2_000) { job.join() }
                player.toTheEnd()
                withTimeoutOrNull(12_000) { job.join() }
            }
        } finally { MixTempo.playersCopyWaitMs = before }
        assertTrue("whole once read to its end", c.availableOffline(id))
        assertTrue("scanned from it: ${ShadowLog.getLogsForTag("PrismMix").map { it.msg }}", scannedFromPlayers(id))
        assertEquals(SONG.size.toLong(), bytesOf(id))
    }

    /**
     * Second read, 3: a song further up the queue being saved whole for its scan, let go (a newer queue, or the song
     * became the player's own), stops fetching at once; it went on blocking in its save beside the player's read.
     */
    @Test(timeout = 120_000) fun aSaveAheadLetGoStopsFetching() {
        wifiAtLow()
        val id = "p845slow1"
        val job = saves.launch { c.mixTempo.measure(id, network = true, peak = true, ahead = true) }
        real(30_000) { bytesOf(id) >= 64_000 }
        assertTrue("the save began", bytesOf(id) >= 64_000)
        job.cancel()
        val after = cameAfter(id)
        println("#845 save ahead let go at ${bytesOf(id)} of ${SONG.size} bytes; $after more after")
        assertEquals("nothing more came once let go", 0L, after)
        assertTrue(bytesOf(id) < SONG.size)
    }

    @Test(timeout = 120_000) fun aSaveAheadStopsWhenItsSongBecomesThePlayersOwn() {
        wifiAtLow()
        val id = "p845slow2"
        val job = saves.launch { c.mixTempo.measure(id, network = true, peak = true, ahead = true) }
        real(30_000) { bytesOf(id) >= 64_000 }
        assertTrue("the save began", bytesOf(id) >= 64_000)
        c.stopSavingAhead(id)
        val after = cameAfter(id)
        real(10_000) { job.isCompleted }
        assertEquals(0L, after)
        assertTrue("what came stays: ${c.playerCache.getCachedBytes(id, 0, Long.MAX_VALUE)}", c.playerCache.getCachedBytes(id, 0, Long.MAX_VALUE) > 0)
    }

    private fun itags(id: String) = asked[id].orEmpty().map { it.substringBefore(' ') }

    /** Stopped isn't "can't be scanned": once the player has [id] whole, it's scanned from that. */
    private fun scannedLaterFromThePlayersCopy(id: String) {
        playerReadsAhead(id, 0).toTheEnd()
        assertTrue(c.availableOffline(id))
        val job = saves.launch { c.mixTempo.measure(id, network = true, peak = true, upNext = true) }
        real(20_000) { job.isCompleted }
        assertTrue("scanned later: ${ShadowLog.getLogsForTag("PrismMix").map { it.msg }}", scannedFromPlayers(id))
    }

    /**
     * Third read, 1: a save stopped before anything of it came was taken for "one copy won't do", and the scan fetched its
     * own smallest file instead, beside the player.
     */
    @Test(timeout = 120_000) fun aSaveStoppedBeforeItsFirstByteFetchesNoOtherFile() {
        wifiAtLow()
        val id = "p845held1"
        val job = saves.launch { c.mixTempo.measure(id, network = true, peak = true, ahead = true) }
        real(30_000) { itags(id).isNotEmpty() }
        assertEquals("the save asked for the player's file", listOf("249"), itags(id))
        c.stopSavingAhead(id)
        gate.countDown()
        real(10_000) { job.isCompleted }
        assertTrue("the scan is over", job.isCompleted)
        assertEquals("nothing else was asked for", listOf("249"), itags(id))
        assertEquals(0L, bytesOf(id))
        scannedLaterFromThePlayersCopy(id)
    }

    /** Third read, 1: the scan's own file stops coming too, when its song becomes the player's own. */
    @Test(timeout = 120_000) fun theScansOwnFileStopsWhenItsSongBecomesThePlayersOwn() {
        wifiAtLow()
        val id = "p845slowbig1"
        val job = saves.launch { c.mixTempo.measure(id, network = true, peak = true, ahead = true) }
        real(30_000) { bytesOf(id) >= 64_000 }
        assertEquals("its own smallest file: the player's is twice that", listOf("139"), itags(id))
        c.stopSavingAhead(id)
        assertEquals(0L, cameAfter(id))
        assertTrue("the scan is over", job.isCompleted)
        assertTrue("${bytesOf(id)}", bytesOf(id) < SONG.size / 2)
        assertEquals(listOf("139"), itags(id))
        scannedLaterFromThePlayersCopy(id)
    }

    /** Third read, 1: and when the scan is let go (a newer queue). */
    @Test(timeout = 120_000) fun theScansOwnFileStopsWhenTheScanIsLetGo() {
        wifiAtLow()
        val id = "p845slowbig2"
        val job = saves.launch { c.mixTempo.measure(id, network = true, peak = true, ahead = true) }
        real(30_000) { bytesOf(id) >= 64_000 }
        assertEquals(listOf("139"), itags(id))
        job.cancel()
        assertEquals(0L, cameAfter(id))
        assertEquals(listOf("139"), itags(id))
        scannedLaterFromThePlayersCopy(id)
    }

    /**
     * Third read, 1: a skip onto the queue's last song lines up no new scans, so the ones under way went on: that song's
     * own fetching stops, and it's scanned from the player's copy.
     */
    @Test(timeout = 180_000) fun aSkipOntoTheLastSongStopsItsFetchingAndScansThePlayersCopy() {
        wifiAtLow()
        c.settings.setMix(true)
        pass(10_000) { c.settings.current.mix.on }
        c.visible.value = true
        try {
            service = Robolectric.buildService(PlaybackService::class.java).create()
            shadowOf(Looper.getMainLooper()).idle()
            val s = service!!.get()
            val last = "p845slowbig3"
            s.player.setMediaItems(listOf("p845q1", "p845q2", last).map { Song(it, it, durationSec = 75).toMediaItem() })
            shadowOf(Looper.getMainLooper()).idle()
            s.scanAhead(*(0..2).map { s.player.getMediaItemAt(it) }.toTypedArray())
            pass(120_000) { bytesOf(last) >= 32_000 }
            real(20_000) { bytesOf(last) >= 32_000 }
            assertEquals("the queue's scan fetches the third song", listOf("139"), itags(last))
            s.player.seekTo(2, 0)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(C.INDEX_UNSET, s.player.nextMediaItemIndex)
            assertEquals("nothing more comes for its scan", 0L, cameAfter(last))
            assertEquals(listOf("139"), itags(last))
            playerReadsAhead(last, 0).toTheEnd()
            real(20_000) { scannedFromPlayers(last) }
            assertTrue("scanned from the player's copy", scannedFromPlayers(last))
        } finally { c.visible.value = false }
    }

    /** Third read, 3: a song further up the queue being downloaded for its scan held up the playing song's. */
    @Test(timeout = 120_000) fun anotherSongsDownloadDoesntHoldUpThePlayingSongsScan() {
        wifiAtLow()
        val ahead = saves.launch { c.mixTempo.measure("p845held2", network = true, peak = true, ahead = true) }
        real(30_000) { itags("p845held2").isNotEmpty() }
        assertEquals(1, itags("p845held2").size)
        val second = saves.launch { c.mixTempo.measure("p845held3", network = true, peak = true, ahead = true) }
        val now = "p845now3"
        playerReadsAhead(now, 0).toTheEnd()
        saves.launch { c.mixTempo.measure(now, network = true, peak = true, upNext = true) }
        real(15_000) { scannedFromPlayers(now) }
        assertTrue("the playing song is scanned meanwhile", scannedFromPlayers(now))
        assertTrue("the other's download is still held", ahead.isActive)
        assertEquals("one such download at a time", emptyList<String>(), itags("p845held3"))
        gate.countDown()
        real(30_000) { ahead.isCompleted && second.isCompleted }
        assertEquals("then the next one's", 1, itags("p845held3").size)
    }

    @Test fun thePlayersOwnAreThePlayingSongAndTheVeryNext() {
        assertEquals(setOf("a", "b"), MixTempo.playersOwn(listOf("a", "b", "c", "d"), "a"))
        assertEquals("the last song", setOf("a"), MixTempo.playersOwn(listOf("a"), "a"))
        assertEquals("nothing playing", emptySet<String>(), MixTempo.playersOwn(listOf("a", "b"), null))
        assertEquals("a list not lined up from the playing song", setOf("x"), MixTempo.playersOwn(listOf("a", "b"), "x"))
    }

    companion object {
        /** Song id -> bytes its googlevideo answers gave the app. */
        private val fetched = ConcurrentHashMap<String, AtomicLong>()
        /** Song id -> "itag from-to" of each googlevideo request. */
        private val asked = ConcurrentHashMap<String, MutableList<String>>()
        /** Answers for "held" songs wait for this. */
        @Volatile private var gate = java.util.concurrent.CountDownLatch(1)

        /** 75 s of silent 8 kHz 16-bit mono WAV (1.2 MB): longer than the start Load ahead saves. */
        private val SONG: ByteArray by lazy {
            val data = 8_000 * 2 * 75
            val out = ByteArray(44 + data)
            ByteBuffer.wrap(out, 0, 44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + data); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(8_000); putInt(16_000); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(data)
            }
            out
        }

        /** The visionOS app's answer: Opus at 130 and 50 kbps, and AAC at 48 (the scan's own pick), each its own link. */
        private fun playable(id: String): String {
            // "nolen": a stream whose length isn't given anywhere.
            val len = if ("nolen" in id) "" else """"contentLength":"${SONG.size}","""
            val clen = if ("nolen" in id) "" else "&clen=${SONG.size}"
            // "big": the scan's own file is half the player's, so one copy doesn't do for both.
            val half = if ("big" in id) """"contentLength":"${SONG.size / 2}",""" else len
            fun f(itag: Int, mime: String, kbps: Int) = """{"itag":$itag,"mimeType":"$mime","averageBitrate":"${kbps}000",${if (itag == 139) half else len}"approxDurationMs":"75000",""" +
                """"url":"https://rr1---sn-test.googlevideo.com/videoplayback?id=o-$id&ei=e$id&itag=$itag&expire=9999999999$clen&c=VISIONOS"}"""
            val opus = "audio/webm; codecs=\\\"opus\\\""
            val aac = "audio/mp4; codecs=\\\"mp4a.40.5\\\""
            return """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[""" +
                """${f(251, opus, 130)},${f(249, opus, 50)},${f(139, aac, 48)}]},"videoDetails":{"lengthSeconds":"75"}}"""
        }

        /** Bytes [from]..[to] of the song, counted for [id] as the app reads them. */
        private fun body(id: String, from: Int, to: Int, call: okhttp3.Call): okhttp3.ResponseBody {
            val count = fetched.getOrPut(id) { AtomicLong() }
            val slow = "slow" in id
            val source = object : okio.ForwardingSource(okio.Buffer().write(SONG, from, to - from + 1)) {
                // "slow": 4 KB at a time with a pause (a phone's Wi-Fi), so a stop part-way can be seen.
                override fun read(sink: okio.Buffer, byteCount: Long): Long {
                    if (slow) Thread.sleep(20)
                    if (call.isCanceled()) throw java.io.IOException("Canceled") // as a real connection does
                    return super.read(sink, if (slow) minOf(byteCount, 4_096L) else byteCount).also { if (it > 0) count.addAndGet(it) }
                }
            }
            // "nolen": no Content-Length either.
            return source.buffer().asResponseBody(null, if ("nolen" in id) -1L else (to - from + 1).toLong())
        }

        @BeforeClass @JvmStatic fun youTube() {
            TestHooks.network = Interceptor { chain ->
                val req = chain.request()
                val b = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fake")
                fun json(code: Int, text: String) = b.code(code).body(text.toResponseBody("application/json".toMediaType())).build()
                when {
                    req.url.host.endsWith("googlevideo.com") -> {
                        val id = req.url.queryParameter("id").orEmpty().removePrefix("o-")
                        val range = req.header("Range")?.substringAfter("bytes=")
                        val from = range?.substringBefore('-')?.toIntOrNull() ?: 0
                        val to = range?.substringAfter('-')?.toIntOrNull()?.coerceAtMost(SONG.size - 1) ?: (SONG.size - 1)
                        asked.getOrPut(id) { java.util.Collections.synchronizedList(mutableListOf()) } += "${req.url.queryParameter("itag")} $from-$to"
                        if ("held" in id) gate.await(60, java.util.concurrent.TimeUnit.SECONDS)
                        val known = "nolen" !in id
                        b.code(if (range != null) 206 else 200)
                            .apply { if (known) header("Content-Length", "${to - from + 1}") }
                            .apply { if (range != null) header("Content-Range", "bytes $from-$to/${if (known) SONG.size else "*"}") }
                            .body(body(id, from, to, chain.call())).build()
                    }
                    req.url.encodedPath.endsWith("/player") -> {
                        val body = InnerTube.json.parseToJsonElement(okio.Buffer().also { req.body?.writeTo(it) }.readUtf8()).jsonObject
                        val client = body["context"]!!.jsonObject["client"]!!.jsonObject["clientName"].toString().trim('"')
                        val id = body["videoId"].toString().trim('"')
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
