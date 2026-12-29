package com.prism.music.ui.player

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap

/** The phone's one-brush cover (Android's shaders, for a phone's graphics memory): none here, it fades as one layer. */
@Suppress("UNUSED_PARAMETER")
internal fun shadedCover(cover: ImageBitmap, darkening: List<Pair<Float, Float>>, zoom: Float): Brush? = null
