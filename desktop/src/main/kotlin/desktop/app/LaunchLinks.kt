package desktop.app

import com.prism.music.data.model.NextResult
import com.prism.music.data.model.Song
import desktop.ui.state.Route
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import java.net.URI
import java.net.URLDecoder
import java.nio.file.Path

/**
 * Parsed launch targets for B49 (Links and files): YouTube / YouTube Music links, `prism://` deep links,
 * and local audio files passed via CLI args, single-instance handoff, paste-into-search, or drag-and-drop.
 */
sealed interface LaunchTarget {
    /** [listId]: the link's own list, played from this song (the phone's I326). */
    data class Song(val videoId: String, val listId: String? = null) : LaunchTarget
    /** A `watch_videos?video_ids=…` link. */
    data class Videos(val videoIds: List<String>) : LaunchTarget
    data class Playlist(val listId: String, val autoPlay: Boolean = false) : LaunchTarget
    data class Album(val browseId: String) : LaunchTarget
    data class Podcast(val browseId: String) : LaunchTarget
    data class Artist(val channelId: String) : LaunchTarget
    data class PrismRoute(
        val route: Route?,
        val openPlayer: Boolean = false,
        val replayLink: String? = null,
    ) : LaunchTarget
    data class Files(val paths: List<Path>) : LaunchTarget
    /** A party by link (1.9.1), in [text]; read by the party's clock (desktop.connect.DesktopTogether.open). */
    data class Party(val text: String) : LaunchTarget
}

/** Supported music file extensions registered by the Windows installer and accepted by drag-and-drop / CLI. */
val SUPPORTED_AUDIO_EXTENSIONS: Set<String> = setOf(
    "mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "wma", "webm",
)

/**
 * Links and files on their way to the window: each is handled once (a window opened again from the tray doesn't get
 * them again), and kept until there is a window to take it.
 */
class LaunchInbox {
    private val channel = Channel<List<String>>(16)
    val args: Flow<List<String>> = channel.receiveAsFlow()
    fun offer(args: List<String>) { channel.trySend(args) }
}

