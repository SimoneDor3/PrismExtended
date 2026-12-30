package com.prism.music.playback

import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.TestHooks
import com.prism.music.data.local.LocalLossless
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.ExplicitContent
import com.prism.music.data.stream.LiveStreamException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The playback service's faults found by reading it before 1.9.1, each in the real service with the real player. */
@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackAudit191Test {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private var service: ServiceController<PlaybackService>? = null
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private fun pass(ms: Long = 20) { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms)); Thread.sleep(2) }
    private fun soon(what: String, ok: () -> Boolean) {
        val until = System.nanoTime() + 20_000_000_000L
        while (!ok()) { check(System.nanoTime() < until) { "timed out waiting for $what" }; pass() }
    }

    private fun song(id: String, explicit: Boolean = false) =
        Song(id, "Title $id", listOf(ArtistRef("Holder")), durationSec = 200, explicit = explicit)

    /** The service with [songs] in its queue, standing on [at]; nothing is loaded yet. */
    private fun started(songs: List<Song>, at: Int = 0): PlaybackService {
        val s = Robolectric.buildService(PlaybackService::class.java).create().also { service = it }.get()
        pass()
        c.player.attach(s)
        c.queue.source.value = QueueSource(QueueKind.PLAYLIST, "A playlist", originId = "PLmine")
        s.player.setMediaItems(songs.map { it.toMediaItem() }, at, 0)
        pass()
        return s
    }

    private fun ids(p: Player) = (0 until p.mediaItemCount).map { p.getMediaItemAt(it).mediaId }
    private fun field(name: String) = PlaybackService::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Before fun fresh() {
        hold = null; holdAfter = 0; noVideo = false; asked.set(0); nextAsked.set(0)
        AlacFallback.resetForTest()
        File(app.filesDir, "queue.json").delete(); File(app.filesDir, "queue-place.json").delete()
    }

    @After fun tearDown() {
        hold?.countDown()
        main.cancel()
        service?.let { runCatching { it.destroy() } }; service = null
        PlaybackServices.running = null
        AlacFallback.resetForTest()
        c.queue.source.value = QueueSource(QueueKind.OTHER, "")
        c.queue.autoplayStart.value = -1
        c.queue.userQueued.value = emptySet()
        c.queue.smartShuffle.value = false
        c.queue.smartPicks.value = emptySet()
        pass()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    // ---------------------------------------------------------------- B1: a music video still being looked up

    /** The service on [at], with every lookup held at YouTube until [hold] opens (the player looks for a video itself too). */
    private fun heldLookups(songs: List<Song>, at: Int = 0): PlaybackService {
        hold = CountDownLatch(1)
        return started(songs, at)
    }

    /** The current song's video asked for; its lookup is out. */
    private fun videoAsked(s: PlaybackService): Deferred<String?> {
        val asking = main.async { s.setVideoMode(true) }
        pass()
        soon("the lookup") { asked.get() > 0 }
        assertFalse(asking.isCompleted)
        return asking
    }

    /** Each song that came on as its video, and which. (Nothing here can load it, so it may not stay on.) */
    private fun videosSeen(s: PlaybackService): List<Pair<String, String>> {
        val seen = ArrayList<Pair<String, String>>()
        s.player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                s.player.currentMediaItem?.let { item -> item.videoModeId?.let { seen += item.mediaId to it } }
            }
        })
        return seen
    }

    private fun Deferred<String?>.answered(): String? {
        hold!!.countDown()
        soon("the answer") { isCompleted }
        return runBlocking { await() }
    }

    @Test fun aVideoFoundTakesItsSongsPlaceWhereverThatIsByNow() {
        val s = heldLookups(listOf(song("one"), song("held"), song("two")), at = 1)
        val seen = videosSeen(s)
        val asking = videoAsked(s)
        s.player.removeMediaItem(0) // a song above it leaves the queue meanwhile
        assertNull(asking.answered())
        assertEquals("held" to VIDEO, seen.firstOrNull())
    }

    @Test fun backToTheSongWhileItsVideoIsLookedUpKeepsTheSong() {
        val s = heldLookups(listOf(song("held")))
        val seen = videosSeen(s)
        val asking = videoAsked(s)
        main.async { s.setVideoMode(false) }
        pass()
        assertNull(asking.answered())
        pass()
        assertEquals("the video asked away came on after all", emptyList<Pair<String, String>>(), seen)
    }

    @Test fun movedOnWhileAVideoIsLookedUpSaysNothing() {
        noVideo = true
        val s = heldLookups(listOf(song("held"), song("two")))
        val asking = videoAsked(s)
        s.player.seekToNextMediaItem()
        assertNull("a message about a song that's gone", asking.answered())
        assertNull(s.player.currentMediaItem?.videoModeId)
    }

    // ---------------------------------------------------------------- B2: an error while paused starts nothing

    /** [error] with the player paused, then with it playing: it's made ready again both times, and starts neither. */
    private fun staysAsItWas(error: () -> PlaybackException, before: () -> Unit = {}) {
        for (playing in listOf(false, true)) {
            before()
            val s = started(listOf(song("err$playing")))
            s.player.playWhenReady = playing
            s.onPlayerError(error())
            assertTrue("made ready again (playing: $playing)", s.player.playbackState != Player.STATE_IDLE)
            assertEquals(playing, s.player.playWhenReady)
            pass()
            service?.destroy(); service = null; PlaybackServices.running = null
            pass()
        }
    }

    private fun sourceError(cause: java.io.IOException, code: Int = PlaybackException.ERROR_CODE_IO_UNSPECIFIED) =
        ExoPlaybackException.createForSource(cause, code)

    @Test fun aRefusedLinkWhilePausedStaysPaused() = staysAsItWas({
        sourceError(
            HttpDataSource.InvalidResponseCodeException(403, null, null, emptyMap(), DataSpec(Uri.parse("https://example.invalid/x")), ByteArray(0)),
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        )
    })

    @Test fun aSongThatTurnsOutLiveWhilePausedStaysPaused() = staysAsItWas({ sourceError(LiveStreamException("x")) })

    @Test fun anAlacFileSetAsideWhilePausedStaysPaused() {
        val alac = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_ALAC).build()
        AlacFallback.platformLookup = { false }
        staysAsItWas(
            { ExoPlaybackException.createForRenderer(IllegalStateException("x"), "MediaCodecAudioRenderer", 1, alac, C.FORMAT_UNSUPPORTED_SUBTYPE, false, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) },
        ) {
            c.localLossless.unplayable.clear()
            for (id in listOf("errtrue", "errfalse")) c.localLossless.matched[id] = LocalLossless.Track(Uri.parse("content://media/$id"), "t", "a", 200_000L, "audio/alac", 1L)
        }
    }

    // ---------------------------------------------------------------- B4: autoplay goes by the play order

    @Test fun autoplayTopsUpAShuffledQueueByItsPlayOrder() {
        runBlocking { c.settings.setAutoplay(true); withTimeout(10_000) { c.settings.flow.first { it.autoplay } } }
        hold = CountDownLatch(1)
        val s = started((0 until 12).map { song("q$it") })
        val p = s.player
        fun shuffledFrom(first: IntArray, at: Int) {
            p.shuffleModeEnabled = true
            p.setShuffleOrder(HistoryShuffleOrder(first) { p.currentMediaItemIndex })
            p.seekTo(at, 0)
            pass()
            s.dropAutoplay()
            s.maybeAutoplay()
        }
        // The list's last song, first in the shuffled order: eleven still to come.
        shuffledFrom(intArrayOf(11) + IntArray(11) { it }, at = 11)
        assertFalse("nothing is needed yet", c.queue.autoplayLoading)
        // The list's first song, last in the shuffled order: nothing to come.
        shuffledFrom(IntArray(11) { it + 1 } + 0, at = 0)
        assertTrue("the end is here", c.queue.autoplayLoading)
    }

    // ---------------------------------------------------------------- B5: the notification's Radio button

    @Test fun theRadioButtonKeepsWhatWasHeard() {
        hold = CountDownLatch(1) // the radio's songs aren't what's looked at
        val s = started(listOf(song("a"), song("b"), song("c"), song("d")), at = 1)
        val info = MediaSession.ControllerInfo.createTestOnlyControllerInfo("com.android.systemui", 1, 1, 0, 0, true, Bundle.EMPTY, false)
        val callback = Class.forName(PlaybackService::class.java.name + "\$LibraryCallback")
            .getDeclaredConstructor(PlaybackService::class.java).apply { isAccessible = true }
            .newInstance(s) as MediaLibraryService.MediaLibrarySession.Callback
        callback.onCustomCommand(s.onGetSession(info)!!, info, field("radioCommand").get(s) as SessionCommand, Bundle.EMPTY)
        soon("the radio") { c.queue.source.value.isSongRadio }
        assertEquals("b", s.player.currentMediaItem?.mediaId)
        assertEquals("the song before stays, those after go", listOf("a", "b"), ids(s.player).take(2))
        assertFalse("c" in ids(s.player))
        assertEquals("b", c.queue.source.value.seedId)
    }

    // ---------------------------------------------------------------- B6: Previous and the explicit filter

    private fun explicitSkipped() {
        c.settings.setExplicitContent(ExplicitContent.SKIP)
        runBlocking { withTimeout(10_000) { c.settings.flow.first { it.behavior.explicitContent == ExplicitContent.SKIP } } }
    }

    @Test fun previousPassesAnExplicitSongBackwards() {
        explicitSkipped()
        val s = started(listOf(song("a"), song("x", explicit = true), song("y", explicit = true), song("b"), song("c")), at = 3)
        s.player.seekToPreviousMediaItem()
        pass()
        assertEquals("a", s.player.currentMediaItem?.mediaId)
        s.player.seekToNextMediaItem()
        pass()
        assertEquals("Next still goes on", "b", s.player.currentMediaItem?.mediaId)
    }

    @Test fun previousWithOnlyExplicitSongsBeforeStaysWithWhatMayPlay() {
        explicitSkipped()
        val s = started(listOf(song("x", explicit = true), song("b"), song("c")), at = 1)
        s.player.seekToPreviousMediaItem()
        pass()
        assertEquals("b", s.player.currentMediaItem?.mediaId)
    }

    // ---------------------------------------------------------------- B7: the queue changes while a song waits to play on

    @Test fun aSongPlaysOnWhenOneAboveItLeavesTheQueue() {
        val s = started(listOf(song("a"), song("b"), song("c")), at = 1)
        s.player.playWhenReady = true
        var readied = false
        s.player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_BUFFERING) readied = true }
        })
        // A decoder taken away: it plays on after 0.3 s.
        s.onPlayerError(ExoPlaybackException.createForRenderer(
            IllegalStateException("released"), "MediaCodecAudioRenderer", 1, null, C.FORMAT_HANDLED, false, PlaybackException.ERROR_CODE_DECODING_FAILED,
        ))
        assertFalse(readied)
        s.player.removeMediaItem(0)
        repeat(30) { pass() }
        assertTrue("b stood still for good", readied)
        assertEquals("b", s.player.currentMediaItem?.mediaId)
    }

    // ---------------------------------------------------------------- B11: Smart Shuffle called off while it looks

    @Test fun smartShuffleCalledOffWhileItLooksAddsNothing() {
        hold = CountDownLatch(1)
        holdAfter = 1 // the first radio answers, the second is still being asked for
        val s = started((0 until 12).map { song("q$it") })
        val p = s.player
        p.shuffleModeEnabled = true
        p.setShuffleOrder(HistoryShuffleOrder(IntArray(12) { it }) { p.currentMediaItemIndex })
        pass()
        c.queue.smartShuffle.value = true // the service starts looking
        soon("the second radio") { nextAsked.get() >= 2 }
        val looking = field("smartJob").get(s) as Job
        looking.cancel()
        hold!!.countDown()
        soon("its end") { looking.isCompleted }
        assertEquals("added to a queue it was called off for", 12, p.mediaItemCount)
        // Left alone, it adds.
        PlaybackService::class.java.getDeclaredMethod("smartAhead").apply { isAccessible = true }.invoke(s)
        soon("a pick") { p.mediaItemCount > 12 }
    }

    // ---------------------------------------------------------------- B12: nothing of the service stays behind

    @Test fun aServiceThatEndsTakesItsHookBack() {
        started(listOf(song("a")))
        assertTrue(c.onStreamResolved != null)
        service!!.destroy(); service = null
        assertNull("the ended service is still held", c.onStreamResolved)
    }

    @Test fun aServiceThatEndsLeavesTheNextOnesHook() {
        started(listOf(song("a")))
        val next: (String) -> Unit = {}
        c.onStreamResolved = next
        service!!.destroy(); service = null
        assertSame(next, c.onStreamResolved)
        c.onStreamResolved = null
    }

    companion object {
        private const val VIDEO = "vvvvvvvvvvv"

        /** What YouTube is asked waits here, after the first [holdAfter] requests. */
        @Volatile private var hold: CountDownLatch? = null
        @Volatile private var holdAfter = 0
        @Volatile private var noVideo = false
        private val asked = AtomicInteger()
        private val nextAsked = AtomicInteger()

        private fun videoRow() = """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"$VIDEO"},"flexColumns":[
            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Title held (Official Video)"}]}}},
            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Holder"},{"text":" • "},{"text":"3:20"}]}}}]}}"""

        private fun radioRow(n: Int) = """{"playlistPanelVideoRenderer":{"videoId":"radio$n","title":{"runs":[{"text":"Radio $n"}]},
            "longBylineText":{"runs":[{"text":"Someone"}]},"lengthText":{"runs":[{"text":"3:20"}]}}}"""

        @BeforeClass @JvmStatic fun youTube() {
            TestHooks.network = Interceptor { chain ->
                val req = chain.request()
                fun json(code: Int, text: String) = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fake")
                    .code(code).body(text.toResponseBody("application/json".toMediaType())).build()
                fun waited(n: Int) { if (n > holdAfter) hold?.await(30, TimeUnit.SECONDS) }
                when {
                    req.url.encodedPath.endsWith("/search") -> {
                        waited(asked.incrementAndGet())
                        json(200, if (noVideo) "{}" else """{"contents":{"musicShelfRenderer":{"contents":[${videoRow()}]}}}""")
                    }
                    req.url.encodedPath.endsWith("/next") -> {
                        val n = nextAsked.incrementAndGet()
                        waited(n)
                        json(200, """{"playlistPanelRenderer":{"contents":[${(0 until 5).joinToString(",") { radioRow(n * 10 + it) }}]}}""")
                    }
                    else -> json(404, "{}")
                }
            }
        }

        @AfterClass @JvmStatic fun offline() { TestHooks.network = null }
    }
}
