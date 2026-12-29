package com.prism.music.playback

import android.net.ConnectivityManager
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.TestHooks
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AudioQuality
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * #845 (high mobile data use): the listener's log has 56 refusals (403) of one link in five minutes: the next song's, read
 * ahead while another played. Nothing told the resolver, so Media3 asked for the same refused link every 6 s until the
 * song's turn. A refused link is now given up for a fresh one at once, a few times at most. And a song read on from a
 * fresh link stays the file it began as, so what was saved of it isn't thrown away.
 */
@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class RefusedAhead845Test {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private var service: ServiceController<PlaybackService>? = null

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** [ms] of test time, a little at a time (the player's thread and its retries run on it). */
    private fun pass(ms: Long, until: () -> Boolean = { false }) {
        val end = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < end && !until()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            Thread.sleep(2)
        }
    }

    @Before fun fresh() {
        links.clear(); players.clear(); froms.clear(); refuse = { false }; breaksAfter = Int.MAX_VALUE
    }

    @After fun tearDown() {
        service?.let { runCatching { it.destroy() } }
        service = null
        PlaybackServices.running = null
        idle()
    }

    private fun onThePhone(id: String) {
        val spec = DataSpec.Builder().setUri("https://example.invalid/$id").setKey(c.songCacheKey(id)).build()
        CacheWriter(CacheDataSource(c.playerCache, ByteArrayDataSource(WAV)), spec, null, null).cache()
        assertTrue(c.availableOffline(id))
    }

    /** [first] (whole on the phone) is the song now, and [next] is read ahead after it. */
    private fun readingAhead(first: String, next: String): PlaybackService {
        onThePhone(first)
        service = Robolectric.buildService(PlaybackService::class.java).create()
        idle()
        val s = service!!.get()
        s.player.setMediaItems(listOf(Song(first, "Now", durationSec = 20), Song(next, "Next", durationSec = 20)).map { it.toMediaItem() })
        s.player.prepare()
        return s
    }

    private fun asksFor(id: String) = synchronized(links) { links.filter { "id=o-$id&" in it } }

    @Test(timeout = 120_000) fun aRefusedNextSongIsAskedForAFewTimesNotForAsLongAsTheSongNowPlays() {
        refuse = { true }
        val s = readingAhead("r845now1", "r845next1")
        // Every try ([RETRIES_AT_MOST]) has come by then: Media3 waits 0 to 5 s before each, 20 s in all, and the lookups' own.
        pass(45_000)
        // (The loudness is asked of WEB_REMIX once, on its own: no link.)
        fun lookups() = synchronized(players) { players.count { it.endsWith(" r845next1") && !it.startsWith("WEB_REMIX") } }
        val lookedUp = lookups()
        pass(60_000)
        val asks = asksFor("r845next1")
        assertTrue("it was read ahead", asks.isNotEmpty())
        println("[845] asked ${asks.size} times, $lookedUp lookups at 45 s, ${lookups()} at 105 s")
        assertTrue("asked ${asks.size} times in 105 s", asks.size <= RETRIES_AT_MOST)
        assertEquals("and not looked up over and over either: $players", lookedUp, lookups())
        assertNull("the song now isn't touched by it", s.player.playerError)
        assertEquals("r845now1", s.player.currentMediaItem?.mediaId)
    }

    @Test(timeout = 120_000) fun aFreshLinkIsAskedForAtOnceAndTheNextSongIsReadyBeforeItsTurn() {
        val first = java.util.concurrent.atomic.AtomicReference<String>()
        refuse = { url -> "id=o-r845next2&" in url && (first.compareAndSet(null, answerOf(url)) || first.get() == answerOf(url)) }
        val s = readingAhead("r845now2", "r845next2")
        pass(30_000) { c.availableOffline("r845next2") }
        val asks = asksFor("r845next2")
        assertTrue("loaded from a fresh link, still ahead of its turn: $asks", c.availableOffline("r845next2"))
        assertEquals("the refused link once, then another: $asks", 1, asks.count { answerOf(it) == first.get() })
        // The usual way's own second step, as the player's retry always took it (#408).
        assertTrue("the same way over IPv4 only comes first: $asks", "prism_v4=1" in asks[1])
        assertNull(s.player.playerError)
    }

    @Test(timeout = 120_000) fun whenItsTurnComesASongRefusedEveryWayIsntAskedForAllOverAgain() {
        refuse = { "id=o-r845next3&" in it }
        val s = readingAhead("r845now3", "r845next3")
        pass(60_000)
        val ahead = asksFor("r845next3").size
        s.player.seekToNextMediaItem()
        s.player.prepare()
        pass(20_000)
        val after = asksFor("r845next3").size - ahead
        assertTrue("$ahead asks ahead of time, $after more at its turn", after <= 2)
    }

    // ------------------------------------------------------------ what's saved of a song stays

    private val cm get() = app.getSystemService(ConnectivityManager::class.java)

    private fun metered(on: Boolean) {
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (!on) shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        shadowOf(cm).setActiveNetworkInfo(
            org.robolectric.shadows.ShadowNetworkInfo.newInstance(
                android.net.NetworkInfo.DetailedState.CONNECTED,
                if (on) ConnectivityManager.TYPE_MOBILE else ConnectivityManager.TYPE_WIFI, 0, true, android.net.NetworkInfo.State.CONNECTED,
            ),
        )
        assertEquals(on, cm.isActiveNetworkMetered)
    }

    private fun lowOnMobileData() {
        c.settings.setLossless(false)
        c.settings.setAudioQuality(AudioQuality.HIGH)
        c.settings.setCellularQuality(AudioQuality.LOW)
        fun set() = c.settings.current.let { !it.lossless && it.audioQuality == AudioQuality.HIGH && it.cellularQuality == AudioQuality.LOW }
        pass(10_000) { set() }
        assertTrue(set())
    }

    /** Reads up to [bytes] of song [id] from [at], as the player does. */
    private fun read(id: String, at: Long, bytes: Int) {
        val s = c.playbackDataSourceFactory().createDataSource()
        s.open(DataSpec.Builder().setUri("prism://audio/$id").setKey(id).setPosition(at).build())
        try {
            val buf = ByteArray(1_000)
            var left = bytes
            while (left > 0) { val n = s.read(buf, 0, minOf(left, buf.size)); if (n == C.RESULT_END_OF_INPUT) break; left -= n }
        } finally { s.close() }
    }

    @Test(timeout = 60_000) fun readOnAfterAMoveToMobileDataASongKeepsItsFileAndItsSavedPart() {
        lowOnMobileData()
        metered(false)
        val id = "r845move1"
        read(id, 0, 20_000)
        assertTrue("High on Wi-Fi: $links", "itag=251" in asksFor(id).single())
        assertEquals(20_000L, c.playerCache.getCachedBytes(id, 0, 20_000))
        // Wi-Fi drops mid-song: the link is dropped with it and the rest is asked for on mobile data.
        metered(true)
        c.streams.invalidate(id)
        read(id, 20_000, 10_000)
        assertTrue("the rest comes from the same file: ${asksFor(id)}", "itag=251" in asksFor(id).last())
        assertEquals("what was saved is still there", 30_000L, c.playerCache.getCachedBytes(id, 0, 30_000))
        // From its start, a song is asked for at the mobile data quality, as before.
        read("r845move2", 0, 1_000)
        assertTrue("${asksFor("r845move2")}", "itag=249" in asksFor("r845move2").single())
    }

    @Test(timeout = 60_000) fun openedAgainOnMobileDataASongMostlySavedIsFinishedNotFetchedAnew() {
        lowOnMobileData()
        metered(false)
        val id = "r845again"
        read(id, 0, 200_000)
        metered(true)
        c.streams.invalidate(id)
        // The player got ready again (an error, a seek): it opens the song from its start.
        read(id, 0, 1_000)
        c.streams.resolve(id)
        assertEquals("what was saved is still there", 200_000L, c.playerCache.getCachedBytes(id, 0, 200_000))
        assertTrue("${asksFor(id)}", asksFor(id).all { "itag=251" in it })
    }

    /**
     * A16, 1.9.1: at Low, audio came to twice what the songs hold: each was fetched to be measured, then again to play.
     * (A song further up the queue; the ones the player streams now and next wait for its copy, [PlayersCopy845Test].)
     */
    @Test(timeout = 120_000) fun aSongUpNextMeasuredAtLowIsFetchedOnceAndPlayedFromThatCopy() {
        c.settings.setLossless(false)
        c.settings.setAudioQuality(AudioQuality.LOW)
        fun set() = c.settings.current.let { !it.lossless && it.audioQuality == AudioQuality.LOW }
        pass(10_000) { set() }
        assertTrue(set())
        metered(false)
        runBlocking { c.mixTempo.measure("r845low1", network = true, peak = true, ahead = true) }
        assertTrue("whole on the phone: ${asksFor("r845low1")}", c.availableOffline("r845low1"))
        read("r845low1", 0, WAV.size)
        assertEquals("${asksFor("r845low1")}", 1, asksFor("r845low1").size)
        // Measured for another reason (DJ mode's head start, a smart playlist), it isn't about to play: nothing is kept.
        runBlocking { c.mixTempo.measure("r845low2", network = true, peak = true) }
        assertEquals(1, asksFor("r845low2").size)
        assertTrue(!c.availableOffline("r845low2"))
    }

    @Test(timeout = 120_000) fun aSongWhoseSavingStopsPartWayIsntFetchedAgainAsAnotherFile() {
        c.settings.setLossless(false)
        c.settings.setAudioQuality(AudioQuality.LOW)
        fun set() = c.settings.current.let { !it.lossless && it.audioQuality == AudioQuality.LOW }
        pass(10_000) { set() }
        assertTrue(set())
        metered(false)
        breaksAfter = 100_000
        runBlocking { c.mixTempo.measure("r845cut", network = true, peak = true, ahead = true) }
        val saved = c.playerCache.getCachedBytes("r845cut", 0, Long.MAX_VALUE)
        assertTrue("part of it is kept: $saved", saved in 1L until WAV.size)
        assertEquals("no other file was fetched after it: ${asksFor("r845cut")}", 1, asksFor("r845cut").size)
        // The next time it's up next, only the rest is fetched.
        breaksAfter = Int.MAX_VALUE
        runBlocking { c.mixTempo.measure("r845cut", network = true, peak = true, ahead = true) }
        assertTrue(c.availableOffline("r845cut"))
        assertEquals(2, asksFor("r845cut").size)
        assertEquals("from where it stopped", saved, froms.last().toLong())
    }

    @Test fun onlyAFileAboutAsSmallIsWorthSavingToMeasure() {
        assertTrue("Low: 53 kbps beside 49", MixTempo.oneCopyDoes(1_590_000, 1_470_000))
        assertTrue("High isn't", !MixTempo.oneCopyDoes(4_200_000, 1_470_000))
        assertTrue("an unknown length isn't", !MixTempo.oneCopyDoes(-1, 1_470_000) && !MixTempo.oneCopyDoes(1_000_000, 0))
    }

    @Test(timeout = 60_000) fun aSongAlreadyWholeOnThePhoneIsntLookedUpToBeGotReady() {
        onThePhone("r845whole")
        c.warmUp("r845whole")
        assertEquals("asked YouTube for: $players", emptyList<String>(), players.toList())
    }

    /** A download looked up at another quality dropped the start saved ahead, even of the song then playing from it. */
    @Test(timeout = 60_000) fun aDownloadAtAnotherQualityLeavesWhatWasSavedAhead() {
        lowOnMobileData()
        c.settings.setDownloadQuality(com.prism.music.data.prefs.DownloadQuality.LOW)
        pass(10_000) { c.settings.current.behavior.downloadQuality == com.prism.music.data.prefs.DownloadQuality.LOW }
        metered(false)
        val id = "r845saved"
        c.warmUp(id, whole = true)
        assertEquals(WAV.size.toLong(), c.playerCache.getCachedBytes(id, 0, WAV.size.toLong()))
        val download = c.downloadDataSourceFactory().createDataSource()
        download.open(DataSpec.Builder().setUri("prism://audio/$id").setKey(id).build())
        download.close()
        assertTrue("the download is the other file: ${asksFor(id)}", "itag=249" in asksFor(id).last())
        assertEquals("what was saved is still there", WAV.size.toLong(), c.playerCache.getCachedBytes(id, 0, WAV.size.toLong()))
    }

    companion object {
        /** A refused link's tries: its ways in the resolver's order, and no more. */
        private const val RETRIES_AT_MOST = RefusedLinks.MAX

        private val links = java.util.Collections.synchronizedList(mutableListOf<String>())
        private val players = java.util.Collections.synchronizedList(mutableListOf<String>())
        private val answers = java.util.concurrent.atomic.AtomicInteger()
        @Volatile private var refuse: (String) -> Boolean = { false }
        /** The connection breaks once this many bytes of an answer have come. */
        @Volatile private var breaksAfter = Int.MAX_VALUE
        /** Where each answer started. */
        private val froms = java.util.Collections.synchronizedList(mutableListOf<Int>())

        private fun body(from: Int): okhttp3.ResponseBody {
            val bytes = WAV.copyOfRange(from, WAV.size)
            if (bytes.size <= breaksAfter) return bytes.toResponseBody(null)
            val some = okio.Buffer().write(bytes, 0, breaksAfter)
            val source = object : okio.ForwardingSource(some) {
                override fun read(sink: okio.Buffer, byteCount: Long): Long =
                    super.read(sink, byteCount).also { if (it == -1L) throw java.io.IOException("connection lost") }
            }
            return source.buffer().asResponseBody(null, bytes.size.toLong())
        }

        private fun answerOf(url: String) = url.substringAfter("&ei=").substringBefore('&')

        /** 20 s of silent 8 kHz 16-bit mono WAV. */
        private val WAV: ByteArray by lazy {
            val data = 8_000 * 2 * 20
            val out = ByteArray(44 + data)
            ByteBuffer.wrap(out, 0, 44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36 + data); put("WAVE".toByteArray())
                put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(8_000); putInt(16_000); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(data)
            }
            out
        }

        /** A YouTube where the visionOS app answers every song with two formats, each answer's links its own. */
        private fun playable(id: String, n: Int): String {
            fun f(itag: Int, kbps: Int) = """{"itag":$itag,"mimeType":"audio/webm; codecs=\"opus\"","averageBitrate":"${kbps}000","contentLength":"${WAV.size}","approxDurationMs":"20000",""" +
                """"url":"https://rr1---sn-test.googlevideo.com/videoplayback?id=o-$id&ei=answer$n&itag=$itag&expire=9999999999&clen=${WAV.size}&c=VISIONOS"}"""
            return """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[${f(251, 130)},${f(249, 50)}]},"videoDetails":{"lengthSeconds":"20"}}"""
        }

        @BeforeClass @JvmStatic fun youTube() {
            TestHooks.network = Interceptor { chain ->
                val req = chain.request()
                val b = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fake")
                fun json(code: Int, text: String) = b.code(code).body(text.toResponseBody("application/json".toMediaType())).build()
                when {
                    req.url.host.endsWith("googlevideo.com") -> {
                        val url = req.url.toString()
                        links += url
                        if (refuse(url)) return@Interceptor b.code(403).body(ByteArray(0).toResponseBody(null)).build()
                        val from = req.header("Range")?.substringAfter("bytes=")?.substringBefore('-')?.toInt() ?: 0
                        froms += from
                        b.code(if (from > 0) 206 else 200).header("Content-Length", "${WAV.size - from}")
                            .apply { if (from > 0) header("Content-Range", "bytes $from-${WAV.size - 1}/${WAV.size}") }
                            .body(body(from)).build()
                    }
                    req.url.encodedPath.endsWith("/player") -> {
                        val body = InnerTube.json.parseToJsonElement(okio.Buffer().also { req.body?.writeTo(it) }.readUtf8()).jsonObject
                        val client = body["context"]!!.jsonObject["client"]!!.jsonObject["clientName"].toString().trim('"')
                        val id = body["videoId"].toString().trim('"')
                        players += "$client $id"
                        json(200, if (client == "VISIONOS") playable(id, answers.incrementAndGet()) else """{"playabilityStatus":{"status":"UNPLAYABLE","reason":"nope"}}""")
                    }
                    req.url.encodedPath.contains("visitor_id") -> json(200, """{"responseContext":{"visitorData":"v"}}""")
                    else -> json(404, "{}")
                }
            }
        }

        @AfterClass @JvmStatic fun internetBack() { TestHooks.network = null }
    }
}
