package com.prism.music

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.prism.music.data.SyncState
import com.prism.music.data.db.SongEntity
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.YtAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** YouTube Music for a made-up account. Anything a test doesn't answer is a 404. */
internal class FakeAccountNet {
    private val sent = Collections.synchronizedList(mutableListOf<Pair<String, String>>())

    /** The code and answer for (endpoint, body, which of the session's accounts asks). */
    @Volatile var answer: (String, String, String?) -> Pair<Int, String>? = { _, _, _ -> null }

    val interceptor = Interceptor { chain ->
        val req = chain.request()
        val endpoint = req.url.encodedPath.substringAfter("/youtubei/v1/", "")
        val (code, text) = if (endpoint.isEmpty()) 200 to "<html></html>" else {
            val body = okio.Buffer().also { req.body?.writeTo(it) }.readUtf8()
            sent += endpoint to body
            answer(endpoint, body, req.header("X-Goog-AuthUser")) ?: (404 to "{}")
        }
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("fake")
            .body(text.toResponseBody("application/json".toMediaType())).build()
    }

    fun bodies(endpoint: String, part: String = "") = synchronized(sent) { sent.filter { it.first == endpoint && part in it.second }.map { it.second } }

    /** An answer that waits: [reached] once it was asked for, and it comes when [go] is let go. */
    class Held {
        val reached = CountDownLatch(1)
        val go = CountDownLatch(1)
        fun here() { reached.countDown(); go.await(30, TimeUnit.SECONDS) }
    }

    companion object {
        const val PLAYLISTS = "FEmusic_liked_playlists"
        const val ALBUMS = "FEmusic_liked_albums"
        const val TRACK_ARTISTS = "FEmusic_library_corpus_track_artists"
        const val ARTISTS = "FEmusic_library_corpus_artists"

        private fun card(id: String, type: String) = """{"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"Made-up $id"}]},
            "subtitle":{"runs":[{"text":"Someone"}]},"navigationEndpoint":{"browseEndpoint":{"browseId":"$id",
            "browseEndpointContextSupportedConfigs":{"browseEndpointContextMusicConfig":{"pageType":"$type"}}}}}}"""

        private fun grid(cards: List<String>, next: String?) = """{"contents":{"sectionListRenderer":{"contents":[{"gridRenderer":{"items":[
            ${cards.joinToString(",")}]${next?.let { ""","continuations":[{"nextContinuationData":{"continuation":"$it"}}]""" }.orEmpty()}}}]}}}"""

        fun albums(vararg ids: String, next: String? = null) = grid(ids.map { card(it, "MUSIC_PAGE_TYPE_ALBUM") }, next)
        fun artists(vararg ids: String, next: String? = null) = grid(ids.map { card(it, "MUSIC_PAGE_TYPE_ARTIST") }, next)
        fun playlists(vararg ids: String, next: String? = null) = grid(ids.map { card("VL$it", "MUSIC_PAGE_TYPE_PLAYLIST") }, next)

        private fun rows(ids: List<String>, next: String?) = (ids.map { PlaylistEditsTest.row(it) } + listOfNotNull(next?.let {
            """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"$it"}}}}"""
        })).joinToString(",")

        /** A playlist's first page. */
        fun songs(ids: List<String>, next: String? = null) = """{"contents":{"x":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"A list"}]}}},
            "y":{"musicPlaylistShelfRenderer":{"contents":[${rows(ids, next)}]}}}}"""

        /** One of its next pages. */
        fun moreSongs(ids: List<String>, next: String? = null) =
            """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[${rows(ids, next)}]}}]}"""
    }
}

internal suspend fun until(what: String, ok: suspend () -> Boolean) {
    withTimeoutOrNull(15_000) { while (!ok()) delay(20) }
    assertTrue(what, ok())
}

