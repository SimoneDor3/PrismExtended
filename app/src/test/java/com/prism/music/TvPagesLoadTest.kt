package com.prism.music

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import com.prism.music.data.SyncState
import com.prism.music.data.friendlyMessage
import com.prism.music.data.innertube.str
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.AppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.tv.LocalTvFocusMemory
import com.prism.music.ui.tv.LocalTvScreen
import com.prism.music.ui.tv.TAG_COLLECTION
import com.prism.music.ui.tv.TAG_SEARCH
import com.prism.music.ui.tv.TvCollectionPage
import com.prism.music.ui.tv.TvCollectionScreen
import com.prism.music.ui.tv.TvFocusMemory
import com.prism.music.ui.tv.TvHomeShelves
import com.prism.music.ui.tv.TvLibraryEmpty
import com.prism.music.ui.tv.TvNav
import com.prism.music.ui.tv.TvRoute
import com.prism.music.ui.tv.TvSearchHistory
import com.prism.music.ui.tv.TvSearchPlace
import com.prism.music.ui.tv.TvTheme
import com.prism.music.ui.tv.open
import com.prism.music.ui.tv.rememberTvHomeShelves
import com.prism.music.ui.tv.tvCollection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** Prism TV's pages when loading goes wrong, or goes on (the 1.9.1 audit's TV findings). No network: a fake or offline. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi", application = Application::class)
class TvPagesLoadTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @After fun close() { TvHomeShelves.clear(); made.closeAfterTest() }

    private fun nav() = TvNav(mutableStateListOf<TvRoute>(), TvFocusMemory()) { "" }

    private fun shown(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun says(text: String) = compose.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun focusedOn(tag: String) = compose.onAllNodes(hasTestTag(tag) and isFocused(), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private val page1 = """{"contents":{"x":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Big list"}]}}},
        "y":{"musicPlaylistShelfRenderer":{"contents":[${PlaylistEditsTest.row("s0000000001")}]}},
        "z":{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"tok2"}}}}}}"""
    private val page2 = """{"onResponseReceivedActions":[{"appendContinuationItemsAction":{"continuationItems":[${PlaylistEditsTest.row("s0000000002")}]}}]}"""

    /** B2: the TV stopped at the first page of a long playlist. */
    @Test fun aLongPlaylistLoadsItsLaterPages() = runBlocking {
        val yt = FakeYouTube { _, body ->
            when {
                body.str("browseId") == "VLPLbig" -> 200 to page1
                body.str("continuation") == "tok2" -> 200 to page2
                else -> 404 to "{}"
            }
        }
        val live = tvCollection(c, PlaylistItem("PLbig", "Big list", "", null), yt.ytm)
        withTimeout(10_000) { live.loadingMore.first { !it } }
        assertEquals(listOf("s0000000001", "s0000000002"), live.songs.value.map { it.id })
    }

    /** B5: a playlist that won't load shows the copy kept from the last visit, as on the phone. */
    @Test fun aPlaylistThatWontLoadShowsTheKeptCopy() = runBlocking {
        c.offline.savePage("PLkept", CollectionPage("PLkept", CollectionKind.PLAYLIST, "Kept", "", thumbnail = null, songs = listOf(Song("k1", "Kept song"))))
        val live = tvCollection(c, PlaylistItem("PLkept", "Kept", "", null), FakeYouTube { _, _ -> 500 to "{}" }.ytm)
        assertTrue(live.offline)
        assertEquals(listOf("k1"), live.songs.value.map { it.id })
    }

    /** B5: with nothing kept, the page says why and offers Try again (it stayed empty, without a word). */
    @Test fun aPlaylistPageThatFailsOffersTryAgain() {
        c.network.setOfflineMode(true)
        compose.setContent {
            TvTheme(AppSettings()) {
                val memory = remember { TvFocusMemory() }
                CompositionLocalProvider(LocalContainer provides c, LocalTvFocusMemory provides memory, LocalTvScreen provides "c") {
                    TvCollectionPage(PlaylistItem("PLnone", "None", "", null), nav())
                }
            }
        }
        compose.waitUntil(10_000) { shown("$TAG_COLLECTION/retry") }
    }

    /** Try again goes as the page loads once more: focus goes to Play, not nowhere. */
    @Test fun tryAgainHandsFocusToPlay() {
        var failed by mutableStateOf<String?>("No connection")
        compose.setContent {
            TvTheme(AppSettings()) {
                val memory = remember { TvFocusMemory() }
                CompositionLocalProvider(LocalTvFocusMemory provides memory, LocalTvScreen provides "c") {
                    TvCollectionScreen("A list", "", null, emptyList(), {}, {}, {}, failed = failed, onRetry = { failed = null })
                }
            }
        }
        compose.waitUntil(5_000) { focusedOn("$TAG_COLLECTION/play") }
        compose.onNode(hasTestTag("$TAG_COLLECTION/play")).performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNode(hasTestTag("$TAG_COLLECTION/shuffle")).performKeyInput { pressKey(Key.DirectionRight) }
        compose.waitUntil(5_000) { focusedOn("$TAG_COLLECTION/retry") }
        compose.onNode(hasTestTag("$TAG_COLLECTION/retry")).performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitUntil(5_000) { focusedOn("$TAG_COLLECTION/play") }
    }

    /** B6: opened before Wi-Fi was up, Home stayed without YouTube's rows until it was left and opened again. */
    @Test fun homeAsksAgainOnceBackOnline() {
        TvHomeShelves.clear()
        var online by mutableStateOf(false)
        var got = emptyList<Shelf>()
        val shelf = Shelf("Quick picks", items = listOf(SongItem(Song("a", "Song A"))))
        compose.setContent { got = rememberTvHomeShelves(null, online, cached = { null }) { if (online) listOf(shelf) else null } }
        compose.waitForIdle()
        assertEquals(emptyList<Shelf>(), got)
        online = true
        compose.waitUntil(5_000) { compose.waitForIdle(); got == listOf(shelf) }
    }

    /** B7: a search that fails says so (it kept the last search's results, or showed just "Songs"). */
    @Test fun aSearchThatFailsSaysWhy() {
        c.network.setOfflineMode(true)
        TvSearchHistory.add(RuntimeEnvironment.getApplication(), "mira")
        val why = runBlocking { runCatching { c.ytm.searchTop("mira") }.exceptionOrNull()!!.friendlyMessage() }
        compose.setContent {
            TvTheme(AppSettings()) {
                val memory = remember { TvFocusMemory() }
                CompositionLocalProvider(LocalContainer provides c, LocalTvFocusMemory provides memory, LocalTvScreen provides "s") {
                    TvSearchPlace(nav())
                }
            }
        }
        compose.waitUntil(5_000) { shown("$TAG_SEARCH/recent/0") }
        compose.onNode(hasTestTag("$TAG_SEARCH/recent/0")).requestFocus().performKeyInput { pressKey(Key.DirectionCenter) }
        compose.waitUntil(10_000) { compose.mainClock.advanceTimeBy(500); says(why) }
    }

    /** B8: a mix that can't start did nothing at all. */
    @Test fun aMixThatCantStartSaysSo() {
        c.network.setOfflineMode(true)
        val mix = PlaylistItem("RDAMVMabc", "My mix", "", null, isMix = true)
        compose.runOnUiThread { open(c, nav(), mix, listOf(mix), 0, "", radio = false) { runBlocking { it() } } }
        assertEquals(tr(R.string.couldn_t_start, "My mix"), ShadowToast.getTextOfLatestToast())
    }

    /** B3: while the library is still being read, an empty tab said "Nothing here yet". */
    @Test fun anEmptyLibraryStillLoadingSaysSo() {
        compose.setContent { TvTheme(AppSettings()) { TvLibraryEmpty(signedIn = true, sync = SyncState.SYNCING) {} } }
        compose.waitForIdle()
        assertTrue(says(tr(R.string.loading_2)))
    }
}
