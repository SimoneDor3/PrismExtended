package desktop.connect

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.prism.music.R
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.playback.together.PartyWeb
import com.prism.music.playback.together.PartyWebView
import com.prism.music.tr
import desktop.player.PlayerState
import desktop.test.TestSettings
import desktop.ui.debug.FakePlayer
import desktop.ui.settings.pages.WebGuests
import desktop.ui.theme.PrismDesktopTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files

/**
 * "Let guests suggest songs from a browser" (1.9.1 N7) in the Windows app: a real session with the fake player (no sound)
 * and a guest's browser played by the test over HTTP on 127.0.0.1. (The page's own rules are in PartyWebTest.)
 */
class PartyWebDesktopTest {
    @get:Rule val rule = createComposeRule()

    private fun song(ch: Char, title: String, explicit: Boolean = false) = Song(ch.toString().repeat(11), title, listOf(ArtistRef("Test Artist")), durationSec = 200, explicit = explicit)
    private val a = song('a', "First made-up song")
    private val b = song('b', "Second made-up song")
    private val d = song('d', "Suggested made-up song")
    private val e = song('e', "Another made-up song")
    private val x = song('x', "Explicit made-up song", explicit = true)
    private val loopback = InetAddress.getLoopbackAddress() as Inet4Address
    private val player = FakePlayer(PlayerState(queue = listOf(a, b), index = 0, playing = true, positionMs = 10_000, durationMs = 200_000, volume = 0f), System::nanoTime)
    @Volatile private var hidesExplicit = false
    private val host = DesktopTogether(
        player, { "Sam's PC" }, home = { NetworkCard.Home(loopback, 8) }, allowLoopback = true, port = 0, wrongDelayMs = 10,
        searchSongs = { listOf(b, d, e, x) }, mayPlay = { !(hidesExplicit && it.explicit) }, webPort = 0,
    )
    private val dir: File = Files.createTempDirectory("prism-party-web").toFile()
    private val remote = WebRemoteDesktop(player, RemoteBrowsersFile(File(dir, "connect-remote.json")), { "TESTPC" }, searchSongs = { emptyList() }, port = 0, wrongDelayMs = 0)

    @After fun tearDown() { host.close(); remote.stop(); dir.deleteRecursively() }

