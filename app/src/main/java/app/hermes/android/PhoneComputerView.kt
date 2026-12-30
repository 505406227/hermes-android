package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID
import kotlin.math.min
import kotlin.math.roundToInt

internal const val MAX_PHONE_VIEW_LONG_SIDE = 1456

internal fun PhoneElement.box(): GuideVisualBox? {
    val values = bounds.split(' ').map { it.toIntOrNull() ?: return null }
    if (values.size != 4) return null
    return GuideVisualBox(values[0], values[1], values[2], values[3]).takeIf { it.valid }
}

/** All wire coordinates, including AX bounds, refer to the same scaled image the model receives. */
internal class PhonePixels(
    val area: GuideVisualBox,
    val width: Int,
    val height: Int,
    val digest: String,
    val lines: List<GuideVisualHit>,
    val tileDigests: List<String> = emptyList(),
    val tileCols: Int = VISUAL_TILE_COLS,
    val tileRows: Int = VISUAL_TILE_ROWS,
    val elementDigests: Map<GuideVisualBox, String> = emptyMap(),
) {
    fun fromImage(
        x: Int,
        y: Int,
    ): Pair<Int, Int>? {
        if (x !in 0 until width || y !in 0 until height) return null
        return (area.left + (x + 0.5).times(area.width).div(width).toInt()) to
            (area.top + (y + 0.5).times(area.height).div(height).toInt())
    }

    fun inImage(box: GuideVisualBox): GuideVisualBox? = project(box, area, width, height)

    /**
     * Compares only the tile digests overlapping [localBox] (in [area]-relative pixel coordinates)
     * so streaming updates elsewhere on screen do not reject an unchanged tap target.
     */
    fun regionMatches(
        other: PhonePixels,
        localBox: GuideVisualBox,
    ): Boolean {
        if (area != other.area || !localBox.valid) return false
        val seenExact = elementDigests[localBox]
        val otherExact = other.elementDigests[localBox]
        if (seenExact != null && otherExact != null) return seenExact == otherExact
        val expectedTiles = tileCols * tileRows
        val hasTiles =
            tileCols > 0 &&
                tileRows > 0 &&
                tileDigests.size == expectedTiles &&
                other.tileCols == tileCols &&
                other.tileRows == tileRows &&
                other.tileDigests.size == expectedTiles
        if (!hasTiles) return digest == other.digest
        val clipped = localBox.intersection(GuideVisualBox(0, 0, area.width, area.height))
        if (!clipped.valid) return false
        val colBounds = tileBounds(area.width, tileCols)
        val rowBounds = tileBounds(area.height, tileRows)
        for (r in 0 until tileRows) {
            if (rowBounds[r + 1] <= clipped.top || rowBounds[r] >= clipped.bottom) continue
            val rowOffset = r * tileCols
            for (c in 0 until tileCols) {
                if (colBounds[c + 1] <= clipped.left || colBounds[c] >= clipped.right) continue
                val idx = rowOffset + c
                if (tileDigests[idx] != other.tileDigests[idx]) return false
            }
        }
        return true
    }
}

private fun project(
    box: GuideVisualBox,
    area: GuideVisualBox,
    width: Int,
    height: Int,
): GuideVisualBox? {
    val local = box.intersection(area).takeIf { it.valid }?.relativeTo(area) ?: return null

    fun x(value: Int) = (value * width.toDouble() / area.width).roundToInt()

    fun y(value: Int) = (value * height.toDouble() / area.height).roundToInt()
    return GuideVisualBox(x(local.left), y(local.top), x(local.right), y(local.bottom)).takeIf { it.valid }
}

