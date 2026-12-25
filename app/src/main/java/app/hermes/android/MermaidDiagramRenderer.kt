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
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesSemanticColors
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.ensureMinimumContrast
import app.hermes.android.designsystem.relativeLuminance
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal const val MERMAID_MAX_NODES = 240
internal const val MERMAID_MAX_EDGES = 480
internal const val MERMAID_MAX_CHARS = 96_000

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
internal data class MermaidClassDef(
    val name: String,
    val stereotype: String? = null,
    val fields: List<String> = emptyList(),
    val methods: List<String> = emptyList(),
)

@Immutable
internal data class MermaidClassRelation(
    val from: String,
    val to: String,
    val relationOp: String,
    val label: String? = null,
    val fromCardinality: String? = null,
    val toCardinality: String? = null,
)

@Immutable
internal data class MermaidErAttribute(
    val type: String,
    val name: String,
    val keyTag: String? = null,
    val comment: String? = null,
)

@Immutable
internal data class MermaidErEntity(
    val name: String,
    val attributes: List<MermaidErAttribute> = emptyList(),
)

@Immutable
internal data class MermaidErRelation(
    val from: String,
    val to: String,
    val leftCardinality: String,
    val rightCardinality: String,
    val dashed: Boolean = false,
    val label: String = "",
)

internal enum class MermaidGanttTaskStatus {
    NORMAL,
    DONE,
    ACTIVE,
    CRIT,
    MILESTONE,
}

@Immutable
internal data class MermaidGanttTask(
    val id: String,
    val label: String,
    val startDay: Float,
    val durationDays: Float,
    val status: MermaidGanttTaskStatus = MermaidGanttTaskStatus.NORMAL,
)

@Immutable
internal data class MermaidGanttSection(
    val title: String,
    val tasks: List<MermaidGanttTask>,
)

@Immutable
internal data class MermaidPieSlice(
    val label: String,
    val value: Float,
    val fraction: Float,
)

internal enum class MermaidGitCommitType {
    NORMAL,
    REVERSE,
    HIGHLIGHT,
}

@Immutable
internal data class MermaidGitCommit(
    val id: String,
    val branch: String,
    val branchIndex: Int,
    val parentIndex: Int? = null,
    val mergeParentIndex: Int? = null,
    val tag: String? = null,
    val type: MermaidGitCommitType = MermaidGitCommitType.NORMAL,
)

@Immutable
internal data class MermaidMindmapNode(
    val label: String,
    val depth: Int,
    val children: List<MermaidMindmapNode> = emptyList(),
)

@Immutable
internal data class MermaidTimelineEntry(
    val period: String,
    val events: List<String>,
)

@Immutable
internal data class MermaidTimelineSection(
    val title: String,
    val entries: List<MermaidTimelineEntry>,
)

internal enum class MermaidXySeriesKind {
    BAR,
    LINE,
}

@Immutable
internal data class MermaidXySeries(
    val kind: MermaidXySeriesKind,
    val values: List<Float>,
    val label: String = "",
)

@Immutable
internal data class MermaidJourneyTask(
    val label: String,
    val score: Int,
    val actors: List<String>,
)

@Immutable
internal data class MermaidJourneySection(
    val title: String,
    val tasks: List<MermaidJourneyTask>,
)

@Immutable
internal sealed interface MermaidExtendedDiagram {
    val typeLabel: String

    @Immutable
    data class ClassDiagram(
        val classes: List<MermaidClassDef>,
        val relations: List<MermaidClassRelation>,
    ) : MermaidExtendedDiagram {
        override val typeLabel: String get() = "类图"
    }

    @Immutable
    data class ErDiagram(
        val entities: List<MermaidErEntity>,
        val relations: List<MermaidErRelation>,
    ) : MermaidExtendedDiagram {
        override val typeLabel: String get() = "ER 图"
    }

    @Immutable
    data class Gantt(
        val title: String,
        val dateFormat: String,
        val sections: List<MermaidGanttSection>,
        val totalDays: Float,
    ) : MermaidExtendedDiagram {
        override val typeLabel: String get() = "甘特图"
    }

    @Immutable
    data class Pie(
        val title: String,
        val showData: Boolean,
        val slices: List<MermaidPieSlice>,
        val total: Float,
    ) : MermaidExtendedDiagram {
        override val typeLabel: String get() = "饼图"
    }

    @Immutable
    data class GitGraph(
        val commits: List<MermaidGitCommit>,
        val branches: List<String>,
    ) : MermaidExtendedDiagram {
        override val typeLabel: String get() = "Git 分支图"
    }

    @Immutable
    data class Mindmap(
        val root: MermaidMindmapNode,
    ) : MermaidExtendedDiagram {
        override val typeLabel: String get() = "思维导图"
    }

    @Immutable
    data class Timeline(
        val title: String,
        val sections: List<MermaidTimelineSection>,
    ) : MermaidExtendedDiagram {
        override val typeLabel: String get() = "时间轴"
    }

    @Immutable
    data class XyChart(
        val title: String,
        val xLabel: String,
        val xCategories: List<String>,
        val yLabel: String,
        val yMin: Float,
        val yMax: Float,
        val series: List<MermaidXySeries>,
    ) : MermaidExtendedDiagram {
        override val typeLabel: String get() = "XY 图表"
    }

    @Immutable
    data class Journey(
        val title: String,
        val sections: List<MermaidJourneySection>,
    ) : MermaidExtendedDiagram {
        override val typeLabel: String get() = "用户旅程图"
    }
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
        val extended: MermaidExtendedDiagram? = null,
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
    val nodeFill = if (isDark) colorScheme.surfaceContainerHigh else colorScheme.surfaceContainerLowest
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
        CLASS_HEADER_REGEX.matches(header) -> parseClassDiagram(body)
        ER_HEADER_REGEX.matches(header) -> parseErDiagram(body)
        GANTT_HEADER_REGEX.matches(header) -> parseGanttDiagram(body)
        PIE_HEADER_REGEX.matches(header) -> parsePieDiagram(header, body)
        GITGRAPH_HEADER_REGEX.matches(header) -> parseGitGraphDiagram(body)
        MINDMAP_HEADER_REGEX.matches(header) -> parseMindmapDiagram(raw)
        TIMELINE_HEADER_REGEX.matches(header) -> parseTimelineDiagram(body)
        XYCHART_HEADER_REGEX.matches(header) -> parseXyChartDiagram(body)
        JOURNEY_HEADER_REGEX.matches(header) -> parseJourneyDiagram(body)
        else -> MermaidParseResult.Fallback(MermaidFallbackReason.UNSUPPORTED_TYPE)
    }
}

