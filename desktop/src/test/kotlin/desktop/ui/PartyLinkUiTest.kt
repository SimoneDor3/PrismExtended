package desktop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.prism.music.R
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.playback.together.PartyLink
import com.prism.music.playback.together.PlanPace
import com.prism.music.tr
import com.prism.music.ui.screens.settings.SettingsGroup
import desktop.connect.DesktopTogether
import desktop.connect.TogetherState
import desktop.player.PlayerState
import desktop.test.TestSettings
import desktop.ui.connect.ByLinkRows
import desktop.ui.connect.PartyLinkDialogs
import desktop.ui.connect.PartyLinkRows
import desktop.ui.connect.lineUpOf
import desktop.ui.debug.FakePlayer
import desktop.ui.theme.PrismDesktopTheme
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A party by link's rows and questions on Windows (1.9.1, #423), clicked, and drawn into build/party-link/. */
@OptIn(ExperimentalTestApi::class)
class PartyLinkUiTest {
    private fun song(ch: Char, title: String, live: Boolean = false) = Song(ch.toString().repeat(10) + "A", title, listOf(ArtistRef("Test Artist")), durationSec = 200, isLive = live)
    private val songs = listOf(song('a', "First made-up song"), song('b', "Second made-up song"), song('c', "Third made-up song"), song('d', "A made-up station", live = true))
    private val player = FakePlayer(PlayerState(queue = songs, index = 0, playing = false, durationMs = 200_000, volume = 0f), System::nanoTime)
    @Volatile private var now = 1_800_000_000_000L
    private val together = DesktopTogether(player, { "Sam" }, home = { null }, partyClock = { now }, songDetails = { ids -> songs.filter { it.id in ids } })
    private val copied = ArrayList<String>()

    @After fun tearDown() { together.close(); com.prism.music.Strings.setLanguageForTest(null) }

