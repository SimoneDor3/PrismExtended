package com.prism.music.family

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import com.prism.family.FamilyCaller
import com.prism.family.FamilyDoor
import com.prism.music.AppContainer
import com.prism.music.PrismActivity
import com.prism.music.R
import com.prism.music.data.LibFilter
import com.prism.music.data.LibKind
import com.prism.music.data.LibEntry
import com.prism.music.data.LibrarySearch
import com.prism.music.data.PrismLibrary
import com.prism.music.data.SongVersions
import com.prism.music.data.foryou.Mix
import com.prism.music.data.local.LocalMusic
import com.prism.music.data.local.OpenedAudio
import com.prism.music.data.model.AlbumItem
import com.prism.music.data.model.ArtistItem
import com.prism.music.data.model.BrowseItem
import com.prism.music.data.model.PlaylistItem
import com.prism.music.data.model.Song
import com.prism.music.data.model.SongItem
import com.prism.music.data.model.hiRes
import com.prism.music.playback.ArtworkProvider
import com.prism.music.playback.MediaTree
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.tr
import com.prism.music.ui.components.Playable
import com.prism.music.ui.components.playPlayable
import com.prism.music.widget.Widgets
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.SoftReference

/**
 * Rows of covers, things to do and search answers, for the family door ([MusicDoor]). Everything comes from what the
 * phone holds: nothing here asks the network, and nothing typed into [find] is kept or logged. A tap goes to
 * [DoorTapReceiver] (to play) or opens the page the app's own shortcut opens.
 */
object DoorLists {
    /** The door gives up after [FamilyDoor.PATIENCE_MS]; what isn't read by now is left out. */
    private const val WAIT_MS = 350L
    /** Longer only in tests, whose first read of a cold database can take longer than a phone's. */
    internal var waitMs = WAIT_MS
    /** Longer titles are cut: the whole answer has to stay well under binder's 1 MB. */
    private const val TEXT = 200
    /** A run of changes (a sync, a download finishing) is told as one. */
    private const val SETTLE_MS = 3_000L
    private const val FIND_PER_KIND = 5
    private const val FIND_MOST = 15
    private const val RECENT_READ = 40
    /** As far back as [find] looks in the listening history. */
    private const val HISTORY_READ = 500

    private const val SONG = "song"
    private const val ALBUM = "album"
    private const val PLAYLIST = "playlist"
    private const val ARTIST = "artist"
    private const val MIX = "mix"
    private const val ACTION = "action"

    private const val ROW_CONTINUE = "continue"
    private const val ROW_RECENT = "recent"
    private const val ROW_FOR_YOU = "foryou"
    private const val ROW_PLAYLISTS = "playlists"
    private const val ROW_ALBUMS = "albums"
    private const val ROW_DOWNLOADS = "downloads"

    private const val LIKES = "action:likes"
    private const val NAME_SONG = "action:name_song"
    private const val DOWNLOADS = "action:downloads"

    /** One thing as the door shows it, before it has its tap. */
    private class Thing(
        val id: String, val kind: String, val title: String, val subtitle: String? = null, val picture: Uri? = null,
        val icon: String? = null,
    )

    // ------------------------------------------------------------ The answers

    @OptIn(ExperimentalCoroutinesApi::class)
    fun shelf(c: AppContainer): Bundle? {
        val rows: List<Triple<String, String, suspend () -> List<Thing>>> = listOf(
            Triple(ROW_CONTINUE, tr(R.string.continue_listening)) { listOfNotNull(continueSong(c)).filter { playable(c, it) }.map { songThing(c, it) } },
            Triple(ROW_RECENT, tr(R.string.recently_played)) { playableSongs(c, recent(c, RECENT_READ)).map { songThing(c, it) } },
            Triple(ROW_FOR_YOU, tr(R.string.made_for_you)) { mixes(c) },
            Triple(ROW_PLAYLISTS, tr(R.string.playlists)) { firstPlayable(c, playlists(c)) },
            Triple(ROW_ALBUMS, tr(R.string.albums)) { firstPlayable(c, albums(c)) },
            Triple(ROW_DOWNLOADS, tr(R.string.downloads)) { c.downloads.completedSongs().take(FamilyDoor.MAX_ITEMS).map { songThing(c, it) } },
        )
        // Each row on its own, so a slow one costs only itself.
        val reads: List<Deferred<List<Thing>>> = rows.map { (_, _, read) -> c.scope.async(Dispatchers.IO) { runCatching { read() }.getOrDefault(emptyList()) } }
        runBlocking { withTimeoutOrNull(waitMs) { reads.joinAll() } }
        val answer = ArrayList<Bundle>()
        rows.zip(reads).forEach { (row, read) ->
            if (!read.isCompleted || read.isCancelled) return@forEach
            val items = read.getCompleted().take(FamilyDoor.MAX_ITEMS)
            if (items.isEmpty()) return@forEach
            answer += Bundle().apply {
                putString(FamilyDoor.ID, row.first)
                putString(FamilyDoor.TITLE, row.second.take(TEXT))
                putParcelableArrayList(FamilyDoor.ITEMS, ArrayList(items.map { bundle(c, it, row.first) }))
            }
        }
        return Bundle().apply { putParcelableArrayList(FamilyDoor.ROWS, answer) }
    }

