package desktop.sync

import android.content.FilePrefs
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.prism.music.AppContainer
import com.prism.music.data.imports.HistoryImporter
import com.prism.music.data.lastfm.LastFm
import com.prism.music.data.spotify.SpotifyStore
import com.prism.music.data.spotify.SpotifyTokens
import com.prism.music.sync.control.SyncPeer
import com.prism.music.sync.once.OnceLastFm
import com.prism.music.sync.once.OnceResult
import com.prism.music.sync.once.OnceSpotify
import com.prism.music.ui.theme.LocalContainer
import desktop.data.DesktopDatabase
import desktop.services.DesktopLastFm
import desktop.services.SealedPrefs
import desktop.services.SealedPrefsContext
import desktop.signin.Protector
import desktop.spotify.DesktopSpotify
import desktop.test.TestSettings
import desktop.ui.settings.SettingsActions
import desktop.ui.settings.SettingsPage
import desktop.ui.settings.SettingsScreen
import desktop.ui.settings.pages.BringHistoryTags
import desktop.ui.settings.pages.SpotifyPageTags
import desktop.ui.sync.OnceOverlay
import desktop.ui.sync.OnceTags
import desktop.ui.sync.onceLines
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * What a paired phone hands this computer once (I378): a connection already here is never replaced unsaid, Spotify is
 * only this computer's own sign-in offered (its Client ID filled in, nothing stored), and the card that says what came.
 * Made-up accounts; no request leaves this computer.
 */
class OnceHereTest {
    @get:Rule val rule = createComposeRule()

    private object FakeProtector : Protector {
        override fun protect(plain: ByteArray): ByteArray = plain.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        override fun unprotect(sealed: ByteArray): ByteArray = sealed.map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }

    private val phone = SyncPeer("phone-1", "Made-up Pixel")
    private val clientId = "0123456789abcdef0123456789abcdef"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir: File = TestSettings.newDir()
    private val db = DesktopDatabase.open(File(dir, "prism.db"))
    private val http = OkHttpClient.Builder().addInterceptor { throw java.io.IOException("nothing is asked in this test") }.build()
    private val repo = TestSettings.fresh()

    @After fun end() { scope.cancel(); db.close() }

    private val lastFm = DesktopLastFm(
        LastFm(SealedPrefsContext(File(dir, "accounts")) { FakeProtector }, http, scope, "KEY", "SECRET"), http, scope, "KEY", "SECRET", { true },
    )
    private val authFile = File(dir, "accounts/spotify_auth.bin")
    private val prefsFile = File(dir, "prefs/spotify.json")
    private val store = SpotifyStore(SealedPrefs(authFile, FakeProtector), FilePrefs(prefsFile), DesktopSpotify.PlainBox)
    private fun spotify() = DesktopSpotify(
        store, http, File(dir, "spotify"), { db.db }, HistoryImporter(db), search = { emptyList() }, scope = scope,
        openBrowser = { error("no browser is opened by itself") }, port = 0, apiPause = {}, matchPause = {}, matchForTest = { null },
    )

    private fun sent(user: String, key: String, over: String? = null) = OnceLastFm(user, key, lastFm.client.appTag!!, over)

