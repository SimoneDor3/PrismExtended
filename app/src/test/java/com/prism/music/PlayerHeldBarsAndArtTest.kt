package com.prism.music

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkInfo
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.prism.music.ui.player.LocalPip
import com.prism.music.ui.player.PlayerScrubber
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.offline.Download
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import coil3.ColorImage
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.PlayerButton
import com.prism.music.data.prefs.PlayerGesture
import com.prism.music.download.DownloadInfo
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.playback.toMediaItem
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.player.NowPlayingScreen
import com.prism.music.ui.player.OutputPickerSheet
import com.prism.music.ui.player.PlayerActionRow
import com.prism.music.ui.player.PlayerAsks
import com.prism.music.ui.player.rememberMetered
import com.prism.music.ui.player.watchVideoSize
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNetworkInfo
import java.util.Collections

/** 1.9.1 audit, player: a finger on a bar, covers that failed or were picked, and stale state on the player. */
@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-xhdpi")
class PlayerHeldBarsAndArtTest {
    @get:Rule val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer

    private val art = "https://example.invalid/cover.jpg"
    private val track = Song("s0000000001", "Northern Lights", listOf(ArtistRef("Ava Lune")), durationSec = 245, thumbnail = art)
    private val other = Song("s0000000002", "Southern Lights", listOf(ArtistRef("Ava Lune")), durationSec = 200)

    /** Every picture asked for: its address and which try it was. None reaches the network. */
    private val asked = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
    @Volatile private var fails = false

    @Before fun setUp() {
        runBlocking { c.settings.editNow { it.clear() } }
        val loader = ImageLoader.Builder(app).components {
            add(Interceptor { chain: Interceptor.Chain ->
                asked += chain.request.data.toString() to chain.request.memoryCacheKeyExtras["try"]
                val result: ImageResult =
                    if (fails) ErrorResult(null, chain.request, RuntimeException("no network"))
                    else SuccessResult(ColorImage(android.graphics.Color.RED), chain.request, DataSource.MEMORY)
                result
            })
        }.build()
        SingletonImageLoader.setUnsafe(loader)
        player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
        c.player.playQueue(listOf(track, other), 0, QueueSource(QueueKind.LIBRARY, "Songs"))
        c.player.refreshForTest()
    }

