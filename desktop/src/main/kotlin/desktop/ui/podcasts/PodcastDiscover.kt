package desktop.ui.podcasts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.prism.music.R
import com.prism.music.data.model.MoodItem
import com.prism.music.data.model.Song
import com.prism.music.data.podcast.DirectoryGenre
import com.prism.music.data.podcast.DirectoryShow
import com.prism.music.data.podcast.PodcastDirectory
import com.prism.music.tr
import desktop.podcasts.DesktopPodcasts
import desktop.ui.components.MoodTile
import desktop.ui.components.ScreenEmptyState
import desktop.ui.components.ScreenLoadingState
import desktop.ui.screens.SongShelf
import desktop.ui.state.Route
import desktop.ui.theme.PrismDesktopTheme

// New episodes and shows to find, as the fork's phone app has them (ui/screens/PodcastDiscover.kt there).

/** Whose directory the shows under a heading come from. A name, so the same in every language. */
internal const val PODCAST_DIRECTORY = "Apple Podcasts"

/** The listener's shows' new episodes, asked for when the page opens. [account]: whose is on, null when signed out. */
@Composable
internal fun rememberNewEpisodes(podcasts: DesktopPodcasts, account: String?, playing: String?): List<Song> {
    LaunchedEffect(podcasts, account) { podcasts.refreshNewEpisodes(account, playing) }
    val episodes by podcasts.newEpisodes.collectAsState(emptyList())
    return episodes
}

/** New episodes on Home (added from Customize Home); its title opens Podcasts. With none, no section. */
@Composable
internal fun NewEpisodesSection(
    title: String, podcasts: DesktopPodcasts, account: String?, playing: String?, onPlayEpisode: (Song) -> Unit, onNavigate: (Route) -> Unit,
) {
    val episodes = rememberNewEpisodes(podcasts, account, playing).take(20)
    SongShelf(title, null, episodes, "home_new_episodes", { list, i -> onPlayEpisode(list[i]) }, onNavigate, onOpen = { onNavigate(Route.Podcasts) })
}

/** The country whose chart and results the directory is asked for: the one picked in Settings, else the computer's. */
@Composable
internal fun directoryCountry(): String = PrismDesktopTheme.settings.contentCountry.ifBlank { java.util.Locale.getDefault().country }

/** The directory's genres for the country, with the kinds inside them. Empty until read, and if it can't be. */
@Composable
internal fun rememberDirectoryGenres(podcasts: DesktopPodcasts): List<DirectoryGenre> {
    val country = directoryCountry()
    val genres by produceState(emptyList<DirectoryGenre>(), podcasts, country) {
        value = PodcastDirectory.orNone { podcasts.directory.genres(country) }
    }
    return genres
}

/** The most followed shows of [genre], or of them all; null until the directory has answered (empty if it can't). */
@Composable
private fun rememberTopShows(podcasts: DesktopPodcasts, genre: String?): List<DirectoryShow>? {
    val country = directoryCountry()
    val shows by produceState<List<DirectoryShow>?>(null, podcasts, country, genre) {
        value = null
        value = PodcastDirectory.orNone { podcasts.directory.top(country, genre) }
    }
    return shows
}

@Composable
private fun DirectoryTitle(title: String) = Column {
    Text(PODCAST_DIRECTORY, style = MaterialTheme.typography.labelSmall, color = PrismDesktopTheme.colors.sectionEyebrow)
    SectionTitle(title)
}

/** A row of the directory's shows; one picked is added by its own feed. */
@Composable
internal fun DirectoryShows(title: String, shows: List<DirectoryShow>, tag: String, onPick: (DirectoryShow) -> Unit) {
    Column(Modifier.testTag(tag), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DirectoryTitle(title)
        ShowCardRow(shows.map { it.item() }, tagPrefix = tag) { card -> shows.firstOrNull { it.item().id == card.id }?.let(onPick) }
    }
}