    @Test fun someoneConnectedHereIsOnlyReplacedWhenThePhoneWasTold() = runBlocking {
        val here = OnceHere(lastFm, null, repo)
        assertEquals(OnceResult.DONE, here.lastFm(phone, sent("noah", "made-up-session-noah")))
        here.dismiss()
        // The phone thought nobody was, or someone else: noah stays.
        assertEquals(OnceResult.TAKEN, here.lastFm(phone, sent("mina", "made-up-session-mina")))
        assertEquals(OnceResult.TAKEN, here.lastFm(phone, sent("mina", "made-up-session-mina", over = "zoe")))
        assertEquals("noah", here.about().lastFmUser)
        assertEquals("made-up-session-noah", lastFm.client.sessionKey())
        assertNull(here.note.value)
        assertEquals(OnceResult.DONE, here.lastFm(phone, sent("mina", "made-up-session-mina", over = "noah")))
        assertEquals("mina", here.about().lastFmUser)
        // A key of another Last.fm app, or no key at all.
        assertEquals(OnceResult.NO, here.lastFm(phone, OnceLastFm("mina", "made-up-session-mina", "another-app")))
        assertEquals(OnceResult.NO, here.lastFm(phone, sent("mina", "")))
        assertEquals("made-up-session-mina", lastFm.client.sessionKey())
        // Without Last.fm or Spotify in this build neither is taken.
        OnceHere(null, null, repo).let {
            assertEquals(OnceResult.NO, it.lastFm(phone, sent("mina", "made-up-session-mina")))
            assertEquals(OnceResult.NO, it.spotify(phone, OnceSpotify(clientId)))
            assertNull(it.about().lastFmApp)
        }
    }

    @Test fun spotifyIsOnlyOfferedNothingIsStoredOrConnected() = runBlocking {
        val sp = spotify()
        val here = OnceHere(null, sp, repo)
        assertEquals(OnceResult.NO, here.spotify(phone, OnceSpotify("not a client id")))
        // No web sign-in in this run: the phone isn't told it is there, and it isn't offered.
        assertFalse(here.about().spotifyWeb)
        assertEquals(OnceResult.NO, here.spotify(phone, OnceSpotify()))
        assertNull(here.note.value)
        assertEquals(OnceResult.DONE, here.spotify(phone, OnceSpotify(clientId)))
        assertEquals(clientId, here.note.value!!.spotify!!.clientId)
        assertEquals("", store.clientId)
        assertFalse(sp.connected)
        assertFalse(prefsFile.exists() && clientId in prefsFile.readText())
        assertNull(sp.opened.value)
    }

    @Test fun aSpotifyAlreadyConnectedHereIsLeftAlone() = runBlocking {
        store.clientId = "ffffffffffffffffffffffffffffffff"
        store.saveTokens(SpotifyTokens("ACCESS-made-up", "REFRESH-made-up", System.currentTimeMillis() + 3_600_000))
        store.userId = "noah"; store.userName = "Noah"
        val here = OnceHere(null, spotify(), repo)
        assertEquals("Noah", here.about().spotifyUser)
        assertEquals(OnceResult.TAKEN, here.spotify(phone, OnceSpotify(clientId)))
        assertEquals("ffffffffffffffffffffffffffffffff", store.clientId)
        assertNull(here.note.value)
    }

