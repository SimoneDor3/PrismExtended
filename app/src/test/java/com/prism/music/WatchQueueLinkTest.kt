package com.prism.music

import android.net.Uri
import com.prism.music.data.model.NextResult
import com.prism.music.data.model.Song
import com.prism.music.playback.QueueKind
import com.prism.music.ui.tv.TvLink
import com.prism.music.ui.tv.tvLinkFor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * I326 (Reddit 1yjouuw): watch links with a temporary queue or playlist (`watch?v=…&list=…`, `watch_videos?video_ids=…`)
 * queue every song instead of playing only the first song.
 */
@RunWith(RobolectricTestRunner::class)
class WatchQueueLinkTest {
    private fun song(id: String) = Song(id, "Song $id")

    @Test
    fun watchLinkOfPreservesQueueAndVideoIds() {
        assertEquals(
            WatchLink.WatchQueue("v1", "TLGGtemp"),
            watchLinkOf(Uri.parse("https://music.youtube.com/watch?v=v1&list=TLGGtemp")),
        )
        assertEquals(
            WatchLink.WatchQueue("v1", "RDAMPLmix"),
            watchLinkOf(Uri.parse("https://music.youtube.com/watch?v=v1&list=RDAMPLmix")),
        )
        assertEquals(
            WatchLink.WatchQueue("v1", "PL123"),
            watchLinkOf(Uri.parse("https://music.youtube.com/watch?v=v1&list=PL123")),
        )
        assertEquals(
            WatchLink.Single("v1"),
            watchLinkOf(Uri.parse("https://music.youtube.com/watch?v=v1&list=RDAMVMv1")),
        )
        assertEquals(
            WatchLink.Single("v1"),
            watchLinkOf(Uri.parse("https://music.youtube.com/watch?v=v1&list=RDAMVM")),
        )
        assertEquals(
            WatchLink.Single("v1"),
            watchLinkOf(Uri.parse("https://music.youtube.com/watch?v=v1")),
        )
        assertEquals(
            WatchLink.VideoQueue(listOf("a", "b", "c")),
            watchLinkOf(Uri.parse("https://music.youtube.com/watch_videos?video_ids=a,b,a,c")),
        )
        assertNull(watchLinkOf(Uri.parse("https://music.youtube.com/playlist?list=TLGGtemp")))
    }

    @Test
    fun tvLinkForPreservesTemporaryQueuesAndVideoIds() {
        assertEquals(
            TvLink.Song("v1", "TLGGtemp"),
            tvLinkFor(Uri.parse("https://music.youtube.com/watch?v=v1&list=TLGGtemp")),
        )
        assertEquals(
            TvLink.Song("v1", null),
            tvLinkFor(Uri.parse("https://music.youtube.com/watch?v=v1&list=RDAMVM")),
        )
        assertEquals(
            TvLink.Queue(listOf("a", "b", "c")),
            tvLinkFor(Uri.parse("https://music.youtube.com/watch_videos?video_ids=a,b,c")),
        )
    }

    @Test
    fun loadWatchQueueLoadsAllSongsAtSelectedIndex() = runBlocking {
        val loaded = loadWatchQueue(
            videoId = "v2",
            playlistId = "TLGGtemp",
            defaultMixTitle = "Mix",
            defaultPlaylistTitle = "Playlist",
            fetchRadio = { _, _ -> error("temporary list should not use radio") },
            fetchNext = { v, list, cont ->
                assertEquals("v2", v)
                assertEquals("TLGGtemp", list)
                assertNull(cont)
                NextResult(
                    songs = listOf(song("v1"), song("v2"), song("v3")),
                    continuation = null,
                    lyricsBrowseId = null,
                    counterparts = mapOf("v1" to "mv1"),
                    title = "Untitled List",
                    isInfinite = false,
                )
            },
        )
        assertNotNull(loaded)
        assertEquals(listOf("v1", "v2", "v3"), loaded!!.songs.map { it.id })
        assertEquals(1, loaded.startIndex)
        assertEquals(QueueKind.PLAYLIST, loaded.source.kind)
        assertEquals("Untitled List", loaded.source.title)
        assertEquals("TLGGtemp", loaded.source.originId)
        assertEquals(mapOf("v1" to "mv1"), loaded.counterparts)
        assertNull(loaded.rest)
    }

