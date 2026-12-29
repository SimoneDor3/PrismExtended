package com.prism.music

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.prism.music.data.db.PrismDatabase
import com.prism.music.data.imports.HistoryImporter
import com.prism.music.data.imports.LibraryAlbum
import com.prism.music.data.imports.LibraryJob
import com.prism.music.data.imports.LibraryPlaylist
import com.prism.music.data.imports.LibraryTrack
import com.prism.music.data.imports.PlaylistJob
import com.prism.music.data.imports.SpotifyLink
import com.prism.music.data.imports.YouTubeLive
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 1.9.1: two things at once in Bring your history, and a run cut short. A playlist link brought while the library's
 * albums are being looked up, a Last.fm reading stopped on its second page, and YouTube Music (live) turned off while
 * its page is being read. Fake network, a real container.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ImportRacesTest {
    @get:Rule val workManager = OwnWorkManager()

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    /** A request's answer (null: as with no network). */
    @Volatile private var answer: (okhttp3.Request) -> String? = { null }
    private val made = lazy {
        TestHooks.network = Interceptor { chain ->
            val req = chain.request()
            val body = answer(req) ?: throw UnknownHostException("offline (test)")
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fake")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }
        AppContainer(app)
    }
    private val c by made
    @After fun close() { scope.cancel(); TestHooks.network = null; made.closeAfterTest() }

    @Test fun aPlaylistLinkBroughtWhileAlbumsAreLookedUpIsKept() = runBlocking {
        val file = File(app.filesDir, "imports/library.json")
        LibraryJob.save(file, LibraryJob(playlists = listOf(PlaylistJob("Road trip", listOf("a"))), albums = listOf(LibraryAlbum("Rumours", "Fleetwood Mac"))))
        val link = SpotifyLink.Outcome.Loaded(LibraryPlaylist("Gym", listOf(LibraryTrack("Everlong", "Foo Fighters")), uri = "spotify:playlist:gym"), emptyList(), null)
        var bringing: Job? = null
        var linedUp = false
        answer = { req ->
            if (req.url.encodedPath.endsWith("/search")) {
                if (bringing == null) {
                    bringing = scope.launch { c.imports.bringPlaylistLink(link) }
                    val until = System.currentTimeMillis() + 10_000
                    while (!linedUp && System.currentTimeMillis() < until) { linedUp = LibraryJob.load(file).playlists.any { it.name == "Gym" }; Thread.sleep(20) }
                }
                "{}"
            } else null
        }
        c.imports.applyLibrary()
        assertTrue("the link was lined up during the album search", linedUp)
        bringing!!.join()
        val job = LibraryJob.load(file)
        assertEquals("both are there", listOf("Road trip", "Gym"), job.playlists.map { it.name })
        assertNotNull("and the one made is known as made", job.playlists[0].prismId)
        assertEquals("the album was looked up", 1, job.albumsDone.size)
    }

    @Test fun aLastFmReadingCutShortIsReadInFullNextTime() = runBlocking {
        app.getSharedPreferences("lastfm", Context.MODE_PRIVATE).edit().putString("user", "sam").putString("session", "s").commit()
        val froms = java.util.Collections.synchronizedList(mutableListOf<String?>())
        var pages = 1
        val onSecond = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        answer = { req ->
            val page = req.url.queryParameter("page")?.toInt()
            if (req.url.queryParameter("method") != "user.getrecenttracks" || page == null) null
            else {
                if (page == 1) froms += req.url.queryParameter("from")
                if (page == 2) { onSecond.countDown(); stopped.await(10, TimeUnit.SECONDS); null }
                else """{"recenttracks":{"track":[{"name":"Song ${froms.size}","artist":{"#text":"A"},"date":{"uts":"${1_700_000_000L + froms.size * 1000}"}}],
                    "@attr":{"page":"$page","totalPages":"$pages","total":"$pages"}}}"""
            }
        }
        c.imports.bringLastFm()
        // Three pages of new scrobbles, stopped (the app closed) while the second is being asked.
        pages = 3
        val run = scope.launch { c.imports.bringLastFm() }
        assertTrue(onSecond.await(20, TimeUnit.SECONDS))
        run.cancel(); stopped.countDown(); run.join()
        pages = 1
        c.imports.bringLastFm()
        assertEquals(3, froms.size)
        assertNull("the first asks for everything", froms[0])
        assertNotNull("the second only for what's new", froms[1])
        assertNull("the older pages were never read: everything again", froms[2])
    }

    @Test fun turnedOffWhileThePageIsReadStartsOver() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(app, PrismDatabase::class.java).allowMainThreadQueries().build()
        try {
            val prefs = app.getSharedPreferences("live_races", Context.MODE_PRIVATE)
            val jobs = object : YouTubeLive.Jobs { override fun schedule() {}; override fun cancel() {} }
            var during: () -> Unit = {}
            val page = listOf("Today" to listOf(Song("a", "a", listOf(ArtistRef("x")))))
            val live = YouTubeLive(prefs, db, HistoryImporter(db), read = { during(); page }, account = { "0|sam" }, jobs = jobs)
            live.setOn(true)
            during = { live.setOn(false) }
            live.sync()
            assertNull("no page left to compare with", live.snapshot())
            assertNull(live.lastCheck.value)
            during = {}
            live.sync()
            assertNotNull("the next read is the starting point", live.snapshot())
        } finally {
            db.close()
        }
    }
}
