package desktop.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.junit4.createComposeRule
import desktop.offline.OfflineCovers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** The covers kept in memory (a budget of bytes) and on the disk (across restarts), and their sizes (1.9.1 PC2, PC4, W6). */
class CoverCacheTest {
    @get:Rule val tmp = TemporaryFolder()
    @get:Rule val rule = createComposeRule()

    @After fun tearDown() { OfflineCovers.installed = null }

    private val asked = CopyOnWriteArrayList<String>()
    /** What the made-up picture server answers: a picture, null for "not found"; offline throws. */
    private var answer: (String) -> ByteArray? = { png(64, 64) }
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url.toString()
        asked += url
        val body = answer(url)
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (body == null) 404 else 200).message("made up")
            .body((body ?: ByteArray(0)).toResponseBody("image/png".toMediaType())).build()
    }.build()

    private fun png(w: Int, h: Int, color: Int = 0xFF3366CC.toInt()): ByteArray = Surface.makeRasterN32Premul(w, h).use { s ->
        s.canvas.clear(color)
        s.makeImageSnapshot().use { it.encodeToData(EncodedImageFormat.PNG)!!.bytes }
    }

    private fun DesktopImageLoader.get(url: String, px: Int? = null) = runBlocking { load(url, maxPx = px) }
    private val google = "https://lh3.googleusercontent.com/made-up=w120-h120-l90-rj"

    // ---- memory ----

    @Test fun memoryStaysUnderItsBudgetAndTheOldestGoFirst() {
        val one = 100 * 100 * 4L
        val cache = BitmapCache(one * 3)
        listOf("a", "b", "c").forEach { cache[it] = ImageBitmap(100, 100) }
        assertEquals(one * 3, cache.bytes)
        assertNotNull(cache["a"]) // Used again: "b" is the oldest now.
        cache["d"] = ImageBitmap(100, 100)
        assertEquals(listOf("c", "a", "d"), cache.keys)
        assertEquals(one * 3, cache.bytes)
        cache["e"] = ImageBitmap(200, 100) // As large as two.
        assertEquals(listOf("d", "e"), cache.keys)
        cache["d"] = ImageBitmap(50, 50) // In place of the old one, not beside it.
        assertEquals(one * 2 + 50 * 50 * 4, cache.bytes)
        cache["huge"] = ImageBitmap(400, 400) // Over the budget alone: not kept, and nothing goes for it.
        assertEquals(listOf("e", "d"), cache.keys)
    }

    @Test fun theLoaderKeepsItsPicturesUnderTheBudget() {
        answer = { png(128, 128) }
        val budget = 128 * 128 * 4L * 5
        val loader = DesktopImageLoader(http, memoryBytes = budget)
        repeat(20) { assertNotNull(loader.get("https://covers.test/$it.png")) }
        assertEquals(budget, loader.memory.bytes)
        assertEquals((15..19).map { "https://covers.test/$it.png@1200" }, loader.memory.keys)
    }

    @Test fun trimLetsThePicturesGoAndTheyComeBackFromTheDisk() {
        val loader = DesktopImageLoader(http, cacheDir = tmp.newFolder("covers"))
        val first = loader.get("https://covers.test/a.png")
        assertSame(first, loader.get("https://covers.test/a.png"))
        loader.trim()
        assertEquals(0L, loader.memory.bytes)
        assertEquals(emptyList<String>(), loader.memory.keys)
        assertNotNull(loader.get("https://covers.test/a.png"))
        assertEquals("from the disk, not the network", 1, asked.size)
    }

    /** The account's picture isn't a cover: nothing of it stays on the computer after signing out. */
    @Test fun theAccountsPictureIsNeverWrittenToTheDisk() {
        val dir = tmp.newFolder("covers")
        val loader = DesktopImageLoader(http, cacheDir = dir)
        assertNotNull(runBlocking { loader.load(google, maxPx = 128, onDisk = false) })
        assertEquals(emptyList<String>(), dir.list().orEmpty().toList())
        assertNotNull(loader.get(google, 128).also { loader.trim() })
        loader.get(google, 128)
        assertEquals("a cover still is", 1, dir.list().orEmpty().size)
    }

    @Test fun theSameCoverAskedForAtOnceIsFetchedOnce() {
        answer = { Thread.sleep(200); png(64, 64) }
        val loader = DesktopImageLoader(http)
        val got = runBlocking(kotlinx.coroutines.Dispatchers.Default) {
            List(6) { async { loader.load(google, maxPx = 256) } }.awaitAll()
        }
        assertEquals(1, asked.size)
        got.forEach { assertSame(got[0], it); assertNotNull(it) }
    }

    /** A virus scanner holding a cover open for a moment doesn't cost it its place. */
    @Test fun aCoverThatCantBeReadJustNowIsKept() {
        val dir = tmp.newFolder("covers")
        val disk = CoverDiskCache(dir, 1_000_000)
        disk.write(google, png(64, 64))
        val file = disk.fileFor(google)
        java.io.RandomAccessFile(file, "rw").use { open ->
            open.channel.lock().use { assertNull(disk.read(google, 1_000_000)) }
        }
        assertTrue(file.exists())
        assertNotNull(disk.read(google, 1_000_000))
    }

    @Test fun aSignInPageIsNeverKeptAsADownloadedSongsCover() {
        val covers = OfflineCovers(tmp.newFolder("offline"), http)
        answer = { "<html>Sign in to this Wi-Fi</html>".toByteArray() }
        covers.save(google)
        assertNull(covers.fileFor(google))
        answer = { png(640, 640) }
        covers.save(google)
        assertNotNull(covers.fileFor(google))
    }

    /** The accent from the cover, as the player asks for it: a downloaded song's has one offline too. */
    @Test fun aDownloadedSongsColorsAreThereOffline() {
        OfflineCovers(tmp.newFolder("offline"), http).also { OfflineCovers.installed = it; answer = { png(640, 640) }; it.save(google) }
        answer = { throw IOException("offline") }
        val song = com.prism.music.data.model.Song("s1", "One", thumbnail = google)
        var color: androidx.compose.ui.graphics.Color? = null
        val loader = DesktopImageLoader(http)
        rule.setContent { color = desktop.ui.theme.rememberArtworkColor(song, com.prism.music.data.prefs.AppSettings(), loader) }
        rule.waitUntil(5_000) { color != null }
    }

    @Test fun hidingTheWindowLetsThePicturesGo() {
        val loader = DesktopImageLoader(http)
        loader.get("https://covers.test/a.png")
        var hidden by mutableStateOf(false)
        rule.setContent { TrimCoversWhenHidden(loader) { hidden } }
        rule.waitForIdle()
        assertTrue("kept while the window shows", loader.memory.bytes > 0)
        hidden = true
        rule.waitUntil(5_000) { loader.memory.bytes == 0L }
        // Back, and hidden again: it goes again.
        hidden = false
        rule.waitForIdle()
        loader.get("https://covers.test/a.png")
        hidden = true
        rule.waitUntil(5_000) { loader.memory.bytes == 0L }
    }

    // ---- sizes ----

    @Test fun aLargePictureIsScaledDownToItsSlot() {
        answer = { png(1400, 1400) }
        val loader = DesktopImageLoader(http)
        val row = loader.get("https://covers.test/a.png", 128)!!
        assertEquals(128 to 128, row.width to row.height)
        assertEquals("the same picture", 0xFF3366CC.toInt(), row.toPixelMap()[64, 64].toArgb())
        assertEquals("with no size given", 1200, loader.get("https://covers.test/a.png")!!.width)
        assertEquals("each size on its own", 640, loader.get("https://covers.test/a.png", 640)!!.width)
    }

    @Test fun scalingKeepsTheShapeAndFillsTheSlot() {
        val loader = DesktopImageLoader(http)
        answer = { png(1280, 720) }
        loader.get("https://covers.test/wide.png", 256)!!.let { assertEquals(455 to 256, it.width to it.height) }
        answer = { png(4000, 100) }
        loader.get("https://covers.test/strip.png", 256)!!.let { assertEquals("a strip is held by its length", 512 to 13, it.width to it.height) }
        answer = { png(90, 60) }
        loader.get("https://covers.test/small.png", 256)!!.let { assertEquals("never scaled up", 90 to 60, it.width to it.height) }
    }

    @Test fun slotsShareAFewSizes() {
        assertEquals(listOf(128, 128, 256, 384, 640, 1200, 1200), listOf(44, 128, 158, 300, 420, 900, 3000).map(CoverSizes::step))
    }

    @Test fun onlyGooglesLinksAreAskedForAtAnotherSize() {
        fun at256(url: String) = CoverSizes.sized(url, 256)
        assertEquals("https://lh3.googleusercontent.com/x=w256-h256-l90-rj", at256("https://lh3.googleusercontent.com/x=w60-h60-l90-rj"))
        assertEquals("https://lh3.googleusercontent.com/x=w256-h256-l90-rj", at256("https://lh3.googleusercontent.com/x=w120-h120"))
        assertEquals("https://yt3.ggpht.com/x=w256-h256-l90-rj", at256("https://yt3.ggpht.com/x=s88-c-k-c0x00ffffff-no-rj"))
        for (same in listOf(
            "https://i.ytimg.com/vi/made-up/hqdefault.jpg?sqp=abc", "https://i.ytimg.com/vi/made-up/maxresdefault.jpg",
            "https://music.youtube.com/image/mixart?r=abc", "https://covers.test/a.png", "file:C:/covers/googleusercontent.com=w60-h60",
            "https://evil.example/googleusercontent.com/x=w60-h60", "https://googleusercontent.com.evil.example/x=w60-h60",
        )) assertEquals(same, at256(same))
    }

    @Test fun aFileIsReadFromTheDiskAndScaled() {
        val file = File(tmp.root, "own.png").apply { writeBytes(png(1000, 1000)) }
        val dir = tmp.newFolder("covers")
        assertEquals(256, DesktopImageLoader(http, cacheDir = dir).get("file:" + file.path, 256)!!.width)
        assertEquals(0, asked.size)
        assertEquals("not kept twice", 0, dir.list()!!.size)
    }

    @Test fun whenTheSizedLinkIsNotThereTheGivenOneIsUsed() {
        answer = { if (it == google) png(120, 120) else null }
        val dir = tmp.newFolder("covers")
        assertEquals(120, DesktopImageLoader(http, cacheDir = dir).get(google, 256)!!.width)
        assertEquals(listOf(CoverSizes.sized(google, 256), google), asked.toList())
        assertNotNull(DesktopImageLoader(http, cacheDir = dir).get(google, 256))
        assertEquals("kept, so neither is asked again", 2, asked.size)
    }

    // ---- downloaded songs' covers ----

    @Test fun aDownloadedSongsCoverIsKeptSharpAndShowsOffline() {
        answer = { png(if ("w640" in it) 640 else 120, if ("w640" in it) 640 else 120) }
        val covers = OfflineCovers(tmp.newFolder("offline"), http).also { OfflineCovers.installed = it }
        covers.save(google)
        assertEquals(listOf(CoverSizes.sized(google, 640)), asked.toList())
        answer = { throw IOException("offline") }
        assertEquals(640, DesktopImageLoader(http).get(google, 640)!!.width)
        assertEquals("no network needed", 1, asked.size)
    }

    @Test fun aSmallKeptCoverIsTheFallbackOffline() {
        val dir = tmp.newFolder("offline")
        File(dir, OfflineCovers.nameOf(google)).writeBytes(png(120, 120)) // Kept by 1.9.0.
        OfflineCovers.installed = OfflineCovers(dir, http)
        answer = { throw IOException("offline") }
        assertEquals(120, DesktopImageLoader(http).get(google, 256)!!.width)
        assertEquals("asked once, not for each size", 1, asked.size)
        answer = { png(256, 256) }
        assertEquals("sharp once there's a network", 256, DesktopImageLoader(http).get(google, 256)!!.width)
    }

    // ---- the disk ----

    @Test fun aCoverIsFetchedOnceAcrossRestarts() {
        answer = { png(256, 256) }
        val dir = File(tmp.root, "data/cache/covers") // Not there yet.
        assertNotNull(DesktopImageLoader(http, cacheDir = dir).get(google, 256))
        answer = { throw IOException("offline") }
        assertEquals(256, DesktopImageLoader(http, cacheDir = dir).get(google, 256)!!.width)
        assertEquals(1, asked.size)
        val names = dir.list()!!.toList()
        assertEquals(1, names.size)
        assertTrue("a hash, nothing from the link: $names", Regex("[0-9a-f]{64}\\.img").matches(names.single()))
    }

    @Test fun withNoFolderNothingIsWritten() {
        val loader = DesktopImageLoader(http)
        assertNull(loader.disk)
        loader.get("https://covers.test/a.png"); loader.trim(); loader.get("https://covers.test/a.png")
        assertEquals(2, asked.size)
    }

    @Test fun theDiskStaysUnderItsCapAndTheOldestGoFirst() {
        val dir = tmp.newFolder("covers")
        val disk = CoverDiskCache(dir, 300)
        for (u in listOf("a", "b", "c")) disk.write(u, ByteArray(100) { 1 })
        assertNotNull(disk.read("a", 1000)) // Used again: "b" is the oldest now.
        disk.write("d", ByteArray(150) { 1 })
        assertEquals(listOf(true, false, false, true), listOf("a", "b", "c", "d").map { disk.fileFor(it).exists() })
        assertEquals(250L, disk.bytes)
        disk.write("a", ByteArray(40) { 2 }) // In place of the old one.
        assertEquals(190L, disk.bytes)
        disk.write("huge", ByteArray(301)) // Over the cap alone: not kept, and nothing goes for it.
        assertFalse(disk.fileFor("huge").exists())
        assertEquals(190L, dir.listFiles()!!.sumOf { it.length() })
    }

    @Test fun theCapHoldsAfterARestartByTheFilesTimes() {
        val dir = tmp.newFolder("covers")
        CoverDiskCache(dir, 1000).let { d ->
            listOf("old", "older", "new").forEach { d.write(it, ByteArray(100)) }
            val now = System.currentTimeMillis()
            d.fileFor("older").setLastModified(now - 9 * 3_600_000)
            d.fileFor("old").setLastModified(now - 5 * 3_600_000)
            d.fileFor("new").setLastModified(now - 2 * 3_600_000)
        }
        val notOurs = File(dir, "readme.txt").apply { writeText("not a cover") }
        val left = File(dir, "cover1.tmp").apply { writeText("half") }
        val again = CoverDiskCache(dir, 200)
        assertEquals(200L, again.bytes)
        assertEquals(listOf(false, true, true), listOf("older", "old", "new").map { again.fileFor(it).exists() })
        assertFalse("a crash's leftover goes", left.exists())
        assertTrue(notOurs.exists())
        // Reading marks it as used for the next start.
        again.read("old", 1000)
        assertTrue(again.fileFor("old").lastModified() > again.fileFor("new").lastModified())
    }

    @Test fun aDamagedFileIsFetchedAgain() {
        answer = { png(256, 256) }
        val dir = tmp.newFolder("covers")
        DesktopImageLoader(http, cacheDir = dir).get(google, 256)
        val file = dir.listFiles()!!.single()
        val good = file.readBytes()
        for (bad in listOf("not a picture".toByteArray(), ByteArray(0), good.copyOf(20))) {
            file.writeBytes(bad)
            asked.clear()
            assertNotNull(DesktopImageLoader(http, cacheDir = dir).get(google, 256))
            assertEquals(1, asked.size)
            assertArrayEquals("put right", good, file.readBytes())
        }
        // One that grew past what a picture may be isn't read into memory.
        file.writeBytes(ByteArray(2_000))
        val disk = CoverDiskCache(dir, 10_000)
        assertNull(disk.read(CoverSizes.sized(google, 256), 1_000))
        assertFalse(file.exists())
        assertEquals(0L, disk.bytes)
    }

    @Test fun whatIsNotAPictureIsNotKept() {
        answer = { "<html>sign in</html>".toByteArray() }
        val dir = tmp.newFolder("covers")
        assertNull(DesktopImageLoader(http, cacheDir = dir).get("https://covers.test/a.png"))
        assertEquals(0, dir.list()!!.size)
    }

    @Test fun aFolderThatCantBeWrittenOnlyMeansNotKept() {
        val notAFolder = tmp.newFile("covers")
        assertNotNull(DesktopImageLoader(http, cacheDir = notAFolder).get("https://covers.test/a.png"))
        assertTrue(notAFolder.isFile)
    }

    @Test fun manyAtOnceKeepTheCapAndTheCount() {
        val dir = tmp.newFolder("covers")
        val disk = CoverDiskCache(dir, 5_000)
        val threads = (0 until 8).map { t ->
            Thread { repeat(60) { i -> disk.write("u${(i + t) % 25}", ByteArray(300)); disk.read("u${i % 25}", 1_000) } }.also { it.start() }
        }
        threads.forEach { it.join() }
        assertTrue("${disk.bytes}", disk.bytes <= 5_000)
        assertEquals(dir.listFiles()!!.sumOf { it.length() }, disk.bytes)
    }
}
