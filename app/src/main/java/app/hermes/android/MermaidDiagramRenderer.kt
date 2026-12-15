package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val MERMAID_MAX_NODES = 80
internal const val MERMAID_MAX_EDGES = 160
internal const val MERMAID_MAX_CHARS = 32_000

internal enum class MermaidDirection {
    TD,
    TB,
    LR,
    RL,
    BT,
}

internal enum class MermaidNodeShape {
    RECT,
    ROUNDED,
    DIAMOND,
    CIRCLE,
    START_DOT,
    END_DOT,
}

internal enum class MermaidEdgeStyle {
    SOLID,
    DASHED,
    THICK,
    LINE,
    DASHED_LINE,
}

internal enum class MermaidNotePosition {
    LEFT_OF,
    RIGHT_OF,
    OVER,
}

internal enum class MermaidFallbackReason {
    EMPTY,
    TOO_LARGE,
    UNSUPPORTED_TYPE,
    SYNTAX_ERROR,
    NODE_LIMIT_EXCEEDED,
    EDGE_LIMIT_EXCEEDED,
}

@Immutable
internal data class MermaidFlowNode(
    val id: String,
    val label: String,
    val shape: MermaidNodeShape = MermaidNodeShape.RECT,
    val subgraphId: String? = null,
)

@Immutable
internal data class MermaidFlowEdge(
    val fromId: String,
    val toId: String,
    val label: String? = null,
    val style: MermaidEdgeStyle = MermaidEdgeStyle.SOLID,
    val directed: Boolean = true,
)

@Immutable
internal data class MermaidSubgraph(
    val id: String,
    val title: String,
    val nodeIds: List<String>,
)

@Immutable
internal data class MermaidSequenceParticipant(
    val id: String,
    val label: String,
    val isActor: Boolean = false,
)

@Immutable
internal sealed interface MermaidSequenceItem {
    @Immutable
    data class Message(
        val fromId: String,
        val toId: String,
        val label: String,
        val dashed: Boolean = false,
        val crossHead: Boolean = false,
    ) : MermaidSequenceItem

    @Immutable
    data class Note(
        val position: MermaidNotePosition,
        val participantIds: List<String>,
        val text: String,
    ) : MermaidSequenceItem
}

@Immutable
internal sealed interface MermaidDiagram {
    @Immutable
    data class Flowchart(
        val direction: MermaidDirection,
        val nodes: List<MermaidFlowNode>,
        val edges: List<MermaidFlowEdge>,
        val subgraphs: List<MermaidSubgraph> = emptyList(),
        val isStateDiagram: Boolean = false,
    ) : MermaidDiagram

    @Immutable
    data class Sequence(
        val participants: List<MermaidSequenceParticipant>,
        val items: List<MermaidSequenceItem>,
    ) : MermaidDiagram
}

@Immutable
internal sealed interface MermaidParseResult {
    @Immutable
    data class Parsed(
        val diagram: MermaidDiagram,
    ) : MermaidParseResult

    @Immutable
    data class Fallback(
        val reason: MermaidFallbackReason,
    ) : MermaidParseResult
}

@Immutable
internal data class MermaidPalette(
    val canvasBg: Color,
    val nodeFill: Color,
    val nodeStroke: Color,
    val nodeText: Color,
    val decisionFill: Color,
    val decisionStroke: Color,
    val decisionText: Color,
    val edgeStroke: Color,
    val edgeLabelBg: Color,
    val edgeLabelText: Color,
    val subgraphFill: Color,
    val subgraphStroke: Color,
    val subgraphTitle: Color,
    val noteFill: Color,
    val noteStroke: Color,
    val noteText: Color,
    val lifelineStroke: Color,
    val accentDot: Color,
)

internal fun resolveMermaidPalette(
    colorScheme: ColorScheme,
    semantic: HermesSemanticColors,
    actionAccent: Color,
    isDark: Boolean,
): MermaidPalette {
    val canvasBg = colorScheme.surfaceContainerLow
    val nodeFill = colorScheme.surfaceContainerLowest
    val nodeStroke = ensureMinimumContrast(colorScheme.outline, canvasBg, minContrast = 3.0, preferLight = isDark)
    val nodeText =
        ensureMinimumContrast(
            colorScheme.onSurface,
            nodeFill,
            minContrast = 4.5,
            preferLight = relativeLuminance(nodeFill) < 0.25,
        )

    val decisionFill = colorScheme.primaryContainer
    val decisionStroke = ensureMinimumContrast(colorScheme.primary, canvasBg, minContrast = 3.0, preferLight = isDark)
    val decisionText =
        ensureMinimumContrast(
            colorScheme.onPrimaryContainer,
            decisionFill,
            minContrast = 4.5,
            preferLight = relativeLuminance(decisionFill) < 0.25,
        )

    val edgeStroke = ensureMinimumContrast(colorScheme.onSurfaceVariant, canvasBg, minContrast = 4.5, preferLight = isDark)
    val edgeLabelBg = colorScheme.surfaceContainerHigh
    val edgeLabelText =
        ensureMinimumContrast(
            colorScheme.onSurface,
            edgeLabelBg,
            minContrast = 4.5,
            preferLight = relativeLuminance(edgeLabelBg) < 0.25,
        )

    val subgraphFill = lerp(canvasBg, colorScheme.secondaryContainer, 0.42f)
    val subgraphStroke = ensureMinimumContrast(colorScheme.outline, canvasBg, minContrast = 3.0, preferLight = isDark)
    val subgraphTitle =
        ensureMinimumContrast(
            colorScheme.onSecondaryContainer,
            subgraphFill,
            minContrast = 4.5,
            preferLight = relativeLuminance(subgraphFill) < 0.25,
        )

    val noteFill = semantic.warningContainer
    val noteStroke = ensureMinimumContrast(semantic.warning, canvasBg, minContrast = 3.0, preferLight = isDark)
    val noteText =
        ensureMinimumContrast(
            semantic.onWarningContainer,
            noteFill,
            minContrast = 4.5,
            preferLight = relativeLuminance(noteFill) < 0.25,
        )

    val lifelineStroke = colorScheme.outlineVariant
    val accentDot = ensureMinimumContrast(actionAccent, canvasBg, minContrast = 3.0, preferLight = isDark)

    return MermaidPalette(
        canvasBg = canvasBg,
        nodeFill = nodeFill,
        nodeStroke = nodeStroke,
        nodeText = nodeText,
        decisionFill = decisionFill,
        decisionStroke = decisionStroke,
        decisionText = decisionText,
        edgeStroke = edgeStroke,
        edgeLabelBg = edgeLabelBg,
        edgeLabelText = edgeLabelText,
        subgraphFill = subgraphFill,
        subgraphStroke = subgraphStroke,
        subgraphTitle = subgraphTitle,
        noteFill = noteFill,
        noteStroke = noteStroke,
        noteText = noteText,
        lifelineStroke = lifelineStroke,
        accentDot = accentDot,
    )
}

internal fun parseMermaidDiagram(raw: String): MermaidParseResult {
    if (raw.length > MERMAID_MAX_CHARS) return MermaidParseResult.Fallback(MermaidFallbackReason.TOO_LARGE)
    val lines = preprocessMermaidLines(raw)
    if (lines.isEmpty()) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)

    val header = lines.first()
    val body = lines.drop(1)
    return when {
        FLOWCHART_HEADER_REGEX.matches(header) -> parseFlowchart(header, body)
        SEQUENCE_HEADER_REGEX.matches(header) -> parseSequenceDiagram(body)
        STATE_HEADER_REGEX.matches(header) -> parseStateDiagram(body)
        else -> MermaidParseResult.Fallback(MermaidFallbackReason.UNSUPPORTED_TYPE)
    }
}

private val FLOWCHART_HEADER_REGEX = Regex("""^(?:flowchart|graph)(?:\s+(TD|TB|LR|RL|BT))?\s*;?$""", RegexOption.IGNORE_CASE)
private val SEQUENCE_HEADER_REGEX = Regex("""^sequenceDiagram\s*;?$""", RegexOption.IGNORE_CASE)
private val STATE_HEADER_REGEX = Regex("""^stateDiagram(?:-v2)?\s*;?$""", RegexOption.IGNORE_CASE)
private val DIRECTION_LINE_REGEX = Regex("""^direction\s+(TD|TB|LR|RL|BT)\s*;?$""", RegexOption.IGNORE_CASE)
private val SUBGRAPH_HEADER_REGEX = Regex("""^subgraph\s+(.+)$""", RegexOption.IGNORE_CASE)
private val SUBGRAPH_ID_TITLE_REGEX = Regex("""^([A-Za-z0-9_.-]+)\s*\[(.+)]$""")
private val SEQ_PARTICIPANT_REGEX = Regex("""^(participant|actor)\s+([^\s:]+)(?:\s+as\s+(.+))?$""", RegexOption.IGNORE_CASE)
private val SEQ_NOTE_REGEX = Regex("""^note\s+(left of|right of|over)\s+([^:]+)\s*:\s*(.+)$""", RegexOption.IGNORE_CASE)
private val SEQ_MESSAGE_REGEX =
    Regex("""^([^:\s]+?)\s*(-->>|->>|-->|->|--x|-x|--\)|-\))([+-])?\s*([^:\s]+)\s*:\s*(.*)$""")
