package desktop.ui.input

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.IntSize
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import desktop.player.FileSource
import desktop.ui.PrismDesktopShell
import desktop.ui.debug.FakePlayer
import desktop.ui.state.DesktopNavigator
import desktop.ui.state.Route
import desktop.ui.state.SearchSections
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import desktop.video.LocalMusicVideos
import desktop.video.MusicVideos
import desktop.video.TestMedia
import desktop.video.VideoSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The 1.9.1 check: the shortcuts work without a click first, and Esc leaves the video's full screen before the player. */
@OptIn(ExperimentalTestApi::class)
class ShellFocusTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val player = FakePlayer.withDemoQueue()
    private val nav = DesktopNavigator()

    @After fun end() = scope.cancel()

    private fun show(playerOpen: Boolean, videos: MusicVideos? = null, width: Int = 1024) = rule.setContent {
        PrismDesktopTheme {
            val real = LocalWindowInfo.current
            val info = remember { object : WindowInfo by real { override val containerSize = IntSize(width, 700) } }
            CompositionLocalProvider(LocalMusicVideos provides videos, LocalWindowInfo provides info) {
                PrismDesktopShell(
                    player = player, searchSource = SearchSource { SearchSections() }, navigator = nav, initialFullPlayerOpen = playerOpen,
                    settingsContent = { _, _ -> BasicTextField("", {}, Modifier.testTag("a_field")) },
                )
            }
        }
    }

    /** As the keyboard does it: to whatever has the focus, no node picked and focused by the test. */
    private fun press(key: Key) {
        rule.onRoot().performKeyInput { pressKey(key) }
        rule.waitForIdle()
    }

    private fun settle() { rule.mainClock.advanceTimeBy(500); rule.waitForIdle() }
    private fun playerOpen() = rule.onAllNodesWithTag("full_player_view").fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theKeysWorkAsPrismOpens() {
        show(playerOpen = false)
        settle()
        player.setVolume(0.4f)
        press(Key.M)
        assertEquals(0f, player.state.value.volume, 0.0001f)
    }

    @Test
    fun theKeysWorkAfterThePlayerIsClosed() {
        show(playerOpen = true)
        settle()
        rule.onNodeWithTag("full_player_close").performClick()
        settle()
        assertTrue("closed", !playerOpen())
        player.setVolume(0.4f)
        press(Key.M)
        assertEquals(0f, player.state.value.volume, 0.0001f)
    }

    @Test
    fun aFieldKeepsTheFocusItHas() {
        show(playerOpen = false)
        settle()
        rule.runOnIdle { nav.navigate(Route.Settings()) }
        rule.onNodeWithTag("a_field").performClick()
        settle()
        rule.onNodeWithTag("a_field").assertIsFocused()
    }

    @Test
    fun theKeysWorkAfterAFocusedFieldGoesAway() {
        show(playerOpen = false)
        settle()
        rule.runOnIdle { nav.navigate(Route.Settings()) }
        rule.onNodeWithTag("a_field").performClick()
        settle()
        rule.runOnIdle { nav.navigate(Route.Home) }
        settle()
        player.setVolume(0.4f)
        press(Key.M)
        assertEquals(0f, player.state.value.volume, 0.0001f)
    }

    /** The narrow window's search is a popup: it closes with the search, and the keys are the shortcuts' again. */
    @Test
    fun theKeysWorkAfterASearchFromTheRail() {
        show(playerOpen = false, width = 700)
        settle()
        rule.onNodeWithTag("sidebar_search_button").performClick()
        settle()
        rule.onNodeWithTag("sidebar_search_input").performTextInput("made-up song")
        rule.onNodeWithTag("sidebar_search_input").performImeAction()
        settle()
        player.setVolume(0.4f)
        press(Key.M)
        assertEquals(0f, player.state.value.volume, 0.0001f)
    }

    /** Tab and Shift+Tab only stop at something to press or type in, never at the window itself. */
    @Test
    fun tabNeverStopsAtTheWindowItself() {
        show(playerOpen = false)
        settle()
        fun stop(): String {
            val focused = rule.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Focused, true)).fetchSemanticsNodes()
            val real = focused.any { it.config.getOrNull(SemanticsActions.OnClick) != null || it.config.getOrNull(SemanticsActions.SetText) != null || it.config.getOrNull(SemanticsActions.SetProgress) != null }
            return if (real) "a control" else "nothing to press (${focused.size} focused)"
        }
        press(Key.Tab)
        assertEquals("a control", stop())
        repeat(4) {
            rule.onRoot().performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
            rule.waitForIdle()
            assertEquals("Shift+Tab ${it + 1}", "a control", stop())
        }
    }

    @Test
    fun escLeavesTheVideosFullScreenFirst() {
        val videos = MusicVideos(null, { null }, OkHttpClient(), OkHttpClient(), tmp.root, scope, { AppSettings() })
            .also { v -> v.opener = { id -> VideoSource.Reader("video $id") { FileSource(TestMedia.mp4) } } }
        videos.follow(Song("vid1", "Made-up video", isVideo = true))
        show(playerOpen = true, videos)
        videos.setMode(true)
        rule.waitUntil(10_000) { videos.video.value != null }
        videos.show(MusicVideos.Where.FULL_WINDOW)
        settle()
        press(Key.Escape)
        assertEquals("the video is back in the player", MusicVideos.Where.PLAYER, videos.where.value)
        assertTrue("and the player is still open", playerOpen())
        press(Key.Escape)
        assertTrue("the next Esc closes it", !playerOpen())
    }

    @Test
    fun closingThePlayerLeavesTheFullScreenToo() {
        val videos = MusicVideos(null, { null }, OkHttpClient(), OkHttpClient(), tmp.root, scope, { AppSettings() })
        show(playerOpen = true, videos)
        videos.show(MusicVideos.Where.FULL_WINDOW)
        settle()
        rule.runOnIdle { nav.navigate(Route.Settings()) }
        settle()
        if (playerOpen()) press(Key.Escape)
        settle()
        assertEquals(MusicVideos.Where.PLAYER, videos.where.value)
    }
}
