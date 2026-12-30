package com.prism.music.desktop

import com.prism.music.data.model.hiRes
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.io.File

/**
 * Prism Desktop, plan S2.5: the address Android's [hiRes] asks a cover at, written to
 * `desktop-rust/core/tests/fixtures/parity/player/hi_res.json` for the PC's port to match (`core/tests/ytm_units.rs`).
 * The addresses are invented.
 */
class CoverParityTest {
    @Test fun hiResAddresses() {
        val google = "https://lh3.googleusercontent.com/abc-d"
        val urls = listOf(
            google, "$google=w60-h60-l90-rj", "$google=s576", "$google=w1200-h1200", "$google=w60", "$google=x9",
            "https://lh3.googleusercontent.com/a=b/c", "https://yt3.ggpht.com/abc=s88-c-k",
            "https://i.ytimg.com/vi/aaaaaaaaaaa/default.jpg", "https://i.ytimg.com/vi/aaaaaaaaaaa/hqdefault.jpg",
            "https://i.ytimg.com/vi/aaaaaaaaaaa/sddefault.jpg?sqp=x", "https://i.ytimg.com/vi/aaaaaaaaaaa/hq720.jpg",
            "https://i.ytimg.com/vi/aaaaaaaaaaa/maxresdefault.jpg", "https://i.ytimg.com/vi_webp/aaaaaaaaaaa/hqdefault.webp",
            "https://example.org/a.jpg",
        )
        val cases = urls.flatMap { url -> listOf(96, 226, 720).map { url to it } }.map { (url, size) ->
            buildJsonObject {
                put("url", url)
                put("size", size)
                put("expected", JsonPrimitive(hiRes(url, size)))
            }
        }
        val dir = File("../desktop-rust/core/tests/fixtures/parity/player").apply { mkdirs() }
        File(dir, "hi_res.json").writeText(cases.joinToString(",\n  ", "[\n  ", "\n]\n") { it.toString() })
        check(JsonArray(cases).size == urls.size * 3)
    }
}
