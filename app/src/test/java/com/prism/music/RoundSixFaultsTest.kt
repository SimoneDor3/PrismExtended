package com.prism.music

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.prism.music.playback.together.Msg
import com.prism.music.playback.together.PartyStep
import com.prism.music.playback.together.TogetherState
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.TogetherScreen
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the A16's sixth round found (1.9.1). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h800dp-xhdpi")
class RoundSixFaultsTest {
    @get:Rule val compose = createComposeRule()
    private val c get() = ApplicationProvider.getApplicationContext<PrismApp>().container

    @After fun tearDown() {
        c.together.showForTest(TogetherState.Idle)
        runBlocking { c.settings.editNow { it.clear() } }
    }

    /** The host vanished while the guest had the page scrolled down: why, and their own queue, stand at its top. */
    @Test fun whyASessionEndedIsSeenFromFurtherDownThePage() {
        val people = (0..14).map { Msg.Person(it, "Made-up $it", PartyStep.IN_STEP.wire) }
        c.together.showForTest(TogetherState.Guest("Alex", null, listenHere = true, inSync = true, step = PartyStep.IN_STEP, people = people, you = 1))
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            PrismTheme(c.settings.current, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) { Box(Modifier.fillMaxSize()) { TogetherScreen(0.dp) } }
            }
        }
        compose.waitForIdle()
        compose.onNode(hasScrollAction()).performScrollToIndex(2)
        compose.waitForIdle()
        val why = tr(R.string.lost_the_connection_to, "Alex")
        c.together.showForTest(TogetherState.Idle, news = why)
        compose.waitForIdle()
        compose.onNode(hasText(why)).assertIsDisplayed()
    }

    /** That news scrolls the page once: turning the phone while reading further down left the listener back at the top. */
    @Test fun turningThePhoneLeavesThePageWhereItWas() {
        val people = (0..14).map { Msg.Person(it, "Made-up $it", PartyStep.IN_STEP.wire) }
        c.together.showForTest(TogetherState.Guest("Alex", null, listenHere = true, inSync = true, step = PartyStep.IN_STEP, people = people, you = 1), news = "Made-up news")
        val turn = StateRestorationTester(compose)
        turn.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            PrismTheme(c.settings.current, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) { Box(Modifier.fillMaxSize()) { TogetherScreen(0.dp) } }
            }
        }
        compose.waitForIdle()
        compose.onNode(hasScrollAction()).performScrollToIndex(2)
        compose.waitForIdle()
        fun at() = compose.onNode(hasScrollAction()).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val before = at()
        assertTrue("scrolled down", before > 0f)
        turn.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals(before, at(), 0.5f)
    }

    /** A link to a page (an album's, say) opened while the full player was up opened its page behind it. */
    @Test fun aLinksPageIsNotLeftBehindThePlayer() {
        var up = true
        var opened = 0
        lateinit var controller: NavHostController
        lateinit var nav: Navigator
        compose.setContent {
            controller = rememberNavController()
            nav = Navigator(controller, openPlayer = { opened++ }, onGo = { up = false })
            NavHost(controller, "home") { composable("home") {}; composable("album/{id}") {} }
        }
        compose.waitForIdle()
        val album = Uri.parse("https://music.youtube.com/browse/MPREb_madeup")
        compose.runOnUiThread { handleDeepLink(album, nav, c) }
        compose.waitForIdle()
        assertEquals("album/{id}", controller.currentDestination?.route)
        assertTrue("the player made way", !up)
        // The same page again, under the player: seen too.
        up = true
        compose.runOnUiThread { handleDeepLink(album, nav, c) }
        compose.waitForIdle()
        assertTrue(!up)
        // A widget's tap still brings the player.
        compose.runOnUiThread { handleDeepLink(Uri.parse("prism://player"), nav, c) }
        assertEquals(1, opened)
    }
}
