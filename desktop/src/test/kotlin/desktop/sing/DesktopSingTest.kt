package desktop.sing

import com.prism.music.R
import com.prism.music.data.model.Song
import com.prism.music.playback.sing.Separation
import com.prism.music.tr
import desktop.player.PlayerPrefs
import desktop.sing.SingTestAudio.waitFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Sing's separation on the desktop with made-up songs and no model (the quick way, the phone's own code), or a stand-in
 * engine that fails to load: what's written, how long, which way, and what the listener is told.
 */
class DesktopSingTest {
    private val dir: File = Files.createTempDirectory("sing-test").toFile()
    private val made = ArrayList<DesktopSing>()

    @After fun cleanUp() {
        made.forEach { it.close() }
        dir.deleteRecursively()
    }

    /**
     * The model is here but this computer was timed too slow for its networks (as the phone's SingPace decides), so
     * songs go the quick way, the phone's own code, and no network is ever loaded.
     */
    private val slowComputer = object : SingNetworks {
        override val available = true
        override fun load(way: Separation): Networks {
            check(way == Separation.QUICK) { "no network on a computer this slow" }
            return Networks(null, null, null)
        }
        override fun close() {}
    }

    private fun sing(audio: SongAudio, networks: SingNetworks = slowComputer, prefs: DesktopSing.Prefs = DesktopSing.Prefs()): DesktopSing {
        if (networks === slowComputer) File(dir, "sing").apply { mkdirs() }.resolve("pace.properties").writeText("FULL=0.05\nLIGHT=0.05\n")
        return DesktopSing(dir, audio, networks, prefs = { prefs }).also { made += it }
    }

    /** Song frames [from, from + n) of [id]'s vocals in [store], as one side. */
    private fun vocals(store: com.prism.music.playback.sing.StemStore, id: String, from: Long, n: Int): Pair<FloatArray, FloatArray> {
        val out = FloatArray(n * 2)
        store.reader(id)!!.use { it.read(from, n, out) }
        return FloatArray(n) { out[it * 2] } to FloatArray(n) { out[it * 2 + 1] }
    }

    private fun correlation(a: FloatArray, b: FloatArray): Double {
        var ab = 0.0; var aa = 0.0; var bb = 0.0
        for (i in a.indices) { ab += a[i] * b[i]; aa += a[i] * a[i]; bb += b[i] * b[i] }
        return ab / sqrt(aa * bb).coerceAtLeast(1e-12)
    }

    @Test fun theQuickWayTakesTheMiddleVoiceOutAtTheSongsOwnLengthAndRate() {
        val frames = 8L * SingTestAudio.RATE
        val audio = SingTestAudio.FakeAudio { SingTestAudio.mixed(frames) }
        val s = sing(audio)
        val song = SingTestAudio.song()
        assertEquals("too slow for the networks: the quick way", Separation.QUICK, s.method.value)
        s.setOn(true)
        s.prepare(listOf(song))
        waitFor(what = "the quick pass") { s.quickStore.complete(song.id) }
        val meta = s.quickStore.meta(song.id)!!
        assertEquals("kept at the decks' rate", 48_000, meta.rate)
        assertTrue("as long as the song (${meta.totalFrames})", abs(meta.totalFrames - frames) <= 2)
        assertEquals(Separation.QUICK.name, meta.method)
        assertEquals("the quick way is all there is here", DesktopSing.Status.Quick, s.status(song.id))
        // Mid-song (away from the edges), what was kept follows the voice and not the side tones.
        val from = 3L * SingTestAudio.RATE
        val n = 2 * SingTestAudio.RATE
        val (l, r) = vocals(s.quickStore, song.id, from, n)
        val voice = FloatArray(n) { SingTestAudio.voice(from + it) }
        val side = FloatArray(n) { SingTestAudio.backing(from + it).first - SingTestAudio.backing(from + it).second }
        assertTrue("left follows the voice: ${correlation(l, voice)}", correlation(l, voice) > 0.8)
        assertTrue("right follows the voice: ${correlation(r, voice)}", correlation(r, voice) > 0.8)
        assertTrue("the side tones stay in the music: ${correlation(l, side)}", abs(correlation(l, side)) < 0.2)
        waitFor(what = "the song let go") { audio.closes >= 1 && s.progress.value.isEmpty() }
        assertEquals("fetched once", 1, audio.fetches)
        assertNull(s.problem.value)
    }

    @Test fun aSongAt44kHzIsKeptAtTheDecksRate() {
        val audio = SingTestAudio.FakeAudio { SingTestAudio.mixed(4L * 44_100, 44_100) }
        val s = sing(audio)
        val song = SingTestAudio.song("madeup44")
        s.setOn(true)
        s.prepare(listOf(song))
        waitFor(what = "the quick pass") { s.quickStore.complete(song.id) }
        val meta = s.quickStore.meta(song.id)!!
        assertEquals(48_000, meta.rate)
        assertTrue("4 s at 48 kHz (${meta.totalFrames})", abs(meta.totalFrames - 4L * 48_000) <= 2)
    }

