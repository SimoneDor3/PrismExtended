package com.prism.music

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.prism.music.data.OfflineMode
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.BehaviorPrefs
import com.prism.music.ui.screens.DiscordLoginScreen
import com.prism.music.ui.screens.LoginScreen
import com.prism.music.ui.screens.SpotifyLoginScreen
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Item 3: while Offline mode is on, all three sign-in screens (Google, Discord, Spotify) show `offline_mode_on_hint`
 * instead of creating/loading a WebView.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class)
class SignInOfflineModeTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val container by made

    @Before
    fun setUp() {
        Strings.resources = RuntimeEnvironment.getApplication().resources
        OfflineMode.save(RuntimeEnvironment.getApplication(), true)
    }

    @After
    fun tearDown() {
        OfflineMode.save(RuntimeEnvironment.getApplication(), false)
        made.closeAfterTest()
    }

    private fun renderOffline(content: @androidx.compose.runtime.Composable () -> Unit) {
        container.network.setOfflineMode(true)
        val offlineSettings = AppSettings(behavior = BehaviorPrefs(offlineMode = true))
        compose.setContent {
            PrismTheme(offlineSettings, null) {
                CompositionLocalProvider(LocalContainer provides container, LocalAppSettings provides offlineSettings) {
                    content()
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun googleSignInShowsOfflineHintWithoutWebView() {
        renderOffline { LoginScreen(onDone = {}, onBack = {}) }
        compose.onNodeWithText(tr(R.string.offline_mode_on_hint)).assertIsDisplayed()
    }

    @Test
    fun discordSignInShowsOfflineHintWithoutWebView() {
        renderOffline { DiscordLoginScreen(onBack = {}) }
        compose.onNodeWithText(tr(R.string.offline_mode_on_hint)).assertIsDisplayed()
    }

    @Test
    fun spotifySignInShowsOfflineHintWithoutWebView() {
        renderOffline { SpotifyLoginScreen(onDone = {}, onBack = {}) }
        compose.onNodeWithText(tr(R.string.offline_mode_on_hint)).assertIsDisplayed()
    }
}
