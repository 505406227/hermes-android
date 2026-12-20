package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private class ShareChoice(
    val key: String,
    val title: String,
    val profile: String,
    val select: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SharedContentDestination(
    inbox: SharedContentInbox?,
    page: MobilePageDestination?,
    state: ChatState,
    store: ComposerAttachmentStore,
    rooms: List<HostedGroupRoom>,
    currentRoom: HostedGroupRoom?,
    canEdit: (SessionState) -> Boolean,
    canDisplayProfile: (String?) -> Boolean,
    canUseEntry: (DirectorySession) -> Boolean,
    newBot: String?,
    server: String?,
    onNew: (String, SharedContentBatch) -> Unit,
    onLocal: (SessionState, SharedContentBatch) -> Unit,
    onRemote: (DirectorySession, SharedContentBatch) -> Unit,
    onGroup: (HostedGroupRoom, SharedContentBatch) -> Unit,
    library: LibraryDraft? = null,
    cancelLibrary: () -> Unit = {},
) {
    val batch = page?.batch ?: library?.batch ?: inbox?.batches?.firstOrNull()
    val notice =
        when {
            page != null -> page.notice
            library != null -> library.notice
            else -> inbox?.notice
        }
    if (batch == null || !state.logged || !state.queueRestoreReady) {
        if (page == null && inbox != null && notice != null) {
            AlertDialog(
                onDismissRequest = inbox::dismissNotice,
                text = { Text(notice) },
                confirmButton = { TextButton(onClick = inbox::dismissNotice) { Text("知道了") } },
            )
        }
        return
    }
    val current = state.current
    val currentId = "current:${current.botProfile}:${current.key}:${current.hostedRoomKey.orEmpty()}"
    val newId = "new:$newBot"
    val recent =
        sessionSidebarItems(
            state,
            onLocal = { key ->
                val session = state.sessions[key] ?: state.composer.takeIf { it.key == key }
                if (session != null && canEdit(session)) onLocal(session, batch)
            },
            onRemote = { onRemote(it, batch) },
            canDisplayProfile = canDisplayProfile,
        )
    val choices =
        buildList<ShareChoice> {
            val currentProfile = current.botProfile
            if (currentProfile != null && canEdit(current)) {
                val label = currentRoom?.name ?: current.displayTitle.ifBlank { "新会话" }
                add(
                    ShareChoice(currentId, "当前 · $label", currentProfile) {
                        onLocal(current, batch)
                    },
                )
            }
            if (newBot != null && (current !== state.composer || current.botProfile != newBot || currentRoom != null)) {
                add(ShareChoice(newId, if (page == null) "新会话" else "新建私聊", newBot) { onNew(newBot, batch) })
            }
            for (row in recent) {
                if (row.selected || row.key == "local:${state.composer.key}" || row.cloudArchived) continue
                if (row.isExternalChannelItem() || row.hasUnknownSourceChannel()) continue
                val profile = row.resolvedProfileName() ?: continue
                val entry = row.directoryEntry
                val local =
                    when {
                        entry != null -> entry.findLocal(state.sessions.values)
                        row.key.startsWith("local:") -> state.sessions[row.key.removePrefix("local:")]
                        else ->
                            state.sessions.values.singleOrNull {
                                val id = it.sessionId
                                id != null && it.botProfile == profile && profileSessionKey(profile, id) in row.sessionIds
                            }
                    }
                if (local != null && !canEdit(local)) continue
                if (entry == null && local == null) continue
                if (entry != null && !canUseEntry(entry)) continue
                if (!canDisplayProfile(profile) || row.sessionIds.any { it.sessionProfile() != profile }) continue
                val key = "private:$profile:${entry?.storedSessionId ?: row.key}"
                add(ShareChoice(key, row.title, profile, row.onSelect))
            }
            for (group in rooms) {
                if (group.key == currentRoom?.key || group.members.isEmpty() || !canDisplayProfile(group.profile)) continue
                add(ShareChoice("group:${group.profile}:${group.key}", group.name, group.profile) { onGroup(group, batch) })
            }
        }
    var chosen by remember(inbox, batch.id) { mutableStateOf(if (library == null) currentId else "") }
    var query by remember(inbox, batch.id) { mutableStateOf("") }
    val matches =
        if (query.isBlank()) {
            choices
        } else {
            val search = query.trim()
            choices.filter { it.title.contains(search, true) || it.profile.contains(search, true) }
        }
    // Removing a chosen row, changing the Bot for new conversations or filtering the list cannot retarget a share.
    val selected = matches.singleOrNull { it.key == chosen }
    val dismiss: () -> Unit = page?.dismiss ?: if (library != null) cancelLibrary else ({ inbox?.discard(batch.id) })
    val title =
        when {
            page != null -> "将页面摘录加入私聊"
            library != null -> "将产物加入草稿"
            batch.attachments.isEmpty() -> "将文字加入草稿"
            batch.attachments.all { it.isImage } -> "将图片加入草稿"
            else -> "将 PDF 加入草稿"
        }
    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { HermesBottomSheetHandle() },
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.fillMaxWidth().imePadding().padding(horizontal = 20.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (server != null) Text(server, style = MaterialTheme.typography.bodySmall)
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 460.dp)) {
                item {
                    SharedContentPreviews(batch, store)
                    if (notice != null) Text(notice, color = LocalPalette.current.accent)
                    if (choices.size > 6 || query.isNotEmpty()) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            label = { Text("搜索会话或 Bot") },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        )
                    }
                    if (matches.isEmpty()) {
                        Text(
                            if (query.isBlank()) "暂时没有可用的会话，请确认连接和 Bot 权限。" else "没有匹配的会话",
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    }
                }
                items(matches, key = { it.key }) { row ->
                    ShareTargetRow(row, chosen == row.key) { if (library?.busy != true) chosen = row.key }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = dismiss) { Text("取消") }
                HermesButton(
                    text = if (library?.busy == true) "正在读取原件" else "加入草稿",
                    onClick = { selected?.select?.invoke() },
                    enabled = selected != null && library?.busy != true,
                    style = HermesButtonStyle.Primary,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun SharedContentPreviews(
    batch: SharedContentBatch,
    store: ComposerAttachmentStore,
) {
    val p = LocalPalette.current
    batch.importNotice?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    val processed = batch.attachments.filter { it.isImage && it.processedCopy }
    if (processed.isNotEmpty()) {
        Text("${processed.size} 张图片$PROCESSED_PHOTO_NOTICE", color = p.ink, style = MaterialTheme.typography.bodySmall)
    }
    if (batch.text.isNotBlank()) {
        Text(batch.text, Modifier.padding(bottom = 8.dp), color = p.ink, maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
    LazyRow(Modifier.padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(batch.attachments, key = { it.id }) { item ->
            if (item.isImage) {
                val uri = remember(store, item) { store.previewUri(item) }
                Column {
                    ComposerPicture(uri, 128, p, Modifier.size(54.dp).clip(RoundedCornerShape(8.dp)), ContentScale.Crop, item.name)
                    if (item.processedCopy) Text("处理副本", color = p.ink, style = MaterialTheme.typography.labelSmall)
                }
            } else {
                Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis, color = p.ink)
            }
        }
    }
}

@Composable
private fun ShareTargetRow(
    choice: ShareChoice,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick).heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null)
        Column {
            Text(choice.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(choice.profile, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}
