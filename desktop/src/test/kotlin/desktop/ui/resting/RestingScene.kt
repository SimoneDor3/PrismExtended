package desktop.ui.resting

import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler

/**
 * Something drawn as a window would be, with no window: its own clock ([now], ms) runs `delay` and the frames, and a frame
 * is drawn only when it's asked for (as skiko does for a window that shows), so [framesIn] says how many the screen costs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class RestingScene(width: Int = 1200, height: Int = 760, content: @Composable () -> Unit) : AutoCloseable {
    private val scheduler = TestCoroutineScheduler()
    private val scene = ImageComposeScene(width, height, Density(1f), StandardTestDispatcher(scheduler), content)
    var now = 0L; private set
    private var frames = 0
    /** When each was drawn. */
    val drawn = ArrayList<Long>()

    /** [ms] of its clock, looked at every [step]; [each] runs before each look; [realMs] of real time pass there too (pictures and lyrics load beside it). */
    fun run(ms: Long, step: Long = 16, realMs: Long = 0, each: () -> Unit = {}) {
        val until = now + ms
        while (now < until) {
            now += step
            each()
            Snapshot.sendApplyNotifications()
            scheduler.advanceTimeBy(step)
            scheduler.runCurrent()
            Snapshot.sendApplyNotifications()
            scheduler.runCurrent()
            if (scene.hasInvalidations()) { scene.render(now * 1_000_000L).close(); frames++; drawn += now }
            if (realMs > 0) Thread.sleep(realMs)
        }
    }

    /** Lets what loads and fades in at the start do so. */
    fun settle(ms: Long = 6_000) = run(ms, step = 33, realMs = 6)

    fun framesIn(ms: Long, step: Long = 16, realMs: Long = 0, each: () -> Unit = {}): Int { val before = frames; run(ms, step, realMs, each); return frames - before }
    fun lastDrawn() = "drawn at ${drawn.takeLast(5)}, now $now"

    private fun all(): List<SemanticsNode> = scene.semanticsOwners.flatMap { o ->
        val found = ArrayList<SemanticsNode>()
        fun look(n: SemanticsNode) { found += n; n.children.forEach(::look) }
        look(o.unmergedRootSemanticsNode); found
    }
    fun tagged(tag: String): SemanticsNode? = all().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
    fun textOf(tag: String): String? = tagged(tag)?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
    fun saying(text: String): SemanticsNode? = all().firstOrNull { n ->
        n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true || n.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it == text } == true
    }
    fun click(tag: String) { checkNotNull(tagged(tag)?.config?.getOrNull(SemanticsActions.OnClick)?.action) { "nothing to click at $tag" }.invoke() }
    /** The scene as it's drawn now (counted nowhere). */
    fun picture(): PixelMap = scene.render(now * 1_000_000L).use { it.toComposeImageBitmap().toPixelMap() }
    override fun close() = scene.close()
}
