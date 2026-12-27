package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

internal const val LATEX_MAX_LENGTH = 2_000
internal const val LATEX_MAX_DEPTH = 24

internal enum class LatexFallbackReason {
    Unclosed,
    UnsupportedMacro,
    UnbalancedBraces,
    TooComplex,
}

internal enum class LatexMatrixKind {
    MATRIX,
    CASES,
    ALIGNED,
    GATHERED,
}

internal enum class LatexStackBrace {
    NONE,
    OVERBRACE,
    UNDERBRACE,
}

internal enum class LatexAccentKind {
    HAT,
    BAR,
    OVERLINE,
    VEC,
    TILDE,
    DOT,
    DDOT,
    UNDERLINE,
}

@Immutable
internal sealed interface LatexNode {
    @Immutable
    data class Symbol(
        val text: String,
        val italic: Boolean = false,
        val bold: Boolean = false,
    ) : LatexNode

    @Immutable
    data class TextRun(
        val text: String,
        val bold: Boolean = false,
    ) : LatexNode

    @Immutable
    data class Group(
        val children: List<LatexNode>,
    ) : LatexNode

    @Immutable
    data class Script(
        val base: LatexNode,
        val sub: LatexNode?,
        val sup: LatexNode?,
    ) : LatexNode

    @Immutable
    data class Fraction(
        val numerator: LatexNode,
        val denominator: LatexNode,
    ) : LatexNode

    @Immutable
    data class Binom(
        val top: LatexNode,
        val bottom: LatexNode,
    ) : LatexNode

    @Immutable
    data class Sqrt(
        val index: LatexNode?,
        val radicand: LatexNode,
    ) : LatexNode

    @Immutable
    data class BigOp(
        val symbol: String,
        val lower: LatexNode?,
        val upper: LatexNode?,
    ) : LatexNode

    @Immutable
    data class Accent(
        val mark: String,
        val body: LatexNode,
        val kind: LatexAccentKind = LatexAccentKind.OVERLINE,
    ) : LatexNode

    @Immutable
    data class Matrix(
        val leftDelimiter: String,
        val rightDelimiter: String,
        val rows: List<List<LatexNode>>,
        val kind: LatexMatrixKind = LatexMatrixKind.MATRIX,
    ) : LatexNode

    @Immutable
    data class Boxed(
        val body: LatexNode,
    ) : LatexNode

    @Immutable
    data class Styled(
        val body: LatexNode,
        val bold: Boolean = false,
        val upright: Boolean = false,
    ) : LatexNode

    @Immutable
    data class Stack(
        val base: LatexNode,
        val over: LatexNode? = null,
        val under: LatexNode? = null,
        val brace: LatexStackBrace = LatexStackBrace.NONE,
    ) : LatexNode

    @Immutable
    data class Cancel(
        val body: LatexNode,
        val to: LatexNode? = null,
    ) : LatexNode

    @Immutable
    data class Tag(
        val label: LatexNode,
    ) : LatexNode
}

@Immutable
internal sealed interface LatexParseResult {
    @Immutable
    data class Parsed(
        val raw: String,
        val nodes: List<LatexNode>,
    ) : LatexParseResult

    @Immutable
    data class Fallback(
        val raw: String,
        val reason: LatexFallbackReason,
    ) : LatexParseResult
}

@Immutable
internal data class LatexBlockExpression(
    val rawLatex: String,
    val closed: Boolean,
    val result: LatexParseResult,
)

@Immutable
internal sealed interface InlineMathSegment {
    @Immutable
    data class Plain(
        val text: String,
    ) : InlineMathSegment

    @Immutable
    data class Math(
        val rawDelimiterText: String,
        val rawLatex: String,
        val result: LatexParseResult,
    ) : InlineMathSegment
}

/**
 * Checks whether a paragraph's trimmed text is a standalone display math block (`$$...$$` or `\[...\]`),
 * including an unclosed streaming block that degrades gracefully to raw text.
 */
internal fun parseStandaloneLatexBlock(rawParagraph: String): LatexBlockExpression? {
    val trimmed = rawParagraph.trim()
    if (trimmed.length < 2) return null
    return when {
        trimmed.startsWith("$$") -> {
            val firstClose = latexCloseOffset(trimmed, 2, "$$")
            when {
                firstClose < 0 -> {
                    val inner = trimmed.substring(2)
                    LatexBlockExpression(
                        rawLatex = trimmed,
                        closed = false,
                        result = LatexParseResult.Fallback(inner.ifBlank { trimmed }, LatexFallbackReason.Unclosed),
                    )
                }
                firstClose != trimmed.length - 2 -> null
                else -> {
                    val inner = trimmed.substring(2, firstClose).trim()
                    if (inner.isEmpty()) return null
                    LatexBlockExpression(inner, closed = true, result = parseLatexExpression(inner))
                }
            }
        }
        trimmed.startsWith("\\[") -> {
            val firstClose = latexCloseOffset(trimmed, 2, "\\]")
            when {
                firstClose < 0 -> {
                    val inner = trimmed.substring(2)
                    LatexBlockExpression(
                        rawLatex = trimmed,
                        closed = false,
                        result = LatexParseResult.Fallback(inner.ifBlank { trimmed }, LatexFallbackReason.Unclosed),
                    )
                }
                firstClose != trimmed.length - 2 -> null
                else -> {
                    val inner = trimmed.substring(2, firstClose).trim()
                    if (inner.isEmpty()) return null
                    LatexBlockExpression(inner, closed = true, result = parseLatexExpression(inner))
                }
            }
        }
        else -> {
            val name = matchingStandaloneEnvName(trimmed) ?: return null
            val closer = "\\end{$name}"
            val close = latexCloseOffset(trimmed, trimmed.indexOf('}') + 1, closer)
            when {
                close < 0 ->
                    LatexBlockExpression(
                        rawLatex = trimmed,
                        closed = false,
                        result = LatexParseResult.Fallback(trimmed, LatexFallbackReason.Unclosed),
                    )
                close == trimmed.length - closer.length ->
                    LatexBlockExpression(
                        trimmed,
                        closed = true,
                        result = parseLatexExpression(trimmed),
                    )
                else -> null
            }
        }
    }
}

internal val STANDALONE_MATH_ENVIRONMENTS: Set<String> =
    setOf(
        "equation",
        "equation*",
        "align",
        "align*",
        "aligned",
        "alignedat",
        "alignedat*",
        "gather",
        "gather*",
        "gathered",
        "multline",
        "multline*",
        "eqnarray",
        "eqnarray*",
        "flalign",
        "flalign*",
        "alignat",
        "alignat*",
        "cases",
        "cases*",
        "rcases",
        "rcases*",
        "dcases",
        "dcases*",
        "drcases",
        "drcases*",
        "split",
        "subequations",
    )

internal fun matchingStandaloneEnvName(trimmed: String): String? {
    if (!trimmed.startsWith("\\begin{")) return null
    val nameEnd = trimmed.indexOf('}', 7)
    if (nameEnd <= 7) return null
    val env = trimmed.substring(7, nameEnd).trim()
    return env.takeIf { it in STANDALONE_MATH_ENVIRONMENTS }
}

/**
 * Splits a plain prose text string into plain segments and inline LaTeX math segments
 * (`$...$`, `$$...$$`, `\(...\)`, and single-line `\[...\]`).
 * Strictly guards against currency values like `$5 到 $10`, `USD $100`, `$5-$10`, `$1,000$`, and unclosed `$`.
 */
internal fun splitInlineLatexSegments(text: String): List<InlineMathSegment> {
    if ('$' !in text && "\\(" !in text && "\\[" !in text) return listOf(InlineMathSegment.Plain(text))
    val out = mutableListOf<InlineMathSegment>()
    val plainBuf = StringBuilder()
    var i = 0
    val n = text.length
    val delimiters = LatexDelimiters(text)

    fun flushPlain() {
        if (plainBuf.isNotEmpty()) {
            out += InlineMathSegment.Plain(plainBuf.toString())
            plainBuf.setLength(0)
        }
    }

    while (i < n) {
        if (text[i] == '\\') {
            val pairs = latexEscapePairs(text, i)
            if (pairs > 0) {
                if (hasLatexPunctuation(text, i + pairs * 2)) {
                    repeat(pairs) { plainBuf.append('\\') }
                } else {
                    plainBuf.append(text, i, i + pairs * 2)
                }
                i += pairs * 2
                continue
            }
        }
        if (text[i] == '\\' && i + 1 < n && text[i + 1] == '$') {
            plainBuf.append('$')
            i += 2
            continue
        }
        if (text[i] == '\\' && i + 1 < n && (text[i + 1] == '(' || text[i + 1] == '[')) {
            val closer = if (text[i + 1] == '(') "\\)" else "\\]"
            val close = delimiters.onLine(i + 2, closer)
            if (close > i + 2) {
                val raw = text.substring(i + 2, close).trim()
                if (raw.isNotEmpty()) {
                    flushPlain()
                    out += InlineMathSegment.Math(text.substring(i, close + 2), raw, parseLatexExpression(raw))
                    i = close + 2
                    continue
                }
            }
            plainBuf.append(text[i])
            i++
            continue
        }
        if (text[i] == '$') {
            if (i + 1 < n && text[i + 1] == '$') {
                // Inline $$...$$ inside a line: handle only if closed on same text without whitespace break
                val close = delimiters.onLine(i + 2, "$$")
                if (close > i + 2) {
                    val raw = text.substring(i + 2, close).trim()
                    if (raw.isNotEmpty()) {
                        flushPlain()
                        out += InlineMathSegment.Math(text.substring(i, close + 2), raw, parseLatexExpression(raw))
                        i = close + 2
                        continue
                    }
                }
                plainBuf.append("$$")
                i += 2
                continue
            }
            val close = findClosingInlineDollar(text, i)
            if (close > i + 1) {
                val raw = text.substring(i + 1, close)
                if (isLikelyMathNotCurrency(raw)) {
                    flushPlain()
                    out += InlineMathSegment.Math(text.substring(i, close + 1), raw, parseLatexExpression(raw))
                    i = close + 1
                    continue
                }
            }
        }
        plainBuf.append(text[i])
        i++
    }
    flushPlain()
    return out
}

