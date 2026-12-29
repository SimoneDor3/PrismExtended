package com.prism.music.family

import com.prism.family.FamilyLook
import com.prism.music.data.prefs.LookValue
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ColorSource
import com.prism.music.data.prefs.Corners
import com.prism.music.data.prefs.FontChoice
import com.prism.music.data.prefs.GlassKind
import com.prism.music.data.prefs.LightStyle
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.ui.theme.IconWeight
import com.prism.music.ui.theme.SpectrumPresets
import kotlin.math.abs

/**
 * The one table between Prism's Look settings and the values every Prism app shares ([FamilyLook]): for each key, how it
 * is said from the settings and which settings another app's word sets. A word is only taken when it differs from what
 * this app would say itself, so hearing our own Look back changes nothing (a corner slider set by hand, liquid glass in
 * its regular kind: both are said in coarser words than they are kept in).
 */
object FamilyTable {
    /** What another app's Look changes here: stored Look settings (tagged values; null: back to the default) and the icons' weight. */
    data class Edit(val prefs: Map<String, String?> = emptyMap(), val weight: IconWeight? = null) {
        val isEmpty get() = prefs.isEmpty() && weight == null
    }

    private class Row(
        val key: String,
        /** Null: Prism has nothing the other apps could use, so the key is left out. */
        val say: (AppSettings, IconWeight) -> String?,
        /** The settings the word [v] sets, given all of the other's words; empty for one this version doesn't know. */
        val take: (v: String, all: Map<String, String>) -> Map<String, String?> = { _, _ -> emptyMap() },
        val same: (String, String) -> Boolean = String::equals,
    )

    private const val PRISM_SPECTRUM = "PRISM"
    private const val CUSTOM = "CUSTOM"
    /** Prism's own limits: its text slider, and how many colors a spectrum of the listener's holds. */
    private val TEXT_SIZES = 0.85f..1.25f
    private const val MOST_STOPS = 7
    private const val MOST_SHARED_STOPS = 16

    private fun tag(v: Any) = LookValue.tag(v)
    private fun set(name: String, v: Any) = mapOf(name to tag(v))
    private fun flag(on: Boolean) = if (on) "1" else "0"
    private fun word(e: Enum<*>) = e.name.lowercase()
    private fun hex(argb: Int) = "#%06X".format(argb and 0xFFFFFF)
    private fun argb(text: String): Int? = text.removePrefix("#").toIntOrNull(16)?.let { it or 0xFF000000.toInt() }
    private inline fun <reified E : Enum<E>> named(v: String): E? = enumValues<E>().firstOrNull { it.name.equals(v, ignoreCase = true) }

