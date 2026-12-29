package com.prism.music.ui.screens

import com.prism.music.ui.popBackFromCode
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.prism.music.AppLanguage
import com.prism.music.R
import com.prism.music.data.FirstRunSetup
import com.prism.music.data.looks.BuiltInLooks
import com.prism.music.data.looks.Look
import com.prism.music.tr
import com.prism.music.ui.Routes
import com.prism.music.ui.components.PrismButton
import com.prism.music.ui.components.PrismOutlinedButton
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.components.RoundAction
import com.prism.music.ui.components.frostFill
import com.prism.music.ui.components.pageTitleStyle
import com.prism.music.ui.screens.settings.PickListOption
import com.prism.music.ui.theme.BackdropScreen
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.LocalUi
import com.prism.music.ui.theme.PrismIcons
import com.prism.music.ui.theme.PrismTokens
import com.prism.music.ui.theme.ScreenBackdrop
import com.prism.music.ui.theme.hairline
import com.prism.music.ui.theme.isAppDark
import kotlinx.coroutines.launch

/*
 * The first run's pages: the set-up (1.9.1, a new install: language, look, music), the welcome screen (an install that
 * was there before and isn't set up), a Prism Account and the artist picker.
 */

const val SETUP_TAG = "setup"
const val SETUP_NEXT_TAG = "setup:next"
const val SETUP_SKIP_TAG = "setup:skip"
const val SETUP_LANGUAGES_TAG = "setup:languages"
const val SETUP_LANGUAGE_TAG = "setup:language"
const val SETUP_SCROLL_TAG = "setup:scroll"
fun setupLookTag(id: String) = "setup:look:$id"

/**
 * The Looks the set-up offers, "As Prism comes" first: a light one with serif type, one in neon on dark, a soft rounded
 * one and black and white. None of them changes the icons, which would need a restart to show.
 */
internal val setupLooks: List<String> = listOf("prism", "paper", "neon", "soft", "minimal")

/** The pages of the first run in Prism's navigation graph. [goRoot]: set up, on to the app. */
fun NavGraphBuilder.firstRunPages(nav: NavHostController, bottomPadding: Dp, goRoot: () -> Unit) {
    val pickArtists = { nav.navigate(Routes.PICK_ARTISTS + "?onboarding=true") }
    composable(Routes.WELCOME) {
        WelcomeScreen(
            onSignIn = { nav.navigate(Routes.LOGIN) },
            // A Prism Account (on this phone), then a few artists, so the mixes and Release Radar have something to start from.
            onAccount = { nav.navigate(Routes.ACCOUNT + "?onboarding=true") },
            onSkip = pickArtists,
        )
    }
    composable(Routes.SETUP) {
        ScreenBackdrop(BackdropScreen.HOME) {
            SetupScreen(
                onAccount = { nav.navigate(Routes.ACCOUNT + "?onboarding=true") },
                onSignIn = { nav.navigate(Routes.LOGIN) },
                onImport = { nav.navigate(Routes.IMPORT) },
                onDone = pickArtists,
            )
        }
    }
    composable(
        Routes.ACCOUNT + "?onboarding={onboarding}",
        listOf(navArgument("onboarding") { type = NavType.BoolType; defaultValue = false }),
    ) {
        val onboarding = it.arguments?.getBoolean("onboarding") == true
        ScreenBackdrop(BackdropScreen.SETTINGS) {
            PrismAccountScreen(onboarding, if (onboarding) 0.dp else bottomPadding) {
                if (onboarding) pickArtists() else nav.popBackFromCode()
            }
        }
    }
    composable(
        Routes.PICK_ARTISTS + "?onboarding={onboarding}",
        listOf(navArgument("onboarding") { type = NavType.BoolType; defaultValue = false }),
    ) {
        val onboarding = it.arguments?.getBoolean("onboarding") == true
        val c = LocalContainer.current
        ScreenBackdrop(BackdropScreen.HOME) {
            PickArtistsScreen(onboarding, if (onboarding) 0.dp else bottomPadding) {
                if (onboarding) { c.settings.setOnboarded(true); goRoot() } else nav.popBackFromCode()
            }
        }
    }
}

/**
 * The set-up: three short steps, each with Back (after the first) and a way past it. The step is stored
 * (`BehaviorPrefs.setupStep`). [onDone]: skipped to the end, on to the artist picker.
 */