// A Markdown escape pair renders one literal backslash. Leave any odd last slash for
// the dollar escape or TeX delimiter itself. Both the masking and drawing passes use this rule.
internal fun latexEscapePairs(
    text: String,
    start: Int,
): Int {
    if (text.getOrNull(start + 1) != '\\') return 0
    var end = start + 2
    while (end < text.length && text[end] == '\\') end++
    return (end - start) / 2
}

internal fun hasLatexPunctuation(
    text: String,
    offset: Int,
): Boolean {
    val end = if (text.getOrNull(offset) == '\\') offset + 1 else offset
    return end < text.length && text[end] in "$(["
}

/**
 * Monotone queries, with one cached hit (including exhaustion) per supported delimiter.
 * A line of repeated unmatched openers is scanned once instead of once per opener.
 */
internal class LatexDelimiters(
    private val text: CharSequence,
) {
    private val hits = mutableMapOf<String, Int>()
    private var lineEnd = -1

    fun next(
        start: Int,
        token: String,
    ): Int {
        val previous = hits[token]
        if (previous != null && (previous < 0 || previous >= start)) return previous
        return latexCloseOffset(text, start, token).also { hits[token] = it }
    }

    fun onLine(
        start: Int,
        token: String,
    ): Int {
        if (start > lineEnd) {
            lineEnd = start
            while (lineEnd < text.length && text[lineEnd] != '\n' && text[lineEnd] != '\r') lineEnd++
        }
        val at = next(start, token)
        return if (at < lineEnd) at else -1
    }
}

internal fun latexCloseOffset(
    text: CharSequence,
    start: Int,
    token: String,
): Int {
    var i = start
    while (i <= text.length - token.length) {
        if (text[i] == token[0] && text.regionMatches(i, token, 0, token.length)) return i
        i += if (text[i] == '\\') 2 else 1
    }
    return -1
}

internal fun findClosingInlineDollar(
    text: String,
    openIndex: Int,
): Int {
    val n = text.length
    if (openIndex + 1 >= n) return -1
    val afterOpen = text[openIndex + 1]
    if (afterOpen.isWhitespace() || afterOpen == '$') return -1
    var i = openIndex + 1
    while (i < n) {
        val c = text[i]
        if (c == '\n' || c == '\r') return -1
        if (c == '`') {
            // TeX opening quotes are two grave accents; a Markdown code span stays literal.
            if (text.getOrNull(i + 1) != '`') return -1
            i += 2
            continue
        }
        if (c == '\\' && i + 1 < n) {
            i += 2
            continue
        }
        if (c == '$') {
            val beforeClose = text[i - 1]
            val afterClose = if (i + 1 < n) text[i + 1] else null
            if (!beforeClose.isWhitespace() && (afterClose == null || (!afterClose.isDigit() && afterClose != '$'))) {
                return i
            }
            return -1
        }
        i++
    }
    return -1
}

internal fun isLikelyMathNotCurrency(inner: String): Boolean {
    if (inner.isBlank()) return false
    // Thousands-grouped monetary amounts such as "1,000" or "12,500.00" are unlikely to be inline math.
    // Plain numbers like "$0$", "$1$", "$3.14$" or "$-1$" are valid mathematical expressions.
    if (THOUSANDS_CURRENCY_NUMBER.matches(inner.trim())) return false
    // Reject obvious Chinese prose sentence caught between two unrelated '$' signs.
    val cjkCount = inner.count { it in '\u4e00'..'\u9fff' }
    if (
        cjkCount > 0 &&
        "\\text" !in inner &&
        "\\textbf" !in inner &&
        "\\textit" !in inner &&
        "\\textrm" !in inner &&
        "\\mathrm" !in inner &&
        "\\operatorname" !in inner &&
        "\\mbox" !in inner &&
        "\\emph" !in inner
    ) {
        return false
    }
    return true
}

internal fun parseLatexExpression(raw: String): LatexParseResult {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return LatexParseResult.Fallback(raw, LatexFallbackReason.Unclosed)
    if (trimmed.length > LATEX_MAX_LENGTH) return LatexParseResult.Fallback(raw, LatexFallbackReason.TooComplex)
    val parser = LatexRecursiveParser(trimmed)
    return try {
        val nodes = parser.parseSequence(stopOn = null, depth = 0)
        if (!parser.isAtEnd) {
            LatexParseResult.Fallback(raw, LatexFallbackReason.UnbalancedBraces)
        } else {
            LatexParseResult.Parsed(trimmed, nodes)
        }
    } catch (fallback: LatexFallbackException) {
        LatexParseResult.Fallback(raw, fallback.reason)
    }
}

private class LatexFallbackException(
    val reason: LatexFallbackReason,
) : Exception()