private val FLOWCHART_HEADER_REGEX = Regex("""^(?:flowchart|graph)(?:\s+(TD|TB|LR|RL|BT))?\s*;?$""", RegexOption.IGNORE_CASE)
private val SEQUENCE_HEADER_REGEX = Regex("""^sequenceDiagram\s*;?$""", RegexOption.IGNORE_CASE)
private val STATE_HEADER_REGEX = Regex("""^stateDiagram(?:-v2)?\s*;?$""", RegexOption.IGNORE_CASE)
private val CLASS_HEADER_REGEX = Regex("""^classDiagram(?:-v2)?\s*;?$""", RegexOption.IGNORE_CASE)
private val ER_HEADER_REGEX = Regex("""^erDiagram\s*;?$""", RegexOption.IGNORE_CASE)
private val GANTT_HEADER_REGEX = Regex("""^gantt\s*;?$""", RegexOption.IGNORE_CASE)
private val PIE_HEADER_REGEX = Regex("""^pie(?:\s+showData)?(?:\s+title\s+(.+))?\s*;?$""", RegexOption.IGNORE_CASE)
private val GITGRAPH_HEADER_REGEX = Regex("""^gitGraph(?:\s+(?:LR|TB|BT))?\s*:?\s*;?$""", RegexOption.IGNORE_CASE)
private val MINDMAP_HEADER_REGEX = Regex("""^mindmap\s*;?$""", RegexOption.IGNORE_CASE)
private val TIMELINE_HEADER_REGEX = Regex("""^timeline\s*;?$""", RegexOption.IGNORE_CASE)
private val XYCHART_HEADER_REGEX = Regex("""^xychart(?:-beta)?(?:\s+(?:horizontal|vertical))?\s*;?$""", RegexOption.IGNORE_CASE)
private val JOURNEY_HEADER_REGEX = Regex("""^journey\s*;?$""", RegexOption.IGNORE_CASE)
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
    val ext = diagram.extended
    if (ext != null) {
        val (w, h) = computeExtendedDiagramSizeDp(ext)
        return MermaidFlowLayout(w, h, emptyMap(), emptyList())
    }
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
            is MermaidDiagram.Flowchart ->
                diagram.extended?.typeLabel ?: if (diagram.isStateDiagram) "状态图" else "流程图"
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
        DialogSystemBars(scheme.surface)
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
    val ext = diagram.extended
    if (ext != null) {
        drawMermaidExtendedDiagram(ext, layout, palette, textMeasurer, compact)
        return
    }
    val dpScale = density
    val labelStyle =
        if (compact) {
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

// ---------------------------------------------------------------------------
// Extended Mermaid Parsers (classDiagram, erDiagram, gantt, pie, gitGraph,
// mindmap, timeline, xychart-beta, journey)
// ---------------------------------------------------------------------------

private fun wrapExtendedDiagram(
    extended: MermaidExtendedDiagram,
    summaryNodes: List<MermaidFlowNode> = emptyList(),
    summaryEdges: List<MermaidFlowEdge> = emptyList(),
): MermaidParseResult.Parsed =
    MermaidParseResult.Parsed(
        MermaidDiagram.Flowchart(
            direction = MermaidDirection.TD,
            nodes = summaryNodes.ifEmpty { listOf(MermaidFlowNode("root", extended.typeLabel)) },
            edges = summaryEdges,
            extended = extended,
        ),
    )

private val CLASS_BLOCK_START_REGEX =
    Regex("""^class\s+([A-Za-z0-9_.-]+)(?:\s*\["([^"]+)"])?\s*\{\s*$""", RegexOption.IGNORE_CASE)
private val CLASS_DECL_REGEX =
    Regex("""^class\s+([A-Za-z0-9_.-]+)(?:\s*\["([^"]+)"])?\s*$""", RegexOption.IGNORE_CASE)
private val CLASS_REL_REGEX =
    Regex(
        """^([A-Za-z0-9_.-]+)(?:\s+"([^"]+)")?\s*""" +
            """(<\|--|--\|>|<\|\.\.|\.\.\|>|\*--|--\*|o--|--o|<--|-->|<\.\.|\.\.>|<\.\.\.|\.\.\.>|--|\.\.)\s*""" +
            """(?:"([^"]+)"\s+)?([A-Za-z0-9_.-]+)(?:\s*:\s*(.+))?$""",
    )
private val CLASS_MEMBER_INLINE_REGEX = Regex("""^([A-Za-z0-9_.-]+)\s*:\s*(.+)$""")
private val CLASS_STEREOTYPE_REGEX = Regex("""^<<([^>]+)>>$""")

private fun parseClassDiagram(bodyLines: List<String>): MermaidParseResult {
    class MutableClass(
        val name: String,
        var stereotype: String? = null,
        val fields: MutableList<String> = mutableListOf(),
        val methods: MutableList<String> = mutableListOf(),
    )

    val classes = LinkedHashMap<String, MutableClass>()
    val relations = mutableListOf<MermaidClassRelation>()
    var activeClass: MutableClass? = null

    fun ensureClass(name: String): MutableClass? {
        classes[name]?.let { return it }
        if (classes.size >= MERMAID_MAX_NODES) return null
        return MutableClass(name).also { classes[name] = it }
    }

    fun addMember(
        target: MutableClass,
        rawMember: String,
    ) {
        val m = rawMember.trim()
        if (m.isEmpty()) return
        val stereo = CLASS_STEREOTYPE_REGEX.matchEntire(m)
        if (stereo != null) {
            target.stereotype = stereo.groupValues[1].trim()
        } else if ('(' in m) {
            target.methods += m
        } else {
            target.fields += m
        }
    }

    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.lowercase().startsWith("direction ") || line.lowercase().startsWith("note ")) continue
        if (line == "}") {
            activeClass = null
            continue
        }
        if (activeClass != null) {
            addMember(activeClass, line)
            continue
        }
        val blockStart = CLASS_BLOCK_START_REGEX.matchEntire(line)
        if (blockStart != null) {
            activeClass = ensureClass(blockStart.groupValues[1].trim())
                ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
            continue
        }
        val decl = CLASS_DECL_REGEX.matchEntire(line)
        if (decl != null) {
            ensureClass(decl.groupValues[1].trim())
                ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
            continue
        }
        val rel = CLASS_REL_REGEX.matchEntire(line)
        if (rel != null) {
            if (relations.size >= MERMAID_MAX_EDGES) {
                return MermaidParseResult.Fallback(MermaidFallbackReason.EDGE_LIMIT_EXCEEDED)
            }
            val from = rel.groupValues[1].trim()
            val fromCard = rel.groupValues[2].trim().ifEmpty { null }
            val op = rel.groupValues[3].trim()
            val toCard = rel.groupValues[4].trim().ifEmpty { null }
            val to = rel.groupValues[5].trim()
            val label = rel.groupValues[6].trim().ifEmpty { null }
            ensureClass(from) ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
            ensureClass(to) ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
            relations += MermaidClassRelation(from, to, op, label, fromCard, toCard)
            continue
        }
        val inlineMember = CLASS_MEMBER_INLINE_REGEX.matchEntire(line)
        if (inlineMember != null) {
            val target =
                ensureClass(inlineMember.groupValues[1].trim())
                    ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
            addMember(target, inlineMember.groupValues[2])
            continue
        }
    }
    if (classes.isEmpty()) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    val defs = classes.values.map { MermaidClassDef(it.name, it.stereotype, it.fields.toList(), it.methods.toList()) }
    return wrapExtendedDiagram(MermaidExtendedDiagram.ClassDiagram(defs, relations))
}

private val ER_BLOCK_START_REGEX = Regex("""^([A-Za-z0-9_.-]+)\s*\{\s*$""")
private val ER_REL_REGEX =
    Regex("""^([A-Za-z0-9_.-]+)\s+([|o}{]{2})(--|\.\.)([|o}{]{2})\s+([A-Za-z0-9_.-]+)\s*:\s*(.*)$""")
private val ER_ATTR_REGEX =
    Regex(
        """^([A-Za-z0-9_<>\[\]().-]+)\s+([A-Za-z0-9_.-]+)""" +
            """(?:\s+(PK|FK|UK(?:,\s*(?:PK|FK|UK))*))?(?:\s+"([^"]*)")?$""",
        RegexOption.IGNORE_CASE,
    )

private fun parseErDiagram(bodyLines: List<String>): MermaidParseResult {
    val entities = LinkedHashMap<String, MutableList<MermaidErAttribute>>()
    val relations = mutableListOf<MermaidErRelation>()
    var activeEntity: String? = null

    fun ensureEntity(name: String): MutableList<MermaidErAttribute>? {
        entities[name]?.let { return it }
        if (entities.size >= MERMAID_MAX_NODES) return null
        return mutableListOf<MermaidErAttribute>().also { entities[name] = it }
    }

    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        if (line.isEmpty() || line.lowercase().startsWith("direction ")) continue
        if (line == "}") {
            activeEntity = null
            continue
        }
        if (activeEntity != null) {
            val attrMatch = ER_ATTR_REGEX.matchEntire(line)
            if (attrMatch != null) {
                entities[activeEntity]?.add(
                    MermaidErAttribute(
                        type = attrMatch.groupValues[1],
                        name = attrMatch.groupValues[2],
                        keyTag =
                            attrMatch.groupValues[3]
                                .trim()
                                .uppercase()
                                .ifEmpty { null },
                        comment = attrMatch.groupValues[4].trim().ifEmpty { null },
                    ),
                )
            } else {
                val parts = line.split(Regex("\\s+"))
                if (parts.size >= 2) {
                    entities[activeEntity]?.add(MermaidErAttribute(parts[0], parts[1]))
                }
            }
            continue
        }
        val block = ER_BLOCK_START_REGEX.matchEntire(line)
        if (block != null) {
            val name = block.groupValues[1].trim()
            ensureEntity(name) ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
            activeEntity = name
            continue
        }
        val rel = ER_REL_REGEX.matchEntire(line)
        if (rel != null) {
            if (relations.size >= MERMAID_MAX_EDGES) {
                return MermaidParseResult.Fallback(MermaidFallbackReason.EDGE_LIMIT_EXCEEDED)
            }
            val from = rel.groupValues[1].trim()
            val leftCard = rel.groupValues[2]
            val dashed = rel.groupValues[3] == ".."
            val rightCard = rel.groupValues[4]
            val to = rel.groupValues[5].trim()
            val label = unquoteLabel(rel.groupValues[6].trim())
            ensureEntity(from) ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
            ensureEntity(to) ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
            relations += MermaidErRelation(from, to, leftCard, rightCard, dashed, label)
            continue
        }
    }
    if (entities.isEmpty()) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    val entityList = entities.entries.map { (name, attrs) -> MermaidErEntity(name, attrs.toList()) }
    return wrapExtendedDiagram(MermaidExtendedDiagram.ErDiagram(entityList, relations))
}

private val GANTT_DURATION_REGEX = Regex("""^(\d+(?:\.\d+)?)\s*([hdwm])$""", RegexOption.IGNORE_CASE)
private val GANTT_ISO_DATE_REGEX = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")

