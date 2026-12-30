package desktop.player

import com.prism.music.data.model.Song
import com.prism.music.data.stream.LiveStreamException
import desktop.video.TestMedia as VideoMedia
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * B43: live stations play their HLS playlist through FFmpeg. The playlist here is a 440 Hz tone made at test time and
 * served on 127.0.0.1 (no network); the whole player plays it at volume 0 into a paced stand-in output.
 */
class LiveStationTest {
    private val servers = ArrayList<AutoCloseable>()
    private val players = ArrayList<DesktopPlayer>()
    @After fun close() { players.forEach { it.close() }; servers.forEach { it.close() } }

    private fun toneUrl(): String {
        val s = VideoMedia.serve(VideoMedia.hlsTone.parentFile).also { servers += it }
        return s.url("index.m3u8")
    }

    /** Zero crossings per second over the left side of [data] (stereo), halved: the tone's frequency. */
    private fun frequency(data: FloatArray, frames: Int, rate: Int): Double {
        var crossings = 0
        for (i in 1 until frames) if ((data[2 * (i - 1)] < 0) != (data[2 * i] < 0)) crossings++
        return crossings / 2.0 / (frames.toDouble() / rate)
    }

    @Test
    fun decodesAnHlsStationsSound() {
        FfmpegAudioDecoder(toneUrl()).use { d ->
            assertEquals(48000, d.sampleRate)
            assertEquals(2, d.channels)
            assertEquals("aac", d.codec)
            val all = FloatArrayBuilder()
            var first: Long? = null
            while (true) {
                val c = d.read() ?: break
                if (first == null) first = c.startFrame
                all.add(c.data, c.frames * 2)
            }
            val pcm = all.toArray()
            val frames = pcm.size / 2
            assertEquals("counted from the start", 0L, first)
            assertTrue("about 6 s: $frames", frames in 280_000..300_000)
            val f = frequency(pcm.copyOfRange(48_000 * 2, 96_000 * 2), 48_000, 48_000)
            assertEquals("the tone", 440.0, f, 3.0)
        }
    }

    @Test
    fun aSongMarkedLiveOpensItsPlaylist() {
        val asked = CopyOnWriteArrayList<String>()
        val inner = object : TrackOpener {
            override fun open(song: Song, startMs: Long, key: Long): Track = error("a live song never reaches the file opener")
        }
        val url = toneUrl()
        val t = LiveTrackOpener(inner, { id -> asked += id; url }).open(Song("live1", "Station", isLive = true), 0, 7)
        try {
            assertEquals(listOf("live1"), asked)
            assertEquals(7L, t.key)
            assertTrue(t.format, t.format.startsWith("live aac") && t.format.endsWith("48 kHz"))
        } finally { t.close() }
    }

    @Test
    fun aSongFoundLiveAtPlayTimeOpensItsPlaylistToo() {
        val inner = object : TrackOpener {
            override fun open(song: Song, startMs: Long, key: Long): Track = throw LiveStreamException(song.id)
        }
        val url = toneUrl()
        val t = LiveTrackOpener(inner, { url }).open(Song("s1", "Not marked"), 0, 1)
        try { assertTrue(t.format.startsWith("live")) } finally { t.close() }
    }

    @Test
    fun otherSongsGoToTheFileOpenerAsBefore() {
        val files = mapOf("a" to TestMedia.sine("live_other", 48000, 0.0, 1.0, "opus"))
        val inner = PlayerTest.FileOpener(files)
        val t = LiveTrackOpener(inner, { error("not live") }).open(Song("a", "A"), 0, 1)
        try {
            assertEquals(listOf("a@0"), inner.opens)
            assertEquals("test opus", t.format)
        } finally { t.close() }
    }

