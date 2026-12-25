package com.prism.music.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.prism.music.ui.theme.AccentSwatches
import com.prism.music.ui.theme.ColorMath
import com.prism.music.ui.theme.readableOn
import com.prism.music.ui.theme.schemeFromSeed
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Prism Desktop, plan S1.5: what Android's theme code makes of fixed inputs, written to
 * `desktop-rust/core/tests/fixtures/parity/theme/theme.json` for the PC's Rust port to match (`desktop-rust/app/tests/theme.rs`).
 * `ColorUtils` needs Robolectric.
 *
 * Shape of the file (every colour is `#AARRGGBB`, upper-case; floats are the phone's `Float`s):
 * - `color_math.to_hsl`, `.to_hsv`: `[{ "in": colour, "out": [h, s, l or v] }]`.
 * - `color_math.to_hex`: `[{ "in": colour, "out": text }]`.
 * - `color_math.from_hsl`, `.from_hsv`: `[{ "in": [h, s, l or v], "alpha": 0..255, "out": colour }]`.
 * - `color_math.contrast`: `[{ "a": colour, "b": colour, "out": number }]`.
 * - `color_math.mix`: `[{ "a": colour, "b": colour, "t": number, "out": colour }]`.
 * - `color_math.parse_hex`: `[{ "in": text, "out": colour or null }]`.
 * - `schemes`: `[{ "seed": colour, "dark": bool, "pure_black": bool, "roles": { snake_case role: colour } }]`.
 * - `readable_on`: `[{ "color": colour, "background": colour, "min_ratio": number, "out": colour }]`.
 *
 * Run from the repo root: `./gradlew testDebugUnitTest --tests "*ThemeParity*"`. Gradle runs unit tests from `app/`.
 * The file is written only when its content differs.
 */
@RunWith(RobolectricTestRunner::class)
class ThemeParityTest {
    private val pretty = Json { prettyPrint = true }

    private fun hex(c: Int) = "#%08X".format(c)
    private fun s(v: String) = JsonPrimitive(v)
    private fun n(v: Number) = JsonPrimitive(v)
    private fun arr(vararg v: JsonElement) = JsonArray(v.toList())
    private fun obj(vararg p: Pair<String, JsonElement>) = JsonObject(mapOf(*p))
    private fun floats(f: FloatArray) = JsonArray(f.map { JsonPrimitive(it) })

    private val swatches = AccentSwatches.map { it.toArgb() }
    private val colours = swatches + listOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF808080.toInt())

    private val triples = listOf(
        floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 1f, 0.5f), floatArrayOf(120f, 1f, 0.5f), floatArrayOf(240f, 1f, 0.5f),
        floatArrayOf(255f, 0.14f, 0.055f), floatArrayOf(255f, 0.92f, 0.76f), floatArrayOf(30f, 0.5f, 0.25f),
        floatArrayOf(300f, 0.3f, 0.9f), floatArrayOf(359f, 0.8f, 0.4f), floatArrayOf(60f, 0.6f, 0.6f),
        floatArrayOf(180f, 0f, 0.5f), floatArrayOf(90f, 0.25f, 0.75f), floatArrayOf(210f, 0.75f, 0.2f),
        floatArrayOf(15f, 0.35f, 0.95f), floatArrayOf(270f, 0.9f, 0.1f), floatArrayOf(45f, 0.45f, 0.55f),
        floatArrayOf(330f, 0.65f, 0.35f), floatArrayOf(135f, 0.15f, 0.65f), floatArrayOf(225f, 0.55f, 0.85f),
        floatArrayOf(0f, 1f, 1f),
    )

    private val pairs = listOf(
        0xFFFFFFFF.toInt() to 0xFF000000.toInt(), 0xFF7C5CFF.toInt() to 0xFF0E0D12.toInt(),
        0xFF808080.toInt() to 0xFF808080.toInt(), 0xFFF2F2F2.toInt() to 0xFF0E0D12.toInt(),
        0xFF38F0A0.toInt() to 0xFFFFFFFF.toInt(), 0xFFFF8A9B.toInt() to 0xFF0E0D12.toInt(),
        0xFF1E8E6E.toInt() to 0xFFFFFFFF.toInt(), 0xFF3A86FF.toInt() to 0xFF101010.toInt(),
        0xFFFFE066.toInt() to 0xFFFAFAFA.toInt(), 0xFF202020.toInt() to 0xFF303030.toInt(),
    )

    private fun roles(c: androidx.compose.material3.ColorScheme) = JsonObject(
        mapOf(
            "primary" to c.primary, "on_primary" to c.onPrimary, "primary_container" to c.primaryContainer,
            "on_primary_container" to c.onPrimaryContainer, "inverse_primary" to c.inversePrimary,
            "secondary" to c.secondary, "on_secondary" to c.onSecondary, "secondary_container" to c.secondaryContainer,
            "on_secondary_container" to c.onSecondaryContainer, "tertiary" to c.tertiary, "on_tertiary" to c.onTertiary,
            "tertiary_container" to c.tertiaryContainer, "on_tertiary_container" to c.onTertiaryContainer,
            "background" to c.background, "on_background" to c.onBackground, "surface" to c.surface,
            "on_surface" to c.onSurface, "surface_variant" to c.surfaceVariant, "on_surface_variant" to c.onSurfaceVariant,
            "surface_tint" to c.surfaceTint, "inverse_surface" to c.inverseSurface, "inverse_on_surface" to c.inverseOnSurface,
            "outline" to c.outline, "outline_variant" to c.outlineVariant, "surface_bright" to c.surfaceBright,
            "surface_dim" to c.surfaceDim, "surface_container_lowest" to c.surfaceContainerLowest,
            "surface_container_low" to c.surfaceContainerLow, "surface_container" to c.surfaceContainer,
            "surface_container_high" to c.surfaceContainerHigh, "surface_container_highest" to c.surfaceContainerHighest,
        ).mapValues { (_, v) -> s(hex(v.toArgb())) },
    )

    @Test
    fun writeThemeFixture() {
        val colorMath = obj(
            "to_hsl" to JsonArray(colours.map { obj("in" to s(hex(it)), "out" to floats(ColorMath.toHsl(it))) }),
            "to_hsv" to JsonArray(colours.map { obj("in" to s(hex(it)), "out" to floats(ColorMath.toHsv(it))) }),
            "to_hex" to JsonArray(colours.map { obj("in" to s(hex(it)), "out" to s(ColorMath.toHex(it))) }),
            "from_hsl" to JsonArray(triples.mapIndexed { i, t ->
                val a = if (i % 4 == 3) 0x80 else 0xFF
                obj("in" to floats(t), "alpha" to n(a), "out" to s(hex(ColorMath.fromHsl(t[0], t[1], t[2], a))))
            }),
            "from_hsv" to JsonArray(triples.mapIndexed { i, t ->
                val a = if (i % 4 == 3) 0x80 else 0xFF
                obj("in" to floats(t), "alpha" to n(a), "out" to s(hex(ColorMath.fromHsv(t[0], t[1], t[2], a))))
            }),
            "contrast" to JsonArray(pairs.map { (a, b) ->
                obj("a" to s(hex(a)), "b" to s(hex(b)), "out" to n(ColorMath.contrast(a, b)))
            }),
            "mix" to JsonArray(pairs.mapIndexed { i, (a, b) ->
                val t = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)[i % 5]
                obj("a" to s(hex(a)), "b" to s(hex(b)), "t" to n(t), "out" to s(hex(ColorMath.mix(a, b, t))))
            }),
            "parse_hex" to JsonArray(listOf("#38F", "3a86ff", "#803A86FF", "#12", "zz").map {
                obj("in" to s(it), "out" to (ColorMath.parseHex(it)?.let { c -> s(hex(c)) } ?: JsonNull))
            }),
        )
        val seeds = swatches + listOf(0xFF000000.toInt(), 0xFF808080.toInt())
        val schemes = buildList {
            for (seed in seeds) for (dark in listOf(true, false)) {
                add(obj("seed" to s(hex(seed)), "dark" to JsonPrimitive(dark), "pure_black" to JsonPrimitive(false),
                    "roles" to roles(schemeFromSeed(Color(seed), dark, false))))
            }
            for (seed in seeds) {
                add(obj("seed" to s(hex(seed)), "dark" to JsonPrimitive(true), "pure_black" to JsonPrimitive(true),
                    "roles" to roles(schemeFromSeed(Color(seed), true, true))))
            }
        }
        val readable = buildList {
            for ((c, bg) in pairs) for (ratio in listOf(4.5f, 3.0f)) {
                add(obj("color" to s(hex(c)), "background" to s(hex(bg)), "min_ratio" to n(ratio),
                    "out" to s(hex(readableOn(Color(c), Color(bg), ratio).toArgb()))))
            }
        }
        val text = pretty.encodeToString(
            JsonObject.serializer(),
            obj("color_math" to colorMath, "schemes" to JsonArray(schemes), "readable_on" to JsonArray(readable)),
        ) + "\n"
        val f = File("../desktop-rust/core/tests/fixtures/parity/theme/theme.json")
        f.parentFile.mkdirs()
        if (!f.isFile || f.readText() != text) f.writeText(text)
    }
}
