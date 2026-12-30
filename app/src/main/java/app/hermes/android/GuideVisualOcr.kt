package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.math.roundToInt

internal const val CAPTURE_LOG_TAG = "ScreenGuideCapture"
internal const val MAX_OCR_LONG_SIDE = MAX_PHONE_VIEW_LONG_SIDE

internal sealed interface VisualOcrOutcome {
    data class Lines(
        val hits: List<GuideVisualHit>,
    ) : VisualOcrOutcome

    data class Failed(
        val reason: String,
    ) : VisualOcrOutcome
}

internal fun computeOcrInputSize(
    width: Int,
    height: Int,
    maxLongSide: Int = MAX_OCR_LONG_SIDE,
): Pair<Int, Int> {
    if (width <= 0 || height <= 0 || maxLongSide <= 0) return width to height
    val longSide = maxOf(width, height)
    if (longSide <= maxLongSide) return width to height
    val scale = maxLongSide.toFloat() / longSide.toFloat()
    return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
}

private class ManagedRecognizer(
    val client: TextRecognizer,
    var inFlight: Int = 0,
    var retired: Boolean = false,
)

private val recognizerLock = Any()
private var cachedChineseRecognizer: ManagedRecognizer? = null

private fun acquireChineseRecognizer(): ManagedRecognizer =
    synchronized(recognizerLock) {
        val current = cachedChineseRecognizer
        if (current != null && !current.retired) {
            current.inFlight += 1
            return current
        }
        val created =
            ManagedRecognizer(
                client = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()),
                inFlight = 1,
            )
        cachedChineseRecognizer = created
        created
    }

private fun releaseChineseRecognizer(
    handle: ManagedRecognizer,
    retire: Boolean,
) {
    val toClose =
        synchronized(recognizerLock) {
            if (retire) {
                handle.retired = true
                if (cachedChineseRecognizer === handle) {
                    cachedChineseRecognizer = null
                }
            }
            handle.inFlight = (handle.inFlight - 1).coerceAtLeast(0)
            if (handle.retired && handle.inFlight == 0) handle.client else null
        }
    if (toClose != null) {
        runCatching { toClose.close() }
    }
}

/** Short labels are especially sensitive to size. Batch several views into one recognizer call. */
private class OcrInput(
    source: Bitmap,
    private val hasVisibleEditable: Boolean = false,
    private val maxLongSide: Int = MAX_OCR_LONG_SIDE,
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
            val (scaledW, scaledH) = computeOcrInputSize(width, height, maxLongSide)
            if (scaledW != width || scaledH != height) {
                val scaled = Bitmap.createScaledBitmap(source, scaledW, scaledH, true)
                bitmap =
                    if (scaled.config == Bitmap.Config.ARGB_8888 && scaled !== source) {
                        scaled
                    } else {
                        try {
                            checkNotNull(scaled.copy(Bitmap.Config.ARGB_8888, false))
                        } finally {
                            if (scaled !== source) scaled.recycle()
                        }
                    }
                strips.add(Rect(0, 0, scaledW, scaledH))
            } else {
                bitmap = checkNotNull(source.copy(Bitmap.Config.ARGB_8888, false))
                strips.add(Rect(0, 0, width, height))
            }
        }
    }

    fun read(result: Text): VisualOcrOutcome {
        val lines = result.textBlocks.flatMap { it.lines }
        if (unsafeVisualText(lines.map { it.text }, hasVisibleEditable)) {
            return VisualOcrOutcome.Failed("unsafe_visual_text")
        }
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
        val first = frames.firstOrNull { it.isNotEmpty() } ?: return VisualOcrOutcome.Lines(emptyList())
        if (strips.size == 1 || first.size != 1 || frames.any { it.size > 1 }) {
            return VisualOcrOutcome.Lines(first.map { it.first })
        }
        val variants = frames.mapNotNull { it.singleOrNull() }
        return VisualOcrOutcome.Lines(listOf(compareVisualReadings(variants)))
    }
}

/**
 * ML Kit does not expose cancellation of an in-flight recognition. Give it its own local crop,
 * release that crop and recognizer lease on completion even for a cancelled caller, and never
 * deliver a late result.
 */
