package desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.model.Episode
import com.prism.music.data.model.PodcastPage
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.CrossfadeCurve
import com.prism.music.data.prefs.LyricsSource
import desktop.player.PlayerState
import desktop.player.TransitionBook
import desktop.player.TransitionPreview
import desktop.podcasts.DesktopPodcasts
import desktop.podcasts.PodcastSource
import desktop.ui.debug.FakePlayer
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.mix.MixItYourself
import desktop.ui.mix.TransitionEditorDialog
import desktop.ui.mix.TransitionEditorTags
import desktop.ui.mix.TransitionPair
import desktop.ui.player.AmbientScreen
import desktop.ui.player.AmbientTags
import desktop.ui.podcasts.PodcastShowScreen
import desktop.ui.podcasts.PodcastsScreen
import desktop.ui.state.SearchSections
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import desktop.video.SungLine
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** The 1.9.1 review findings around the player, the lyric lines, podcasts and Mix it yourself. Made-up songs. */
class ReviewFixesShellUiTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val lyrics = Lyrics(
        lines = listOf(LyricLine(0L, "First made-up line"), LyricLine(10_000L, "Second made-up line"), LyricLine(30_000L, "Third made-up line")),
        synced = true,
        source = LyricsSource.LRCLIB,
    )
    private val later = AppSettings().let { it.copy(behavior = it.behavior.copy(lyricsOffsetMs = 20_000)) }

    @Test
    fun whatAButtonSaysShowsOverTheFullPlayer() {
        rule.setContent {
            PrismDesktopTheme {
                PrismDesktopShell(player = FakePlayer.withDemoQueue(), searchSource = SearchSource { SearchSections() }, initialFullPlayerOpen = true)
            }
        }
        rule.waitForIdle()
        rule.runOnIdle { desktop.app.openFilesNoticeSink?.invoke("A made-up note") }
        rule.onNodeWithText("A made-up note").assertExists()
    }

    @Test
    fun ambientLyricsFollowTheTimingSettingAndNeverShowTheSongBefores() {
        fun state(id: String) = PlayerState(queue = listOf(Song(id, "Made-up $id", durationSec = 180)), index = 0, playing = true, positionMs = 15_000L, durationMs = 180_000L, volume = 0f)
        var now by mutableStateOf(state("a"))
        val gate = CompletableDeferred<Lyrics?>()
        val loader = LyricsLoader { if (it.id == "a") lyrics else gate.await() }
        rule.setContent {
            PrismDesktopTheme(settings = later) { AmbientScreen(state = now, lyricsLoader = loader, positionNow = { 15_000L }, onExit = {}) }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(AmbientTags.LYRIC).assertTextEquals("Third made-up line")
        now = state("b")
        rule.waitForIdle()
        rule.onNodeWithText("Third made-up line").assertDoesNotExist()
        gate.complete(null)
    }

    @Test
    fun theSungLineLeavesTheTimingToItsCallers() {
        // The full player and the video window add the lyric timing to the place they give it: added here too, it counted twice.
        rule.setContent { PrismDesktopTheme(settings = later) { SungLine(lyrics, { 15_000L }, reduceMotion = true) } }
        rule.waitForIdle()
        rule.onNodeWithText("Second made-up line").assertExists()
    }

    @Test
    fun aPodcastSearchThatCannotReachSaysSoAndTriesAgain() {
        var online = false
        val source = object : PodcastSource by PodcastSource.None {
            override suspend fun searchShows(query: String) = if (online) PodcastSource.None.searchShows(query) else throw IOException("offline")
            override suspend fun searchEpisodes(query: String) =
                if (online) listOf(Song("found", "Made-up episode", durationSec = 60, isEpisode = true)) else throw IOException("offline")
        }
        // The fork's directory is asked too: here it can't be reached either.
        val noDirectory = okhttp3.OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
        val podcasts = DesktopPodcasts(tmp.root, source, feedClient = noDirectory)
        rule.setContent {
            PrismDesktopTheme { PodcastsScreen(podcasts = podcasts, signedIn = false, currentSongId = null, onPlayEpisode = {}, onNavigate = {}) }
        }
        rule.onNodeWithTag("podcasts_search").performTextInput("made")
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag("podcasts_search_error")).fetchSemanticsNodes().isNotEmpty() }
        online = true
        rule.onNodeWithTag("podcasts_search_retry").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag("podcast_search_ep_found")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun moreEpisodesAsksAgainAfterAFailedLoad() {
        var asked = 0
        fun episode(id: String, title: String) = Episode(Song(id, title, durationSec = 60, isEpisode = true), null, null)
        val source = object : PodcastSource by PodcastSource.None {
            override suspend fun show(id: String) =
                PodcastPage(id, "Made-up show", null, null, null, listOf(episode("e1", "Harbor")), "next", null)
            override suspend fun more(token: String, show: com.prism.music.data.model.PodcastItem): Pair<List<Episode>, String?> {
                if (++asked == 1) throw IOException("offline")
                return listOf(episode("e2", "Alpine trains")) to null
            }
        }
        val podcasts = DesktopPodcasts(tmp.root, source)
        rule.setContent {
            PrismDesktopTheme {
                PodcastShowScreen(showId = "MPSPmadeup", initialTitle = "Made-up show", podcasts = podcasts, currentSongId = null,
                    onPlayEpisode = {}, onNavigate = {}, onBack = {})
            }
        }
        rule.onNodeWithTag("podcast_episode_search").performTextInput("Alpine")
        rule.waitUntil(5_000) { asked == 1 && rule.onAllNodes(androidx.compose.ui.test.hasTestTag("podcast_more_episodes")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("podcast_more_episodes").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag("podcast_ep_e2")).fetchSemanticsNodes().isNotEmpty() }
    }

    /** A handle moved after another change keeps that change. */
    @Test
    fun movingAHandleKeepsWhatWasChangedSince() {
        val book = TransitionBook(desktop.player.MixItYourselfTest.MemoryRows())
        val preview = TransitionPreview(desktop.player.CrossfadePlayerTest.SideOpener(emptyMap()), { error("nothing plays here") }, { 0f })
        // The rule resumes effects on the thread they waited on: the editor's reading waits until the dialog is drawn (the app comes back on its own thread).
        val drawn = java.util.concurrent.CountDownLatch(1)
        val mix = MixItYourself(book, scans = null, outline = { drawn.await(5, java.util.concurrent.TimeUnit.SECONDS); null }, preview = preview, curve = { CrossfadeCurve.EQUAL_POWER }, pauseQueue = { false }, resumeQueue = {})
        val pair = TransitionPair("PLmadeup", Song("a", "Made-up a", durationSec = 200), Song("b", "Made-up b", durationSec = 200))
        fun saved() = book.get("PLmadeup", "a", "b")
        fun press(share: Float) = rule.onNodeWithTag(TransitionEditorTags.OUT).performTouchInput {
            down(percentOffset(share, 0.5f))
            up()
        }
        rule.setContent { PrismDesktopTheme { TransitionEditorDialog(pair, mix, onClose = {}) } }
        rule.waitForIdle()
        drawn.countDown()
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasTestTag(TransitionEditorTags.OUT)).fetchSemanticsNodes().isNotEmpty() }
        press(0.5f)
        rule.waitUntil(5_000) { saved() != null }
        val first = saved()!!
        val style = com.prism.music.playback.TransitionStyle.offered.first { it != first.style }
        rule.onNodeWithTag(TransitionEditorTags.style(style)).performClick()
        rule.waitUntil(5_000) { saved()?.style == style }
        press(0.25f)
        rule.waitUntil(5_000) { saved()?.outMs != first.outMs }
        assertEquals(style, saved()!!.style)
    }
}
