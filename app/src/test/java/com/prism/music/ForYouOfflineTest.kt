package com.prism.music

import android.app.Application
import android.content.Context
import com.prism.music.data.FavoriteArtist
import com.prism.music.data.db.SongEntity
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.UnknownHostException

/** The background makers (mixes, Release Radar) with nothing reachable: what they had stays, and they ask again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ForYouOfflineTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
    /** What every request answers; null: it fails as with no network. */
    private var body: String? = null
    private val made = lazy {
        TestHooks.network = Interceptor { chain ->
            val req = chain.request()
            asked += req.url.toString()
            val text = body ?: throw UnknownHostException("offline (test)")
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fake")
                .body(text.toResponseBody("application/json".toMediaType())).build()
        }
        AppContainer(app)
    }
    private val c by made
    @After fun close() { TestHooks.network = null; made.closeAfterTest() }

    @Test fun offlineTheMixesInPlaceStayAndAreStillDue() = runBlocking {
        c.db.songs().upsert(SongEntity("aaaaaaaaaaa", "Liked", "Somebody", "UCx", null, null, 240, null))
        c.db.songs().setLiked("aaaaaaaaaaa", true, System.currentTimeMillis())
        c.forYou.saveMix("daily1", "Daily Mix 1", "Kept", listOf("Somebody"), 0, listOf(Song("bbbbbbbbbbb", "Kept", listOf(ArtistRef("Somebody")))))
        val before = c.db.mixes().get("daily1")
        c.forYou.refresh()
        assertEquals(before, c.db.mixes().get("daily1"))
        assertNull(app.getSharedPreferences("for_you", Context.MODE_PRIVATE).getString("daily_day", null))
    }

    @Test fun aLookNoArtistAnsweredIsNotDone() = runBlocking {
        c.artistPrefs.setFavorite(FavoriteArtist("UC1", "Made-up Artist"), true)
        assertEquals(-1, c.releaseRadar.refresh())
        assertTrue(c.releaseRadar.due())
    }

    @Test fun anArtistNotOnDeezerIsAskedAgainAfterAMonth() = runBlocking {
        body = """{"data":[]}"""
        c.releaseRadar.deezerDates("X")
        val first = asked.size
        assertTrue("Deezer asked", first > 0)
        c.releaseRadar.deezerDates("X")
        assertEquals("not again within the month", first, asked.size)
        val prefs = app.getSharedPreferences("release_radar", Context.MODE_PRIVATE)
        prefs.edit().putLong("dz_at:x", System.currentTimeMillis() - 31 * 86_400_000L).commit()
        c.releaseRadar.deezerDates("X")
        assertTrue("asked again: $asked", asked.size > first)
    }
}