    private fun soon(what: String, ok: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!ok()) { check(System.currentTimeMillis() < until) { "timed out waiting for $what" }; Thread.sleep(10) }
    }
    private fun hosting() = host.state.value as TogetherState.Hosting
    private fun webOn(): PartyWebView {
        host.setWebGuests(true)
        soon("the page") { hosting().web != null }
        return hosting().web!!
    }
    private fun ask(port: Int, method: String, path: String, body: String = "", key: String = "", cookie: String = PartyWeb.COOKIE): Pair<String, String> = Socket(loopback, port).use { s ->
        s.soTimeout = 15_000
        s.getOutputStream().write("$method $path HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Prism: 1\r\nCookie: $cookie=$key\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
        s.getInputStream().readBytes().decodeToString().let { it.substringBefore("\r\n\r\n") to it.substringAfter("\r\n\r\n") }
    }
    private fun join(w: PartyWebView, name: String) =
        ask(w.port, "POST", "/api/join", """{"invite":"${w.invite}","name":"$name"}""").first.substringAfter("${PartyWeb.COOKIE}=").substringBefore(';')
    private fun listening(port: Int) = runCatching { Socket(loopback, port).close() }.isSuccess
    private fun queue() = player.state.value.queue.map { it.id }

    @Test fun aSuggestionWaitsForTheHostAndGoesInAsAGuests() {
        assertTrue(host.host())
        assertNull("off as it starts", hosting().web)
        val w = webOn()
        assertEquals("127.0.0.1", w.address)
        for (f in listOf("/", "/party.js", "/party.css", "/icon.svg", "/outfit.ttf")) assertTrue("$f comes with the app", ask(w.port, "GET", f).first.contains(" 200 "))
        val key = join(w, "Jo")
        assertTrue(ask(w.port, "GET", "/api/state", key = key).second.contains(a.title))
        assertTrue(ask(w.port, "POST", "/api/search", """{"q":"a"}""", key).second.contains(d.title))
        assertTrue(ask(w.port, "POST", "/api/suggest", """{"id":"${b.id}"}""", key).second.contains("queued"))
        assertTrue(ask(w.port, "POST", "/api/suggest", """{"id":"${d.id}"}""", key).second.contains("waiting"))
        soon("the host to see it") { hosting().web!!.waiting.size == 1 }
        assertEquals("Jo", hosting().web!!.waiting.single().by)
        assertFalse(d.id in queue())
        host.answerSuggestion(hosting().web!!.waiting.single().id, yes = true)
        soon("the song in the queue") { d.id in queue() }
        soon("whose it is") { hosting().addedBy[d.id] == "Jo" }
        soon("the page told") { ask(w.port, "GET", "/api/state", key = key).second.contains("\"fate\":\"added\"") }
        soon("nothing waiting") { hosting().web!!.waiting.isEmpty() }
        assertEquals("still playing the same", a.id, player.state.value.current?.id)
    }

    @Test fun noMeansNoAndWithoutAskingTheyGoIn() {
        host.host()
        val w = webOn()
        hidesExplicit = true
        val jo = join(w, "Jo")
        val found = ask(w.port, "POST", "/api/search", """{"q":"a"}""", jo).second
        assertTrue(found, found.contains(d.title) && !found.contains(x.title))
        ask(w.port, "POST", "/api/suggest", """{"id":"${d.id}"}""", jo)
        soon("the host to see it") { hosting().web!!.waiting.size == 1 }
        host.answerSuggestion(hosting().web!!.waiting.single().id, yes = false)
        soon("it gone") { hosting().web!!.waiting.isEmpty() }
        assertTrue(ask(w.port, "GET", "/api/state", key = jo).second.contains("\"fate\":\"no\""))
        assertFalse(d.id in queue())
        host.setWebAuto(true)
        soon("without asking") { hosting().web!!.auto }
        // (Ten seconds between two of one guest's: the real clock runs here.)
        var said = ""
        val until = System.currentTimeMillis() + 15_000
        while (!said.contains("added") && System.currentTimeMillis() < until) { Thread.sleep(500); said = ask(w.port, "POST", "/api/suggest", """{"id":"${e.id}"}""", jo).second }
        assertTrue(said, said.contains("added"))
        assertTrue(e.id in queue())
        assertEquals("Jo", hosting().addedBy[e.id])
    }

    /** The filter counts when the song goes in, too: it may have been switched on while the song waited. */
    @Test fun aYesToASongTheHostHidesNowIsANo() {
        host.host()
        val w = webOn()
        val jo = join(w, "Jo")
        ask(w.port, "POST", "/api/search", """{"q":"a"}""", jo)
        assertTrue(ask(w.port, "POST", "/api/suggest", """{"id":"${x.id}"}""", jo).second.contains("waiting"))
        soon("the host to see it") { hosting().web!!.waiting.size == 1 }
        hidesExplicit = true
        host.answerSuggestion(hosting().web!!.waiting.single().id, yes = true)
        soon("it gone") { hosting().web!!.waiting.isEmpty() }
        assertTrue(ask(w.port, "GET", "/api/state", key = jo).second.contains("\"fate\":\"no\""))
        assertFalse(x.id in queue())
    }

    @Test fun itEndsWithTheSwitchTheSessionAndTheApp() {
        host.setWebGuests(true)
        assertEquals("not without a session", TogetherState.Idle, host.state.value)
        host.host()
        val first = webOn()
        val key = join(first, "Jo")
        host.setWebGuests(false)
        soon("off") { hosting().web == null }
        assertFalse("the port is closed", listening(first.port))
        val second = webOn()
        assertNotEquals(first.invite, second.invite)
        assertTrue("the old key opens nothing", ask(second.port, "GET", "/api/state", key = key).first.contains(" 401 "))
        host.leave()
        assertFalse("nor after the session", listening(second.port))
        host.host()
        assertNull("off again", hosting().web)
        val third = webOn()
        host.close()
        assertFalse("nor after Prism", listening(third.port))
    }

    @Test fun aGuestsKeyIsWorthlessAtTheWebRemoteAndTheOtherWayRound() {
        assertTrue(remote.start())
        host.host()
        val w = webOn()
        val guest = join(w, "Jo")
        val paired = ask(remote.port, "POST", "/api/pair", """{"code":"${remote.auth.code}","name":"Laptop"}""").first
        val name = paired.substringAfter("Set-Cookie: ").substringBefore('=')
        val key = paired.substringAfter("$name=").substringBefore(';')
        assertTrue(paired, ask(remote.port, "GET", "/api/state", key = key, cookie = name).first.contains(" 200 "))
        for (cookie in listOf(name, PartyWeb.COOKIE)) {
            assertTrue(ask(remote.port, "GET", "/api/state", key = guest, cookie = cookie).first.contains(" 401 "))
            assertTrue(ask(remote.port, "POST", "/api/control", """{"action":"pause"}""", guest, cookie).first.contains(" 401 "))
            assertTrue(ask(w.port, "GET", "/api/state", key = key, cookie = cookie).first.contains(" 401 "))
        }
        assertTrue("nothing was paused", player.state.value.playing)
    }

    /** The switch, the way in and what waits, clicked in the settings page's own rows. */
    @Test fun theHostsRowsOpenThePageAndAnswer() {
        host.host()
        rule.setContent {
            val s by host.state.collectAsState()
            PrismDesktopTheme(settings = TestSettings.fresh().current, systemDark = true) { Column { WebGuests(host, (s as? TogetherState.Hosting)?.web) } }
        }
        fun shown(text: String) = rule.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        assertFalse("nothing more while it's off", shown(tr(R.string.party_web_auto)))
        rule.onNodeWithText(tr(R.string.party_web_switch)).performClick()
        rule.waitUntil(10_000) { hosting().web != null }
        val w = hosting().web!!
        rule.waitUntil(10_000) { shown(w.page!!) }
        assertTrue(shown("${w.code.take(3)} ${w.code.drop(3)}") && shown(tr(R.string.party_web_auto)))
        val jo = join(w, "Jo")
        ask(w.port, "POST", "/api/search", """{"q":"a"}""", jo)
        ask(w.port, "POST", "/api/suggest", """{"id":"${d.id}"}""", jo)
        rule.waitUntil(10_000) { shown(tr(R.string.party_web_from, "Jo")) }
        assertTrue(shown(tr(R.string.party_web_waiting, 1)))
        assertNotNull(rule.onNodeWithContentDescription("${tr(R.string.party_web_no_button)}: ${d.title}").fetchSemanticsNode())
        rule.onNodeWithContentDescription("${tr(R.string.add)}: ${d.title}").performClick()
        rule.waitUntil(10_000) { d.id in queue() }
        rule.onNodeWithText(tr(R.string.party_web_switch)).performClick()
        rule.waitUntil(10_000) { hosting().web == null && !listening(w.port) }
    }
}
