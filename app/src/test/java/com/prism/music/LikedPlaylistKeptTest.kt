package com.prism.music

import android.app.Application
import android.content.Context
import com.prism.music.data.db.SongEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 1.9.1 audit (dataAa B10, B11): the playlist kept in step with Liked songs is the one Prism knows, and only while it's on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LikedPlaylistKeptTest {
    private val net = FakeAccountNet()
    private val made = lazy { TestHooks.network = net.interceptor; AppContainer(RuntimeEnvironment.getApplication()) }
    private val c by made
    private val prefs get() = RuntimeEnvironment.getApplication().getSharedPreferences("liked_playlist", Context.MODE_PRIVATE)

    @After fun close() { TestHooks.network = null; made.closeAfterTest() }

    private fun song(n: Int) = "s%010d".format(n)

    private suspend fun signInWithLikes(count: Int) {
        c.settings.saveAccount("SAPISID=made-up; __Secure-3PAPISID=made-up", "visitor", "user||")
        until("signed in") { c.settings.current.isLoggedIn }
        c.db.songs().upsertAll((1..count).map { SongEntity(song(it), "Song $it", "Artist", null, null, null, 200, null, liked = true, likedAt = it.toLong()) })
        until("likes are in") { c.library.liked.value.size == count && c.library.likedIds.value.size == count }
    }

    /** Made on the account, but filling it failed: Prism forgot it, and trying again made a second one. */
    @Test fun aPlaylistThatCouldntBeFilledIsStillKnown() = runBlocking {
        var busy = true
        net.answer = { endpoint, _, _ ->
            when (endpoint) {
                "playlist/create" -> 200 to """{"playlistId":"PLmadeup"}"""
                "browse/edit_playlist" -> if (busy) 500 to "{}" else 200 to """{"status":"STATUS_SUCCEEDED","playlistEditResults":[]}"""
                else -> null
            }
        }
        signInWithLikes(60)
        assertEquals("PLmadeup", c.likedPlaylist.create("Liked in Prism", "PRIVATE").getOrNull())
        assertEquals("PLmadeup", c.likedPlaylist.playlistId.value)
        assertEquals("PLmadeup", prefs.getString("id", null))
        assertNotNull("it says the songs didn't all go in", c.likedPlaylist.lastError.value)
        // The rest goes in with the next sync.
        val before = net.bodies("browse/edit_playlist").size
        busy = false
        c.likedPlaylist.sync()
        val sent = net.bodies("browse/edit_playlist").drop(before).joinToString()
        assertTrue("the ten newest likes", (51..60).all { song(it) in sent })
        assertEquals(60, prefs.getStringSet("ids", emptySet())!!.size)
        assertNull(c.likedPlaylist.lastError.value)
    }

    /** Turned off (or signed out) while it synced: the end of the sync turned it on again. */
    @Test fun oneLetGoOfDuringASyncStaysGone() = runBlocking {
        prefs.edit().putString("id", "PLmadeup").putString("title", "Liked in Prism").putStringSet("ids", setOf(song(1))).commit()
        val held = FakeAccountNet.Held()
        net.answer = { endpoint, _, _ ->
            if (endpoint == "browse/edit_playlist") { held.here(); 200 to """{"status":"STATUS_SUCCEEDED","playlistEditResults":[]}""" } else null
        }
        signInWithLikes(2)
        val sync = async(Dispatchers.Default) { c.likedPlaylist.sync() }
        until("adding the new like") { held.reached.count == 0L }
        c.likedPlaylist.forget()
        held.go.countDown()
        sync.await()
        assertNull(c.likedPlaylist.playlistId.value)
        assertNull(prefs.getString("id", null))
    }
}
