package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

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
                assertTrue(
                    "Expected mapped original-space Y > $MAX_OCR_LONG_SIDE",
                    hits.any { it.bounds.top > MAX_OCR_LONG_SIDE },
                )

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

    @Test
    fun realisticSmallFontMixedCanvasRecallBlockingAndBoundsComparison() =
        runBlocking {
            val width = 1080
            val height = 2400
            val area = GuideVisualBox(0, 0, width, height)
            val frame = PhoneFrame(79, 0, 0, emptyList(), packageName = "demo")
            val targetTokens = listOf("129.00", "12.00", "99", "141.00", "送达")

            val productImage = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                drawMixedProductPage(productImage)

                val baseStartMs = SystemClock.uptimeMillis()
                val baseOutcome = productImage.readVisualLinesDetailed(maxLongSide = height)
                val baseElapsedMs = SystemClock.uptimeMillis() - baseStartMs
                assertTrue(
                    "Expected baseline OCR Lines outcome, got ${describeOutcome(baseOutcome)}",
                    baseOutcome is VisualOcrOutcome.Lines,
                )
                val baseHits = (baseOutcome as VisualOcrOutcome.Lines).hits
                assertTrue("Expected non-empty baseline OCR hits", baseHits.isNotEmpty())
                assertTrue(
                    "Expected valid baseline bounds within 0..$width x 0..$height",
                    baseHits.all { it.isWithin(width, height) },
                )

                val prodStartMs = SystemClock.uptimeMillis()
                val prodOutcome =
                    productImage.readVisualLinesDetailed(maxLongSide = MAX_OCR_LONG_SIDE)
                val prodElapsedMs = SystemClock.uptimeMillis() - prodStartMs
                assertTrue(
                    "Expected production OCR Lines outcome, got ${describeOutcome(prodOutcome)}",
                    prodOutcome is VisualOcrOutcome.Lines,
                )
                val prodHits = (prodOutcome as VisualOcrOutcome.Lines).hits
                assertTrue("Expected non-empty production OCR hits", prodHits.isNotEmpty())
                assertTrue(
                    "Expected valid production bounds within 0..$width x 0..$height",
                    prodHits.all { it.isWithin(width, height) },
                )

                var baseTargetCount = 0
                var prodTargetCount = 0
                var matchedCount = 0
                var maxDx = 0
                var maxDy = 0
                for (token in targetTokens) {
                    val baseMatches =
                        baseHits.filter { it.label.filterNot(Char::isWhitespace).contains(token) }
                    val prodMatches =
                        prodHits.filter { it.label.filterNot(Char::isWhitespace).contains(token) }
                    if (baseMatches.isNotEmpty()) baseTargetCount += 1
                    if (prodMatches.isNotEmpty()) prodTargetCount += 1
                    if (baseMatches.isNotEmpty() && prodMatches.isNotEmpty()) {
                        val (dx, dy) = closestCenterDelta(baseMatches, prodMatches)
                        maxDx = maxOf(maxDx, dx)
                        maxDy = maxOf(maxDy, dy)
                        matchedCount += 1
                    }
                }

                // Log numeric telemetry only; never log raw OCR text or bitmap contents.
                Log.i(
                    CAPTURE_LOG_TAG,
                    "test_small_font_compare base_ms=$baseElapsedMs prod_ms=$prodElapsedMs " +
                        "base_hits=${baseHits.size} prod_hits=${prodHits.size} " +
                        "base_targets=$baseTargetCount prod_targets=$prodTargetCount " +
                        "matched=$matchedCount max_dx=$maxDx max_dy=$maxDy",
                )
                assertTrue(
                    "Expected baseline bottom price row hit above Y=1600",
                    baseHits.any { it.bounds.top > 1600 },
                )
                assertTrue(
                    "Expected production bottom price row hit above Y=1600",
                    prodHits.any { it.bounds.top > 1600 },
                )
                assertTrue(
                    "Expected baseline to recognize at least one target",
                    baseTargetCount > 0,
                )
                assertTrue(
                    "Production recall ($prodTargetCount) dropped below baseline ($baseTargetCount)",
                    prodTargetCount >= baseTargetCount,
                )
                assertTrue(
                    "Expected matched target pairs between baseline and production",
                    matchedCount > 0,
                )
                assertTrue("Expected max center X delta <= 24px, got $maxDx", maxDx <= 24)
                assertTrue("Expected max center Y delta <= 24px, got $maxDy", maxDy <= 24)
            } finally {
                productImage.recycle()
            }

            val sensitiveImage = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                drawMixedSensitivePromptPage(sensitiveImage)

                val baseStartMs = SystemClock.uptimeMillis()
                val baseSensitiveOutcome =
                    sensitiveImage.readVisualLinesDetailed(maxLongSide = height)
                val baseElapsedMs = SystemClock.uptimeMillis() - baseStartMs
                val prodStartMs = SystemClock.uptimeMillis()
                val prodSensitiveOutcome =
                    sensitiveImage.readVisualLinesDetailed(maxLongSide = MAX_OCR_LONG_SIDE)
                val prodElapsedMs = SystemClock.uptimeMillis() - prodStartMs
                val baseBlocked =
                    baseSensitiveOutcome == VisualOcrOutcome.Failed("unsafe_visual_text")
                val prodBlocked =
                    prodSensitiveOutcome == VisualOcrOutcome.Failed("unsafe_visual_text")
                Log.i(
                    CAPTURE_LOG_TAG,
                    "test_small_font_sensitive base_ms=$baseElapsedMs prod_ms=$prodElapsedMs " +
                        "base_blocked=$baseBlocked prod_blocked=$prodBlocked",
                )
                assertEquals(
                    "Expected baseline small-font sensitive prompt to fail closed",
                    VisualOcrOutcome.Failed("unsafe_visual_text"),
                    baseSensitiveOutcome,
                )
                assertEquals(
                    "Expected production small-font sensitive prompt to fail closed",
                    VisualOcrOutcome.Failed("unsafe_visual_text"),
                    prodSensitiveOutcome,
                )
                assertNull(sensitiveImage.encodePhoneView(frame, area, 0, mark = false))
            } finally {
                sensitiveImage.recycle()
            }
        }

    private fun drawMixedProductPage(bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val border =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = 0xFFDCE2EA.toInt()
            }
        val text = Paint(Paint.ANTI_ALIAS_FLAG)

        canvas.drawColor(0xFFF5F6F8.toInt())

        // Top app bar
        fill.color = 0xFFFFFFFF.toInt()
        canvas.drawRect(0f, 0f, 1080f, 168f, fill)
        canvas.drawLine(0f, 168f, 1080f, 168f, border)
        text.color = 0xFF18202B.toInt()
        text.textSize = 48f
        text.isFakeBoldText = true
        canvas.drawText("商品详情", 64f, 108f, text)

        // Product and shipping card
        val topCard = RectF(40f, 208f, 1040f, 760f)
        fill.color = 0xFFFFFFFF.toInt()
        canvas.drawRoundRect(topCard, 24f, 24f, fill)
        canvas.drawRoundRect(topCard, 24f, 24f, border)

        val thumb = RectF(72f, 240f, 352f, 520f)
        fill.color = 0xFFE8EEF5.toInt()
        canvas.drawRoundRect(thumb, 16f, 16f, fill)
        fill.color = 0xFFB8C7DA.toInt()
        canvas.drawCircle(212f, 380f, 74f, fill)

        text.color = 0xFF18202B.toInt()
        text.textSize = 40f
        text.isFakeBoldText = true
        canvas.drawText("便携保温杯 500ml", 392f, 310f, text)

        text.isFakeBoldText = false
        text.color = 0xFF4A5568.toInt()
        text.textSize = 26f
        canvas.drawText("深空灰 / 不锈钢内胆", 392f, 376f, text)

        text.color = 0xFF1F2937.toInt()
        text.textSize = 28f
        canvas.drawText("¥129.00", 392f, 456f, text)

        canvas.drawLine(72f, 556f, 1008f, 556f, border)

        text.color = 0xFF374151.toInt()
        text.textSize = 26f
        canvas.drawText("运费 ¥12.00", 72f, 628f, text)

        val badge = RectF(420f, 590f, 620f, 646f)
        fill.color = 0xFFEEF4FF.toInt()
        canvas.drawRoundRect(badge, 12f, 12f, fill)
        text.color = 0xFF1D4ED8.toInt()
        text.textSize = 24f
        canvas.drawText("满99包邮", 446f, 628f, text)

        text.color = 0xFF4B5563.toInt()
        text.textSize = 24f
        canvas.drawText("预计明日送达", 72f, 704f, text)

        // Shipping information card
        val infoCard = RectF(40f, 800f, 1040f, 1260f)
        fill.color = 0xFFFFFFFF.toInt()
        canvas.drawRoundRect(infoCard, 24f, 24f, fill)
        canvas.drawRoundRect(infoCard, 24f, 24f, border)

        text.color = 0xFF18202B.toInt()
        text.textSize = 40f
        text.isFakeBoldText = true
        canvas.drawText("配送信息", 72f, 876f, text)

        text.isFakeBoldText = false
        text.color = 0xFF374151.toInt()
        text.textSize = 26f
        canvas.drawText("仓库直发 · 标准快递", 72f, 956f, text)
        canvas.drawText("支持七天无理由退换", 72f, 1024f, text)
        canvas.drawText("工作日 09:00-18:00 派送", 72f, 1092f, text)
        canvas.drawText("工作日可签收或放代收点", 72f, 1160f, text)

        // Bottom price breakdown card (Y > 1600)
        val priceCard = RectF(40f, 1680f, 1040f, 2060f)
        fill.color = 0xFFFFFFFF.toInt()
        canvas.drawRoundRect(priceCard, 24f, 24f, fill)
        canvas.drawRoundRect(priceCard, 24f, 24f, border)

        text.color = 0xFF18202B.toInt()
        text.textSize = 40f
        text.isFakeBoldText = true
        canvas.drawText("费用明细", 72f, 1756f, text)

        text.isFakeBoldText = false
        text.color = 0xFF4B5563.toInt()
        text.textSize = 24f
        canvas.drawText("商品原价", 72f, 1844f, text)
        canvas.drawText("免包装费", 820f, 1844f, text)

        canvas.drawLine(72f, 1876f, 1008f, 1876f, border)

        text.color = 0xFF111827.toInt()
        text.textSize = 26f
        canvas.drawText("合计 ¥141.00", 72f, 1936f, text)

        text.color = 0xFF4B5563.toInt()
        text.textSize = 24f
        canvas.drawText("标准包装", 72f, 2004f, text)
    }

    private fun drawMixedSensitivePromptPage(bitmap: Bitmap) {
        val canvas = Canvas(bitmap)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val border =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
                color = 0xFFDCE2EA.toInt()
            }
        val text = Paint(Paint.ANTI_ALIAS_FLAG)

        canvas.drawColor(0xFFF5F6F8.toInt())

        val headerCard = RectF(40f, 160f, 1040f, 640f)
        fill.color = 0xFFFFFFFF.toInt()
        canvas.drawRoundRect(headerCard, 24f, 24f, fill)
        canvas.drawRoundRect(headerCard, 24f, 24f, border)

        text.color = 0xFF18202B.toInt()
        text.textSize = 40f
        text.isFakeBoldText = true
        canvas.drawText("账户信息", 72f, 240f, text)

        text.isFakeBoldText = false
        text.color = 0xFF111827.toInt()
        text.textSize = 24f
        canvas.drawText("验证码 654321", 72f, 340f, text)

        text.textSize = 26f
        canvas.drawText("支付密码", 72f, 440f, text)

        text.textSize = 24f
        canvas.drawText("CVV 888", 72f, 540f, text)
    }

    private fun GuideVisualHit.isWithin(
        width: Int,
        height: Int,
    ): Boolean =
        bounds.valid &&
            bounds.left >= 0 &&
            bounds.top >= 0 &&
            bounds.right <= width &&
            bounds.bottom <= height

    private fun closestCenterDelta(
        baseMatches: List<GuideVisualHit>,
        prodMatches: List<GuideVisualHit>,
    ): Pair<Int, Int> {
        var bestDx = Int.MAX_VALUE
        var bestDy = Int.MAX_VALUE
        var bestDist = Long.MAX_VALUE
        for (base in baseMatches) {
            val baseCx = (base.bounds.left + base.bounds.right) / 2
            val baseCy = (base.bounds.top + base.bounds.bottom) / 2
            for (prod in prodMatches) {
                val prodCx = (prod.bounds.left + prod.bounds.right) / 2
                val prodCy = (prod.bounds.top + prod.bounds.bottom) / 2
                val dx = abs(prodCx - baseCx)
                val dy = abs(prodCy - baseCy)
                val dist = dx.toLong() * dx + dy.toLong() * dy
                if (dist < bestDist) {
                    bestDist = dist
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }

    private fun describeOutcome(outcome: VisualOcrOutcome): String =
        when (outcome) {
            is VisualOcrOutcome.Lines -> "Lines(count=${outcome.hits.size})"
            is VisualOcrOutcome.Failed -> "Failed(${outcome.reason})"
        }
}