private fun parseGanttDiagram(bodyLines: List<String>): MermaidParseResult {
    var title = ""
    var dateFormat = "YYYY-MM-DD"
    val sections = mutableListOf<Pair<String, MutableList<MermaidGanttTask>>>()
    var currentTasks = mutableListOf<MermaidGanttTask>()
    var currentSectionTitle = "计划"
    val taskEndById = LinkedHashMap<String, Float>()
    var baseEpochDay: Long? = null
    var rollingDay = 0f
    var totalTaskCount = 0

    fun parseEpochDay(token: String): Long? {
        val m = GANTT_ISO_DATE_REGEX.matchEntire(token.trim()) ?: return null
        return runCatching {
            java.time.LocalDate
                .of(
                    m.groupValues[1].toInt(),
                    m.groupValues[2].toInt(),
                    m.groupValues[3].toInt(),
                ).toEpochDay()
        }.getOrNull()
    }

    fun parseDurationDays(token: String): Float? {
        val m = GANTT_DURATION_REGEX.matchEntire(token.trim()) ?: return null
        val n = m.groupValues[1].toFloatOrNull() ?: return null
        return when (m.groupValues[2].lowercase()) {
            "h" -> (n / 24f).coerceAtLeast(0.25f)
            "w" -> n * 7f
            "m" -> n * 30f
            else -> n
        }
    }

    // Pre-scan all dated tokens so earlier dates listed later never clamp to 0f.
    var minEpochDay: Long? = null
    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        if (':' !in line) continue
        val metaTokens = line.substringAfter(':').split(',').map { it.trim() }
        for (tok in metaTokens) {
            val epoch = parseEpochDay(tok)
            if (epoch != null && (minEpochDay == null || epoch < minEpochDay!!)) {
                minEpochDay = epoch
            }
        }
    }
    baseEpochDay = minEpochDay

    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        val lower = line.lowercase()
        when {
            lower.startsWith("title ") -> title = line.substring(6).trim()
            lower.startsWith("dateformat ") -> dateFormat = line.substring(11).trim()
            lower.startsWith("axisformat ") ||
                lower.startsWith("excludes ") ||
                lower.startsWith("todaymarker ") ||
                lower.startsWith("tickinterval ") -> Unit
            lower.startsWith("section ") -> {
                if (currentTasks.isNotEmpty()) {
                    sections += currentSectionTitle to currentTasks
                    currentTasks = mutableListOf()
                }
                currentSectionTitle = line.substring(8).trim().ifEmpty { "阶段" }
            }
            ':' in line -> {
                if (totalTaskCount >= MERMAID_MAX_NODES) {
                    return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                }
                val label = line.substringBefore(':').trim()
                val metaTokens =
                    line
                        .substringAfter(':')
                        .split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                if (label.isEmpty() || metaTokens.isEmpty()) continue
                var status = MermaidGanttTaskStatus.NORMAL
                var taskId = "t_${totalTaskCount + 1}"
                var startDay: Float? = null
                var durationDays: Float? = null
                for (tok in metaTokens) {
                    val tl = tok.lowercase()
                    when {
                        tl == "milestone" -> status = MermaidGanttTaskStatus.MILESTONE
                        tl == "crit" && status != MermaidGanttTaskStatus.MILESTONE -> status = MermaidGanttTaskStatus.CRIT
                        tl == "active" && status == MermaidGanttTaskStatus.NORMAL -> status = MermaidGanttTaskStatus.ACTIVE
                        tl == "done" && status == MermaidGanttTaskStatus.NORMAL -> status = MermaidGanttTaskStatus.DONE
                        tl.startsWith("after ") -> {
                            val depId =
                                tok
                                    .substring(6)
                                    .trim()
                                    .split(Regex("\\s+"))
                                    .firstOrNull()
                                    .orEmpty()
                            startDay = taskEndById[depId] ?: rollingDay
                        }
                        parseEpochDay(tok) != null -> {
                            val epoch = parseEpochDay(tok)!!
                            val anchor = baseEpochDay ?: epoch
                            val dayOffset = (epoch - anchor).toFloat().coerceAtLeast(0f)
                            if (startDay == null) {
                                startDay = dayOffset
                            } else {
                                durationDays = (dayOffset - startDay).coerceAtLeast(1f)
                            }
                        }
                        parseDurationDays(tok) != null -> durationDays = parseDurationDays(tok)
                        else -> taskId = tok
                    }
                }
                val resolvedStart = startDay ?: rollingDay
                val resolvedDur =
                    if (status == MermaidGanttTaskStatus.MILESTONE) {
                        0.5f
                    } else {
                        (durationDays ?: 3f).coerceAtLeast(0.5f)
                    }
                rollingDay = resolvedStart + resolvedDur
                taskEndById[taskId] = rollingDay
                currentTasks += MermaidGanttTask(taskId, label, resolvedStart, resolvedDur, status)
                totalTaskCount++
            }
        }
    }
    if (currentTasks.isNotEmpty()) {
        sections += currentSectionTitle to currentTasks
    }
    if (totalTaskCount == 0) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    val maxEnd = sections.flatMap { it.second }.maxOf { it.startDay + it.durationDays }.coerceAtLeast(1f)
    return wrapExtendedDiagram(
        MermaidExtendedDiagram.Gantt(
            title = title,
            dateFormat = dateFormat,
            sections = sections.map { MermaidGanttSection(it.first, it.second) },
            totalDays = maxEnd,
        ),
    )
}

private val PIE_SLICE_REGEX = Regex("""^"([^"]+)"\s*:\s*([+-]?\d+(?:\.\d+)?)$""")

private fun parsePieDiagram(
    header: String,
    bodyLines: List<String>,
): MermaidParseResult {
    val showData = header.contains("showData", ignoreCase = true)
    var title =
        PIE_HEADER_REGEX
            .matchEntire(header)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            .orEmpty()
    val rawSlices = mutableListOf<Pair<String, Float>>()
    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        if (line.lowercase().startsWith("title ")) {
            title = line.substring(6).trim()
            continue
        }
        val m = PIE_SLICE_REGEX.matchEntire(line) ?: continue
        val v = m.groupValues[2].toFloatOrNull() ?: continue
        if (!v.isFinite() || v <= 0f) continue
        if (rawSlices.size >= MERMAID_MAX_NODES) {
            return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
        }
        rawSlices += m.groupValues[1].trim() to v
    }
    if (rawSlices.isEmpty()) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    val total = rawSlices.sumOf { it.second.toDouble() }.toFloat().coerceAtLeast(0.0001f)
    val slices = rawSlices.map { (label, value) -> MermaidPieSlice(label, value, value / total) }
    return wrapExtendedDiagram(MermaidExtendedDiagram.Pie(title, showData, slices, total))
}

private val GIT_KV_ID_REGEX = Regex("""id\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
private val GIT_KV_TAG_REGEX = Regex("""tag\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
private val GIT_KV_TYPE_REGEX = Regex("""type\s*:\s*(NORMAL|REVERSE|HIGHLIGHT)""", RegexOption.IGNORE_CASE)

private fun parseGitGraphDiagram(bodyLines: List<String>): MermaidParseResult {
    val branches = mutableListOf("main")
    val branchHeads = LinkedHashMap<String, Int?>().apply { put("main", null) }
    val commits = mutableListOf<MermaidGitCommit>()
    var currentBranch = "main"
    var autoCommitSeq = 1

    fun branchIndex(name: String): Int? {
        val idx = branches.indexOf(name)
        if (idx >= 0) return idx
        if (branches.size >= MERMAID_MAX_NODES) return null
        branches += name
        branchHeads.putIfAbsent(name, branchHeads[currentBranch])
        return branches.lastIndex
    }

    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        val lower = line.lowercase()
        when {
            lower.startsWith("branch ") -> {
                val name =
                    line
                        .substring(7)
                        .trim()
                        .split(Regex("\\s+"))
                        .firstOrNull()
                        ?.trim('"')
                        .orEmpty()
                if (name.isNotEmpty() && name !in branchHeads) {
                    if (branches.size >= MERMAID_MAX_NODES) {
                        return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                    }
                    branches += name
                    branchHeads[name] = branchHeads[currentBranch]
                    currentBranch = name
                }
            }
            lower.startsWith("checkout ") || lower.startsWith("switch ") -> {
                val name =
                    line
                        .substringAfter(' ')
                        .trim()
                        .split(Regex("\\s+"))
                        .firstOrNull()
                        ?.trim('"')
                        .orEmpty()
                if (name.isNotEmpty()) {
                    branchIndex(name) ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                    currentBranch = name
                }
            }
            lower.startsWith("commit") -> {
                if (commits.size >= MERMAID_MAX_NODES) {
                    return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                }
                val id = GIT_KV_ID_REGEX.find(line)?.groupValues?.get(1) ?: "c${autoCommitSeq++}"
                val tag = GIT_KV_TAG_REGEX.find(line)?.groupValues?.get(1)
                val type =
                    when (
                        GIT_KV_TYPE_REGEX
                            .find(line)
                            ?.groupValues
                            ?.get(1)
                            ?.uppercase()
                    ) {
                        "REVERSE" -> MermaidGitCommitType.REVERSE
                        "HIGHLIGHT" -> MermaidGitCommitType.HIGHLIGHT
                        else -> MermaidGitCommitType.NORMAL
                    }
                val parent = branchHeads[currentBranch]
                val bIdx =
                    branchIndex(currentBranch)
                        ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                val commit = MermaidGitCommit(id, currentBranch, bIdx, parent, null, tag, type)
                commits += commit
                branchHeads[currentBranch] = commits.lastIndex
            }
            lower.startsWith("merge ") -> {
                if (commits.size >= MERMAID_MAX_NODES) {
                    return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                }
                val sourceBranch =
                    line
                        .substring(6)
                        .trim()
                        .split(Regex("\\s+"))
                        .firstOrNull()
                        ?.trim('"')
                        .orEmpty()
                val id = GIT_KV_ID_REGEX.find(line)?.groupValues?.get(1) ?: "merge-$sourceBranch"
                val tag = GIT_KV_TAG_REGEX.find(line)?.groupValues?.get(1)
                val parent = branchHeads[currentBranch]
                val mergeParent = branchHeads[sourceBranch]
                val bIdx =
                    branchIndex(currentBranch)
                        ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                val commit =
                    MermaidGitCommit(
                        id = id,
                        branch = currentBranch,
                        branchIndex = bIdx,
                        parentIndex = parent,
                        mergeParentIndex = mergeParent,
                        tag = tag,
                    )
                commits += commit
                branchHeads[currentBranch] = commits.lastIndex
            }
            lower.startsWith("cherry-pick ") -> {
                if (commits.size >= MERMAID_MAX_NODES) {
                    return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                }
                val srcId = GIT_KV_ID_REGEX.find(line)?.groupValues?.get(1) ?: "cp${autoCommitSeq++}"
                val parent = branchHeads[currentBranch]
                val bIdx =
                    branchIndex(currentBranch)
                        ?: return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                val commit =
                    MermaidGitCommit(
                        id = "cp:$srcId",
                        branch = currentBranch,
                        branchIndex = bIdx,
                        parentIndex = parent,
                        type = MermaidGitCommitType.HIGHLIGHT,
                    )
                commits += commit
                branchHeads[currentBranch] = commits.lastIndex
            }
        }
    }
    if (commits.isEmpty()) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    return wrapExtendedDiagram(MermaidExtendedDiagram.GitGraph(commits, branches))
}