    private val rows = listOf(
        Row(FamilyLook.MODE, { s, _ -> word(s.themeMode) }, { v, _ -> named<ThemeMode>(v)?.let { set("theme_mode", it.name) }.orEmpty() }),
        Row(FamilyLook.BLACK, { s, _ -> flag(s.pureBlack) }, { v, _ -> set("pure_black", v == "1") }),
        Row(FamilyLook.LIGHT, { s, _ -> word(s.lightStyle) }, { v, _ -> named<LightStyle>(v)?.let { set("light_style", it.name) }.orEmpty() }),
        Row(
            FamilyLook.COLOR,
            { s, _ -> when (s.colorSource) { ColorSource.ARTWORK -> "cover"; ColorSource.DYNAMIC -> "wallpaper"; ColorSource.CUSTOM -> "own" } },
            { v, _ ->
                when (v) { "cover" -> ColorSource.ARTWORK; "wallpaper" -> ColorSource.DYNAMIC; "own" -> ColorSource.CUSTOM; else -> null }
                    ?.let { set("color_source", it.name) }.orEmpty()
            },
        ),
        Row(FamilyLook.ACCENT, { s, _ -> hex(s.accent) }, { v, _ -> argb(v)?.let { set("accent", it) }.orEmpty() }, { a, b -> a.equals(b, true) }),
        Row(
            FamilyLook.SPECTRUM,
            { s, _ ->
                when {
                    s.spectrumPreset != CUSTOM -> s.spectrumPreset
                    // Fewer than two colors draws Prism's own light.
                    s.spectrumStops.size < 2 -> PRISM_SPECTRUM
                    s.spectrumStops.size <= MOST_SHARED_STOPS -> CUSTOM
                    else -> null
                }
            },
            { v, all ->
                when {
                    v == CUSTOM -> if (FamilyLook.STOPS in all) set("spectrum_preset", CUSTOM) else emptyMap()
                    v == SpectrumPresets.COVER || SpectrumPresets.preset(v) != null -> set("spectrum_preset", v)
                    else -> emptyMap()
                }
            },
        ),
        Row(
            FamilyLook.STOPS,
            { s, _ -> s.spectrumStops.takeIf { s.spectrumPreset == CUSTOM && it.size in 2..MOST_SHARED_STOPS }?.joinToString(",", transform = ::hex) },
            { v, all ->
                val stops = v.split(',').mapNotNull(::argb).take(MOST_STOPS)
                if (all[FamilyLook.SPECTRUM] != CUSTOM || stops.size < 2) emptyMap()
                else set("spectrum_preset", CUSTOM) + set("spectrum_stops", stops.joinToString(",") { "%08X".format(it) })
            },
            { a, b -> a.equals(b, true) },
        ),
        // A font file of the listener's own, and the phone's font, are nothing another app can have.
        Row(
            FamilyLook.FONT,
            { s, _ -> s.fontChoice.takeIf(::shared)?.name },
            { v, _ -> FontChoice.entries.firstOrNull { it.name == FontChoice.upgrade(v) && shared(it) }?.let { set("font_choice", it.name) }.orEmpty() },
        ),
        Row(
            FamilyLook.TEXT,
            { s, _ -> s.textScale.toString() },
            { v, _ -> v.toFloatOrNull()?.let { set("text_scale", it.coerceIn(TEXT_SIZES)) }.orEmpty() },
            { a, b -> a.toFloatOrNull()?.let { x -> b.toFloatOrNull()?.let { abs(x - it) < 0.001f } } == true },
        ),
        Row(
            FamilyLook.CORNERS,
            { s, _ -> word(s.shapes.cornerScale?.let { c -> Corners.entries.minBy { abs(it.scale - c) } } ?: s.corners) },
            // The slider set by hand gives way to the other app's word.
            { v, _ -> named<Corners>(v)?.let { set("corners", it.name) + ("corner_scale" to null) }.orEmpty() },
        ),
        Row(FamilyLook.ICONS, { _, w -> word(w) }),
        Row(
            FamilyLook.GLASS,
            { s, _ ->
                when {
                    s.liquidGlass && s.glassKind == GlassKind.CLEAR -> "clear"
                    s.liquidGlass || s.frostedGlass -> "frosted"
                    else -> "off"
                }
            },
            { v, _ ->
                when (v) {
                    "off" -> set("liquid_glass", false) + set("frosted_glass", false)
                    "frosted" -> set("liquid_glass", false) + set("frosted_glass", true)
                    "clear" -> set("liquid_glass", true) + set("glass_kind", GlassKind.CLEAR.name)
                    else -> emptyMap()
                }
            },
        ),
        Row(FamilyLook.LESS_MOTION, { s, _ -> flag(s.reduceMotion) }, { v, _ -> set("reduce_motion", v == "1") }),
    )

    private fun shared(f: FontChoice) = f != FontChoice.CUSTOM && f != FontChoice.SYSTEM

    /** This app's Look in the shared words, from the settings as the listener set them ([s]) and the icons' weight. */
    fun values(s: AppSettings, weight: IconWeight): Map<String, String> =
        FamilyLook.kept(rows.mapNotNull { r -> r.say(s, weight)?.let { r.key to it } }.toMap())

    /** What has to change here for [theirs] to be on, given that this app would now say [mine]. */
    fun edit(theirs: Map<String, String>, mine: Map<String, String>): Edit {
        // With a font no other app can have, this app keeps it: a change of corners over there mustn't take it away.
        val keepsFont = FamilyLook.FONT !in mine
        val news = rows.filterNot { it.key == FamilyLook.FONT && keepsFont }.filter { r -> theirs[r.key]?.let { v -> mine[r.key]?.let { r.same(it, v) } != true } == true }
        val prefs = news.fold(emptyMap<String, String?>()) { all, r -> all + r.take(theirs.getValue(r.key), theirs) }
        val weight = news.firstOrNull { it.key == FamilyLook.ICONS }?.let { named<IconWeight>(theirs.getValue(it.key)) }
        return Edit(prefs, weight)
    }
}
