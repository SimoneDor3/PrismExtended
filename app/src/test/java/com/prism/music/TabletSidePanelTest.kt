package com.prism.music

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.Song
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.player.NowPlayingScreen
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalWindowLayout
import com.prism.music.ui.theme.PrismTheme
import com.prism.music.ui.theme.WindowLayout
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * I444 (#891): on a tablet the player's right-hand pane can be closed (a tap on the tab it shows), and Prism remembers
 * closed, lyrics or queue the next time the player opens. Untouched, it is the lyrics pane as ever; phones keep theirs.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-land-mdpi")
class TabletSidePanelTest {
    @get:Rule val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer
    private var opening by mutableIntStateOf(0)

    private fun forget() = app.getSharedPreferences("player_page", Context.MODE_PRIVATE).edit().clear().commit()

    @Before fun setUp() {
        runBlocking { c.settings.editNow { it.clear() } }
        forget()
        player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
        c.player.playQueue(listOf(Song("tablet00001", "A made-up song", durationSec = 200)), 0, QueueSource(QueueKind.LIBRARY, "Songs"))
        c.player.refreshForTest()
    }

    @After fun tearDown() {
        c.player.testPlayer = null
        player.release()
        forget()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    private fun show(window: WindowLayout) {
        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            PrismTheme(c.settings.current, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav, LocalWindowLayout provides window) {
                    key(opening) { NowPlayingScreen(onCollapse = {}) }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun count(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size

    private fun tap(tab: String) {
        compose.onNodeWithTag("paneTab/$tab").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
    }

    /** The player is shut and opened again, as after the app is started anew. */
    private fun openAgain() {
        opening++
        compose.waitForIdle()
    }

    private fun assertShows(pane: String?) {
        compose.waitForIdle()
        assertEquals("a side pane", if (pane == null) 0 else 1, count("sidePane"))
        for (p in listOf("LYRICS", "QUEUE")) assertEquals("the $p pane", if (p == pane) 1 else 0, count("sidePane/$p"))
    }

    @Test fun closedStaysClosedUntilItIsOpenedAgain() {
        show(WindowLayout(1280, 800, true))
        assertShows("LYRICS")
        openAgain()
        assertShows("LYRICS")
        tap("LYRICS")
        assertShows(null)
        openAgain()
        assertShows(null)
        tap("LYRICS")
        assertShows("LYRICS")
        openAgain()
        assertShows("LYRICS")
    }

    @Test fun theQueueIsRememberedAndClosesToo() {
        show(WindowLayout(1280, 800, true))
        tap("QUEUE")
        assertShows("QUEUE")
        openAgain()
        assertShows("QUEUE")
        tap("QUEUE")
        assertShows(null)
        openAgain()
        assertShows(null)
    }

    @Config(qualifiers = "w860dp-h400dp-land-mdpi")
    @Test fun aPhoneOnItsSideKeepsItsPane() {
        app.getSharedPreferences("player_page", Context.MODE_PRIVATE).edit().putString("side", "CLOSED").commit()
        show(WindowLayout(860, 400, true))
        assertShows("LYRICS")
        tap("LYRICS")
        assertShows("LYRICS")
    }
}
