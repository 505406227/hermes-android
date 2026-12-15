package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
private fun <T : Any> ApprovalSetting(
    loadOrSave: suspend (T?) -> T?,
    content: @Composable (value: T, enabled: Boolean, choose: (T) -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var value by remember { mutableStateOf<T?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(revision) {
        error = ""
        busy = true
        try {
            value = loadOrSave(null)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = approvalFeedback(failure)
        } finally {
            busy = false
        }
    }
    val current = value
    if (current != null) {
        content(current, !busy && error.isEmpty()) { selected ->
            if (!busy && selected != current) {
                busy = true
                scope.launch {
                    try {
                        value = loadOrSave(selected)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = approvalFeedback(failure)
                    } finally {
                        busy = false
                    }
                }
            }
        }
    } else if (error.isEmpty()) {
        SettingsNoticeCard(
            text = "正在读取…",
            tone = HermesBadgeTone.Neutral,
        )
    }
    if (error.isNotEmpty()) {
        SettingsNoticeCard(text = error, tone = HermesBadgeTone.Warning)
        TextButton(onClick = { revision++ }, enabled = !busy) { Text("重新读取") }
    }
}

private fun approvalFeedback(failure: Exception) =
    if (failure is NativeGatewayRpcException && (failure.code in setOf(4003, -32601) || failure.reason == "method_not_found")) {
        "当前连接未开放这项审批设置"
    } else {
        botProfileFeedback(failure)
    }

@Composable
internal fun BotDefaultApproval(
    store: BotProfileStore,
    profile: String,
) {
    val scheme = MaterialTheme.colorScheme
    key(store, profile) {
        SettingsSectionHeader("Bot 默认审批")
        Text(
            text = "用于此 Bot 的私聊和群聊",
            modifier = Modifier.padding(start = 8.dp),
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        ApprovalSetting<BotApprovalMode>({ store.approvalMode(profile, it) }) { current, enabled, choose ->
            val modes = BotApprovalMode.entries
            SettingsSegmentedGroup(Modifier.selectableGroup()) {
                modes.forEachIndexed { index, mode ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = index, count = modes.size)
                            .heightIn(min = 52.dp)
                            .selectable(mode == current, enabled = enabled, role = Role.RadioButton) { choose(mode) }
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = mode == current, onClick = null, enabled = enabled)
                        Text(
                            text = mode.label,
                            color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
            }
        }
    }
}

internal fun canManageMemberLocalApproval(
    room: HostedGroupRoom,
    member: HostedGroupMember,
    authorizedProfiles: Set<String>?,
    directoryDenied: Boolean = false,
    directoryVerified: Boolean = true,
): Boolean {
    if (directoryDenied) return false
    if (!member.isLocal) return false
    val seated = room.members.firstOrNull { it.id == member.id } ?: return false
    if (!seated.isLocal || seated.profile != member.profile) return false
    if (authorizedProfiles != null) {
        return member.profile in authorizedProfiles
    }
    return !directoryVerified
}

internal suspend fun accessMemberApprovalMode(
    store: BotProfileStore,
    room: HostedGroupRoom,
    member: HostedGroupMember,
    desired: BotApprovalMode? = null,
): BotApprovalMode {
    val allowed =
        canManageMemberLocalApproval(
            room = room,
            member = member,
            authorizedProfiles = store.directory?.profiles?.toSet(),
            directoryDenied = store.directoryDenied,
            directoryVerified = store.directoryVerified,
        )
    if (!allowed) {
        throw NativeGatewayRpcException(4003, "permission_denied")
    }
    val seated =
        room.members.firstOrNull { it.id == member.id && it.isLocal && it.profile == member.profile }
            ?: throw NativeGatewayRpcException(4003, "permission_denied")
    return store.approvalMode(seated.profile, desired)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MemberApprovalSheet(
    store: BotProfileStore,
    room: HostedGroupRoom,
    member: HostedGroupMember,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val canManageLocal =
        canManageMemberLocalApproval(
            room = room,
            member = member,
            authorizedProfiles = store.directory?.profiles?.toSet(),
            directoryDenied = store.directoryDenied,
            directoryVerified = store.directoryVerified,
        )
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = scheme.surfaceContainer,
        dragHandle = { BottomSheetDefaults.DragHandle() },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index = 0, count = 1)
                        .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BotAvatar(
                    botKey = if (member.isLocal) member.profile else member.id,
                    bitmap = if (member.isLocal) store.avatars[member.profile] else null,
                    size = 52.dp,
                    isRemote = !member.isLocal,
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "${member.label} · 审批设置",
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.titleMediumEmphasized,
                    )
                    Text(
                        text = "@${member.handle} · ${room.name}",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            if (canManageLocal) {
                key(store, room.key, member.id, member.profile) {
                    SettingsSectionHeader("Bot 默认审批")
                    Text(
                        text = "用于此 Bot 的私聊和群聊",
                        modifier = Modifier.padding(start = 8.dp),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    ApprovalSetting<BotApprovalMode>({ accessMemberApprovalMode(store, room, member, it) }) { current, enabled, choose ->
                        val modes = BotApprovalMode.entries
                        SettingsSegmentedGroup(Modifier.selectableGroup()) {
                            modes.forEachIndexed { index, mode ->
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .hermesSegmentedCard(index = index, count = modes.size)
                                        .heightIn(min = 52.dp)
                                        .selectable(mode == current, enabled = enabled, role = Role.RadioButton) { choose(mode) }
                                        .padding(horizontal = 14.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(selected = mode == current, onClick = null, enabled = enabled)
                                    Text(
                                        text = mode.label,
                                        color = if (enabled) scheme.onSurface else scheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodyLarge,
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                SettingsNoticeCard(
                    text =
                        if (!member.isLocal) {
                            "此成员为远端或非本地席位，不支持在手机端修改本地 Bot 审批设置。"
                        } else {
                            "当前账号无权修改此本地 Bot 的审批设置。"
                        },
                    tone = if (!member.isLocal) HermesBadgeTone.Neutral else HermesBadgeTone.Warning,
                    iconRes = R.drawable.ic_info,
                )
            }
        }
    }
}
