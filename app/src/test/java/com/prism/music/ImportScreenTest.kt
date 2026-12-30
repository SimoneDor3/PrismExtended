package com.prism.music

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.prism.music.data.imports.LibraryNews
import com.prism.music.data.imports.SpotifyLink
import com.prism.music.data.prefs.AppSettings
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.Routes
import com.prism.music.ui.screens.ImportScreen
import com.prism.music.ui.screens.linkBroughtMessage
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Library → Import playlist ([ImportScreen]): the Spotify link section works signed out and signed in, in light and
 * dark mode, and rejects non-Spotify links cleanly before touching the network.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
class ImportScreenTest {
    @get:Rule val compose = createComposeRule()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val container by made

    @Before fun emptyStore() = runBlocking { container.settings.editNow { it.clear() } }

    @After fun close() {
        runBlocking { runCatching { container.settings.editNow { it.clear() } } }
        made.closeAfterTest()
    }

    private fun render(
        settings: AppSettings,
        fetchLink: (suspend (String) -> SpotifyLink.Outcome)? = null,
    ) {
        compose.setContent {
            val controller = rememberNavController()
            val nav = Navigator(controller, openPlayer = {})
            CompositionLocalProvider(LocalContainer provides container, LocalNavigator provides nav) {
                PrismTheme(settings, artworkColor = null) {
                    CompositionLocalProvider(LocalAppSettings provides settings) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                            NavHost(controller, Routes.IMPORT) {
                                composable(Routes.IMPORT) { ImportScreen(0.dp, fetchLink = fetchLink) }
                                composable(Routes.LOGIN) { Box(Modifier.fillMaxSize()) }
                                composable(Routes.IMPORT_REVIEW) { Box(Modifier.fillMaxSize()) }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test fun signedOutDarkShowsSpotifyLinkSectionAndSignInForTuneMyMusic() {
        render(AppSettings(themeMode = ThemeMode.DARK))
        compose.onNodeWithText(tr(R.string.imp_link_group), ignoreCase = true).assertIsDisplayed()
        compose.onNodeWithTag("import-link-field").assertIsDisplayed()
        compose.onNodeWithTag("import-link-load").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText(tr(R.string.imp_link_paste)).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.imp_link_tunemymusic), ignoreCase = true).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.sign_in)).assertIsDisplayed()
    }

    @Test fun signedInLightShowsSpotifyLinkAndTuneMyMusicButtons() {
        render(AppSettings(themeMode = ThemeMode.LIGHT, cookie = "SAPISID=test"))
        compose.onNodeWithText(tr(R.string.imp_link_group), ignoreCase = true).assertIsDisplayed()
        compose.onNodeWithTag("import-link-field").assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.imp_link_tunemymusic), ignoreCase = true).assertIsDisplayed()
        compose.onNodeWithText(tr(R.string.from_spotify)).assertIsDisplayed()
    }

    @Test fun invalidLinkShowsHelpfulErrorOffline() {
        render(AppSettings(themeMode = ThemeMode.DARK))
        compose.onNodeWithTag("import-link-field").performTextInput("https://example.com/not-spotify")
        compose.onNodeWithTag("import-link-load").assertIsEnabled().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText(tr(R.string.imp_link_bad))).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(tr(R.string.imp_link_bad)).assertIsDisplayed()
    }

    @Test fun broughtMessagesCoverNewPlaylistAddedSongsAndAlreadyHere() {
        assertEquals(tr(R.string.imp_added, trp(R.plurals.imp_n_new_playlists, 1)), linkBroughtMessage(LibraryNews(playlists = 1)))
        assertEquals(tr(R.string.imp_added, trp(R.plurals.imp_n_playlist_songs, 4)), linkBroughtMessage(LibraryNews(playlistSongs = 4)))
        assertEquals(tr(R.string.imp_link_already_here), linkBroughtMessage(LibraryNews()))
    }

    /** I438 (#890): signed out, a 100-item embed with 1 artistless song dropped (99 shown) still shows the truncation notice before "Bring it in". */
    @Test fun truncatedPreviewWithDroppedSongShowsNoticeBeforeBringItIn() {
        val id = "5siKKcOnuhWQdX4RHe3Zbb"
        val items = (1..99).map { i ->
            """{"uri":"spotify:track:t$i","title":"Track $i","subtitle":"Artist $i","duration":200000,"entityType":"track"}"""
        } + """{"uri":"spotify:track:t100","title":"No Artist","subtitle":"","duration":200000,"entityType":"track"}"""
        val html = """
            <html><body><script id="__NEXT_DATA__" type="application/json">
            {"props":{"pageProps":{"state":{"data":{"entity":{"type":"playlist","id":"$id","name":"143-Song Mix","trackList":[${items.joinToString(",")}]}}}}}}
            </script></body></html>
        """.trimIndent()
        val canned = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(html.toResponseBody("text/html".toMediaType()))
                .build()
        }.build()

        render(AppSettings(themeMode = ThemeMode.DARK)) { raw -> SpotifyLink.fetch(raw, canned, fullRead = null) }
        compose.onNodeWithTag("import-link-field").performTextInput("https://open.spotify.com/playlist/$id")
        compose.onNodeWithTag("import-link-load").assertIsEnabled().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasTestTag("import-link-bring")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("143-Song Mix").assertIsDisplayed()
        compose.onNodeWithText(trp(R.plurals.n_songs, 99)).assertIsDisplayed()
        val expectedNotice = tr(R.string.imp_link_truncated, "99")
        assertTrue("notice explains signing in to Spotify brings all songs: $expectedNotice", expectedNotice.contains("Spotify"))
        compose.onNodeWithTag("import-link-truncated").assertIsDisplayed()
        compose.onNodeWithText(expectedNotice).assertIsDisplayed()
        compose.onNodeWithTag("import-link-bring").assertIsDisplayed().assertIsEnabled()
    }
}
