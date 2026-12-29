package com.prism.music

import com.prism.music.ui.tv.AMBIENT_KEEP_PLAYER
import com.prism.music.ui.tv.ambientAllowed
import com.prism.music.ui.tv.keepScreenOn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #721: the TV's screensaver over a normal song. Every case of the two decisions behind the screen staying on: the
 * Ambient screen choice "Keep the player on" is what holds it for a normal song with no ambient screen.
 */
class TvKeepScreenOnTest {

    private val bools = listOf(false, true)

    @Test fun everyCaseOfKeepScreenOn() {
        for (playing in bools) for (allowed in bools) for (onTv in bools) for (video in bools) for (singing in bools) for (keep in bools) {
            val expected = when {
                !playing -> false // paused music never holds the screen
                allowed -> true // the ambient screen is what shows
                !onTv -> false // a phone sleeps as usual
                else -> video || singing || keep
            }
            assertEquals(
                "playing=$playing allowed=$allowed onTv=$onTv video=$video singing=$singing keep=$keep",
                expected, keepScreenOn(playing, allowed, onTv, video, singing, keep),
            )
        }
    }

    /** As [com.prism.music.ui.tv.AmbientHost] asks, on a TV playing a normal song. */
    private fun held(minutes: Int, playing: Boolean = true) = keepScreenOn(
        playing, ambientAllowed(onTv = true, minutes = minutes, deskMode = false, charging = false, video = false, singing = false),
        onTv = true, video = false, singing = false, keepPlayer = minutes == AMBIENT_KEEP_PLAYER,
    )

    @Test fun aNormalSongOnTheTvByAmbientChoice() {
        assertFalse("Never: the TV's own screensaver can start (the report)", held(0))
        assertTrue("Keep the player on holds it", held(AMBIENT_KEEP_PLAYER))
        for (minutes in listOf(1, 3, 5, 10)) assertTrue("the ambient screen after $minutes min holds it", held(minutes))
        for (minutes in listOf(0, AMBIENT_KEEP_PLAYER, 1, 3, 5, 10)) assertFalse("paused, never ($minutes)", held(minutes, playing = false))
    }
}