private class LatexRecursiveParser(
    private val src: String,
) {
    private var pos = 0
    val isAtEnd: Boolean get() = pos >= src.length

    fun parseSequence(
        stopOn: Set<String>?,
        depth: Int,
    ): List<LatexNode> {
        if (depth > LATEX_MAX_DEPTH) throw LatexFallbackException(LatexFallbackReason.TooComplex)
        val items = mutableListOf<LatexNode>()
        while (pos < src.length) {
            skipWhitespace()
            if (pos >= src.length) break
            if (stopOn != null) {
                if (stopOn.any { src.startsWith(it, pos) }) break
            }
            if (src[pos] == '}') {
                if (stopOn != null && "}" in stopOn) break
                throw LatexFallbackException(LatexFallbackReason.UnbalancedBraces)
            }
            val atom = parseAtom(depth)
            val combined = attachScripts(atom, depth)
            items += combined
        }
        return items
    }

    private fun attachScripts(
        base: LatexNode,
        depth: Int,
    ): LatexNode {
        var sub: LatexNode? = null
        var sup: LatexNode? = null
        while (true) {
            skipWhitespace()
            if (pos >= src.length) break
            when {
                src[pos] == '_' -> {
                    pos++
                    sub = parseRequiredArg(depth + 1)
                }
                src[pos] == '^' -> {
                    pos++
                    sup = parseRequiredArg(depth + 1)
                }
                consumeLimitsModifier() -> Unit
                else -> break
            }
        }
        if (sub == null && sup == null) return base
        if (base is LatexNode.Stack && base.brace == LatexStackBrace.OVERBRACE && sup != null && base.over == null) {
            val stacked = base.copy(over = sup)
            return if (sub != null) LatexNode.Script(stacked, sub, null) else stacked
        }
        if (base is LatexNode.Stack && base.brace == LatexStackBrace.UNDERBRACE && sub != null && base.under == null) {
            val stacked = base.copy(under = sub)
            return if (sup != null) LatexNode.Script(stacked, null, sup) else stacked
        }
        return if (base is LatexNode.BigOp && base.lower == null && base.upper == null) {
            base.copy(lower = sub, upper = sup)
        } else {
            LatexNode.Script(base, sub, sup)
        }
    }

    private fun consumeLimitsModifier(): Boolean {
        val mod =
            when {
                src.startsWith("\\limits", pos) -> "\\limits"
                src.startsWith("\\nolimits", pos) -> "\\nolimits"
                else -> return false
            }
        val after = pos + mod.length
        if (after < src.length && src[after].isLetter()) return false
        pos = after
        return true
    }

    private fun parseAtom(depth: Int): LatexNode {
        if (depth > LATEX_MAX_DEPTH) throw LatexFallbackException(LatexFallbackReason.TooComplex)
        skipWhitespace()
        if (pos >= src.length) throw LatexFallbackException(LatexFallbackReason.Unclosed)
        return when (val c = src[pos]) {
            '{' -> {
                pos++
                val children = parseSequence(setOf("}"), depth + 1)
                if (pos >= src.length || src[pos] != '}') {
                    throw LatexFallbackException(LatexFallbackReason.UnbalancedBraces)
                }
                pos++
                LatexNode.Group(children)
            }
            '\\' -> parseCommand(depth)
            else -> {
                val cp = src.codePointAt(pos)
                val charCount = Character.charCount(cp)
                val glyph = src.substring(pos, pos + charCount)
                pos += charCount
                when {
                    Character.isLetter(cp) -> LatexNode.Symbol(glyph, italic = cp !in 0x1D400..0x1D7FF)
                    cp == '-'.code -> LatexNode.Symbol("−")
                    cp == '*'.code -> LatexNode.Symbol("·")
                    cp == '\''.code -> LatexNode.Symbol("′")
                    else -> LatexNode.Symbol(glyph)
                }
            }
        }
    }

    private fun parseRequiredArg(depth: Int): LatexNode {
        if (depth > LATEX_MAX_DEPTH) throw LatexFallbackException(LatexFallbackReason.TooComplex)
        skipWhitespace()
        if (pos >= src.length) throw LatexFallbackException(LatexFallbackReason.Unclosed)
        return if (src[pos] == '{') {
            pos++
            val children = parseSequence(setOf("}"), depth)
            if (pos >= src.length || src[pos] != '}') {
                throw LatexFallbackException(LatexFallbackReason.UnbalancedBraces)
            }
            pos++
            LatexNode.Group(children)
        } else {
            parseAtom(depth)
        }
    }

    private fun parseCommand(depth: Int): LatexNode {
        if (depth > LATEX_MAX_DEPTH) throw LatexFallbackException(LatexFallbackReason.TooComplex)
        pos++ // skip '\'
        if (pos >= src.length) throw LatexFallbackException(LatexFallbackReason.Unclosed)
        val first = src[pos]
        if (!first.isLetter()) {
            pos++
            return when (first) {
                ',', ';', ':', '>', ' ' -> LatexNode.TextRun(" ")
                '!' -> LatexNode.TextRun("")
                '{', '}', '%', '$', '&', '_', '#', '|' -> LatexNode.Symbol(if (first == '|') "‖" else first.toString())
                '\\' -> LatexNode.TextRun("\n")
                else -> throw LatexFallbackException(LatexFallbackReason.UnsupportedMacro)
            }
        }
        val start = pos
        while (pos < src.length && src[pos].isLetter()) pos++
        val cmd = src.substring(start, pos)
        if (pos < src.length && src[pos] == '*') pos++

        when (cmd) {
            "frac", "dfrac", "tfrac", "cfrac" -> {
                val num = parseRequiredArg(depth + 1)
                val den = parseRequiredArg(depth + 1)
                return LatexNode.Fraction(num, den)
            }
            "binom", "dbinom", "tbinom" -> {
                val top = parseRequiredArg(depth + 1)
                val bottom = parseRequiredArg(depth + 1)
                return LatexNode.Binom(top, bottom)
            }
            "sqrt" -> {
                skipWhitespace()
                val idx =
                    if (pos < src.length && src[pos] == '[') {
                        pos++
                        val inside = parseSequence(setOf("]"), depth + 1)
                        if (pos >= src.length || src[pos] != ']') throw LatexFallbackException(LatexFallbackReason.UnbalancedBraces)
                        pos++
                        LatexNode.Group(inside)
                    } else {
                        null
                    }
                val body = parseRequiredArg(depth + 1)
                return LatexNode.Sqrt(idx, body)
            }
            "boxed", "fbox" -> {
                val body = parseRequiredArg(depth + 1)
                return LatexNode.Boxed(body)
            }
            "text", "textrm", "mbox", "textup", "textnormal", "textit", "texttt", "textsf", "emph" -> {
                val text = readRawBraceGroup()
                return LatexNode.TextRun(text, bold = false)
            }
            "mathrm", "operatorname" -> {
                val text = cleanTexSpaces(readRawArgOrSingleToken())
                return LatexNode.TextRun(text, bold = false)
            }
            "textbf" -> {
                val text = readRawBraceGroup()
                return LatexNode.TextRun(text, bold = true)
            }
            "mathbf", "boldsymbol", "bm", "pmb" -> {
                val arg = parseRequiredArg(depth + 1)
                return LatexNode.Styled(arg, bold = true, upright = cmd != "boldsymbol" && cmd != "bm")
            }
            "mathbb" -> {
                val rawLetters = readRawArgOrSingleToken()
                val mapped = rawLetters.map { BLACKBOARD_MAP[it] ?: it.toString() }.joinToString("")
                return LatexNode.Symbol(mapped, italic = false)
            }
            "mathcal", "mathit", "mathsf", "mathtt", "mathfrak", "mathscr" -> {
                val arg = parseRequiredArg(depth + 1)
                return arg
            }
            "overset", "stackrel" -> {
                val over = parseRequiredArg(depth + 1)
                val base = parseRequiredArg(depth + 1)
                return LatexNode.Stack(base = base, over = over)
            }
            "underset" -> {
                val under = parseRequiredArg(depth + 1)
                val base = parseRequiredArg(depth + 1)
                return LatexNode.Stack(base = base, under = under)
            }
            "overbrace" -> {
                val base = parseRequiredArg(depth + 1)
                return LatexNode.Stack(base = base, brace = LatexStackBrace.OVERBRACE)
            }
            "underbrace" -> {
                val base = parseRequiredArg(depth + 1)
                return LatexNode.Stack(base = base, brace = LatexStackBrace.UNDERBRACE)
            }
            "xrightarrow", "xleftarrow", "xRightarrow", "xLeftarrow", "xleftrightarrow", "xLeftrightarrow" -> {
                skipWhitespace()
                val under =
                    if (pos < src.length && src[pos] == '[') {
                        pos++
                        val inside = parseSequence(setOf("]"), depth + 1)
                        if (pos >= src.length || src[pos] != ']') throw LatexFallbackException(LatexFallbackReason.UnbalancedBraces)
                        pos++
                        LatexNode.Group(inside)
                    } else {
                        null
                    }
                val over = parseRequiredArg(depth + 1)
                val arrow =
                    when (cmd) {
                        "xrightarrow" -> "⟶"
                        "xleftarrow" -> "⟵"
                        "xRightarrow" -> "⟹"
                        "xLeftarrow" -> "⟸"
                        "xleftrightarrow" -> "⟷"
                        else -> "⟺"
                    }
                return LatexNode.Stack(base = LatexNode.Symbol(arrow), over = over, under = under)
            }
            "substack" -> {
                val raw = readRawBraceGroup()
                val rows =
                    splitTopLevelLatexRows(raw).map { rowText ->
                        val rowParser = LatexRecursiveParser(rowText.trim())
                        listOf(LatexNode.Group(rowParser.parseSequence(stopOn = null, depth = depth + 1)))
                    }
                return LatexNode.Matrix(leftDelimiter = "", rightDelimiter = "", rows = rows, kind = LatexMatrixKind.GATHERED)
            }
            "intertext", "shortintertext" -> {
                return LatexNode.TextRun(cleanTexSpaces(readRawBraceGroup()), bold = false)
            }
            "lt" -> return LatexNode.Symbol("<")
            "gt" -> return LatexNode.Symbol(">")
            "cancel", "bcancel", "xcancel" -> {
                val body = parseRequiredArg(depth + 1)
                return LatexNode.Cancel(body = body)
            }
            "cancelto" -> {
                val to = parseRequiredArg(depth + 1)
                val body = parseRequiredArg(depth + 1)
                return LatexNode.Cancel(body = body, to = to)
            }
            "tag" -> {
                val label = parseRequiredArg(depth + 1)
                return LatexNode.Tag(label = label)
            }
            "label" -> {
                readRawBraceGroup()
                return LatexNode.TextRun("")
            }
            "color" -> {
                readRawBraceGroup()
                return LatexNode.TextRun("")
            }
            "textcolor" -> {
                readRawBraceGroup()
                return parseRequiredArg(depth + 1)
            }
            "smash" -> {
                skipWhitespace()
                if (pos < src.length && src[pos] == '[') {
                    val closeBracket = src.indexOf(']', pos + 1)
                    if (closeBracket > pos) pos = closeBracket + 1
                }
                return parseRequiredArg(depth + 1)
            }
            "mathrel", "mathbin", "mathord", "mathopen", "mathclose", "mathpunct", "mathop", "mathclap", "mathllap", "mathrlap" -> {
                return parseRequiredArg(depth + 1)
            }
            "hat", "widehat" -> return LatexNode.Accent("\u0302", parseRequiredArg(depth + 1), LatexAccentKind.HAT)
            "bar" -> return LatexNode.Accent("\u0304", parseRequiredArg(depth + 1), LatexAccentKind.BAR)
            "overline" -> return LatexNode.Accent("\u0304", parseRequiredArg(depth + 1), LatexAccentKind.OVERLINE)
            "underline" -> return LatexNode.Accent("\u0332", parseRequiredArg(depth + 1), LatexAccentKind.UNDERLINE)
            "vec", "overrightarrow" -> return LatexNode.Accent("\u20D7", parseRequiredArg(depth + 1), LatexAccentKind.VEC)
            "overleftarrow" -> return LatexNode.Accent("\u20D6", parseRequiredArg(depth + 1), LatexAccentKind.VEC)
            "overleftrightarrow" -> return LatexNode.Accent("\u20E1", parseRequiredArg(depth + 1), LatexAccentKind.VEC)
            "tilde", "widetilde" -> return LatexNode.Accent("\u0303", parseRequiredArg(depth + 1), LatexAccentKind.TILDE)
            "dot" -> return LatexNode.Accent("\u0307", parseRequiredArg(depth + 1), LatexAccentKind.DOT)
            "ddot" -> return LatexNode.Accent("\u0308", parseRequiredArg(depth + 1), LatexAccentKind.DDOT)
            "not" -> return parseNegatedSymbol(depth + 1)
            "hspace", "vspace", "phantom", "hphantom" -> {
                readRawBraceGroup()
                return LatexNode.TextRun(" ")
            }
            "vphantom" -> {
                readRawBraceGroup()
                return LatexNode.TextRun("")
            }
            "kern", "mkern" -> {
                skipWhitespace()
                while (pos < src.length && (src[pos].isDigit() || src[pos] in "+-." || src[pos].isLetter())) pos++
                return LatexNode.TextRun(" ")
            }
            "enspace", "thinspace", "medspace", "thickspace" -> return LatexNode.TextRun(" ")
            "negthinspace", "strut", "allowbreak", "mathstrut" -> return LatexNode.TextRun("")
            "left", "right", "big", "Big", "bigg", "Bigg", "bigl", "bigr", "Bigl", "Bigr",
            "biggl", "biggr", "Biggl", "Biggr", "bigm", "Bigm", "biggm", "Biggm", "middle",
            -> {
                skipWhitespace()
                if (pos >= src.length) throw LatexFallbackException(LatexFallbackReason.Unclosed)
                if (src[pos] == '.') {
                    pos++
                    return LatexNode.TextRun("")
                }
                if (src[pos] == '\\') return parseCommand(depth + 1)
                val delim = src[pos++]
                return LatexNode.Symbol(delim.toString())
            }
            "limits", "nolimits", "displaystyle", "textstyle", "scriptstyle", "scriptscriptstyle",
            "nonumber", "notag", "hline", "hdashline",
            -> return LatexNode.TextRun("")
            "quad" -> return LatexNode.TextRun("  ")
            "qquad" -> return LatexNode.TextRun("    ")
            "begin" -> return parseEnvironment(depth + 1)
        }

        BIG_OPERATORS[cmd]?.let { return LatexNode.BigOp(it, null, null) }
        GREEK_AND_SYMBOLS[cmd]?.let { return LatexNode.Symbol(it) }
        UPRIGHT_FUNCTIONS[cmd]?.let { return LatexNode.TextRun(it) }
        throw LatexFallbackException(LatexFallbackReason.UnsupportedMacro)
    }

    private fun parseNegatedSymbol(depth: Int): LatexNode {
        if (depth > LATEX_MAX_DEPTH) throw LatexFallbackException(LatexFallbackReason.TooComplex)
        skipWhitespace()
        if (pos >= src.length) return LatexNode.Symbol("¬")
        if (src[pos] == '=') {
            pos++
            return LatexNode.Symbol("≠")
        }
        if (src[pos] == '<') {
            pos++
            return LatexNode.Symbol("≮")
        }
        if (src[pos] == '>') {
            pos++
            return LatexNode.Symbol("≯")
        }
        if (src[pos] == '\\') {
            val next = parseCommand(depth)
            val mapped =
                when ((next as? LatexNode.Symbol)?.text) {
                    "∈" -> "∉"
                    "⊂" -> "⊄"
                    "⊆" -> "⊈"
                    "⊃" -> "⊅"
                    "⊇" -> "⊉"
                    "≡" -> "≢"
                    "≈" -> "≉"
                    "∼" -> "≁"
                    "≤" -> "≰"
                    "≥" -> "≱"
                    else -> null
                }
            if (mapped != null) return LatexNode.Symbol(mapped)
            return LatexNode.Group(listOf(LatexNode.Symbol("¬"), next))
        }
        return LatexNode.Symbol("¬")
    }

    private fun parseEnvironment(depth: Int): LatexNode {
        if (depth > LATEX_MAX_DEPTH) throw LatexFallbackException(LatexFallbackReason.TooComplex)
        val env = readRawBraceGroup().trim()
        val (leftDelim, rightDelim, kind) =
            when (env) {
                "pmatrix", "pmatrix*" -> Triple("(", ")", LatexMatrixKind.MATRIX)
                "bmatrix", "bmatrix*" -> Triple("[", "]", LatexMatrixKind.MATRIX)
                "Bmatrix", "Bmatrix*" -> Triple("{", "}", LatexMatrixKind.MATRIX)
                "vmatrix", "vmatrix*" -> Triple("|", "|", LatexMatrixKind.MATRIX)
                "Vmatrix", "Vmatrix*" -> Triple("‖", "‖", LatexMatrixKind.MATRIX)
                "matrix", "smallmatrix", "array" -> Triple("", "", LatexMatrixKind.MATRIX)
                "cases", "cases*", "dcases", "dcases*" -> Triple("{", "", LatexMatrixKind.CASES)
                "rcases", "rcases*", "drcases", "drcases*" -> Triple("", "}", LatexMatrixKind.CASES)
                "aligned", "align", "align*", "split", "equation", "equation*",
                "eqnarray", "eqnarray*", "multline", "multline*", "flalign", "flalign*",
                "alignat", "alignat*", "alignedat", "alignedat*", "subequations",
                -> Triple("", "", LatexMatrixKind.ALIGNED)
                "gathered", "gather", "gather*" -> Triple("", "", LatexMatrixKind.GATHERED)
                else -> throw LatexFallbackException(LatexFallbackReason.UnsupportedMacro)
            }
        if (env == "array" || env == "alignat" || env == "alignat*" || env == "alignedat" || env == "alignedat*") {
            skipWhitespace()
            if (pos < src.length && src[pos] == '{') {
                // Consume column alignment spec like {ccc} or column count like {2}
                readRawBraceGroup()
            }
        }
        if (env.endsWith("matrix*")) {
            skipWhitespace()
            if (pos < src.length && src[pos] == '[') {
                val closeBracket = src.indexOf(']', pos + 1)
                if (closeBracket > pos) pos = closeBracket + 1
            }
        }
        val endMarker = "\\end{$env}"
        val rows = mutableListOf<List<LatexNode>>()
        var currentRow = mutableListOf<LatexNode>()
        while (pos < src.length) {
            val cellNodes = parseSequence(setOf("&", "\\\\", endMarker), depth)
            currentRow += LatexNode.Group(cellNodes)
            skipWhitespace()
            when {
                src.startsWith("&", pos) -> pos++
                src.startsWith("\\\\", pos) -> {
                    pos += 2
                    // Skip optional row spacing like \\[4pt], keeping row-leading math like [b].
                    var afterBreak = pos
                    while (afterBreak < src.length && src[afterBreak].isWhitespace()) afterBreak++
                    if (afterBreak < src.length && src[afterBreak] == '[') {
                        val closeBracket = src.indexOf(']', afterBreak + 1)
                        if (closeBracket > afterBreak) {
                            val spec = src.substring(afterBreak + 1, closeBracket)
                            if (TEX_ROW_SPACING_REGEX.matches(spec)) {
                                pos = closeBracket + 1
                            }
                        }
                    }
                    rows += currentRow
                    currentRow = mutableListOf()
                }
                src.startsWith(endMarker, pos) -> {
                    pos += endMarker.length
                    val hasNonEmptyCell = currentRow.any { cell -> (cell as? LatexNode.Group)?.children?.isNotEmpty() == true }
                    if (hasNonEmptyCell || rows.isEmpty()) {
                        rows += currentRow
                    }
                    return LatexNode.Matrix(leftDelim, rightDelim, rows, kind)
                }
                else -> throw LatexFallbackException(LatexFallbackReason.Unclosed)
            }
        }
        throw LatexFallbackException(LatexFallbackReason.Unclosed)
    }

    private fun readRawBraceGroup(): String {
        skipWhitespace()
        if (pos >= src.length || src[pos] != '{') throw LatexFallbackException(LatexFallbackReason.UnbalancedBraces)
        pos++
        val start = pos
        var braceDepth = 1
        while (pos < src.length && braceDepth > 0) {
            val c = src[pos]
            if (c == '\\' && pos + 1 < src.length) {
                pos += 2
                continue
            }
            if (c == '{') braceDepth++
            if (c == '}') braceDepth--
            pos++
        }
        if (braceDepth != 0) throw LatexFallbackException(LatexFallbackReason.UnbalancedBraces)
        return src.substring(start, pos - 1)
    }

    private fun readRawArgOrSingleToken(): String {
        skipWhitespace()
        if (pos >= src.length) throw LatexFallbackException(LatexFallbackReason.UnbalancedBraces)
        if (src[pos] == '{') return readRawBraceGroup()
        val cp = src.codePointAt(pos)
        if (cp == '}'.code || cp == '\\'.code) throw LatexFallbackException(LatexFallbackReason.UnbalancedBraces)
        val count = Character.charCount(cp)
        val token = src.substring(pos, pos + count)
        pos += count
        return token
    }

    private fun cleanTexSpaces(raw: String): String {
        if ('\\' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        val n = raw.length
        while (i < n) {
            if (raw[i] == '\\' && i + 1 < n) {
                val next = raw[i + 1]
                when {
                    next == '\\' -> {
                        out.append("\\\\")
                        i += 2
                    }
                    raw.startsWith("\\qquad", i) && !raw.getOrNull(i + 6).isAsciiLetter() -> {
                        out.append("    ")
                        i += 6
                    }
                    raw.startsWith("\\quad", i) && !raw.getOrNull(i + 5).isAsciiLetter() -> {
                        out.append("  ")
                        i += 5
                    }
                    next == ',' || next == ';' || next == ':' || next == '>' || next == ' ' -> {
                        out.append(' ')
                        i += 2
                    }
                    next == '!' -> {
                        i += 2
                    }
                    else -> {
                        out.append(raw[i])
                        i++
                    }
                }
            } else {
                out.append(raw[i])
                i++
            }
        }
        return out.toString()
    }

    private fun skipWhitespace() {
        while (pos < src.length && src[pos].isWhitespace()) pos++
    }
}

private fun Char?.isAsciiLetter(): Boolean = this != null && (this in 'a'..'z' || this in 'A'..'Z')

private val TEX_ROW_SPACING_REGEX =
    Regex("""^\s*[+-]?(?:\d+(?:\.\d+)?|\.\d+)\s*(?:pt|em|ex|px|cm|mm|in|sp|bp|dd|cc|pc|mu)\s*$""", RegexOption.IGNORE_CASE)

private fun splitTopLevelLatexRows(raw: String): List<String> {
    val rows = mutableListOf<String>()
    var braceDepth = 0
    var rowStart = 0
    var i = 0
    val n = raw.length
    while (i < n) {
        val c = raw[i]
        when {
            c == '\\' && i + 1 < n -> {
                if (braceDepth == 0 && raw[i + 1] == '\\') {
                    rows += raw.substring(rowStart, i)
                    i += 2
                    var afterBreak = i
                    while (afterBreak < n && raw[afterBreak].isWhitespace()) afterBreak++
                    if (afterBreak < n && raw[afterBreak] == '[') {
                        val closeBracket = raw.indexOf(']', afterBreak + 1)
                        if (closeBracket > afterBreak) {
                            val spec = raw.substring(afterBreak + 1, closeBracket)
                            if (TEX_ROW_SPACING_REGEX.matches(spec)) {
                                i = closeBracket + 1
                            }
                        }
                    }
                    rowStart = i
                } else {
                    i += 2
                }
            }
            c == '{' -> {
                braceDepth++
                i++
            }
            c == '}' -> {
                if (braceDepth > 0) braceDepth--
                i++
            }
            else -> i++
        }
    }
    val tail = raw.substring(rowStart)
    if (tail.isNotBlank() || rows.isEmpty()) {
        rows += tail
    }
    return rows
}

internal fun LatexNode.flattenPlain(): String = flattenPlain(picker = false)

// Flat text has no raised glyphs to show where an exponent ends. Use the parsed
// groups, never a search/replace on the user's prose or the source TeX.
internal fun List<LatexNode>.pickerFormula(): String = plainSequence(picker = true)

private fun LatexNode.namedFunction(): Boolean =
    when (this) {
        is LatexNode.TextRun -> text in UPRIGHT_FUNCTIONS
        is LatexNode.Script -> base.namedFunction()
        is LatexNode.Group -> children.singleOrNull()?.namedFunction() == true
        is LatexNode.Styled -> body.namedFunction()
        is LatexNode.Boxed -> body.namedFunction()
        else -> false
    }

private fun List<LatexNode>.plainSequence(picker: Boolean): String =
    buildString {
        var afterWord = false
        for (node in this@plainSequence) {
            val word = node.flattenPlain(picker)
            if (word.isEmpty()) continue
            val function = picker && node.namedFunction()
            if (isNotEmpty()) {
                val separateLeft = function && (last().isLetterOrDigit() || last() in ")]}")
                val separateRight = afterWord && word.first().isLetterOrDigit()
                if (separateLeft || separateRight) append(' ')
            }
            append(word)
            afterWord = function || (picker && node is LatexNode.Script)
        }
    }

private fun LatexNode.scriptPart(picker: Boolean): String {
    val value = flattenPlain(picker)
    if (!picker || value.codePointCount(0, value.length) <= 1 || value.all(Char::isDigit)) return value
    if (this is LatexNode.TextRun && namedFunction()) return value
    return "($value)"
}

private fun LatexNode.flattenPlain(picker: Boolean): String =
    when (this) {
        is LatexNode.Symbol -> text
        is LatexNode.TextRun -> text
        is LatexNode.Group -> children.plainSequence(picker)
        is LatexNode.Script ->
            buildString {
                append(base.scriptPart(picker))
                sub?.let { append("_").append(it.scriptPart(picker)) }
                sup?.let { append("^").append(it.scriptPart(picker)) }
            }
        is LatexNode.Fraction -> "(${numerator.flattenPlain(picker)})/(${denominator.flattenPlain(picker)})"
        is LatexNode.Binom -> "C(${top.flattenPlain(picker)}, ${bottom.flattenPlain(picker)})"
        is LatexNode.Sqrt ->
            if (index != null) {
                "${index.flattenPlain(picker)}√(${radicand.flattenPlain(picker)})"
            } else {
                "√(${radicand.flattenPlain(picker)})"
            }
        is LatexNode.BigOp ->
            buildString {
                append(symbol)
                lower?.let { append("_(").append(it.flattenPlain(picker)).append(")") }
                upper?.let { append("^(").append(it.flattenPlain(picker)).append(")") }
            }
        is LatexNode.Accent -> body.flattenPlain(picker) + mark
        is LatexNode.Matrix ->
            rows.joinToString("; ") { row -> row.joinToString(", ") { it.flattenPlain(picker) } }
        is LatexNode.Boxed -> body.flattenPlain(picker)
        is LatexNode.Styled -> body.flattenPlain(picker)
        is LatexNode.Stack ->
            buildString {
                append(base.flattenPlain(picker))
                under?.let { append("_(").append(it.flattenPlain(picker)).append(")") }
                over?.let { append("^(").append(it.flattenPlain(picker)).append(")") }
            }
        is LatexNode.Cancel ->
            if (to != null) "${body.flattenPlain(picker)}→${to.flattenPlain(picker)}" else body.flattenPlain(picker)
        is LatexNode.Tag -> "(${label.flattenPlain(picker)})"
    }

internal fun AnnotatedString.Builder.appendInlineLatex(
    segment: InlineMathSegment.Math,
    p: Palette,
    baseFontSize: TextUnit = 15.5.sp,
) {
    when (val res = segment.result) {
        is LatexParseResult.Fallback -> {
            withStyle(SpanStyle(fontFamily = FontFamily.Monospace, color = p.ink2)) {
                append(segment.rawDelimiterText)
            }
        }
        is LatexParseResult.Parsed -> {
            for (node in res.nodes) {
                appendInlineLatexNode(node, p, baseFontSize)
            }
        }
    }
}

private fun AnnotatedString.Builder.appendInlineLatexNode(
    node: LatexNode,
    p: Palette,
    baseFontSize: TextUnit,
) {
    when (node) {
        is LatexNode.Symbol -> {
            withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Serif,
                    fontStyle = if (node.italic) FontStyle.Italic else FontStyle.Normal,
                    fontWeight = if (node.bold) FontWeight.SemiBold else FontWeight.Normal,
                ),
            ) {
                append(node.text)
            }
        }
        is LatexNode.TextRun -> {
            withStyle(
                SpanStyle(
                    fontFamily = FontFamily.Serif,
                    fontStyle = FontStyle.Normal,
                    fontWeight = if (node.bold) FontWeight.SemiBold else FontWeight.Normal,
                ),
            ) {
                append(node.text)
            }
        }
        is LatexNode.Group -> node.children.forEach { appendInlineLatexNode(it, p, baseFontSize) }
        is LatexNode.Script -> {
            appendInlineLatexNode(node.base, p, baseFontSize)
            val scriptSize = (baseFontSize.value * 0.72f).coerceAtLeast(10f).sp
            node.sub?.let {
                withStyle(SpanStyle(fontSize = scriptSize, baselineShift = BaselineShift.Subscript)) {
                    appendInlineLatexNode(it, p, scriptSize)
                }
            }
            node.sup?.let {
                withStyle(SpanStyle(fontSize = scriptSize, baselineShift = BaselineShift.Superscript)) {
                    appendInlineLatexNode(it, p, scriptSize)
                }
            }
        }
        is LatexNode.Fraction -> {
            val subSize = (baseFontSize.value * 0.86f).coerceAtLeast(11f).sp
            withStyle(SpanStyle(fontSize = subSize, baselineShift = BaselineShift(0.18f))) {
                appendInlineLatexNode(node.numerator, p, subSize)
            }
            withStyle(SpanStyle(fontFamily = FontFamily.Serif)) { append("⁄") }
            withStyle(SpanStyle(fontSize = subSize, baselineShift = BaselineShift(-0.14f))) {
                appendInlineLatexNode(node.denominator, p, subSize)
            }
        }
        is LatexNode.Binom -> {
            val subSize = (baseFontSize.value * 0.78f).coerceAtLeast(10f).sp
            withStyle(SpanStyle(fontFamily = FontFamily.Serif)) { append("(") }
            withStyle(SpanStyle(fontSize = subSize, baselineShift = BaselineShift.Superscript)) {
                appendInlineLatexNode(node.top, p, subSize)
            }
            withStyle(SpanStyle(fontSize = subSize, baselineShift = BaselineShift.Subscript)) {
                appendInlineLatexNode(node.bottom, p, subSize)
            }
            withStyle(SpanStyle(fontFamily = FontFamily.Serif)) { append(")") }
        }
        is LatexNode.Sqrt -> {
            val idxSize = (baseFontSize.value * 0.68f).coerceAtLeast(9.5f).sp
            node.index?.let {
                withStyle(SpanStyle(fontSize = idxSize, baselineShift = BaselineShift.Superscript)) {
                    appendInlineLatexNode(it, p, idxSize)
                }
            }
            withStyle(SpanStyle(fontFamily = FontFamily.Serif)) { append("√(") }
            appendInlineLatexNode(node.radicand, p, baseFontSize)
            withStyle(SpanStyle(fontFamily = FontFamily.Serif)) { append(")") }
        }
        is LatexNode.BigOp -> {
            withStyle(SpanStyle(fontFamily = FontFamily.Serif)) { append(node.symbol) }
            val limSize = (baseFontSize.value * 0.72f).coerceAtLeast(10f).sp
            node.lower?.let {
                withStyle(SpanStyle(fontSize = limSize, baselineShift = BaselineShift.Subscript)) {
                    appendInlineLatexNode(it, p, limSize)
                }
            }
            node.upper?.let {
                withStyle(SpanStyle(fontSize = limSize, baselineShift = BaselineShift.Superscript)) {
                    appendInlineLatexNode(it, p, limSize)
                }
            }
        }
        is LatexNode.Accent -> {
            val flat = node.body.flattenPlain()
            withStyle(SpanStyle(fontFamily = FontFamily.Serif, fontStyle = FontStyle.Italic)) {
                append(flat)
                append(node.mark)
            }
        }
        is LatexNode.Matrix -> {
            withStyle(SpanStyle(fontFamily = FontFamily.Serif)) {
                append(node.leftDelimiter)
                node.rows.forEachIndexed { rIdx, row ->
                    if (rIdx > 0) append("; ")
                    row.forEachIndexed { cIdx, cell ->
                        if (cIdx > 0) append(", ")
                        appendInlineLatexNode(cell, p, baseFontSize)
                    }
                }
                append(node.rightDelimiter)
            }
        }
        is LatexNode.Boxed -> {
            withStyle(SpanStyle(fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, background = p.field)) {
                appendInlineLatexNode(node.body, p, baseFontSize)
            }
        }
        is LatexNode.Styled -> {
            appendInlineLatexNode(applyLatexStyle(node.body, node.bold, node.upright), p, baseFontSize)
        }
        is LatexNode.Stack -> {
            val noteSize = (baseFontSize.value * 0.72f).coerceAtLeast(10f).sp
            appendInlineLatexNode(node.base, p, baseFontSize)
            node.under?.let {
                withStyle(SpanStyle(fontSize = noteSize, baselineShift = BaselineShift.Subscript)) {
                    appendInlineLatexNode(it, p, noteSize)
                }
            }
            node.over?.let {
                withStyle(SpanStyle(fontSize = noteSize, baselineShift = BaselineShift.Superscript)) {
                    appendInlineLatexNode(it, p, noteSize)
                }
            }
        }
        is LatexNode.Cancel -> {
            withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                appendInlineLatexNode(node.body, p, baseFontSize)
            }
            node.to?.let {
                val toSize = (baseFontSize.value * 0.7f).coerceAtLeast(9.5f).sp
                withStyle(SpanStyle(fontSize = toSize, baselineShift = BaselineShift.Superscript)) {
                    append("→")
                    appendInlineLatexNode(it, p, toSize)
                }
            }
        }
        is LatexNode.Tag -> {
            withStyle(SpanStyle(fontFamily = FontFamily.Serif, color = p.ink2)) {
                append("  (")
                appendInlineLatexNode(node.label, p, baseFontSize)
                append(")")
            }
        }
    }
}

