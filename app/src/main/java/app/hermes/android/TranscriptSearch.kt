package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

@Composable
internal fun TranscriptSearch(
    entries: List<TranscriptEntry>,
    onReveal: (TranscriptEntry) -> Unit,
    initialQuery: String = "",
) {
    var query by rememberSaveable(initialQuery) { mutableStateOf(initialQuery) }
    val hits = remember(entries, query) { findTranscriptMatches(entries, query) }
    var chosen by remember(query) { mutableStateOf(hits.firstOrNull()) }
    val index = chosen?.let(hits::indexOf)?.takeIf { it >= 0 } ?: 0
    val hit = hits.getOrNull(index)
    if (chosen != hit) {
        val previous = chosen
        SideEffect { if (chosen == previous) chosen = hit }
    }

    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        label = { Text("查找文字") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    if (query.isBlank()) return
    if (hit == null) {
        Text("已加载的消息中没有匹配文字", Modifier.padding(vertical = 12.dp), color = LocalPalette.current.ink2)
        return
    }
    val entry = entries.first { it.key == hit.entryKey }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(
            "第 ${index + 1} / ${hits.size} 处",
            Modifier.testTag("transcript-match-count"),
            color = LocalPalette.current.ink,
            fontWeight = FontWeight.Medium,
        )
        Row {
            TextButton(onClick = { chosen = hits[index - 1] }, enabled = index > 0) { Text("上一处") }
            TextButton(onClick = { chosen = hits[index + 1] }, enabled = index < hits.lastIndex) { Text("下一处") }
        }
    }
    val rounds = remember(entries) { transcriptRounds(entries) }
    val question =
        remember(rounds, entry.key) {
            rounds.first { round -> round.messages.any { it.key == entry.key } }.messages.firstOrNull { it.mine }
        }
    if (question != null && question.key != entry.key) {
        Text("提问 · ${question.text}", maxLines = 2, overflow = TextOverflow.Ellipsis, color = LocalPalette.current.ink2, fontSize = 13.sp)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(entry.speaker, Modifier.weight(1f), color = LocalPalette.current.ink, fontWeight = FontWeight.Medium)
        if (entry.row != null || entry.groupEvent != null) {
            TextButton(onClick = { onReveal(entry) }) { Text("查看原消息") }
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
