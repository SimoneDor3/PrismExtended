package desktop.ui.resting

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.dp
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.ImmersiveLyrics
import com.prism.music.data.prefs.LyricsSource
import com.prism.music.data.prefs.PlayerBackground
import com.prism.music.data.prefs.PlayerLayout
import com.prism.music.data.prefs.ScrubberStyle
import com.prism.music.data.prefs.VisualizerStyle
import com.prism.music.playback.VisualizerTap
import com.prism.music.ui.components.LocalHiddenByPlayer
import desktop.lyrics.ui.LyricsSyncEditor
import desktop.lyrics.ui.SyncPlayer
import desktop.os.ScreenAwake
import desktop.player.PlayerState
import desktop.ui.PrismDesktopShell
import desktop.ui.components.LocalDesktopImageLoader
import desktop.ui.debug.FakePlayer
import desktop.ui.lyrics.LyricsLoader
import desktop.ui.player.AmbientScreen
import desktop.ui.player.PlayerTestKit
import desktop.ui.player.SleepBadge
import desktop.ui.state.FullPlayerTab
import desktop.ui.screens.FullPlayerView
import desktop.ui.screens.PlayerPageMemory
import desktop.ui.state.DesktopNavigator
import desktop.ui.state.Route
import desktop.ui.state.SearchSections
import desktop.ui.state.SearchSource
import desktop.ui.state.WithPlayhead
import desktop.ui.state.seenState
import desktop.ui.theme.PrismDesktopTheme
import desktop.ui.tour.DesktopCoach
import desktop.ui.tour.DesktopCoachLayer
import desktop.ui.tour.DesktopCoachStep
import desktop.ui.tour.DesktopTourAnchor
import desktop.ui.tour.DesktopTourAnchors
import desktop.ui.tour.DesktopTourState
import desktop.video.SungLine
import desktop.video.TestMedia
import desktop.video.VideoSource
import desktop.video.VideoStream
import desktop.video.VideoSurface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 1.9.1 (PC3): a minimized window asks for no frames however much the music moves, what's paused or idle draws nothing by
 * itself, and a window seen again is right at once. Everything is drawn without a window ([RestingScene]).
 */
internal class RestingWindowTest {
    private var hidden by mutableStateOf(false)
    private val base = AppSettings()
    private var lyricsOpen = true
    private lateinit var player: FakePlayer
    private lateinit var scene: RestingScene

    @Before fun keep() { lyricsOpen = PlayerPageMemory.lyricsOpen; PlayerPageMemory.lyricsOpen = true }
    @After fun back() { PlayerPageMemory.lyricsOpen = lyricsOpen; DesktopCoach.skip(); if (::scene.isInitialized) scene.close() }

    /** Ninety made-up lines, two seconds each. */
    private val longLyrics = Lyrics(LyricsSource.LYRICSPLUS, synced = true, lines = List(90) { i -> PlayerTestKit.line(i * 2_000L, i * 2_000L + 1_900, "Made-up line number $i") })

    private fun song(playing: Boolean = true, at: Long = 3_000, title: String? = null) = FakePlayer(
        PlayerState(
            queue = listOf(PlayerTestKit.songA.let { if (title != null) it.copy(title = title) else it }, PlayerTestKit.songB),
            index = 0, durationMs = 200_000, positionMs = at, playing = playing,
        ),
        runsBy = { if (::scene.isInitialized) scene.now * 1_000_000L else 0L },
    )

    /** The player says where it is, as the real one does five times a second. */
    private fun tick() { if (scene.now - ticked >= 200) { ticked = scene.now; player.setVolume(player.state.value.volume) } }
    private var ticked = 0L

    @Composable private fun Around(settings: AppSettings, content: @Composable () -> Unit) {
        val images = androidx.compose.runtime.remember { PlayerTestKit.imageLoader() }
        CompositionLocalProvider(LocalDesktopImageLoader provides images, LocalHiddenByPlayer provides { hidden }) {
            PrismDesktopTheme(settings = settings, systemDark = true, content = content)
        }
    }

