package desktop.data

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AccountSettings
import desktop.ui.screens.PlaylistScreen
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * I408 (Reddit 1yomn67): Desktop playlists must follow InnerTube continuation pages rather than stopping at the first
 * 100 songs, and Play / Shuffle must receive the full playlist.
 */
class PlaylistContinuationTest {
    @get:Rule
    val rule = createComposeRule()

    private class FakeAccount(override val isLoggedIn: Boolean = true) : AccountSettings {
        override val cookie = if (isLoggedIn) "SAPISID=abc" else ""
        override val authUser = 0
        override val visitorData = "v"
        override val dataSyncId = ""
        override val contentCountry = ""
    }

    private fun songRenderer(id: String, title: String = "Song $id", setVideoId: String? = null): String {
        val playlistItemData = buildString {
            append("\"videoId\":\"$id\"")
            if (setVideoId != null) append(",\"playlistSetVideoId\":\"$setVideoId\"")
        }
        return """
            {"musicResponsiveListItemRenderer":{
                "playlistItemData":{$playlistItemData},
                "flexColumns":[
                    {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[
                        {"text":"$title","navigationEndpoint":{"watchEndpoint":{"videoId":"$id"}}}
                    ]}}},
                    {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[
                        {"text":"Artist"}
                    ]}}}
                ],
                "fixedColumns":[
                    {"musicResponsiveListItemFixedColumnRenderer":{"text":{"runs":[{"text":"3:00"}]}}}
                ],
                "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[
                    {"url":"https://i.ytimg.com/vi/$id/hqdefault.jpg","width":480,"height":360}
                ]}}}
            }}
        """.trimIndent()
    }

    private fun initialPlaylistResponse(
        title: String,
        songs: List<Pair<String, String?>>,
        continuation: String?,
        owned: Boolean = true,
    ): String {
        val header = if (owned) {
            """
                "musicEditablePlaylistDetailHeaderRenderer":{
                    "header":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"$title"}]}}}
                }
            """.trimIndent()
        } else {
            """
                "musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"$title"}]}}
            """.trimIndent()
        }
        val items = buildList {
            songs.forEach { (id, slot) -> add(songRenderer(id, setVideoId = slot)) }
            if (continuation != null) {
                add(
                    """
                        {"continuationItemRenderer":{"continuationEndpoint":{
                            "continuationCommand":{"token":"$continuation"}
                        }}}
                    """.trimIndent(),
                )
            }
        }.joinToString(",")
        return """
            {"contents":{"twoColumnBrowseResultsRenderer":{
                "tabs":[{"tabRenderer":{"content":{"sectionListRenderer":{"contents":[{$header}]}}}}],
                "secondaryContents":{"sectionListRenderer":{"contents":[
                    {"musicPlaylistShelfRenderer":{"contents":[$items]}}
                ]}}
            }}}
        """.trimIndent()
    }

    private fun continuationResponse(
        songs: List<Pair<String, String?>>,
        nextContinuation: String?,
    ): String {
        val items = buildList {
            songs.forEach { (id, slot) -> add(songRenderer(id, setVideoId = slot)) }
            if (nextContinuation != null) {
                add(
                    """
                        {"continuationItemRenderer":{"continuationEndpoint":{
                            "continuationCommand":{"token":"$nextContinuation"}
                        }}}
                    """.trimIndent(),
                )
            }
        }.joinToString(",")
        return """
            {"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[$items]}}]}
        """.trimIndent()
    }

