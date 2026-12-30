package desktop.app

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinNT
import com.prism.music.playback.AudioDiagnostics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * A quicker start (1.9.1, PC1): Prism's own classes, kept ready for Java in one file, a class data archive
 * (`%LOCALAPPDATA%\Prism\start\prism.jsa`, about 105 MB). Without it Java reads and checks some 10,000 classes at every start.
 *
 * Java ties an archive to the full paths, sizes and times of the jars it was made from, so it can't come in the
 * installer: the installer brings the list of classes (`start/classes.lst` in the jar, made by desktop/start/make_class_list.py),
 * and Prism makes the archive here once per version, [QUIET_MS] after its window shows, in the background at the lowest
 * priority: the same Prism.exe with Java's dump options in its surroundings, where Java writes the file and ends before
 * any of Prism runs. Prism.cfg names the file (desktop/build.gradle.kts, START_ARCHIVE), so the next start uses it.
 *
 * It must never keep Prism from starting. Java itself passes over an archive that is missing, cut short or made for other
 * jars, and checks its contents (`-XX:+VerifySharedSpaces`). It is written under another name, tried once, and only then
 * given its own. And a start that never got to its window leaves a mark ([begin], [shown]): the next one puts the archive away.
 */
internal class StartArchive(
    /** `<data>\start`. */
    private val folder: File,
    /** This build of Prism as installed here: a new one gets [TRIES] tries of its own. */
    private val build: String,
    /** Whether this run's Java uses the archive. */
    private val inUse: () -> Boolean,
    private val maker: Maker,
    private val classList: () -> ByteArray?,
    private val freeBytes: (File) -> Long = { it.usableSpace },
    private val log: (String) -> Unit = { AudioDiagnostics.log("start", it) },
) {
    /** Makes and tries an archive; a fake in tests. Both run in [folder] and take names in it. */
    interface Maker {
        /** Writes [out] from the class list [list]; false when it couldn't. Interrupted, it stops what it started. */
        fun make(folder: File, list: String, out: String): Boolean
        /** Whether Java takes [archive]. */
        fun works(folder: File, archive: String): Boolean
    }

    private val archive = File(folder, NAME)
    private val mark = File(folder, MARK)
    private val stateFile = File(folder, STATE)

    /** First thing in a start (the one Prism only, never a second copy handing its links over). */
    fun begin() {
        runCatching {
            sweep()
            if (!archive.isFile) { mark.delete(); return }
            if (mark.isFile) {
                // Last time Prism never got to its window. Whatever it was, start without the archive from the next time on.
                // (This start may be using it: Windows lets such a file be renamed, and deleted at the next start.)
                val away = File(folder, "$OLD${System.nanoTime()}")
                val moved = archive.renameTo(away)
                if (moved) { away.setWritable(true); away.delete(); mark.delete() }
                log("the last start didn't get to its window: the start archive ${if (moved) "was put away" else "couldn't be put away, tried again next time"}")
            } else mark.writeText(build)
        }
    }

    /** The window shows: this start was a good one. */
    fun shown() { runCatching { mark.delete() } }

    /** Makes the archive if this build has none in use, once [calm] says so. Returns what came of it, for the log and tests. */
    suspend fun keep(calm: () -> Boolean, waitMs: Long = CALM_WAIT_MS): Outcome {
        val outcome = try {
            keepNow(calm, waitMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("start archive: $e"); Outcome.FAILED
        }
        status = outcome.words
        log(outcome.words)
        return outcome
    }

    private suspend fun keepNow(calm: () -> Boolean, waitMs: Long): Outcome {
        if (runInterruptible(Dispatchers.IO) { inUse() }) { writeTries(0); return Outcome.IN_USE }
        val before = tries()
        if (before >= TRIES) { drop(archive); return Outcome.GAVE_UP }
        while (!calm()) delay(waitMs)
        return runInterruptible(Dispatchers.IO) { makeNow(before) }
    }

    private fun makeNow(before: Int): Outcome {
        folder.mkdirs()
        // One Java doesn't use (an older version's) is only in the way.
        drop(archive)
        if (freeBytes(folder) < KEEP_FREE + ROOM) return Outcome.NO_ROOM
        val list = classList() ?: return Outcome.FAILED
        // Counted before it starts, so one that takes the whole computer down isn't tried forever.
        // Where that can't be kept, it would be made again at every start: better not at all.
        writeTries(before + 1)
        if (tries() != before + 1) return Outcome.FAILED
        val listFile = File(folder, LIST)
        val fresh = File(folder, NEW)
        try {
            drop(fresh)
            // (Git gives the list Windows' line ends on some computers; Java wants names and nothing else.)
            listFile.writeText(list.decodeToString().replace("\r", ""))
            val started = System.nanoTime()
            if (!maker.make(folder, LIST, NEW) || !fresh.isFile || fresh.length() == 0L) return Outcome.FAILED
            // Java leaves it read-only, which would keep the next one from taking its place.
            fresh.setWritable(true)
            // On the disk before it gets its name: a power cut can't leave a good name on half a file.
            RandomAccessFile(fresh, "rw").use { it.fd.sync() }
            if (!maker.works(folder, NEW)) return Outcome.FAILED
            Files.move(fresh.toPath(), archive.toPath(), StandardCopyOption.REPLACE_EXISTING)
            log("start archive made: ${archive.length() / 1_000_000} MB in ${TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started)} s")
            return Outcome.MADE
        } catch (e: InterruptedException) {
            // Prism is closing: not this build's fault, so not one of its tries.
            writeTries(before)
            throw e
        } finally {
            // Windows holds a stopped program's files (and a virus scanner new ones) for a moment longer.
            runCatching { repeat(20) { drop(listFile); drop(fresh); if (listFile.exists() || fresh.exists()) Thread.sleep(50) } }
        }
    }

    /** What an interrupted run left behind, and archives put away while they were in use. */
    private fun sweep() {
        folder.listFiles().orEmpty().filter { it.name == NEW || it.name == LIST || it.name.startsWith(OLD) }.forEach(::drop)
    }

    private fun drop(f: File) { if (f.exists()) { f.setWritable(true); f.delete() } }

    private fun tries(): Int = runCatching {
        val p = Properties().apply { stateFile.inputStream().use(::load) }
        if (p.getProperty("build") == build) p.getProperty("tries").toInt() else 0
    }.getOrDefault(0)

    private fun writeTries(n: Int) {
        if (n == tries() && stateFile.isFile) return
        runCatching {
            folder.mkdirs()
            stateFile.outputStream().use { Properties().apply { setProperty("build", build); setProperty("tries", "$n") }.store(it, null) }
        }
    }

    enum class Outcome(val words: String) {
        IN_USE("quick start in use"),
        MADE("quick start ready from the next start"),
        NO_ROOM("no quick start: too little room on the disk"),
        FAILED("no quick start: its file couldn't be made"),
        GAVE_UP("no quick start: Java doesn't take its file here"),
    }

    companion object {
        const val NAME = "prism.jsa"
        /** The folder in the data folder, and beside it the app's (Prism.cfg names the file from there: START_ARCHIVE). */
        const val FOLDER = "start"
        internal const val NEW = "new.jsa"
        internal const val LIST = "classes.lst"
        internal const val MARK = "starting"
        internal const val STATE = "state.properties"
        internal const val OLD = "old-"
        internal const val TRIES = 3
        const val QUIET_MS = 60_000L
        private const val CALM_WAIT_MS = 10_000L
        /** What the archive and its list take, with some to spare; and what is left free on the disk whatever happens. */
        internal const val ROOM = 200_000_000L
        internal const val KEEP_FREE = 1_000_000_000L
        /** For checks: `-Dprism.startArchive=<seconds>` makes the archive with a data folder of its own too, that soon. */
        const val SWITCH = "prism.startArchive"

        /** For Copy diagnostics: what this run knows about its start archive. */
        @Volatile var status: String = "quick start not looked at yet"
            private set

        /** How long after the window shows. */
        fun quietMs(): Long = System.getProperty(SWITCH)?.toLongOrNull()?.times(1_000) ?: QUIET_MS

        /**
         * For the installed app whose data folder stands beside it as Prism.cfg expects (`PrismApp` and `Prism`), else null:
         * a development run, a test, a copy with a data folder of its own, an app installed elsewhere.
         */
        fun here(dataDir: File, exe: String? = Relaunch.appPath(), ownData: String? = System.getProperty("prism.data"), switch: String? = System.getProperty(SWITCH)): StartArchive? {
            val app = File(exe ?: return null).absoluteFile.parentFile ?: return null
            if (!ownData.isNullOrBlank() && switch == null) return null
            val beside = File(app.parentFile ?: return null, "Prism")
            if (runCatching { beside.canonicalFile != dataDir.canonicalFile }.getOrDefault(true)) return null
            return StartArchive(
                folder = File(dataDir, FOLDER),
                build = "${BuildInfo.VERSION} ${File(app, "app/Prism.cfg").lastModified()}",
                inUse = ::javaUsesIt,
                maker = PrismExe(exe),
                classList = { StartArchive::class.java.getResourceAsStream("/start/classes.lst")?.use { it.readBytes() } },
            )
        }

        /** Java's own word on whether it runs on a class data archive (Prism.cfg names only this one). */
        internal fun javaUsesIt(): Boolean =
            java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean::class.java)
                .getVMOption("UseSharedSpaces").value.toBoolean()

        /** Not on battery saver, and with memory to spare for a second Java (it takes up to 1 GB for the better part of a minute). */
        fun computerCalm(): Boolean = runCatching {
            val power = Memory(12)
            val saver = Power.api.GetSystemPowerStatus(power) && power.getByte(3).toInt() == 1
            val memory = com.sun.jna.platform.win32.WinBase.MEMORYSTATUSEX()
            val enough = !Kernel32.INSTANCE.GlobalMemoryStatusEx(memory) || memory.ullAvailPhys.toLong() > 1_500_000_000L
            !saver && enough
        }.getOrDefault(true)
    }

    private interface Power : Library {
        fun GetSystemPowerStatus(status: Pointer): Boolean
        companion object { val api: Power by lazy { Native.load("kernel32", Power::class.java) } }
    }

    /** The installed Prism.exe, started with Java's options in its surroundings instead of with Prism's work. */
    internal class PrismExe(private val exe: String, private val limitSeconds: Long = 900) : Maker {
        // Names without a folder, run in that folder: the folder's letters (spaces, é) never pass through an option.
        // Not JAVA_TOOL_OPTIONS: Prism.cfg's own options come after those and would win; after _JAVA_OPTIONS nothing comes.
        override fun make(folder: File, list: String, out: String): Boolean =
            run(folder, "-Xshare:dump -XX:SharedClassListFile=$list -XX:SharedArchiveFile=$out")

        /** Java opens it, checks all of it and ends, by its own option; with -Xshare:on, one it can't use is an error. */
        override fun works(folder: File, archive: String): Boolean =
            run(folder, "-Xshare:on -XX:+VerifySharedSpaces -XX:SharedArchiveFile=$archive -XX:+PrintSharedArchiveAndExit")

        private fun run(folder: File, options: String): Boolean {
            val p = ProcessBuilder(exe).directory(folder).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .apply { environment().apply { remove("JAVA_TOOL_OPTIONS"); remove("JDK_JAVA_OPTIONS"); put("_JAVA_OPTIONS", options) } }
                .start()
            try {
                // Prism.exe starts itself once more to run Java: that one takes over the priority, or is given it here.
                lowPriority(p.pid())
                p.outputStream.close()
                // (On a slow computer that takes a while.)
                for (i in 1..10) { if (p.waitFor(1, TimeUnit.SECONDS)) break; p.descendants().forEach { lowPriority(it.pid()) } }
                return p.waitFor(limitSeconds, TimeUnit.SECONDS) && p.exitValue() == 0
            } finally {
                // The first one before the one it started, so it can't start another; one started in between is found after.
                val started = p.descendants().toList()
                p.destroyForcibly()
                (started + p.descendants().toList()).forEach { it.destroyForcibly() }
                // Its files can only be deleted once it's really gone.
                runCatching { p.waitFor(2, TimeUnit.SECONDS) }
            }
        }

        private fun lowPriority(pid: Long) {
            runCatching {
                val k = Kernel32.INSTANCE
                val h = k.OpenProcess(WinNT.PROCESS_SET_INFORMATION, false, pid.toInt()) ?: return
                try { k.SetPriorityClass(h, WinDef.DWORD(IDLE)) } finally { k.CloseHandle(h) }
            }
        }

        private companion object { const val IDLE = 0x40L }
    }
}
