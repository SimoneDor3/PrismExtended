package com.prism.music.playback

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.test.core.app.ApplicationProvider
import com.prism.music.PrismApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * #845, the A16's fourth round: a playlist that starts on a music video, Play, the screen off 5 s later: 40 MB of picture
 * came that nobody saw. Here Prism's own sources and load control play a made-up video, its bytes counted: none of the
 * picture is asked for while nobody can see it, a little ahead while someone can, and the sound never notices.
 *
 * [thePictureRanAsFarAheadAsTheSound] is the fault itself, as Media3 loads the pair without [PictureGate].
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class PictureData845Test {
    private val app get() = ApplicationProvider.getApplicationContext<PrismApp>()
    private val meter = PictureRig.Meter()
    private val sound = PictureRig.FakeRenderer(C.TRACK_TYPE_AUDIO)
    private val picture = PictureRig.FakeRenderer(C.TRACK_TYPE_VIDEO)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val visible = MutableStateFlow(true)
    /** The player's video view is there. */
    private var view = true
    private lateinit var p: ExoPlayer
    private lateinit var sight: PictureSight
    /** Times the player stopped to load once it had started: heard as a gap. */
    private var stalls = 0
    private var started = false

    @After fun tearDown() { scope.cancel(); if (::p.isInitialized) p.release() }

    private fun player(gate: PictureGate?): ExoPlayer {
        val b = ExoPlayer.Builder(app, RenderersFactory { _, _, _, _, _ -> arrayOf(sound, picture) })
            .setLoadControl(PlayerBuffers.mainLoadControl(300_000, 512L * 1024 * 1024))
            .setMediaSourceFactory(PrismMediaSourceFactory(meter.source("sound", PictureRig.sound), meter.source("picture", PictureRig.picture), pictures = gate))
        gate?.let { b.setTrackSelector(it.selector(app)) }
        p = b.build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) started = true
                if (state == Player.STATE_BUFFERING && started) stalls++
            }
        })
        if (gate != null) sight = PictureSight(gate, p, visible, scope, shown = { view }).also { it.start(); it.look() }
        return p
    }

    private fun video(song: String) = MediaItem.Builder().setMediaId(song).setUri("prism://audio/$song?video=v$song").build()
    private fun song(song: String) = MediaItem.Builder().setMediaId(song).setUri("prism://audio/$song").build()

    private fun play(vararg items: MediaItem) {
        p.setMediaItems(items.toList()); p.prepare(); p.play()
        PictureRig.waitFor(p, "the start") { PictureRig.ready(p) }
    }

    private fun run(ms: Long) = PictureRig.run(p, ms)
    private fun until(what: String, ok: () -> Boolean) = PictureRig.waitFor(p, what, ok = ok)
    private fun screen(on: Boolean) { view = on; visible.value = on; sight.look(); shadowOf(Looper.getMainLooper()).idle(); PictureRig.sync(p) }
    private fun loaded(song: String = "a") = meter.read("picture v$song")
    private fun secondsOf(bytes: Long) = bytes / PictureRig.PICTURE_BYTES_A_SECOND
    /** How far ahead of the song its picture was asked for. */
    private fun ahead() = secondsOf(loaded()) - p.currentPosition / 1000
    private fun opened(what: String) = meter.opened.filter { it.startsWith(what) }

    /** The sound went on: never waited, never started over, and its place moved with the clock. */
    private fun soundWentOn(from: Long, ms: Long, slackMs: Long = 200) {
        assertEquals("the player stopped to load", 0, stalls)
        assertTrue("the sound's place: ${p.currentPosition}, from $from after $ms ms", p.currentPosition - from in (ms - slackMs)..(ms + slackMs))
    }

    @Test fun thePictureRanAsFarAheadAsTheSound() {
        player(null)
        play(video("a"))
        run(5_000)
        println("#845 without the gate: ${loaded() / 1e6} MB of picture in 5 s, ${ahead()} s ahead")
        assertTrue("${ahead()} s ahead", ahead() > 90)
    }

    @Test fun withTheScreenOffNoMoreOfThePictureLoadsAndTheSoundGoesOn() {
        player(PictureGate())
        play(video("a"))
        run(5_000)
        assertTrue("it's seen: it loads", loaded() > 0)
        screen(false)
        val then = loaded()
        val resets = sound.resets
        val from = p.currentPosition
        run(100_000)
        println("#845: $then bytes as the screen went off, ${loaded() - then} after")
        assertTrue("${loaded() - then} bytes more with the screen off", loaded() - then <= PictureGate.STEP_BYTES)
        assertFalse("let go once used up", picture.enabled)
        assertEquals("the sound's decoder was started over", resets, sound.resets)
        soundWentOn(from, 100_000)
        assertEquals("the sound is loaded whole, as ever", PictureRig.sound.length, meter.read("sound va"))
    }

    @Test fun startedWhereNobodyLooksNotAByteOfThePictureIsAskedFor() {
        player(PictureGate())
        screen(false)
        play(video("a"), video("b"))
        run(20_000)
        assertEquals(emptyList<String>(), opened("picture"))
        // The next song, lined up as its video, likewise.
        p.seekTo(170_000)
        until("the next song") { p.currentMediaItemIndex == 1 }
        run(5_000)
        assertEquals("the next one's", emptyList<String>(), opened("picture"))
        assertTrue(PictureRig.ready(p))
    }

    @Test fun backWithTheListenerThePictureComesAtTheRightPlaceAndTheSoundGoesOn() {
        player(PictureGate())
        play(video("a"))
        run(5_000)
        screen(false)
        run(70_000)
        assertFalse(picture.enabled)
        val resets = sound.resets
        val from = p.currentPosition
        screen(true)
        var took = 0L
        while (picture.shownUs == C.TIME_UNSET && took < 10_000) { run(100); took += 100 }
        run(1_000)
        assertTrue("the picture is at ${picture.shownUs / 1000}, the song at ${p.currentPosition}", p.currentPosition - picture.shownUs / 1000 in 0..1_100)
        println("#845: the picture was back after $took ms, read from ${opened("picture").last()}")
        assertTrue("back after $took ms", took <= 2_000)
        assertTrue("read from its place, not the start: ${opened("picture")}", opened("picture").last().substringAfter('@').toLong() > 70L * PictureRig.PICTURE_BYTES_A_SECOND)
        run(8_900)
        assertEquals("the sound's decoder was started over", resets, sound.resets)
        soundWentOn(from, took + 9_900)
    }

    @Test fun aShortLookAwayCostsNothing() {
        player(PictureGate())
        play(video("a"))
        run(5_000)
        val resets = picture.resets
        screen(false)
        run(10_000)
        screen(true)
        run(40_000)
        assertEquals("the picture was read once: ${opened("picture")}", 1, opened("picture").size)
        assertEquals("its decoder went on", resets, picture.resets)
        assertTrue("and it's loaded again", ahead() > 20)
        assertEquals(0, stalls)
    }

    @Test fun seenItIsLoadedALittleAheadAndTheSoundWhole() {
        player(PictureGate())
        play(video("a"))
        run(5_000)
        var most = 0L
        repeat(60) { run(1_000); most = maxOf(most, ahead()) }
        println("#845: the picture at most $most s ahead")
        assertTrue("$most s ahead", most in 45..53)
        assertEquals("the sound isn't held back", PictureRig.sound.length, meter.read("sound va"))
        assertEquals(0, stalls)
        assertTrue(p.currentPosition - picture.shownUs / 1000 in 0..1_100)
    }

    @Test fun atLowAndWithDataSaverLessOfIt() {
        assertEquals(PictureGate.AHEAD_US, PictureGate.aheadUs(low = false, saving = false))
        val low = PictureGate.aheadUs(low = true, saving = false)
        assertEquals(low, PictureGate.aheadUs(low = false, saving = true))
        player(PictureGate(aheadUs = { low }))
        play(video("a"))
        run(5_000)
        var most = 0L
        var least = 99L
        repeat(60) { run(1_000); most = maxOf(most, ahead()); least = minOf(least, ahead()) }
        println("#845 at Low: the picture $least to $most s ahead")
        assertTrue("$most s ahead", most in 25..33)
        assertTrue("never near empty: $least s", least >= 17)
        assertEquals(0, stalls)
    }

    /** A phone with a small heap: the sound doesn't take the room the picture needs. */
    @Test fun withLittleRoomTheSoundWaitsForThePicture() {
        player(PictureGate(aheadUs = { 30_000_000 }, soundRunsAhead = false))
        play(video("a"))
        run(10_000)
        assertTrue("the sound isn't whole: ${meter.read("sound va")}", meter.read("sound va") < PictureRig.sound.length)
        run(30_000)
        assertTrue(ahead() in 17..33)
        assertEquals(0, stalls)
        // Nobody looking: the sound has all of it.
        screen(false)
        run(30_000)
        assertEquals(PictureRig.sound.length, meter.read("sound va"))
        assertEquals(0, stalls)
    }

    /** Media3 gives a joining picture 5 s and then stops the sound for it: Prism's is given longer ([PictureGate.JOIN_MS]). */
    @Test fun aSlowConnectionOnTheWayBackDoesntStopTheSound() {
        val gate = PictureGate()
        player(gate)
        play(video("a"))
        run(5_000)
        screen(false)
        run(60_000)
        meter.pictureStalls = true
        val from = p.currentPosition
        screen(true)
        run(30_000)
        assertTrue("it's on its way (not a video that failed)", gate.coming)
        soundWentOn(from, 30_000)
        meter.pictureStalls = false
        until("the picture") { picture.shownUs != C.TIME_UNSET }
        run(3_000)
        assertFalse(gate.coming)
        assertTrue("at ${picture.shownUs / 1000}, the song at ${p.currentPosition}", p.currentPosition - picture.shownUs / 1000 in 0..1_100)
        assertEquals(0, stalls)
    }

    /** A connection that gives a little and then nothing: the picture joins once there's enough of it to go on with. */
    @Test fun aPictureThatComesInBitsDoesntStopTheSound() {
        player(PictureGate())
        play(video("a"))
        run(5_000)
        screen(false)
        run(60_000)
        val from = p.currentPosition
        meter.pictureUpTo = meter.pictureGiven.get() + 3 * PictureRig.PICTURE_BYTES_A_SECOND / 2
        screen(true)
        run(4_000)
        soundWentOn(from, 4_000)
        meter.pictureUpTo = Long.MAX_VALUE
        until("the picture") { picture.shownUs != C.TIME_UNSET }
        run(5_000)
        assertEquals(0, stalls)
    }

    @Test fun aJumpWithTheScreenOffPlaysOnWithoutThePicture() {
        player(PictureGate())
        play(video("a"))
        run(5_000)
        screen(false)
        run(2_000)
        val then = loaded()
        p.seekTo(120_000)
        until("the sound at its new place") { PictureRig.ready(p) && p.currentPosition > 121_000 }
        assertTrue("${loaded() - then} bytes more", loaded() - then <= PictureGate.STEP_BYTES)
    }

    /** The A16's own case: the screen off while the video is still on its way in. */
    @Test fun theScreenOffWhileTheVideoOpensLeavesTheSound() {
        player(PictureGate())
        meter.pictureStalls = true
        p.setMediaItem(video("a")); p.prepare(); p.play()
        run(1_000)
        assertFalse("it waits for its picture", PictureRig.ready(p))
        screen(false)
        until("the sound, without it") { PictureRig.ready(p) && p.currentPosition > 1_000 }
        meter.pictureStalls = false
        run(5_000)
        assertTrue("${loaded()} bytes of picture", loaded() <= PictureGate.STEP_BYTES)
    }

    /** A video lined up while nobody looked shows its picture when it's its turn, or as soon as someone looks. */
    @Test fun aVideoMadeReadyUnseenGetsItsPictureOnceSeen() {
        player(PictureGate())
        screen(false)
        play(song("a"), video("b"))
        run(5_000)
        screen(true)
        until("the next one's picture") { loaded("b") > 0 }
        p.seekTo(178_000)
        until("the next song") { p.currentMediaItemIndex == 1 }
        until("its picture") { picture.shownUs != C.TIME_UNSET }
        assertTrue(p.currentPosition - picture.shownUs / 1000 in 0..1_100)
    }

    /** The player has read on into the next song near this one's end: changing tracks then starts the sound over. */
    @Test fun lookingAgainAtTheVeryEndLeavesTheSoundAlone() {
        player(PictureGate())
        screen(false)
        play(video("a"), video("b"))
        p.seekTo(176_500)
        until("the end near") { PictureRig.ready(p) && p.currentPosition > 179_300 }
        val resets = sound.resets
        screen(true)
        run(400)
        assertEquals(0, p.currentMediaItemIndex)
        assertEquals("the sound was started over", resets, sound.resets)
        until("the next song") { p.currentMediaItemIndex == 1 }
        until("its picture") { picture.shownUs != C.TIME_UNSET }
        assertEquals("the sound was started over", resets, sound.resets)
    }

    /** A picture let go comes back at Play too, and a pause while it's on its way leaves nothing stuck. */
    @Test fun pausedAsItComesBack() {
        player(PictureGate())
        play(video("a"))
        run(5_000)
        screen(false)
        run(60_000)
        p.pause()
        screen(true)
        until("the picture, paused") { loaded() > 0 && picture.enabled && PictureRig.ready(p) }
        p.play()
        run(3_000)
        assertTrue(p.isPlaying)
        assertTrue(picture.shownUs != C.TIME_UNSET)
    }

    /** Opened late, a picture of a kind the phone can't show is left out, as one is that the player picks itself. */
    @Test fun aPictureThePhoneCantShowDoesntStopTheSound() {
        val gate = PictureGate()
        player(gate)
        picture.cannot = androidx.media3.common.MimeTypes.VIDEO_H263
        screen(false)
        play(video("a"))
        run(5_000)
        val resets = sound.resets
        val from = p.currentPosition
        screen(true)
        run(10_000)
        assertEquals("the player failed", null, p.playerError)
        soundWentOn(from, 10_000)
        assertEquals("the sound was started over", resets, sound.resets)
        assertFalse("it isn't waited for: the video counts as having no picture", gate.coming)
        screen(false); run(1_000); screen(true); run(1_000)
        assertEquals("and isn't asked for again and again: ${opened("picture")}", 1, opened("picture").size)
    }

    /** Picked by the player with someone looking, the same picture was always left out. */
    @Test fun aPictureThePhoneCantShowSeenFromTheStart() {
        val gate = PictureGate()
        player(gate)
        picture.cannot = androidx.media3.common.MimeTypes.VIDEO_H263
        play(video("a"))
        run(5_000)
        screen(false); run(5_000); screen(true); run(5_000)
        assertEquals(null, p.playerError)
        assertEquals(0, stalls)
        assertFalse(gate.coming)
    }

    @Test fun pausedAtTheVeryEndThePictureComes() {
        player(PictureGate())
        screen(false)
        play(video("a"), video("b"))
        p.seekTo(176_500)
        until("the end near") { PictureRig.ready(p) && p.currentPosition > 177_500 }
        screen(true)
        run(200)
        assertFalse("left to the next one's start while it plays", picture.enabled)
        // A stall says "not playing" too, and isn't a pause.
        sight.onIsPlayingChanged(false)
        run(200)
        assertFalse("nor for a moment without sound", picture.enabled)
        p.pause()
        until("the picture, paused") { picture.enabled && PictureRig.ready(p) && loaded() > 0 }
        assertEquals(0, p.currentMediaItemIndex)
    }

    /** Looked at and away again while its file opens once more: the opening stops too, for the one playing and the next. */
    @Test fun lookingAwayWhileThePictureOpensAgainStopsIt() {
        for (next in listOf(false, true)) {
            if (::p.isInitialized) p.release()
            meter.pictureStalls = false; stalls = 0; started = false
            val s = if (next) "n" else "m"
            player(PictureGate())
            screen(false)
            if (next) play(song("a"), video(s)) else play(video(s))
            run(5_000)
            meter.pictureUpTo = meter.pictureGiven.get() + 100
            screen(true)
            until("its opening") { loaded(s) > 0 }
            run(500)
            screen(false)
            run(500)
            meter.pictureUpTo = Long.MAX_VALUE
            val then = loaded(s)
            run(10_000)
            assertEquals("asked for more of it unseen (the next one: $next)", then, loaded(s))
            assertEquals(0, stalls)
            meter.pictureUpTo = Long.MAX_VALUE
            screen(true)
            if (next) { p.seekTo(178_000); until("the next one") { p.currentMediaItemIndex == 1 } }
            until("the picture after all") { picture.shownUs != C.TIME_UNSET }
        }
    }

    /** Next in a queue and seen: its picture is there as it starts, whatever came before it (a video is never blended into). */
    @Test fun theNextVideosPictureIsThereAsItStarts() {
        player(PictureGate())
        play(video("a"), video("b"))
        p.seekTo(170_000)
        until("the next one") { p.currentMediaItemIndex == 1 }
        val at = p.currentPosition
        until("its picture") { picture.shownUs in 0..1_100_000 }
        assertTrue("only after ${p.currentPosition - at} ms", p.currentPosition - at <= 300)
        assertTrue(loaded("b") > 0)
        // One for the start, one for the jump: none at the change.
        assertTrue("stopped $stalls times", stalls <= 1)
    }

    /** What counts as seen: Prism on screen with the video's view there, or about to be. */
    @Test fun whatCountsAsSeen() {
        val gate = PictureGate()
        view = false
        player(gate)
        assertFalse("Prism is up, its player closed", gate.isSeen)
        sight.expect()
        assertTrue("a video was just asked for: its view comes", gate.isSeen)
        run(PictureSight.EXPECT_MS + 200)
        assertFalse("it didn't come", gate.isSeen)
        view = true; sight.look()
        assertTrue("picture in picture, full screen, the TV: a view is a view", gate.isSeen)
        view = false; sight.look()
        assertTrue("made anew as the phone turns", gate.isSeen)
        run(PictureSight.CHANGING_MS + 200)
        assertFalse("the player was closed", gate.isSeen)
        view = true; sight.look()
        visible.value = false; run(100)
        assertFalse("the screen went off, whatever the view says", gate.isSeen)
        sight.expect()
        assertFalse("a video started from a car or a watch", gate.isSeen)
    }

    /** A song without a video isn't touched by any of it. */
    /** Hands on (21 Dec 2026): each video's sound started, cut out and started again, as its song's cover came in a second or two later. */
    @Test fun aVideosCoverComingInLateDoesntStartItOver() {
        player(PictureGate())
        play(video("a"), video("b"))
        run(3_000)
        val resets = sound.resets
        val from = p.currentPosition
        val jumps = ArrayList<Int>()
        p.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) { jumps += reason }
        })
        fun titled(item: MediaItem) = item.buildUpon().setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle("With its cover").build()).build()
        p.replaceMediaItem(0, titled(video("a")))
        // The one coming up, too: what is loaded of it stays.
        p.replaceMediaItem(1, titled(video("b")))
        run(3_000)
        assertEquals("With its cover", p.currentMediaItem?.mediaMetadata?.title)
        assertEquals("not started again", emptyList<Int>(), jumps)
        assertEquals(resets, sound.resets)
        assertEquals("its sound was asked for once", 1, opened("sound va").size)
        soundWentOn(from, 3_000)
        // Another video, or the song itself, is another thing to play.
        p.replaceMediaItem(0, titled(song("a")))
        until("the song") { opened("sound a").isNotEmpty() }
    }

    @Test fun songsAreLeftAlone() {
        player(PictureGate())
        play(song("a"), song("b"))
        run(5_000)
        val resets = sound.resets
        screen(false); run(5_000); screen(true); run(5_000)
        assertEquals(resets, sound.resets)
        assertEquals(0, stalls)
        assertEquals(1, opened("sound a").size)
    }
}
