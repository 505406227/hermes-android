package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope

internal class TemporaryTaskReview(
    val origin: NavigationOrigin,
    val item: CommandCenterItem,
    val showArtifacts: Boolean = false,
)

/** A display card is not an authorization. Never adopt another prompt, including a reused request id. */
internal fun CommandCenterSource.pendingCard(session: SessionState?): Part? {
    val card = prompt ?: return null
    if (session == null || location?.sameTurn(session) != true || owner != location.owner ||
        session.live?.finished != false || session.botProfile != profile || session.sessionId.orEmpty() != sessionId.orEmpty()
    ) return null
    val id = when (card) {
        is Part.Approval -> card.requestId
        is Part.Clarify -> card.requestId
        else -> return null
    }
    if (id != requestId || !card.pendingQuestionOrApproval()) return null
    return session.live?.promptParts?.singleOrNull { it.promptSection() == card.promptSection() }?.takeIf { it === card }
}

internal fun CommandCenterSource.matchesRow(row: MessageFeedRow): Boolean {
    if (profile != row.profile || row.room != null || runId == null || result != null) return false
    val local = row.local
    if (location != null) return location.sameTurn(local)
    val entry = row.item.directoryEntry ?: return false
    return entry.sessionId.sessionProfile() == profile && entry.sessionId.rawSessionId() == sessionId
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TemporaryTaskSheet(
    selection: TemporaryTaskReview,
    access: TaskAccess,
    scope: CoroutineScope,
    markers: MessageReadState,
    artifacts: List<SafeLibraryArtifact>,
    onOpenArtifact: (SafeLibraryArtifact) -> Unit,
    allowSessionApproval: Boolean,
    current: () -> Boolean,
    onStop: (CommandCenterItem) -> Unit,
    onEnter: (CommandCenterItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val item = selection.item
    val source = item.source
    val location = source.location
    val session = access.resolve(location, sameTurn = true)
    val owner = source.owner
    val sid = source.sessionId?.takeIf { it.isNotBlank() }
    fun visible() = current() && owner != null && owner.profile == source.profile && access.retains(owner, sid) &&
        (location == null || owner == location.owner && session != null && access.resolve(location, true) === session)
    val prompt = source.pendingCard(session)
    val live = session?.live
    val scheme = MaterialTheme.colorScheme
    val styles = MaterialTheme.typography
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = scheme.surfaceContainer,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp).testTag("temporary-task-review"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!visible()) {
                Text("任务或权限已变化。请重新核对。", style = styles.bodyMedium)
                HermesButton("关闭", onDismiss)
                return@Column
            }
            Text(source.breadcrumb, style = styles.labelLarge, color = scheme.primary)
            Text(item.title, style = styles.titleLarge)
            if (selection.showArtifacts) {
                val matching = artifacts.filter { artifact ->
                    artifact.profile == source.profile && artifact.group == null &&
                        artifact.sessionId in listOfNotNull(location?.historySessionId, sid, source.result?.source?.storedId)
                }
                if (matching.isEmpty()) Text("暂无可查看的成果。", style = styles.bodyMedium)
                for (artifact in matching) {
                    HermesButton(artifact.title, { if (visible()) onOpenArtifact(artifact) }, style = HermesButtonStyle.Tonal)
                }
            } else if (source.prompt != null) {
                if (session == null || live == null || prompt == null) {
                    Text("请求已处理、已过期或内容已更新。", style = styles.bodyMedium)
                } else {
                    val guard = {
                        visible() && access.actionable(location) === session && session.live === live &&
                            session.hostedRoomKey == null
                    }
                    CompositionLocalProvider(
                        LocalPromptGuard provides guard,
                        LocalNativeApprovalWithReason provides { turn, card, choice, reason ->
                            answerNativeApproval(scope, session, turn, card, choice, reason, guard)
                        },
                    ) {
                        key(live, prompt.promptSection()) {
                            TargetPromptCard(
                                LocalPalette.current, live, prompt, markers,
                                session.messageRequests().singleOrNull { it.time == live.startedAt && it.section == prompt.promptSection() },
                                allowSessionApproval, session.approvalBusy, 428.dp, 0.dp,
                                onApproval = { turn, card, choice ->
                                    answerNativeApproval(scope, session, turn, card, choice, allowed = guard)
                                },
                                onClarify = { turn, card, skip ->
                                    answerNativeClarification(scope, session, turn, card, skip, guard)
                                },
                            )
                        }
                    }
                }
            } else {
                Text(live?.taskStage()?.label ?: item.stage.label, style = styles.titleMedium)
                if (item.detail.isNotBlank()) Text(item.detail, style = styles.bodyMedium)
                if (live != null && session != null) {
                    for (part in live.parts) {
                        val summary = when (part) {
                            is Part.Tool -> listOf(part.name, if (part.failed) "失败" else if (part.isRunningProcess()) "执行中" else part.status)
                                .filter { it.isNotBlank() }.joinToString(" · ")
                            is Part.Subagent -> listOf(part.goal, part.status).filter { it.isNotBlank() }.joinToString(" · ")
                            is Part.Approval -> if (part.pendingQuestionOrApproval()) "等待审批" else null
                            is Part.Clarify -> if (part.pendingQuestionOrApproval()) "等待回答" else null
                            else -> null
                        }
                        if (summary != null) Text(sanitizeFreeTextHostPaths(summary), style = styles.bodyMedium)
                    }
                    session.feedback.pendingStop()?.let { Text(it.text, color = scheme.primary) }
                }
                if (item.canStop && (location == null || live != null && session?.canRequestStop(live) == true)) {
                    HermesButton("选择停止范围", { if (visible()) onStop(item) }, style = HermesButtonStyle.Tonal, destructive = true)
                }
            }
            if (sid != null || location != null) {
                HermesButton("进入原对话", { if (visible()) onEnter(item) }, style = HermesButtonStyle.Tonal)
            }
            HermesButton("关闭", onDismiss, style = HermesButtonStyle.Text)
        }
    }
}
