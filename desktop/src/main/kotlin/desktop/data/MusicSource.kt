package desktop.data

import androidx.compose.runtime.Immutable
import com.prism.music.data.PrismLibrary
import com.prism.music.data.MoodsCache
import com.prism.music.data.innertube.ChartsPage
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.ArtistPage
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What [LibraryData] is read in, each by a request of its own. */
enum class LibraryPart { PLAYLISTS, ALBUMS, ARTISTS, LIKES }

@Immutable
data class LibraryData(
    val playlists: List<PlaylistItem> = emptyList(),
    val albums: List<AlbumItem> = emptyList(),
    val artists: List<ArtistItem> = emptyList(),
    val likedSongs: List<Song> = emptyList(),
    /** False when one of the lists couldn't be read and nothing was known of it: never kept as the account's library. */
    val whole: Boolean = true,
    /** The parts that couldn't be read just now: empty here, which doesn't mean the account has none. */
    val failed: Set<LibraryPart> = emptySet(),
) {
    val isEmpty: Boolean
        get() = playlists.isEmpty() && albums.isEmpty() && artists.isEmpty() && likedSongs.isEmpty()

    /**
     * The account's library with Prism's own playlists and saved albums ([own], OwnLibrary.kept) after it. One the
     * account has too shows once, as the account's: a saved one by its id, and one of Prism's own by its name and its
     * number of songs (its copy made by "Keep Prism's playlists in your YouTube account", here or on the phone). When
     * the account's line doesn't say how many, or says another number, both show: twice is better than not at all.
     */
    fun withOwn(own: LibraryData): LibraryData {
        if (own.playlists.isEmpty() && own.albums.isEmpty()) return this
        // A title and each number in the line under it ("You · 12 songs").
        val named = playlists.flatMapTo(HashSet()) { p -> NUMBER.findAll(p.subtitle).map { p.title.trim() to it.value } }
        fun copied(p: PlaylistItem) = NUMBER.findAll(p.subtitle).any { (p.title.trim() to it.value) in named }
        val ids = playlists.mapTo(HashSet()) { it.id.removePrefix("VL") }
        val albumIds = albums.mapTo(HashSet()) { it.id }
        return copy(
            playlists = playlists + own.playlists.filterNot { if (PrismLibrary.isPrismList(it.id)) copied(it) else it.id.removePrefix("VL") in ids },
            albums = albums + own.albums.filterNot { it.id in albumIds },
        )
    }

    private companion object { val NUMBER = Regex("\\d+") }
}

/**
 * Abstraction over YouTube Music browsing so desktop screens can be tested against fake data
 * without hitting the network.
 */
interface MusicSource {
    suspend fun home(forceRefresh: Boolean = false): List<Shelf>
    suspend fun explore(): List<Shelf>
    suspend fun moodsAndGenres(): List<Shelf>
    suspend fun charts(country: String? = null): ChartsPage
    suspend fun browseMood(browseId: String, params: String? = null): List<Shelf>
    suspend fun album(id: String): CollectionPage
    suspend fun artist(id: String): ArtistPage
    suspend fun playlist(id: String): CollectionPage
    suspend fun library(): LibraryData
}

/** No-op source used as a default in shell tests that don't exercise browse pages. */
object EmptyMusicSource : MusicSource {
    override suspend fun home(forceRefresh: Boolean): List<Shelf> = emptyList()
    override suspend fun explore(): List<Shelf> = emptyList()
    override suspend fun moodsAndGenres(): List<Shelf> = emptyList()
    override suspend fun charts(country: String?): ChartsPage = ChartsPage(null, emptyList(), emptyList())
    override suspend fun browseMood(browseId: String, params: String?): List<Shelf> = emptyList()
    override suspend fun album(id: String): CollectionPage = CollectionPage(
        id = id, kind = CollectionKind.ALBUM, title = "", subtitle = "", thumbnail = null, songs = emptyList(),
    )
    override suspend fun artist(id: String): ArtistPage = ArtistPage(
        id = id, name = "", thumbnail = null, description = null, subscribers = null,
        shelves = emptyList(), radioPlaylistId = null, shufflePlaylistId = null,
    )
    override suspend fun playlist(id: String): CollectionPage = CollectionPage(
        id = id, kind = CollectionKind.PLAYLIST, title = "", subtitle = "", thumbnail = null, songs = emptyList(),
    )
    override suspend fun library(): LibraryData = LibraryData()
}

