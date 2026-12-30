package com.prism.music.ui.player.live

import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveDevice
import com.prism.music.sync.live.LiveNow
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveSong
import com.prism.music.sync.live.LiveWhy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.9.1 (I379): the other device's place and volume as they're drawn and asked for. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
internal class AwayPlayerTest {
    private val remote = FakeLive()
    private var now = at(60_000, 0)

    private fun at(ms: Long, t: Long, volume: Int? = 40, length: Long = 200_000) = LiveNow(
        LiveDevice("pc", "PC", true), LiveSong("s1", "Song", "Artist"), playing = true, buffering = false, LiveClock(ms, t, 1f, length), length, emptyList(), volume,
    )

    private fun TestScope.away(offset: Long = 0) = AwayPlayer(remote, { now }, this, {}) { testScheduler.currentTime }.also { it.lyricShift = offset }

    @Test fun itsPlaceRunsByItself() = runTest {
        val a = away()
        assertEquals(60_000, a.position())
        advanceTimeBy(2_500)
        assertEquals(62_500, a.position())
    }

    @Test fun aSeekHoldsTheKnobUntilTheDeviceSaysSo() = runTest {
        val a = away()
        a.seekTo(120_000)
        assertEquals(120_000, a.position())
        advanceTimeBy(500)
        assertEquals("it runs on from there", 120_500, a.position())
        now = at(119_900, testScheduler.currentTime)
        assertEquals("its own clock counts again", 119_900, a.position())
        assertEquals(listOf("seek 120000"), remote.asked)
        a.seekTo(999_000)
        runCurrent()
        assertEquals("seek 200000", remote.asked.last())
    }

    @Test fun aSeekThatFailedGoesBack() = runTest {
        val a = away()
        remote.answer = LiveResult.Failed(LiveWhy.NO_ANSWER)
        a.seekTo(120_000)
        runCurrent()
        assertEquals(60_000, a.position())
    }

    @Test fun lyricsGoByTheListenersOwnTiming() = runTest {
        val a = away(offset = 300)
        assertEquals(60_300, a.lyricPosition())
        a.seekToLyric(10_300)
        runCurrent()
        assertEquals(listOf("seek 10000"), remote.asked)
    }

    @Test fun withItsLengthUnknownALyricLineGoesNowhere() = runTest {
        now = at(60_000, 0, length = 0)
        val a = away()
        a.seekToLyric(10_000)
        runCurrent()
        assertEquals(emptyList<String>(), remote.asked)
    }

    @Test fun aVolumeThatWasntTakenGoesBackAtOnce() = runTest {
        val a = away()
        remote.answer = LiveResult.Failed(LiveWhy.NO_ANSWER)
        a.dragVolume(0.6f); a.dragVolume(0.7f)
        assertEquals(0.7f, a.volume, 0.001f)
        runCurrent()
        assertEquals("where the device has it", 0.4f, a.volume, 0.001f)
        remote.answer = LiveResult.Done
        a.dragVolume(0.7f)
        runCurrent()
        assertEquals("and it can be asked again", listOf("volume 60", "volume 70", "volume 70"), remote.asked)
        assertEquals(0.7f, a.volume, 0.001f)
    }

    @Test fun theVolumeHoldsWhereTheFingerLeftIt() = runTest {
        val a = away()
        assertEquals(0.4f, a.volume, 0.001f)
        a.dragVolume(0.701f); a.dragVolume(0.702f); a.dragVolume(0.75f)
        runCurrent()
        assertEquals("each whole step once", listOf("volume 70", "volume 75"), remote.asked)
        a.releaseVolume()
        assertEquals(0.75f, a.volume, 0.001f)
        now = at(60_000, 0, volume = 75)
        advanceTimeBy(2_000)
        assertEquals(0.75f, a.volume, 0.001f)
        now = at(60_000, 0, volume = 20)
        assertEquals("changed over there", 0.2f, a.volume, 0.001f)
    }
}
