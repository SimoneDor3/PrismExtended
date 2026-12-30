package desktop.ui.screens

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.SubcomposeMeasureScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The gap under the deck in a short window (24 dp with room). */
internal val BOTTOM_LEAST = 12.dp

/** The smallest the cover, the video, the record and the tape shrink to in a short window; under it the column scrolls. */
internal val COVER_LEAST = 120.dp

/**
 * How big the cover is when [room] (dp) is all the height the column has, after [other] (dp) of it goes to everything but
 * the cover: its [natural] size with room for it, else what is left, never under [least]. With the room the cover isn't
 * touched.
 */
internal fun fittedCover(room: Dp, other: Dp, natural: Dp, least: Dp = COVER_LEAST): Dp =
    (room - other).coerceAtLeast(least).coerceAtMost(natural)

/**
 * The full player's left column when it shows a big cover (or the video, the record, the tape in its place): [above] the
 * cover, the [cover] itself and [below] it are measured, and the cover is given what is left of [room]'s height, from its
 * [natural] size down to [COVER_LEAST]. The title, the progress bar, the play buttons, the row under them and the output line
 * are measured first, so whatever they need (it differs by settings and by whether the lyrics are open) is left for them,
 * and they are always whole; if even the least cover doesn't leave room, the column scrolls.
 *
 * The cover keeps one size while a song, its lyrics or the sleep badge come and go: the size is the smallest the room has
 * allowed since [key] last changed (the settings, the layout, the lyrics being open) or the window's height did, so a
 * lyric line coming into the deck may shrink it once, and its going again never makes it jump back.
 */
@Composable
internal fun FitCoverColumn(
    key: Any?,
    natural: Dp,
    naturalWidth: Dp,
    modifier: Modifier = Modifier,
    /** The column's gap under the deck: 24 dp with room, giving way to this much when the height is short (before the cover does). */
    bottomLeast: Dp = BOTTOM_LEAST,
    above: @Composable () -> Unit,
    cover: @Composable (side: Dp) -> Unit,
    below: @Composable () -> Unit,
) {
    // The three parts are read through State, and the measuring is one remembered lambda: a recomposition of the player (it
    // happens with every mouse move) then redraws what changed in them but never lays this column out again, which the window
    // would answer with another mouse move (see the comment above queueDj in FullPlayerView).
    val aboveNow by rememberUpdatedState(above)
    val coverNow by rememberUpdatedState(cover)
    val belowNow by rememberUpdatedState(below)
    BoxWithConstraints(modifier.fillMaxSize()) {
        val room = maxHeight
        val scroll = rememberScrollState()
        Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
            // A new holder for each window height, setting or layout: the cover then finds its size again.
            // (Pixels, so a window that moves to a screen with another scaling, or a font size that changes, asks again.)
            val density = LocalDensity.current
            val least = remember(key, room, natural, density) { intArrayOf(Int.MAX_VALUE) }
            val measure: SubcomposeMeasureScope.(Constraints) -> MeasureResult = remember(least, room, natural, naturalWidth, bottomLeast, density) {
                { c ->
                    val width = c.maxWidth
                    val roomPx = room.roundToPx()
                    val loose = Constraints(maxWidth = width)
                    val upper = subcompose("above") { aboveNow() }.map { it.measure(loose) }
                    val lower = subcompose("below") { belowNow() }.map { it.measure(loose) }
                    val upperH = upper.sumOf { it.height }
                    val lowerH = lower.sumOf { it.height }
                    val fit = fittedCover(roomPx.toDp() - bottomLeast, (upperH + lowerH).toDp(), natural, COVER_LEAST).roundToPx()
                    least[0] = minOf(least[0], fit)
                    val side = least[0].toDp()
                    val covers = subcompose("cover") { coverNow(side) }.map { it.measure(loose) }
                    val coverH = covers.sumOf { it.height }
                    val total = upperH + coverH + lowerH
                    val height = maxOf(roomPx, total + bottomLeast.roundToPx())
                    // A cover smaller than its natural size keeps the middle of where the natural one was.
                    val naturalW = naturalWidth.roundToPx()
                    layout(width, height) {
                        var y = 0
                        upper.forEach { it.placeRelative(0, y); y += it.height }
                        covers.forEach { it.placeRelative(((naturalW - it.width) / 2).coerceAtLeast(0), y); y += it.height }
                        lower.forEach { it.placeRelative(0, y); y += it.height }
                    }
                }
            }
            SubcomposeLayout(Modifier.fillMaxWidth(), measure)
        }
    }
}
