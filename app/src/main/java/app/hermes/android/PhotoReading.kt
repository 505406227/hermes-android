package app.hermes.android

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.unit.IntSize
import kotlin.math.ceil
import kotlin.math.floor

/** Fractions refer to the original image, so changing the window does not change the sentence in view. */
internal data class PhotoPosition(
    val x: Float = .5f,
    val y: Float = .5f,
    val zoom: Float = 1f,
)

internal class PhotoPositions {
    private val recent = LinkedHashMap<String, PhotoPosition>(16, .75f, true)

    fun get(
        id: String,
        tall: Boolean,
    ): PhotoPosition = recent[id] ?: PhotoPosition(y = if (tall) 0f else .5f)

    fun save(
        id: String,
        position: PhotoPosition,
    ) {
        recent[id] = position
        if (recent.size > 80) recent.remove(recent.keys.first())
    }
}

internal fun longPhoto(
    width: Int,
    height: Int,
) = width > 0 && height.toLong() >= width * 2L

internal class PhotoFrame(
    val source: IntSize,
    val window: IntSize,
    position: PhotoPosition,
) {
    init {
        require(source.width > 0 && source.height > 0 && window.width > 0 && window.height > 0)
    }

    val tall = longPhoto(source.width, source.height)
    val zoom = position.zoom.coerceIn(1f, 4f)
    private val baseWidth = window.width.toFloat() / source.width
    private val unit =
        (
            if (tall) {
                minOf(baseWidth, 8f)
            } else {
                minOf(
                    baseWidth,
                    window.height.toFloat() / source.height,
                )
            }
        ) *
            zoom
    val width = source.width * unit
    val height = source.height * unit
    val left = origin(window.width, width, position.x)
    val top = origin(window.height, height, position.y)
    val scrollRange = (height - window.height).coerceAtLeast(0f)

    private fun origin(
        view: Int,
        extent: Float,
        fraction: Float,
    ): Float =
        if (extent <=
            view
        ) {
            (view - extent) * .5f
        } else {
            (view * .5f - extent * fraction).coerceIn(view - extent, 0f)
        }

    private fun centre(
        view: Int,
        extent: Float,
        offset: Float,
    ): Float =
        if (extent <=
            view
        ) {
            .5f
        } else {
            ((view * .5f - offset) / extent).coerceIn(
                view * .5f / extent,
                1f - view * .5f / extent,
            )
        }

    fun transform(
        centroid: Offset,
        scale: Float,
        pan: Offset = Offset.Zero,
    ): PhotoPosition {
        val middle = Offset(window.width * .5f, window.height * .5f)
        val focus =
            if (centroid.isSpecified &&
                centroid.x.isFinite() &&
                centroid.y.isFinite()
            ) {
                centroid
            } else {
                middle
            }
        val nextZoom = if (scale.isFinite() && scale > 0f) (zoom * scale).coerceIn(1f, 4f) else zoom
        val factor = nextZoom / zoom
        val x = focus.x + pan.x + (left - focus.x) * factor
        val y = focus.y + pan.y + (top - focus.y) * factor
        return PhotoPosition(
            centre(window.width, width * factor, x),
            centre(
                window.height,
                height * factor,
                y,
            ),
            nextZoom,
        )
    }

    fun visibleStrips(strip: Int): IntRange {
        require(strip > 0)
        val end = (source.height - 1) / strip
        val first = floor(-top / unit / strip).toInt().coerceIn(0, end)
        val last = (ceil((window.height - top) / unit / strip).toInt() - 1).coerceIn(first, end)
        return maxOf(0, first - 1)..minOf(end, last + 1)
    }

    fun y(sourceY: Int) = top + unit * sourceY
}
