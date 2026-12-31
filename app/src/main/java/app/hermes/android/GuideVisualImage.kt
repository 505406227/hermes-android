package app.hermes.android

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString.Companion.toByteString
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.coroutines.resume

internal const val VISUAL_TILE_COLS = 8
internal const val VISUAL_TILE_ROWS = 24

internal data class VisualFingerprint(
    val digest: String,
    val tileDigests: List<String>,
    val cols: Int = VISUAL_TILE_COLS,
    val rows: Int = VISUAL_TILE_ROWS,
)

/** Physically erases sensitive screen boxes with opaque black pixels before OCR or PNG encoding. */
internal fun Bitmap.redactScreenBoxes(
    area: GuideVisualBox,
    boxes: List<GuideVisualBox>,
    paddingPx: Int = 6,
) {
    if (boxes.isEmpty() || !area.valid) return
    val canvas = Canvas(this)
    val paint =
        Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
            isAntiAlias = false
        }
    for (box in boxes) {
        val clipped = box.intersection(area)
        if (!clipped.valid) continue
        val local = clipped.relativeTo(area)
        val left = (local.left - paddingPx).coerceIn(0, width)
        val top = (local.top - paddingPx).coerceIn(0, height)
        val right = (local.right + paddingPx).coerceIn(0, width)
        val bottom = (local.bottom + paddingPx).coerceIn(0, height)
        if (right > left && bottom > top) {
            canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), paint)
        }
    }
}

/** The hardware buffer stays inside the callback. Only a 1:1 redacted software crop can leave it. */
private fun AccessibilityService.ScreenshotResult.selectedImage(
    geometry: GuideVisualGeometry,
    selection: GuideVisualBox,
    viewport: Boolean,
    redactedBoxes: List<GuideVisualBox>,
    needed: () -> Boolean,
): Bitmap? {
    hardwareBuffer.use { buffer ->
        if (!needed()) return null
        val crop = geometry.crop(selection, buffer.width, buffer.height, viewport) ?: return null
        val source = Bitmap.wrapHardwareBuffer(buffer, colorSpace) ?: return null
        try {
            val region = Bitmap.createBitmap(source, crop.left, crop.top, crop.width, crop.height)
            try {
                if (!needed()) return null
                val hasOverlap = redactedBoxes.any { it.intersects(selection) }
                val copy = region.copy(Bitmap.Config.ARGB_8888, hasOverlap) ?: return null
                if (hasOverlap) {
                    copy.redactScreenBoxes(selection, redactedBoxes)
                }
                return copy
            } finally {
                if (region !== source) region.recycle()
            }
        } finally {
            source.recycle()
        }
    }
}

internal sealed interface SelectedImageResult {
    data class Ready(
        val bitmap: Bitmap,
    ) : SelectedImageResult

    data class Failed(
        val reason: String,
        val retryable: Boolean,
        val retryDelayMs: Long = 360L,
    ) : SelectedImageResult
}

internal suspend fun PhoneAssistService.awaitSelectedImageResult(
    evidence: GuideVisualEvidence,
    selection: GuideVisualBox,
): SelectedImageResult =
    suspendCancellableCoroutine { waiting ->
        val callback =
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    var failedReason: String? = null
                    val image =
                        try {
                            screenshot.selectedImage(
                                evidence.geometry,
                                selection,
                                evidence.viewport,
                                evidence.redactedBoxes,
                            ) { waiting.isActive }
                        } catch (error: RuntimeException) {
                            failedReason = "crop_exc_${error.javaClass.simpleName}"
                            Log.w(
                                CAPTURE_LOG_TAG,
                                "screenshot_wrap_or_crop_null errorType=${error.javaClass.simpleName} " +
                                    "sel=${selection.width}x${selection.height}",
                            )
                            null
                        }
                    if (image != null) {
                        waiting.resume(SelectedImageResult.Ready(image)) { _, value, _ ->
                            if (value is SelectedImageResult.Ready) value.bitmap.recycle()
                        }
                    } else {
                        val reason = failedReason ?: "crop_null"
                        val retryable =
                            failedReason == null ||
                                (
                                    failedReason != "crop_exc_SecurityException" &&
                                        failedReason != "crop_exc_IllegalArgumentException" &&
                                        failedReason != "crop_exc_IllegalStateException"
                                )
                        if (failedReason == null && waiting.isActive) {
                            Log.w(CAPTURE_LOG_TAG, "screenshot_wrap_or_crop_null sel=${selection.width}x${selection.height}")
                        }
                        waiting.resume(SelectedImageResult.Failed(reason, retryable = retryable))
                    }
                }

                override fun onFailure(errorCode: Int) {
                    // Includes protected windows and rate limits. There is deliberately no display fallback.
                    Log.w(CAPTURE_LOG_TAG, "screenshot_failed errorCode=$errorCode")
                    val retryable = errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
                    val retryDelayMs = if (retryable) 550L else 360L
                    waiting.resume(
                        SelectedImageResult.Failed(
                            "screenshot_failed_$errorCode",
                            retryable = retryable,
                            retryDelayMs = retryDelayMs,
                        ),
                    )
                }
            }
        try {
            takeScreenshotOfWindow(evidence.owner.page.id, Dispatchers.Default.asExecutor(), callback)
        } catch (error: RuntimeException) {
            Log.w(CAPTURE_LOG_TAG, "screenshot_failed errorType=${error.javaClass.simpleName}")
            if (waiting.isActive) {
                waiting.resume(SelectedImageResult.Failed("screenshot_exc_${error.javaClass.simpleName}", retryable = false))
            }
        }
    }

