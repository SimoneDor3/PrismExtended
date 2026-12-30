package com.prism.music

import android.app.Application
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.SongEntity
import com.prism.music.data.feed.FeedSongs
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.net.UnknownHostException

/**
 * 1.9.0 swipe feed, found by hand on a signed-out A16 (14 Dec): a listener with plays but no likes opened the feed to
 * "Nothing new to show right now". The feed asks the radios of what they played, tries again with them when a batch gave
 * nothing, falls back to YouTube Music's Home and charts, and writes what failed to the log.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FeedSongsTest {
    private val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
    /** What YouTube's Home and charts (browse) answer; null: the request fails as with no network. */
    private var browseSongs: List<Pair<String, String>>? = null
    private var songsOnSecondPage = false
    /** A request's own answer (null: as the fields above say). */
    private var answer: ((okhttp3.Request, String) -> String?)? = null
    private val made = lazy {
        TestHooks.network = Interceptor { chain ->
            val req = chain.request()
            val endpoint = req.url.encodedPath.substringAfterLast('/')
            val buf = okio.Buffer().also { req.body?.writeTo(it) }
            val sent = buf.readUtf8()
            asked += "$endpoint $sent"
            answer?.invoke(req, sent)?.let {
                return@Interceptor Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fake")
                    .body(it.toResponseBody("application/json".toMediaType())).build()
            }
            val rows = browseSongs
            if (endpoint != "browse" || rows == null) throw UnknownHostException("offline (test)")
            // With [songsOnSecondPage], Home's first page has no songs and points on to a page that has them.
            val body = when {
                !songsOnSecondPage -> home(rows)
                "continuation" in (req.url.query ?: "") -> home(rows)
                else -> """{"contents":{"sectionListRenderer":{"contents":[],"continuations":[{"nextContinuationData":{"continuation":"PAGE2"}}]}}}"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fake")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }
        AppContainer(RuntimeEnvironment.getApplication())
    }
    private val c by made
    @After fun close() { TestHooks.network = null; made.closeAfterTest() }

    /** A Home page with one shelf of song rows ([id] to "title|artist|m:ss"), shaped as YouTube's. */
    private fun home(rows: List<Pair<String, String>>): String {
        fun row(id: String, info: String): String {
            val (title, artist, length) = info.split("|")
            fun col(text: String) = """{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"$text"}]}}}"""
            return """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"$id"},"flexColumns":[${col(title)},${col(artist)}],
                "fixedColumns":[{"musicResponsiveListItemFixedColumnRenderer":{"text":{"runs":[{"text":"$length"}]}}}]}}"""
        }
        return """{"contents":{"sectionListRenderer":{"contents":[{"musicCarouselShelfRenderer":{
            "header":{"musicCarouselShelfBasicHeaderRenderer":{"title":{"runs":[{"text":"Quick picks"}]}}},
            "contents":[${rows.joinToString(",") { row(it.first, it.second) }}]}}]}}}"""
    }

    private fun song(id: String, artist: String) = SongEntity(id, "Title $id", artist, "UC$id", null, null, 240, null)

    private fun played(vararg ids: Pair<String, String>) = runBlocking {
        ids.forEachIndexed { i, (id, artist) ->
            c.db.songs().upsert(song(id, artist))
            c.db.plays().insert(PlayEventEntity(songId = id, timestamp = 1_000L + i, playedMs = 120_000))
        }
    }

    private fun why() = "asked $asked; log " + ShadowLog.getLogs().filter { it.tag == "PrismFeed" }.map { it.msg }

    private fun radiosAskedFor() = asked.filter { it.startsWith("next") }

    @Test fun aPlayedButNotLikedSongGetsARadioAsked() = runBlocking {
        played("aaaaaaaaaaa" to "Daft Punk", "bbbbbbbbbbb" to "Dua Lipa")
        FeedSongs(c).more(emptySet())
        val next = radiosAskedFor()
        assertTrue("radios asked: $asked", next.any { "aaaaaaaaaaa" in it } && next.any { "bbbbbbbbbbb" in it })
    }

    /** Two plays are two seeds, both used by the first batch: the second try used to have none and asked for nothing. */
    @Test fun aSecondTryAsksTheRadiosOfTheSameFewSongsAgain() = runBlocking {
        played("aaaaaaaaaaa" to "Daft Punk", "bbbbbbbbbbb" to "Dua Lipa")
        val feed = FeedSongs(c)
        feed.more(emptySet())
        assertEquals(2, radiosAskedFor().size)
        feed.more(emptySet())
        assertEquals("the second try asked again: $asked", 4, radiosAskedFor().size)
    }

    @Test fun aNewListenerGetsYouTubeMusicsHomeSongsNotAnEmptyFeed() = runBlocking {
        browseSongs = listOf(
            "hhhhhhhhhh1" to "Home One|Artist A|3:30", "hhhhhhhhhh2" to "Home Two|Artist B|2:50",
            "hhhhhhhhhh3" to "Skit|Artist C|0:25", // under a minute: no card
        )
        val got = FeedSongs(c).more(emptySet()).map { it.id }
        assertEquals(why(), setOf("hhhhhhhhhh1", "hhhhhhhhhh2"), got.toSet())
        assertTrue("no radios without a seed", radiosAskedFor().isEmpty())
    }

    @Test fun whenTheRadiosGiveNothingHomeSongsFillIn() = runBlocking {
        played("aaaaaaaaaaa" to "Daft Punk")
        browseSongs = listOf("hhhhhhhhhh1" to "Home One|Artist A|3:30", "aaaaaaaaaaa" to "Title aaaaaaaaaaa|Daft Punk|4:00")
        val got = FeedSongs(c).more(emptySet()).map { it.id }
        assertEquals("the song they already played isn't new to them: " + why(), listOf("hhhhhhhhhh1"), got)
    }

    @Test fun whatFailsIsWrittenToTheLog() = runBlocking {
        played("aaaaaaaaaaa" to "Daft Punk")
        FeedSongs(c).more(emptySet())
        val warned = ShadowLog.getLogs().filter { it.tag == "PrismFeed" && it.type == android.util.Log.WARN }.map { it.msg }
        assertTrue("logged: $warned", warned.any { "radio of aaaaaaaaaaa failed" in it })
        assertFalse(warned.isEmpty())
    }

    /** Found on the A16 (14 Dec): one liked song that can't have a radio (a file on the phone) kept the plays out as seeds. */
    @Test fun aLikedFileOnThePhoneDoesNotKeepThePlayedSongsOut() = runBlocking {
        c.db.songs().upsert(song("local:1", "Someone").copy(liked = true))
        played("aaaaaaaaaaa" to "Daft Punk")
        FeedSongs(c).more(emptySet())
        assertTrue("the played song's radio was asked: " + why(), radiosAskedFor().any { "aaaaaaaaaaa" in it })
    }

    private fun list(title: String, vararg ids: Pair<String, String>) =
        c.prismLibrary.create(title, ids.map { (id, artist) -> com.prism.music.data.model.Song(id, "Title $id", listOf(com.prism.music.data.model.ArtistRef(artist)), durationSec = 200) })

    private fun radioOf(id: String) = radiosAskedFor().any { id in it }

    /** I401: one old like was the whole taste: plays and the listener's own playlists now have their share. */
    @Test fun likesPlaysAndPlaylistsEachSeedARadio() = runBlocking {
        c.db.songs().upsert(song("lllllllllll", "Old Like").copy(liked = true))
        played("aaaaaaaaaaa" to "Daft Punk")
        list("Mine", "ppppppppppp" to "Listed Artist")
        FeedSongs(c).more(emptySet())
        assertTrue("radios asked: $asked", radioOf("lllllllllll") && radioOf("aaaaaaaaaaa") && radioOf("ppppppppppp"))
    }

    @Test fun aHugePlaylistDoesNotTakeOverThePlaylistsShare() = runBlocking {
        list("Huge", *Array(60) { "huge%07d".format(it) to "Artist $it" })
        list("Small", "sssssssssss" to "Small Artist")
        FeedSongs(c).more(emptySet())
        assertEquals("$asked", 3, radiosAskedFor().size)
        assertTrue("the small playlist has its turn: $asked", radioOf("sssssssssss"))
    }

    /** #878: the first card is there as soon as one radio answers, not after the slowest one. */
    @Test fun theFirstCardComesBeforeTheSlowestRadio() = runBlocking {
        played("aaaaaaaaaaa" to "Daft Punk", "bbbbbbbbbbb" to "Dua Lipa")
        val shown = java.util.concurrent.CountDownLatch(1)
        var whileWaiting = false
        fun radio(id: String) = """{"contents":{"playlistPanelRenderer":{"contents":[{"playlistPanelVideoRenderer":{"videoId":"$id",
            "title":{"runs":[{"text":"New $id"}]},"longBylineText":{"runs":[{"text":"Artist $id"}]},"lengthText":{"runs":[{"text":"3:00"}]}}}]}}}"""
        answer = { req, sent ->
            when {
                !req.url.encodedPath.endsWith("/next") -> null
                "aaaaaaaaaaa" in sent -> radio("fffffffffff")
                else -> { whileWaiting = shown.await(5, java.util.concurrent.TimeUnit.SECONDS); radio("ggggggggggg") }
            }
        }
        val first = java.util.Collections.synchronizedList(mutableListOf<String>())
        val rest = FeedSongs(c).more(emptySet(), first = { first += it.id; shown.countDown() }).map { it.id }
        assertTrue("the card came while the other radio was still out: " + why(), whileWaiting)
        assertEquals(listOf("fffffffffff"), first.toList())
        assertEquals("the rest doesn't repeat it", listOf("ggggggggggg"), rest)
    }

    private fun online() {
        val cm = RuntimeEnvironment.getApplication().getSystemService(android.net.ConnectivityManager::class.java)
        val caps = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        org.robolectric.Shadows.shadowOf(caps).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
        org.robolectric.Shadows.shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    /** #878: the heat curve and the lyrics are waited for side by side. */
    @Test fun aCardsHeatAndLyricsAreAskedSideBySide() = runBlocking {
        online()
        val lyricsAsked = java.util.concurrent.CountDownLatch(1)
        var sideBySide = false
        answer = { req, sent ->
            // The heat curve is the web client's request; YouTube Music's and LRCLIB's are the lyrics'.
            val heat = req.url.encodedPath.endsWith("/next") && "\"clientName\":\"WEB\"" in sent && "hhhhhhhhhhh" in sent
            if (heat) sideBySide = lyricsAsked.await(3, java.util.concurrent.TimeUnit.SECONDS)
            else if ("lrclib" in req.url.host || "hhhhhhhhhhh" in sent) lyricsAsked.countDown()
            if (heat) "{}" else null
        }
        c.bestParts.feedStartMs(com.prism.music.data.model.Song("hhhhhhhhhhh", "Heat", listOf(com.prism.music.data.model.ArtistRef("A")), durationSec = 200), fetch = true)
        assertTrue("the lyrics were asked for while the heat curve was out: " + why(), sideBySide)
    }

    /** Found on the A16 (14 Dec): signed out, Home's first page gave no songs; the next page has them. */
    @Test fun homeSongsOnItsSecondPageStillFillTheFeed() = runBlocking {
        songsOnSecondPage = true
        browseSongs = listOf("hhhhhhhhhh1" to "Home One|Artist A|3:30")
        val got = FeedSongs(c).more(emptySet()).map { it.id }
        assertEquals(why(), listOf("hhhhhhhhhh1"), got)
    }

    /** The radios gave songs, but every one was passed over: the feed still isn't left empty. */
    @Test fun whenEveryRadioSongIsPassedOverHomeSongsFillIn() = runBlocking {
        played("aaaaaaaaaaa" to "Daft Punk")
        val short = """{"playlistPanelVideoRenderer":{"videoId":"sssssssssss","title":{"runs":[{"text":"Skit"}]},
            "longBylineText":{"runs":[{"text":"Artist S"}]},"lengthText":{"runs":[{"text":"0:20"}]}}}"""
        answer = { req, _ -> if (req.url.encodedPath.endsWith("/next")) """{"contents":{"playlistPanelRenderer":{"contents":[$short]}}}""" else null }
        browseSongs = listOf("hhhhhhhhhh1" to "Home One|Artist A|3:30")
        val got = FeedSongs(c).more(emptySet()).map { it.id }
        assertEquals(why(), listOf("hhhhhhhhhh1"), got)
    }
}
