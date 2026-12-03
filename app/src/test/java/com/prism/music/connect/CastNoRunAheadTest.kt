package com.prism.music.connect

import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * 1.8.8.5 check (I84): casting to the bedroom TV, the phone once looked up and fetched the start of 24 songs in 10 s.
 * Turning the phone player's audio track off while casting (7ae203b9) left it with nothing to play, so Media3 counted
 * every song as loaded the moment it was prepared and ran ahead through the queue (up to 100 songs) after every seek.
 * Until a gate on what may prepare is in (next week), the phone's player is only muted while casting, as in 1.8.8: it
 * keeps its audio track, so it loads the song on now and the next one, no more. Fails on the code with the switch.
 */
@RunWith(RobolectricTestRunner::class)
class CastNoRunAheadTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer
    private lateinit var fake: FakeRenderer

    private val hooks = object : Cast.Hooks {
        override fun beforeCasting() = Unit
        override fun afterCasting() = Unit
        override fun remoteChanged() = Unit
    }

    private fun audioOff(p: Player) = C.TRACK_TYPE_AUDIO in p.trackSelectionParameters.disabledTrackTypes

    private fun waitFor(what: String, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 15_000
        while (!ok()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < until)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    @Before fun setUp() {
        player = ExoPlayer.Builder(app).build()
        fake = FakeRenderer()
        c.cast.attach(player, hooks)
    }

    @After fun tearDown() {
        c.cast.disconnect(keepPlaying = true)
        c.cast.detach(player)
        player.release()
        fake.close()
    }

    @Test fun whileCastingThePhonesPlayerKeepsItsAudioTrackAndIsMuted() {
        val r = Describe.fetch(c.http, fake.location)!!
        c.cast.connect(r)
        waitFor("casting") { c.cast.state.value is CastState.Casting }

        assertFalse("the phone's audio track was turned off: its player runs ahead through the queue", audioOff(player))
        assertEquals(0f, player.volume)

        c.cast.disconnect(keepPlaying = true)
        assertEquals(CastState.Idle, c.cast.state.value)
        assertFalse(audioOff(player))
        assertEquals(1f, player.volume)
    }
}
