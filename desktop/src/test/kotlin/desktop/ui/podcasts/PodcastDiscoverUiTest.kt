package desktop.ui.podcasts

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
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.HomeSectionConfig
import com.prism.music.data.prefs.HomeSections
import desktop.podcasts.DesktopPodcasts
import desktop.podcasts.PodcastSource
import desktop.ui.screens.HomeBlock
import desktop.ui.screens.homeBlocks
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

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

    private fun client(directoryUp: Boolean = true) = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url
        val apple = url.host == "itunes.apple.com"
        val body = when {
            !apple -> feed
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
        podcasts.refreshNewEpisodes(signedIn = true, playing = null)
        val all = podcasts.newEpisodes.first()
        assertEquals((0..6).map { "Episode $it" } + "From YouTube", all.map { it.title })
        podcasts.progress.markPlayed(all[0].id)
        assertEquals("Episode 1", podcasts.newEpisodes.first().first().title)
    }

    @Test fun signedOutYouTubeIsNotAsked() = runBlocking {
        val podcasts = DesktopPodcasts(tmp.root, source, feedClient = client())
        podcasts.refreshNewEpisodes(signedIn = false, playing = null)
        assertTrue(podcasts.newEpisodes.first().isEmpty())
    }

    @Test fun aShowAddedAfterTheListWasReadIsInItAndLeavesWithIt() = runBlocking {
        val podcasts = DesktopPodcasts(tmp.root, PodcastSource.None, feedClient = client())
        podcasts.refreshNewEpisodes(signedIn = false, playing = null)
        val show = podcasts.rss.add("https://example.invalid/dispatch.xml")
        assertEquals("Episode 0", podcasts.newEpisodes.first().firstOrNull()?.title)
        podcasts.rss.remove(show.id)
        assertTrue(podcasts.newEpisodes.first().isEmpty())
    }

    @Test fun signingInAndOutAsksYouTubeAgainAtOnce() = runBlocking {
        val podcasts = DesktopPodcasts(tmp.root, source, feedClient = client())
        podcasts.refreshNewEpisodes(signedIn = false, playing = null)
        podcasts.refreshNewEpisodes(signedIn = true, playing = null)
        assertEquals(listOf("yt-1"), podcasts.newEpisodes.first().map { it.id })
        podcasts.refreshNewEpisodes(signedIn = false, playing = null)
        assertTrue(podcasts.newEpisodes.first().isEmpty())
    }

    @Test fun theDirectorysResultsDontWaitForYouTube() {
        val stuck = object : PodcastSource by PodcastSource.None {
            override suspend fun searchShows(query: String) = kotlinx.coroutines.awaitCancellation()
        }
        page(DesktopPodcasts(tmp.root, stuck, feedClient = client()))
        rule.onNodeWithTag("podcasts_search").performTextInput("harbor")
        rule.waitUntil(5_000) { shown("podcast_search_directory_apple:11") }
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
