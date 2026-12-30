package com.prism.music

import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.OfflineLibrary
import com.prism.music.data.PrismAccount
import com.prism.music.data.model.CollectionKind
import com.prism.music.data.model.CollectionPage
import com.prism.music.data.model.Song
import com.prism.music.ui.screens.LiveCollection
import com.prism.music.ui.screens.keepForOffline
import com.prism.music.ui.screens.removeSongsFromPlaylist
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** 1.9.1 audit: the kept offline copy, a half-failed removal, and "Bring over" cut off part-way. */
@RunWith(RobolectricTestRunner::class)
class CollectionKeptCopyTest {
    private val songs = (1..5).map { Song("song000000$it", "Song $it") }
    private fun page(list: List<Song>, token: String? = null) =
        CollectionPage("PLkept", CollectionKind.PLAYLIST, "Kept", "", thumbnail = null, songs = list, continuation = token)

    @Test fun aCutShortListKeepsTheFullerCopyOnThePhone() = runBlocking {
        val offline = OfflineLibrary(ApplicationProvider.getApplicationContext())
        offline.savePage("PLkept", page(songs))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val live = LiveCollection(page(songs.take(2), "next"), scope, { throw IOException("offline") }, retryDelayMs = 0L)
            live.loadingMore.first { !it }
            keepForOffline(offline, "PLkept", live)
            assertEquals(5, offline.page("PLkept")!!.songs.size)
            // With nothing fuller kept, what did load is still kept.
            keepForOffline(offline, "PLfirst", live)
            assertEquals(2, offline.page("PLfirst")!!.songs.size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun aFailedRemovalDoesNotDropPagesThatArrivedMeanwhile() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val shown = MutableStateFlow(songs.take(3))
            val gate = CompletableDeferred<Unit>()
            val job = removeSongsFromPlaylist(
                scope, shown, songs.associate { it.id to "slot" }, listOf(songs[0], songs[1]),
                remove = { id, _ -> gate.await(); if (id == songs[1].id) throw IOException("no") },
                onDone = { _, _ -> },
            )
            shown.value = shown.value + songs.drop(3)
            gate.complete(Unit)
            job.join()
            assertEquals(songs.drop(1), shown.value)
        } finally {
            scope.cancel()
        }
    }
}
