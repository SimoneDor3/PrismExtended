package desktop.ui.podcasts

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.podcast.NewEpisodes
import com.prism.music.data.podcast.RssPodcasts
import com.prism.music.data.podcast.song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.HomeSectionConfig
import com.prism.music.data.prefs.HomeSections
import desktop.podcasts.DesktopPodcasts
import desktop.podcasts.PodcastSource
import desktop.ui.screens.HomeBlock
import desktop.ui.screens.homeBlocks
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** New episodes, Top shows, genres and the directory's search results on Windows, with made-up answers (no network). */
class PodcastDiscoverUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private fun date(daysAgo: Long) = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC).minusDays(daysAgo))

    /** Seven episodes, a day apart from today, and one a month old. */
    private val feed = """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0"><channel><title>Made-Up Dispatch</title>""" +
        ((0L..6L) + 30L).joinToString("") { "<item><guid>e$it</guid><title>Episode $it</title><enclosure url=\"https://example.invalid/$it.mp3\" type=\"audio/mpeg\" length=\"1\" /><pubDate>${date(it)}</pubDate></item>" } +
        "</channel></rss>"
    private val genres = """{"26":{"id":"26","name":"Podcasts","subgenres":{"1502":{"id":"1502","name":"Leisure","subgenres":{"1511":{"id":"1511","name":"Video Games"}}},"1487":{"id":"1487","name":"History"}}}}"""
    private val chart = """{"feed":{"entry":[{"id":{"attributes":{"im:id":"11"}}}]}}"""
    private val shows = """{"results":[{"collectionId":11,"collectionName":"Harbor Stories","artistName":"A host","feedUrl":"https://example.invalid/harbor.xml"}]}"""

    /** [before] runs ahead of each answer, to hold one back; [feedNow] is what the feeds say. */
    private fun client(directoryUp: Boolean = true, feedNow: () -> String = { feed }, before: (okhttp3.HttpUrl) -> Unit = {}) = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url
        before(url)
        val apple = url.host == "itunes.apple.com"
        val body = when {
            !apple -> feedNow()
            "genres" in url.encodedPath -> genres
            "toppodcasts" in url.encodedPath -> chart
            else -> shows
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (apple && !directoryUp) 503 else 200).message("x")
            .body(body.toResponseBody("text/plain".toMediaType())).build()
    }.build()

    private val youtubes = Song("yt-1", "From YouTube", listOf(ArtistRef("A show")), isEpisode = true)
    private val source = object : PodcastSource by PodcastSource.None {
        override suspend fun newEpisodes() = listOf(youtubes)
    }

    private fun shown(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun page(podcasts: DesktopPodcasts, onNavigate: (Route) -> Unit = {}, onPlay: (Song) -> Unit = {}) = rule.setContent {
        PrismDesktopTheme { PodcastsScreen(podcasts, signedIn = false, currentSongId = null, onPlayEpisode = onPlay, onNavigate = onNavigate) }
    }

    @Test fun newEpisodesAreTheFeedsThenYouTubesWithoutThePlayed() = runBlocking {
        val podcasts = DesktopPodcasts(tmp.root, source, feedClient = client())
        podcasts.rss.add("https://example.invalid/dispatch.xml")
        podcasts.refreshNewEpisodes("me").join()
        val all = podcasts.newEpisodes.first()
        assertEquals((0..6).map { "Episode $it" } + "From YouTube", all.map { it.title })
        podcasts.progress.markPlayed(all[0].id)
        assertEquals("Episode 1", podcasts.newEpisodes.first().first().title)
    }

    @Test fun signedOutYouTubeIsNotAsked() = runBlocking {
        val podcasts = DesktopPodcasts(tmp.root, source, feedClient = client())
        podcasts.refreshNewEpisodes(null).join()
        assertTrue(podcasts.newEpisodes.first().isEmpty())
    }

    @Test fun aShowAddedAfterTheListWasReadIsInItAndLeavesWithIt() = runBlocking {
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client())
        podcasts.refreshNewEpisodes(null).join()
        val show = podcasts.rss.add("https://example.invalid/dispatch.xml")
        assertEquals("Episode 0", podcasts.newEpisodes.first().firstOrNull()?.title)
        podcasts.rss.remove(show.id)
        assertTrue(podcasts.newEpisodes.first().isEmpty())
    }

    @Test fun signingInAndOutAsksYouTubeAgainAtOnce() = runBlocking {
        val podcasts = DesktopPodcasts(tmp.root, source, feedClient = client())
        podcasts.refreshNewEpisodes(null).join()
        podcasts.refreshNewEpisodes("me").join()
        assertEquals(listOf("yt-1"), podcasts.newEpisodes.first().map { it.id })
        podcasts.refreshNewEpisodes(null).join()
        assertTrue(podcasts.newEpisodes.first().isEmpty())
    }

    @Test fun anotherAccountsEpisodesNeverShow() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var asked = 0
        val slowSecond = object : PodcastSource by PodcastSource.None {
            override suspend fun newEpisodes(): List<Song> { if (asked++ > 0) gate.await(); return listOf(youtubes.copy(id = "yt-$asked")) }
        }
        val podcasts = DesktopPodcasts(tmp.root, slowSecond, feedClient = client())
        podcasts.refreshNewEpisodes("a").join()
        assertEquals(listOf("yt-1"), podcasts.newEpisodes.first().map { it.id })
        val second = podcasts.refreshNewEpisodes("b")
        withTimeout(5_000) { podcasts.newEpisodes.first { it.isEmpty() } }
        gate.complete(Unit)
        second.join()
        assertEquals(listOf("yt-2"), podcasts.newEpisodes.first().map { it.id })
    }

    /** The shows' file as it was hours ago, so their feeds are asked again. */
    private fun aged(dir: File) = File(dir, RssPodcasts.DIR).walk().filter { it.extension == "json" }.forEach { f ->
        f.writeText(f.readText().replace(Regex("\"refreshedAt\":\\d+"), "\"refreshedAt\":1"))
    }

    @Test fun youTubesDontWaitForASlowFeedAndSigningOutTakesThemAtOnce() = runBlocking {
        DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client()).rss.add("https://example.invalid/dispatch.xml")
        aged(tmp.root)
        val gate = CountDownLatch(1)
        val feeds = AtomicInteger()
        val podcasts = DesktopPodcasts(tmp.root, source, feedClient = client(before = { feeds.incrementAndGet(); gate.await(20, TimeUnit.SECONDS) }))
        try {
            podcasts.refreshNewEpisodes("me")
            withTimeout(5_000) { podcasts.newEpisodes.first { l -> l.any { it.id == "yt-1" } } }
            podcasts.refreshNewEpisodes(null)
            withTimeout(5_000) { podcasts.newEpisodes.first { l -> l.none { it.id == "yt-1" } } }
            assertEquals("the feed was still being read", 1, feeds.get())
        } finally { gate.countDown() }
    }

    @Test fun aFailedAnswerIsAskedForAgainSoonAndTheFeedsAreNot() = runBlocking {
        DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client()).rss.add("https://example.invalid/dispatch.xml")
        aged(tmp.root)
        var asked = 0
        val feeds = AtomicInteger()
        val down = object : PodcastSource by PodcastSource.None {
            override suspend fun newEpisodes(): List<Song> { if (asked++ == 0) throw java.io.IOException("offline"); return listOf(youtubes) }
        }
        val rss = RssPodcasts(File(tmp.root, RssPodcasts.DIR), client(before = { feeds.incrementAndGet(); throw java.io.IOException("offline") }))
        var clock = System.currentTimeMillis()
        val list = NewEpisodes({ rss }, kotlinx.coroutines.flow.flowOf(emptySet()), { down.newEpisodes() }, { false }, now = { clock })
        list.refresh("me")
        list.refresh("me")
        assertEquals("not at once", 1, asked)
        clock += 31_000
        list.refresh("me")
        assertTrue(list.episodes.first().any { it.id == "yt-1" })
        clock += 60_000
        list.refresh("me")
        assertEquals("answered, so not asked again yet", 2, asked)
        assertEquals("a feed that's down waits its half hour", 1, feeds.get())
    }

    @Test fun theEpisodeStartedMeanwhileOutlivesItsFeed() = runBlocking {
        var now = feed
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client(feedNow = { now }))
        val old = podcasts.addShow("https://example.invalid/dispatch.xml").episodes.last()
        now = feed.replace(Regex("<item><guid>e30<.*?</item>"), "")
        podcasts.playing = { old.id }
        podcasts.addShow("https://example.invalid/dispatch.xml")
        assertEquals(old.audioUrl, podcasts.rss.audioUrl(old.id))
    }

    @Test fun twoChannelsOfOneNameAreTwoAccounts() {
        val one = AppSettings(cookie = "SAPISID=x", accountName = "Same", dataSyncId = "1")
        assertEquals(null, NewEpisodes.accountKey(AppSettings()))
        assertTrue(NewEpisodes.accountKey(one) != NewEpisodes.accountKey(one.copy(dataSyncId = "2")))
        assertEquals("its email filled in", NewEpisodes.accountKey(one), NewEpisodes.accountKey(one.copy(accountEmail = "a@example.invalid")))
    }

    @Test fun makingTheListDoesntReadTheShows() {
        var read = false
        NewEpisodes({ read = true; error("read") }, kotlinx.coroutines.flow.flowOf(emptySet()), { emptyList() }, { false }).episodes
        assertTrue(!read)
    }

    @Test fun leavingThePageDoesntCutTheRefreshShort() {
        val gate = CompletableDeferred<Unit>()
        val slow = object : PodcastSource by PodcastSource.None {
            override suspend fun newEpisodes(): List<Song> { gate.await(); return listOf(youtubes) }
        }
        val podcasts = DesktopPodcasts(tmp.root, slow, feedClient = client())
        var on by mutableStateOf(true)
        rule.setContent { PrismDesktopTheme(settings = AppSettings(cookie = "SAPISID=x")) { if (on) NewEpisodesSection("New", podcasts, {}, {}) } }
        rule.waitForIdle()
        on = false
        rule.waitForIdle()
        gate.complete(Unit)
        runBlocking { withTimeout(5_000) { podcasts.newEpisodes.first { it.isNotEmpty() } } }
    }

    @Test fun addingAShowAlreadyHereKeepsAnEpisodeUnderWay() = runBlocking {
        var now = feed
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client(feedNow = { now }))
        val show = podcasts.addShow("https://example.invalid/dispatch.xml")
        val old = show.episodes.last()
        podcasts.progress.save(old.song(show), 600_000, 3_600_000)
        now = feed.replace(Regex("<item><guid>e30<.*?</item>"), "")
        val again = podcasts.addShow("https://example.invalid/dispatch.xml")
        assertEquals(old.id, again.episodes.last().id)
        assertEquals(old.audioUrl, podcasts.rss.audioUrl(old.id))
    }

    @Test fun theSixthEpisodeUnderWayIsStillInNewEpisodes() {
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client())
        val show = runBlocking { podcasts.rss.add("https://example.invalid/dispatch.xml") }
        show.episodes.take(6).forEach { podcasts.progress.save(it.song(show), 600_000, 3_600_000); Thread.sleep(5) }
        val sixth = podcasts.progress.inProgress.value.drop(5).single().song.id
        page(podcasts)
        rule.waitUntil(5_000) { shown("podcast_new_$sixth") }
    }

    @Test fun oneGenreAfterAnotherShowsTheSecondsShows() {
        val gate = CountDownLatch(1)
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client(before = { if ("1502" in it.toString()) gate.await(20, TimeUnit.SECONDS) }))
        var genre by mutableStateOf("1502")
        rule.setContent { PrismDesktopTheme { PodcastGenreScreen(genre, "", podcasts, onNavigate = {}) } }
        rule.waitForIdle()
        Thread.sleep(300)
        genre = "1487"
        rule.waitUntil(5_000) { shown("podcast_genre_show_11") }
        gate.countDown()
        Thread.sleep(500)
        rule.waitForIdle()
        assertTrue(shown("podcast_genre_show_11"))
    }

    @Test fun aFeedRefreshedMeanwhileDoesntStartTheSearchAgain() {
        val searches = AtomicInteger()
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client(before = { if (it.encodedPath == "/search") searches.incrementAndGet() }))
        val show = runBlocking { podcasts.rss.add("https://example.invalid/dispatch.xml") }
        page(podcasts)
        rule.onNodeWithTag("podcasts_search").performTextInput("harbor")
        rule.waitUntil(5_000) { shown("podcast_search_directory_apple:11") }
        runBlocking { podcasts.rss.refresh(show.id) }
        rule.waitForIdle()
        Thread.sleep(600)
        rule.waitForIdle()
        assertEquals(1, searches.get())
        assertTrue(shown("podcast_search_directory_apple:11"))
    }

    @Test fun youTubesResultsDontWaitForTheDirectory() {
        val gate = CountDownLatch(1)
        val quick = object : PodcastSource by PodcastSource.None {
            override suspend fun searchEpisodes(query: String) = listOf(youtubes)
        }
        page(DesktopPodcasts(tmp.root, quick, feedClient = client(before = { if (it.encodedPath == "/search") gate.await(20, TimeUnit.SECONDS) })))
        rule.onNodeWithTag("podcasts_search").performTextInput("harbor")
        try { rule.waitUntil(5_000) { shown("podcast_search_ep_yt-1") } } finally { gate.countDown() }
    }

    @Test fun theDirectorysResultsDontWaitForYouTube() {
        val stuck = object : PodcastSource by PodcastSource.None {
            override suspend fun searchShows(query: String) = kotlinx.coroutines.awaitCancellation()
        }
        page(DesktopPodcasts(tmp.root, stuck, feedClient = client()))
        rule.onNodeWithTag("podcasts_search").performTextInput("harbor")
        rule.waitUntil(5_000) { shown("podcast_search_directory_apple:11") }
    }

    @Test fun theDirectorysShowsAreThereThoughYouTubeCannotBeReached() {
        val down = object : PodcastSource by PodcastSource.None {
            override suspend fun searchShows(query: String) = throw java.io.IOException("offline")
            override suspend fun searchEpisodes(query: String) = throw java.io.IOException("offline")
        }
        page(DesktopPodcasts(tmp.root, down, feedClient = client()))
        rule.onNodeWithTag("podcasts_search").performTextInput("harbor")
        rule.waitUntil(5_000) { shown("podcast_search_directory_apple:11") }
        Thread.sleep(300)
        rule.waitForIdle()
        assertTrue(shown("podcast_search_directory_apple:11") && !shown("podcasts_search_error"))
    }

    @Test fun thePageListsFiveNewEpisodesAndTheRestOnAsking() {
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client())
        val show = runBlocking { podcasts.rss.add("https://example.invalid/dispatch.xml") }
        val ids = show.episodes.map { it.id }
        var played: Song? = null
        page(podcasts, onPlay = { played = it })
        rule.waitUntil(5_000) { shown("podcasts_new") }
        assertTrue(shown("podcast_new_${ids[4]}") && !shown("podcast_new_${ids[5]}"))
        rule.onNodeWithTag("podcasts_new_more").performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue(shown("podcast_new_${ids[6]}"))
        assertTrue("a month old isn't new", !shown("podcast_new_${ids[7]}"))
        rule.onNodeWithTag("podcast_new_${ids[0]}").performScrollTo().performClick()
        assertEquals(ids[0], played?.id)
    }

    @Test fun aTopShowIsAddedByItsFeed() {
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client())
        var went: Route? = null
        page(podcasts, onNavigate = { went = it })
        rule.waitUntil(5_000) { shown("podcasts_top_apple:11") }
        rule.onNodeWithTag("podcasts_top_apple:11").performScrollTo().performClick()
        rule.onNodeWithText("https://example.invalid/harbor.xml").assertIsDisplayed()
        rule.onNodeWithTag("rss_add_confirm").performClick()
        rule.waitUntil(5_000) { went is Route.Podcast }
        assertEquals("https://example.invalid/harbor.xml", podcasts.rss.shows.value.single().feedUrl)
    }

    @Test fun aGenreTileOpensItsPage() {
        var went: Route? = null
        page(DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client()), onNavigate = { went = it })
        rule.waitUntil(5_000) { shown("podcast_genre_1502") }
        rule.onNodeWithTag("podcast_genre_1502").performScrollTo().performClick()
        assertEquals(Route.PodcastGenre("1502", "Leisure"), went)
    }

    @Test fun theGenrePageHasItsKindsAndShows() {
        rule.setContent { PrismDesktopTheme { PodcastGenreScreen("1502", "Leisure", DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client()), onNavigate = {}) } }
        rule.waitUntil(5_000) { shown("podcast_genre_show_11") && shown("podcast_genre_1511") }
    }

    @Test fun searchFindsTheDirectorysShowsAndGenresByName() {
        page(DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client()))
        rule.onNodeWithTag("podcasts_search").performTextInput("video games")
        rule.waitUntil(5_000) { shown("podcast_search_directory_apple:11") && shown("podcast_genre_1511") }
    }

    @Test fun anUnreachableDirectoryLeavesThePageAsItWas() {
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client(directoryUp = false))
        runBlocking { podcasts.rss.add("https://example.invalid/dispatch.xml") }
        page(podcasts)
        rule.waitUntil(5_000) { shown("podcasts_new") }
        assertTrue(!shown("podcasts_top") && !shown("podcasts_genres"))
    }

    @Test fun homePlacesNewEpisodesOnceAdded() {
        val s = AppSettings().let { it.copy(home = it.home.copy(layout = listOf(HomeSectionConfig(HomeSections.NEW_EPISODES, "New episodes"))), autoAddSections = false) }
        assertTrue(homeBlocks(s, emptyList(), null).single() is HomeBlock.NewEpisodes)
    }
}