    private fun shell(settings: AppSettings = base, route: Route = Route.Home, lyrics: Lyrics = PlayerTestKit.lyrics) {
        scene = RestingScene {
            Around(settings) {
                PrismDesktopShell(
                    player = player, searchSource = SearchSource { SearchSections() }, lyricsLoader = LyricsLoader { lyrics },
                    navigator = DesktopNavigator(route), modifier = Modifier.size(1200.dp, 760.dp),
                )
            }
        }
        scene.settle()
    }

    private fun fullPlayer(settings: AppSettings, lyrics: Lyrics = PlayerTestKit.lyrics, output: (() -> String?)? = null) {
        scene = RestingScene {
            Around(settings) {
                WithPlayhead(player.seenState()) { now ->
                    FullPlayerView(
                        now, false, FullPlayerTab.UP_NEXT, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, { _, _ -> },
                        lyricsLoader = LyricsLoader { lyrics }, positionNow = player::positionNow, outputDevice = output,
                    )
                }
            }
        }
        scene.settle()
    }

    /** The window goes; what was fading as it went (a cover that has just loaded, a button) ends. */
    private fun minimize(each: () -> Unit = {}) { hidden = true; scene.run(2_000, realMs = 2, each = each) }

    /** Moves while it's seen, stands still while it isn't (once what was fading as it went has ended), moves on when it's back. */
    private fun movesOnlyWhileSeen(what: String, atLeast: Int = 20, each: () -> Unit = {}) {
        val seen = scene.framesIn(1_600, each = each)
        assertTrue("$what moves while it's seen: $seen frames in 1.6 s", seen >= atLeast)
        minimize(each)
        assertEquals("$what: frames in 5 s minimized; ${scene.lastDrawn()}", 0, scene.framesIn(5_000, each = each))
        hidden = false
        scene.run(48, each = each)
        val back = scene.framesIn(1_600, each = each)
        assertTrue("$what moves again: $back frames in 1.6 s", back >= atLeast)
    }

    // ------------------------------------------------------------ Minimized with the music on

    @Test fun theWindowWithItsPlayerBar() {
        player = song()
        shell()
        scene.run(208, each = ::tick)
        assertEquals("0:09", scene.textOf("player_bar_position"))
        val seen = scene.framesIn(5_000, each = ::tick)
        assertTrue("the bar moves on while seen: $seen", seen >= 5)
        minimize(::tick)
        assertEquals("frames in 30 s minimized", 0, scene.framesIn(30_000, each = ::tick))
        hidden = false
        scene.run(32)
        val s = player.state.value.positionMs / 1000
        assertEquals("the place is right in two frames", "%d:%02d".format(s / 60, s % 60), scene.textOf("player_bar_position"))
    }

    @Test fun aNewSongWhileMinimizedIsThereAtOnce() {
        player = song()
        shell()
        hidden = true
        scene.run(5_000, each = ::tick)
        player.next()
        scene.run(5_000, each = ::tick)
        assertEquals("and then it's still again", 0, scene.framesIn(10_000, each = ::tick))
        hidden = false
        scene.run(32)
        assertEquals("Glass Orchard", scene.textOf("player_bar_title"))
        assertTrue(scene.textOf("player_bar_position") in listOf("0:14", "0:15"))
    }

    @Test fun theFullPlayersLyrics() {
        player = song()
        fullPlayer(base.copy(player = base.player.copy(background = PlayerBackground.BLACK)), longLyrics)
        movesOnlyWhileSeen("the lyrics", atLeast = 60, each = ::tick)
    }

    /** Back after a minute, the line sung by then is in its place in the third frame, not on its way there. */
    @Test fun theLyricsAreAtTheRightLineAtOnce() {
        player = song(at = 1_000)
        fullPlayer(base.copy(player = base.player.copy(background = PlayerBackground.BLACK)), longLyrics)
        hidden = true
        scene.run(60_000, step = 16, each = ::tick)
        player.seekTo(90_300)
        scene.run(208, each = ::tick)
        hidden = false
        scene.run(64, each = ::tick)
        fun place(): Rect? = scene.saying("Made-up line number 45")?.boundsInRoot
        val first = place()
        assertNotNull("the line being sung is on screen", first)
        assertTrue("and in view: $first", first!!.top > 60f && first.bottom < 660f)
        scene.run(700, each = ::tick)
        assertEquals("where it stays", first.top, place()!!.top, 2f)
    }

