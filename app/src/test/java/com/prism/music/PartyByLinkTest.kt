package com.prism.music

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.ThemeMode
import com.prism.music.playback.QueueKind
import com.prism.music.playback.QueueSource
import com.prism.music.playback.together.PartyLink
import com.prism.music.playback.together.PartyPlan
import com.prism.music.playback.together.PlanPace
import com.prism.music.playback.together.Together
import com.prism.music.playback.together.TogetherState
import com.prism.music.ui.LocalNavigator
import com.prism.music.ui.Navigator
import com.prism.music.ui.screens.AnswerParty
import com.prism.music.ui.screens.MakeParty
import com.prism.music.ui.screens.PartyLinkSheets
import com.prism.music.ui.screens.TogetherScreen
import com.prism.music.ui.theme.LocalContainer
import com.prism.music.ui.theme.PrismTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * A party by link on the phone (1.9.1, #423): the real [Together] with the real player (which has nothing to play here: what
 * is checked is what it is told to) and queue, by a clock the test sets; its sheets and page, drawn into build/party-link/.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
class PartyByLinkTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val c get() = app.container
    private lateinit var player: ExoPlayer
    private val together get() = c.together

    private fun song(ch: Char, title: String) = Song(ch.toString().repeat(10) + "A", title, listOf(ArtistRef("Made-up Artist")), durationSec = 200)
    private val songs = listOf(song('a', "First made-up song"), song('b', "Second made-up song"), song('c', "Third made-up song"))
    private val own = listOf(song('x', "My own song"), song('y', "My other song"), song('z', "My last song"))
    @Volatile private var now = 1_800_000_000_000L

    private fun using(t: Together) { t.clockForTest = { now }; t.detailsForTest = { ids -> songs.filter { it.id in ids } } }

    @Before fun setUp() {
        player = ExoPlayer.Builder(app).build()
        c.player.testPlayer = player
        using(together)
    }

    @After fun tearDown() {
        together.leave()
        together.making.value = null; together.opened.value = null
        repeat(20) { idle(); Thread.sleep(5) }
        together.clockForTest = null; together.detailsForTest = null
        File(app.noBackupFilesDir, "party-link.txt").delete()
        c.player.testPlayer = null
        player.release()
        c.player.partySpeed = null
        c.queue.followingHost = false
        c.queue.partySource = null
        File(app.filesDir, "queue.json").delete()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(10))
    private fun soon(what: String, ok: () -> Boolean) {
        val until = System.nanoTime() + 60_000_000_000L
        while (!ok()) { check(System.nanoTime() < until) { "timed out waiting for $what: ${together.state.value}" }; idle(); Thread.sleep(2) }
    }

    private fun party(startsIn: Long): PartyPlan = PartyLink.pick(songs).plan(now + startsIn)
    private fun at(t: Together = together) = t.state.value as TogetherState.ByLink
    private fun playing() = player.currentMediaItem?.mediaId
    private fun line() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
    private fun ownQueue() {
        c.player.playQueue(own, 1, QueueSource(QueueKind.LIBRARY, "My songs"))
        c.player.refreshForTest()
        player.seekTo(42_000)
        player.repeatMode = Player.REPEAT_MODE_ALL
        player.playWhenReady = true
        idle()
        assertEquals(own[1].id, playing())
    }
    /** At [plan], its song loaded where the clock says. */
    private fun joined(plan: PartyPlan, first: Song) {
        together.joinByLink(plan)
        soon("the party's song") { playing() == first.id && at().along }
    }

    // ------------------------------------------------------------ joining and leaving

    @Test fun whoComesLateHearsTheClocksSongAndLeavingBringsTheirQueueBack() {
        ownQueue()
        joined(party(-250_000), songs[1])
        assertEquals(1, at().index)
        assertEquals("what plays after it too", listOf(songs[1].id, songs[2].id), line())
        assertTrue("50 seconds in: ${player.currentPosition}", player.currentPosition in 50_000..53_000)
        assertTrue(player.playWhenReady)
        assertEquals("its name is known", "Second made-up song", player.currentMediaItem!!.mediaMetadata.title.toString())
        assertEquals("1x, as a session plays", 1f, c.player.partySpeed)
        assertTrue(c.queue.followingHost && together.playsAlong)
        assertEquals(tr(R.string.party_link_title), c.queue.source.value.title)

        together.leave()
        soon("their own queue") { playing() == own[1].id }
        assertEquals(own.map { it.id }, line())
        assertTrue("where it was: ${player.currentPosition}", player.currentPosition in 42_000..43_000)
        assertFalse("paused: nobody asked for it to play", player.playWhenReady)
        assertEquals(Player.REPEAT_MODE_ALL, player.repeatMode)
        assertEquals("My songs", c.queue.source.value.title)
        assertNull("their own speed again", c.player.partySpeed)
        assertFalse(c.queue.followingHost)
    }

    @Test fun beforeTheStartTheirMusicPlaysOnAndThePartyStartsByItself() {
        ownQueue()
        together.joinByLink(party(600_000))
        soon("the wait") { at().songs.isNotEmpty() }
        assertEquals(PlanPace.WAITING, at().pace)
        repeat(30) { idle(); Thread.sleep(5) }
        assertEquals("their own music goes on", own[1].id, playing())
        assertTrue(player.playWhenReady && c.player.partySpeed == null && !c.queue.followingHost)
        now += 600_000
        together.lookAtParty()
        soon("the start") { playing() == songs[0].id }
        assertTrue("from the song's start: ${player.currentPosition}", player.currentPosition < 1_000)
    }

    @Test fun neverTwoSessionsAtOnce() {
        together.openServer = { java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress()) }
        ownQueue()
        together.host()
        soon("the session") { together.state.value is TogetherState.Hosting }
        val port = (together.state.value as TogetherState.Hosting).port
        joined(party(-10_000), songs[0])
        soon("the session is over") { runCatching { java.net.Socket(java.net.InetAddress.getLoopbackAddress(), port).close() }.isFailure }
        together.host()
        repeat(20) { idle(); Thread.sleep(5) }
        assertTrue("no session while at a party", together.state.value is TogetherState.ByLink)
        // Another link takes this one's place; the queue that comes back at the end is still the listener's.
        val other = PartyLink.pick(songs.reversed()).plan(now - 10_000)
        joined(other, songs[2])
        assertEquals(other, at().plan)
        together.leave()
        soon("their own queue") { playing() == own[1].id }
    }

    /** Two parties one after the other while the player is still coming up: the saved queue stays the listener's. */
    @Test fun aSecondPartyBeforeThePlayerIsUpKeepsTheirQueue() {
        ownQueue()
        joined(party(-10_000), songs[0])
        together.leave()
        soon("their own queue, saved") { playing() == own[1].id }
        shadowOf(app).declareComponentUnbindable(android.content.ComponentName(app, com.prism.music.playback.PlaybackServices.target(app)))
        c.player.testPlayer = null
        together.joinByLink(party(-10_000))
        soon("the first party's songs, asked for") { c.queue.partyHolds }
        val other = PartyLink.pick(songs.reversed()).plan(now - 10_000)
        together.joinByLink(other)
        repeat(60) { idle(); Thread.sleep(5) }
        c.player.attachForTest(player)
        soon("the second party") { playing() == songs[2].id && at().along }
        assertTrue("the saved queue is not to be written over", c.queue.partyHolds)
        together.leave()
        soon("their own queue") { playing() == own[1].id }
        assertEquals(own.map { it.id }, line())
    }

    @Test fun musicPutOnSinceIsLeftAlone() {
        ownQueue()
        joined(party(-10_000), songs[0])
        val others = listOf(song('q', "Something else"))
        c.player.playQueue(others, 0, QueueSource(QueueKind.LIBRARY, "Others"))
        together.leave()
        repeat(60) { idle(); Thread.sleep(5) }
        assertEquals(others.map { it.id }, line())
        assertTrue("and plays on", player.playWhenReady)
    }

    @Test fun itEndsByItself() {
        ownQueue()
        joined(party(-590_000), songs[2])
        now += 60_000
        together.lookAtParty()
        soon("the end") { together.state.value == TogetherState.Idle }
        soon("their queue") { playing() == own[1].id && !player.playWhenReady }
        assertFalse("nothing kept", File(app.noBackupFilesDir, "party-link.txt").exists())
    }

    @Test fun prismClosedAtAPartyComesBackToItWithoutPlaying() {
        ownQueue()
        joined(party(-10_000), songs[0])
        // Killed: nothing of it was told. Whatever brings Prism back (its window, a car, a headset) has the listener's queue.
        val saved = com.prism.music.playback.savedResumption(app)!!
        assertEquals(own.map { it.id } to 1, saved.songs.map { it.id } to saved.index)
        assertTrue("${saved.positionMs}", saved.positionMs in 42_000..43_000)
        together.showForTest(TogetherState.Idle)
        c.queue.partySource = null
        player.clearMediaItems()
        c.player.resumeSaved(saved)
        player.pause()
        val again = Together(app, c).also(::using)
        again.resumeParty()
        soon("the party") { again.state.value is TogetherState.ByLink }
        repeat(60) { idle(); Thread.sleep(5) }
        assertEquals(PlanPace.LEFT, at(again).pace)
        assertFalse("nothing plays before a tap", player.playWhenReady)
        again.catchUp()
        soon("along") { player.playWhenReady && at(again).along }
        again.leave()
        soon("their own queue, from before") { playing() == own[1].id }
        assertEquals(own.map { it.id }, line())
    }

    /** After Prism was closed at a party, one of its songs that the listener puts on is their music. */
    @Test fun aSongOfThePartyPutOnAfterARestartIsTheirs() {
        ownQueue()
        joined(party(-10_000), songs[0])
        c.queue.partySource = null
        val again = Together(app, c).also(::using)
        again.resumeParty()
        soon("the party") { again.state.value is TogetherState.ByLink }
        c.player.playQueue(listOf(songs[1]), 0, QueueSource(QueueKind.SINGLE, "Second made-up song"))
        c.player.refreshForTest()
        again.leave()
        repeat(60) { idle(); Thread.sleep(5) }
        assertEquals(listOf(songs[1].id), line())
        assertTrue("and plays on", player.playWhenReady)
    }

    /** A car, a spoken request or the notification's "Start radio" line songs up without the app's own calls. */
    @Test fun musicPutOnFromACarIsTheirs() {
        ownQueue()
        joined(party(-10_000), songs[0])
        val theirs = listOf(songs[0], song('q', "From the car"))
        c.queue.source.value = QueueSource(QueueKind.PLAYLIST, "The car's list")
        player.setMediaItems(com.prism.music.playback.queueItems(theirs, emptySet()))
        together.lookAtParty()
        soon("left") { at().pace == PlanPace.LEFT }
        assertFalse(c.queue.followingHost)
        together.leave()
        repeat(60) { idle(); Thread.sleep(5) }
        assertEquals(theirs.map { it.id }, line())
        assertTrue("and plays on", player.playWhenReady)
    }

    @Test fun whoHadNothingOnHasNothingOnAgain() {
        player.repeatMode = Player.REPEAT_MODE_ALL
        player.shuffleModeEnabled = true
        joined(party(-10_000), songs[0])
        assertEquals(Player.REPEAT_MODE_OFF, player.repeatMode)
        together.leave()
        soon("nothing") { line().isEmpty() }
        assertEquals(Player.REPEAT_MODE_ALL, player.repeatMode)
        assertTrue(player.shuffleModeEnabled)
    }

    /** The device's clock was fast and is put right after the start: silence until the real start. */
    @Test fun aClockPutRightToBeforeTheStartIsSilentUntilThen() {
        ownQueue()
        joined(party(-10_000), songs[0])
        now -= 600_000
        together.lookAtParty()
        soon("the wait") { at().pace == PlanPace.WAITING && !player.playWhenReady }
        now += 590_000
        together.lookAtParty()
        soon("the start") { player.playWhenReady && playing() == songs[0].id && at().along }
        together.leave()
        soon("their own queue") { playing() == own[1].id }
    }

    /** Whoever makes the link has just the party's songs lined up: that queue is their own all the same. */
    @Test fun whoMadeItFromTheirQueueKeepsThatToo() {
        fun mine() {
            c.player.playQueue(songs, 1, QueueSource(QueueKind.LIBRARY, "My songs"))
            c.player.refreshForTest()
            player.seekTo(42_000)
            player.repeatMode = Player.REPEAT_MODE_ALL
            player.playWhenReady = true
            idle()
        }
        mine()
        together.joinByLink(party(600_000))
        soon("the wait") { (together.state.value as? TogetherState.ByLink)?.pace == PlanPace.WAITING }
        together.leave()
        repeat(60) { idle(); Thread.sleep(5) }
        assertTrue("left before the start, their music plays on", player.playWhenReady)

        mine()
        joined(party(-410_000), songs[2])
        assertEquals(listOf(songs[2].id), line())
        together.leave()
        soon("their queue, whole") { line() == songs.map { it.id } }
        assertEquals(songs[1].id, playing())
        assertTrue("where it was: ${player.currentPosition}", player.currentPosition in 42_000..43_000)
        assertEquals(Player.REPEAT_MODE_ALL, player.repeatMode)
    }

    @Test fun prismClosedBeforeTheStartWaitsOn() {
        together.joinByLink(party(600_000))
        soon("kept") { File(app.noBackupFilesDir, "party-link.txt").exists() }
        val again = Together(app, c).also(::using)
        again.resumeParty()
        soon("the wait") { (again.state.value as? TogetherState.ByLink)?.pace == PlanPace.WAITING }
        again.leave()
    }

    // ------------------------------------------------------------ links

    /** A link opened in Prism or shared to it, in any message; one cut short is said to be a party's. Nothing plays. */
    @Test fun aPartyLinkIsShownFirst() {
        ownQueue()
        val plan = party(-10_000)
        val link = PartyLink.of(plan)!!
        val main = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get()
        val linkIn = MainActivity::class.java.getDeclaredMethod("linkIn", Intent::class.java).apply { isAccessible = true }
        fun opened(i: Intent): Any? { together.opened.value = null; return linkIn.invoke(main, i) }
        for (i in listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse(link)),
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Tonight! $link see you"),
        )) {
            assertEquals(Uri.parse("prism://party"), opened(i))
            assertEquals(plan, together.opened.value!!.plan)
        }
        assertEquals(Uri.parse("prism://party"), opened(Intent(Intent.ACTION_VIEW, Uri.parse(link.dropLast(5)))))
        assertNotNull(together.opened.value); assertNull(together.opened.value!!.plan)
        // (The same song without a party is that song, as ever.)
        assertEquals(link.substringBefore('#'), opened(Intent(Intent.ACTION_VIEW, Uri.parse(link.substringBefore('#')))).toString())
        assertNull(together.opened.value)
        repeat(20) { idle(); Thread.sleep(5) }
        assertEquals(TogetherState.Idle, together.state.value)
        assertEquals(own.map { it.id }, line())
    }

    // ------------------------------------------------------------ screens

    private fun shown(text: String) = compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun wait(what: String, ok: () -> Boolean) { runCatching { compose.waitUntil(20_000) { idle(); ok() } }.getOrElse { throw AssertionError("never: $what (${together.state.value})", it) } }
    private fun tap(text: String) = compose.onAllNodes(hasText(text) and hasClickAction()).let { it[it.fetchSemanticsNodes().lastIndex] }.performClick()

    @Composable private fun Screen(font: Float, rtl: Boolean, content: @Composable () -> Unit = { TogetherScreen(0.dp); PartyLinkSheets {} }) {
        val nav = Navigator(androidx.navigation.compose.rememberNavController(), openPlayer = {})
        PrismTheme(c.settings.current.copy(themeMode = mode), artworkColor = null) {
            CompositionLocalProvider(
                LocalContainer provides c, LocalNavigator provides nav, LocalDensity provides Density(LocalDensity.current.density, font),
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
            }
        }
    }
    private var mode = ThemeMode.DARK

    @Test fun aLinkIsMadeOfWhatPlaysNext() {
        c.player.playQueue(own + song('s', "A made-up station").copy(isLive = true), 1, QueueSource(QueueKind.LIBRARY, "My songs"))
        c.player.refreshForTest()
        compose.setContent { Screen(1f, false) }
        compose.onNode(hasText(tr(R.string.party_link_title)) and hasClickAction()).performScrollTo().performClick()
        wait("the sheet") { shown(tr(R.string.party_link_starts)) }
        assertTrue(shown("My other song") && shown(tr(R.string.party_link_left_out, 1)))
        tap(tr(R.string.party_link_in_minutes, 15))
        tap(tr(R.string.party_link_send))
        wait("it is sent") { shadowOf(app).peekNextStartedActivity() != null && together.opened.value != null }
        val sent = shadowOf(app).nextStartedActivity.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        val plan = PartyLink.findIn(sent.getStringExtra(Intent.EXTRA_TEXT), now)!!.plan!!
        assertEquals("what plays now first, the station left out", listOf(own[1].id, own[2].id), plan.songs.map { it.id })
        assertEquals(now + 15 * 60_000, plan.startMs)
        wait("whoever made it is asked too") { shown(tr(R.string.party_link_starts_in, "15:00")) }
        assertEquals("nothing before Join", TogetherState.Idle, together.state.value)
        tap(tr(R.string.join_2))
        wait("the party") { together.state.value is TogetherState.ByLink }
        wait("its countdown") { shown("15:00") && shown(tr(R.string.party_link_waits)) }
        compose.onNode(hasText(tr(R.string.leave)) and hasClickAction()).performScrollTo().performClick()
        wait("left") { together.state.value == TogetherState.Idle }
    }

    @Test fun aBrokenLinkAnOldOneAndOneFromASession() {
        compose.setContent { Screen(1f, false) }
        val link = PartyLink.of(party(-9_000_000))!!
        together.opened.value = PartyLink.findIn(link.dropLast(6), now)
        wait("what's wrong") { shown(tr(R.string.party_link_bad)) }
        together.opened.value = PartyLink.findIn(link, now)
        wait("over") { shown(tr(R.string.party_link_over)) }
        tap(tr(R.string.party_link_play_songs))
        wait("its songs") { playing() == songs[0].id && line().size == 3 }
        together.showForTest(TogetherState.Hosting("1234", "192.168.1.2", 47312, emptyList(), false))
        together.opened.value = PartyLink.Found(party(-10_000))
        wait("the session is left") { shown(tr(R.string.party_link_switch)) && shown(tr(R.string.party_link_leave_and_join)) }
        together.showForTest(TogetherState.Idle)
    }

    private fun picture(name: String) {
        compose.waitForIdle()
        val roots = compose.onAllNodes(isRoot())
        val b = roots[roots.fetchSemanticsNodes().lastIndex].captureToImage().asAndroidBitmap()
        File("../build/party-link").apply { mkdirs() }.resolve("phone-$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun pictures(look: String, m: ThemeMode = ThemeMode.DARK, font: Float = 1f, rtl: Boolean = false) {
        mode = m
        ownQueue()
        c.player.refreshForTest()
        compose.setContent { Screen(font, rtl) }
        compose.onNode(hasText(tr(R.string.party_link_title)) and hasClickAction()).performScrollTo()
        picture("page-$look")
        together.making.value = songs + song('s', "A made-up station").copy(isLive = true)
        wait("the sheet") { shown(tr(R.string.party_link_starts)) }
        // TalkBack: the ⓘ says what it is about, and every button has words.
        assertTrue(compose.onAllNodes(hasContentDescription(tr(R.string.party_link_title), substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        compose.onNode(hasText(tr(R.string.party_link_send)) and hasClickAction()).performScrollTo()
        together.making.value = null
        val plan = party(15 * 60_000)
        together.opened.value = PartyLink.Found(plan)
        wait("the question") { shown(tr(R.string.party_link_queue_back)) }
        compose.onNode(hasText(tr(R.string.join_2)) and hasClickAction()).performScrollTo()
        together.opened.value = null
        together.joinByLink(plan)
        wait("the countdown") { shown(tr(R.string.party_link_waits)) && at().songs.isNotEmpty() }
        picture("waiting-$look")
        now += 15 * 60_000 + 250_000
        together.lookAtParty()
        wait("the song") { playing() == songs[1].id && at().along }
        // (Past the first moments after a load, when nothing here is taken for the listener's.)
        val until = System.nanoTime() + 1_700_000_000L
        wait("a while") { System.nanoTime() > until }
        player.pause()
        wait("left") { at().pace == PlanPace.LEFT }
        wait("Catch up") { shown(tr(R.string.party_link_catch_up)) }
        assertTrue(shown(tr(R.string.party_link_song_of, 2, 3)))
        picture("left-$look")
        assertNull("their own settings meanwhile", c.player.partySpeed)
        tap(tr(R.string.party_link_catch_up))
        wait("along again") { player.playWhenReady && at().along }
        picture("along-$look")
    }

    /** A sheet is a window of its own, which can't be drawn here: what is in it is, on the sheet's color. */
    private fun sheets(look: String, m: ThemeMode = ThemeMode.DARK, font: Float = 1f, rtl: Boolean = false) {
        mode = m
        val which = androidx.compose.runtime.mutableStateOf("make")
        val mixed = songs + song('s', "A made-up station").copy(isLive = true)
        val plan = party(15 * 60_000)
        val close: (() -> Unit) -> Unit = { it() }
        compose.setContent {
            Screen(font, rtl) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLow)) {
                    com.prism.music.ui.screens.PartySheet {
                        when (which.value) {
                            "make" -> MakeParty(mixed, close)
                            "answer" -> AnswerParty(plan, close) {}
                            else -> AnswerParty(null, close) {}
                        }
                    }
                }
            }
        }
        for (w in listOf("make", "answer", "bad")) { which.value = w; picture("$w-$look") }
    }

    @Test fun sheetsDark() = sheets("dark")
    @Test fun sheetsLight() = sheets("light", ThemeMode.LIGHT)
    @Test fun sheetsLargest() = sheets("largest", font = 2f)
    @Test @Config(sdk = [34], qualifiers = "ar-w400dp-h860dp-xhdpi") fun sheetsArabic() = sheets("arabic", rtl = true)
    @Test fun drawnDark() = pictures("dark")
    @Test fun drawnLight() = pictures("light", ThemeMode.LIGHT)
    @Test fun drawnLargest() = pictures("largest", font = 2f)
    @Test @Config(sdk = [34], qualifiers = "ar-w400dp-h860dp-xhdpi") fun drawnArabic() = pictures("arabic", rtl = true)
}
