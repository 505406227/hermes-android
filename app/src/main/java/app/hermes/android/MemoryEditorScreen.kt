package app.hermes.android

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Section N Memory, User Profile & External Providers Management Screen:
 * - Full `MEMORY.md` (`2200`) and `USER.md` (`1375`) byte/char limit display, entry view/edit/delete
 * - Built-in toggles (`memory_enabled`, `user_profile_enabled`, `write_approval`) + pending review commands
 * - High-impact confirmed `POST /api/memory/reset` (`memory | user | all`)
 * - External memory provider switching (`PUT /api/memory/provider`), dynamic config (`GET/PUT .../config`),
 *   and dependency setup (`POST .../setup`)
 * - Direct entry to the interactive Star Map / Memory Graph (`StarMapScreen`)
 */
@Composable
internal fun MemoryEditorScreen(
    profile: String,
    client: MemoryEditorClient,
    embedded: Boolean = false,
    onOpenStarMap: (() -> Unit)? = null,
    onSendSlashCommand: ((String) -> Unit)? = null,
    onBack: (() -> Unit)? = null,
) {
    SelfAppControlGuard.ProtectScreen()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var status by remember(profile) { mutableStateOf<MemoryStatusSnapshot?>(null) }
    var memoryEntries by remember(profile) { mutableStateOf<List<MemoryChunkEntry>>(emptyList()) }
    var userEntries by remember(profile) { mutableStateOf<List<MemoryChunkEntry>>(emptyList()) }
    var loading by remember(profile) { mutableStateOf(true) }
    var busy by remember(profile) { mutableStateOf(false) }
    var error by remember(profile) { mutableStateOf<String?>(null) }
    var notice by remember(profile) { mutableStateOf<String?>(null) }
    var fileTab by remember(profile) { mutableStateOf(0) } // 0=MEMORY.md, 1=USER.md, 2=外部提供方
    var editingEntry by remember(profile) { mutableStateOf<MemoryChunkEntry?>(null) }
    var resetConfirmTarget by remember(profile) { mutableStateOf<MemoryResetTarget?>(null) }
    var configProvider by remember(profile) { mutableStateOf<MemoryProviderOption?>(null) }

    fun loadAll() {
        scope.launch {
            loading = true
            error = null
            try {
                status = client.getMemoryStatus(profile, includeConfig = true)
                val (memList, usrList) =
                    try {
                        client.loadMemoryEntries(profile)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        emptyList<MemoryChunkEntry>() to emptyList()
                    }
                memoryEntries = memList
                userEntries = usrList
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = err.message ?: "无法读取记忆状态"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(profile, client) { loadAll() }

    fun triggerCommand(cmd: String) {
        if (onSendSlashCommand != null) {
            onSendSlashCommand(cmd)
            notice = "请在原对话核对命令后再发送。"
        } else {
            copyTextWithToast(context, "Hermes 记忆命令", cmd, "已复制命令：$cmd")
            notice = "已复制命令：$cmd"
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!embedded && onBack != null) {
            HermesPageTopBar("记忆与用户画像", onBack) {
                if (onOpenStarMap != null) {
                    HermesIconButton(AppIconName.Sparkle, "打开记忆星图", onClick = onOpenStarMap)
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = if (embedded) 0.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            notice?.let { item { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) } }
            error?.let {
                item {
                    SettingsNoticeCard(it, tone = HermesBadgeTone.Danger)
                    HermesButton("重试", style = HermesButtonStyle.Text, onClick = ::loadAll)
                }
            }

            if (loading && status == null) {
                item { HermesShimmerList(count = 4, lines = 2) }
            } else {
                val snap = status ?: MemoryStatusSnapshot()
                item {
                    MemoryBudgetOverviewCard(
                        snapshot = snap,
                        onOpenStarMap = onOpenStarMap,
                        onRefresh = ::loadAll,
                        busy = busy,
                    )
                }

                item {
                    SettingsSegmentedGroup {
                        ProfileSettingsRow(
                            title = "启用内置 MEMORY.md",
                            index = 0,
                            count = 3,
                            showChevron = false,
                            trailing = {
                                Switch(
                                    checked = snap.config.memoryEnabled,
                                    enabled = !busy,
                                    onCheckedChange = { enabled ->
                                        scope.launch {
                                            busy = true
                                            error = null
                                            try {
                                                val updated = client.updateMemoryConfig(profile, memoryEnabled = enabled)
                                                status = snap.copy(config = updated)
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (err: Exception) {
                                                error = err.message ?: "保存 MEMORY.md 开关失败"
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                    colors = hermesSwitchColors(LocalPalette.current),
                                )
                            },
                        )
                        ProfileSettingsRow(
                            title = "启用用户画像 USER.md",
                            index = 1,
                            count = 3,
                            showChevron = false,
                            trailing = {
                                Switch(
                                    checked = snap.config.userProfileEnabled,
                                    enabled = !busy,
                                    onCheckedChange = { enabled ->
                                        scope.launch {
                                            busy = true
                                            error = null
                                            try {
                                                val updated = client.updateMemoryConfig(profile, userProfileEnabled = enabled)
                                                status = snap.copy(config = updated)
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (err: Exception) {
                                                error = err.message ?: "保存 USER.md 开关失败"
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                    colors = hermesSwitchColors(LocalPalette.current),
                                )
                            },
                        )
                        ProfileSettingsRow(
                            title = "记忆写入审批",
                            value = if (snap.config.writeApproval) "后台写入先暂存待审" else "允许直接写入",
                            index = 2,
                            count = 3,
                            showChevron = false,
                            trailing = {
                                Switch(
                                    checked = snap.config.writeApproval,
                                    enabled = !busy,
                                    onCheckedChange = { enabled ->
                                        scope.launch {
                                            busy = true
                                            error = null
                                            try {
                                                val updated = client.updateMemoryConfig(profile, writeApproval = enabled)
                                                status = snap.copy(config = updated)
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (err: Exception) {
                                                error = err.message ?: "保存写入审批开关失败"
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                    colors = hermesSwitchColors(LocalPalette.current),
                                )
                            },
                        )
                    }
                }

                if (snap.config.writeApproval) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HermesButton(
                                text = "查看待审写入",
                                style = HermesButtonStyle.Tonal,
                                onClick = { triggerCommand(client.memoryPendingCommand()) },
                            )
                            HermesButton(
                                text = "批准",
                                style = HermesButtonStyle.Primary,
                                onClick = { triggerCommand(client.memoryApproveCommand()) },
                            )
                            HermesButton(
                                text = "拒绝",
                                style = HermesButtonStyle.Danger,
                                onClick = { triggerCommand(client.memoryRejectCommand()) },
                            )
                        }
                    }
                }

                item {
                    HermesSegmentedControl(
                        options = listOf("MEMORY.md (${memoryEntries.size})", "USER.md (${userEntries.size})", "外部提供方"),
                        selectedIndex = fileTab,
                        onSelect = { fileTab = it },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                when (fileTab) {
                    0, 1 -> {
                        val activeEntries = if (fileTab == 0) memoryEntries else userEntries
                        val fileName = if (fileTab == 0) "MEMORY.md" else "USER.md"
                        if (activeEntries.isEmpty()) {
                            item {
                                SettingsNoticeCard("$fileName 当前暂无记忆条目")
                            }
                        } else {
                            itemsIndexed(activeEntries, key = { _, e -> e.nodeId }) { index, entry ->
                                HermesListRow(
                                    title = entry.title.ifBlank { "记忆条目 #${index + 1}" },
                                    subtitle = entry.body.take(140),
                                    modifier = Modifier.hermesSegmentedCard(index, activeEntries.size),
                                    icon = AppIconName.Edit,
                                    onClick = { editingEntry = entry },
                                    trailingContent = {
                                        Text(
                                            text = "${entry.body.length} 字",
                                            style = MaterialTheme.typography.labelSmall.tabular(),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    },
                                )
                            }
                        }

                        item {
                            SettingsSectionHeader("高风险重置操作")
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                HermesButton(
                                    text = "重置 MEMORY.md",
                                    style = HermesButtonStyle.Danger,
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                    onClick = { resetConfirmTarget = MemoryResetTarget.MEMORY },
                                )
                                HermesButton(
                                    text = "重置 USER.md",
                                    style = HermesButtonStyle.Danger,
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                    onClick = { resetConfirmTarget = MemoryResetTarget.USER },
                                )
                            }
                            Spacer(Modifier.padding(top = 4.dp))
                            HermesButton(
                                text = "重置全部内置记忆 (MEMORY.md + USER.md)",
                                style = HermesButtonStyle.Text,
                                destructive = true,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { resetConfirmTarget = MemoryResetTarget.ALL },
                            )
                        }
                    }

                    else -> {
                        item {
                            val isBuiltin = snap.activeProvider.isBlank()
                            HermesListRow(
                                title = "内置记忆 (MEMORY.md + USER.md)",
                                subtitle = "默认本地持久化，无需外部依赖",
                                selected = isBuiltin,
                                modifier = Modifier.hermesSegmentedCard(0, snap.providers.size + 1),
                                onClick = {
                                    if (isBuiltin || busy) return@HermesListRow
                                    scope.launch {
                                        busy = true
                                        error = null
                                        try {
                                            val active = client.setMemoryProvider(profile, "")
                                            status = snap.copy(activeProvider = active)
                                            notice = "已切换回内置记忆"
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (err: Exception) {
                                            error = err.message ?: "切换提供方失败"
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                                trailingContent = {
                                    if (isBuiltin) {
                                        HermesTonalBadge("当前使用", tone = HermesBadgeTone.Success, tabular = false)
                                    }
                                },
                            )
                        }

                        itemsIndexed(snap.providers, key = { _, p -> p.name }) { index, provider ->
                            val isActive = snap.activeProvider.equals(provider.name, ignoreCase = true)
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .hermesSegmentedCard(index + 1, snap.providers.size + 1)
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(provider.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                        if (provider.description.isNotBlank()) {
                                            Text(
                                                provider.description,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    HermesTonalBadge(
                                        text =
                                            when {
                                                isActive -> "当前使用"
                                                provider.status == "ready" -> "就绪"
                                                provider.status == "needs_config" -> "待配置"
                                                else -> "暂不可用"
                                            },
                                        tone =
                                            when {
                                                isActive || provider.status == "ready" -> HermesBadgeTone.Success
                                                provider.status == "needs_config" -> HermesBadgeTone.Warning
                                                else -> HermesBadgeTone.Neutral
                                            },
                                        tabular = false,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    HermesButton(
                                        text = "配置与依赖安装",
                                        style = HermesButtonStyle.Tonal,
                                        enabled = !busy,
                                        onClick = { configProvider = provider },
                                    )
                                    Spacer(Modifier.weight(1f))
                                    HermesButton(
                                        text = if (isActive) "已启用" else "启用",
                                        enabled = !busy && !isActive && provider.available && provider.configured,
                                        onClick = {
                                            scope.launch {
                                                busy = true
                                                error = null
                                                try {
                                                    val active = client.setMemoryProvider(profile, provider.name)
                                                    status = snap.copy(activeProvider = active)
                                                    notice = "已切换记忆提供方为 $active"
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (err: Exception) {
                                                    error = err.message ?: "启用外部提供方失败"
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editingEntry?.let { entry ->
        MemoryEntryEditorDialog(
            profile = profile,
            entry = entry,
            limit =
                if (entry.source ==
                    StarMapMemorySource.PROFILE
                ) {
                    status?.userLimit ?: DEFAULT_USER_CHAR_LIMIT
                } else {
                    status?.memoryLimit
                        ?: DEFAULT_MEMORY_CHAR_LIMIT
                },
            client = client,
            onChanged = {
                editingEntry = null
                loadAll()
            },
            onDismiss = { editingEntry = null },
        )
    }

    resetConfirmTarget?.let { target ->
        val snap = status ?: MemoryStatusSnapshot()
        val byteWarning =
            when (target) {
                MemoryResetTarget.MEMORY -> "MEMORY.md（当前 ${snap.memoryBytes} B）"
                MemoryResetTarget.USER -> "USER.md（当前 ${snap.userBytes} B）"
                MemoryResetTarget.ALL -> "MEMORY.md（${snap.memoryBytes} B）与 USER.md（${snap.userBytes} B）"
            }
        SettingsConfirmDialog(
            title = "确认重置记忆？",
            confirmLabel = "确认永久删除",
            destructive = true,
            confirmEnabled = !busy,
            onDismiss = { if (!busy) resetConfirmTarget = null },
            onConfirm = {
                scope.launch {
                    busy = true
                    error = null
                    try {
                        val outcome = client.resetMemory(profile, target)
                        resetConfirmTarget = null
                        notice =
                            if (outcome.deletedFiles.isEmpty()) {
                                "重置完成（目标文件原本为空）"
                            } else {
                                "已重置：${outcome.deletedFiles.joinToString("、")}"
                            }
                        loadAll()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Exception) {
                        error = err.message ?: "重置记忆失败"
                    } finally {
                        busy = false
                    }
                }
            },
            body = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsNoticeCard(
                        text = "此操作将永久删除 $byteWarning，且无法撤销！",
                        tone = HermesBadgeTone.Danger,
                    )
                    Text(
                        text = "目标范围：${target.label}。确认后将立即清除对应记忆。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
        )
    }

    configProvider?.let { provider ->
        ExternalMemoryProviderSheet(
            profile = profile,
            provider = provider,
            client = client,
            onUpdated = ::loadAll,
            onDismiss = { configProvider = null },
        )
    }
}

@Composable
private fun MemoryBudgetOverviewCard(
    snapshot: MemoryStatusSnapshot,
    onOpenStarMap: (() -> Unit)?,
    onRefresh: () -> Unit,
    busy: Boolean,
) {
    val semantic = LocalHermesSemanticColors.current
    val memRatio = (snapshot.memoryBytes.toFloat() / snapshot.memoryLimit.toFloat()).coerceIn(0f, 1f)
    val userRatio = (snapshot.userBytes.toFloat() / snapshot.userLimit.toFloat()).coerceIn(0f, 1f)

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(0, 1)
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "当前提供方：${snapshot.activeProvider.ifBlank { "内置记忆" }}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "容量使用情况",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HermesIconButton(
                icon = AppIconName.Refresh,
                contentDescription = "刷新记忆",
                compact = true,
                enabled = !busy,
                onClick = onRefresh,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("MEMORY.md", style = MaterialTheme.typography.labelMedium)
                Text(
                    "${snapshot.memoryBytes} / ${snapshot.memoryLimit} B",
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = if (memRatio >= 0.85f) semantic.warning else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LinearProgressIndicator(
                progress = { memRatio },
                modifier = Modifier.fillMaxWidth(),
                color = if (memRatio >= 0.85f) semantic.warning else MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("USER.md", style = MaterialTheme.typography.labelMedium)
                Text(
                    "${snapshot.userBytes} / ${snapshot.userLimit} B",
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = if (userRatio >= 0.85f) semantic.warning else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LinearProgressIndicator(
                progress = { userRatio },
                modifier = Modifier.fillMaxWidth(),
                color = if (userRatio >= 0.85f) semantic.warning else MaterialTheme.colorScheme.secondary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }

        if (onOpenStarMap != null) {
            HermesButton(
                text = "打开记忆星图",
                leadingIcon = AppIconName.Sparkle,
                style = HermesButtonStyle.Tonal,
                modifier = Modifier.fillMaxWidth(),
                onClick = onOpenStarMap,
            )
        }
    }
}

@Composable
private fun MemoryEntryEditorDialog(
    profile: String,
    entry: MemoryChunkEntry,
    limit: Int,
    client: MemoryEditorClient,
    onChanged: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var content by remember(entry.nodeId) { mutableStateOf(entry.body) }
    var loading by remember(entry.nodeId) { mutableStateOf(true) }
    var saving by remember(entry.nodeId) { mutableStateOf(false) }
    var confirmDelete by remember(entry.nodeId) { mutableStateOf(false) }
    var error by remember(entry.nodeId) { mutableStateOf<String?>(null) }

    LaunchedEffect(entry.nodeId, profile) {
        loading = true
        try {
            val detail = client.getLearningNode(profile, entry.nodeId)
            if (detail.content.isNotBlank()) content = detail.content
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Fall back to graph preview body if node detail fetch fails.
        } finally {
            loading = false
        }
    }

    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                if (confirmDelete) {
                    "删除该记忆条目？"
                } else {
                    "编辑记忆条目"
                },
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
                if (confirmDelete) {
                    Text(
                        text = "确认后将立即从 ${entry.source.fileName.ifBlank { "记忆" }} 永久移除该条记忆，无法撤销。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    OutlinedTextField(
                        value = content,
                        onValueChange = { content = it },
                        minLines = 5,
                        maxLines = 12,
                        enabled = !saving,
                        label = { Text("记忆内容（当前 ${content.length} 字 / 上限 $limit）") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        dismissButton = {
            if (confirmDelete) {
                TextButton(enabled = !saving, onClick = { confirmDelete = false }) { Text("返回编辑") }
            } else {
                TextButton(
                    enabled = !saving,
                    onClick = { confirmDelete = true },
                ) { Text("删除条目", color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (confirmDelete) {
                TextButton(
                    enabled = !saving,
                    onClick = {
                        scope.launch {
                            saving = true
                            error = null
                            try {
                                client.deleteLearningNode(profile, entry.nodeId)
                                onChanged()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                error = err.message ?: "删除记忆条目失败"
                            } finally {
                                saving = false
                            }
                        }
                    },
                ) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            } else {
                TextButton(
                    enabled = !saving && !loading && content.isNotBlank(),
                    onClick = {
                        scope.launch {
                            saving = true
                            error = null
                            try {
                                client.updateLearningNode(profile, entry.nodeId, content)
                                onChanged()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                error = err.message ?: "保存记忆条目失败"
                            } finally {
                                saving = false
                            }
                        }
                    },
                ) { Text(if (saving) "保存中…" else "保存") }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ExternalMemoryProviderSheet(
    profile: String,
    provider: MemoryProviderOption,
    client: MemoryEditorClient,
    onUpdated: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var schema by remember(provider.name) { mutableStateOf<MemoryProviderConfigSchema?>(null) }
    var setupOutcome by remember(provider.name) { mutableStateOf<MemoryProviderSetupOutcome?>(null) }
    var loading by remember(provider.name) { mutableStateOf(true) }
    var busy by remember(provider.name) { mutableStateOf(false) }
    var error by remember(provider.name) { mutableStateOf<String?>(null) }
    var notice by remember(provider.name) { mutableStateOf<String?>(null) }
    val draftValues = remember(provider.name) { mutableStateMapOf<String, String>() }

    fun loadConfig() {
        scope.launch {
            loading = true
            error = null
            try {
                val loaded = client.getMemoryProviderConfig(profile, provider.name)
                schema = loaded
                draftValues.clear()
                loaded.fields.forEach { field ->
                    draftValues[field.key] = if (field.isSecret) "" else field.value
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = err.message ?: "无法读取提供方配置"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(profile, provider.name) { loadConfig() }

    val sheetScheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = sheetState,
        containerColor = sheetScheme.surfaceContainerHigh,
        contentColor = sheetScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        SecureDialogWindowEffect()
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .heightIn(max = 580.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = schema?.label ?: provider.name,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            notice?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

            if (loading) {
                HermesShimmerList(count = 3, lines = 2)
            } else {
                val current = schema
                val setupInfo = current?.setup ?: provider.setup
                if (setupInfo != null &&
                    (
                        !setupInfo.dependenciesInstalled ||
                            setupInfo.pipDependencies.isNotEmpty() ||
                            setupInfo.externalDependencies.isNotEmpty()
                    )
                ) {
                    SettingsNoticeCard(
                        text =
                            if (setupInfo.dependenciesInstalled) {
                                "依赖已安装，可按需重新执行 setup 验证环境。"
                            } else {
                                "检测到缺失依赖（pip: ${setupInfo.pipDependencies.joinToString(", ").ifBlank { "无" }}），点击下方按钮自动安装。"
                            },
                        tone = if (setupInfo.dependenciesInstalled) HermesBadgeTone.Success else HermesBadgeTone.Warning,
                    )
                    HermesButton(
                        text = if (busy) "安装依赖中…" else "安装并初始化依赖",
                        style = HermesButtonStyle.Tonal,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                busy = true
                                error = null
                                try {
                                    val submitted = buildSubmittedProviderValues(current?.fields.orEmpty(), draftValues)
                                    val outcome = client.setupMemoryProvider(profile, provider.name, submitted)
                                    setupOutcome = outcome
                                    notice = if (outcome.ok) "依赖安装成功" else "部分依赖安装未通过，请查看详情"
                                    onUpdated()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (err: Exception) {
                                    error = err.message ?: "执行 setup 失败"
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    )
                }

                setupOutcome?.results?.forEach { step ->
                    SettingsNoticeCard(
                        text = "${step.name} [${step.status}]${if (step.stderr.isNotBlank()) "：${step.stderr.take(160)}" else ""}",
                        tone = if (step.status == "failed") HermesBadgeTone.Danger else HermesBadgeTone.Neutral,
                    )
                }

                val visibleFields = current?.fields.orEmpty().filter { isMemoryFieldVisible(it, draftValues) }
                visibleFields.forEach { field ->
                    when (field.kind) {
                        "boolean", "bool" -> {
                            val checked = draftValues[field.key]?.equals("true", ignoreCase = true) == true
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(field.label, style = MaterialTheme.typography.bodyMedium)
                                    if (field.description.isNotBlank()) {
                                        Text(
                                            field.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Switch(
                                    checked = checked,
                                    enabled = !busy,
                                    onCheckedChange = { draftValues[field.key] = if (it) "true" else "false" },
                                    colors = hermesSwitchColors(LocalPalette.current),
                                )
                            }
                        }

                        "select" -> {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(field.label, style = MaterialTheme.typography.labelMedium)
                                Row(
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    field.options.forEach { opt ->
                                        HermesFilterChip(
                                            label = opt.label,
                                            selected = draftValues[field.key] == opt.value,
                                            enabled = !busy,
                                            onClick = { draftValues[field.key] = opt.value },
                                        )
                                    }
                                }
                            }
                        }

                        else -> {
                            OutlinedTextField(
                                value = draftValues[field.key].orEmpty(),
                                onValueChange = { draftValues[field.key] = it },
                                label = {
                                    Text(
                                        "${field.label}${if (field.isSecret && field.isSet) "（已设置，留空不变）" else ""}",
                                    )
                                },
                                placeholder = { Text(field.placeholder.ifBlank { field.description }) },
                                visualTransformation =
                                    if (field.isSecret) PasswordVisualTransformation() else VisualTransformation.None,
                                singleLine = field.kind != "json",
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                if (visibleFields.isNotEmpty()) {
                    HermesButton(
                        text = if (busy) "保存中…" else "保存配置并启用",
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            scope.launch {
                                busy = true
                                error = null
                                try {
                                    val submitted = buildSubmittedProviderValues(visibleFields, draftValues)
                                    val active = client.updateMemoryProviderConfig(profile, provider.name, submitted)
                                    notice = "已保存配置并启用提供方：$active"
                                    onUpdated()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (err: Exception) {
                                    error = err.message ?: "保存提供方配置失败"
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun buildSubmittedProviderValues(
    fields: List<MemoryProviderField>,
    drafts: Map<String, String>,
): Map<String, Any> =
    buildMap {
        fields.forEach { field ->
            val raw = drafts[field.key].orEmpty().trim()
            if (field.isSecret) {
                if (raw.isNotEmpty()) put(field.key, raw)
            } else {
                when (field.kind) {
                    "boolean", "bool" -> put(field.key, raw.equals("true", ignoreCase = true))
                    "integer" -> raw.toIntOrNull()?.let { put(field.key, it) }
                    "number" -> raw.toDoubleOrNull()?.let { put(field.key, it) }
                    else -> put(field.key, raw)
                }
            }
        }
    }