private val STATE_ALIAS_REGEX = Regex("""^state\s+"([^"]+)"\s+as\s+([A-Za-z0-9_.-]+)\s*$""", RegexOption.IGNORE_CASE)
private val STATE_COMPOSITE_START_REGEX = Regex("""^state\s+(?:"([^"]+)"\s+as\s+)?([A-Za-z0-9_.-]+)\s*\{\s*$""", RegexOption.IGNORE_CASE)
private val STATE_TRANSITION_REGEX =
    Regex("""^(\[\*]|[A-Za-z0-9_.]+(?:-[A-Za-z0-9_.]+)*)\s*-->\s*(\[\*]|[A-Za-z0-9_.]+(?:-[A-Za-z0-9_.]+)*)(?:\s*:\s*(.+))?$""")
private val STATE_DESC_REGEX = Regex("""^([A-Za-z0-9_.-]+)\s*:\s*(.+)$""")

private fun preprocessMermaidLines(raw: String): List<String> {
    val rawLines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val stripped = mutableListOf<String>()
    var idx = 0
    // Skip optional YAML frontmatter (`--- ... ---`)
    while (idx < rawLines.size && rawLines[idx].isBlank()) idx++
    if (idx < rawLines.size && rawLines[idx].trim() == "---") {
        val closing = (idx + 1 until rawLines.size).firstOrNull { rawLines[it].trim() == "---" }
        if (closing != null) idx = closing + 1
    }
    while (idx < rawLines.size) {
        val line = stripMermaidComment(rawLines[idx]).trim()
        if (line.isNotEmpty()) {
            stripped += line
        }
        idx++
    }
    return stripped
}

private fun stripMermaidComment(line: String): String {
    var inQuotes = false
    var i = 0
    while (i < line.length) {
        val c = line[i]
        if (c == '"' && (i == 0 || line[i - 1] != '\\')) {
            inQuotes = !inQuotes
        } else if (!inQuotes && c == '%' && i + 1 < line.length && line[i + 1] == '%') {
            return line.substring(0, i)
        }
        i++
    }
    return line
}

private fun splitSemicolonStatements(line: String): List<String> {
    val parts = mutableListOf<String>()
    val buf = StringBuilder()
    var inQuotes = false
    var bracketDepth = 0
    var parenDepth = 0
    var braceDepth = 0
    for (i in line.indices) {
        val c = line[i]
        if (c == '"' && (i == 0 || line[i - 1] != '\\')) inQuotes = !inQuotes
        if (!inQuotes) {
            when (c) {
                '[' -> bracketDepth++
                ']' -> bracketDepth = max(0, bracketDepth - 1)
                '(' -> parenDepth++
                ')' -> parenDepth = max(0, parenDepth - 1)
                '{' -> braceDepth++
                '}' -> braceDepth = max(0, braceDepth - 1)
                ';' -> {
                    if (bracketDepth == 0 && parenDepth == 0 && braceDepth == 0) {
                        val s = buf.toString().trim()
                        if (s.isNotEmpty()) parts += s
                        buf.setLength(0)
                        continue
                    }
                }
            }
        }
        buf.append(c)
    }
    val tail = buf.toString().trim()
    if (tail.isNotEmpty()) parts += tail
    return parts
}

private fun parseFlowchart(
    header: String,
    bodyLines: List<String>,
): MermaidParseResult {
    val match = FLOWCHART_HEADER_REGEX.matchEntire(header) ?: return MermaidParseResult.Fallback(MermaidFallbackReason.SYNTAX_ERROR)
    var direction =
        when (match.groupValues[1].uppercase()) {
            "LR" -> MermaidDirection.LR
            "RL" -> MermaidDirection.RL
            "BT" -> MermaidDirection.BT
            "TB" -> MermaidDirection.TB
            else -> MermaidDirection.TD
        }

    val nodesById = LinkedHashMap<String, MermaidFlowNode>()
    val edges = mutableListOf<MermaidFlowEdge>()
    val subgraphs = LinkedHashMap<String, MutableSubgraphBuilder>()
    var activeSubgraphId: String? = null
    var subgraphNestDepth = 0
    var autoSubgraphIndex = 0

    fun registerNode(parsed: ParsedNodeToken): MermaidFallbackReason? {
        val existing = nodesById[parsed.id]
        if (existing == null) {
            if (nodesById.size >= MERMAID_MAX_NODES) return MermaidFallbackReason.NODE_LIMIT_EXCEEDED
            nodesById[parsed.id] =
                MermaidFlowNode(
                    id = parsed.id,
                    label = parsed.label,
                    shape = parsed.shape,
                    subgraphId = activeSubgraphId,
                )
        } else {
            val updatedLabel = if (parsed.hasExplicitLabel) parsed.label else existing.label
            val updatedShape = if (parsed.hasExplicitShape) parsed.shape else existing.shape
            val updatedSubgraph = existing.subgraphId ?: activeSubgraphId
            nodesById[parsed.id] = existing.copy(label = updatedLabel, shape = updatedShape, subgraphId = updatedSubgraph)
        }
        val sgId = nodesById[parsed.id]?.subgraphId
        if (sgId != null) {
            subgraphs[sgId]?.nodeIds?.add(parsed.id)
        }
        return null
    }

    for (rawLine in bodyLines) {
        val statements = splitSemicolonStatements(rawLine)
        for (stmt in statements) {
            val lower = stmt.lowercase()
            if (lower == "end") {
                if (subgraphNestDepth > 0) {
                    subgraphNestDepth--
                    if (subgraphNestDepth == 0) activeSubgraphId = null
                }
                continue
            }
            val subMatch = SUBGRAPH_HEADER_REGEX.matchEntire(stmt)
            if (subMatch != null) {
                subgraphNestDepth++
                if (subgraphNestDepth == 1) {
                    val rest = subMatch.groupValues[1].trim()
                    val idTitle = SUBGRAPH_ID_TITLE_REGEX.matchEntire(rest)
                    val sgId =
                        if (idTitle != null) {
                            idTitle.groupValues[1].trim()
                        } else {
                            "sg_${++autoSubgraphIndex}"
                        }
                    val sgTitle =
                        if (idTitle != null) {
                            unquoteLabel(idTitle.groupValues[2].trim())
                        } else {
                            unquoteLabel(rest)
                        }
                    activeSubgraphId = sgId
                    subgraphs.getOrPut(sgId) { MutableSubgraphBuilder(sgId, sgTitle.ifBlank { sgId }) }
                }
                continue
            }
            val dirMatch = DIRECTION_LINE_REGEX.matchEntire(stmt)
            if (dirMatch != null) {
                if (subgraphNestDepth == 0) {
                    direction = MermaidDirection.valueOf(dirMatch.groupValues[1].uppercase())
                }
                continue
            }
            if (isIgnorableFlowDirective(lower)) continue

            val chain =
                parseFlowStatementChain(stmt)
                    ?: return MermaidParseResult.Fallback(MermaidFallbackReason.SYNTAX_ERROR)
            for (nodeToken in chain.nodes) {
                val limitErr = registerNode(nodeToken)
                if (limitErr != null) return MermaidParseResult.Fallback(limitErr)
            }
            for (edge in chain.edges) {
                if (edges.size >= MERMAID_MAX_EDGES) {
                    return MermaidParseResult.Fallback(MermaidFallbackReason.EDGE_LIMIT_EXCEEDED)
                }
                edges += edge
            }
        }
    }

    if (nodesById.isEmpty()) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    val finalSubgraphs =
        subgraphs.values
            .filter { it.nodeIds.isNotEmpty() }
            .map { MermaidSubgraph(it.id, it.title, it.nodeIds.toList()) }
    return MermaidParseResult.Parsed(
        MermaidDiagram.Flowchart(
            direction = direction,
            nodes = nodesById.values.toList(),
            edges = edges,
            subgraphs = finalSubgraphs,
            isStateDiagram = false,
        ),
    )
}

private class MutableSubgraphBuilder(
    val id: String,
    val title: String,
    val nodeIds: LinkedHashSet<String> = LinkedHashSet(),
)

private fun isIgnorableFlowDirective(lower: String): Boolean =
    lower.startsWith("style ") ||
        lower.startsWith("classdef ") ||
        lower.startsWith("class ") ||
        lower.startsWith("linkstyle ") ||
        lower.startsWith("click ") ||
        lower.startsWith("acc")

private data class ParsedNodeToken(
    val id: String,
    val label: String,
    val shape: MermaidNodeShape,
    val hasExplicitLabel: Boolean,
    val hasExplicitShape: Boolean,
)

private data class FlowStatementChain(
    val nodes: List<ParsedNodeToken>,
    val edges: List<MermaidFlowEdge>,
)

private data class EdgeOpMatch(
    val nextIndex: Int,
    val style: MermaidEdgeStyle,
    val directed: Boolean,
    val label: String?,
)

