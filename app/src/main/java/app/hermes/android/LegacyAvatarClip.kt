@file:Suppress("DEPRECATION")

package app.hermes.android

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Movie
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.os.SystemClock
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

/** API 26–27 only. Decode on a worker and keep a single small compositing surface. */
private class LegacyAvatarClip(
    file: File,
    input: RandomAccessFile,
) {
    private val movie: Movie?
    private val webp: WebpFrames?
    private val surface: Bitmap
    private val canvas: Canvas
    private val erase = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var index = 0
    private val started = SystemClock.uptimeMillis()

    init {
        val width: Int
        val height: Int
        if (file.extension == "gif") {
            input.seek(6)
            width = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
            height = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
            require(width in 1..MAX_CLIP_SIDE && height in 1..MAX_CLIP_SIDE)
            movie = requireNotNull(Movie.decodeFile(file.absolutePath))
            require(movie.width() == width && movie.height() == height && movie.duration() > 0)
            webp = null
        } else {
            movie = null
            webp = WebpFrames(input, MAX_CLIP_SIDE)
            width = webp.width
            height = webp.height
        }
        val scale = minOf(1f, 256f / maxOf(width, height))
        val w = maxOf(1, (width * scale).toInt())
        val h = maxOf(1, (height * scale).toInt())
        surface = createBitmap(w, h)
        canvas = Canvas(surface).apply { scale(w.toFloat() / width, h.toFloat() / height) }
    }

    fun next(): Pair<Bitmap, Long> {
        if (movie != null) {
            surface.eraseColor(Color.TRANSPARENT)
            val elapsed = if (index == 0) 0L else SystemClock.uptimeMillis() - started
            movie.setTime((elapsed % movie.duration()).toInt())
            movie.draw(canvas, 0f, 0f)
            index++
            return surface.copy(Bitmap.Config.ARGB_8888, false) to 40L
        }
        val stream = requireNotNull(webp)
        if (index == 0) surface.eraseColor(Color.TRANSPARENT)
        val frame = stream.frames[index]
        val data = stream.still(frame)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        require(options.outWidth == frame.width && options.outHeight == frame.height)
        options.inJustDecodeBounds = false
        while (maxOf(frame.width, frame.height) / options.inSampleSize.coerceAtLeast(1) > 512) {
            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
        }
        val pixels = requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, options))
        val area = Rect(frame.left, frame.top, frame.left + frame.width, frame.top + frame.height)
        if (frame.replace) canvas.drawRect(area, erase)
        canvas.drawBitmap(pixels, null, area, paint)
        pixels.recycle()
        val copy = surface.copy(Bitmap.Config.ARGB_8888, false)
        if (frame.clearAfter) canvas.drawRect(area, erase)
        index = (index + 1) % stream.frames.size
        return copy to frame.delayMillis
    }
}

internal fun legacyClipCover(file: File): ByteArray =
    RandomAccessFile(file, "r").use { input ->
        avatarPng(LegacyAvatarClip(file, input).next().first)
    }

internal suspend fun playLegacyClip(
    file: File,
    display: (Bitmap) -> Unit,
) = withContext(Dispatchers.IO) {
    RandomAccessFile(file, "r").use { input ->
        val clip = LegacyAvatarClip(file, input)
        while (currentCoroutineContext().isActive) {
            val (image, duration) = clip.next()
            withContext(Dispatchers.Main.immediate) { display(image) }
            delay(duration)
        }
    }
}
