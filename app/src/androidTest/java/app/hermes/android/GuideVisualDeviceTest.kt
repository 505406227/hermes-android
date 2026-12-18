package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GuideVisualDeviceTest {
    @Test
    fun canvasLabelReturnsAUniqueTargetInOriginalPixels() {
        val image = Bitmap.createBitmap(452, 189, Bitmap.Config.ARGB_8888)
        try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = Paint.Align.CENTER
                textSize = 61f
            }
            val canvas = Canvas(image)
            canvas.drawColor(0xFFFCF8F0.toInt())
            paint.color = 0xFFCCDDF4.toInt()
            canvas.drawRoundRect(30f, 21f, 430f, 167f, 48f, 48f, paint)
            paint.color = 0xFF1B334A.toInt()
            canvas.drawText("规格", 230f, 115f, paint)
            val words = checkNotNull(runBlocking { image.readVisualLines() })
            val hit = checkNotNull(visualTapTarget(GuideVisualBox(130, 713, 582, 902), 230, 90, words))
            assertTrue(hit.label.sameGuideLabel("规格"))
            assertTrue(hit.bounds.width in 82..146)
            assertFalse(image.isRecycled)
        } finally {
            image.recycle()
        }
    }

    @Test fun imageAndNumberedViewsRespectTheRequestedDisclosure() = runBlocking {
        val image = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888)
        try {
            val area = GuideVisualBox(16, 30, 376, 270)
            val frame = PhoneFrame(42, 0, 0, listOf(PhoneElement(
                "0.1", PhoneRole.Button, "查看详情", "60 60 180 108", setOf(PhoneStep.Open),
            )), packageName = "demo")
            assertNull(image.encodePhoneView(frame, area, 1, true))
            image.eraseColor(0xFFFAFAF6.toInt())
            val (pixels, marked) = checkNotNull(image.encodePhoneView(frame, area, 1, true))
            val plain = checkNotNull(image.encodePhoneView(frame, area, 0, false))
            assertEquals(pixels.digest, plain.first.digest)
            assertNotEquals(marked, plain.second)
            val view = PhoneComputerView(frame, 1, pixels = pixels)
            assertFalse(view.encode("demo", marked, "ax").has("screenshot_png_b64"))
            assertEquals(1, view.encode("demo", marked, "som").getJSONArray("elements").length())
            assertEquals(0, view.encode("demo", plain.second, "vision").getJSONArray("elements").length())
            assertEquals(plain.second, view.encode("demo", plain.second, "vision").getString("screenshot_png_b64"))
        } finally {
            image.recycle()
        }
    }
}
