package com.prism.music.ui.player.live

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import com.prism.music.R
import com.prism.music.data.model.ArtistRef
import com.prism.music.data.model.Song
import com.prism.music.data.prefs.PlayerGesture
import com.prism.music.sync.live.LiveClock
import com.prism.music.sync.live.LiveKind
import com.prism.music.sync.live.LiveResult
import com.prism.music.sync.live.LiveSong
import com.prism.music.sync.live.LiveState
import com.prism.music.sync.live.LiveWhy
import com.prism.music.tr
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 1.9.1 (I379), "Playing on your other device" on the phone: the mini player and the full player of the other device's
 * song, what each button asks of it, Play here, and what happens as it comes and goes.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h860dp-xhdpi")
internal class LiveScreensTest : LiveHarness() {
    private val mine = Song("m1", "My own song", listOf(ArtistRef("Someone")), durationSec = 200)
    private fun press(id: Int, vararg args: Any) { compose.onNodeWithContentDescription(tr(id, *args)).performClick(); compose.waitForIdle() }
    private fun seen(text: String) = compose.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private val playingOn get() = tr(R.string.playing_on, pc.name)

    // ------------------------------------------------------------ The mini player

    @Test fun theMiniPlayerShowsTheOtherDevicesSongWithNoneHere() {
        show()
        assertFalse(there(LiveTags.MINI))
        elsewhere()
        assertTrue(there(LiveTags.MINI))
        assertTrue(seen("Northern Lights"))
        assertTrue("where it plays, in the artist's place", seen(playingOn))
        assertFalse(seen("Ava Lune"))
    }

    @Test fun itTakesThePlaceOfThisPhonesPausedSong() {
        here(mine)
        show()
        assertTrue(there("miniPlayer"))
        elsewhere()
        assertTrue(there(LiveTags.MINI))
        assertFalse("one mini player", there("miniPlayer"))
        gone()
        waitFor("this phone's own back") { there("miniPlayer") && !there(LiveTags.MINI) }
    }

    @Test fun itsButtonsActOnTheOtherDevice() {
        settings(change = { it.setMiniPrevButton(true); it.setMiniSkipButtons(true) }) { it.miniPrevButton && it.miniSkipButtons }
        show()
        elsewhere()
        press(R.string.play_pause)
        press(R.string.widget_next)
        press(R.string.widget_previous)
        elsewhere(now(playing = false))
        press(R.string.play_pause)
        assertEquals(listOf("pause", "next", "previous", "play"), remote.asked)
    }

    @Test fun itsSwipesActOnTheOtherDeviceAndUpOpensItsPlayer() {
        show()
        elsewhere()
        val mini = compose.onNodeWithTag(LiveTags.MINI)
        mini.performTouchInput { swipeLeft() }
        compose.waitForIdle()
        mini.performTouchInput { swipeRight() }
        compose.waitForIdle()
        // Down is "Stop the music" as Prism comes: this phone's only.
        mini.performTouchInput { swipeDown(startY = centerY, endY = centerY + 400f) }
        compose.waitForIdle()
        assertEquals(listOf("next", "previous"), remote.asked)
        assertFalse(screens.open)
        mini.performTouchInput { swipeUp(startY = centerY, endY = centerY - 300f) }
        compose.waitForIdle()
        assertTrue(there(LiveTags.PLAYER))
        assertFalse(mainOpen)
    }

    @Test fun onlyGesturesThatMeanSomethingThereDoAnything() {
        val does = PlayerGesture.entries.filter { liveDoes(it, now()) }.toSet()
        assertEquals(
            setOf(
                PlayerGesture.NEXT, PlayerGesture.PREVIOUS, PlayerGesture.PLAY_PAUSE, PlayerGesture.SEEK_BACK, PlayerGesture.SEEK_AHEAD, PlayerGesture.SEEK_SIDES,
                PlayerGesture.OPEN, PlayerGesture.QUEUE, PlayerGesture.LYRICS, PlayerGesture.LIKE,
            ),
            does,
        )
        assertFalse("a file can't be liked", liveDoes(PlayerGesture.LIKE, now(song = LiveSong(null, "File", ""))))
        assertFalse("a station has no place to go to", liveDoes(PlayerGesture.SEEK_SIDES, now(length = 0)))
    }

