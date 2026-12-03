package com.prism.music.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 1.8.8.1: debug builds' output recorder's file (#610, measured sound checks). */
class OutputTrackTest {
    @get:Rule val tmp = TemporaryFolder()

    private val rate = 48_000

    private fun ramp(frames: Int, from: Int = 0) = FloatArray(frames * 2) { i -> ((from + i / 2) % 1000) / 1000f * (if (i % 2 == 0) 1 else -1) }

    private fun read(file: File): Pair<ByteBuffer, FloatArray> {
        val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        b.position(44)
        val samples = FloatArray(b.remaining() / 4) { b.float }
        return b to samples
    }

    @Test
    fun aKnownPieceMakesAFloatWavOfExactlyItsLength() {
        val f = tmp.newFile("main.wav")
        val t = OutputTrack(f, rate, 2)
        val pcm = ramp(1000)
        t.place(5_000_000, pcm, 60_000_000)
        t.close()
        assertEquals(44L + 1000 * 2 * 4, f.length())
        val (b, samples) = read(f)
        fun tag(at: Int) = String(ByteArray(4) { b.get(at + it) })
        assertEquals("RIFF", tag(0)); assertEquals("WAVE", tag(8)); assertEquals("fmt ", tag(12)); assertEquals("data", tag(36))
        assertEquals(36 + 8000, b.getInt(4))
        assertEquals(16, b.getInt(16))
        assertEquals("IEEE float", 3, b.getShort(20).toInt())
        assertEquals(2, b.getShort(22).toInt())
        assertEquals(rate, b.getInt(24))
        assertEquals(rate * 8, b.getInt(28))
        assertEquals(8, b.getShort(32).toInt())
        assertEquals(32, b.getShort(34).toInt())
        assertEquals(8000, b.getInt(40))
        assertTrue(pcm.contentEquals(samples))
        assertEquals(5_000_000L, t.startUs)
        assertTrue(t.events.isEmpty())
    }

    @Test
    fun piecesGoWhereTheyAreHeardWithSilenceBetween() {
        val f = tmp.newFile("second.wav")
        val t = OutputTrack(f, rate, 2)
        // 100 ms (4800 frames), then nothing for 100 ms, then 100 ms more.
        t.place(1_000_000, ramp(4800), 10_000_000)
        t.place(1_200_000, ramp(4800), 10_200_000)
        t.close()
        val (_, samples) = read(f)
        assertEquals(3 * 4800 * 2, samples.size)
        assertTrue(samples.copyOfRange(4800 * 2, 9600 * 2).all { it == 0f })
        assertEquals(1, t.events.size)
        assertTrue(t.events.single(), t.events.single().contains("gap 100 ms"))
    }

    @Test
    fun aStretchOfTheSongHeardAgainIsAnEvent() {
        val t = OutputTrack(tmp.newFile("a.wav"), rate, 2)
        t.place(0, ramp(4800), 30_000_000)
        // Straight after it on the clock, but the song 200 ms back from where it had got to (30.1 s -> 29.9 s).
        t.place(100_000, ramp(4800), 29_900_000)
        // And on from there as it should: nothing more.
        t.place(200_000, ramp(4800), 30_000_000)
        t.close()
        assertEquals(t.events.toString(), 1, t.events.size)
        assertTrue(t.events.single(), t.events.single().contains("went back 200 ms"))
    }

    @Test
    fun aFewMillisecondsOfWobbleIsWrittenAsFollowingOn() {
        val f = tmp.newFile("b.wav")
        val t = OutputTrack(f, rate, 2)
        t.place(0, ramp(4800), 0)
        // The clock estimate 10 ms early: written straight after the first all the same.
        t.place(90_000, ramp(4800, 4800), 100_000)
        t.close()
        assertTrue(t.events.isEmpty())
        val (_, samples) = read(f)
        assertEquals(9600 * 2, samples.size)
        assertTrue(ramp(9600).contentEquals(samples))
    }

    /** 1.8.8.5: the A16's clock estimate swings ±40 ms piece to piece; with the song going on, that is not a gap. */
    @Test
    fun aSwingingClockWhileTheSongGoesOnLeavesNoGaps() {
        val f = tmp.newFile("c.wav")
        val t = OutputTrack(f, rate, 2)
        val piece = 3120 // 65 ms
        for (k in 0 until 20) {
            val noiseUs = if (k == 0) 0L else if (k % 2 == 1) 40_000L else -40_000L
            t.place(k * 65_000L + noiseUs, ramp(piece, k * piece), k * 65_000L)
        }
        t.close()
        assertTrue(t.events.toString(), t.events.isEmpty())
        val (_, samples) = read(f)
        assertEquals(20 * piece * 2, samples.size)
        assertTrue(ramp(20 * piece).contentEquals(samples))
    }

    /** A real stall (the song goes on, but 100 ms later and staying later) is still a gap, once it has held. */
    @Test
    fun aClockThatStaysAheadWhileTheSongGoesOnIsAGap() {
        val f = tmp.newFile("d.wav")
        val t = OutputTrack(f, rate, 2)
        for (k in 0 until 10) {
            val late = if (k >= 5) 100_000L else 0L
            t.place(k * 100_000L + late, ramp(4800, k * 4800), k * 100_000L)
        }
        t.close()
        assertEquals(t.events.toString(), 1, t.events.size)
        assertTrue(t.events.single(), t.events.single().contains("gap 100 ms"))
        val (_, samples) = read(f)
        assertEquals(11 * 4800 * 2, samples.size)
    }

    @Test
    fun atAnotherSpeedAPieceLastsAsLongAsItIsHeard() {
        assertEquals(2000 * 2, OutputTrack.stretch(ramp(1000), 2, 0.5f).size)
        assertEquals(800 * 2, OutputTrack.stretch(ramp(1000), 2, 1.25f).size)
        val same = ramp(10)
        assertTrue(same === OutputTrack.stretch(same, 2, 1f))
    }

    /**
     * Release builds must not hold the recorder: it lives in src/debug only, and Prism's own code reaches it only by name
     * behind BuildConfig.DEBUG ([com.prism.music.playback.OutputTap]). Fails if main code uses the debug package directly.
     */
    @Test
    fun prismsOwnCodeReachesTheRecorderOnlyByNameInDebugBuilds() {
        val main = File("src/main/java")
        assertTrue(main.absolutePath, main.isDirectory)
        val uses = main.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> f.readLines().any { "com.prism.music.debug" in it } }.map { it.name }.toList()
        assertEquals(listOf("OutputTap.kt"), uses)
        val tap = File(main, "com/prism/music/playback/OutputTap.kt").readText()
        assertTrue(tap.contains("if (!com.prism.music.BuildConfig.DEBUG"))
        assertTrue(tap.contains("Class.forName(\"com.prism.music.debug.OutputRecorder\")"))
    }
}
