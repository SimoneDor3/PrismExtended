package com.prism.music

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.stream.ResolvedStream
import com.prism.music.data.stream.SongStreamException
import com.prism.music.data.stream.VideoNoWayLeftException
import com.prism.music.data.stream.VideoRefusals
import com.prism.music.playback.NoteVideoLegFailures
import com.prism.music.playback.videoRetry
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * GitHub #558: signed in, on a network where the visionOS app got "confirm you're not a bot", every music video came
 * from the account's first client (the older TV app as a Samsung TV), whose links YouTube refused for music videos (it
 * took them for songs). Each lookup after a refusal asked that client again, so every video failed and went back to its
 * song. Now a music video's refused way isn't asked again for it: the next lookup asks the ways it hasn't refused, and
 * when none is left the video ends at once and its song plays.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MusicVideoRefusal558Test {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var yt: StreamFakeYouTube? = null

    @After fun close() { yt?.close() }

    private fun fake(account: Boolean, vararg status: Pair<String, String>) =
        StreamFakeYouTube(context, account, status.toMap().toMutableMap()).also { yt = it; it.streams.servedPausesMs = emptyList() }

    private fun client(r: ResolvedStream) = Uri.parse(r.videoUrl!!).getQueryParameter("c")
    private fun ipv4(r: ResolvedStream) = Uri.parse(r.videoUrl!!).getQueryParameter("prism_v4") != null

    /**
     * [r]'s links refused with [code], told as the app tells it: the stream's watcher ([fetched]) for each of the picture
     * and the sound, each leg's [ForgetOnForbidden] (403 counted as refused, a 410 not), then the player's video retry.
     */
    private fun refuse(yt: StreamFakeYouTube, id: String, r: ResolvedStream, code: Int) {
        yt.streams.fetched(r.videoUrl!!.toHttpUrl(), code, null)
        yt.streams.fetched(r.audioUrl.toHttpUrl(), code, null)
        yt.streams.invalidate(id, refused = code == 403)
        yt.streams.invalidate(id, refused = code == 403)
        yt.streams.invalidate(id, refused = true)
    }

    private fun video(yt: StreamFakeYouTube, id: String) = yt.streams.resolve(id, withVideo = true)

    private fun noWayLeft(yt: StreamFakeYouTube, id: String) {
        try {
            video(yt, id)
            fail("no way was left: ${yt.asked}")
        } catch (e: Exception) {
            assertTrue("ends with no way left: $e", generateSequence(e as Throwable) { it.cause }.any { it is VideoNoWayLeftException })
        }
    }

    private fun count(yt: StreamFakeYouTube, client: String) = yt.asked.count { it.startsWith("$client ") }

    @Test fun signedInTheRefusedClientIsLeftAndTheNextOneAsked() {
        // #558's network: the visionOS app gets a bot check; the account's clients answer.
        val yt = fake(true, "VISIONOS" to StreamFakeYouTube.BOT)
        val first = video(yt, "vid558")
        assertEquals("TV_SAMSUNG", client(first))
        assertEquals("the account's first client: ${yt.asked}", 1, count(yt, "TV_SAMSUNG"))
        refuse(yt, "vid558", first, 403)
        // A refusal's IPv4-only step, as before: that client once more, over IPv4 only.
        val step = video(yt, "vid558")
        assertTrue("the IPv4-only step", ipv4(step))
        assertEquals(2, count(yt, "TV_SAMSUNG"))
        refuse(yt, "vid558", step, 403)
        val next = video(yt, "vid558")
        assertNotEquals("another client than the refused one: ${yt.asked}", "TV_SAMSUNG", client(next))
        assertEquals("WEB_EMBEDDED", client(next))
        assertEquals("the refused client isn't asked again: ${yt.asked}", 2, count(yt, "TV_SAMSUNG"))
        refuse(yt, "vid558", next, 403)
        val third = video(yt, "vid558")
        assertEquals("then the next one", "TV_OLD", client(third))
        assertEquals(1, count(yt, "TV_OLD"))
        assertEquals("each refused way asked once (TV_SAMSUNG twice: its IPv4 step): ${yt.asked}", 1, count(yt, "WEB_EMBEDDED"))
    }

    @Test fun a410CountsAsARefusalAndTakesNoIpv4Step() {
        val yt = fake(true, "VISIONOS" to StreamFakeYouTube.BOT)
        val first = video(yt, "vid410")
        refuse(yt, "vid410", first, 410)
        val next = video(yt, "vid410")
        assertFalse("no IPv4-only step for a 410, as for a song", ipv4(next))
        assertEquals("the next client at once: ${yt.asked}", "WEB_EMBEDDED", client(next))
        assertEquals(1, count(yt, "TV_SAMSUNG"))
    }

    @Test fun theDoubleReportIsOneRefusalAndNeverMakesItAccountOnly() {
        // Signed in, the visionOS app answers: the video comes that way first.
        val yt = fake(true)
        val first = video(yt, "vidTwice")
        assertEquals("VISIONOS", client(first))
        refuse(yt, "vidTwice", first, 403)
        // The second and third reports of the same refusal changed nothing: one IPv4-only step, nothing more.
        val step = video(yt, "vidTwice")
        assertTrue(ipv4(step))
        assertEquals("VISIONOS", client(step))
        refuse(yt, "vidTwice", step, 403)
        // Not "only the account plays it" (on main, the second report put it there): NewPipe (nothing here), then the
        // account's first client, never the visionOS app again.
        val next = video(yt, "vidTwice")
        assertEquals("the account: ${yt.asked}", "TV_SAMSUNG", client(next))
        assertEquals("the visionOS app asked twice in all (its IPv4 step): ${yt.asked}", 2, count(yt, "VISIONOS"))
        refuse(yt, "vidTwice", next, 403)
        // The network said IPv4 doesn't help: no more IPv4-only steps; the next client at once.
        val after = video(yt, "vidTwice")
        assertFalse(ipv4(after))
        assertEquals("WEB_EMBEDDED", client(after))
        assertEquals(1, count(yt, "TV_SAMSUNG"))
        assertEquals(2, count(yt, "VISIONOS"))
    }

    @Test fun signedOutEachWayOnceThenAnEndNeverAnIpv4Loop() {
        // Signed out: the visionOS app, its IPv4-only step, NewPipe (nothing here), #531's TV app signed out, then the end.
        val yt = fake(false)
        val first = video(yt, "vidOut")
        assertEquals("VISIONOS", client(first))
        refuse(yt, "vidOut", first, 403)
        val step = video(yt, "vidOut")
        assertTrue(ipv4(step))
        refuse(yt, "vidOut", step, 403)
        val tv = video(yt, "vidOut")
        assertEquals("#531's TV app, signed out: ${yt.asked}", "TV_SAMSUNG", client(tv))
        val started = System.nanoTime()
        refuse(yt, "vidOut", tv, 403)
        // Its 403 used to start the IPv4-only step over and over (that step can't ask the TV app signed out).
        noWayLeft(yt, "vidOut")
        assertEquals("the TV app asked once: ${yt.asked}", 1, count(yt, "TV_SAMSUNG"))
        assertEquals("no other signed-out client: ${yt.asked}", 0, count(yt, "WEB_EMBEDDED"))
        assertEquals(2, count(yt, "VISIONOS"))
        assertTrue("at once", (System.nanoTime() - started) / 1_000_000 < 5_000)
        // And once more: still the end, with nothing asked again.
        val before = yt.asked.size
        noWayLeft(yt, "vidOut")
        assertEquals(before, yt.asked.size)
    }

    @Test fun signedInEveryWayRefusedEndsAtOnceAndSongsPlayOn() {
        val yt = fake(true, "VISIONOS" to StreamFakeYouTube.BOT)
        val seen = mutableListOf<String?>()
        var r: ResolvedStream? = video(yt, "vidAll")
        var rounds = 0
        while (r != null && rounds++ < 20) {
            seen += client(r) + if (ipv4(r)) " v4" else ""
            refuse(yt, "vidAll", r, 403)
            r = try { video(yt, "vidAll") } catch (e: Exception) {
                assertTrue("ends with no way left: $e", generateSequence(e as Throwable) { it.cause }.any { it is VideoNoWayLeftException })
                null
            }
        }
        // TV_SAMSUNG, its IPv4 step, then each other client once; TV (SABR-only in life) and WEB_REMIX answer here too.
        assertEquals("each way once, then the end: $seen ${yt.asked}", 6, seen.size)
        for (c in listOf("WEB_EMBEDDED", "TV_OLD", "TV", "WEB_REMIX")) assertEquals("$c: ${yt.asked}", 1, count(yt, c))
        val before = yt.asked.size
        noWayLeft(yt, "vidAll")
        // The account's clients that weren't refused (here none) would be asked again; none of the refused ones is.
        assertEquals("nothing refused is asked again: ${yt.asked}", before, yt.asked.size)
        // A song plays as ever: the account's first client.
        assertEquals("TV_SAMSUNG", Uri.parse(yt.streams.resolve("songA").audioUrl).getQueryParameter("c"))
    }

    @Test fun clientsThatHaveNothingArePassedAndTheEndComesWhenNoneHas() {
        // The account's other clients have nothing for this video (as in #558's log for songs): after TV_SAMSUNG's
        // refusal there's no link anywhere, so the video ends at once rather than looping on TV_SAMSUNG.
        val yt = fake(
            true, "VISIONOS" to StreamFakeYouTube.BOT, "WEB_EMBEDDED" to StreamFakeYouTube.UNAVAILABLE,
            "TV_OLD" to StreamFakeYouTube.UNPLAYABLE, "TV" to StreamFakeYouTube.UNPLAYABLE, "WEB_REMIX" to StreamFakeYouTube.UNPLAYABLE,
        )
        val first = video(yt, "vidNone")
        refuse(yt, "vidNone", first, 403)
        val step = video(yt, "vidNone")
        refuse(yt, "vidNone", step, 403)
        noWayLeft(yt, "vidNone")
        assertEquals("TV_SAMSUNG once and its IPv4 step: ${yt.asked}", 2, count(yt, "TV_SAMSUNG"))
    }

    @Test fun refusalsAreForgottenOnAnotherNetwork() {
        val yt = fake(true, "VISIONOS" to StreamFakeYouTube.BOT)
        val first = video(yt, "vidNet")
        refuse(yt, "vidNet", first, 410)
        assertEquals("WEB_EMBEDDED", client(video(yt, "vidNet")))
        yt.streams.invalidate("vidNet")
        yt.streams.anotherNetwork()
        assertEquals("asked afresh: the usual first client", "TV_SAMSUNG", client(video(yt, "vidNet")))
    }

    @Test fun aSongsRefusalIsNotAMusicVideos() {
        // A song's id never asked for as a music video: its refusal goes the song's way (main's), not the video's.
        val yt = fake(true, "VISIONOS" to StreamFakeYouTube.BOT)
        val r = yt.streams.resolve("songOnly")
        yt.streams.fetched(r.audioUrl.toHttpUrl(), 410, null)
        yt.streams.invalidate("songOnly", refused = false)
        yt.streams.invalidate("songOnly", refused = false)
        assertEquals("a song asks its usual way again", "TV_SAMSUNG", Uri.parse(yt.streams.resolve("songOnly").audioUrl).getQueryParameter("c"))
        assertEquals(2, count(yt, "TV_SAMSUNG"))
    }

    // ------------------------------------------------------------------ the refusals' memory

    @Test fun theMemoryHasATimeLimitAnAccountAndOnlyMusicVideos() {
        var now = 1_000L
        val v = VideoRefusals { now }
        assertFalse("a song's refusal isn't kept", v.note("song", "account:TV_SAMSUNG", "acc", null))
        assertTrue(v.ways("song", "acc").isEmpty())
        v.asVideo("vid")
        val lookup = Any()
        assertTrue(v.note("vid", "account:TV_SAMSUNG", "acc", lookup))
        assertTrue(v.note("vid", "visionOS", "acc", lookup))
        assertEquals(setOf("account:TV_SAMSUNG", "visionOS"), v.ways("vid", "acc"))
        assertTrue(v.refusedFrom("vid", lookup))
        assertFalse(v.refusedFrom("vid", Any()))
        assertTrue("another sign-in asks afresh", v.ways("vid", "other").isEmpty())
        now += VideoRefusals.FOR_MS + 1
        assertTrue("forgotten after its time", v.ways("vid", "acc").isEmpty())
        v.note("vid", "NewPipe", "acc", null)
        assertEquals(setOf("NewPipe"), v.ways("vid", "acc"))
        v.clear()
        assertTrue(v.ways("vid", "acc").isEmpty())
        // At most VIDEOS ids are known as music videos; the oldest goes first.
        repeat(VideoRefusals.VIDEOS) { v.asVideo("v$it") }
        assertFalse(v.isVideo("vid"))
        assertTrue(v.isVideo("v${VideoRefusals.VIDEOS - 1}"))
    }

    // ------------------------------------------------------------------ the player: the end is at once

    @Test fun thePlayerGoesBackToTheSongAtOnceWhenNoWayIsLeft() {
        assertNull("no way left: back to the song, no retry", videoRetry(null, false, network = true, lastRetryAt = null, now = 0, noWayLeft = true))
        assertNotNull("a refusal still gets its retry", videoRetry(403, false, false, null, 0))
        assertNotNull("as does a network failure", videoRetry(null, false, network = true, lastRetryAt = null, now = 0))
        val ended = SongStreamException("vid", "Couldn't load this track", VideoNoWayLeftException("vid", "Couldn't load this track"))
        fun info(asked: String, e: java.io.IOException) = LoadErrorHandlingPolicy.LoadErrorInfo(
            LoadEventInfo(1, DataSpec(Uri.parse(asked)), Uri.parse(asked), emptyMap(), 0, 0, 0), MediaLoadData(C.DATA_TYPE_MEDIA), e, 1,
        )
        val picture = NoteVideoLegFailures(picture = true, DefaultLoadErrorHandlingPolicy()) { 5_000 }
        assertEquals("the picture's loader doesn't retry it", C.TIME_UNSET, picture.getRetryDelayMsFor(info("prism://video/vid", ended)))
        val sound = NoteVideoLegFailures(picture = false, DefaultLoadErrorHandlingPolicy()) { 5_000 }
        assertEquals("nor the sound's", C.TIME_UNSET, sound.getRetryDelayMsFor(info("prism://audio/vid?leg=video", ended)))
        val other = SongStreamException("song", "Couldn't load this track")
        assertNotEquals("any other failure is retried as before", C.TIME_UNSET, sound.getRetryDelayMsFor(info("prism://audio/vid?leg=video", other)))
        assertNotEquals("a song alone, as before", C.TIME_UNSET, sound.getRetryDelayMsFor(info("prism://audio/song", other)))
    }
}
