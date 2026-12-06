package com.prism.music

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.prism.music.data.lyrics.LyricLine
import com.prism.music.data.lyrics.Lyrics
import com.prism.music.data.prefs.LyricsSource
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LyricsPrefs
import com.prism.music.ui.floating.FloatingLyrics
import com.prism.music.ui.floating.FloatingLyricsBubble
import com.prism.music.ui.floating.FloatingLyricsRules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration

/**
 * L2 floating lyrics (1.8.9.5): when the bubble is in its window over other apps and what it says, with the player, the
 * screen, Prism's own screens and the permission played by hand.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@androidx.annotation.OptIn(UnstableApi::class)
class FloatingLyricsTest {
    private class FakePlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        var playing = true
        var songs = listOf("one")
        var at = 0

        override fun getState(): State = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
            .setPlaylist(songs.map { MediaItemData.Builder(it).setMediaItem(MediaItem.Builder().setMediaId(it).build()).build() })
            .setCurrentMediaItemIndex(at)
            .setPlaybackState(if (songs.isEmpty()) Player.STATE_IDLE else Player.STATE_READY)
            .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .build()

        fun change(block: FakePlayer.() -> Unit) {
            block()
            invalidateState()
        }
    }

    private val app: Application = RuntimeEnvironment.getApplication()
    private val player = FakePlayer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val settings = MutableStateFlow(AppSettings(lyrics = LyricsPrefs(floating = true)))
    private val front = MutableStateFlow(false)
    private var allowed = true
    private var positionMs = 0L
    private val saved = mutableListOf<String>()
    private var opened = 0
    private var gate: FloatingLyrics? = null

    private val timed = Lyrics(
        LyricsSource.LRCLIB, synced = true,
        listOf(
            LyricLine(1_000, "First line", endMs = 3_000),
            LyricLine(3_000, "Second line", endMs = 5_000),
            LyricLine(5_000, "", isGap = true),
            LyricLine(20_000, "Third line", endMs = 22_000),
        ),
    )
    private var lyricsFor: (String) -> Lyrics? = { timed }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun start(tv: Boolean = false) {
        gate = FloatingLyrics(
            app, settings, player, scope, front,
            lyricsOf = { lyricsFor(it.mediaId) },
            position = { positionMs },
            savePlace = { saved += it },
            openPrism = { opened++ },
            isTv = tv,
            canDraw = { allowed },
            loadOn = Dispatchers.Unconfined,
        ).also { it.start() }
        idle()
    }

    private fun change(block: FakePlayer.() -> Unit) {
        player.change(block)
        idle()
    }

    private val windows get() = Shadow.extract<ShadowWindowManagerImpl>(app.getSystemService(WindowManager::class.java))
    private fun bubbles() = windows.views.filterIsInstance<FloatingLyricsBubble>()
    private fun up(): Boolean {
        val shown = gate!!.showing
        assertEquals("the gate and the window agree", if (shown) 1 else 0, bubbles().size)
        return shown
    }

    @After fun cleanUp() {
        gate?.stop()
        scope.cancel()
        idle()
    }

    @Test fun onAndPlayingTheBubbleShowsTheSungLineAndMovesWithTheClock() {
        positionMs = 1_200
        start()
        assertTrue(up())
        assertEquals(FloatingLyricsRules.Shown("First line", "Second line"), gate!!.shownText)
        // The clock wakes for the next line, not before.
        positionMs = 3_100
        pass(2_000)
        assertEquals(FloatingLyricsRules.Shown("Second line", "Third line"), gate!!.shownText)
        // A break between lines shows the mark, with the line to come.
        positionMs = 6_600
        pass(2_000)
        assertEquals(FloatingLyricsRules.Shown(FloatingLyricsRules.BREAK, "Third line"), gate!!.shownText)
    }

    @Test fun offByDefaultAndGoneTheMomentItIsTurnedOff() {
        assertFalse("a fresh install has it off", AppSettings().lyrics.floating)
        settings.value = AppSettings()
        start()
        assertFalse(up())
        settings.value = AppSettings(lyrics = LyricsPrefs(floating = true))
        idle()
        assertTrue(up())
        settings.value = AppSettings(lyrics = LyricsPrefs(floating = false))
        idle()
        assertFalse("turned off, the bubble goes at once", up())
        assertTrue("and nothing of it is left", windows.views.isEmpty())
    }

    @Test fun withoutThePermissionNothingIsEverAdded() {
        allowed = false
        start()
        change { playing = false }
        change { playing = true }
        assertFalse(up())
        assertTrue(windows.views.isEmpty())
        // Allowed later (from Settings), it comes with the next change.
        allowed = true
        change { playing = false }
        change { playing = true }
        assertTrue(up())
    }

    @Test fun pausedThirtySecondsItGoesAndComesBackWithTheMusic() {
        start()
        change { playing = false }
        pass(10_000)
        assertTrue("a short pause keeps it", up())
        pass(21_000)
        assertFalse("paused 30 s, it goes", up())
        change { playing = true }
        assertTrue("playing again, it's back", up())
    }

    @Test fun hiddenWhilePrismIsInFront() {
        start()
        front.value = true
        idle()
        assertFalse(up())
        front.value = false
        idle()
        assertTrue(up())
    }

    @Test fun hiddenWhileTheScreenIsOff() {
        start()
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle()
        assertFalse(up())
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        idle()
        assertTrue(up())
    }

    @Test fun neverOnATv() {
        start(tv = true)
        assertFalse(up())
        assertTrue(windows.views.isEmpty())
    }

    @Test fun aSongWithoutTimedLyricsShowsNoBubble() {
        lyricsFor = { id -> if (id == "two") Lyrics(LyricsSource.LRCLIB, synced = false, listOf(LyricLine(-1, "Plain words"))) else timed }
        player.songs = listOf("one", "two")
        start()
        assertTrue(up())
        change { at = 1 }
        assertFalse("plain lyrics have no sung line", up())
        change { at = 0 }
        assertTrue(up())
    }

    @Test fun closeHidesItUntilPrismIsNextOpened() {
        start()
        bubbles().single().showClose()
        assertTrue(bubbles().single().closeShown)
        bubbles().single().performAccessibilityAction(closeAction(), null)
        idle()
        assertFalse(up())
        change { playing = false }
        change { playing = true }
        assertFalse("still closed with the next song or play", up())
        front.value = true
        idle()
        front.value = false
        idle()
        assertTrue("opening Prism undoes Close", up())
    }

    @Test fun dragMovesItAndItStaysWhereItWasLeft() {
        settings.value = AppSettings(lyrics = LyricsPrefs(floating = true, floatingPlace = "40,100"))
        start()
        val bubble = bubbles().single()
        val lp = bubble.layoutParams as WindowManager.LayoutParams
        assertEquals(40 to 100, lp.x to lp.y)
        val t = SystemClock.uptimeMillis()
        bubble.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 100f, 100f, 0))
        bubble.dispatchTouchEvent(MotionEvent.obtain(t, t + 16, MotionEvent.ACTION_MOVE, 160f, 180f, 0))
        bubble.dispatchTouchEvent(MotionEvent.obtain(t, t + 32, MotionEvent.ACTION_UP, 160f, 180f, 0))
        idle()
        assertEquals(listOf("100,180"), saved)
        assertEquals("a drag doesn't open Prism", 0, opened)
    }

    @Test fun theServiceTakesItDownWithItsScope() {
        start()
        assertTrue(up())
        scope.cancel()
        idle()
        assertTrue(windows.views.isEmpty())
        gate = null
    }

    @Test fun theRulesForWhatItSays() {
        val lines = timed.lines
        assertEquals("before the first line: the mark, and the line to come", FloatingLyricsRules.Shown(FloatingLyricsRules.BREAK, "First line"), FloatingLyricsRules.shownAt(lines, 0))
        assertEquals(FloatingLyricsRules.Shown("Third line", null), FloatingLyricsRules.shownAt(lines, 21_000))
        assertEquals("held a moment past its end", FloatingLyricsRules.Shown("Third line", null), FloatingLyricsRules.shownAt(lines, 23_000))
        assertEquals(FloatingLyricsRules.Shown(FloatingLyricsRules.BREAK, null), FloatingLyricsRules.shownAt(lines, 30_000))
        assertNull("nothing to sing, nothing to show", FloatingLyricsRules.shownAt(listOf(LyricLine(0, "", isGap = true)), 0))
        assertEquals(800L, FloatingLyricsRules.nextChangeIn(lines, 200))
        assertEquals(1_000L, FloatingLyricsRules.nextChangeIn(lines, 2_000))
        assertNull(FloatingLyricsRules.nextChangeIn(lines, 30_000))
        assertEquals(12 to 34, FloatingLyricsRules.placeOf("12,34"))
        assertNull(FloatingLyricsRules.placeOf(""))
        assertNull(FloatingLyricsRules.placeOf("a,b"))
        assertEquals("a place off a smaller screen is brought back on", 980 to 1_900, FloatingLyricsRules.onScreen(2_000, 3_000, 100, 100, 1_080, 2_000))
    }

    @Test fun theRulesForWhenItShows() {
        fun shows(on: Boolean = true, canDraw: Boolean = true, tv: Boolean = false, playing: Boolean = true, pausedSince: Long = 0L, now: Long = 100_000L,
                  screenOn: Boolean = true, front: Boolean = false, closed: Boolean = false, lyrics: Boolean = true) =
            FloatingLyricsRules.shows(on, canDraw, tv, playing, pausedSince, now, screenOn, front, closed, lyrics)
        assertTrue(shows())
        assertFalse(shows(on = false))
        assertFalse(shows(canDraw = false))
        assertFalse(shows(tv = true))
        assertFalse(shows(screenOn = false))
        assertFalse(shows(front = true))
        assertFalse(shows(closed = true))
        assertFalse(shows(lyrics = false))
        assertTrue(shows(playing = false, pausedSince = 90_000L))
        assertFalse(shows(playing = false, pausedSince = 70_000L))
        assertFalse("never played", shows(playing = false, pausedSince = 0L))
    }

    private fun closeAction(): Int {
        val info = android.view.accessibility.AccessibilityNodeInfo.obtain()
        bubbles().single().onInitializeAccessibilityNodeInfo(info)
        return info.actionList.single { it.label == app.getString(R.string.close) }.id
    }
}