    @Test
    fun loadWatchQueuePagesFiniteContinuation() = runBlocking {
        val loaded = loadWatchQueue(
            videoId = "v1",
            playlistId = "PLbig",
            defaultMixTitle = "Mix",
            defaultPlaylistTitle = "Playlist",
            fetchRadio = { _, _ -> error("playlist should not use radio") },
            fetchNext = { _, _, cont ->
                when (cont) {
                    null -> NextResult(listOf(song("v1"), song("v2")), "c2", null, emptyMap(), title = "Big", isInfinite = false)
                    "c2" -> NextResult(listOf(song("v3"), song("v4")), null, null, emptyMap())
                    else -> error("unexpected $cont")
                }
            },
        )
        assertNotNull(loaded)
        assertEquals(listOf("v1", "v2"), loaded!!.songs.map { it.id })
        assertNotNull(loaded.rest)
        assertEquals(listOf("v3", "v4"), loaded.rest!!.invoke()?.map { it.id })
        assertNull(loaded.rest.invoke())
    }

    @Test
    fun loadWatchQueueUsesRadioForMixesWithoutLooping() = runBlocking {
        val loaded = loadWatchQueue(
            videoId = "r1",
            playlistId = "RDAMPLmix",
            defaultMixTitle = "Mix",
            defaultPlaylistTitle = "Playlist",
            fetchRadio = { v, list ->
                assertEquals("r1", v)
                assertEquals("RDAMPLmix", list)
                NextResult(listOf(song("r1"), song("r2"), song("r3")), "forever", null, emptyMap(), title = "AI Mix", isInfinite = true)
            },
            fetchNext = { _, _, _ -> error("mix should use radio") },
        )
        assertNotNull(loaded)
        assertEquals(listOf("r1", "r2", "r3"), loaded!!.songs.map { it.id })
        assertEquals(0, loaded.startIndex)
        assertEquals(QueueKind.RADIO, loaded.source.kind)
        assertEquals("AI Mix", loaded.source.title)
        assertNull(loaded.source.originId)
        assertNull(loaded.rest)
    }

    @Test
    fun loadWatchQueueReturnsNullWhenEmptySoCallerFallsBackToSingle() = runBlocking {
        val loaded = loadWatchQueue(
            videoId = "v1",
            playlistId = "TLGGexpired",
            defaultMixTitle = "Mix",
            defaultPlaylistTitle = "Playlist",
            fetchRadio = { _, _ -> error("not radio") },
            fetchNext = { _, _, _ -> NextResult(emptyList(), null, null, emptyMap()) },
        )
        assertNull(loaded)
    }

    @Test
    fun loadWatchQueuePrependsLinkedSongWhenMissingFromPlaylist() = runBlocking {
        val loaded = loadWatchQueue(
            videoId = "v_linked",
            playlistId = "PL123",
            defaultMixTitle = "Mix",
            defaultPlaylistTitle = "Playlist",
            fetchRadio = { _, _ -> error("playlist should not use radio") },
            fetchNext = { v, list, cont ->
                assertNull(cont)
                if (list == "PL123") {
                    NextResult(listOf(song("v1"), song("v2")), null, null, mapOf("v1" to "mv1"), title = "My List", isInfinite = false)
                } else {
                    assertEquals("v_linked", v)
                    assertNull(list)
                    NextResult(listOf(song("v_linked")), null, null, mapOf("v_linked" to "mv_linked"))
                }
            },
        )
        assertNotNull(loaded)
        assertEquals(listOf("v_linked", "v1", "v2"), loaded!!.songs.map { it.id })
        assertEquals(0, loaded.startIndex)
        assertEquals(mapOf("v_linked" to "mv_linked", "v1" to "mv1"), loaded.counterparts)
    }

