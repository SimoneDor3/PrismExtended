package desktop.ui.live

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.prefs.AppSettings
import com.prism.music.sync.live.LiveKind
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveState
import com.prism.music.sync.live.LiveWhy
import com.prism.music.tr
import com.prism.music.ui.components.LocalHiddenByPlayer
import desktop.player.PlayerState
import desktop.ui.PrismDesktopShell
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.debug.FakePlayer
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.mini.MiniPlayerContent
import desktop.ui.player.PlayerTestKit
import desktop.ui.screens.PlayerPageMemory
import desktop.ui.state.SearchSections
import desktop.ui.state.SearchSource
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** 1.9.1 (I379): the window with what the paired phone plays, over a [FakeLive]: the bar, the full player, the keys. */
@OptIn(ExperimentalTestApi::class)
internal class LiveViewUiTest {
    @get:Rule val rule = createComposeRule()

    private val remote = FakeLive()
    private val mine = PlayerState(queue = listOf(PlayerTestKit.songA, PlayerTestKit.songB), index = 0, durationMs = 200_000, positionMs = 3_000)
    private lateinit var player: FakePlayer
    private var live: LiveScreens? = null
    /** The switch in Settings. */
    private var on by mutableStateOf(true)
    private var hidden by mutableStateOf(false)
    private var pageMemory = true

    @Before fun keep() { pageMemory = PlayerPageMemory.lyricsOpen; PlayerPageMemory.lyricsOpen = true }
    @After fun back() { PlayerPageMemory.lyricsOpen = pageMemory }

