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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal data class LegacyDraftOffer(
    val owner: SessionState,
    val slot: String,
    val profile: String,
    val access: Long,
    val draft: PendingDraft,
    val damagedSource: String? = null,
) {
    override fun toString() = "LegacyDraftOffer"
}

@Composable
internal fun LegacyDraftRecovery(session: SessionState) {
    var current by remember(
        session,
        session.composerSlot,
        session.botProfile,
        session.accessRevision,
    ) {
        mutableStateOf(session.legacyDraftOffer())
    }
    val offer = current ?: return
    var show by remember(offer) { mutableStateOf(false) }
    TextButton(onClick = { show = true }) { Text("核对旧版保留的草稿") }
    if (!show) return
    val draft = offer.draft
    AlertDialog(
        onDismissRequest = { show = false },
        title = { Text("取回到 ${offer.profile} 的新会话？") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (draft.botProfile == null) Text("旧版没有记录这份草稿的 Bot，请核对接收方。")
                Text("仅保留为本机独立草稿。不会发送、替换当前输入或复用旧授权。")
                if (draft.text.isNotBlank()) {
                    Text(
                        draft.text,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                draft.attachments.forEach { file ->
                    Text(file.name)
                    if (file.processedCopy) {
                        Text(
                            processedPhotoNoticeFor(file),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = { show = false }) { Text("暂不取回") } },
        confirmButton = {
            TextButton(onClick = {
                if (!session.recoverLegacyDraft(offer)) {
                    session.feedback.report(
                        SessionIssue.DraftStore,
                        if (damagedComposerAttachment in draft.attachments) {
                            "旧草稿未取回。请重新核对原稿，或在「数据与存储」中检查旧记录。"
                        } else {
                            "原稿或目标已变化，或本机保存失败。请重新核对"
                        },
                        "legacy",
                    )
                } else {
                    session.feedback.resolve(SessionIssue.DraftStore, "legacy")
                }
                show = false
                current = session.legacyDraftOffer()
            }) { Text("取回草稿") }
        },
    )
}