private fun parseFlowStatementChain(stmt: String): FlowStatementChain? {
    val nodes = mutableListOf<ParsedNodeToken>()
    val edges = mutableListOf<MermaidFlowEdge>()
    var pos = 0
    val n = stmt.length

    fun skipWs() {
        while (pos < n && stmt[pos].isWhitespace()) pos++
    }

    skipWs()
    val first = parseFlowNodeToken(stmt, pos) ?: return null
    nodes += first.first
    pos = first.second
    var previousId = first.first.id

    while (true) {
        skipWs()
        if (pos >= n) break
        // Ignore optional `:::className` trailing style annotation
        if (stmt.startsWith(":::", pos)) {
            pos += 3
            while (pos < n && (stmt[pos].isLetterOrDigit() || stmt[pos] == '_' || stmt[pos] == '-')) pos++
            skipWs()
            if (pos >= n) break
        }
        val edgeMatch = parseEdgeOperator(stmt, pos) ?: return null
        pos = edgeMatch.nextIndex
        skipWs()
        val nextNode = parseFlowNodeToken(stmt, pos) ?: return null
        nodes += nextNode.first
        pos = nextNode.second
        edges +=
            MermaidFlowEdge(
                fromId = previousId,
                toId = nextNode.first.id,
                label = edgeMatch.label?.takeIf { it.isNotBlank() },
                style = edgeMatch.style,
                directed = edgeMatch.directed,
            )
        previousId = nextNode.first.id
    }

    return FlowStatementChain(nodes, edges)
}

private fun parseFlowNodeToken(
    src: String,
    start: Int,
): Pair<ParsedNodeToken, Int>? {
    val n = src.length
    var pos = start
    while (pos < n && src[pos].isWhitespace()) pos++
    if (pos >= n) return null

    val idStart = pos
    while (pos < n) {
        val c = src[pos]
        if (isFlowNodeIdChar(c)) {
            pos++
        } else if (c == '-' && pos > idStart && pos + 1 < n && src[pos + 1].isLetterOrDigit()) {
            pos++
        } else {
            break
        }
    }
    if (pos == idStart) return null
    val id = src.substring(idStart, pos)

    if (pos >= n) {
        return ParsedNodeToken(id, id, MermaidNodeShape.RECT, hasExplicitLabel = false, hasExplicitShape = false) to pos
    }

    // Check shape delimiters immediately attached to node id
    val delimiters: List<Triple<String, String, MermaidNodeShape>> =
        listOf(
            Triple("(((", ")))", MermaidNodeShape.CIRCLE),
            Triple("((", "))", MermaidNodeShape.CIRCLE),
            Triple("([", "])", MermaidNodeShape.ROUNDED),
            Triple("[(", ")]", MermaidNodeShape.ROUNDED),
            Triple("{{", "}}", MermaidNodeShape.DIAMOND),
            Triple("[", "]", MermaidNodeShape.RECT),
            Triple("(", ")", MermaidNodeShape.ROUNDED),
            Triple("{", "}", MermaidNodeShape.DIAMOND),
        )
    for ((open, close, shape) in delimiters) {
        if (src.startsWith(open, pos)) {
            val contentStart = pos + open.length
            val closeIdx = findClosingDelimiter(src, contentStart, close) ?: return null
            val rawLabel = src.substring(contentStart, closeIdx).trim()
            val cleaned = cleanFlowLabel(rawLabel)
            var nextPos = closeIdx + close.length
            if (src.startsWith(":::", nextPos)) {
                nextPos += 3
                while (nextPos < n && (src[nextPos].isLetterOrDigit() || src[nextPos] == '_' || src[nextPos] == '-')) nextPos++
            }
            return ParsedNodeToken(
                id = id,
                label = cleaned.ifBlank { id },
                shape = shape,
                hasExplicitLabel = true,
                hasExplicitShape = true,
            ) to nextPos
        }
    }

    var nextPos = pos
    if (src.startsWith(":::", nextPos)) {
        nextPos += 3
        while (nextPos < n && (src[nextPos].isLetterOrDigit() || src[nextPos] == '_' || src[nextPos] == '-')) nextPos++
    }
    return ParsedNodeToken(id, id, MermaidNodeShape.RECT, hasExplicitLabel = false, hasExplicitShape = false) to nextPos
}

private fun isFlowNodeIdChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '.'

private fun findClosingDelimiter(
    src: String,
    start: Int,
    close: String,
): Int? {
    var inQuotes = false
    var i = start
    while (i + close.length <= src.length) {
        val c = src[i]
        if (c == '"' && (i == start || src[i - 1] != '\\')) {
            inQuotes = !inQuotes
            i++
            continue
        }
        if (!inQuotes && src.startsWith(close, i)) {
            return i
        }
        i++
    }
    return null
}

private fun parseEdgeOperator(
    src: String,
    start: Int,
): EdgeOpMatch? {
    val n = src.length
    var pos = start

    fun readPipeLabel(afterOp: Int): Pair<String?, Int> {
        var idx = afterOp
        while (idx < n && src[idx].isWhitespace()) idx++
        if (idx < n && src[idx] == '|') {
            val endPipe = src.indexOf('|', idx + 1)
            if (endPipe > idx) {
                return cleanFlowLabel(src.substring(idx + 1, endPipe).trim()) to (endPipe + 1)
            }
        }
        return null to afterOp
    }

    // Inline dotted label: `-. label .->` or `-. label .-`
    if (src.startsWith("-.", pos)) {
        val arrowEnd = src.indexOf(".->", pos + 2)
        if (arrowEnd > pos + 2 && !src.startsWith("-.->", pos) && !src.startsWith("-..->", pos)) {
            val label = cleanFlowLabel(src.substring(pos + 2, arrowEnd).trim())
            return EdgeOpMatch(arrowEnd + 3, MermaidEdgeStyle.DASHED, directed = true, label = label)
        }
    }
    // Inline solid label: `-- label -->` or `-- label ---`
    if (src.startsWith("-- ", pos)) {
        val arrowEnd = src.indexOf("-->", pos + 3)
        val lineEnd = src.indexOf("---", pos + 3)
        val hasCloserArrow = arrowEnd > pos + 3 && (lineEnd < 0 || arrowEnd < lineEnd)
        if (hasCloserArrow) {
            val label = cleanFlowLabel(src.substring(pos + 3, arrowEnd).trim())
            return EdgeOpMatch(arrowEnd + 3, MermaidEdgeStyle.SOLID, directed = true, label = label)
        }
        if (lineEnd > pos + 3) {
            val label = cleanFlowLabel(src.substring(pos + 3, lineEnd).trim())
            return EdgeOpMatch(lineEnd + 3, MermaidEdgeStyle.LINE, directed = false, label = label)
        }
    }
    // Inline thick label: `== label ==>`
    if (src.startsWith("== ", pos)) {
        val arrowEnd = src.indexOf("==>", pos + 3)
        if (arrowEnd > pos + 3) {
            val label = cleanFlowLabel(src.substring(pos + 3, arrowEnd).trim())
            return EdgeOpMatch(arrowEnd + 3, MermaidEdgeStyle.THICK, directed = true, label = label)
        }
    }

    // Standard operators longest first
    val ops: List<Triple<String, MermaidEdgeStyle, Boolean>> =
        listOf(
            Triple("-..->", MermaidEdgeStyle.DASHED, true),
            Triple("-.->", MermaidEdgeStyle.DASHED, true),
            Triple("===>", MermaidEdgeStyle.THICK, true),
            Triple("==>", MermaidEdgeStyle.THICK, true),
            Triple("--->", MermaidEdgeStyle.SOLID, true),
            Triple("-->", MermaidEdgeStyle.SOLID, true),
            Triple("->", MermaidEdgeStyle.SOLID, true),
            Triple("-.-", MermaidEdgeStyle.DASHED_LINE, false),
            Triple("---", MermaidEdgeStyle.LINE, false),
            Triple("===", MermaidEdgeStyle.THICK, false),
        )
    for ((op, style, directed) in ops) {
        if (src.startsWith(op, pos)) {
            pos += op.length
            val (label, nextIdx) = readPipeLabel(pos)
            return EdgeOpMatch(nextIdx, style, directed, label)
        }
    }
    return null
}

