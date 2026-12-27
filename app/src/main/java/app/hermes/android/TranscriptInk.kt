package app.hermes.android

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import androidx.core.graphics.withSave
import androidx.core.graphics.withTranslation
import com.caverock.androidsvg.RenderOptions
import com.caverock.androidsvg.SVG
import kotlin.math.min
import kotlin.math.roundToInt

internal class TranscriptPiece(
    val height: Int,
    val paint: Canvas.() -> Unit,
)

internal object TranscriptInk {
    val primary = 0xff192238.toInt()
    val secondary = 0xff58667e.toInt()
    val accent = 0xff424fa4.toInt()
    val faint = 0xffeef1fb.toInt()
    val border = 0xffdee3ef.toInt()
    private val codePaper = 0xfff4f6fa.toInt()
    private const val PARAGRAPH_GAP = 24

    fun pen(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    fun font(
        size: Int,
        color: Int = primary,
        weight: Boolean = false,
        fixed: Boolean = false,
    ) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = size.toFloat()
        this.color = color
        typeface =
            when {
                fixed -> Typeface.MONOSPACE
                weight -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
                else -> Typeface.DEFAULT
            }
    }

    private fun layout(
        value: CharSequence,
        width: Int,
        font: TextPaint,
        right: Boolean = false,
    ): StaticLayout =
        StaticLayout.Builder
            .obtain(value, 0, value.length, font, width)
            .setAlignment(if (right) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(4f, 1.14f)
            .setIncludePad(true)
            .build()

    private fun styled(
        runs: List<AssistantRun>,
        prefix: String = "",
    ): CharSequence {
        val text = SpannableStringBuilder(prefix)
        for ((content, style) in runs) {
            if (content.isEmpty()) continue
            val start = text.length
            if (!style.code && hasInlineMathDelimiter(content)) {
                appendInlineMathToSpannable(text, content, secondary, faint)
            } else {
                text.append(content)
            }

            fun mark(span: Any) {
                if (text.length > start) {
                    text.setSpan(span, start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            if (style.strong) mark(StyleSpan(Typeface.BOLD))
            if (style.emphasis) mark(StyleSpan(Typeface.ITALIC))
            if (style.strikethrough) mark(StrikethroughSpan())
            if (style.url != null) mark(ForegroundColorSpan(accent))
            if (style.code) {
                mark(TypefaceSpan("monospace"))
                mark(BackgroundColorSpan(faint))
            }
        }
        return text
    }

    /** Split by real layout lines. A full paragraph travels together unless it exceeds a whole page. */
    fun text(
        content: CharSequence,
        width: Int,
        type: TextPaint,
        indent: Int = 0,
        quoted: Boolean = false,
        code: String? = null,
        gap: Int = PARAGRAPH_GAP,
    ): List<TranscriptPiece> {
        if (content.isEmpty()) return emptyList()
        val left = indent + if (quoted || code != null) 32 else 0
        val right = if (code != null) 32 else 0
        val top =
            when {
                code == null -> 0
                code.isBlank() -> 22
                else -> 72
            }
        val pieces = mutableListOf<TranscriptPiece>()
        for (range in transcriptTextRanges(content.toString())) {
            val paragraph = layout(content.subSequence(range.first, range.last + 1), width - left - right, type)
            var first = 0
            while (first < paragraph.lineCount) {
                val y = paragraph.getLineTop(first)
                var end = first + 1
                while (end < paragraph.lineCount && paragraph.getLineTop(end + 1) - y <= 3740) end++
                val height = paragraph.getLineTop(end) - y
                val bottom = top + height + if (code == null) 0 else 22
                val last = end == paragraph.lineCount && range.last == content.length - 1
                pieces +=
                    TranscriptPiece(bottom + if (last) gap else 0) {
                        if (code != null) {
                            drawRoundRect(0f, 0f, width.toFloat(), bottom.toFloat(), 26f, 26f, pen(codePaper))
                            if (code.isNotBlank()) drawText(code.take(28), 32f, 50f, font(30, secondary, true))
                        }
                        if (quoted) drawRoundRect(indent.toFloat(), 0f, indent + 7f, bottom.toFloat(), 3f, 3f, pen(border))
                        withSave {
                            clipRect(left, top, width - right, top + height)
                            translate(left.toFloat(), (top - y).toFloat())
                            paragraph.draw(this)
                        }
                    }
                first = end
            }
        }
        return pieces
    }

    private fun table(
        table: AssistantTable,
        width: Int,
    ): List<TranscriptPiece> {
        val rows = listOf(table.header) + table.rows
        if (table.columns == 0) return emptyList()
        val column = width / table.columns
        val result = mutableListOf<TranscriptPiece>()
        for ((i, row) in rows.withIndex()) {
            val head = i == 0
            val data = row.map { styled(it) }
            val layouts =
                if (column >= 185 && data.all { it.length <= 1200 }) {
                    data.mapIndexed { index, cell ->
                        layout(
                            cell,
                            column - 36,
                            font(36, if (head) accent else primary, head),
                            table.rightAligned.getOrNull(index) == true,
                        )
                    }
                } else {
                    emptyList()
                }
            val height = (layouts.maxOfOrNull { it.height } ?: 0) + 32
            if (height > 3700 || layouts.isEmpty()) {
                // Narrow or multiline cells stay paired with their column names.
                data.forEachIndexed { index, cell ->
                    val label = if (head) "" else styled(table.header.getOrNull(index).orEmpty()).toString()
                    val value = if (label.isBlank()) cell else SpannableStringBuilder(label).append("  ").append(cell)
                    result += text(value, width, font(36, if (head) accent else primary, head), quoted = true, gap = 12)
                }
                continue
            }
            result +=
                TranscriptPiece(height + if (i == rows.lastIndex) PARAGRAPH_GAP else 0) {
                    if (head) drawRect(0f, 0f, width.toFloat(), height.toFloat(), pen(faint))
                    val rule = pen(border).apply { strokeWidth = 2f }
                    drawLine(0f, height - 1f, width.toFloat(), height - 1f, rule)
                    layouts.forEachIndexed { index, cell ->
                        withTranslation((index * column + 18).toFloat(), 16f) { cell.draw(this) }
                    }
                }
        }
        return result
    }

    internal fun fallbackTextX(
        locale: HermesLocale,
        width: Float,
        textWidth: Float,
        inset: Float,
    ): Float = if (locale.isRtl) (width - inset - textWidth).coerceAtLeast(inset) else inset

    /** Restore the caller's clip and translation before drawing any error label. */
    internal inline fun renderDocument(
        canvas: Canvas,
        draw: () -> Unit,
    ): Boolean {
        val count = canvas.save()
        return try {
            draw()
            true
        } catch (_: Exception) {
            false
        } finally {
            canvas.restoreToCount(count)
        }
    }

    internal fun svgPiece(
        svg: SVG,
        width: Int,
        locale: HermesLocale = HermesLocale.ZH_CN,
    ): TranscriptPiece {
        val pad = 16
        val drawW = (width - pad * 2).coerceAtLeast(1)
        val ratio = svg.aspectRatio().takeIf { it.isFinite() && it > 0f } ?: 1f
        val drawH = (drawW / ratio).roundToInt().coerceIn(80, 1720)
        val cardH = drawH + pad * 2
        val cardBg = pen(Color.WHITE)
        val cardBorder =
            pen(border).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
            }
        val fallbackLabel = documentFallbackLabel(WebFormat.SVG, locale)
        val fallbackPaint = font(32, secondary, weight = true)
        return TranscriptPiece(cardH + PARAGRAPH_GAP) {
            val rect = RectF(0f, 0f, width.toFloat(), cardH.toFloat())
            drawRoundRect(rect, 24f, 24f, cardBg)
            drawRoundRect(rect, 24f, 24f, cardBorder)
            withSave {
                translate(pad.toFloat(), pad.toFloat())
                clipRect(0, 0, drawW, drawH)
                val rendered =
                    renderDocument(this) {
                        svg.renderToCanvas(this, RenderOptions.create().viewPort(0f, 0f, drawW.toFloat(), drawH.toFloat()))
                    }
                if (!rendered) {
                    val tx = fallbackTextX(locale, drawW.toFloat(), fallbackPaint.measureText(fallbackLabel), 16f)
                    drawText(fallbackLabel, tx, drawH / 2f + 11f, fallbackPaint)
                }
            }
        }
    }

    internal fun documentLabel(
        format: WebFormat,
        locale: HermesLocale,
    ): String {
        if (format.bitmap) return format.name
        val svg = format == WebFormat.SVG
        return when (locale) {
            HermesLocale.SYSTEM, HermesLocale.ZH_CN -> if (svg) "SVG 图" else "HTML 网页预览"
            HermesLocale.EN -> if (svg) "SVG graphic" else "HTML preview"
            HermesLocale.AR -> if (svg) "رسم SVG" else "معاينة HTML"
            HermesLocale.JA -> if (svg) "SVG 画像" else "HTML プレビュー"
            HermesLocale.KO -> if (svg) "SVG 이미지" else "HTML 미리보기"
            HermesLocale.DE -> if (svg) "SVG-Grafik" else "HTML-Vorschau"
            HermesLocale.FR -> if (svg) "Image SVG" else "Aperçu HTML"
            HermesLocale.ES -> if (svg) "Imagen SVG" else "Vista previa HTML"
            HermesLocale.PT_BR -> if (svg) "Imagem SVG" else "Prévia de HTML"
        }
    }

    internal fun documentFallbackLabel(
        format: WebFormat,
        locale: HermesLocale = HermesLocale.ZH_CN,
    ): String {
        val type = format.name
        return when (locale) {
            HermesLocale.SYSTEM, HermesLocale.ZH_CN ->
                when (format) {
                    WebFormat.SVG -> "SVG 图预览暂不可用"
                    WebFormat.HTML -> "HTML 网页预览暂不可用"
                    else -> "$type 图片预览暂不可用"
                }
            HermesLocale.EN -> "$type preview unavailable"
            HermesLocale.AR -> "تعذّر عرض معاينة $type"
            HermesLocale.JA -> "$type をプレビューできません"
            HermesLocale.KO -> "$type 미리보기를 표시할 수 없습니다"
            HermesLocale.DE -> "$type-Vorschau nicht verfügbar"
            HermesLocale.FR -> "Aperçu $type indisponible"
            HermesLocale.ES -> "Vista previa $type no disponible"
            HermesLocale.PT_BR -> "Prévia de $type indisponível"
        }
    }

    internal fun documentFallbackPiece(
        format: WebFormat,
        width: Int,
        locale: HermesLocale = HermesLocale.ZH_CN,
    ): TranscriptPiece {
        val label = documentFallbackLabel(format, locale)
        val paint = font(34, secondary, weight = true)
        val height = 104
        val cardBg = pen(codePaper)
        val cardBorder =
            pen(border).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2f
            }
        val textX = fallbackTextX(locale, width.toFloat(), paint.measureText(label), 32f)
        return TranscriptPiece(height + PARAGRAPH_GAP) {
            val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
            drawRoundRect(rect, 22f, 22f, cardBg)
            drawRoundRect(rect, 22f, 22f, cardBorder)
            drawText(label, textX, height / 2f + 12f, paint)
        }
    }

    internal fun paragraph(
        block: AssistantRichBlock,
        width: Int,
    ): List<TranscriptPiece> {
        block.mathBlock?.let { return renderMathBlockPieces(it, width) }
        block.table?.let { return table(it, width) }
        if (block.divider) return listOf(TranscriptPiece(34) { drawRect(0f, 5f, width.toFloat(), 8f, pen(border)) })
        val prefix =
            when (block.taskChecked) {
                true -> "☑  "
                false -> "□  "
                null -> block.marker?.let { "$it  " }.orEmpty()
            }
        val heading = block.heading > 0
        val weight = if (heading) maxOf(46, 60 - block.heading * 4) else 42
        val line = styled(block.runs, prefix)
        val content = if (line.isBlank() && block.images.isNotEmpty()) "图片链接" else line
        return text(
            content,
            width,
            font(weight, if (block.quoted) secondary else primary, heading),
            indent = min(5, (block.listDepth - 1).coerceAtLeast(0)) * 38,
            quoted = block.quoted,
            gap = if (block.listDepth > 0) 10 else PARAGRAPH_GAP,
        )
    }

    fun reply(
        value: String,
        width: Int,
        locale: HermesLocale = HermesLocale.ZH_CN,
        renderDocument: ((WebFormat, String, Int) -> List<TranscriptPiece>)? = null,
    ): List<TranscriptPiece> {
        val pieces =
            excerptBlocks(value).flatMap { part ->
                when (part) {
                    is ExcerptBlock.Prose -> paragraph(part.block, width)
                    is ExcerptBlock.Code ->
                        text(
                            part.text.trimEnd('\n', '\r').ifEmpty { " " },
                            width,
                            font(36, primary, fixed = true),
                            code = part.language,
                        )
                    is ExcerptBlock.Document ->
                        if (renderDocument != null) {
                            renderDocument(part.format, part.source, width)
                        } else if (part.format == WebFormat.SVG) {
                            parseAssistantSvg(part.source, darkInk = null)?.let { listOf(svgPiece(it, width, locale)) }
                                ?: listOf(documentFallbackPiece(part.format, width, locale))
                        } else {
                            listOf(documentFallbackPiece(part.format, width, locale))
                        }
                }
            }
        return pieces.ifEmpty { text(value, width, font(42)) }
    }
}
