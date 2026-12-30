package com.prism.music

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import com.prism.music.data.db.RecognitionEntity
import com.prism.music.data.looks.BuiltInLooks
import com.prism.music.data.looks.Look
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.recognize.Recognizer
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.LookActions
import com.prism.music.ui.screens.PendingLookDialog
import com.prism.music.ui.screens.RecognizeScreen
import com.prism.music.ui.screens.pastedCookie
import com.prism.music.ui.screens.refusedForGood
import com.prism.music.ui.screens.searchPodcasts
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowToast

/** 1.9.1 audit, screens3: Looks' dialog and sheet, Recognize, the cookie paste, permission refusals, podcast search. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h2000dp-xhdpi", application = android.app.Application::class)
class Screens3FixesTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @org.junit.After fun close() = made.closeAfterTest()

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) = compose.setContent {
        val nav = Navigator(rememberNavController(), openPlayer = {})
        CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
            PrismTheme(AppSettings(), artworkColor = null) { content() }
        }
    }

    @Test fun savingASharedLookOutlivesItsDialog() {
        c.looks.pending.value = BuiltInLooks.of("neon")!!.copy(id = "shared", name = "Theirs", builtIn = false)
        show {
            val pending by c.looks.pending.collectAsState()
            pending?.let { PendingLookDialog(it) }
        }
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(10_000) { compose.waitForIdle(); ShadowToast.getTextOfLatestToast() == "Saved to your Looks" }
    }

    @Test fun theLooksSheetsUpdateKeepsItsUndo() {
        val mine: Look = runBlocking { c.looks.keep(BuiltInLooks.of("neon")!!, "Mine") }
        val notes = mutableListOf<String>()
        val listening = CoroutineScope(Dispatchers.Unconfined).launch { c.looks.notes.collect { synchronized(notes) { notes += it.label } } }
        show {
            var open by remember { mutableStateOf(true) }
            if (open) LookActions(mine, onDismiss = { open = false }, onApply = {}, onShare = {}, onRename = {})
        }
        compose.onNodeWithText("Update to your settings now").performClick()
        compose.waitUntil(10_000) { synchronized(notes) { notes.any { it.startsWith("Updated") } } }
        listening.cancel()
    }

    @Test fun comingBackToRecognizeKeepsWhatWasFound() {
        @Suppress("UNCHECKED_CAST")
        val state = Recognizer::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(c.recognizer) as MutableStateFlow<Recognizer.State>
        val restore = StateRestorationTester(compose)
        restore.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                PrismTheme(AppSettings(), artworkColor = null) { RecognizeScreen(autoStart = false, bottomPadding = 0.dp) }
            }
        }
        compose.waitForIdle()
        val found = Recognizer.State.Found(RecognitionEntity(at = 0, status = "found", title = "Heard", artist = "Them"), null)
        compose.runOnUiThread { state.value = found }
        restore.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals(found, c.recognizer.state.value)
    }

    @Test fun aPastedCookieIsOneAHeaderCanCarry() {
        assertEquals("SID=a; SAPISID=b/c", pastedCookie("Cookie: SID=a; SAPIS\r\nID=b/c\n"))
        assertEquals("SAPISID=b", pastedCookie("  SAPISID=b  "))
        assertNull(pastedCookie("SAPISID=b…"))
    }

    @Test fun onlyAnAnswerWithoutAQuestionOpensSettings() {
        assertTrue(refusedForGood(explainedBefore = false, explainsAfter = false, answeredInMs = 80))
        // The first "Don't allow", the second, and a first question dismissed.
        assertEquals(false, refusedForGood(explainedBefore = false, explainsAfter = true, answeredInMs = 2_000))
        assertEquals(false, refusedForGood(explainedBefore = true, explainsAfter = false, answeredInMs = 2_000))
        assertEquals(false, refusedForGood(explainedBefore = false, explainsAfter = false, answeredInMs = 2_000))
    }

    @Test fun aPodcastSearchThatCouldntAskSaysSo() = runBlocking {
        val down = FakeYouTube { _, _ -> 500 to "{}" }
        assertNotNull(searchPodcasts(down.ytm, "news").error)
        val up = FakeYouTube { _, _ -> 200 to "{}" }
        assertNull(searchPodcasts(up.ytm, "news").error)
    }
}
