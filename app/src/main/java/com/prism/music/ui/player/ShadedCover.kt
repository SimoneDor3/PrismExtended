package com.prism.music.ui.player

import android.graphics.BitmapShader
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.PorterDuff
import android.graphics.Shader
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb

/**
 * [cover], filling what's drawn with it and [zoom] times enlarged, and its darkening (places down it and how dark there) as
 * one brush, so it fades with no picture of the two first ([FullArtworkBlurBackdrop], 1.9.1). The Windows app has a stand-in.
 */
internal fun shadedCover(cover: ImageBitmap, darkening: List<Pair<Float, Float>>, zoom: Float): Brush? = object : ShaderBrush() {
    private val bitmap = cover.asAndroidBitmap()

    override fun createShader(size: Size): Shader {
        val k = maxOf(size.width / bitmap.width, size.height / bitmap.height) * zoom
        val picture = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        picture.setLocalMatrix(Matrix().apply { setScale(k, k); postTranslate((size.width - bitmap.width * k) / 2f, (size.height - bitmap.height * k) / 2f) })
        val dark = LinearGradient(
            0f, 0f, 0f, size.height, darkening.map { Color.Black.copy(alpha = it.second).toArgb() }.toIntArray(), darkening.map { it.first }.toFloatArray(), Shader.TileMode.CLAMP,
        )
        return ComposeShader(picture, dark, PorterDuff.Mode.SRC_OVER)
    }
}
