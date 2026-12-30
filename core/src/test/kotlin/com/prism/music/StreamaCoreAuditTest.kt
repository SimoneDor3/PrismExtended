package com.prism.music

import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.InnerTubeException
import com.prism.music.data.innertube.Parser
import com.prism.music.data.innertube.SearchRank
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.lyrics.Lrc
import com.prism.music.data.lyrics.roman.Hangul
import com.prism.music.data.prefs.AccountSettings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** The 1.9.1 audit's findings in core. A fake HTTP layer: no network. */
class StreamaCoreAuditTest {
    private class Account(override val cookie: String = "SAPISID=a", override val dataSyncId: String = "", override val visitorData: String = "VISITOR") : AccountSettings {
        override val authUser = 0
        override val contentCountry = ""
        override val isLoggedIn = cookie.isNotEmpty()
    }

    private class Call(val endpoint: String, val visitor: String?, val body: JsonObject)

    /** [answer] gives each API request's code and JSON; [page] the web app's page, or throws. */
    private class Fake(val page: () -> String = { "<html></html>" }, val answer: (Call) -> Pair<Int, String>) {
        val calls = mutableListOf<Call>()
        var pages = 0
        val http: OkHttpClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req: Request = chain.request()
            val endpoint = req.url.encodedPath.substringAfter("/youtubei/v1/", "")
            val (code, text) = if (endpoint.isEmpty()) { pages++; 200 to page() } else {
                val buf = okio.Buffer().also { req.body?.writeTo(it) }
                val call = Call(endpoint, req.header("X-Goog-Visitor-Id"), InnerTube.json.parseToJsonElement(buf.readUtf8()).jsonObject)
                calls += call
                // A request loop that never ends fails the test instead of hanging it.
                if (calls.size > 40) throw IOException("asked too often")
                answer(call)
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fake")
                .body(text.toResponseBody("application/json".toMediaType())).build()
        }).build()