internal suspend fun Bitmap.readVisualLinesDetailed(
    hasVisibleEditable: Boolean = false,
    timeoutMs: Long = 28_000L,
    maxLongSide: Int = MAX_OCR_LONG_SIDE,
): VisualOcrOutcome {
    val startMs = SystemClock.uptimeMillis()
    val origW = width
    val origH = height
    val inputW = AtomicInteger(0)
    val inputH = AtomicInteger(0)
    val outcome =
        withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Default) {
                val batch = OcrInput(this@readVisualLinesDetailed, hasVisibleEditable, maxLongSide)
                val input = batch.bitmap
                inputW.set(input.width)
                inputH.set(input.height)
                val handle =
                    try {
                        currentCoroutineContext().ensureActive()
                        acquireChineseRecognizer()
                    } catch (cancelled: CancellationException) {
                        input.recycle()
                        throw cancelled
                    } catch (failure: RuntimeException) {
                        input.recycle()
                        Log.w(
                            CAPTURE_LOG_TAG,
                            "ocr_client_error stage=create errorType=${failure.javaClass.simpleName} " +
                                "elapsedMs=${SystemClock.uptimeMillis() - startMs} size=${origW}x$origH " +
                                "input=${inputW.get()}x${inputH.get()}",
                        )
                        return@withContext VisualOcrOutcome.Failed("ocr_client_error")
                    }
                val released = AtomicBoolean(false)
                val processStarted = AtomicBoolean(false)

                fun release(retire: Boolean) {
                    if (!released.compareAndSet(false, true)) return
                    input.recycle()
                    releaseChineseRecognizer(handle, retire)
                }
                try {
                    suspendCancellableCoroutine<VisualOcrOutcome> { waiting ->
                        try {
                            val task = handle.client.process(InputImage.fromBitmap(input, 0))
                            processStarted.set(true)
                            task.addOnCompleteListener(Dispatchers.Default.asExecutor()) { completed ->
                                var retire = false
                                try {
                                    if (!completed.isSuccessful) {
                                        retire = true
                                        val errType = completed.exception?.javaClass?.simpleName ?: "none"
                                        Log.w(
                                            CAPTURE_LOG_TAG,
                                            "ocr_task_failed errorType=$errType " +
                                                "elapsedMs=${SystemClock.uptimeMillis() - startMs} " +
                                                "size=${origW}x$origH input=${inputW.get()}x${inputH.get()}",
                                        )
                                        if (waiting.isActive) {
                                            waiting.resume(VisualOcrOutcome.Failed("ocr_task_failed"))
                                        }
                                    } else if (waiting.isActive) {
                                        val parsed =
                                            try {
                                                completed.result?.let(batch::read) ?: VisualOcrOutcome.Failed("ocr_task_failed")
                                            } catch (failure: RuntimeException) {
                                                Log.w(
                                                    CAPTURE_LOG_TAG,
                                                    "ocr_task_failed stage=read errorType=${failure.javaClass.simpleName} " +
                                                        "elapsedMs=${SystemClock.uptimeMillis() - startMs} " +
                                                        "size=${origW}x$origH input=${inputW.get()}x${inputH.get()}",
                                                )
                                                VisualOcrOutcome.Failed("ocr_task_failed")
                                            }
                                        waiting.resume(parsed)
                                    }
                                } finally {
                                    release(retire)
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            if (!processStarted.get()) release(retire = false)
                            throw cancelled
                        } catch (failure: RuntimeException) {
                            if (!processStarted.get()) {
                                release(retire = true)
                            } else {
                                synchronized(recognizerLock) {
                                    handle.retired = true
                                    if (cachedChineseRecognizer === handle) {
                                        cachedChineseRecognizer = null
                                    }
                                }
                            }
                            Log.w(
                                CAPTURE_LOG_TAG,
                                "ocr_client_error stage=process errorType=${failure.javaClass.simpleName} " +
                                    "elapsedMs=${SystemClock.uptimeMillis() - startMs} size=${origW}x$origH " +
                                    "input=${inputW.get()}x${inputH.get()}",
                            )
                            if (waiting.isActive) waiting.resume(VisualOcrOutcome.Failed("ocr_client_error"))
                        }
                    }
                } catch (cancelled: CancellationException) {
                    if (!processStarted.get()) release(retire = false)
                    throw cancelled
                }
            }
        }
    if (outcome == null) {
        Log.w(
            CAPTURE_LOG_TAG,
            "ocr_timeout timeoutMs=$timeoutMs elapsedMs=${SystemClock.uptimeMillis() - startMs} " +
                "size=${origW}x$origH input=${inputW.get()}x${inputH.get()}",
        )
        return VisualOcrOutcome.Failed("ocr_timeout")
    }
    if (outcome is VisualOcrOutcome.Lines) {
        Log.i(
            CAPTURE_LOG_TAG,
            "ocr_ok elapsedMs=${SystemClock.uptimeMillis() - startMs} size=${origW}x$origH " +
                "input=${inputW.get()}x${inputH.get()} hits=${outcome.hits.size}",
        )
    }
    return outcome
}

internal suspend fun Bitmap.readVisualLines(hasVisibleEditable: Boolean = false): List<GuideVisualHit>? =
    when (val outcome = readVisualLinesDetailed(hasVisibleEditable)) {
        is VisualOcrOutcome.Lines -> outcome.hits
        is VisualOcrOutcome.Failed -> null
    }