/** Small coroutine-safe in-memory session cache used for the Home feed. */
internal class SessionCache<T>(private val shouldCache: (T) -> Boolean = { true }) {
    private val lock = Mutex()
    @Volatile
    private var cached: T? = null

    suspend fun getOrLoad(forceRefresh: Boolean = false, loader: suspend () -> T): T = lock.withLock {
        if (!forceRefresh) {
            cached?.let { return@withLock it }
        }
        val value = loader()
        if (shouldCache(value)) {
            cached = value
        }
        value
    }

    fun clear() {
        cached = null
    }
}

/**
 * Live [MusicSource] backed by Prism's shared [YouTubeMusic] InnerTube client.
 * Caches the Home feed in memory for the current session.
 */
class YouTubeMusicSource(
    private val ytm: YouTubeMusic,
    moodsCache: MoodsCache? = null,
) : MusicSource {
    private val homeCache = SessionCache<List<Shelf>> { it.isNotEmpty() }

    init {
        if (moodsCache != null) {
            ytm.moodsCache = moodsCache
        }
    }

    fun clearHomeCache() {
        homeCache.clear()
    }

    override suspend fun home(forceRefresh: Boolean): List<Shelf> = homeCache.getOrLoad(forceRefresh) {
        ytm.fullHome(pages = 2).filter { it.items.isNotEmpty() }
    }

    override suspend fun explore(): List<Shelf> = ytm.explore()

    override suspend fun moodsAndGenres(): List<Shelf> = ytm.moodsAndGenres()

    override suspend fun charts(country: String?): ChartsPage = ytm.charts(country)

    override suspend fun browseMood(browseId: String, params: String?): List<Shelf> =
        ytm.browseShelves(browseId, params).filter { it.items.isNotEmpty() }

    override suspend fun album(id: String): CollectionPage = ytm.album(id)

    override suspend fun artist(id: String): ArtistPage = ytm.artist(id)

    override suspend fun playlist(id: String): CollectionPage {
        val cleanId = id.removePrefix("VL")
        val direct = runCatching { ytm.playlist(cleanId) }
        val page = direct.getOrNull()
        if (page != null && (page.songs.isNotEmpty() || !cleanId.startsWith("RD"))) {
            return loadPlaylistContinuations(page)
        }
        if (cleanId.startsWith("RD")) {
            val next = runCatching { ytm.next(videoId = null, playlistId = cleanId) }.getOrNull()
            if (next != null && next.songs.isNotEmpty()) {
                return CollectionPage(
                    id = cleanId,
                    kind = CollectionKind.PLAYLIST,
                    title = page?.title?.takeIf { it.isNotBlank() && it != "Playlist" } ?: "Mix",
                    subtitle = page?.subtitle.orEmpty(),
                    thumbnail = page?.thumbnail ?: next.songs.firstOrNull()?.thumbnail,
                    songs = next.songs,
                    playlistId = cleanId,
                )
            }
        }
        return direct.getOrThrow()
    }

    /**
     * I408 (Reddit 1yomn67): InnerTube returns playlists in ~100-song pages. Follow continuation tokens so long
     * playlists load all their songs (and slot ids for owned-playlist edits), stopping on repeated tokens, repeated
     * empty/duplicate pages, or the safety caps.
     */
    private suspend fun loadPlaylistContinuations(first: CollectionPage): CollectionPage {
        var token = first.continuation ?: return first
        val songs = first.songs.distinctBy { it.id }.toMutableList()
        val seenIds = songs.mapTo(HashSet()) { it.id }
        val setVideoIds = first.setVideoIds.toMutableMap()
        val seenTokens = HashSet<String>()
        var emptyPages = 0
        var pagesLoaded = 0

        while (
            seenTokens.add(token) &&
            songs.size < MAX_PLAYLIST_SONGS &&
            pagesLoaded < MAX_PLAYLIST_PAGES
        ) {
            var chunk: YouTubeMusic.PlaylistChunk? = null
            for (attempt in 0 until 2) {
                try {
                    chunk = ytm.playlistPage(token)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (attempt == 0) delay(CONTINUATION_RETRY_DELAY_MS)
                }
            }
            if (chunk == null) break
            pagesLoaded++

            val fresh = chunk.songs.filter { seenIds.add(it.id) }
            if (fresh.isEmpty()) {
                if (chunk.next == null || ++emptyPages >= MAX_EMPTY_CONTINUATION_PAGES) break
            } else {
                emptyPages = 0
                val remaining = MAX_PLAYLIST_SONGS - songs.size
                songs += if (fresh.size <= remaining) fresh else fresh.take(remaining)
            }
            if (chunk.setVideoIds.isNotEmpty()) {
                chunk.setVideoIds.forEach { (vid, slot) -> setVideoIds.putIfAbsent(vid, slot) }
            }
            token = chunk.next ?: break
        }

        return first.copy(
            songs = songs,
            continuation = null,
            setVideoIds = setVideoIds,
        )
    }

    private companion object {
        const val MAX_PLAYLIST_SONGS = 5_000
        const val MAX_PLAYLIST_PAGES = 100
        const val MAX_EMPTY_CONTINUATION_PAGES = 3
        const val CONTINUATION_RETRY_DELAY_MS = 400L
    }

    /** The lists of [account] as last read, for the one that fails next time: a failed list looked like an empty one. */
    private class LastRead(val account: String?) {
        @Volatile var playlists: List<PlaylistItem>? = null
        @Volatile var albums: List<AlbumItem>? = null
        @Volatile var artists: List<ArtistItem>? = null
        @Volatile var liked: List<Song>? = null
    }

    @Volatile private var lastRead = LastRead(null)

    /** This list, or when it failed the [last] one, or the part of it that did come. */
    private inline fun <reified T : Any> Result<List<T>>.orLast(last: List<T>?): List<T> =
        getOrElse { e -> last ?: (e as? YouTubeMusic.LibraryCutShort)?.read.orEmpty().filterIsInstance<T>() }

    override suspend fun library(): LibraryData = coroutineScope {
        // An account without an id can't be told from the next one: nothing of it is remembered.
        val account = ytm.accountDataSyncId?.takeIf { it.isNotBlank() }
        val last = lastRead.takeIf { account != null && it.account == account } ?: LastRead(account).also { lastRead = it }
        val playlistsJob = async {
            runCatching { ytm.libraryPlaylists().filterIsInstance<PlaylistItem>() }
        }
        val albumsJob = async {
            runCatching { ytm.libraryAlbums().filterIsInstance<AlbumItem>() }
        }
        val artistsJob = async {
            runCatching { ytm.libraryArtists().filterIsInstance<ArtistItem>() }
        }
        val likedJob = async {
            runCatching { ytm.likedSongs(limit = 500).songs }
        }

        val playlistsRes = playlistsJob.await()
        val albumsRes = albumsJob.await()
        val artistsRes = artistsJob.await()
        val likedRes = likedJob.await()

        val allFailed = listOf(playlistsRes, albumsRes, artistsRes, likedRes).all { it.isFailure }
        if (allFailed) {
            throw playlistsRes.exceptionOrNull()
                ?: albumsRes.exceptionOrNull()
                ?: artistsRes.exceptionOrNull()
                ?: likedRes.exceptionOrNull()
                ?: IllegalStateException("Could not load library")
        }

        playlistsRes.onSuccess { last.playlists = it }
        albumsRes.onSuccess { last.albums = it }
        artistsRes.onSuccess { last.artists = it }
        likedRes.onSuccess { last.liked = it }
        LibraryData(
            playlists = playlistsRes.orLast(last.playlists),
            albums = albumsRes.orLast(last.albums),
            artists = artistsRes.orLast(last.artists),
            likedSongs = likedRes.orLast(last.liked),
            whole = last.playlists != null && last.albums != null && last.artists != null,
            failed = setOfNotNull(
                LibraryPart.PLAYLISTS.takeIf { playlistsRes.isFailure && last.playlists == null },
                LibraryPart.ALBUMS.takeIf { albumsRes.isFailure && last.albums == null },
                LibraryPart.ARTISTS.takeIf { artistsRes.isFailure && last.artists == null },
                LibraryPart.LIKES.takeIf { likedRes.isFailure && last.liked == null },
            ),
        )
    }
}
