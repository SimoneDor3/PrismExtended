package com.prism.music

import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.db.SongEntity
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 1.9.1 (LikeSignalTest failing now and then): a song's row was read, changed and written back whole, by several parts of
 * Prism at once. The download a like starts, a play or a tag that had read the row just before an unlike put the like back.
 * Each case holds the database's writes until both changes are under way, so both have read the row if they read it early.
 */
@RunWith(RobolectricTestRunner::class)
class LikeKeptTest {
    private val song = Song("vid_likekept", "Made-up Keeper", listOf(ArtistRef("Made-up Artist", "UCmadeup")), durationSec = 200)
    private val c get() = ApplicationProvider.getApplicationContext<PrismApp>().container

    @Test fun anUnlikeAndAPlayAreBothKept() {
        val row = unlikedBeside { c.library.recordPlayed(song) }
        assertTrue("the play is kept", row.lastPlayed > 0)
    }

    @Test fun anUnlikeStaysBesideTheSongsDownload() { unlikedBeside { c.downloads.download(song) } }

    @Test fun anUnlikeStaysBesideATag() { unlikedBeside { c.tags.add("Made-up tag", listOf(song)) } }

    /** Signed in: the account's likes, read just before, are written at the same moment as an unlike of one of them. */
    @Test fun anUnlikeStaysBesideAnAccountSync() = signedIn {
        unlikedBeside { delay(300); c.library.takeLikes(listOf(song), complete = true, before = setOf(song.id)) }
        assertEquals("still to land on the account", false, c.library.waitingLikes()[song.id]?.liked)
    }

    /** The same for a like the account doesn't have yet: the sync doesn't take it away. */
    @Test fun aLikeStaysBesideAnAccountSync() = signedIn {
        runBlocking {
            c.db.songs().upsert(SongEntity(song.id, song.title, "Made-up Artist", "UCmadeup", null, null, 200, null))
            val row = beside(true) { delay(300); c.library.takeLikes(listOf(song.copy(id = "vid_another1")), complete = true, before = setOf(song.id)) }
            assertTrue("liked", row.liked)
        }
    }

    private fun signedIn(test: () -> Unit) {
        runBlocking { c.settings.saveAccount("SAPISID=made-up; __Secure-3PAPISID=made-up", "visitor", "user||"); withTimeoutOrNull(10_000) { while (!c.settings.current.isLoggedIn) delay(20) } }
        assertTrue("signed in", c.settings.current.isLoggedIn)
        try { test() } finally { runBlocking { c.settings.logout(); withTimeoutOrNull(10_000) { while (c.settings.current.isLoggedIn) delay(20) } } }
    }

    /** The song's row after [other] and an unlike at the same moment. */
    private fun unlikedBeside(other: suspend () -> Unit): SongEntity = runBlocking {
        val db = c.db
        db.songs().upsert(SongEntity(song.id, song.title, "Made-up Artist", "UCmadeup", null, null, 200, null, liked = true, likedAt = 5))
        val row = beside(false, other)
        assertEquals("unliked", false to 0L, row.liked to row.likedAt)
        row
    }

    /** The song's row after [other] and a like or unlike, held apart from the database until both are under way. */
    private suspend fun beside(liked: Boolean, other: suspend () -> Unit): SongEntity = coroutineScope {
        val db = c.db
        val held = CompletableDeferred<Unit>()
        val letGo = CompletableDeferred<Unit>()
        val writes = launch(Dispatchers.IO) { db.withTransaction { held.complete(Unit); letGo.await() } }
        held.await()
        val beside = launch(Dispatchers.IO) { other() }
        c.library.setLiked(song, liked)
        delay(700)
        // Signed in, a sync must see what was tapped before the row has it, whichever of the two is written first.
        val said = c.library.waitingLikes()[song.id]?.liked
        letGo.complete(Unit)
        if (c.settings.current.isLoggedIn) assertEquals("said before the row has it", liked, said)
        writes.join(); beside.join()
        withTimeoutOrNull(5_000) { while (db.songs().get(song.id)?.liked != liked) delay(20) }
        // A write still on its way would put the like back after that.
        delay(500)
        db.songs().get(song.id)!!
    }
}