    private val quiet get() = base.copy(player = base.player.copy(background = PlayerBackground.BLACK))
    private fun closedLyrics() { PlayerPageMemory.lyricsOpen = false }
    private val remembers get() = quiet.copy(behavior = quiet.behavior.copy(playerRemembersPage = true))

    @Test fun theRecord() {
        closedLyrics(); player = song()
        fullPlayer(remembers.copy(player = remembers.player.copy(layout = PlayerLayout.VINYL)))
        movesOnlyWhileSeen("the record")
    }

    @Test fun theTape() {
        closedLyrics(); player = song()
        fullPlayer(remembers.copy(player = remembers.player.copy(layout = PlayerLayout.CASSETTE)))
        movesOnlyWhileSeen("the tape")
    }

    @Test fun theMovingColors() {
        closedLyrics(); player = song()
        fullPlayer(remembers.copy(player = remembers.player.copy(background = PlayerBackground.MESH)))
        movesOnlyWhileSeen("the color mesh", atLeast = 10)
    }

    @Test fun theRibbons() {
        closedLyrics(); player = song()
        fullPlayer(remembers.copy(scrubberStyle = ScrubberStyle.RIBBONS))
        movesOnlyWhileSeen("the ribbons")
    }

    @Test fun aLongTitle() {
        closedLyrics(); player = song(title = "A made-up title so long that it can never fit beside the buttons of any player however wide")
        fullPlayer(remembers)
        assertNotNull(scene.tagged("full_player_title_scrolling"))
        movesOnlyWhileSeen("the title", atLeast = 0)
    }

    @Test fun theVisualizerNeitherMovesNorListens() {
        closedLyrics(); player = song()
        fullPlayer(remembers.copy(visualizer = VisualizerStyle.BARS))
        assertTrue("it hears the sound while seen", VisualizerTap.listening)
        minimize()
        assertFalse("minimized, the sound isn't looked at", VisualizerTap.listening)
        assertEquals("frames minimized; ${scene.lastDrawn()}", 0, scene.framesIn(5_000))
        hidden = false
        scene.run(48)
        assertTrue(VisualizerTap.listening)
        assertTrue(scene.framesIn(1_600) >= 20)
        hidden = true
        scene.run(48)
        hidden = false
        scene.run(48)
        scene.close()
        assertFalse("nobody is left listening", VisualizerTap.listening)
        scene = RestingScene { }
    }

    @Test fun theFullWindowView() {
        player = song()
        for (where in listOf(ImmersiveLyrics.FULL, ImmersiveLyrics.LOW)) {
            hidden = false
            fullPlayer(base.copy(immersivePlayer = true, immersiveLyrics = where), longLyrics)
            movesOnlyWhileSeen("the full window view (${where.name})")
            scene.close()
        }
        scene = RestingScene { }
    }

    @Test fun theSoundDevicesNameIsntLookedUp() {
        closedLyrics(); player = song(playing = false)
        val asked = AtomicInteger()
        val s = remembers.copy(showOutputDevice = true)
        fullPlayer(s, output = { asked.incrementAndGet(); "Made-up speakers" })
        assertTrue("asked while seen", asked.get() > 0)
        hidden = true
        scene.run(100, realMs = 5)
        val before = asked.get()
        scene.run(60_000, step = 200, realMs = 2)
        assertEquals("minimized", before, asked.get())
        hidden = false
        scene.run(100, realMs = 10)
        assertTrue("at once when it's back", asked.get() > before)
    }