@Composable
fun SetupScreen(
    onAccount: () -> Unit,
    onSignIn: () -> Unit,
    onImport: () -> Unit,
    onDone: () -> Unit,
    pickLanguage: (Context, String) -> Unit = AppLanguage::pick,
) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val step = LocalAppSettings.current.behavior.setupStep.coerceIn(FirstRunSetup.LANGUAGE, FirstRunSetup.STEPS)
    fun go(to: Int) = c.settings.setSetupStep(to)
    val back = step > FirstRunSetup.LANGUAGE
    BackHandler(back) { go(step - 1) }
    Box(Modifier.fillMaxSize().safeDrawingPadding().testTag(SETUP_TAG), contentAlignment = Alignment.TopCenter) {
        // A phone's width in the middle on a tablet.
        Column(Modifier.widthIn(max = 480.dp).fillMaxSize()) {
            SetupTop(step, onBack = if (back) ({ go(step - 1) }) else null, onSkip = if (step < FirstRunSetup.STEPS) ({ go(step + 1) }) else null)
            val middle = Modifier.weight(1f).fillMaxWidth()
            when (step) {
                FirstRunSetup.LANGUAGE -> LanguageStep(middle) { tag ->
                    // Stored before the change: it restarts Prism, which comes back to this step.
                    scope.launch { c.settings.keepSetupStep(FirstRunSetup.LANGUAGE); pickLanguage(context, tag) }
                }
                FirstRunSetup.LOOK -> LookStep(middle)
                else -> MusicStep(middle, onAccount, onSignIn, onImport)
            }
            val below = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp).heightIn(min = 52.dp)
            if (step < FirstRunSetup.STEPS) PrismButton(onClick = { go(step + 1) }, below.testTag(SETUP_NEXT_TAG)) { Text(tr(R.string.setup_next), textAlign = TextAlign.Center) }
            else PrismTextButton(onClick = onDone, below.testTag(SETUP_SKIP_TAG)) { Text(tr(R.string.skip_for_now), textAlign = TextAlign.Center) }
        }
    }
}

/** Back, where one is, three dots (read as "2 of 3"), and Skip. */
@Composable
private fun SetupTop(step: Int, onBack: (() -> Unit)?, onSkip: (() -> Unit)?) {
    val ink = MaterialTheme.colorScheme.onSurface
    Box(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 12.dp, vertical = 6.dp)) {
        if (onBack != null) Box(Modifier.align(Alignment.CenterStart)) { RoundAction(PrismIcons.ArrowBack, tr(R.string.back), glass = true, onClick = onBack) }
        val where = tr(R.string.reorder_position, step, FirstRunSetup.STEPS)
        Row(Modifier.align(Alignment.Center).semantics(mergeDescendants = true) { contentDescription = where }.padding(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (i in 1..FirstRunSetup.STEPS) Box(Modifier.size(8.dp).clip(CircleShape).background(ink.copy(alpha = if (i == step) 0.9f else 0.25f)))
        }
        if (onSkip != null) PrismTextButton(onClick = onSkip, Modifier.align(Alignment.CenterEnd).testTag(SETUP_SKIP_TAG)) { Text(tr(R.string.skip)) }
    }
}

@Composable
private fun SetupTitle(text: String) {
    Text(text, Modifier.padding(horizontal = 24.dp).semantics { heading() }, style = pageTitleStyle())
}

/** The phone's language (preselected), then every language Prism has, each by its own name, as Settings lists them. */
@Composable
private fun LanguageStep(modifier: Modifier, onPick: (String) -> Unit) {
    val context = LocalContext.current
    val picked = remember { AppLanguage.picked(context) }
    val phone = remember { AppLanguage.phoneLocale(context) }
    val phoneName = remember { phone.getDisplayName(phone).replaceFirstChar { it.titlecase() } }
    val languages = remember {
        listOf(AppLanguage.PHONE) + AppLanguage.available.sortedWith(compareBy(java.text.Collator.getInstance(java.util.Locale.ROOT)) { AppLanguage.nativeName(it) })
    }
    val now = languages.firstOrNull { it.equals(picked, ignoreCase = true) } ?: AppLanguage.PHONE
    LazyColumn(modifier.testTag(SETUP_LANGUAGES_TAG)) {
        item(key = "head") {
            Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 12.dp)) {
                Text(tr(R.string.app_name), style = MaterialTheme.typography.displaySmall)
                Text(tr(R.string.your_music_refracted), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(20.dp))
                Text(tr(R.string.language), Modifier.semantics { heading() }, style = pageTitleStyle())
            }
        }
        items(languages, key = { it.ifEmpty { "phone" } }) { tag ->
            val label = if (tag == AppLanguage.PHONE) tr(R.string.your_phone_s_language) else AppLanguage.nativeName(tag)
            val second = if (tag == AppLanguage.PHONE) phoneName
            else java.util.Locale.forLanguageTag(tag).getDisplayName(java.util.Locale.getDefault()).replaceFirstChar { it.titlecase() }.takeIf { it != label }
            PickListOption(label, second, tag == now, SETUP_LANGUAGE_TAG) { if (tag != now) onPick(tag) }
        }
    }
}

