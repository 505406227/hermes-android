package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun rememberInboxItems(
    state: ChatState,
    groups: HostedGroups,
    allowed: (String?) -> Boolean,
    isSessionDenied: (profile: String?, sessionId: String?) -> Boolean = { _, _ -> false },
): List<InboxItem> {
    val canRead by rememberUpdatedState(allowed)
    val sessionDenied by rememberUpdatedState(isSessionDenied)
    val items by remember(state, groups) {
        derivedStateOf {
            if (!state.logged) return@derivedStateOf emptyList()
            val sessions = (state.sessions.values + state.composer).distinctBy { it.key }
            buildList {
                addAll(privateInboxItems(sessions, state.directory, sessionDenied, canRead))
                for (room in groups.rooms.filter { canRead(it.profile) && groups.canReadRoom(it) }) {
                    val pending = groups.pending(room)
                    val awaitingSend =
                        pending?.accepted == false &&
                            sessions.none {
                                it.groupSending &&
                                    (
                                        it.hostedRoomKey == room.key ||
                                            (it === state.composer && groups.roomForDraft(it.composerSlot)?.key == room.key)
                                    )
                            }
                    addAll(groupInboxItems(room, groups.history(room).actions, pending?.delivery?.takeIf { awaitingSend }))
                }
            }
        }
    }
    return items
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun PendingGroupBanner(
    groups: List<InboxTarget.Group>,
    onOpen: () -> Unit,
) {
    val first = groups.firstOrNull() ?: return
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(scheme.secondaryContainer)
            .heightIn(min = 48.dp)
            .clickable(onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_inbox),
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = scheme.onSecondaryContainer,
        )
        Text(
            text = "群聊待处理 · ${groups.size}",
            color = scheme.onSecondaryContainer,
            style = MaterialTheme.typography.labelLargeEmphasized.tabular(),
        )
        Text(
            text = first.room.name,
            modifier = Modifier.weight(1f),
            color = scheme.onSecondaryContainer.copy(alpha = 0.85f),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = scheme.onSecondaryContainer.copy(alpha = 0.75f),
        )
    }
}

@Composable
internal fun StandardModeRequest(
    message: String,
    onCancel: () -> Unit,
    onContinue: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("在标准模式中查看") },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onContinue) { Text("切回标准并继续") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ActionInboxDialog(
    p: Palette,
    items: List<InboxItem>,
    onSelect: (InboxTarget) -> Unit,
    onDismiss: () -> Unit,
    results: List<TaskResult> = emptyList(),
    onResult: (TaskResult) -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_inbox),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = scheme.primary,
                )
                Text(if (results.isEmpty()) "待我处理" else "收件箱", color = scheme.onSurface)
            }
        },
        text = {
            if (items.isEmpty() && results.isEmpty()) {
                SettingsNoticeCard(
                    text = "目前没有待处理事项",
                    tone = HermesBadgeTone.Neutral,
                    iconRes = R.drawable.ic_inbox,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
                ) {
                    if (results.isNotEmpty()) {
                        item(key = "results-header") {
                            SettingsSectionHeader("任务结果")
                        }
                        itemsIndexed(results, key = { _, row -> row.key }) { index, result ->
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = index, count = results.size)
                                    .clickable { onResult(result) }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                HermesTonalBadge(
                                    text = listOfNotNull("未读".takeIf { result.unread }, result.displayLabel).joinToString(" · "),
                                    tone = if (result.unread) HermesBadgeTone.Primary else HermesBadgeTone.Secondary,
                                    tabular = false,
                                )
                                Text(
                                    text = result.source.title,
                                    color = scheme.onSurface,
                                    style = MaterialTheme.typography.titleSmallEmphasized,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = resultTime(result.occurred),
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall.tabular(),
                                )
                            }
                        }
                        if (items.isNotEmpty()) {
                            item(key = "inbox-header") {
                                SettingsSectionHeader("待我处理")
                            }
                        }
                    }
                    itemsIndexed(items) { index, item ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = index, count = items.size)
                                .clickable { onSelect(item.target) }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            HermesTonalBadge(
                                text = item.label,
                                tone = HermesBadgeTone.Warning,
                                tabular = false,
                            )
                            Text(
                                text = item.source,
                                color = scheme.onSurface,
                                style = MaterialTheme.typography.titleSmallEmphasized,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (item.detail.isNotBlank()) {
                                Text(
                                    text = item.detail,
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        containerColor = scheme.surfaceContainerHigh,
    )
}
