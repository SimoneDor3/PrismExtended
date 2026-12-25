package com.prism.music.desktop

import com.prism.music.data.Backup
import com.prism.music.data.BringContent
import com.prism.music.data.BringGenre
import com.prism.music.data.BringHistory
import com.prism.music.data.BringOver
import com.prism.music.data.BringPlay
import com.prism.music.data.BringSong
import com.prism.music.data.db.toEntity
import com.prism.music.playback.together.fromPeer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Prism Desktop, plan S1.4: the bundles Android's real `Backup.writeBring` makes, and what `Backup.readBring` and
 * `BringOver` make of them, written to `desktop-rust/core/tests/fixtures/sync/bring/` for the PC's Rust port to match
 * (`desktop-rust/core/tests/bring_bundle.rs`, `bring_merge.rs`, `bring_link.rs`). All values are invented.
 *
 * Run from the repo root: `./gradlew testDebugUnitTest --tests "*BringFixture*"`. Gradle runs unit tests from `app/`,
 * so the files are at `../desktop-rust/...`. A file is written only when missing or when its content differs, so a second
 * run leaves git clean (`writeBring` puts `createdAt` and zip times into the bytes).
 */
@RunWith(RobolectricTestRunner::class)
class BringFixtureTest {
    private val dir = File("../desktop-rust/core/tests/fixtures/sync/bring")
    private val pretty = Json { prettyPrint = true; encodeDefaults = true }
    private val plain = Json { ignoreUnknownKeys = true }

    // ---------------------------------------------------------------- JSON helpers (snake_case, every field, null as null)

