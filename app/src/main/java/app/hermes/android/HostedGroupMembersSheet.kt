package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal const val GROUP_MIN_MEMBERS: Int = 2
internal const val GROUP_MAX_MEMBERS: Int = 6

@Immutable
internal data class HostedGroupMemberUpdateDraft(
    val members: List<HostedGroupMember>,
    val leadMemberId: String? = null,
    val leadChanged: Boolean = false,
)

@Immutable
internal data class HostedGroupMemberEditValidation(
    val canEditRoom: Boolean,
    val canSubmit: Boolean,
    val addedProfiles: List<String>,
    val removedProfiles: List<String>,
    val leadRemovalBlocked: Boolean,
    val blockingReason: String? = null,
)

internal fun buildUpdatedGroupMembers(
    currentMembers: List<HostedGroupMember>,
    selectedProfiles: List<String>,
    labels: Map<String, String> = emptyMap(),
): List<HostedGroupMember> {
    val existingByProfile = currentMembers.associateBy { it.profile }
    val normalizedSelected = selectedProfiles.distinct().filter { it.isNotBlank() }
    val usedHandles = mutableSetOf("all", "everyone")
    for (profile in normalizedSelected) {
        existingByProfile[profile]?.let { usedHandles.add(it.handle.lowercase()) }
    }
    return normalizedSelected.map { profile ->
        existingByProfile[profile] ?: run {
            var handle = profile
            while (!usedHandles.add(handle.lowercase())) {
                handle = "bot-$handle"
            }
            val rawLabel = labels[profile]?.trim().orEmpty().ifBlank { profile }
            val end = rawLabel.offsetByCodePoints(0, minOf(200, rawLabel.codePointCount(0, rawLabel.length)))
            HostedGroupMember(
                profile = profile,
                id = profile,
                handle = handle,
                label = rawLabel.substring(0, end),
            )
        }
    }
}

