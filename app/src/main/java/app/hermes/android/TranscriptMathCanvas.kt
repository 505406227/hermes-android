package app.hermes.android

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.TypefaceSpan
import androidx.core.graphics.withSave
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Node
import kotlin.math.max

private const val MATH_CARD_PADDING = 28f
private const val MATH_CARD_RADIUS = 26f
private const val MATH_BLOCK_BASE_SIZE = 44f
private const val MATH_MIN_FIT_SCALE = 0.45f
private const val MAX_MATH_CARD_HEIGHT = 3600

internal fun hasInlineMathDelimiter(text: String): Boolean = '$' in text || "\\(" in text || "\\[" in text

internal fun flattenInlineMathOutsideCode(text: String): String {
    if (!hasInlineMathDelimiter(text)) return text
    val document = assistantInlineSpanParser.parse(text)
    val rawRanges = mutableListOf<IntRange>()
    collectProtectedCodeRanges(document, text.length, rawRanges)
    if (rawRanges.isEmpty()) return flattenInlineMathForPicker(text)
    rawRanges.sortWith(compareBy<IntRange> { it.first }.thenBy { it.last })
    val merged = mutableListOf<IntRange>()
    for (range in rawRanges) {
        val last = merged.lastOrNull()
        if (last != null && range.first <= last.last + 1) {
            if (range.last > last.last) {
                merged[merged.lastIndex] = last.first..range.last
            }
        } else {
            merged += range
        }
    }
    return buildString(text.length) {
        var cursor = 0
        for (range in merged) {
            if (range.first > cursor) {
                append(flattenInlineMathForPicker(text.substring(cursor, range.first)))
            }
            append(text, range.first, range.last + 1)
            cursor = range.last + 1
        }
        if (cursor < text.length) {
            append(flattenInlineMathForPicker(text.substring(cursor)))
        }
    }
}

private fun collectProtectedCodeRanges(
    root: Node,
    textLength: Int,
    out: MutableList<IntRange>,
) {
    val stack = ArrayDeque<Node>()
    stack.addLast(root)
    while (stack.isNotEmpty()) {
        val node = stack.removeLast()
        if (node is FencedCodeBlock || node is IndentedCodeBlock || node is Code) {
            for (span in node.sourceSpans) {
                val start = span.inputIndex.coerceIn(0, textLength)
                val endExclusive = (span.inputIndex + span.length).coerceIn(start, textLength)
                if (endExclusive > start) {
                    out += start until endExclusive
                }
            }
            continue
        }
        var child = node.firstChild
        while (child != null) {
            stack.addLast(child)
            child = child.next
        }
    }
}

private fun isEscapedAt(
    text: String,
    index: Int,
): Boolean {
    var backslashes = 0
    var p = index - 1
    while (p >= 0 && text[p] == '\\') {
        backslashes++
        p--
    }
    return (backslashes and 1) == 1
}

private fun findUnescapedToken(
    text: String,
    start: Int,
    token: String,
): Int {
    var idx = text.indexOf(token, start)
    while (idx >= 0) {
        if (!isEscapedAt(text, idx)) return idx
        idx = text.indexOf(token, idx + 1)
    }
    return -1
}

private fun flattenInlineMathSegmentsOnly(text: String): String {
    if (!hasInlineMathDelimiter(text)) return text
    val segments = splitInlineLatexSegments(text)
    if (segments.none { it is InlineMathSegment.Math }) return text
    return buildString(text.length) {
        for (segment in segments) {
            when (segment) {
                is InlineMathSegment.Plain -> append(segment.text)
                is InlineMathSegment.Math ->
                    when (val res = segment.result) {
                        is LatexParseResult.Parsed -> res.nodes.forEach { append(it.flattenPlain()) }
                        is LatexParseResult.Fallback -> append(segment.rawDelimiterText)
                    }
            }
        }
    }
}