    /** Sing has no way in without a song on screen, so it isn't offered here. */
    fun actions(c: AppContainer): Bundle? = items(c, listOf(LIKES, NAME_SONG, DOWNLOADS).mapNotNull { action(it) })

    fun find(c: AppContainer, words: String): Bundle? {
        val query = LibrarySearch.norm(words.take(FamilyDoor.MAX_WORDS))
        if (query.split(' ').none { it.length > 1 }) return items(c, emptyList())
        val found = within(c) { search(c, query) } ?: return null
        return items(c, found)
    }

    fun item(c: AppContainer, id: String): Bundle? {
        val kind = id.substringBefore(':', "")
        val key = id.substringAfter(':', "")
        if (key.isEmpty()) return null
        // A pair: what's there to say, and whether it's known (null: it can't be told now).
        val (thing, known) = within(c) {
            when (kind) {
                ACTION -> action(id).let { it to (it != null) }
                SONG -> songItem(c, key)
                ALBUM -> album(c, key).let { a -> a?.let { thingOf(c, it) } to (a != null) }
                PLAYLIST -> playlistItem(c, key)
                ARTIST -> artist(c, key).let { a -> a?.let { thingOf(c, it) } to (a != null) }
                MIX -> c.forYou.mix(key).let { m -> m?.let(::mixThing) to (m != null) }
                else -> null to false
            }
        } ?: return null
        return when {
            thing != null -> bundle(c, thing, "").apply { putBoolean(FamilyDoor.ITEM_FOUND, true) }
            // Gone for certain (only the lookups that can be sure say so).
            known -> Bundle().apply { putBoolean(FamilyDoor.ITEM_FOUND, false) }
            else -> null
        }
    }

    // ------------------------------------------------------------ Telling of changes

    /** Once after start: with another family app installed, it's told when the rows change. */
    fun watch(c: AppContainer): Job = c.scope.launch(Dispatchers.IO) { if (FamilyCaller.others(c.app).isNotEmpty()) tell(c) }

    private var telling = java.lang.ref.WeakReference<AppContainer>(null)

    /** From here on the others are told; also from the first question of an app installed after Prism started ([MusicDoor]). */
    @OptIn(FlowPreview::class)
    @Synchronized fun tell(c: AppContainer) {
        if (telling.get() === c) return
        telling = java.lang.ref.WeakReference(c)
        c.scope.launch(Dispatchers.IO) { changes(c).debounce(SETTLE_MS).collect { FamilyDoor.changed(c.app, FamilyDoor.SHELF) } }
    }

    /** Everything the rows are made of, each telling only of a change (not of what it holds now). */
    internal fun changes(c: AppContainer): Flow<Unit> {
        fun <T> Flow<T>.changed() = distinctUntilChanged().drop(1).map { }
        return merge(
            MediaTree(c).libraryChanges(0L).map { },
            c.library.recent.changed(),
            c.library.hiddenPlaylists.changed(),
            c.db.mixes().allFlow().changed(),
            c.downloadState.map { all -> all.filterValues { it.state == androidx.media3.exoplayer.offline.Download.STATE_COMPLETED }.keys }.changed(),
            c.player.currentSong.map { it?.id }.changed(),
            // Offline, only what plays offline is listed.
            c.network.online.changed(),
        )
    }