private fun parseSequenceDiagram(bodyLines: List<String>): MermaidParseResult {
    val participants = LinkedHashMap<String, MermaidSequenceParticipant>()
    val items = mutableListOf<MermaidSequenceItem>()

    fun ensureParticipant(
        id: String,
        label: String = id,
        isActor: Boolean = false,
        explicit: Boolean = false,
    ): Boolean {
        val existing = participants[id]
        if (existing == null) {
            if (participants.size >= MERMAID_MAX_NODES) return false
            participants[id] = MermaidSequenceParticipant(id, label, isActor)
        } else if (explicit) {
            participants[id] = existing.copy(label = label, isActor = isActor)
        }
        return true
    }

    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        val lower = line.lowercase()
        if (lower == "autonumber" ||
            lower == "end" ||
            lower.startsWith("activate ") ||
            lower.startsWith("deactivate ") ||
            lower.startsWith("loop ") ||
            lower.startsWith("alt ") ||
            lower.startsWith("else") ||
            lower.startsWith("opt ") ||
            lower.startsWith("par ") ||
            lower.startsWith("and ") ||
            lower.startsWith("rect ") ||
            lower.startsWith("title ")
        ) {
            continue
        }

        val pMatch = SEQ_PARTICIPANT_REGEX.matchEntire(line)
        if (pMatch != null) {
            val isActor = pMatch.groupValues[1].equals("actor", ignoreCase = true)
            val id = pMatch.groupValues[2].trim()
            val label = pMatch.groupValues[3].trim().ifEmpty { id }
            if (!ensureParticipant(id, cleanFlowLabel(label), isActor = isActor, explicit = true)) {
                return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
            }
            continue
        }

        val noteMatch = SEQ_NOTE_REGEX.matchEntire(line)
        if (noteMatch != null) {
            if (items.size >= MERMAID_MAX_EDGES) {
                return MermaidParseResult.Fallback(MermaidFallbackReason.EDGE_LIMIT_EXCEEDED)
            }
            val posKind =
                when (noteMatch.groupValues[1].lowercase()) {
                    "left of" -> MermaidNotePosition.LEFT_OF
                    "right of" -> MermaidNotePosition.RIGHT_OF
                    else -> MermaidNotePosition.OVER
                }
            val targetIds =
                noteMatch.groupValues[2]
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            if (targetIds.isEmpty()) return MermaidParseResult.Fallback(MermaidFallbackReason.SYNTAX_ERROR)
            for (tid in targetIds) {
                if (!ensureParticipant(tid)) {
                    return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                }
            }
            items += MermaidSequenceItem.Note(posKind, targetIds, cleanFlowLabel(noteMatch.groupValues[3].trim()))
            continue
        }

        val msgMatch = SEQ_MESSAGE_REGEX.matchEntire(line)
        if (msgMatch != null) {
            if (items.size >= MERMAID_MAX_EDGES) {
                return MermaidParseResult.Fallback(MermaidFallbackReason.EDGE_LIMIT_EXCEEDED)
            }
            val fromId = msgMatch.groupValues[1].trim()
            val op = msgMatch.groupValues[2]
            val toId = msgMatch.groupValues[4].trim()
            val label = cleanFlowLabel(msgMatch.groupValues[5].trim())
            if (!ensureParticipant(fromId) || !ensureParticipant(toId)) {
                return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
            }
            items +=
                MermaidSequenceItem.Message(
                    fromId = fromId,
                    toId = toId,
                    label = label,
                    dashed = op.startsWith("--"),
                    crossHead = op.endsWith("x"),
                )
            continue
        }

        return MermaidParseResult.Fallback(MermaidFallbackReason.SYNTAX_ERROR)
    }

    if (participants.isEmpty() || items.isEmpty()) {
        return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    }
    return MermaidParseResult.Parsed(
        MermaidDiagram.Sequence(
            participants = participants.values.toList(),
            items = items,
        ),
    )
}

private fun parseStateDiagram(bodyLines: List<String>): MermaidParseResult {
    var direction = MermaidDirection.TD
    val nodes = LinkedHashMap<String, MermaidFlowNode>()
    val edges = mutableListOf<MermaidFlowEdge>()
    val subgraphs = LinkedHashMap<String, MutableSubgraphBuilder>()
    var activeSubgraphId: String? = null
    var braceDepth = 0

    fun registerState(
        rawId: String,
        isEnd: Boolean,
        explicitLabel: String? = null,
    ): Pair<String, MermaidFallbackReason?> {
        val id =
            when {
                rawId == "[*]" && !isEnd -> "__state_start__"
                rawId == "[*]" && isEnd -> "__state_end__"
                else -> rawId
            }
        val shape =
            when (id) {
                "__state_start__" -> MermaidNodeShape.START_DOT
                "__state_end__" -> MermaidNodeShape.END_DOT
                else -> MermaidNodeShape.ROUNDED
            }
        val existing = nodes[id]
        if (existing == null) {
            if (nodes.size >= MERMAID_MAX_NODES) return id to MermaidFallbackReason.NODE_LIMIT_EXCEEDED
            nodes[id] =
                MermaidFlowNode(
                    id = id,
                    label = explicitLabel ?: if (rawId == "[*]") "" else rawId,
                    shape = shape,
                    subgraphId = if (rawId == "[*]") null else activeSubgraphId,
                )
        } else if (explicitLabel != null) {
            nodes[id] = existing.copy(label = explicitLabel)
        }
        val sg = nodes[id]?.subgraphId
        if (sg != null) subgraphs[sg]?.nodeIds?.add(id)
        return id to null
    }

    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        if (line == "}") {
            if (braceDepth > 0) {
                braceDepth--
                if (braceDepth == 0) activeSubgraphId = null
            }
            continue
        }
        val dirMatch = DIRECTION_LINE_REGEX.matchEntire(line)
        if (dirMatch != null) {
            if (braceDepth == 0) direction = MermaidDirection.valueOf(dirMatch.groupValues[1].uppercase())
            continue
        }
        val compMatch = STATE_COMPOSITE_START_REGEX.matchEntire(line)
        if (compMatch != null) {
            braceDepth++
            if (braceDepth == 1) {
                val id = compMatch.groupValues[2].trim()
                val title = compMatch.groupValues[1].trim().ifEmpty { id }
                activeSubgraphId = id
                subgraphs.getOrPut(id) { MutableSubgraphBuilder(id, title) }
            }
            continue
        }
        val aliasMatch = STATE_ALIAS_REGEX.matchEntire(line)
        if (aliasMatch != null) {
            val label = cleanFlowLabel(aliasMatch.groupValues[1].trim())
            val id = aliasMatch.groupValues[2].trim()
            val (_, err) = registerState(id, isEnd = false, explicitLabel = label)
            if (err != null) return MermaidParseResult.Fallback(err)
            continue
        }
        val transMatch = STATE_TRANSITION_REGEX.matchEntire(line)
        if (transMatch != null) {
            val rawFrom = transMatch.groupValues[1]
            val rawTo = transMatch.groupValues[2]
            val rawLabel = transMatch.groupValues[3].trim()
            val label = if (rawLabel.isNotEmpty()) cleanFlowLabel(rawLabel) else null
            val (fromId, err1) = registerState(rawFrom, isEnd = false)
            if (err1 != null) return MermaidParseResult.Fallback(err1)
            val (toId, err2) = registerState(rawTo, isEnd = true)
            if (err2 != null) return MermaidParseResult.Fallback(err2)
            if (edges.size >= MERMAID_MAX_EDGES) {
                return MermaidParseResult.Fallback(MermaidFallbackReason.EDGE_LIMIT_EXCEEDED)
            }
            edges += MermaidFlowEdge(fromId = fromId, toId = toId, label = label, style = MermaidEdgeStyle.SOLID, directed = true)
            continue
        }
        val descMatch = STATE_DESC_REGEX.matchEntire(line)
        if (descMatch != null) {
            val id = descMatch.groupValues[1].trim()
            val desc = cleanFlowLabel(descMatch.groupValues[2].trim())
            val existing = nodes[id]
            val label = if (existing == null || existing.label == id) "$id\n$desc" else "${existing.label}\n$desc"
            val (_, err) = registerState(id, isEnd = false, explicitLabel = label)
            if (err != null) return MermaidParseResult.Fallback(err)
            continue
        }
        if (line.lowercase().startsWith("note ")) continue
        return MermaidParseResult.Fallback(MermaidFallbackReason.SYNTAX_ERROR)
    }

    if (nodes.isEmpty()) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    val finalSubgraphs =
        subgraphs.values
            .filter { it.nodeIds.isNotEmpty() }
            .map { MermaidSubgraph(it.id, it.title, it.nodeIds.toList()) }
    return MermaidParseResult.Parsed(
        MermaidDiagram.Flowchart(
            direction = direction,
            nodes = nodes.values.toList(),
            edges = edges,
            subgraphs = finalSubgraphs,
            isStateDiagram = true,
        ),
    )
}

private fun unquoteLabel(raw: String): String {
    val t = raw.trim()
    return if (t.length >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
        t.substring(1, t.length - 1)
    } else {
        t
    }
}

private fun cleanFlowLabel(raw: String): String =
    unquoteLabel(raw)
        .replace("<br/>", "\n", ignoreCase = true)
        .replace("<br />", "\n", ignoreCase = true)
        .replace("<br>", "\n", ignoreCase = true)
        .replace("\\n", "\n")
        .trim()

// ---------------------------------------------------------------------------
// Pure Kotlin Deterministic Layout Engine (Unit-Testable)
// ---------------------------------------------------------------------------

internal data class MermaidSubgraphBox(
    val id: String,
    val title: String,
    val rect: Rect,
)

internal data class MermaidFlowLayout(
    val widthDp: Float,
    val heightDp: Float,
    val nodeRects: Map<String, Rect>,
    val subgraphBoxes: List<MermaidSubgraphBox>,
)