/**
 * A few of Prism's own Looks, each a small Home drawn from the Look itself (still pictures: nothing in them moves). A tap
 * puts it on, and Prism's own, first, takes it off again.
 */
@Composable
private fun LookStep(modifier: Modifier) {
    val c = LocalContainer.current
    val current by c.looks.currentId.collectAsState()
    val on = current ?: "prism"
    val looks = remember { setupLooks.mapNotNull { BuiltInLooks.of(it) } }
    Column(modifier.verticalScroll(rememberScrollState()).testTag(SETUP_SCROLL_TAG)) {
        SetupTitle(tr(R.string.setup_look_title))
        Text(
            tr(R.string.setup_look_hint), Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val fontScale = LocalDensity.current.fontScale
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            // Three across, or two where names in large text wouldn't fit.
            val across = if (maxWidth / fontScale >= 300.dp) 3 else 2
            val card = (maxWidth - 10.dp * (across - 1)) / across
            val phone = min(card - 20.dp, 120.dp)
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                looks.chunked(across).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { look ->
                            LookCard(look, look.id == on, phone, Modifier.weight(1f)) {
                                // On the app's own scope: it goes on even if the step is left at once.
                                if (look.id != on) c.scope.launch { c.looks.apply(look, quiet = true) }
                            }
                        }
                        repeat(across - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun LookCard(look: Look, on: Boolean, phone: Dp, modifier: Modifier, onClick: () -> Unit) {
    val c = LocalContainer.current
    val app = LocalAppSettings.current
    val ui = LocalUi.current
    val scheme = MaterialTheme.colorScheme
    val s = remember(look, app) { c.looks.preview(look) }
    Column(
        modifier.clip(ui.tile).background(frostFill(if (on) 2.6f else 1f))
            .then(if (on) Modifier.border(2.dp, PrismTokens.spectrumRing(), ui.tile) else Modifier.border(1.dp, scheme.hairline, ui.tile))
            .testTag(setupLookTag(look.id)).selectable(selected = on, role = Role.RadioButton, onClick = onClick).padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.clearAndSetSemantics {}) {
            PreviewPhone(phone) { LookTheme(s, isAppDark(s)) { colors -> MiniHome(colors, null) } }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            if (look.id == "prism") tr(R.string.setup_as_prism_comes) else look.name,
            style = MaterialTheme.typography.labelLarge, color = scheme.onSurface, textAlign = TextAlign.Center,
        )
    }
}

/** Where the music comes from: today's ways, in plain words. */
@Composable
private fun MusicStep(modifier: Modifier, onAccount: () -> Unit, onSignIn: () -> Unit, onImport: () -> Unit) {
    val restore = rememberRestoreFlow()
    Column(modifier.verticalScroll(rememberScrollState()).testTag(SETUP_SCROLL_TAG)) {
        SetupTitle(tr(R.string.setup_music_title))
        Spacer(Modifier.height(16.dp))
        val wide = Modifier.fillMaxWidth().heightIn(min = 52.dp)
        Column(Modifier.padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            MusicChoice(tr(R.string.kept_on_this_phone_no_email)) {
                PrismButton(onClick = onAccount, wide) { Text(tr(R.string.make_a_prism_account), textAlign = TextAlign.Center) }
            }
            MusicChoice(tr(R.string.welcome_line_music)) {
                PrismOutlinedButton(onClick = onSignIn, wide) { Text(tr(R.string.sign_in_with_google), textAlign = TextAlign.Center) }
            }
            MusicChoice(tr(R.string.from_spotify_apple_music_and_more)) {
                PrismOutlinedButton(onClick = onImport, wide) { Text(tr(R.string.import_playlist), textAlign = TextAlign.Center) }
            }
            PrismTextButton(onClick = restore, wide) { Text(tr(R.string.restore_from_a_backup), textAlign = TextAlign.Center) }
        }
    }
}

/** A button and, under it, what it does. */
@Composable
private fun MusicChoice(line: String, button: @Composable ColumnScope.() -> Unit) {
    Column {
        button()
        Text(
            line, Modifier.fillMaxWidth().padding(top = 6.dp), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
