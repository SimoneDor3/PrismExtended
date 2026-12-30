package com.prism.music.ui.player.live

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismActivity
import com.prism.music.PrismApp
import com.prism.music.R
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveDevice
import com.prism.music.sync.live.LiveNow
import com.prism.music.sync.live.LiveSong
import com.prism.music.sync.live.LiveState
import com.prism.music.tr
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 1.9.1 (I379): the live view in Prism itself (MainActivity): the mini player's place, the line over it, and its player. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
internal class LiveMainTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val c get() = ApplicationProvider.getApplicationContext<PrismApp>().container
    private lateinit var player: ExoPlayer
    private lateinit var scenario: ActivityScenario<PrismActivity>

    private val now = LiveNow(
        LiveDevice("pc", "Living room PC", true), LiveSong("s1", "Northern Lights", "Ava Lune"), playing = true, buffering = false,
        LiveClock(61_000, LiveClock.steady(), 0f, 244_000), 244_000, emptyList(), 40,
    )

    private fun start(on: Boolean, whatsNew: Boolean = false) {
        runBlocking {
            c.settings.editNow { it.clear() }
            c.settings.setOnboarded(true); c.settings.setReduceMotion(true); c.settings.setLiveView(on)
            withTimeout(10_000) { c.settings.flow.first { it.onboarded && it.reduceMotion && it.behavior.liveView == on } }
        }
        c.returningUser = true
        // What's new would stand over everything, and take Back.
        val app = ApplicationProvider.getApplicationContext<PrismApp>()
        if (whatsNew) app.getSharedPreferences("tour", 0).edit().clear().commit() else com.prism.music.ui.tour.Tour.markSeen(app)
        scenario = ActivityScenario.launch(PrismActivity::class.java)
    }

    /** What the link behind it shows. */
    @Suppress("UNCHECKED_CAST")
    private fun link(s: LiveState) {
        val f = c.live.javaClass.getDeclaredField("_state").apply { isAccessible = true }
        (f.get(c.live) as MutableStateFlow<LiveState>).value = s
    }

    @Suppress("UNCHECKED_CAST")
    private fun here(song: Song?) {
        val f = c.player.javaClass.getDeclaredField("_current").apply { isAccessible = true }
        (f.get(c.player) as MutableStateFlow<Song?>).value = song
    }

    @Suppress("UNCHECKED_CAST")
    private fun together(s: com.prism.music.playback.together.TogetherState) {
        val f = c.together.javaClass.getDeclaredField("_state").apply { isAccessible = true }
        (f.get(c.together) as MutableStateFlow<com.prism.music.playback.together.TogetherState>).value = s
    }

    private fun there(tag: String) = compose.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun waitFor(what: String, until: () -> Boolean) =
        runCatching { compose.waitUntil(15_000, until) }.getOrElse { throw AssertionError("never: $what (player ${there(LiveTags.PLAYER)}, mini ${there(LiveTags.MINI)}, own mini ${there("miniPlayer")}, link ${c.live.state.value::class.simpleName})", it) }

    @Before fun begin() {
        // The app's own start does this; nothing is run by it here.
        val app = ApplicationProvider.getApplicationContext<PrismApp>()
        if (!androidx.work.WorkManager.isInitialized()) androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build())
        // Robolectric has no playback service to bind: the player under test stands in for it.
        org.robolectric.Shadows.shadowOf(app).declareComponentUnbindable(android.content.ComponentName(app, com.prism.music.playback.PlaybackService::class.java))
        player = ExoPlayer.Builder(ApplicationProvider.getApplicationContext()).build()
        c.player.testPlayer = player
    }

    @After fun end() {
        runCatching { link(LiveState.None) }
        together(com.prism.music.playback.together.TogetherState.Idle)
        here(null)
        if (::scenario.isInitialized) scenario.close()
        c.player.testPlayer = null
        player.release()
        runBlocking { c.settings.editNow { it.clear() } }
    }

    @Test fun theMiniPlayerThePlayerAndTheLine() {
        start(on = true)
        link(LiveState.Elsewhere(now))
        waitFor("the other device's mini player") { there(LiveTags.MINI) }
        assertFalse(there("miniPlayer"))
        compose.onNode(hasText("Northern Lights") and androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).performSemanticsAction(SemanticsActions.OnClick)
        // Listen Together's line makes way for it as the mini player does.
        together(com.prism.music.playback.together.TogetherState.Hosting("ABCD", null, 0, emptyList(), false))
        waitFor("its player") { there(LiveTags.PLAYER) && !there(LiveTags.MINI) }
        compose.waitForIdle()
        val line = hasText("ABCD", substring = true)
        assertTrue(compose.onAllNodes(line, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        // Back closes it, as this phone's.
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("closed, the mini player back") { !there(LiveTags.PLAYER) && there(LiveTags.MINI) && compose.onAllNodes(line, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        together(com.prism.music.playback.together.TogetherState.Idle)
        // Both play: this phone's own mini player, and the line.
        here(Song("m1", "My own song", listOf(ArtistRef("Someone")), durationSec = 200))
        link(LiveState.Also(now))
        waitFor("the line") { there("miniPlayer") && there(LiveTags.ALSO) && !there(LiveTags.MINI) }
        compose.onNode(hasText(tr(R.string.live_playing_too, now.device.name))).performSemanticsAction(SemanticsActions.OnClick)
        waitFor("its player from the line") { there(LiveTags.PLAYER) }
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("closed") { !there(LiveTags.PLAYER) && there("miniPlayer") }
    }

    /** "The guide" in What's new opens a page: the other device's player would cover it. */
    @Test fun aPageOpenedFromWhatsNewIsNotUnderThePlayer() {
        start(on = true, whatsNew = true)
        link(LiveState.Elsewhere(now))
        waitFor("the other device's mini player") { there(LiveTags.MINI) }
        compose.onNode(hasText("Northern Lights") and androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor("its player") { there(LiveTags.PLAYER) }
        fun press(words: String) = compose.onNode(hasText(words) and androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor("What's new") { compose.onAllNodes(hasText(tr(R.string.start))).fetchSemanticsNodes().isNotEmpty() }
        press(tr(R.string.start))
        repeat(12) {
            compose.waitForIdle()
            if (!there(com.prism.music.ui.tour.WHATS_NEW_MORE_TAG)) press(tr(R.string.widget_next))
        }
        compose.onNode(hasTestTag(com.prism.music.ui.tour.WHATS_NEW_MORE_TAG)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor("the page, no player over it") { !there(LiveTags.PLAYER) && there(LiveTags.MINI) }
    }

    @Test fun withTheSwitchOffThereIsNothing() {
        start(on = false)
        link(LiveState.Elsewhere(now))
        compose.waitForIdle()
        assertFalse(there(LiveTags.MINI) || there(LiveTags.ALSO) || there(LiveTags.PLAYER))
        here(Song("m1", "My own song", listOf(ArtistRef("Someone")), durationSec = 200))
        waitFor("this phone's mini player") { there("miniPlayer") }
        link(LiveState.Also(now))
        compose.waitForIdle()
        assertTrue(there("miniPlayer") && !there(LiveTags.ALSO) && !there(LiveTags.MINI))
    }
}
