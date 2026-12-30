package desktop.ui.lyrics

import com.prism.music.data.lyrics.LyricLine

/**
 * Index of the current lyric line at [positionMs], or `-1` before the first timed line (or when empty/plain).
 * Matches the phone player's `indexAt` rule: the last line whose `timeMs` is in `0..positionMs`.
 */
fun activeLineIndex(lines: List<LyricLine>, positionMs: Long): Int {
    if (lines.isEmpty() || positionMs < 0L) return -1
    var idx = -1
    for (i in lines.indices) {
        val t = lines[i].timeMs
        if (t in 0L..positionMs) {
            idx = i
        } else if (t > positionMs) {
            break
        }
    }
    return idx
}
