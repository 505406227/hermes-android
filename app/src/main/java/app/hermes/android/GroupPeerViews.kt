package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val GROUP_GRANT_NOTICE =
    "群主可在本群派发任务、核对状态、审批和停止。对端能读取群消息与相关上下文，只接收文字。使用模型可能产生费用。\n" +
        "申请 24 小时。手机不自动续期。仅在本次登录可用原授权撤销。重开应用或更换登录后，可能需要等待到期。"

@Composable
internal fun PeerDeadlineNotice(deadline: PeerGrantDeadline) {
    var elapsed by remember(deadline) { mutableStateOf(false) }
    LaunchedEffect(deadline) {
        delay((deadline.until - System.currentTimeMillis()).coerceAtLeast(1))
        elapsed = true
    }
    Text(if (elapsed) "已过本机记录时限。请核对对端状态。" else deadline.label(), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun PeerPolicy(choice: GroupPeerChoice) {
    val policy = choice.catalog
    val mode = if (policy.approval == "smart") "智能审批" else "手动审批"
    val scheme = MaterialTheme.colorScheme
    Text(choice.label, style = MaterialTheme.typography.titleMedium)
    Text("连接地址 ${policy.endpoint}")
    Text("$mode · 最多 ${policy.maxIterations} 轮")
    Text("可用工具 · ${policy.tools.joinToString("、")}", color = scheme.onSurfaceVariant)
}

@Composable
internal fun NewPeerChoices(
    peers: GroupPeerCoordinator,
    homeId: String?,
    choices: List<GroupPeerChoice>,
    count: Int,
    busy: Boolean,
    onChange: (List<GroupPeerChoice>) -> Unit,
    onBusy: (Boolean) -> Unit,
) {
    var expanded by remember(peers) { mutableStateOf(false) }
    var directory by remember(peers) { mutableStateOf<GroupPeerDirectory?>(null) }
    var error by remember(peers) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun lookup(action: suspend () -> Unit) {
        if (busy) return
        error = null
        onBusy(true)
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = groupPeerNotice(failure)
            } finally {
                onBusy(false)
            }
        }
    }
    ProfileSettingsRow("其他服务器", if (expanded) "收起" else "选择 Bot", enabled = !busy) {
        expanded = !expanded
    }
    if (expanded) {
        if (peers.servers.isEmpty()) Text("请先登录两台 HTTPS 服务器，再选择另一台的 Bot。")
        for (server in peers.servers) {
            ProfileSettingsRow(server.display.removePrefix("https://"), "查看成员", enabled = !busy) {
                lookup {
                    directory = null
                    directory = peers.directory(server)
                }
            }
        }
        directory?.let { loaded ->
            SettingsSectionHeader(loaded.owner.server.display)
            if (loaded.names.isEmpty()) Text("这台服务器没有可用的 Bot。")
            for (profile in loaded.names) {
                val added = choices.any { it.account == loaded.owner && it.profile == profile }
                ProfileSettingsRow(
                    title = profile,
                    value = if (added) "已选" else "核对并选择",
                    enabled = !busy && !added && count < 6,
                ) {
                    lookup {
                        val picked = peers.inspect(loaded.owner, profile)
                        when {
                            picked.pin.installation == homeId -> error = "这是群主所在的服务器。请在上方选择本地成员。"
                            choices.any { it.pin.installation == picked.pin.installation && it.profile.equals(profile, true) } ->
                                error = "这个 Bot 已通过另一地址加入。"
                            else -> onChange(choices + picked)
                        }
                    }
                }
            }
        }
    }
    error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
    if (choices.isNotEmpty()) {
        Text("群主服务器 · ${peers.home}", style = MaterialTheme.typography.titleMedium)
        for (choice in choices) {
            Column(
                Modifier.fillMaxWidth().hermesSegmentedCard(0, 1).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                PeerPolicy(choice)
                HermesButton(
                    text = "取消选择 ${choice.profile}",
                    style = HermesButtonStyle.Text,
                    enabled = !busy,
                    maxLines = 2,
                    onClick = { onChange(choices - choice) },
                )
            }
        }
        Text(GROUP_GRANT_NOTICE)
        Text("建群后不能增删对端席位。更换成员时可另建群，原群会保留。")
    }
}

