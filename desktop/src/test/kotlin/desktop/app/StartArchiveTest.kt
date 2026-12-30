package desktop.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch

/** PC1 (1.9.1): the class archive Prism makes for its next start. Nothing here starts Java or Prism: the maker is a fake. */
class StartArchiveTest {
    @get:Rule val tmp = TemporaryFolder()
    private val folder by lazy { File(tmp.root, "Prism/start") }
    private val archive get() = File(folder, StartArchive.NAME)

    private class Fake(var makes: Boolean = true, var works: Boolean = true, val onMake: (File) -> Unit = {}) : StartArchive.Maker {
        var made = 0
        var listSeen: String? = null
        override fun make(folder: File, list: String, out: String): Boolean {
            made++
            listSeen = File(folder, list).readText()
            // What Java does: the file is there, read-only.
            File(folder, out).apply { writeText("archive $made"); setWritable(false) }
            onMake(folder)
            return makes
        }
        override fun works(folder: File, archive: String) = works
    }

    private fun archiveOf(maker: Fake, build: String = "1.9.1 a", inUse: Boolean = false, free: Long = 50_000_000_000, log: (String) -> Unit = {}) =
        StartArchive(folder, build, { inUse }, maker, { "java/lang/Object id: 0\r\njava/lang/String id: 1\r\n".toByteArray() }, { free }, log)

    private fun StartArchive.keepNow() = runBlocking { keep({ true }) }
    private fun names() = folder.list().orEmpty().toSortedSet()

    @Test fun madeOnceAndOnlyTheFinishedFileIsLeft() {
        val maker = Fake()
        assertEquals(StartArchive.Outcome.MADE, archiveOf(maker).keepNow())
        assertEquals("archive 1", archive.readText())
        assertEquals("java/lang/Object id: 0\njava/lang/String id: 1\n", maker.listSeen)
        assertEquals(sortedSetOf(StartArchive.NAME, StartArchive.STATE), names())
        // The next start uses it: nothing is made again.
        assertEquals(StartArchive.Outcome.IN_USE, archiveOf(maker, inUse = true).keepNow())
        assertEquals(1, maker.made)
    }

    @Test fun aNewVersionsTakesTheOldOnesPlace() {
        val maker = Fake()
        archiveOf(maker).keepNow()
        archive.setWritable(false) // as Java leaves it
        assertEquals(StartArchive.Outcome.MADE, archiveOf(maker, build = "1.9.2 b").keepNow())
        assertEquals("archive 2", archive.readText())
        assertEquals(1, folder.listFiles()!!.count { it.name.endsWith(".jsa") })
    }

    @Test fun oneThatCantBeMadeOrDoesntWorkNeverGetsTheName() {
        for (maker in listOf(Fake(makes = false), Fake(works = false), Fake(onMake = { File(it, StartArchive.NEW).apply { setWritable(true); writeBytes(ByteArray(0)) } }))) {
            folder.deleteRecursively()
            assertEquals(StartArchive.Outcome.FAILED, archiveOf(maker).keepNow())
            assertEquals(sortedSetOf(StartArchive.STATE), names())
        }
    }

    @Test fun triedThreeTimesForAVersionThenLeftAlone() {
        val maker = Fake(works = false)
        repeat(5) { archiveOf(maker).keepNow() }
        assertEquals(StartArchive.TRIES, maker.made)
        assertEquals(StartArchive.Outcome.GAVE_UP, archiveOf(maker).keepNow())
        // The next version tries again.
        maker.works = true
        assertEquals(StartArchive.Outcome.MADE, archiveOf(maker, build = "1.9.2 b").keepNow())
    }

    @Test fun notMadeWhereItsTriesCantBeKept() {
        // Its place is taken by a folder: nothing can be written there, so every start would count as the first.
        File(folder, StartArchive.STATE).mkdirs()
        val maker = Fake(works = false)
        repeat(3) { assertEquals(StartArchive.Outcome.FAILED, archiveOf(maker).keepNow()) }
        assertEquals(0, maker.made)
    }

    @Test fun nothingIsWrittenWithoutRoomOnTheDisk() {
        val maker = Fake()
        assertEquals(StartArchive.Outcome.NO_ROOM, archiveOf(maker, free = StartArchive.KEEP_FREE + StartArchive.ROOM - 1).keepNow())
        assertEquals(0, maker.made)
        assertEquals(sortedSetOf<String>(), names())
    }

