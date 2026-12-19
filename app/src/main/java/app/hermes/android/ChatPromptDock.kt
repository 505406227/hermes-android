package app.hermes.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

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
            Box(Modifier.fillMaxSize(), content = content)
            if (onJumpToBottom != null && maxHeight >= 96.dp) {
                JumpToLatest(onJumpToBottom, Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp))
            }
        }
        if (live == null || live.finished) return@Column
        val requests = live.parts.filter(Part::pendingQuestionOrApproval)
        if (requests.isEmpty()) return@Column
        val index = requests.indexOfFirst { it.promptSection() == selected }.coerceAtLeast(0)
        val part = requests[index]
        val native = live.native
        val connected = native?.canControl == true
        key(live, part.promptSection()) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // maxHeight is the space left after the composer, insets, and IME are measured.
                val limit = if (maxHeight < 320.dp) maxHeight else maxHeight * 0.8f
                val header = if (requests.size > 1) 48.dp else 0.dp
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = limit)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    if (requests.size > 1) {
                        TextButton(
                            modifier = Modifier.align(Alignment.End),
                            enabled = busy == null,
                            onClick = { onSelect(requests[(index + 1) % requests.size].promptSection()) },
                        ) { Text("请求 ${index + 1} / ${requests.size} · 切换") }
                    }
                    val notice = notices.singleOrNull { it.time == live.startedAt && it.section == part.promptSection() }
                    VisibleRequestCard(readState, notice) {
                        when (part) {
                            is Part.Approval -> key(native?.connection, native?.generation, part) {
                                val connection = native?.connection
                                val generation = native?.generation
                                ApprovalCard(
                                    p = p,
                                    part = part,
                                    compact = limit < 320.dp,
                                    busy = busy == part.requestId,
                                    available = connected,
                                    blocked = busy != null || native?.stopping == true,
                                    feedback = live.promptFeedback[part.requestId],
                                    allowSession = allowSessionApproval && part.canRespond("session", connection?.contract),
                                    onSubmit = { choice ->
                                        if (native?.connection === connection && native?.generation == generation) {
                                            onApproval(live, part, choice)
                                        }
                                    },
                                )
                            }
                            is Part.Clarify -> {
                                val id = part.requestId
                                val waiting = live.awaitingClarify[id]?.let { it === native?.connection } == true
                                val enabled = connected && native.generation != null && busy == null && !waiting
                                ClarificationCard(
                                    p = p,
                                    part = part,
                                    drafts = live.clarifyDrafts[id].orEmpty(),
                                    enabled = enabled,
                                    feedback =
                                        when {
                                            !connected -> null
                                            busy == id -> "提交中…"
                                            else -> live.promptFeedback[id]
                                        },
                                    bodyLimit = (limit - header - 148.dp).coerceAtLeast(118.dp),
                                    initialQuestion = live.clarifyPositions[id],
                                    onPage = { qid -> live.clarifyPositions[id] = qid },
                                    onDraft = { qid, draft ->
                                        if (!live.finished && part in live.parts && busy == null) {
                                            live.clarifyDrafts[id] = live.clarifyDrafts[id].orEmpty() + (qid to draft)
                                            if (live.promptFeedback[id] == CLARIFY_REVIEW_FEEDBACK) live.promptFeedback.remove(id)
                                        }
                                    },
                                    onSubmit = { skip -> onClarify(live, part, skip) },
                                )
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JumpToLatest(
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier.hermesEnter(true, rise = 5.dp).size(HandTarget).clip(CircleShape)
            .semantics { contentDescription = "回到底部" }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(38.dp).glassSurface(CircleShape, 3.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(R.drawable.ic_arrow_down), null, Modifier.size(21.dp), tint = scheme.primary)
        }
    }
}