private fun stripMindmapShape(raw: String): String {
    var text = raw.trim()
    val shapes = listOf("(((" to ")))", "((" to "))", "([" to "])", "{{" to "}}", "[" to "]", "(" to ")", ")" to "(")
    for ((open, close) in shapes) {
        if (text.startsWith(open) && text.endsWith(close) && text.length > open.length + close.length) {
            text = text.substring(open.length, text.length - close.length).trim()
            break
        }
    }
    // Also handle `id(Label)` or `root((Root))`
    val prefixMatch = Regex("""^[A-Za-z0-9_.-]+\s*(?:\(\((.+)\)\)|\((.+)\)|\[(.+)]|\{\{(.+)}})$""").matchEntire(text)
    if (prefixMatch != null) {
        text = prefixMatch.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: text
    }
    return cleanFlowLabel(text)
}

private fun parseMindmapDiagram(raw: String): MermaidParseResult {
    val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    var headerIdx = -1
    var scanIdx = 0
    while (scanIdx < lines.size && lines[scanIdx].isBlank()) scanIdx++
    if (scanIdx < lines.size && lines[scanIdx].trim() == "---") {
        val closing = (scanIdx + 1 until lines.size).firstOrNull { lines[it].trim() == "---" }
        if (closing != null) scanIdx = closing + 1
    }
    for (i in scanIdx until lines.size) {
        val cleaned = stripMermaidComment(lines[i]).trim()
        if (cleaned.isEmpty()) continue
        if (MINDMAP_HEADER_REGEX.matches(cleaned)) {
            headerIdx = i
            break
        }
    }
    if (headerIdx < 0) return MermaidParseResult.Fallback(MermaidFallbackReason.SYNTAX_ERROR)

    class MutableMindNode(
        val label: String,
        val indent: Int,
        val depth: Int,
        val children: MutableList<MutableMindNode> = mutableListOf(),
    ) {
        fun freeze(): MermaidMindmapNode = MermaidMindmapNode(label, depth, children.map { it.freeze() })
    }

    val stack = ArrayDeque<MutableMindNode>()
    var root: MutableMindNode? = null
    var nodeCount = 0

    for (i in (headerIdx + 1) until lines.size) {
        val noComment = stripMermaidComment(lines[i])
        val trimmed = noComment.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("::icon(") || trimmed.startsWith(":::")) continue
        val indent = noComment.takeWhile { it == ' ' || it == '\t' }.sumOf { if (it == '\t') 4 else 1 }
        val label = stripMindmapShape(trimmed)
        if (label.isEmpty()) continue
        if (nodeCount >= MERMAID_MAX_NODES) {
            return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
        }
        nodeCount++
        if (root == null) {
            val r = MutableMindNode(label, indent, 0)
            root = r
            stack.addLast(r)
        } else {
            while (stack.size > 1 && stack.last().indent >= indent) {
                stack.removeLast()
            }
            val parent = stack.last()
            val child = MutableMindNode(label, indent, parent.depth + 1)
            parent.children += child
            stack.addLast(child)
        }
    }
    val finalRoot = root?.freeze() ?: return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    return wrapExtendedDiagram(MermaidExtendedDiagram.Mindmap(finalRoot))
}

private fun parseTimelineDiagram(bodyLines: List<String>): MermaidParseResult {
    var title = ""
    val sections = mutableListOf<Pair<String, MutableList<MermaidTimelineEntry>>>()
    var currentSectionTitle = ""
    var currentEntries = mutableListOf<MermaidTimelineEntry>()
    var eventCount = 0

    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        val lower = line.lowercase()
        when {
            lower.startsWith("title ") -> title = line.substring(6).trim()
            lower.startsWith("section ") -> {
                if (currentEntries.isNotEmpty()) {
                    sections += currentSectionTitle to currentEntries
                    currentEntries = mutableListOf()
                }
                currentSectionTitle = line.substring(8).trim()
            }
            line.startsWith(":") -> {
                val extra =
                    line
                        .drop(1)
                        .split(':')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                if (currentEntries.isNotEmpty() && extra.isNotEmpty()) {
                    if (eventCount + extra.size > MERMAID_MAX_NODES) {
                        return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                    }
                    val last = currentEntries.removeAt(currentEntries.lastIndex)
                    currentEntries += last.copy(events = last.events + extra)
                    eventCount += extra.size
                }
            }
            ':' in line -> {
                val parts = line.split(':').map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.isNotEmpty()) {
                    val period = parts.first()
                    val events = parts.drop(1)
                    val delta = max(1, events.size)
                    if (eventCount + delta > MERMAID_MAX_NODES) {
                        return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                    }
                    currentEntries += MermaidTimelineEntry(period, events)
                    eventCount += delta
                }
            }
            line.isNotEmpty() -> {
                if (eventCount >= MERMAID_MAX_NODES) {
                    return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                }
                currentEntries += MermaidTimelineEntry(line, emptyList())
                eventCount++
            }
        }
    }
    if (currentEntries.isNotEmpty()) {
        sections += currentSectionTitle to currentEntries
    }
    if (sections.isEmpty()) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    return wrapExtendedDiagram(
        MermaidExtendedDiagram.Timeline(
            title = title,
            sections = sections.map { MermaidTimelineSection(it.first, it.second) },
        ),
    )
}

private val XY_BRACKET_LIST_REGEX = Regex("""\[([^\]]+)]""")
private val XY_RANGE_REGEX = Regex("""([+-]?\d+(?:\.\d+)?)\s*-->\s*([+-]?\d+(?:\.\d+)?)""")
private val XY_QUOTED_LABEL_REGEX = Regex(""""([^"]+)"""")

private fun parseXyChartDiagram(bodyLines: List<String>): MermaidParseResult {
    var title = ""
    var xLabel = ""
    var xCategories = emptyList<String>()
    var yLabel = ""
    var explicitYMin: Float? = null
    var explicitYMax: Float? = null
    val series = mutableListOf<MermaidXySeries>()
    var totalPoints = 0

    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        val lower = line.lowercase()
        when {
            lower.startsWith("title ") -> title = unquoteLabel(line.substring(6).trim())
            lower.startsWith("x-axis ") -> {
                val rest = line.substring(7).trim()
                val listMatch = XY_BRACKET_LIST_REGEX.find(rest)
                val beforeList = if (listMatch != null) rest.substring(0, listMatch.range.first).trim() else rest
                XY_QUOTED_LABEL_REGEX.find(beforeList)?.let { xLabel = it.groupValues[1] }
                if (listMatch != null) {
                    xCategories =
                        listMatch.groupValues[1]
                            .split(',')
                            .map { unquoteLabel(it.trim()) }
                            .filter { it.isNotEmpty() }
                    if (xCategories.size > MERMAID_MAX_NODES) {
                        return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                    }
                } else {
                    val rangeMatch = XY_RANGE_REGEX.find(rest)
                    if (rangeMatch != null) {
                        val lo = rangeMatch.groupValues[1].toFloatOrNull()?.roundToInt() ?: 0
                        val hi = rangeMatch.groupValues[2].toFloatOrNull()?.roundToInt() ?: lo
                        val count = (hi - lo + 1).coerceIn(1, 24)
                        xCategories = List(count) { (lo + it).toString() }
                    }
                }
            }
            lower.startsWith("y-axis ") -> {
                val rest = line.substring(7).trim()
                XY_QUOTED_LABEL_REGEX.find(rest)?.let { yLabel = it.groupValues[1] }
                XY_RANGE_REGEX.find(rest)?.let { rm ->
                    explicitYMin = rm.groupValues[1].toFloatOrNull()
                    explicitYMax = rm.groupValues[2].toFloatOrNull()
                }
            }
            lower.startsWith("bar ") || lower.startsWith("line ") -> {
                val kind = if (lower.startsWith("bar ")) MermaidXySeriesKind.BAR else MermaidXySeriesKind.LINE
                val rest = line.substringAfter(' ').trim()
                val label =
                    XY_QUOTED_LABEL_REGEX
                        .find(rest.substringBefore('['))
                        ?.groupValues
                        ?.get(1)
                        .orEmpty()
                val listMatch = XY_BRACKET_LIST_REGEX.find(rest) ?: continue
                val values =
                    listMatch.groupValues[1]
                        .split(',')
                        .mapNotNull { it.trim().toFloatOrNull()?.takeIf(Float::isFinite) }
                if (values.isNotEmpty()) {
                    totalPoints += values.size
                    if (totalPoints > MERMAID_MAX_NODES) {
                        return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                    }
                    series += MermaidXySeries(kind, values, label)
                }
            }
        }
    }
    if (series.isEmpty()) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    val maxPts = series.maxOf { it.values.size }
    if (xCategories.isEmpty()) {
        xCategories = List(maxPts) { (it + 1).toString() }
    }
    val allVals = series.flatMap { it.values }
    val rawMin = explicitYMin ?: min(0f, allVals.min())
    val rawMax = explicitYMax ?: allVals.max()
    val safeMax = if (rawMax <= rawMin) rawMin + 10f else rawMax
    return wrapExtendedDiagram(
        MermaidExtendedDiagram.XyChart(
            title = title,
            xLabel = xLabel,
            xCategories = xCategories,
            yLabel = yLabel,
            yMin = rawMin,
            yMax = safeMax,
            series = series,
        ),
    )
}