    @Test
    fun loadWatchQueueLeavesMixUnchangedWhenVideoNotInAnswer() = runBlocking {
        val loaded = loadWatchQueue(
            videoId = "v_missing",
            playlistId = "RDAMPLmix",
            defaultMixTitle = "Mix",
            defaultPlaylistTitle = "Playlist",
            fetchRadio = { _, _ ->
                NextResult(listOf(song("r1"), song("r2")), "more", null, emptyMap(), title = "AI Mix", isInfinite = true)
            },
            fetchNext = { _, _, _ -> error("mixes must remain unchanged and not fetch single") },
        )
        assertNotNull(loaded)
        assertEquals(listOf("r1", "r2"), loaded!!.songs.map { it.id })
        assertEquals(0, loaded.startIndex)
        assertEquals(QueueKind.RADIO, loaded.source.kind)
    }

    @Test
    fun tvLinkForRoutesOlakAlbumPlaylistLinkAsAlbum() {
        val link = tvLinkFor(Uri.parse("https://music.youtube.com/playlist?list=OLAK5uy_abc123"))
        assertEquals(
            TvLink.Page(com.prism.music.ui.tv.TvRoute.Collection(com.prism.music.data.model.AlbumItem("OLAK5uy_abc123", "", "", null))),
            link,
        )
    }

    @Test
    fun aLinkedSongPlayedFirstIsNotPlayedAgainFurtherDownTheList() = runBlocking {
        val loaded = loadWatchQueue(
            videoId = "v_linked", playlistId = "PL123", defaultMixTitle = "Mix", defaultPlaylistTitle = "Playlist",
            fetchRadio = { _, _ -> error("playlist should not use radio") },
            fetchNext = { _, list, cont ->
                when {
                    cont == "p2" -> NextResult(listOf(song("v_linked")), "p3", null, emptyMap())
                    cont == "p3" -> NextResult(listOf(song("v3"), song("v_linked"), song("v4")), null, null, emptyMap())
                    list == "PL123" -> NextResult(listOf(song("v1")), "p2", null, emptyMap(), title = "My List", isInfinite = false)
                    else -> NextResult(listOf(song("v_linked")), null, null, emptyMap())
                }
            },
        )!!
        assertEquals(listOf("v_linked", "v1"), loaded.songs.map { it.id })
        assertEquals(listOf("v3", "v4"), loaded.rest!!()!!.map { it.id })
        assertNull(loaded.rest!!())
    }

    /** The link has a song's video, the list the song itself: it starts there, and nothing is put in front. */
    @Test
    fun aLinkedVideoWhoseSongIsInTheListStartsAtThatSong() = runBlocking {
        val loaded = loadWatchQueue(
            videoId = "video2", playlistId = "PL123", defaultMixTitle = "Mix", defaultPlaylistTitle = "Playlist",
            fetchRadio = { _, _ -> error("playlist should not use radio") },
            fetchNext = { _, list, _ ->
                assertEquals("PL123", list)
                NextResult(listOf(song("v1"), song("v2")), null, null, mapOf("v2" to "video2"), title = "My List", isInfinite = false)
            },
        )!!
        assertEquals(listOf("v1", "v2"), loaded.songs.map { it.id })
        assertEquals(1, loaded.startIndex)
    }

    @Test
    fun tvLinkForRoutesAnAlbumsPlaylistOpenedAsAPageAsAlbum() {
        assertEquals(
            TvLink.Page(com.prism.music.ui.tv.TvRoute.Collection(com.prism.music.data.model.AlbumItem("OLAK5uy_abc123", "", "", null))),
            tvLinkFor(Uri.parse("https://music.youtube.com/browse/VLOLAK5uy_abc123")),
        )
    }
}
