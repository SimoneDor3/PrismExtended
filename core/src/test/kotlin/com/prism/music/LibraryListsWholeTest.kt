package com.prism.music

import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.InnerTubeException
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.innertube.YouTubeMusic.LibraryCutShort
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.prefs.AccountSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 1.9.1 audit (streama B1, B2, B3, B14; dataAa B7): a list of the account's that stops partway says so. Read as a whole
 * list, its start took the rest out of the library. Fixtures only: no network.
 */
class LibraryListsWholeTest {
    private class Account : AccountSettings {
        override val cookie = "SAPISID=made-up"
        override val authUser = 0
        override val visitorData = "v"
        override val dataSyncId = ""
        override val contentCountry = ""
        override val isLoggedIn = true
    }

    private fun ytm(answer: (endpoint: String, body: String) -> Pair<Int, String>): YouTubeMusic {
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val endpoint = req.url.encodedPath.substringAfter("/youtubei/v1/", "")
            val (code, text) = if (endpoint.isEmpty()) 200 to "<html></html>"
                else answer(endpoint, okio.Buffer().also { req.body?.writeTo(it) }.readUtf8())
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fake")
                .body(text.toResponseBody("application/json".toMediaType())).build()
        }).build()
        return YouTubeMusic(InnerTube(http, { Account() }))
    }

    private fun page(type: String, ids: List<String>, next: String?): String {
        val cards = ids.joinToString(",") {
            """{"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"Made-up $it"}]},"navigationEndpoint":{"browseEndpoint":{"browseId":"$it",
                "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"$type"}}}}}}"""
        }
        val more = next?.let { ""","continuations":[{"nextContinuationData":{"continuation":"$it"}}]""" }.orEmpty()
        return """{"contents":{"gridRenderer":{"items":[$cards]$more}}}"""
    }
    private fun albums(vararg ids: String, next: String? = null) = page("MUSIC_PAGE_TYPE_ALBUM", ids.toList(), next)
    private fun artists(vararg ids: String, next: String? = null) = page("MUSIC_PAGE_TYPE_ARTIST", ids.toList(), next)

    private inline fun <reified E : Throwable> thrownBy(read: () -> Any?): E {
        val got = try { read() } catch (e: Throwable) {
            if (e is E) return e
            throw e
        }
        throw AssertionError("expected ${E::class.simpleName}, got $got")
    }

    @Test fun aPageThatFailsIsNotTheEndOfTheList() = runBlocking {
        val yt = ytm { _, body -> if ("\"c2\"" in body) 500 to "{}" else 200 to albums("MPREb_1", "MPREb_2", next = "c2") }
        val cut = thrownBy<LibraryCutShort> { yt.libraryAlbums() }
        assertEquals("what did come is told", listOf("MPREb_1", "MPREb_2"), cut.read.map { it.id })
        thrownBy<LibraryCutShort> { yt.libraryPlaylists() }
        Unit
    }

    /** A page that only shows a list keeps what came: a failed second page left "Your shows" and the car's list empty. */
    @Test fun aListThatIsOnlyShownKeepsWhatCame() = runBlocking {
        val yt = ytm { _, body -> if ("\"c2\"" in body) 500 to "{}" else 200 to page("MUSIC_PAGE_TYPE_PODCAST_SHOW_DETAIL_PAGE", listOf("MPSPone", "MPSPtwo"), "c2") }
        assertEquals(listOf("MPSPone", "MPSPtwo"), yt.libraryPodcasts().map { it.id })
        assertEquals(2, yt.libraryPlaylistsToShow().size)
        val none = ytm { _, _ -> 500 to "{}" }
        assertTrue("nothing at all still fails", runCatching { none.libraryPlaylistsToShow() }.isFailure)
    }

    /** It stopped at 20 pages of 25: 500 playlists or albums. */
    @Test fun aLongLibraryIsReadToItsEnd() = runBlocking {
        var n = 1
        val yt = ytm { _, _ -> 200 to albums("MPREb_$n", next = if (n < 60) "c${++n}" else null) }
        assertEquals(60, yt.libraryAlbums().size)
    }

    @Test fun aTokenThatComesBackEndsIt() = runBlocking {
        var asked = 0
        val yt = ytm { _, _ -> asked++; 200 to albums("MPREb_1", next = "again") }
        assertEquals(listOf("MPREb_1"), yt.libraryAlbums().map { it.id })
        assertTrue("$asked asked", asked <= 3)
    }

    private fun isTracks(body: String) = "FEmusic_library_corpus_track_artists" in body

    /** An account without one of the two lists still has the other; a failure of either is one. */
    @Test fun theArtistsAreBothListsOrAFailure() = runBlocking {
        val oneMissing = ytm { _, body -> if (isTracks(body)) 404 to "{}" else 200 to artists("UCtwo") }
        assertEquals(listOf("UCtwo"), oneMissing.libraryArtists().map { it.id })
        val oneFailed = ytm { _, body -> if (isTracks(body)) 200 to artists("UCone") else 500 to "{}" }
        assertEquals(listOf("UCone"), thrownBy<LibraryCutShort> { oneFailed.libraryArtists() }.read.map { it.id })
        val none = ytm { _, _ -> 404 to "{}" }
        assertEquals(404, thrownBy<InnerTubeException> { none.libraryArtists() }.code)
    }

    /** Stars come off by this list, so its start alone is never given. */
    @Test fun theSubscriptionsAreAllOfThemOrAFailure() = runBlocking {
        var fails = false
        val yt = ytm { _, body ->
            when {
                "\"c2\"" !in body -> 200 to artists("UCone", next = "c2")
                fails -> 500 to "{}"
                else -> 200 to artists("UCtwo")
            }
        }
        assertEquals(listOf("UCone", "UCtwo"), yt.librarySubscriptions().map { it.id })
        fails = true
        thrownBy<IOException> { yt.librarySubscriptions() }
        Unit
    }

    // ---- lists that come through next

    /** With no answer at all, a mix or temporary queue opened as an empty list instead of the kept copy or Try again. */
    @Test fun aQueueListThatFailsIsNotAnEmptyOne() = runBlocking {
        val yt = ytm { endpoint, _ -> if (endpoint == "browse") 200 to """{"responseContext":{}}""" else 500 to "{}" }
        thrownBy<IOException> { yt.playlist("TLGGmadeup") }
        thrownBy<IOException> { yt.playlist("RDAMPLmadeup") }
        Unit
    }

    // ---- playlists

    private fun row(id: String, episode: Boolean = false): String {
        val type = if (episode) "MUSIC_VIDEO_TYPE_PODCAST_EPISODE" else "MUSIC_VIDEO_TYPE_ATV"
        val by = if (episode) """{"text":"Made-up Show","navigationEndpoint":{"browseEndpoint":{"browseId":"MPSPmadeup",
            "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"MUSIC_PAGE_TYPE_PODCAST_SHOW_DETAIL_PAGE"}}}}}"""
            else """{"text":"Artist"}"""
        return """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"$id"},
            "overlay":{"musicItemThumbnailOverlayRenderer":{"content":{"musicPlayButtonRenderer":{"playNavigationEndpoint":{"watchEndpoint":{"videoId":"$id",
            "watchEndpointMusicSupportedConfigs":{"watchEndpointMusicConfig":{"musicVideoType":"$type"}}}}}}}},
            "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Made-up $id"}]}}},
            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[$by]}}}]}}"""
    }
    private fun next(token: String) = """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"$token"}}}}"""
    private fun list(rows: List<String>) = """{"contents":{"musicPlaylistShelfRenderer":{"contents":[${rows.joinToString(",")}]}}}"""
    private fun more(rows: List<String>) =
        """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[${rows.joinToString(",")}]}}]}"""

    /** Episodes for later: only the first page was read, and a failure looked like none saved. */
    @Test fun theSavedEpisodesAreAllOfThemOrAFailure() = runBlocking {
        val yt = ytm { _, body ->
            200 to if ("\"p2\"" in body) more(listOf(row("episode0002", true))) else list(listOf(row("episode0001", true), next("p2")))
        }
        assertEquals(listOf("episode0001", "episode0002"), yt.savedEpisodes().map { it.id })
        thrownBy<IOException> { ytm { _, _ -> 500 to "{}" }.savedEpisodes() }
        Unit
    }

    /** Stopped while a next page was on its way, the pages so far came back as the whole playlist. */
    @Test fun aReadThatIsStoppedGivesNothing() = runBlocking {
        val asked = CountDownLatch(1)
        val go = CountDownLatch(1)
        val yt = ytm { _, body ->
            if ("\"p2\"" in body) { asked.countDown(); go.await(20, TimeUnit.SECONDS); 200 to more(listOf(row("madeup00002"))) }
            else 200 to list(listOf(row("madeup00001"), next("p2")))
        }
        var got: CollectionPage? = null
        val read = launch(Dispatchers.Default) { got = yt.playlistAll("PLmadeup") }
        if (!asked.await(20, TimeUnit.SECONDS)) fail("the second page wasn't asked for")
        read.cancel()
        go.countDown()
        read.join()
        assertNull(got)
    }
}