    private fun DesktopComposeUiTest.show(dark: Boolean = true, font: Float = 1f, rtl: Boolean = false) = setContent {
        PrismDesktopTheme(settings = TestSettings.fresh().current, systemDark = dark) {
            CompositionLocalProvider(LocalDensity provides Density(1f, font), LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box {
                        val s by together.state.collectAsState()
                        Column {
                            SettingsGroup(tr(R.string.listen_together)) {
                                (s as? TogetherState.ByLink)?.let { ByLinkRows(together, it, { b -> b() }) { l -> copied += l } }
                                    ?: PartyLinkRows(together) { lineUpOf(player.state.value) }
                            }
                        }
                        PartyLinkDialogs(together, { it() }) { copied += it }
                    }
                }
            }
        }
    }

    private fun DesktopComposeUiTest.shown(text: String) = onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun DesktopComposeUiTest.picture(name: String) {
        waitForIdle()
        // (A question is a window of its own: the last root is the one on top.)
        val roots = onAllNodes(isRoot())
        val top = roots.fetchSemanticsNodes().lastIndex
        val bytes = Image.makeFromBitmap(roots[top].captureToImage().asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)!!.bytes
        File("../build/party-link").apply { mkdirs() }.resolve("windows-$name.png").writeBytes(bytes)
    }

    @Test fun aLinkIsMadeCopiedAndAnswered() = runDesktopComposeUiTest(900, 760) {
        show()
        onNodeWithText(tr(R.string.party_link_title)).performClick()
        assertTrue("what is left out is said", shown(tr(R.string.party_link_left_out, 1)))
        onNodeWithText(tr(R.string.party_link_in_minutes, 15)).performClick()
        onNodeWithText(tr(R.string.copy_link)).performClick()
        waitUntil(timeoutMillis = 10_000) { copied.isNotEmpty() }
        val plan = PartyLink.findIn(copied.single(), now)!!.plan!!
        assertEquals("the music there is, the station left out", songs.take(3).map { it.id }, plan.songs.map { it.id })
        assertEquals(now + 15 * 60_000, plan.startMs)
        // Whoever made it is asked as everyone else is; nothing plays before "Join".
        waitUntil(timeoutMillis = 10_000) { shown(tr(R.string.party_link_starts_in, "15:00")) }
        assertEquals(TogetherState.Idle, together.state.value)
        assertTrue(player.playQueueCalls.isEmpty())
        onNodeWithText(tr(R.string.join_2)).performClick()
        waitUntil(timeoutMillis = 10_000) { together.state.value is TogetherState.ByLink }
        waitUntil(timeoutMillis = 10_000) { shown(tr(R.string.leave)) && shown("15:00") }
        onNodeWithText(tr(R.string.leave)).performClick()
        waitUntil(timeoutMillis = 10_000) { together.state.value == TogetherState.Idle }
    }

    @Test fun aLinkIsPastedAndABrokenOneIsSaid() = runDesktopComposeUiTest(900, 760) {
        show()
        fun paste(text: String) {
            onNodeWithText(tr(R.string.d_party_paste)).performClick()
            onNode(hasSetTextAction()).performTextInput(text)
            onNodeWithText(tr(R.string.open)).performClick()
        }
        val link = PartyLink.of(PartyLink.pick(songs).plan(now - 250_000))!!
        paste(link.dropLast(3))
        waitUntil(timeoutMillis = 10_000) { shown(tr(R.string.party_link_bad)) }
        onNodeWithText(tr(R.string.close)).performClick()
        paste("Listen with me: $link")
        waitUntil(timeoutMillis = 10_000) { shown(tr(R.string.party_link_is_on)) }
        assertTrue(shown(tr(R.string.party_link_song_of, 2, 3)))
        assertFalse(player.state.value.playing)
        onNodeWithText(tr(R.string.join_2)).performClick()
        waitUntil(timeoutMillis = 10_000) { player.state.value.current?.id == songs[1].id && player.state.value.playing }
        waitUntil(timeoutMillis = 10_000) { shown("Second made-up song") }
        now += 60 * 60_000
        together.opened.value = PartyLink.findIn(link, now)
        waitUntil(timeoutMillis = 10_000) { shown(tr(R.string.party_link_over)) }
        assertNotNull(onNodeWithText(tr(R.string.party_link_play_songs)).fetchSemanticsNode())
    }

    private fun pictures(look: String, dark: Boolean = true, font: Float = 1f, rtl: Boolean = false) = runDesktopComposeUiTest(900, 900) {
        if (rtl) com.prism.music.Strings.setLanguageForTest("ar")
        show(dark, font, rtl)
        picture("page-$look")
        together.making.value = songs
        waitUntil(timeoutMillis = 10_000) { shown(tr(R.string.party_link_starts)) }
        picture("make-$look")
        together.making.value = null
        val plan = PartyLink.pick(songs).plan(now + 15 * 60_000)
        together.opened.value = PartyLink.Found(plan)
        waitUntil(timeoutMillis = 10_000) { shown(tr(R.string.party_link_queue_back)) }
        picture("answer-$look")
        together.opened.value = null
        together.joinByLink(plan)
        waitUntil(timeoutMillis = 10_000) { shown(tr(R.string.d_party_waits)) }
        picture("waiting-$look")
        now = plan.startMs + 250_000
        together.lookAtParty()
        waitUntil(timeoutMillis = 20_000) { (together.state.value as? TogetherState.ByLink)?.index == 1 && player.state.value.playing }
        player.pause()
        waitUntil(timeoutMillis = 20_000) { (together.state.value as? TogetherState.ByLink)?.pace == PlanPace.LEFT }
        waitUntil(timeoutMillis = 10_000) { shown(tr(R.string.party_link_catch_up)) }
        picture("left-$look")
    }

    @Test fun drawnDark() = pictures("dark")
    @Test fun drawnLight() = pictures("light", dark = false)
    @Test fun drawnLargest() = pictures("largest", font = 1.5f)
    @Test fun drawnArabic() = pictures("arabic", rtl = true)
}
