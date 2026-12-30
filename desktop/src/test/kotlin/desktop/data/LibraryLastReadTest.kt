package desktop.data

import com.prism.music.data.OfflineLibrary
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.prefs.AccountSettings
import desktop.offline.OfflineMusicSource
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 1.9.1 audit (streama B1, dataAa B7) on Windows: a library list that couldn't be read is the last one read, never an
 * empty or shorter one, and what isn't whole is not kept for offline. Made-up answers; no network.
 */
class LibraryLastReadTest {
    @get:Rule val tmp = TemporaryFolder()

    private class Account(override val dataSyncId: String) : AccountSettings {
        override val cookie = "SAPISID=made-up"
        override val authUser = 0
        override val visitorData = "v"
        override val contentCountry = ""
        override val isLoggedIn = true
    }

    private var account = Account("first||user")
    /** The part of a request whose answer fails. */
    @Volatile private var fails = "nothing"

    private fun page(type: String, ids: List<String>, next: String? = null): String {
        val cards = ids.joinToString(",") {
            """{"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"Made-up $it"}]},"navigationEndpoint":{"browseEndpoint":{"browseId":"$it",
                "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"$type"}}}}}}"""
        }
        val more = next?.let { ""","continuations":[{"nextContinuationData":{"continuation":"$it"}}]""" }.orEmpty()
        return """{"contents":{"gridRenderer":{"items":[$cards]$more}}}"""
    }

    private val source by lazy {
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val endpoint = req.url.encodedPath.substringAfter("/youtubei/v1/", "")
            val body = okio.Buffer().also { req.body?.writeTo(it) }.readUtf8()
            val (code, text) = when {
                endpoint.isEmpty() -> 200 to "<html></html>"
                fails in body -> 500 to "{}"
                "FEmusic_liked_playlists" in body -> 200 to page("MUSIC_PAGE_TYPE_PLAYLIST", listOf("VLPLone"))
                "FEmusic_liked_albums" in body -> 200 to page("MUSIC_PAGE_TYPE_ALBUM", listOf("MPREb_1"), next = "albums2")
                "\"albums2\"" in body -> 200 to page("MUSIC_PAGE_TYPE_ALBUM", listOf("MPREb_2"))
                "FEmusic_library_corpus" in body -> 200 to page("MUSIC_PAGE_TYPE_ARTIST", listOf("UCone"))
                else -> 200 to "{}"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fake")
                .body(text.toResponseBody("application/json".toMediaType())).build()
        }).build()
        YouTubeMusicSource(YouTubeMusic(InnerTube(http, { account })))
    }

    private fun LibraryData.albumIds() = albums.map { it.id }

    @Test fun aListThatFailsIsTheLastOneRead() = runBlocking {
        assertEquals(listOf("MPREb_1", "MPREb_2"), source.library().albumIds())
        for (part in listOf("albums2", "FEmusic_liked_albums")) {
            fails = part
            val again = source.library()
            assertEquals(part, listOf("MPREb_1", "MPREb_2"), again.albumIds())
            assertTrue("known, so whole", again.whole)
        }
    }

    @Test fun anotherAccountNeverGetsIt() = runBlocking {
        source.library()
        account = Account("second||user")
        fails = "FEmusic_liked_albums"
        val other = source.library()
        assertEquals(emptyList<String>(), other.albumIds())
        assertFalse(other.whole)
    }

    @Test fun aFirstReadCutShortShowsThePartThatCame() = runBlocking {
        val kept = OfflineLibrary(android.content.Context(tmp.root))
        val offline = OfflineMusicSource(source, kept, { emptyList() }, { true }, { emptyList() })
        fails = "albums2"
        assertEquals(listOf("MPREb_1"), offline.library().albumIds())
    }

    @Test fun aLibraryThatIsntWholeIsNotKept() = runBlocking {
        val kept = OfflineLibrary(android.content.Context(tmp.root))
        kept.saveLibrary(emptyList(), (1..3).map { AlbumItem("MPREb_$it", "Made-up $it", "", null) }, emptyList())
        val offline = OfflineMusicSource(source, kept, { emptyList() }, { true }, { emptyList() })
        fails = "albums2"
        assertEquals("the kept list stands in for half a list", listOf("MPREb_1", "MPREb_2", "MPREb_3"), offline.library().albumIds())
        assertEquals("and the kept copy stays", 3, kept.library()!!.albums.size)
        fails = "nothing"
        offline.library()
        assertEquals(listOf("MPREb_1", "MPREb_2"), kept.library()!!.albums.map { it.id })
    }
}
