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
    if (!canPair && routes.isEmpty()) return PeerGroupLinkUiState()
    return PeerGroupLinkUiState(
        showPeerSection = true,
        canPairInMemory = canPair,
        canRevokePeer = canRevoke,
        eligiblePeerServers = if (canPair) eligible else emptyList(),
        peerRoutes = routes,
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
            hasPeerMembers -> "有远程成员，暂时不能调整成员"
            !roomIdle -> "讨论结束后可调整成员"
            !revisionReady -> "暂时不能调整成员"
            else -> ""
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
                        localError = failure.groupActionNotice(fallbackError)
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                localError = failure.groupActionNotice(fallbackError)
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
                    text = "这个群目前只可查看",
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
                                runAction("未能修改群名，请重试") { renameAction(trimmed) }
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("保存")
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
                            onManageMembers()
                        }
                    }
                    if (uiState.showEditContext && onEditContext != null) {
                        ProfileSettingsRow(
                            title = "群目标与共享笔记",
                            value = roomContext?.purpose?.trim().orEmpty(),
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
                            enabled = !isBusy,
                            iconRes = R.drawable.ic_refresh,
                            index = v1Index,
                            count = v1ActionCount,
                        ) {
                            runAction("暂时无法继续讨论", continueAction)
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
                            text = "远程成员",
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
                            text = "连接其他服务器",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            uiState.peerLink.eligiblePeerServers.forEach { targetServer ->
                                HermesListRow(
                                    title = targetServer.displayName,
                                    icon = AppIconName.Cloud,
                                    enabled = !isBusy,
                                    trailingContent = {
                                        HermesButton(
                                            text = "配对",
                                            style = HermesButtonStyle.Tonal,
                                            enabled = !isBusy,
                                            onClick = {
                                                runAction("请确认两台服务器都在线") {
                                                    onPairPeerServer(targetServer.originKey)
                                                }
                                            },
                                        )
                                    },
                                )
                            }
                        }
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
                            enabled = !isBusy,
                            iconRes = R.drawable.ic_stop,
                            index = nextIndex++,
                            count = actionCount,
                        ) { confirmStop = true }
                    }
                    if (disbandAction != null) {
                        ProfileSettingsRow(
                            title = "解散群聊",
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
                    "「$roomName」的所有成员都会停止，已发出的消息会保留。",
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
                            runAction("还不确定是否已停止，请查看群消息") { stopAction() }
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
                title = { Text("移除远程成员？") },
                text = {
                    Text(
                        "「$peerId」将不再收到本群新消息。",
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
                                runAction("未能移除成员，请重试") { revokeAction(peerId) }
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
                    "解散后无法恢复，所有成员都将无法再发言。",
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
                            runAction("还不确定是否已解散，请查看群聊列表") { disbandAction() }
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