internal fun layoutMermaidFlowchart(diagram: MermaidDiagram.Flowchart): MermaidFlowLayout {
    val nodeMap = diagram.nodes.associateBy { it.id }
    val outgoing = LinkedHashMap<String, MutableList<String>>()
    val incoming = LinkedHashMap<String, MutableList<String>>()
    for (node in diagram.nodes) {
        outgoing[node.id] = mutableListOf()
        incoming[node.id] = mutableListOf()
    }
    for (edge in diagram.edges) {
        if (edge.fromId != edge.toId && edge.fromId in nodeMap && edge.toId in nodeMap) {
            outgoing[edge.fromId]?.add(edge.toId)
            incoming[edge.toId]?.add(edge.fromId)
        }
    }

    // Cycle-safe layered rank assignment (Kahn BFS + remaining fallback)
    val inDegree = LinkedHashMap<String, Int>()
    for (node in diagram.nodes) {
        inDegree[node.id] = incoming[node.id]?.size ?: 0
    }
    val rank = LinkedHashMap<String, Int>()
    val queue = ArrayDeque<String>()
    for (node in diagram.nodes) {
        if ((inDegree[node.id] ?: 0) == 0) {
            rank[node.id] = 0
            queue.addLast(node.id)
        }
    }
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        val currentRank = rank[current] ?: 0
        for (next in outgoing[current].orEmpty()) {
            val proposed = currentRank + 1
            if (proposed > (rank[next] ?: 0) && proposed <= diagram.nodes.size) {
                rank[next] = proposed
            }
            val rem = (inDegree[next] ?: 1) - 1
            inDegree[next] = rem
            if (rem == 0) queue.addLast(next)
        }
    }
    // Assign ranks for any cycle members not reached by zero in-degree roots
    for (node in diagram.nodes) {
        if (node.id !in rank) {
            val predMax = incoming[node.id].orEmpty().mapNotNull { rank[it] }.maxOrNull() ?: -1
            rank[node.id] = (predMax + 1).coerceAtMost(diagram.nodes.size)
        }
    }

    val maxRank = rank.values.maxOrNull() ?: 0
    val layers = MutableList(maxRank + 1) { mutableListOf<String>() }
    for (node in diagram.nodes) {
        val r = (rank[node.id] ?: 0).coerceIn(0, maxRank)
        layers[r] += node.id
    }

    // Simple 1-pass barycenter sort to reduce edge crossings
    for (r in 1..maxRank) {
        val prevOrder = layers[r - 1].withIndex().associate { (idx, id) -> id to idx.toFloat() }
        layers[r].sortBy { id ->
            val preds = incoming[id].orEmpty().mapNotNull { prevOrder[it] }
            if (preds.isEmpty()) Float.MAX_VALUE else preds.average().toFloat()
        }
    }

    val reversed = diagram.direction == MermaidDirection.BT || diagram.direction == MermaidDirection.RL
    val horizontal = diagram.direction == MermaidDirection.LR || diagram.direction == MermaidDirection.RL
    val orderedLayers = if (reversed) layers.asReversed() else layers

    fun estimateNodeSize(node: MermaidFlowNode): Size {
        if (node.shape == MermaidNodeShape.START_DOT || node.shape == MermaidNodeShape.END_DOT) {
            return Size(26f, 26f)
        }
        val lines = node.label.split('\n')
        val maxLineChars = lines.maxOfOrNull { lineVisualUnits(it) } ?: 4f
        val textW = (maxLineChars * 7.6f + 28f).coerceIn(72f, 192f)
        val lineCount = lines.size.coerceAtLeast(1)
        val textH = (lineCount * 16f + 22f).coerceIn(40f, 108f)
        return when (node.shape) {
            MermaidNodeShape.DIAMOND -> Size((textW * 1.24f).coerceIn(92f, 210f), (textH * 1.38f).coerceIn(58f, 118f))
            MermaidNodeShape.CIRCLE -> {
                val d = max(textW, textH).coerceIn(56f, 124f)
                Size(d, d)
            }
            else -> Size(textW, textH)
        }
    }

    val nodeSizes = diagram.nodes.associate { it.id to estimateNodeSize(it) }
    val hasEdgeLabels = diagram.edges.any { !it.label.isNullOrBlank() }
    val layerGap = if (horizontal) (if (hasEdgeLabels) 64f else 48f) else (if (hasEdgeLabels) 52f else 40f)
    val siblingGap = 24f
    val padding = if (diagram.subgraphs.isNotEmpty()) 36f else 20f

    val nodeRects = LinkedHashMap<String, Rect>()

    if (!horizontal) {
        val layerWidths =
            orderedLayers.map { layer ->
                if (layer.isEmpty()) {
                    0f
                } else {
                    layer.sumOf { (nodeSizes[it]?.width ?: 80f).toDouble() }.toFloat() + siblingGap * (layer.size - 1)
                }
            }
        val contentWidth = layerWidths.maxOrNull()?.coerceAtLeast(160f) ?: 160f
        var y = padding
        orderedLayers.forEachIndexed { layerIdx, layer ->
            if (layer.isEmpty()) return@forEachIndexed
            val rowH = layer.maxOf { nodeSizes[it]?.height ?: 44f }
            val rowW = layerWidths[layerIdx]
            var x = padding + (contentWidth - rowW) / 2f
            for (id in layer) {
                val sz = nodeSizes[id] ?: Size(80f, 44f)
                val top = y + (rowH - sz.height) / 2f
                nodeRects[id] = Rect(x, top, x + sz.width, top + sz.height)
                x += sz.width + siblingGap
            }
            y += rowH + layerGap
        }
        val totalHeight = (y - layerGap + padding).coerceAtLeast(120f)
        val totalWidth = contentWidth + padding * 2f
        val sgBoxes = buildSubgraphBoxes(diagram.subgraphs, nodeRects)
        return expandLayoutForSubgraphs(totalWidth, totalHeight, nodeRects, sgBoxes, padding)
    } else {
        val layerHeights =
            orderedLayers.map { layer ->
                if (layer.isEmpty()) {
                    0f
                } else {
                    layer.sumOf { (nodeSizes[it]?.height ?: 44f).toDouble() }.toFloat() + siblingGap * (layer.size - 1)
                }
            }
        val contentHeight = layerHeights.maxOrNull()?.coerceAtLeast(120f) ?: 120f
        var x = padding
        orderedLayers.forEachIndexed { layerIdx, layer ->
            if (layer.isEmpty()) return@forEachIndexed
            val colW = layer.maxOf { nodeSizes[it]?.width ?: 80f }
            val colH = layerHeights[layerIdx]
            var y = padding + (contentHeight - colH) / 2f
            for (id in layer) {
                val sz = nodeSizes[id] ?: Size(80f, 44f)
                val left = x + (colW - sz.width) / 2f
                nodeRects[id] = Rect(left, y, left + sz.width, y + sz.height)
                y += sz.height + siblingGap
            }
            x += colW + layerGap
        }
        val totalWidth = (x - layerGap + padding).coerceAtLeast(180f)
        val totalHeight = contentHeight + padding * 2f
        val sgBoxes = buildSubgraphBoxes(diagram.subgraphs, nodeRects)
        return expandLayoutForSubgraphs(totalWidth, totalHeight, nodeRects, sgBoxes, padding)
    }
}

private fun buildSubgraphBoxes(
    subgraphs: List<MermaidSubgraph>,
    nodeRects: Map<String, Rect>,
): List<MermaidSubgraphBox> =
    subgraphs.mapNotNull { sg ->
        val rects = sg.nodeIds.mapNotNull { nodeRects[it] }
        if (rects.isEmpty()) return@mapNotNull null
        val minX = rects.minOf { it.left } - 14f
        val minY = rects.minOf { it.top } - 28f
        val maxX = rects.maxOf { it.right } + 14f
        val maxY = rects.maxOf { it.bottom } + 14f
        MermaidSubgraphBox(sg.id, sg.title, Rect(minX, minY, maxX, maxY))
    }

private fun expandLayoutForSubgraphs(
    width: Float,
    height: Float,
    nodeRects: Map<String, Rect>,
    subgraphBoxes: List<MermaidSubgraphBox>,
    minPad: Float,
): MermaidFlowLayout {
    if (subgraphBoxes.isEmpty()) {
        return MermaidFlowLayout(width, height, nodeRects, emptyList())
    }
    val minX = min(0f, subgraphBoxes.minOf { it.rect.left } - minPad / 2f)
    val minY = min(0f, subgraphBoxes.minOf { it.rect.top } - minPad / 2f)
    val dx = if (minX < 0f) -minX else 0f
    val dy = if (minY < 0f) -minY else 0f
    val shiftedNodes = nodeRects.mapValues { (_, r) -> r.translate(dx, dy) }
    val shiftedSgs = subgraphBoxes.map { it.copy(rect = it.rect.translate(dx, dy)) }
    val maxX = max(width + dx, shiftedSgs.maxOf { it.rect.right } + minPad / 2f)
    val maxY = max(height + dy, shiftedSgs.maxOf { it.rect.bottom } + minPad / 2f)
    return MermaidFlowLayout(maxX, maxY, shiftedNodes, shiftedSgs)
}