internal fun flattenInlineMathForPicker(text: String): String {
    if (!hasInlineMathDelimiter(text)) return text
    if ("$$" !in text && "\\[" !in text) return flattenInlineMathSegmentsOnly(text)
    val out = StringBuilder(text.length)
    val n = text.length
    var i = 0
    var plainStart = 0
    var noMoreDoubleDollar = false
    var noMoreBracketClose = false
    while (i < n) {
        val isDoubleDollar = text.startsWith("$$", i) && !isEscapedAt(text, i)
        val isBracketOpen = !isDoubleDollar && text.startsWith("\\[", i) && !isEscapedAt(text, i)
        if (!isDoubleDollar && !isBracketOpen) {
            i++
            continue
        }
        val close =
            when {
                isDoubleDollar -> {
                    if (noMoreDoubleDollar) {
                        i += 2
                        continue
                    }
                    val found = findUnescapedToken(text, i + 2, "$$")
                    if (found < 0) {
                        noMoreDoubleDollar = true
                        i += 2
                        continue
                    }
                    found
                }
                else -> {
                    if (noMoreBracketClose) {
                        i += 2
                        continue
                    }
                    val found = findUnescapedToken(text, i + 2, "\\]")
                    if (found < 0) {
                        noMoreBracketClose = true
                        i += 2
                        continue
                    }
                    found
                }
            }
        if (i > plainStart) {
            out.append(flattenInlineMathSegmentsOnly(text.substring(plainStart, i)))
        }
        val inner = text.substring(i + 2, close).trim()
        if (inner.isEmpty()) {
            out.append(text, i, close + 2)
        } else {
            when (val res = parseLatexExpression(inner)) {
                is LatexParseResult.Parsed -> {
                    val flattened = res.nodes.joinToString("") { it.flattenPlain() }
                    out.append(flattened.trim())
                }
                is LatexParseResult.Fallback -> out.append(text, i, close + 2)
            }
        }
        i = close + 2
        plainStart = i
    }
    if (plainStart < n) {
        out.append(flattenInlineMathSegmentsOnly(text.substring(plainStart)))
    }
    return out.toString()
}

