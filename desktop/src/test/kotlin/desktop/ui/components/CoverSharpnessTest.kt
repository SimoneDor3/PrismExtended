package desktop.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prism.music.data.prefs.AppSettings
import desktop.ui.player.PlayerTestKit
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Covers on screen are asked for at the size of their slot (W6: YouTube's 60 and 120 px links looked blocky). */
class CoverSharpnessTest {
    @get:Rule val rule = createComposeRule()

    private val asked = CopyOnWriteArrayList<String>()
    private fun loader(picture: (String) -> ByteArray = PlayerTestKit::coverPng) = DesktopImageLoader(
        OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            asked += url
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(picture(url).toResponseBody("image/png".toMediaType())).build()
        }.build(),
    )

    private fun show(thumbnail: String, side: Dp) {
        val images = loader()
        rule.setContent {
            CompositionLocalProvider(LocalDesktopImageLoader provides images) {
                PrismDesktopTheme(settings = AppSettings(), systemDark = false) { CoverArt(thumbnail, "seed", modifier = Modifier.size(side)) }
            }
        }
        rule.waitUntil(5_000) { asked.isNotEmpty() }
        rule.waitForIdle()
    }

    @Test fun aTinyGoogleLinkIsAskedForAtTheTilesSize() {
        show("https://lh3.googleusercontent.com/made-up=w60-h60-l90-rj", 158.dp)
        assertEquals(listOf("https://lh3.googleusercontent.com/made-up=w256-h256-l90-rj"), asked.toList())
    }

    @Test fun theFullPlayersCoverIsAskedForLarge() {
        show("https://lh3.googleusercontent.com/made-up=w120-h120-l90-rj", 420.dp)
        assertEquals(listOf("https://lh3.googleusercontent.com/made-up=w640-h640-l90-rj"), asked.toList())
    }

    @Test fun otherLinksAreAskedForAsTheyAre() {
        show("https://i.ytimg.com/vi/made-up/hq720.jpg?sqp=x", 158.dp)
        assertEquals(listOf("https://i.ytimg.com/vi/made-up/hq720.jpg?sqp=x"), asked.toList())
    }

    @Test fun aHugePictureIsNotKeptWhole() {
        val huge = Surface.makeRasterN32Premul(3000, 3000).makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)!!.bytes
        val kept = runBlocking { loader { huge }.load("https://covers.test/huge.png") }!!
        assertTrue("${kept.width} px", kept.width <= 1200)
    }
}
