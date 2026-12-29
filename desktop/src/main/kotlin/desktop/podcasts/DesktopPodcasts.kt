package desktop.podcasts

import android.content.FilePrefsContext
import com.prism.music.data.EpisodeProgress
import com.prism.music.data.innertube.InnerTubeException
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.model.Episode
import com.prism.music.data.model.PodcastItem
import com.prism.music.data.model.PodcastPage
import com.prism.music.data.model.Shelf
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.podcast.NewEpisodes
import com.prism.music.data.podcast.PodcastDirectory
import com.prism.music.data.podcast.RssGuard
import com.prism.music.data.podcast.RssPodcasts
import com.prism.music.data.podcast.RssShow
import desktop.player.TrackOpener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File

/** What YouTube Music has of podcasts: its Podcasts page, the account's shows and saved episodes, shows, search. */
interface PodcastSource {
    /** YouTube Music's Podcasts page (shelves of shows and episodes). */
    suspend fun home(): List<Shelf>
    /** Shows saved to the account's library (signed in). */
    suspend fun yourShows(): List<PodcastItem>
    /** The account's "Episodes for later" (signed in). */
    suspend fun saved(): List<Song>
    /** YouTube Music's "New episodes" of the shows the account follows (signed in). */
    suspend fun newEpisodes(): List<Song> = emptyList()
    suspend fun show(id: String): PodcastPage
    /** The next page of [show]'s episodes, and the token after it (null at the end). */
    suspend fun more(token: String, show: PodcastItem): Pair<List<Episode>, String?>
    suspend fun searchShows(query: String): List<PodcastItem>
    suspend fun searchEpisodes(query: String): List<Song>

    /** Nothing from YouTube (tests, or no network yet). */
    object None : PodcastSource {
        override suspend fun home() = emptyList<Shelf>()
        override suspend fun yourShows() = emptyList<PodcastItem>()
        override suspend fun saved() = emptyList<Song>()
        override suspend fun show(id: String): PodcastPage = throw java.io.IOException("no podcasts here")
        override suspend fun more(token: String, show: PodcastItem) = emptyList<Episode>() to null
        override suspend fun searchShows(query: String) = emptyList<PodcastItem>()
        override suspend fun searchEpisodes(query: String) = emptyList<Song>()
    }
}

/** Prism's own YouTube Music client's podcast calls, as the phone's Podcasts screens make them. */
class YouTubePodcasts(private val ytm: YouTubeMusic) : PodcastSource {
    override suspend fun home() = ytm.podcastsHome()
    override suspend fun yourShows() = ytm.libraryPodcasts()
    override suspend fun saved() = ytm.savedEpisodes()
    override suspend fun newEpisodes() = ytm.playlist(YouTubeMusic.NEW_EPISODES).songs.filter { it.isEpisode }
    override suspend fun show(id: String) = ytm.podcast(id)
    override suspend fun more(token: String, show: PodcastItem) = ytm.podcastEpisodes(token, show)
    override suspend fun searchShows(query: String) = ytm.search(query, SearchFilter.PODCASTS).items.filterIsInstance<PodcastItem>()
    override suspend fun searchEpisodes(query: String) = ytm.search(query, SearchFilter.EPISODES).items.filterIsInstance<SongItem>().map { it.song }
}

/** What the Podcasts page shows from YouTube: the account's shows and saved episodes (signed in), then its Podcasts page. */
data class PodcastsHome(val yourShows: List<PodcastItem>, val saved: List<Song>, val shelves: List<Shelf>)

/**
 * Podcasts on the desktop (milestone 4, B10), as on the phone: YouTube Music's shows and episodes ([source]), shows
 * added by their RSS feed (the phone's [RssPodcasts], in `library/rss-shows.json` of the data folder, as the phone keeps
 * them), how far into each episode the listener got (the phone's [EpisodeProgress], its two prefs files in `prefs/`),
 * and the speed episodes play at ([speed], for this run only, as on the phone).
 */
