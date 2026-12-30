package com.prism.music

import android.content.Intent
import android.os.Looper
import android.service.quicksettings.Tile
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.playback.PlayTileService
import com.prism.music.playback.SavedQueue
import com.prism.music.playback.toMediaItem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * I412 (#868): tapping the Quick Settings tile after hours idle (empty player) resumes the saved queue instead of
 * opening PrismActivity, and opens the app only when there is no saved queue.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayTileServiceTest {
    class TestPlayTileService : PlayTileService() {
        var launched: Intent? = null
        override fun launchApp(intent: Intent) { launched = intent }
    }

    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer
    private val queueFile get() = File(app.filesDir, "queue.json")
    private val placeFile get() = File(app.filesDir, "queue-place.json")

    @Before fun setUp() {
        queueFile.delete()
        placeFile.delete()
        player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
    }

    @After fun tearDown() {
        c.player.testPlayer = null
        player.release()
        queueFile.delete()
        placeFile.delete()
    }

    @Test fun emptyPlayerWithSavedQueueResumesInsteadOfOpeningApp() {
        val songs = listOf(
            Song("tile_s1", "First Track", listOf(ArtistRef("Artist A")), durationSec = 180),
            Song("tile_s2", "Second Track", listOf(ArtistRef("Artist B")), durationSec = 210),
        )
        queueFile.writeText(InnerTube.json.encodeToString(SavedQueue.serializer(), SavedQueue(songs, index = 1, positionMs = 45_000L, title = "Evening Mix")))

        val service = Robolectric.buildService(TestPlayTileService::class.java).create().get()
        service.onClick()

        assertNull("tile must not open PrismActivity when a saved queue exists", service.launched)
        assertEquals("saved queue is loaded into the empty player", 2, player.mediaItemCount)
        assertEquals("resumes at the saved track index", 1, player.currentMediaItemIndex)
        assertTrue("starts playback", player.playWhenReady)
    }

    @Test fun emptyPlayerWithNothingSavedOpensApp() {
        val service = Robolectric.buildService(TestPlayTileService::class.java).create().get()
        service.onClick()

        val started = service.launched
        assertNotNull("tile opens PrismActivity when nothing is saved", started)
        assertEquals(PrismActivity::class.java.name, started!!.component?.className)
        assertEquals(0, player.mediaItemCount)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The tile with two songs lined up and its panel open. */
    @androidx.annotation.OptIn(UnstableApi::class)
    private fun opened(): TestPlayTileService {
        player.setMediaItems(listOf(Song("tile_s1", "First Track"), Song("tile_s2", "Second Track")).map { it.toMediaItem() })
        c.player.refreshForTest()
        return Robolectric.buildService(TestPlayTileService::class.java).create().get().also { it.onStartListening(); idle() }
    }

    /** Android asks the tile only when the panel opens: another song while it's open left the old name there. */
    @Test fun anOpenTileFollowsThePlayer() {
        val service = opened()
        assertEquals("First Track", service.qsTile.subtitle)
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)
        player.seekToNextMediaItem()
        c.player.refreshForTest()
        idle()
        assertEquals("Second Track", service.qsTile.subtitle)
        service.onStopListening()
        player.seekTo(0, 0)
        c.player.refreshForTest()
        idle()
        assertEquals("closed, it's left alone", "Second Track", service.qsTile.subtitle)
    }

    @Test @Config(qualifiers = "de") fun talkBackHearsTheTileInTheAppsLanguage() {
        assertEquals("Abspielen First Track", opened().qsTile.contentDescription)
    }
}
