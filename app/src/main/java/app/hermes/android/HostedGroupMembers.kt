package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal const val SECONDARY_BOT_MEMBER_ONLY_NOTICE: String =
    "此 Bot 仅可作为群成员加入，暂不支持作为群主建群，请切换至支持托管群的 Bot 建群。"

@Immutable
internal data class HostedGroupInviteBanner(
    val statusText: String,
    val memberOnlyWarning: String? = null,
    val canSaveDraft: Boolean,
)

internal fun resolveHostedGroupInviteBanner(
    host: String?,
    hostAllowed: Boolean,
    hostSupportsCreate: Boolean?,
    seats: List<String>?,
    chosenCount: Int,
): HostedGroupInviteBanner {
    val cannotHost = host != null && hostAllowed && seats != null && hostSupportsCreate == false
    val warning = if (cannotHost) SECONDARY_BOT_MEMBER_ONLY_NOTICE else null
    val status =
        when {
            !hostAllowed -> "当前没有可邀请的 Bot"
            seats == null -> "正在核对可邀请的成员"
            cannotHost -> "此 Bot 仅可作为群成员加入"
            seats.isEmpty() -> "群聊当前只读或尚无可邀请的 Bot，工作组草稿可继续编辑"
            seats.size == 1 -> "还需 1 位 Bot 才能建群"
            hostSupportsCreate == null -> "已选 $chosenCount 位，发送前将核对群主和成员"
            else -> "已选 $chosenCount 位，最多 6 位"
        }
    return HostedGroupInviteBanner(
        statusText = status,
        memberOnlyWarning = warning,
        canSaveDraft = !cannotHost && hostAllowed && !host.isNullOrBlank() && seats != null && seats.size >= 2,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HostedGroupInvite(
    p: Palette,
    groups: HostedGroups,
    profile: String?,
    draftKey: String,
    profiles: BotProfileStore,
    preferredMember: String? = null,
    workgroup: WorkgroupProposal? = null,
    onWorkgroupChange: (WorkgroupProposal?) -> Unit = {},
    onWorkgroupDone: (HostedGroupRoom, WorkgroupProposal) -> Unit = { room, _ -> groups.bind(draftKey, room) },
    materials: @Composable () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var working by rememberSaveable(draftKey) { mutableStateOf(workgroup != null) }
    val draft = groups.roomForDraft(draftKey)
    val directory = profiles.directory
    val host = draft?.profile ?: profile ?: directory?.defaultProfile
    val knownHost = host in directory?.profiles.orEmpty()
    val hostAllowed = !profiles.directoryDenied && (!profiles.directoryVerified || knownHost)
    val seats = host?.takeIf { hostAllowed }?.let(groups::cachedSeats)
    val roster = seats.orEmpty()
    val hostSupportsCreate = host?.let(groups::cachedCapabilities)?.supportsCreation
    val editable = draft == null || groups.pending(draft) == null
    var selected by remember(groups, draftKey, host) {
        mutableStateOf(draft?.members?.map { it.profile } ?: listOfNotNull(preferredMember ?: host))
    }

    val chosen = selected.distinct().filter(roster::contains)
    val banner =
        resolveHostedGroupInviteBanner(
            host = host,
            hostAllowed = hostAllowed,
            hostSupportsCreate = hostSupportsCreate,
            seats = seats,
            chosenCount = chosen.size,
        )

    fun label(name: String): String =
        profiles.summaries[name]?.label?.takeIf { name in directory?.profiles.orEmpty() }
            ?: draft?.members?.find { it.profile == name }?.label ?: name

    var error by remember(groups, host) { mutableStateOf<String?>(null) }
    var refreshing by remember(groups) { mutableStateOf(false) }

    fun refresh() {
        if (refreshing) return
        refreshing = true
        error = null
        scope.launch {
            try {
                refreshWorkgroupSeats(groups, profiles, draft?.profile ?: profile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "无法刷新名单，请检查连接"
            } finally {
                refreshing = false
            }
        }
    }
    LaunchedEffect(profiles) {
        if (!profiles.directoryVerified) {
            try {
                profiles.refreshDirectory()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure.groupAccessLost()) groups.retainProfiles(emptySet())
            }
        }
    }
    LaunchedEffect(groups, host, hostAllowed) {
        if (host == null) return@LaunchedEffect
        try {
            error = null
            if (!hostAllowed) throw IllegalStateException("当前 Bot 已不可访问")
            groups.seats(host)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取可邀请的 Bot"
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = p.bg,
    ) {
        if (working && workgroup != null) {
            WorkgroupInvite(
                p,
                workgroup,
                roster,
                ::label,
                profiles.directory?.profiles.orEmpty(),
                host,
                editable,
                hostAllowed,
                refreshing,
                error,
                ::refresh,
                onChange = onWorkgroupChange,
                onDone = { proposal ->
                    val room = groupDraft(requireNotNull(host), proposal.members, draft, proposal.members.associateWith(::label))
                    onWorkgroupDone(room, proposal)
                    onDismiss()
                },
                onBack = { if (draftKey.startsWith("meeting-source:") || draft?.workroom == true) onDismiss() else working = false },
                materials = materials,
            )
            return@ModalBottomSheet
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("邀请 Bot 加入群聊", Modifier.weight(1f), color = p.ink, fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
                Button(
                    enabled = editable && banner.canSaveDraft && chosen.size in 2..6,
                    onClick = {
                        try {
                            groups.bind(draftKey, groupDraft(requireNotNull(host), chosen, draft, chosen.associateWith(::label)))
                            if (workgroup != null) onWorkgroupChange(null)
                            onDismiss()
                        } catch (failure: Exception) {
                            error = failure.message ?: "无法保存群成员"
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("完成") }
            }
            if (banner.memberOnlyWarning != null) {
                SettingsNoticeCard(
                    text = banner.memberOnlyWarning,
                    tone = HermesBadgeTone.Neutral,
                    iconRes = R.drawable.ic_info,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(
                    onClick = {
                        if (workgroup == null) {
                            val stage = WorkgroupStage.SCREENING
                            onWorkgroupChange(
                                WorkgroupProposal("", stage, "", chosen, workgroupStageRoles(stage)),
                            )
                        }
                        working = true
                    },
                    enabled = editable,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(if (workgroup == null) "建立工作组" else "继续编辑工作组") }
                TextButton(
                    onClick = ::refresh,
                    enabled = !refreshing,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(if (refreshing) "刷新中…" else "刷新名单") }
            }
            val message = error ?: profiles.directoryError.takeIf { host == null && it.isNotBlank() }
            Text(banner.statusText, color = p.ink2, fontSize = 13.sp)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                items(roster, key = { it }) { name ->
                    val checked = name in chosen
                    val label = label(name)
                    val enabled = editable && (checked || chosen.size < 6)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 50.dp)
                            .toggleable(checked, enabled = enabled, role = Role.Checkbox) { choose ->
                                selected = if (choose) chosen + name else chosen - name
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(label, color = if (enabled) p.ink else p.ink2)
                            if (label != name) Text(name, color = p.ink2, fontSize = 12.sp)
                        }
                        Checkbox(checked, onCheckedChange = null, enabled = enabled)
                    }
                }
            }
            if (message != null) {
                Text(message, color = p.accent)
                TextButton(
                    onClick = ::refresh,
                    enabled = !refreshing,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("重试") }
            }
            if (draft != null && !draft.created && groups.pending(draft) == null) {
                TextButton(
                    onClick = {
                        groups.bind(draftKey, null)
                        if (workgroup != null) onWorkgroupChange(null)
                        onDismiss()
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("改为私聊", color = p.ink2) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HostedGroupMembers(
    p: Palette,
    room: HostedGroupRoom,
    avatars: Map<String, Bitmap>,
    onMember: (HostedGroupMember) -> Unit,
    leadMemberId: String? = null,
    canManageMembers: Boolean = false,
    onManageMembers: (() -> Unit)? = null,
    hostCapabilitiesNote: String? = null,
    peerLinkStatus: GroupPeerLinkStatus? = null,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = p.bg,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("群成员", color = p.ink, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
                if (canManageMembers && onManageMembers != null) {
                    FilledTonalButton(
                        onClick = {
                            onDismiss()
                            onManageMembers()
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("管理群成员")
                    }
                }
            }
            if (!hostCapabilitiesNote.isNullOrBlank()) {
                SettingsNoticeCard(
                    text = hostCapabilitiesNote,
                    tone = HermesBadgeTone.Neutral,
                    iconRes = R.drawable.ic_info,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap)) {
                room.members.forEachIndexed { index, member ->
                    val isLead = !leadMemberId.isNullOrBlank() && member.id == leadMemberId
                    val peerRouteStatus = resolveMemberPeerRouteStatus(member, peerLinkStatus)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = index, count = room.members.size)
                            .heightIn(min = 52.dp)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val avatarImage = if (member.isLocal) avatars[member.profile] else null
                        val openMember: (() -> Unit)? =
                            if (member.isLocal) {
                                { onMember(member) }
                            } else {
                                null
                            }
                        val avatarAction = if (openMember != null) "${member.label}的审批设置" else "${member.label}的头像"
                        val tapModifier =
                            if (openMember != null) {
                                Modifier.clickable(role = Role.Button, onClick = openMember)
                            } else {
                                Modifier
                            }
                        Box(
                            modifier =
                                Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .then(tapModifier)
                                    .semantics { contentDescription = avatarAction },
                            contentAlignment = Alignment.Center,
                        ) {
                            BotAvatar(
                                botKey = if (member.isLocal) member.profile else member.id,
                                bitmap = avatarImage,
                                size = 36.dp,
                                isRemote = !member.isLocal,
                            )
                        }
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = member.label,
                                color = scheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (isLead) {
                                HermesTonalBadge(text = "领衔", tone = HermesBadgeTone.Primary, tabular = false)
                            }
                            if (!member.isLocal) {
                                HermesTonalBadge(
                                    text = if (member.targetKind == "peer") "远程" else "外部",
                                    tone = if (member.targetKind == "peer") HermesBadgeTone.Primary else HermesBadgeTone.Neutral,
                                    tabular = false,
                                )
                            }
                            if (peerRouteStatus != null) {
                                val (statusText, tone) = formatPeerRouteStatus(peerRouteStatus)
                                HermesTonalBadge(text = statusText, tone = tone, tabular = false)
                            }
                        }
                        Text("@${member.handle}", color = p.ink2)
                    }
                }
            }
            val extraRoutes =
                remember(room.members, peerLinkStatus) {
                    val memberKeys = room.members.flatMap { listOf(it.id, it.handle, it.profile) }.toSet()
                    peerLinkStatus?.peerRoutes.orEmpty().filter { (id, _) -> id.isNotBlank() && id !in memberKeys }
                }
            if (extraRoutes.isNotEmpty()) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = 0, count = 1)
                            .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "跨机节点路由",
                        color = scheme.onSurfaceVariant,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    extraRoutes.forEach { (peerId, status) ->
                        val (statusText, tone) = formatPeerRouteStatus(status)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BotAvatar(botKey = peerId, size = 24.dp, isRemote = true)
                            Text(
                                text = peerId,
                                modifier = Modifier.weight(1f),
                                color = scheme.onSurface,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            HermesTonalBadge(text = "远程", tone = HermesBadgeTone.Primary, tabular = false)
                            HermesTonalBadge(text = statusText, tone = tone, tabular = false)
                        }
                    }
                }
            }
        }
    }
}