    @Test
    fun thePlayerPlaysAStationAtVolumeZero() {
        val url = toneUrl()
        val inner = object : TrackOpener {
            override fun open(song: Song, startMs: Long, key: Long): Track = throw LiveStreamException(song.id)
        }
        val p = DesktopPlayer(LiveTrackOpener(inner, { url }), NullOutput(paced = true, speed = 4.0), initialVolume = 0f, tickMs = 50, watch = false)
            .also { players += it }
        val heard = FloatArrayBuilder()
        p.engine.taps += SoundTap { d, frames, _ -> synchronized(heard) { heard.add(d, frames * 2) } }
        p.playQueue(listOf(Song("station", "A station", isLive = true)))
        val until = System.currentTimeMillis() + 20_000
        while (p.positionNow() < 3_000 && System.currentTimeMillis() < until) Thread.sleep(20)
        val st = p.state.value
        assertNull(st.error)
        assertTrue("playing", st.playing)
        assertEquals(0f, st.volume)
        assertTrue(st.format ?: "no format", st.format?.startsWith("live aac") == true)
        assertTrue("position ${p.positionNow()}", p.positionNow() >= 3_000)
        // The tap hears the mix before the player's volume (0 here, into a silent stand-in output).
        val pcm = synchronized(heard) { heard.toArray() }
        assertTrue("sound went through", pcm.isNotEmpty())
    }

    /** A station on air (a playlist with no end) on 127.0.0.1; while not [up], nothing of it is there. */
    private class OnAir : AutoCloseable {
        @Volatile var up = true
        private val dir = VideoMedia.hlsTone.parentFile
        private val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val f = java.io.File(dir, ex.requestURI.path.removePrefix("/"))
                if (!up || !f.isFile) { ex.sendResponseHeaders(404, -1); ex.close(); return@createContext }
                val bytes = if (f.name.endsWith(".m3u8")) f.readText().lines().filterNot { "ENDLIST" in it || "PLAYLIST-TYPE" in it }.joinToString("\n").toByteArray() else f.readBytes()
                ex.responseHeaders.add("Content-Type", if (f.name.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else "video/mp2t")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val url = "http://127.0.0.1:${http.address.port}/index.m3u8"
        override fun close() = http.stop(0)
    }

    private fun await(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 30_000
        while (!cond()) { if (System.currentTimeMillis() > until) throw AssertionError("timed out waiting for: $what"); Thread.sleep(10) }
    }

    /** 1.9.1: a dropped connection looked like the station's end, and the next song came on. */
    @Test
    fun aStationThatBreaksOffPlaysOn() {
        val air = OnAir().also { servers += it }
        val next = TestMedia.sine("live_next", 48000, 0.0, 3.0, "opus")
        // Each lookup of the playlist is the drop's end.
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val opener = LiveTrackOpener(PlayerTest.FileOpener(mapOf("b" to next)), { opens.incrementAndGet(); air.up = true; air.url })
        val p = DesktopPlayer(opener, NullOutput(paced = true, speed = 4.0), initialVolume = 0f, skipAfterFailureMs = 100, tickMs = 50, watch = false).also { players += it }
        p.playQueue(listOf(Song("station", "A station", isLive = true), Song("b", "B", durationSec = 3)))
        await("the station plays") { p.positionNow() > 1_000 }
        // (Its playlist holds 3 s: a third drop within 5 s of the first would be one too many, as for a song.)
        for (round in 1..2) {
            val before = p.positionNow()
            air.up = false
            await("it plays on after drop $round") { opens.get() == round + 1 && p.positionNow() > before + 2_000 || p.state.value.index > 0 }
            assertEquals("still the station (drop $round)", 0, p.state.value.index)
        }
        assertNull(p.state.value.error)
    }