/** Genres as tiles, each opening its own page. The directory gives them no color, so each keeps one of these by its id. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GenreTiles(genres: List<DirectoryGenre>, onNavigate: (Route) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        genres.forEach { g ->
            MoodTile(
                MoodItem(g.id, g.name, null, TILE_COLORS[g.id.hashCode().mod(TILE_COLORS.size)]),
                onClick = { onNavigate(Route.PodcastGenre(g.id, g.name)) },
                modifier = Modifier.testTag("podcast_genre_${g.id}"),
            )
        }
    }
}

private val TILE_COLORS = listOf(0xFF8E24AAL, 0xFF3949ABL, 0xFF00897BL, 0xFFD81B60L, 0xFF6D4C41L, 0xFF1E88E5L, 0xFFE4572EL, 0xFF43A047L)

/** Shows to find on the Podcasts page: the country's chart, then the directory's genres. Unreachable: no section at all. */
@Composable
internal fun PodcastDiscovery(podcasts: DesktopPodcasts, genres: List<DirectoryGenre>, onNavigate: (Route) -> Unit, onPick: (DirectoryShow) -> Unit) {
    val top = rememberTopShows(podcasts, null)
    if (!top.isNullOrEmpty()) DirectoryShows(tr(R.string.podcast_top_shows), top, "podcasts_top", onPick)
    if (genres.isNotEmpty()) Column(Modifier.testTag("podcasts_genres"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DirectoryTitle(tr(R.string.browse))
        GenreTiles(genres, onNavigate)
    }
}

/**
 * One genre of the directory: the kinds inside it as tiles (Leisure has Video games), each opening the same page for
 * itself, and its most followed shows. A show picked is added by its feed, as on the Podcasts page.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PodcastGenreScreen(genreId: String, initialTitle: String, podcasts: DesktopPodcasts, onNavigate: (Route) -> Unit, modifier: Modifier = Modifier, currentSongId: String? = null) {
    val spacing = PrismDesktopTheme.spacing
    val genres = rememberDirectoryGenres(podcasts)
    val genre = remember(genres, genreId) { genres.flatMap { listOf(it) + it.sub }.firstOrNull { it.id == genreId } }
    val shows = rememberTopShows(podcasts, genreId)
    var adding by remember { mutableStateOf<String?>(null) }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = spacing.xl, vertical = spacing.md).testTag("screen_podcast_genre"),
        verticalArrangement = Arrangement.spacedBy(spacing.lg),
    ) {
        Column {
            Text(PODCAST_DIRECTORY, style = MaterialTheme.typography.labelSmall, color = PrismDesktopTheme.colors.sectionEyebrow)
            Text(
                genre?.name ?: initialTitle.ifBlank { tr(R.string.podcasts) },
                style = MaterialTheme.typography.displaySmall, color = PrismDesktopTheme.colors.material.onSurface,
            )
        }
        genre?.sub?.takeIf { it.isNotEmpty() }?.let { GenreTiles(it, onNavigate) }
        when {
            shows == null -> ScreenLoadingState(label = tr(R.string.d_podcasts_loading), tag = "podcast_genre_loading", modifier = Modifier.fillMaxWidth())
            shows.isEmpty() -> ScreenEmptyState(title = tr(R.string.nothing_found), subtitle = "", tag = "podcast_genre_empty", modifier = Modifier.fillMaxWidth())
            else -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SectionTitle(tr(R.string.podcast_top_shows))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    shows.forEach { show -> ShowCard(show.item(), "podcast_genre_show_${show.id}") { adding = show.feedUrl } }
                }
            }
        }
        Spacer(Modifier.height(spacing.lg))
    }

    adding?.let { preset ->
        AddRssShowDialog(
            podcasts = podcasts, preset = preset, playing = currentSongId, onDismiss = { adding = null },
            onAdded = { show -> adding = null; onNavigate(Route.Podcast(show.id, show.title)) },
        )
    }
}
