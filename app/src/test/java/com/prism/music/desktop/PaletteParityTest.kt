package com.prism.music.desktop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.palette.graphics.Palette
import com.prism.music.data.prefs.ArtworkSwatch
import com.prism.music.ui.player.ArtworkMesh
import com.prism.music.ui.player.BLUR_CEILING
import com.prism.music.ui.player.capLuminance
import com.prism.music.ui.theme.ColorMath
import com.prism.music.ui.theme.boxBlur
import com.prism.music.ui.theme.pickSwatch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Prism Desktop, plan S2.4: the colours Android takes from 12 covers, written to
 * `desktop-rust/core/tests/fixtures/parity/palette/` for the PC's Rust port to match (`desktop-rust/core/tests/palette.rs`).
 * The covers are drawn here (no artist's picture is in the repository) and kept as PNG.
 *
 * `palette.json` is `[{ cover, swatches: [[colour, pixels]], picks: { name: colour or null }, accents: { "SWATCH" or
 * "SWATCH vivid": colour }, mesh: { address: 32 x 32 colours }, blur: { strength: every 97th colour } }]`; a colour is `RRGGBB`,
 * and lists of them are one string.
 *
 * Run from the repo root: `./gradlew testDebugUnitTest --tests "*PaletteParity*"`. A file is written only when its content differs.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class PaletteParityTest {
    private val dir = File("../desktop-rust/core/tests/fixtures/parity/palette")

    private class Cover(val name: String, val w: Int, val h: Int, val at: (Int, Int) -> Int)

    private fun hsl(h: Float, s: Float, l: Float) = ColorMath.fromHsl(h, s, l)

    /** The same speckle every time. */
    private fun noise(x: Int, y: Int): Int {
        val n = (x * 374761393 + y * 668265263).let { (it xor (it ushr 13)) * 1274126177 }
        return (n xor (n ushr 16)) and 0xFF
    }

    private val covers = listOf(
        Cover("night", 160, 160) { x, y ->
            if (y > 150 && x in 40..43) hsl(351f, 0.57f, 0.65f)
            else if (y in 60..100 && x in 70..90) hsl(90f, 0.17f, 0.82f)
            else if ((x + y) % 7 == 0) hsl(213f, 0.82f, 0.22f) else hsl(213f, 1f, 0.16f)
        },
        Cover("grey-photo", 160, 160) { x, y -> hsl(30f, 0.1f, 0.15f + 0.7f * ((x + y) % 160) / 160f) },
        Cover("rainbow", 160, 160) { x, y -> hsl(x * 2.25f, 0.85f, 0.1f + 0.8f * y / 160f) },
        Cover("teal-orange", 120, 120) { x, y ->
            if (x + noise(x, y) / 16 < 64) hsl(184f, 0.6f, 0.2f + y / 400f) else hsl(26f, 0.75f, 0.35f + y / 400f)
        },
        Cover("speckle", 128, 128) { x, y -> hsl(noise(x, y) * 1.4f, noise(y, x + 500) / 255f, noise(x + 900, y) / 255f) },
        Cover("white-with-red", 160, 160) { x, y ->
            if (hypot(x - 80f, y - 80f) < 40) hsl(356f, 0.8f, 0.45f + noise(x, y) / 2550f) else hsl(50f, 0.2f, 0.97f)
        },
        Cover("nearly-black", 160, 160) { x, y -> hsl(230f, 0.7f, 0.02f + 0.07f * (x * y) / 25600f) },
        Cover("one-colour", 160, 160) { _, _ -> 0xFF7C5CFF.toInt() },
        Cover("equal-stripes", 120, 120) { x, _ -> listOf(0xFF2060C0, 0xFFC02060, 0xFF60C020, 0xFFC0A020)[x / 5 % 4].toInt() },
        Cover("sunset", 160, 90) { x, y ->
            val sun = hypot(x - 110f, y - 50f)
            if (sun < 14) hsl(48f, 0.95f, 0.7f) else hsl(280f + 90f * y / 90f, 0.55f, 0.18f + 0.5f * y / 90f + noise(x, y) / 5100f)
        },
        Cover("pastel-tall", 41, 123) { x, y -> hsl(180f + 160f * sin(y / 30f), 0.35f, 0.72f + 0.1f * x / 41f) },
        Cover("tiny", 5, 4) { x, y -> hsl(72f * x, 0.8f, 0.3f + 0.12f * y) },
    )

    private fun rgb(c: Int) = "%06X".format(c and 0xFFFFFF)
    private fun colour(c: Int?): JsonElement = c?.let { JsonPrimitive(rgb(it)) } ?: JsonNull
    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    /** Private in `Backdrop.kt`. */
    private fun mesh(b: Bitmap, url: String): Bitmap {
        val of = Class.forName("com.prism.music.ui.player.BackdropKt").getDeclaredMethod("meshOf", Bitmap::class.java, Int::class.java)
        of.isAccessible = true
        return (of.invoke(null, b, url.hashCode()) as ArtworkMesh).image.asAndroidBitmap()
    }

    /** As `buildBlur`. */
    private fun blur(b: Bitmap, strength: Float): Bitmap {
        val step = (strength.coerceIn(0.4f, 1.8f) * 10).roundToInt()
        return capLuminance(boxBlur(b, 3, ((minOf(b.width, b.height) / 12f) * step / 10f).roundToInt().coerceAtLeast(1)), BLUR_CEILING)
    }

    @Test
    fun writePaletteFixture() {
        dir.mkdirs()
        val all = covers.map { cover ->
            val px = IntArray(cover.w * cover.h) { cover.at(it % cover.w, it / cover.w) }
            val file = File(dir, "${cover.name}.png")
            val kept = file.takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.path) }
            if (kept == null || !pixels(kept).contentEquals(px)) {
                val drawn = Bitmap.createBitmap(px, cover.w, cover.h, Bitmap.Config.ARGB_8888)
                file.outputStream().use { drawn.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            fun bmp() = Bitmap.createBitmap(px, cover.w, cover.h, Bitmap.Config.ARGB_8888)
            val p = Palette.from(bmp()).generate()
            val picks = mapOf(
                "dominant" to p.dominantSwatch, "light_vibrant" to p.lightVibrantSwatch, "vibrant" to p.vibrantSwatch,
                "dark_vibrant" to p.darkVibrantSwatch, "light_muted" to p.lightMutedSwatch, "muted" to p.mutedSwatch,
                "dark_muted" to p.darkMutedSwatch,
            )
            val accents = ArtworkSwatch.entries.flatMap { sw ->
                listOf(sw.name to colour(pickSwatch(p, sw, false)), "${sw.name} vivid" to colour(pickSwatch(p, sw, true)))
            }
            val urls = listOf("https://example.test/${cover.name}=w544", "https://example.test/è/${cover.name}")
            JsonObject(mapOf(
                "cover" to JsonPrimitive(cover.name),
                "swatches" to JsonArray(p.swatches.map { JsonArray(listOf(colour(it.rgb), JsonPrimitive(it.population))) }),
                "picks" to JsonObject(picks.mapValues { colour(it.value?.rgb) }),
                "accents" to JsonObject(accents.toMap()),
                "mesh" to JsonObject(urls.associateWith { u -> JsonPrimitive(pixels(mesh(bmp(), u)).joinToString("", transform = ::rgb)) }),
                "blur" to JsonObject(listOf(1f, 0.4f, 1.8f).associate { s ->
                    val out = pixels(blur(bmp(), s))
                    s.toString() to JsonPrimitive(out.indices.step(97).joinToString("") { rgb(out[it]) })
                }),
            ))
        }
        val text = Json { prettyPrint = true }.encodeToString(JsonArray.serializer(), JsonArray(all)) + "\n"
        val f = File(dir, "palette.json")
        if (!f.isFile || f.readText() != text) f.writeText(text)
    }
}