object LaunchLinks {
    /**
     * Parses a single pasted or dropped link (`music.youtube.com`, `youtube.com`, `youtu.be`, or `prism://`).
     * Returns null for plain search queries or unsupported URLs.
     */
    fun parseLink(raw: String?): LaunchTarget? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        com.prism.music.playback.together.PartyLink.findIn(trimmed, System.currentTimeMillis())?.let { return LaunchTarget.Party(trimmed) }
        val url = extractUrl(trimmed) ?: return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        return when (scheme) {
            "prism" -> parsePrismUri(uri, url)
            "http", "https" -> parseYouTubeUri(uri)
            else -> null
        }
    }

    /**
     * Parses command-line arguments (or single-instance handoff arguments) into [LaunchTarget]s.
     * Local audio files are grouped into a single [LaunchTarget.Files] entry.
     */
    fun parseArgs(args: List<String>): List<LaunchTarget> {
        val targets = mutableListOf<LaunchTarget>()
        val files = mutableListOf<Path>()
        for (raw in args) {
            val arg = raw.trim().trim('"')
            if (arg.isEmpty()) continue
            val link = parseLink(arg)
            if (link != null) {
                targets += link
                continue
            }
            if (arg.startsWith("-")) continue
            val path = parseAudioPath(arg)
            if (path != null) {
                files.add(path)
            }
        }
        if (files.isNotEmpty()) {
            targets += LaunchTarget.Files(files)
        }
        return targets
    }

    /** Returns a [Path] if [arg] is a `file://` URI or local path with a supported audio extension. */
    fun parseAudioPath(arg: String): Path? {
        val candidate = if (arg.startsWith("file:", ignoreCase = true)) {
            runCatching { Path.of(URI(arg)) }.getOrNull() ?: return null
        } else {
            runCatching { Path.of(arg) }.getOrNull() ?: return null
        }
        val name = candidate.fileName?.toString() ?: return null
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext in SUPPORTED_AUDIO_EXTENSIONS) candidate else null
    }

    /** Filters a list of arbitrary paths (e.g. from drag-and-drop) to supported audio files. */
    fun filterAudioPaths(paths: List<Path>): List<Path> =
        paths.filter { p ->
            val ext = p.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
            ext in SUPPORTED_AUDIO_EXTENSIONS
        }

    private fun extractUrl(text: String): String? {
        if (text.startsWith("prism://", ignoreCase = true)) return text.substringBefore(' ')
        val m = Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(text) ?: return null
        return m.value.trimEnd('.', ',', ')', '"', '\'')
    }

    private fun queryMap(uri: URI): Map<String, String> =
        uri.rawQuery.orEmpty().split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            val key = if (eq >= 0) part.substring(0, eq) else part
            if (key.isBlank()) null
            else key to runCatching { URLDecoder.decode(if (eq >= 0) part.substring(eq + 1) else "", "UTF-8") }.getOrDefault("")
        }.toMap()

    private fun pathSegments(uri: URI): List<String> =
        uri.path.orEmpty().split('/').filter { it.isNotBlank() }

    private fun parseYouTubeUri(uri: URI): LaunchTarget? {
        val host = uri.host?.lowercase() ?: return null
        val isYtm = host == "music.youtube.com"
        val isYt = host == "youtube.com" || host == "www.youtube.com" || host == "m.youtube.com"
        val isShort = host == "youtu.be"
        if (!isYtm && !isYt && !isShort) return null

        val path = pathSegments(uri)
        val q = queryMap(uri)
        val v = q["v"]?.takeIf { it.isNotBlank() }
        val list = q["list"]?.takeIf { it.isNotBlank() }

        val ids = com.prism.music.data.ShareLinks.watchVideoIds(path, q["video_ids"])
        return when {
            isShort -> path.firstOrNull()?.takeIf { it.isNotBlank() }?.let { LaunchTarget.Song(it) }
            ids.isNotEmpty() -> LaunchTarget.Videos(ids)
            v != null -> LaunchTarget.Song(v, list?.takeUnless { com.prism.music.data.ShareLinks.isSingleSongRadio(v, it) })
            path.firstOrNull() == "shorts" && path.size > 1 -> LaunchTarget.Song(path[1])
            list != null -> LaunchTarget.Playlist(list)
            path.firstOrNull() in setOf("live", "embed") && path.size > 1 && path[1] !in setOf("videoseries", "live_stream") -> LaunchTarget.Song(path[1])
            path.firstOrNull() == "browse" && path.size > 1 -> {
                val id = path[1]
                when {
                    id.startsWith("MPRE") -> LaunchTarget.Album(id)
                    id.startsWith("MPSP") -> LaunchTarget.Podcast(id)
                    id.startsWith("VL") -> LaunchTarget.Playlist(id.removePrefix("VL"))
                    else -> null
                }
            }
            path.firstOrNull() == "channel" && path.size > 1 -> LaunchTarget.Artist(path[1])
            else -> null
        }
    }

    private fun parsePrismUri(uri: URI, raw: String): LaunchTarget? {
        val host = uri.host?.lowercase().orEmpty()
        val path = pathSegments(uri)
        val q = queryMap(uri)
        return when (host) {
            "watch" -> q["v"]?.takeIf { it.isNotBlank() }?.let { LaunchTarget.Song(it) }
            "play" -> q["list"]?.takeIf { it.isNotBlank() }?.let { LaunchTarget.Playlist(it, autoPlay = true) }
                ?: q["v"]?.takeIf { it.isNotBlank() }?.let { LaunchTarget.Song(it) }
            "player" -> LaunchTarget.PrismRoute(route = null, openPlayer = true)
            "search" -> LaunchTarget.PrismRoute(Route.Search(q["q"].orEmpty()))
            "liked" -> LaunchTarget.PrismRoute(Route.PlaylistPage("LM"))
            "replay", "rewind", "recap" -> LaunchTarget.PrismRoute(Route.Replay, replayLink = raw)
            "releases", "home" -> LaunchTarget.PrismRoute(Route.Home)
            "explore" -> LaunchTarget.PrismRoute(Route.Explore)
            "library" -> LaunchTarget.PrismRoute(Route.Library)
            "podcasts" -> LaunchTarget.PrismRoute(Route.Podcasts)
            "looks" -> LaunchTarget.PrismRoute(Route.Settings("looks"))
            "bring", "connect", "spotify", "lastfm" -> LaunchTarget.PrismRoute(Route.Settings("accounts_sharing"))
            "settings" -> LaunchTarget.PrismRoute(Route.Settings(path.firstOrNull()))
            "mix" -> path.firstOrNull()?.let { LaunchTarget.PrismRoute(Route.Mix(it)) }
            "blends" -> LaunchTarget.PrismRoute(Route.Blend)
            "blend" -> path.firstOrNull()?.let { LaunchTarget.PrismRoute(Route.BlendDetail(it)) } ?: LaunchTarget.PrismRoute(Route.Blend)
            else -> null
        }
    }
}

/** The songs a watch link with a list brings, where to start, and how to get the rest. */
internal class WatchList(val songs: List<Song>, val start: Int, val rest: suspend () -> List<Song>)

/**
 * The list of a `watch?v=…&list=…` link, from its song (the phone's `loadWatchQueue`); null when YouTube gives none.
 * A list that doesn't have the song in its first page plays after it.
 */
internal suspend fun loadWatchList(
    videoId: String,
    listId: String,
    next: suspend (videoId: String?, listId: String?, continuation: String?) -> NextResult,
): WatchList? {
    val clean = listId.removePrefix("VL")
    val first = runCatching { next(videoId, clean, null) }.getOrNull()?.takeIf { it.songs.isNotEmpty() } ?: return null
    val found = first.songs.indexOfFirst { it.id == videoId || first.counterparts[it.id] == videoId }
    val mix = com.prism.music.data.PrismLibrary.isMix(clean)
    var songs = first.songs
    if (found < 0 && !mix) {
        val linked = runCatching { next(videoId, null, null).songs.firstOrNull { it.id == videoId } }.getOrNull()
        songs = listOf(linked ?: Song(id = videoId, title = videoId)) + songs
    }
    val rest: suspend () -> List<Song> = {
        val more = ArrayList<Song>()
        var token = first.continuation.takeUnless { mix || first.isInfinite }
        val seen = HashSet<String>()
        while (token != null && first.songs.size + more.size < 1000 && seen.add(token)) {
            val page = runCatching { next(null, null, token) }.getOrNull() ?: break
            more += page.songs.filter { it.id != videoId || found >= 0 }
            token = page.continuation
        }
        more
    }
    return WatchList(songs, found.coerceAtLeast(0), rest)
}
