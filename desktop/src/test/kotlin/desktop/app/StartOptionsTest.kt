package desktop.app

import com.prism.music.data.db.PlayEventEntity
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import desktop.data.DesktopDatabase
import desktop.data.backup.BackupKit
import desktop.data.backup.BackupRestore
import desktop.data.backup.DesktopBackup
import desktop.data.backup.PendingRestore
import desktop.player.QueueStore
import desktop.player.RepeatMode
import desktop.player.ResumeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** PC1, PC2 (1.9.1): the Java options Prism.exe starts with (desktop/build.gradle.kts), and that their memory is enough. */
class StartOptionsTest {
    private val build = listOf(File("build.gradle.kts"), File("desktop/build.gradle.kts")).first { it.isFile }.readText()
    private fun options(name: String) = Regex("""val $name = listOf\((.+)\)""").find(build)!!.groupValues[1]
        .split("\", \"").map { it.trim('"').replace("\\$", "$") }

    @Test fun theArchiveIsNamedWherePrismPutsIt() {
        val archive = options("START_ARCHIVE")
        // From the app's folder (%LOCALAPPDATA%\PrismApp) into the data folder beside it (StartArchive.here checks both are there).
        assertTrue("$archive", "-XX:SharedArchiveFile=\$ROOTDIR/../Prism/${StartArchive.FOLDER}/${StartArchive.NAME}" in archive)
        // A damaged one is found out before it's used.
        assertTrue("$archive", "-XX:+VerifySharedSpaces" in archive)
        assertTrue(build.contains("installationPath = \"PrismApp\""))
        assertTrue(build.contains("jvmArgs += HEAP_OPTIONS + START_ARCHIVE"))
        // Whether it is used is asked of a Java module the packaged runtime has to have.
        assertTrue(build.substringAfter("modules(").substringBefore(")").contains("\"jdk.management\""))
    }

    private val limitMb = options("HEAP_OPTIONS").first { it.startsWith("-Xmx") }.removePrefix("-Xmx").removeSuffix("g").toInt() * 1024

    /** A page of 20,000 rows, drawn at once as playlists' pages do, takes twice what 10,000 likes were seen to (680 MB). */
    @Test fun theLimitHoldsAHugePlaylistsPage() = assertTrue("$limitMb MB", limitMb >= 2 * 680 + 300)

    /** 20,000 songs, 200,000 plays and a queue of all of them, backed up and restored in less memory than Prism has. */
    @Test fun aHugeLibraryFitsInPrismsMemory() {
        val here = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        assertTrue("this test has $here MB, Prism $limitMb", here <= limitMb)
        val dir = BackupKit.newDataDir("huge")
        val zip = File(dir.parentFile, "${dir.name}.zip")
        val id = { i: Int -> "s%010d".format(i) }
        val file = File(dir, "prism.db")
        DesktopDatabase.open(file).use { db ->
            db.write { r ->
                r.songs().upsertAll((0 until SONGS).map { BackupKit.song(id(it), "Made-up song number $it with a longer name", liked = it % 2 == 0) })
                repeat(PLAYS) { r.plays().insert(PlayEventEntity(songId = id(it % SONGS), timestamp = 1_000L + it, playedMs = 60_000)) }
            }
            BackupKit.fillFiles(dir)
            DesktopBackup(dir, db, BackupKit.settingsWithChoices(dir), versionName = "1.9.1").export(zip, BackupKit.ALL)
        }
        BackupRestore.stage(zip, dir)
        assertTrue(PendingRestore.apply(dir) is PendingRestore.Result.Done)
        DesktopDatabase.open(file).use { db ->
            assertEquals(SONGS / 2, db.read { it.songs().liked() }!!.size)
        }
        val queue = (0 until SONGS).map { Song(id(it), "Made-up song number $it with a longer name", listOf(ArtistRef("Made-up Artist"))) }
        val store = QueueStore(File(dir, QueueStore.FILE_NAME))
        assertTrue(store.saveNow(ResumeInfo(queue, 7, 1_000, true, queue.indices.reversed().toList(), RepeatMode.OFF, 0f)))
        assertTrue(store.load()!!.songs.size == SONGS)
        dir.deleteRecursively(); zip.delete()
    }

    private companion object { const val SONGS = 20_000; const val PLAYS = 200_000 }
}
