package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.scale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import android.graphics.Color as Pixel

@Composable
internal fun ReadingDensity(content: @Composable () -> Unit) {
    val base = LocalDensity.current
    val scale = LocalHermesAppearance.current.reading.size.factor
    val adjusted =
        remember(base, scale) {
            if (scale == 1f) base else Density(base.density, base.fontScale * scale)
        }
    CompositionLocalProvider(LocalDensity provides adjusted, content = content)
}

@Composable
internal fun Modifier.readingWallpaper(
    area: WallArea,
    style: ReadingStyle = LocalHermesAppearance.current.reading,
    preview: Boolean = false,
    pending: PendingWallpaper? = null,
): Modifier {
    if ((!preview && !style.shows(area)) || style.wall == WallKind.Plain) return this
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.surface.luminance() < 0.4f
    val opacity = (style.opacity / 100f) * if (dark) (1f - style.dim / 100f) else 1f
    if (opacity == 0f) return this
    val picture = if (style.wall == WallKind.Photo) rememberWallPhoto(style.image, style.blur, pending) else null
    return drawWithCache {
        val radius = size.maxDimension.coerceAtLeast(1f)
        val mist =
            Brush.radialGradient(
                colors = listOf(scheme.tertiary, scheme.primary.copy(alpha = 0f)),
                center = Offset(size.width * .12f, size.height * .16f),
                radius = radius * .68f,
            )
        val light =
            Brush.radialGradient(
                colors = listOf(scheme.primary, scheme.secondary.copy(alpha = 0f)),
                center = Offset(size.width * .95f, size.height * .8f),
                radius = radius * .74f,
            )
        val target = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1))
        val crop = picture?.let { wallCrop(it.width, it.height, target.width, target.height, style) }
        onDrawBehind {
            when {
                style.wall == WallKind.Plain -> Unit
                style.wall == WallKind.Mist -> {
                    drawRect(mist, alpha = opacity)
                    drawRect(light, alpha = opacity)
                }
                style.wall == WallKind.Photo ->
                    if (picture != null && crop != null) {
                        drawImage(
                            picture,
                            srcOffset = IntOffset(crop.x, crop.y),
                            srcSize = IntSize(crop.width, crop.height),
                            dstSize = target,
                            alpha = opacity,
                            filterQuality = FilterQuality.Medium,
                        )
                    }
            }
        }
    }
}

@Composable
private fun rememberWallPhoto(
    id: String,
    blur: Int,
    pending: PendingWallpaper?,
): ImageBitmap? {
    val context = LocalContext.current.applicationContext
    // A new state holder prevents the previous image flashing during a change of selection.
    return key(context, id, blur, pending) {
        val image by produceState<ImageBitmap?>(null) {
            value =
                withContext(Dispatchers.IO) {
                    runCatching {
                        context
                            .wallpaperImages()
                            .bitmap(id, pending)
                            ?.soften(blur)
                            ?.asImageBitmap()
                    }.getOrNull()
                }
        }
        image
    }
}

/** Blur only the reduced preview on a worker. Crop changes reuse the pixels even on API 26. */
private fun Bitmap.soften(strength: Int): Bitmap {
    if (strength == 0) return this
    val ratio = minOf(1f, 360f / maxOf(width, height))
    val w = (width * ratio).roundToInt().coerceAtLeast(1)
    val h = (height * ratio).roundToInt().coerceAtLeast(1)
    val pixels = IntArray(w * h)
    val temp = IntArray(pixels.size)
    val sample = scale(w, h)
    sample.getPixels(pixels, 0, w, 0, 0, w, h)
    if (sample !== this) sample.recycle()
    recycle()
    val radius = strength * 2 - 1
    repeat(2) {
        blurRows(pixels, temp, w, h, radius)
        blurRows(temp, pixels, h, w, radius)
    }
    return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
}

// Transpose as we write so both axes can share the same sliding window.
private fun blurRows(
    source: IntArray,
    dest: IntArray,
    width: Int,
    height: Int,
    radius: Int,
) {
    val count = radius * 2 + 1
    repeat(height) { y ->
        val offset = y * width
        var r = 0
        var g = 0
        var b = 0
        for (x in -radius..radius) {
            val color = source[offset + x.coerceIn(0, width - 1)]
            r += Pixel.red(color)
            g += Pixel.green(color)
            b += Pixel.blue(color)
        }
        repeat(width) { x ->
            dest[x * height + y] = Pixel.rgb(r / count, g / count, b / count)
            val first = source[offset + maxOf(x - radius, 0)]
            val last = source[offset + minOf(x + radius + 1, width - 1)]
            r += Pixel.red(last) - Pixel.red(first)
            g += Pixel.green(last) - Pixel.green(first)
            b += Pixel.blue(last) - Pixel.blue(first)
        }
    }
}