@Composable
internal fun GroupPeerControls(
    room: HostedGroupRoom,
    status: GroupPeerLinkStatus?,
    coordinator: GroupPeerCoordinator,
    busy: Boolean,
    onBusy: (Boolean) -> Unit,
) {
    val remote = room.members.filter { it.isRemote }
    if (remote.isEmpty()) {
        Text(
            "要邀请其他服务器的 Bot，请从对话页新建群聊。原群和消息都会保留。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    SettingsSectionHeader("跨服务器成员")
    Text("撤销只影响本群的后续调用。需要增删对端席位时，请另建群聊。")
    for (member in remote) {
        key(room.key, room.authorityGateway, room.authorityEpoch, member, coordinator) {
            PeerSeatControls(room, member, status, coordinator, busy, onBusy)
        }
    }
}

@Composable
private fun PeerSeatControls(
    room: HostedGroupRoom,
    member: HostedGroupMember,
    status: GroupPeerLinkStatus?,
    coordinator: GroupPeerCoordinator,
    busy: Boolean,
    onBusy: (Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<GroupPeerChoice?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var danger by remember { mutableStateOf(false) }
    var revoked by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<PeerGrantAction?>(null) }

    fun perform(action: suspend () -> Unit) {
        if (busy) return
        onBusy(true)
        danger = false
        message = null
        confirm = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                danger = true
                message = groupPeerNotice(failure)
            } finally {
                onBusy(false)
            }
        }
    }

    Column(
        Modifier.fillMaxWidth().hermesSegmentedCard(0, 1).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppIcon(name = AppIconName.Server, size = 22.dp, tint = MaterialTheme.colorScheme.primary)
            Text("${member.profile} · @${member.handle}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        }
        val raw = resolveMemberPeerRouteStatus(member, status)
        val badge =
            when {
                revoked -> "已收到撤销回执" to HermesBadgeTone.Neutral
                raw == null -> "连接状态待确认" to HermesBadgeTone.Waiting
                else -> formatPeerRouteStatus(raw)
            }
        HermesTonalBadge(text = badge.first, tone = badge.second, tabular = false)
        if (member.pin == null || room.authorityGateway == null || room.authorityEpoch == null) {
            Text("成员身份不完整。请刷新群聊后再核对。")
        } else if (coordinator.servers.isEmpty()) {
            Text("请先登录此成员所在的 HTTPS 服务器。")
        } else {
            HermesButton(
                text = if (expanded) "收起" else "核对连接或撤销授权",
                style = HermesButtonStyle.Tonal,
                enabled = !busy,
                maxLines = 2,
                onClick = {
                    expanded = !expanded
                    confirm = null
                    selected = null
                },
            )
            if (expanded) {
                for (server in coordinator.servers) {
                    ProfileSettingsRow(server.display, "核对", enabled = !busy) {
                        perform {
                            selected = null
                            val directory = coordinator.directory(server)
                            if (member.profile !in directory.names) throw GroupPeerProblem("此账号无法访问该 Bot。请核对服务器和账号。")
                            val target = coordinator.inspect(directory.owner, member.profile)
                            if (!member.pin.matches(target.pin)) throw GroupPeerProblem("这台服务器或授权范围与原席位不符。请核对。")
                            selected = target
                        }
                    }
                }
                selected?.let { choice ->
                    PeerPolicy(choice)
                    val deadline = coordinator.expires(room, member, choice)
                    var elapsed by remember(deadline) { mutableStateOf(false) }
                    LaunchedEffect(deadline) {
                        if (deadline != null) {
                            delay((deadline.until - System.currentTimeMillis()).coerceAtLeast(1))
                            elapsed = true
                        }
                    }
                    val held = deadline != null && !elapsed
                    if (held) {
                        Text(checkNotNull(deadline).label())
                        Text("本次登录可用原授权撤销。重开应用或更换登录后，可能需要等待到期。")
                    } else if (!revoked) {
                        Text("没有可用的原授权。要暂停，请停止群内任务并暂时停止发送。可在授权设备上撤销，或等待到期。")
                    }
                    val action = confirm
                    if (action == null) {
                        if (held) {
                            HermesButton(
                                text = "用原授权重新连接",
                                style = HermesButtonStyle.Tonal,
                                enabled = !busy,
                                maxLines = 2,
                                onClick = { confirm = PeerGrantAction.Reconnect },
                            )
                            HermesButton(
                                text = "撤销授权",
                                style = HermesButtonStyle.Text,
                                destructive = true,
                                enabled = !busy,
                                onClick = { confirm = PeerGrantAction.Revoke },
                            )
                        } else {
                            HermesButton(
                                text = "授权连接",
                                style = HermesButtonStyle.Tonal,
                                enabled = !busy,
                                onClick = { confirm = PeerGrantAction.Authorize },
                            )
                        }
                    } else {
                        val removing = action == PeerGrantAction.Revoke
                        Text(
                            when (action) {
                                PeerGrantAction.Revoke ->
                                    "撤销本群对 ${choice.label} 的调用权限？已开始的任务和已发送的消息会保留。"
                                PeerGrantAction.Reconnect -> "把原授权重新交给本群群主？不申请新授权，不延长时限。"
                                PeerGrantAction.Authorize ->
                                    "$GROUP_GRANT_NOTICE\n本次将签发新授权。如有旧授权，仍需另行核对。"
                            },
                        )
                        if (!held && action != PeerGrantAction.Authorize) Text("原授权已不可用。请取消并核对状态。")
                        HermesButton(
                            text =
                                when (action) {
                                    PeerGrantAction.Revoke -> "确认撤销"
                                    PeerGrantAction.Reconnect -> "确认重新连接"
                                    PeerGrantAction.Authorize -> "确认授权连接"
                                },
                            style = if (removing) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                            enabled = !busy && held == (action != PeerGrantAction.Authorize),
                            maxLines = 2,
                            onClick = {
                                perform {
                                    coordinator.change(room, member, choice, action)
                                    revoked = removing
                                    message = if (removing) "对端已确认撤销。" else "群主已确认连接。"
                                }
                            },
                        )
                        HermesButton("取消", { confirm = null }, enabled = !busy, style = HermesButtonStyle.Text)
                    }
                }
            }
        }
        message?.let { SettingsNoticeCard(it, tone = if (danger) HermesBadgeTone.Danger else HermesBadgeTone.Success) }
    }
}
