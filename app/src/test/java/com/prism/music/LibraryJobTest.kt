package com.prism.music

import com.prism.music.data.imports.LibraryAlbum
import com.prism.music.data.imports.LibraryJob
import com.prism.music.data.imports.LibraryJobFile
import com.prism.music.data.imports.LibraryPlaylist
import com.prism.music.data.imports.LibraryTrack
import com.prism.music.data.imports.ParsedLibrary
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Bringing a Spotify library (1.8.1): Liked Songs are liked as their songs are found, a playlist is made once every song
 * of it has been looked up (with the ones found) and gets later picks added, albums and artists once each. Nothing is
 * done twice, and a job carries on from a file after a restart.
 */
class LibraryJobTest {
    private val a = LibraryTrack("Africa", "TOTO")
    private val b = LibraryTrack("Mr. Brightside", "The Killers")
    private val c = LibraryTrack("Blinding Lights", "The Weeknd")
    private val lib = ParsedLibrary(
        liked = listOf(c, a),
        playlists = listOf(LibraryPlaylist("Road trip", listOf(a, b))),
        albums = listOf(LibraryAlbum("Rumours", "Fleetwood Mac"), LibraryAlbum("Nowhere", "Nobody")),
        artists = listOf("Radiohead"),
    )

    private class Hands(val songs: MutableMap<String, Song>, val pending: MutableSet<String>) : LibraryJob.Hands {
        val liked = ArrayList<String>()
        val playlists = LinkedHashMap<String, MutableList<String>>()
        val albums = ArrayList<String>()
        val starred = ArrayList<String>()
        var albumFails = true
        /** What happens while an album is being looked up. */
        var duringAlbum: suspend () -> Unit = {}
        override suspend fun matched(keys: Collection<String>) = songs.filterKeys { it in keys }
        override suspend fun pending(keys: Collection<String>) = pending.filter { it in keys }.toSet()
        override suspend fun like(songs: List<Song>) { liked += songs.map { it.id } }
        override fun createPlaylist(name: String, songs: List<Song>): String = "prism:${playlists.size}".also { playlists[it] = songs.map { s -> s.id }.toMutableList() }
        override fun addToPlaylist(id: String, songs: List<Song>) { playlists.getValue(id) += songs.map { it.id } }
        override fun playlistExists(id: String) = id in playlists
        override suspend fun saveAlbum(album: LibraryAlbum): Boolean {
            duringAlbum()
            if (album.title == "Rumours" && albumFails) { albumFails = false; throw java.io.IOException("offline") }
            if (album.title == "Rumours") albums += album.title
            return album.title == "Rumours"
        }
        override suspend fun starArtist(name: String): Boolean { starred += name; return true }
    }

    private fun s(id: String) = Song(id, id, listOf(ArtistRef("x")))

    @Test fun bringsWhatsFoundAndCarriesOn() = runBlocking {
        var job = LibraryJob().plus(lib, LibraryJob.LibraryChoice())
        val hands = Hands(mutableMapOf(c.key to s("c")), mutableSetOf(a.key, b.key))
        job = job.apply(hands)
        assertEquals("liked as found", listOf("c"), hands.liked)
        assertTrue("the playlist waits for its songs to be looked up", hands.playlists.isEmpty())
        assertEquals("an album search that failed is tried again", emptySet<String>(), job.albumsDone.filter { it.startsWith("rumours") }.toSet())
        assertEquals(listOf("Radiohead"), hands.starred)

        // Africa found; Mr. Brightside needs a look (looked up, not matched).
        hands.songs[a.key] = s("a"); hands.pending.clear()
        job = job.apply(hands)
        assertEquals(listOf("c", "a"), hands.liked)
        assertEquals(listOf("a"), hands.playlists.values.single())
        assertEquals(listOf("Rumours"), hands.albums)
        assertEquals("not found isn't asked again either", 2, job.albumsDone.size)
        assertEquals("starred once", listOf("Radiohead"), hands.starred)

        // Picked later: added to the playlist, nothing else again.
        hands.songs[b.key] = s("b")
        val file = File.createTempFile("library", ".json").also { it.deleteOnExit() }
        LibraryJob.save(file, job)
        job = LibraryJob.load(file).apply(hands)
        assertEquals(listOf("a", "b"), hands.playlists.values.single())
        assertEquals(listOf("c", "a"), hands.liked)
        assertEquals("the playlist is made, every album and artist looked up", listOf(true, 2, 1), listOf(job.playlists.all { it.prismId != null }, job.albumsDone.size, job.artistsDone.size))
        // The same download again adds nothing new.
        assertEquals(job.liked, job.plus(lib, LibraryJob.LibraryChoice()).liked)
        assertEquals(1, job.plus(lib, LibraryJob.LibraryChoice()).playlists.size)
    }

