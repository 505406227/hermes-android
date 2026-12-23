package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Confirmation belongs to the exact drafts that were visible, including a late attachment import. */
internal data class DraftReplacement(
    val owner: SessionState,
    val incoming: String,
    val recovery: PendingRewindRecovery? = null,
    val slot: String = owner.composerSlot,
    val profile: String? = owner.botProfile,
    val existing: String = owner.input,
    val files: List<ComposerAttachment> = owner.draftAttachments,
    val references: ReferenceSelection? = owner.queue.draftReferences,
    val reply: DraftReply? = owner.queue.draftReply,
    val fromEditor: Boolean = false,
    val access: Long = owner.accessRevision,
    val original: ChatMsg? = null,
    val incomingReply: DraftReply? =
        when {
            fromEditor -> owner.rewriteReply
            recovery != null -> recovery.reply
            else -> original?.rewriteReply(owner)
        },
) {
    val needsConfirmation get() =
        recovery?.canCopyUnverifiedDraft == true ||
            existing.isNotEmpty() ||
            files.isNotEmpty() ||
            references != null ||
            reply != null
}

internal fun SessionState.replaceDraft(
    approved: DraftReplacement,
    files: List<ComposerAttachment> = emptyList(),
): Boolean {
    if (previewUnavailable ||
        directoryViewOnly ||
        approved !=
        DraftReplacement(
            this,
            approved.incoming,
            approved.recovery,
            fromEditor = approved.fromEditor,
            original = approved.original,
        ) ||
        approved.original?.let { row ->
            !isRewindableUserRow(row) || row !in messages || row.plainText != approved.incoming
        } == true ||
        approved.incomingReply?.matches(botProfile, sessionId) == false ||
        approved.fromEditor &&
        (rewriteText != approved.incoming || rewrite != null) ||
        approved.recovery?.let { it.canCheckProgressOnly && !it.canCopyUnverifiedDraft } == true ||
        approved.recovery?.attachmentIds.orEmpty() != files.map { it.id } ||
        approved.incoming.isBlank() &&
        files.isEmpty()
    ) {
        queueNotice = "草稿或会话已变化，未替换。请重新核对"
        return false
    }
    val next = queue.clearSources().copy(draftReply = approved.incomingReply)
    if (!fitsComposerAttachments(files) ||
        !saveComposer(next, approved.incoming, files)
    ) {
        return false
    }
    if (approved.fromEditor) finishRewrite(null, handedOff = true)
    return true
}

@Composable
internal fun DraftReplacementDialog(
    request: DraftReplacement,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (request.recovery?.canCopyUnverifiedDraft == true) "取回原稿？" else "替换当前草稿？") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (request.recovery?.canCopyUnverifiedDraft == true) {
                    Text("撤回结果未确认。取回后将清除这份恢复记录。再次发送前，请核对原对话。")
                }
                if (request.existing.isNotEmpty() || request.files.isNotEmpty() || request.references != null || request.reply != null) {
                    Text("当前草稿", style = MaterialTheme.typography.titleSmall)
                }
                if (request.existing.isNotEmpty()) Text(request.existing)
                for (file in request.files) Text("附件 · ${file.name}")
                for (source in request.references?.items.orEmpty()) Text("引用 · ${source.title}")
                request.reply?.let { Text("引用 · ${it.excerpt}") }
                Text("将带入的草稿", style = MaterialTheme.typography.titleSmall)
                if (request.incoming.isNotEmpty()) Text(request.incoming)
                request.incomingReply?.let {
                    Text(
                        if (it.matches(
                                request.owner.botProfile,
                                request.owner.sessionId,
                            )
                        ) {
                            "引用 · ${it.excerpt}"
                        } else {
                            "引用待核实"
                        },
                    )
                }
                val count =
                    request.recovery
                        ?.attachmentIds
                        .orEmpty()
                        .size
                if (count > 0) {
                    Text("原消息的 $count 个附件")
                    for (file in request.recovery?.localFiles.orEmpty()) Text("附件 · ${file.name}")
                }
                if (request.existing.isNotEmpty() || request.files.isNotEmpty() || request.references != null || request.reply != null) {
                    Text("替换后不保留当前文字、附件和引用。只放入输入框，不会发送。")
                } else {
                    Text("只放入输入框，不会发送。")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(if (request.recovery?.canCopyUnverifiedDraft == true) "取回草稿" else "替换草稿")
            }
        },
    )
}