    @Test fun anOldVersionsArchiveDoesntStayWhenThereIsNoNewOne() {
        fun old() { folder.mkdirs(); archive.writeText("old"); archive.setWritable(false) }
        old(); archiveOf(Fake(works = false), build = "1.9.2 b").keepNow(); assertFalse(archive.exists())
        old(); archiveOf(Fake(), build = "1.9.2 b", free = 0).keepNow(); assertFalse(archive.exists())
        repeat(2) { archiveOf(Fake(works = false), build = "1.9.2 b").keepNow() }
        old(); assertEquals(StartArchive.Outcome.GAVE_UP, archiveOf(Fake(), build = "1.9.2 b").keepNow()); assertFalse(archive.exists())
    }

    @Test fun waitsUntilPrismIsQuiet() = runBlocking {
        val maker = Fake()
        var asked = 0
        val outcome = async(Dispatchers.Default) { archiveOf(maker).keep(calm = { assertEquals(0, maker.made); ++asked > 3 }, waitMs = 1) }.await()
        assertEquals(StartArchive.Outcome.MADE, outcome)
        assertEquals(4, asked)
    }

    @Test fun closingPrismWhileItsMadeLeavesNothingAndCostsNoTry() = runBlocking {
        val started = CountDownLatch(1)
        val maker = Fake(onMake = { started.countDown(); Thread.sleep(60_000) })
        val job = launch(Dispatchers.Default) { archiveOf(maker).keep({ true }) }
        started.await()
        job.cancelAndJoin()
        assertEquals(sortedSetOf(StartArchive.STATE), names())
        assertTrue(File(folder, StartArchive.STATE).readText().contains("tries=0"))
    }

    @Test fun aStartThatNeverShowedItsWindowPutsTheArchiveAway() {
        archiveOf(Fake()).keepNow()
        val said = mutableListOf<String>()
        val a = archiveOf(Fake(), log = { said += it })
        // A good start: marked, then unmarked.
        a.begin(); assertTrue(File(folder, StartArchive.MARK).isFile); a.shown()
        assertFalse(File(folder, StartArchive.MARK).exists())
        a.begin()
        assertTrue(archive.isFile)
        // That one never got to its window; the next start finds the mark.
        a.begin()
        assertFalse(archive.exists())
        assertFalse(File(folder, StartArchive.MARK).exists())
        assertEquals(1, said.size)
        // Without an archive there is nothing to mark.
        a.begin()
        assertFalse(File(folder, StartArchive.MARK).exists())
    }

    @Test fun aStartSweepsWhatAnInterruptedOneLeft() {
        folder.mkdirs()
        for (n in listOf(StartArchive.NEW, StartArchive.LIST, "${StartArchive.OLD}123")) File(folder, n).apply { writeText("x"); setWritable(false) }
        archiveOf(Fake()).begin()
        assertEquals(sortedSetOf<String>(), names())
    }

    @Test fun onlyForTheInstalledAppBesideItsDataFolder() {
        val app = File(tmp.root, "PrismApp").apply { mkdirs() }
        val exe = File(app, "Prism.exe").path
        val data = File(tmp.root, "Prism").apply { mkdirs() }
        assertNotNull(StartArchive.here(data, exe, ownData = null, switch = null))
        // A development run or a test, a copy with a data folder of its own, installed elsewhere.
        assertNull(StartArchive.here(data, exe = null, ownData = null, switch = null))
        assertNull(StartArchive.here(data, exe, ownData = data.path, switch = null))
        assertNotNull(StartArchive.here(data, exe, ownData = data.path, switch = "5"))
        assertNull(StartArchive.here(data, File(tmp.newFolder("Elsewhere", "PrismApp"), "Prism.exe").path, ownData = null, switch = null))
        // This very test runs with a data folder of its own, and not from Prism.exe.
        assertNull(StartArchive.here(desktop.data.DesktopPaths.dataDir))
    }

    @Test fun theClassListIsShippedAndFitsJavasLimits() {
        val lines = StartArchive::class.java.getResourceAsStream("/start/classes.lst")!!.bufferedReader().readLines()
        assertTrue("only ${lines.size} classes", lines.count { it.startsWith("desktop/") || it.startsWith("com/prism/") } > 1_000)
        // Java 17 stops the whole archive at a longer line.
        assertTrue(lines.all { it.length < 4_096 })
        // Nothing of the computer it was made on.
        assertTrue(lines.none { it.contains("source:") || it.contains("Users") || it.contains(":\\") })
    }

    @Test fun javaSaysWhetherItUsesAnArchive() {
        // Whatever the answer is here, it can be asked.
        StartArchive.javaUsesIt()
        StartArchive.computerCalm()
    }
}
