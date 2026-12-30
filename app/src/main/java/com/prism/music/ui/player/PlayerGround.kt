package com.prism.music.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest
import com.prism.music.data.prefs.AppSettings
import com.prism.music.data.prefs.LyricsBackground
import com.prism.music.data.prefs.PlayerBackground

/**
 * Whether the player has a use for the cover's blurred copy: [PlayerGround] with [bg] (as itself, or behind the lyrics
 * and the queue), or the lyrics page's own background [lyrics].
 */
internal fun showsCoverBlur(bg: PlayerBackground, lyrics: LyricsBackground): Boolean =
    bg == PlayerBackground.MESH || bg == PlayerBackground.BLUR || bg == PlayerBackground.APPEARANCE || bg == PlayerBackground.WHITE ||
        lyrics == LyricsBackground.BLUR || lyrics == LyricsBackground.CANVAS

/**
 * The full player's background as the listener's Look has it ([bg], resolved), for this phone's player and the other
 * device's (1.9.1). [fullBlur]: how far the lyrics or the queue are open (0 … 1). [seam]: where a full-bleed cover ends.
 */
@Composable
internal fun PlayerGround(
    bg: PlayerBackground, settings: AppSettings, wide: Boolean, covered: Boolean,
    mesh: ArtworkMesh?, coverGradient: CoverGradient?, blurImage: ImageBitmap?, sharpImage: ImageBitmap?, fullBlur: Float, seam: Dp,
) {
    when (bg) {
        PlayerBackground.MESH -> {
            if (fullBlur < 1f) ArtworkMeshBackdrop(
                mesh, seam = seam, alpha = { 1f - fullBlur },
                // Held still under a sheet, like everything else that moves here: where it is, not back at rest (#547).
                speed = settings.meshSpeed, held = covered, intensity = settings.meshIntensity, blur = settings.player.blur,
            )
            if (fullBlur > 0f) FullArtworkBlurBackdrop(blurImage, alpha = fullBlur)
        }
        // "Show background" lifts the darkening: about as before at its default, down to a light veil at full.
        PlayerBackground.BLUR -> {
            FullArtworkBlurBackdrop(sharpImage ?: blurImage, scrim = 1.3f - 0.95f * settings.player.backdropShow.coerceAtLeast(0f))
            // #309: below 0 the slider darkens on, to black at its start.
            backdropBlackout(settings.player.backdropShow).takeIf { it > 0f }?.let { Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = it))) }
        }
        PlayerBackground.APPEARANCE -> {
            AppearanceBackdrop(settings.player.backdropShow.coerceAtLeast(0f))
            backdropBlackout(settings.player.backdropShow).takeIf { it > 0f }?.let { Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = it))) }
            if (fullBlur > 0f) FullArtworkBlurBackdrop(blurImage, alpha = fullBlur)
        }
        PlayerBackground.THEME -> ThemeBackdrop()
        PlayerBackground.BLACK -> Box(Modifier.fillMaxSize().background(Color.Black))
        // #320: white, the type dark ([PlayerInk]); the lyrics and the queue fade to the dark blurred cover as the
        // mesh does. A wide player keeps the mesh (its two panes are drawn for a dark ground).
        PlayerBackground.WHITE -> if (wide) ArtworkMeshBackdrop(mesh, speed = 0f, intensity = settings.meshIntensity, blur = settings.player.blur) else {
            Box(Modifier.fillMaxSize().background(PlayerWhiteBackdrop))
            if (fullBlur > 0f) FullArtworkBlurBackdrop(blurImage, alpha = fullBlur)
        }
        // #232 ("not blurry at all"): the lyrics and the queue stay on the gradient, a little darker under their lines.
        PlayerBackground.GRADIENT -> {
            CoverGradientBackdrop(coverGradient, settings.view.gradientDepth)
            if (fullBlur > 0f) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f * fullBlur)))
        }
        // I125 (#682): the cover's main color in lighter and darker shades, nothing blurred.
        PlayerBackground.ONE_COLOR -> {
            CoverGradientBackdrop(coverGradient?.oneColor(), settings.view.gradientDepth)
            if (fullBlur > 0f) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f * fullBlur)))
        }
        PlayerBackground.FOLLOW_PHONE -> {} // resolved to Black or White above
    }
}

/**
 * The full-bleed cover (Edge to edge at the top): the picture across the player's top, [height] tall, fading out over its
 * last [fade]. "Whole cover" ([fit], #175): the square cover isn't cropped to the banner's shape; it sits whole on a
 * blurred, cropped copy of itself that fills the rest. [last]: the last song's picture, under the new one until it's in (#244).
 */
@Composable
internal fun FullBleedCover(
    artUrl: String?, artRequest: ImageRequest, last: ImageRequest?, fit: Boolean, fade: Float, height: Dp, alpha: () -> Float,
    onState: (AsyncImagePainter.State) -> Unit,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(height)
            .graphicsLayer {
                this.alpha = alpha()
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .drawWithContent {
                drawContent()
                drawRect(
                    Brush.verticalGradient(listOf(Color.Black, Color.Transparent), startY = size.height * (1f - fade), endY = size.height),
                    blendMode = BlendMode.DstIn,
                )
            },
    ) {
        val scale = if (fit) ContentScale.Fit else ContentScale.Crop
        // Prism's own software frost of the cover, so it's soft below Android 12 too.
        val frost = if (fit) com.prism.music.ui.components.rememberFrost(artUrl) else null
        if (frost != null) androidx.compose.foundation.Image(
            frost.image, null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize().graphicsLayer { this.alpha = 0.8f },
        )
        last?.takeIf { it != artRequest }?.let { AsyncImage(it, null, contentScale = scale, modifier = Modifier.matchParentSize()) }
        AsyncImage(artRequest, null, contentScale = scale, onState = onState, modifier = Modifier.matchParentSize())
    }
}
