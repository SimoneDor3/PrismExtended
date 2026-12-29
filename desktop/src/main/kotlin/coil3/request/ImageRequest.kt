package coil3.request

/**
 * Desktop stand-in for Coil's ImageRequest, as the shared player and backgrounds build it: what to load ([data]: a web
 * address or a file) and at about what size. Loaded by the desktop's own picture loader (see [coil3.DesktopImages]).
 */
class ImageRequest private constructor(val data: Any?, val sizePx: Int?, private val extra: Map<String, String> = emptyMap()) {
    class Builder(@Suppress("UNUSED_PARAMETER") context: android.content.Context) {
        private var data: Any? = null
        private var size: Int? = null
        private var extra: Map<String, String> = emptyMap()
        fun data(data: Any?): Builder = apply { this.data = data }
        fun size(px: Int): Builder = apply { size = px }
        fun crossfade(@Suppress("UNUSED_PARAMETER") on: Boolean): Builder = this
        /** Makes a request differ from an equal one, so a retry is loaded again. */
        fun memoryCacheKeyExtra(key: String, value: String): Builder = apply { extra = extra + (key to value) }
        fun build(): ImageRequest = ImageRequest(data, size, extra)
    }

    override fun equals(other: Any?): Boolean = other is ImageRequest && other.data == data && other.sizePx == sizePx && other.extra == extra
    override fun hashCode(): Int = (data?.hashCode() ?: 0) * 31 + (sizePx ?: 0) + extra.hashCode()
}

/** Coil's switch for pictures kept on the graphics chip (Android only); nothing to switch on the desktop. */
fun ImageRequest.Builder.allowHardware(@Suppress("UNUSED_PARAMETER") allow: Boolean): ImageRequest.Builder = this

/** What a load gave. */
sealed interface ImageResult
class SuccessResult(val image: coil3.Image) : ImageResult
class ErrorResult(val throwable: Throwable?) : ImageResult
