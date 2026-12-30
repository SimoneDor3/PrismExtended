package com.prism.music

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.ui.components.ItemCarousel
import com.prism.music.ui.components.LocalSquareVideoCards
import com.prism.music.ui.components.wideCard
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * #804: music videos on Home can have square cards like songs. A mixed row each way, drawn to
 * app/build/design-previews/home-videos-{wide,square}.png.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w480dp-h640dp-xhdpi")
class HomeSquareVideosTest {
    @get:Rule val compose = createComposeRule()

    private val container = lazy { AppContainer(RuntimeEnvironment.getApplication()) }

    @org.junit.After fun close() { container.closeAfterTest() }

    private val song = SongItem(Song(id = "aaaaaaaaaaa", title = "A song", thumbnail = null))
    private val video = SongItem(Song(id = "bbbbbbbbbbb", title = "A music video", thumbnail = null, isVideo = true))

    /** A Look that changes it says it changes the layout, as Home's other choices do, not the player. */
    @Test fun aLookCountsItAsLayout() {
        com.prism.music.Strings.resources = RuntimeEnvironment.getApplication().resources
        fun said(key: String) = com.prism.music.data.looks.LookLabels.summary(listOf(key), icons = false)
        org.junit.Assert.assertEquals(said("library_view"), said("home_square_videos"))
        org.junit.Assert.assertNotEquals(said("queue_tidy"), said("home_square_videos"))
    }

    @Test fun onlyAVideoIsWideAndOnlyWhenNotAskedSquare() {
        assertTrue(wideCard(video, square = false))
        assertFalse(wideCard(video, square = true))
        assertFalse(wideCard(song, square = false))
        assertFalse(wideCard(song, square = true))
        assertFalse(AppSettings().view.homeSquareVideos)
    }

    private fun row(square: Boolean, name: String) {
        val settings = AppSettings(themeMode = ThemeMode.DARK)
        compose.setContent {
            CompositionLocalProvider(LocalContainer provides container.value) {
                PrismTheme(settings, artworkColor = null) {
                    CompositionLocalProvider(LocalSquareVideoCards provides square) {
                        Column(Modifier.background(MaterialTheme.colorScheme.background).padding(vertical = 16.dp)) {
                            ItemCarousel(listOf(song, video, song.copy(song = song.song.copy(id = "ccccccccccc", title = "Another song"))), {})
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        val dir = File("build/design-previews").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Where the card after the video starts, measured from the video's own start. */
    private fun videoCardWidth() =
        compose.onNodeWithText("Another song", useUnmergedTree = true).getUnclippedBoundsInRoot().left -
            compose.onNodeWithText("A music video", useUnmergedTree = true).getUnclippedBoundsInRoot().left

    private fun songCardWidth() =
        compose.onNodeWithText("A music video", useUnmergedTree = true).getUnclippedBoundsInRoot().left -
            compose.onNodeWithText("A song", useUnmergedTree = true).getUnclippedBoundsInRoot().left

    @Test fun wideAsItComes() {
        row(square = false, "home-videos-wide")
        assertTrue("${videoCardWidth()} > ${songCardWidth()}", videoCardWidth() > songCardWidth() + 40.dp)
    }

    @Test fun squareWhenPicked() {
        row(square = true, "home-videos-square")
        assertTrue("${videoCardWidth()} = ${songCardWidth()}", (videoCardWidth() - songCardWidth()).value < 1f && (songCardWidth() - videoCardWidth()).value < 1f)
    }
}