@Composable
internal fun LatexBlockCard(
    p: Palette,
    expression: LatexBlockExpression,
) {
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val context = LocalContext.current
    val shape = RoundedCornerShape(16.dp)
    val scrollState = rememberScrollState()
    val cardBg = scheme.surfaceContainerLow
    var copiedTick by remember(expression.rawLatex) { mutableIntStateOf(0) }
    LaunchedEffect(copiedTick) {
        if (copiedTick > 0) {
            delay(700L)
            copiedTick = 0
        }
    }
    val copied = copiedTick > 0

    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(cardBg, shape)
                .semantics { contentDescription = "数学公式：${expression.rawLatex}" },
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .drawWithContent {
                        drawContent()
                        if (scrollState.canScrollForward) {
                            val fadeWidth = 24.dp.toPx()
                            drawRect(
                                brush =
                                    Brush.horizontalGradient(
                                        colors = listOf(Color.Transparent, cardBg),
                                        startX = size.width - fadeWidth,
                                        endX = size.width,
                                    ),
                                topLeft = Offset(size.width - fadeWidth, 0f),
                                size = Size(fadeWidth, size.height),
                            )
                        }
                    }.horizontalScroll(scrollState)
                    .padding(start = 16.dp, end = 44.dp, top = 14.dp, bottom = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            when (val res = expression.result) {
                is LatexParseResult.Fallback -> {
                    Text(
                        text = res.raw,
                        color = p.ink2,
                        style = HermesCodeTextStyle,
                        softWrap = false,
                    )
                }
                is LatexParseResult.Parsed -> {
                    LatexNodesRow(nodes = res.nodes, color = p.ink, fontSize = 17.sp)
                }
            }
        }
        HermesIconButton(
            icon = AppIconName.Copy,
            contentDescription = "复制公式源码",
            compact = true,
            tint = if (copied) actionAccent else p.ink2,
            modifier =
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 4.dp, end = 4.dp)
                    .semantics {
                        if (copied) stateDescription = "已复制"
                    },
            onClick = {
                val ok =
                    runCatching {
                        val cb = context.getSystemService(ClipboardManager::class.java)
                        cb?.setPrimaryClip(ClipData.newPlainText("LaTeX", expression.rawLatex))
                        true
                    }.getOrElse {
                        Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
                        false
                    }
                if (ok) copiedTick++
            },
        )
    }
}

