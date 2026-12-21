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
)

internal class FoldedProcessRow(
    private val index: Int,
    private val cells: List<ProcessGroup?>,
    private val opened: MutableMap<String, Boolean>,
) {
    fun header(part: Int): ProcessGroup? = cells[part]?.takeIf { it.firstRow == index && it.firstPart == part }

    fun showsDetail(part: Int): Boolean = cells[part]?.let { opened[it.key] == true } ?: true

    fun isVisible(parts: List<Part>): Boolean =
        cells.isEmpty() || cells.indices.any { parts.getOrNull(it) !is Part.Subagent && (header(it) != null || showsDetail(it)) }

    fun isVisible(): Boolean = cells.isEmpty() || cells.indices.any { header(it) != null || showsDetail(it) }

    fun toggle(group: ProcessGroup) {
        if (opened.remove(group.key) == null) opened[group.key] = true
    }
}

private data class ProcessStep(
    val toolId: String = "",
    val failed: Boolean = false,
    val delegated: Boolean = false,
    val target: ToolTarget? = null,
)

private val plainStep = ProcessStep()
private val delegatedStep = ProcessStep(delegated = true)

private fun Part.processStep(): ProcessStep? =
    when (this) {
        is Part.Tool -> ProcessStep(callId, failed = toolIsFailed(this), target = target())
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

private data class ProcessSource(
    val key: String,
    val parts: List<ProcessStep?>,
    val user: Boolean = false,
)

private fun SubagentTimelineMessage.processSource(index: Int, pending: NativeTurnStream?): ProcessSource {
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

@Composable
internal fun rememberProcessFolds(
    display: TranscriptDisplayChoice,
    history: List<SubagentTimelineMessage>,
    live: LiveTurn?,
    projection: State<LivePartProjection>,
): List<FoldedProcessRow> {
    if (display.mode != TranscriptDisplayMode.Collapsed) return emptyList()
    val opened = remember(display.revision) { mutableStateMapOf<String, Boolean>() }
    val pending = live?.native
    val stored = remember(history, pending, pending?.projectedRowId, pending?.confirmedInputRow) {
        history.mapIndexed { index, row -> row.processSource(index, pending) }
    }
    // A new step can extend a disclosure in a stored row. Appended text within the same
    // part leaves its shape and activity unchanged, so it only updates the live row.
    val current by remember(live, projection) {
        derivedStateOf(structuralEqualityPolicy()) {
            live?.let {
                val key = it.native?.admissionId?.let { id -> "turn/$id" } ?: "time/${it.startedAt}"
                val parts = projection.value.parts
                val activity = if (it.finished) null else liveProcessLabel(parts)
                ProcessSource("assistant/$key", parts.map(Part::processStep)) to activity
            }
        }
    }
    val source = current?.first
    val cells =
        remember(stored, current) {
            foldProcessRows(if (source == null) stored else stored + source, current?.second)
        }
    // A new segment may extend a disclosure in an earlier row. Only give those rows
    // new fold handles. Replacing all of them would invalidate every stored message.
    return cells.mapIndexed { index, parts ->
        remember(index, parts, display.revision) { FoldedProcessRow(index, parts, opened) }
    }
}

/** Consecutive process parts can arrive in one live turn or in several physical history rows. */
private fun foldProcessRows(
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
        var failures = false
        var count = 0
        for ((row, part) in pending) {
            val step = checkNotNull(sources[row].parts[part])
            if (step.toolId.isBlank() || tools.add(step.toolId)) count++
            if (step.failed) failures = true
            step.target?.let(targets::add)
        }
        // The same answer can change from one live row to many saved tool rows.
        val key = question?.let { "$it/process/${section++}" } ?: "${sources[firstRow].key}/$firstPart"
        val group = ProcessGroup(key, firstRow, firstPart, count, failures, current, targets.toList())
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