    /**
     * What made [aStationThatBreaksOffPlaysOn] fail now and then on a busy computer: the station broke off after the deck
     * had played all it had (as a real drop does: FFmpeg waits for the network first), and the player's tick came
     * between the deck saying so and the player hearing it. The failed deck read as the station's end, and the next song
     * came on after one drop. Here the tick is held at that moment ([PlayerTest.HeldTick]).
     */
    @Test
    fun aDropAfterTheSoundRanOutOpensTheStationAgain() {
        val tick = PlayerTest.HeldTick()
        val opens = java.util.concurrent.atomic.AtomicInteger()
        // A second of silence, then the connection breaks; opened again, the station plays on.
        fun piece(first: Boolean) = object : Decoder {
            private var at = 0L
            override val sampleRate = 48_000
            override val channels = 2
            override val durationFrames = 0L
            override val codec = "aac"
            override fun seek(frame: Long) {}
            override fun read(): PcmChunk? {
                if (first && at >= 48_000) { tick.breakOff(); return null }
                return PcmChunk(FloatArray(4_800 * 2), 4_800, at).also { at += 4_800 }
            }
            override fun close() {}
        }
        val next = TestMedia.sine("live_next", 48000, 0.0, 3.0, "opus")
        val opener = LiveTrackOpener(PlayerTest.FileOpener(mapOf("b" to next)), { "x" }, open = { _, _ -> piece(opens.incrementAndGet() == 1) })
        val p = DesktopPlayer(opener, NullOutput(paced = true, speed = 4.0), initialVolume = 0f, skipAfterFailureMs = 100, tickMs = 50, watch = false,
            correction = tick.correction).also { players += it }
        p.playQueue(listOf(Song("station", "A station", isLive = true), Song("b", "B", durationSec = 3)))
        tick.release(p)
        await("it plays on") { opens.get() >= 2 && p.positionNow() > 2_000 || p.state.value.index > 0 }
        assertEquals("still the station", 0, p.state.value.index)
        assertEquals("opened again once", 2, opens.get())
        assertNull(p.state.value.error)
    }

    /** Drops over a long time don't add up: it played between them, so each is a new one, and its time goes on counting. */
    @Test
    fun dropsFarApartNeverEndAStation() {
        val opens = java.util.concurrent.atomic.AtomicInteger()
        // 6 s of silence each time, then nothing more: how FFmpeg gives a connection that broke off.
        fun piece() = object : Decoder {
            private var at = 0L
            override val sampleRate = 48_000
            override val channels = 2
            override val durationFrames = 0L
            override val codec = "aac"
            override fun seek(frame: Long) {}
            override fun read(): PcmChunk? = if (at >= 6 * 48_000) null else PcmChunk(FloatArray(4_800 * 2), 4_800, at).also { at += 4_800 }
            override fun close() {}
        }
        val next = TestMedia.sine("live_next", 48000, 0.0, 3.0, "opus")
        val opener = LiveTrackOpener(PlayerTest.FileOpener(mapOf("b" to next)), { "x" }, open = { _, _ -> opens.incrementAndGet(); piece() })
        val p = DesktopPlayer(opener, NullOutput(paced = true, speed = 8.0), initialVolume = 0f, skipAfterFailureMs = 100, tickMs = 50, watch = false).also { players += it }
        p.playQueue(listOf(Song("station", "A station", isLive = true), Song("b", "B", durationSec = 3)))
        await("five drops on") { p.positionNow() > 31_000 || p.state.value.index > 0 }
        assertEquals("still the station", 0, p.state.value.index)
        assertTrue("opened again each time: ${opens.get()}", opens.get() >= 6)
        assertNull(p.state.value.error)
    }

    /** A station that has gone off the air for good is skipped, as any song that can't be played. */
    @Test
    fun aStationGoneForGoodIsSkipped() {
        val air = OnAir().also { servers += it }
        val next = TestMedia.sine("live_next", 48000, 0.0, 3.0, "opus")
        val p = DesktopPlayer(LiveTrackOpener(PlayerTest.FileOpener(mapOf("b" to next)), { air.url }), NullOutput(paced = true, speed = 4.0),
            initialVolume = 0f, skipAfterFailureMs = 100, tickMs = 50, watch = false).also { players += it }
        p.playQueue(listOf(Song("station", "A station", isLive = true), Song("b", "B", durationSec = 3)))
        await("the station plays") { p.positionNow() > 500 }
        air.up = false
        await("the next song") { p.state.value.index == 1 && p.positionNow() > 100 }
    }

    @Test
    fun closingWhileTheDeckReadsIsSafe() {
        // A crash before: the deck's thread was inside read() when the player closed the decoder from another thread.
        val url = toneUrl()
        repeat(25) { n ->
            val d = FfmpegAudioDecoder(url)
            val reader = Thread { runCatching { while (d.read() != null) Unit } }.apply { isDaemon = true; start() }
            Thread.sleep((n % 5).toLong() * 3)
            d.close()
            reader.join(5_000)
            assertTrue("the read ended after close ($n)", !reader.isAlive)
            assertNull("nothing more after close", d.read())
        }
    }
}