    private fun show(here: PlayerState = PlayerState(), settings: AppSettings = AppSettings().copy(reduceMotion = true, miniPrevButton = true), width: Int = 1200) {
        player = FakePlayer(here)
        val images = PlayerTestKit.imageLoader()
        val shown = MutableStateFlow(true)
        rule.setContent {
            live = rememberLiveScreens(if (on) remote else null, player.state, shown)
            CompositionLocalProvider(LocalDesktopImageLoader provides images, LocalHiddenByPlayer provides { hidden }) {
                PrismDesktopTheme(settings = settings) {
                    PrismDesktopShell(
                        player = player, searchSource = SearchSource { SearchSections() }, lyricsLoader = LyricsLoader { PlayerTestKit.lyrics },
                        live = live, modifier = Modifier.size(width.dp, 760.dp),
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun says(s: LiveState) { remote.state.value = s; rule.waitForIdle() }
    private fun there(tag: String) = rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun click(tag: String) { rule.onNodeWithTag(tag, useUnmergedTree = true).performClick(); rule.waitForIdle() }
    private fun title() = rule.onNodeWithTag("player_bar_title", useUnmergedTree = true)

    // ------------------------------------------------------------ The bar

    @Test fun thePhonesSongInTheBarWithItsOwnButtons() {
        show()
        says(LiveState.Elsewhere(LiveKit.now()))
        title().assertTextEquals("Northern Lights")
        rule.onNodeWithText(tr(R.string.playing_on, "Ada's phone"), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("player_bar_position", useUnmergedTree = true).assertTextEquals("0:10")
        for (tag in listOf("player_bar_prev", "player_bar_play_pause", "player_bar_next", "player_bar_mute")) click(tag)
        rule.onNodeWithTag("player_bar_seek", useUnmergedTree = true).performTouchInput { click(center) }
        rule.waitForIdle()
        assertEquals(listOf("previous", "pause", "next", "volume 0", "seek 100000"), remote.asked)
        for (tag in listOf("player_bar_shuffle", "player_bar_repeat", "player_bar_artist", "player_bar_menu")) assertFalse(tag, there(tag))
        assertNull("this computer's player was left alone", player.state.value.current)
    }

    @Test fun thisComputersOwnBarIsAsItWas() {
        show(mine)
        for (tag in listOf("player_bar_shuffle", "player_bar_repeat", "player_bar_artist", "player_bar_like", "player_bar_volume", "player_bar_duration")) assertTrue(tag, there(tag))
        for (tag in listOf(LiveTags.LINE, LiveTags.ALSO, LiveTags.PLAY_HERE)) assertFalse(tag, there(tag))
    }

    @Test fun aFileOnThePhoneAndAStation() {
        show()
        says(LiveState.Elsewhere(LiveKit.now(LiveKit.file, volume = null)))
        title().assertTextEquals("Demo take 3")
        for (tag in listOf("player_bar_like", "player_bar_mute", "player_bar_volume")) assertFalse(tag, there(tag))
        says(LiveState.Elsewhere(LiveKit.now(LiveKit.song.copy(title = "Night Radio", kind = LiveKind.STATION), length = 0)))
        assertFalse("no length is made up", there("player_bar_duration"))
        rule.onNodeWithTag("player_bar_seek", useUnmergedTree = true).performTouchInput { click(center) }
        rule.waitForIdle()
        assertEquals(emptyList<String>(), remote.asked)
    }

    @Test fun playingHereTakesTheBarAndOneLineOpensThePhones() {
        show(mine)
        says(LiveState.Elsewhere(LiveKit.now()))
        title().assertTextEquals("Northern Lights")
        rule.runOnIdle { player.play() }
        title().assertTextEquals("Paper Harbor")
        says(LiveState.Also(LiveKit.now()))
        title().assertTextEquals("Paper Harbor")
        rule.onNodeWithText(tr(R.string.live_playing_too, "Ada's phone"), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag(LiveTags.ALSO, useUnmergedTree = true)
            .assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
        click(LiveTags.ALSO)
        rule.onNodeWithTag("full_player_title", useUnmergedTree = true).assertTextEquals("Northern Lights")
        assertTrue(player.state.value.playing)
        // It stops playing there: its player closes, and the line is gone.
        says(LiveState.None)
        rule.waitUntil(5_000) { !there("full_player_view") }
        assertFalse(there(LiveTags.ALSO))
        title().assertTextEquals("Paper Harbor")
    }

    @Test fun switchedOffNothingOfThePhoneIsThere() {
        show()
        says(LiveState.Elsewhere(LiveKit.now()))
        click("player_bar_cover")
        assertTrue(there("full_player_view"))
        rule.runOnIdle { on = false }
        rule.waitForIdle()
        assertNull("nothing is kept", live)
        assertFalse(there("full_player_view") || there(LiveTags.LINE))
        assertEquals("nobody follows the link", 0, remote.state.subscriptionCount.value)
    }

    // ------------------------------------------------------------ The full player

    @Test fun thePhonesFullPlayer() {
        show(settings = AppSettings().copy(reduceMotion = true, hideVolumeBar = false).let { it.copy(player = it.player.copy(shuffleRepeat = true)) })
        says(LiveState.Elsewhere(LiveKit.now()))
        click("player_bar_cover")
        rule.onNodeWithTag("full_player_title", useUnmergedTree = true).assertTextEquals("Northern Lights")
        rule.onNodeWithText(tr(R.string.live_up_next, "Ada's phone"), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag(LiveTags.LINE, useUnmergedTree = true).assertIsDisplayed()
        rule.waitUntil(5_000) { there("lyrics_synced") }
        for (tag in listOf("full_player_menu", "full_player_shuffle", "full_player_repeat", "queue_tab_about", "queue_tab_related", "queue_remove_0", "queue_drag_0", "start_radio"))
            assertFalse(tag, there(tag))
        assertTrue(there("full_player_volume") && there("full_player_like"))
        click("full_player_next"); click("full_player_play_pause"); click("queue_item_1")
        rule.onNodeWithText("And the night writes it down").performClick()
        rule.waitForIdle()
        assertEquals(listOf("next", "pause", "coming 1 Slow Light", "seek 17000"), remote.asked)
        click("full_player_close")
        assertFalse(there("full_player_view"))
        assertTrue(there("player_bar"))
    }

    @Test fun nothingNextAndNoLength() {
        show()
        says(LiveState.Elsewhere(LiveKit.now(LiveKit.song.copy(kind = LiveKind.STATION), length = 0, coming = emptyList(), volume = null)))
        click("player_bar_queue")
        rule.onNodeWithText(tr(R.string.live_nothing_next), useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("full_player_time_elapsed", useUnmergedTree = true).assertTextEquals("0:10")
        assertFalse(there("full_player_time_right") || there("full_player_volume"))
        rule.onNodeWithTag("full_player_progress", useUnmergedTree = true).performTouchInput { click(center.copy(y = 6f)) }
        rule.waitForIdle()
        assertEquals(emptyList<String>(), remote.asked)
    }

    @Test fun playHereShowsItsWayThenThisComputersPlayerTakesOver() {
        show()
        says(LiveState.Elsewhere(LiveKit.now()))
        click("player_bar_cover")
        remote.moving = CompletableDeferred()
        // (The little wheel, then this computer's own playing lyrics, never come to rest: the test's clock is moved by hand.)
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag(LiveTags.PLAY_HERE).performClick()
        rule.mainClock.advanceTimeBy(200)
        rule.onNodeWithTag(LiveTags.PLAY_HERE).assertIsNotEnabled()
        rule.onNodeWithText(tr(R.string.live_moving), useUnmergedTree = true).assertIsDisplayed()
        rule.runOnUiThread { player.playQueue(listOf(PlayerTestKit.songB), 0) }
        rule.mainClock.advanceTimeBy(200)
        rule.onNodeWithTag("full_player_title", useUnmergedTree = true).assertTextEquals("Northern Lights")
        remote.moving!!.complete(LiveResult.Done)
        rule.mainClock.advanceTimeBy(200)
        remote.state.value = LiveState.None
        rule.mainClock.advanceTimeBy(3_000)
        assertTrue("the player stays open, now this computer's own", there("full_player_view"))
        rule.onNodeWithTag("full_player_title", useUnmergedTree = true).assertTextEquals("Glass Orchard")
        assertFalse(there(LiveTags.PLAY_HERE))
        assertEquals(listOf("here"), remote.asked)
    }

    @Test fun playHereThatFailsSaysWhyAndStays() {
        show()
        says(LiveState.Elsewhere(LiveKit.now()))
        rule.mainClock.autoAdvance = false
        remote.answer = LiveResult.Failed(LiveWhy.STAYS)
        rule.onNodeWithTag(LiveTags.PLAY_HERE).performClick()
        rule.mainClock.advanceTimeBy(200)
        rule.onNodeWithTag("library_status_message", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.live_stays, "Ada's phone"), useUnmergedTree = true).assertIsDisplayed()
        rule.mainClock.advanceTimeBy(LiveScreens.SAID_MS + 500)
        assertFalse(there("library_status_message"))
        title().assertTextEquals("Northern Lights")
    }

    @Test fun openingThePhonesPlayerLeavesThisComputersPageMemory() {
        show()
        says(LiveState.Elsewhere(LiveKit.now()))
        click("player_bar_cover")
        click("full_player_button_lyrics")
        assertFalse(there("lyrics_synced"))
        assertTrue(PlayerPageMemory.lyricsOpen)
    }

    // ------------------------------------------------------------ Keys

    private fun keys() = rule.onNodeWithTag("full_player_view").requestFocus()

    @Test fun keysReachThePhoneOnlyWithNothingToPlayHere() {
        show()
        says(LiveState.Elsewhere(LiveKit.now()))
        click("player_bar_cover")
        keys().performKeyInput { pressKey(Key.Spacebar); withKeyDown(Key.CtrlLeft) { pressKey(Key.DirectionRight); pressKey(Key.DirectionUp) } }
        rule.waitForIdle()
        assertEquals(listOf("pause", "next", "volume 45"), remote.asked)
        keys().performKeyInput { pressKey(Key.Escape) }
        rule.waitForIdle()
        assertFalse(there("full_player_view"))
    }

    @Test fun keysAreThisComputersWhileItHasASong() {
        show(mine)
        says(LiveState.Elsewhere(LiveKit.now()))
        click("player_bar_cover")
        rule.onNodeWithTag("full_player_title", useUnmergedTree = true).assertTextEquals("Northern Lights")
        keys().performKeyInput { pressKey(Key.Spacebar) }
        rule.waitForIdle()
        assertEquals(emptyList<String>(), remote.asked)
        assertTrue(player.state.value.playing)
    }

    // ------------------------------------------------------------ Light

    @Test fun theTimeRunsOnlyWhileItPlaysInAWindowThatShows() {
        show()
        fun at() = live!!.away!!.position()
        rule.mainClock.autoAdvance = false
        remote.state.value = LiveState.Elsewhere(LiveKit.now(speed = 1f, at = 60_000))
        rule.mainClock.advanceTimeBy(100)
        fun shown() = rule.onNodeWithTag("player_bar_position", useUnmergedTree = true).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
        // The place is on the real clock, the drawing on the test's: what's drawn is its place from just before to just after.
        fun step(ms: Long): Set<String> { val from = at(); rule.mainClock.advanceTimeBy(ms); return (from / 1000..at() / 1000).map { "1:%02d".format(it - 60) }.toSet() }
        Thread.sleep(1_100)
        step(300).let { assertTrue("${shown()} of $it", shown() in it) }
        hidden = true; rule.mainClock.advanceTimeBy(100)
        val then = shown()
        Thread.sleep(1_100); rule.mainClock.advanceTimeBy(1_000)
        assertEquals("minimized, nothing is drawn", then, shown())
        hidden = false
        step(300).let { assertTrue("${shown()} of $it", shown() in it) }
        assertTrue(shown() != then)
        // Paused there, with the test's clock free to run: were anything ticking, it would never come to rest.
        remote.state.value = LiveState.Elsewhere(LiveKit.now(playing = false, at = 70_000))
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals("1:10", shown())
    }

    // ------------------------------------------------------------ The mini player

    @Test fun theMiniPlayerMirrorsTheBar() {
        var message by mutableStateOf<String?>(null)
        val did = mutableListOf<String>()
        remote.state.value = LiveState.Elsewhere(LiveKit.now(LiveKit.file))
        val here = MutableStateFlow(PlayerState())
        val shown = MutableStateFlow(true)
        rule.setContent {
            val l = rememberLiveScreens(remote, here, shown)!!
            val a = l.away!!
            PrismDesktopTheme {
                MiniPlayerContent(
                    a.state, false, onPrevious = a::previous, onTogglePlay = a::togglePlay, onNext = a::next, onToggleLike = { did += "like" }, onClose = {},
                    away = a, message = message,
                )
            }
        }
        rule.onNodeWithText("Demo take 3").assertIsDisplayed()
        rule.onNodeWithText(tr(R.string.playing_on, "Ada's phone"), useUnmergedTree = true).assertIsDisplayed()
        assertFalse("a file can't be liked", there("mini_like"))
        for (t in listOf("mini_prev", "mini_play_pause", "mini_next")) click(t)
        assertEquals(listOf("previous", "pause", "next"), remote.asked)
        message = tr(R.string.live_not_now)
        rule.onNodeWithText(tr(R.string.live_not_now), useUnmergedTree = true).assertIsDisplayed()
    }
}
