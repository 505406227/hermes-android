package app.hermes.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.hermesEnter
import kotlinx.coroutines.delay

/** Keep the active card outside transcript selection, scrolling and reading-position accounting. */
@Composable
internal fun ChatWithPrompts(
    modifier: Modifier,
    p: Palette,
    live: LiveTurn?,
    readState: MessageReadState?,
    allowSessionApproval: Boolean,
    notices: List<MessageRequest>,
    busy: String?,
    selected: String?,
    onSelect: (String?) -> Unit,
    onApproval: (LiveTurn, Part.Approval, String) -> Unit,
    onClarify: (LiveTurn, Part.Clarify, Boolean) -> Unit,
    onJumpToBottom: (() -> Unit)?,
    content: @Composable BoxScope.() -> Unit,
) {
    Column(modifier) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            // Give the jump target its own space, outside both the selectable text and the editor.
            val showJump = maxHeight >= 96.dp
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.fillMaxWidth().weight(1f).clipToBounds(), content = content)
                if (onJumpToBottom != null && showJump) {
                    JumpToLatest(onJumpToBottom, Modifier)
                }
            }
        }
        if (live == null || live.finished) return@Column
        val requests = live.promptParts.filter(Part::pendingQuestionOrApproval)
        if (requests.isEmpty()) return@Column
        val index = requests.indexOfFirst { it.promptSection() == selected }.coerceAtLeast(0)
        val part = requests[index]
        key(live, part.promptSection()) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // maxHeight is the space left after the composer, insets, and IME are measured.
                val limit = if (maxHeight < 320.dp) maxHeight else maxHeight * 0.8f
                val header = if (requests.size > 1) 48.dp else 0.dp
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = limit)
                        .testTag("chat-prompt-controls")
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    if (requests.size > 1) {
                        TextButton(
                            modifier =
                                Modifier
                                    .align(Alignment.End)
                                    .heightIn(min = HandTarget)
                                    .semantics {
                                        contentDescription = "切换待处理请求，当前第 ${index + 1} 项，共 ${requests.size} 项"
                                    },
                            enabled = busy == null,
                            onClick = { onSelect(requests[(index + 1) % requests.size].promptSection()) },
                        ) { Text("请求 ${index + 1} / ${requests.size} · 切换") }
                    }
                    val notice = notices.singleOrNull { it.time == live.startedAt && it.section == part.promptSection() }
                    TargetPromptCard(
                        p,
                        live,
                        part,
                        readState,
                        notice,
                        allowSessionApproval,
                        busy,
                        limit,
                        header,
                        onApproval,
                        onClarify,
                    )
                }
            }
        }
    }
}

