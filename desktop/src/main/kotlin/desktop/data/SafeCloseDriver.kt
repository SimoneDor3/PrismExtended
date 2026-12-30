package desktop.data

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteException
import androidx.sqlite.SQLiteStatement
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * [driver], with a connection that is never closed under a query. Room closes its connections at once, also one a
 * query is reading on another thread; with SQLite's own library that is freed memory still in use, and the whole of
 * Prism crashes (a "liked songs" query while the database closed, 20 Dec 2026). A coroutine that was cancelled doesn't
 * help: its query is still inside SQLite.
 *
 * Here each connection does one thing at a time: closing waits for the call that is running, and whatever the query
 * asks for next fails with an ordinary [SQLiteException]. A call that doesn't end holds a close for [waitMs] at most, counted
 * over all of the database's connections; that connection is then left open, never closed under the call. (At exit the
 * process ends anyway; a swap finds the file still in use and keeps the old one, [DesktopDatabase.replaceWith].)
 */
internal class SafeCloseDriver(private val driver: SQLiteDriver, waitMs: Long = CLOSE_WAIT_MS) : SQLiteDriver {
    /** What is left of the wait, in nanoseconds. */
    private val left = AtomicLong(TimeUnit.MILLISECONDS.toNanos(waitMs))

    override val hasConnectionPool: Boolean get() = driver.hasConnectionPool

    override fun open(fileName: String): SQLiteConnection = Connection(driver.open(fileName))

    private inner class Connection(private val connection: SQLiteConnection) : SQLiteConnection {
        private val lock = ReentrantLock()
        /** Set as a close starts to wait, so a query reading row after row stops at the next one. */
        @Volatile private var closing = false
        /** A close gave up waiting: nothing of this connection is closed any more. */
        @Volatile private var leftOpen = false

        /** Runs one call into SQLite; none runs once the connection is closing. */
        inline fun <T> call(block: () -> T): T = lock.withLock {
            if (closing) throw SQLiteException("the database connection is closed")
            block()
        }

        /** Runs [close] once no call is running, or not at all when one doesn't end in time. */
        fun closeSafely(close: () -> Unit) {
            if (leftOpen) return
            if (!lock.tryLock()) {
                // A connection has one user at a time, so it is another thread's query: the whole database is closing.
                closing = true
                if (!waitForLock()) {
                    leftOpen = true
                    System.err.println("a database query didn't end in time: its connection is left open")
                    return
                }
            }
            try {
                close()
            } finally {
                lock.unlock()
            }
        }

        private fun waitForLock(): Boolean {
            val start = System.nanoTime()
            return try {
                lock.tryLock(left.get().coerceAtLeast(0), TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } finally {
                left.addAndGet(start - System.nanoTime())
            }
        }

        override fun inTransaction() = call { connection.inTransaction() }
        override fun prepare(sql: String): SQLiteStatement = call { Statement(this, connection.prepare(sql)) }
        override fun close() {
            closing = true
            closeSafely { connection.close() }
        }
    }

    private class Statement(private val on: Connection, private val statement: SQLiteStatement) : SQLiteStatement {
        override fun bindBlob(index: Int, value: ByteArray) = on.call { statement.bindBlob(index, value) }
        override fun bindDouble(index: Int, value: Double) = on.call { statement.bindDouble(index, value) }
        override fun bindLong(index: Int, value: Long) = on.call { statement.bindLong(index, value) }
        override fun bindText(index: Int, value: String) = on.call { statement.bindText(index, value) }
        override fun bindNull(index: Int) = on.call { statement.bindNull(index) }
        override fun getBlob(index: Int) = on.call { statement.getBlob(index) }
        override fun getDouble(index: Int) = on.call { statement.getDouble(index) }
        override fun getLong(index: Int) = on.call { statement.getLong(index) }
        override fun getText(index: Int) = on.call { statement.getText(index) }
        override fun isNull(index: Int) = on.call { statement.isNull(index) }
        override fun getColumnCount() = on.call { statement.getColumnCount() }
        override fun getColumnName(index: Int) = on.call { statement.getColumnName(index) }
        override fun getColumnType(index: Int) = on.call { statement.getColumnType(index) }
        override fun step() = on.call { statement.step() }
        override fun reset() = on.call { statement.reset() }
        override fun clearBindings() = on.call { statement.clearBindings() }
        override fun close() = on.closeSafely { statement.close() }
    }

    companion object {
        /** How long closing the database waits for queries still running. */
        const val CLOSE_WAIT_MS = 3_000L
    }
}