    @Test fun theScreenMaySleepWhileMinimized() {
        val calls = ArrayList<Int>()
        val before = ScreenAwake.call
        ScreenAwake.call = { calls += it }
        try {
            closedLyrics(); player = song()
            fullPlayer(remembers.copy(behavior = remembers.behavior.copy(playerScreenOn = true)))
            assertEquals(listOf(ScreenAwake.HOLD_FLAGS), calls)
            hidden = true; scene.run(100)
            assertEquals(listOf(ScreenAwake.HOLD_FLAGS, ScreenAwake.RELEASE_FLAGS), calls)
            hidden = false; scene.run(100)
            assertEquals(ScreenAwake.HOLD_FLAGS, calls.last())
            scene.close()
            assertEquals(ScreenAwake.RELEASE_FLAGS, calls.last())
            scene = RestingScene { }
        } finally { ScreenAwake.call = before }
    }

    @Test fun theAmbientScreen() {
        val calls = ArrayList<Int>()
        val before = ScreenAwake.call
        ScreenAwake.call = { calls += it }
        try {
            player = song()
            var clocks = 0
            var places = 0
            scene = RestingScene {
                Around(base) {
                    AmbientScreen(player.state.value, LyricsLoader { longLyrics }, positionNow = { places++; player.positionNow() }, onExit = {}, nowMs = { clocks++; if (::scene.isInitialized) scene.now else 0L })
                }
            }
            scene.settle()
            minimize()
            clocks = 0; places = 0
            assertEquals(0, scene.framesIn(60_000, step = 50))
            assertEquals("the clock and the lyrics aren't looked at", 0 to 0, clocks to places)
            assertEquals("the screen may sleep", ScreenAwake.RELEASE_FLAGS, calls.last())
            hidden = false
            scene.run(48)
            assertEquals(ScreenAwake.HOLD_FLAGS, calls.last())
            assertNotNull("the line sung now", scene.saying("Made-up line number ${player.positionNow() / 2_000}"))
        } finally { ScreenAwake.call = before }
    }

    /** Its hairline goes on with the song in the window itself, where the pages around it are not told the playhead. */
    @Test fun theAmbientScreensHairlineGoesOnInTheWindow() {
        player = song()
        shell(lyrics = Lyrics(LyricsSource.LYRICSPLUS, synced = false, lines = emptyList()))
        scene.click("player_bar_lyrics"); scene.run(1_500, realMs = 2, each = ::tick)
        scene.click("full_player_menu"); scene.run(500, each = ::tick)
        scene.click("player_menu_ambient")
        scene.run(2_000, realMs = 2, each = ::tick)
        assertNotNull("the Ambient screen is up", scene.tagged("ambient_progress"))
        // How far the bright part of the bottom line reaches, across a window 1200 wide and a song of 200 seconds.
        fun reach(): Int { val p = scene.picture(); return (0 until p.width).last { x -> p[x, p.height - 1].let { maxOf(it.red, it.green, it.blue) } > 0.3f } }
        fun right() = (player.state.value.positionMs * 6 / 1_000).toInt()
        assertEquals("where the song is", right().toFloat(), reach().toFloat(), 4f)
        scene.run(20_000, each = ::tick)
        assertEquals("and twenty seconds on", right().toFloat(), reach().toFloat(), 4f)
        minimize(::tick)
        assertEquals(0, scene.framesIn(5_000, each = ::tick))
        hidden = false
        scene.run(48)
        assertEquals("right at once when it's back", right().toFloat(), reach().toFloat(), 4f)
    }

    @Test fun theLineUnderAVideo() {
        player = song()
        var places = 0
        scene = RestingScene { Around(base) { SungLine(longLyrics, { places++; player.positionNow() }) } }
        scene.settle(1_000)
        hidden = true
        scene.run(100)
        places = 0
        scene.run(20_000)
        assertEquals(0, places)
        hidden = false
        scene.run(400)
        assertNotNull(scene.saying("Made-up line number ${player.positionNow() / 2_000}"))
    }

    @Test fun theLyricsSyncEditor() {
        player = song()
        var places = 0
        val sync = SyncPlayer({ PlayerTestKit.songA.id }, { true }, { places++; player.positionNow() }, { 200_000 }, {}, {})
        scene = RestingScene { Around(base) { LyricsSyncEditor(PlayerTestKit.songA, longLyrics.lines, sync, { true }, null, {}) } }
        scene.settle(1_000)
        hidden = true
        scene.run(100)
        places = 0
        assertEquals(0, scene.framesIn(5_000))
        assertEquals(0, places)
        hidden = false
        scene.run(100)
        assertTrue(places > 0)
    }

