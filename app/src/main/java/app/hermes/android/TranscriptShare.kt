package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal typealias TranscriptImageLookup = (TranscriptEntry, Int) -> TranscriptImage?

internal class TranscriptShareState {
    var preview by mutableStateOf<ExcerptSelection?>(null)
        private set
    private var checkSources: (() -> Boolean)? = null

    fun review(
        selection: ExcerptSelection,
        current: () -> Boolean,
    ) {
        if (!current()) {
            changed = true
            return
        }
        checkSources = current
        preview = selection
    }

    fun matches(selection: ExcerptSelection) = preview === selection && checkSources?.invoke() == true

    var format by mutableStateOf(TranscriptFormat.Markdown)
    var hideNames by mutableStateOf(false)
    var selected by mutableStateOf(emptyMap<String, TranscriptEntry>())
    var changed by mutableStateOf(false)

    // A tap can arrive after privacy or format changes and before the old preview leaves composition.
    fun outputFor(selection: ExcerptSelection): () -> Boolean {
        val displayedFormat = format
        val hidden = hideNames
        return { format == displayedFormat && hideNames == hidden && matches(selection) }
    }

    fun back() {
        preview = null
        checkSources = null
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
    val sources: (ExcerptSelection) -> Boolean,
) {
    fun toggle(entry: TranscriptEntry) {
        if (!allowed() || flow.preview != null || entry !in entries) return
        flow.changed = false
        val selected = flow.selected
        flow.selected = if (selected[entry.key] == entry) selected - entry.key else selected + (entry.key to entry)
    }
}

@Composable
internal fun rememberTranscriptPick(
    entries: List<TranscriptEntry>,
    anchor: ShareAnchor?,
    allowed: () -> Boolean,
    sources: (ExcerptSelection) -> Boolean,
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
    val entered = remember(flow) { allowed }
    return remember(entries, flow, allowed, sources) {
        TranscriptPick(entries, flow, { entered() && allowed() }, sources)
    }
}

/** The picker and export share one message model. No live turn, expandable tool or hidden action is composed here. */
@Composable
internal fun ShareMessageList(
    pick: TranscriptPick,
    first: ReadingRow?,
    modifier: Modifier,
) {
    if (!pick.allowed()) return
    val rows = pick.entries.asReversed()
    if (rows.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(hermesString(AppStringKey.SHARE_EMPTY), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    val start =
        remember(pick.flow) {
            val selected = rows.indexOfFirst { it.key in pick.flow.selected }
            when {
                selected >= 0 -> selected
                first != null -> rows.indexOfFirst { it.row?.matches(first) == true }.coerceAtLeast(0)
                else -> 0
            }
        }
    val state = rememberLazyListState(start)
    LazyColumn(
        modifier = modifier.testTag("share-feed"),
        state = state,
        reverseLayout = true,
        contentPadding = PaddingValues(vertical = 10.dp, horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp, Alignment.Bottom),
    ) {
        items(rows, key = { it.key }) { entry -> ShareMessage(pick, entry) }
    }
}

@Composable
internal fun ShareCheck(
    checked: Boolean,
    enabled: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        Modifier.size(22.dp).then(
            if (checked) {
                Modifier.background(
                    scheme.primary,
                    CircleShape,
                )
            } else {
                Modifier.border(1.5.dp, scheme.outline.copy(alpha = if (enabled) 1f else .45f), CircleShape)
            },
        ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) AppIcon(AppIconName.Check, size = 15.dp, tint = scheme.onPrimary)
    }
}

@Composable
internal fun ShareMessage(
    pick: TranscriptPick,
    entry: TranscriptEntry,
) {
    val scheme = MaterialTheme.colorScheme
    val checked = pick.flow.selected[entry.key] == entry
    val shape = MaterialTheme.shapes.large
    val interactive = pick.flow.preview == null && pick.allowed()
    val locale = LocalHermesLocale.current
    val speaker = entry.shareSpeaker(locale)
    val text =
        remember(entry, locale) {
            if (entry.files.isEmpty()) entry.text else transcriptBody(entry.body, entry.files, locale)
        }
    val first = remember(text) { transcriptTextRanges(text).firstOrNull() }
    val more = first != null && first.last < text.lastIndex
    var reading by remember(pick.flow, entry, interactive) { mutableStateOf(false) }
    val action =
        if (interactive) {
            Modifier
                .testTag("share-message")
                .toggleable(checked, role = Role.Checkbox) { pick.toggle(entry) }
        } else {
            Modifier.clearAndSetSemantics {}
        }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (checked) scheme.primaryContainer else scheme.surfaceContainerLow)
            .then(if (checked) Modifier.border(1.dp, scheme.primary, shape) else Modifier)
            .then(action)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ShareCheck(checked)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                speaker,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (entry.mine) scheme.primary else scheme.tertiary,
            )
            if (first != null) {
                Text(
                    text.substring(first),
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (more) 6 else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (more && interactive) {
                Text(hermesString(AppStringKey.SHARE_COMPLETE), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    if (pick.allowed() && pick.flow.preview == null) reading = true
                }) { Text(hermesString(AppStringKey.SHARE_READ_ALL)) }
            }
        }
    }
    if (reading && interactive && more) {
        Dialog(onDismissRequest = { reading = false }) {
            Surface(shape = shape) {
                Column(Modifier.fillMaxWidth().fillMaxHeight(.85f).padding(16.dp)) {
                    Text(speaker, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TranscriptTextReader(text, Modifier.weight(1f).fillMaxWidth().testTag("share-reader"))
                    TextButton(onClick = { reading = false }) { Text(hermesString(AppStringKey.ACTION_CLOSE)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ShareSelectionBar(
    pick: TranscriptPick,
    title: String,
    partial: Boolean,
    photos: TranscriptImageLookup?,
    onCancel: () -> Unit,
) {
    val flow = pick.flow
    val selected = flow.selected
    val chosen = remember(pick.entries, title, selected, partial) { selectedExcerpt(title, pick.entries, selected, partial) }
    val count = chosen.rounds.sumOf { it.messages.size }
    val valid = pick.allowed()
    val shown = flow.preview
    val scheme = MaterialTheme.colorScheme
    BackHandler(enabled = LocalPaneBackEnabled.current) { if (shown != null) flow.back() else onCancel() }
    val reviewed = shown == null || flow.matches(shown)
    LaunchedEffect(valid, chosen, shown, reviewed) {
        if (!valid) {
            flow.selected = emptyMap()
            flow.back()
            onCancel()
        } else if (!reviewed || shown != null && chosen != shown || count != flow.selected.size) {
            flow.back()
            flow.changed = true
            flow.selected = chosen.rounds.flatMap { it.messages }.associateBy { it.key }
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)) {
        if (!valid) {
            Text(hermesString(AppStringKey.SHARE_NOT_AVAILABLE), color = scheme.onSurfaceVariant)
            return@Column
        }
        if (shown != null) {
            Box(Modifier.heightIn(min = 48.dp))
            return@Column
        }
        if (partial) {
            Text(
                hermesString(AppStringKey.SHARE_LOADED_ONLY),
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (flow.changed) {
            Text(hermesString(AppStringKey.SHARE_CHANGED), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
        }
        FlowRow(
            Modifier.fillMaxWidth().testTag("share-selection"),
            itemVerticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = onCancel) { Text(hermesString(AppStringKey.ACTION_CANCEL)) }
            Text(
                if (count == 0) hermesString(AppStringKey.SHARE_CHOOSE) else hermesString(AppStringKey.SHARE_COUNT, count),
                style = MaterialTheme.typography.titleSmall,
            )
            HermesButton(
                text = hermesString(AppStringKey.SHARE_PREVIEW),
                modifier = Modifier.testTag("share-submit"),
                enabled = count > 0 && count == flow.selected.size,
                onClick = {
                    if (pick.allowed() && flow.preview == null && flow.selected == selected && count > 0 && count == selected.size) {
                        flow.changed = false
                        flow.review(chosen) { pick.allowed() && pick.sources(chosen) }
                    }
                },
            )
        }
    }
    if (valid && reviewed && shown != null && shown == chosen && count > 0 && count == flow.selected.size) {
        Dialog(onDismissRequest = flow::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Column(
                Modifier
                    .padding(horizontal = 15.dp, vertical = 10.dp)
                    .widthIn(max = 480.dp)
                    .fillMaxWidth()
                    .fillMaxHeight(.84f)
                    .testTag("transcript-tool")
                    .matteTonalSurface(
                        shape =
                            androidx.compose.foundation.shape
                                .RoundedCornerShape(28.dp),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        elevation = 16.dp,
                    ).clip(
                        androidx.compose.foundation.shape
                            .RoundedCornerShape(28.dp),
                    ).padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                val approved = flow.outputFor(shown)
                TranscriptPreview(shown, flow, photos) { pick.allowed() && approved() }
            }
        }
    }
}