@Composable
private fun LatexNodesRow(
    nodes: List<LatexNode>,
    color: Color,
    fontSize: TextUnit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        nodes.forEach { node ->
            LatexNodeView(node = node, color = color, fontSize = fontSize)
        }
    }
}

@Composable
private fun LatexNodeView(
    node: LatexNode,
    color: Color,
    fontSize: TextUnit,
) {
    when (node) {
        is LatexNode.Symbol -> {
            Text(
                text = node.text,
                color = color,
                fontFamily = FontFamily.Serif,
                fontStyle = if (node.italic) FontStyle.Italic else FontStyle.Normal,
                fontWeight = if (node.bold) FontWeight.SemiBold else FontWeight.Normal,
                fontSize = fontSize,
                softWrap = false,
            )
        }
        is LatexNode.TextRun -> {
            if (node.text.isNotEmpty()) {
                Text(
                    text = node.text,
                    color = color,
                    fontFamily = FontFamily.Serif,
                    fontWeight = if (node.bold) FontWeight.SemiBold else FontWeight.Normal,
                    fontSize = fontSize,
                    softWrap = false,
                )
            }
        }
        is LatexNode.Group -> LatexNodesRow(node.children, color, fontSize)
        is LatexNode.Script -> {
            val scriptSize = (fontSize.value * 0.72f).coerceAtLeast(10f).sp
            Row(verticalAlignment = Alignment.CenterVertically) {
                LatexNodeView(node.base, color, fontSize)
                when {
                    node.sup != null && node.sub == null -> {
                        Box(Modifier.padding(bottom = (fontSize.value * 0.42f).dp)) {
                            LatexNodeView(node.sup, color, scriptSize)
                        }
                    }
                    node.sub != null && node.sup == null -> {
                        Box(Modifier.padding(top = (fontSize.value * 0.35f).dp)) {
                            LatexNodeView(node.sub, color, scriptSize)
                        }
                    }
                    else -> {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(1.dp),
                            horizontalAlignment = Alignment.Start,
                        ) {
                            if (node.sup != null) {
                                LatexNodeView(node.sup, color, scriptSize)
                            }
                            if (node.sub != null) {
                                LatexNodeView(node.sub, color, scriptSize)
                            }
                        }
                    }
                }
            }
        }
        is LatexNode.Fraction -> {
            val partSize = (fontSize.value * 0.84f).coerceAtLeast(11.5f).sp
            Column(
                modifier = Modifier.width(IntrinsicSize.Max).padding(horizontal = 3.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                LatexNodeView(node.numerator, color, partSize)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(color.copy(alpha = 0.78f)),
                )
                LatexNodeView(node.denominator, color, partSize)
            }
        }
        is LatexNode.Binom -> {
            val partSize = (fontSize.value * 0.84f).coerceAtLeast(11.5f).sp
            Row(
                modifier = Modifier.height(IntrinsicSize.Min).padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                LatexStretchyDelimiter(delimiter = "(", color = color, modifier = Modifier.fillMaxHeight().width(8.dp))
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    LatexNodeView(node.top, color, partSize)
                    LatexNodeView(node.bottom, color, partSize)
                }
                LatexStretchyDelimiter(delimiter = ")", color = color, modifier = Modifier.fillMaxHeight().width(8.dp))
            }
        }
        is LatexNode.Sqrt -> {
            val idxSize = (fontSize.value * 0.65f).coerceAtLeast(9.5f).sp
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (node.index != null) {
                    Box(Modifier.padding(bottom = 10.dp)) {
                        LatexNodeView(node.index, color, idxSize)
                    }
                }
                Text(
                    text = "√",
                    color = color,
                    fontFamily = FontFamily.Serif,
                    fontSize = (fontSize.value * 1.15f).sp,
                    softWrap = false,
                )
                Column(modifier = Modifier.width(IntrinsicSize.Max)) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(color.copy(alpha = 0.78f)))
                    Box(Modifier.padding(horizontal = 3.dp, vertical = 1.dp)) {
                        LatexNodeView(node.radicand, color, fontSize)
                    }
                }
            }
        }
        is LatexNode.BigOp -> {
            val limSize = (fontSize.value * 0.68f).coerceAtLeast(10f).sp
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 3.dp),
            ) {
                if (node.upper != null) LatexNodeView(node.upper, color, limSize)
                Text(
                    text = node.symbol,
                    color = color,
                    fontFamily = FontFamily.Serif,
                    fontSize = if (node.symbol.length == 1) (fontSize.value * 1.4f).sp else fontSize,
                    softWrap = false,
                )
                if (node.lower != null) LatexNodeView(node.lower, color, limSize)
            }
        }
        is LatexNode.Accent -> {
            LatexAccentView(accent = node, color = color, fontSize = fontSize)
        }
        is LatexNode.Matrix -> {
            LatexMatrixView(matrix = node, color = color, fontSize = fontSize)
        }
        is LatexNode.Boxed -> {
            Box(
                modifier =
                    Modifier
                        .border(1.dp, color.copy(alpha = 0.78f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                LatexNodeView(node = node.body, color = color, fontSize = fontSize)
            }
        }
        is LatexNode.Styled -> {
            val styledNode =
                when {
                    node.body is LatexNode.Symbol ->
                        node.body.copy(
                            bold = node.body.bold || node.bold,
                            italic = if (node.upright) false else node.body.italic,
                        )
                    node.body is LatexNode.TextRun -> node.body.copy(bold = node.body.bold || node.bold)
                    else -> node.body
                }
            if (styledNode !== node.body) {
                LatexNodeView(node = styledNode, color = color, fontSize = fontSize)
            } else {
                LatexNodeView(node = applyLatexStyle(node.body, node.bold, node.upright), color = color, fontSize = fontSize)
            }
        }
        is LatexNode.Stack -> {
            val noteSize = (fontSize.value * 0.68f).coerceAtLeast(10f).sp
            Column(
                modifier = Modifier.width(IntrinsicSize.Max).padding(horizontal = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                if (node.over != null) LatexNodeView(node.over, color, noteSize)
                if (node.brace == LatexStackBrace.OVERBRACE) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(color.copy(alpha = 0.7f)))
                }
                LatexNodeView(node.base, color, fontSize)
                if (node.brace == LatexStackBrace.UNDERBRACE) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(color.copy(alpha = 0.7f)))
                }
                if (node.under != null) LatexNodeView(node.under, color, noteSize)
            }
        }
        is LatexNode.Cancel -> {
            val toSize = (fontSize.value * 0.68f).coerceAtLeast(9.5f).sp
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    modifier =
                        Modifier.drawWithContent {
                            drawContent()
                            drawLine(
                                color = color.copy(alpha = 0.85f),
                                start = Offset(0f, size.height),
                                end = Offset(size.width, 0f),
                                strokeWidth = 1.3.dp.toPx(),
                                cap = StrokeCap.Round,
                            )
                        },
                ) {
                    LatexNodeView(node.body, color, fontSize)
                }
                node.to?.let {
                    Box(Modifier.padding(start = 1.dp, bottom = 6.dp)) {
                        LatexNodeView(it, color, toSize)
                    }
                }
            }
        }
        is LatexNode.Tag -> {
            Row(
                modifier = Modifier.padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("(", color = color.copy(alpha = 0.78f), fontFamily = FontFamily.Serif, fontSize = fontSize, softWrap = false)
                LatexNodeView(node.label, color.copy(alpha = 0.78f), fontSize)
                Text(")", color = color.copy(alpha = 0.78f), fontFamily = FontFamily.Serif, fontSize = fontSize, softWrap = false)
            }
        }
    }
}

