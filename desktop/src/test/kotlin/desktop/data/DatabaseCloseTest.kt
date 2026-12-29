package desktop.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The database can close, or be swapped, while queries are inside SQLite: Room closes its connections at once, and a
 * query reading one crashed the whole JVM (seen 20 Dec 2026, in the liked songs' query).
 */
class DatabaseCloseTest {
    @get:Rule val tmp = TemporaryFolder()

    /** [DatabaseCloseStress] in a process of its own: a crash there ends that process, not the test run. */
    private fun stress(what: String, rounds: Int) {
        val dir = tmp.newFolder(what)
        // The class path is far longer than a Windows command line may be: Java reads it from a file.
        val args = File(dir, "java.args").apply { writeText("-cp\n\"" + System.getProperty("java.class.path").replace("\\", "/") + "\"\n") }
        val out = File(dir, "out.txt")
        val java = File(System.getProperty("java.home"), "bin/java").path
        val child = ProcessBuilder(
            java, "-Dprism.data=${File(dir, "data")}", "-XX:ErrorFile=${File(dir, "crash.log")}", "@$args",
            DatabaseCloseStress::class.java.name, dir.path, what, "$rounds", "1",
        ).directory(dir).redirectErrorStream(true).redirectOutput(out).start()
        val ended = child.waitFor(60, TimeUnit.SECONDS)
        if (!ended) child.destroyForcibly().waitFor()
        val said = out.readText()
        assertTrue("still running after a minute:\n$said", ended)
        assertEquals("the process crashed or failed:\n$said", 0, child.exitValue())
        assertTrue(said, DatabaseCloseStress.DONE in said)
    }

    @Test fun closingWhileLiveQueriesRunNeverCrashes() = stress("close", 60)

    @Test fun swappingWhileLiveQueriesRunNeverCrashes() = stress("swap", 40)

    /** An SQLite whose `step` doesn't return until [mayEnd]; [closed] says what was closed, in order. */
    private class SlowSqlite {
        val inside = CountDownLatch(1)
        val mayEnd = CountDownLatch(1)
        @Volatile var stepping = false
        val closed = java.util.Collections.synchronizedList(mutableListOf<String>())

        private inline fun <reified T : Any> fake(crossinline answer: (String) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, _ -> answer(m.name) } as T

        val driver = object : SQLiteDriver {
            override fun open(fileName: String): SQLiteConnection = fake {
                when (it) {
                    "prepare" -> statement
                    "close" -> closed.add("connection${if (stepping) " under a query" else ""}").let { }
                    else -> throw UnsupportedOperationException(it)
                }
            }
        }
        private val statement: SQLiteStatement = fake {
            when (it) {
                "step" -> { stepping = true; inside.countDown(); mayEnd.await(); stepping = false; true }
                "getLong" -> 1L
                "close" -> closed.add("statement${if (stepping) " under a query" else ""}").let { }
                else -> throw UnsupportedOperationException(it)
            }
        }
    }

    @Test fun closingWaitsForTheCallThatIsRunningAndTheQueryThenFails() {
        val sqlite = SlowSqlite()
        val connection = SafeCloseDriver(sqlite.driver, waitMs = 20_000).open("x")
        val statement = connection.prepare("SELECT 1")
        val after = AtomicReference<Throwable?>()
        val query = thread { statement.step(); after.set(runCatching { statement.getLong(0) }.exceptionOrNull()) }
        assertTrue(sqlite.inside.await(10, TimeUnit.SECONDS))
        // As Room does it: the kept statements first, then the connection.
        val closing = thread { statement.close(); connection.close() }
        closing.join(200)
        assertTrue("closed without waiting: ${sqlite.closed}", closing.isAlive && sqlite.closed.isEmpty())
        sqlite.mayEnd.countDown()
        closing.join(10_000); query.join(10_000)
        assertEquals(listOf("statement", "connection"), sqlite.closed.toList())
        assertTrue("${after.get()}", after.get() is SQLiteException)
    }

    /** Quitting never hangs on a query that doesn't end: one wait for the whole database, and nothing closed under it. */
    @Test fun aQueryThatNeverEndsHoldsClosingOnlySoLong() {
        val sqlite = SlowSqlite()
        val driver = SafeCloseDriver(sqlite.driver, waitMs = 300)
        val open = List(4) { driver.open("x").let { c -> c to c.prepare("SELECT 1") } }
        val queries = open.map { (_, s) -> thread(isDaemon = true) { s.step() } }
        // All four inside: the fake's latch is for the first one, so the rest are looked at.
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (queries.any { it.state != Thread.State.WAITING } && System.nanoTime() < until) Thread.sleep(5)
        val start = System.nanoTime()
        for ((c, s) in open) { s.close(); c.close() }
        val took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertTrue("took $took ms", took in 250..1_000)
        assertEquals(emptyList<String>(), sqlite.closed.toList())
        sqlite.mayEnd.countDown()
        queries.forEach { it.join(10_000) }
        assertFalse(queries.any { it.isAlive })
    }

    /** A statement put away while the database stays open (Room keeps only so many) is closed, and the connection works on. */
    @Test fun closingOneStatementLeavesTheConnectionOpen() {
        val sqlite = SlowSqlite().apply { mayEnd.countDown() }
        val connection = SafeCloseDriver(sqlite.driver).open("x")
        connection.prepare("SELECT 1").close()
        assertTrue(connection.prepare("SELECT 2").step())
        connection.close()
        assertEquals(listOf("statement", "connection"), sqlite.closed.toList())
        try {
            connection.prepare("SELECT 3")
            fail("a closed connection was used")
        } catch (_: SQLiteException) {
        }
    }
}