    @Test fun theCardSaysWhatCameAndOpensSpotifysPageWithTheClientIdIn() {
        val sp = spotify()
        val here = OnceHere(lastFm, sp, repo)
        var opened by mutableStateOf(false)
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s, systemDark = true) {
                CompositionLocalProvider(LocalContainer provides remember { AppContainer() }) {
                    if (opened) SettingsScreen(repo, SettingsPage.ACCOUNTS_SHARING, {}, actions = SettingsActions(spotify = sp))
                    OnceOverlay(here) { opened = true }
                }
            }
        }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag(OnceTags.CARD).fetchSemanticsNodes().isEmpty())
        runBlocking {
            here.lastFm(phone, sent("mina", "made-up-session-mina"))
            here.spotify(phone, OnceSpotify(clientId))
            here.settings(phone, mapOf("offline_gb" to "f:8.0", "cookie" to "s:made-up"))
        }
        rule.waitForIdle()
        val lines = listOf("Last.fm is connected here as mina, from Made-up Pixel", "Settings copied from Made-up Pixel: 1", "Made-up Pixel uses Spotify. Sign in to Spotify here too?")
        assertEquals(lines, onceLines(here.note.value!!))
        lines.forEach { rule.onNodeWithText(it).assertIsDisplayed() }
        rule.onNodeWithTag(OnceTags.SIGN_IN).performClick()
        rule.waitUntil(15_000) { rule.onAllNodesWithTag(SpotifyPageTags.CLIENT_ID).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(SpotifyPageTags.CLIENT_ID).assertTextContains(clientId)
        // Nothing until the listener presses Connect there; leaving the page forgets it.
        assertFalse(sp.connected)
        assertEquals("", store.clientId)
        assertNull(here.note.value)
        opened = false
        rule.waitForIdle()
        assertNull(sp.opened.value)
    }

    /** Settings → Accounts & sharing already shown, with the card over it. */
    private fun settingsUnderTheCard(here: OnceHere, sp: DesktopSpotify) {
        val imports = desktop.ui.settings.pages.ImportActions(
            desktop.data.imports.DesktopImports(db, FilePrefs(File(dir, "prefs/imports.json")), { emptyList() }, scope, pause = {}, autoMatch = false),
        ) { emptyList() }
        rule.setContent {
            val s by repo.flow.collectAsState()
            PrismDesktopTheme(settings = s, systemDark = true) {
                CompositionLocalProvider(LocalContainer provides remember { AppContainer() }) {
                    SettingsScreen(repo, SettingsPage.ACCOUNTS_SHARING, {}, actions = SettingsActions(spotify = sp, imports = imports))
                    OnceOverlay(here) {}
                }
            }
        }
        rule.waitForIdle()
    }

    private fun shows(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    @Test fun withSpotifysPageOpenTheCardFillsInTheClientId() {
        val sp = spotify()
        val here = OnceHere(null, sp, repo)
        settingsUnderTheCard(here, sp)
        rule.onNodeWithTag(SpotifyPageTags.ROW).performScrollTo().performClick()
        rule.waitUntil(15_000) { shows(SpotifyPageTags.CLIENT_ID) }
        runBlocking { here.spotify(phone, OnceSpotify(clientId)) }
        rule.waitForIdle()
        rule.onNodeWithTag(OnceTags.SIGN_IN).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(SpotifyPageTags.CLIENT_ID).assertTextContains(clientId)
        assertEquals("", store.clientId)
    }

    @Test fun withBringYourHistoryOpenTheCardBringsSpotifysPageUp() {
        val sp = spotify()
        val here = OnceHere(null, sp, repo)
        settingsUnderTheCard(here, sp)
        rule.onNodeWithTag(BringHistoryTags.OPEN).performScrollTo().performClick()
        rule.waitUntil(15_000) { shows(BringHistoryTags.PAGE) }
        runBlocking { here.spotify(phone, OnceSpotify(clientId)) }
        rule.waitForIdle()
        rule.onNodeWithTag(OnceTags.SIGN_IN).performClick()
        rule.waitForIdle()
        assertFalse(shows(BringHistoryTags.PAGE))
        rule.onNodeWithTag(SpotifyPageTags.CLIENT_ID).assertTextContains(clientId)
    }

    @Test fun noneOfTheSettingsPutInPlaceSaysNothing() = runBlocking {
        val here = OnceHere(lastFm, null, repo)
        assertEquals(0, here.settings(phone, mapOf("cookie" to "s:made-up", "offline_gb" to "f:-3.0")))
        assertNull(here.note.value)
        here.lastFm(phone, sent("mina", "made-up-session-mina"))
        here.settings(phone, emptyMap())
        assertEquals(listOf("Last.fm is connected here as mina, from Made-up Pixel"), onceLines(here.note.value!!))
    }

    @Test fun notNowPutsTheCardAwayAndOpensNothing() {
        val sp = spotify()
        val here = OnceHere(null, sp, repo)
        runBlocking { here.spotify(phone, OnceSpotify(clientId)) }
        rule.setContent { PrismDesktopTheme { OnceOverlay(here) { error("not asked for") } } }
        rule.onNodeWithTag(OnceTags.CLOSE).performClick()
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag(OnceTags.CARD).fetchSemanticsNodes().isEmpty())
        assertNull(sp.opened.value)
    }
}
