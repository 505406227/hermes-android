package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp

internal typealias TranscriptImageLookup = (TranscriptEntry, Int) -> TranscriptImage?

internal class TranscriptShareState {
    var preview by mutableStateOf<ExcerptSelection?>(null)
    var format by mutableStateOf(TranscriptFormat.Markdown)
    var hideNames by mutableStateOf(false)
    var selected by mutableStateOf(emptyMap<String, TranscriptEntry>())
    var changed by mutableStateOf(false)

    fun back() {
        preview = null
    }
}

internal data class ExcerptSelection(
    val title: String?,
    val rounds: List<TranscriptRound>,
) {
    override fun toString(): String = "ExcerptSelection(${rounds.size} rounds)"
}

/** Select individual rows in their original order, never a neighbour with matching text.
 * A changed or removed row requires a fresh tap, even if the server reuses its ID. */
internal fun selectedExcerpt(
    title: String,
    entries: List<TranscriptEntry>,
    chosen: Map<String, TranscriptEntry>,
    partial: Boolean,
): ExcerptSelection {
    val rounds =
        transcriptRounds(entries).mapNotNull { round ->
            val rows = round.messages.filter { chosen[it.key] == it }
            if (rows.isEmpty()) null else TranscriptRound(rows)
        }
    val opening = entries.firstOrNull()
    val heading = title.takeIf { !partial && opening != null && opening.mine && chosen[opening.key] == opening }
    return ExcerptSelection(heading, rounds)
}

internal class TranscriptPick(
    val entries: List<TranscriptEntry>,
    val flow: TranscriptShareState,
    val allowed: () -> Boolean,
) {
    private val messages = entries.filter { it.row != null }.groupBy { it.row }
    private val events = entries.filter { it.groupEvent != null }.groupBy { it.groupEvent }

    fun message(row: ReadingRow): TranscriptEntry? = messages[row]?.singleOrNull()

    fun event(id: String): TranscriptEntry? = events[id]?.singleOrNull()

    fun toggle(entry: TranscriptEntry) {
        if (!allowed() || flow.preview != null || entry !in entries) return
        flow.changed = false
        val selected = flow.selected
        flow.selected = if (selected[entry.key] == entry) selected - entry.key else selected + (entry.key to entry)
    }
}

internal val LocalGroupPick = staticCompositionLocalOf<TranscriptPick?> { null }

@Composable
internal fun rememberTranscriptPick(
    entries: List<TranscriptEntry>,
    anchor: ShareAnchor?,
    allowed: () -> Boolean,
): TranscriptPick {
    // A title refresh can rebuild an equal anchor. Key the composition by value
    // so a refresh invalidates the preview without discarding the other checks.
    val flow =
        key(anchor) {
            remember {
                TranscriptShareState().apply {
                    val pressed =
                        entries.singleOrNull {
                            when (anchor) {
                                is ShareAnchor.Message -> it.row?.matches(anchor.row) == true
                                is ShareAnchor.Group -> it.groupEvent == anchor.event
                                null -> false
                            }
                        }
                    if (pressed != null) selected = mapOf(pressed.key to pressed)
                }
            }
        }
    val focus = LocalFocusManager.current
    LaunchedEffect(flow) { focus.clearFocus(force = true) }
    return remember(entries, flow, allowed) { TranscriptPick(entries, flow, allowed) }
}

/** An overlay lets the whole row toggle, including photos, links, name and floor.
 * It never changes the measured height or invokes the controls underneath. */
@Composable
internal fun ShareableRow(
    pick: TranscriptPick?,
    entry: TranscriptEntry?,
    content: @Composable () -> Unit,
) {
    if (pick == null) {
        content()
        return
    }
    val scheme = MaterialTheme.colorScheme
    val checked = entry != null && pick.flow.selected[entry.key] == entry
    val shape = RoundedCornerShape(16.dp)
    Box(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().clearAndSetSemantics {}) { DisableSelection(content) }
        val overlay =
            if (entry == null || pick.flow.preview != null || !pick.allowed()) {
                Modifier.toggleable(false, enabled = false, onValueChange = {})
            } else {
                Modifier
                    .clip(shape)
                    .then(
                        if (checked) {
                            Modifier.background(scheme.primary.copy(alpha = .15f)).border(1.5.dp, scheme.primary, shape)
                        } else {
                            Modifier
                        },
                    ).testTag("share-message")
                    .toggleable(checked, role = Role.Checkbox) { pick.toggle(entry) }
                    .semantics { text = AnnotatedString(entry.text.take(512)) }
            }
        Box(Modifier.matchParentSize().then(overlay)) {
            if (entry != null && checked) {
                Box(
                    Modifier.align(Alignment.BottomStart).padding(5.dp).size(20.dp).background(scheme.primary, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ic_check), null, Modifier.size(14.dp), tint = scheme.onPrimary)
                }
            }
        }
    }
}

@Composable
internal fun ShareSelectionBar(
    pick: TranscriptPick,
    title: String,
    partial: Boolean,
    photos: TranscriptImageLookup?,
    onCancel: () -> Unit,
) {
    val flow = pick.flow
    val chosen = remember(pick.entries, title, flow.selected, partial) { selectedExcerpt(title, pick.entries, flow.selected, partial) }
    val count = chosen.rounds.sumOf { it.messages.size }
    val valid = pick.allowed()
    val shown = flow.preview
    val scheme = MaterialTheme.colorScheme
    BackHandler { if (shown != null) flow.back() else onCancel() }
    LaunchedEffect(valid, chosen, shown) {
        if (!valid) {
            flow.selected = emptyMap()
            flow.back()
            onCancel()
        } else if (shown != null && chosen != shown || count != flow.selected.size) {
            flow.back()
            flow.changed = true
            flow.selected = chosen.rounds.flatMap { it.messages }.associateBy { it.key }
        }
    }
    Column(Modifier.fillMaxWidth().background(scheme.surface).padding(horizontal = 14.dp, vertical = 6.dp)) {
        if (!valid) {
            Text("当前会话已不可用", color = scheme.onSurfaceVariant)
            return@Column
        }
        if (shown != null) return@Column
        if (flow.changed) Text("会话内容有更新，请重新预览", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        Row(
            Modifier.fillMaxWidth().testTag("share-selection"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = onCancel) { Text("取消") }
            Text(if (count == 0) "选择消息" else "已选 $count 条", style = MaterialTheme.typography.titleSmall)
            TextButton(
                modifier = Modifier.testTag("share-submit"),
                enabled = count > 0 && count == flow.selected.size,
                onClick = {
                    if (pick.allowed()) {
                        flow.changed = false
                        flow.preview = chosen
                    }
                },
            ) { Text("分享") }
        }
    }
    if (valid && shown != null && shown == chosen && count > 0 && count == flow.selected.size) {
        WorkspaceDialog(onClose = flow::back) {
            Column(Modifier.fillMaxSize().testTag("transcript-tool").padding(horizontal = 16.dp)) {
                TranscriptPreview(shown, flow, photos) { pick.allowed() && flow.preview === shown }
            }
        }
    }
}
