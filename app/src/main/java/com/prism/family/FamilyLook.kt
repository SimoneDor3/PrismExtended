package com.prism.family

import org.json.JSONObject

/**
 * "Same look in all Prism apps": the part of a Look every Prism app has, passed through the doors ([FamilyDoor.LOOK]).
 * Each app keeps one of these; the newest wins everywhere ([newer]), and the switch itself travels with it, so turning
 * it on or off in one app does so in all. An app that is off, or hears of a value it doesn't have, leaves its own alone.
 *
 * [at] is when it was last changed: the time, but always later than any change this app has seen ([changed]), so a clock
 * set wrong for a while can't make an old Look win for good. [by]: the package that changed it, which settles a tie.
 */
data class FamilyLook(val on: Boolean = false, val at: Long = 0, val by: String = "", val values: Map<String, String> = emptyMap()) {
    /** This Look after the listener changed something in the app [pkg]. */
    fun changed(pkg: String, now: Long, on: Boolean = this.on, values: Map<String, String> = this.values): FamilyLook =
        FamilyLook(on, maxOf(now, at + 1), pkg, kept(values))

    fun isNewerThan(other: FamilyLook): Boolean = at > other.at || at == other.at && by > other.by

    fun toJson(): String = JSONObject().put("on", on).put("at", at).put("by", by).put("values", JSONObject(values)).toString()

    companion object {
        /** "light", "dark" or "system". */
        const val MODE = "mode"
        /** "1" or "0": pure black when dark. */
        const val BLACK = "black"
        /** "spectrum" (split light) or "white". */
        const val LIGHT = "light"
        /** Where the accent comes from: "cover", "wallpaper" or "own" ([ACCENT]). */
        const val COLOR = "color"
        /** "#RRGGBB". */
        const val ACCENT = "accent"
        /** The spectrum's name, in capitals as Prism Music stores it ("PRISM", "OCEAN", …), or "CUSTOM" with [STOPS]. */
        const val SPECTRUM = "spectrum"
        /** The listener's own spectrum: "#RRGGBB" separated by commas. */
        const val STOPS = "stops"
        /** The font's name in capitals: "PRISM" (Outfit), "CLEAN", "GEOMETRIC", "ROUNDED", "SERIF", "MONO", "LEGIBLE", … A font file of the listener's own isn't passed on. */
        const val FONT = "font"
        /** Text size, 1 being as made. */
        const val TEXT = "text"
        /** "sharp", "subtle", "round" or "extra". */
        const val CORNERS = "corners"
        /** Icon weight: "thin", "regular" or "bold". */
        const val ICONS = "icons"
        /** "off", "frosted" or "clear". */
        const val GLASS = "glass"
        /** "1" or "0". */
        const val LESS_MOTION = "less_motion"

        private val color = Regex("#[0-9A-Fa-f]{6}")
        private val name = Regex("[A-Z][A-Z0-9_]{0,31}")
        private val flag = setOf("0", "1")
        private val allowed: Map<String, (String) -> Boolean> = mapOf(
            MODE to { it in setOf("light", "dark", "system") },
            BLACK to { it in flag },
            LIGHT to { it in setOf("spectrum", "white") },
            COLOR to { it in setOf("cover", "wallpaper", "own") },
            ACCENT to { color.matches(it) },
            SPECTRUM to { name.matches(it) },
            STOPS to { v -> v.split(',').let { l -> l.size in 2..16 && l.all(color::matches) } },
            FONT to { name.matches(it) },
            TEXT to { v -> v.toFloatOrNull()?.let { it in 0.5f..2.5f } == true },
            CORNERS to { it in setOf("sharp", "subtle", "round", "extra") },
            ICONS to { it in setOf("thin", "regular", "bold") },
            GLASS to { it in setOf("off", "frosted", "clear") },
            LESS_MOTION to { it in flag },
        )

        /** [values] without anything unknown or not written right. */
        fun kept(values: Map<String, String>): Map<String, String> = values.filter { (k, v) -> allowed[k]?.invoke(v) == true }

        /** What another app's door said, or null when it isn't one. */
        fun fromJson(text: String?): FamilyLook? {
            if (text == null || text.length > 4_000) return null
            return runCatching {
                val o = JSONObject(text)
                val v = o.optJSONObject("values") ?: JSONObject()
                FamilyLook(
                    o.getBoolean("on"), o.getLong("at").coerceAtLeast(0), o.optString("by").take(200),
                    kept(v.keys().asSequence().associateWith { v.optString(it) }),
                )
            }.getOrNull()
        }

        /** The newest of [all]. */
        fun newest(all: List<FamilyLook>): FamilyLook? = all.reduceOrNull { a, b -> if (b.isNewerThan(a)) b else a }
    }
}