    @Test fun theSleepTimersMinutes() {
        val s = PlayerState(queue = listOf(PlayerTestKit.songA), index = 0, sleepAtMs = System.currentTimeMillis() + 20 * 60_000L)
        scene = RestingScene(300, 100) { Around(base) { SleepBadge(s, {}) } }
        scene.settle(1_000)
        assertTrue("it looks at the clock while seen", scene.framesIn(60_000, step = 500, realMs = 2) >= 3)
        hidden = true
        scene.run(500)
        assertEquals(0, scene.framesIn(120_000, step = 500, realMs = 2))
    }

    @Test fun theToursPulse() {
        DesktopCoach.start(listOf(DesktopCoachStep(anchor = DesktopTourAnchor.PLAYER_BAR, caption = "A made-up step")))
        DesktopTourAnchors.record(DesktopTourAnchor.PLAYER_BAR, this, Rect(100f, 100f, 300f, 200f))
        scene = RestingScene(800, 600) { Around(base) { DesktopCoach.run?.let { DesktopCoachLayer(it, DesktopTourState()) } } }
        scene.settle(1_000)
        movesOnlyWhileSeen("the pulse")
    }

    @Test fun aVideo() {
        var looks = 0
        var pictures = 0
        player = song(at = 0)
        VideoStream(VideoSource.Link(TestMedia.mp4.absolutePath), hardware = false).use { stream ->
            scene = RestingScene(320, 240) {
                VideoSurface(stream, clock = { looks++; player.positionNow() % 3_000 }, running = !hidden, modifier = Modifier.size(320.dp, 240.dp), seen = !hidden, onFrame = { pictures++ })
            }
            // Real time for the decoder to open the file and show a first picture.
            for (i in 0 until 1_000) { if (pictures > 0) break; scene.run(16, realMs = 10) }
            assertTrue("a picture is up", pictures > 0)
            // 1.9.1: drawn for each new picture, and not with every frame of the screen (50 here) beside them.
            pictures = 0; looks = 0
            val drawn = scene.framesIn(800, realMs = 4)
            assertTrue("its clock is looked at ($looks)", looks >= 5)
            assertTrue("$drawn frames for $pictures pictures", drawn <= pictures + 3)
            hidden = true
            scene.run(200, realMs = 4)
            looks = 0
            assertEquals(0, scene.framesIn(5_000))
            assertEquals("its clock isn't looked at either", 0, looks)
            hidden = false
            scene.run(100, realMs = 4)
            pictures = 0
            for (i in 0 until 1_000) { if (pictures > 0) break; scene.run(16, realMs = 10) }
            assertTrue("and the video goes on", pictures > 0)
        }
    }

    // ------------------------------------------------------------ Seen, with nothing playing

    @Test fun theMainScreensDrawNothingByThemselves() {
        for (route in listOf(Route.Home, Route.Library, Route.Search(""), Route.Settings())) {
            player = song(playing = false)
            shell(route = route)
            assertEquals("$route: frames in a minute with nothing playing", 0, scene.framesIn(60_000, step = 50, each = { player.setVolume(player.state.value.volume) }))
            scene.close()
        }
        scene = RestingScene { }
    }

    @Test fun thePausedPlayerDrawsNothingByItself() {
        player = song(playing = false)
        for (layout in listOf(PlayerLayout.STANDARD, PlayerLayout.VINYL, PlayerLayout.CASSETTE)) {
            fullPlayer(quiet.copy(visualizer = VisualizerStyle.BARS, scrubberStyle = ScrubberStyle.RIBBONS, player = quiet.player.copy(layout = layout)))
            assertEquals("${layout.name}: frames in a minute paused", 0, scene.framesIn(60_000, step = 50))
            scene.close()
        }
        scene = RestingScene { }
    }
}
