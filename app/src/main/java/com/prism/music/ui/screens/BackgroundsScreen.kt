package com.prism.music.ui.screens

import com.prism.music.R
import com.prism.music.tr
import com.prism.music.ui.components.PrismSlider
import com.prism.music.ui.components.PrismSwitch
import com.prism.music.ui.components.PrismTextButton
import com.prism.music.ui.theme.PrismIcons
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.prism.music.ui.components.pane
import com.prism.music.ui.theme.Backdrop
import com.prism.music.ui.theme.BackdropLayer
import com.prism.music.ui.theme.BackdropScreen
import com.prism.music.ui.theme.screensOnly
import com.prism.music.ui.theme.LocalContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Settings → Appearance → Backgrounds: a background for each main screen, ready-made or your own photo. [forPlayer]
 * (1.7.4, Settings → Player → Background → A background): the same choices for the player alone, drawn there dark.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackgroundsScreen(bottomPadding: Dp, forPlayer: Boolean = false) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // What the listener picked, also while Performance mode draws plain pages.
    val s by c.settings.stored.collectAsState()
    var screen by rememberSaveable { mutableStateOf(BackdropScreen.HOME) }
    var everywhere by rememberSaveable { mutableStateOf(!forPlayer && sameOnEveryScreen(s.backdrops)) }
    var dim by remember { mutableFloatStateOf(s.backdropDim) }
    val current = if (forPlayer) s.backdrops[com.prism.music.ui.theme.PLAYER_BACKDROP] ?: s.backdrops[BackdropScreen.HOME.name] else s.backdrops[screen.name]
    val (currentStyle, currentPhoto) = Backdrop.parse(current)
    val today = remember { com.prism.music.data.looks.Seasons.today() }
    // #413 (1.8.4), Solid color: the color this screen has, else one picked for another screen, else the accent to start from.
    var pickingColor by remember { mutableStateOf(false) }
    val accent = MaterialTheme.colorScheme.primary
    val solidNow: Int = (Backdrop.solidColor(currentPhoto.takeIf { currentStyle == Backdrop.COLOR })
        ?: s.backdrops.values.firstNotNullOfOrNull { v -> Backdrop.parse(v).takeIf { it.first == Backdrop.COLOR }?.let { Backdrop.solidColor(it.second) } }
        ?: accent).toArgb()

    fun apply(value: String?): Map<String, String> {
        val map = s.backdrops.toMutableMap()
        if (forPlayer) {
            // "Ambient" for the player is kept as such (missing would mean "as Home").
            map[com.prism.music.ui.theme.PLAYER_BACKDROP] = value ?: Backdrop.DEFAULT.name
        } else {
            val targets = if (everywhere) BackdropScreen.entries else listOf(screen)
            targets.forEach { t -> if (value == null) map.remove(t.name) else map[t.name] = value }
        }
        c.settings.setBackdrops(map)
        return map
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val name = if (forPlayer) "player" else if (everywhere) "all" else screen.name.lowercase()
            val file = withContext(Dispatchers.IO) { savePhoto(context, uri, name) }
            if (file == null) {
                android.widget.Toast.makeText(context, tr(R.string.couldn_t_use_that_picture), android.widget.Toast.LENGTH_SHORT).show()
                return@launch
            }
            val kept = apply(Backdrop.photoValue(file.absolutePath)).values + listOfNotNull(c.settings.stored.value.home.headerPicture)
            withContext(Dispatchers.IO) { dropOldPhotos(context, name, kept) }
        }
    }

    val ui = com.prism.music.ui.theme.LocalUi.current
    com.prism.music.ui.components.SubPage(
        if (forPlayer) tr(R.string.player_background) else tr(R.string.backgrounds), bottomPadding,
        subtitle = if (forPlayer) tr(R.string.behind_the_player_darkened_so_its) else tr(R.string.color_from_what_s_playing_ready),
        horizontalPadding = 16.dp, spacing = 12.dp,
    ) {
            // Performance mode draws every screen on the plain background: say so here, where a background is picked and
            // otherwise looks chosen while the screens stay plain (Reddit 1.8.0, "only a black background now").
            if (s.performanceMode) item(key = "paused") { PerformancePaused() }
            if (forPlayer) item {
                val own = s.backdrops[com.prism.music.ui.theme.PLAYER_BACKDROP]
                Column(Modifier.pane(ui.card, MaterialTheme.colorScheme.surfaceContainer).padding(vertical = 8.dp)) {
                    Row(Modifier.fillMaxWidth().clickable {
                        val map = s.backdrops.toMutableMap()
                        if (own == null) map[com.prism.music.ui.theme.PLAYER_BACKDROP] = s.backdrops[BackdropScreen.HOME.name] ?: Backdrop.DEFAULT.name
                        else map.remove(com.prism.music.ui.theme.PLAYER_BACKDROP)
                        c.settings.setBackdrops(map)
                    }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(tr(R.string.same_as_home), style = MaterialTheme.typography.bodyLarge)
                            Text(tr(R.string.the_player_follows_home_s_background), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        PrismSwitch(own == null, null)
                    }
                }
            }
            if (!forPlayer) item {
                Column(Modifier.pane(ui.card, MaterialTheme.colorScheme.surfaceContainer).padding(vertical = 8.dp)) {
                    Row(Modifier.fillMaxWidth().clickable { everywhere = !everywhere }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(tr(R.string.same_on_every_screen), style = MaterialTheme.typography.bodyLarge)
                            Text(tr(R.string.home_search_library_replay_and_settings), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        PrismSwitch(everywhere, { everywhere = it })
                    }
                    if (!everywhere) LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        rowItems(BackdropScreen.entries) { sc ->
                            val (st, _) = Backdrop.parse(s.backdrops[sc.name])
                            com.prism.music.ui.components.PrismChip(sc == screen, { screen = sc }, if (st == Backdrop.DEFAULT) sc.label else "${sc.label} · ${st.label}")
                        }
                    }
                }
            }
            item {
                com.prism.music.ui.components.Eyebrow(
                    if (forPlayer) tr(R.string.background_for_the_player) else if (everywhere) tr(R.string.choose_a_background) else tr(R.string.background_for, screen.label),
                    Modifier.padding(start = 8.dp, top = 10.dp),
                )
            }
            com.prism.music.ui.theme.BackdropGroup.entries.forEach { group ->
            if (group != com.prism.music.ui.theme.BackdropGroup.YOURS) item(key = "g:${group.name}") {
                Column(Modifier.padding(start = 8.dp, top = 8.dp)) {
                    Text(group.label, style = MaterialTheme.typography.titleLarge)
                    Text(
                        when (group) {
                            com.prism.music.ui.theme.BackdropGroup.COLOR -> tr(R.string.glowing_in_dark_mode_soft_pastels)
                            com.prism.music.ui.theme.BackdropGroup.DESIGNS -> tr(R.string.detailed_scenes_that_fade_away_behind)
                            else -> tr(R.string.quiet_patterns_in_your_accent_color)
                        },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            // A seasonal background only in its month (still shown when it's the one picked).
            Backdrop.entries.filter { it.group == group && (it.offeredOn(today) || it == currentStyle) }.chunked(3).forEachIndexed { r, row -> item(key = "bg:${group.name}:$r") {
              Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
              row.forEach { style ->
                val selected = style == currentStyle && (!forPlayer || s.backdrops[com.prism.music.ui.theme.PLAYER_BACKDROP] != null)
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier.fillMaxWidth().aspectRatio(0.62f).clip(ui.card)
                            // The picked one is ringed in split light.
                            .then(
                                if (selected) Modifier.border(2.5.dp, com.prism.music.ui.theme.PrismTokens.spectrum, ui.card)
                                else Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), ui.card)
                            )
                            .clickable {
                                when (style) {
                                    Backdrop.DEFAULT -> apply(null)
                                    Backdrop.PHOTO -> picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                    // The color picker; nothing changes until a color is used there.
                                    Backdrop.COLOR -> pickingColor = true
                                    else -> apply(style.name)
                                }
                            }
                            .testTag("bg:${style.name}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        val photo = if (style == Backdrop.PHOTO) {
                            currentPhoto.takeIf { currentStyle == Backdrop.PHOTO }
                                ?: s.backdrops.values.firstNotNullOfOrNull { v -> Backdrop.parse(v).takeIf { it.first == Backdrop.PHOTO }?.second }
                        } else null
                        val hint: @Composable () -> Unit = {
                            // The solid color's tile is its swatch: the color as it is (the screens draw it without the wash).
                            if (style == Backdrop.COLOR) BackdropLayer(style, Backdrop.colorValue(solidNow).substringAfter('|'), 0f, motion = false, modifier = Modifier.fillMaxSize())
                            else BackdropLayer(style, photo, s.backdropDim, motion = false, modifier = Modifier.fillMaxSize())
                            // A hint of the screen on top, so the wash and contrast read true.
                            Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.fillMaxWidth(0.6f).height(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)))
                                // Glass panels, as the screens draw them over any background.
                                repeat(3) { Box(Modifier.fillMaxWidth().height(22.dp).clip(RoundedCornerShape(8.dp)).background(com.prism.music.ui.components.frostFill(1.2f))) }
                            }
                        }
                        // On a solid color the text and glass are the ones that read on that color, as on the screen.
                        if (style == Backdrop.COLOR) com.prism.music.ui.theme.SolidInk(Color(solidNow)) { hint() } else hint()
                        if (style == Backdrop.PHOTO && photo == null) Icon(PrismIcons.Photo, null, Modifier.size(30.dp), tint = MaterialTheme.colorScheme.onSurface)
                        if (selected) Box(
                            Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp).clip(CircleShape).background(com.prism.music.ui.theme.PrismTokens.spectrumRing()),
                            contentAlignment = Alignment.Center,
                        ) { Icon(PrismIcons.Check, null, Modifier.size(15.dp), tint = Color.White) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(style.label, style = MaterialTheme.typography.labelLarge)
                }
              }
              repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
              }
            } }
            }
            if (!forPlayer) item {
                Column(Modifier.padding(top = 8.dp).pane(ui.card, MaterialTheme.colorScheme.surfaceContainer).padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(R.string.softness), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Text("${kotlin.math.round(dim / 0.8f * 100).toInt()}%", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(tr(R.string.how_much_the_theme_color_washes), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    PrismSlider(dim, { dim = it }, valueRange = 0f..0.8f, onValueChangeFinished = { c.settings.setBackdropDim(dim) })
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(tr(R.string.gentle_motion), style = MaterialTheme.typography.bodyLarge)
                            Text(tr(R.string.color_fields_drift_waves_roll_and), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        PrismSwitch(s.backdropMotion, { c.settings.setBackdropMotion(it) })
                    }
                    // #283 (1.8.1): while a screen uses "Now playing", its cover can fade into the next song's.
                    if (s.backdrops.values.any { Backdrop.parse(it).first == Backdrop.ARTWORK }) Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(tr(R.string.now_playing_background_fades), style = MaterialTheme.typography.bodyLarge)
                            Text(tr(R.string.now_playing_background_fades_detail), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        PrismSwitch(s.view.backdropFade, { c.settings.setBackdropFade(it) }, Modifier.testTag("backdropFade"))
                    }
                    if (s.backdrops.isNotEmpty()) PrismTextButton(onClick = { c.settings.setBackdrops(emptyMap()) }, Modifier.align(Alignment.End)) { Text(tr(R.string.reset_all_to_ambient)) }
                }
            }
    }

    // #413: Prism's own color picker (the one "Your color" uses), with the page in that color as you pick.
    if (pickingColor) com.prism.music.ui.components.ColorPickerSheet(
        tr(R.string.solid_color), solidNow,
        onDismiss = { pickingColor = false },
        preview = { picked ->
            Box(Modifier.fillMaxWidth().height(104.dp).clip(ui.card)) {
                com.prism.music.ui.theme.SolidInk(Color(picked)) {
                    BackdropLayer(Backdrop.COLOR, Backdrop.colorValue(picked).substringAfter('|'), 0f, motion = false, modifier = Modifier.fillMaxSize())
                    Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.fillMaxWidth(0.5f).height(10.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface))
                        Box(Modifier.fillMaxWidth(0.35f).height(7.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurfaceVariant))
                        Row(Modifier.fillMaxWidth().height(34.dp).clip(RoundedCornerShape(10.dp)).background(com.prism.music.ui.components.frostFill(1.2f)).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(14.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
                            Spacer(Modifier.size(8.dp))
                            Box(Modifier.fillMaxWidth(0.5f).height(7.dp).clip(CircleShape).background(MaterialTheme.colorScheme.onSurface))
                        }
                    }
                }
            }
        },
    ) { picked -> apply(Backdrop.colorValue(picked)) }
}

