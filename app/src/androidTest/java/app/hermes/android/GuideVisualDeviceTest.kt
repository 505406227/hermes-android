package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideVisualDeviceTest {
    @Test
    fun canvasLabelReturnsAUniqueTargetInOriginalPixels() {
        val image = Bitmap.createBitmap(452, 189, Bitmap.Config.ARGB_8888)
        try {
            val paint =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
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

    @Test
    fun imageAndNumberedViewsRespectTheRequestedDisclosure() =
        runBlocking {
            val image = Bitmap.createBitmap(360, 240, Bitmap.Config.ARGB_8888)
            try {
                val area = GuideVisualBox(16, 30, 376, 270)
                val frame =
                    PhoneFrame(
                        42,
                        0,
                        0,
                        listOf(
                            PhoneElement(
                                "0.1",
                                PhoneRole.Button,
                                "查看详情",
                                "60 60 180 108",
                                setOf(PhoneStep.Open),
                            ),
                        ),
                        packageName = "demo",
                    )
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

    @Test
    fun fullScreenHarmlessChatPassesDetailedOcrWithOriginalBoundsAndSensitiveScreenFailsClosed() =
        runBlocking {
            val width = 1080
            val height = 2400
            val area = GuideVisualBox(0, 0, width, height)
            val frame = PhoneFrame(77, 0, 0, emptyList(), packageName = "demo")
            val chatImage = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(chatImage)
                canvas.drawColor(0xFFFAFAF6.toInt())
                val paint =
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = 0xFF1B2430.toInt()
                        textSize = 52f
                    }
                canvas.drawText("今天下午三点开会", 96f, 320f, paint)
                canvas.drawText("Meeting notes ready", 96f, 480f, paint)
                canvas.drawText("查看详情", 96f, 640f, paint)
                canvas.drawText("Next Page", 96f, 1900f, paint)

                val firstStartMs = SystemClock.uptimeMillis()
                val ocrOutcome = chatImage.readVisualLinesDetailed()
                val firstElapsedMs = SystemClock.uptimeMillis() - firstStartMs
                assertTrue("Expected OCR Lines outcome, got $ocrOutcome", ocrOutcome is VisualOcrOutcome.Lines)
                val hits = (ocrOutcome as VisualOcrOutcome.Lines).hits
                assertTrue("Expected non-empty OCR hits", hits.isNotEmpty())
                Log.i(CAPTURE_LOG_TAG, "test_full_screen_ocr_first_ms=$firstElapsedMs hits=${hits.size}")
                assertTrue(hits.all { it.bounds.valid && it.bounds.right <= width && it.bounds.bottom <= height })
                assertTrue("Expected mapped original-space Y > 1280", hits.any { it.bounds.top > 1280 })

                val encodeStartMs = SystemClock.uptimeMillis()
                val encodedOutcome = chatImage.encodePhoneViewDetailed(frame, area, 0, mark = false)
                val encodeElapsedMs = SystemClock.uptimeMillis() - encodeStartMs
                assertTrue("Expected Encoded outcome, got $encodedOutcome", encodedOutcome is PhoneViewEncodeResult.Encoded)
                val encoded = encodedOutcome as PhoneViewEncodeResult.Encoded
                Log.i(CAPTURE_LOG_TAG, "test_full_screen_encode_warm_ms=$encodeElapsedMs")
                assertEquals(area, encoded.pixels.area)
                assertTrue(encoded.png.isNotEmpty())
            } finally {
                chatImage.recycle()
            }

            val sensitiveImage = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(sensitiveImage)
                canvas.drawColor(0xFFFFFFFF.toInt())
                val paint =
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = 0xFF111111.toInt()
                        textSize = 68f
                    }
                canvas.drawText("验证码 123456", 96f, 520f, paint)
                canvas.drawText("支付密码", 96f, 700f, paint)

                val sensitiveOutcome = sensitiveImage.readVisualLinesDetailed()
                assertEquals(VisualOcrOutcome.Failed("unsafe_visual_text"), sensitiveOutcome)
                assertNull(sensitiveImage.encodePhoneView(frame, area, 0, mark = false))
            } finally {
                sensitiveImage.recycle()
            }
        }

    @Test
    fun smallTextSensitiveScreenStillFailsClosedAfterDownscale() =
        runBlocking {
            val width = 1080
            val height = 2400
            val area = GuideVisualBox(0, 0, width, height)
            val frame = PhoneFrame(78, 0, 0, emptyList(), packageName = "demo")
            val smallSensitiveImage = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(smallSensitiveImage)
                canvas.drawColor(0xFFFFFFFF.toInt())
                val paint =
                    Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = 0xFF111111.toInt()
                        textSize = 32f
                    }
                canvas.drawText("验证码 123456", 72f, 420f, paint)
                canvas.drawText("支付密码", 72f, 520f, paint)
                canvas.drawText("助记词", 72f, 620f, paint)

                val sensitiveOutcome = smallSensitiveImage.readVisualLinesDetailed()
                assertEquals(VisualOcrOutcome.Failed("unsafe_visual_text"), sensitiveOutcome)
                assertNull(smallSensitiveImage.encodePhoneView(frame, area, 0, mark = false))
            } finally {
                smallSensitiveImage.recycle()
            }
        }
}
