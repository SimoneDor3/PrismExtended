package com.prism.music

import android.app.Activity
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.core.view.WindowCompat
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.playback.together.PartyLink
import com.prism.music.ui.screens.partyMessage
import com.prism.music.ui.screens.settings.SettingsGroup
import com.prism.music.ui.screens.settings.SliderRow
import com.prism.music.ui.theme.PrismTheme
import com.prism.music.ui.tour.Coach
import com.prism.music.ui.tour.CoachLayer
import com.prism.music.ui.tour.CoachStep
import com.prism.music.ui.tour.Tour
import com.prism.music.ui.tour.TourAnchor
import com.prism.music.ui.tour.TourAnchors
import com.prism.music.ui.tour.TourOverlay
import com.prism.music.ui.tour.TourPlan
import com.prism.music.ui.tour.TourState
import com.prism.music.ui.tour.WHATS_NEW_SHOW_ME_TAG
import com.prism.music.ui.tour.tourAnchor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.time.ZoneId

/** The small faults the hands-on round of 1.9.1 found on the emulator (21 Dec 2026). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class HandsOnFaultsTest {
    @get:Rule val compose = createComposeRule()

    @After fun clean() { Coach.skip() }

    private fun slider(font: Float, value: String) = compose.setContent {
        val d = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(d.density, font)) {
            PrismTheme(AppSettings(themeMode = ThemeMode.DARK), artworkColor = null) {
                Box(Modifier.width(330.dp)) { SettingsGroup(null) { SliderRow("Bluetooth delay", 0f, 0f..500f, { value }) {} } }
            }
        }
    }

    @Test fun aLongValueInLargeTextDoesntSqueezeTheSlidersName() {
        slider(2f, "Phone speaker · None")
        val name = compose.onNodeWithText("Bluetooth delay").getUnclippedBoundsInRoot()
        assertTrue("two lines at most: $name", name.height <= 110.dp)
        val value = compose.onNodeWithText("Phone speaker · None").getUnclippedBoundsInRoot()
        assertTrue("the value is under it", value.top >= name.bottom)
    }

    @Test fun andAVeryLongOneInNormalTextTakesHalfTheRow() {
        slider(1f, "The name of a pair of headphones somebody typed in themselves · None")
        val value = compose.onNodeWithText("The name of a pair", substring = true).getUnclippedBoundsInRoot()
        assertTrue("$value", value.width <= 160.dp)
        assertTrue(compose.onNodeWithText("Bluetooth delay").getUnclippedBoundsInRoot().height <= 30.dp)
    }

    @Test fun yourPhonesLanguageIsThePhonesWhateverIsPickedForPrism() {
        // (What Android does with a picked language: the system's own resources carry it as well.)
        val arabic = java.util.Locale.forLanguageTag("ar")
        assertEquals("en-US", AppLanguage.phoneLocale(LocaleList.forLanguageTags("en-US,de"), arabic).toLanguageTag())
        assertEquals("before Android 13 there's only the one", "ar", AppLanguage.phoneLocale(null, arabic).toLanguageTag())
        assertEquals("ar", AppLanguage.phoneLocale(LocaleList.getEmptyLocaleList(), arabic).toLanguageTag())
    }

    @Test fun whatsNewHasLightStatusIconsInTheLightTheme() {
        lateinit var window: android.view.Window
        lateinit var view: android.view.View
        compose.setContent {
            view = LocalView.current
            window = (view.context as Activity).window
            // As the app leaves it in the light theme.
            androidx.compose.runtime.remember { WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = true }
            PrismTheme(AppSettings(themeMode = ThemeMode.LIGHT), artworkColor = null) {
                val nav = androidx.navigation.compose.rememberNavController()
                CompositionLocalProvider(com.prism.music.ui.theme.LocalContainer provides ApplicationProvider.getApplicationContext<PrismApp>().container, com.prism.music.ui.LocalNavigator provides androidx.compose.runtime.remember(nav) { com.prism.music.ui.Navigator(nav, {}) }) {
                    TourOverlay(TourPlan(welcome = false, steps = Tour.allSteps.filter { it.since == Tour.V1_9_1 }, start = 1), onOpen = {}, onDone = {})
                }
            }
        }
        compose.waitForIdle()
        assertFalse(WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars)
        // "Show me" is a dark glass button with white words, not the light theme's light gray one.
        val b = compose.onNodeWithTag(WHATS_NEW_SHOW_ME_TAG).captureToImage().asAndroidBitmap()
        val inside = b.getPixel(b.width / 6, b.height / 2)
        assertTrue("its color: ${Integer.toHexString(inside)}", android.graphics.Color.luminance(inside) < 0.1f)
        val page = compose.onRoot().captureToImage().asAndroidBitmap()
        java.io.File("build/hands-on").apply { mkdirs() }.resolve("whats-new-light.png").outputStream().use { page.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun aRowHalfUnderPrismsBarIsScrolledClearOfIt() {
        Coach.start(listOf(CoachStep(TourAnchor.PARTY_LINK, "Tap it.", { false })), label = "test")
        compose.setContent {
            PrismTheme(AppSettings(), artworkColor = null) {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        Box(Modifier.fillMaxWidth().height(620.dp))
                        Box(Modifier.size(300.dp, 120.dp).tourAnchor(TourAnchor.PARTY_LINK))
                        Box(Modifier.fillMaxWidth().height(600.dp))
                    }
                    Coach.run?.let { CoachLayer(it, TourState("together"), reduceMotion = true, bottomBar = 150.dp) }
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        val at = TourAnchors.boundsOf(TourAnchor.PARTY_LINK)!!
        assertTrue("its foot at ${at.bottom / 2} dp, the bar from 650", at.bottom <= 650 * 2 + 1f)
        assertTrue("and all of it shows", at.height >= 119 * 2f && at.top >= 0f)
    }

    /** At twice the text size the chip back to the cards lay over the coach's Skip. */
    @Test fun theChipBackToWhatsNewLeavesSkipFree() {
        Coach.start(listOf(CoachStep(TourAnchor.PARTY_LINK, "Tap it.", { false })), label = "test")
        com.prism.music.ui.tour.WhatsNewReturn.arm(TourPlan(welcome = false, steps = Tour.allSteps.filter { it.since == Tour.V1_9_1 }, start = 1), null, Coach.run)
        try {
            compose.setContent {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density, 2f)) {
                    PrismTheme(AppSettings(), artworkColor = null) {
                        val nav = androidx.navigation.compose.rememberNavController()
                        CompositionLocalProvider(com.prism.music.ui.LocalNavigator provides androidx.compose.runtime.remember(nav) { com.prism.music.ui.Navigator(nav, {}) }) {
                            Box(Modifier.fillMaxSize()) {
                                Box(Modifier.size(300.dp, 120.dp).align(androidx.compose.ui.Alignment.Center).tourAnchor(TourAnchor.PARTY_LINK))
                                Coach.run?.let { CoachLayer(it, TourState("together"), reduceMotion = true) }
                                com.prism.music.ui.tour.BackToWhatsNew {}
                            }
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            val skip = compose.onNodeWithTag(com.prism.music.ui.tour.COACH_SKIP_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
            val chip = compose.onNodeWithTag(com.prism.music.ui.tour.WHATS_NEW_BACK_TAG, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("Skip $skip, the chip $chip", chip.top >= skip.bottom || chip.right <= skip.left || chip.left >= skip.right)
        } finally { com.prism.music.ui.tour.WhatsNewReturn.clear() }
    }

    @Test fun thePartysMessageSaysWhatItIsAndWhen() {
        val app = ApplicationProvider.getApplicationContext<PrismApp>()
        val zone = ZoneId.of("America/New_York")
        val now = Instant.parse("2026-12-21T01:00:00Z").toEpochMilli()
        val songs = listOf('a', 'b').map { Song(it.toString().repeat(10) + "A", "Song $it", listOf(ArtistRef("Someone")), durationSec = 200) }
        val plan = PartyLink.pick(songs).plan(now + 60 * 60_000L)
        val link = PartyLink.of(plan)!!
        val text = partyMessage(app, plan, link, now, zone)
        assertTrue(text, text.contains("Party by link") && text.contains("9:00") && text.contains("EST"))
        assertEquals("Prism still finds the link in it", plan, PartyLink.findIn(text, now)?.plan)
    }

    /** Turning the phone set the bars' icons by the phone's own light mode, on whatever page Prism showed. */
    @Test fun turningThePhoneKeepsTheIconsThereAre() {
        val activity = org.robolectric.Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).get()
        activity.prismEdgeToEdge()
        val decor = activity.window.decorView
        val bars = WindowCompat.getInsetsController(activity.window, decor)
        assertTrue("a light phone: dark icons until Prism says", bars.isAppearanceLightStatusBars)
        bars.isAppearanceLightStatusBars = false
        bars.isAppearanceLightNavigationBars = false
        decor.dispatchConfigurationChanged(Configuration(activity.resources.configuration).apply { orientation = Configuration.ORIENTATION_LANDSCAPE })
        assertFalse(bars.isAppearanceLightStatusBars)
        assertFalse(bars.isAppearanceLightNavigationBars)
    }
}
