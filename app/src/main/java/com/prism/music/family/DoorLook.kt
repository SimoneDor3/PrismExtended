package com.prism.music.family

import android.os.Bundle
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.ColorUtils
import com.prism.family.FamilyDoor
import com.prism.music.AppContainer
import com.prism.music.data.prefs.LightStyle
import com.prism.music.ui.theme.SpectrumPresets

/** Prism's light and the shared part of its Look, for the family door ([MusicDoor]). */
object DoorLook {
    fun colors(c: AppContainer): IntArray {
        val s = c.settings.stored.value
        val run = SpectrumPresets.light(s.spectrumPreset, s.spectrumStops, s.spectrumBands).colors.map { it.second.toArgb() }
        return (if (s.lightStyle == LightStyle.WHITE) run.map(::grey) else run).toIntArray()
    }

    /** The shared Look as it is kept, instantly. */
    fun look(c: AppContainer): Bundle = Bundle().apply { putString(FamilyDoor.LOOK_DOC, c.familyLooks.kept.value.toJson()) }

    private fun grey(argb: Int): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(argb, hsl)
        hsl[1] = 0f
        return ColorUtils.HSLToColor(hsl) or 0xFF000000.toInt()
    }
}