/** Never keep a screenshot, node or editor contents between tool calls. */
internal class PhoneComputerView(
    val frame: PhoneFrame,
    val pid: Int,
    val token: String = UUID.randomUUID().toString(),
    val pixels: PhonePixels? = null,
    val count: Int = frame.elements.size,
    val mode: String = if (pixels == null) "ax" else "som",
) {
    val window get() = frame.window.toLong() + 1L

    fun elementToken(index: Int) = "$token.$index"

    fun locate(
        index: Long?,
        proof: String?,
    ): PhoneElement? {
        if (index == null || index !in 1L..count.toLong() || proof != elementToken(index.toInt())) return null
        return frame.elements.getOrNull(index.toInt() - 1)
    }

    fun locateDrag(args: JSONObject): Pair<PhoneElement, PhoneElement>? {
        if (args.hasDragCoordinates()) return null
        val start = locate(args.nativeInteger("from_element"), args.opt("from_token") as? String) ?: return null
        val end = locate(args.nativeInteger("to_element"), args.opt("to_token") as? String) ?: return null
        return start to end
    }

    fun encode(
        title: String,
        png: String?,
        mode: String,
    ): JSONObject {
        val elements = JSONArray()
        if (mode != "vision") {
            frame.elements.take(count).forEachIndexed { i, element ->
                val role =
                    when {
                        element.checkable -> "AXCheckBox"
                        element.role == PhoneRole.Button -> "AXButton"
                        element.role == PhoneRole.Scroll -> "AXScrollArea"
                        element.role == PhoneRole.Editor -> "AXTextField"
                        else -> "AXStaticText"
                    }
                val box = element.box()?.let { if (pixels != null) pixels.inImage(it) else it }
                val item =
                    JSONObject()
                        .put("element_index", i + 1)
                        .put("element_token", elementToken(i + 1))
                        .put("role", role)
                        .put("label", element.label.take(160))
                if (element.checkable) item.put("checked", element.checked)
                if (box != null) {
                    val rectObj =
                        JSONObject()
                            .put("x", box.left)
                            .put("y", box.top)
                            .put("w", box.width)
                            .put("h", box.height)
                    item.put("frame", rectObj)
                    if (pixels != null && png != null) item.put("screenshot_frame", JSONObject(rectObj.toString()))
                }
                elements.put(item)
            }
        }
        return JSONObject()
            .put("window_title", title)
            .put("pid", pid)
            .put("window_id", window)
            .put("element_count", elements.length())
            .put("elements", elements)
            .also { out ->
                pixels?.area?.let { area ->
                    out.put(
                        "window_bounds",
                        JSONObject()
                            .put("x", area.left)
                            .put("y", area.top)
                            .put("w", area.width)
                            .put("h", area.height),
                    )
                }
            }.also { out ->
                // Non-ax modes keep screenshot dimensions for coordinate grounding even when png is omitted.
                if (pixels != null && png == null && mode != "ax") {
                    out.put("screenshot_width", pixels.width).put("screenshot_height", pixels.height)
                }
                if (frame.truncated) out.put("truncated", true)
                if (png != null && mode != "ax") out.put("screenshot_png_b64", png)
            }
    }
}

private fun Canvas.labelControls(
    frame: PhoneFrame,
    area: GuideVisualBox,
    count: Int,
) {
    val pen =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = (width / 41f).coerceIn(14f, 26f)
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
    val used = ArrayList<RectF>()
    val h = pen.textSize * 1.42f
    frame.elements.take(count).forEachIndexed { i, item ->
        if (item.steps.isEmpty()) return@forEachIndexed
        val box = item.box()?.let { project(it, area, width, height) } ?: return@forEachIndexed
        val number = (i + 1).toString()
        val w = maxOf(h, pen.measureText(number) + 9f)
        val x = box.left.toFloat()
        val y = box.top.toFloat()
        val spot =
            listOf(x - w - 2 to y, x to y - h, x to y, (box.right - w) to y)
                .map { (a, b) -> RectF(a, b, a + w, b + h) }
                .firstOrNull { r ->
                    r.left >= 0 &&
                        r.top >= 0 &&
                        r.right <= width &&
                        r.bottom <= height &&
                        used.none { RectF.intersects(it, r) }
                } ?: return@forEachIndexed
        used.add(spot)
        pen.color = Color.rgb(29, 68, 161)
        drawRoundRect(spot, h / 3, h / 3, pen)
        pen.color = Color.WHITE
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = 1.5f
        drawRoundRect(spot, h / 3, h / 3, pen)
        pen.style = Paint.Style.FILL
        drawText(number, spot.centerX(), spot.centerY() - (pen.ascent() + pen.descent()) / 2, pen)
    }
}

internal sealed interface PhoneViewEncodeResult {
    data class Encoded(
        val pixels: PhonePixels,
        val png: String,
    ) : PhoneViewEncodeResult

    data class Failed(
        val reason: String,
    ) : PhoneViewEncodeResult
}