    @Test fun aMonoSongPlaysAsItIsAndTheListenerIsTold() {
        val s = sing(SingTestAudio.FakeAudio { SingTestAudio.mono(4L * SingTestAudio.RATE) })
        val song = SingTestAudio.song("madeupmono")
        s.setOn(true)
        s.prepare(listOf(song))
        waitFor(what = "the quick pass") { s.quickStore.complete(song.id) && s.progress.value.isEmpty() }
        assertEquals(tr(R.string.sing_mono_song), s.problem.value)
    }

    @Test fun anEngineThatWontLoadLeavesTheQuickWayAndSaysSo() {
        val failing = object : SingNetworks {
            var loads = 0
            override val available = true
            override fun load(way: Separation): Networks {
                if (way == Separation.QUICK) return Networks(null, null, null)
                loads++
                throw IllegalStateException("made-up engine failure")
            }
            override fun close() {}
        }
        val s = sing(SingTestAudio.FakeAudio { SingTestAudio.mixed(4L * SingTestAudio.RATE) }, failing)
        assertEquals("the model is there: the full way, untimed", Separation.FULL, s.method.value)
        val song = SingTestAudio.song("madeupfail")
        s.setOn(true)
        s.prepare(listOf(song))
        waitFor(what = "the engine's failure") { s.method.value == Separation.QUICK && s.problem.value != null }
        assertTrue(s.problem.value!!.startsWith(tr(R.string.sing_engine_didn_t_start)))
        assertTrue("the quick stand-in is there", s.quickStore.complete(song.id))
        assertFalse("no full engine this run", s.fullEngine)
        assertEquals("loaded once, not for every song", 1, failing.loads)
    }

    @Test fun nothingIsDoneWithSingOffUnlessSongsAreGotReadyAhead() {
        val audio = SingTestAudio.FakeAudio { SingTestAudio.mixed(2L * SingTestAudio.RATE) }
        val off = sing(audio)
        off.prepare(listOf(SingTestAudio.song("a")))
        Thread.sleep(300)
        assertEquals("off: nothing fetched", 0, audio.fetches)
        val ahead = sing(audio, prefs = DesktopSing.Prefs(alwaysReady = true))
        ahead.prepare(listOf(SingTestAudio.song("b")))
        waitFor(what = "the song got ready ahead") { ahead.quickStore.complete("b") }
    }

    @Test fun liveStreamsAndEpisodesArentSung() {
        val s = sing(SingTestAudio.FakeAudio { SingTestAudio.mixed(48_000) })
        assertFalse(s.canSing(Song("live1", "Made-up Station", isLive = true)))
        assertFalse(s.canSing(Song("ep1", "Made-up Episode", isEpisode = true)))
        assertTrue(s.canSing(SingTestAudio.song()))
    }

    @Test fun theLevelAndKeyStayInTheirRanges() {
        val s = sing(SingTestAudio.FakeAudio { SingTestAudio.mixed(48_000) })
        s.setLevel(1.7f); assertEquals(1f, s.levelNow)
        s.setLevel(-1f); assertEquals(0f, s.levelNow)
        s.setSemitones(9); assertEquals(6, s.semitones.value)
        s.setSemitones(-9); assertEquals(-6, s.semitones.value)
    }

    @Test fun whileSingIsOnSongsPlayInItsKeyAndOtherwiseInTheirOwn() {
        val s = sing(SingTestAudio.FakeAudio { SingTestAudio.mixed(48_000) })
        val picked = PlayerPrefs(semitones = 2)
        s.setSemitones(-3)
        assertEquals("off: the song pitch picked", 2, SingSetup.withSing(picked, s).semitones)
        s.setOn(true)
        assertEquals("on: Sing's key", -3, SingSetup.withSing(picked, s).semitones)
        assertEquals("no Sing", 2, SingSetup.withSing(picked, null).semitones)
    }

    @Test fun thePlayingSongsAndTheNextOnesStandInsComeFirst() {
        val quick = mutableSetOf<String>()
        val own = mutableSetOf<String>()
        fun next(ids: List<String>) = DesktopSing.nextPass(ids, { it in quick }, { it !in own })
        val ids = listOf("a", "b", "c")
        assertEquals("a" to true, next(ids)); quick += "a"
        assertEquals("b" to true, next(ids)); quick += "b"
        assertEquals("a" to false, next(ids)); own += "a"
        assertEquals("b" to false, next(ids)); own += "b"
        assertEquals("c" to true, next(ids)); quick += "c"
        assertEquals("c" to false, next(ids)); own += "c"
        assertNull(next(ids))
    }