internal data class MermaidSequenceLayout(
    val widthDp: Float,
    val heightDp: Float,
    val headerRects: Map<String, Rect>,
    val laneCenterX: Map<String, Float>,
    val lifelineTopY: Float,
    val lifelineBottomY: Float,
    val itemRowY: List<Float>,
)

internal fun layoutMermaidSequence(diagram: MermaidDiagram.Sequence): MermaidSequenceLayout {
    val padX = 20f
    val padY = 18f
    val headerH = 38f
    val laneGap = 24f
    val headerRects = LinkedHashMap<String, Rect>()
    val laneCenterX = LinkedHashMap<String, Float>()

    var x = padX
    for (p in diagram.participants) {
        val w = (lineVisualUnits(p.label) * 7.8f + 26f).coerceIn(82f, 152f)
        val rect = Rect(x, padY, x + w, padY + headerH)
        headerRects[p.id] = rect
        laneCenterX[p.id] = rect.center.x
        x += w + laneGap
    }
    val totalWidth = (x - laneGap + padX).coerceAtLeast(220f)
    val lifelineTop = padY + headerH
    val rowY = mutableListOf<Float>()
    var y = lifelineTop + 28f
    for (item in diagram.items) {
        rowY += y
        y +=
            when (item) {
                is MermaidSequenceItem.Message -> if (item.fromId == item.toId) 52f else 44f
                is MermaidSequenceItem.Note -> {
                    val lines = item.text.count { it == '\n' } + 1
                    (lines * 16f + 34f).coerceAtLeast(48f)
                }
            }
    }
    val lifelineBottom = y + 8f
    val totalHeight = lifelineBottom + 18f
    return MermaidSequenceLayout(
        widthDp = totalWidth,
        heightDp = totalHeight,
        headerRects = headerRects,
        laneCenterX = laneCenterX,
        lifelineTopY = lifelineTop,
        lifelineBottomY = lifelineBottom,
        itemRowY = rowY,
    )
}

private fun lineVisualUnits(line: String): Float {
    var units = 0f
    for (ch in line) {
        units += if (ch.code > 0x2E80) 1.85f else 1.0f
    }
    return units.coerceAtLeast(2f)
}

// ---------------------------------------------------------------------------
// Compose UI: Minimal Inline Card + Fullscreen Zoomable Viewer (Graphic / Source)
// ---------------------------------------------------------------------------

@Composable
internal fun MermaidDiagramCard(
    p: Palette,
    diagram: MermaidDiagram,
    rawCode: String,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val actionAccent = LocalActionAccent.current
    val isDark = p.bg.luminance() < 0.5f
    val mermaidPalette =
        remember(scheme, semantic, actionAccent, isDark) {
            resolveMermaidPalette(scheme, semantic, actionAccent, isDark)
        }
    var fullScreenOpen by remember(rawCode) { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)
    val diagramTypeLabel =
        when (diagram) {
            is MermaidDiagram.Sequence -> "时序图"
            is MermaidDiagram.Flowchart -> if (diagram.isStateDiagram) "状态图" else "流程图"
        }

    // Minimal inline rounded frame: zero header bar, zero toolbar buttons; tap opens fullscreen viewer
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .clip(shape)
                .background(mermaidPalette.canvasBg, shape)
                .semantics { contentDescription = "Mermaid $diagramTypeLabel，点击全屏浏览" }
                .clickable(role = Role.Button, onClickLabel = "全屏浏览$diagramTypeLabel") {
                    fullScreenOpen = true
                },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 112.dp, max = 340.dp)
                    .horizontalScroll(rememberScrollState())
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp),
            contentAlignment = Alignment.Center,
        ) {
            MermaidDiagramCanvas(
                diagram = diagram,
                palette = mermaidPalette,
            )
        }
    }

    if (fullScreenOpen) {
        MermaidFullScreenDialog(
            p = p,
            diagram = diagram,
            rawCode = rawCode,
            mermaidPalette = mermaidPalette,
            onDismiss = { fullScreenOpen = false },
        )
    }
}

internal fun computeMermaidDiagramSizeDp(diagram: MermaidDiagram): Pair<Float, Float> =
    when (diagram) {
        is MermaidDiagram.Flowchart -> {
            val layout = layoutMermaidFlowchart(diagram)
            layout.widthDp to layout.heightDp
        }
        is MermaidDiagram.Sequence -> {
            val layout = layoutMermaidSequence(diagram)
            layout.widthDp to layout.heightDp
        }
    }

internal fun computeMermaidFitScale(
    viewportWidthDp: Float,
    viewportHeightDp: Float,
    diagramWidthDp: Float,
    diagramHeightDp: Float,
    minScale: Float = 0.15f,
    maxScale: Float = 3.0f,
): Float {
    if (viewportWidthDp <= 0f || viewportHeightDp <= 0f || diagramWidthDp <= 0f || diagramHeightDp <= 0f) {
        return 1f
    }
    return min(viewportWidthDp / diagramWidthDp, viewportHeightDp / diagramHeightDp).coerceIn(minScale, maxScale)
}

