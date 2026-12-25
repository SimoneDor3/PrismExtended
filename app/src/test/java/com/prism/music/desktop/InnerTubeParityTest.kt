package com.prism.music.desktop

import com.prism.music.FakeYouTube
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.Parser
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.innertube.str
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.NextResult
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.PodcastItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Locale

/**
 * Prism Desktop, plan S0.4 (D-031): what Android's real `YouTubeMusic` makes of a set of answers, and what it sends,
 * written to `desktop-rust/core/tests/fixtures/parity/ytm/` for the PC's Rust port to match (`desktop-rust/core/tests/ytm_parity.rs`).
 * The inputs are hand-written with invented data. Every output is in the Rust model's serde shape (snake_case, every
 * field written, `None` as `null`, a `kind` tag on a [BrowseItem]).
 * Gradle runs unit tests from `app/`, so the files are at `../desktop-rust/...`.
 */
@RunWith(RobolectricTestRunner::class)
class InnerTubeParityTest {
    private val dir = File("../desktop-rust/core/tests/fixtures/parity/ytm")
    private val uploads = File("src/test/resources/uploads-handwritten")
    private val localDir = File("../desktop-rust/core/tests/fixtures/ytm")
    private lateinit var previousLocale: Locale

    @Before fun pinLocale() {
        previousLocale = Locale.getDefault()
    }

    @After fun restoreLocale() = Locale.setDefault(previousLocale)

    // ---------------------------------------------------------------- the model's serde shape