    @Test fun theRoomForSungSongsIsKept() {
        val s = sing(SingTestAudio.FakeAudio { SingTestAudio.mixed(4L * SingTestAudio.RATE) }, prefs = DesktopSing.Prefs(roomMb = 0))
        s.setOn(true)
        s.prepare(listOf(SingTestAudio.song("x")))
        waitFor(what = "x done") { s.quickStore.complete("x") && s.progress.value.isEmpty() }
        s.prepare(listOf(SingTestAudio.song("y")))
        waitFor(what = "y done") { s.quickStore.complete("y") && s.progress.value.isEmpty() }
        assertFalse("x made room for y", s.quickStore.complete("x"))
        assertNotNull("y, the one in hand, stays", s.quickStore.meta("y"))
    }

    /** 1.9.1 review: closing the window during the download left Sing on the quick way till Prism started again. */
    @Test fun theBestWayIsChosenWhenTheModelComesThoughWhatAskedForItClosed() {
        val zip = java.io.ByteArrayOutputStream().also { o ->
            java.util.zip.ZipOutputStream(o).use { z ->
                for (n in listOf("x/vocals.fp16.onnx", "x/accompaniment.fp16.onnx")) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(ByteArray(1000) { 1 }); z.closeEntry() }
            }
        }.toByteArray()
        val asked = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            asked.countDown()
            go.await(10, java.util.concurrent.TimeUnit.SECONDS)
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK")
                .body(zip.toResponseBody("application/zip".toMediaType())).build()
        }.build()
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(zip).joinToString("") { "%02x".format(it) }
        val model = SingModel(dir, http, SingModel.SPLEETER.copy(sha256 = sha, bytes = zip.size.toLong()))
        val s = sing(SingTestAudio.FakeAudio { SingTestAudio.mixed(48_000) }, following { model.ready() })
        assertEquals("no model yet", Separation.QUICK, s.method.value)
        runBlocking {
            val window = launch(Dispatchers.IO) { s.downloadModel(model) }
            assertTrue(withContext(Dispatchers.IO) { asked.await(10, java.util.concurrent.TimeUnit.SECONDS) })
            window.cancelAndJoin()
        }
        go.countDown()
        waitFor(what = "the best way chosen") { s.method.value == Separation.FULL }
    }

    @Test fun switchingSingOnLooksAgainAtWhatThisComputerCanDo() {
        var here = false
        val s = sing(SingTestAudio.FakeAudio { SingTestAudio.mixed(48_000) }, following { here })
        here = true
        s.setOn(true)
        assertEquals(Separation.FULL, s.method.value)
    }

    /** Networks that are here when [ready] says so. */
    private fun following(ready: () -> Boolean) = object : SingNetworks {
        override val available get() = ready()
        override fun load(way: Separation) = Networks(null, null, null)
        override fun close() {}
    }

    /** 1.9.1 review: with Shuffle on, the song under the playing one was got ready, not the one that plays next. */
    @Test fun theNextSongIsTheOneThatPlaysNext() {
        val songs = listOf("a", "b", "c").map { SingTestAudio.song(it) }
        val s = desktop.player.PlayerState(queue = songs, index = 0)
        assertEquals(listOf("a", "b"), SingSetup.toPrepare(s).map { it.id })
        assertEquals(listOf("a", "c"), SingSetup.toPrepare(s.copy(shuffle = true, order = listOf(0, 2, 1))).map { it.id })
        assertEquals("the last one", listOf("b"), SingSetup.toPrepare(s.copy(index = 1, shuffle = true, order = listOf(0, 2, 1))).map { it.id })
        assertEquals("nothing playing", emptyList<String>(), SingSetup.toPrepare(desktop.player.PlayerState()).map { it.id })
    }

    /** Networks that note when they're closed, and whether the model's files were still there then. */
    private class Watched(private val model: SingModel? = null) : SingNetworks {
        @Volatile var closes = 0
        @Volatile var filesThereAtClose: Boolean? = null
        override val available = true
        override fun load(way: Separation) = Networks(null, null, null)
        override fun close() { closes++; if (filesThereAtClose == null) filesThereAtClose = model?.ready() }
    }

    @Test fun closingSingClosesTheEngine() {
        val nets = Watched()
        val s = DesktopSing(dir, SingTestAudio.FakeAudio { SingTestAudio.mixed(48_000) }, nets)
        s.close()
        assertTrue("the engine was closed (${nets.closes})", nets.closes >= 1)
    }

    @Test fun removingTheModelLetsGoOfTheEngineBeforeItsFilesGo() {
        val model = SingModel(dir, okhttp3.OkHttpClient(), base = "http://127.0.0.1:9")
        model.dir.mkdirs()
        File(model.dir, "vocals.fp16.onnx").writeText("made-up")
        File(model.dir, ".ready").writeText("x")
        assertTrue(model.ready())
        val nets = Watched(model)
        val s = DesktopSing(dir, SingTestAudio.FakeAudio { SingTestAudio.mixed(48_000) }, nets).also { made += it }
        s.setOn(true)
        kotlinx.coroutines.runBlocking { s.removeModel(model) }
        assertEquals("closed while its files were still there", true, nets.filesThereAtClose)
        assertFalse("the model is gone", model.ready())
        assertFalse("Sing is off", s.onNow)
    }
}