    @Test fun aNewerDownloadTopsUpItsPlaylistsAndLikesOnlyNewSongs() = runBlocking {
        val d = LibraryTrack("Dreams", "Fleetwood Mac")
        val e = LibraryTrack("Everlong", "Foo Fighters")
        val hands = Hands(mutableMapOf(a.key to s("a"), b.key to s("b"), c.key to s("c")), mutableSetOf())
        var job = LibraryJob().plus(lib, LibraryJob.LibraryChoice()).apply(hands)
        assertEquals(listOf("a", "b"), hands.playlists.values.single())
        assertEquals(listOf("c", "a"), hands.liked)

        // Months later on Spotify: Mr. Brightside was taken out of Road trip, Dreams added; Everlong liked.
        val newer = ParsedLibrary(
            liked = listOf(e, c, a),
            playlists = listOf(LibraryPlaylist("Road trip", listOf(a, d)), LibraryPlaylist("Gym", listOf(e))),
            albums = listOf(LibraryAlbum("Rumours", "Fleetwood Mac"), LibraryAlbum("The Colour and the Shape", "Foo Fighters")),
            artists = listOf("Radiohead", "Foo Fighters"),
        )
        assertEquals(
            "what the preview says is new",
            com.prism.music.data.imports.LibraryNews(liked = 1, playlists = 1, playlistSongs = 1, playlistsGrowing = 1, albums = 1, artists = 1),
            job.news(newer),
        )
        hands.songs[d.key] = s("d"); hands.songs[e.key] = s("e")
        job = job.plus(newer, LibraryJob.LibraryChoice()).apply(hands)
        assertEquals("no second Road trip", 2, hands.playlists.size)
        assertEquals("Dreams added; Mr. Brightside stays in Prism's copy", listOf("a", "b", "d"), hands.playlists.values.first())
        assertEquals(listOf("e"), hands.playlists.values.last())
        assertEquals("only the new like", listOf("c", "a", "e"), hands.liked)
        assertEquals(listOf("Radiohead", "Foo Fighters"), hands.starred)
        // The same newer download again: nothing.
        assertTrue(job.news(newer).isEmpty)
        job = job.plus(newer, LibraryJob.LibraryChoice()).apply(hands)
        assertEquals(listOf("c", "a", "e"), hands.liked)
        assertEquals(listOf("a", "b", "d"), hands.playlists.values.first())
    }

    @Test fun aRenamedPlaylistIsFoundByItsSpotifyId() = runBlocking {
        val hands = Hands(mutableMapOf(a.key to s("a"), b.key to s("b")), mutableSetOf())
        val first = ParsedLibrary(playlists = listOf(LibraryPlaylist("Road trip", listOf(a), uri = "spotify:playlist:1"), LibraryPlaylist("Road trip", listOf(b), uri = "spotify:playlist:2")))
        var job = LibraryJob().plus(first, LibraryJob.LibraryChoice()).apply(hands)
        assertEquals("two playlists may share a name", 2, hands.playlists.size)
        val renamed = ParsedLibrary(playlists = listOf(LibraryPlaylist("Summer 2026", listOf(a, b), uri = "spotify:playlist:1")))
        job = job.plus(renamed, LibraryJob.LibraryChoice()).apply(hands)
        assertEquals(2, hands.playlists.size)
        assertEquals(listOf("a", "b"), hands.playlists.values.first())
        assertEquals(listOf("b"), hands.playlists.values.last())
    }