    private fun obj(vararg pairs: Pair<String, Any?>): JsonObject = JsonObject(pairs.associate { (k, v) -> k to json(v) })
    private fun json(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is List<*> -> JsonArray(v.map(::json))
        is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k as String to json(x) })
        else -> error("not a JSON value: $v")
    }

    private fun song(s: Song) = obj(
        "id" to s.id, "title" to s.title,
        "artists" to s.artists.map { obj("name" to it.name, "id" to it.id) },
        "album" to s.album?.let { obj("title" to it.title, "id" to it.id) },
        "duration_sec" to s.durationSec, "thumbnail" to s.thumbnail,
        "is_video" to s.isVideo, "explicit" to s.explicit, "is_episode" to s.isEpisode,
        "podcast_id" to s.podcastId, "is_upload" to s.isUpload, "unavailable" to s.unavailable,
    )

    private fun item(i: BrowseItem): JsonObject = when (i) {
        is SongItem -> obj("kind" to "song", "song" to song(i.song), "plays" to i.plays)
        is AlbumItem -> obj("kind" to "album", "id" to i.id, "title" to i.title, "subtitle" to i.subtitle, "thumbnail" to i.thumbnail, "playlist_id" to i.playlistId)
        is PlaylistItem -> obj(
            "kind" to "playlist", "id" to i.id, "title" to i.title, "subtitle" to i.subtitle, "thumbnail" to i.thumbnail,
            "is_mix" to i.isMix, "seed_video_id" to i.seedVideoId, "params" to i.params, "owned" to i.owned,
        )
        is ArtistItem -> obj("kind" to "artist", "id" to i.id, "title" to i.title, "subtitle" to i.subtitle, "thumbnail" to i.thumbnail)
        is PodcastItem -> obj("kind" to "podcast", "id" to i.id, "title" to i.title, "subtitle" to i.subtitle, "thumbnail" to i.thumbnail)
        else -> error("not a kind the desktop reads: $i")
    }

    private fun items(l: List<BrowseItem>) = JsonArray(l.map(::item))
    private fun songs(l: List<Song>) = JsonArray(l.map(::song))
    private fun uploadRows(r: Parser.UploadRows<Song>) =
        obj("items" to songs(r.items), "rows" to r.rows, "next" to r.next, "entities" to r.entities)

    private val pretty = Json { prettyPrint = true }
    private fun write(file: File, v: JsonElement) {
        file.parentFile.mkdirs()
        file.writeText(pretty.encodeToString(JsonElement.serializer(), v) + "\n")
    }

    private fun input(name: String) = File(dir, "$name.json").readText()
    private fun expected(name: String, v: JsonElement) = write(File(dir, "$name.expected.json"), v)

    /** A YouTube Music that answers [page] to the browse of [browseId] and a 404 to everything else (continuations too). */
    private fun browsing(vararg pages: Pair<String, String>): FakeYouTube = FakeYouTube { endpoint, body ->
        val id = body.str("browseId")
        val page = pages.firstOrNull { it.first == id }
        if (endpoint == "browse" && page != null) 200 to page.second else 404 to "{}"
    }

    private fun searching(page: String) = FakeYouTube { endpoint, _ -> if (endpoint == "search") 200 to page else 404 to "{}" }

    private fun nexting(page: (JsonObject) -> String) = FakeYouTube { endpoint, body -> if (endpoint == "next") 200 to page(body) else 404 to "{}" }

    /** A [NextResult] as the desktop's `NextPage`, and the songs left of it with "Songs, not videos" on. */
    private fun nextPage(r: NextResult) = obj(
        "page" to obj(
            "songs" to songs(r.songs), "next" to r.continuation, "lyrics_id" to r.lyricsBrowseId, "related_id" to r.relatedBrowseId,
            "counterparts" to r.counterpartSongs.mapValues { song(it.value) },
        ),
        "songs_only" to songs(r.songsOnly().songs),
    )

    // ---------------------------------------------------------------- the committed set

    @Test fun s04WritesTheCommittedSet() = runBlocking {

        expected("library_grid", items(browsing("FEmusic_liked_playlists" to input("library_grid")).ytm.libraryPlaylists()))
        expected("library_albums", items(browsing("FEmusic_liked_albums" to input("library_albums")).ytm.libraryAlbums()))
        expected("library_rows", items(browsing("FEmusic_library_corpus_artists" to input("library_rows")).ytm.libraryArtists()))

        val pl = browsing("VLPLtest" to input("playlist_rows")).ytm.playlist("PLtest")
        expected("playlist_rows", obj("items" to songs(pl.songs), "next" to pl.continuation))

        expected("song_rows", songs(browsing("FEmusic_history" to input("song_rows")).ytm.history()))

        val found = searching(input("search_shelf")).ytm.search("test query", SearchFilter.SONGS)
        expected("search_shelf", obj("items" to items(found.items), "next" to found.continuation))

        val (card, top) = searching(input("search_top")).ytm.youtubeTop("test query")
        expected("search_top", obj("card" to card?.let(::item), "songs" to items(top)))

        val sug = FakeYouTube { endpoint, _ -> if (endpoint == "music/get_search_suggestions") 200 to input("suggestions") else 404 to "{}" }
        val (texts, sugItems) = sug.ytm.searchSuggestionsWithItems("test query")
        expected("suggestions", obj("texts" to texts, "items" to items(sugItems)))

        val radio = nexting { input("next_radio") }.ytm.next("seedseed001", "RDAMVMseedseed001")
        expected("next_radio", nextPage(radio))
        val single = nexting { if (it.str("continuation") == "RELOAD") input("next_reload") else input("next_bare") }
        expected("next_reload", nextPage(single.ytm.next("seedseed001")))

        for (name in listOf("uploads-tracks", "uploads-tracks-next", "uploads-no-uploads", "uploads-other-shape")) {
            val body = File(uploads, name.removePrefix("uploads-") + ".json").readText()
            expected(name, uploadRows(Parser.uploadSongRows(InnerTube.json.parseToJsonElement(body))))
        }
    }

    /** What Android sends, in the order the plan's table names it: the desktop's builders must make the same bodies. */
    @Test fun s04WritesTheRequests() = runBlocking {
        val named = mutableListOf<Triple<String, String, JsonObject>>()
        var context: JsonElement? = null

        suspend fun run(vararg names: String, page: String? = null, answerContinuation: Boolean = false, call: suspend (FakeYouTube) -> Unit) {
            val yt = FakeYouTube { _, body -> if (page != null && (answerContinuation || body["continuation"] == null)) 200 to page else 404 to "{}" }
            try {
                call(yt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                throw AssertionError("a call for ${names.joinToString()} failed: $e", e)
            }
            val sent = synchronized(yt.sent) { yt.sent.toList() }
            names.forEachIndexed { i, name ->
                val (endpoint, body) = sent[i]
                if (context == null) context = body["context"]
                named += Triple(name, endpoint, JsonObject(body.filterKeys { it != "context" }))
            }
        }

        run("browse_library", "browse_continuation", page = input("library_grid")) { it.ytm.libraryPlaylists() }
        run("browse_liked", page = "{}") { it.ytm.likedSongs() }
        run("search_top", page = "{}") { it.ytm.youtubeTop("test query") }
        for ((label, f) in listOf(
            "songs" to SearchFilter.SONGS, "videos" to SearchFilter.VIDEOS, "albums" to SearchFilter.ALBUMS,
            "artists" to SearchFilter.ARTISTS, "featured_playlists" to SearchFilter.FEATURED_PLAYLISTS,
            "playlists" to SearchFilter.PLAYLISTS, "podcasts" to SearchFilter.PODCASTS, "episodes" to SearchFilter.EPISODES,
        )) run("search_$label", page = "{}") { it.ytm.search("test query", f) }
        run("search_continuation", page = "{}", answerContinuation = true) { it.ytm.search("test query", SearchFilter.SONGS, "TOKEN") }
        run("suggestions", page = "{}") { it.ytm.searchSuggestionsWithItems("test query") }
        run("next_radio", page = "{}") { it.ytm.next("dQw4w9WgXcQ", "RDAMVMdQw4w9WgXcQ") }
        run("next_single", "next_reload", page = input("next_bare"), answerContinuation = true) { it.ytm.next("dQw4w9WgXcQ") }
        run("next_more", page = "{}", answerContinuation = true) { it.ytm.next("dQw4w9WgXcQ", "RDAMVMdQw4w9WgXcQ", continuation = "MORE") }

        write(
            File(dir, "requests.json"),
            obj(
                "context" to context,
                "requests" to named.map { (name, endpoint, body) -> obj("name" to name, "endpoint" to endpoint, "body" to body) },
            ),
        )
    }

    // ---------------------------------------------------------------- the local set (the owner's recordings)

    /** Runs only where `record_ytm` has put its files; the outputs of the owner's data stay local (D-030). */
    @Test fun s04WritesTheLocalSet() = runBlocking {
        assumeTrue(File(localDir, "library_playlists.json").exists())
        fun body(name: String) = File(localDir, "$name.json").readText()
        fun out(name: String, v: JsonElement) = write(File(localDir, "$name.expected.json"), v)
        fun has(name: String) = File(localDir, "$name.json").exists()

        out("library_playlists", items(browsing("FEmusic_liked_playlists" to body("library_playlists")).ytm.libraryPlaylists()))
        if (has("liked_songs")) {
            val p = browsing("VLLM" to body("liked_songs")).ytm.playlist("LM")
            out("liked_songs", obj("items" to songs(p.songs), "next" to p.continuation))
        }
        if (has("history")) out("history", songs(browsing("FEmusic_history" to body("history")).ytm.history()))
        if (has("library_albums")) out("library_albums", items(browsing("FEmusic_liked_albums" to body("library_albums")).ytm.libraryAlbums()))
        if (has("library_artists")) out("library_artists", items(browsing("FEmusic_library_corpus_artists" to body("library_artists")).ytm.libraryArtists()))
        if (has("library_track_artists")) out("library_track_artists", items(browsing("FEmusic_library_corpus_track_artists" to body("library_track_artists")).ytm.libraryArtists()))
        if (has("library_uploads")) out("library_uploads", uploadRows(Parser.uploadSongRows(InnerTube.json.parseToJsonElement(body("library_uploads")))))
        if (has("search_all")) {
            val (card, top) = searching(body("search_all")).ytm.youtubeTop("q")
            out("search_all", obj("card" to card?.let(::item), "songs" to items(top)))
        }
        for ((name, f) in listOf(
            "search_songs" to SearchFilter.SONGS, "search_albums" to SearchFilter.ALBUMS, "search_artists" to SearchFilter.ARTISTS,
            "search_featured_playlists" to SearchFilter.FEATURED_PLAYLISTS, "search_community_playlists" to SearchFilter.PLAYLISTS,
            "search_podcasts" to SearchFilter.PODCASTS,
        )) if (has(name)) {
            val r = searching(body(name)).ytm.search("q", f)
            out(name, obj("items" to items(r.items), "next" to r.continuation))
        }
        if (has("search_suggestions")) {
            val sug = FakeYouTube { endpoint, _ -> if (endpoint == "music/get_search_suggestions") 200 to body("search_suggestions") else 404 to "{}" }
            val (texts, sugItems) = sug.ytm.searchSuggestionsWithItems("q")
            out("search_suggestions", obj("texts" to texts, "items" to items(sugItems)))
        }
    }
}
