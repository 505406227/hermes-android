package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Selection spans the transcript. Never infer an anchor from repeated text or an adjacent message. */
internal class ReplySelection {
    var touched: ChatMsg? = null
    var proposal by mutableStateOf<ReplyProposal?>(null)

    fun propose(
        session: SessionState,
        selected: String,
    ): Boolean {
        val message = touched ?: return false
        val reply = message.selectedReply(selected) ?: return false
        if (session.messages.singleOrNull { it.serverId == reply.rowId } != message) return false
        val profile = session.botProfile ?: return false
        val id = session.sessionId ?: return false
        proposal =
            ReplyProposal(
                DraftReply(profile, id, reply),
                selected,
                session.queue.draftReply,
                session,
                session.historySessionId,
                session.historyEpoch,
                session.accessRevision,
                message,
            )
        return true
    }
}

internal data class ReplyProposal(
    val draft: DraftReply,
    val selected: String,
    val previous: DraftReply?,
    private val target: SessionState,
    private val physical: String?,
    private val history: Long,
    private val revision: Long,
    private val original: ChatMsg,
) {
    fun validFor(session: SessionState): Boolean =
        target === session &&
            session.historySessionId == physical &&
            session.historyEpoch == history &&
            session.accessRevision == revision &&
            !session.stale &&
            draft.matches(session.botProfile, session.sessionId) &&
            !session.directoryViewOnly &&
            !session.showingPreview &&
            !session.previewUnavailable &&
            session.hostedRoomKey == null &&
            session.queue.draftReply == previous &&
            session.messages.singleOrNull { it.serverId == draft.message.rowId } == original
}

internal fun Modifier.trackReplySelection(
    selection: ReplySelection,
    message: ChatMsg,
): Modifier =
    pointerInput(selection, message) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            selection.touched = message
        }
    }

@Composable
internal fun ReplyChoiceDialog(
    proposal: ReplyProposal,
    session: SessionState,
    features: HermesFeatures,
    sendable: Boolean,
    onPlain: (String) -> Boolean,
    onSaved: () -> Unit,
    dismiss: () -> Unit,
) {
    val reply = proposal.draft
    val canUse = sendable && proposal.validFor(session)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("引用这段追问") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    if (reply.message.author == "user") "我的消息" else "助手回复",
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(reply.excerpt, maxLines = 7, overflow = TextOverflow.Ellipsis)
                if (proposal.selected.trim().length > reply.excerpt.length) {
                    Text("原文引用最多保留前 2,000 字。文字引用会带入整段选文。")
                }
                when {
                    !canUse -> Text("原消息、草稿或权限已变化，请重新选择")
                    !features.structuredReply -> Text("${features.unavailable}，可以使用文字引用")
                    proposal.previous != null -> Text("使用原文引用将替换当前引用，保留草稿文字和附件")
                    else -> Text("使用原文引用后，轻点引用可回到原消息")
                }
            }
        },
        confirmButton = {
            FlowRow {
                TextButton(
                    enabled = canUse,
                    onClick = {
                        if (proposal.validFor(session) && onPlain(quotedPassage(proposal.selected))) {
                            dismiss()
                            onSaved()
                        }
                    },
                ) { Text("文字引用") }
                TextButton(
                    enabled = canUse && features.structuredReply,
                    onClick = {
                        if (proposal.validFor(session) &&
                            session.saveComposer(session.queue.copy(draftReply = reply))
                        ) {
                            dismiss()
                            onSaved()
                        }
                    },
                ) { Text(if (proposal.previous == null) "引用原消息" else "替换原文引用") }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

internal fun MessageReply.resolveRow(
    session: SessionState,
    requireLoaded: Boolean = false,
): Long? {
    if (session.previewUnavailable || !valid) return null
    val target =
        rowId
            ?: session.messages
                .singleOrNull { it.messageUid == messageId }
                ?.serverId
                ?.takeIf { it > 0 }
            ?: return null
    val rows = session.messages.filter { it.serverId == target }
    if (rows.isEmpty()) return target.takeUnless { requireLoaded }
    val loaded = rows.singleOrNull() ?: return null
    if (loaded.role != author ||
        excerpt !in loaded.plainText ||
        messageId != null &&
        (
            messageId != loaded.messageUid ||
                session.messages.count { it.messageUid == messageId } != 1
        )
    ) {
        return null
    }
    return target
}

internal fun MessageReply.location(session: SessionState): TimelineLocation? {
    val target = resolveRow(session)
    // A UID-only quote has no numeric row until the page containing that UID arrives.
    // Never page past a conflicting candidate to pick a second row with similar text.
    if (target == null &&
        (
            rowId != null ||
                messageId == null ||
                session.messages.any {
                    it.messageUid == messageId
                }
        )
    ) {
        return null
    }
    val owner =
        DraftReply(session.botProfile ?: return null, session.sessionId ?: return null, this)
    val history = session.historySessionId?.takeIf { it.isNotBlank() } ?: return null
    return TimelineLocation(
        session.key,
        target,
        owner,
        history,
        session.historyEpoch,
        session.accessRevision,
    ).boundTo(session).takeIf { it.belongsTo(session) }
}

@Composable
internal fun ReplyHeader(
    message: MessageReply,
    session: SessionState,
    jump: (TimelineLocation) -> Unit,
    draft: DraftReply? = null,
    features: HermesFeatures = HermesFeatures(),
    canMutate: () -> Boolean = {
        !session.previewUnavailable &&
            !session.forkQuarantined &&
            !session.directoryViewOnly &&
            session.writePolicy.canWrite
    },
) {
    val owner = draft?.matches(session.botProfile, session.sessionId) != false
    val colors = MaterialTheme.colorScheme
    DisableSelection {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 2.dp)
                .background(colors.surfaceContainerHigh, MaterialTheme.shapes.small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text =
                    if (!owner) {
                        "原消息引用待核实，请移除重选"
                    } else {
                        (if (message.author == "user") "引用我的消息 · " else "引用助手 · ") + message.excerpt
                    },
                modifier =
                    Modifier
                        .weight(1f)
                        .clickable(enabled = owner, onClickLabel = "回到原消息") {
                            if (draft != null && !canMutate()) return@clickable
                            val location = message.location(session)
                            if (location == null) {
                                if (draft != null || (!session.forkQuarantined && !session.previewUnavailable)) {
                                    session.queueNotice = "无法核实原消息，仍可查看引用内容"
                                }
                            } else {
                                jump(location)
                            }
                        }.padding(horizontal = 10.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = if (draft == null) 3 else 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (draft != null) {
                if (owner && !features.structuredReply) {
                    TextButton(onClick = { if (canMutate()) session.convertReplyToText(draft) }) { Text("改为文字") }
                }
                HermesIconButton(AppIconName.Close, "移除原消息引用", compact = true, onClick = {
                    if (canMutate() &&
                        session.queue.draftReply ==
                        draft
                    ) {
                        session.saveComposer(session.queue.copy(draftReply = null))
                    }
                })
            }
        }
    }
}