internal fun applyLatexStyle(
    node: LatexNode,
    bold: Boolean,
    upright: Boolean,
): LatexNode =
    when (node) {
        is LatexNode.Symbol -> node.copy(bold = node.bold || bold, italic = if (upright) false else node.italic)
        is LatexNode.TextRun -> node.copy(bold = node.bold || bold)
        is LatexNode.Group -> node.copy(children = node.children.map { applyLatexStyle(it, bold, upright) })
        is LatexNode.Script ->
            node.copy(
                base = applyLatexStyle(node.base, bold, upright),
                sub = node.sub?.let { applyLatexStyle(it, bold, upright) },
                sup = node.sup?.let { applyLatexStyle(it, bold, upright) },
            )
        is LatexNode.Fraction ->
            node.copy(
                numerator = applyLatexStyle(node.numerator, bold, upright),
                denominator = applyLatexStyle(node.denominator, bold, upright),
            )
        is LatexNode.Binom ->
            node.copy(
                top = applyLatexStyle(node.top, bold, upright),
                bottom = applyLatexStyle(node.bottom, bold, upright),
            )
        is LatexNode.Sqrt ->
            node.copy(
                index = node.index?.let { applyLatexStyle(it, bold, upright) },
                radicand = applyLatexStyle(node.radicand, bold, upright),
            )
        is LatexNode.BigOp ->
            node.copy(
                lower = node.lower?.let { applyLatexStyle(it, bold, upright) },
                upper = node.upper?.let { applyLatexStyle(it, bold, upright) },
            )
        is LatexNode.Accent -> node.copy(body = applyLatexStyle(node.body, bold, upright))
        is LatexNode.Matrix ->
            node.copy(
                rows = node.rows.map { row -> row.map { applyLatexStyle(it, bold, upright) } },
            )
        is LatexNode.Boxed -> node.copy(body = applyLatexStyle(node.body, bold, upright))
        is LatexNode.Styled ->
            applyLatexStyle(
                node.body,
                bold = bold || node.bold,
                upright = node.upright,
            )
        is LatexNode.Stack ->
            node.copy(
                base = applyLatexStyle(node.base, bold, upright),
                over = node.over?.let { applyLatexStyle(it, bold, upright) },
                under = node.under?.let { applyLatexStyle(it, bold, upright) },
            )
        is LatexNode.Cancel ->
            node.copy(
                body = applyLatexStyle(node.body, bold, upright),
                to = node.to?.let { applyLatexStyle(it, bold, upright) },
            )
        is LatexNode.Tag -> node.copy(label = applyLatexStyle(node.label, bold, upright))
    }

