package com.prism.music.data.canvas

import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The remembered cover lookups: the index stays in bounds, and a source's trouble isn't remembered as "no cover". */
class CanvasIndexTest {
    @get:Rule val tmp = TemporaryFolder()
    private var asked = 0

    private fun repo(code: Int) = CanvasRepository(OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        asked++
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fake").body("".toResponseBody()).build()
    }).build())

    /** A saved cover being the oldest entry used to stop all dropping: the index grew without end. */
    @Test fun aSavedCoverDoesNotStopTheOldOnesGoing() {
        val now = System.currentTimeMillis()
        val file = tmp.newFile("canvas.json")
        file.writeText((0 until 3_005).joinToString(",", "{", "}") { "\"s$it\":{\"at\":$now}" })
        val repo = repo(404)
        repo.setSaved(Song("s0", "Kept", listOf(ArtistRef("A"))), true)
        repo.useIndex(file)
        val until = System.currentTimeMillis() + 10_000
        while (repo.indexSize == 0 && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(3_000, repo.indexSize)
    }

    @Test fun nothingFoundWhileASourceIsDownIsAskedAgain() = runBlocking {
        val repo = repo(503)
        val song = Song("song1", "Dai Dai", listOf(ArtistRef("Shakira")))
        assertNull(repo.prismCoverFor(song))
        val first = asked
        assertNull(repo.prismCoverFor(song))
        assertTrue("asked again", asked > first)
    }
}
