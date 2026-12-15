package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal typealias TranscriptImageLookup = (TranscriptEntry, Int) -> TranscriptImage?

internal class TranscriptShareState {
    var preview by mutableStateOf<ExcerptSelection?>(null)
    var format by mutableStateOf(TranscriptFormat.Markdown)
    var hideNames by mutableStateOf(false)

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

@Composable
internal fun ColumnScope.TranscriptShare(
    title: String,
    entries: List<TranscriptEntry>,
    anchor: ShareAnchor? = null,
    photos: TranscriptImageLookup? = null,
    allowed: () -> Boolean = { true },
    flow: TranscriptShareState = remember { TranscriptShareState() },
    partial: Boolean = false,
) {
    if (!allowed()) {
        Text("当前会话已不可用", color = LocalPalette.current.ink2)
        return
    }
    val rounds = remember(entries) { transcriptRounds(entries) }
    val pressed = remember(anchor) { rounds.initialShareKey(anchor) }
    val initial = remember(pressed) { rounds.indexOfFirst { it.key == pressed }.coerceAtLeast(0) }
    var selected by remember(anchor) { mutableStateOf(setOfNotNull(pressed)) }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = initial)
    val chosen = remember(rounds, selected) { rounds.filter { it.key in selected } }
    // A later excerpt cannot safely inherit a title originating in an unselected or unloaded round.
    val shareTitle = title.takeIf { !partial && chosen.isNotEmpty() && chosen.first() == rounds.firstOrNull() }
    val shown = flow.preview
    var changed by remember { mutableStateOf(false) }
    if (shown != null && shown.rounds == chosen && shown.title == shareTitle) {
        TranscriptPreview(shown, flow, photos, allowed)
        return
    }
    if (shown != null) {
        LaunchedEffect(shown) {
            changed = true
            flow.back()
        }
    }
    if (changed) Text("会话内容有更新，请重新预览", color = LocalPalette.current.ink2, fontSize = 13.sp)
    if (rounds.isEmpty()) {
        Text("还没有可分享的问答", Modifier.padding(vertical = 12.dp), color = LocalPalette.current.ink2)
        return
    }
    if (anchor != null && pressed == null && selected.isEmpty()) {
        Text("暂时无法定位原消息，请手动勾选", color = LocalPalette.current.ink2, fontSize = 13.sp)
    }
    val scheme = MaterialTheme.colorScheme
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth(),
        state = list,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        itemsIndexed(rounds, key = { _, round -> round.key }) { index, round ->
            val checked = round.key in selected
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(if (checked) scheme.secondaryContainer else scheme.surfaceContainerLow)
                    .toggleable(checked, role = Role.Checkbox) { include ->
                        changed = false
                        selected = if (include) selected + round.key else selected - round.key
                    }.padding(horizontal = 14.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked, onCheckedChange = null)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("第 ${index + 1} 轮", color = if (checked) scheme.primary else scheme.onSurfaceVariant, fontSize = 12.sp)
                    val first = round.messages.first()
                    Text(first.text, color = LocalPalette.current.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (round.messages.size > 1) {
                        val last = round.messages.last()
                        Text(
                            "${last.speaker} · ${last.text}",
                            color = LocalPalette.current.ink2,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
    HermesButton(
        text = "预览 · ${chosen.size} 轮",
        onClick = {
            if (allowed()) {
                changed = false
                flow.preview = ExcerptSelection(shareTitle, chosen)
            }
        },
        enabled = chosen.isNotEmpty(),
        modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
    )
}
