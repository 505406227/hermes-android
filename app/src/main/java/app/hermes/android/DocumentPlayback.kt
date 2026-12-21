package app.hermes.android

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import kotlin.math.roundToInt

/** Message identity, not text alone: two copies of a game must not share a save. */
internal data class PreviewMessage(
    val id: String,
    val fresh: Boolean = false,
    val latest: Boolean = false,
    val typing: State<Boolean>? = null,
)

internal val LocalPreviewMessage = compositionLocalOf<PreviewMessage?> { null }
internal val LocalPreviewBook = staticCompositionLocalOf<PreviewBook?> { null }
internal val LocalGroupTyping = compositionLocalOf<State<Boolean>?> { null }

internal fun previewId(
    account: String,
    message: String,
    part: Int,
    offset: Int,
    source: String,
): String = phoneTextDigest("page:${account.length}:$account:${message.length}:$message:$part:$offset:${phoneTextDigest(source)}")

internal data class PreviewDimensions(val width: Int, val height: Int) {
    fun inlineHeight(widthDp: Float, screenHeightDp: Float): Float =
        (widthDp * height / width).coerceIn(148f, (screenHeightDp * 1.8f).coerceIn(360f, 1800f))

    companion object {
        private val pattern = Regex("""hermes-size:([1-9][0-9]{0,4}):([1-9][0-9]{0,7})""")

        fun parse(title: String?): PreviewDimensions? {
            val values = pattern.matchEntire(title ?: return null)?.groupValues ?: return null
            return PreviewDimensions(values[1].toInt(), values[2].toInt())
        }
    }
}

/** A compositor can return its initial clear buffer before the texture has arrived. */
internal fun Bitmap.awaitingPixels(): Boolean {
    if (config == Bitmap.Config.HARDWARE || width == 0 || height == 0) return false
    for (y in 0 until height step maxOf(1, height / 24)) {
        for (x in 0 until width step maxOf(1, width / 24)) {
            val pixel = getPixel(x, y)
            if (pixel ushr 24 != 0 && pixel != android.graphics.Color.WHITE) return false
        }
    }
    return true
}

internal data class PreviewCover(val bitmap: Bitmap, val size: PreviewDimensions?)

/** Activity/account scoped. Only still images enter this cache. No Gecko session or transcript text. */
internal class PreviewBook(val owner: String) {
    // A lazy list can discard and recreate a row while it is still the most recent reply.
    // Keep the one-time start separate from the evictable bitmap and from composition lifetime.
    private val presented = LinkedHashSet<String>()

    fun wasPresented(id: String): Boolean = id in presented

    fun markPresented(id: String) {
        presented.add(id)
        if (presented.size > 256) presented.remove(presented.first())
    }

    private val covers =
        object : LruCache<String, PreviewCover>(12 * 1024 * 1024) {
            override fun sizeOf(key: String, value: PreviewCover) = value.bitmap.allocationByteCount
        }

    fun cover(id: String): PreviewCover? = covers[id]

    fun remember(id: String, image: Bitmap, size: PreviewDimensions?): PreviewCover {
        val scale = minOf(1f, 960f / image.width, 1440f / image.height)
        val still = if (scale < 1f) {
            Bitmap.createScaledBitmap(image, (image.width * scale).roundToInt().coerceAtLeast(1),
                (image.height * scale).roundToInt().coerceAtLeast(1), true)
        } else {
            image
        }
        return PreviewCover(still, size).also { covers.put(id, it) }
    }
}

internal enum class InlinePlayback {
    Auto, Manual, Still;

    fun update(
        visible: Boolean?,
        foreground: Boolean,
        latest: Boolean,
        typing: Boolean,
        reducedMotion: Boolean,
    ): InlinePlayback =
        when {
            !foreground || visible == false || typing -> Still
            this == Auto && (!latest || reducedMotion) -> Still
            else -> this
        }
}