/**
 * 1.9.1 audit: what a sync with the account must never lose. A read that's cut short, fails, or outlives its page or its
 * account leaves the likes, playlists, albums and artists as they are.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AccountSyncKeepsTest {
    private val net = FakeAccountNet()
    private val made = lazy { TestHooks.network = net.interceptor; AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made

    @After fun close() { TestHooks.network = null; made.closeAfterTest() }

    private fun song(n: Int) = "s%010d".format(n)
    private fun album(id: String) = AlbumItem(id, "Made-up $id", "Someone", null)
    private fun playlist(id: String) = PlaylistItem(id, "Made-up $id", "Someone", null)
    private fun liked(id: String, at: Long) = SongEntity(id, "Song $id", "Artist", null, null, null, 200, null, liked = true, likedAt = at)

    private suspend fun signIn() {
        c.settings.saveAccount("SAPISID=made-up; __Secure-3PAPISID=made-up", "visitor", "user||")
        until("signed in") { c.settings.current.isLoggedIn }
    }

    /** Each part of the library with something in it; [other] answers first. */
    private fun library(other: (String, String, String?) -> Pair<Int, String>? = { _, _, _ -> null }) {
        net.answer = { endpoint, body, who ->
            other(endpoint, body, who) ?: if (endpoint != "browse") null else when {
                "\"VLLM\"" in body -> 200 to FakeAccountNet.songs(listOf(song(2), song(1)))
                FakeAccountNet.PLAYLISTS in body -> 200 to FakeAccountNet.playlists("PLone")
                FakeAccountNet.ALBUMS in body -> 200 to FakeAccountNet.albums("MPREb_1", next = "albums2")
                "\"albums2\"" in body -> 200 to FakeAccountNet.albums("MPREb_2")
                FakeAccountNet.TRACK_ARTISTS in body -> 200 to FakeAccountNet.artists("UCone")
                FakeAccountNet.ARTISTS in body -> 200 to FakeAccountNet.artists("UCtwo")
                else -> null
            }
        }
    }

    // ---- dataAa B2

    /** Leaving Library while it synced cut the reads short, and the start of each list was kept as all of it. */
    @Test fun aSyncGoesOnWhenThePageThatAskedIsLeft() = runBlocking {
        val held = FakeAccountNet.Held()
        library { _, body, _ -> if ("\"albums2\"" in body) held.here(); null }
        signIn()
        val page = launch(Dispatchers.Default) { c.library.sync() }
        until("reading the albums") { held.reached.count == 0L }
        page.cancel()
        // Someone else who asks meanwhile waits for the same sync.
        val another = async(Dispatchers.Default) { c.library.sync(); c.library.syncState.value }
        delay(300)
        held.go.countDown()
        assertEquals(SyncState.DONE, another.await())
        assertEquals("one sync for both", 1, net.bodies("browse", "\"VLLM\"").size)
        assertEquals(listOf("MPREb_1", "MPREb_2"), c.library.albums.value.map { it.id })
        assertEquals(listOf("UCone", "UCtwo"), c.library.artists.value.map { it.id })
        assertEquals("kept for offline whole", listOf("MPREb_1", "MPREb_2"), c.offline.library()!!.albums.map { it.id })
    }

    // ---- dataAa B4

    /** Signed out while a sync ran: the account's lists came back, on the screen and in the copy kept for offline. */
    @Test fun signingOutEndsTheSyncThatRuns() = runBlocking {
        val held = FakeAccountNet.Held()
        library { _, body, _ -> if (FakeAccountNet.ALBUMS in body) held.here(); null }
        signIn()
        c.library.syncInBackground()
        until("reading the albums") { held.reached.count == 0L }
        c.settings.logout()
        until("signed out") { !c.settings.current.isLoggedIn }
        c.library.forgetAccount()
        held.go.countDown()
        delay(1_500)
        assertEquals(emptyList<String>(), (c.library.playlists.value + c.library.albums.value + c.library.artists.value).map { it.id })
        val kept = c.offline.library()
        assertTrue("nothing of it kept", kept == null || (kept.playlists + kept.albums + kept.artists).isEmpty())
    }

    /** Another channel picked while the last one's likes were read: they landed after they had been cleared. */
    @Test fun anotherChannelNeverGetsTheLastOnesLikes() = runBlocking {
        val held = FakeAccountNet.Held()
        library { _, body, who ->
            when {
                "\"VLLM\"" !in body -> null
                who == "1" -> 200 to FakeAccountNet.songs(listOf(song(9)))
                else -> { held.here(); null }
            }
        }
        signIn()
        c.db.songs().upsertAll(listOf(liked(song(1), 100), liked(song(3), 50)))
        c.library.syncInBackground()
        until("reading the likes") { held.reached.count == 0L }
        c.library.switchAccount(YtAccount("Made-up channel", null, null, null, 1, "other||user"))
        assertEquals("the last channel's likes are gone", emptyList<String>(), c.db.songs().likeTimes().map { it.id })
        held.go.countDown()
        until("the new channel's likes are in") { c.db.songs().likeTimes().map { it.id } == listOf(song(9)) }
        delay(700)
        assertEquals("and stay the only ones", listOf(song(9)), c.db.songs().likeTimes().map { it.id })
    }

    // ---- dataAa B7, streama B1 B2

    /** A list whose next page failed was taken as the whole list: the rest left Library, and the offline copy with it. */
    @Test fun aListThatCouldntBeReadStaysAsItWas() = runBlocking {
        library { _, body, _ -> if ("\"albums2\"" in body || FakeAccountNet.ARTISTS in body) 500 to "{}" else null }
        signIn()
        c.library.albums.value = listOf(album("MPREb_1"), album("MPREb_2"), album("MPREb_3"))
        c.library.artists.value = listOf(ArtistItem("UCone", "One", "", null), ArtistItem("UCtwo", "Two", "", null))
        c.library.sync()
        assertEquals("the sync itself went through", SyncState.DONE, c.library.syncState.value)
        assertEquals(listOf("PLone"), c.library.playlists.value.map { it.id })
        assertEquals(listOf("MPREb_1", "MPREb_2", "MPREb_3"), c.library.albums.value.map { it.id })
        assertEquals(listOf("UCone", "UCtwo"), c.library.artists.value.map { it.id })
        assertEquals(3, c.offline.library()!!.albums.size)
    }

    /** With nothing here yet, the part that did come is shown rather than an empty page. */
    @Test fun thePartThatCameShowsWhenThereWasNothing() = runBlocking {
        library { _, body, _ -> if ("\"albums2\"" in body) 500 to "{}" else null }
        signIn()
        c.library.sync()
        assertEquals(listOf("MPREb_1"), c.library.albums.value.map { it.id })
    }

    // ---- dataAa B1 C1

    /** Every sync gave every like a new time: all of them were "liked this month", and every row was written again. */
    @Test fun aSyncKeepsWhenEachSongWasLiked() = runBlocking {
        library()
        signIn()
        c.db.songs().upsertAll(listOf(liked(song(1), 1_000), liked(song(2), 2_000)))
        c.library.sync()
        assertEquals(mapOf(song(1) to 1_000L, song(2) to 2_000L), c.db.songs().likeTimes().associate { it.id to it.likedAt })
    }

    // ---- dataAa B13

    /** A playlist deleted here was back at the next start without a connection, and the last one even online. */
    @Test fun aDeletedPlaylistLeavesTheOfflineCopyToo() = runBlocking {
        net.answer = { endpoint, _, _ -> if (endpoint == "playlist/delete") 200 to "{}" else null }
        signIn()
        c.library.playlists.value = listOf(playlist("PLone"))
        c.offline.saveLibrary(c.library.playlists.value, emptyList(), emptyList())
        assertTrue(c.library.deletePlaylist(playlist("PLone")).isSuccess)
        assertEquals(emptyList<String>(), c.offline.library()!!.playlists.map { it.id })
    }

    /** One that couldn't be deleted put the whole old list back, without what had come in meanwhile. */
    @Test fun aPlaylistThatCouldntBeDeletedGoesBackAlone() = runBlocking {
        val held = FakeAccountNet.Held()
        net.answer = { endpoint, _, _ ->
            if (endpoint == "playlist/delete") held.here()
            if (endpoint == "playlist/delete" || endpoint == "like/removelike") 500 to "{}" else null
        }
        signIn()
        c.library.playlists.value = listOf(playlist("PLone"), playlist("PLtwo"))
        val delete = async(Dispatchers.Default) { c.library.deletePlaylist(playlist("PLtwo")) }
        until("asked") { held.reached.count == 0L }
        c.library.playlists.value = listOf(playlist("PLnew")) + c.library.playlists.value
        held.go.countDown()
        assertTrue(delete.await().isFailure)
        assertEquals(setOf("PLnew", "PLone", "PLtwo"), c.library.playlists.value.map { it.id }.toSet())
    }

    // ---- dataAa B6

    private fun onWifi() {
        val cm = RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
        assertTrue("the test's phone is on Wi-Fi", c.network.isOnline() && !c.network.metered.value)
    }

    /** The copy kept for offline stopped at a playlist's first thousand songs. */
    @Test fun aLongPlaylistIsKeptWithAllItsSongs() = runBlocking {
        onWifi()
        net.answer = { _, body, _ ->
            when {
                "\"VLPLlong\"" in body -> 200 to FakeAccountNet.songs((1..600).map(::song), "p2")
                "\"p2\"" in body -> 200 to FakeAccountNet.moreSongs((601..1200).map(::song), "p3")
                "\"p3\"" in body -> 200 to FakeAccountNet.moreSongs((1201..1300).map(::song))
                else -> null
            }
        }
        c.library.playlists.value = listOf(playlist("PLlong"))
        c.library.keepForOffline()
        assertEquals(1300, c.offline.page("PLlong")!!.songs.size)
    }

    /** A page that failed left the start of the playlist in place of the whole copy. */
    @Test fun aReadCutShortDoesntReplaceALongerCopy() = runBlocking {
        onWifi()
        net.answer = { _, body, _ ->
            when {
                "\"VLPLlong\"" in body -> 200 to FakeAccountNet.songs((1..3).map(::song), "p2")
                "\"p2\"" in body -> 500 to "{}"
                else -> null
            }
        }
        val whole = (1..5).map { Song(song(it), "Song $it") }
        c.offline.savePage("PLlong", CollectionPage("PLlong", CollectionKind.PLAYLIST, "A list", "", thumbnail = null, songs = whole))
        val file = File(RuntimeEnvironment.getApplication().filesDir, "offline/pages/PLlong.json")
        assertTrue("the copy is two days old", file.setLastModified(System.currentTimeMillis() - 2 * 86_400_000L))
        c.library.playlists.value = listOf(playlist("PLlong"))
        c.library.keepForOffline()
        assertTrue("it was read", net.bodies("browse", "\"p2\"").isNotEmpty())
        assertEquals(5, c.offline.page("PLlong")!!.songs.size)
    }
}
