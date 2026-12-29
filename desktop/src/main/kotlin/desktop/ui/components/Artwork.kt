package desktop.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import desktop.ui.theme.PrismDesktopTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okio.Buffer
import okio.BufferedSource
import okhttp3.Request
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Image as SkiaImage
import java.io.File
import kotlin.math.roundToInt

/**
 * Remote image loader backed by OkHttp + Skia. Null in headless/offline tests.
 * A picture is at most [maxBytes] as read (after gzip is undone), and a redirect is followed only to https on the same
 * host (a few hops), so a picture link from a backup or a phone can't send the computer elsewhere or fill its memory.
 * Decoded pictures are kept up to [memoryBytes], scaled down to the size they're shown at, until [trim]; with a
 * [cacheDir], covers from the network are kept there too, up to [diskBytes] (null, as in tests: nothing is written).
 */
class DesktopImageLoader(
    http: OkHttpClient,
    private val maxBytes: Long = MAX_BYTES,
    cacheDir: File? = null,
    memoryBytes: Long = MEMORY_BYTES,
    diskBytes: Long = DISK_BYTES,
) {
    private val http: OkHttpClient = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    internal val memory = BitmapCache(memoryBytes)
    private val loading = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    internal val disk = cacheDir?.let { CoverDiskCache(it, diskBytes) }

    /**
     * The picture at [url]; with [squareVideo] (Settings → Text & icons → "Square covers for videos") a video's frame
     * loses its letterbox bars ([VideoCovers]). With [maxPx] (a [CoverSizes.step]) it's asked for and kept at about that
     * size; without, it's asked for as [url] says and kept at no more than [CoverSizes.MAX]. Not [onDisk]: never written
     * to the disk cache (the account's own picture, which mustn't outlast signing out).
     */
    suspend fun load(url: String, squareVideo: Boolean = false, maxPx: Int? = null, onDisk: Boolean = true): ImageBitmap? {
        val trim = squareVideo && VideoCovers.isVideoFrame(url)
        val px = (maxPx ?: CoverSizes.MAX).coerceIn(1, CoverSizes.MAX)
        val sized = if (maxPx == null) url else CoverSizes.sized(url, px)
        val key = if (trim) "$sized@$px#square" else "$sized@$px"
        memory[key]?.let { return it }
        // One at a time per picture: the player bar, the queue and a list often ask for the same one at once.
        val turn = loading.computeIfAbsent(key) { Mutex() }
        try {
            return turn.withLock {
                memory[key] ?: withContext(Dispatchers.IO) {
                    runCatching { picture(url, sized, px, trim, if (onDisk) disk else null) }.getOrNull()?.also { memory[key] = it }
                }
            }
        } finally { loading.remove(key, turn) }
    }

    /** Lets the decoded pictures go (the window is minimized or in the tray); what's on screen stays with its view. */
    fun trim() = memory.clear()

    /** [url]'s picture from the disk, else from the network as [sized]. Blocking. */
    private fun picture(url: String, sized: String, px: Int, trim: Boolean, disk: CoverDiskCache?): ImageBitmap? {
        // A picture kept in Prism's own folder (a cover or photo the listener picked): read from the disk.
        // A downloaded song's cover kept on this computer (desktop/offline) comes from the disk too, offline or not.
        val kept = desktop.offline.OfflineCovers.installed?.fileFor(url)?.let { localBytes("file:" + it.path) }
        if (url.startsWith("file:")) return (kept ?: localBytes(url))?.let { decode(it, px, trim) }
        // One kept small (before 1.9.1) is only used when a sharp one can't be had.
        if (kept != null && (sized == url || sideOf(kept) >= px)) decode(kept, px, trim)?.let { return it }
        disk?.read(sized, maxBytes)?.let { bytes ->
            decode(bytes, px, trim)?.let { return it }
            disk.remove(sized) // Damaged: fetched again below.
        }
        val answer = runCatching { fetch(sized) }
        // The server answered, but not with this size: as the link was given. (With no answer at all, don't ask twice.)
        val bytes = answer.getOrNull() ?: if (answer.isSuccess && sized != url) runCatching { fetch(url) }.getOrNull() else null
        val image = bytes?.let { decode(it, px, trim) } ?: return kept?.let { decode(it, px, trim) }
        disk?.write(sized, bytes)
        return image
    }

    /** [bytes] as a picture whose shorter side is at most [px] (so a crop still fills its slot), or null if they aren't one. */
    private fun decode(bytes: ByteArray, px: Int, trim: Boolean): ImageBitmap? = runCatching {
        SkiaImage.makeFromEncoded(bytes).use { whole ->
            val image = if (trim) VideoCovers.trimmed(whole) else whole
            try { scaledDown(image, px) } finally { if (image !== whole) image.close() }
        }
    }.getOrNull()

    private fun scaledDown(image: SkiaImage, px: Int): ImageBitmap {
        // A very long picture is held to twice the size on its longer side.
        val k = minOf(px.toFloat() / minOf(image.width, image.height), px * 2f / maxOf(image.width, image.height))
        if (k >= 1f) return image.toComposeImageBitmap()
        val w = (image.width * k).roundToInt().coerceAtLeast(1)
        val h = (image.height * k).roundToInt().coerceAtLeast(1)
        val small = Bitmap()
        small.allocPixels(ImageInfo.makeN32(w, h, if (image.imageInfo.isOpaque) ColorAlphaType.OPAQUE else ColorAlphaType.PREMUL))
        small.erase(org.jetbrains.skia.Color.TRANSPARENT)
        org.jetbrains.skia.Canvas(small).use {
            it.drawImageRect(
                image, Rect.makeWH(image.width.toFloat(), image.height.toFloat()), Rect.makeWH(w.toFloat(), h.toFloat()),
                FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR), null, true,
            )
        }
        return small.setImmutable().asComposeImageBitmap()
    }

    /** A `file:` picture's bytes (at most [maxBytes] times four: a photo kept at 1600 px), or null. Blocking. */
    internal fun localBytes(url: String): ByteArray? = runCatching {
        val f = java.io.File(url.removePrefix("file:"))
        if (!f.isFile || f.length() > maxBytes * 4) null else f.readBytes()
    }.getOrNull()

    /** The picture's bytes, or null (not found, too big, a redirect elsewhere, not reachable). Blocking. */
    internal fun fetch(url: String): ByteArray? {
        var target = url.toHttpUrlOrNull() ?: return null
        repeat(MAX_REDIRECTS + 1) {
            http.newCall(Request.Builder().url(target).build()).execute().use { resp ->
                if (resp.isRedirect) {
                    val next = resp.header("Location")?.let(target::resolve)
                    if (next == null || !redirectAllowed(target, next)) return null
                    target = next
                } else {
                    if (!resp.isSuccessful) return null
                    if (resp.body.contentLength() > maxBytes) return null
                    return readAtMost(resp.body.source(), maxBytes)
                }
            }
        }
        return null
    }

    companion object {
        /** Far over any cover or avatar YouTube serves. */
        const val MAX_BYTES = 5L * 1024 * 1024
        /** Decoded covers kept in memory: about 190 tiles, or 770 rows. */
        const val MEMORY_BYTES = 48L * 1024 * 1024
        /** Covers kept on the disk: a few thousand. */
        const val DISK_BYTES = 80L * 1024 * 1024
        private const val MAX_REDIRECTS = 3

        /** The shorter side of an encoded picture (only its header is read), 0 if it isn't one. */
        internal fun sideOf(bytes: ByteArray): Int = runCatching { SkiaImage.makeFromEncoded(bytes).use { minOf(it.width, it.height) } }.getOrDefault(0)

        /** A redirect is followed only to https, on the same host. */
        fun redirectAllowed(from: HttpUrl, to: HttpUrl): Boolean = to.isHttps && to.host.equals(from.host, ignoreCase = true)

        /** All of [source] if it's at most [max] bytes, else null (reading stops just past [max]). */
        internal fun readAtMost(source: BufferedSource, max: Long): ByteArray? {
            val buf = Buffer()
            while (buf.size <= max) {
                if (source.read(buf, 64 * 1024) == -1L) return buf.readByteArray()
            }
            return null
        }
    }
}

