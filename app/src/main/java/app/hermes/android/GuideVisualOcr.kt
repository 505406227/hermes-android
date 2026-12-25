package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Short labels are especially sensitive to size. Batch several views into one recognizer call. */
private class OcrInput(
    source: Bitmap,
    private val hasVisibleEditable: Boolean = false,
) {
    val width = source.width
    val height = source.height
    private val strips = mutableListOf<Rect>()
    val bitmap: Bitmap

    init {
        if (width <= 640 && height <= 320) {
            val scales = listOf(1f, 0.9f, 1.18f, 1.5f, 1.75f)
            val maxWidth = (scales.max() * width).roundToInt() + 44
            var top = 24
            for (scale in scales) {
                val w = (width * scale).roundToInt()
                val h = (height * scale).roundToInt()
                if (w < 32 || h < 32) continue
                val left = (maxWidth - w) / 2
                strips.add(Rect(left, top, left + w, top + h))
                top += h + 60
            }
            bitmap = Bitmap.createBitmap(maxWidth, top, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            for (rect in strips) canvas.drawBitmap(source, null, rect, paint)
        } else {
            strips.add(Rect(0, 0, width, height))
            bitmap = source.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    fun read(result: Text): List<GuideVisualHit>? {
        val lines = result.textBlocks.flatMap { it.lines }
        if (unsafeVisualText(lines.map { it.text }, hasVisibleEditable)) return null
        val frames =
            strips.map { area ->
                lines.mapNotNull { line ->
                    val bounds = line.boundingBox?.takeIf { area.contains(it) } ?: return@mapNotNull null
                    val value = line.text.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null

                    fun x(pixel: Int) = ((pixel - area.left) * width.toFloat() / area.width()).roundToInt()

                    fun y(pixel: Int) = ((pixel - area.top) * height.toFloat() / area.height()).roundToInt()
                    val box = GuideVisualBox(x(bounds.left), y(bounds.top), x(bounds.right), y(bounds.bottom))
                    val complete = box.left > 2 && box.top > 2 && box.right < width - 2 && box.bottom < height - 2
                    if (box.valid) GuideVisualHit(value, box, complete) to line.confidence else null
                }
            }
        val first = frames.firstOrNull { it.isNotEmpty() } ?: return emptyList()
        if (strips.size == 1 || first.size != 1 || frames.any { it.size > 1 }) return first.map { it.first }
        val variants = frames.mapNotNull { it.singleOrNull() }
        return listOf(compareVisualReadings(variants))
    }
}

/**
 * ML Kit does not expose cancellation of an in-flight recognition. Give it its own local crop,
 * release that crop on completion even for a cancelled caller, and never deliver a late result.
 */
internal suspend fun Bitmap.readVisualLines(hasVisibleEditable: Boolean = false): List<GuideVisualHit>? =
    withTimeoutOrNull(12_000L) {
        withContext(Dispatchers.Default) {
            val batch = OcrInput(this@readVisualLines, hasVisibleEditable)
            val input = batch.bitmap
            val recognizer =
                try {
                    TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                } catch (failure: RuntimeException) {
                    input.recycle()
                    throw failure
                }

            fun release() {
                input.recycle()
                try {
                    recognizer.close()
                } catch (_: RuntimeException) {
                }
            }
            suspendCancellableCoroutine<List<GuideVisualHit>?> { waiting ->
                try {
                    recognizer
                        .process(InputImage.fromBitmap(input, 0))
                        .addOnCompleteListener(Dispatchers.Default.asExecutor()) { task ->
                            try {
                                if (waiting.isActive) {
                                    val lines =
                                        try {
                                            if (task.isSuccessful) task.result?.let(batch::read) else null
                                        } catch (_: RuntimeException) {
                                            null
                                        }
                                    waiting.resume(lines)
                                }
                            } finally {
                                release()
                            }
                        }
                } catch (cancelled: CancellationException) {
                    release()
                    throw cancelled
                } catch (_: RuntimeException) {
                    release()
                    waiting.resume(null)
                }
            }
        }
    }
