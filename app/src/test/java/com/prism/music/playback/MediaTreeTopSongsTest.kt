package com.prism.music.playback

import androidx.test.core.app.ApplicationProvider
import com.prism.music.AppContainer
import com.prism.music.PrismApp
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistPage
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 1.9.1 I262 (#872 point 1): Android Auto's full artist top-songs list must work regardless of the YouTube Music
 * shelf's language (e.g. Italian "Brani"), without picking an album or video shelf.
 */
@RunWith(RobolectricTestRunner::class)
class MediaTreeTopSongsTest {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()

    private fun youTubeAnswers(c: AppContainer, answer: (endpoint: String, body: String) -> String) {
        val cm = app.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
            .also { org.robolectric.Shadows.shadowOf(it).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) }
        org.robolectric.Shadows.shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        assertTrue("the test's phone is online", c.network.isOnline())
        val http = okhttp3.OkHttpClient.Builder().addInterceptor(okhttp3.Interceptor { chain ->
            val req = chain.request()
            val endpoint = req.url.encodedPath.substringAfter("/youtubei/v1/", "")
            val text = if (endpoint.isEmpty()) "<html></html>" else answer(endpoint, okio.Buffer().also { req.body?.writeTo(it) }.readUtf8())
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("fake")
                .body(text.toResponseBody("application/json".toMediaType())).build()
        }).build()
        c.innerTube.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(c.innerTube, http)
    }

    private fun songRow(id: String) = """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"$id"},
        "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song $id"}]}}},
        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Band"}]}}}]}}"""

    private fun videoCard(id: String) = """{"musicTwoRowItemRenderer":{
        "title":{"runs":[{"text":"Video $id"}]},
        "subtitle":{"runs":[{"text":"Band"}]},
        "navigationEndpoint":{"watchEndpoint":{"videoId":"$id",
            "watchEndpointMusicSupportedConfigs":{"watchEndpointMusicConfig":{"musicVideoType":"MUSIC_VIDEO_TYPE_OMV"}}}}}}"""

    private fun albumCard(id: String) = """{"musicTwoRowItemRenderer":{
        "title":{"runs":[{"text":"Album $id"}]},
        "subtitle":{"runs":[{"text":"Album • 2024"}]},
        "navigationEndpoint":{"browseEndpoint":{"browseId":"$id"}}}}"""

    @Test fun italianArtistPageListsWholeTopSongsPlaylistAndIgnoresVideoAndAlbumShelves() = runBlocking {
        val c = app.container
        val onPage = (1..15).map { "s$it" }
        val whole = (1..60).map { "s$it" }
        val videos = listOf("v1", "v2")
        youTubeAnswers(c) { _, body ->
            when {
                "VLPLtop_it" in body ->
                    """{"contents":{"x":{"musicPlaylistShelfRenderer":{"contents":[${whole.joinToString(",") { songRow(it) }}]}}}}"""
                "VLPLvideos_it" in body ->
                    """{"contents":{"x":{"musicPlaylistShelfRenderer":{"contents":[${(1..30).joinToString(",") { songRow("vid$it") }}]}}}}"""
                else ->
                    """{"header":{"musicImmersiveHeaderRenderer":{"title":{"runs":[{"text":"Band"}]}}},
                      "contents":{"sectionListRenderer":{"contents":[
                        {"musicCarouselShelfRenderer":{"header":{"musicCarouselShelfBasicHeaderRenderer":{
                          "title":{"runs":[{"text":"Album"}]},
                          "moreContentButton":{"buttonRenderer":{"navigationEndpoint":{"browseEndpoint":{"browseId":"VLPLalbums_it"}}}}}},
                          "contents":[${albumCard("MPREb_1")}]}},
                        {"musicCarouselShelfRenderer":{"header":{"musicCarouselShelfBasicHeaderRenderer":{
                          "title":{"runs":[{"text":"Video"}]},
                          "moreContentButton":{"buttonRenderer":{"navigationEndpoint":{"browseEndpoint":{"browseId":"VLPLvideos_it"}}}}}},
                          "contents":[${videos.joinToString(",") { videoCard(it) }}]}},
                        {"musicShelfRenderer":{"title":{"runs":[{"text":"Brani"}]},
                          "contents":[${onPage.joinToString(",") { songRow(it) }}],
                          "bottomEndpoint":{"browseEndpoint":{"browseId":"VLPLtop_it"}}}}
                      ]}}}"""
            }
        }
        val songs = MediaTree(c).children("ar:UCband_it")
            .filter { it.mediaMetadata.isPlayable == true && it.mediaMetadata.isBrowsable != true && !it.mediaId.contains(":") }
        assertEquals(whole + videos, songs.map { it.mediaId })
    }

    @Test fun topSongsBrowseIdPicksNonEnglishSongShelfAndSkipsAlbumsVideosAndNonVl() {
        val page = ArtistPage(
            id = "UCartist",
            name = "Band",
            thumbnail = null,
            description = null,
            subscribers = null,
            shelves = listOf(
                Shelf(title = "Empty", items = emptyList(), moreBrowseId = "VLempty"),
                Shelf(title = "Album", items = listOf(AlbumItem("al1", "LP", "Album • 2024", null)), moreBrowseId = "VLalbums"),
                Shelf(title = "Video", items = listOf(SongItem(Song("v1", "Clip", isVideo = true))), moreBrowseId = "VLvideos"),
                Shelf(title = "Brani", items = listOf(SongItem(Song("s1", "Track 1", isVideo = false))), moreBrowseId = "MPADnotvl"),
                Shelf(title = "Brani", items = listOf(SongItem(Song("s2", "Track 2", isVideo = false))), moreBrowseId = "VLPLtop_it"),
            ),
            radioPlaylistId = null,
            shufflePlaylistId = null,
        )
        assertEquals("VLPLtop_it", topSongsBrowseId(page))

        // In English, the list called songs, whatever other list of songs comes before it.
        val live = Shelf(title = "Live performances", items = listOf(SongItem(Song("s3", "Track 3", isVideo = false))), moreBrowseId = "VLlive")
        val songs = Shelf(title = "Top songs", items = listOf(SongItem(Song("s4", "Track 4", isVideo = false))), moreBrowseId = "VLtop_en")
        assertEquals("VLtop_en", topSongsBrowseId(page.copy(shelves = listOf(live, songs))))

        val withoutVl = page.copy(shelves = page.shelves.dropLast(1))
        assertNull(topSongsBrowseId(withoutVl))
    }
}