        fun ytm(account: AccountSettings = Account()) = YouTubeMusic(InnerTube(http, { account }))
    }

    private val empty = JsonObject(emptyMap())

    @Test fun aBrandChannelsTrimmedRequestLeavesOnlyTheVisitorOutAndOnlyForThatAccount() = runBlocking {
        val fake = Fake { if (it.visitor != null && "brand" in it.body.toString()) 400 to "{}" else 200 to "{}" }
        var account: AccountSettings = Account(dataSyncId = "brand||user")
        val api = InnerTube(fake.http, { account })
        api.post("browse", empty)
        assertEquals(2, fake.calls.size)
        assertEquals(null, fake.calls[1].visitor)
        assertTrue("likes stay on the channel", "brand" in fake.calls[1].body.toString())
        assertTrue(api.plainNow)
        account = Account(dataSyncId = "other||user")
        api.post("browse", empty)
        assertEquals("another account sends its visitor id", "VISITOR", fake.calls[2].visitor)
        assertFalse(api.plainNow)
    }

    @Test fun aPlainRetryThatFailsIsNotKept() = runBlocking {
        val fake = Fake { 400 to "{}" }
        val api = InnerTube(fake.http, { Account(dataSyncId = "brand||user") })
        try {
            api.post("browse", empty)
            fail("still refused")
        } catch (e: InnerTubeException) {
            assertEquals(400, e.code)
        }
        assertEquals("as sent, without the visitor id, plain", 3, fake.calls.size)
        assertFalse(api.plainNow)
    }

    @Test fun aPageThatDidNotLoadIsReadAgainAfterAWhile() = runBlocking {
        var online = false
        val fake = Fake(page = { if (!online) throw IOException("offline") else """{"VISITOR_DATA":"FRESH"}""" }) { 200 to "{}" }
        val api = InnerTube(fake.http, { Account(cookie = "", visitorData = "") })
        api.post("browse", empty)
        online = true
        api.post("browse", empty)
        assertEquals("not on every request", 1, fake.pages)
        api.pageRetryMs = 0
        api.post("browse", empty)
        assertEquals(2, fake.pages)
        assertEquals("FRESH", fake.calls.last().visitor)
    }

    @Test fun countsReadTheirLanguagesUnitsAndSpaces() {
        assertEquals(1_200_000_000L, SearchRank.countIn("1,2 Md", "fr"))
        assertEquals(789_000L, SearchRank.countIn("789\u00A0000", "fr"))
        assertEquals(52_000_000L, SearchRank.countIn("52\u00A0M", "es"))
        assertEquals(5_000L, SearchRank.countIn("5 B", "tr"))
        assertEquals(1_200_000L, SearchRank.countIn("1,2 mil.", "cs"))
        assertEquals(1_200_000_000L, SearchRank.countIn("1,2 млрд", "ru"))
    }

    @Test fun enhancedLrcKeepsTheWordsBeforeTheFirstStamp() {
        val line = Lrc.parse("[00:12.00]Hello <00:12.48>world").first { !it.isGap }
        assertEquals(listOf("Hello ", "world"), line.words.map { it.text })
        assertEquals(12_000L, line.words[0].startMs)
        assertEquals(12_480L, line.words[0].endMs)
    }

    @Test fun koreanFinalsBeforeHieutAndSiot() {
        assertEquals("joseumnida", Hangul.romanize("좋습니다"))
        assertEquals("ilki", Hangul.romanize("읽히"))
        assertEquals("anchi", Hangul.romanize("앉히"))
        assertEquals("balpi", Hangul.romanize("밟히"))
    }

    private fun row(id: String) = """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"$id","playlistSetVideoId":"s$id"},
        "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song $id"}]}}},
        {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Artist"}]}}}]}}"""

    private val more = """"continuations":[{"nextContinuationData":{"continuation":"SAME"}}]"""
    private val nextPage get() = """{"continuationContents":{"musicPlaylistShelfContinuation":{"contents":[${row("bbbbbbbbbbb")}],$more}}}"""

    @Test fun aRepeatedContinuationTokenEndsAPlaylistsSlots() = runBlocking {
        val first = """{"contents":{"musicEditablePlaylistDetailHeaderRenderer":{"header":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Mine"}]}}}},
            "x":{"musicPlaylistShelfRenderer":{"contents":[${row("aaaaaaaaaaa")}],$more}}}}"""
        val fake = Fake { 200 to if ("continuation" in it.body) nextPage else first }
        assertEquals(setOf("aaaaaaaaaaa", "bbbbbbbbbbb"), fake.ytm().playlistSlots("PLmine").keys)
        assertEquals(2, fake.calls.size)
    }

    @Test fun aRepeatedContinuationTokenEndsAListOfSongs() = runBlocking {
        val first = """{"contents":{"sectionListRenderer":{"contents":[{"musicShelfRenderer":{"contents":[${row("aaaaaaaaaaa")}],$more}}]}}}"""
        val fake = Fake { 200 to if ("continuation" in it.body) nextPage else first }
        assertEquals(2, fake.ytm().browseShelves("FEmusic_x").single().items.size)
        assertEquals(2, fake.calls.size)
    }

    @Test fun aLongPlaylistIsMadeWithFiftyAndTheRestAddedAfter() = runBlocking {
        val fake = Fake { call ->
            if (call.endpoint == "playlist/create") 200 to """{"playlistId":"PLnew"}""" else {
                val results = call.body["actions"]!!.jsonArray.joinToString(",") { """{"playlistEditVideoAddedResultData":{"videoId":"x","setVideoId":"y"}}""" }
                200 to """{"status":"STATUS_SUCCEEDED","playlistEditResults":[$results]}"""
            }
        }
        var songsIn = 0
        val ids = (1..120).map { "vid%08d".format(it) }
        assertEquals("PLnew", fake.ytm().createPlaylist("Long", ids) { songsIn = it })
        assertEquals(50, fake.calls[0].body["videoIds"]!!.jsonArray.size)
        assertEquals(listOf(50, 20), fake.calls.drop(1).map { it.body["actions"]!!.jsonArray.size })
        assertEquals(120, songsIn)
    }

    @Test fun otherVersionsAreFoundInAnyLanguage() = runBlocking {
        fun shelf(shelfTitle: String, album: String, id: String) = """{"musicCarouselShelfRenderer":{"header":{"musicCarouselShelfBasicHeaderRenderer":{"title":{"runs":[{"text":"$shelfTitle"}]}}},
            "contents":[{"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"$album"}]},"navigationEndpoint":{"browseEndpoint":{"browseId":"$id",
            "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_ALBUM"}}}}}}]}}"""
        val page = """{"contents":{"x":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Blue Hour"}]}}},
            "sectionListRenderer":{"contents":[${shelf("Para ti", "Something Else", "MPREb_a")},${shelf("Otras versiones", "Blue Hour (Deluxe)", "MPREb_b")}]}}}"""
        val fake = Fake { 200 to page }
        assertEquals(listOf("MPREb_b"), fake.ytm().album("MPREb_this").otherVersions.map { it.id })
    }

    @Test fun aPlayCountInAnotherLanguageIsRead() {
        val row = InnerTube.json.parseToJsonElement(
            """{"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song"}]}}},
            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Artist","navigationEndpoint":{}}]}}},
            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"54 M reproducciones"}]}}}]}""",
        ).jsonObject
        assertEquals(54_000_000L, Parser.playCount(row))
    }
}
