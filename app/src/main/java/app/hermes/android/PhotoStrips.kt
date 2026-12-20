package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import androidx.compose.ui.unit.IntSize
import java.io.Closeable
import java.io.InputStream
import java.nio.ByteBuffer

/** Device-granted images and already-authorized library bytes only. */
internal class PhotoPixels private constructor(
    private val stream: () -> InputStream,
    private val source: () -> ImageDecoder.Source,
) {
    companion object {
        fun local(
            context: Context,
            uri: Uri,
        ): PhotoPixels {
            require(isLocalOnlyAttachmentUri(uri))
            return PhotoPixels(
                { requireNotNull(context.contentResolver.openInputStream(uri)) },
                { ImageDecoder.createSource(context.contentResolver, uri) },
            )
        }

        fun fromLibrary(bytes: ByteArray) =
            PhotoPixels(
                { bytes.inputStream() },
                { ImageDecoder.createSource(ByteBuffer.wrap(bytes)) },
            )
    }

    fun open(): PhotoStrips {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        stream().use { BitmapFactory.decodeStream(it, null, bounds) }
        val width = bounds.outWidth
        val height = bounds.outHeight
        require(width in 1..262_144 && height in 1..262_144)
        if (longPhoto(width, height) || longPhoto(height, width)) {
            val orientation =
                try {
                    stream().use {
                        ExifInterface(
                            it,
                        ).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL,
                        )
                    }
                } catch (_: java.io.IOException) {
                    ExifInterface.ORIENTATION_NORMAL
                }
            val size = if (orientation in 5..8) IntSize(height, width) else IntSize(width, height)
            if (longPhoto(size.width, size.height)) {
                val decoder =
                    try {
                        stream().use { BitmapRegionDecoder.newInstance(it) }
                    } catch (_: java.io.IOException) {
                        null
                    }
                if (decoder != null) {
                    if (decoder.width == width &&
                        decoder.height == height
                    ) {
                        return PhotoStrips(size, decoder, orientation)
                    }
                    decoder.recycle()
                }
            }
        }
        val bitmap =
            ImageDecoder.decodeBitmap(source()) { decoder, info, _ ->
                val (w, h) = photoTargetDimensions(info.size.width, info.size.height, 4_000_000, 4096)
                decoder.setTargetSize(w, h)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setOnPartialImageListener { false }
            }
        return PhotoStrips(IntSize(bitmap.width, bitmap.height), still = bitmap)
    }
}

/** Keep one descriptor per open page. Only the strips near the visible paragraph are decoded. */
internal class PhotoStrips(
    val size: IntSize,
    private val decoder: BitmapRegionDecoder? = null,
    private val orientation: Int = 1,
    private val still: Bitmap? = null,
) : Closeable {
    private val sample = generateSequence(1) { it * 2 }.first { size.width / it <= 2048 }
    val stripHeight = if (decoder == null) size.height else minOf(size.height, 768 * sample)

    @Synchronized
    fun read(index: Int): Bitmap {
        still?.let { return it }
        val reader = requireNotNull(decoder)
        val start = index * stripHeight
        val end = minOf(start + stripHeight, size.height)
        val bounds =
            when (orientation) {
                3, 4 -> Rect(0, size.height - end, size.width, size.height - start)
                5, 6 -> Rect(start, 0, end, size.width)
                7, 8 -> Rect(size.height - end, 0, size.height - start, size.width)
                else -> Rect(0, start, size.width, end)
            }
        val image =
            requireNotNull(
                reader.decodeRegion(
                    bounds,
                    BitmapFactory.Options().apply {
                        inSampleSize =
                            sample
                    },
                ),
            )
        if (orientation !in 2..8) return image
        val transform =
            Matrix().apply {
                when (orientation) {
                    3, 4 -> setRotate(180f)
                    5, 6 -> setRotate(90f)
                    7, 8 -> setRotate(-90f)
                }
                if (orientation == 2 ||
                    orientation == 4 ||
                    orientation == 5 ||
                    orientation == 7
                ) {
                    postScale(-1f, 1f)
                }
            }
        return Bitmap.createBitmap(image, 0, 0, image.width, image.height, transform, true).also {
            if (it !== image) image.recycle()
        }
    }

    @Synchronized
    override fun close() {
        decoder?.recycle()
    }
}