    // ------------------------------------------------------------ Playing

    /** What [DoorTapReceiver] does with a tap on [id] in the row [row] ("" when it wasn't in one). [done]: it's handed over. */
    internal fun play(c: AppContainer, context: Context, id: String, row: String, done: () -> Unit): Job = c.scope.launch(Dispatchers.Main) {
        try {
            val kind = id.substringBefore(':', "")
            val key = id.substringAfter(':', "")
            when (kind) {
                ACTION -> if (id == LIKES) {
                    val liked = off { liked(c) }
                    c.player.playQueue(liked, 0, QueueSource(QueueKind.PLAYLIST, tr(R.string.liked_songs)), shuffle = true)
                }
                SONG -> playSong(c, key, row)
                ALBUM -> off { album(c, key) }?.let { playPlayable(c, context, Playable.Of(it), it.title, shuffle = false).join() }
                PLAYLIST -> off { playlist(c, key) }?.let { playPlayable(c, context, Playable.Of(it), it.title, shuffle = false).join() }
                ARTIST -> off { artist(c, key) }?.let { playPlayable(c, context, Playable.Of(it), it.title, shuffle = false).join() }
                MIX -> off { c.forYou.mix(key) }?.let { mix ->
                    val songs = com.prism.music.data.foryou.MadeForYou.filterDisliked(mix.id, mix.songs, c.library.dislikedIds.value)
                    c.player.playQueue(songs, 0, QueueSource(QueueKind.PLAYLIST, mix.title))
                }
            }
        } finally {
            done()
        }
    }

    private suspend fun <T> off(read: suspend () -> T): T = kotlinx.coroutines.withContext(Dispatchers.IO) { read() }

    /** A song tapped plays on from its own row, as a tap in the app's own list does. */
    private suspend fun playSong(c: AppContainer, key: String, row: String) {
        val song = off { song(c, key) } ?: return
        val list = off {
            when (row) {
                ROW_RECENT -> recent(c, RECENT_READ)
                ROW_DOWNLOADS -> c.downloads.completedSongs()
                else -> emptyList()
            }
        }
        val at = list.indexOfFirst { it.id == key }
        // After the player is reached: what's playing (and "keeps your queue") can only be told then.
        c.player.afterPending {
            when {
                at >= 0 -> c.player.playTapped(
                    list, at,
                    if (row == ROW_DOWNLOADS) QueueSource(QueueKind.PLAYLIST, tr(R.string.downloads)) else QueueSource(QueueKind.OTHER, tr(R.string.recently_played)),
                )
                // "Continue" with its song already in the player carries on where it was.
                row == ROW_CONTINUE && c.player.player?.currentMediaItem?.mediaId == key -> {
                    if (c.player.player?.isPlaying != true) c.player.togglePlay()
                }
                else -> c.player.playTappedSingle(song)
            }
        }
    }

    // ------------------------------------------------------------ Reading what the phone holds

    /** [read] off this thread, given up on after [waitMs] (it finishes on its own, so the next ask finds things ready). */
    private fun <T> within(c: AppContainer, read: suspend () -> T): T? {
        val job = c.scope.async(Dispatchers.IO) { runCatching { read() }.getOrNull() }
        return runBlocking { withTimeoutOrNull(waitMs) { job.await() } }
    }

    private fun continueSong(c: AppContainer): Song? = c.player.currentSong.value ?: Widgets.lastSong(c.app)

    private suspend fun recent(c: AppContainer, limit: Int): List<Song> = c.db.songs().recentFlow(limit).first().map { it.toSong() }

    private suspend fun liked(c: AppContainer): List<Song> = c.library.likedShown.value.ifEmpty { c.db.songs().liked().map { it.toSong() } }

    /** The account's library: as last synced, or the copy kept on the phone when this start hasn't loaded it yet. */
    private fun account(c: AppContainer, now: List<BrowseItem>, kept: (com.prism.music.data.OfflineLibrary.Library) -> List<BrowseItem>): List<BrowseItem> =
        now.ifEmpty { if (c.settings.current.isLoggedIn) c.offline.library()?.let(kept).orEmpty() else emptyList() }

