package app.hermes.android

import android.graphics.Canvas
import android.graphics.Paint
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
import kotlin.math.min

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
            text.append(content)

            fun mark(span: Any) = text.setSpan(span, start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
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

    private fun paragraph(
        block: AssistantRichBlock,
        width: Int,
    ): List<TranscriptPiece> {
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
                }
            }
        return pieces.ifEmpty { text(value, width, font(42)) }
    }
}
