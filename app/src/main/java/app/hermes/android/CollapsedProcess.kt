package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy

internal data class ProcessGroup(
    val key: String,
    val firstRow: Int,
    val firstPart: Int,
    val steps: Int,
    val failed: Boolean,
    val activity: String?,
    val targets: List<ToolTarget> = emptyList(),
    /** Null if the calls in this group cannot be counted unambiguously. */
    val failedSteps: Int? = null,
)

internal class FoldedProcessRow(
    private val index: Int,
    private val cells: List<ProcessGroup?>,
    private val steps: List<ProcessStep?>,
    private val opened: MutableMap<String, Boolean>,
) {
    fun header(part: Int): ProcessGroup? = cells.getOrNull(part)?.takeIf { it.firstRow == index && it.firstPart == part }

    fun showsDetail(part: Int): Boolean = cells.getOrNull(part)?.let { opened[it.key] == true } ?: true

    fun matches(parts: List<Part>): Boolean =
        cells.size == parts.size &&
            steps.size == parts.size &&
            parts.indices.all { parts[it].processStep() == steps[it] }

    fun isVisible(parts: List<Part>): Boolean =
        cells.isEmpty() ||
            !matches(parts) ||
            cells.indices.any { parts.getOrNull(it) !is Part.Subagent && (header(it) != null || showsDetail(it)) }

    fun isVisible(): Boolean = cells.isEmpty() || cells.indices.any { header(it) != null || showsDetail(it) }

    fun toggle(group: ProcessGroup) {
        if (opened.remove(group.key) == null) opened[group.key] = true
    }
}

internal data class LiveFoldedDisplaySnapshot(
    val projection: LivePartProjection,
    val fold: FoldedProcessRow?,
)

internal class ProcessFoldsState(
    val stored: List<FoldedProcessRow>,
    val live: State<LiveFoldedDisplaySnapshot>,
)

internal data class ProcessStep(
    val toolId: String = "",
    val failed: Boolean = false,
    val delegated: Boolean = false,
    val target: ToolTarget? = null,
)

private val plainStep = ProcessStep()
private val delegatedStep = ProcessStep(delegated = true)

private fun Part.processStep(): ProcessStep? =
    when (this) {
        is Part.Tool -> ProcessStep(callId, failed = !toolIsPaused(this) && toolIsFailed(this), target = target())
        is Part.Reasoning, is Part.Interim -> plainStep
        is Part.Subagent -> delegatedStep
        else -> null
    }

/** Children have a dedicated section and must never own a disclosure for the parent's tools. */
internal fun Part.isProcessPart(): Boolean = processStep() != null

internal fun Part.isRunningProcess(): Boolean =
    when (this) {
        is Part.Tool -> toolIsRunning(this)
        is Part.Reasoning -> !done
        else -> false
    }

internal data class ProcessSource(
    val key: String,
    val parts: List<ProcessStep?>,
    val user: Boolean = false,
)

internal data class LiveProcessShape(
    val source: ProcessSource,
    val activity: String?,
)

private fun SubagentTimelineMessage.processSource(
    index: Int,
    pending: NativeTurnStream?,
): ProcessSource {
    val m = message
    val user = m.role == "user"
    val submission = if (user && pending?.ownsInput(m) == true) pending.userMessage?.localSubmissionId else null
    val key =
        submission?.let { "submission/$it" }
            ?: m.serverId?.let { "row/$it" }
            ?: (m.nativeAdmissionId ?: admissionId)?.takeIf { it.isNotBlank() }?.let { "turn/$it" }
            ?: if (m.sentAt > 0) "time/${m.sentAt}" else "local/$index"
    val parts = if (user) listOf(null) else m.parts.map(Part::processStep)
    return ProcessSource("${m.role}/$key", parts, user = user)
}

internal fun buildStoredProcessSources(
    history: List<SubagentTimelineMessage>,
    pending: NativeTurnStream?,
): List<ProcessSource> = history.mapIndexed { index, row -> row.processSource(index, pending) }

internal fun buildLiveProcessShape(
    live: LiveTurn,
    parts: List<Part>,
): LiveProcessShape {
    val key = live.native?.admissionId?.let { id -> "turn/$id" } ?: "time/${live.startedAt}"
    val activity = if (live.finished) null else liveProcessLabel(parts)
    return LiveProcessShape(
        source = ProcessSource("assistant/$key", parts.map(Part::processStep)),
        activity = activity,
    )
}

internal fun buildLiveFoldedRow(
    storedSources: List<ProcessSource>,
    shape: LiveProcessShape,
    opened: MutableMap<String, Boolean>,
): FoldedProcessRow {
    val cells = foldProcessRows(storedSources + shape.source, shape.activity)
    return FoldedProcessRow(
        index = storedSources.size,
        cells = cells[storedSources.size],
        steps = shape.source.parts,
        opened = opened,
    )
}

internal fun buildLiveFoldedDisplaySnapshot(
    storedSources: List<ProcessSource>,
    live: LiveTurn?,
    projection: LivePartProjection,
    mode: TranscriptDisplayMode,
    opened: MutableMap<String, Boolean>,
): LiveFoldedDisplaySnapshot {
    if (mode != TranscriptDisplayMode.Collapsed || live == null) {
        return LiveFoldedDisplaySnapshot(projection = projection, fold = null)
    }
    val shape = buildLiveProcessShape(live, projection.parts)
    return LiveFoldedDisplaySnapshot(
        projection = projection,
        fold = buildLiveFoldedRow(storedSources, shape, opened),
    )
}