val LocalDesktopImageLoader = staticCompositionLocalOf<DesktopImageLoader?> { null }

/** While the window is [hidden] (minimized or in the tray), the covers scrolled past are let go; they come back from the disk. */
@Composable
fun TrimCoversWhenHidden(loader: DesktopImageLoader, hidden: () -> Boolean) {
    LaunchedEffect(loader) { snapshotFlow(hidden).collect { if (it) loader.trim() } }
}

/** Prism's rainbow spectrum badge used in the title bar and tray. */
@Composable
fun PrismLogo(size: Dp = 16.dp, modifier: Modifier = Modifier) {
    val colors = PrismDesktopTheme.colors
    val shapes = PrismDesktopTheme.shapes
    val sweep = remember(colors.spectrum) { colors.spectrum + colors.spectrum.first() }
    Canvas(modifier.size(size).clip(shapes.rounded(4.dp))) {
        drawRect(brush = Brush.sweepGradient(sweep))
    }
}

/**
 * Displays remote artwork when [thumbnail] loads, or a deterministic gradient swatch from
 * [PrismDesktopTheme.colors.placeholderSwatches] while loading / offline / in placeholder views.
 */
@Composable
fun CoverArt(
    thumbnail: String?,
    seedKey: String,
    shape: Shape = PrismDesktopTheme.shapes.smallArt,
    modifier: Modifier = Modifier,
    useSpectrumSwatch: Boolean = false,
    contentDescription: String? = null,
    /** The most the picture is loaded at, for a cover that doesn't need its slot's size (one shown blurred). */
    maxPx: Int = CoverSizes.MAX,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val colors = PrismDesktopTheme.colors
    val loader = LocalDesktopImageLoader.current
    // The picture is loaded at the size of the slot; one that shrinks keeps the larger picture it has.
    var slot by remember { mutableIntStateOf(0) }
    var bitmap by remember(thumbnail) { mutableStateOf<ImageBitmap?>(null) }
    val squareVideo = PrismDesktopTheme.settings.squareVideoCovers

    LaunchedEffect(thumbnail, loader, squareVideo, slot) {
        if (slot == 0) return@LaunchedEffect
        if (!thumbnail.isNullOrBlank() && (thumbnail.startsWith("http") || thumbnail.startsWith("file:")) && loader != null) {
            // The picture shown stays until the new size is in.
            loader.load(thumbnail, squareVideo, slot)?.let { bitmap = it }
        } else bitmap = null
    }

    val brush = remember(seedKey, useSpectrumSwatch, colors) {
        if (useSpectrumSwatch) {
            Brush.sweepGradient(colors.spectrum + colors.spectrum.first())
        } else {
            val palette = colors.placeholderSwatches
            val idx = (seedKey.hashCode().and(0x7fffffff)) % palette.size
            Brush.linearGradient(palette[idx])
        }
    }

    Box(
        modifier.clip(shape).background(brush).onSizeChanged {
            val side = maxOf(it.width, it.height)
            if (side > 0) slot = maxOf(slot, CoverSizes.step(side.coerceAtMost(maxPx)))
        },
    ) {
        bitmap?.let { bmp ->
            Image(
                bitmap = bmp,
                contentDescription = contentDescription,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** Interactive horizontal progress / volume bar. */
@Composable
fun InteractiveBar(
    fraction: Float,
    onChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    trackColor: Color = PrismDesktopTheme.colors.trackUnfilled,
    fillColor: Color? = null,
    useSpectrumFill: Boolean = false,
    barHeight: Dp = 4.dp,
    /** The played part in this brush (the player bar's progress color); before [useSpectrumFill] and [fillColor]. */
    fillBrush: Brush? = null,
    /** A drag only draws the place and calls [onChange] once, on release (seeking); off, at every step (volume). */
    onRelease: Boolean = false,
) {
    val colors = PrismDesktopTheme.colors
    var drag by remember { mutableStateOf<Float?>(null) }
    val change by rememberUpdatedState(onChange)
    Box(
        modifier = modifier
            .height(20.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    if (size.width > 0) change((offset.x / size.width).coerceIn(0f, 1f))
                }
            }
            .pointerInput(onRelease) {
                detectHorizontalDragGestures(
                    onDragEnd = { drag?.let { change(it) }; drag = null },
                    onDragCancel = { drag = null },
                ) { pointer, _ ->
                    pointer.consume()
                    if (size.width > 0) {
                        val at = (pointer.position.x / size.width).coerceIn(0f, 1f)
                        if (onRelease) drag = at else change(at)
                    }
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val h = barHeight.toPx()
            val top = (size.height - h) / 2f
            val radius = CornerRadius(h / 2f, h / 2f)
            drawRoundRect(
                color = trackColor,
                topLeft = Offset(0f, top),
                size = Size(size.width, h),
                cornerRadius = radius,
            )
            val fillW = size.width * (drag ?: fraction).coerceIn(0f, 1f)
            if (fillW > 0f) {
                if (fillBrush != null) {
                    drawRoundRect(brush = fillBrush, topLeft = Offset(0f, top), size = Size(fillW, h), cornerRadius = radius)
                } else if (useSpectrumFill) {
                    drawRoundRect(
                        brush = Brush.horizontalGradient(colors.spectrum, endX = size.width.coerceAtLeast(1f)),
                        topLeft = Offset(0f, top),
                        size = Size(fillW, h),
                        cornerRadius = radius,
                    )
                } else {
                    drawRoundRect(
                        color = fillColor ?: colors.volumeFilled,
                        topLeft = Offset(0f, top),
                        size = Size(fillW, h),
                        cornerRadius = radius,
                    )
                }
            }
        }
    }
}

fun formatTimeMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