@Composable
internal fun MermaidFullScreenDialog(
    p: Palette,
    diagram: MermaidDiagram,
    rawCode: String,
    mermaidPalette: MermaidPalette,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotion()
    val diagramSize = remember(diagram) { computeMermaidDiagramSizeDp(diagram) }
    var showSource by remember(rawCode) { mutableStateOf(false) }
    var fitScale by remember(rawCode) { mutableFloatStateOf(1f) }
    var initializedFit by remember(rawCode) { mutableStateOf(false) }
    var scale by remember(rawCode) { mutableFloatStateOf(1f) }
    var panOffset by remember(rawCode) { mutableStateOf(Offset.Zero) }
    var copiedTick by remember(rawCode) { mutableIntStateOf(0) }
    val currentFitScale by rememberUpdatedState(fitScale)

    LaunchedEffect(copiedTick) {
        if (copiedTick > 0) {
            delay(700L)
            copiedTick = 0
        }
    }
    val copied = copiedTick > 0

    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        BackHandler(onBack = onDismiss)
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(scheme.surface)
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .displayCutoutPadding(),
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesIconButton(
                    icon = AppIconName.Close,
                    contentDescription = "关闭全屏图表",
                    onClick = onDismiss,
                )
                HermesSegmentedControl(
                    options = listOf("图形", "源码"),
                    selectedIndex = if (showSource) 1 else 0,
                    onSelect = { idx -> showSource = idx == 1 },
                    modifier = Modifier.weight(1f),
                )
                if (!showSource) {
                    HermesIconButton(
                        icon = AppIconName.Refresh,
                        contentDescription = "适配屏幕",
                        onClick = {
                            scale = fitScale
                            panOffset = Offset.Zero
                        },
                    )
                }
                HermesIconButton(
                    icon = AppIconName.Copy,
                    contentDescription = "复制源码",
                    tint = if (copied) actionAccent else scheme.onSurface,
                    modifier =
                        Modifier.semantics {
                            if (copied) stateDescription = "已复制"
                        },
                    onClick = {
                        if (copyMermaidSource(context, rawCode)) copiedTick++
                    },
                )
            }

            AnimatedContent(
                targetState = showSource,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                transitionSpec = {
                    val spec = if (reducedMotion) snap<Float>() else tween<Float>(durationMillis = 160)
                    fadeIn(spec) togetherWith fadeOut(spec)
                },
                label = "mermaidFullScreenMode",
            ) { sourceMode ->
                if (sourceMode) {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        AssistantFencedCode(p = p, language = "mermaid", code = rawCode)
                    }
                } else {
                    BoxWithConstraints(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .clipToBounds()
                                .background(mermaidPalette.canvasBg)
                                .pointerInput(rawCode) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        val minZoom = min(0.5f, currentFitScale).coerceAtLeast(0.15f)
                                        scale = (scale * zoom).coerceIn(minZoom, 3.0f)
                                        panOffset = Offset(panOffset.x + pan.x, panOffset.y + pan.y)
                                    }
                                }.pointerInput(rawCode) {
                                    detectTapGestures(
                                        onDoubleTap = {
                                            scale = currentFitScale
                                            panOffset = Offset.Zero
                                        },
                                    )
                                },
                        contentAlignment = Alignment.Center,
                    ) {
                        val computedFit =
                            remember(maxWidth, maxHeight, diagramSize) {
                                computeMermaidFitScale(
                                    viewportWidthDp = maxWidth.value,
                                    viewportHeightDp = maxHeight.value,
                                    diagramWidthDp = diagramSize.first,
                                    diagramHeightDp = diagramSize.second,
                                )
                            }
                        LaunchedEffect(computedFit) {
                            fitScale = computedFit
                            if (!initializedFit) {
                                scale = computedFit
                                panOffset = Offset.Zero
                                initializedFit = true
                            }
                        }
                        Box(
                            modifier =
                                Modifier
                                    .wrapContentSize(unbounded = true)
                                    .graphicsLayer {
                                        scaleX = scale
                                        scaleY = scale
                                        translationX = panOffset.x
                                        translationY = panOffset.y
                                    },
                        ) {
                            MermaidDiagramCanvas(
                                diagram = diagram,
                                palette = mermaidPalette,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun copyMermaidSource(
    context: Context,
    code: String,
): Boolean =
    try {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Mermaid", code))
        true
    } catch (_: RuntimeException) {
        Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
        false
    }

@Composable
internal fun MermaidDiagramCanvas(
    diagram: MermaidDiagram,
    palette: MermaidPalette,
    modifier: Modifier = Modifier,
) {
    val textMeasurer = rememberTextMeasurer()
    when (diagram) {
        is MermaidDiagram.Flowchart -> {
            val layout = remember(diagram) { layoutMermaidFlowchart(diagram) }
            Canvas(
                modifier =
                    modifier
                        .requiredSize(layout.widthDp.dp, layout.heightDp.dp),
            ) {
                drawMermaidFlowchart(diagram, layout, palette, textMeasurer)
            }
        }
        is MermaidDiagram.Sequence -> {
            val layout = remember(diagram) { layoutMermaidSequence(diagram) }
            Canvas(
                modifier =
                    modifier
                        .requiredSize(layout.widthDp.dp, layout.heightDp.dp),
            ) {
                drawMermaidSequence(diagram, layout, palette, textMeasurer)
            }
        }
    }
}

internal fun DrawScope.drawMermaidFlowchart(
    diagram: MermaidDiagram.Flowchart,
    layout: MermaidFlowLayout,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
    compact: Boolean = false,
) {
    val dpScale = density
    val labelStyle = if (compact) {
        TextStyle(fontSize = 18.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
    } else {
        TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium)
    }
    val edgeLabelStyle = TextStyle(fontSize = 10.sp, lineHeight = 13.sp, fontWeight = FontWeight.Medium)
    val subgraphTitleStyle = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold)

    // 1. Subgraphs
    for (sg in layout.subgraphBoxes) {
        val rect = sg.rect.scaleBy(dpScale)
        val radius = CornerRadius(12.dp.toPx())
        drawRoundRect(
            color = palette.subgraphFill,
            topLeft = rect.topLeft,
            size = rect.size,
            cornerRadius = radius,
        )
        drawRoundRect(
            color = palette.subgraphStroke,
            topLeft = rect.topLeft,
            size = rect.size,
            cornerRadius = radius,
            style = Stroke(width = 1.2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 6f))),
        )
        val titleMeasured =
            textMeasurer.measure(
                text = sg.title,
                style = subgraphTitleStyle.copy(color = palette.subgraphTitle),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = max(40, (rect.width - 16.dp.toPx()).roundToInt())),
            )
        drawText(
            textLayoutResult = titleMeasured,
            topLeft = Offset(rect.left + 10.dp.toPx(), rect.top + 6.dp.toPx()),
        )
    }

    // 2. Edges
    val horizontal = diagram.direction == MermaidDirection.LR || diagram.direction == MermaidDirection.RL
    for (edge in diagram.edges) {
        val fromRect = layout.nodeRects[edge.fromId]?.scaleBy(dpScale) ?: continue
        val toRect = layout.nodeRects[edge.toId]?.scaleBy(dpScale) ?: continue
        val strokeWidth =
            when (edge.style) {
                MermaidEdgeStyle.THICK -> 2.4.dp.toPx()
                else -> 1.5.dp.toPx()
            }
        val dashEffect =
            when (edge.style) {
                MermaidEdgeStyle.DASHED, MermaidEdgeStyle.DASHED_LINE -> PathEffect.dashPathEffect(floatArrayOf(10f, 7f))
                else -> null
            }

        val (startPt, endPt, midPt) =
            if (edge.fromId == edge.toId) {
                // Self-loop on the right edge
                val s = Offset(fromRect.right, fromRect.center.y - 6.dp.toPx())
                val e = Offset(fromRect.right, fromRect.center.y + 6.dp.toPx())
                val loopX = fromRect.right + 28.dp.toPx()
                val path =
                    Path().apply {
                        moveTo(s.x, s.y)
                        cubicTo(loopX, s.y - 16.dp.toPx(), loopX, e.y + 16.dp.toPx(), e.x, e.y)
                    }
                drawPath(path, palette.edgeStroke, style = Stroke(strokeWidth, cap = StrokeCap.Round, pathEffect = dashEffect))
                if (edge.directed) drawArrowHead(Offset(loopX, e.y + 4.dp.toPx()), e, palette.edgeStroke, 6.dp.toPx())
                Triple(s, e, Offset(loopX, fromRect.center.y))
            } else {
                val (s, e) = computeEdgeEndpoints(fromRect, toRect, horizontal)
                val controlMid = Offset((s.x + e.x) / 2f, (s.y + e.y) / 2f)
                val path =
                    Path().apply {
                        moveTo(s.x, s.y)
                        if (horizontal) {
                            val cx = (s.x + e.x) / 2f
                            cubicTo(cx, s.y, cx, e.y, e.x, e.y)
                        } else {
                            val cy = (s.y + e.y) / 2f
                            cubicTo(s.x, cy, e.x, cy, e.x, e.y)
                        }
                    }
                drawPath(path, palette.edgeStroke, style = Stroke(strokeWidth, cap = StrokeCap.Round, pathEffect = dashEffect))
                if (edge.directed) {
                    val tangentStart =
                        if (horizontal) Offset((s.x + e.x) / 2f, e.y) else Offset(e.x, (s.y + e.y) / 2f)
                    val headFrom = if ((tangentStart - e).getDistance() < 1f) s else tangentStart
                    drawArrowHead(headFrom, e, palette.edgeStroke, 6.5.dp.toPx())
                }
                Triple(s, e, controlMid)
            }

        // Edge label pill
        val label = edge.label
        if (!label.isNullOrBlank()) {
            val measured =
                textMeasurer.measure(
                    text = label,
                    style = edgeLabelStyle.copy(color = palette.edgeLabelText, textAlign = TextAlign.Center),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    constraints = Constraints(maxWidth = 110.dp.toPx().roundToInt()),
                )
            val padH = 5.dp.toPx()
            val padV = 2.dp.toPx()
            val pillW = measured.size.width + padH * 2f
            val pillH = measured.size.height + padV * 2f
            val pillTopLeft = Offset(midPt.x - pillW / 2f, midPt.y - pillH / 2f)
            drawRoundRect(
                color = palette.edgeLabelBg,
                topLeft = pillTopLeft,
                size = Size(pillW, pillH),
                cornerRadius = CornerRadius(pillH / 2f),
            )
            drawText(
                textLayoutResult = measured,
                topLeft = Offset(pillTopLeft.x + padH, pillTopLeft.y + padV),
            )
        }
        // Keep startPt & endPt used cleanly
        if (startPt.x.isNaN() || endPt.x.isNaN()) continue
    }

    // 3. Nodes
    for (node in diagram.nodes) {
        val rect = layout.nodeRects[node.id]?.scaleBy(dpScale) ?: continue
        val isDecision = node.shape == MermaidNodeShape.DIAMOND
        val fill = if (isDecision) palette.decisionFill else palette.nodeFill
        val stroke = if (isDecision) palette.decisionStroke else palette.nodeStroke
        val textColor = if (isDecision) palette.decisionText else palette.nodeText
        val strokeStyle = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

        when (node.shape) {
            MermaidNodeShape.START_DOT -> {
                drawCircle(color = palette.accentDot, radius = rect.minDimension * 0.38f, center = rect.center)
                continue
            }
            MermaidNodeShape.END_DOT -> {
                drawCircle(color = palette.edgeStroke, radius = rect.minDimension * 0.44f, center = rect.center, style = strokeStyle)
                drawCircle(color = palette.edgeStroke, radius = rect.minDimension * 0.25f, center = rect.center)
                continue
            }
            MermaidNodeShape.RECT -> {
                val r = CornerRadius(6.dp.toPx())
                drawRoundRect(fill, rect.topLeft, rect.size, r)
                drawRoundRect(stroke, rect.topLeft, rect.size, r, style = strokeStyle)
            }
            MermaidNodeShape.ROUNDED -> {
                val r = CornerRadius(min(rect.height / 2f, 16.dp.toPx()))
                drawRoundRect(fill, rect.topLeft, rect.size, r)
                drawRoundRect(stroke, rect.topLeft, rect.size, r, style = strokeStyle)
            }
            MermaidNodeShape.CIRCLE -> {
                val radius = rect.minDimension / 2f
                drawCircle(fill, radius, rect.center)
                drawCircle(stroke, radius, rect.center, style = strokeStyle)
            }
            MermaidNodeShape.DIAMOND -> {
                val path =
                    Path().apply {
                        moveTo(rect.center.x, rect.top)
                        lineTo(rect.right, rect.center.y)
                        lineTo(rect.center.x, rect.bottom)
                        lineTo(rect.left, rect.center.y)
                        close()
                    }
                drawPath(path, fill)
                drawPath(path, stroke, style = strokeStyle)
            }
        }

        val maxTextW =
            when (node.shape) {
                MermaidNodeShape.DIAMOND -> (rect.width * 0.62f)
                MermaidNodeShape.CIRCLE -> (rect.width * 0.78f)
                else -> (rect.width - 14.dp.toPx())
            }.coerceAtLeast(24f)
        val measured =
            textMeasurer.measure(
                text = node.label,
                style = labelStyle.copy(color = textColor, textAlign = TextAlign.Center),
                maxLines = if (compact) 1 else 3,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = maxTextW.roundToInt()),
            )
        drawText(
            textLayoutResult = measured,
            topLeft = Offset(rect.center.x - measured.size.width / 2f, rect.center.y - measured.size.height / 2f),
        )
    }
}