internal fun buildStoredFoldedRows(
    storedSources: List<ProcessSource>,
    liveShape: LiveProcessShape?,
    opened: MutableMap<String, Boolean>,
): List<FoldedProcessRow> {
    val allSources = if (liveShape == null) storedSources else storedSources + liveShape.source
    val allCells = foldProcessRows(allSources, liveShape?.activity)
    return storedSources.indices.map { index ->
        FoldedProcessRow(index, allCells[index], storedSources[index].parts, opened)
    }
}

@Composable
internal fun rememberProcessFolds(
    display: TranscriptDisplayChoice,
    history: List<SubagentTimelineMessage>,
    live: LiveTurn?,
    projection: State<LivePartProjection>,
): ProcessFoldsState {
    if (display.mode != TranscriptDisplayMode.Collapsed) {
        val liveSnapshot =
            remember(projection) {
                derivedStateOf { LiveFoldedDisplaySnapshot(projection = projection.value, fold = null) }
            }
        return ProcessFoldsState(emptyList(), liveSnapshot)
    }
    val opened = remember(display.revision) { mutableStateMapOf<String, Boolean>() }
    val pending = live?.native
    val storedSources =
        remember(history, pending, pending?.projectedRowId, pending?.confirmedInputRow) {
            buildStoredProcessSources(history, pending)
        }
    // A new step can extend a disclosure in a stored row. Appended text within the same
    // part leaves its shape and activity unchanged, so it only updates the live row.
    val liveShapeState =
        remember(live, projection) {
            derivedStateOf(structuralEqualityPolicy()) {
                live?.let { buildLiveProcessShape(it, projection.value.parts) }
            }
        }
    val shape by liveShapeState
    val storedCells =
        remember(storedSources, shape) {
            val currentShape = shape
            val all =
                foldProcessRows(
                    if (currentShape == null) storedSources else storedSources + currentShape.source,
                    currentShape?.activity,
                )
            all.subList(0, storedSources.size)
        }
    // A new segment may extend a disclosure in an earlier row. Only give those rows
    // new fold handles. Replacing all of them would invalidate every stored message.
    val storedRows =
        storedCells.mapIndexed { index, parts ->
            val steps = storedSources[index].parts
            remember(index, parts, steps, display.revision) { FoldedProcessRow(index, parts, steps, opened) }
        }
    val liveSnapshot =
        if (live == null) {
            remember(projection) {
                derivedStateOf { LiveFoldedDisplaySnapshot(projection = projection.value, fold = null) }
            }
        } else {
            // Derive the live fold from liveShapeState so text deltas inside an existing Part.Text
            // reuse the cached FoldedProcessRow without re-folding stored history or recomposing
            // ChatScreen, while structural changes still resolve atomically inside the same snapshot.
            val liveFoldState =
                remember(storedSources, liveShapeState, display.revision) {
                    derivedStateOf {
                        liveShapeState.value?.let { currentShape ->
                            buildLiveFoldedRow(storedSources, currentShape, opened)
                        }
                    }
                }
            remember(projection, liveFoldState) {
                derivedStateOf {
                    LiveFoldedDisplaySnapshot(
                        projection = projection.value,
                        fold = liveFoldState.value,
                    )
                }
            }
        }
    return ProcessFoldsState(storedRows, liveSnapshot)
}

/** Consecutive process parts can arrive in one live turn or in several physical history rows. */
internal fun foldProcessRows(
    sources: List<ProcessSource>,
    activity: String?,
): List<List<ProcessGroup?>> {
    val cells = sources.map { MutableList<ProcessGroup?>(it.parts.size) { null } }
    val pending = mutableListOf<Pair<Int, Int>>()
    var question: String? = null
    var section = 0

    fun finish(current: String? = null) {
        val (firstRow, firstPart) = pending.firstOrNull() ?: return
        val tools = mutableSetOf<String>()
        val targets = mutableSetOf<ToolTarget>()
        var failures = 0
        var distinctCalls = true
        var count = 0
        for ((row, part) in pending) {
            val step = checkNotNull(sources[row].parts[part])
            val id = step.toolId
            if (id.isBlank()) {
                count++
                if (step.target != null) distinctCalls = false
            } else if (tools.add(id)) {
                count++
                val rowId = step.target?.row
                // SessionHistory uses the physical row id when the call id is absent.
                if (rowId != null && id == "msg:$rowId") distinctCalls = false
            } else {
                // A repeated id may be a replay or another call. Keep every detail and report only the evidence.
                distinctCalls = false
            }
            if (step.failed) failures++
            step.target?.let(targets::add)
        }
        // The same answer can change from one live row to many saved tool rows.
        val key = question?.let { "$it/process/${section++}" } ?: "${sources[firstRow].key}/$firstPart"
        val group =
            ProcessGroup(key, firstRow, firstPart, count, failures > 0, current, targets.toList(), failures.takeIf { distinctCalls })
        pending.forEach { (row, part) -> cells[row][part] = group }
        pending.clear()
    }

    for ((row, source) in sources.withIndex()) {
        if (source.user) {
            finish()
            question = source.key
            section = 0
            continue
        }
        for ((part, step) in source.parts.withIndex()) {
            if (step?.delegated == true) continue
            if (step == null) finish() else pending.add(row to part)
        }
    }
    // The disclosure may live on the first saved row, even while the last step is still streaming.
    finish(activity)
    return cells
}
