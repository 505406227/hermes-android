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
    cache: (() -> T?)? = null,
    accessible: Boolean = true,
    content: @Composable (value: T, enabled: Boolean, choose: (T) -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var value by remember { mutableStateOf<T?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(revision, accessible) {
        error = ""
        if (!accessible) return@LaunchedEffect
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
    val current = if (cache == null) value else cache()
    if (current != null) {
        content(current, accessible && !busy && error.isEmpty()) { selected ->
            if (accessible && !busy && selected != current) {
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
    } else if (accessible && error.isEmpty()) {
        SettingsProgress()
    }
    if (error.isNotEmpty()) {
        SettingsNoticeCard(text = error, tone = HermesBadgeTone.Warning)
        TextButton(onClick = { revision++ }, enabled = !busy) { Text("重试") }
    }
}

private fun approvalFeedback(failure: Exception) =
    if (failure is NativeGatewayRpcException && (failure.code == -32601 || failure.reason == "method_not_found")) {
        "此服务器不支持这项审批设置"
    } else {
        botProfileFeedback(failure)
    }

@Composable
internal fun BotDefaultApproval(
    store: BotProfileStore,
    profile: String,
) {
    val scheme = MaterialTheme.colorScheme
    val grant = store.avatarGrant(profile) ?: return
    key(store, profile, grant) {
        SettingsSectionHeader("Bot 默认审批")
        Text(
            text = "影响此 Bot 的私聊和群聊",
            modifier = Modifier.padding(start = 8.dp),
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        ApprovalSetting<BotApprovalMode>(
            loadOrSave = { requested ->
                if (requested == null) store.readApprovalIfStale(profile)
                else store.approvalMode(profile, requested, expectedGrant = grant)
            },
            cache = { store.cachedApproval(profile) },
            accessible = store.directoryVerified,
        ) { current, enabled, choose ->
            BotApprovalChoices(profile, current, enabled, choose)
        }
    }
}

@Composable
private fun BotApprovalChoices(
    profile: String,
    current: BotApprovalMode,
    enabled: Boolean,
    choose: (BotApprovalMode) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var pending by remember(profile, current, enabled) { mutableStateOf<BotApprovalMode?>(null) }
    val modes = BotApprovalMode.entries
    SettingsSegmentedGroup(Modifier.selectableGroup()) {
        modes.forEachIndexed { index, mode ->
            Row(
                Modifier.fillMaxWidth().hermesSegmentedCard(index, modes.size)
                    .heightIn(min = 52.dp)
                    .selectable(mode == current, enabled = enabled, role = Role.RadioButton) {
                        when (mode) {
                            current -> pending = null
                            BotApprovalMode.Manual -> { pending = null; choose(mode) }
                            else -> pending = mode
                        }
                    }.padding(horizontal = 14.dp, vertical = 6.dp),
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
    pending?.let { next ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("为 @$profile 启用${next.label}？") },
            text = {
                Text(
                    if (next == BotApprovalMode.Off) "此 Bot 的私聊和群聊将跳过常规审批。部分操作可能直接执行。设备权限和服务器限制仍有效。"
                    else "此 Bot 的私聊和群聊将使用智能审批。部分操作可能自动获批。设备权限和服务器限制仍有效。",
                )
            },
            confirmButton = {
                TextButton(onClick = { pending = null; choose(next) }, enabled = enabled) { Text("启用${next.label}") }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("取消") } },
        )
    }
}

internal class GroupSeatApproval(
    val member: HostedGroupMember,
    val owner: TaskOwner,
    val allowed: DeliveryPermission,
)

internal fun canManageMemberLocalApproval(
    room: HostedGroupRoom,
    member: HostedGroupMember,
    authorizedProfiles: Set<String>?,
    directoryDenied: Boolean = false,
    directoryVerified: Boolean = true,
): Boolean {
    if (directoryDenied) return false
    if (!member.isLocal) return false
    val seated = room.members.singleOrNull { it.id == member.id } ?: return false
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
    expectedGrant: Long? = null,
    retains: DeliveryPermission = { true },
): BotApprovalMode {
    val allowed =
        canManageMemberLocalApproval(
            room = room,
            member = member,
            authorizedProfiles = store.directory?.profiles?.toSet(),
            directoryDenied = store.directoryDenied,
            directoryVerified = store.directoryVerified,
        )
    if (!allowed || !retains()) {
        throw NativeGatewayRpcException(4003, "permission_denied")
    }
    val seated =
        room.members.firstOrNull { it.id == member.id && it.isLocal && it.profile == member.profile }
            ?: throw NativeGatewayRpcException(4003, "permission_denied")
    return store.approvalMode(seated.profile, desired, expectedGrant = expectedGrant, allowed = retains)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun MemberApprovalSheet(
    store: BotProfileStore,
    room: HostedGroupRoom,
    member: HostedGroupMember,
    grant: Long? = store.avatarGrant(member.profile),
    retains: DeliveryPermission = { true },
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
    GroupMemberPage("审批设置", onDismiss) {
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
                        text = member.label,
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
            if (canManageLocal && grant != null && retains()) {
                key(store, room.key, member.id, member.profile, grant) {
                    SettingsSectionHeader("Bot 默认审批")
                    Text(
                        text = "影响此 Bot 的私聊和群聊",
                        modifier = Modifier.padding(start = 8.dp),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    ApprovalSetting<BotApprovalMode>(
                        loadOrSave = { accessMemberApprovalMode(store, room, member, it, grant, retains) },
                        cache = { store.cachedApproval(member.profile) },
                        accessible = retains(),
                    ) { current, enabled, choose ->
                        BotApprovalChoices(member.profile, current, enabled, choose)
                    }
                    if (!store.directoryVerified) {
                        SettingsNoticeCard("请先刷新 Bot 列表，核对访问权限。")
                    }
                }
            } else {
                SettingsNoticeCard(
                    text =
                        if (!member.isLocal) {
                            "请在此成员所属的服务器上修改审批设置。"
                        } else {
                            "你没有权限修改此 Bot 的审批设置。"
                        },
                    tone = if (!member.isLocal) HermesBadgeTone.Neutral else HermesBadgeTone.Warning,
                    iconRes = R.drawable.ic_info,
                )
            }
    }
}