class DesktopPodcasts(
    dataDir: File,
    val source: PodcastSource,
    private val feedClient: OkHttpClient = desktop.net.WindowsProxy.lookingUpTheProxy(RssGuard.feedClient())
        .newBuilder().addNetworkInterceptor(com.prism.music.data.OfflineMode.Interceptor()).build(),
    private val audioClient: OkHttpClient = desktop.net.WindowsProxy.lookingUpTheProxy(RssGuard.audioClient())
        .newBuilder().addNetworkInterceptor(com.prism.music.data.OfflineMode.Interceptor()).build(),
) {
    val rss = RssPodcasts(File(dataDir, RssPodcasts.DIR), feedClient)
    val progress = EpisodeProgress(FilePrefsContext(File(dataDir, "prefs")))

<<<<<<< HEAD
    /** Shows to add, from Apple's public podcast directory (Top shows, genres, and the page's search). */
    val directory = PodcastDirectory(feedClient)

    /** The song on now, asked each time: the player is made after this (Main.kt). */
    @Volatile var playing: () -> String? = { null }
    /** An episode to hold on to though its feed dropped it: one under way, or playing. */
    private fun keep(id: String) = progress.positionOf(id) > 0 || playing() == id

    /** Adds a show by its feed, or brings one already here up to date. Throws RssException. */
    suspend fun addShow(address: String): RssShow = rss.add(address, ::keep)

    /** Not a page's: leaving the page doesn't cut a refresh short. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fresh = NewEpisodes(
        { rss }, progress.played,
        youtube = { source.newEpisodes() },
        keep = ::keep,
    )
    /** The listener's shows' new episodes, without the ones played (Podcasts', and Home's section). */
    val newEpisodes: Flow<List<Song>> = fresh.episodes

    /** Asks the feeds and, for an [account] (null when signed out), YouTube for new episodes, when it's time to. */
    fun refreshNewEpisodes(account: String?): Job = scope.launch { fresh.refresh(account) }
=======
    /** Stops any in-flight internet podcast feed or audio requests (used when Offline mode turns on). */
    fun cancelInternetCalls() = desktop.net.StreamHttp.cancelInternetCalls(feedClient, audioClient)
>>>>>>> refs/upstream/v1.9.1

    private val _speed = MutableStateFlow(1f)
    /** Episodes' speed: 1× unless picked with the speed button. */
    val speed: StateFlow<Float> = _speed.asStateFlow()

    /** The next speed the button gives (1× → 1.25× → 1.5× → 1.75× → 2× → 0.75× → 1×). */
    fun nextSpeed() { _speed.value = SPEEDS[(SPEEDS.indexOf(_speed.value) + 1).mod(SPEEDS.size)] }

    fun setSpeed(speed: Float) { _speed.value = speed.coerceIn(0.5f, 2f) }

    /** Where an episode starts: where it was left, or 0 (a song, or one heard to the end). */
    fun resumeAt(song: Song): Long = if (song.isEpisode) progress.positionOf(song.id) else 0L

    /** The player's opener with episodes of added feeds read from their own links ([RssTrackOpener]). */
    fun opener(songs: TrackOpener): TrackOpener = RssTrackOpener(songs, rss::audioUrl, audioClient)

    /**
     * The Podcasts page's YouTube part, the phone's way: where YouTube has no Podcasts page for the network's country it
     * answers "not found", and the rest still shows; anything else failing with nothing to show is thrown.
     */
    suspend fun home(signedIn: Boolean): PodcastsHome = coroutineScope {
        val shows = async { if (signedIn) runCatching { source.yourShows() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(emptyList()) else emptyList() }
        val saved = async { if (signedIn) runCatching { source.saved() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(emptyList()) else emptyList() }
        val home = async { runCatching { source.home() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it } }
        val h = home.await()
        val yours = shows.await()
        val later = saved.await()
        if (h.isFailure && yours.isEmpty() && later.isEmpty() && h.exceptionOrNull() !is InnerTubeException) throw h.exceptionOrNull()!!
        PodcastsHome(yours, later, h.getOrDefault(emptyList()))
    }

    /** Shows and episodes for [query] (Podcasts' own search); null for a part that failed. */
    suspend fun search(query: String): Pair<List<PodcastItem>?, List<Song>?> = coroutineScope {
        val shows = async { runCatching { source.searchShows(query) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull() }
        val eps = async { runCatching { source.searchEpisodes(query) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull() }
        shows.await() to eps.await()
    }

    companion object {
        /** The phone's EPISODE_SPEEDS, in the button's order. */
        val SPEEDS = listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 0.75f)

        /** "1.25×". */
        fun speedText(speed: Float) = speed.toString().removeSuffix(".0") + "×"
    }
}