    @Test fun broughtAgainAfterTheHistoryWasRemovedNothingIsMadeTwice() = runBlocking {
        val hands = Hands(mutableMapOf(a.key to s("a"), b.key to s("b"), c.key to s("c")), mutableSetOf())
        hands.albumFails = false
        var job = LibraryJob().plus(lib, LibraryJob.LibraryChoice()).apply(hands)
        val kept = job.remembered()
        assertTrue("it waits on no song: their matches can go", kept.keys.isEmpty())
        job = kept.plus(lib, LibraryJob.LibraryChoice()).apply(hands)
        assertEquals(1, hands.playlists.size)
        assertEquals(listOf("a", "b"), hands.playlists.values.single())
        assertEquals(listOf("c", "a"), hands.liked)
        assertEquals(listOf("Radiohead"), hands.starred)
        assertEquals(listOf("Rumours"), hands.albums)
    }

    @Test fun onlyWhatWasChosen() {
        val job = LibraryJob().plus(lib, LibraryJob.LibraryChoice(liked = false, playlists = true, albums = false, artists = false))
        assertTrue(job.liked.isEmpty() && job.albums.isEmpty() && job.artists.isEmpty())
        assertEquals(setOf(a.key, b.key), job.keys)
    }

    /** I438 (#865): a deleted imported playlist can be imported again from the same link. */
    @Test fun aDeletedImportedPlaylistCanBeReimportedFromTheSameLink() = runBlocking {
        val uri = "spotify:playlist:reimport123"
        val playlist = LibraryPlaylist("Road trip", listOf(a, b), uri = uri)
        val parsed = ParsedLibrary(playlists = listOf(playlist))
        val choice = LibraryJob.LibraryChoice(liked = false, playlists = true, albums = false, artists = false)
        val hands = Hands(mutableMapOf(a.key to s("a"), b.key to s("b")), mutableSetOf())

        // First import creates prism:0.
        var job = LibraryJob().plus(parsed, choice).apply(hands)
        assertEquals(1, hands.playlists.size)
        val firstId = hands.playlists.keys.single()
        assertEquals(listOf("a", "b"), hands.playlists[firstId])

        // Listener deletes the playlist from Prism.
        hands.playlists.remove(firstId)
        assertTrue(hands.playlists.isEmpty())

        // Without forgetting deleted entries, news says already here; with forgetDeleted, it is new again.
        val cleaned = job.forgetDeleted(playlist) { hands.playlistExists(it) }
        val news = cleaned.news(parsed)
        assertEquals("deleted playlist is treated as new on re-import", 1, news.playlists)

        // Re-importing recreates the playlist with its matched songs.
        job = cleaned.plus(parsed, choice).apply(hands)
        assertEquals(1, hands.playlists.size)
        assertEquals(listOf("a", "b"), hands.playlists.values.single())
    }

    // ---- One file for the job: a run and a change at the same time, a run cut short (1.9.1)

    private val all = LibraryJob.LibraryChoice()
    private fun jobFile() = LibraryJobFile(File.createTempFile("library", ".json").also { it.delete(); it.deleteOnExit() })

