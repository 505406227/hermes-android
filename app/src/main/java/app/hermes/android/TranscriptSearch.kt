package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun TranscriptSearch(
    entries: List<TranscriptEntry>,
    onReveal: (TranscriptEntry) -> Unit,
    modifier: Modifier = Modifier,
    initialQuery: String = "",
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    header: @Composable () -> Unit = {},
) {
    var query by rememberSaveable(initialQuery) { mutableStateOf(initialQuery) }
    val keyboard = LocalSoftwareKeyboardController.current
    val term = query
    // A new query or a different history page retires the old list before it can be tapped.
    val results =
        remember(entries, term, dispatcher) {
            mutableStateOf<List<TranscriptMatch>?>(null, referentialEqualityPolicy())
        }
    val latest by rememberUpdatedState(results)
    var chosen by remember(term) { mutableStateOf<TranscriptMatch?>(null) }
    LaunchedEffect(results) {
        if (term.isNotBlank()) {
            results.value =
                withContext(dispatcher) {
                    findTranscriptMatches(entries, term) { ensureActive() }
                }
        }
    }
    val hits = results.value.orEmpty()
    val index = chosen?.let(hits::indexOf)?.takeIf { it >= 0 } ?: 0
    val hit = hits.getOrNull(index)
    if (hit != null && chosen != hit) {
        val previous = chosen
        SideEffect { if (chosen == previous) chosen = hit }
    }
    val entry = remember(entries, hit?.entryKey) { hit?.let { match -> entries.first { it.key == match.entryKey } } }

    fun current() = latest === results && query == term && chosen == hit

    BoxWithConstraints(modifier.fillMaxSize()) {
        // The keyboard may leave less height than the controls alone. Keep a separate reader viewport.
        val reserve = if (entry == null) 0.dp else minOf(112.dp, maxHeight * 0.4f)
        val available = maxHeight - reserve
        Column(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = available)
                    .verticalScroll(rememberScrollState()),
            ) {
                header()
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(R.string.parity_find_text)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                    modifier = Modifier.fillMaxWidth().testTag("transcript-query"),
                )
                if (entry != null) {
                    TranscriptSearchNavigation(
                        entries,
                        entry,
                        index,
                        hits,
                        onSelect = { if (current()) chosen = it },
                        onOpen = { if (current()) onReveal(entry) },
                    )
                } else if (term.isNotBlank()) {
                    val message = if (results.value == null) R.string.parity_find_busy else R.string.parity_find_empty
                    Text(
                        stringResource(message),
                        Modifier.padding(vertical = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        color = LocalPalette.current.ink2,
                    )
                }
            }
            if (entry != null) TranscriptTextReader(entry.text, Modifier.fillMaxSize(), hit)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TranscriptSearchNavigation(
    entries: List<TranscriptEntry>,
    entry: TranscriptEntry,
    index: Int,
    hits: List<TranscriptMatch>,
    onSelect: (TranscriptMatch) -> Unit,
    onOpen: () -> Unit,
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            stringResource(R.string.parity_find_count, index + 1, hits.size),
            Modifier
                .align(Alignment.CenterVertically)
                .testTag("transcript-match-count")
                .semantics { liveRegion = LiveRegionMode.Polite },
            color = LocalPalette.current.ink,
            fontWeight = FontWeight.Medium,
        )
        TextButton(onClick = { onSelect(hits[index - 1]) }, enabled = index > 0) {
            Text(stringResource(R.string.parity_find_previous))
        }
        TextButton(onClick = { onSelect(hits[index + 1]) }, enabled = index < hits.lastIndex) {
            Text(stringResource(R.string.parity_find_next))
        }
    }
    val rounds = remember(entries) { transcriptRounds(entries) }
    val question =
        remember(rounds, entry.key) {
            rounds.first { round -> round.messages.any { it.key == entry.key } }.messages.firstOrNull { it.mine }
        }
    if (question != null && question.key != entry.key) {
        val preview = remember(question.text) { transcriptQuestionPreview(question.text) }
        Text(
            stringResource(R.string.parity_find_question, preview),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = LocalPalette.current.ink2,
            fontSize = 13.sp,
        )
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (entry.mine) stringResource(R.string.parity_find_you) else entry.speaker,
            Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = LocalPalette.current.ink,
            fontWeight = FontWeight.Medium,
        )
        if (entry.row != null || entry.groupEvent != null) {
            TextButton(onClick = onOpen) {
                Text(stringResource(R.string.parity_find_original))
            }
        }
    }
}

@Composable
internal fun TranscriptTextReader(
    text: String,
    modifier: Modifier,
    hit: TranscriptMatch? = null,
) {
    val ranges = remember(text) { transcriptTextRanges(text) }
    val list = rememberLazyListState()
    var lineCenter by remember(text, hit) { mutableStateOf<Float?>(null) }
    LaunchedEffect(text, hit) {
        if (hit != null) {
            val index = ranges.indexOfFirst { hit.start in it }
            list.scrollToItem(index)
            val center = snapshotFlow { lineCenter }.filterNotNull().first()
            val viewport = list.layoutInfo.viewportEndOffset - list.layoutInfo.viewportStartOffset
            list.scrollToItem(index, (center - viewport / 3f).roundToInt().coerceAtLeast(0))
        }
    }
    LazyColumn(modifier, state = list) {
        items(ranges, key = { it.first }) { range ->
            val selection = hit?.let { maxOf(range.first, it.start) until minOf(range.last + 1, it.end) }
            val active = hit?.takeIf { it.start in range }
            TranscriptTextPiece(text, range, selection?.takeUnless { it.isEmpty() }, active) { lineCenter = it }
        }
    }
}

@Composable
private fun TranscriptTextPiece(
    text: String,
    range: IntRange,
    selection: IntRange?,
    active: TranscriptMatch?,
    onLineMeasured: (Float) -> Unit,
) {
    val palette = LocalPalette.current
    val marked =
        remember(text, range, selection, palette) {
            buildAnnotatedString {
                append(text.substring(range))
                if (selection != null) {
                    addStyle(
                        SpanStyle(background = palette.accent, color = palette.accentInk),
                        selection.first - range.first,
                        selection.last + 1 - range.first,
                    )
                }
            }
        }
    var layout by remember(text, range) { mutableStateOf<TextLayoutResult?>(null) }
    val target = if (active != null) Modifier.testTag("transcript-match") else Modifier
    Text(
        marked,
        modifier = Modifier.fillMaxWidth().then(target),
        onTextLayout = { layout = it },
        fontSize = 15.sp,
        lineHeight = 23.sp,
        color = palette.ink,
    )
    if (active != null && selection != null) {
        LaunchedEffect(active, layout) {
            layout?.let { onLineMeasured(it.getBoundingBox(selection.first - range.first).center.y) }
        }
    }
}
