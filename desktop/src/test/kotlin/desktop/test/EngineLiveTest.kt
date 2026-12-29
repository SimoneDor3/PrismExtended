package desktop.test

import android.content.Context
import com.prism.music.data.db.MemoryLyricsDao
import com.prism.music.data.innertube.InnerTube
import com.prism.music.data.innertube.SearchFilter
import com.prism.music.data.innertube.YouTubeMusic
import com.prism.music.data.lyrics.LyricsRepository
import com.prism.music.data.model.SongItem
import com.prism.music.data.prefs.LyricsSource
import com.prism.music.data.stream.PlayerJsSolver
import com.prism.music.data.stream.StreamResolver
import desktop.net.StreamHttp
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category

/** The spike's checks as tests: Prism's own engine on the desktop JVM against the real services. No lyric text is kept. */
@Category(LiveNetwork::class)
class EngineLiveTest {
    private val net = StreamHttp()
    private val settings = TestSettings.fresh()
    private val inner = InnerTube(net.http, { settings.current })
    private val ytm = YouTubeMusic(inner)

    private fun firstSong(q: String) = runBlocking { ytm.search(q, SearchFilter.SONGS).items.filterIsInstance<SongItem>().first().song }

    @Test fun searchFindsSongs() {
        assertTrue(firstSong("Dua Lipa Levitating").title.isNotBlank())
    }

    @Test fun resolvesAStreamAndFetchesItThroughPrismsInterceptor() {
        val song = firstSong("Daft Punk Get Lucky")
        val resolver = StreamResolver(Context(), net.http, settings, inner).also { net.resolver = it }
        val s = resolver.resolve(song.id)
        assertTrue(s.itag in setOf(249, 250, 251, 140, 141, 774))
        net.streamHttp.newCall(Request.Builder().url(s.audioUrl).header("Range", "bytes=0-65535").build()).execute().use {
            assertTrue("HTTP ${it.code}", it.isSuccessful)
            assertEquals(65536, it.body.bytes().size)
        }
    }

    @Test fun solvesThePlayerJsWithTheDefaultEngine() {
        System.clearProperty("prism.js") // the shipped default (V8) must solve on its own
        val solver = PlayerJsSolver(Context(), net.http)
        val (id, _) = solver.currentPlayer()
        val (sig, n) = solver.solve(id, "A".repeat(100), "ZdZIqFPQK-Ty8wId")
        assertNotNull(sig); assertNotNull(n)
        assertTrue(n != "ZdZIqFPQK-Ty8wId")
        solver.close()
    }

    /** I419: today's player, prepared once and kept, solves the same from the kept copy in a context without EJS. */
    @Test fun theKeptPlayerSolvesAsTheOnePreparedJustNow() {
        val dir = java.nio.file.Files.createTempDirectory("player-js").toFile()
        try {
            fun solver(kept: Boolean) = PlayerJsSolver(net.http, desktop.core.V8JsEngine(), if (kept) com.prism.music.data.stream.KeptPlayers(dir) else null)
            val sig = ("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789").repeat(2).take(106)
            val fresh = solver(kept = false).let { s -> s.solve(s.currentPlayer().first, sig, "ZdZIqFPQK-Ty8wId").also { s.close() } }
            val first = solver(kept = true).let { s -> s.solve(s.currentPlayer().first, sig, "ZdZIqFPQK-Ty8wId").also { s.close() } }
            assertEquals(1, dir.listFiles()!!.size)
            val started = System.nanoTime()
            val again = solver(kept = true).let { s -> s.solve(s.currentPlayer().first, sig, "ZdZIqFPQK-Ty8wId").also { s.close() } }
            println("kept player: ${(System.nanoTime() - started) / 1_000_000} ms with the id looked up, ${dir.listFiles()!!.single().length()} bytes")
            assertEquals(fresh, first)
            assertEquals(fresh, again)
            assertTrue(fresh.first != sig && fresh.second != "ZdZIqFPQK-Ty8wId")
        } finally { dir.deleteRecursively() }
    }

    @Test fun lyricsFromAWordSyncedAndALineSyncedSource() = runBlocking {
        val song = firstSong("Dua Lipa Levitating")
        val repo = LyricsRepository(net.http, MemoryLyricsDao(), ytm, { settings.current })
        val word = repo.fetch(song, LyricsSource.LYRICSPLUS)
        val line = repo.fetch(song, LyricsSource.LRCLIB)
        assertTrue(word?.wordSynced == true)
        assertTrue(line?.synced == true)
    }
}
