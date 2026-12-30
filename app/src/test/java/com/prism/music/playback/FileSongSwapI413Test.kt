package com.prism.music.playback

import android.net.Uri
import android.os.Looper
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import com.prism.music.data.db.SongPlays
import com.prism.music.data.local.LocalLossless
import com.prism.music.data.model.Song
import com.prism.music.ui.screens.toSong
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import java.io.File

/**
 * I413 (#831): a song tapped in Replay's top songs, played from its FLAC on the phone, gave way to the list's first song,
 * stopped, a second in. Replay's songs come without their album's id, so it's looked up as they start and the item swapped
 * for one that has it. From a file that was a real replacement (its address isn't the item's own), and with Repeat one on
 * the player found nothing after the item taken out.
 */
@RunWith(RobolectricTestRunner::class)
class FileSongSwapI413Test {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var service: ServiceController<PlaybackService>
    private val player get() = service.get().player

    private val top = (0 until 5).map { SongPlays("top$it", 9, 90_000, "Top $it", "Artist", null, "An album", 0, null).toSong() }

    private fun waitFor(what: String, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 15_000
        while (!ok()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < until)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun files(vararg of: Pair<Song, Uri>) {
        c.localLossless.use(of.map { (s, uri) -> LocalLossless.Track(uri, s.title, "Artist", 0, "audio/flac", 1_000) })
    }

    @Before fun setUp() {
        runBlocking { c.settings.editNow { it.clear() } }
        c.settings.setLossless(true)
        c.settings.setLosslessLocal(true)
        runBlocking { withTimeout(10_000) { c.settings.flow.first { com.prism.music.data.local.OwnFiles.kinds(it).lossless } } }
        files(top[2] to Uri.fromFile(File("src/test/resources/alac/tone.flac").absoluteFile))
        service = Robolectric.buildService(PlaybackService::class.java).create()
    }

    @After fun tearDown() {
        runCatching { service.destroy() }
        PlaybackServices.running = null
        files()
        runBlocking { c.settings.editNow { it.clear() } }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** The third top song plays from its file; its item is then made again ([PlaybackService.refreshCovers], as the album's lookup does). */
    private fun tapTheThirdAndSwap(repeat: Int): List<Int> {
        assertTrue("its album is looked up", AlbumFill.wanted(top[2]))
        player.repeatMode = repeat
        player.setMediaItems(top.map { it.toMediaItem() }, 2, 0)
        player.prepare()
        player.play()
        waitFor("the file to play") { player.playbackState == Player.STATE_READY }
        val jumps = ArrayList<Int>()
        player.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) { jumps += reason }
        })
        service.get().refreshCovers { it.id == top[2].id }
        val until = System.currentTimeMillis() + 500
        waitFor("a moment") { System.currentTimeMillis() > until }
        return jumps
    }

    private fun assertPlaysOn(jumps: List<Int>) {
        assertEquals("still the song tapped", top[2].id, player.currentMediaItem?.mediaId)
        assertEquals(2, player.currentMediaItemIndex)
        assertEquals("not started again", emptyList<Int>(), jumps)
        assertEquals(Player.STATE_READY, player.playbackState)
        assertNull(player.playerError)
        assertEquals(top.map { it.id }, (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId })
    }

    @Test fun theSongPlaysOnFromItsFile() = assertPlaysOn(tapTheThirdAndSwap(Player.REPEAT_MODE_OFF))

    @Test fun withRepeatOneTheSongPlaysOnFromItsFile() = assertPlaysOn(tapTheThirdAndSwap(Player.REPEAT_MODE_ONE))

    /** A swap that does change what's loaded (a playing video for its song) stays in its place with Repeat one on too. */
    @Test fun withRepeatOneAnItemReallyReplacedKeepsItsPlace() {
        player.repeatMode = Player.REPEAT_MODE_ONE
        player.setMediaItems(top.map { it.toMediaItem() }, 2, 0)
        player.replaceKeepingOrder(2, Song("another", "Another form of it").toMediaItem())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("another", player.currentMediaItem?.mediaId)
        assertEquals(2, player.currentMediaItemIndex)
        assertEquals(Player.REPEAT_MODE_ONE, player.repeatMode)
    }
}