private fun parseJourneyDiagram(bodyLines: List<String>): MermaidParseResult {
    var title = ""
    val sections = mutableListOf<Pair<String, MutableList<MermaidJourneyTask>>>()
    var currentTitle = "旅程"
    var currentTasks = mutableListOf<MermaidJourneyTask>()
    var taskCount = 0

    for (rawLine in bodyLines) {
        val line = rawLine.trim()
        val lower = line.lowercase()
        when {
            lower.startsWith("title ") -> title = line.substring(6).trim()
            lower.startsWith("section ") -> {
                if (currentTasks.isNotEmpty()) {
                    sections += currentTitle to currentTasks
                    currentTasks = mutableListOf()
                }
                currentTitle = line.substring(8).trim().ifEmpty { "阶段" }
            }
            ':' in line -> {
                if (taskCount >= MERMAID_MAX_NODES) {
                    return MermaidParseResult.Fallback(MermaidFallbackReason.NODE_LIMIT_EXCEEDED)
                }
                val parts = line.split(':')
                if (parts.size < 2) continue
                val label = parts[0].trim()
                val score = parts[1].trim().toIntOrNull()?.coerceIn(1, 5) ?: continue
                val actors =
                    parts
                        .getOrNull(2)
                        ?.split(',')
                        ?.map { it.trim() }
                        ?.filter { it.isNotEmpty() }
                        .orEmpty()
                if (label.isNotEmpty()) {
                    currentTasks += MermaidJourneyTask(label, score, actors)
                    taskCount++
                }
            }
        }
    }
    if (currentTasks.isNotEmpty()) {
        sections += currentTitle to currentTasks
    }
    if (taskCount == 0) return MermaidParseResult.Fallback(MermaidFallbackReason.EMPTY)
    return wrapExtendedDiagram(
        MermaidExtendedDiagram.Journey(
            title = title,
            sections = sections.map { MermaidJourneySection(it.first, it.second) },
        ),
    )
}

// ---------------------------------------------------------------------------
// Extended Mermaid Deterministic Sizes & Native Compose Canvas Renderers
// ---------------------------------------------------------------------------

private val extendedSeriesColors =
    listOf(
        Color(0xFF2F80ED),
        Color(0xFF27AE60),
        Color(0xFFF2994A),
        Color(0xFF9B51E0),
        Color(0xFFEB5757),
        Color(0xFF00ACC1),
        Color(0xFFD81B60),
        Color(0xFF8D6E63),
    )

internal fun computeExtendedDiagramSizeDp(diagram: MermaidExtendedDiagram): Pair<Float, Float> =
    when (diagram) {
        is MermaidExtendedDiagram.ClassDiagram -> {
            val cols = min(3, diagram.classes.size.coerceAtLeast(1))
            val rows = (diagram.classes.size + cols - 1) / cols
            val maxRowH =
                diagram.classes
                    .maxOfOrNull { c ->
                        42f + (c.fields.size + c.methods.size) * 16f + 16f
                    }?.coerceIn(76f, 220f) ?: 96f
            (cols * 204f + 40f).coerceAtLeast(260f) to (rows * (maxRowH + 34f) + 40f).coerceAtLeast(160f)
        }
        is MermaidExtendedDiagram.ErDiagram -> {
            val cols = min(3, diagram.entities.size.coerceAtLeast(1))
            val rows = (diagram.entities.size + cols - 1) / cols
            val maxRowH =
                diagram.entities.maxOfOrNull { e -> 40f + e.attributes.size * 17f + 12f }?.coerceIn(70f, 230f) ?: 92f
            (cols * 212f + 40f).coerceAtLeast(260f) to (rows * (maxRowH + 36f) + 40f).coerceAtLeast(160f)
        }
        is MermaidExtendedDiagram.Gantt -> {
            val totalRows = diagram.sections.sumOf { 1 + it.tasks.size }
            460f to (52f + totalRows * 28f + 24f).coerceAtLeast(160f)
        }
        is MermaidExtendedDiagram.Pie -> {
            val legendH = diagram.slices.size * 22f + 36f
            400f to max(220f, legendH + 44f)
        }
        is MermaidExtendedDiagram.GitGraph -> {
            val w = (96f + diagram.commits.size * 68f + 40f).coerceAtLeast(280f)
            val h = (44f + diagram.branches.size * 44f + 36f).coerceAtLeast(140f)
            w to h
        }
        is MermaidExtendedDiagram.Mindmap -> {
            val leaves = countMindmapLeaves(diagram.root)
            val depth = maxMindmapDepth(diagram.root)
            ((depth + 1) * 144f + 48f).coerceAtLeast(280f) to (leaves * 42f + 48f).coerceAtLeast(160f)
        }
        is MermaidExtendedDiagram.Timeline -> {
            val totalEntries = diagram.sections.sumOf { it.entries.size }.coerceAtLeast(1)
            val maxEvents = diagram.sections.flatMap { it.entries }.maxOfOrNull { it.events.size } ?: 1
            (totalEntries * 136f + 48f).coerceAtLeast(280f) to (110f + maxEvents * 34f).coerceAtLeast(170f)
        }
        is MermaidExtendedDiagram.XyChart -> {
            val w = (100f + diagram.xCategories.size * 52f + 40f).coerceIn(320f, 920f)
            w to 260f
        }
        is MermaidExtendedDiagram.Journey -> {
            val tasks = diagram.sections.sumOf { it.tasks.size }.coerceAtLeast(1)
            (tasks * 108f + 64f).coerceAtLeast(300f) to 240f
        }
    }

private fun countMindmapLeaves(node: MermaidMindmapNode): Int =
    if (node.children.isEmpty()) 1 else node.children.sumOf(::countMindmapLeaves)

private fun maxMindmapDepth(node: MermaidMindmapNode): Int =
    if (node.children.isEmpty()) node.depth else node.children.maxOf(::maxMindmapDepth)

private fun DrawScope.drawMermaidExtendedDiagram(
    diagram: MermaidExtendedDiagram,
    layout: MermaidFlowLayout,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
    compact: Boolean,
) {
    val canvasW = layout.widthDp.dp.toPx()
    val canvasH = layout.heightDp.dp.toPx()
    when (diagram) {
        is MermaidExtendedDiagram.ClassDiagram -> drawClassDiagram(diagram, palette, textMeasurer, compact)
        is MermaidExtendedDiagram.ErDiagram -> drawErDiagram(diagram, palette, textMeasurer, compact)
        is MermaidExtendedDiagram.Gantt -> drawGanttDiagram(diagram, canvasW, canvasH, palette, textMeasurer)
        is MermaidExtendedDiagram.Pie -> drawPieDiagram(diagram, canvasW, canvasH, palette, textMeasurer)
        is MermaidExtendedDiagram.GitGraph -> drawGitGraphDiagram(diagram, canvasW, palette, textMeasurer)
        is MermaidExtendedDiagram.Mindmap -> drawMindmapDiagram(diagram, palette, textMeasurer)
        is MermaidExtendedDiagram.Timeline -> drawTimelineDiagram(diagram, canvasW, palette, textMeasurer)
        is MermaidExtendedDiagram.XyChart -> drawXyChartDiagram(diagram, canvasW, canvasH, palette, textMeasurer)
        is MermaidExtendedDiagram.Journey -> drawJourneyDiagram(diagram, palette, textMeasurer)
    }
}