internal suspend fun Bitmap.encodePhoneViewDetailed(
    frame: PhoneFrame,
    area: GuideVisualBox,
    count: Int,
    mark: Boolean,
    hasVisibleEditable: Boolean = frame.hasVisibleEditable,
    encodePng: Boolean = true,
    verifyBoxes: Collection<GuideVisualBox> = emptyList(),
): PhoneViewEncodeResult {
    val fingerprint = visualFingerprint() ?: return PhoneViewEncodeResult.Failed("fingerprint_null")
    // Always run local OCR safety checks so hybrid AX + Canvas/WebView views never skip scanning.
    val lines =
        when (val ocr = readVisualLinesDetailed(hasVisibleEditable)) {
            is VisualOcrOutcome.Lines -> ocr.hits
            is VisualOcrOutcome.Failed -> return PhoneViewEncodeResult.Failed(ocr.reason)
        }
    if (unsafeVisualText(lines.map { it.label }, hasVisibleEditable)) {
        return PhoneViewEncodeResult.Failed("unsafe_visual_text")
    }
    val requestedBoxes = LinkedHashSet<GuideVisualBox>()
    requestedBoxes.addAll(verifyBoxes)
    if (count > 0) {
        for (element in frame.elements.take(count)) {
            if (element.role == PhoneRole.Text) continue
            val box = element.box() ?: continue
            val cx = box.left + box.width / 2
            val cy = box.top + box.height / 2
            visibleLocalTargetBox(area, box, cx, cy)?.let(requestedBoxes::add)
        }
    }
    val elementDigests = boxDigests(requestedBoxes)
    return withContext(Dispatchers.Default) {
        var scale = min(1f, MAX_PHONE_VIEW_LONG_SIDE.toFloat() / maxOf(width, height))
        if (!encodePng) {
            val w = (width * scale).roundToInt().coerceAtLeast(1)
            val h = (height * scale).roundToInt().coerceAtLeast(1)
            return@withContext PhoneViewEncodeResult.Encoded(
                PhonePixels(
                    area,
                    w,
                    h,
                    fingerprint.digest,
                    lines,
                    fingerprint.tileDigests,
                    fingerprint.cols,
                    fingerprint.rows,
                    elementDigests,
                ),
                "",
            )
        }
        repeat(5) {
            currentCoroutineContext().ensureActive()
            val w = (width * scale).roundToInt().coerceAtLeast(1)
            val h = (height * scale).roundToInt().coerceAtLeast(1)
            val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(output)
                canvas.drawBitmap(
                    this@encodePhoneViewDetailed,
                    null,
                    RectF(0f, 0f, w.toFloat(), h.toFloat()),
                    Paint(Paint.FILTER_BITMAP_FLAG),
                )
                if (mark) canvas.labelControls(frame, area, count)
                val bytes = ByteArrayOutputStream()
                if (!output.compress(Bitmap.CompressFormat.PNG, 100, bytes)) {
                    return@withContext PhoneViewEncodeResult.Failed("png_encode_null")
                }
                if (bytes.size() <= 610_000) {
                    return@withContext PhoneViewEncodeResult.Encoded(
                        PhonePixels(
                            area,
                            w,
                            h,
                            fingerprint.digest,
                            lines,
                            fingerprint.tileDigests,
                            fingerprint.cols,
                            fingerprint.rows,
                            elementDigests,
                        ),
                        Base64.getEncoder().encodeToString(bytes.toByteArray()),
                    )
                }
            } finally {
                output.recycle()
            }
            scale *= 0.73f
        }
        PhoneViewEncodeResult.Failed("png_encode_null")
    }
}

internal suspend fun Bitmap.encodePhoneView(
    frame: PhoneFrame,
    area: GuideVisualBox,
    count: Int,
    mark: Boolean,
    hasVisibleEditable: Boolean = frame.hasVisibleEditable,
    encodePng: Boolean = true,
    verifyBoxes: Collection<GuideVisualBox> = emptyList(),
): Pair<PhonePixels, String>? =
    when (
        val result =
            encodePhoneViewDetailed(
                frame,
                area,
                count,
                mark,
                hasVisibleEditable,
                encodePng,
                verifyBoxes,
            )
    ) {
        is PhoneViewEncodeResult.Encoded -> result.pixels to result.png
        is PhoneViewEncodeResult.Failed -> null
    }
