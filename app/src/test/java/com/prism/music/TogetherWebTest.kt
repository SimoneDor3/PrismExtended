package com.prism.music

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.ExplicitContent
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.playback.together.Link
import com.prism.music.playback.together.Msg
import com.prism.music.playback.together.PartyWeb
import com.prism.music.playback.together.PartyWebView
import com.prism.music.playback.together.Together
import com.prism.music.playback.together.TogetherState
import com.prism.music.playback.together.WebSuggestion
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.TogetherScreen
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList

/**
 * "Let guests suggest songs from a browser" on the phone (1.9.1 N7): the real [Together] with the real player and queue, a
 * browser played by the test over HTTP on this computer, and the host's page.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h2400dp-xhdpi")
class TogetherWebTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer
    private lateinit var together: Together
    private val local = InetAddress.getLoopbackAddress()
    private val closing = ArrayList<AutoCloseable>()

    private fun song(ch: Char, title: String, explicit: Boolean = false) = Song(ch.toString().repeat(11), title, listOf(ArtistRef("Made-up Artist")), durationSec = 200, explicit = explicit)
    private val a = song('a', "First made-up song")
    private val b = song('b', "Second made-up song")
    private val d = song('d', "Suggested made-up song")
    private val e = song('e', "Another made-up song")
    private val x = song('x', "Explicit made-up song", explicit = true)

    @Before fun setUp() {
        player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
        together = Together(app, c)
        together.openServer = { ServerSocket(0, 5, local) }
        together.webPort = 0
        together.webAllows = { it.isLoopbackAddress }
        together.searchForTest = { listOf(b, d, e, x) }
    }

    @After fun tearDown() {
        together.leave()
        closing.forEach { runCatching { it.close() } }
        idle()
        c.together.showForTest(TogetherState.Idle)
        c.player.testPlayer = null
        player.release()
        c.player.partySpeed = null
        c.queue.followingHost = false
        c.settings.setExplicitContent(ExplicitContent.SHOW)
        soon("the setting back") { c.settings.current.behavior.explicitContent == ExplicitContent.SHOW }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
    private fun soon(what: String, ok: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!ok()) { check(System.nanoTime() < until) { "timed out waiting for $what" }; idle(); Thread.sleep(2) }
    }

    private fun hosting() = together.state.value as TogetherState.Hosting
    private fun host() {
        c.player.playQueue(listOf(a, b), 0, QueueSource(QueueKind.LIBRARY, "Songs"))
        c.player.refreshForTest()
        together.host()
        soon("the session") { together.state.value is TogetherState.Hosting }
    }
    private fun webOn(): PartyWebView {
        together.setWebGuests(true)
        soon("the page") { hosting().web != null }
        return hosting().web!!
    }

    /** Asked from a thread of its own: the main thread answers for the player meanwhile. */
    private fun ask(port: Int, method: String, path: String, body: String = "", key: String = ""): Pair<String, String> {
        val answer = CompletableFuture.supplyAsync {
            Socket(local, port).use { s ->
                s.soTimeout = 30_000
                s.getOutputStream().write("$method $path HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Prism: 1\r\nCookie: ${PartyWeb.COOKIE}=$key\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                s.getInputStream().readBytes().decodeToString().let { it.substringBefore("\r\n\r\n") to it.substringAfter("\r\n\r\n") }
            }
        }
        soon("$path") { answer.isDone }
        return answer.get()
    }
    private fun join(w: PartyWebView, name: String): String =
        ask(w.port, "POST", "/api/join", """{"invite":"${w.invite}","name":"$name"}""").first.substringAfter("${PartyWeb.COOKIE}=").substringBefore(';')
    private fun listening(port: Int) = runCatching { Socket(local, port).close() }.isSuccess
    private fun upNext() = c.player.upNext.value.mapNotNull { c.player.queue.value.getOrNull(it)?.song?.id }

    @Test fun aSuggestionGoesTheWayOfAPrismGuestsSong() {
        host()
        assertNull("off as it starts", hosting().web)
        val w = webOn()
        // A guest with Prism is in as well.
        val link = Link(Socket(local, hosting().port)).also { closing += it }
        val got = CopyOnWriteArrayList<Msg>()
        Thread { while (true) got += link.read() ?: break }.apply { isDaemon = true }.start()
        link.send(Msg.Hello("Kim", hosting().code, speaks = Msg.VERSION, device = "k"))
        soon("Kim") { hosting().guests == listOf("Kim") }

        val key = join(w, "Sam")
        val page = ask(w.port, "GET", "/api/state", key = key).second
        assertTrue(page, page.contains(a.title) && page.contains(b.title) && !page.contains("Kim"))
        assertTrue(ask(w.port, "POST", "/api/search", """{"q":"a"}""", key).second.contains(d.title))
        assertTrue(ask(w.port, "POST", "/api/suggest", """{"id":"${b.id}"}""", key).second.contains("queued"))
        assertTrue(ask(w.port, "POST", "/api/suggest", """{"id":"${d.id}"}""", key).second.contains("waiting"))
        soon("the host to see it") { hosting().web!!.waiting.size == 1 }
        assertEquals("Sam", hosting().web!!.waiting.single().by)
        assertFalse(d.id in upNext())
        together.answerSuggestion(hosting().web!!.waiting.single().id, yes = true)
        soon("the song in the queue") { c.player.refreshForTest(); d.id in upNext() }
        assertEquals("one of the listener's own, as any song they add", true, d.id in c.queue.userQueued.value)
        assertEquals("Sam", hosting().addedBy[d.id])
        soon("Kim told") { got.any { it is Msg.Added && it.by == "Sam" && it.song.id == d.id } }
        soon("the page told") { ask(w.port, "GET", "/api/state", key = key).second.contains("\"fate\":\"added\"") }
        soon("nothing waiting") { hosting().web!!.waiting.isEmpty() }
    }

    @Test fun withoutAskingAndNoExplicitSongs() {
        c.settings.setExplicitContent(ExplicitContent.HIDE)
        soon("the setting") { c.settings.current.behavior.explicitContent == ExplicitContent.HIDE }
        host()
        val w = webOn()
        together.setWebAuto(true)
        soon("without asking") { hosting().web!!.auto }
        val key = join(w, "Sam")
        val found = ask(w.port, "POST", "/api/search", """{"q":"a"}""", key).second
        assertTrue(found, found.contains(e.title) && !found.contains(x.title))
        assertTrue(ask(w.port, "POST", "/api/suggest", """{"id":"${e.id}"}""", key).second.contains("added"))
        soon("the song in the queue") { c.player.refreshForTest(); e.id in upNext() }
        assertEquals("Sam", hosting().addedBy[e.id])
    }

    @Test fun itEndsWithTheSwitchTheSessionAndEachNewOneStartsWithoutIt() {
        together.setWebGuests(true)
        idle()
        assertTrue("not without a session", together.state.value is TogetherState.Idle)
        host()
        val first = webOn()
        assertTrue(listening(first.port))
        val key = join(first, "Sam")
        together.setWebGuests(false)
        soon("off") { hosting().web == null }
        assertFalse("the port is closed", listening(first.port))
        assertTrue("the session goes on", listening(hosting().port))
        val second = webOn()
        assertNotEquals(first.invite, second.invite)
        assertTrue("the old key opens nothing", ask(second.port, "GET", "/api/state", key = key).first.contains(" 401 "))
        together.leave()
        assertFalse("nor after the session", listening(second.port))
        host()
        idle()
        assertNull("off again", hosting().web)
        // On and off in a hurry: the last word counts.
        repeat(5) { together.setWebGuests(true); together.setWebGuests(false) }
        together.setWebGuests(true)
        soon("on") { hosting().web != null }
        val last = hosting().web!!.port
        together.setWebGuests(true); together.setWebGuests(false)
        soon("off") { hosting().web == null && !listening(last) }
    }

    /** The host's yes was on its way to the player when the page was switched off: the song doesn't go in any more. */
    @Test fun nothingGoesInOnceThePageIsOff() {
        host()
        val w = webOn()
        val key = join(w, "Sam")
        ask(w.port, "POST", "/api/search", """{"q":"a"}""", key)
        ask(w.port, "POST", "/api/suggest", """{"id":"${d.id}"}""", key)
        soon("the host to see it") { hosting().web!!.waiting.size == 1 }
        // (The main thread, this one, is busy until the port is closed.)
        together.answerSuggestion(hosting().web!!.waiting.single().id, yes = true)
        Thread.sleep(300)
        together.setWebGuests(false)
        val until = System.nanoTime() + 20_000_000_000L
        while (listening(w.port)) { check(System.nanoTime() < until) { "still open" }; Thread.sleep(5) }
        repeat(20) { idle(); Thread.sleep(10) }
        c.player.refreshForTest()
        assertFalse(d.id in upNext())
        assertNull(hosting().addedBy[d.id])
    }

    @Test fun theHostsPageShowsTheWayInAndWhatWaits() {
        val web = PartyWebView("192.168.1.2", PartyWeb.PORT, "123456", "ab".repeat(16), waiting = listOf(WebSuggestion(7, d, "Sam"), WebSuggestion(8, e, "Jo")), guessed = true)
        fun state(web: PartyWebView?) = TogetherState.Hosting("1234", "192.168.1.2", 47312, emptyList(), false, web = web)
        c.together.showForTest(state(null))
        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            PrismTheme(c.settings.current, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) { Box(Modifier.fillMaxSize()) { TogetherScreen(0.dp) } }
            }
        }
        fun shown(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        assertTrue(shown(tr(R.string.party_web_switch)))
        assertFalse("nothing more while it's off", shown(tr(R.string.party_web_auto)) || shown("123 456"))
        c.together.showForTest(state(web))
        compose.waitForIdle()
        for (t in listOf("123 456", "http://192.168.1.2:47326", tr(R.string.party_web_auto), tr(R.string.party_web_new_code), tr(R.string.party_web_waiting, 2), d.title, tr(R.string.party_web_from, "Sam"))) assertTrue(t, shown(t))
        assertNotNull(compose.onNodeWithContentDescription(tr(R.string.qr_code)).fetchSemanticsNode())
        compose.onNodeWithContentDescription("${tr(R.string.add)}: ${d.title}").performClick()
        compose.onNodeWithContentDescription("${tr(R.string.party_web_no_button)}: ${e.title}").performClick()
        compose.onNodeWithText(tr(R.string.party_web_switch)).assertExists()
        // The QR code is the page's address with the long way in.
        assertEquals("http://192.168.1.2:47326/#${"ab".repeat(16)}", web.link)
        assertNull(web.copy(address = null).link)
    }
}
