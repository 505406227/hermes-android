package app.hermes.android

import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
internal const val VISUAL_TILE_ROWS = 12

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
private fun ScreenshotResult.selectedImage(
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

private suspend fun PhoneAssistService.awaitSelectedImage(
    evidence: GuideVisualEvidence,
    selection: GuideVisualBox,
): Bitmap? =
    suspendCancellableCoroutine { waiting ->
        val callback =
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val image =
                        try {
                            screenshot.selectedImage(
                                evidence.geometry,
                                selection,
                                evidence.viewport,
                                evidence.redactedBoxes,
                            ) { waiting.isActive }
                        } catch (_: RuntimeException) {
                            null
                        }
                    waiting.resume(image) { _, value, _ -> value?.recycle() }
                }

                override fun onFailure(errorCode: Int) {
                    // Includes protected windows and rate limits. There is deliberately no display fallback.
                    waiting.resume(null)
                }
            }
        try {
            takeScreenshotOfWindow(evidence.owner.page.id, Dispatchers.Default.asExecutor(), callback)
        } catch (_: RuntimeException) {
            if (waiting.isActive) waiting.resume(null)
        }
    }

internal suspend fun PhoneAssistService.selectedImage(
    evidence: GuideVisualEvidence,
    selection: GuideVisualBox,
): Bitmap? {
    var pending: Bitmap? = null
    try {
        withTimeoutOrNull(5000L) {
            pending = awaitSelectedImage(evidence, selection)
            true
        } ?: return null
        return pending.also { pending = null }
    } finally {
        pending?.recycle()
    }
}

/**
 * Single row-by-row pass computing both the full-image SHA-256 digest and an 8x12 tile grid of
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
