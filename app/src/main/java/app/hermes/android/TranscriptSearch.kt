package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TranscriptSearch(
    entries: List<TranscriptEntry>,
    onReveal: (TranscriptEntry) -> Unit,
    initialQuery: String = "",
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    var query by rememberSaveable(initialQuery) { mutableStateOf(initialQuery) }
    val keyboard = LocalSoftwareKeyboardController.current
    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        label = { Text(hermesString(AppStringKey.FIND_TEXT)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
        modifier = Modifier.fillMaxWidth().testTag("transcript-query"),
    )
    val term = query
    if (term.isBlank()) return

    // A new query or a different history page retires the old list before it can be tapped.
    val results =
        remember(entries, term, dispatcher) {
            mutableStateOf<List<TranscriptMatch>?>(null, referentialEqualityPolicy())
        }
    var chosen by remember(term) { mutableStateOf<TranscriptMatch?>(null) }
    LaunchedEffect(results) {
        results.value =
            withContext(dispatcher) {
                findTranscriptMatches(entries, term) { ensureActive() }
            }
    }
    val hits = results.value
    if (hits.isNullOrEmpty()) {
        val message = if (hits == null) AppStringKey.FIND_BUSY else AppStringKey.FIND_EMPTY
        Text(
            hermesString(message),
            Modifier.padding(vertical = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
            color = LocalPalette.current.ink2,
        )
        return
    }
    val index = chosen?.let(hits::indexOf)?.takeIf { it >= 0 } ?: 0
    val hit = hits[index]
    if (chosen != hit) {
        val previous = chosen
        SideEffect { if (chosen == previous) chosen = hit }
    }

    val entry = remember(entries, hit.entryKey) { entries.first { it.key == hit.entryKey } }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            hermesString(AppStringKey.FIND_COUNT, index + 1, hits.size),
            Modifier
                .align(Alignment.CenterVertically)
                .testTag("transcript-match-count")
                .semantics { liveRegion = LiveRegionMode.Polite },
            color = LocalPalette.current.ink,
            fontWeight = FontWeight.Medium,
        )
        TextButton(onClick = { chosen = hits[index - 1] }, enabled = index > 0) {
            Text(hermesString(AppStringKey.FIND_PREVIOUS))
        }
        TextButton(onClick = { chosen = hits[index + 1] }, enabled = index < hits.lastIndex) {
            Text(hermesString(AppStringKey.FIND_NEXT))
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
            hermesString(AppStringKey.FIND_QUESTION, preview),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = LocalPalette.current.ink2,
            fontSize = 13.sp,
        )
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (entry.mine) hermesString(AppStringKey.FIND_YOU) else entry.speaker,
            Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = LocalPalette.current.ink,
            fontWeight = FontWeight.Medium,
        )
        if (entry.row != null || entry.groupEvent != null) {
            TextButton(onClick = { if (query == term) onReveal(entry) }) {
                Text(hermesString(AppStringKey.FIND_ORIGINAL))
            }
        }
    }
    TranscriptTextReader(entry.text, Modifier.fillMaxSize(), hit)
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
