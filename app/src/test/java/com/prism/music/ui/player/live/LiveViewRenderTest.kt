package com.prism.music.ui.player.live

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.prism.music.R
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.MiniPlayerStyle
import com.prism.music.data.prefs.PlayerBackground
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.sync.live.LiveKind
import com.prism.music.sync.live.LiveSong
import com.prism.music.tr
import com.prism.music.ui.theme.WindowLayout
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 1.9.1 (I379): the live view's pictures, to look at: app/build/live-view/. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
internal class LiveViewRenderTest : LiveHarness() {
    private val lrc = listOf("The harbor lights are fading", "And the water holds the sky", "We were counting every heartbeat", "As the northern lights went by", "Oh, stay a little longer", "Till the morning finds us here")

    private fun shoot(name: String, tag: String = "root") {
        // The cover and what's made from it come off the main thread.
        repeat(12) { Thread.sleep(80); compose.mainClock.advanceTimeBy(200); if (compose.mainClock.autoAdvance) compose.waitForIdle() }
        val bmp = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val f = File("build/live-view").apply { mkdirs() }.resolve("$name.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("wrote ${f.absolutePath}")
    }

    private fun mode(m: ThemeMode): (AppSettings) -> AppSettings = { it.copy(themeMode = m) }

    private fun mini(name: String, style: MiniPlayerStyle, m: ThemeMode, both: Boolean = false) {
        if (both) here(Song("m1", "My own song", listOf(ArtistRef("Someone")), durationSec = 200, thumbnail = cover))
        show { it.copy(themeMode = m, miniPlayerStyle = style) }
        if (both) also() else elsewhere()
        shoot("mini-$name")
    }

    @Config(qualifiers = "w400dp-h160dp-xhdpi") @Test fun miniCardDark() = mini("card-dark", MiniPlayerStyle.CARD, ThemeMode.DARK)
    @Config(qualifiers = "w400dp-h160dp-xhdpi") @Test fun miniCardLight() = mini("card-light", MiniPlayerStyle.CARD, ThemeMode.LIGHT)
    @Config(qualifiers = "w400dp-h160dp-xhdpi") @Test fun miniPillDark() = mini("pill-dark", MiniPlayerStyle.PILL, ThemeMode.DARK)
    @Config(qualifiers = "w400dp-h160dp-xhdpi") @Test fun miniPillLight() = mini("pill-light", MiniPlayerStyle.PILL, ThemeMode.LIGHT)
    @Config(qualifiers = "w400dp-h160dp-xhdpi") @Test fun miniSlimLight() = mini("slim-light", MiniPlayerStyle.SLIM, ThemeMode.LIGHT)
    @Config(qualifiers = "w400dp-h160dp-xhdpi") @Test fun bothPlayDark() = mini("both-dark", MiniPlayerStyle.CARD, ThemeMode.DARK, both = true)
    @Config(qualifiers = "w400dp-h160dp-xhdpi") @Test fun bothPlayLight() = mini("both-light", MiniPlayerStyle.CARD, ThemeMode.LIGHT, both = true)

    private fun player(name: String, look: String? = null, window: WindowLayout = WindowLayout.PHONE, font: Float = 1f, over: (AppSettings) -> AppSettings = { it }) {
        settings(look)
        show(window, font, over = over)
        elsewhere()
        openPlayer()
        shoot("player-$name")
        compose.onNodeWithTag(LiveTags.PLAY_HERE).assertIsDisplayed()
        val root = compose.onNodeWithTag("root").getBoundsInRoot()
        val b = compose.onNodeWithTag(LiveTags.PLAY_HERE).getBoundsInRoot()
        assertTrue("Play here is all on screen: $b in $root", b.bottom <= root.bottom && b.right <= root.right && b.left >= root.left && b.bottom - b.top >= androidx.compose.ui.unit.Dp(39f))
    }

    @Test fun playerAsPrismComes() = player("prism")
    @Test fun playerStudioLook() = player("studio", "studio")
    @Test fun playerVinylLook() = player("vinyl", "vinyl")
    @Test fun playerClassicLook() = player("classic", "classic")
    @Test fun playerWhite() = player("white") { it.copy(themeMode = ThemeMode.LIGHT, player = it.player.copy(background = PlayerBackground.WHITE)) }
    @Test fun playerEdgeToEdge() = player("edge-to-edge") { it.copy(fullBleedArtwork = true) }
    @Test fun playerLargeFont() = player("large-font", font = 2f)
    @Config(qualifiers = "w360dp-h640dp-xhdpi") @Test fun playerSmallPhoneLargeFont() = player("small-phone-large-font", window = WindowLayout(360, 640, false), font = 2f)
    @Config(qualifiers = "w860dp-h400dp-land-xhdpi") @Test fun playerLandscape() = player("landscape", window = WindowLayout(860, 400, true))
    @Config(qualifiers = "w860dp-h400dp-land-xhdpi") @Test fun playerLandscapeLargeFont() = player("landscape-large-font", window = WindowLayout(860, 400, true), font = 1.6f)
    @Config(qualifiers = "w1200dp-h800dp-land-xhdpi") @Test fun playerTablet() = player("tablet", window = WindowLayout(1200, 800, true))
    @Config(qualifiers = "w400dp-h406dp-xhdpi") @Test fun playerCoverScreen() = player("cover-screen", window = WindowLayout(400, 406, false))

    @Config(qualifiers = "w800dp-h900dp-xhdpi") @Test fun playerTabletop() =
        player("tabletop", window = WindowLayout(800, 900, false, tabletop = true, hinge = androidx.compose.ui.geometry.Rect(0f, 880f, 1600f, 920f)))

    @Test fun playerFile() {
        show()
        elsewhere(now(song = LiveSong(null, "Garage demo", "", kind = LiveKind.FILE), playing = false, coming = emptyList()))
        openPlayer()
        shoot("player-file-paused")
    }

    @Test fun playerStation() {
        show()
        elsewhere(now(song = LiveSong("st", "Night radio", "FM 98.2", cover, LiveKind.STATION), length = 0, coming = emptyList()))
        openPlayer()
        shoot("player-station")
    }

    @Test fun playerMoving() {
        remote.moving = CompletableDeferred()
        show()
        elsewhere()
        openPlayer()
        shoot("player")
        compose.onNodeWithTag(LiveTags.PLAY_HERE).performClick()
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(300)
        shoot("player-moving")
    }

    private fun lyrics(name: String, window: WindowLayout = WindowLayout.PHONE) {
        c.userLyrics.put("s1", lrc.mapIndexed { i, l -> "[01:%02d.00]%s".format(i * 6 - if (i == 0) 0 else 4, l) }.joinToString("\n"))
        show(window)
        // Paused: a moving clock is never idle.
        elsewhere(now(playing = false))
        openPlayer()
        if (!window.widePlayer) compose.onAllNodes(hasContentDescription(tr(R.string.lyrics)))[0].performClick()
        shoot("lyrics-$name")
        c.userLyrics.put("s1", "")
    }

    @Test fun lyricsOpen() = lyrics("phone")
    @Config(qualifiers = "w860dp-h400dp-land-xhdpi") @Test fun lyricsLandscape() = lyrics("landscape", WindowLayout(860, 400, true))

    @Test fun queueOpen() {
        show()
        elsewhere()
        openPlayer()
        compose.onNode(hasContentDescription(tr(R.string.up_next))).performClick()
        shoot("queue")
    }
}