    @After fun tearDown() {
        c.player.testPlayer = null
        player.release()
        c.downloadState.value = emptyMap()
        PlayerAsks.open = null
        SingletonImageLoader.reset()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    private fun settled(until: (AppSettings) -> Boolean) = runBlocking { withTimeout(10_000) { c.settings.flow.first(until) } }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            val nav = Navigator(rememberNavController(), openPlayer = {})
            PrismTheme(c.settings.current, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) {
                    Box(Modifier.fillMaxSize()) { content() }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun pass(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    private fun deckShown() = compose.onAllNodesWithTag("playerDeck").fetchSemanticsNodes().isNotEmpty()

    @Test fun aGestureChosenWhileThePlayerIsUpIsTheOneThatRuns() {
        c.settings.setGesture("cover_long_press", PlayerGesture.OPEN)
        settled { it.gestures.coverLongPress == PlayerGesture.OPEN }
        show { NowPlayingScreen(onCollapse = {}) }
        c.settings.setGesture("cover_long_press", PlayerGesture.LIKE)
        settled { it.gestures.coverLongPress == PlayerGesture.LIKE }
        compose.waitForIdle()
        compose.onNodeWithTag("playerCover").performTouchInput { longClick() }
        compose.waitUntil(5_000) { c.library.isLiked(track.id) }
    }

    @Test fun theControlsStayUnderAFingerOnTheProgressBar() {
        show { NowPlayingScreen(onCollapse = {}) }
        compose.mainClock.autoAdvance = false
        PlayerAsks.open = "lyrics"
        pass(1_000)
        assertTrue(deckShown())
        compose.onNodeWithTag("progressBar").performTouchInput { down(center) }
        pass(8_000)
        assertTrue("the deck left from under the finger", deckShown())
        compose.onNodeWithTag("progressBar").performTouchInput { up() }
        pass(8_000)
        assertFalse(deckShown())
        assertFalse(c.player.scrubbing)
    }

    @Test fun aCoverThatFailedIsAskedForAgain() {
        fails = true
        show { NowPlayingScreen(onCollapse = {}) }
        repeat(8) { pass(1_000) }
        assertTrue("asked: $asked", asked.any { it.second == "1" })
    }

    @Test fun theProgressBarSaysItsTimeAndTakesASeek() {
        show { NowPlayingScreen(onCollapse = {}) }
        val bar = compose.onNodeWithTag("progressBar").fetchSemanticsNode().config
        assertTrue(bar.contains(SemanticsProperties.ProgressBarRangeInfo))
        assertTrue(bar.contains(SemanticsActions.SetProgress))
        assertEquals("0:00", bar[SemanticsProperties.StateDescription])
    }

    @Test fun fullScreenDoesNotComeBackWithTheNextVideo() {
        player.setMediaItems(listOf(track.toMediaItem("video000001"), other.toMediaItem(), track.copy(id = "s0000000003").toMediaItem("video000003")))
        c.player.refreshForTest()
        show { NowPlayingScreen(onCollapse = {}) }
        compose.onNodeWithContentDescription(app.getString(R.string.full_screen)).performClick()
        compose.waitForIdle()
        fun leaveButtons() = compose.onAllNodesWithContentDescription(app.getString(R.string.exit_full_screen)).fetchSemanticsNodes().size
        assertEquals(1, leaveButtons())
        for (i in 1..2) {
            player.seekTo(i, 0)
            c.player.refreshForTest()
            compose.waitForIdle()
            pass(6_000) // a short gap between two videos keeps it; a whole song doesn't
        }
        assertEquals("full screen came back by itself", 0, leaveButtons())
    }

    @Test fun aFailedDownloadIsOfferedAgain() {
        c.settings.setPlayerButtons(listOf(PlayerButton.DOWNLOAD))
        settled { it.player.buttons == listOf(PlayerButton.DOWNLOAD) }
        c.downloadState.value = mapOf(track.id to DownloadInfo(track, Download.STATE_FAILED, 0f, 0))
        show { PlayerActionRow(false, false, false, false, {}, {}, {}) }
        compose.onNodeWithContentDescription(app.getString(R.string.download)).assertExists()
    }

    /** Arabic and the like: the bar fills from the left, so the elapsed time stays at its left end. */
    @Test fun theTimesKeepTheBarsEndsRightToLeft() {
        show {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { PlayerScrubber(60_000, 180_000) }
        }
        fun left(time: String) = compose.onNodeWithText(time).fetchSemanticsNode().positionInRoot.x
        assertTrue("elapsed ${left("1:00")}, left ${left("−2:00")}", left("1:00") < left("−2:00"))
    }

    /** The small window with a song that has no video: its cover, not the whole player squeezed into it. */
    @Test fun pictureInPictureShowsTheCoverWhenTheSongHasNoVideo() {
        show { CompositionLocalProvider(LocalPip provides true) { NowPlayingScreen(onCollapse = {}) } }
        compose.onNodeWithTag("pipCover").assertExists()
        assertFalse(deckShown())
        assertTrue(compose.onAllNodesWithText(track.title).fetchSemanticsNodes().isEmpty())
        val cover = compose.onNodeWithTag("pipCover").fetchSemanticsNode()
        assertEquals("whole", cover.size.width, cover.size.height)
        val window = compose.onRoot().fetchSemanticsNode().size
        assertEquals("centered", (window.height - cover.size.height) / 2f, cover.positionInRoot.y, 1f)

        // A song with a video follows: the video, as before.
        player.setMediaItems(listOf(track.toMediaItem("video000001")))
        c.player.refreshForTest()
        compose.waitForIdle()
        compose.onNodeWithTag("pipCover").assertDoesNotExist()
    }

    @Test fun theOutputSheetShowsThePickedCover() {
        val picked = "https://example.invalid/picked.jpg"
        c.covers.useImage(c.covers.songKey(track.id), picked)
        show { OutputPickerSheet("Phone", onDismiss = {}) }
        compose.waitUntil(5_000) { asked.any { it.first.contains("picked.jpg") } }
    }

    @Test fun meteredIsAskedAgainForTheNextSong() {
        val cm = shadowOf(app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
        fun network(type: Int) = cm.setActiveNetworkInfo(ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, NetworkInfo.State.CONNECTED))
        network(ConnectivityManager.TYPE_WIFI)
        val song = mutableStateOf("a")
        var metered: Boolean? = null
        show { metered = rememberMetered(song.value) }
        assertEquals(false, metered)
        network(ConnectivityManager.TYPE_MOBILE)
        song.value = "b"
        compose.waitForIdle()
        assertEquals(true, metered)
    }

    @Test fun aVideoSizeThatArrivesLateStillReachesPictureInPicture() {
        val listeners = mutableListOf<Player.Listener>()
        var size = VideoSize.UNKNOWN
        val fake = java.lang.reflect.Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "getVideoSize" -> size
                "addListener" -> { listeners += args[0] as Player.Listener; null }
                "removeListener" -> { listeners -= args[0] as Player.Listener; null }
                else -> null
            }
        } as Player
        val told = mutableListOf<Pair<Int, Int>>()
        val stop = watchVideoSize(fake) { w, h -> told += w to h }
        size = VideoSize(1920, 1080)
        listeners.toList().forEach { it.onVideoSizeChanged(size) }
        assertEquals(1920 to 1080, told.last())
        stop()
        assertTrue(listeners.isEmpty())
    }
}
