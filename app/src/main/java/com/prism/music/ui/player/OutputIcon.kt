package com.prism.music.ui.player

import android.media.AudioDeviceInfo
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.prism.music.connect.Renderer
import com.prism.music.connect.RendererKind
import com.prism.music.ui.theme.PrismIcons

/** #846: what kind of thing the sound goes to, for the icon under the player in place of its name. */
internal enum class OutputKind {
    PHONE, HEADPHONES, SPEAKER, CAR, TV;

    val icon: ImageVector
        get() = when (this) {
            PHONE -> PrismIcons.Phone
            HEADPHONES -> PrismIcons.Headphones
            SPEAKER -> PrismIcons.Speaker
            CAR -> PrismIcons.Car
            TV -> PrismIcons.Tv
        }
}

// Android says only "Bluetooth audio" for earbuds, speakers and cars alike, so the device's own name is the clue.
private val CAR_NAME = Regex("\\bcar\\b|carplay|car\\W?audio|car\\W?kit", RegexOption.IGNORE_CASE)
private val TV_NAME = Regex("\\btv\\b|bravia|television", RegexOption.IGNORE_CASE)
private val SPEAKER_NAME = Regex(
    "speaker|sound\\W?bar|boom\\W?box|sound\\W?link|megaboom|wonderboom|\\bjbl\\W(flip|charge|clip|go|xtreme|boombox|pulse|partybox)",
    RegexOption.IGNORE_CASE,
)

/** What a device's [name] says it is, or null. */
private fun kindByName(name: String): OutputKind? = when {
    CAR_NAME.containsMatchIn(name) -> OutputKind.CAR
    TV_NAME.containsMatchIn(name) -> OutputKind.TV
    SPEAKER_NAME.containsMatchIn(name) -> OutputKind.SPEAKER
    else -> null
}

/**
 * The kind of an Android audio output of [type] called [name]. [inCar] (Android Auto or car mode): the sound is the
 * car's, whatever Android routes it through.
 */
internal fun outputKindOf(type: Int, name: String?, inCar: Boolean): OutputKind = when {
    inCar -> OutputKind.CAR
    type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> OutputKind.PHONE
    type == AudioDeviceInfo.TYPE_HDMI -> OutputKind.TV
    type == AudioDeviceInfo.TYPE_DOCK || type == AudioDeviceInfo.TYPE_LINE_ANALOG -> OutputKind.SPEAKER
    type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || type == AudioDeviceInfo.TYPE_WIRED_HEADSET -> OutputKind.HEADPHONES
    type == AudioDeviceInfo.TYPE_BLE_SPEAKER -> kindByName(name.orEmpty()) ?: OutputKind.SPEAKER
    else -> kindByName(name.orEmpty()) ?: OutputKind.HEADPHONES
}

/** The kind of a speaker or TV the music is cast to. */
internal fun outputKindOf(renderer: Renderer): OutputKind = when {
    renderer.kind == RendererKind.PRISM_TV || TV_NAME.containsMatchIn(renderer.name) || TV_NAME.containsMatchIn(renderer.model) -> OutputKind.TV
    else -> OutputKind.SPEAKER
}

/** The icon that stands for the output's name; TalkBack reads [name] as before. */
@Composable
internal fun OutputKindIcon(kind: OutputKind, name: String, ink: Color, modifier: Modifier = Modifier) {
    Icon(kind.icon, name, modifier.size(16.dp), tint = ink)
}