internal fun validateGroupMemberEdit(
    state: HostedGroupMemberEditState,
    selectedProfiles: List<String>,
    selectedLeadMemberId: String? = state.leadMemberId,
    canChangeLead: Boolean = true,
    contextLoaded: Boolean = true,
): HostedGroupMemberEditValidation {
    val seatable = state.seatableProfiles.filter(nativeProfileName::matches).distinct()
    val seatableSet = seatable.toSet()
    val currentProfiles = state.currentMembers.map { it.profile }.distinct()
    val currentSet = currentProfiles.toSet()
    val normalizedSelected = selectedProfiles.distinct()
    val selectedSet = normalizedSelected.toSet()
    val added = normalizedSelected.filter { it !in currentSet }
    val removed = currentProfiles.filter { it !in selectedSet }

    val revisionValid = state.roomRevision != null && state.roomRevision >= 0L
    val roomBlocking =
        when {
            state.hasPeerOrUnknownMembers -> "群内包含非本地或未识别席位，暂不支持在手机端增删成员。"
            !contextLoaded -> "尚未完整读取房间上下文与领衔成员信息，请先刷新后再调整成员。"
            !state.idle -> "群成员正在发言或有待办，空闲后可调整成员。"
            !revisionValid -> "当前群聊状态版本未就绪，请刷新后再调整成员。"
            else -> null
        }

    val currentLeadMember =
        state.leadMemberId?.takeIf { it.isNotBlank() }?.let { id ->
            state.currentMembers.find { it.id == id }
        }
    val effectiveLeadId = selectedLeadMemberId?.takeIf { it.isNotBlank() }
    val selectedMembersPreview = buildUpdatedGroupMembers(state.currentMembers, normalizedSelected)
    val selectedMemberIds = selectedMembersPreview.map { it.id }.toSet()

    val leadChanged =
        state.leadMemberId?.takeIf { it.isNotBlank() } != effectiveLeadId
    val leadRemovalBlocked =
        when {
            currentLeadMember != null &&
                currentLeadMember.profile !in selectedSet &&
                (effectiveLeadId == null || effectiveLeadId == currentLeadMember.id || effectiveLeadId !in selectedMemberIds) -> true
            effectiveLeadId != null && effectiveLeadId !in selectedMemberIds -> true
            else -> false
        }

    val selectionBlocking =
        when {
            roomBlocking != null -> roomBlocking
            normalizedSelected.any { it !in seatableSet } -> "仅可选择当前群主允许的本地席位成员。"
            normalizedSelected.size !in GROUP_MIN_MEMBERS..GROUP_MAX_MEMBERS ->
                "请选择 $GROUP_MIN_MEMBERS 至 $GROUP_MAX_MEMBERS 位本地席位成员。"
            leadRemovalBlocked -> "请先更换领衔成员后再移出当前领衔成员。"
            leadChanged && !canChangeLead -> "当前无法更换领衔成员，请保留原领衔成员。"
            else -> null
        }

    val hasChanges = added.isNotEmpty() || removed.isNotEmpty() || leadChanged
    return HostedGroupMemberEditValidation(
        canEditRoom = roomBlocking == null,
        canSubmit = selectionBlocking == null && hasChanges,
        addedProfiles = added,
        removedProfiles = removed,
        leadRemovalBlocked = leadRemovalBlocked,
        blockingReason = selectionBlocking,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun HostedGroupMembersSheet(
    roomName: String,
    state: HostedGroupMemberEditState,
    profileLabels: Map<String, String> = emptyMap(),
    canChangeLead: Boolean = true,
    busy: Boolean = false,
    error: String? = null,
    contextLoaded: Boolean = true,
    onSave: suspend (HostedGroupMemberUpdateDraft) -> Result<Unit>,
    onDismiss: () -> Unit,
    peerLinkStatus: GroupPeerLinkStatus? = null,
) {
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val seatable =
        remember(state.seatableProfiles) {
            state.seatableProfiles.filter(nativeProfileName::matches).distinct()
        }
    val initialSelected =
        remember(state.currentMembers) {
            state.currentMembers
                .filter { it.isLocal }
                .map { it.profile }
                .distinct()
        }
    val remoteMembers =
        remember(state.currentMembers) {
            state.currentMembers.filter { !it.isLocal }
        }
    val displayProfiles =
        remember(seatable, initialSelected) {
            (seatable + initialSelected).distinct()
        }

    var selectedProfiles by remember(state) { mutableStateOf(initialSelected) }
    var selectedLeadId by remember(state) { mutableStateOf(state.leadMemberId?.takeIf { it.isNotBlank() }) }
    var localBusy by remember { mutableStateOf(false) }
    var localError by remember(state) { mutableStateOf<String?>(null) }

    val isBusy = busy || localBusy
    val validation =
        remember(state, selectedProfiles, selectedLeadId, canChangeLead, contextLoaded) {
            validateGroupMemberEdit(
                state = state,
                selectedProfiles = selectedProfiles,
                selectedLeadMemberId = selectedLeadId,
                canChangeLead = canChangeLead,
                contextLoaded = contextLoaded,
            )
        }
    val updatedMembers =
        remember(state.currentMembers, selectedProfiles, profileLabels) {
            buildUpdatedGroupMembers(state.currentMembers, selectedProfiles, profileLabels)
        }
    val existingByProfile = remember(state.currentMembers) { state.currentMembers.associateBy { it.profile } }

    fun displayNameFor(profile: String): String =
        profileLabels[profile]?.takeIf { it.isNotBlank() }
            ?: existingByProfile[profile]?.label?.takeIf { it.isNotBlank() }
            ?: profile

    fun submit() {
        if (isBusy || !validation.canSubmit) return
        val draft =
            HostedGroupMemberUpdateDraft(
                members = updatedMembers,
                leadMemberId = selectedLeadId,
                leadChanged = state.leadMemberId?.takeIf { it.isNotBlank() } != selectedLeadId,
            )
        localBusy = true
        localError = null
        scope.launch {
            try {
                onSave(draft).fold(
                    onSuccess = { onDismiss() },
                    onFailure = { failure ->
                        localError = failure.message?.takeIf { it.isNotBlank() } ?: "保存群成员失败，请刷新群状态后重试"
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                localError = failure.message?.takeIf { it.isNotBlank() } ?: "保存群成员失败，请刷新群状态后重试"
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
                    .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "管理群成员",
                    color = scheme.onSurface,
                    style = typography.titleLargeEmphasized,
                )
                if (roomName.isNotBlank()) {
                    Text(
                        text = roomName,
                        color = scheme.onSurfaceVariant,
                        style = typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val shownError = error?.takeIf { it.isNotBlank() } ?: localError
            if (shownError != null) {
                SettingsNoticeCard(text = shownError, tone = HermesBadgeTone.Danger)
            }

            if (!validation.canEditRoom && validation.blockingReason != null) {
                SettingsNoticeCard(
                    text = validation.blockingReason,
                    tone = HermesBadgeTone.Secondary,
                    iconRes = R.drawable.ic_info,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HermesTonalBadge(
                    text = "已选 ${selectedProfiles.size} 位（需 $GROUP_MIN_MEMBERS~$GROUP_MAX_MEMBERS 位）",
                    tone =
                        if (selectedProfiles.size in GROUP_MIN_MEMBERS..GROUP_MAX_MEMBERS) {
                            HermesBadgeTone.Secondary
                        } else {
                            HermesBadgeTone.Warning
                        },
                    tabular = true,
                )
                if (validation.addedProfiles.isNotEmpty()) {
                    HermesTonalBadge(
                        text = "+${validation.addedProfiles.size} 加入",
                        tone = HermesBadgeTone.Success,
                        tabular = true,
                    )
                }
                if (validation.removedProfiles.isNotEmpty()) {
                    HermesTonalBadge(
                        text = "-${validation.removedProfiles.size} 移出",
                        tone = HermesBadgeTone.Danger,
                        tabular = true,
                    )
                }
            }

            if (state.leadMemberId?.isNotBlank() == true && canChangeLead && validation.canEditRoom && updatedMembers.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "领衔成员（移出原领衔前需先改选）",
                        color = scheme.onSurfaceVariant,
                        style = typography.labelMedium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (member in updatedMembers) {
                            val isLead = member.id == selectedLeadId
                            FilterChip(
                                selected = isLead,
                                enabled = !isBusy,
                                onClick = {
                                    selectedLeadId = member.id
                                    localError = null
                                },
                                label = { Text(displayNameFor(member.profile)) },
                                modifier = Modifier.heightIn(min = 48.dp),
                            )
                        }
                    }
                }
            }

            if (remoteMembers.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap)) {
                    Text(
                        text = "远程跨机成员（只读）",
                        color = scheme.onSurfaceVariant,
                        style = typography.labelMedium,
                    )
                    remoteMembers.forEachIndexed { idx, remote ->
                        val routeStatus = resolveMemberPeerRouteStatus(remote, peerLinkStatus)
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = idx, count = remoteMembers.size)
                                    .heightIn(min = 50.dp)
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BotAvatar(botKey = remote.id, size = 30.dp, isRemote = true)
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = remote.label,
                                        color = scheme.onSurface,
                                        style = typography.titleSmallEmphasized,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    HermesTonalBadge(
                                        text = if (remote.targetKind == "peer") "远程" else "外部",
                                        tone = if (remote.targetKind == "peer") HermesBadgeTone.Primary else HermesBadgeTone.Neutral,
                                        tabular = false,
                                    )
                                    if (routeStatus != null) {
                                        val (statusText, tone) = formatPeerRouteStatus(routeStatus)
                                        HermesTonalBadge(text = statusText, tone = tone, tabular = false)
                                    }
                                }
                                Text(
                                    text = "@${remote.handle}",
                                    color = scheme.onSurfaceVariant,
                                    style = typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
            ) {
                itemsIndexed(displayProfiles, key = { _, profile -> profile }) { index, profile ->
                    val checked = profile in selectedProfiles
                    val isSeatable = profile in seatable
                    val memberId = existingByProfile[profile]?.id ?: profile
                    val isLead = selectedLeadId != null && memberId == selectedLeadId
                    val canToggle =
                        !isBusy &&
                            validation.canEditRoom &&
                            isSeatable &&
                            (checked || selectedProfiles.size < GROUP_MAX_MEMBERS)
                    val label = displayNameFor(profile)
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = index, count = displayProfiles.size)
                                .heightIn(min = 54.dp)
                                .toggleable(
                                    value = checked,
                                    enabled = canToggle,
                                    role = Role.Checkbox,
                                    onValueChange = { nextChecked ->
                                        if (!nextChecked && isLead) {
                                            localError = "请先更换领衔成员后再移出当前领衔成员。"
                                            return@toggleable
                                        }
                                        localError = null
                                        selectedProfiles =
                                            if (nextChecked) {
                                                (selectedProfiles + profile).distinct()
                                            } else {
                                                selectedProfiles - profile
                                            }
                                    },
                                ).semantics {
                                    contentDescription = label
                                    stateDescription = if (checked) "已选中" else "未选中"
                                }.padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BotAvatar(botKey = profile, size = 30.dp)
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = label,
                                    color = if (canToggle || checked) scheme.onSurface else scheme.onSurfaceVariant,
                                    style = typography.titleSmallEmphasized,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (isLead) {
                                    HermesTonalBadge(text = "领衔", tone = HermesBadgeTone.Primary, tabular = false)
                                }
                                if (!isSeatable) {
                                    HermesTonalBadge(text = "不可入席", tone = HermesBadgeTone.Neutral, tabular = false)
                                }
                            }
                            if (label != profile) {
                                Text(
                                    text = "@$profile",
                                    color = scheme.onSurfaceVariant,
                                    style = typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Checkbox(
                            checked = checked,
                            onCheckedChange = null,
                            enabled = canToggle,
                        )
                    }
                }
            }

            if (validation.canEditRoom && validation.blockingReason != null && validation.blockingReason != shownError) {
                Text(
                    text = validation.blockingReason,
                    color = scheme.error,
                    style = typography.bodySmall,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    enabled = !isBusy,
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("取消")
                }
                Button(
                    enabled = !isBusy && validation.canSubmit,
                    onClick = ::submit,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(if (isBusy) "正在保存…" else "保存成员")
                }
            }
        }
    }
}