internal suspend fun PhoneAssistService.selectedImageDetailed(
    evidence: GuideVisualEvidence,
    selection: GuideVisualBox,
): SelectedImageResult {
    var pending: SelectedImageResult? = null
    try {
        val done =
            withTimeoutOrNull(5000L) {
                pending = awaitSelectedImageResult(evidence, selection)
                true
            }
        if (done == null) {
            Log.w(CAPTURE_LOG_TAG, "screenshot_timeout timeoutMs=5000 sel=${selection.width}x${selection.height}")
            return SelectedImageResult.Failed("screenshot_timeout", retryable = false)
        }
        return checkNotNull(pending).also { pending = null }
    } finally {
        (pending as? SelectedImageResult.Ready)?.bitmap?.recycle()
    }
}

internal suspend fun PhoneAssistService.selectedImage(
    evidence: GuideVisualEvidence,
    selection: GuideVisualBox,
): Bitmap? = (selectedImageDetailed(evidence, selection) as? SelectedImageResult.Ready)?.bitmap

/**
 * Single row-by-row pass computing both the full-image SHA-256 digest and an 8x24 tile grid of
 * SHA-256 digests so streaming updates elsewhere on screen do not invalidate an unchanged tap zone.
 * A fully masked or transparent crop is unusable.
 */
internal suspend fun Bitmap.visualFingerprint(
    cols: Int = VISUAL_TILE_COLS,
    rows: Int = VISUAL_TILE_ROWS,
): VisualFingerprint? =
    withContext(Dispatchers.Default) {
        val hash = MessageDigest.getInstance("SHA-256")
        val tileHashes = Array(cols * rows) { MessageDigest.getInstance("SHA-256") }
        val colBounds = tileBounds(width, cols)
        val rowBounds = tileBounds(height, rows)
        val pixels = IntArray(width)
        val bytes = ByteBuffer.allocate(width * 4)
        val ints = bytes.asIntBuffer()
        var visible = false
        var tileRow = 0
        for (y in 0 until height) {
            currentCoroutineContext().ensureActive()
            while (tileRow < rows - 1 && y >= rowBounds[tileRow + 1]) tileRow++
            val rowOffset = tileRow * cols
            getPixels(pixels, 0, width, 0, y, width, 1)
            if (!visible) visible = pixels.any { (it ushr 24) != 0 && (it and 0xFFFFFF) != 0 }
            ints.rewind()
            ints.put(pixels)
            val raw = bytes.array()
            hash.update(raw)
            for (c in 0 until cols) {
                val xStart = colBounds[c]
                val xEnd = colBounds[c + 1]
                if (xEnd > xStart) {
                    tileHashes[rowOffset + c].update(raw, xStart * 4, (xEnd - xStart) * 4)
                }
            }
        }
        if (!visible) {
            null
        } else {
            VisualFingerprint(
                digest = hash.digest().toByteString().hex(),
                tileDigests = tileHashes.map { it.digest().toByteString().hex() },
                cols = cols,
                rows = rows,
            )
        }
    }

/** Compare every selected pixel, with one row of scratch memory. A masked or transparent crop is unusable. */
internal suspend fun Bitmap.visualDigest(): String? = visualFingerprint()?.digest

private const val MAX_BOX_DIGEST_TOTAL_PIXELS = 4_000_000L

/**
 * Computes exact SHA-256 pixel digests for each requested [area]-relative [GuideVisualBox],
 * strictly clipped to bitmap bounds so neighboring streaming text or timers never bleed in.
 * Enforces a total pixel budget and keys only unclipped exact boxes (oversized/clipped boxes
 * safely fall back to tile digests).
 */
internal suspend fun Bitmap.boxDigests(boxes: Collection<GuideVisualBox>): Map<GuideVisualBox, String> {
    if (boxes.isEmpty()) return emptyMap()
    val bounds = GuideVisualBox(0, 0, width, height)
    val targets = boxes.distinct().take(250)
    return withContext(Dispatchers.Default) {
        val result = LinkedHashMap<GuideVisualBox, String>(targets.size)
        val scratchPixels = IntArray(width)
        val scratchBytes = ByteBuffer.allocate(width * 4)
        val scratchInts = scratchBytes.asIntBuffer()
        var pixelsUsed = 0L
        for (box in targets) {
            currentCoroutineContext().ensureActive()
            val clipped = box.intersection(bounds)
            if (!clipped.valid || clipped != box) continue
            val areaPx = clipped.width.toLong() * clipped.height.toLong()
            if (areaPx <= 0L || pixelsUsed + areaPx > MAX_BOX_DIGEST_TOTAL_PIXELS) continue
            val w = clipped.width
            val hash = MessageDigest.getInstance("SHA-256")
            for (y in clipped.top until clipped.bottom) {
                if ((y - clipped.top) and 31 == 0) currentCoroutineContext().ensureActive()
                getPixels(scratchPixels, 0, w, clipped.left, y, w, 1)
                scratchInts.clear()
                scratchInts.put(scratchPixels, 0, w)
                hash.update(scratchBytes.array(), 0, w * 4)
            }
            pixelsUsed += areaPx
            result[clipped] = hash.digest().toByteString().hex()
        }
        result
    }
}