internal fun appendInlineMathToSpannable(
    builder: SpannableStringBuilder,
    rawText: String,
    secondaryColor: Int,
    faintColor: Int,
) {
    if (!hasInlineMathDelimiter(rawText)) {
        builder.append(rawText)
        return
    }
    for (segment in splitInlineLatexSegments(rawText)) {
        when (segment) {
            is InlineMathSegment.Plain -> builder.append(segment.text)
            is InlineMathSegment.Math ->
                when (val res = segment.result) {
                    is LatexParseResult.Fallback -> {
                        val start = builder.length
                        builder.append(segment.rawDelimiterText)
                        builder.setSpan(TypefaceSpan("monospace"), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        builder.setSpan(ForegroundColorSpan(secondaryColor), start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    is LatexParseResult.Parsed -> {
                        for (node in res.nodes) {
                            appendInlineNode(builder, node, secondaryColor, faintColor)
                        }
                    }
                }
        }
    }
}

private fun appendInlineNode(
    builder: SpannableStringBuilder,
    node: LatexNode,
    secondaryColor: Int,
    faintColor: Int,
) {
    fun mark(
        start: Int,
        span: Any,
    ) {
        if (builder.length > start) {
            builder.setSpan(span, start, builder.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    when (node) {
        is LatexNode.Symbol -> {
            val start = builder.length
            builder.append(node.text)
            mark(start, TypefaceSpan("serif"))
            val style =
                when {
                    node.bold && node.italic -> Typeface.BOLD_ITALIC
                    node.bold -> Typeface.BOLD
                    node.italic -> Typeface.ITALIC
                    else -> Typeface.NORMAL
                }
            if (style != Typeface.NORMAL) mark(start, StyleSpan(style))
        }
        is LatexNode.TextRun -> {
            val start = builder.length
            builder.append(node.text)
            mark(start, TypefaceSpan("serif"))
            if (node.bold) mark(start, StyleSpan(Typeface.BOLD))
        }
        is LatexNode.Group -> node.children.forEach { appendInlineNode(builder, it, secondaryColor, faintColor) }
        is LatexNode.Script -> {
            appendInlineNode(builder, node.base, secondaryColor, faintColor)
            node.sub?.let {
                val start = builder.length
                appendInlineNode(builder, it, secondaryColor, faintColor)
                mark(start, SubscriptSpan())
                mark(start, RelativeSizeSpan(0.72f))
            }
            node.sup?.let {
                val start = builder.length
                appendInlineNode(builder, it, secondaryColor, faintColor)
                mark(start, SuperscriptSpan())
                mark(start, RelativeSizeSpan(0.72f))
            }
        }
        is LatexNode.Fraction -> {
            val numStart = builder.length
            appendInlineNode(builder, node.numerator, secondaryColor, faintColor)
            mark(numStart, SuperscriptSpan())
            mark(numStart, RelativeSizeSpan(0.78f))
            builder.append('⁄')
            val denStart = builder.length
            appendInlineNode(builder, node.denominator, secondaryColor, faintColor)
            mark(denStart, SubscriptSpan())
            mark(denStart, RelativeSizeSpan(0.78f))
        }
        is LatexNode.Binom -> {
            builder.append('(')
            val topStart = builder.length
            appendInlineNode(builder, node.top, secondaryColor, faintColor)
            mark(topStart, SuperscriptSpan())
            mark(topStart, RelativeSizeSpan(0.74f))
            val botStart = builder.length
            appendInlineNode(builder, node.bottom, secondaryColor, faintColor)
            mark(botStart, SubscriptSpan())
            mark(botStart, RelativeSizeSpan(0.74f))
            builder.append(')')
        }
        is LatexNode.Sqrt -> {
            node.index?.let {
                val idxStart = builder.length
                appendInlineNode(builder, it, secondaryColor, faintColor)
                mark(idxStart, SuperscriptSpan())
                mark(idxStart, RelativeSizeSpan(0.68f))
            }
            builder.append("√(")
            appendInlineNode(builder, node.radicand, secondaryColor, faintColor)
            builder.append(')')
        }
        is LatexNode.BigOp -> {
            val opStart = builder.length
            builder.append(node.symbol)
            mark(opStart, TypefaceSpan("serif"))
            node.lower?.let {
                val start = builder.length
                appendInlineNode(builder, it, secondaryColor, faintColor)
                mark(start, SubscriptSpan())
                mark(start, RelativeSizeSpan(0.72f))
            }
            node.upper?.let {
                val start = builder.length
                appendInlineNode(builder, it, secondaryColor, faintColor)
                mark(start, SuperscriptSpan())
                mark(start, RelativeSizeSpan(0.72f))
            }
        }
        is LatexNode.Accent -> {
            val start = builder.length
            builder.append(node.body.flattenPlain())
            builder.append(node.mark)
            mark(start, TypefaceSpan("serif"))
            mark(start, StyleSpan(Typeface.ITALIC))
        }
        is LatexNode.Matrix -> {
            builder.append(node.leftDelimiter)
            node.rows.forEachIndexed { rIdx, row ->
                if (rIdx > 0) builder.append("; ")
                row.forEachIndexed { cIdx, cell ->
                    if (cIdx > 0) builder.append(", ")
                    appendInlineNode(builder, cell, secondaryColor, faintColor)
                }
            }
            builder.append(node.rightDelimiter)
        }
        is LatexNode.Boxed -> {
            val start = builder.length
            builder.append(' ')
            appendInlineNode(builder, node.body, secondaryColor, faintColor)
            builder.append(' ')
            mark(start, TypefaceSpan("serif"))
            mark(start, StyleSpan(Typeface.BOLD))
            mark(start, BackgroundColorSpan(faintColor))
        }
        is LatexNode.Styled -> {
            appendInlineNode(builder, applyLatexStyle(node.body, node.bold, node.upright), secondaryColor, faintColor)
        }
        is LatexNode.Stack -> {
            appendInlineNode(builder, node.base, secondaryColor, faintColor)
            node.under?.let {
                val start = builder.length
                appendInlineNode(builder, it, secondaryColor, faintColor)
                mark(start, SubscriptSpan())
                mark(start, RelativeSizeSpan(0.72f))
            }
            node.over?.let {
                val start = builder.length
                appendInlineNode(builder, it, secondaryColor, faintColor)
                mark(start, SuperscriptSpan())
                mark(start, RelativeSizeSpan(0.72f))
            }
        }
        is LatexNode.Cancel -> {
            val start = builder.length
            appendInlineNode(builder, node.body, secondaryColor, faintColor)
            mark(start, StrikethroughSpan())
            node.to?.let {
                val toStart = builder.length
                builder.append('→')
                appendInlineNode(builder, it, secondaryColor, faintColor)
                mark(toStart, SuperscriptSpan())
                mark(toStart, RelativeSizeSpan(0.7f))
            }
        }
        is LatexNode.Tag -> {
            val start = builder.length
            builder.append("  (")
            appendInlineNode(builder, node.label, secondaryColor, faintColor)
            builder.append(')')
            mark(start, ForegroundColorSpan(secondaryColor))
        }
    }
}

private class MathBox(
    val width: Float,
    val ascent: Float,
    val descent: Float,
    val draw: Canvas.(x: Float, baselineY: Float) -> Unit,
) {
    val height: Float get() = ascent + descent
}

private fun serifPaint(
    size: Float,
    color: Int = TranscriptInk.primary,
    bold: Boolean = false,
    italic: Boolean = false,
): Paint =
    Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = size
        this.color = color
        val style =
            when {
                bold && italic -> Typeface.BOLD_ITALIC
                bold -> Typeface.BOLD
                italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
        typeface = Typeface.create(Typeface.SERIF, style)
    }

private fun strokePaint(
    color: Int = TranscriptInk.primary,
    strokeWidth: Float = 2.6f,
): Paint =
    Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        this.style = Paint.Style.STROKE
        this.strokeWidth = strokeWidth
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

private fun textBox(
    text: String,
    size: Float,
    color: Int = TranscriptInk.primary,
    bold: Boolean = false,
    italic: Boolean = false,
): MathBox {
    val paint = serifPaint(size, color, bold, italic)
    val metrics = paint.fontMetrics
    val measuredW = if (text.isEmpty()) 0f else paint.measureText(text)
    val w = if (measuredW > 0f || text.isEmpty()) measuredW else text.length * size * 0.56f
    val ascent = if (metrics != null) -metrics.ascent else size * 0.78f
    val descent = if (metrics != null) metrics.descent else size * 0.22f
    return MathBox(w, ascent, descent) { x, baselineY ->
        if (text.isNotEmpty()) drawText(text, x, baselineY, paint)
    }
}

private fun rowBox(
    boxes: List<MathBox>,
    gap: Float,
): MathBox {
    if (boxes.isEmpty()) return MathBox(0f, 0f, 0f) { _, _ -> }
    val width = boxes.sumOf { it.width.toDouble() }.toFloat() + gap * (boxes.size - 1)
    val ascent = boxes.maxOf { it.ascent }
    val descent = boxes.maxOf { it.descent }
    return MathBox(width, ascent, descent) { x, baselineY ->
        var cursor = x
        for (box in boxes) {
            box.draw(this, cursor, baselineY)
            cursor += box.width + gap
        }
    }
}

private fun drawStretchyDelimiter(
    canvas: Canvas,
    delimiter: String,
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    paint: Paint,
) {
    val midX = left + width / 2f
    val midY = top + height / 2f
    val bottom = top + height
    val path = Path()
    when (delimiter) {
        "(" -> {
            path.moveTo(left + width * 0.8f, top)
            path.quadTo(left + width * 0.1f, midY, left + width * 0.8f, bottom)
            canvas.drawPath(path, paint)
        }
        ")" -> {
            path.moveTo(left + width * 0.2f, top)
            path.quadTo(left + width * 0.9f, midY, left + width * 0.2f, bottom)
            canvas.drawPath(path, paint)
        }
        "[" -> {
            path.moveTo(left + width * 0.8f, top)
            path.lineTo(left + width * 0.25f, top)
            path.lineTo(left + width * 0.25f, bottom)
            path.lineTo(left + width * 0.8f, bottom)
            canvas.drawPath(path, paint)
        }
        "]" -> {
            path.moveTo(left + width * 0.2f, top)
            path.lineTo(left + width * 0.75f, top)
            path.lineTo(left + width * 0.75f, bottom)
            path.lineTo(left + width * 0.2f, bottom)
            canvas.drawPath(path, paint)
        }
        "{" -> {
            path.moveTo(left + width * 0.85f, top)
            path.cubicTo(left + width * 0.35f, top, left + width * 0.55f, midY - height * 0.08f, left + width * 0.15f, midY)
            path.cubicTo(left + width * 0.55f, midY + height * 0.08f, left + width * 0.35f, bottom, left + width * 0.85f, bottom)
            canvas.drawPath(path, paint)
        }
        "}" -> {
            path.moveTo(left + width * 0.15f, top)
            path.cubicTo(left + width * 0.65f, top, left + width * 0.45f, midY - height * 0.08f, left + width * 0.85f, midY)
            path.cubicTo(left + width * 0.45f, midY + height * 0.08f, left + width * 0.65f, bottom, left + width * 0.15f, bottom)
            canvas.drawPath(path, paint)
        }
        "|" -> canvas.drawLine(midX, top, midX, bottom, paint)
        "‖" -> {
            canvas.drawLine(midX - width * 0.18f, top, midX - width * 0.18f, bottom, paint)
            canvas.drawLine(midX + width * 0.18f, top, midX + width * 0.18f, bottom, paint)
        }
        else -> {
            val tp = serifPaint(max(24f, height * 0.6f), paint.color)
            canvas.drawText(delimiter, left, midY + tp.textSize * 0.35f, tp)
        }
    }
}

private fun layoutNode(
    node: LatexNode,
    size: Float,
    color: Int = TranscriptInk.primary,
): MathBox =
    when (node) {
        is LatexNode.Symbol -> textBox(node.text, size, color, node.bold, node.italic)
        is LatexNode.TextRun -> textBox(node.text, size, color, node.bold, italic = false)
        is LatexNode.Group -> rowBox(node.children.map { layoutNode(it, size, color) }, gap = size * 0.08f)
        is LatexNode.Styled -> layoutNode(applyLatexStyle(node.body, node.bold, node.upright), size, color)
        is LatexNode.Script -> {
            val base = layoutNode(node.base, size, color)
            val scriptSize = max(20f, size * 0.68f)
            val supBox = node.sup?.let { layoutNode(it, scriptSize, color) }
            val subBox = node.sub?.let { layoutNode(it, scriptSize, color) }
            val supShift = size * 0.44f
            val subShift = size * 0.24f
            val extraW = max(supBox?.width ?: 0f, subBox?.width ?: 0f) + size * 0.06f
            val ascent = max(base.ascent, supBox?.let { supShift + it.ascent } ?: 0f)
            val descent = max(base.descent, subBox?.let { subShift + it.descent } ?: 0f)
            MathBox(base.width + extraW, ascent, descent) { x, baselineY ->
                base.draw(this, x, baselineY)
                val sx = x + base.width + size * 0.04f
                supBox?.draw?.invoke(this, sx, baselineY - supShift)
                subBox?.draw?.invoke(this, sx, baselineY + subShift)
            }
        }
        is LatexNode.Fraction -> {
            val partSize = max(22f, size * 0.82f)
            val num = layoutNode(node.numerator, partSize, color)
            val den = layoutNode(node.denominator, partSize, color)
            val pad = size * 0.14f
            val w = max(num.width, den.width) + pad * 2f
            val axis = size * 0.28f
            val gap = size * 0.12f
            val rule = strokePaint(color, max(2f, size * 0.05f))
            val ascent = axis + gap + num.height
            val descent = max(0f, gap + den.height - axis)
            MathBox(w, ascent, descent) { x, baselineY ->
                val barY = baselineY - axis
                drawLine(x + 2f, barY, x + w - 2f, barY, rule)
                num.draw(this, x + (w - num.width) / 2f, barY - gap - num.descent)
                den.draw(this, x + (w - den.width) / 2f, barY + gap + den.ascent)
            }
        }
        is LatexNode.Binom -> {
            val partSize = max(22f, size * 0.82f)
            val top = layoutNode(node.top, partSize, color)
            val bot = layoutNode(node.bottom, partSize, color)
            val delimW = size * 0.34f
            val gap = size * 0.14f
            val innerW = max(top.width, bot.width)
            val totalH = top.height + gap + bot.height + size * 0.12f
            val axis = size * 0.28f
            val ascent = totalH / 2f + axis
            val descent = totalH / 2f - axis
            val stroke = strokePaint(color, max(2f, size * 0.055f))
            MathBox(delimW * 2f + innerW + 8f, ascent, descent) { x, baselineY ->
                val boxTop = baselineY - ascent
                drawStretchyDelimiter(this, "(", x, boxTop, delimW, totalH, stroke)
                drawStretchyDelimiter(this, ")", x + delimW + innerW + 8f, boxTop, delimW, totalH, stroke)
                val cx = x + delimW + 4f
                top.draw(this, cx + (innerW - top.width) / 2f, boxTop + size * 0.06f + top.ascent)
                bot.draw(this, cx + (innerW - bot.width) / 2f, boxTop + size * 0.06f + top.height + gap + bot.ascent)
            }
        }
        is LatexNode.Sqrt -> {
            val body = layoutNode(node.radicand, size, color)
            val idxSize = max(18f, size * 0.56f)
            val idxBox = node.index?.let { layoutNode(it, idxSize, color) }
            val idxOffset = idxBox?.let { max(0f, it.width - size * 0.12f) } ?: 0f
            val radW = size * 0.48f
            val topGap = size * 0.14f
            val rule = strokePaint(color, max(2.2f, size * 0.055f))
            val ascent = max(body.ascent + topGap + rule.strokeWidth, idxBox?.let { body.ascent * 0.6f + it.ascent } ?: 0f)
            val descent = body.descent + size * 0.06f
            MathBox(idxOffset + radW + body.width + 8f, ascent, descent) { x, baselineY ->
                val topY = baselineY - body.ascent - topGap
                val bottomY = baselineY + body.descent
                val midY = baselineY - body.ascent * 0.35f
                idxBox?.draw?.invoke(this, x, midY - size * 0.08f)
                val rx = x + idxOffset
                val path =
                    Path().apply {
                        moveTo(rx + radW * 0.1f, midY)
                        lineTo(rx + radW * 0.36f, bottomY)
                        lineTo(rx + radW * 0.88f, topY)
                        lineTo(rx + radW + body.width + 6f, topY)
                    }
                drawPath(path, rule)
                body.draw(this, rx + radW + 2f, baselineY)
            }
        }
        is LatexNode.BigOp -> {
            val opSize = if (node.symbol.length == 1) size * 1.32f else size
            val opBox = textBox(node.symbol, opSize, color, bold = false, italic = false)
            val limSize = max(18f, size * 0.62f)
            val upBox = node.upper?.let { layoutNode(it, limSize, color) }
            val loBox = node.lower?.let { layoutNode(it, limSize, color) }
            val w = max(opBox.width, max(upBox?.width ?: 0f, loBox?.width ?: 0f)) + 8f
            val gap = size * 0.08f
            val ascent = opBox.ascent + (upBox?.let { it.height + gap } ?: 0f)
            val descent = opBox.descent + (loBox?.let { it.height + gap } ?: 0f)
            MathBox(w, ascent, descent) { x, baselineY ->
                upBox?.draw?.invoke(this, x + (w - upBox.width) / 2f, baselineY - opBox.ascent - gap - upBox.descent)
                opBox.draw(this, x + (w - opBox.width) / 2f, baselineY)
                loBox?.draw?.invoke(this, x + (w - loBox.width) / 2f, baselineY + opBox.descent + gap + loBox.ascent)
            }
        }
        is LatexNode.Accent -> {
            val body = layoutNode(node.body, size, color)
            val stroke = strokePaint(color, max(2f, size * 0.055f))
            val gap = size * 0.1f
            val extraTop = if (node.kind == LatexAccentKind.UNDERLINE) 0f else size * 0.24f + gap
            val extraBot = if (node.kind == LatexAccentKind.UNDERLINE) size * 0.12f + gap else 0f
            MathBox(body.width + 6f, body.ascent + extraTop, body.descent + extraBot) { x, baselineY ->
                val bx = x + 3f
                body.draw(this, bx, baselineY)
                val topY = baselineY - body.ascent - gap
                when (node.kind) {
                    LatexAccentKind.BAR, LatexAccentKind.OVERLINE ->
                        drawLine(bx, topY, bx + body.width, topY, stroke)
                    LatexAccentKind.UNDERLINE -> {
                        val underY = baselineY + body.descent + gap
                        drawLine(bx, underY, bx + body.width, underY, stroke)
                    }
                    LatexAccentKind.HAT -> {
                        val p =
                            Path().apply {
                                moveTo(bx, topY)
                                lineTo(bx + body.width / 2f, topY - size * 0.18f)
                                lineTo(bx + body.width, topY)
                            }
                        drawPath(p, stroke)
                    }
                    LatexAccentKind.VEC -> {
                        val y = topY - size * 0.06f
                        val head = minOf(size * 0.12f, body.width * 0.35f)
                        val wingY = head * 0.65f
                        drawLine(bx, y, bx + body.width, y, stroke)
                        if (node.mark == "\u20D6" || node.mark == "\u20E1") {
                            drawLine(bx, y, bx + head, y - wingY, stroke)
                            drawLine(bx, y, bx + head, y + wingY, stroke)
                        }
                        if (node.mark != "\u20D6") {
                            drawLine(bx + body.width, y, bx + body.width - head, y - wingY, stroke)
                            drawLine(bx + body.width, y, bx + body.width - head, y + wingY, stroke)
                        }
                    }
                    LatexAccentKind.TILDE -> {
                        val p =
                            Path().apply {
                                moveTo(bx, topY)
                                cubicTo(
                                    bx + body.width * 0.28f,
                                    topY - size * 0.22f,
                                    bx + body.width * 0.72f,
                                    topY + size * 0.14f,
                                    bx + body.width,
                                    topY - size * 0.06f,
                                )
                            }
                        drawPath(p, stroke)
                    }
                    LatexAccentKind.DOT, LatexAccentKind.DDOT -> {
                        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
                        val cy = topY - size * 0.08f
                        val r = max(2.6f, size * 0.06f)
                        if (node.kind == LatexAccentKind.DOT) {
                            drawCircle(bx + body.width / 2f, cy, r, dotPaint)
                        } else {
                            drawCircle(bx + body.width * 0.35f, cy, r, dotPaint)
                            drawCircle(bx + body.width * 0.65f, cy, r, dotPaint)
                        }
                    }
                }
            }
        }
        is LatexNode.Matrix -> layoutMatrix(node, size, color)
        is LatexNode.Boxed -> {
            val body = layoutNode(node.body, size, color)
            val padX = size * 0.32f
            val padY = size * 0.22f
            val borderPaint = strokePaint(color, max(2.2f, size * 0.055f))
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = 0xffffffff.toInt() }
            MathBox(body.width + padX * 2f, body.ascent + padY, body.descent + padY) { x, baselineY ->
                val rect = RectF(x, baselineY - body.ascent - padY, x + body.width + padX * 2f, baselineY + body.descent + padY)
                drawRoundRect(rect, 8f, 8f, bgPaint)
                drawRoundRect(rect, 8f, 8f, borderPaint)
                body.draw(this, x + padX, baselineY)
            }
        }
        is LatexNode.Stack -> {
            val base = layoutNode(node.base, size, color)
            val noteSize = max(18f, size * 0.62f)
            val over = node.over?.let { layoutNode(it, noteSize, color) }
            val under = node.under?.let { layoutNode(it, noteSize, color) }
            val w = max(base.width, max(over?.width ?: 0f, under?.width ?: 0f)) + 6f
            val gap = size * 0.08f
            val overBraceGap = if (node.brace == LatexStackBrace.OVERBRACE) size * 0.14f else 0f
            val underBraceGap = if (node.brace == LatexStackBrace.UNDERBRACE) size * 0.14f else 0f
            val ascent = base.ascent + overBraceGap + (over?.let { it.height + gap } ?: 0f)
            val descent = base.descent + underBraceGap + (under?.let { it.height + gap } ?: 0f)
            val braceStroke = if (node.brace != LatexStackBrace.NONE) strokePaint(color, max(2f, size * 0.05f)) else null
            MathBox(w, ascent, descent) { x, baselineY ->
                if (node.brace == LatexStackBrace.OVERBRACE && braceStroke != null) {
                    val braceY = baselineY - base.ascent - overBraceGap * 0.5f
                    drawLine(x + 2f, braceY, x + w - 2f, braceY, braceStroke)
                }
                over?.draw?.invoke(
                    this,
                    x + (w - over.width) / 2f,
                    baselineY - base.ascent - overBraceGap - gap - over.descent,
                )
                base.draw(this, x + (w - base.width) / 2f, baselineY)
                if (node.brace == LatexStackBrace.UNDERBRACE && braceStroke != null) {
                    val braceY = baselineY + base.descent + underBraceGap * 0.5f
                    drawLine(x + 2f, braceY, x + w - 2f, braceY, braceStroke)
                }
                under?.draw?.invoke(
                    this,
                    x + (w - under.width) / 2f,
                    baselineY + base.descent + underBraceGap + gap + under.ascent,
                )
            }
        }
        is LatexNode.Cancel -> {
            val body = layoutNode(node.body, size, color)
            val toBox = node.to?.let { layoutNode(it, max(18f, size * 0.62f), color) }
            val strike = strokePaint(color, max(2f, size * 0.055f))
            val extraW = toBox?.let { it.width + 8f } ?: 0f
            val ascent = max(body.ascent, toBox?.let { body.ascent + it.height * 0.65f } ?: 0f)
            MathBox(body.width + extraW, ascent, body.descent) { x, baselineY ->
                body.draw(this, x, baselineY)
                drawLine(x - 2f, baselineY + body.descent, x + body.width + 2f, baselineY - body.ascent, strike)
                toBox?.draw?.invoke(this, x + body.width + 6f, baselineY - body.ascent + toBox.ascent * 0.3f)
            }
        }
        is LatexNode.Tag -> {
            val tagSize = max(18f, size * 0.86f)
            val label = layoutNode(node.label, tagSize, TranscriptInk.secondary)
            val open = textBox("(", tagSize, TranscriptInk.secondary)
            val close = textBox(")", tagSize, TranscriptInk.secondary)
            rowBox(listOf(textBox("  ", tagSize, TranscriptInk.secondary), open, label, close), gap = 0f)
        }
    }

private fun layoutMatrix(
    matrix: LatexNode.Matrix,
    size: Float,
    color: Int,
): MathBox {
    val cellSize = max(22f, size * 0.84f)
    val rowBoxes = matrix.rows.map { row -> row.map { layoutNode(it, cellSize, color) } }
    val cols = rowBoxes.maxOfOrNull { it.size } ?: 0
    val colWidths =
        FloatArray(cols) { c ->
            rowBoxes.maxOfOrNull { it.getOrNull(c)?.width ?: 0f } ?: 0f
        }
    val colGap =
        when (matrix.kind) {
            LatexMatrixKind.CASES -> cellSize * 0.72f
            LatexMatrixKind.ALIGNED -> cellSize * 0.25f
            else -> cellSize * 0.52f
        }
    val rowGap = cellSize * 0.28f
    val rowAscents = rowBoxes.map { row -> row.maxOfOrNull { it.ascent } ?: (cellSize * 0.75f) }
    val rowDescents = rowBoxes.map { row -> row.maxOfOrNull { it.descent } ?: (cellSize * 0.25f) }
    val rowHeights = rowBoxes.indices.map { rIdx -> max(cellSize, rowAscents[rIdx] + rowDescents[rIdx]) }
    val innerW = colWidths.sum() + colGap * max(0, cols - 1)
    val innerH = rowHeights.sum() + rowGap * max(0, rowBoxes.size - 1)
    val leftW = if (matrix.leftDelimiter.isNotEmpty()) size * 0.38f else 0f
    val rightW = if (matrix.rightDelimiter.isNotEmpty()) size * 0.38f else 0f
    val totalW = leftW + innerW + rightW + 8f
    val axis = size * 0.28f
    val ascent = innerH / 2f + axis
    val descent = innerH / 2f - axis
    val stroke = strokePaint(color, max(2f, size * 0.055f))
    return MathBox(totalW, ascent, descent) { x, baselineY ->
        val topY = baselineY - ascent
        if (leftW > 0f) drawStretchyDelimiter(this, matrix.leftDelimiter, x, topY, leftW, innerH, stroke)
        if (rightW > 0f) drawStretchyDelimiter(this, matrix.rightDelimiter, x + leftW + innerW + 8f, topY, rightW, innerH, stroke)
        var rowTop = topY
        rowBoxes.forEachIndexed { rIdx, row ->
            val rH = rowHeights[rIdx]
            val extra = (rH - (rowAscents[rIdx] + rowDescents[rIdx])).coerceAtLeast(0f)
            val rowBaseline = rowTop + extra / 2f + rowAscents[rIdx]
            var cx = x + leftW + 4f
            row.forEachIndexed { cIdx, cell ->
                val cw = colWidths[cIdx]
                val drawX =
                    when (matrix.kind) {
                        LatexMatrixKind.CASES, LatexMatrixKind.ALIGNED -> cx
                        LatexMatrixKind.MATRIX, LatexMatrixKind.GATHERED -> cx + (cw - cell.width) / 2f
                    }
                cell.draw(this, drawX, rowBaseline)
                cx += cw + colGap
            }
            rowTop += rH + rowGap
        }
    }
}

private fun unwrapSingleMatrix(nodes: List<LatexNode>): LatexNode.Matrix? {
    var current = nodes.singleOrNull() ?: return null
    while (current is LatexNode.Group) {
        current = current.children.singleOrNull() ?: return null
    }
    return current as? LatexNode.Matrix
}

private fun renderSingleMathBoxCard(
    box: MathBox,
    width: Int,
): TranscriptPiece? {
    if (!box.width.isFinite() || !box.height.isFinite() || !box.ascent.isFinite()) return null
    val maxContentWidth = (width - MATH_CARD_PADDING * 2f).coerceAtLeast(1f)
    if (box.width > maxContentWidth / MATH_MIN_FIT_SCALE) return null
    val fitScale =
        if (box.width > maxContentWidth && box.width > 0f) {
            (maxContentWidth / box.width).coerceIn(MATH_MIN_FIT_SCALE, 1f)
        } else {
            1f
        }
    val drawnWidth = box.width * fitScale
    val scaledHeight = box.height * fitScale
    val drawnHeight = max(MATH_BLOCK_BASE_SIZE * 0.9f, scaledHeight)
    val cardHeight = (drawnHeight + MATH_CARD_PADDING * 2f).toInt().coerceAtLeast(1)
    if (cardHeight > MAX_MATH_CARD_HEIGHT) return null
    val verticalPad = ((drawnHeight - scaledHeight) / 2f).coerceAtLeast(0f)
    val cardBg = TranscriptInk.pen(0xfff4f6fa.toInt())
    val cardBorder = strokePaint(TranscriptInk.border, 2f)
    return TranscriptPiece(cardHeight + 24) {
        val rect = RectF(0f, 0f, width.toFloat(), cardHeight.toFloat())
        drawRoundRect(rect, MATH_CARD_RADIUS, MATH_CARD_RADIUS, cardBg)
        drawRoundRect(rect, MATH_CARD_RADIUS, MATH_CARD_RADIUS, cardBorder)
        withSave {
            clipRect(
                MATH_CARD_PADDING / 2f,
                MATH_CARD_PADDING / 2f,
                width - MATH_CARD_PADDING / 2f,
                cardHeight - MATH_CARD_PADDING / 2f,
            )
            val startX = ((width - drawnWidth) / 2f).coerceAtLeast(MATH_CARD_PADDING)
            val baselineY = MATH_CARD_PADDING + verticalPad + box.ascent * fitScale
            translate(startX, baselineY)
            scale(fitScale, fitScale)
            box.draw(this, 0f, 0f)
        }
    }
}

private fun renderMathFallback(
    rawLatex: String,
    width: Int,
): List<TranscriptPiece> =
    TranscriptInk.text(
        rawLatex,
        width,
        TranscriptInk.font(36, TranscriptInk.secondary, fixed = true),
        code = "",
    )

internal fun renderMathBlockPieces(
    expression: LatexBlockExpression,
    width: Int,
): List<TranscriptPiece> {
    val parsed = expression.result as? LatexParseResult.Parsed ?: return renderMathFallback(expression.rawLatex, width)
    val fullBox = layoutNode(LatexNode.Group(parsed.nodes), MATH_BLOCK_BASE_SIZE, TranscriptInk.primary)
    renderSingleMathBoxCard(fullBox, width)?.let { return listOf(it) }
    val matrix = unwrapSingleMatrix(parsed.nodes)
    if (matrix != null && matrix.leftDelimiter.isEmpty() && matrix.rightDelimiter.isEmpty() && matrix.rows.size > 1) {
        val pieces = mutableListOf<TranscriptPiece>()
        var chunk = mutableListOf<List<LatexNode>>()
        var lastGood: TranscriptPiece? = null
        for (row in matrix.rows) {
            val candidateRows = chunk + listOf(row)
            val candidateBox = layoutMatrix(matrix.copy(rows = candidateRows), MATH_BLOCK_BASE_SIZE, TranscriptInk.primary)
            val candidatePiece = renderSingleMathBoxCard(candidateBox, width)
            if (candidatePiece != null) {
                chunk.add(row)
                lastGood = candidatePiece
            } else {
                if (lastGood == null) return renderMathFallback(expression.rawLatex, width)
                pieces += lastGood
                chunk = mutableListOf(row)
                val singleBox = layoutMatrix(matrix.copy(rows = chunk), MATH_BLOCK_BASE_SIZE, TranscriptInk.primary)
                lastGood = renderSingleMathBoxCard(singleBox, width) ?: return renderMathFallback(expression.rawLatex, width)
            }
        }
        if (lastGood != null) pieces += lastGood
        if (pieces.isNotEmpty()) return pieces
    }
    return renderMathFallback(expression.rawLatex, width)
}
