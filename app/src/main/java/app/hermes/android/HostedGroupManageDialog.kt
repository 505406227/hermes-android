package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Saved & signed-in HTTPS peer server candidate for in-memory cross-host group pairing.
 * Never carries credentials or peer invite tokens.
 */
@Immutable
internal data class PeerServerTargetOption(
    val originKey: String,
    val displayName: String,
    val signedIn: Boolean = true,
)

@Immutable
internal data class PeerGroupLinkUiState(
    val showPeerSection: Boolean = false,
    val canPairInMemory: Boolean = false,
    val canRevokePeer: Boolean = false,
    val eligiblePeerServers: List<PeerServerTargetOption> = emptyList(),
    val peerRoutes: List<Pair<String, String>> = emptyList(),
    val readOnlyNotice: String? = null,
)

internal fun formatPeerRouteStatus(rawStatus: String): Pair<String, HermesBadgeTone> =
    when (rawStatus.trim().lowercase()) {
        "connected", "ready", "online", "active", "ok" -> "已连接" to HermesBadgeTone.Success
        "connecting", "pending", "syncing", "linking" -> "连接中" to HermesBadgeTone.Waiting
        "disconnected", "offline", "revoked", "error", "failed", "unreachable" -> "未连接" to HermesBadgeTone.Danger
        else -> "远程" to HermesBadgeTone.Neutral
    }

internal fun resolveMemberPeerRouteStatus(
    member: HostedGroupMember,
    peerLinkStatus: GroupPeerLinkStatus?,
): String? {
    val routes = peerLinkStatus?.peerRoutes.orEmpty()
    if (routes.isEmpty()) return null
    return routes
        .firstOrNull { (id, _) ->
            id == member.id || id == member.handle || (member.profile.isNotBlank() && id == member.profile)
        }?.second
}

internal fun resolvePeerGroupLinkUiState(
    peerLinkStatus: GroupPeerLinkStatus?,
    savedSignedInServers: List<PeerServerTargetOption> = emptyList(),
    currentServerOriginKey: String? = null,
    hasPairHandler: Boolean = false,
    hasRevokeHandler: Boolean = false,
): PeerGroupLinkUiState {
    if (peerLinkStatus == null) return PeerGroupLinkUiState()
    val routes = peerLinkStatus.peerRoutes.filter { it.first.isNotBlank() }
    val showSection = peerLinkStatus.enabled || routes.isNotEmpty()
    if (!showSection) return PeerGroupLinkUiState()

    val validSignedIn =
        savedSignedInServers
            .filter { option ->
                option.signedIn && parseDashboardServer(option.originKey) is DashboardServerInput.Valid
            }.distinctBy { it.originKey }
    val normalizedCurrent =
        currentServerOriginKey?.let { key ->
            (parseDashboardServer(key) as? DashboardServerInput.Valid)?.server?.originKey ?: key
        }
    val eligible =
        validSignedIn.filter { option ->
            val normalized = (parseDashboardServer(option.originKey) as? DashboardServerInput.Valid)?.server?.originKey ?: option.originKey
            normalizedCurrent == null || normalized != normalizedCurrent
        }
    val hasTwoSignedInServers = validSignedIn.size >= 2
    val canPair = peerLinkStatus.enabled && hasPairHandler && hasTwoSignedInServers && eligible.isNotEmpty()
    val canRevoke = peerLinkStatus.enabled && hasRevokeHandler && routes.isNotEmpty()
    val readOnlyNotice =
        when {
            !peerLinkStatus.enabled && !peerLinkStatus.reason.isNullOrBlank() -> peerLinkStatus.reason
            peerLinkStatus.enabled && !hasTwoSignedInServers -> "本机已登录至少 2 台 HTTPS 服务器后，可在此直接内存配对跨机成员。"
            else -> null
        }
    return PeerGroupLinkUiState(
        showPeerSection = true,
        canPairInMemory = canPair,
        canRevokePeer = canRevoke,
        eligiblePeerServers = if (canPair) eligible else emptyList(),
        peerRoutes = routes,
        readOnlyNotice = readOnlyNotice,
    )
}

