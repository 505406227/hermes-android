package app.hermes.android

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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.flow.first

private fun SessionState.needsTranscriptReload(): Boolean =
    forkPreview.isNotEmpty() || (showingPreview && !awaitingEarlierReply) || historyError != null

private fun SessionState.waitingForTranscript(reload: Boolean): Boolean =
    directoryOpening || historyRetrying || (awaitingHistory && !reload)

/** A retained button can outlive a rendered page. Check the request again at the point of use. */
private class TranscriptHistoryTarget(
    private val session: SessionState,
) {
    private val profile = session.botProfile
    private val id = session.historySessionId
    private val epoch = session.historyEpoch
    private val access = session.accessRevision
    var retired = false

    fun current(): Boolean =
        !retired &&
            session.botProfile == profile &&
            session.historySessionId == id &&
            session.historyEpoch == epoch &&
            session.accessRevision == access

    fun canRetry(reload: Boolean): Boolean =
        current() &&
            !session.noMore &&
            !session.loadingMore &&
            !session.previewUnavailable &&
            session.needsTranscriptReload() == reload &&
            !session.waitingForTranscript(reload)
}

@Composable
internal fun TranscriptToolDialog(
    session: SessionState,
    timeline: List<SubagentTimelineMessage>,
    assistant: String,
    room: HostedGroupRoom?,
    group: HostedGroupHistory?,
    loadMore: suspend () -> Boolean,
    onRetryHistory: () -> Unit,
    onReveal: (TranscriptEntry) -> Unit,
    onClose: () -> Unit,
    initialQuery: String = "",
) {
    val resources = LocalResources.current
    val locale = LocalHermesLocale.current
    val entries =
        remember(timeline, assistant, room, group?.events, resources, locale) {
            val attachmentLabel: (String) -> String = { resources.getString(R.string.parity_share_attachment, it) }
            val untitledAttachment: (Int) -> String = { resources.getString(R.string.transcript_untitled_attachment, it) }
            if (room != null) {
                groupTranscript(room, group?.events.orEmpty(), attachmentLabel, untitledAttachment)
            } else {
                privateTranscript(
                    timeline,
                    assistant,
                    attachmentLabel = attachmentLabel,
                    untitledAttachment = untitledAttachment,
                )
            }
        }
    val partial =
        if (room != null) {
            group?.needsBackfill == true || group?.hasMore == true
        } else {
            !session.historySessionId.isNullOrBlank() && !session.noMore
        }
    val target =
        remember(session, room?.key, session.botProfile, session.historySessionId, session.historyEpoch, session.accessRevision) {
            TranscriptHistoryTarget(session)
        }
    DisposableEffect(target) { onDispose { target.retired = true } }
    var retry by remember(target) { mutableIntStateOf(0) }
    var stalled by remember(target, retry) { mutableStateOf(false) }
    val reload = session.needsTranscriptReload()
    val waiting = session.waitingForTranscript(reload)
    LaunchedEffect(target, partial, waiting, reload, retry) {
        if (room != null || !partial || waiting || reload || stalled) return@LaunchedEffect
        while (!session.noMore) {
            if (session.loadingMore) snapshotFlow { !session.loadingMore }.first { it }
            if (!target.current() || session.waitingForTranscript(reload) || session.needsTranscriptReload()) break
            val before = session.serverLoaded
            if (!session.noMore && !loadMore() && session.serverLoaded <= before) {
                stalled = !session.noMore
                break
            }
        }
    }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        DialogSystemBars(LocalPalette.current.bg)
        Surface(Modifier.fillMaxSize(), color = LocalPalette.current.bg) {
            TranscriptSearch(
                entries = entries,
                onReveal = { if (target.current()) onReveal(it) },
                modifier =
                    Modifier
                        .testTag("transcript-tool")
                        .systemBarsPadding()
                        .imePadding()
                        .padding(horizontal = 16.dp),
                initialQuery = initialQuery,
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.parity_find_title),
                        Modifier.weight(1f),
                        color = LocalPalette.current.ink,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    TextButton(onClick = onClose) { Text(stringResource(R.string.parity_action_close)) }
                }
                if (partial && room == null && !waiting && (stalled || reload)) {
                    key(target, reload) {
                        val active = remember { booleanArrayOf(true) }
                        DisposableEffect(Unit) { onDispose { active[0] = false } }
                        val attempt = retry
                        TextButton(
                            enabled = target.canRetry(reload),
                            onClick = {
                                if (!active[0] || retry != attempt || !target.canRetry(reload)) return@TextButton
                                if (reload) onRetryHistory() else retry++
                            },
                        ) {
                            Text(
                                stringResource(
                                    if (reload) R.string.parity_find_reload else R.string.parity_find_retry,
                                ),
                            )
                        }
                    }
                } else if (partial) {
                    val status = if (room == null) R.string.parity_find_loading else R.string.parity_find_group_limit
                    Text(stringResource(status), color = LocalPalette.current.ink2, fontSize = 13.sp)
                }
            }
        }
    }
}
