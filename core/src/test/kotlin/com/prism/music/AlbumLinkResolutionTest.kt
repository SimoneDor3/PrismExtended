package com.prism.music

import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.prefs.AccountSettings
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fault 5: opening an album link (`playlist?list=OLAK5uy_…`) showed "Playlist" with no cover because
 * `browse("VLOLAK5uy_…")` has no playlist header. Both `album("OLAK5uy_…")` and `playlist("OLAK5uy_…")` must resolve
 * to the album's own name, cover and artist (`MPRE…`), without recursing when `album()` fetches `albumSongs()`.
 */
class AlbumLinkResolutionTest {
    private class Account : AccountSettings {
        override val cookie = ""
        override val authUser = 0
        override val visitorData = "v"
        override val dataSyncId = ""
        override val contentCountry = ""
        override val isLoggedIn = false
    }

    private fun ytm(sent: MutableList<String>, answer: (body: String) -> String): YouTubeMusic {
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val endpoint = req.url.encodedPath.substringAfter("/youtubei/v1/", "")
            val text = if (endpoint.isEmpty()) "<html></html>" else {
                val buf = okio.Buffer().also { req.body?.writeTo(it) }
                val body = buf.readUtf8()
                sent += body
                answer(body)
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fake")
                .body(text.toResponseBody("application/json".toMediaType())).build()
        }).build()
        return YouTubeMusic(InnerTube(http, { Account() }))
    }

    /** `browse("VLOLAK5uy_…")` with no header, only a shelf of tracks referencing the album's `MPREb_…` id. */
    private fun olakBrowseWithoutHeader(mpreId: String) = """{
        "contents":{"singleColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[
            {"musicPlaylistShelfRenderer":{"contents":[
                {"musicResponsiveListItemRenderer":{
                    "playlistItemData":{"videoId":"vid1"},
                    "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[{"url":"https://img/track1.jpg","width":226,"height":226}]}}},
                    "flexColumns":[
                        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Track One","navigationEndpoint":{"watchEndpoint":{"videoId":"vid1"}}}]}}},
                        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[
                            {"text":"The Band","navigationEndpoint":{"browseEndpoint":{"browseId":"UC123"}}},
                            {"text":" • "},
                            {"text":"Real Album Title","navigationEndpoint":{"browseEndpoint":{"browseId":"$mpreId"}}}
                        ]}}}
                    ]
                }}
            ]}}
        ]}}}}]}}
    }"""

    private fun mpreAlbumBrowse(playlistId: String) = """{
        "microformat":{"microformatDataRenderer":{"urlCanonical":"https://music.youtube.com/playlist?list=$playlistId"}},
        "contents":{"twoColumnBrowseResultsRenderer":{
            "tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[
                {"musicResponsiveHeaderRenderer":{
                    "title":{"runs":[{"text":"Real Album Title"}]},
                    "straplineTextOne":{"runs":[{"text":"The Band","navigationEndpoint":{"browseEndpoint":{"browseId":"UC123"}}}]},
                    "subtitle":{"runs":[{"text":"Album"},{"text":" • "},{"text":"2024"}]},
                    "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[{"url":"https://img/album-cover.jpg","width":544,"height":544}]}}}
                }}
            ]}}}}],
            "secondaryContents":{"sectionListRenderer":{"contents":[
                {"musicShelfRenderer":{"contents":[
                    {"musicResponsiveListItemRenderer":{
                        "playlistItemData":{"videoId":"vid1"},
                        "flexColumns":[
                            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Track One","navigationEndpoint":{"watchEndpoint":{"videoId":"vid1"}}}]}}}
                        ]
                    }}
                ]}}
            ]}}
        }}
    }"""

    @Test fun albumResolvesOlakPlaylistIdToRealAlbumMetadata() = runBlocking {
        val sent = mutableListOf<String>()
        val yt = ytm(sent) { body ->
            when {
                "\"browseId\":\"VLOLAK5uy_abc\"" in body -> olakBrowseWithoutHeader("MPREb_real1")
                "\"browseId\":\"MPREb_real1\"" in body -> mpreAlbumBrowse("OLAK5uy_abc")
                else -> error("unexpected request: $body")
            }
        }
        val page = yt.album("OLAK5uy_abc")
        assertEquals(CollectionKind.ALBUM, page.kind)
        assertEquals("Real Album Title", page.title)
        assertEquals("The Band", page.subtitle)
        assertEquals("https://img/album-cover.jpg", page.thumbnail)
        assertEquals("OLAK5uy_abc", page.playlistId)
        assertEquals(listOf("vid1"), page.songs.map { it.id })
        assertTrue(YouTubeMusic.isAlbumPlaylistId("OLAK5uy_abc"))
        assertTrue(YouTubeMusic.isAlbumPlaylistId("VLOLAK5uy_abc"))
    }

    @Test fun playlistResolvesHeaderlessOlakToAlbumWithoutRecursing() = runBlocking {
        val sent = mutableListOf<String>()
        val yt = ytm(sent) { body ->
            when {
                "\"browseId\":\"VLOLAK5uy_abc\"" in body -> olakBrowseWithoutHeader("MPREb_real1")
                "\"browseId\":\"MPREb_real1\"" in body -> mpreAlbumBrowse("OLAK5uy_abc")
                else -> error("unexpected request: $body")
            }
        }
        val page = yt.playlist("OLAK5uy_abc")
        assertEquals(CollectionKind.ALBUM, page.kind)
        assertEquals("Real Album Title", page.title)
        assertEquals("The Band", page.subtitle)
        assertEquals("https://img/album-cover.jpg", page.thumbnail)
        assertEquals(2, sent.size)
    }

    /** With no connection an album link fails, as a playlist's does: an empty "Album" hid what was saved on the phone. */
    @Test fun withNoConnectionAnAlbumLinkFailsInsteadOfComingBackEmpty() = runBlocking {
        for (read in listOf<suspend (YouTubeMusic) -> Any>({ it.album("OLAK5uy_abc") }, { it.playlist("OLAK5uy_abc") })) {
            val yt = ytm(mutableListOf()) { throw java.io.IOException("no connection") }
            assertTrue(runCatching { read(yt) }.isFailure)
        }
    }
}