    @Test fun aDownloadBroughtDuringARunIsNotLost() = runBlocking {
        val file = jobFile()
        val hands = Hands(mutableMapOf(a.key to s("a"), b.key to s("b"), c.key to s("c")), mutableSetOf())
        hands.albumFails = false
        file.update { it.plus(lib, all) }
        // While Rumours is looked up: a second download, with a playlist of its own and a new song for Road trip.
        val gym = LibraryPlaylist("Gym", listOf(c))
        hands.duringAlbum = { hands.duringAlbum = {}; file.update { it.plus(ParsedLibrary(playlists = listOf(LibraryPlaylist("Road trip", listOf(a, b, c)), gym)), all) } }
        file.load().apply(hands, file::update)
        val job = file.load()
        assertEquals(listOf("Road trip", "Gym"), job.playlists.map { it.name })
        assertEquals("what the run made is known", "prism:0", job.playlists[0].prismId)
        assertEquals("the new song still waits", listOf(a.key, b.key, c.key), job.playlists[0].keys)
        assertEquals(setOf(a.key, b.key), job.playlists[0].added)
        assertEquals(setOf(a.key, c.key), job.likedDone)
        assertEquals(2, job.albumsDone.size)

        job.apply(hands, file::update)
        assertEquals("one Road trip, one Gym", 2, hands.playlists.size)
        assertEquals(listOf("a", "b", "c"), hands.playlists.values.first())
        assertEquals(listOf("c", "a"), hands.liked)
    }

    @Test fun aRunCutShortNeverMakesAPlaylistTwice() = runBlocking {
        val file = jobFile()
        val hands = Hands(mutableMapOf(a.key to s("a"), b.key to s("b"), c.key to s("c")), mutableSetOf())
        hands.albumFails = false
        file.update { it.plus(lib, all) }
        val asking = CompletableDeferred<Unit>()
        hands.duringAlbum = { asking.complete(Unit); awaitCancellation() }
        var ended = false
        val run = launch { file.load().apply(hands, file::update); ended = true }
        asking.await()
        run.cancelAndJoin()
        assertFalse("stopping stops it", ended)
        assertTrue("the artists weren't gone on with", hands.starred.isEmpty())
        val job = file.load()
        assertEquals("prism:0", job.playlists.single().prismId)
        assertEquals(setOf(a.key, c.key), job.likedDone)
        assertTrue("the album it stopped at is asked again", job.albumsDone.isEmpty())

        hands.duringAlbum = {}
        job.apply(hands, file::update)
        assertEquals(1, hands.playlists.size)
        assertEquals("liked once", listOf("c", "a"), hands.liked)
        assertEquals(listOf("Rumours"), hands.albums)
    }

    @Test fun whatWasForgottenOrRemovedDuringARunStaysSo() = runBlocking {
        val file = jobFile()
        val hands = Hands(mutableMapOf(a.key to s("a"), b.key to s("b"), c.key to s("c")), mutableSetOf())
        hands.albumFails = false
        file.update { it.plus(lib, all) }
        hands.duringAlbum = { hands.duringAlbum = {}; file.update { it.remembered() } }
        file.load().apply(hands, file::update)
        assertTrue("the removed history waits on no song again", file.load().keys.isEmpty())
        assertEquals("prism:0", file.load().playlists.single().prismId)

        // Its playlist deleted in Prism and forgotten while a run that knew it tops it up.
        val before = file.load().plus(ParsedLibrary(playlists = lib.playlists), all)
        file.update { before }
        hands.playlists.clear()
        file.update { it.forgetDeleted(lib.playlists[0]) { id -> hands.playlistExists(id) } }
        before.copy(playlists = before.playlists.map { it.copy(added = emptySet()) }).apply(hands, file::update)
        assertTrue(file.load().playlists.isEmpty())
    }

    @Test fun anEarlierVersionsJobFileOpens() {
        val file = File.createTempFile("library", ".json").also { it.deleteOnExit() }
        file.writeText("""{"liked":[{"title":"Africa","artist":"TOTO"}],"likedDone":["x"],"playlists":[{"name":"Road trip","keys":["a"],"prismId":"prism:0","added":["a"]}],"albumsDone":["y"]}""")
        val job = LibraryJobFile(file).load()
        assertEquals(listOf(a), job.liked)
        assertEquals("prism:0", job.playlists.single().prismId)
        // And written as before: the same names, nothing new in it.
        LibraryJobFile(file).update { it.copy(artistsDone = setOf("z")) }
        assertEquals(setOf("liked", "likedDone", "playlists", "albumsDone", "artistsDone"), (kotlinx.serialization.json.Json.parseToJsonElement(file.readText()) as kotlinx.serialization.json.JsonObject).keys)
    }
}