@Composable
private fun LatexAccentView(
    accent: LatexNode.Accent,
    color: Color,
    fontSize: TextUnit,
) {
    Column(
        modifier = Modifier.width(IntrinsicSize.Max),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (accent.kind != LatexAccentKind.UNDERLINE) {
            Canvas(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(6.dp),
            ) {
                val stroke = 1.2.dp.toPx()
                val w = size.width
                val h = size.height
                when (accent.kind) {
                    LatexAccentKind.BAR, LatexAccentKind.OVERLINE -> {
                        val y = h * 0.65f
                        drawLine(color, Offset(1f, y), Offset(w - 1f, y), strokeWidth = stroke, cap = StrokeCap.Round)
                    }
                    LatexAccentKind.VEC -> {
                        if (w <= 2f) return@Canvas
                        val y = h * 0.55f
                        val head = 3.dp.toPx().coerceAtMost(w * 0.35f)
                        val leftTip = Offset(1f, y)
                        val rightTip = Offset(w - 1f, y)
                        drawLine(color, leftTip, rightTip, strokeWidth = stroke, cap = StrokeCap.Round)
                        if (accent.mark == "\u20D6" || accent.mark == "\u20E1") {
                            drawLine(color, Offset(1f + head, y - head * 0.7f), leftTip, strokeWidth = stroke, cap = StrokeCap.Round)
                            drawLine(color, Offset(1f + head, y + head * 0.7f), leftTip, strokeWidth = stroke, cap = StrokeCap.Round)
                        }
                        if (accent.mark != "\u20D6") {
                            drawLine(color, Offset(w - 1f - head, y - head * 0.7f), rightTip, strokeWidth = stroke, cap = StrokeCap.Round)
                            drawLine(color, Offset(w - 1f - head, y + head * 0.7f), rightTip, strokeWidth = stroke, cap = StrokeCap.Round)
                        }
                    }
                    LatexAccentKind.HAT -> {
                        val path =
                            Path().apply {
                                moveTo(1f, h * 0.85f)
                                lineTo(w / 2f, h * 0.2f)
                                lineTo(w - 1f, h * 0.85f)
                            }
                        drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                    LatexAccentKind.TILDE -> {
                        val path =
                            Path().apply {
                                moveTo(1f, h * 0.7f)
                                cubicTo(w * 0.33f, h * 0.1f, w * 0.66f, h * 1.0f, w - 1f, h * 0.4f)
                            }
                        drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round))
                    }
                    LatexAccentKind.DOT -> {
                        drawCircle(color, radius = 1.3.dp.toPx(), center = Offset(w / 2f, h * 0.55f))
                    }
                    LatexAccentKind.DDOT -> {
                        val gap = 2.4.dp.toPx().coerceAtMost(w * 0.25f)
                        drawCircle(color, radius = 1.2.dp.toPx(), center = Offset(w / 2f - gap, h * 0.55f))
                        drawCircle(color, radius = 1.2.dp.toPx(), center = Offset(w / 2f + gap, h * 0.55f))
                    }
                    LatexAccentKind.UNDERLINE -> Unit
                }
            }
        }
        LatexNodeView(node = accent.body, color = color, fontSize = fontSize)
        if (accent.kind == LatexAccentKind.UNDERLINE) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(color.copy(alpha = 0.8f)),
            )
        }
    }
}

@Composable
private fun LatexMatrixView(
    matrix: LatexNode.Matrix,
    color: Color,
    fontSize: TextUnit,
) {
    val cellSize = (fontSize.value * 0.88f).coerceAtLeast(12f).sp
    val delimWidth =
        when (matrix.leftDelimiter) {
            "{", "‖" -> 11.dp
            else -> 9.dp
        }
    val rightDelimWidth =
        when (matrix.rightDelimiter) {
            "}", "‖" -> 11.dp
            else -> 9.dp
        }
    Row(
        modifier = Modifier.height(IntrinsicSize.Min).padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (matrix.leftDelimiter.isNotEmpty()) {
            LatexStretchyDelimiter(
                delimiter = matrix.leftDelimiter,
                color = color,
                modifier = Modifier.fillMaxHeight().width(delimWidth),
            )
        }
        val rowAlignment =
            when (matrix.kind) {
                LatexMatrixKind.CASES -> Alignment.Start
                LatexMatrixKind.GATHERED -> Alignment.CenterHorizontally
                LatexMatrixKind.ALIGNED -> Alignment.Start
                LatexMatrixKind.MATRIX -> Alignment.CenterHorizontally
            }
        val colSpacing =
            when (matrix.kind) {
                LatexMatrixKind.CASES -> 16.dp
                LatexMatrixKind.ALIGNED -> 6.dp
                else -> 12.dp
            }
        Column(
            modifier = Modifier.padding(vertical = 2.dp),
            horizontalAlignment = rowAlignment,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            matrix.rows.forEach { row ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(colSpacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    row.forEach { cell ->
                        LatexNodeView(cell, color, cellSize)
                    }
                }
            }
        }
        if (matrix.rightDelimiter.isNotEmpty()) {
            LatexStretchyDelimiter(
                delimiter = matrix.rightDelimiter,
                color = color,
                modifier = Modifier.fillMaxHeight().width(rightDelimWidth),
            )
        }
    }
}

/** Pure Compose Canvas stretchy math delimiters `( ) [ ] { } | ‖` scaling seamlessly with row height. */
@Composable
private fun LatexStretchyDelimiter(
    delimiter: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height.coerceAtLeast(16.dp.toPx())
        val stroke = 1.45.dp.toPx()
        val strokeStyle = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val insetY = 2.dp.toPx()
        val top = insetY
        val bottom = h - insetY
        val midY = h / 2f

        when (delimiter) {
            "(" -> {
                val path =
                    Path().apply {
                        moveTo(w * 0.82f, top)
                        cubicTo(w * 0.12f, top + (bottom - top) * 0.24f, w * 0.12f, bottom - (bottom - top) * 0.24f, w * 0.82f, bottom)
                    }
                drawPath(path, color, style = strokeStyle)
            }
            ")" -> {
                val path =
                    Path().apply {
                        moveTo(w * 0.18f, top)
                        cubicTo(w * 0.88f, top + (bottom - top) * 0.24f, w * 0.88f, bottom - (bottom - top) * 0.24f, w * 0.18f, bottom)
                    }
                drawPath(path, color, style = strokeStyle)
            }
            "[" -> {
                val path =
                    Path().apply {
                        moveTo(w * 0.82f, top)
                        lineTo(w * 0.28f, top)
                        lineTo(w * 0.28f, bottom)
                        lineTo(w * 0.82f, bottom)
                    }
                drawPath(path, color, style = strokeStyle)
            }
            "]" -> {
                val path =
                    Path().apply {
                        moveTo(w * 0.18f, top)
                        lineTo(w * 0.72f, top)
                        lineTo(w * 0.72f, bottom)
                        lineTo(w * 0.18f, bottom)
                    }
                drawPath(path, color, style = strokeStyle)
            }
            "{" -> {
                val curve = minOf(7.dp.toPx(), (bottom - top) * 0.22f)
                val stemX = w * 0.52f
                val path =
                    Path().apply {
                        moveTo(w * 0.88f, top)
                        quadraticTo(stemX, top, stemX, top + curve)
                        lineTo(stemX, midY - curve)
                        quadraticTo(stemX, midY, w * 0.16f, midY)
                        quadraticTo(stemX, midY, stemX, midY + curve)
                        lineTo(stemX, bottom - curve)
                        quadraticTo(stemX, bottom, w * 0.88f, bottom)
                    }
                drawPath(path, color, style = strokeStyle)
            }
            "}" -> {
                val curve = minOf(7.dp.toPx(), (bottom - top) * 0.22f)
                val stemX = w * 0.48f
                val path =
                    Path().apply {
                        moveTo(w * 0.12f, top)
                        quadraticTo(stemX, top, stemX, top + curve)
                        lineTo(stemX, midY - curve)
                        quadraticTo(stemX, midY, w * 0.84f, midY)
                        quadraticTo(stemX, midY, stemX, midY + curve)
                        lineTo(stemX, bottom - curve)
                        quadraticTo(stemX, bottom, w * 0.12f, bottom)
                    }
                drawPath(path, color, style = strokeStyle)
            }
            "|" -> {
                drawLine(color, Offset(w * 0.5f, top), Offset(w * 0.5f, bottom), strokeWidth = stroke, cap = StrokeCap.Round)
            }
            "‖" -> {
                drawLine(color, Offset(w * 0.34f, top), Offset(w * 0.34f, bottom), strokeWidth = stroke, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.66f, top), Offset(w * 0.66f, bottom), strokeWidth = stroke, cap = StrokeCap.Round)
            }
        }
    }
}

private val THOUSANDS_CURRENCY_NUMBER = Regex("""^\d{1,3}(?:,\d{3})+(?:\.\d{1,2})?$""")

private val BLACKBOARD_MAP =
    mapOf(
        'R' to "ℝ",
        'N' to "ℕ",
        'Z' to "ℤ",
        'Q' to "ℚ",
        'C' to "ℂ",
        'E' to "𝔼",
        'P' to "ℙ",
        'H' to "ℍ",
        'F' to "𝔽",
        'K' to "𝕂",
        'A' to "𝔸",
        'B' to "𝔹",
        'D' to "𝔻",
        'G' to "𝔾",
        'I' to "𝕀",
        'J' to "𝕁",
        'L' to "𝕃",
        'M' to "𝕄",
        'O' to "𝕆",
        'S' to "𝕊",
        'T' to "𝕋",
        'U' to "𝕌",
        'V' to "𝕍",
        'W' to "𝕎",
        'X' to "𝕏",
        'Y' to "𝕐",
        '1' to "𝟙",
    )