    /** The listener's playlists as Library lists them (and the car), hidden ones left out. */
    private fun playlists(c: AppContainer): List<PlaylistItem> {
        val own = c.prismLibrary.lists.value.map { it.item() }
        val saved = if (c.settings.current.isLoggedIn) emptyList() else c.prismLibrary.playlists.value.map { it.item() }
        val yours = account(c, c.library.playlists.value) { it.playlists }.filterIsInstance<PlaylistItem>().filter { it.id != "LM" }
        val hidden = c.library.hiddenPlaylists.value
        return (own + saved + yours).distinctBy { it.id.removePrefix("VL") }.filter { it.id.removePrefix("VL") !in hidden }
    }

    private fun albums(c: AppContainer): List<AlbumItem> =
        (c.prismLibrary.albums.value.map { it.item() } + account(c, c.library.albums.value) { it.albums }.filterIsInstance<AlbumItem>()).distinctBy { it.id }

    private fun artists(c: AppContainer): List<ArtistItem> =
        (c.artistPrefs.favorites.value.map { ArtistItem(it.id, it.name, "", it.thumbnail) } +
            account(c, c.library.artists.value) { it.artists }.filterIsInstance<ArtistItem>()).distinctBy { it.id }

    private fun playable(c: AppContainer, song: Song): Boolean = c.network.isOnline() || c.availableOffline(song.id)

    private fun playableSongs(c: AppContainer, songs: List<Song>): List<Song> =
        songs.asSequence().filter { playable(c, it) }.take(FamilyDoor.MAX_ITEMS).toList()

    /** Whether [item] can play now: offline, only one whose songs the phone holds. */
    private fun playable(c: AppContainer, item: BrowseItem): Boolean {
        if (c.network.isOnline()) return true
        val songs = when (item) {
            is SongItem -> listOf(item.song)
            is PlaylistItem ->
                if (PrismLibrary.isPrismList(item.id)) c.prismLibrary.list(item.id)?.songs.orEmpty()
                else (c.offline.page(item.id) ?: c.offline.page("VL${item.id}"))?.songs.orEmpty()
            is AlbumItem -> c.offline.page(item.id)?.songs.orEmpty()
            // An artist plays as a radio, which only YouTube can give.
            else -> emptyList()
        }
        return songs.any { c.availableOffline(it.id) }
    }

    private fun firstPlayable(c: AppContainer, items: List<BrowseItem>): List<Thing> =
        items.asSequence().filter { playable(c, it) }.take(FamilyDoor.MAX_ITEMS).map { thingOf(c, it) }.toList()

    /** The mixes already made; the door never makes them. */
    private suspend fun mixes(c: AppContainer): List<Thing> =
        c.forYou.mixes.filterNotNull().first().asSequence()
            .filter { m -> m.songs.isNotEmpty() && (c.network.isOnline() || m.songs.any { c.availableOffline(it.id) }) }
            .take(FamilyDoor.MAX_ITEMS).map(::mixThing).toList()

    private fun mixThing(mix: Mix) = Thing("$MIX:${mix.id}", PLAYLIST, mix.title, mix.subtitle, picture(mix.covers.firstOrNull(), "ic_auto_foryou"))

    /** A song anywhere the phone knows it. */
    private suspend fun song(c: AppContainer, key: String): Song? =
        c.player.currentSong.value?.takeIf { it.id == key }
            ?: c.localMusic.tracks.value.firstOrNull { it.song.id == key }?.song
            ?: c.db.songs().get(key)?.toSong()
            ?: c.downloads.completedSongs().firstOrNull { it.id == key }
            ?: c.prismLibrary.lists.value.firstNotNullOfOrNull { l -> l.songs.firstOrNull { it.id == key } }
            ?: Widgets.lastSong(c.app)?.takeIf { it.id == key }

    /** The song, and whether that's the whole story: a phone file no longer on the phone is gone. */
    private suspend fun songItem(c: AppContainer, key: String): Pair<Thing?, Boolean> {
        val song = song(c, key)
        val tracks = c.localMusic.tracks.value
        // An empty scan can't tell a removed file from a permission taken away.
        if (key.startsWith(Song.LOCAL_PREFIX) && c.localMusic.scanned.value && tracks.isNotEmpty() && OpenedAudio.uriOf(key) == null &&
            tracks.none { it.song.id == key } && (song == null || LocalMusic.relink(song, tracks) == null)
        ) return null to true
        return song?.let { songThing(c, it) } to (song != null)
    }

