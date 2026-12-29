package com.prism.music.playback

/**
 * Songs that wouldn't play, one after another with nothing heard between them. Prism moves on from one refused song; when
 * YouTube refuses everything it went on and on (43 songs in 4 minutes, Autoplay adding more as it went), so it stops after
 * [MOST].
 */
class RefusalRun {
    var inARow = 0
        private set

    /** Autoplay adds nothing more: there's no telling yet that any song would play. */
    val holdsAutoplay: Boolean get() = inARow >= NO_MORE_SONGS

    /** One more wouldn't play. True when it's time to stop; the count starts over, for whoever presses Play. */
    fun refused(): Boolean {
        if (++inARow < MOST) return false
        inARow = 0
        return true
    }

    /** A song is heard, or the listener started something else. True when Autoplay had been held back. */
    fun over(): Boolean = holdsAutoplay.also { inARow = 0 }

    companion object {
        /** The most songs in a row Prism tries before it stops. */
        const val MOST = 10
        internal const val NO_MORE_SONGS = 3
    }
}
