package com.prism.music

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.prism.music.data.FirstRunSetup
import com.prism.music.data.looks.BuiltInLooks
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.Routes
import com.prism.music.ui.screens.SETUP_LANGUAGES_TAG
import com.prism.music.ui.screens.SETUP_NEXT_TAG
import com.prism.music.ui.screens.SETUP_SKIP_TAG
import com.prism.music.ui.screens.SETUP_TAG
import com.prism.music.ui.screens.SetupScreen
import com.prism.music.ui.screens.StoredSettings
import com.prism.music.ui.screens.firstRunPages
import com.prism.music.ui.screens.setupLookTag
import com.prism.music.ui.screens.setupLooks
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * 1.9.1 (N11): a new install's set-up, walked on the app's own pages of the first run ([firstRunPages]) with a real
 * container: the whole way, skipping each step, Back, a language change, the Looks, and large text, right to left,
 * landscape and a tablet. Pictures of each step go to build/firstrun/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h740dp-xhdpi", application = android.app.Application::class)
class SetupFlowTest {
    @get:Rule val compose = createComposeRule()

    private val app get() = RuntimeEnvironment.getApplication()
    private val made = lazy { AppContainer(app) }
    private val c by made
    private var nav: NavHostController? = null

    @Before fun fresh() = runBlocking {
        // This test's own language, not the one an earlier test's app read.
        Strings.resources = app.resources
        c.settings.editNow { it.clear() }
        File(app.filesDir, "looks").deleteRecursively()
        app.getSharedPreferences("looks", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        c.account.delete()
        stored { !it.onboarded && it.behavior.setupStep == 0 && it.themeMode == AppSettings().themeMode }
        Unit
    }

    @After fun close() {
        runCatching { runBlocking { c.settings.editNow { it.clear() } } }
        made.closeAfterTest()
        Strings.resources = null
    }

    private fun stored(cond: (AppSettings) -> Boolean): AppSettings = runBlocking { withTimeout(8_000) { c.settings.stored.first(cond) } }

    private fun await(what: String, check: () -> Boolean) {
        runCatching { compose.waitUntil(10_000) { check() } }.onFailure { throw AssertionError("Waited in vain for $what", it) }
        compose.waitForIdle()
    }

    private fun startAt(step: Int) = runBlocking { c.settings.keepSetupStep(step) }.also { stored { s -> s.behavior.setupStep == step } }

    private fun onTag(tag: String) = compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty()

    private fun said(text: String) = compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()

    /** The set-up is showing step [step]. */
    private fun at(step: Int) = await("step $step") {
        compose.onAllNodes(hasContentDescription(tr(R.string.reorder_position, step, FirstRunSetup.STEPS))).fetchSemanticsNodes().isNotEmpty()
    }

    private val route get() = nav?.currentDestination?.route?.substringBefore('?')

    /** The first run's own pages, with stand-ins for the pages they lead out to. */
    private fun graph(fontScale: Float = 1f, rtl: Boolean = false) {
        compose.setContent {
            val s by c.settings.flow.collectAsState()
            val controller = rememberNavController().also { nav = it }
            val d = LocalDensity.current
            val direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
            CompositionLocalProvider(
                LocalContainer provides c, LocalNavigator provides Navigator(controller, openPlayer = {}),
                LocalDensity provides Density(d.density, fontScale), LocalLayoutDirection provides direction,
            ) {
                PrismTheme(s, artworkColor = null) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        StoredSettings {
                            NavHost(controller, startDestination = remember { FirstRunSetup.start(s, setUp = true, root = Routes.HOME) }) {
                                firstRunPages(controller, 0.dp) { controller.navigate(Routes.HOME) { popUpTo(controller.graph.id) { inclusive = true } } }
                                composable(Routes.LOGIN) { Text("the sign-in page") }
                                composable(Routes.IMPORT) { Text("the import page") }
                                composable(Routes.HOME) { Text("home") }
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun next() { compose.onNodeWithTag(SETUP_NEXT_TAG).performClick(); compose.waitForIdle() }
    private fun skip() { compose.onNodeWithTag(SETUP_SKIP_TAG).performClick(); compose.waitForIdle() }
    private fun back() { compose.onNodeWithContentDescription(tr(R.string.back)).performClick(); compose.waitForIdle() }
    private fun button(label: String) = compose.onNode(hasText(label) and hasClickAction())

    // ------------------------------------------------------------------ The way through

    @Test fun theWholeWayThroughEndsOnHomeSetUp() {
        startAt(FirstRunSetup.LANGUAGE)
        graph()
        at(1)
        next(); at(2)
        next(); at(3)
        button(tr(R.string.make_a_prism_account)).performClick()
        await("the account page") { route == Routes.ACCOUNT }
        compose.onNode(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.SetText)).performScrollTo().performTextInput("Ada")
        button(tr(R.string.make_my_account)).performScrollTo().performClick()
        await("the artists") { route == Routes.PICK_ARTISTS }
        button(tr(R.string.skip)).performClick()
        await("home") { route == Routes.HOME }
        val s = stored { it.onboarded }
        assertEquals("no step is left behind", 0, s.behavior.setupStep)
        assertEquals("Ada", c.account.profile.value?.name)
    }

    @Test fun signInAndImportOpenTheirPagesAndBackComesToTheMusicStep() {
        startAt(FirstRunSetup.MUSIC)
        graph()
        at(3)
        button(tr(R.string.sign_in_with_google)).performClick()
        await("the sign-in") { route == Routes.LOGIN }
        compose.runOnUiThread { nav!!.popBackStack() }
        at(3)
        button(tr(R.string.import_playlist)).performScrollTo().performClick()
        await("the import page") { route == Routes.IMPORT }
        compose.runOnUiThread { nav!!.popBackStack() }
        at(3)
        assertTrue(said(tr(R.string.restore_from_a_backup)))
    }

    @Test fun everyStepCanBeSkipped() {
        startAt(FirstRunSetup.LANGUAGE)
        graph()
        at(1); skip()
        at(2); skip()
        at(3)
        assertTrue(said(tr(R.string.skip_for_now)))
        skip()
        await("the artists") { route == Routes.PICK_ARTISTS }
    }

    @Test fun backGoesOneStepBack() {
        startAt(FirstRunSetup.MUSIC)
        graph()
        at(3)
        back(); at(2)
        assertEquals(2, stored { it.behavior.setupStep == 2 }.behavior.setupStep)
        back(); at(1)
        compose.onNodeWithContentDescription(tr(R.string.back)).assertDoesNotExist()
        next(); at(2)
    }

    // ------------------------------------------------------------------ Language

    @Test fun aLanguageChangeKeepsTheStepAndTheWordsChange() {
        // No step stored yet (the activity's own write still on its way): the pick itself must keep it.
        var picked by mutableStateOf<String?>(null)
        var stepWhenPicked = -1
        var made by mutableStateOf(0)
        compose.setContent {
            val s by c.settings.stored.collectAsState()
            CompositionLocalProvider(LocalContainer provides c) {
                PrismTheme(s, artworkColor = null) {
                    // [made]: the screen made again, as after a restart in the picked language.
                    key(made) {
                        StoredSettings {
                            SetupScreen({}, {}, {}, {}, pickLanguage = { _, tag ->
                                stepWhenPicked = runBlocking { c.settings.prefsLatest() }.let { c.settings.storedOf(it).behavior.setupStep }
                                picked = tag
                            })
                        }
                    }
                }
            }
        }
        at(1)
        val english = tr(R.string.setup_next)
        compose.onNodeWithTag(SETUP_LANGUAGES_TAG).performScrollToNode(hasText("Español"))
        compose.onNode(hasText("Español")).performClick()
        await("the pick") { picked != null }
        assertEquals("es", picked)
        assertEquals("the step is in the store before the restart", FirstRunSetup.LANGUAGE, stepWhenPicked)
        // The restart: Prism comes back in Spanish, its screen made again.
        val spanish = android.content.res.Configuration(app.resources.configuration).apply { setLocale(java.util.Locale.forLanguageTag("es")) }
        Strings.resources = app.createConfigurationContext(spanish).resources
        made++
        compose.waitForIdle()
        assertEquals("Siguiente", tr(R.string.setup_next))
        assertTrue(english != "Siguiente")
        at(1)
        await("Spanish words") { said("Siguiente") }
    }

    // ------------------------------------------------------------------ Looks

    private fun look(id: String) = compose.onNodeWithTag(setupLookTag(id))

    private fun putOn(id: String) {
        look(id).performScrollTo().performClick()
        await("the Look $id") { c.looks.currentId.value == id }
    }

    private fun backedUp() = runBlocking { c.settings.forBackup(settings = true, accounts = true) }

    @Test fun asPrismComesIsFirstPreselectedAndTheOtherLooksArePrismsOwn() {
        startAt(FirstRunSetup.LOOK)
        graph()
        at(2)
        assertEquals("prism", setupLooks.first())
        assertEquals("five, none of them a flag", 5, setupLooks.mapNotNull { BuiltInLooks.of(it) }.size)
        look("prism").assertIsSelected()
        look("prism").assert(hasText(tr(R.string.setup_as_prism_comes)))
        for (id in setupLooks.drop(1)) {
            look(id).performScrollTo().assertIsNotSelected()
            // TalkBack hears the Look's name and whether it is on, not the little picture's words.
            assertEquals(listOf(BuiltInLooks.of(id)!!.name), look(id).fetchSemanticsNode().config[SemanticsProperties.Text].map { it.text })
        }
    }

    @Test fun aLookGoesOnAtOnceAndAsPrismComesPutsTheSettingsBackAsTheyWere() {
        startAt(FirstRunSetup.LOOK)
        val asInstalled = backedUp()
        graph()
        at(2)
        putOn("paper")
        assertEquals(ThemeMode.LIGHT, stored { it.themeMode == ThemeMode.LIGHT }.themeMode)
        look("paper").assertIsSelected()
        putOn("minimal")
        putOn("prism")
        assertEquals("byte for byte as a fresh install's", asInstalled, backedUp())
        assertEquals("nothing for Undo or History", emptyList<Any>(), c.looks.steps.value)
        assertEquals("and no Look of the listener's own kept", emptyList<Any>(), c.looks.mine.value)
    }

    /** Taps faster than a Look lands: still nothing for Undo or History. */
    @Test fun looksTappedInQuickSuccessionLeaveNoHistory() {
        startAt(FirstRunSetup.LOOK)
        runBlocking {
            c.looks.apply(BuiltInLooks.of("paper")!!, quiet = true)
            c.looks.apply(BuiltInLooks.of("neon")!!, quiet = true)
            c.looks.apply(BuiltInLooks.of("minimal")!!, quiet = true)
        }
        runBlocking { withTimeout(8_000) { c.looks.currentId.first { it == "minimal" } } }
        Thread.sleep(500)
        assertEquals(emptyList<Any>(), c.looks.steps.value)
    }

    @Test fun finishedOnAsPrismComesTheSettingsAreAFreshInstalls() {
        // A fresh install set up without the set-up, then the same through it, with a Look tried and put back.
        runBlocking { c.looks.currentId.first { it == "prism" } }
        c.settings.setOnboarded(true)
        stored { it.onboarded }
        val fresh = backedUp()
        runBlocking { c.settings.editNow { it.clear() } }
        stored { !it.onboarded }
        startAt(FirstRunSetup.LOOK)
        graph()
        at(2)
        putOn("neon")
        putOn("prism")
        skip(); at(3); skip()
        await("the artists") { route == Routes.PICK_ARTISTS }
        button(tr(R.string.skip)).performClick()
        stored { it.onboarded }
        assertEquals(fresh, backedUp())
    }

    @Test fun aLookPickedStaysOnAfterTheSetUp() {
        startAt(FirstRunSetup.LOOK)
        graph()
        at(2)
        putOn("soft")
        skip(); at(3); skip()
        await("the artists") { route == Routes.PICK_ARTISTS }
        button(tr(R.string.skip)).performClick()
        stored { it.onboarded && it.behavior.newInstallLook }
        await("Soft still on") { c.looks.currentId.value == "soft" }
        assertEquals(emptyList<Any>(), c.looks.steps.value)
    }

    // ------------------------------------------------------------------ Size, direction, pictures

    private fun save(name: String) {
        val shot = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = File("build/firstrun").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Every step: its way on is on screen, and each of its choices can be scrolled to. A picture of each. */
    private fun walk(name: String, fontScale: Float = 1f, rtl: Boolean = false, theme: ThemeMode? = null) {
        theme?.let { c.settings.setThemeMode(it); stored { s -> s.themeMode == it } }
        startAt(FirstRunSetup.LANGUAGE)
        graph(fontScale, rtl)
        at(1)
        if (rtl) assertTrue("in Arabic", said(tr(R.string.setup_next)) && tr(R.string.setup_next) != "Next")
        compose.onNodeWithTag(SETUP_NEXT_TAG).assertIsDisplayed()
        compose.onNodeWithTag(SETUP_SKIP_TAG).assertIsDisplayed()
        compose.onNodeWithTag(SETUP_TAG).assertIsDisplayed()
        save("$name-1-language")
        next(); at(2)
        compose.onNodeWithTag(SETUP_NEXT_TAG).assertIsDisplayed()
        compose.onNodeWithTag(SETUP_SKIP_TAG).assertIsDisplayed()
        save("$name-2-look")
        for (id in setupLooks) look(id).performScrollTo().assertIsDisplayed()
        next(); at(3)
        compose.onNodeWithTag(SETUP_SKIP_TAG).assertIsDisplayed()
        save("$name-3-music")
        for (label in listOf(R.string.make_a_prism_account, R.string.sign_in_with_google, R.string.import_playlist, R.string.restore_from_a_backup)) {
            button(tr(label)).performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun picturesInTheDark() = walk("dark", theme = ThemeMode.DARK)

    @Test fun picturesInTheLight() = walk("light", theme = ThemeMode.LIGHT)

    @Test @Config(qualifiers = "w320dp-h569dp-xhdpi")
    fun theLargestTextOnASmallPhone() = walk("largest", fontScale = 2f)

    @Test @Config(qualifiers = "ar-rEG-ldrtl-w360dp-h740dp-xhdpi")
    fun arabicRightToLeft() = walk("arabic", rtl = true)

    @Test @Config(qualifiers = "w740dp-h360dp-land-xhdpi")
    fun aPhoneOnItsSideWithLargeText() = walk("landscape", fontScale = 1.5f)

    @Test @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun aTabletKeepsAPhonesWidthInTheMiddle() {
        walk("tablet")
        val root = compose.onRoot().fetchSemanticsNode().size.width
        val dots = compose.onNodeWithTag(SETUP_SKIP_TAG).fetchSemanticsNode().boundsInRoot
        assertTrue("the set-up stays in the middle: $dots of $root", dots.right <= root / 2 + 240 + 1 && dots.left >= root / 2 - 240 - 1)
    }
}