    private fun album(c: AppContainer, key: String): AlbumItem? =
        albums(c).firstOrNull { it.id == key }
            ?: c.offline.page(key)?.let { AlbumItem(key, it.title, it.subtitle, it.thumbnail, it.playlistId) }

    private fun playlist(c: AppContainer, key: String): PlaylistItem? {
        if (PrismLibrary.isPrismList(key)) return c.prismLibrary.list(key)?.item()
        val id = key.removePrefix("VL")
        // Hidden ones too: hiding takes a playlist out of the lists, not off the phone.
        val all = c.prismLibrary.playlists.value.map { it.item() } + account(c, c.library.playlists.value) { it.playlists }.filterIsInstance<PlaylistItem>()
        return all.firstOrNull { it.id.removePrefix("VL") == id }
            ?: (c.offline.page(id) ?: c.offline.page("VL$id"))?.let { PlaylistItem(id, it.title, it.subtitle, it.thumbnail) }
    }

    /** Only Prism's own lists can be known to be deleted: they live on this phone. */
    private fun playlistItem(c: AppContainer, key: String): Pair<Thing?, Boolean> {
        val item = playlist(c, key)
        return item?.let { thingOf(c, it) } to (item != null || PrismLibrary.isPrismList(key))
    }

    private fun artist(c: AppContainer, key: String): ArtistItem? = artists(c).firstOrNull { it.id == key }

    private fun action(id: String): Thing? = when (id) {
        LIKES -> Thing(id, ACTION, tr(R.string.liked_songs), picture = picture(null, "ic_auto_liked"), icon = "shuffle")
        NAME_SONG -> Thing(id, ACTION, tr(R.string.widget_recognize_empty), icon = "mic")
        DOWNLOADS -> Thing(id, ACTION, tr(R.string.downloads), picture = picture(null, "ic_auto_downloads"), icon = "download")
        else -> null
    }

    // ------------------------------------------------------------ Searching

    private class Indexed(val index: LibrarySearch.Index, val spellings: Map<String, String>)

    /** The last library searched: indexing a big one can take longer than the door waits. Android may drop it for memory. */
    @Volatile private var indexed = SoftReference<Indexed>(null)
    private val indexing = Mutex()

    /** The index of [entries], made only when they changed since the last one. One at a time: a late one is ready for the next ask. */
    internal suspend fun indexOf(entries: List<LibEntry>, spellings: Map<String, String>): LibrarySearch.Index = indexing.withLock {
        indexed.get()?.takeIf { it.spellings == spellings && same(it.index.entries, entries) }?.index
            ?: LibrarySearch.Index(entries, spellings).also { indexed = SoftReference(Indexed(it, spellings)) }
    }

    private fun same(a: List<LibEntry>, b: List<LibEntry>) = a.size == b.size && a.indices.all { i ->
        val x = a[i]; val y = b[i]
        x.kind == y.kind && x.item == y.item && x.names == y.names && x.liked == y.liked && x.downloaded == y.downloaded && x.onPhone == y.onPhone
    }

    /** [query] (already [LibrarySearch.norm]ed) in everything the phone holds, best first. */
    private suspend fun search(c: AppContainer, query: String): List<Thing> {
        val lists = c.prismLibrary.lists.value
        val songs = LibrarySearch.songEntries(
            liked(c), c.downloads.completedSongs(), c.localMusic.tracks.value.map { it.song },
            recent(c, HISTORY_READ) + lists.flatMap { it.songs },
        )
        val entries = songs +
            playlists(c).map { LibEntry(LibKind.PLAYLIST, it, listOf(it.title)) } +
            albums(c).map { LibEntry(LibKind.ALBUM, it, listOf(it.title, it.subtitle)) } +
            artists(c).map { LibEntry(LibKind.ARTIST, it, listOf(it.title)) }
        val index = indexOf(entries, c.titleSpellings.known.value)
        val perKind = HashMap<LibKind, Int>()
        // Its groups are by kind; here the best come first across them: a title starting with the words, then holding them.
        return LibrarySearch.find(index, query, LibFilter(), limit = Int.MAX_VALUE)
            .sortedBy { e ->
                val title = LibrarySearch.norm(e.names.first())
                when {
                    title.startsWith(query) -> 0
                    query.split(' ').all { it in title } -> 1
                    else -> 2
                }
            }
            .asSequence()
            .filter { (perKind[it.kind] ?: 0) < FIND_PER_KIND && playable(c, it.item) }
            .onEach { perKind[it.kind] = (perKind[it.kind] ?: 0) + 1 }
            .take(FIND_MOST)
            .map { thingOf(c, it.item) }
            .toList()
    }