@Immutable
internal data class HostedGroupManageUiState(
    val showRename: Boolean,
    val showManageMembers: Boolean,
    val enableManageMembers: Boolean,
    val manageMembersSubtitle: String,
    val showEditContext: Boolean,
    val showContinue: Boolean,
    val showStop: Boolean,
    val showDisband: Boolean,
    val peerLink: PeerGroupLinkUiState = PeerGroupLinkUiState(),
) {
    val hasAnyAction: Boolean
        get() =
            showRename ||
                showManageMembers ||
                showEditContext ||
                showContinue ||
                showStop ||
                showDisband ||
                peerLink.showPeerSection
}

internal fun resolveHostedGroupManageUiState(
    capabilities: HostedGroupManageCapabilities,
    working: Boolean,
    bounded: HostedGroupBoundedState? = null,
    memberEditState: HostedGroupMemberEditState? = null,
    hasRenameHandler: Boolean = false,
    hasManageMembersHandler: Boolean = false,
    hasEditContextHandler: Boolean = false,
    hasContinueHandler: Boolean = false,
    hasStopHandler: Boolean = false,
    hasDisbandHandler: Boolean = false,
    peerLinkStatus: GroupPeerLinkStatus? = null,
    savedSignedInServers: List<PeerServerTargetOption> = emptyList(),
    currentServerOriginKey: String? = null,
    hasPairPeerHandler: Boolean = false,
    hasRevokePeerHandler: Boolean = false,
): HostedGroupManageUiState {
    val showManageMembers = capabilities.canUpdateMembers && hasManageMembersHandler
    val hasPeerMembers = memberEditState?.hasPeerOrUnknownMembers == true
    val roomIdle = !working && (memberEditState?.idle != false)
    val revisionReady = memberEditState == null || (memberEditState.roomRevision != null && memberEditState.roomRevision >= 0L)
    val enableManageMembers = showManageMembers && !hasPeerMembers && roomIdle && revisionReady
    val manageMembersSubtitle =
        when {
            hasPeerMembers -> "群内含非本地席位，暂不支持在手机端增删成员"
            !roomIdle -> "群成员正在发言或有待办，空闲后可调整成员"
            !revisionReady -> "群状态版本未就绪，请刷新后重试"
            else -> "增删本群成员（需 2~6 位本地席位）"
        }
    val showContinue =
        capabilities.canContinue &&
            hasContinueHandler &&
            !working &&
            bounded != null &&
            bounded.canContinue &&
            bounded.discussionEventId.isNotBlank()
    val peerLink =
        resolvePeerGroupLinkUiState(
            peerLinkStatus = peerLinkStatus,
            savedSignedInServers = savedSignedInServers,
            currentServerOriginKey = currentServerOriginKey,
            hasPairHandler = hasPairPeerHandler,
            hasRevokeHandler = hasRevokePeerHandler,
        )
    return HostedGroupManageUiState(
        showRename = capabilities.canRename && hasRenameHandler,
        showManageMembers = showManageMembers,
        enableManageMembers = enableManageMembers,
        manageMembersSubtitle = manageMembersSubtitle,
        showEditContext = capabilities.canEditContext && hasEditContextHandler,
        showContinue = showContinue,
        showStop = capabilities.canStop && working && hasStopHandler,
        showDisband = capabilities.canDisband && hasDisbandHandler,
        peerLink = peerLink,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HostedGroupManageDialog(
    roomName: String,
    capabilities: HostedGroupManageCapabilities,
    working: Boolean = false,
    busy: Boolean = false,
    error: String? = null,
    onRename: (suspend (String) -> Result<Unit>)? = null,
    onStop: (suspend () -> Result<Unit>)? = null,
    onDisband: (suspend () -> Result<Unit>)? = null,
    bounded: HostedGroupBoundedState? = null,
    memberEditState: HostedGroupMemberEditState? = null,
    roomContext: HostedGroupRoomContext? = null,
    onManageMembers: (() -> Unit)? = null,
    onEditContext: (() -> Unit)? = null,
    onContinueDiscussion: (suspend (String) -> Result<Unit>)? = null,
    peerLinkStatus: GroupPeerLinkStatus? = null,
    savedSignedInServers: List<PeerServerTargetOption> = emptyList(),
    currentServerOriginKey: String? = null,
    onPairPeerServer: (suspend (targetOriginKey: String) -> Result<Unit>)? = null,
    onRevokePeerRoute: (suspend (memberId: String) -> Result<Unit>)? = null,
    onDismiss: () -> Unit,
) {
    val uiState =
        remember(
            capabilities,
            working,
            bounded,
            memberEditState,
            onRename,
            onManageMembers,
            onEditContext,
            onContinueDiscussion,
            onStop,
            onDisband,
            peerLinkStatus,
            savedSignedInServers,
            currentServerOriginKey,
            onPairPeerServer,
            onRevokePeerRoute,
        ) {
            resolveHostedGroupManageUiState(
                capabilities = capabilities,
                working = working,
                bounded = bounded,
                memberEditState = memberEditState,
                hasRenameHandler = onRename != null,
                hasManageMembersHandler = onManageMembers != null,
                hasEditContextHandler = onEditContext != null,
                hasContinueHandler = onContinueDiscussion != null,
                hasStopHandler = onStop != null,
                hasDisbandHandler = onDisband != null,
                peerLinkStatus = peerLinkStatus,
                savedSignedInServers = savedSignedInServers,
                currentServerOriginKey = currentServerOriginKey,
                hasPairPeerHandler = onPairPeerServer != null,
                hasRevokePeerHandler = onRevokePeerRoute != null,
            )
        }
    val renameAction = onRename?.takeIf { uiState.showRename }
    val stopAction = onStop?.takeIf { uiState.showStop }
    val disbandAction = onDisband?.takeIf { uiState.showDisband }
    val continueAction =
        if (uiState.showContinue && onContinueDiscussion != null && bounded != null) {
            suspend { onContinueDiscussion(bounded.discussionEventId) }
        } else {
            null
        }
    val scope = rememberCoroutineScope()
    var nameDraft by rememberSaveable(roomName) { mutableStateOf(roomName) }
    var localBusy by remember { mutableStateOf(false) }
    var localError by remember(roomName) { mutableStateOf<String?>(null) }
    var confirmStop by remember { mutableStateOf(false) }
    var confirmDisband by remember { mutableStateOf(false) }
    var confirmRevokePeerId by remember { mutableStateOf<String?>(null) }
    val isBusy = busy || localBusy
    val shownError = error?.takeIf { it.isNotBlank() } ?: localError
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    fun runAction(
        fallbackError: String,
        action: suspend () -> Result<Unit>,
    ) {
        if (isBusy) return
        localBusy = true
        localError = null
        scope.launch {
            try {
                action().fold(
                    onSuccess = { onDismiss() },
                    onFailure = { failure ->
                        localError = failure.message?.takeIf { it.isNotBlank() } ?: fallbackError
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                localError = failure.message?.takeIf { it.isNotBlank() } ?: fallbackError
            } finally {
                localBusy = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isBusy) onDismiss() },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = roomName.ifBlank { "群聊管理" },
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.titleLargeEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "群聊管理",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (working) {
                    HermesTonalBadge(text = "成员工作中", tone = HermesBadgeTone.Waiting, tabular = false)
                }
            }

            if (shownError != null) {
                SettingsNoticeCard(text = shownError, tone = HermesBadgeTone.Danger)
            }

            if (!uiState.hasAnyAction) {
                SettingsNoticeCard(
                    text = "当前群聊没有可执行的管理操作。",
                    tone = HermesBadgeTone.Neutral,
                )
            }

            if (renameAction != null) {
                val trimmed = nameDraft.trim()
                val renameChanged = trimmed.isNotEmpty() && trimmed != roomName.trim()
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = 0, count = 1)
                            .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_edit),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = scheme.primary,
                        )
                        Text(
                            text = "重命名群聊",
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.titleMediumEmphasized,
                        )
                    }
                    OutlinedTextField(
                        value = nameDraft,
                        onValueChange = {
                            nameDraft = it
                            localError = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isBusy,
                        singleLine = true,
                        label = { Text("群聊名称") },
                        shape = MaterialTheme.shapes.medium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        FilledTonalButton(
                            enabled = !isBusy && renameChanged,
                            onClick = {
                                runAction("群聊重命名失败，请稍后核对后重试") { renameAction(trimmed) }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(if (isBusy) "正在保存…" else "保存名称")
                        }
                    }
                }
            }

            val v1ActionCount =
                (if (uiState.showManageMembers) 1 else 0) +
                    (if (uiState.showEditContext) 1 else 0) +
                    (if (continueAction != null) 1 else 0)
            if (v1ActionCount > 0) {
                var v1Index = 0
                SettingsSegmentedGroup {
                    if (uiState.showManageMembers && onManageMembers != null) {
                        ProfileSettingsRow(
                            title = "管理群成员",
                            value = uiState.manageMembersSubtitle,
                            enabled = !isBusy && uiState.enableManageMembers,
                            iconRes = R.drawable.ic_group,
                            index = v1Index++,
                            count = v1ActionCount,
                        ) {
                            onDismiss()
                            onManageMembers()
                        }
                    }
                    if (uiState.showEditContext && onEditContext != null) {
                        val contextSubtitle =
                            roomContext?.purpose?.trim()?.takeIf { it.isNotEmpty() }
                                ?: "设置本群讨论目标、共享笔记与路由模式"
                        ProfileSettingsRow(
                            title = "房间目标与共享笔记",
                            value = contextSubtitle,
                            enabled = !isBusy,
                            iconRes = R.drawable.ic_info,
                            index = v1Index++,
                            count = v1ActionCount,
                        ) {
                            onDismiss()
                            onEditContext()
                        }
                    }
                    if (continueAction != null) {
                        ProfileSettingsRow(
                            title = "继续讨论",
                            value = "本轮讨论已达上限，追加讨论轮次让成员继续回复",
                            enabled = !isBusy,
                            iconRes = R.drawable.ic_refresh,
                            index = v1Index,
                            count = v1ActionCount,
                        ) {
                            runAction("继续讨论失败，请刷新群状态后重试", continueAction)
                        }
                    }
                }
            }

            if (uiState.peerLink.showPeerSection) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = 0, count = 1)
                            .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppIcon(name = AppIconName.Server, size = 18.dp, tint = scheme.primary)
                        Text(
                            text = "跨机协同",
                            modifier = Modifier.weight(1f),
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.titleMediumEmphasized,
                        )
                        HermesTonalBadge(
                            text = if (peerLinkStatus?.enabled == true) "已开启" else "只读",
                            tone = if (peerLinkStatus?.enabled == true) HermesBadgeTone.Success else HermesBadgeTone.Neutral,
                            tabular = false,
                        )
                    }

                    if (uiState.peerLink.peerRoutes.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            uiState.peerLink.peerRoutes.forEach { (memberId, status) ->
                                val (statusText, tone) = formatPeerRouteStatus(status)
                                Row(
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    BotAvatar(
                                        botKey = memberId,
                                        size = 28.dp,
                                        isRemote = true,
                                    )
                                    Text(
                                        text = memberId,
                                        modifier = Modifier.weight(1f),
                                        color = scheme.onSurface,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    HermesTonalBadge(text = "远程", tone = HermesBadgeTone.Primary, tabular = false)
                                    HermesTonalBadge(text = statusText, tone = tone, tabular = false)
                                    if (uiState.peerLink.canRevokePeer && onRevokePeerRoute != null) {
                                        HermesButton(
                                            text = "移除",
                                            style = HermesButtonStyle.Text,
                                            destructive = true,
                                            enabled = !isBusy,
                                            onClick = { confirmRevokePeerId = memberId },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (uiState.peerLink.canPairInMemory && onPairPeerServer != null) {
                        Text(
                            text = "连接另一台已保存服务器（本机内存自动配对）",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            uiState.peerLink.eligiblePeerServers.forEach { targetServer ->
                                HermesListRow(
                                    title = targetServer.displayName,
                                    subtitle = "已登录 HTTPS 服务器",
                                    icon = AppIconName.Cloud,
                                    enabled = !isBusy,
                                    trailingContent = {
                                        HermesButton(
                                            text = "配对",
                                            style = HermesButtonStyle.Tonal,
                                            enabled = !isBusy,
                                            onClick = {
                                                runAction("跨机配对失败，请确认双方服务在线后重试") {
                                                    onPairPeerServer(targetServer.originKey)
                                                }
                                            },
                                        )
                                    },
                                )
                            }
                        }
                    } else if (!uiState.peerLink.readOnlyNotice.isNullOrBlank()) {
                        SettingsNoticeCard(
                            text = uiState.peerLink.readOnlyNotice,
                            tone = HermesBadgeTone.Neutral,
                            iconRes = R.drawable.ic_info,
                        )
                    }
                }
            }

            if (stopAction != null || disbandAction != null) {
                val actionCount = (if (stopAction != null) 1 else 0) + (if (disbandAction != null) 1 else 0)
                var nextIndex = 0
                SettingsSegmentedGroup {
                    if (stopAction != null) {
                        ProfileSettingsRow(
                            title = "停止整群工作",
                            value = "中断当前正在运行的群成员工作，保留已产生的消息",
                            enabled = !isBusy,
                            iconRes = R.drawable.ic_stop,
                            index = nextIndex++,
                            count = actionCount,
                        ) { confirmStop = true }
                    }
                    if (disbandAction != null) {
                        ProfileSettingsRow(
                            title = "解散群聊",
                            value = "结束此群聊，影响所有群成员且无法一键恢复",
                            enabled = !isBusy,
                            iconRes = R.drawable.ic_delete,
                            index = nextIndex,
                            count = actionCount,
                            destructive = true,
                        ) { confirmDisband = true }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(
                    enabled = !isBusy,
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("关闭") }
            }
        }
    }

    if (confirmStop && stopAction != null) {
        AlertDialog(
            onDismissRequest = { if (!isBusy) confirmStop = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("停止整群工作？") },
            text = {
                Text(
                    "确认后将立即中断「$roomName」内所有正在执行的群成员工作。已发出的消息会保留，未完成的回复不会继续。",
                    color = scheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "取消",
                        onClick = { confirmStop = false },
                        style = HermesButtonStyle.Tonal,
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = "确认停止",
                        onClick = {
                            confirmStop = false
                            runAction("停止整群工作失败，请刷新群状态后重试") { stopAction() }
                        },
                        style = HermesButtonStyle.Danger,
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f),
                    )
                }
            },
        )
    }

    confirmRevokePeerId?.let { peerId ->
        val revokeAction = onRevokePeerRoute
        if (revokeAction != null) {
            AlertDialog(
                onDismissRequest = { if (!isBusy) confirmRevokePeerId = null },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                title = { Text("移除跨机成员？") },
                text = {
                    Text(
                        "确认后将撤销远程节点「$peerId」与本群的跨机连接，对方将不再收到本群新消息。",
                        color = scheme.onSurfaceVariant,
                    )
                },
                confirmButton = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HermesButton(
                            text = "取消",
                            onClick = { confirmRevokePeerId = null },
                            style = HermesButtonStyle.Tonal,
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f),
                        )
                        HermesButton(
                            text = "确认移除",
                            onClick = {
                                confirmRevokePeerId = null
                                runAction("移除跨机成员失败，请稍后重试") { revokeAction(peerId) }
                            },
                            style = HermesButtonStyle.Danger,
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f),
                        )
                    }
                },
            )
        }
    }

    if (confirmDisband && disbandAction != null) {
        AlertDialog(
            onDismissRequest = { if (!isBusy) confirmDisband = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("解散群聊「$roomName」？") },
            text = {
                Text(
                    "解散群聊会影响此群的所有成员，后续无法继续在此群发言，且无法一键恢复。确定要解散吗？",
                    color = scheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "取消",
                        onClick = { confirmDisband = false },
                        style = HermesButtonStyle.Tonal,
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = "确认解散",
                        onClick = {
                            confirmDisband = false
                            runAction("解散群聊失败，请刷新群状态后重试") { disbandAction() }
                        },
                        style = HermesButtonStyle.Danger,
                        enabled = !isBusy,
                        modifier = Modifier.weight(1f),
                    )
                }
            },
        )
    }
}
