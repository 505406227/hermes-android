package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.flow.first

@Composable
internal fun TranscriptToolDialog(
    tool: TranscriptTool,
    session: SessionState,
    timeline: List<SubagentTimelineMessage>,
    assistant: String,
    room: HostedGroupRoom?,
    group: HostedGroupHistory?,
    loadMore: suspend () -> Boolean,
    onRetryHistory: () -> Unit,
    onReveal: (TranscriptEntry) -> Unit,
    onClose: () -> Unit,
    shareFrom: ShareAnchor? = null,
    images: TranscriptImageLookup? = null,
    canShare: () -> Boolean = { true },
) {
    val entries =
        remember(timeline, assistant, room, group?.events) {
            if (room != null) groupTranscript(room, group?.events.orEmpty()) else privateTranscript(timeline, assistant)
        }
    val partial =
        if (room != null) {
            group?.needsBackfill == true || group?.hasMore == true
        } else {
            !session.historySessionId.isNullOrBlank() && !session.noMore
        }
    var retry by remember { mutableIntStateOf(0) }
    var stalled by remember { mutableStateOf(false) }
    val waiting = session.directoryOpening || session.historyRetrying || session.appliedHistory == null && session.awaitingHistory
    val preview = session.forkPreview.isNotEmpty() || session.showingPreview && !session.awaitingEarlierReply
    LaunchedEffect(session, room?.key, session.historySessionId, session.historyEpoch, partial, waiting, preview, retry) {
        stalled = false
        if (room != null || !partial || waiting || preview) return@LaunchedEffect
        while (!session.noMore) {
            if (session.loadingMore) snapshotFlow { !session.loadingMore }.first { it }
            val before = session.serverLoaded
            if (!session.noMore && !loadMore() && session.serverLoaded <= before) {
                stalled = !session.noMore
                break
            }
        }
    }
    val share = remember(session, room?.key, tool, shareFrom) { TranscriptShareState() }
    val previewing = tool == TranscriptTool.Share && share.preview != null
    Dialog(
        onDismissRequest = { if (previewing) share.back() else onClose() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = LocalPalette.current.bg) {
            Column(
                Modifier
                    .fillMaxSize()
                    .testTag("transcript-tool")
                    .systemBarsPadding()
                    .imePadding()
                    .padding(horizontal = 16.dp),
            ) {
                if (!previewing) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            tool.label,
                            Modifier.weight(1f),
                            color = LocalPalette.current.ink,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        TextButton(onClick = onClose) { Text("关闭") }
                    }
                }
                if (partial && !previewing) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val unavailable = stalled || room == null && (preview || session.historyError != null)
                        Text(
                            when {
                                room != null -> "当前显示已载入的群消息，联网后会继续同步"
                                unavailable -> "当前仅显示已加载的消息"
                                else -> "正在载入完整会话…"
                            },
                            Modifier.weight(1f),
                            color = LocalPalette.current.ink2,
                            fontSize = 12.sp,
                        )
                        if (unavailable) {
                            TextButton(onClick = {
                                if (preview || waiting || session.historyError != null) onRetryHistory()
                                retry++
                            }) { Text("重试") }
                        }
                    }
                }
                when (tool) {
                    TranscriptTool.Search -> TranscriptSearch(entries, onReveal)
                    TranscriptTool.Share ->
                        TranscriptShare(
                            room?.name ?: session.displayTitle,
                            entries,
                            shareFrom,
                            images,
                            canShare,
                            share,
                            partial,
                        )
                }
            }
        }
    }
}
