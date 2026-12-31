package com.prism.music.desktop

import android.app.Application
import com.prism.music.AppContainer
import com.prism.music.closeAfterTest
import com.prism.music.data.FavoriteArtist
import com.prism.music.data.HistoryPause
import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.db.SongEntity
import com.prism.music.data.foryou.Excluded
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.BehaviorPrefs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * Prism Desktop, plan S2.7: what Android's `TasteRepository.searchTaste` makes of a listener's plays, likes and starred
 * artists (invented ones), written with them to `desktop-rust/core/tests/fixtures/parity/taste.json` for the PC's Rust
 * port to match (`desktop-rust/core/tests/search.rs`). Artists are by their normalised name, as the ranking reads them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TasteParityTest {
    private val made = lazy { AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    @After fun close() = made.closeAfterTest()

    private class Play(val song: String, val days: Int, val ms: Long, val excluded: Boolean = false)

    private fun song(id: String, artists: String, artistId: String?, primary: String, json: String? = null, likedAt: Long = 0) =
        SongEntity(id, id, artists, artistId, null, null, 200, null, liked = likedAt > 0, likedAt = likedAt, primaryArtist = primary, artistsJson = json)

    private val songs = listOf(
        song("duet", "Queen, David Bowie", "UCqueen", "Queen", likedAt = 5),
        song("queen2", "Queen", "UCqueen", "Queen"),
        // The id most of the artist's songs have stands for the name.
        song("queen3", "Queen", "UCother", "Queen"),
        song("comma", "Tyler, The Creator, Kali Uchis", "UCtyler", "Tyler, The Creator", """[{"name":"Tyler, The Creator","id":"UCtyler"},{"name":"Kali Uchis","id":"UCkali"}]""", likedAt = 9),
        song("accent", "Beyoncé", "UCbey", "Beyoncé"),
        song("plain", "Beyonce", null, "Beyonce", likedAt = 3),
        song("nameless", "Unknown artist", null, ""),
        song("old", "Gone", "UCgone", "Gone"),
        song("skipped", "Left Out", "UCleft", "Left Out"),
        song("loved", "Often", "UCoften", "Often", likedAt = 7),
        song("likedOnly", "Only Liked, Guest", "UConly", "Only Liked", likedAt = 1),
    )
    private val plays = buildList {
        repeat(3) { add(Play("duet", it + 1, 60_000)) }
        repeat(2) { add(Play("queen2", it + 4, 200_000)) }
        repeat(4) { add(Play("queen3", it + 7, 1_000)) }
        repeat(6) { add(Play("comma", it * 20, 150_000)) }
        repeat(9) { add(Play("accent", it * 3 + 1, 90_000)) }
        repeat(70) { add(Play("loved", it % 300 + 1, 180_000)) }
        add(Play("plain", 11, 5_000))
        add(Play("nameless", 12, 5_000))
        add(Play("old", 366, 200_000))
        add(Play("skipped", 13, 200_000, excluded = true))
    }
    private val starred = listOf(FavoriteArtist("UCzaz", "Zaz"), FavoriteArtist("UCstar", "Queen"))

    private fun obj(vararg pairs: Pair<String, Any?>) = JsonObject(pairs.associate { (k, v) -> k to json(v) })
    private fun json(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is List<*> -> JsonArray(v.map(::json))
        else -> error("not a JSON value: $v")
    }

    /** S2.11: which plays are kept, and which of them say nothing of the listener's taste. */
    @Test fun writesThePlaysForTheDesktop() {
        val now = 1_790_000_000_000
        val kept = listOf(10, 0, 5, 60).flatMap { seconds ->
            listOf(0L, 1L, 4_999L, 5_000L, 9_999L, 10_000L, 59_999L, 60_000L).map { Triple(seconds, it, 0L) }
        } + listOf(now - 1, now, now + 1, HistoryPause.FOREVER).map { Triple(10, 60_000L, it) }
        val rules = kept.flatMap { (seconds, ms, until) ->
            listOf(false, true).map { episode ->
                val prefs = BehaviorPrefs(playCountSeconds = seconds, historyPausedUntil = until)
                obj("seconds" to seconds, "ms" to ms, "paused_until" to until, "episode" to episode, "kept" to HistoryPause.keepsPlay(prefs, ms, episode, now))
            }
        }
        val artist = Excluded("UCx", "Beyoncé")
        val playlist = Excluded("PLkids", "Kids")
        val song = Excluded("sssssssssss", "S")
        c.exclusions.setArtist(artist, true)
        c.exclusions.setPlaylist(playlist, true)
        c.exclusions.setSong(song, true)
        fun case(id: String, origin: String?, vararg by: Pair<String, String?>): JsonObject {
            val played = Song(id = id, title = id, artists = by.map { (name, artistId) -> ArtistRef(name, artistId) })
            return obj(
                "id" to id, "origin" to origin, "artists" to by.map { (name, artistId) -> obj("name" to name, "id" to artistId) },
                "excluded" to c.exclusions.outOfTaste(played, origin),
            )
        }
        val taste = listOf(
            case("aaaaaaaaaaa", null, "Moby" to "UCmoby"),
            case("aaaaaaaaaaa", "PLother", "Moby" to null),
            case("aaaaaaaaaaa", "PLkids", "Moby" to null),
            case("aaaaaaaaaaa", null, "Someone" to "UCx"),
            case("aaaaaaaaaaa", null, " BEYONCÉ " to null),
            case("aaaaaaaaaaa", null, "Beyonce" to "UCy"),
            case("aaaaaaaaaaa", null, "Moby" to null, "Beyoncé" to "UCz"),
            case("sssssssssss", null, "Moby" to null),
            case("sssssssssss", null),
        )
        fun one(e: Excluded) = Json.encodeToString(ListSerializer(Excluded.serializer()), listOf(e))
        val out = obj("now" to now, "rules" to rules, "left_out" to obj("artists" to one(artist), "playlists" to one(playlist), "songs" to one(song)), "taste" to taste)
        File("../desktop-rust/core/tests/fixtures/parity/plays.json").writeText(Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), out) + "\n")
    }

    @Test fun writesTheTasteForTheDesktop() = runBlocking {
        val now = System.currentTimeMillis()
        c.db.songs().upsertAll(songs)
        plays.forEach { c.db.plays().insert(PlayEventEntity(songId = it.song, timestamp = now - it.days * 86_400_000L - 1_000, playedMs = it.ms, excluded = it.excluded)) }
        starred.reversed().forEach { c.artistPrefs.setFavorite(it, true) }
        c.library.likedIds.first { it.size == songs.count { s -> s.liked } }
        val taste = c.taste.searchTaste()
        val out = obj(
            "songs" to songs.map { obj("id" to it.id, "artist_name" to it.artistName, "artist_id" to it.artistId, "primary_artist" to it.primaryArtist, "artists_json" to it.artistsJson, "liked_at" to it.likedAt) },
            "plays" to plays.map { obj("song" to it.song, "days" to it.days, "ms" to it.ms, "excluded" to it.excluded) },
            "starred" to starred.map { obj("id" to it.id, "name" to it.name) },
            "expected" to obj(
                "artists" to JsonObject(taste.artists.toSortedMap().mapValues { (_, a) -> obj("name" to a.name, "id" to a.id, "familiarity" to a.familiarity) }),
                "songs" to JsonObject(taste.songs.toSortedMap().mapValues { (_, n) -> json(n) }),
            ),
        )
        File("../desktop-rust/core/tests/fixtures/parity/taste.json").writeText(Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), out) + "\n")
    }
}
