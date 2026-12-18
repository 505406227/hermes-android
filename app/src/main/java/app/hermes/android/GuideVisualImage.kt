package app.hermes.android

import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.graphics.Bitmap
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString.Companion.toByteString

/** The hardware buffer stays inside the callback. Only an immutable, 1:1 software crop can leave it. */
@RequiresApi(34)
private fun ScreenshotResult.selectedImage(
    geometry: GuideVisualGeometry,
    selection: GuideVisualBox,
    viewport: Boolean,
    needed: () -> Boolean,
): Bitmap? {
    hardwareBuffer.use { buffer ->
        if (!needed()) return null
        val crop = geometry.crop(selection, buffer.width, buffer.height, viewport) ?: return null
        val source = Bitmap.wrapHardwareBuffer(buffer, colorSpace) ?: return null
        try {
            val region = Bitmap.createBitmap(source, crop.left, crop.top, crop.width, crop.height)
            try {
                return if (needed()) region.copy(Bitmap.Config.ARGB_8888, false) else null
            } finally {
                if (region !== source) region.recycle()
            }
        } finally {
            source.recycle()
        }
    }
}

@RequiresApi(34)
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
                            screenshot.selectedImage(evidence.geometry, selection, evidence.viewport) { waiting.isActive }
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

@RequiresApi(34)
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

/** Compare every selected pixel, with one row of scratch memory. A masked or transparent crop is unusable. */
internal suspend fun Bitmap.visualDigest(): String? =
    withContext(Dispatchers.Default) {
        val hash = MessageDigest.getInstance("SHA-256")
        val pixels = IntArray(width)
        val bytes = ByteBuffer.allocate(width * 4)
        val ints = bytes.asIntBuffer()
        var visible = false
        for (y in 0 until height) {
            currentCoroutineContext().ensureActive()
            getPixels(pixels, 0, width, 0, y, width, 1)
            if (!visible) visible = pixels.any { (it ushr 24) != 0 && (it and 0xFFFFFF) != 0 }
            ints.rewind()
            ints.put(pixels)
            hash.update(bytes.array())
        }
        if (visible) hash.digest().toByteString().hex() else null
    }