private fun DrawScope.drawClassDiagram(
    diagram: MermaidExtendedDiagram.ClassDiagram,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
    compact: Boolean,
) {
    val cols = min(3, diagram.classes.size.coerceAtLeast(1))
    val boxW = 176.dp.toPx()
    val gapX = 28.dp.toPx()
    val gapY = 30.dp.toPx()
    val pad = 18.dp.toPx()
    val titleStyle = TextStyle(fontSize = if (compact) 13.sp else 11.sp, fontWeight = FontWeight.Bold, color = palette.nodeText)
    val memberStyle = TextStyle(fontSize = 10.sp, color = palette.nodeText)
    val rects = LinkedHashMap<String, Rect>()

    val rowHeights =
        diagram.classes.chunked(cols).map { row ->
            row.maxOf { c -> (38f + (c.fields.size + c.methods.size) * 15f + 14f).coerceIn(68f, 210f) }.dp.toPx()
        }
    var curY = pad
    diagram.classes.chunked(cols).forEachIndexed { rIdx, row ->
        val rowH = rowHeights[rIdx]
        row.forEachIndexed { cIdx, cls ->
            val left = pad + cIdx * (boxW + gapX)
            val rect = Rect(left, curY, left + boxW, curY + rowH)
            rects[cls.name] = rect
        }
        curY += rowH + gapY
    }

    // Relations first (behind boxes)
    for (rel in diagram.relations) {
        val from = rects[rel.from] ?: continue
        val to = rects[rel.to] ?: continue
        val dashed = rel.relationOp.contains("..")
        val effect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(8f, 6f)) else null
        drawLine(palette.edgeStroke, from.center, to.center, strokeWidth = 1.5.dp.toPx(), pathEffect = effect)
        if (!rel.label.isNullOrBlank()) {
            val mid = Offset((from.center.x + to.center.x) / 2f, (from.center.y + to.center.y) / 2f)
            val m = textMeasurer.measure(rel.label, memberStyle.copy(color = palette.edgeLabelText), maxLines = 1)
            drawRoundRect(
                palette.edgeLabelBg,
                Offset(mid.x - m.size.width / 2f - 4f, mid.y - m.size.height / 2f - 2f),
                Size(m.size.width + 8f, m.size.height + 4f),
                CornerRadius(4f),
            )
            drawText(m, topLeft = Offset(mid.x - m.size.width / 2f, mid.y - m.size.height / 2f))
        }
    }

    // Class boxes
    for (cls in diagram.classes) {
        val r = rects[cls.name] ?: continue
        drawRoundRect(palette.nodeFill, r.topLeft, r.size, CornerRadius(10.dp.toPx()))
        drawRoundRect(palette.nodeStroke, r.topLeft, r.size, CornerRadius(10.dp.toPx()), style = Stroke(1.4.dp.toPx()))
        val headerText = if (cls.stereotype != null) "«${cls.stereotype}» ${cls.name}" else cls.name
        val header =
            textMeasurer.measure(
                headerText,
                titleStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = (r.width - 14.dp.toPx()).roundToInt().coerceAtLeast(24)),
            )
        drawText(header, topLeft = Offset(r.left + 8.dp.toPx(), r.top + 7.dp.toPx()))
        var y = r.top + header.size.height + 12.dp.toPx()
        drawLine(palette.lifelineStroke, Offset(r.left, y), Offset(r.right, y), strokeWidth = 1.dp.toPx())
        y += 5.dp.toPx()
        for (field in cls.fields) {
            if (y + 13.dp.toPx() > r.bottom) break
            val fm =
                textMeasurer.measure(
                    field,
                    memberStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    constraints = Constraints(maxWidth = (r.width - 14.dp.toPx()).roundToInt().coerceAtLeast(24)),
                )
            drawText(fm, topLeft = Offset(r.left + 8.dp.toPx(), y))
            y += fm.size.height + 3.dp.toPx()
        }
        if (cls.fields.isNotEmpty() && cls.methods.isNotEmpty() && y + 4.dp.toPx() < r.bottom) {
            drawLine(palette.lifelineStroke, Offset(r.left, y), Offset(r.right, y), strokeWidth = 0.8.dp.toPx())
            y += 4.dp.toPx()
        }
        for (method in cls.methods) {
            if (y + 13.dp.toPx() > r.bottom) break
            val mm =
                textMeasurer.measure(
                    method,
                    memberStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    constraints = Constraints(maxWidth = (r.width - 14.dp.toPx()).roundToInt().coerceAtLeast(24)),
                )
            drawText(mm, topLeft = Offset(r.left + 8.dp.toPx(), y))
            y += mm.size.height + 3.dp.toPx()
        }
    }
}

private fun DrawScope.drawErDiagram(
    diagram: MermaidExtendedDiagram.ErDiagram,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
    compact: Boolean,
) {
    val cols = min(3, diagram.entities.size.coerceAtLeast(1))
    val boxW = 184.dp.toPx()
    val gapX = 28.dp.toPx()
    val gapY = 32.dp.toPx()
    val pad = 18.dp.toPx()
    val headerStyle = TextStyle(fontSize = if (compact) 13.sp else 11.sp, fontWeight = FontWeight.Bold, color = palette.decisionText)
    val attrStyle = TextStyle(fontSize = 10.sp, color = palette.nodeText)
    val rects = LinkedHashMap<String, Rect>()

    val rowHeights =
        diagram.entities.chunked(cols).map { row ->
            row.maxOf { e -> (36f + e.attributes.size * 16f + 12f).coerceIn(64f, 220f) }.dp.toPx()
        }
    var curY = pad
    diagram.entities.chunked(cols).forEachIndexed { rIdx, row ->
        val rowH = rowHeights[rIdx]
        row.forEachIndexed { cIdx, ent ->
            val left = pad + cIdx * (boxW + gapX)
            rects[ent.name] = Rect(left, curY, left + boxW, curY + rowH)
        }
        curY += rowH + gapY
    }

    for (rel in diagram.relations) {
        val from = rects[rel.from] ?: continue
        val to = rects[rel.to] ?: continue
        val dash = if (rel.dashed) PathEffect.dashPathEffect(floatArrayOf(8f, 6f)) else null
        drawLine(palette.edgeStroke, from.center, to.center, strokeWidth = 1.5.dp.toPx(), pathEffect = dash)
        val badge = "${rel.leftCardinality} ${rel.label} ${rel.rightCardinality}".trim()
        val m = textMeasurer.measure(badge, attrStyle.copy(color = palette.edgeLabelText), maxLines = 1)
        val mid = Offset((from.center.x + to.center.x) / 2f, (from.center.y + to.center.y) / 2f)
        drawRoundRect(
            palette.edgeLabelBg,
            Offset(mid.x - m.size.width / 2f - 4f, mid.y - m.size.height / 2f - 2f),
            Size(m.size.width + 8f, m.size.height + 4f),
            CornerRadius(4f),
        )
        drawText(m, topLeft = Offset(mid.x - m.size.width / 2f, mid.y - m.size.height / 2f))
    }

    for (ent in diagram.entities) {
        val r = rects[ent.name] ?: continue
        val headerH = 26.dp.toPx()
        drawRoundRect(palette.nodeFill, r.topLeft, r.size, CornerRadius(10.dp.toPx()))
        drawRoundRect(palette.decisionFill, r.topLeft, Size(r.width, headerH), CornerRadius(10.dp.toPx()))
        drawRoundRect(palette.nodeStroke, r.topLeft, r.size, CornerRadius(10.dp.toPx()), style = Stroke(1.3.dp.toPx()))
        val hm =
            textMeasurer.measure(
                ent.name,
                headerStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = (r.width - 14.dp.toPx()).roundToInt().coerceAtLeast(24)),
            )
        drawText(hm, topLeft = Offset(r.left + 8.dp.toPx(), r.top + (headerH - hm.size.height) / 2f))
        var y = r.top + headerH + 6.dp.toPx()
        for (attr in ent.attributes) {
            if (y + 13.dp.toPx() > r.bottom) break
            val line = listOfNotNull(attr.keyTag?.let { "[$it]" }, attr.name, attr.type).joinToString(" ")
            val am =
                textMeasurer.measure(
                    line,
                    attrStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    constraints = Constraints(maxWidth = (r.width - 14.dp.toPx()).roundToInt().coerceAtLeast(24)),
                )
            drawText(am, topLeft = Offset(r.left + 8.dp.toPx(), y))
            y += am.size.height + 3.dp.toPx()
        }
    }
}

private fun DrawScope.drawGanttDiagram(
    diagram: MermaidExtendedDiagram.Gantt,
    canvasW: Float,
    canvasH: Float,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
) {
    val pad = 16.dp.toPx()
    val labelColW = 136.dp.toPx()
    val chartLeft = pad + labelColW
    val chartW = (canvasW - chartLeft - pad).coerceAtLeast(100f)
    val titleStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.nodeText)
    val secStyle = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = palette.subgraphTitle)
    val taskStyle = TextStyle(fontSize = 10.sp, color = palette.nodeText)

    var y = pad
    if (diagram.title.isNotBlank()) {
        val tm = textMeasurer.measure(diagram.title, titleStyle, maxLines = 1)
        drawText(tm, topLeft = Offset(pad, y))
        y += tm.size.height + 10.dp.toPx()
    }
    // Vertical day grid lines
    val gridTop = y
    val steps = 4
    for (s in 0..steps) {
        val gx = chartLeft + chartW * (s.toFloat() / steps)
        drawLine(palette.lifelineStroke, Offset(gx, gridTop), Offset(gx, canvasH - pad), strokeWidth = 1.dp.toPx())
    }
    for (section in diagram.sections) {
        val sm = textMeasurer.measure(section.title, secStyle, maxLines = 1)
        drawText(sm, topLeft = Offset(pad, y + 3.dp.toPx()))
        y += 24.dp.toPx()
        for (task in section.tasks) {
            val lm =
                textMeasurer.measure(
                    task.label,
                    taskStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    constraints = Constraints(maxWidth = (labelColW - 10.dp.toPx()).roundToInt().coerceAtLeast(24)),
                )
            drawText(lm, topLeft = Offset(pad + 6.dp.toPx(), y + 4.dp.toPx()))
            val bx = chartLeft + (task.startDay / diagram.totalDays) * chartW
            val bw = ((task.durationDays / diagram.totalDays) * chartW).coerceAtLeast(8.dp.toPx())
            val barColor =
                when (task.status) {
                    MermaidGanttTaskStatus.CRIT -> Color(0xFFEB5757)
                    MermaidGanttTaskStatus.DONE -> Color(0xFF27AE60)
                    MermaidGanttTaskStatus.ACTIVE -> Color(0xFF2F80ED)
                    MermaidGanttTaskStatus.MILESTONE -> palette.accentDot
                    MermaidGanttTaskStatus.NORMAL -> palette.decisionStroke
                }
            if (task.status == MermaidGanttTaskStatus.MILESTONE) {
                val r = 7.dp.toPx()
                val cy = y + 10.dp.toPx()
                val path =
                    Path().apply {
                        moveTo(bx, cy - r)
                        lineTo(bx + r, cy)
                        lineTo(bx, cy + r)
                        lineTo(bx - r, cy)
                        close()
                    }
                drawPath(path, barColor)
            } else {
                drawRoundRect(barColor, Offset(bx, y + 3.dp.toPx()), Size(bw, 16.dp.toPx()), CornerRadius(4.dp.toPx()))
            }
            y += 26.dp.toPx()
        }
    }
}

