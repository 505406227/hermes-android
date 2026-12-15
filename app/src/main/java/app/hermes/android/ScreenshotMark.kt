package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.scale
import java.io.File
import java.io.IOException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

internal enum class ScreenshotTool(
    val label: String,
) {
    Oval("圈选"),
    Arrow("箭头"),
    Mask("遮挡"),
}

/** Coordinates are fractions of the upright image, independent of the preview's fit and scale. */
internal data class ScreenshotMark(
    val tool: ScreenshotTool,
    val start: Offset,
    val end: Offset,
) {
    fun draw(
        canvas: Canvas,
        width: Float,
        height: Float,
    ) {
        val x1 = start.x * width
        val y1 = start.y * height
        val x2 = end.x * width
        val y2 = end.y * height
        val left = minOf(x1, x2)
        val top = minOf(y1, y2)
        val right = maxOf(x1, x2)
        val bottom = maxOf(y1, y2)
        if (tool == ScreenshotTool.Mask) {
            canvas.drawRect(floor(left), floor(top), ceil(right), ceil(bottom), Paint().apply { color = Color.BLACK })
            return
        }
        val pen =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(253, 65, 61)
                style = Paint.Style.STROKE
                strokeWidth = (minOf(width, height) * .009f).coerceAtLeast(1f)
                strokeCap = Paint.Cap.ROUND
            }
        if (tool == ScreenshotTool.Oval) {
            canvas.drawOval(left, top, right, bottom, pen)
            return
        }
        val length = hypot(x2 - x1, y2 - y1)
        if (length == 0f) return
        val head = minOf(pen.strokeWidth * 5, length * .45f)
        val dx = (x2 - x1) / length
        val dy = (y2 - y1) / length
        canvas.drawLine(x1, y1, x2, y2, pen)
        canvas.drawLine(x2, y2, x2 - head * (dx + .5f * dy), y2 - head * (dy - .5f * dx), pen)
        canvas.drawLine(x2, y2, x2 - head * (dx - .5f * dy), y2 - head * (dy + .5f * dx), pen)
    }
}

internal fun renderScreenshotCopy(
    context: Context,
    uri: Uri,
    marks: List<ScreenshotMark>,
    target: File,
): String {
    val decoded = loadComposerPreview(context, uri, 3200, editable = true) ?: throw IOException("无法读取原图")
    val image =
        if (decoded.isMutable) {
            decoded
        } else {
            try {
                decoded.copy(Bitmap.Config.ARGB_8888, true) ?: throw IOException("无法创建标注副本")
            } finally {
                decoded.recycle()
            }
        }
    try {
        val canvas = Canvas(image)
        marks.forEach { it.draw(canvas, image.width.toFloat(), image.height.toFloat()) }
        val format = if (image.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG

        fun write(bitmap: Bitmap) {
            target.outputStream().use { if (!bitmap.compress(format, 90, it)) throw IOException("无法保存标注副本") }
        }
        write(image)
        if (target.length() > MAX_COMPOSER_ATTACHMENT_BYTES) {
            val smaller = image.scale(maxOf(1, image.width / 2), maxOf(1, image.height / 2))
            try {
                write(smaller)
            } finally {
                if (smaller !== image) smaller.recycle()
            }
            if (target.length() > MAX_COMPOSER_ATTACHMENT_BYTES) throw AttachmentTooLarge()
        }
        return if (format == Bitmap.CompressFormat.PNG) "image/png" else "image/jpeg"
    } finally {
        image.recycle()
    }
}