    private fun obj(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(pairs.associate { (k, v) -> k to json(v) })
    private fun json(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is Iterable<*> -> JsonArray(v.map(::json))
        is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to json(x) })
        else -> error("no JSON for $v")
    }

    private fun writeText(f: File, text: String) {
        f.parentFile.mkdirs()
        if (!f.isFile || f.readText() != text) f.writeText(text)
    }

    private fun writeBytes(f: File, bytes: ByteArray) {
        f.parentFile.mkdirs()
        if (!f.isFile || !f.readBytes().contentEquals(bytes)) f.writeBytes(bytes)
    }

    // ---------------------------------------------------------------- the content

    private val id1 = "aaaaaaaaaaa"
    private val id2 = "bbbbbbbbbbb"
    private val id3 = "ccccccccccc"
    private val id4 = "ddddddddddd"
    private val id5 = "eeeeeeeeeee"

    private fun song(
        id: String, title: String, artistName: String, artistId: String? = null, albumTitle: String? = null, albumId: String? = null,
        durationSec: Int = 0, thumbnail: String? = null, liked: Boolean = false, likedAt: Long = 0, primaryArtist: String = "", artistsJson: String? = null,
    ) = BringSong(id, title, artistName, artistId, albumTitle, albumId, durationSec, thumbnail, false, liked, likedAt, 0, primaryArtist, artistsJson)

    private val twelve = (1..12).joinToString(",", "[", "]") { """{"name":"Artist $it","id":"UCa$it"}""" }

    private val songs = listOf(
        song(id1, "First title", "Tyler, The Creator, Frank", "UC1", "Album One", "MPREb_1", 200, "https://lh3.googleusercontent.com/abc", true, 1_700_000_000_000, "Tyler, The Creator",
            """[{"name":"Tyler, The Creator","id":"UC1"},{"name":"Frank"}]"""),
        song(id2, "T".repeat(400), "A, B", "UC2", null, null, 120, "http://i.ytimg.com/x.jpg"),
        song(id3, "Twelve voices", "Artist 1", "UCa1", null, null, 90, "https://example.com/x.jpg", false, 0, "Artist 1", twelve),
        song("local:song1", "My Demo Tape", "Me", null, null, null, 60, null, true, 1_700_000_000_500),
        song("short10chr", "Ten", "Ten Artist"),
        song(id1, "Second title", "Someone Else", "UC3"),
    )

    private val plays = listOf(
        BringPlay(id1, 1_700_000_100_000, 180_000, "radio", false),
        BringPlay(id1, 1_700_000_100_000, 180_000, "radio", false),
        BringPlay(id2, 1_700_000_200_000, 100_000_000, "s".repeat(100), true),
        BringPlay("local:song1", 1_700_000_300_000, 1000),
        BringPlay("zzzzzzzzzzz", 1_700_000_400_000, 1000),
        BringPlay(id1, 0, 1000),
    )

    private val prefs: Map<String, Map<String, String>> = linkedMapOf(
        "artist_prefs" to linkedMapOf(
            "favorites" to "s:" + """[{"id":"UC1","name":"Tyler, The Creator","thumbnail":"https://lh3.googleusercontent.com/t","at":1700000000000},{"id":"UC9","name":"Nine","thumbnail":"http://bad/x","at":1700000005000}]""",
            "starred_first" to "b:true",
        ),
        "song_versions" to linkedMapOf(id1 to "s:$id2", "weird" to "x:1"),
        "lyric_offsets" to linkedMapOf(id1 to "i:250", "local:song1" to "i:100", "k".repeat(301) to "i:1"),
        "best_part_mine" to linkedMapOf(id1 to "l:42000"),
        "exclusions" to linkedMapOf("artists" to "s:" + """[{"id":"UCx","name":"Some Artist","thumbnail":null}]"""),
        "dislikes" to linkedMapOf("ids" to "ss:" + """["$id4","bad"]"""),
        "account" to linkedMapOf("cookie" to "s:NEVER-LANDS"),
        "connect_handoff" to linkedMapOf("k:phone-9" to "s:" + "ab".repeat(32)),
    )

    private val library = """
        {"lists":[
          {"id":"prism:one","title":"Road trip","description":"Long drive","songs":[
            {"id":"local:x","title":"A file","artists":[{"name":"Me"}]},
            {"id":"$id1","title":"First title","artists":[{"name":"Tyler, The Creator","id":"UC1"},{"name":"Frank"}],"album":{"title":"Album One","id":"MPREb_1"},"durationSec":200,"thumbnail":"https://lh3.googleusercontent.com/abc"},
            {"id":"$id1","title":"First title again","artists":[{"name":"Tyler, The Creator","id":"UC1"}]},
            {"id":"$id2","title":"Second","artists":[{"name":"A","id":"UC2"},{"name":"B"}],"durationSec":120}
          ],"createdAt":1700000000000,"updatedAt":1700000500000},
          {"id":"prism:smart","title":"Most played","description":"","songs":[
            {"id":"$id5","title":"Smart one","artists":[{"name":"Smart artist","id":"UC5"}],"durationSec":30}
          ],"createdAt":1700000001000,"updatedAt":1700000600000,"smart":{"rules":[],"match":"ALL","sort":"MOST_PLAYED","limit":50}},
          {"id":"notprism:x","title":"Not ours","songs":[],"createdAt":1,"updatedAt":2}
        ],
        "albums":[
          {"id":"MPREb_1","title":"Album One","subtitle":"Album - Someone","thumbnail":"https://lh3.googleusercontent.com/al","playlistId":"OLAK5uy_1","savedAt":1700000700000},
          {"id":"MPREb_2","title":"Album Two","subtitle":"Album - Other","thumbnail":"http://bad/al","savedAt":1700000800000}
        ],
        "playlists":[{"id":"VLPLsaved1","title":"Saved one","subtitle":"Playlist","thumbnail":"https://i.ytimg.com/p","savedAt":1700000900000}],
        "folders":[{"id":"folder1","name":"Mixes","playlists":["prism:one","PLsaved1"],"createdAt":1700001000000}]}
    """.trimIndent().replace("\n", "")

    private val look = "LOOK-CODE-1"

    private fun content() = BringContent(
        BringHistory(songs, plays, listOf(BringGenre(id1, "Hip-hop", 1_700_000_000_000))),
        prefs, library, look,
    )

    private fun bundle(c: BringContent = content()): ByteArray = ByteArrayOutputStream().also { Backup.writeBring(it, c, "com.prism.music") }.toByteArray()

    // ---------------------------------------------------------------- zips with fixed bytes

    private fun zip(vararg entries: Pair<String, ByteArray>, dirs: List<String> = emptyList()): ByteArray {
        val keep = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC")) // DOS times are local times
        try {
            return ByteArrayOutputStream().also { out ->
                ZipOutputStream(out).use { z ->
                    for (d in dirs) { z.putNextEntry(ZipEntry(d).also { it.time = 946_684_800_000L }); z.closeEntry() }
                    for ((name, bytes) in entries) { z.putNextEntry(ZipEntry(name).also { it.time = 946_684_800_000L }); z.write(bytes); z.closeEntry() }
                }
            }.toByteArray()
        } finally { TimeZone.setDefault(keep) }
    }

    private fun manifest(format: Int = 2, app: String = "com.prism.music", bring: Boolean = true) =
        """{"format":$format,"app":"$app","versionCode":1,"versionName":"t","createdAt":1700000000000,"parts":["HISTORY","LIBRARY"],"bring":$bring}""".toByteArray()

    private fun read(b: ByteArray) = Backup.readBring(b.inputStream())

    private fun same(a: BringContent, b: BringContent) =
        BringOver.historyJson(a.history) == BringOver.historyJson(b.history) && BringOver.prefsJson(a.prefs) == BringOver.prefsJson(b.prefs) &&
            a.library == b.library && a.look == b.look

    // ---------------------------------------------------------------- the files

    @Test fun writesTheBringFixtures() {
        val c = content()
        // bring.zip: rewritten only when what Backup.readBring gives differs from what the committed file gives.
        val zipFile = File(dir, "bring.zip")
        val old = if (zipFile.isFile) read(zipFile.readBytes()) else null
        val bytes = if (old != null && same(old, c)) zipFile.readBytes() else bundle(c).also { zipFile.parentFile.mkdirs(); zipFile.writeBytes(it) }
        val back = read(bytes)!!
        writeText(File(dir, "bring.content.json"), pretty.encodeToString(JsonElement.serializer(), obj(
            "history" to plain.parseToJsonElement(BringOver.historyJson(back.history)),
            "prefs" to plain.parseToJsonElement(BringOver.prefsJson(back.prefs)),
            "library" to back.library,
            "look" to back.look,
        )) + "\n")

        // songs_clean.json: every song of the bundle plus the edge cases.
        val edge = listOf(
            song(id1, "No artist", "Unknown artist"),
            song(id2, "Unknown with an id", "Unknown artist", "UC7"),
            song(id3, "Broken artistsJson", "X, Y", "UC8", artistsJson = "not json"),
            song(id4, "Negative length", "Z", durationSec = -5, liked = true, likedAt = -50),
            song(id5, "Upper scheme", "Z", thumbnail = "HTTPS://lh3.googleusercontent.com/up"),
            song("fffffffffff", "Userinfo and port", "Z", thumbnail = "https://user@x.ytimg.com:443/p"),
            song("ggggggggggg", "Bare host", "Z", thumbnail = "https://ytimg.com/p"),
            song("hhhhhhhhhhh", "Host trick", "Z", thumbnail = "https://x.ytimg.com.evil.com/p"),
            song("iiiiiiiiiii", "Not liked, has a time", "Z", liked = false, likedAt = 77),
            song("jjjjjjjjjjj", "Long names", "N".repeat(250), albumTitle = "L".repeat(400), albumId = "MPREb_9"),
        )
        val rows = (back.history.songs + edge).map { s ->
            val out = s.entity().toSong().fromPeer()?.toEntity()?.let { e ->
                obj(
                    "id" to e.id, "title" to e.title, "artist_name" to e.artistName, "artist_id" to e.artistId, "album_title" to e.albumTitle,
                    "album_id" to e.albumId, "duration_sec" to e.durationSec, "thumbnail" to e.thumbnail, "is_video" to e.isVideo,
                    "primary_artist" to e.primaryArtist, "artists_json" to e.artistsJson, "liked" to s.liked,
                    "liked_at" to if (s.liked) s.likedAt.coerceAtLeast(0) else 0L,
                )
            }
            obj("in" to plain.parseToJsonElement(plainJson(s)), "out" to out)
        }
        writeText(File(dir, "songs_clean.json"), pretty.encodeToString(JsonElement.serializer(), JsonArray(rows)) + "\n")

        // prefs_merge.json
        val fav = { id: String, at: Long -> """{"id":"$id","name":"N$id","thumbnail":null,"at":$at}""" }
        val long = "v".repeat(200_001)
        val cases = listOf(
            Triple("artist_prefs", mapOf("favorites" to "s:[${fav("UC1", 10)}]"), mapOf("favorites" to "s:[${fav("UC2", 20)},${fav("UC1", 10)}]")),
            Triple("artist_prefs", mapOf("favorites" to "s:[${fav("UC1", 10)}]"), mapOf("favorites" to "s:[${fav("UC1", 99)}]")),
            Triple("artist_prefs", mapOf("favorites" to "s:not json"), mapOf("favorites" to "s:[${fav("UC3", 5)}]")),
            Triple("artist_prefs", emptyMap(), mapOf("favorites" to "s:[{\"id\":\"\",\"name\":\"blank\",\"at\":1},{\"id\":\"UC4\",\"name\":\"${"n".repeat(250)}\",\"thumbnail\":\"http://x/y\",\"at\":3}]")),
            Triple("exclusions", mapOf("artists" to """s:[{"id":"UC1","name":"Some Artist"}]"""), mapOf("artists" to """s:[{"id":"UC2","name":"SOME ARTIST"},{"id":"UC3","name":"Another"},{"id":"UC3","name":"Another again"}]""")),
            Triple("exclusions", mapOf("songs" to """s:[{"id":"$id1","name":"A"}]"""), mapOf("songs" to """s:[{"id":"$id1","name":"A"},{"id":"$id2","name":"B"}]""")),
            Triple("exclusions", emptyMap(), mapOf("playlists" to """s:[{"id":"p1","name":"P"}]""", "other" to "b:true")),
            Triple("dislikes", mapOf("ids" to "ss:[\"$id1\"]"), mapOf("ids" to "ss:[\"$id1\",\"$id2\",\"bad\"]")),
            Triple("dislikes", mapOf("ids" to "ss:[\"$id1\",\"$id2\"]"), mapOf("ids" to "ss:[\"$id2\"]")),
            Triple("dislikes", mapOf("ids" to "s:plain"), mapOf("ids" to "ss:[\"$id3\"]")),
            Triple("lyric_offsets", mapOf(id1 to "i:1"), mapOf(id1 to "i:2", id2 to "i:3")),
            Triple("lyric_offsets", emptyMap(), mapOf(
                " " to "i:1", "k".repeat(301) to "i:1", "local:a" to "i:1", "ok1" to "x:1", "ok2" to "i:99999999999", "ok3" to long, "ok4" to "b:TRUE",
                "ok5" to "l:x", "ok6" to "ss:[1]", "good1" to "f:1.5f", "good2" to "f:NaN", "good3" to "s:text", "good4" to "ss:[\"a\",\"a\",\"b\"]", "good5" to "b:false",
            )),
            Triple("account", emptyMap(), mapOf("cookie" to "s:no")),
            Triple("song_versions", emptyMap(), emptyMap()),
        )
        val prefCases = cases.map { (name, mine, theirs) ->
            val decoded = mine.mapValues { BringOver.decode(it.value) }
            val out = BringOver.mergePrefs(name, decoded, theirs)
            obj("name" to name, "mine" to mine, "theirs" to theirs, "out" to out)
        }
        writeText(File(dir, "prefs_merge.json"), pretty.encodeToString(JsonElement.serializer(), JsonArray(prefCases)) + "\n")

        // Edge zips.
        val history = BringOver.historyJson(c.history).toByteArray()
        val prefsBytes = BringOver.prefsJson(c.prefs).toByteArray()
        val m = "prism-backup.json"
        val h = "bring/history.json"
        val p = "bring/prefs.json"
        val bomb = ByteArrayOutputStream().also { o ->
            val chunk = ByteArray(1024 * 1024) { ' '.code.toByte() }
            o.write("""{"songs":[],"plays":[],"genres":[]}""".toByteArray())
            repeat(129) { o.write(chunk) }
        }.toByteArray()
        val edgeZips = linkedMapOf(
            "no-manifest.zip" to zip(h to history, p to prefsBytes),
            "not-a-bring.zip" to zip(m to manifest(bring = false), h to history, p to prefsBytes),
            "blank-app.zip" to zip(m to manifest(app = "  "), h to history, p to prefsBytes),
            "newer-format.zip" to zip(m to manifest(format = 3), h to history, p to prefsBytes),
            "bad-history.zip" to zip(m to manifest(), h to """{"songs":5}""".toByteArray()),
            "bad-prefs.zip" to zip(m to manifest(), h to history, p to """{"artist_prefs":{"a":5}}""".toByteArray()),
            "bomb.zip" to zip(m to manifest(), h to bomb),
            "truncated.zip" to bytes.copyOf(bytes.size / 2),
            "unknown-entries.zip" to zip(
                m to manifest(), h to history, p to prefsBytes,
                "files/library/prism.json" to c.library!!.toByteArray(), "bring/look.txt" to c.look!!.toByteArray(),
                "files/other.bin" to byteArrayOf(1, 2, 3), dirs = listOf("files/", "bring/"),
            ),
        )
        for ((name, z) in edgeZips) {
            writeBytes(File(dir, name), z)
            val got = read(File(dir, name).readBytes())
            if (name == "unknown-entries.zip") assertNotNull(name, got) else assertNull(name, got)
        }
        // The unknown-entries bundle reads as the bundle does.
        assert(same(read(File(dir, "unknown-entries.zip").readBytes())!!, back)) { "unknown-entries.zip reads differently from bring.zip" }
    }

    private fun plainJson(s: BringSong): String = Json { encodeDefaults = true }.encodeToString(BringSong.serializer(), s)
}