internal fun DrawScope.drawMermaidSequence(
    diagram: MermaidDiagram.Sequence,
    layout: MermaidSequenceLayout,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
) {
    val dpScale = density
    val headerStyle = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold)
    val msgStyle = TextStyle(fontSize = 10.5.sp, lineHeight = 13.5.sp, fontWeight = FontWeight.Normal)
    val noteStyle = TextStyle(fontSize = 10.5.sp, lineHeight = 13.5.sp, fontWeight = FontWeight.Normal)
    val strokeStyle = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val lifelineDash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f))

    val topY = layout.lifelineTopY * dpScale
    val bottomY = layout.lifelineBottomY * dpScale

    // 1. Lifelines & participant header boxes
    for (participant in diagram.participants) {
        val cx = (layout.laneCenterX[participant.id] ?: continue) * dpScale
        drawLine(
            color = palette.lifelineStroke,
            start = Offset(cx, topY),
            end = Offset(cx, bottomY),
            strokeWidth = 1.2.dp.toPx(),
            pathEffect = lifelineDash,
        )
        val rect = layout.headerRects[participant.id]?.scaleBy(dpScale) ?: continue
        val corner = if (participant.isActor) CornerRadius(rect.height / 2f) else CornerRadius(10.dp.toPx())
        drawRoundRect(palette.nodeFill, rect.topLeft, rect.size, corner)
        drawRoundRect(palette.nodeStroke, rect.topLeft, rect.size, corner, style = strokeStyle)
        val measured =
            textMeasurer.measure(
                text = participant.label,
                style = headerStyle.copy(color = palette.nodeText, textAlign = TextAlign.Center),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = max(24, (rect.width - 10.dp.toPx()).roundToInt())),
            )
        drawText(
            textLayoutResult = measured,
            topLeft = Offset(rect.center.x - measured.size.width / 2f, rect.center.y - measured.size.height / 2f),
        )
    }

    // 2. Messages and notes
    diagram.items.forEachIndexed { idx, item ->
        val y = (layout.itemRowY.getOrNull(idx) ?: return@forEachIndexed) * dpScale
        when (item) {
            is MermaidSequenceItem.Message -> {
                val fromX = (layout.laneCenterX[item.fromId] ?: return@forEachIndexed) * dpScale
                val toX = (layout.laneCenterX[item.toId] ?: return@forEachIndexed) * dpScale
                val dash = if (item.dashed) PathEffect.dashPathEffect(floatArrayOf(9f, 6f)) else null
                if (item.fromId == item.toId) {
                    val loopW = 36.dp.toPx()
                    val loopH = 18.dp.toPx()
                    val path =
                        Path().apply {
                            moveTo(fromX, y)
                            lineTo(fromX + loopW, y)
                            lineTo(fromX + loopW, y + loopH)
                            lineTo(fromX, y + loopH)
                        }
                    drawPath(path, palette.edgeStroke, style = Stroke(1.5.dp.toPx(), pathEffect = dash))
                    drawArrowHead(Offset(fromX + loopW, y + loopH), Offset(fromX, y + loopH), palette.edgeStroke, 6.dp.toPx())
                    if (item.label.isNotBlank()) {
                        val measured =
                            textMeasurer.measure(
                                text = item.label,
                                style = msgStyle.copy(color = palette.edgeLabelText),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                constraints = Constraints(maxWidth = 120.dp.toPx().roundToInt()),
                            )
                        drawText(measured, topLeft = Offset(fromX + 6.dp.toPx(), y - measured.size.height - 2.dp.toPx()))
                    }
                } else {
                    drawLine(
                        color = palette.edgeStroke,
                        start = Offset(fromX, y),
                        end = Offset(toX, y),
                        strokeWidth = 1.5.dp.toPx(),
                        pathEffect = dash,
                    )
                    if (item.crossHead) {
                        val cSize = 4.5.dp.toPx()
                        drawLine(palette.edgeStroke, Offset(toX - cSize, y - cSize), Offset(toX + cSize, y + cSize), 1.6.dp.toPx())
                        drawLine(palette.edgeStroke, Offset(toX - cSize, y + cSize), Offset(toX + cSize, y - cSize), 1.6.dp.toPx())
                    } else {
                        drawArrowHead(Offset(fromX, y), Offset(toX, y), palette.edgeStroke, 6.5.dp.toPx())
                    }
                    if (item.label.isNotBlank()) {
                        val span = kotlin.math.abs(toX - fromX).coerceAtLeast(64.dp.toPx())
                        val measured =
                            textMeasurer.measure(
                                text = item.label,
                                style = msgStyle.copy(color = palette.edgeLabelText, textAlign = TextAlign.Center),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                constraints = Constraints(maxWidth = (span - 8.dp.toPx()).coerceAtLeast(40f).roundToInt()),
                            )
                        val midX = (fromX + toX) / 2f
                        drawText(
                            textLayoutResult = measured,
                            topLeft = Offset(midX - measured.size.width / 2f, y - measured.size.height - 4.dp.toPx()),
                        )
                    }
                }
            }
            is MermaidSequenceItem.Note -> {
                val xs = item.participantIds.mapNotNull { layout.laneCenterX[it]?.times(dpScale) }
                if (xs.isEmpty()) return@forEachIndexed
                val minLaneX = xs.min()
                val maxLaneX = xs.max()
                val measured =
                    textMeasurer.measure(
                        text = item.text,
                        style = noteStyle.copy(color = palette.noteText, textAlign = TextAlign.Center),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        constraints = Constraints(maxWidth = 136.dp.toPx().roundToInt()),
                    )
                val padH = 8.dp.toPx()
                val padV = 5.dp.toPx()
                val boxW = max(measured.size.width + padH * 2f, (maxLaneX - minLaneX) + 32.dp.toPx())
                val boxH = measured.size.height + padV * 2f
                val left =
                    when (item.position) {
                        MermaidNotePosition.LEFT_OF -> (minLaneX - boxW - 10.dp.toPx()).coerceAtLeast(4.dp.toPx())
                        MermaidNotePosition.RIGHT_OF -> minLaneX + 10.dp.toPx()
                        MermaidNotePosition.OVER -> (minLaneX + maxLaneX) / 2f - boxW / 2f
                    }.coerceIn(4.dp.toPx(), max(4.dp.toPx(), size.width - boxW - 4.dp.toPx()))
                val top = y - boxH / 2f
                val radius = CornerRadius(8.dp.toPx())
                drawRoundRect(palette.noteFill, Offset(left, top), Size(boxW, boxH), radius)
                drawRoundRect(palette.noteStroke, Offset(left, top), Size(boxW, boxH), radius, style = Stroke(1.dp.toPx()))
                drawText(
                    textLayoutResult = measured,
                    topLeft = Offset(left + (boxW - measured.size.width) / 2f, top + padV),
                )
            }
        }
    }
}

private fun computeEdgeEndpoints(
    from: Rect,
    to: Rect,
    horizontal: Boolean,
): Pair<Offset, Offset> =
    if (horizontal) {
        if (to.center.x >= from.center.x) {
            Offset(from.right, from.center.y) to Offset(to.left, to.center.y)
        } else {
            Offset(from.left, from.center.y) to Offset(to.right, to.center.y)
        }
    } else {
        if (to.center.y >= from.center.y) {
            Offset(from.center.x, from.bottom) to Offset(to.center.x, to.top)
        } else {
            Offset(from.center.x, from.top) to Offset(to.center.x, to.bottom)
        }
    }

private fun DrawScope.drawArrowHead(
    from: Offset,
    to: Offset,
    color: Color,
    headLen: Float,
) {
    val angle = atan2((to.y - from.y).toDouble(), (to.x - from.x).toDouble())
    val spread = PI / 6.5
    val p1 =
        Offset(
            x = to.x - (headLen * cos(angle - spread)).toFloat(),
            y = to.y - (headLen * sin(angle - spread)).toFloat(),
        )
    val p2 =
        Offset(
            x = to.x - (headLen * cos(angle + spread)).toFloat(),
            y = to.y - (headLen * sin(angle + spread)).toFloat(),
        )
    val path =
        Path().apply {
            moveTo(to.x, to.y)
            lineTo(p1.x, p1.y)
            lineTo(p2.x, p2.y)
            close()
        }
    drawPath(path, color)
}

private fun Rect.scaleBy(factor: Float): Rect = Rect(left * factor, top * factor, right * factor, bottom * factor)
