package com.prism.music.desktop

import com.prism.music.FakeYouTube
import com.prism.music.data.PlayCount
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.Parser
import com.prism.music.data.innertube.PlaylistEdits
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.innertube.SearchRank
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.innertube.str
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.AlbumRef
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.ArtistPage
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.MoodItem
import com.prism.music.data.model.NextResult
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.PodcastItem
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.model.quickPicks
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.BehaviorPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
        is MoodItem -> obj("kind" to "mood", "id" to i.id, "title" to i.title, "params" to i.params, "color" to i.color)
        else -> error("not a kind the desktop reads: $i")
    }

    private fun items(l: List<BrowseItem>) = JsonArray(l.map(::item))
    private fun songs(l: List<Song>) = JsonArray(l.map(::song))
    private fun uploadRows(r: Parser.UploadRows<Song>) =
        obj("items" to songs(r.items), "rows" to r.rows, "next" to r.next, "entities" to r.entities)

    private val pretty = Json { prettyPrint = true }
    private fun write(file: File, v: JsonElement, format: Json = pretty) {
        file.parentFile.mkdirs()
        file.writeText(format.encodeToString(JsonElement.serializer(), v) + "\n")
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
            "counterparts" to r.counterpartSongs.mapValues { song(it.value) }, "title" to r.title, "endless" to r.isInfinite,
        ),
        "songs_only" to songs(r.songsOnly().songs),
    )

    private fun shelf(s: Shelf) = obj(
        "title" to s.title, "strapline" to s.strapline, "items" to items(s.items), "more_browse_id" to s.moreBrowseId, "more_params" to s.moreParams,
        "grid" to s.grid, "rows" to s.rows, "stacked" to s.stacked, "starts_radios" to s.startsRadios,
    )

    private fun page(p: CollectionPage) = obj(
        "id" to p.id, "kind" to p.kind.name.lowercase(), "title" to p.title, "subtitle" to p.subtitle, "second_subtitle" to p.secondSubtitle,
        "description" to p.description, "thumbnail" to p.thumbnail, "songs" to songs(p.songs), "next" to p.continuation, "playlist_id" to p.playlistId,
        "artists" to p.artists.map { obj("name" to it.name, "id" to it.id) }, "track_plays" to p.trackPlays, "artist_thumbnail" to p.artistThumbnail,
        "owned" to p.owned, "privacy" to p.privacy, "saved_to_library" to p.savedToLibrary, "set_video_ids" to p.setVideoIds,
        "other_versions" to items(p.otherVersions), "library_id" to p.libraryId, "explicit" to p.explicit,
    )

    private fun page(p: ArtistPage) = obj(
        "id" to p.id, "name" to p.name, "thumbnail" to p.thumbnail, "description" to p.description, "subscribers" to p.subscribers,
        "shelves" to p.shelves.map(::shelf), "radio_playlist_id" to p.radioPlaylistId, "shuffle_playlist_id" to p.shufflePlaylistId,
        "radio_params" to p.radioParams, "radio_video_id" to p.radioVideoId, "shuffle_video_id" to p.shuffleVideoId, "shuffle_params" to p.shuffleParams,
        "views" to p.views, "channel_id" to p.channelId, "subscribed" to p.subscribed,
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

    // ---------------------------------------------------------------- the pages (S2.8a)

    /**
     * The album, playlist and artist pages of `pages.json`, whose answers are named by the browse id, else the token, else
     * the playlist id asked for; one it doesn't name is a 404.
     */
    @Test fun s28aWritesThePages() = runBlocking {
        val input = InnerTube.json.parseToJsonElement(input("pages")).jsonObject
        val answers = input.getValue("answers").jsonObject
        fun ytm(signedIn: Boolean) = FakeYouTube(signedIn) { _, body ->
            answers[body.str("browseId") ?: body.str("continuation") ?: body.str("playlistId")]?.let { 200 to it.toString() } ?: (404 to "{}")
        }.ytm
        val pages = listOf(true, false).associate { signedIn ->
            val yt = ytm(signedIn)
            (if (signedIn) "signed_in" else "signed_out") to obj(
                "album" to listOf("MPREsongs", "MPREvideos", "MPREuneven", "MPREgone", "MPREbare").associateWith { page(yt.album(it)) },
                "playlist" to listOf("PLowned", "VLPLsaved", "PLcut", "SE", "RDTMAKtest", "TLGGtest").associateWith { page(yt.playlist(it)) },
                "playlist_all" to listOf("PLowned", "PLsaved", "PLcut", "PLsame").associateWith {
                    var complete = true
                    val p = yt.playlistAll(it, notAll = { complete = false })
                    listOf(page(p), complete)
                },
                "playlist_page" to listOf("MORE1", "MORE2", "LAST").associateWith {
                    val more = yt.playlistPage(it)
                    obj("songs" to songs(more.songs), "next" to more.next, "set_video_ids" to more.setVideoIds)
                },
                "artist" to listOf("UCartist", "UCbare", "UCnothing").associateWith { page(yt.artist(it)) },
            )
        }
        val shelves = (input.getValue("shelves") as JsonArray).map { Parser.shelves(it).map(::shelf) }
        val episodes = (input.getValue("episodes") as JsonArray).map { row ->
            Parser.episode(row.jsonObject.getValue("musicMultiRowListItemRenderer").jsonObject)?.let {
                obj("song" to song(it.song), "date" to it.date, "description" to it.description, "progress" to it.progress, "played" to it.played)
            }
        }
        expected("pages", obj("pages" to pages, "shelves" to shelves, "episodes" to episodes))
    }

    // ---------------------------------------------------------------- what the pages make of their lists (S2.8)

    @Test fun s28WritesTheLists() {
        val plays = listOf(
            listOf(), listOf(5L, 9L), listOf(1L, 1L, 2L), listOf(0L, 0L, 0L, 7L), listOf(100L, 40L, 50L, 210L, 60L, 45L),
            (1L..20L).map { it * it * it }, List(9) { 10L },
        ).map { l -> l.mapIndexed { i, n -> "song%02d".format(i) to n }.toMap() }
        val lines = listOf(
            listOf("Album • 2013", "Single • 2020", "", "2020 • Live", "Album • 1997"),
            listOf("Album • 19991", "EP • 1984 • 2024", "x2020", "2020s", "Album (2001)"),
        )
        val wiki = "https://en.wikipedia.org/wiki/Discovery_(Daft_Punk_album)"
        val license = "https://creativecommons.org/licenses/by-sa/3.0/legalcode"
        val texts = listOf(
            "  Just words. ", "Second album.\n\nFrom Wikipedia ($wiki) under Creative Commons Attribution CC-BY-SA 3.0 ($license)",
            "Second album. Out now! From Wikipedia ($wiki) under Creative Commons ($license)", "My list, see $wiki\nand more", "$wiki",
            "二枚目。\n出典 ウィキペディア（$license） より", "($license)", "A \"quote.\" Text $wiki end of it",
        )
        expected("lists", obj(
            "popular" to plays.map { obj("plays" to it, "popular" to com.prism.music.data.model.popularTracks(it).sorted()) },
            "newest" to lines.map { l ->
                val albums = l.mapIndexed { i, line -> AlbumItem(i.toString(), "", line, null, null) }
                obj("lines" to l, "order" to com.prism.music.data.model.Releases.newestFirst(albums).map { it.id })
            },
            "about" to texts.map { t ->
                val a = com.prism.music.ui.screens.splitCredit(t)
                obj("text" to t, "about" to obj("body" to a.body, "credit" to a.credit?.map { obj("text" to it.text, "url" to it.url) }))
            },
        ))
    }

    // ---------------------------------------------------------------- the library (S2.9)

    /** The account's lists of `library.json`, all of them there or cut short, and what Library makes of its songs. */
    @Test fun s29WritesTheLibrary() = runBlocking {
        val input = InnerTube.json.parseToJsonElement(input("library")).jsonObject
        val accounts = input.getValue("answers").jsonObject.mapValues { (_, answers) ->
            val yt = FakeYouTube { _, body ->
                answers.jsonObject[body.str("browseId") ?: body.str("continuation")]?.let { 200 to it.toString() } ?: (404 to "{}")
            }.ytm
            val liked = yt.likedSongs()
            obj(
                "playlists" to items(yt.libraryPlaylists()), "albums" to items(yt.libraryAlbums()), "artists" to items(yt.libraryArtists()),
                "liked" to obj("songs" to songs(liked.songs), "complete" to liked.complete),
                "history" to yt.historySections().map { (title, l) -> listOf(title, songs(l)) },
            )
        }
        fun ids(v: JsonElement) = (v as JsonArray).map { (it as JsonPrimitive).content }
        val (all, order) = (input.getValue("order") as JsonArray).map(::ids)
        val mine = listOf(
            song("a", "UC1", "MP1"), song("b", "UC2", "MP2"), song("c", "UC2", "MP2"), song("d", null, null), song("e", "UC1", "MP2", video = true),
        )
        // A song and its video, both liked (LikedMergeTest).
        val twice = listOf(
            Triple("v1", "Feel Good Inc. (Official Video)", "Gorillaz"), Triple("s1", "Feel Good Inc. (feat. De La Soul)", "Gorillaz, De La Soul"),
            Triple("v2", "Daft Punk - Get Lucky (Official Audio) ft. Pharrell Williams, Nile Rodgers", "DaftPunkVEVO"),
            Triple("s2", "Get Lucky (feat. Pharrell Williams & Nile Rodgers)", "Daft Punk"), Triple("s3", "Creep", "Radiohead"),
            Triple("v3", "Creep (Live at Glastonbury)", "Radiohead"), Triple("v4", "Creep (Official Video)", "Stone Temple Pilots"),
            Triple("s4", "Yesterday - Remastered 2009", "The Beatles"), Triple("v5", "Yesterday [HD]", "The Beatles - Topic"),
            Triple("s5", "Love Story", "Taylor Swift"), Triple("v6", "Love Story", "Taylor Swift Covers"), Triple("v7", "Love Story", "VEVO"),
        ).map { (id, title, by) -> Song(id = id, title = title, artists = listOf(ArtistRef(by)), isVideo = id.startsWith("v")) }
        expected("library", obj(
            "accounts" to accounts,
            "names" to ids(input.getValue("names")).map { com.prism.music.ui.screens.artistSortKey(it) },
            "order" to com.prism.music.data.LibraryRepository.inOrder(all.map { AlbumItem(it, it, "", null, null) }, order).map { it.id },
            "songs" to songs(mine),
            "twice" to songs(twice),
            "merged" to com.prism.music.data.LikedMerge.merge(twice).map { it.id },
            "albums_of" to items(com.prism.music.data.LibraryRepository.albumsFrom(mine)),
            "artists_of" to items(com.prism.music.data.LibraryRepository.artistsFrom(mine)),
        ))
    }

    private fun song(id: String, artist: String?, album: String?, video: Boolean = false) = Song(
        id = id, title = "Song $id", artists = listOf(ArtistRef("By $artist", artist)), album = album?.let { AlbumRef("On $it", it) },
        durationSec = 100, thumbnail = "https://covers.test/$id", isVideo = video,
    )

    // ---------------------------------------------------------------- Home (S2.11)

    /**
     * The Home recorded for the in-app tests (signed out: the pages HomeQuickPicksParityTest reads), as Android's own code
     * reads and pages it; and which shelf is Quick picks, and which kind each is, among made-up ones.
     */
    @Test fun s211WritesHome() = runBlocking {
        val files = listOf("cc501cf54554", "2fa6c1604384", "3aa4e9636e03", "eaeb301c5d2d")
        val bodies = files.map {
            val recorded = File("src/androidTest/assets/recorded/music_youtube_com_youtubei_v1_browse_$it.json")
            (InnerTube.json.parseToJsonElement(recorded.readText()).jsonObject.getValue("body") as JsonPrimitive).content
        }
        val pages = bodies.map { body ->
            val feed = FakeYouTube { _, _ -> 200 to body }.ytm.home()
            obj(
                "shelves" to feed.shelves.map { s ->
                    obj(
                        "title" to s.title, "strapline" to s.strapline, "items" to s.items.map { it.id }, "more_browse_id" to s.moreBrowseId,
                        "rows" to s.rows, "stacked" to s.stacked, "starts_radios" to s.startsRadios, "kind" to com.prism.music.ui.screens.shelfKind(s),
                    )
                },
                "next" to feed.continuation,
            )
        }
        fun row(id: String, video: Boolean = false, episode: Boolean = false) = SongItem(Song(id = id, title = id, isVideo = video, isEpisode = episode))
        val songs = listOf(row("a"), row("b"))
        val album = AlbumItem("MP", "Album", "", null, null)
        fun picks(title: String, strapline: String? = null, items: List<BrowseItem> = songs) =
            Shelf(title, strapline, items, rows = true, startsRadios = true)
        val cases = listOf(
            null to listOf(Shelf("New", items = listOf(album)), picks("Selección rápida")),
            null to listOf(picks("Listen Again"), picks("Keep listening"), picks("Schnellauswahl")),
            "Alex" to listOf(picks("Vuelve", " alex "), picks("Selección rápida", "Otra")),
            "" to listOf(picks("Vuelve", "")),
            null to listOf(picks("Half", items = listOf(songs[0], album)), Shelf("QUICK PICKS", items = listOf(album))),
            null to listOf(Shelf("Trending songs for you", items = songs, rows = true, stacked = true)),
            null to listOf(
                Shelf("Videos", items = listOf(row("v", video = true), row("w", video = true), row("s"))),
                Shelf("Half videos", items = listOf(row("v", video = true), row("s"))),
                Shelf("Podcasts", items = listOf(PodcastItem("P", "P", "", null), row("e", video = true, episode = true), album)),
            ),
        )
        expected("home", obj(
            "files" to files, "pages" to pages,
            "cases" to cases.map { (owner, shelves) ->
                obj(
                    "owner" to owner, "shelves" to shelves.map(::shelf), "picks" to shelves.quickPicks(owner)?.title,
                    "kinds" to shelves.map { com.prism.music.ui.screens.shelfKind(it) },
                )
            },
        ))
    }

    // ---------------------------------------------------------------- the writes (S2.10a)

    /** What Android sends to change the account's library, how it reads the answers, and an owned playlist read whole. */
    @Test fun s210aWritesTheWrites() = runBlocking {
        val (a, b) = "songsong-_1" to "songsong002"
        val ok = """{"status":"STATUS_SUCCEEDED","playlistId":"PLnew","playlistEditResults":[{"playlistEditVideoAddedResultData":{"videoId":"$a"}}]}"""
        suspend fun sent(name: String, call: suspend (YouTubeMusic) -> Unit): JsonObject {
            val yt = FakeYouTube { _, _ -> 200 to ok }
            call(yt.ytm)
            val (endpoint, body) = yt.sent.single()
            return obj("name" to name, "endpoint" to endpoint, "body" to JsonObject(body.filterKeys { it != "context" }))
        }
        val requests = listOf(
            sent("like") { it.like(a, true) }, sent("unlike") { it.like(a, false) },
            sent("dislike") { it.dislike(a, true) }, sent("undislike") { it.dislike(a, false) },
            sent("add") { it.addSongsToPlaylist("VLPLmine", listOf(a, b, a)) },
            sent("create") { it.createPlaylist("Mine \"é\"", listOf(a, "local:1", b, a, "tooshort"), "About it", "UNLISTED") },
            sent("create_empty") { it.createPlaylist("Mine", emptyList()) },
            sent("edit") { it.editPlaylist("VLPLmine", "New", "", "PUBLIC") }, sent("edit_title") { it.editPlaylist("PLmine", title = "New") },
            sent("remove") { it.removeFromPlaylist("VLPLmine", a, "SLOT1") }, sent("remove_by_video") { it.removeFromPlaylist("PLmine", a, null) },
            sent("remove_all") { it.removeAllFromPlaylist("VLPLmine", listOf(a to "SLOT1", b to "SLOT2")) },
            sent("move") { it.movePlaylistItem("VLPLmine", "SLOT1", "SLOT2") }, sent("move_to_end") { it.movePlaylistItem("PLmine", "SLOT1", null) },
            sent("delete") { it.deletePlaylist("VLPLmine") },
            sent("save") { it.setLibrarySaved("VLPLtheirs", true) }, sent("unsave") { it.setLibrarySaved("PLtheirs", false) },
            sent("subscribe") { it.subscribe("UCartist", true) }, sent("unsubscribe") { it.subscribe("UCartist", false) },
        )

        val added = """{"playlistEditVideoAddedResultData":{"videoId":"$a"}}"""
        val toast = """[{"addToToastAction":{"item":{"notificationTextRenderer":{"text":{"runs":[{"text":"Can't "},{"text":"change it"}]}}}}}]"""
        val answers = listOf(
            """{"status":"STATUS_SUCCEEDED","playlistEditResults":[$added,$added]}""" to 3, """{"playlistEditResults":[$added,$added]}""" to 1,
            """{"status":"STATUS_SUCCEEDED","playlistEditResults":[{}]}""" to 1, """{"status":"STATUS_SUCCEEDED","playlistEditResults":[]}""" to 2,
            """{"status":"STATUS_SUCCEEDED"}""" to 1, """{"playlistEditResults":[]}""" to 1, "{}" to 1, """{"status":null,"playlistEditResults":[]}""" to 1,
            """{"status":"STATUS_FAILED"}""" to 1, """{"status":"STATUS_FAILED","playlistEditResults":[$added]}""" to 1,
            """{"status":"STATUS_FAILED","actions":$toast}""" to 1,
            """{"status":"STATUS_FAILED","x":{"notificationActionRenderer":{"responseText":{"simpleText":"Not yours"}}}}""" to 1,
        ).map { (text, asked) ->
            val answer = InnerTube.json.parseToJsonElement(text).jsonObject
            val read = when (val o = PlaylistEdits.read(answer, asked)) {
                is PlaylistEdits.Outcome.Done -> obj("done" to o.added)
                is PlaylistEdits.Outcome.Refused -> obj("refused" to o.message)
                PlaylistEdits.Outcome.Unclear -> json("unclear")
            }
            obj("answer" to answer, "asked" to asked, "read" to read)
        }

        // A playlist with a song in it three times, on two pages; the last row has no slot.
        fun row(id: String, slot: String?) = """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"$id"${slot?.let { ""","playlistSetVideoId":"$it"""" } ?: ""}},
            "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song $id"}]}}},
            {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Artist"}]}}}]}}"""
        val owned = InnerTube.json.parseToJsonElement("""{
            "VLPLtwice":{"contents":{"musicEditablePlaylistDetailHeaderRenderer":{"header":{"musicResponsiveHeaderRenderer":{"title":{"runs":[{"text":"Mine"}]}}}},
                "x":{"musicPlaylistShelfRenderer":{"contents":[${row(a, "S1")},${row(b, "S2")},${row(a, "S3")}],"continuations":[{"nextContinuationData":{"continuation":"MORE"}}]}}}},
            "MORE":{"continuationContents":{"musicPlaylistShelfContinuation":{"contents":[${row(a, "S4")},${row("songsong003", null)}]}}}}""").jsonObject
        val whole = FakeYouTube { _, body -> 200 to owned.getValue(body.str("browseId") ?: body.str("continuation")!!).toString() }
            .ytm.ownedPlaylistWhole("PLtwice")!!

        write(File(dir, "writes.json"), obj(
            "requests" to requests, "answers" to answers, "owned" to owned,
            "owned_read" to whole.entries.map { (s, slot) -> listOf(song(s), slot) },
        ))
    }

    // ---------------------------------------------------------------- a play for the account's history (S2.14)

    /** What Android sends to put a play in the account's history, whether it counts as sent, and when it is sent. */
    @Test fun s214WritesThePlay() = runBlocking {
        val id = "songsong-_1"
        val home = "https://s.youtube.com/api/stats/playback"
        suspend fun play(url: String?, sync: String, visitor: String, code: Int, timestamp: Int?): JsonObject {
            val sent = mutableListOf<JsonObject>()
            val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val player = req.url.encodedPath == "/youtubei/v1/player"
                if (player || req.url.host == "s.youtube.com") {
                    val body = req.body?.let { b -> InnerTube.json.parseToJsonElement(okio.Buffer().also { b.writeTo(it) }.readUtf8()).jsonObject }
                    sent += obj(
                        // The part that is drawn for each play is left out, and so is the time in the signature.
                        "url" to req.url.toString().replace(Regex("(?<=&cpn=)[\\w-]{16}$"), "CPN"),
                        "headers" to JsonObject(req.headers.associate { (k, v) -> k.lowercase() to json(v.replace(Regex("(?<=SAPISIDHASH ).*"), "")) }.toSortedMap()),
                        "body" to body?.let { b -> JsonObject(b.filterKeys { it != "context" }) },
                    )
                }
                val answer = if (player) url?.let { """{"playbackTracking":{"videostatsPlaybackUrl":{"baseUrl":"$it"}}}""" } ?: "{}" else "<html></html>"
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(if (player) 200 else if (req.url.host == "s.youtube.com") code else 200)
                    .message("fake").body(answer.toResponseBody("application/json".toMediaType())).build()
            }).build()
            val settings = AppSettings(cookie = "SAPISID=abc", dataSyncId = sync, visitorData = visitor)
            val ytm = YouTubeMusic(InnerTube(http, { settings }))
            val counted = ytm.registerPlayback(ytm.playerExtras(id, timestamp), id)
            return obj("tracking_url" to url, "data_sync_id" to sync, "visitor_data" to visitor, "code" to code, "timestamp" to timestamp, "sent" to sent, "counted" to counted)
        }
        val after = listOf(0, 5, 10, 60).flatMap { seconds -> listOf(false, true).map { seconds to it } }.map { (seconds, same) ->
            obj("seconds" to seconds, "same" to same, "after_ms" to PlayCount.accountAfterMs(BehaviorPrefs(playCountSeconds = seconds, playCountOnAccount = same)))
        }
        write(File(dir, "play.json"), obj(
            "id" to id,
            "plays" to listOf(
                play("$home?docid=x", "brand123||user456", "VISITOR", 204, 20123), play("$home?docid=x", "user456||", "VISITOR", 204, 20123),
                play(home, "user456", "VISITOR", 200, null), play("$home?docid=x", "", "VISITOR", 403, 20123), play(null, "", "VISITOR", 204, 20123),
            ),
            "after" to after,
        ))
    }

    // ---------------------------------------------------------------- the search ranking (S2.7a)

    /**
     * What [SearchRank] makes of names, counts and 600 made-up searches (a fixed seed), and the year it did so in: how
     * new an album is decides some. A search's items are given by their place in "items", its results by their ids.
     */
    @Test fun s27aWritesTheSearchRanking() {
        val titles = listOf(
            "Halo", "Halo (Karaoke Version)", "Halocene", "After Hours", "After Hours (Instrumental)", "Upside Down",
            "Upside Down - Remastered 2011", "A Day", "A Day to Remember", "Yesterday", "Yesterday (Music from the Film)", "Africa",
            "Africa - Sped Up", "Beyoncé", "AM", "HUMBLE.", "Roar", "ADTR", "夜に駆ける", "Thriller [Tribute]", "Red Hot Chili Peppers",
            "Halo (feat. Toto & Jack Johnson)", "Halo (Official Video) ft. ROAR", "Africa [ft. The Weeknd and Beyoncé]", "Africa featuring Someone Else", "Roar Feat Toto",
        )
        val names = listOf("Beyoncé", "The Weeknd", "Jack Johnson", "A Day to Remember", "Toto", "ROAR", "Kendrick Lamar", "The Beatles", "Someone Else")
        val queries = listOf(
            "halo", "hal", "after hours", "after hours instrumental", "upside down", "a day", "yesterday", "africa", "am", "humble kendrick",
            "kendrick lamar humble", "Roar", "adtr", "beyonce", "BEYONCÉ halo", "夜に駆ける", "rhcp", "thriller", "zzz", "a", "",
        )
        // An artist's page can be known where the name is written another way (I320).
        val ids = listOf(null, null, "", "UC1", "UC2", "UC3")
        val rnd = java.util.Random(27)
        fun <T> pick(l: List<T>): T = l[rnd.nextInt(l.size)]
        val year = java.time.Year.now().value
        val years = listOf("2009", "2016", "${year - 2}", "${year - 1}", "$year")
        val plays = listOf(null, null, 500_000L, 1_000_000L, 18_000_000L, 26_000_000L, 60_000_000L, 120_000_000L, 2_700_000_000L)
        fun someSong(i: Int, video: Boolean) = SongItem(
            Song(
                "s$i", pick(titles), List(rnd.nextInt(3)) { ArtistRef(pick(names), pick(ids)) }, isVideo = video,
                album = if (rnd.nextBoolean()) AlbumRef(pick(titles), "al$i") else null,
            ),
            pick(plays),
        )
        val pool: List<BrowseItem> = List(260) { i ->
            when (i % 5) {
                0 -> someSong(i, video = false)
                1 -> someSong(i, video = true)
                2 -> AlbumItem("b$i", pick(titles), "${pick(listOf("Album", "Album", "Single", "EP"))} • ${pick(names)} • ${pick(years)}", null)
                3 -> PlaylistItem("p$i", pick(titles), pick(listOf("Playlist • someone", "Playlist • ${pick(names)}", "Karaoke covers • 40 songs")), null)
                else -> ArtistItem("c$i", pick(titles + names), pick(listOf("Artist • 40.8M monthly audience", "Artist • 72,5 jt audiens bulanan", "Artist • 12K subscribers", "Artist")), null)
            }
        }
        val kinds = listOf(SearchFilter.SONGS, SearchFilter.VIDEOS, SearchFilter.ALBUMS, SearchFilter.PLAYLISTS, SearchFilter.ARTISTS)
        val tastes = List(6) { t ->
            val known = if (t == 0) emptyList() else List(5) { k -> SearchRank.KnownArtist("k$t$k".takeIf { rnd.nextInt(4) > 0 }, pick(names + "Halo" + "Dafne"), null, rnd.nextInt(11) / 10.0) }
            known to (if (t == 0) emptyMap() else List(8) { "s${rnd.nextInt(130) * 2}" to rnd.nextInt(11) / 10.0 }.toMap())
        }
        fun ids(l: List<BrowseItem>) = l.map { it.id }

        val ranks = List(600) {
            val query = pick(queries)
            val rows = kinds.shuffled(rnd).take(rnd.nextInt(6)).map { f ->
                val of = pool.indices.filter { it % 5 == kinds.indexOf(f) }
                // Titles that begin as what was typed come up more than chance would have them.
                val near = of.filter { i -> SearchRank.match(query, pool[i].title) > 0.2 }.ifEmpty { of }
                f to List(rnd.nextInt(10)) { if (rnd.nextInt(3) > 0) pick(near) else pick(of) }
            }
            val card = if (rnd.nextInt(3) > 0) rnd.nextInt(pool.size) else null
            val page = List(rnd.nextInt(4)) { rnd.nextInt(52) * 5 }
            val taste = rnd.nextInt(tastes.size)
            val r = SearchRank.rank(
                query, rows.map { (f, l) -> f to l.map(pool::get) }, tastes[taste].let { (a, s) -> SearchRank.Taste(a, s) },
                card?.let(pool::get), page.map { pool[it] as SongItem },
            )
            obj(
                "query" to query, "rows" to rows.map { (f, l) -> listOf(f.name, l) }, "card" to card, "page" to page, "taste" to taste,
                "top" to r.top?.id, "sections" to r.sections.map { (f, l) -> listOf(f.name, ids(l)) },
            )
        }
        val texts = listOf(
            "", " ", "Beyoncé", "AC/DC", "Guns N' Roses", "P!nk", "Simon & Garfunkel", "&", "&&", "a&&b", " & x", "x &", "a ! b", "a - b",
            "(what) [ever]", "tab\tseparated", "Ἀθῆναι", "İstanbul", "ΟΔΟΣ", "ﬁne", "½ Ⅻ ²", "夜に駆ける", "가나다", "ดนตรีไทย", "हिन्दी गाने", "Ёлка й", "song 🎵 name",
            "𝕬𝖇𝖈", "z\u200dw", "a_b", "1,000", "ệ", "Ⓐ",
        )
        val counts = listOf(
            "444M monthly audience", "3.55K subscribers", "월간 시청자 7250만명", "65 Mio. Zuschauer/Monat", "72,5 jt audiens bulanan",
            "มีผู้ชมรายเดือน 65 ล้าน คน", "789 000 lyssnare per månad", "789 тыс. слушателей", "65 mi ouvintes", "65 mil oyentes", "हर महीने 6.5 क॰ दर्शक",
            "1,234 plays", "443.157 Aufrufe", "조회수 28만회", "2.7B plays", "12 lakh", "1.234,56", "7.", "none", "", "5", "3 crore", "65 مليون",
        )
        // Internal to :core, and so out of this module's sight.
        val count = SearchRank::class.java.methods.single { it.name.startsWith("count") }
        val matches = queries.flatMap { q -> titles.flatMap { t -> listOf("", "Album • The Weeknd • 2020", "A Day to Remember, Toto").map { x -> listOf(q, t, x, SearchRank.match(q, t, x)) } } }
        val scores = List(300) {
            val (q, i, at) = Triple(pick(queries), rnd.nextInt(pool.size), rnd.nextInt(6))
            val t = rnd.nextInt(tastes.size)
            listOf(q, i, at, t, SearchRank.score(q, pool[i], at, tastes[t].let { (a, s) -> SearchRank.Taste(a, s) }))
        }
        val recents = listOf("halo beyonce", "a day in the life", "HALO", "africa toto", "Halo Beyoncé")
        val typed = listOf("h", "ha", "hal", "halo", "a", "ad", "adt", "wee", "we", "the", "bea", "kl", "", " ")
        val predictions = tastes.indices.flatMap { t ->
            val taste = tastes[t].let { (a, s) -> SearchRank.Taste(a, s) }
            typed.flatMap { q -> listOf(2, 3).map { n -> listOf(q, t, n, SearchRank.predict(q, taste, recents, n)) } }
        }
        write(File(dir, "search_rank.json"), obj(
            "year" to year,
            "norm" to texts.map { listOf(it, SearchRank.norm(it)) },
            "count" to counts.map { listOf(it, count.invoke(SearchRank, it)) },
            "match" to matches, "items" to items(pool),
            "tastes" to tastes.map { (a, s) -> obj("artists" to a.map { listOf(it.id, it.name, it.familiarity) }, "songs" to s) },
            "score" to scores, "recents" to recents, "predict" to predictions, "rank" to ranks,
        ), Json)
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
        // Their pages: a music video on the album keeps its place (its own playlist isn't recorded).
        if (has("album")) out("album", page(browsing("MPREpage" to body("album")).ytm.album("MPREpage")))
        if (has("artist")) out("artist", page(browsing("UCpage" to body("artist")).ytm.artist("UCpage")))
        if (has("playlist")) out("playlist", page(browsing("VLPLpage" to body("playlist")).ytm.playlist("PLpage")))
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