private val BIG_OPERATORS =
    mapOf(
        "sum" to "∑",
        "prod" to "∏",
        "coprod" to "∐",
        "int" to "∫",
        "iint" to "∬",
        "iiint" to "∭",
        "iiiint" to "⨌",
        "oint" to "∮",
        "bigcup" to "⋃",
        "bigcap" to "⋂",
        "bigoplus" to "⨁",
        "bigotimes" to "⨂",
        "lim" to "lim",
        "limsup" to "lim sup",
        "liminf" to "lim inf",
        "sup" to "sup",
        "inf" to "inf",
        "max" to "max",
        "min" to "min",
        "argmax" to "arg max",
        "argmin" to "arg min",
        "oiint" to "∯",
        "bigvee" to "⋁",
        "bigwedge" to "⋀",
        "bigsqcup" to "⨆",
        "bigodot" to "⨀",
        "biguplus" to "⨄",
    )

private val UPRIGHT_FUNCTIONS =
    mapOf(
        "sin" to "sin",
        "cos" to "cos",
        "tan" to "tan",
        "cot" to "cot",
        "sec" to "sec",
        "csc" to "csc",
        "arcsin" to "arcsin",
        "arccos" to "arccos",
        "arctan" to "arctan",
        "arccot" to "arccot",
        "arcsec" to "arcsec",
        "arccsc" to "arccsc",
        "sinh" to "sinh",
        "cosh" to "cosh",
        "tanh" to "tanh",
        "coth" to "coth",
        "sech" to "sech",
        "csch" to "csch",
        "arcsinh" to "arcsinh",
        "arccosh" to "arccosh",
        "arctanh" to "arctanh",
        "log" to "log",
        "ln" to "ln",
        "lg" to "lg",
        "exp" to "exp",
        "arg" to "arg",
        "deg" to "deg",
        "det" to "det",
        "dim" to "dim",
        "dom" to "dom",
        "ran" to "ran",
        "rank" to "rank",
        "tr" to "tr",
        "Tr" to "Tr",
        "diag" to "diag",
        "span" to "span",
        "sgn" to "sgn",
        "sign" to "sign",
        "Var" to "Var",
        "Cov" to "Cov",
        "Corr" to "Corr",
        "gcd" to "gcd",
        "lcm" to "lcm",
        "ker" to "ker",
        "hom" to "hom",
        "Hom" to "Hom",
        "id" to "id",
        "supp" to "supp",
        "vol" to "vol",
        "proj" to "proj",
        "Pr" to "Pr",
        "mod" to "mod",
        "bmod" to "mod",
        "pmod" to "mod",
    )

private val GREEK_AND_SYMBOLS =
    mapOf(
        "alpha" to "α",
        "beta" to "β",
        "gamma" to "γ",
        "delta" to "δ",
        "epsilon" to "ϵ",
        "varepsilon" to "ε",
        "zeta" to "ζ",
        "eta" to "η",
        "theta" to "θ",
        "vartheta" to "ϑ",
        "iota" to "ι",
        "kappa" to "κ",
        "lambda" to "λ",
        "mu" to "μ",
        "nu" to "ν",
        "xi" to "ξ",
        "pi" to "π",
        "varpi" to "ϖ",
        "rho" to "ρ",
        "varrho" to "ϱ",
        "sigma" to "σ",
        "varsigma" to "ς",
        "tau" to "τ",
        "upsilon" to "υ",
        "phi" to "ϕ",
        "varphi" to "φ",
        "chi" to "χ",
        "psi" to "ψ",
        "omega" to "ω",
        "Gamma" to "Γ",
        "Delta" to "Δ",
        "Theta" to "Θ",
        "Lambda" to "Λ",
        "Xi" to "Ξ",
        "Pi" to "Π",
        "Sigma" to "Σ",
        "Upsilon" to "Υ",
        "Phi" to "Φ",
        "Psi" to "Ψ",
        "Omega" to "Ω",
        "pm" to "±",
        "mp" to "∓",
        "times" to "×",
        "div" to "÷",
        "cdot" to "·",
        "ast" to "∗",
        "star" to "⋆",
        "circ" to "∘",
        "bullet" to "•",
        "leq" to "≤",
        "le" to "≤",
        "geq" to "≥",
        "ge" to "≥",
        "neq" to "≠",
        "ne" to "≠",
        "approx" to "≈",
        "equiv" to "≡",
        "sim" to "∼",
        "simeq" to "≃",
        "cong" to "≅",
        "propto" to "∝",
        "ll" to "≪",
        "gg" to "≫",
        "in" to "∈",
        "notin" to "∉",
        "ni" to "∋",
        "subset" to "⊂",
        "subseteq" to "⊆",
        "supset" to "⊃",
        "supseteq" to "⊇",
        "cup" to "∪",
        "cap" to "∩",
        "setminus" to "∖",
        "emptyset" to "∅",
        "varnothing" to "∅",
        "forall" to "∀",
        "exists" to "∃",
        "neg" to "¬",
        "lnot" to "¬",
        "land" to "∧",
        "wedge" to "∧",
        "lor" to "∨",
        "vee" to "∨",
        "implies" to "⟹",
        "iff" to "⟺",
        "to" to "→",
        "rightarrow" to "→",
        "leftarrow" to "←",
        "leftrightarrow" to "↔",
        "Rightarrow" to "⇒",
        "Leftarrow" to "⇐",
        "Leftrightarrow" to "⇔",
        "mapsto" to "↦",
        "infty" to "∞",
        "partial" to "∂",
        "nabla" to "∇",
        "angle" to "∠",
        "perp" to "⊥",
        "parallel" to "∥",
        "triangle" to "△",
        "degree" to "°",
        "prime" to "′",
        "ldots" to "…",
        "cdots" to "⋯",
        "vdots" to "⋮",
        "ddots" to "⋱",
        "dots" to "…",
        "hbar" to "ℏ",
        "ell" to "ℓ",
        "Re" to "ℜ",
        "Im" to "ℑ",
        "aleph" to "ℵ",
        "wp" to "℘",
        "langle" to "⟨",
        "rangle" to "⟩",
        "lfloor" to "⌊",
        "rfloor" to "⌋",
        "lceil" to "⌈",
        "rceil" to "⌉",
        "oplus" to "⊕",
        "otimes" to "⊗",
        "odot" to "⊙",
        "ominus" to "⊖",
        "oslash" to "⊘",
        "mid" to "∣",
        "colon" to ":",
        "therefore" to "∴",
        "because" to "∵",
        "top" to "⊤",
        "bot" to "⊥",
        "models" to "⊨",
        "vdash" to "⊢",
        "nexists" to "∄",
        "subsetneq" to "⊊",
        "supsetneq" to "⊋",
        "nsubseteq" to "⊈",
        "triangleq" to "≜",
        "doteq" to "≐",
        "prec" to "≺",
        "succ" to "≻",
        "preceq" to "⪯",
        "succeq" to "⪰",
        "longrightarrow" to "⟶",
        "longleftarrow" to "⟵",
        "longleftrightarrow" to "⟷",
        "Longrightarrow" to "⟹",
        "Longleftarrow" to "⟸",
        "Longleftrightarrow" to "⟺",
        "longmapsto" to "⟼",
        "uparrow" to "↑",
        "downarrow" to "↓",
        "updownarrow" to "↕",
        "nearrow" to "↗",
        "searrow" to "↘",
        "swarrow" to "↙",
        "nwarrow" to "↖",
        "square" to "□",
        "blacksquare" to "■",
        "dagger" to "†",
        "ddagger" to "‡",
        "leqslant" to "⩽",
        "geqslant" to "⩾",
        "leqq" to "≦",
        "geqq" to "≧",
        "nless" to "≮",
        "ngtr" to "≯",
        "nleq" to "≰",
        "ngeq" to "≱",
        "lvert" to "|",
        "rvert" to "|",
        "lVert" to "‖",
        "rVert" to "‖",
        "vert" to "|",
        "Vert" to "‖",
        "impliedby" to "⟸",
        "gets" to "←",
        "dotsb" to "⋯",
        "dotsc" to "…",
        "dotsi" to "⋯",
        "dotsm" to "⋯",
        "dotso" to "…",
        "coloneqq" to "≔",
        "eqqcolon" to "≕",
        "nparallel" to "∦",
        "nmid" to "∤",
        "divides" to "∣",
        "asymp" to "≍",
        "wr" to "≀",
        "diamond" to "⋄",
        "Diamond" to "◇",
        "triangleleft" to "◁",
        "triangleright" to "▷",
        "measuredangle" to "∡",
        "sphericalangle" to "∢",
        "ncong" to "≇",
        "nsim" to "≁",
        "thickapprox" to "≈",
        "thicksim" to "∼",
        "backsim" to "∽",
        "fallingdotseq" to "≒",
        "risingdotseq" to "≓",
        "gtrless" to "≷",
        "lessgtr" to "≶",
        "lesssim" to "≲",
        "gtrsim" to "≳",
        "lll" to "⋘",
        "ggg" to "⋙",
        "hookrightarrow" to "↪",
        "hookleftarrow" to "↩",
        "twoheadrightarrow" to "↠",
        "rightharpoonup" to "⇀",
        "rightharpoondown" to "⇁",
        "rightleftharpoons" to "⇌",
        "leftrightarrows" to "⇆",
        "rightleftarrows" to "⇄",
        "leadsto" to "⇝",
        "Uparrow" to "⇑",
        "Downarrow" to "⇓",
        "Updownarrow" to "⇕",
        "checkmark" to "✓",
        "circledast" to "⊛",
        "circledcirc" to "⊚",
        "boxplus" to "⊞",
        "boxtimes" to "⊠",
        "boxminus" to "⊟",
        "uplus" to "⊎",
        "sqcap" to "⊓",
        "sqcup" to "⊔",
        "sqsubseteq" to "⊑",
        "sqsupseteq" to "⊒",
        "smallsetminus" to "∖",
        "complement" to "∁",
        "imath" to "ı",
        "jmath" to "ȷ",
        "varkappa" to "ϰ",
        "digamma" to "ϝ",
        "backepsilon" to "϶",
    )
