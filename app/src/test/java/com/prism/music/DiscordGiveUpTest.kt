package com.prism.music

import androidx.test.core.app.ApplicationProvider
import com.prism.music.playback.DiscordPresence
import com.prism.music.ui.screens.settings.discordValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * #597: a gateway that can't be reached used to leave "Connecting to Discord…" on for ever, retrying without end.
 * After three failed tries Prism stops, says why (the network, or what Discord answered) and offers Try again.
 * Only this computer's own ports are used: one nothing listens on, one that answers like a blocked gateway.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DiscordGiveUpTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val context get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @After fun end() = scope.cancel()

    private fun presence(url: String, apiBase: String = "https://discord.com/api/v9") =
        DiscordPresence(context, OkHttpClient(), scope, gatewayUrl = url, backoffMs = { 10L }, apiBase = apiBase, box = DiscordTokenSealTest.PlainBox).apply {
        signIn("test-token")
        setEnabled(true)
    }

    private fun waitFor(p: DiscordPresence, state: DiscordPresence.State, ms: Long = 15_000) {
        val until = System.currentTimeMillis() + ms
        while (p.state.value != state && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(state, p.state.value)
    }

    /** A port nothing listens on: every try is refused. */
    private fun deadPort(): Int = ServerSocket(0).use { it.localPort }

    @Test fun anUnreachableGatewayStopsAfterThreeTries() {
        val p = presence("ws://127.0.0.1:${deadPort()}/")
        waitFor(p, DiscordPresence.State.FAILED)
        val f = p.failure.value!!
        assertNull(f.closeCode)
        assertNull(f.httpCode)
        assertEquals(tr(R.string.discord_failed_network), discordValue(signedIn = true, on = true, state = p.state.value, user = "mina", failure = f))
    }

    @Test fun aRefusedHandshakeSaysWhatDiscordAnswered() {
        val tries = AtomicInteger()
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            runCatching {
                while (true) server.accept().use { s ->
                    tries.incrementAndGet()
                    s.getInputStream().read(ByteArray(4096))
                    s.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    s.getOutputStream().flush()
                }
            }
        }
        try {
            val p = presence("ws://127.0.0.1:${server.localPort}/")
            waitFor(p, DiscordPresence.State.FAILED)
            assertEquals(403, p.failure.value!!.httpCode)
            Thread.sleep(300)
            assertEquals("three tries, then no more", 3, tries.get())
            assertTrue(discordValue(true, true, p.state.value, null, p.failure.value).contains("403"))

            // Try again starts afresh: three more tries.
            p.tryAgain()
            waitFor(p, DiscordPresence.State.FAILED)
            Thread.sleep(300)
            assertEquals(6, tries.get())
        } finally {
            server.close()
        }
    }

    @Test fun turningItOffClearsTheFailure() {
        val p = presence("ws://127.0.0.1:${deadPort()}/")
        waitFor(p, DiscordPresence.State.FAILED)
        p.setEnabled(false)
        assertEquals(DiscordPresence.State.OFF, p.state.value)
    }

    /**
     * 1.8.9 (I101, #597's diagnostics had no Discord line at all): each try, the failure and the giving up go into the
     * playback diagnostics, and the session token never does.
     */
    @Test fun eachTryAndTheGivingUpAreInTheDiagnosticsWithoutTheToken() {
        val log = java.io.File(context.filesDir, "diagnostics/audio.log")
        log.delete()
        com.prism.music.playback.AudioDiagnostics.init(context)
        com.prism.music.playback.AudioDiagnostics.setEnabled(true) { "test" }
        try {
            val p = presence("ws://127.0.0.1:${deadPort()}/")
            waitFor(p, DiscordPresence.State.FAILED)
            val until = System.currentTimeMillis() + 5_000
            while (!(log.takeIf { it.exists() }?.readText().orEmpty().contains("gave up")) && System.currentTimeMillis() < until) Thread.sleep(20)
            val lines = log.readText().lines().filter { "[discord]" in it }
            assertEquals(lines.joinToString("\n"), 3, lines.count { "connecting (try" in it })
            assertEquals(lines.joinToString("\n"), 3, lines.count { "connection failed: " in it })
            assertTrue(lines.joinToString("\n"), lines.last().contains("gave up after 3 tries"))
            assertTrue("the token is never written", lines.none { "test-token" in it })
        } finally {
            com.prism.music.playback.AudioDiagnostics.setEnabled(false) { "" }
        }
    }

    /** One server run for [answer]: it answers every request with that HTTP reply (or, null, hangs up). */
    private fun coverLog(answer: String?): List<String> {
        val log = java.io.File(context.filesDir, "diagnostics/audio.log")
        log.delete()
        com.prism.music.playback.AudioDiagnostics.init(context)
        com.prism.music.playback.AudioDiagnostics.setEnabled(true) { "test" }
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            runCatching {
                while (true) server.accept().use { s ->
                    s.getInputStream().read(ByteArray(4096))
                    if (answer != null) { s.getOutputStream().write(answer.toByteArray()); s.getOutputStream().flush() }
                }
            }
        }
        try {
            val p = presence("ws://127.0.0.1:${deadPort()}/", "http://127.0.0.1:${server.localPort}")
            p.show(com.prism.music.data.model.Song(id = "s1", title = "Song", thumbnail = "https://example.com/cover.jpg?secret=abc"), true, 0, 200_000)
            val until = System.currentTimeMillis() + 5_000
            fun covers() = log.takeIf { it.exists() }?.readText().orEmpty().lines().filter { "[discord]" in it && "cover" in it }
            while (covers().isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20)
            Thread.sleep(400)
            return covers()
        } finally {
            server.close()
            com.prism.music.playback.AudioDiagnostics.setEnabled(false) { "" }
        }
    }

    /** I286 (1.8.9.6): a cover Discord refuses used to leave no trace; now one line with the code, and nothing secret. */
    @Test fun aCoverRefusedWithHttp400IsOneLineInTheLog() {
        val lines = coverLog("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        assertEquals(lines.joinToString("\n"), 1, lines.size)
        assertTrue(lines[0], "HTTP 400" in lines[0])
        assertTrue(lines[0], "test-token" !in lines[0] && "example.com" !in lines[0] && "secret" !in lines[0])
    }

    @Test fun aCoverRequestThatThrowsIsOneLineWithTheClassOnly() {
        val lines = coverLog(null)
        assertEquals(lines.joinToString("\n"), 1, lines.size)
        assertTrue(lines[0], "Exception" in lines[0])
        assertTrue(lines[0], "test-token" !in lines[0] && "example.com" !in lines[0] && "127.0.0.1" !in lines[0])
    }

    /** One text or close frame to the client (servers don't mask). */
    private fun java.io.OutputStream.frame(opcode: Int, payload: ByteArray) {
        write(0x80 or opcode)
        if (payload.size < 126) write(payload.size) else { write(126); write(payload.size shr 8); write(payload.size and 0xFF) }
        write(payload)
        flush()
    }

    /** The client's next frame, unmasked. */
    private fun java.io.DataInputStream.text(): String {
        readUnsignedByte()
        var n = readUnsignedByte() and 0x7F
        if (n == 126) n = readUnsignedShort()
        val mask = ByteArray(4).also { readFully(it) }
        val data = ByteArray(n).also { readFully(it) }
        return String(ByteArray(n) { (data[it].toInt() xor mask[it % 4].toInt()).toByte() })
    }

    /** A gateway of this computer's own: [talk] runs after the WebSocket handshake, then the line stays open. */
    private fun gateway(talk: (java.io.DataInputStream, java.io.OutputStream) -> Unit): ServerSocket {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val s = server.accept()
                    thread(isDaemon = true) {
                        runCatching {
                            val input = java.io.DataInputStream(s.getInputStream())
                            var key = ""
                            while (true) {
                                @Suppress("DEPRECATION") val line = input.readLine()
                                if (line.isNullOrEmpty()) break
                                if (line.startsWith("Sec-WebSocket-Key:", true)) key = line.substringAfter(':').trim()
                            }
                            val accept = java.util.Base64.getEncoder().encodeToString(
                                java.security.MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                            )
                            val out = s.getOutputStream()
                            out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
                            out.flush()
                            talk(input, out)
                        }
                    }
                }
            }
        }
        return server
    }

    /** Discord closing first is seen: 4004 asks for a new sign-in. */
    @Test fun aSignInDiscordClosesAsInvalidIsSignedOut() {
        val server = gateway { input, out ->
            out.frame(8, byteArrayOf(0x0F, 0xA4.toByte()))
            while (true) input.readUnsignedByte()
        }
        try {
            waitFor(presence("ws://127.0.0.1:${server.localPort}/"), DiscordPresence.State.SIGNED_OUT)
        } finally {
            server.close()
        }
    }

    /** A cover that arrives after the song's status was sent goes out with its caption. */
    @Test fun aCoverFetchedLaterKeepsItsCaption() {
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = gateway { input, out ->
            out.frame(1, """{"op":0,"t":"READY","d":{}}""".toByteArray())
            while (true) sent += input.text()
        }
        val api = ServerSocket(0)
        thread(isDaemon = true) {
            runCatching {
                while (true) api.accept().use { s ->
                    s.getInputStream().read(ByteArray(4096))
                    val body = """[{"external_asset_path":"external/x"}]"""
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                    s.getOutputStream().flush()
                }
            }
        }
        try {
            val p = presence("ws://127.0.0.1:${server.localPort}/", "http://127.0.0.1:${api.localPort}")
            waitFor(p, DiscordPresence.State.CONNECTED)
            p.show(com.prism.music.data.model.Song(id = "s1", title = "The song", thumbnail = "https://example.com/cover.jpg"), true, 0, 200_000)
            val until = System.currentTimeMillis() + 10_000
            while (sent.none { "large_image" in it } && System.currentTimeMillis() < until) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(20)
            }
            val withCover = sent.firstOrNull { "large_image" in it }
            assertTrue(sent.toString(), withCover != null && "\"large_text\":\"The song\"" in withCover)
        } finally {
            server.close()
            api.close()
        }
    }

    @Test fun theFailedLinesSayTheirReason() {
        assertEquals(tr(R.string.discord_failed_code, 4000), discordValue(true, true, DiscordPresence.State.FAILED, null, DiscordPresence.Failure(closeCode = 4000)))
        assertEquals(tr(R.string.discord_failed_http, 429), discordValue(true, true, DiscordPresence.State.FAILED, null, DiscordPresence.Failure(httpCode = 429)))
    }
}
