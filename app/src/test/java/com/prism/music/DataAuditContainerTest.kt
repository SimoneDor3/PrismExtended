package com.prism.music

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.prism.music.data.RewindCalendar
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.toEntity
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities

/** 1.9.1 review of the data layer: what needs the app's container, with YouTube Music answered by the test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DataAuditContainerTest {
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c get() = made.value

    @After fun close() = made.closeAfterTest()

    private fun answerWith(ytm: YouTubeMusic) =
        AppContainer::class.java.getDeclaredField("ytm").apply { isAccessible = true }.set(c, ytm)

    @Test fun lastYearIsntFrozenOffline() = runBlocking {
        val last = RewindCalendar.yearOf(System.currentTimeMillis()) - 1
        val song = Song("a", "Alpha")
        c.db.songs().upsertAll(listOf(song.toEntity()))
        c.db.plays().insert(PlayEventEntity(songId = "a", timestamp = RewindCalendar.bounds(last).first + 86_400_000, playedMs = 60_000))
        c.network.setOfflineMode(true)
        try {
            c.rewind.freezeLastYear()
            assertNull("without its photos and lyric line it would stay that way", c.rewind.store.load(last))
        } finally {
            c.network.setOfflineMode(false)
        }
    }

    @Test fun anArtistPhotoThatDidntComeIsAskedForAgain() {
        val yt = FakeYouTube { _, _ -> 200 to "{}" }
        answerWith(yt.ytm)
        val until = System.currentTimeMillis() + 10_000
        while (yt.sentTo("browse").size < 2 && System.currentTimeMillis() < until) {
            c.library.loadArtistThumbs(listOf("UCmiss"))
            Thread.sleep(50)
        }
        assertTrue("${yt.sentTo("browse").size}", yt.sentTo("browse").size >= 2)
    }

    @Test fun aDeletedUploadStaysGoneFromAnOlderListing() = runBlocking {
        val row = """{"contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[{"musicShelfRenderer":{"contents":[
            {"musicResponsiveListItemRenderer":{
              "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Test upload"}]}}}],
              "menu":{"menuRenderer":{"items":[
                {"menuServiceItemRenderer":{"serviceEndpoint":{"queueAddEndpoint":{"queueTarget":{"videoId":"upVid123"}}}}},
                {"menuNavigationItemRenderer":{"navigationEndpoint":{"confirmDialogEndpoint":{"content":{"confirmDialogRenderer":{
                  "confirmButton":{"buttonRenderer":{"command":{"musicDeletePrivatelyOwnedEntityCommand":{"entityId":"t_po_ENTITY42"}}}}}}}}}}
              ]}}
            }}]}}]}}}}]}}}"""
        // The listing keeps giving the row after the delete, as one begun before it does.
        val yt = FakeYouTube { endpoint, _ -> 200 to if (endpoint == "browse") row else "{}" }
        answerWith(yt.ytm)
        val cm = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        assertTrue("the test's phone is online", c.network.isOnline())
        c.settings.saveAccount("SAPISID=abc; __Secure-3PAPISID=abc", "visitor", "")
        val until = System.currentTimeMillis() + 10_000
        while (!c.settings.current.isLoggedIn && System.currentTimeMillis() < until) Thread.sleep(10)
        c.uploads.load()
        assertEquals(listOf("upVid123"), c.uploads.lists.value.songs.map { it.id })
        c.uploads.delete(Song("upVid123", "Test upload")).getOrThrow()
        c.uploads.load(force = true)
        assertEquals(emptyList<String>(), c.uploads.lists.value.songs.map { it.id })
    }
}