private fun DrawScope.drawPieDiagram(
    diagram: MermaidExtendedDiagram.Pie,
    canvasW: Float,
    canvasH: Float,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
) {
    val pad = 16.dp.toPx()
    val titleStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.nodeText)
    val legendStyle = TextStyle(fontSize = 10.sp, color = palette.nodeText)
    var topY = pad
    if (diagram.title.isNotBlank()) {
        val tm = textMeasurer.measure(diagram.title, titleStyle, maxLines = 1)
        drawText(tm, topLeft = Offset(pad, topY))
        topY += tm.size.height + 10.dp.toPx()
    }
    val diameter = min(156.dp.toPx(), (canvasH - topY - pad).coerceAtLeast(80f))
    val pieTopLeft = Offset(pad + 8.dp.toPx(), topY + ((canvasH - topY - pad - diameter) / 2f).coerceAtLeast(0f))
    val pieSize = Size(diameter, diameter)
    var startAngle = -90f
    diagram.slices.forEachIndexed { idx, slice ->
        val sweep = slice.fraction * 360f
        val color = extendedSeriesColors[idx % extendedSeriesColors.size]
        drawArc(color, startAngle, sweep, useCenter = true, topLeft = pieTopLeft, size = pieSize)
        drawArc(palette.canvasBg, startAngle, sweep, useCenter = true, topLeft = pieTopLeft, size = pieSize, style = Stroke(1.5.dp.toPx()))
        startAngle += sweep
    }
    val legendX = pieTopLeft.x + diameter + 20.dp.toPx()
    var ly = topY + 6.dp.toPx()
    diagram.slices.forEachIndexed { idx, slice ->
        val color = extendedSeriesColors[idx % extendedSeriesColors.size]
        drawRoundRect(color, Offset(legendX, ly + 2.dp.toPx()), Size(10.dp.toPx(), 10.dp.toPx()), CornerRadius(3.dp.toPx()))
        val pct = "${(slice.fraction * 100f).roundToInt()}%"
        val text = if (diagram.showData) "${slice.label} ($pct · ${slice.value})" else "${slice.label} ($pct)"
        val lm =
            textMeasurer.measure(
                text,
                legendStyle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = (canvasW - legendX - 24.dp.toPx()).roundToInt().coerceAtLeast(40)),
            )
        drawText(lm, topLeft = Offset(legendX + 16.dp.toPx(), ly))
        ly += 21.dp.toPx()
    }
}

private fun DrawScope.drawGitGraphDiagram(
    diagram: MermaidExtendedDiagram.GitGraph,
    canvasW: Float,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
) {
    val padX = 20.dp.toPx()
    val laneTop = 34.dp.toPx()
    val laneGap = 42.dp.toPx()
    val stepX = 64.dp.toPx()
    val startX = 96.dp.toPx()
    val labelStyle = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Medium, color = palette.nodeText)
    val tagStyle = TextStyle(fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color.White)

    // Branch lane rails and labels
    diagram.branches.forEachIndexed { idx, branchName ->
        val y = laneTop + idx * laneGap
        val color = extendedSeriesColors[idx % extendedSeriesColors.size]
        drawLine(color.copy(alpha = 0.25f), Offset(startX - 10.dp.toPx(), y), Offset(canvasW - padX, y), strokeWidth = 2.dp.toPx())
        val bm =
            textMeasurer.measure(
                branchName,
                labelStyle.copy(color = color),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = (startX - padX - 8.dp.toPx()).roundToInt().coerceAtLeast(32)),
            )
        drawText(bm, topLeft = Offset(padX, y - bm.size.height / 2f))
    }

    val positions =
        diagram.commits.mapIndexed { idx, c ->
            Offset(startX + idx * stepX, laneTop + c.branchIndex * laneGap)
        }

    // Parent & merge edges
    diagram.commits.forEachIndexed { idx, c ->
        val pos = positions[idx]
        val color = extendedSeriesColors[c.branchIndex % extendedSeriesColors.size]
        c.parentIndex?.let { pIdx ->
            drawLine(color, positions[pIdx], pos, strokeWidth = 2.2.dp.toPx())
        }
        c.mergeParentIndex?.let { mIdx ->
            val mPos = positions[mIdx]
            val mColor = extendedSeriesColors[diagram.commits[mIdx].branchIndex % extendedSeriesColors.size]
            val path =
                Path().apply {
                    moveTo(mPos.x, mPos.y)
                    cubicTo((mPos.x + pos.x) / 2f, mPos.y, (mPos.x + pos.x) / 2f, pos.y, pos.x, pos.y)
                }
            drawPath(path, mColor, style = Stroke(2.dp.toPx()))
        }
    }

    // Commit nodes, IDs, and tags
    diagram.commits.forEachIndexed { idx, c ->
        val pos = positions[idx]
        val color = extendedSeriesColors[c.branchIndex % extendedSeriesColors.size]
        val radius = 7.dp.toPx()
        if (c.type == MermaidGitCommitType.HIGHLIGHT) {
            drawRect(color, Offset(pos.x - radius, pos.y - radius), Size(radius * 2f, radius * 2f))
        } else {
            drawCircle(color, radius, pos)
            if (c.type == MermaidGitCommitType.REVERSE) {
                drawCircle(palette.canvasBg, radius * 0.45f, pos)
            }
        }
        val idm = textMeasurer.measure(c.id, labelStyle, maxLines = 1)
        drawText(idm, topLeft = Offset(pos.x - idm.size.width / 2f, pos.y + radius + 3.dp.toPx()))
        c.tag?.let { tag ->
            val tagFg = ensureMinimumContrast(Color.White, color, minContrast = 4.5, preferLight = relativeLuminance(color) < 0.25)
            val tm = textMeasurer.measure(tag, tagStyle.copy(color = tagFg), maxLines = 1)
            val tw = tm.size.width + 8.dp.toPx()
            val th = tm.size.height + 4.dp.toPx()
            drawRoundRect(color, Offset(pos.x - tw / 2f, pos.y - radius - th - 4.dp.toPx()), Size(tw, th), CornerRadius(6.dp.toPx()))
            drawText(tm, topLeft = Offset(pos.x - tm.size.width / 2f, pos.y - radius - th - 2.dp.toPx()))
        }
    }
}

private fun DrawScope.drawMindmapDiagram(
    diagram: MermaidExtendedDiagram.Mindmap,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
) {
    val pad = 20.dp.toPx()
    val colStep = 140.dp.toPx()
    val rowStep = 40.dp.toPx()
    val textStyle = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, color = palette.nodeText)
    var nextLeafRow = 0

    fun layoutAndDraw(
        node: MermaidMindmapNode,
        branchIdx: Int,
    ): Offset {
        val x = pad + node.depth * colStep + 56.dp.toPx()
        val y =
            if (node.children.isEmpty()) {
                val cur = pad + nextLeafRow * rowStep + 18.dp.toPx()
                nextLeafRow++
                cur
            } else {
                val childCenters =
                    node.children.mapIndexed { idx, child ->
                        val bIdx = if (node.depth == 0) idx else branchIdx
                        child to layoutAndDraw(child, bIdx)
                    }
                val avgY = (childCenters.first().second.y + childCenters.last().second.y) / 2f
                val self = Offset(x, avgY)
                childCenters.forEachIndexed { idx, (_, cPos) ->
                    val bIdx = if (node.depth == 0) idx else branchIdx
                    val color = extendedSeriesColors[bIdx % extendedSeriesColors.size]
                    val path =
                        Path().apply {
                            moveTo(self.x + 48.dp.toPx(), self.y)
                            cubicTo(
                                (self.x + cPos.x) / 2f,
                                self.y,
                                (self.x + cPos.x) / 2f,
                                cPos.y,
                                cPos.x - 48.dp.toPx(),
                                cPos.y,
                            )
                        }
                    drawPath(path, color, style = Stroke(1.8.dp.toPx()))
                }
                avgY
            }
        val center = Offset(x, y)
        val color = if (node.depth == 0) palette.decisionStroke else extendedSeriesColors[branchIdx % extendedSeriesColors.size]
        val m =
            textMeasurer.measure(
                node.label,
                textStyle.copy(fontWeight = if (node.depth == 0) FontWeight.Bold else FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = 104.dp.toPx().roundToInt()),
            )
        val bw = max(72.dp.toPx(), m.size.width + 18.dp.toPx())
        val bh = max(28.dp.toPx(), m.size.height + 12.dp.toPx())
        drawRoundRect(
            if (node.depth == 0) palette.decisionFill else palette.nodeFill,
            Offset(center.x - bw / 2f, center.y - bh / 2f),
            Size(bw, bh),
            CornerRadius(14.dp.toPx()),
        )
        drawRoundRect(
            color,
            Offset(center.x - bw / 2f, center.y - bh / 2f),
            Size(bw, bh),
            CornerRadius(14.dp.toPx()),
            style = Stroke(1.6.dp.toPx()),
        )
        drawText(m, topLeft = Offset(center.x - m.size.width / 2f, center.y - m.size.height / 2f))
        return center
    }

    layoutAndDraw(diagram.root, 0)
}