    private fun fakeSource(
        requests: MutableList<String> = mutableListOf(),
        answer: (body: String) -> String,
    ): YouTubeMusicSource {
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val endpoint = req.url.encodedPath.substringAfter("/youtubei/v1/", "")
            val text = if (endpoint.isEmpty()) "<html></html>" else {
                val buf = okio.Buffer().also { req.body?.writeTo(it) }
                val body = buf.readUtf8()
                requests += body
                answer(body)
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fake")
                .body(text.toResponseBody("application/json".toMediaType())).build()
        }).build()
        return YouTubeMusicSource(YouTubeMusic(InnerTube(http, { FakeAccount() })))
    }

    @Test
    fun playlistFollowsThreePagesAndMergesSetVideoIds() = runBlocking {
        val page1 = (1..100).map { "s$it" to "slot$it" }
        val page2 = (101..200).map { "s$it" to "slot$it" }
        val page3 = (201..250).map { "s$it" to "slot$it" }
        val source = fakeSource { body ->
            when {
                "\"browseId\":\"VLPLlong\"" in body ->
                    initialPlaylistResponse("Big Playlist", page1, continuation = "tok_page_2")
                "\"continuation\":\"tok_page_2\"" in body ->
                    continuationResponse(page2, nextContinuation = "tok_page_3")
                "\"continuation\":\"tok_page_3\"" in body ->
                    continuationResponse(page3, nextContinuation = null)
                else -> error("unexpected request: $body")
            }
        }

        val result = source.playlist("PLlong")

        assertEquals("Big Playlist", result.title)
        assertEquals(250, result.songs.size)
        assertEquals((1..250).map { "s$it" }, result.songs.map { it.id })
        assertNull(result.continuation)
        assertEquals("slot1", result.setVideoIds["s1"])
        assertEquals("slot150", result.setVideoIds["s150"])
        assertEquals("slot250", result.setVideoIds["s250"])
    }

    @Test
    fun playlistStopsOnRepeatedContinuationToken() = runBlocking {
        val requests = mutableListOf<String>()
        val source = fakeSource(requests) { body ->
            when {
                "\"browseId\":\"VLPLloop\"" in body ->
                    initialPlaylistResponse("Looping List", listOf("s1" to null, "s2" to null), continuation = "tok_repeat")
                "\"continuation\":\"tok_repeat\"" in body ->
                    continuationResponse(listOf("s3" to null, "s4" to null), nextContinuation = "tok_repeat")
                else -> error("unexpected request: $body")
            }
        }

        val result = source.playlist("PLloop")

        assertEquals(listOf("s1", "s2", "s3", "s4"), result.songs.map { it.id })
        assertNull(result.continuation)
        // Initial browse + 1 continuation call; the repeated token must not be requested again.
        assertEquals(2, requests.size)
    }

    @Test
    fun playlistRespectsSafetyCap() = runBlocking {
        var pageNum = 0
        val source = fakeSource { body ->
            if ("\"browseId\":\"VLPLhuge\"" in body) {
                pageNum = 1
                initialPlaylistResponse(
                    "Endless List",
                    (1..100).map { "p1_$it" to null },
                    continuation = "tok_2",
                )
            } else {
                pageNum++
                continuationResponse(
                    (1..100).map { "p${pageNum}_$it" to null },
                    nextContinuation = "tok_${pageNum + 1}",
                )
            }
        }

        val result = source.playlist("PLhuge")

        assertTrue("Expected more than first page, got ${result.songs.size}", result.songs.size > 100)
        assertTrue("Expected playlist to stop at safety cap, got ${result.songs.size}", result.songs.size <= 5_000)
        assertNull(result.continuation)
    }

    @Test
    fun playlistScreenPlayAndShuffleReceiveAllPages() {
        val page1 = (1..4).map { "s$it" to null }
        val page2 = (5..8).map { "s$it" to null }
        val page3 = (9..11).map { "s$it" to null }
        val source = fakeSource { body ->
            when {
                "\"browseId\":\"VLPLui\"" in body ->
                    initialPlaylistResponse("Three Page Mix", page1, continuation = "tok2", owned = false)
                "\"continuation\":\"tok2\"" in body ->
                    continuationResponse(page2, nextContinuation = "tok3")
                "\"continuation\":\"tok3\"" in body ->
                    continuationResponse(page3, nextContinuation = null)
                else -> error("unexpected request: $body")
            }
        }

        var played: List<Song>? = null
        var playedIndex: Int? = null
        var shuffled: List<Song>? = null

        rule.setContent {
            PrismDesktopTheme {
                PlaylistScreen(
                    playlistId = "PLui",
                    initialTitle = "Three Page Mix",
                    musicSource = source,
                    onPlaySongs = { songs, idx ->
                        played = songs
                        playedIndex = idx
                    },
                    onShuffleSongs = { songs ->
                        shuffled = songs
                    },
                    onNavigate = {},
                )
            }
        }

        rule.waitForIdle()
        rule.onNodeWithTag("playlist_play").performClick()
        rule.waitForIdle()
        assertEquals((1..11).map { "s$it" }, played?.map { it.id })
        assertEquals(0, playedIndex)

        rule.onNodeWithTag("playlist_shuffle").performClick()
        rule.waitForIdle()
        assertEquals((1..11).map { "s$it" }, shuffled?.map { it.id })
    }

    @Test
    fun playlistKeepsFirstSetVideoIdWhenDuplicateSongAppearsOnLaterPage() = runBlocking {
        val page1 = listOf("s1" to "slot_first", "s2" to "slot_2")
        val page2 = listOf("s1" to "slot_duplicate", "s3" to "slot_3")
        val source = fakeSource { body ->
            when {
                "\"browseId\":\"VLPLdup\"" in body ->
                    initialPlaylistResponse("Dup Mix", page1, continuation = "tok_dup", owned = true)
                "\"continuation\":\"tok_dup\"" in body ->
                    continuationResponse(page2, nextContinuation = null)
                else -> error("unexpected request: $body")
            }
        }

        val result = source.playlist("PLdup")

        assertEquals(listOf("s1", "s2", "s3"), result.songs.map { it.id })
        assertEquals("slot_first", result.setVideoIds["s1"])
        assertEquals("slot_2", result.setVideoIds["s2"])
        assertEquals("slot_3", result.setVideoIds["s3"])
    }
}
