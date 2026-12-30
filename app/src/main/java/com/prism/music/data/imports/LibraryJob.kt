package com.prism.music.data.imports

import com.prism.music.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.io.File

/**
 * A playlist being brought over: its songs by key, and the Prism playlist made for it once its songs were matched.
 * [uri]: Spotify's id for it when the download had one; a newer download finds it by that, else by its name.
 */
@Serializable
data class PlaylistJob(val name: String, val keys: List<String>, val prismId: String? = null, val added: Set<String> = emptySet(), val uri: String? = null) {
    /** [p] is this playlist in a newer download. */
    fun isSame(p: LibraryPlaylist): Boolean = if (uri != null && p.uri != null) uri == p.uri else name == p.name
}

/**
 * The library a data download brought (1.8.1), and how far bringing it got: songs are liked and put in playlists as
 * they're matched (a song picked later in "Needs a look" goes in then), albums saved and artists starred once found.
 * Kept in files/imports/library.json, so it carries on after a restart and is in backups with the history.
 */
@Serializable
data class LibraryJob(
    val liked: List<LibraryTrack> = emptyList(),
    val likedDone: Set<String> = emptySet(),
    val playlists: List<PlaylistJob> = emptyList(),
    val albums: List<LibraryAlbum> = emptyList(),
    val albumsDone: Set<String> = emptySet(),
    val artists: List<String> = emptyList(),
    val artistsDone: Set<String> = emptySet(),
) {
    /** Every song it waits on. */
    val keys: Set<String> get() = (liked.map { it.key } + playlists.flatMap { it.keys }).toSet()

    /**
     * The same job with [lib] added (a newer download, or more of the same: nothing twice). A playlist brought before
     * (by its Spotify id, else its name) gets the download's new songs added to the same Prism playlist; songs gone from
     * it on Spotify stay in Prism's.
     */
    fun plus(lib: ParsedLibrary, chosen: LibraryChoice): LibraryJob = copy(
        liked = if (chosen.liked) (liked + lib.liked).distinctBy { it.key } else liked,
        playlists = if (chosen.playlists) mergePlaylists(lib.playlists) else playlists,
        albums = if (chosen.albums) (albums + lib.albums).distinctBy { albumKey(it) } else albums,
        artists = if (chosen.artists) (artists + lib.artists).distinctBy { ImportKeys.norm(it) } else artists,
    )

    private fun mergePlaylists(incoming: List<LibraryPlaylist>): List<PlaylistJob> {
        val out = playlists.toMutableList()
        // Each earlier playlist is one of the download's at most (Spotify lets two have one name).
        val taken = BooleanArray(playlists.size)
        for (p in incoming) {
            val keys = p.tracks.map { it.key }.distinct()
            val i = playlists.indices.firstOrNull { !taken[it] && out[it].isSame(p) }
            if (i == null) { out += PlaylistJob(p.name, keys, uri = p.uri); continue }
            taken[i] = true
            val old = out[i]
            val have = old.keys.toHashSet()
            out[i] = old.copy(name = p.name, keys = old.keys + keys.filter { have.add(it) }, uri = old.uri ?: p.uri)
        }
        return out
    }

    /** What [lib] would add to this job: new likes, new playlists, new songs of earlier ones, new albums and artists. */
    fun news(lib: ParsedLibrary): LibraryNews {
        val likedKeys = liked.map { it.key }.toHashSet() + likedDone
        val taken = BooleanArray(playlists.size)
        var newLists = 0
        var songs = 0
        var growing = 0
        for (p in lib.playlists) {
            val i = playlists.indices.firstOrNull { !taken[it] && playlists[it].isSame(p) }
            if (i == null) { newLists++; continue }
            taken[i] = true
            val have = playlists[i].keys.toHashSet() + playlists[i].added
            val more = p.tracks.map { it.key }.distinct().count { it !in have }
            if (more > 0) { songs += more; growing++ }
        }
        val albumKeys = albums.map { albumKey(it) }.toHashSet() + albumsDone
        val artistKeys = artists.map { ImportKeys.norm(it) }.toHashSet() + artistsDone
        return LibraryNews(
            liked = lib.liked.count { it.key !in likedKeys }, playlists = newLists, playlistSongs = songs, playlistsGrowing = growing,
            albums = lib.albums.count { albumKey(it) !in albumKeys }, artists = lib.artists.count { ImportKeys.norm(it) !in artistKeys },
        )
    }

    /**
     * What's kept when the history it came with is removed: what was already done (liked, added, saved, starred) and
     * which Prism playlist each one made, so bringing a download again later tops those up instead of making them
     * twice or liking again what the listener has since unliked. It waits on no song any more.
     */
    fun remembered(): LibraryJob = LibraryJob(
        likedDone = likedDone,
        playlists = playlists.filter { it.prismId != null }.map { it.copy(keys = emptyList()) },
        albumsDone = albumsDone, artistsDone = artistsDone,
    )

    /**
     * Drops any remembered playlist matching [incoming] whose Prism playlist no longer exists ([playlistExists] is
     * false), so explicitly re-importing that playlist from its link recreates it (I438, #865).
     */
    fun forgetDeleted(incoming: LibraryPlaylist, playlistExists: (String) -> Boolean): LibraryJob =
        copy(playlists = playlists.filterNot { it.isSame(incoming) && it.prismId != null && !playlistExists(it.prismId) })

    /** What the listener chose to bring from a download's library. */
    data class LibraryChoice(
        val liked: Boolean = true, val playlists: Boolean = true, val albums: Boolean = true, val artists: Boolean = true,
        /** #541 (1.8.8.5): the download's playlists left unticked, by their place in it (two can share a name). */
        val skipPlaylists: Set<Int> = emptySet(),
    ) {
        /** [lib] without the playlists left unticked: what is brought. */
        fun applyTo(lib: ParsedLibrary): ParsedLibrary =
            if (skipPlaylists.isEmpty()) lib else lib.copy(playlists = lib.playlists.filterIndexed { i, _ -> i !in skipPlaylists })
    }

    /** Where bringing the library happens (Prism's library, YouTube's search), apart so it can be tried without them. */
    interface Hands {
        /** The songs matched so far, of [keys] (a key's song, or none: not matched, or passed over). */
        suspend fun matched(keys: Collection<String>): Map<String, Song>
        /** Keys not looked up yet. */
        suspend fun pending(keys: Collection<String>): Set<String>
        suspend fun like(songs: List<Song>)
        fun createPlaylist(name: String, songs: List<Song>): String
        fun addToPlaylist(id: String, songs: List<Song>)
        fun playlistExists(id: String): Boolean
        /** Finds and saves an album; false when it wasn't found (it's not asked again). */
        suspend fun saveAlbum(album: LibraryAlbum): Boolean
        suspend fun starArtist(name: String): Boolean
    }

    /**
     * This job once [p] (as a run read it) has its Prism playlist [id] with [added] in it. The job may have changed since
     * that run read it: only what the run did goes in, never the run's older songs or name.
     */
    private fun brought(p: PlaylistJob, id: String, added: Set<String>): LibraryJob {
        val same = playlists.indices.filter { i ->
            val o = playlists[i]
            if (p.prismId != null) o.prismId == p.prismId else o.prismId == null && (if (o.uri != null && p.uri != null) o.uri == p.uri else o.name == p.name)
        }
        // Two of a download can share a name: the one with these songs first.
        val at = same.firstOrNull { playlists[it].keys == p.keys } ?: same.firstOrNull { playlists[it].keys.containsAll(p.keys) } ?: same.firstOrNull()
        if (at != null) return copy(playlists = playlists.mapIndexed { i, o -> if (i == at) o.copy(prismId = id, added = o.added + added) else o })
        // Made earlier and forgotten since: stays forgotten. Made just now, its history removed meanwhile: remembered, as [remembered] would.
        return if (p.prismId != null) this else copy(playlists = playlists + p.copy(keys = emptyList(), prismId = id, added = added))
    }

    /**
     * Does what can be done now; returns the job as it stands after. [record] gets each thing done as soon as it is (the
     * likes, each playlist, each album and artist), to put in the newest saved job ([LibraryJobFile.update]): a run cut
     * short, or a job that changed meanwhile, never loses one or does it twice.
     */
    suspend fun apply(hands: Hands, record: ((LibraryJob) -> LibraryJob) -> Unit = {}): LibraryJob {
        var job = this
        fun done(step: (LibraryJob) -> LibraryJob) { job = step(job); record(step) }
        val all = keys
        val matched = hands.matched(all)
        val pending = hands.pending(all - matched.keys)
        // Liked Songs, in the download's order; one found later (or picked in "Needs a look") is liked then.
        val toLike = liked.filter { it.key !in likedDone && it.key in matched }
        if (toLike.isNotEmpty()) hands.like(toLike.mapNotNull { matched[it.key] })
        if (toLike.isNotEmpty()) done { j -> j.copy(likedDone = j.likedDone + toLike.map { it.key }) }
        // Playlists: made once every song has been looked up, with the ones found; later finds are added after.
        for (p in playlists) {
            if (p.prismId == null) {
                if (p.keys.any { it in pending }) continue
                val found = p.keys.filter { it in matched }
                val id = hands.createPlaylist(p.name, found.mapNotNull { matched[it] }.distinctBy { it.id })
                done { it.brought(p, id, found.toSet()) }
            } else {
                // The listener deleted it: left alone.
                val gone = !hands.playlistExists(p.prismId)
                val more = p.keys.filter { it !in p.added && (gone || it in matched) }
                if (more.isEmpty()) continue
                if (!gone) hands.addToPlaylist(p.prismId, more.mapNotNull { matched[it] })
                done { it.brought(p, p.prismId, more.toSet()) }
            }
        }
        val albumsLeft = job.albums.filter { albumKey(it) !in job.albumsDone }
        for (a in albumsLeft) {
            runCatching { hands.saveAlbum(a) }.onFailure { if (it is CancellationException) throw it }
                .onSuccess { done { j -> j.copy(albumsDone = j.albumsDone + albumKey(a)) } }
        }
        val artistsLeft = job.artists.filter { ImportKeys.norm(it) !in job.artistsDone }
        for (a in artistsLeft) {
            runCatching { hands.starArtist(a) }.onFailure { if (it is CancellationException) throw it }
                .onSuccess { done { j -> j.copy(artistsDone = j.artistsDone + ImportKeys.norm(a)) } }
        }
        return job
    }

    companion object {
        fun albumKey(a: LibraryAlbum) = ImportKeys.norm(a.title) + "|" + ImportKeys.norm(a.artist)

        fun load(file: File): LibraryJob =
            runCatching { ImportFiles.json.decodeFromString(serializer(), file.readText()) }.getOrNull() ?: LibraryJob()

        fun save(file: File, job: LibraryJob) {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(ImportFiles.json.encodeToString(serializer(), job))
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
    }
}

/**
 * The job's file, one load or save at a time: each change is made to the newest job and saved before the next, so a
 * download being lined up and a running match never write over each other. Nothing here suspends, so a cancelled run
 * still records what it just did.
 */
class LibraryJobFile(private val file: File) {
    @Synchronized fun load(): LibraryJob = LibraryJob.load(file)

    @Synchronized fun update(change: (LibraryJob) -> LibraryJob) {
        val before = LibraryJob.load(file)
        val after = change(before)
        if (after == before) return
        if (after == LibraryJob()) file.delete() else LibraryJob.save(file, after)
    }
}