    @Test fun aGestureThatDoesNothingThereNeitherBuzzesNorMovesTheCover() {
        settings(change = {
            it.setGesture("cover_swipe_left", PlayerGesture.SLEEP); it.setGesture("cover_swipe_up", PlayerGesture.MENU)
            it.setGesture("cover_double_tap", PlayerGesture.SING); it.setGesture("cover_long_press", PlayerGesture.VIDEO); it.setGesture("cover_tap", PlayerGesture.IMMERSIVE)
        }) { s -> s.gestures.let { listOf(it.coverSwipeLeft, it.coverSwipeUp, it.coverDoubleTap, it.coverLongPress, it.coverTap).none { g -> liveDoes(g, now()) } } }
        show()
        elsewhere()
        openPlayer()
        val cover = compose.onNodeWithTag("liveCover", useUnmergedTree = true)
        val buzz = { org.robolectric.Shadows.shadowOf(view).lastHapticFeedbackPerformed() }
        val quiet = buzz()
        val place = cover.fetchSemanticsNode().boundsInRoot
        cover.performTouchInput { down(center); repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(-30f, 0f)) } }
        compose.waitForIdle()
        assertEquals("it stays put", place, cover.fetchSemanticsNode().boundsInRoot)
        cover.performTouchInput { up() }
        compose.waitForIdle()
        cover.performTouchInput { swipeUp(startY = centerY, endY = centerY - 300f) }
        compose.waitForIdle()
        cover.performTouchInput { longClick() }
        compose.waitForIdle()
        cover.performTouchInput { doubleClick() }
        compose.waitForIdle()
        cover.performTouchInput { click() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals(quiet, buzz())
        assertTrue(remote.asked.isEmpty())
        // The other way is set to the song before, as Prism comes.
        cover.performTouchInput { swipeRight() }
        compose.waitForIdle()
        assertEquals(listOf("previous"), remote.asked)
        assertTrue("that one buzzes", buzz() != quiet)
    }

    @Test fun aTapOpensTheOtherDevicesPlayerAndNotThisPhones() {
        here(mine)
        show()
        elsewhere()
        compose.onNodeWithTag(LiveTags.MINI).performClick()
        compose.waitForIdle()
        assertTrue(there(LiveTags.PLAYER))
        assertFalse(mainOpen)
    }

    @Test fun thisPhonesOwnMiniPlayerIsAsItWas() {
        here(mine)
        show()
        val tree = { compose.onNodeWithTag("miniPlayer").fetchSemanticsNode().let { it.size to it.children.size } }
        val before = tree()
        assertTrue(seen("My own song") && seen("Someone"))
        // The other device plays too: one line over it, and nothing else of it changes.
        also()
        assertEquals(before, tree())
        assertTrue(seen("My own song") && seen("Someone"))
        compose.onNodeWithTag("miniPlayer").performClick()
        compose.waitForIdle()
        assertTrue("it opens this phone's player", mainOpen)
        assertTrue(remote.asked.isEmpty())
    }

    // ------------------------------------------------------------ Both play

    @Test fun whileBothPlayOneLineOpensTheOthersPlayer() {
        here(mine)
        show()
        also()
        assertTrue(there("miniPlayer") && !there(LiveTags.MINI))
        compose.onNodeWithText(tr(R.string.live_playing_too, pc.name)).performClick()
        compose.waitForIdle()
        assertTrue(there(LiveTags.PLAYER))
        // Opened from the line, it stays while this phone goes on playing.
        playsHere.value = true
        compose.waitForIdle()
        assertTrue(there(LiveTags.PLAYER))
    }

    @Test fun itsLineIsTallEnoughToTouchAndLooksAsItDid() {
        here(mine)
        show()
        also()
        val touch = compose.onNode(hasText(tr(R.string.live_playing_too, pc.name)) and androidx.compose.ui.test.hasClickAction()).fetchSemanticsNode().size.height / 2f
        assertTrue("$touch dp", touch >= 48f)
        assertEquals(34f, compose.onNodeWithTag(LiveTags.ALSO, useUnmergedTree = true).fetchSemanticsNode().size.height / 2f, 1f)
    }

    @Test fun betweenTwoSongsThereItsLineStays() {
        here(mine)
        playsHere.value = true
        show()
        also()
        gone()
        compose.mainClock.advanceTimeBy(LiveScreens.GAP_MS / 2)
        compose.waitForIdle()
        assertTrue("no blink", screens.also && there(LiveTags.ALSO))
        also(now(song = LiveSong("s2", "Second song", "Ava Lune")))
        compose.mainClock.advanceTimeBy(LiveScreens.GAP_MS * 2)
        compose.waitForIdle()
        assertTrue(there(LiveTags.ALSO))
        gone()
        waitFor("gone for good") { !there(LiveTags.ALSO) }
    }

    // ------------------------------------------------------------ The player

    @Test fun thePlayerSaysWhereItPlays() {
        show()
        elsewhere()
        openPlayer()
        compose.onNodeWithText(playingOn).assertIsDisplayed()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, playingOn)).assertExists()
        assertTrue(seen("Northern Lights") && seen("Ava Lune"))
        compose.onNodeWithTag(LiveTags.PLAY_HERE).assertIsDisplayed().assertIsEnabled()
        // What belongs to this phone's own playing isn't here.
        for (id in listOf(R.string.song_options, R.string.sleep_timer, R.string.play_on, R.string.shuffle, R.string.download, R.string.sing))
            assertTrue(tr(id), compose.onAllNodes(hasContentDescription(tr(id))).fetchSemanticsNodes().isEmpty())
    }

    @Test fun itsControlsActOnTheOtherDevice() {
        show()
        elsewhere()
        openPlayer()
        press(R.string.widget_pause)
        press(R.string.widget_next)
        press(R.string.widget_previous)
        assertEquals(listOf("pause", "next", "previous"), remote.asked)
        remote.asked.clear()
        // The middle of the bar, of 244 s.
        compose.onNodeWithTag("progressBar").performTouchInput { down(centerLeft); moveTo(center); up() }
        compose.waitForIdle()
        val ms = remote.asked.last().removePrefix("seek ").toLong()
        assertTrue("$ms", ms in 110_000..134_000)
        remote.asked.clear()
        compose.onNodeWithTag("volumeBar").performTouchInput { down(centerLeft); moveTo(center); up() }
        compose.waitForIdle()
        val level = remote.asked.last().removePrefix("volume ").toInt()
        assertTrue("$level", level in 40..60)
    }

    @Test fun theVolumeBarIsGoneWhenTheDeviceDoesntSay() {
        show()
        elsewhere(now(volume = null))
        openPlayer()
        assertFalse(there("volumeBar"))
    }

    @Test fun theQueueIsTheOtherDevicesAndATapPlaysThere() {
        show()
        elsewhere()
        openPlayer()
        press(R.string.up_next)
        waitFor("the queue") { there(LiveTags.QUEUE) }
        assertTrue(seen(tr(R.string.live_up_next, pc.name)))
        // To look at: nothing to take out, drag or open a menu with.
        assertTrue(compose.onAllNodes(hasContentDescription(tr(R.string.remove))).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodes(hasContentDescription(tr(R.string.drag_to_reorder))).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Slow Light").performClick()
        compose.waitForIdle()
        assertEquals(listOf("coming 1 Slow Light"), remote.asked)
    }

    @Test fun anEmptyQueueSaysSoAndNextIsOff() {
        show()
        elsewhere(now(coming = emptyList()))
        openPlayer()
        press(R.string.widget_next)
        assertTrue(remote.asked.isEmpty())
        press(R.string.up_next)
        waitFor("the queue") { there(LiveTags.QUEUE) }
        assertTrue(seen(tr(R.string.live_nothing_next)))
    }

    @Test fun aTappedLyricLineSeeksThere() {
        c.userLyrics.put("s1", "[00:10.00]First line\n[00:20.00]Second line\n[01:00.00]Third line\n[02:00.00]Fourth line")
        show()
        elsewhere()
        openPlayer()
        compose.onAllNodes(hasContentDescription(tr(R.string.lyrics)))[0].performClick()
        waitFor("the lyrics") { seen("Fourth line") }
        compose.waitForIdle()
        compose.onNode(hasText("Fourth line")).performClick()
        compose.waitForIdle()
        assertEquals(listOf("seek 120000"), remote.asked)
        c.userLyrics.put("s1", "")
    }

    @Test fun lyricsGoByBothTimingsOfThisPhoneAndByAChangeOfThem() {
        c.userLyrics.put("s1", "[00:10.00]First line\n[00:20.00]Second line\n[01:00.00]Third line\n[02:00.00]Fourth line")
        c.lyricOffsets.edit().putLong("s1", 300).commit()
        settings(change = { it.setLyricsOffsetMs(200) }) { it.behavior.lyricsOffsetMs == 200 }
        show()
        elsewhere()
        openPlayer()
        compose.onAllNodes(hasContentDescription(tr(R.string.lyrics)))[0].performClick()
        waitFor("the lyrics") { seen("Fourth line") }
        compose.waitForIdle()
        compose.onNode(hasText("Fourth line")).performClick()
        compose.waitForIdle()
        assertEquals("the song's own and the one for every song", listOf("seek 119500"), remote.asked)
        remote.asked.clear()
        c.lyricOffsets.edit().putLong("s1", 1_000).commit()
        settings(change = { it.setLyricsOffsetMs(-100) }) { it.behavior.lyricsOffsetMs == -100 }
        compose.waitForIdle()
        compose.onNode(hasText("Fourth line")).performClick()
        compose.waitForIdle()
        assertEquals("changed while it's up", listOf("seek 119100"), remote.asked)
        c.userLyrics.put("s1", "")
    }

    @Config(qualifiers = "w800dp-h900dp-xhdpi") @Test fun halfOpenTheLineOfLyricsIsNoButton() {
        c.userLyrics.put("s1", "[00:10.00]First line\n[02:00.00]Second line")
        show(com.prism.music.ui.theme.WindowLayout(800, 900, false, tabletop = true, hinge = androidx.compose.ui.geometry.Rect(0f, 880f, 1600f, 920f)))
        elsewhere()
        openPlayer()
        waitFor("the line") { there("currentLyricRow") && seen("First line") }
        compose.onNodeWithTag("currentLyricRow", useUnmergedTree = true).assertHasNoClickAction()
        c.userLyrics.put("s1", "")
    }

    /** Of the whole screen, or of the part of it [tag] has. */
    private fun picture(tag: String? = null): android.graphics.Bitmap {
        val all = compose.onNodeWithTag("root").captureToImage().asAndroidBitmap()
        val b = compose.onNodeWithTag(tag ?: return all, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        return android.graphics.Bitmap.createBitmap(all, b.left.toInt(), b.top.toInt(), b.width.toInt(), b.height.toInt())
    }
    private fun settle() = repeat(12) { Thread.sleep(80); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); compose.mainClock.advanceTimeBy(200); if (compose.mainClock.autoAdvance) compose.waitForIdle() }

    @Test fun edgeToEdgeTheLastPictureStaysCleanWhileTheNextOneLoads() {
        // It takes the question and never answers: a cover still on its way.
        java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress()).use { slow ->
            show { it.copy(fullBleedArtwork = true) }
            elsewhere()
            openPlayer()
            settle()
            val before = picture()
            elsewhere(now(song = LiveSong("s2", "Second song", "Ava Lune", "http://127.0.0.1:${slow.localPort}/cover.png")))
            settle()
            val at = compose.onNodeWithTag("liveCover", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center
            val after = picture()
            for (dx in -30..30 step 3) for (dy in -30..30 step 3) {
                val x = at.x.toInt() + dx; val y = at.y.toInt() + dy
                val a = before.getPixel(x, y); val b = after.getPixel(x, y)
                for (shift in listOf(0, 8, 16)) assertTrue("$x,$y: ${Integer.toHexString(a)} became ${Integer.toHexString(b)}", kotlin.math.abs((a shr shift and 255) - (b shr shift and 255)) <= 4)
            }
        }
    }

    @Test fun ribbonsHoldStillWhileItLoadsThere() {
        compose.mainClock.autoAdvance = false
        show { it.copy(scrubberStyle = com.prism.music.data.prefs.ScrubberStyle.RIBBONS, reduceMotion = false) }
        remote.state.value = LiveState.Elsewhere(now(buffering = true))
        settle()
        screens.open = true
        settle()
        val before = picture("progressBar")
        settle()
        assertTrue("the strands moved", before.sameAs(picture("progressBar")))
    }

    @Test fun aFileHasNoHeartAndItsOwnCover() {
        show()
        elsewhere(now(song = LiveSong(null, "Garage demo", "", kind = LiveKind.FILE)))
        openPlayer()
        assertTrue(seen("Garage demo"))
        assertTrue("the made cover's initial", seen("G"))
        assertFalse("it isn't on this phone", seen(tr(R.string.on_this_phone)))
        assertTrue(compose.onAllNodes(hasContentDescription(tr(R.string.widget_like))).fetchSemanticsNodes().isEmpty())
    }

    @Test fun aStationHasNoTimes() {
        show()
        elsewhere(now(song = LiveSong("st", "Night radio", "FM", kind = LiveKind.STATION), length = 0, coming = emptyList()))
        openPlayer()
        assertTrue(seen("LIVE"))
        assertFalse(there("progressBar"))
        assertFalse(seen("1:01"))
    }

    @Test fun aPausedSongCanBePlayedOn() {
        show()
        elsewhere(now(playing = false))
        openPlayer()
        press(R.string.widget_play)
        assertEquals(listOf("play"), remote.asked)
    }

    @Test fun pulledDownItCloses() {
        show()
        elsewhere()
        openPlayer()
        compose.onNodeWithTag(LiveTags.DEVICE, useUnmergedTree = true).performTouchInput { swipeDown(startY = centerY, endY = centerY + 900f, durationMillis = 300) }
        waitFor("closed") { !there(LiveTags.PLAYER) }
        assertTrue("its mini player is back", there(LiveTags.MINI))
        openPlayer()
        assertTrue("and it opens again", there(LiveTags.PLAYER))
    }

    @Test fun backGoesFromTheQueueToTheCoverThenCloses() {
        show()
        elsewhere()
        openPlayer()
        press(R.string.up_next)
        waitFor("the queue") { there(LiveTags.QUEUE) }
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("the cover") { !there(LiveTags.QUEUE) }
        assertTrue(screens.open)
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        waitFor("closed") { !there(LiveTags.PLAYER) }
    }

    // ------------------------------------------------------------ Play here

    @Test fun playHereWorksOnceThenHandsOverToThisPhonesPlayer() {
        val answer = CompletableDeferred<LiveResult>().also { remote.moving = it }
        show()
        elsewhere()
        openPlayer()
        compose.onNodeWithTag(LiveTags.PLAY_HERE).performClick()
        waitFor("working") { screens.moving }
        compose.mainClock.autoAdvance = false // its spinner turns for as long as it works
        compose.onNodeWithTag(LiveTags.PLAY_HERE).assertIsNotEnabled()
        assertTrue(seen(tr(R.string.live_moving)))
        screens.playHere {}
        assertEquals("not twice", listOf("here"), remote.asked)
        // As the link does it: this phone plays, the other device is let go of, then the answer.
        here(mine)
        playsHere.value = true
        remote.state.value = LiveState.None
        compose.mainClock.advanceTimeBy(100)
        assertTrue("still up until it's done", there(LiveTags.PLAYER))
        answer.complete(LiveResult.Done)
        compose.mainClock.autoAdvance = true
        waitFor("this phone's player") { mainOpen && !there(LiveTags.PLAYER) }
        assertTrue(said.isEmpty())
    }

    private fun playHereSays(r: LiveResult.Failed): String {
        said.clear()
        remote.answer = r
        compose.onNodeWithTag(LiveTags.PLAY_HERE).performClick()
        waitFor("a message") { said.isNotEmpty() }
        compose.waitForIdle()
        assertTrue("it stays open", there(LiveTags.PLAYER) && !mainOpen)
        compose.onNodeWithTag(LiveTags.PLAY_HERE).assertIsEnabled()
        return said.single()
    }

    @Test fun playHereSaysWhyItDidnt() {
        show()
        elsewhere()
        openPlayer()
        assertEquals("Its own words.", playHereSays(LiveResult.Failed(LiveWhy.DIDNT_START, "Its own words.")))
        assertEquals(tr(R.string.live_no_answer, pc.name), playHereSays(LiveResult.Failed(LiveWhy.NO_ANSWER)))
        assertEquals(tr(R.string.live_stays, pc.name), playHereSays(LiveResult.Failed(LiveWhy.STAYS)))
        assertEquals(tr(R.string.live_busy), playHereSays(LiveResult.Failed(LiveWhy.BUSY)))
        for (why in listOf(LiveWhy.OFF, LiveWhy.REFUSED, LiveWhy.GONE, LiveWhy.NOTHING_SHOWN, LiveWhy.DIDNT_START))
            assertEquals("$why", tr(R.string.live_not_now), playHereSays(LiveResult.Failed(why)))
    }

    @Test fun theOtherButtonsSayOneShortThingAndNothingForWhatsGone() {
        show()
        elsewhere()
        openPlayer()
        remote.answer = LiveResult.Failed(LiveWhy.GONE)
        press(R.string.widget_next)
        assertTrue(said.isEmpty())
        remote.answer = LiveResult.Failed(LiveWhy.NO_ANSWER)
        repeat(3) { press(R.string.widget_next) }
        assertEquals("pressed again and again, said once", listOf(tr(R.string.live_no_answer, pc.name)), said)
        assertNull(LiveWords.ofButton(LiveResult.Done, pc.name))
        assertNotNull(LiveWords.ofButton(LiveResult.Failed(LiveWhy.REFUSED), pc.name))
    }

    // ------------------------------------------------------------ Coming and going

    @Test fun aMomentBetweenTwoSongsTakesNothingAway() {
        show()
        elsewhere()
        openPlayer()
        gone()
        compose.mainClock.advanceTimeBy(LiveScreens.GAP_MS / 2)
        assertTrue(there(LiveTags.PLAYER))
        elsewhere(now(song = LiveSong("s2", "Second song", "Ava Lune")))
        compose.mainClock.advanceTimeBy(LiveScreens.GAP_MS * 3)
        compose.waitForIdle()
        assertTrue(there(LiveTags.PLAYER) && seen("Second song"))
    }

    @Test fun stoppingSoonAfterPrismCameUpItDoesntLinger() {
        show()
        elsewhere()
        gone()
        compose.mainClock.advanceTimeBy(LiveScreens.GAP_MS + 200)
        compose.waitForIdle()
        assertFalse(screens.mini)
    }

    /** Prism made anew (turned round) with its player up, and the link not there yet. */
    private fun madeAnew() {
        val again = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        show(put = { again.setContent(it) })
        elsewhere()
        openPlayer()
        remote.state.value = LiveState.None
        again.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertFalse(there(LiveTags.PLAYER))
    }

    @Test fun madeAnewItsPlayerIsBackOnceTheDeviceIsFound() {
        madeAnew()
        compose.mainClock.advanceTimeBy(1_000)
        elsewhere()
        assertTrue(there(LiveTags.PLAYER))
    }

    @Test fun madeAnewItDoesntComeUpLate() {
        madeAnew()
        compose.mainClock.advanceTimeBy(LiveScreens.BACK_MS + 500)
        elsewhere()
        assertFalse(there(LiveTags.PLAYER))
        assertTrue(there(LiveTags.MINI))
    }

    @Test fun madeAnewWhileThisPhonePlaysItStaysClosed() {
        playsHere.value = true
        madeAnew()
        also()
        assertFalse(there(LiveTags.PLAYER))
    }

    @Test fun theDeviceGoneWhilePlayHereWorksItWaitsForTheAnswer() {
        val answer = CompletableDeferred<LiveResult>().also { remote.moving = it }
        show()
        elsewhere()
        openPlayer()
        compose.onNodeWithTag(LiveTags.PLAY_HERE).performClick()
        waitFor("working") { screens.moving }
        compose.mainClock.autoAdvance = false
        remote.state.value = LiveState.None
        compose.mainClock.advanceTimeBy(LiveScreens.BACK_MS * 2)
        assertTrue(there(LiveTags.PLAYER))
        answer.complete(LiveResult.Failed(LiveWhy.NO_ANSWER))
        compose.mainClock.autoAdvance = true
        waitFor("closed") { !there(LiveTags.PLAYER) }
        assertEquals(listOf(tr(R.string.live_no_answer, pc.name)), said)
        assertFalse(mainOpen)
    }

    @Test fun switchedOffWhileItsPlayerIsUpItGoes() {
        show()
        elsewhere()
        openPlayer()
        switched = false
        waitFor("gone") { !there(LiveTags.PLAYER) && !there(LiveTags.MINI) }
        assertEquals("nobody listens any more", 0, remote.state.subscriptionCount.value)
        switched = true
        waitFor("its mini player again") { there(LiveTags.MINI) }
        assertFalse("not by itself", there(LiveTags.PLAYER))
    }

    @Test fun switchedOffWhilePlayHereWorksNothingOpensLater() {
        val answer = CompletableDeferred<LiveResult>().also { remote.moving = it }
        show()
        elsewhere()
        openPlayer()
        compose.onNodeWithTag(LiveTags.PLAY_HERE).performClick()
        waitFor("working") { screens.moving }
        compose.mainClock.autoAdvance = false
        switched = false
        settle()
        assertFalse(there(LiveTags.PLAYER))
        answer.complete(LiveResult.Done)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertFalse(there(LiveTags.PLAYER) || mainOpen)
        assertTrue(said.isEmpty())
    }

    @Test fun theOtherDeviceGoneItsPlayerClosesCalmly() {
        show()
        elsewhere()
        openPlayer()
        gone()
        waitFor("closed", 15_000) { !there(LiveTags.PLAYER) && !there(LiveTags.MINI) }
        assertFalse(mainOpen)
        assertTrue("nothing to say: it's gone", said.isEmpty())
    }

    @Test fun aSongStartedHereTakesTheMiniPlayerAtOnce() {
        show()
        elsewhere()
        here(mine)
        playsHere.value = true
        remote.state.value = LiveState.None
        compose.mainClock.advanceTimeBy(200)
        compose.waitForIdle()
        assertTrue(there("miniPlayer"))
        assertFalse(there(LiveTags.MINI))
    }

    // ------------------------------------------------------------ Off

    @Test fun switchedOffNothingIsFollowedOrDrawn() {
        remote.state.value = LiveState.Elsewhere(now())
        show(on = false)
        assertEquals("nobody listens to it", 0, remote.state.subscriptionCount.value)
        assertNull(screens.away)
        assertFalse(screens.mini || screens.also || screens.open)
        assertFalse(there(LiveTags.MINI) || there(LiveTags.ALSO) || there(LiveTags.PLAYER))
        compose.runOnIdle { screens.open = true }
        compose.waitForIdle()
        assertFalse(there(LiveTags.PLAYER))
        here(mine)
        compose.waitForIdle()
        assertTrue("this phone's mini player", there("miniPlayer"))
    }
}
