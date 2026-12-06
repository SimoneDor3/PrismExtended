package com.prism.music.playback

import com.prism.music.data.model.Song

/**
 * 1.8.9.5 C5 (I124 #681, I177 #718, I238): with no network, play, shuffle and skip pick only songs that play without
 * one (a download, a file on the phone, a song cached whole: [com.prism.music.AppContainer.availableOffline]).
 */
object OfflineQueue {
    /**
     * [songs] without the ones [available] says can't play, and where [startIndex] lands in what's left: the tapped
     * song when it is there, else the next one that is, else the last one before it. Null when none is left.
     */
    fun playable(songs: List<Song>, startIndex: Int, available: (Song) -> Boolean): Pair<List<Song>, Int>? {
        val keptAt = songs.indices.filter { available(songs[it]) }
        if (keptAt.isEmpty()) return null
        val from = startIndex.coerceIn(0, songs.lastIndex)
        // The tapped song or the next one that is here, else the last one before it.
        val at = keptAt.indexOfFirst { it >= from }.takeIf { it >= 0 } ?: keptAt.lastIndex
        return keptAt.map { songs[it] } to at
    }

    /**
     * From [from], steps with [step] (the player's next or previous window, in play order; a negative number ends it)
     * to the first place [ok] accepts. Null when there is none that way.
     */
    fun passOver(from: Int, step: (Int) -> Int, ok: (Int) -> Boolean): Int? {
        var i = step(from)
        while (i >= 0) {
            if (ok(i)) return i
            i = step(i)
        }
        return null
    }
}
