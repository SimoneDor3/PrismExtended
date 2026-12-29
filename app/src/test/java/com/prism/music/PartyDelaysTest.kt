package com.prism.music

import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.PartyDelays
import com.prism.music.playback.together.Msg
import com.prism.music.playback.together.PartyNote
import com.prism.music.playback.together.PartyStep
import com.prism.music.playback.together.TogetherState
import com.prism.music.playback.together.partyDelayWords
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.TogetherScreen
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder

/** 1.9.1 N6: the Listen together page says how each device keeps up and who added what; "Bluetooth delay" is kept per output. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h1600dp-xhdpi")
class PartyDelaysTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container

    /** A wired headset plugged in: the output in use. */
    @Before fun headset() {
        val wired = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES).build()
        shadowOf(app.getSystemService(AudioManager::class.java)).setOutputDevices(listOf(wired))
        c.headphoneEq.refreshOutput()
        assertEquals("wired", c.headphoneEq.output.value?.key)
    }

    @After fun tearDown() {
        c.together.showForTest(TogetherState.Idle)
        runBlocking { c.settings.editNow { it.clear() } }
    }

    private fun song(ch: Char, title: String) = Song(ch.toString().repeat(11), title, listOf(ArtistRef("Made-up Artist")), durationSec = 200)

    private fun show(state: TogetherState) {
        c.together.showForTest(state)
        compose.setContent {
            val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
            PrismTheme(c.settings.current, artworkColor = null) {
                CompositionLocalProvider(LocalContainer provides c, LocalNavigator provides nav) { Box(Modifier.fillMaxSize()) { TogetherScreen(0.dp) } }
            }
        }
        compose.waitForIdle()
    }

    private fun says(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().let { assert(it.isNotEmpty()) { "\"$text\" isn't on the page" } }

    private val people = listOf(
        Msg.Person(0, "Alex", PartyStep.IN_STEP.wire), Msg.Person(1, "Sam", PartyStep.CATCHING_UP.wire), Msg.Person(2, "Jo", PartyStep.OUT_OF_STEP.wire, PartyNote.WONT_PLAY.wire),
        Msg.Person(3, "Kim", PartyStep.OUT_OF_STEP.wire, PartyNote.AWAY.wire),
    )

    @Test fun theHostSeesEachDevice() {
        show(TogetherState.Hosting("1234", "192.168.1.2", 47312, listOf("Sam", "Jo", "Kim"), false, people))
        says("Alex · ${tr(R.string.party_host)} · ${tr(R.string.party_you)}")
        for (t in listOf(R.string.party_in_step, R.string.party_catching_up, R.string.party_wont_play_there, R.string.party_own_way, R.string.bluetooth_delay)) says(tr(t))
    }

    @Test fun aGuestSeesItselfAndWhoAddedWhat() {
        val now = Msg.State(listOf(song('a', "Now made up"), song('b', "Next made up")), 0, playing = true, sentAt = 0, guests = listOf("Sam"), addedBy = mapOf("b".repeat(11) to "Jo"))
        show(TogetherState.Guest("Alex", now, listenHere = true, inSync = true, step = PartyStep.CATCHING_UP, note = PartyNote.HOST_LOADING, people = people, you = 1))
        says(tr(R.string.party_host_loading, "Alex"))
        says("Sam · ${tr(R.string.party_you)}")
        says(tr(R.string.party_added_by, "Jo"))
        says(tr(R.string.bluetooth_delay))
    }

    @Test fun theSliderKeepsItForTheOutputInUse() {
        show(TogetherState.Guest("Alex", null, listenHere = true, inSync = true, step = PartyStep.IN_STEP, people = people, you = 1))
        val slider = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and hasContentDescription(tr(R.string.bluetooth_delay))
        compose.onNode(slider, useUnmergedTree = true).performSemanticsAction(SemanticsActions.SetProgress) { it(123f) }
        compose.waitForIdle()
        val kept = runBlocking { withTimeout(10_000) { c.settings.flow.first { it.behavior.partyDelays.isNotEmpty() } } }.behavior.partyDelays
        assertEquals(mapOf("wired" to 125), kept)
    }

    @Test fun whatsStoredIsBounded() {
        assertNull("not a map", PartyDelays.read("nonsense"))
        assertEquals(mapOf("a" to 300, "b" to -300), PartyDelays.read("""{"a":9999,"b":-9999,"c":0}"""))
        var all = emptyMap<String, Int>()
        for (i in 1..100) all = PartyDelays.with(all, "k$i", i)
        assertEquals(PartyDelays.KEPT, all.size)
        assertEquals("the last ones used", 100, all["k100"])
        assertEquals(all - "k100", PartyDelays.with(all, "k100", 0))
        assertEquals(all, PartyDelays.read(PartyDelays.write(all)))
        assertEquals(tr(R.string.none), partyDelayWords(0))
        assertEquals(tr(R.string.party_delay_late, 40), partyDelayWords(40))
        assertEquals(tr(R.string.party_delay_early, 40), partyDelayWords(-40))
    }
}
