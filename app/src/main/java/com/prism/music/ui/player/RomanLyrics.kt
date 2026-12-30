package com.prism.music.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.prism.music.data.ModelStore
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.roman.Script
import com.prism.music.data.prefs.RomanizeMode
import com.prism.music.ui.theme.LocalAppSettings
import com.prism.music.ui.theme.LocalContainer
import java.util.Locale

/** How the playing song's lyrics are romanized: Settings → Lyrics, or the listener's pick for this song. */
@Composable
fun romanizeMode(songId: String): RomanizeMode {
    val c = LocalContainer.current
    val settings = LocalAppSettings.current
    val overrides by c.romanizer.overrides.collectAsState()
    return when (overrides[songId]) {
        false -> RomanizeMode.OFF
        true -> if (settings.romanize == RomanizeMode.OFF) RomanizeMode.UNDER else settings.romanize
        null -> settings.romanize
    }
}

/**
 * [state]'s lines in Latin letters, line for line (null for lines that need none), or null while romanization is
 * off for the song or still being worked out.
 */
@Composable
fun rememberRomanized(state: LyricsState): List<LyricLine?>? {
    val c = LocalContainer.current
    val settings = LocalAppSettings.current
    val overrides by c.romanizer.overrides.collectAsState()
    val models by c.models.states.collectAsState()
    val mode = romanizeMode(state.song.id)
    val lines = state.lines
    // Scripts of the phone's own language are left as they are, unless asked for (all songs, or this one).
    val skip = remember(settings.romanizeAll, overrides[state.song.id]) {
        if (settings.romanizeAll || overrides[state.song.id] == true) emptySet() else Script.native(Locale.getDefault().language)
    }
    // Downloading the Japanese reading data mid-song spells that song out again, properly.
    val jaReady = models[ModelStore.Model.JAPANESE] == ModelStore.State.Ready
    // Back online, a song spelled out without Google is asked for again (#613: a downloaded song played offline).
    val online by c.network.online.collectAsState()
    // Emptied only for other lines or another mode: a change of network keeps the old ones on screen meanwhile.
    val roman = remember(state.song.id, lines, skip, mode == RomanizeMode.OFF) { mutableStateOf<List<LyricLine?>?>(null) }
    LaunchedEffect(roman, jaReady, online) {
        // Going offline brings nothing new.
        if (!online && roman.value != null) return@LaunchedEffect
        if (mode == RomanizeMode.OFF || lines.isEmpty()) return@LaunchedEffect
        if (lines.none { (Script.foreignIn(it.text) - skip).isNotEmpty() }) return@LaunchedEffect
        // Only the lyrics' text goes to Google (a few KB), so data saver doesn't hold it back.
        try {
            c.romanizer.romanize(state.song.id, lines, skip, network = c.network.online.value, title = state.song.title,
                artist = state.song.artists.joinToString(" ") { it.name }, album = state.song.album?.title.orEmpty())
                .takeIf { r -> r.any { it != null } }?.let { roman.value = it }
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("PrismRoman", "Couldn't romanize the lyrics: $e")
        }
    }
    return roman.value
}

/** Whether [state]'s lyrics have any line in a script other than Latin letters (the ⋯ menu offers romanizing). */
fun hasForeignScript(state: LyricsState): Boolean = state.lines.any { Script.foreignIn(it.text).isNotEmpty() }