/** Copies a picked photo into the app (upright, at most 1600 px), so it survives the original being moved. */
internal fun savePhoto(context: android.content.Context, uri: Uri, name: String): File? = runCatching {
    val bmp = com.prism.music.data.Pictures.decodeWithin(context, uri, 1600) ?: return null
    val dir = File(context.filesDir, "backdrops").apply { mkdirs() }
    // A fresh name each time, so the new picture isn't served from the image cache.
    File(dir, "$name-${System.currentTimeMillis()}.jpg").also { f -> f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) } }
}.getOrNull()

/**
 * Deletes [name]'s earlier pictures once the new one is stored, except those a stored background or header value
 * ([kept]) still shows: "Same on every screen" leaves one file named by several screens.
 */
internal fun dropOldPhotos(context: android.content.Context, name: String, kept: Collection<String>) {
    val used = kept.map { File(it.substringAfter('|')).name }.toSet()
    val own = Regex(Regex.escape(name) + "-\\d+\\.jpg")
    File(context.filesDir, "backdrops").listFiles { f -> own.matches(f.name) && f.name !in used }?.forEach { it.delete() }
}

/** Whether "Same on every screen" starts switched on: no screen has its own background, or all have the same one. */
internal fun sameOnEveryScreen(backdrops: Map<String, String>): Boolean = backdrops.screensOnly.let { own ->
    own.isEmpty() || (own.size == BackdropScreen.entries.size && own.values.toSet().size == 1)
}