    // ------------------------------------------------------------ Shaping

    private fun songThing(c: AppContainer, song: Song): Thing {
        val shown = SongVersions.shownOf(song)
        return Thing("$SONG:${song.id}", SONG, shown.title, shown.artistText, picture(c.covers.art(song), "ic_auto_library"))
    }

    private fun thingOf(c: AppContainer, item: BrowseItem): Thing = when (item) {
        is SongItem -> songThing(c, item.song)
        // The prefix is dropped so the same playlist has one id however it was listed.
        is PlaylistItem -> Thing("$PLAYLIST:${item.id.removePrefix("VL")}", PLAYLIST, item.title, item.subtitle, picture(c.covers.art(item), "ic_auto_library"))
        is AlbumItem -> Thing("$ALBUM:${item.id}", ALBUM, item.title, item.subtitle, picture(c.covers.art(item), "ic_auto_library"))
        is ArtistItem -> Thing(
            "$ARTIST:${item.id}", ARTIST, item.title, item.subtitle,
            picture(c.covers.custom(c.covers.artistKey(item.id)) ?: item.thumbnail ?: c.library.artistThumbs.value[item.id], "ic_auto_library"),
        )
        else -> Thing(item.id, PLAYLIST, item.title)
    }

    /** A cover as the car is given one ([MediaTree]): a content:// address, with its tile behind it. */
    private fun picture(url: String?, tile: String): Uri {
        val cover = hiRes(url, 544)?.takeUnless { it.startsWith("android.resource:") }
        val uri = ArtworkProvider.contentUri(cover ?: (ArtworkProvider.RES + tile))
        return if (cover == null) uri else uri.buildUpon().appendQueryParameter(ArtworkProvider.OR, tile).build()
    }

    private fun items(c: AppContainer, things: List<Thing>): Bundle =
        Bundle().apply { putParcelableArrayList(FamilyDoor.ITEMS, ArrayList(things.map { bundle(c, it, "") })) }

    private fun bundle(c: AppContainer, t: Thing, row: String): Bundle = Bundle().apply {
        putString(FamilyDoor.ID, t.id)
        putString(FamilyDoor.KIND, t.kind)
        putString(FamilyDoor.TITLE, t.title.take(TEXT))
        t.subtitle?.takeIf { it.isNotBlank() }?.let { putString(FamilyDoor.SUBTITLE, it.take(TEXT)) }
        t.picture?.let { putString(FamilyDoor.PICTURE, it.toString()) }
        t.icon?.let { putString(FamilyDoor.ICON, it) }
        putParcelable(FamilyDoor.TAP, tap(c.app, t.id, row))
    }

    // Widgets use request codes 1 to 5.
    private const val TAP_PLAY = 0x5001
    private const val TAP_OPEN = 0x5002

    /** Immutable and told apart by its address, so one thing's tap never becomes another's. */
    private fun tap(context: Context, id: String, row: String): PendingIntent {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val page = when (id) {
            NAME_SONG -> "prism://recognize"
            DOWNLOADS -> "prism://downloads"
            else -> null
        }
        if (page != null) {
            // The launcher shortcut's own intent ([com.prism.music.AppShortcuts]).
            val open = Intent(Intent.ACTION_VIEW, Uri.parse(page), context, PrismActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            return PendingIntent.getActivity(context, TAP_OPEN, open, flags)
        }
        val address = Uri.Builder().scheme("prismdoor").authority("tap")
            .appendQueryParameter(DoorTapReceiver.ID, id).appendQueryParameter(DoorTapReceiver.ROW, row).build()
        val play = Intent(context, DoorTapReceiver::class.java).setAction(DoorTapReceiver.ACTION).setData(address)
        return PendingIntent.getBroadcast(context, TAP_PLAY, play, flags)
    }
}
