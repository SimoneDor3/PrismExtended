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
import com.prism.music.data.stream.SongStreamException
import com.prism.music.data.stream.StreamException
import com.prism.music.playback.NoteVideoLegFailures
import com.prism.music.playback.wontPlayHere
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * I419 (1.9.1): songs YouTube doesn't play in the listener's country, signed in. Every client refused them, one (the
 * embedded player) with ERROR instead of UNPLAYABLE, so the refusal wasn't remembered: the player asked all of them four
 * times over, about half a minute of loading, before it moved on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class RefusedSong419Test {
    private val accountClients = listOf("TV_SAMSUNG", "WEB_EMBEDDED", "TV_OLD", "TV", "WEB_REMIX")
    private var yt: StreamFakeYouTube? = null

    @After fun tearDown() { yt?.close() }

    private fun youTube(vararg other: Pair<String, String>) = StreamFakeYouTube(
        ApplicationProvider.getApplicationContext<Context>(), account = true,
        status = (accountClients.associateWith { StreamFakeYouTube.UNPLAYABLE } + ("VISIONOS" to StreamFakeYouTube.UNAVAILABLE) + other).toMutableMap(),
    ).also { yt = it }

    private fun refusal(yt: StreamFakeYouTube, id: String): StreamException =
        runCatching { yt.streams.resolve(id) }.exceptionOrNull() as StreamException

    @Test fun aSongEveryClientRefusesIsAskedForOnce() {
        val yt = youTube("WEB_EMBEDDED" to StreamFakeYouTube.UNAVAILABLE)
        val first = refusal(yt, "gone0000000")
        val asked = yt.asked.size
        assertTrue("each client was asked: ${yt.asked}", accountClients.all { c -> yt.asked.any { it.startsWith("$c ") } })
        assertTrue(first.refused)
        val again = refusal(yt, "gone0000000")
        assertTrue(again.refused)
        assertEquals("the same words", first.message, again.message)
        assertEquals("nobody is asked again: ${yt.asked}", asked, yt.asked.size)
        // Asked for afresh (another network): YouTube plays it there.
        yt.streams.anotherNetwork()
        yt.status["TV_SAMSUNG"] = "OK"
        assertTrue(yt.streams.resolve("gone0000000").audioUrl.contains("c=TV_SAMSUNG"))
    }

    @Test fun anAnswerThatMayChangeIsAskedAgain() {
        // One client asks for a sign-in check: that can pass.
        val yt = youTube("TV" to StreamFakeYouTube.BOT)
        assertFalse(refusal(yt, "maybe000000").refused)
        val asked = yt.asked.size
        refusal(yt, "maybe000000")
        assertTrue(yt.asked.size > asked)
    }

    /** Premium's ask was refused by all, then a later ask of the same lookup failed on its way: the later one counts. */
    @Test fun aLaterAnswerOfTheSameLookupDecides() {
        val yt = youTube()
        kotlinx.coroutines.runBlocking {
            yt.settings.setPremiumStream(true)
            kotlinx.coroutines.withTimeout(10_000) { yt.settings.flow.first { it.premiumStream } }
        }
        val tv = java.util.concurrent.atomic.AtomicInteger()
        yt.answerAs = { client, _ -> if (client == "TV" && tv.incrementAndGet() == 2) StreamFakeYouTube.BOT else null }
        val refused = refusal(yt, "later000000").refused
        assertEquals("Premium's ask, then the usual one: ${yt.asked}", 2, tv.get())
        assertFalse("${yt.asked}", refused)
    }

    @Test fun onlyErrorsAreNotARefusal() {
        val yt = youTube(*accountClients.map { it to StreamFakeYouTube.UNAVAILABLE }.toTypedArray())
        assertFalse(refusal(yt, "error000000").refused)
    }

    @Test fun thePlayerHearsOfARefusalAtOnce() {
        fun delay(e: java.io.IOException) = NoteVideoLegFailures(picture = false, DefaultLoadErrorHandlingPolicy()) { 5_000 }.getRetryDelayMsFor(
            LoadErrorHandlingPolicy.LoadErrorInfo(
                LoadEventInfo(1, DataSpec(Uri.parse("prism://audio/song")), Uri.parse("prism://audio/song"), emptyMap(), 0, 0, 0), MediaLoadData(C.DATA_TYPE_MEDIA), e, 1,
            ),
        )
        val refused = SongStreamException("song", "Video unavailable", StreamException("Video unavailable", refused = true))
        assertEquals(C.TIME_UNSET, delay(refused))
        assertNotEquals(C.TIME_UNSET, delay(SongStreamException("song", "timeout", StreamException("timeout"))))
        // Its music video's sound may still take its place (#93).
        assertTrue(wontPlayHere(refused))
    }
}
