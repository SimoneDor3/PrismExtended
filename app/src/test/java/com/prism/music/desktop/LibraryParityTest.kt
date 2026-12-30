package com.prism.music.desktop

import com.prism.music.data.LibraryRepository
import com.prism.music.data.LikeWaiting
import com.prism.music.data.WaitingLike
import com.prism.music.data.model.PlaylistItem
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Test
import java.io.File

/**
 * Prism Desktop, plan S2.10: what Android's [LikeWaiting.settle] makes of every kind of waiting like, and
 * `LibraryRepository.mergePending` of playlists that YouTube doesn't list yet, written to
 * `desktop-rust/core/tests/fixtures/parity/library_changes.json` for the PC's Rust port to match
 * (`desktop-rust/core/tests/like_waiting.rs`, `my_library.rs`).
 */
class LibraryParityTest {
    private val now = 1_000_000_000L
    private val both = listOf(true, false)

    @Test fun writesTheChangesForTheDesktop() {
        val likes = buildJsonArray {
            for (liked in both) for (tries in 1..3) for (told in both) for (ms in listOf(0L, LikeWaiting.GIVEN_UP_UNLIKE_MS - 1, LikeWaiting.GIVEN_UP_UNLIKE_MS))
                for (listed in both) for (complete in both) {
                    val was = mapOf("a" to WaitingLike(liked, now - ms, tries, told))
                    val s = LikeWaiting.settle(was, if (listed) setOf("a") else emptySet(), now, complete)
                    addJsonObject {
                        put("liked", liked); put("tries", tries); put("told", told); put("ms", ms); put("listed", listed); put("complete", complete)
                        val still = s.still["a"]
                        put("still", if (still == null) JsonNull else buildJsonObject { put("tries", still.tries); put("told", still.told) })
                        put("resend", s.resend.isNotEmpty()); put("given_up", s.givenUp.isNotEmpty())
                    }
                }
        }
        val fetched = listOf("VLlisted", "other")
        val made = listOf("late" to 600_001L, "edge" to 600_000L, "listed" to 60_000L, "older" to 50_000L, "newest" to 0L)
        fun list(id: String) = PlaylistItem(id, id, "", null)
        val merged = LibraryRepository.mergePending(fetched.map(::list), made.associate { (id, ms) -> id to LibraryRepository.Companion.PendingPlaylist(list(id), now - ms) }, now)
        val out = buildJsonObject {
            put("likes", likes)
            putJsonArray("fetched") { fetched.forEach { add(it) } }
            putJsonArray("made") { made.forEach { (id, ms) -> addJsonObject { put("id", id); put("ms", ms) } } }
            putJsonArray("shown") { merged.list.forEach { add(it.id) } }
            putJsonArray("still") { merged.still.keys.sorted().forEach { add(it) } }
        }
        File("../desktop-rust/core/tests/fixtures/parity/library_changes.json").writeText(out.toString() + "\n")
    }
}
