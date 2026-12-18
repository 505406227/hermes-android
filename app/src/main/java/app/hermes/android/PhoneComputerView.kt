package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.UUID
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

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
) {
    fun fromImage(x: Int, y: Int): Pair<Int, Int>? {
        if (x !in 0 until width || y !in 0 until height) return null
        return (area.left + (x + 0.5).times(area.width).div(width).toInt()) to
            (area.top + (y + 0.5).times(area.height).div(height).toInt())
    }
    fun inImage(box: GuideVisualBox): GuideVisualBox? = project(box, area, width, height)
}

private fun project(box: GuideVisualBox, area: GuideVisualBox, width: Int, height: Int): GuideVisualBox? {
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
) {
    val window get() = frame.window.toLong() + 1L
    fun elementToken(index: Int) = "$token.$index"

    fun locate(index: Long?, proof: String?): PhoneElement? {
        if (index == null || index !in 1L..count.toLong() || proof != elementToken(index.toInt())) return null
        return frame.elements.getOrNull(index.toInt() - 1)
    }

    fun encode(title: String, png: String?, mode: String): JSONObject {
        val elements = JSONArray()
        if (mode != "vision") frame.elements.take(count).forEachIndexed { i, element ->
            val role = when (element.role) {
                PhoneRole.Button -> "AXButton"
                PhoneRole.Scroll -> "AXScrollArea"
                PhoneRole.Editor -> "AXTextField"
                PhoneRole.Text -> "AXStaticText"
            }
            val box = element.box()?.let { if (pixels != null) pixels.inImage(it) else it }
            val item = JSONObject().put("element_index", i + 1).put("element_token", elementToken(i + 1))
                .put("role", role).put("label", element.label.take(160))
            if (box != null) item.put("frame", JSONObject().put("x", box.left).put("y", box.top)
                .put("w", box.width).put("h", box.height))
            elements.put(item)
        }
        return JSONObject().put("window_title", title).put("pid", pid).put("window_id", window)
            .put("element_count", elements.length()).put("elements", elements)
            .also { if (png != null && mode != "ax") it.put("screenshot_png_b64", png) }
    }
}

private fun Canvas.labelControls(frame: PhoneFrame, area: GuideVisualBox, count: Int) {
    val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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
        val spot = listOf(x - w - 2 to y, x to y - h, x to y, (box.right - w) to y)
            .map { (a, b) -> RectF(a, b, a + w, b + h) }
            .firstOrNull { r -> r.left >= 0 && r.top >= 0 && r.right <= width && r.bottom <= height &&
                used.none { RectF.intersects(it, r) } } ?: return@forEachIndexed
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

internal suspend fun Bitmap.encodePhoneView(
    frame: PhoneFrame, area: GuideVisualBox, count: Int, mark: Boolean,
): Pair<PhonePixels, String>? {
    val digest = visualDigest() ?: return null
    // A custom canvas has no labels in the tree. Its local OCR is never a separate network turn.
    val lines = if (frame.elements.none { it.role != PhoneRole.Scroll }) readVisualLines() ?: return null else emptyList()
    if (unsafeVisualText(lines.map { it.label })) return null
    return withContext(Dispatchers.Default) {
        var scale = min(1f, 1456f / maxOf(width, height))
        repeat(5) {
            currentCoroutineContext().ensureActive()
            val w = (width * scale).roundToInt().coerceAtLeast(1)
            val h = (height * scale).roundToInt().coerceAtLeast(1)
            val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(output)
                canvas.drawBitmap(this@encodePhoneView, null, RectF(0f, 0f, w.toFloat(), h.toFloat()),
                    Paint(Paint.FILTER_BITMAP_FLAG))
                if (mark) canvas.labelControls(frame, area, count)
                val bytes = ByteArrayOutputStream()
                if (!output.compress(Bitmap.CompressFormat.PNG, 100, bytes)) return@withContext null
                if (bytes.size() <= 610_000) return@withContext PhonePixels(area, w, h, digest, lines) to
                    Base64.getEncoder().encodeToString(bytes.toByteArray())
            } finally {
                output.recycle()
            }
            scale *= 0.73f
        }
        null
    }
}
