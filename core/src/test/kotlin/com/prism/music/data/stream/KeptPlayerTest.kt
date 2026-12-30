package com.prism.music.data.stream

import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * I419 (1.9.1): in the background Android ended the sandbox's process every few seconds, and Prism prepared YouTube's whole
 * player again for each song, failing each time. The prepared player is kept and loaded by itself, a context that went away
 * is replaced within the same solve, and a player that can't be prepared leaves the one before it in use.
 */
class KeptPlayerTest {
    @get:Rule val tmp = TemporaryFolder()

    private var latest = "1a2b3c4d"
    private var offline = false
    private val fetched = mutableListOf<String>()
    private val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        if (offline) throw IOException("offline")
        val url = chain.request().url.toString()
        val id = Regex("/s/player/([0-9a-f]{8})/").find(url)?.groupValues?.get(1)
        if (id != null) fetched += id
        val body = if (id == null) """https:\/\/www.youtube.com\/s\/player\/$latest\/www-widgetapi.js""" else "var x = {signatureTimestamp:${sts(id)}}; /* $id */"
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody(null)).build()
    }).build()

    private fun sts(id: String) = if (id == "1a2b3c4d") 20123 else 20200

    private inner class Engine(val large: Boolean = true) : JsEngine {
        val did = mutableListOf<String>()
        var open = 0
        /** What the next calls throw, by the call's start. */
        val fails = mutableMapOf<String, MutableList<IOException>>()
        /** Players EJS can't prepare. */
        var cantPrepare = setOf<String>()
        var ejsVersion = "1"

        var onFail: () -> Unit = {}

        fun fail(call: String, vararg e: IOException) { fails[call] = e.toMutableList() }

        override fun ejs(name: String) = "$name $ejsVersion"
        override fun open(): JsContext {
            open++
            did += "open"
            return object : JsContext {
                var solvers: String? = null
                var prepared = ""
                var ejs = false
                var closed = false
                override val returnsLarge get() = large

                override fun evaluate(script: String, timeoutS: Long, large: Boolean): String {
                    check(!closed) { "a closed context was called" }
                    val call = script.substringBefore('(').takeIf { it.startsWith("prism") } ?: "setup"
                    fails[call]?.removeFirstOrNull()?.let { onFail(); throw it }
                    return when (call) {
                        "setup" -> "ready".also { ejs = "yt.solver.lib.min.js" in script; did += if (ejs) "ejs" else "light" }
                        "prismLoad" -> {
                            check(ejs && large)
                            val id = Regex("""/\* (\S+) \*/""").find(script)!!.groupValues[1]
                            did += "prepare $id"
                            if (id in cantPrepare) "TypeError: no" else "ok".also { solvers = id; prepared = "prepared $id" }
                        }
                        "prismTakePrepared" -> prepared
                        "prismLoadKept" -> {
                            check(!ejs && large)
                            val id = Regex("prepared ([0-9a-f]+)").find(script)?.groupValues?.get(1)
                            did += "kept $id"
                            if (id == null) "SyntaxError" else "ok".also { solvers = id }
                        }
                        else -> { did += "solve"; """{"sig":"by ${solvers!!}","n":"n"}""" }
                    }
                }

                override fun close() { closed = true; open-- }
            }
        }
    }

    private val dir get() = File(tmp.root, "player-js")
    private var time = 1_000_000_000_000L
    private fun solver(e: JsEngine, kept: Boolean = true) = PlayerJsSolver(http, e, if (kept) KeptPlayers(dir) { time } else null) { time }
    private fun PlayerJsSolver.sig(id: String = latest) = solve(id, "s", "n").first
    private fun gone() = JsContextGoneException("Player JS failed: sandbox dead")

    @Test fun aPreparedPlayerIsKeptAndLoadedWithoutEjsFromThenOn() {
        val e = Engine()
        val s = solver(e)
        assertEquals(latest to 20123, s.currentPlayer())
        assertEquals("by $latest", s.sig())
        assertEquals(listOf("open", "ejs", "prepare $latest", "open", "light", "kept $latest", "solve"), e.did)
        assertEquals("the context that prepared it is let go", 1, e.open)
        e.did.clear()
        s.sig()
        assertEquals(listOf("solve"), e.did)

        // Prism started again: neither the player's 2.7 MB nor EJS are needed.
        val again = Engine()
        fetched.clear()
        val s2 = solver(again)
        assertEquals(latest to 20123, s2.currentPlayer())
        assertEquals("by $latest", s2.sig())
        assertEquals(listOf("open", "light", "kept $latest", "solve"), again.did)
        assertEquals(emptyList<String>(), fetched)
    }

    @Test fun aContextThatWentAwayIsReplacedWithinTheSolve() {
        val e = Engine()
        val s = solver(e)
        s.sig()
        e.did.clear()
        // Ended while idle, and once more while the kept player loads.
        e.fail("prismSolve.apply", gone())
        e.fail("prismLoadKept", gone())
        assertEquals("by $latest", s.sig())
        assertEquals(listOf("open", "light", "open", "light", "kept $latest", "solve"), e.did)
        e.fail("prismSolve.apply", gone(), gone(), gone())
        try { s.sig(); fail("it gives up") } catch (x: JsContextGoneException) { }
        assertEquals("nothing is left open", 0, e.open)
    }

    @Test fun oneThatIsStuckIsNotAskedAgain() {
        val e = Engine()
        val s = solver(e)
        s.sig()
        e.did.clear()
        e.fail("prismSolve.apply", IOException("Player JS took over 15 s"))
        try { s.sig(); fail("it took too long") } catch (x: IOException) { assertEquals("Player JS took over 15 s", x.message) }
        assertEquals(emptyList<String>(), e.did)
    }

    @Test fun aNewPlayerThatCantBePreparedLeavesTheOneBeforeInUse() {
        val e = Engine()
        val s = solver(e)
        s.sig()
        latest = "99999999"
        e.cantPrepare = setOf("99999999")
        time += 2 * 60 * 60_000L
        assertEquals("99999999" to 20200, s.currentPlayer())
        try { s.sig(); fail("EJS can't") } catch (x: IOException) { assertTrue(x.message!!.contains("TypeError: no")) }
        assertEquals("songs are asked for with the kept one", "1a2b3c4d" to 20123, s.currentPlayer())
        assertEquals("by 1a2b3c4d", s.sig("1a2b3c4d"))
        // Half an hour later it's tried again.
        e.cantPrepare = emptySet()
        time += PlayerJsSolver.UNPREPARED_MS + 1
        assertEquals("99999999" to 20200, s.currentPlayer())
        assertEquals("by 99999999", s.sig())
    }

    @Test fun aContextEndedWhilePreparingIsReplacedToo() {
        for (call in listOf("prismLoad", "prismTakePrepared", "prismLoadKept", "setup")) {
            dir.deleteRecursively()
            val e = Engine().apply { fail(call, gone()) }
            val s = solver(e)
            assertEquals("ended in $call", "by $latest", s.sig())
            assertEquals("one context is left open", 1, e.open)
            assertEquals("the latest player stays the one asked with", latest, s.currentPlayer().first)
        }
    }

    @Test fun aPlayerThatWasKeptIsntPassedOverForItsContextsEnd() {
        val e = Engine()
        val s = solver(e)
        s.sig()
        latest = "99999999"
        time += 2 * 60 * 60_000L
        s.currentPlayer()
        e.fail("prismLoadKept", gone(), gone(), gone())
        try { s.sig(); fail("ended each time") } catch (x: JsContextGoneException) { }
        assertEquals("it's kept, so it will do", "99999999", s.currentPlayer().first)
        assertEquals("by 99999999", s.sig())
    }

    @Test fun triesEndAfterAWhile() {
        val e = Engine()
        val s = solver(e)
        s.sig()
        e.did.clear()
        e.fail("prismSolve.apply", gone(), gone())
        e.onFail = { time += PlayerJsSolver.RETRY_FOR_MS + 1 }
        try { s.sig(); fail("too long for another") } catch (x: JsContextGoneException) { }
        assertEquals(emptyList<String>(), e.did)
    }

    @Test fun neitherNoNetworkNorASkippedSongCountsAgainstAPlayer() {
        val e = Engine()
        val s = solver(e)
        s.sig()
        latest = "99999999"
        time += 2 * 60 * 60_000L
        s.currentPlayer()
        e.fail("prismLoad", IOException("Player JS failed", InterruptedException()))
        try { s.sig(); fail("interrupted") } catch (x: IOException) { }
        assertEquals("99999999", s.currentPlayer().first)
        offline = true
        try { s.sig("77777777"); fail("offline") } catch (x: IOException) { }
        offline = false
        assertEquals("by 99999999", s.sig())
    }

    @Test fun aDamagedOrOlderKeptPlayerIsPreparedAgain() {
        solver(Engine()).sig()
        val file = dir.listFiles()!!.single()
        file.writeText(file.readText().dropLast(3))
        val e = Engine()
        assertEquals("by $latest", solver(e).sig())
        assertTrue("cut short: ${e.did}", "prepare $latest" in e.did)
        val newer = Engine().apply { ejsVersion = "2" }
        assertEquals("by $latest", solver(newer).sig())
        assertTrue("another EJS: ${newer.did}", "prepare $latest" in newer.did)
        // One that reads well but doesn't load.
        dir.listFiles()!!.forEach { it.writeText("20123 0 4\nnope") }
        val bad = Engine()
        assertEquals("by $latest", solver(bad).sig())
        assertTrue("didn't load: ${bad.did}", "prepare $latest" in bad.did)
    }

    @Test fun whereItCantBeKeptItWorksAsBefore() {
        val old = Engine(large = false)
        val s = solver(old)
        repeat(2) { assertEquals("by $latest", s.sig()) }
        assertEquals(listOf("open", "ejs", "prepare $latest", "solve", "solve"), old.did)
        assertFalse(dir.exists())
        // The engine fails at handing it over: said once, then not tried again.
        val e = Engine().apply { fail("prismTakePrepared", IOException("too large")) }
        val s2 = solver(e)
        repeat(2) { assertEquals("by $latest", s2.sig()) }
        assertEquals(listOf("open", "ejs", "prepare $latest", "open", "ejs", "prepare $latest", "solve", "solve"), e.did)
        assertEquals(1, e.open)
        assertEquals("by $latest", solver(Engine(), kept = false).sig())
    }

    @Test fun onlyTheLatestTwoStayAndOnlyForAWeek() {
        val k = KeptPlayers(dir) { time }
        for (id in listOf("11111111", "22222222", "33333333")) { time += 1000; assertTrue(k.keep(id, "e", 1, 0, "code $id")) }
        assertEquals(setOf("22222222-e.js", "33333333-e.js"), dir.list()!!.toSet())
        assertEquals("code 33333333", k.code("33333333", "e"))
        assertEquals("22222222", k.other("33333333", "e")?.id)
        time += KeptPlayers.FOR_MS
        assertEquals(null, k.other("33333333", "e"))
        File(dir, "44444444-e.js").writeText("1 9 4\ncode")
        assertEquals("a copy Prism doesn't know", null, k.head("44444444", "e"))
        assertTrue("nothing is left aside", dir.list()!!.none { it.endsWith(".part") })
        assertFalse("only a player's id makes a file name", k.keep("../../x", "e", 1, 0, "code"))
    }
}