private fun DrawScope.drawTimelineDiagram(
    diagram: MermaidExtendedDiagram.Timeline,
    canvasW: Float,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
) {
    val pad = 18.dp.toPx()
    val colW = 122.dp.toPx()
    val gap = 14.dp.toPx()
    val titleStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.nodeText)
    val periodStyle = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
    val eventStyle = TextStyle(fontSize = 10.sp, color = palette.nodeText)

    var topY = pad
    if (diagram.title.isNotBlank()) {
        val tm = textMeasurer.measure(diagram.title, titleStyle, maxLines = 1)
        drawText(tm, topLeft = Offset(pad, topY))
        topY += tm.size.height + 12.dp.toPx()
    }
    val spineY = topY + 26.dp.toPx()
    drawLine(palette.edgeStroke, Offset(pad, spineY), Offset(canvasW - pad, spineY), strokeWidth = 2.dp.toPx())

    var x = pad
    diagram.sections.forEachIndexed { sIdx, sec ->
        val color = extendedSeriesColors[sIdx % extendedSeriesColors.size]
        for (entry in sec.entries) {
            val cx = x + colW / 2f
            drawCircle(color, 5.dp.toPx(), Offset(cx, spineY))
            val periodFg = ensureMinimumContrast(Color.White, color, minContrast = 4.5, preferLight = relativeLuminance(color) < 0.25)
            val pm =
                textMeasurer.measure(
                    entry.period,
                    periodStyle.copy(color = periodFg),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    constraints = Constraints(maxWidth = (colW - 10.dp.toPx()).roundToInt()),
                )
            val pw = pm.size.width + 12.dp.toPx()
            val ph = pm.size.height + 6.dp.toPx()
            drawRoundRect(color, Offset(cx - pw / 2f, spineY - ph - 8.dp.toPx()), Size(pw, ph), CornerRadius(8.dp.toPx()))
            drawText(pm, topLeft = Offset(cx - pm.size.width / 2f, spineY - ph - 5.dp.toPx()))

            var ey = spineY + 14.dp.toPx()
            for (ev in entry.events) {
                val em =
                    textMeasurer.measure(
                        ev,
                        eventStyle,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        constraints = Constraints(maxWidth = (colW - 14.dp.toPx()).roundToInt()),
                    )
                val eh = em.size.height + 10.dp.toPx()
                drawRoundRect(palette.nodeFill, Offset(x, ey), Size(colW, eh), CornerRadius(8.dp.toPx()))
                drawRoundRect(
                    color.copy(alpha = 0.6f),
                    Offset(x, ey),
                    Size(colW, eh),
                    CornerRadius(8.dp.toPx()),
                    style = Stroke(1.dp.toPx()),
                )
                drawText(em, topLeft = Offset(x + 7.dp.toPx(), ey + 5.dp.toPx()))
                ey += eh + 6.dp.toPx()
            }
            x += colW + gap
        }
    }
}

private fun DrawScope.drawXyChartDiagram(
    diagram: MermaidExtendedDiagram.XyChart,
    canvasW: Float,
    canvasH: Float,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
) {
    val padL = 52.dp.toPx()
    val padR = 20.dp.toPx()
    val padT = if (diagram.title.isNotBlank()) 38.dp.toPx() else 20.dp.toPx()
    val padB = 38.dp.toPx()
    val chartW = (canvasW - padL - padR).coerceAtLeast(80f)
    val chartH = (canvasH - padT - padB).coerceAtLeast(60f)
    val labelStyle = TextStyle(fontSize = 10.sp, color = palette.nodeText)

    if (diagram.title.isNotBlank()) {
        val tm = textMeasurer.measure(diagram.title, labelStyle.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold), maxLines = 1)
        drawText(tm, topLeft = Offset(padL, 12.dp.toPx()))
    }
    // Grid & Y-axis ticks
    val yRange = (diagram.yMax - diagram.yMin).coerceAtLeast(0.001f)
    for (i in 0..4) {
        val frac = i / 4f
        val y = padT + chartH * (1f - frac)
        drawLine(palette.lifelineStroke, Offset(padL, y), Offset(padL + chartW, y), strokeWidth = 1.dp.toPx())
        val tickVal = diagram.yMin + yRange * frac
        val tm = textMeasurer.measure("%.0f".format(tickVal), labelStyle, maxLines = 1)
        drawText(tm, topLeft = Offset((padL - tm.size.width - 6.dp.toPx()).coerceAtLeast(4f), y - tm.size.height / 2f))
    }
    drawLine(palette.edgeStroke, Offset(padL, padT), Offset(padL, padT + chartH), strokeWidth = 1.4.dp.toPx())
    drawLine(palette.edgeStroke, Offset(padL, padT + chartH), Offset(padL + chartW, padT + chartH), strokeWidth = 1.4.dp.toPx())

    val catCount = diagram.xCategories.size.coerceAtLeast(1)
    val slotW = chartW / catCount
    diagram.xCategories.forEachIndexed { idx, cat ->
        val cx = padL + slotW * (idx + 0.5f)
        val cm =
            textMeasurer.measure(
                cat,
                labelStyle,
                maxLines = 1,
                constraints = Constraints(maxWidth = slotW.roundToInt().coerceAtLeast(24)),
            )
        drawText(cm, topLeft = Offset(cx - cm.size.width / 2f, padT + chartH + 6.dp.toPx()))
    }

    val barSeries = diagram.series.filter { it.kind == MermaidXySeriesKind.BAR }
    val barCount = barSeries.size.coerceAtLeast(1)
    barSeries.forEachIndexed { bIdx, s ->
        val color = extendedSeriesColors[bIdx % extendedSeriesColors.size]
        val bw = ((slotW * 0.65f) / barCount).coerceAtLeast(6.dp.toPx())
        s.values.forEachIndexed { i, v ->
            if (i >= catCount) return@forEachIndexed
            val norm = ((v - diagram.yMin) / yRange).coerceIn(0f, 1f)
            val bh = norm * chartH
            val bx = padL + i * slotW + slotW * 0.175f + bIdx * bw
            drawRoundRect(color, Offset(bx, padT + chartH - bh), Size(bw - 2f, bh), CornerRadius(3.dp.toPx()))
        }
    }

    diagram.series.filter { it.kind == MermaidXySeriesKind.LINE }.forEachIndexed { lIdx, s ->
        val color = extendedSeriesColors[(barSeries.size + lIdx) % extendedSeriesColors.size]
        val pts =
            s.values.mapIndexedNotNull { i, v ->
                if (i >= catCount) return@mapIndexedNotNull null
                val norm = ((v - diagram.yMin) / yRange).coerceIn(0f, 1f)
                Offset(padL + slotW * (i + 0.5f), padT + chartH * (1f - norm))
            }
        for (i in 0 until pts.size - 1) {
            drawLine(color, pts[i], pts[i + 1], strokeWidth = 2.2.dp.toPx())
        }
        for (pt in pts) {
            drawCircle(color, 4.dp.toPx(), pt)
        }
    }
}

private fun DrawScope.drawJourneyDiagram(
    diagram: MermaidExtendedDiagram.Journey,
    palette: MermaidPalette,
    textMeasurer: TextMeasurer,
) {
    val pad = 18.dp.toPx()
    val slotW = 104.dp.toPx()
    val titleStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold, color = palette.nodeText)
    val secStyle = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = palette.subgraphTitle)
    val taskStyle = TextStyle(fontSize = 10.sp, color = palette.nodeText, textAlign = TextAlign.Center)

    var topY = pad
    if (diagram.title.isNotBlank()) {
        val tm = textMeasurer.measure(diagram.title, titleStyle, maxLines = 1)
        drawText(tm, topLeft = Offset(pad, topY))
        topY += tm.size.height + 10.dp.toPx()
    }
    val trackTop = topY + 24.dp.toPx()
    val trackH = 110.dp.toPx()
    val points = mutableListOf<Pair<Offset, MermaidJourneyTask>>()
    var x = pad
    for (sec in diagram.sections) {
        val secW = sec.tasks.size * slotW
        drawRoundRect(
            palette.subgraphFill,
            Offset(x, topY),
            Size((secW - 8.dp.toPx()).coerceAtLeast(32f), 20.dp.toPx()),
            CornerRadius(6.dp.toPx()),
        )
        val sm = textMeasurer.measure(sec.title, secStyle, maxLines = 1)
        drawText(sm, topLeft = Offset(x + 8.dp.toPx(), topY + 3.dp.toPx()))
        for (task in sec.tasks) {
            val cx = x + slotW / 2f
            val frac = (task.score - 1) / 4f
            val cy = trackTop + trackH * (1f - frac)
            points += Offset(cx, cy) to task
            x += slotW
        }
    }
    for (i in 0 until points.size - 1) {
        drawLine(palette.edgeStroke, points[i].first, points[i + 1].first, strokeWidth = 1.8.dp.toPx())
    }
    for ((pt, task) in points) {
        val scoreColor =
            when {
                task.score >= 4 -> Color(0xFF27AE60)
                task.score == 3 -> Color(0xFFF2994A)
                else -> Color(0xFFEB5757)
            }
        val scoreFg =
            ensureMinimumContrast(
                Color.White,
                scoreColor,
                minContrast = 4.5,
                preferLight = relativeLuminance(scoreColor) < 0.25,
            )
        drawCircle(scoreColor, 11.dp.toPx(), pt)
        val num =
            textMeasurer.measure(
                task.score.toString(),
                TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Bold, color = scoreFg),
            )
        drawText(num, topLeft = Offset(pt.x - num.size.width / 2f, pt.y - num.size.height / 2f))
        val lm =
            textMeasurer.measure(
                task.label,
                taskStyle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = (slotW - 10.dp.toPx()).roundToInt()),
            )
        drawText(lm, topLeft = Offset(pt.x - lm.size.width / 2f, trackTop + trackH + 10.dp.toPx()))
    }
}