@Composable
internal fun TargetPromptCard(
    p: Palette,
    live: LiveTurn,
    part: Part,
    readState: MessageReadState?,
    notice: MessageRequest?,
    allowSessionApproval: Boolean,
    busy: String?,
    limit: androidx.compose.ui.unit.Dp,
    header: androidx.compose.ui.unit.Dp,
    onApproval: (LiveTurn, Part.Approval, String) -> Unit,
    onClarify: (LiveTurn, Part.Clarify, Boolean) -> Unit,
) {
    val native = live.native
    val connected = native?.canAnswer(part) == true
    val timing = rememberPromptTiming(live, part)
    if (part !is Part.Approval && timing.label.isNotEmpty()) {
        Text(timing.label, style = MaterialTheme.typography.labelMedium)
    }
    val guard = LocalPromptGuard.current
    val connection = native?.connection
    val generation = native?.generation
    val admission = native?.admissionId
    val epoch = native?.epoch
    val authorized = guard()

    fun sameQuestion(): Boolean =
        guard() &&
            !live.finished &&
            !part.promptExpired() &&
            live.native === native &&
            native?.connection === connection &&
            native?.generation == generation &&
            native?.admissionId == admission &&
            native?.epoch == epoch &&
            live.parts.singleOrNull { it.promptSection() == part.promptSection() } === part

    val seen: (suspend (() -> Boolean) -> Unit)? =
        if (part is Part.Approval && connected && !timing.expired && native.connection?.contract == NativeChatContract.PlainDesktop) {
            { visible -> live.acknowledgeVisibleApproval(part) { visible() && sameQuestion() } }
        } else {
            null
        }
    VisibleRequestCard(readState, notice, seen, ::sameQuestion) {
        when (part) {
            is Part.Approval ->
                key(connection, generation, admission, epoch, part) {
                    val approvalWithReason = LocalNativeApprovalWithReason.current
                    val inherited = LocalApprovalReviewContext.current
                    val activeProfile = if (connected && authorized) connection?.profile?.takeIf(String::isNotBlank) else null
                    val activeSessionId =
                        if (connected && authorized) connection?.subscription?.sessionId?.takeIf(String::isNotBlank) else null
                    val reviewContext =
                        ApprovalReviewContext(
                            botName =
                                inherited
                                    ?.botName
                                    ?.takeIf { activeProfile != null && inherited.botProfile == activeProfile && it.isNotBlank() }
                                    ?: activeProfile,
                            botProfile = activeProfile,
                            sessionLabel =
                                inherited
                                    ?.sessionLabel
                                    ?.takeIf { activeSessionId != null && inherited.sessionId == activeSessionId && it.isNotBlank() }
                                    ?: activeSessionId,
                            sessionId = activeSessionId,
                            contract = connection?.contract,
                            countdownText = timing.label.takeIf(String::isNotEmpty),
                        )
                    val available = connected && authorized && !timing.expired
                    CompositionLocalProvider(LocalApprovalReviewContext provides reviewContext) {
                        ApprovalCard(
                            p = p,
                            part = part,
                            compact = limit < 320.dp,
                            busy = busy == part.requestId,
                            available = available,
                            blocked = busy != null || native?.stopping == true,
                            feedback = live.promptFeedback[part.requestId],
                            allowSession = allowSessionApproval && part.canRespond("session", connection?.contract),
                            allowPermanent = part.canRespond("always", connection?.contract),
                            onSubmitWithReason =
                                if (approvalWithReason == null ||
                                    !part.offersDenialReason(connection?.contract)
                                ) {
                                    null
                                } else {
                                    { choice, reason ->
                                        if (sameQuestion()) {
                                            approvalWithReason(live, part, choice, reason)
                                        }
                                    }
                                },
                            onSubmit = { choice ->
                                if (sameQuestion()) {
                                    onApproval(live, part, choice)
                                }
                            },
                        )
                    }
                }
            is Part.Clarify -> {
                val id = part.requestId
                val waiting = live.awaitingClarify[id]?.let { it === native?.connection } == true
                val enabled = connected && native.generation != null && !native.stopping && busy == null && !waiting
                ClarificationCard(
                    p = p,
                    part = part,
                    drafts = live.clarifyDrafts[id].orEmpty(),
                    enabled = enabled,
                    feedback =
                        when {
                            busy == id -> "提交中…"
                            !connected || generation == null -> "暂时无法提交。请核对原会话和连接。"
                            busy != null || native?.stopping == true -> "请先核对上一项操作。"
                            else -> live.promptFeedback[id]
                        },
                    bodyLimit = (limit - header - 148.dp).coerceAtLeast(118.dp),
                    initialQuestion = live.clarifyPositions[id],
                    onPage = { qid -> if (sameQuestion()) live.clarifyPositions[id] = qid },
                    onDraft = { qid, draft ->
                        if (enabled && sameQuestion()) {
                            live.clarifyDrafts[id] = live.clarifyDrafts[id].orEmpty() + (qid to draft)
                            if (live.promptFeedback[id] == CLARIFY_REVIEW_FEEDBACK) live.promptFeedback.remove(id)
                        }
                    },
                    onSubmit = { skip -> if (enabled && sameQuestion()) onClarify(live, part, skip) },
                )
            }
            else -> Unit
        }
    }
}

private data class PromptTimingState(
    val label: String,
    val expired: Boolean,
)

@Composable
private fun rememberPromptTiming(
    live: LiveTurn,
    part: Part,
): PromptTimingState {
    val deadline = part.promptExpiry()
    val restored = part is Part.Clarify && part.restored
    val state by produceState(
        initialValue = PromptTimingState(label = "", expired = part.promptExpired()),
        live,
        part,
        deadline,
    ) {
        if (deadline == null) {
            value = PromptTimingState(label = "", expired = false)
            return@produceState
        }
        while (true) {
            val ms = deadline - System.currentTimeMillis()
            if (ms <= 0L) {
                value = PromptTimingState(label = "", expired = true)
                live.expirePrompts()
                break
            }
            val seconds = (ms - 1L) / 1000L + 1L
            val left = if (seconds > 60) "剩余约 ${(seconds + 59) / 60} 分钟" else "还剩 $seconds 秒"
            value = PromptTimingState(label = left, expired = false)
            delay(if (seconds > 60) (ms - 1L) % 60_000L + 1L else (ms - 1L) % 1_000L + 1L)
        }
    }
    val text =
        listOfNotNull(
            "服务已恢复，回答将作为下一条消息排队".takeIf { restored },
            state.label.takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
    return PromptTimingState(label = text, expired = state.expired)
}

@Composable
private fun JumpToLatest(
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .hermesEnter(true, rise = 5.dp)
            .size(HandTarget)
            .clip(CircleShape)
            .semantics { contentDescription = "回到底部" }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(38.dp).matteTonalSurface(
                shape = CircleShape,
                containerColor = scheme.surfaceContainerHigh,
                elevation = 3.dp,
            ),
            contentAlignment = Alignment.Center,
        ) {
            HermesIconGlyph(HermesIcon.ArrowDown, null, size = 21.dp, tint = scheme.primary)
        }
    }
}
