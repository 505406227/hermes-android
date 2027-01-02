package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

internal data class SlashDraftOutcome(
    val inserted: Boolean,
    val reason: String? = null,
)

internal data class SlashDispatchFeedback(
    val notice: String? = null,
    val error: String? = null,
    val shouldDismiss: Boolean = false,
)

internal fun resolveSlashDispatchFeedback(
    command: String,
    onSendSlashCommand: ((String) -> SlashDraftOutcome)?,
    copyCommand: (String) -> Boolean,
    insertedNotice: String = "已填入草稿，待发送确认（尚未执行）：$command",
    insertFailureFallback: String = "未能填入当前对话草稿，命令未执行；请先打开该 Bot 的可写对话",
    copiedNotice: String = "已复制命令（尚未执行），请在对话中粘贴发送：$command",
    copyFailureMessage: String = "复制失败，命令未执行；请手动输入：$command",
): SlashDispatchFeedback =
    if (onSendSlashCommand != null) {
        val outcome = onSendSlashCommand(command)
        if (outcome.inserted) {
            SlashDispatchFeedback(notice = insertedNotice, shouldDismiss = true)
        } else {
            SlashDispatchFeedback(error = outcome.reason?.takeIf(String::isNotBlank) ?: insertFailureFallback)
        }
    } else if (copyCommand(command)) {
        SlashDispatchFeedback(notice = copiedNotice)
    } else {
        SlashDispatchFeedback(error = copyFailureMessage)
    }

internal data class SkillSaveOutcome(
    val saved: Boolean,
    val error: String? = null,
    val reloadWarning: String? = null,
)

internal suspend fun saveSkillWithBestEffortReload(
    profile: String,
    client: CapabilityManagementClient,
    formatError: (Exception, String) -> String = { err, fallback ->
        err.message?.takeIf(String::isNotBlank) ?: fallback
    },
    save: suspend () -> SkillMutationResult,
): SkillSaveOutcome {
    val result =
        try {
            save()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            return SkillSaveOutcome(
                saved = false,
                error = formatError(err, "保存技能失败"),
            )
        }
    if (!result.ok) {
        return SkillSaveOutcome(
            saved = false,
            error = result.message.ifBlank { "服务端未确认技能保存成功" },
        )
    }
    if (!client.supportsGatewayRpc) {
        return SkillSaveOutcome(saved = true)
    }
    val warning =
        try {
            val reload = client.reloadSkills(profile)
            if (reload.ok) {
                null
            } else {
                val reason = reload.message.ifBlank { "服务端未确认完成" }
                "已保存技能，但热重载未完成：$reason，请手动点「重新发现」"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            val reason = formatError(err, "热重载请求失败")
            "已保存技能，但热重载未完成：$reason，请手动点「重新发现」"
        }
    return SkillSaveOutcome(saved = true, reloadWarning = warning)
}

/**
 * Skill Curator bottom sheet:
 * - Full status (`GET /api/curator`: enabled, paused, interval_hours, last_run_at, min_idle_hours,
 *   stale_after_days, archive_after_days)
 * - Pause / Resume (`PUT /api/curator/paused`) & Run Now (`POST /api/curator/run`)
 * - Pinned / Locked skills (`PUT /api/skills/lock`) and Archived skills view + Restore command
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SkillCuratorSheet(
    profile: String,
    skills: List<ManagedSkillItem>,
    client: CapabilityManagementClient,
    memoryClient: MemoryEditorClient? = null,
    onSkillsChanged: () -> Unit,
    onSendSlashCommand: ((String) -> SlashDraftOutcome)? = null,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resources = LocalResources.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var status by remember(profile) { mutableStateOf<CuratorStatus?>(null) }
    var archivedNodes by remember(profile) { mutableStateOf<List<StarMapNode>>(emptyList()) }
    var archivedError by remember(profile) { mutableStateOf<String?>(null) }
    var loading by remember(profile) { mutableStateOf(true) }
    var busy by remember(profile) { mutableStateOf(false) }
    var error by remember(profile) { mutableStateOf<String?>(null) }
    var notice by remember(profile) { mutableStateOf<String?>(null) }
    var section by remember(profile) { mutableStateOf(0) } // 0=概览, 1=已锁定/固定, 2=已归档

    fun loadAll() {
        scope.launch {
            loading = true
            error = null
            archivedError = null
            try {
                status = client.getCuratorStatus(profile)
                if (memoryClient != null) {
                    archivedNodes =
                        try {
                            memoryClient
                                .getLearningGraph(profile)
                                .nodes
                                .filter { it.kind == StarMapNodeKind.SKILL && it.state == StarMapNodeState.ARCHIVED }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (err: Exception) {
                            archivedError = capabilityActionNotice(resources, err, "无法读取已归档技能列表")
                            emptyList()
                        }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = err.message ?: "无法读取技能养护器状态"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(profile, client) { loadAll() }

    fun dispatchSlash(command: String) {
        val feedback =
            resolveSlashDispatchFeedback(
                command = command,
                onSendSlashCommand = onSendSlashCommand,
                copyCommand = { copyTextChecked(context, "Hermes 命令", it) },
            )
        notice = feedback.notice
        error = feedback.error
    }

    val sheetScheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetScheme.surfaceContainerHigh,
        contentColor = sheetScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .heightIn(max = 580.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "技能养护",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "后台自动整理、巡检和归档长期未用的学习技能",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HermesIconButton(
                    icon = AppIconName.Refresh,
                    contentDescription = "刷新养护器状态",
                    compact = true,
                    enabled = !loading && !busy,
                    onClick = ::loadAll,
                )
            }

            HermesSegmentedControl(
                options = listOf("状态与运行", "已锁定", "已归档"),
                selectedIndex = section,
                onSelect = { section = it },
                modifier = Modifier.fillMaxWidth(),
            )

            notice?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

            when {
                loading && status == null -> HermesShimmerList(count = 3, lines = 2)
                section == 0 -> {
                    val cur = status
                    Column(
                        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (cur != null) {
                            SettingsSegmentedGroup {
                                ProfileSettingsRow(
                                    title = "养护器状态",
                                    value =
                                        when {
                                            !cur.enabled -> "配置未启用"
                                            cur.paused -> "已暂停"
                                            else -> "运行中"
                                        },
                                    index = 0,
                                    count = 6,
                                    showChevron = false,
                                    trailing = {
                                        HermesTonalBadge(
                                            text =
                                                when {
                                                    !cur.enabled -> "未启用"
                                                    cur.paused -> "已暂停"
                                                    else -> "正常"
                                                },
                                            tone =
                                                when {
                                                    !cur.enabled -> HermesBadgeTone.Neutral
                                                    cur.paused -> HermesBadgeTone.Warning
                                                    else -> HermesBadgeTone.Success
                                                },
                                            tabular = false,
                                        )
                                    },
                                )
                                ProfileSettingsRow(
                                    title = "暂停后台养护",
                                    index = 1,
                                    count = 6,
                                    showChevron = false,
                                    trailing = {
                                        Switch(
                                            checked = cur.paused,
                                            enabled = !busy,
                                            colors = hermesSwitchColors(LocalPalette.current),
                                            onCheckedChange = { paused ->
                                                scope.launch {
                                                    busy = true
                                                    error = null
                                                    notice = null
                                                    try {
                                                        val updated = client.setCuratorPaused(profile, paused)
                                                        status = cur.copy(paused = updated)
                                                        notice = if (updated) "已暂停后台养护" else "已恢复后台养护"
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (err: Exception) {
                                                        error = err.message ?: "无法更新暂停状态"
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                        )
                                    },
                                )
                                ProfileSettingsRow(
                                    title = "巡检周期",
                                    value = formatCuratorHours(cur.intervalHours),
                                    index = 2,
                                    count = 6,
                                    showChevron = false,
                                )
                                ProfileSettingsRow(
                                    title = "上次运行",
                                    value = cur.lastRunAt ?: "尚未运行",
                                    index = 3,
                                    count = 6,
                                    showChevron = false,
                                )
                                ProfileSettingsRow(
                                    title = "最小空闲间隔",
                                    value = formatCuratorHours(cur.minIdleHours),
                                    index = 4,
                                    count = 6,
                                    showChevron = false,
                                )
                                ProfileSettingsRow(
                                    title = "过期 / 归档阈值",
                                    value = "${formatCuratorDays(cur.staleAfterDays)} / ${formatCuratorDays(cur.archiveAfterDays)}",
                                    index = 5,
                                    count = 6,
                                    showChevron = false,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                HermesButton(
                                    text = "立即运行一次",
                                    leadingIcon = AppIconName.Play,
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            error = null
                                            notice = null
                                            try {
                                                val receipt = client.runCuratorNow(profile)
                                                val pidNote = receipt.pid?.let { " (PID $it)" }.orEmpty()
                                                notice = "已触发技能养护任务$pidNote"
                                                loadAll()
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (err: Exception) {
                                                error = err.message ?: "启动养护任务失败"
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    },
                                )
                                HermesButton(
                                    text = "查看已归档",
                                    style = HermesButtonStyle.Tonal,
                                    enabled = !busy,
                                    onClick = { section = 2 },
                                )
                            }
                        }
                    }
                }
                section == 1 -> {
                    val lockedSkills = remember(skills) { skills.filter { it.locked } }
                    val unlockedSkills = remember(skills) { skills.filterNot { it.locked } }
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
                    ) {
                        item {
                            Text(
                                text = "已锁定/固定技能（${lockedSkills.size}）：Agent 与养护器不会自动修改或归档。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 4.dp),
                            )
                        }
                        if (lockedSkills.isEmpty()) {
                            item {
                                SettingsNoticeCard("当前没有已锁定的技能，可在下方快速锁定任意技能。")
                            }
                        } else {
                            itemsIndexed(lockedSkills, key = { _, s -> "locked:${s.name}" }) { index, skill ->
                                HermesListRow(
                                    title = skill.name,
                                    subtitle = skill.description.ifBlank { skill.category.ifBlank { skill.provenance } },
                                    modifier = Modifier.hermesSegmentedCard(index, lockedSkills.size),
                                    icon = AppIconName.Pin,
                                    trailingContent = {
                                        HermesButton(
                                            text = "解锁",
                                            style = HermesButtonStyle.Tonal,
                                            enabled = !busy,
                                            onClick = {
                                                scope.launch {
                                                    busy = true
                                                    error = null
                                                    try {
                                                        client.lockSkill(profile, skill.name, false)
                                                        notice = "已解锁技能 ${skill.name}"
                                                        onSkillsChanged()
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (err: Exception) {
                                                        error = err.message ?: "解锁失败"
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                        )
                                    },
                                )
                            }
                        }
                        if (unlockedSkills.isNotEmpty()) {
                            item {
                                SettingsSectionHeader("可锁定技能")
                            }
                            itemsIndexed(unlockedSkills, key = { _, s -> "unlock:${s.name}" }) { index, skill ->
                                HermesListRow(
                                    title = skill.name,
                                    subtitle = skill.category.ifBlank { skill.provenance },
                                    modifier = Modifier.hermesSegmentedCard(index, unlockedSkills.size),
                                    trailingContent = {
                                        HermesButton(
                                            text = "锁定",
                                            style = HermesButtonStyle.Text,
                                            enabled = !busy,
                                            onClick = {
                                                scope.launch {
                                                    busy = true
                                                    error = null
                                                    try {
                                                        client.lockSkill(profile, skill.name, true)
                                                        notice = "已锁定技能 ${skill.name}"
                                                        onSkillsChanged()
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (err: Exception) {
                                                        error = err.message ?: "锁定失败"
                                                    } finally {
                                                        busy = false
                                                    }
                                                }
                                            },
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
                else -> {
                    Column(
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text =
                                    if (memoryClient == null || archivedError != null) {
                                        "已归档技能"
                                    } else {
                                        "已归档技能（${archivedNodes.size}）"
                                    },
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            HermesButton(
                                text = "填入归档列表命令",
                                style = HermesButtonStyle.Text,
                                onClick = { dispatchSlash(client.curatorListArchivedCommand()) },
                            )
                        }
                        Text(
                            text = "以下操作仅将 /curator 命令填入对话草稿（或复制），需在对话中发送后才会执行。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        archivedError?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
                        if (memoryClient == null) {
                            Text(
                                "当前连接未提供归档技能查询，可用上方按钮填入 /curator list-archived 命令查看。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else if (archivedError == null && archivedNodes.isEmpty()) {
                            Text(
                                "暂无已归档技能。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else if (archivedNodes.isNotEmpty()) {
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
                            ) {
                                itemsIndexed(archivedNodes, key = { _, node -> node.id }) { index, node ->
                                    HermesListRow(
                                        title = node.label,
                                        subtitle = "分类：${node.category.ifBlank { "未分类" }} · 使用 ${node.useCount} 次",
                                        modifier = Modifier.hermesSegmentedCard(index, archivedNodes.size),
                                        icon = AppIconName.Archive,
                                        trailingContent = {
                                            HermesButton(
                                                text = "填入恢复命令",
                                                style = HermesButtonStyle.Tonal,
                                                onClick = { dispatchSlash(client.curatorRestoreCommand(node.id)) },
                                            )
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
}

/**
 * Inspect, edit, lock, toggle, or create a skill's `SKILL.md` (`GET/PUT /api/skills/content`, `POST /api/skills`,
 * `PUT /api/skills/{toggle,lock}`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SkillEditorSheet(
    profile: String,
    existing: ManagedSkillItem?,
    client: CapabilityManagementClient,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
    onReloadWarning: ((String) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isCreate = existing == null
    var name by remember(existing?.name) { mutableStateOf(existing?.name.orEmpty()) }
    var category by remember(existing?.name) { mutableStateOf(existing?.category.orEmpty()) }
    var content by remember(existing?.name) {
        mutableStateOf(
            if (isCreate) {
                "---\nname: \ndescription: \n---\n\n# 技能说明\n"
            } else {
                ""
            },
        )
    }
    var enabled by remember(existing?.name, existing?.enabled) { mutableStateOf(existing?.enabled ?: true) }
    var locked by remember(existing?.name, existing?.locked) { mutableStateOf(existing?.locked ?: false) }
    var loading by remember(existing?.name) { mutableStateOf(!isCreate) }
    var saving by remember(existing?.name) { mutableStateOf(false) }
    var error by remember(existing?.name) { mutableStateOf<String?>(null) }

    LaunchedEffect(existing?.name, profile) {
        if (existing == null) return@LaunchedEffect
        loading = true
        error = null
        try {
            val doc = client.getSkillContent(profile, existing.name)
            content = doc.content
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            error = err.message ?: "无法加载 SKILL.md 内容"
        } finally {
            loading = false
        }
    }

    val sheetScheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = sheetState,
        containerColor = sheetScheme.surfaceContainerHigh,
        contentColor = sheetScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (existing == null) "新建技能" else existing.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (existing != null) {
                    HermesTonalBadge(
                        text = provenanceLabel(existing.provenance),
                        tone = HermesBadgeTone.Secondary,
                        tabular = false,
                    )
                }
            }

            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

            if (existing == null) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("技能名称") },
                    placeholder = { Text("例如：release-checklist") },
                    singleLine = true,
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = category,
                    onValueChange = { category = it },
                    label = { Text("分类（可选）") },
                    placeholder = { Text("例如：devops / productivity") },
                    singleLine = true,
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HermesFilterChip(
                        label = if (enabled) "已启用" else "已停用",
                        selected = enabled,
                        enabled = !saving,
                        onClick = {
                            scope.launch {
                                saving = true
                                error = null
                                try {
                                    val next = !enabled
                                    client.toggleSkill(profile, existing.name, next)
                                    enabled = next
                                    onSaved()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (err: Exception) {
                                    error = err.message ?: "切换启用状态失败"
                                } finally {
                                    saving = false
                                }
                            }
                        },
                    )
                    HermesFilterChip(
                        label = if (locked) "已锁定防 Agent 改写" else "未锁定",
                        selected = locked,
                        enabled = !saving,
                        onClick = {
                            scope.launch {
                                saving = true
                                error = null
                                try {
                                    val next = !locked
                                    client.lockSkill(profile, existing.name, next)
                                    locked = next
                                    onSaved()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (err: Exception) {
                                    error = err.message ?: "更新锁定状态失败"
                                } finally {
                                    saving = false
                                }
                            }
                        },
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "使用 ${existing.usage} 次",
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (loading) {
                HermesShimmerList(count = 3, lines = 2)
            } else {
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("SKILL.md 内容") },
                    textStyle = HermesCodeTextStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                    enabled = !saving,
                    minLines = 8,
                    maxLines = 16,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Text,
                    enabled = !saving,
                    onClick = onDismiss,
                )
                Spacer(Modifier.width(8.dp))
                HermesButton(
                    text =
                        if (saving) {
                            "保存中…"
                        } else if (existing == null) {
                            "创建技能"
                        } else {
                            "保存 SKILL.md"
                        },
                    enabled = !saving && !loading && name.isNotBlank() && content.isNotBlank(),
                    onClick = {
                        if (saving) return@HermesButton
                        saving = true
                        error = null
                        scope.launch {
                            try {
                                val outcome =
                                    saveSkillWithBestEffortReload(
                                        profile = profile,
                                        client = client,
                                        formatError = { err, fallback ->
                                            capabilityActionNotice(resources, err, fallback)
                                        },
                                    ) {
                                        if (existing == null) {
                                            client.createSkill(
                                                profile,
                                                name.trim(),
                                                content,
                                                category.trim().ifEmpty { null },
                                            )
                                        } else {
                                            client.updateSkillContent(profile, existing.name, content)
                                        }
                                    }
                                if (!outcome.saved) {
                                    error = outcome.error ?: "保存技能失败"
                                    return@launch
                                }
                                onSaved()
                                outcome.reloadWarning?.let { onReloadWarning?.invoke(it) }
                                onDismiss()
                            } finally {
                                saving = false
                            }
                        }
                    },
                )
            }
        }
    }
}

/**
 * Pending write approval dialog for `skills.write_approval` (`/skills pending|approve|reject|diff`).
 */
@Composable
internal fun SkillWriteApprovalDialog(
    profile: String,
    client: CapabilityManagementClient,
    onSendSlashCommand: ((String) -> SlashDraftOutcome)?,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var enabled by remember(profile) { mutableStateOf(false) }
    var loading by remember(profile) { mutableStateOf(true) }
    var busy by remember(profile) { mutableStateOf(false) }
    var error by remember(profile) { mutableStateOf<String?>(null) }
    var notice by remember(profile) { mutableStateOf<String?>(null) }
    var targetId by remember(profile) { mutableStateOf("") }

    LaunchedEffect(profile, client) {
        loading = true
        error = null
        notice = null
        try {
            enabled = client.getSkillsWriteApproval(profile)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            error = err.message ?: "无法读取写入审批配置"
        } finally {
            loading = false
        }
    }

    fun trigger(cmd: String) {
        val feedback =
            resolveSlashDispatchFeedback(
                command = cmd,
                onSendSlashCommand = onSendSlashCommand,
                copyCommand = { copyTextChecked(context, "Hermes 技能审批命令", it) },
                insertFailureFallback = "未能填入草稿，未执行任何审批操作",
                copiedNotice = "已复制命令（尚未执行），请在对话中粘贴发送：$cmd",
                copyFailureMessage = "复制失败，未执行任何审批操作；请手动输入：$cmd",
            )
        notice = feedback.notice
        error = feedback.error
        if (feedback.shouldDismiss) onDismiss()
    }

    val dialogScheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = dialogScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = { Text("技能写入审批", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "开启后，Agent 在后台自动创建或修改技能时会暂存为待审写入，需用户明确批准才会生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "/skills 待审查看、差异、批准与拒绝需在对话中发送命令，下方按钮仅将命令填入草稿（或复制），不会立即生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                notice?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
                error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
                if (loading) {
                    HermesShimmerList(count = 2, lines = 1)
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "启用技能写入审批",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = enabled,
                            enabled = !busy,
                            colors = hermesSwitchColors(LocalPalette.current),
                            onCheckedChange = { next ->
                                scope.launch {
                                    busy = true
                                    error = null
                                    notice = null
                                    try {
                                        enabled = client.setSkillsWriteApproval(profile, next)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (err: Exception) {
                                        error = err.message ?: "保存审批开关失败"
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                }
                OutlinedTextField(
                    value = targetId,
                    onValueChange = { targetId = it },
                    label = { Text("待审写入编号（留空则操作默认项）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HermesButton(
                            text = "待审草稿",
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = { trigger(client.skillsPendingCommand()) },
                        )
                        HermesButton(
                            text = "差异草稿",
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = { trigger(client.skillsDiffCommand(targetId)) },
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HermesButton(
                            text = "批准草稿",
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = { trigger(client.skillsApproveCommand(targetId)) },
                        )
                        HermesButton(
                            text = "拒绝草稿",
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = { trigger(client.skillsRejectCommand(targetId)) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

/** A sheet in a profile-backed screen needs the original, non-null grant. A dedicated
 * client without a profile store still has its own transport authorization checks. */
internal fun skillHubTarget(
    store: BotProfileStore?,
    profile: String,
    grant: Long?,
    visible: () -> Boolean,
): () -> Boolean = { visible() && (store == null || (grant != null && store.avatarGrant(profile) == grant)) }

internal class SkillHubMutationGate(
    private val isCurrentTarget: () -> Boolean,
) {
    var entries: List<SkillHubEntry> by mutableStateOf(emptyList(), referentialEqualityPolicy())
    var searchJob: Job? by mutableStateOf(null)
    var detailJob: Job? by mutableStateOf(null)
    var busyId: String? by mutableStateOf(null)
    var sheetBusy: Boolean by mutableStateOf(false)
    val busy: Boolean get() = busyId != null || detailJob != null || sheetBusy
    var active: Boolean = true
    private var retired by mutableStateOf(false)
    val current: Boolean get() = active && !retired && isCurrentTarget()

    fun canStartSheetMutation(): Boolean = current && searchJob == null && !busy

    fun ownsSheetMutation(): Boolean = sheetBusy && current && searchJob == null

    fun retire() {
        retired = true
        cancelReads()
        entries = emptyList()
    }

    fun canStart(
        entry: SkillHubEntry,
        expectIdle: Boolean = true,
    ): Boolean =
        current &&
            searchJob == null &&
            (!expectIdle || !busy) &&
            entries.any { it === entry }

    fun ownsRequest(entry: SkillHubEntry): Boolean = busyId == entry.identifier && canStart(entry, expectIdle = false)

    fun ownsDetail(
        job: Job,
        entry: SkillHubEntry,
    ): Boolean = detailJob === job && canStart(entry, expectIdle = false)

    fun finishDetail(job: Job) {
        if (detailJob === job) detailJob = null
    }

    // A new query can replace reads immediately. A submitted install or uninstall keeps its lock.
    fun cancelReads() {
        val search = searchJob
        val detail = detailJob
        searchJob = null
        detailJob = null
        search?.cancel()
        detail?.cancel()
    }
}

/**
 * Skills Hub Browser sheet: search hub, browse official catalog, inspect preview, run security scan, install/uninstall.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SkillHubBrowseSheet(
    profile: String,
    client: CapabilityManagementClient,
    initial: HermesDeepLink.SkillInstall? = null,
    isCurrentTarget: () -> Boolean = { true },
    onInstalled: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val readScope = key(profile, client, initial) { rememberCoroutineScope() }
    val latestReadScope by rememberUpdatedState(readScope)
    val latestTarget by rememberUpdatedState(isCurrentTarget)
    val gate = remember(readScope) { SkillHubMutationGate { latestTarget() } }
    DisposableEffect(gate) {
        onDispose { gate.active = false }
    }
    var query by remember(readScope) { mutableStateOf(initial?.name.orEmpty()) }
    var error by remember(readScope) { mutableStateOf<String?>(null) }
    var notice by remember(readScope) { mutableStateOf<String?>(null) }
    var preview by remember(readScope) { mutableStateOf<SkillHubPreview?>(null) }
    var scan by remember(readScope) { mutableStateOf<SkillHubScanResult?>(null) }

    fun canStartEntry(
        targetGate: SkillHubMutationGate,
        targetScope: CoroutineScope,
        targetEntry: SkillHubEntry,
    ): Boolean = latestReadScope === targetScope && targetGate.canStart(targetEntry)

    fun <T> readDetail(
        entry: SkillHubEntry,
        fallback: String,
        request: suspend () -> T,
        display: (T) -> Unit,
    ) {
        if (!canStartEntry(gate, readScope, entry)) return
        error = null
        val job =
            readScope.launch(start = CoroutineStart.LAZY) {
                val owner = requireNotNull(coroutineContext[Job])

                fun current() = isActive && latestReadScope === readScope && gate.ownsDetail(owner, entry)

                try {
                    if (!current()) return@launch
                    val result = request()
                    if (current()) display(result)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    if (current()) error = err.message ?: fallback
                } finally {
                    gate.finishDetail(owner)
                }
            }
        gate.detailJob = job
        job.start()
    }

    fun search(requested: String) {
        if (gate.busy || gate.searchJob != null || !gate.current || latestReadScope !== readScope) return
        error = null
        notice = null
        gate.entries = emptyList()
        val job =
            readScope.launch(start = CoroutineStart.LAZY) {
                val owner = coroutineContext[Job]

                fun current() = isActive && gate.current && gate.searchJob === owner && latestReadScope === readScope

                try {
                    if (!current()) return@launch
                    if (requested.isBlank()) {
                        val sources = client.listSkillHubSources(profile)
                        if (!current()) return@launch
                        val featured = sources.featured.ifEmpty { client.listOfficialSkills(profile) }
                        if (!current()) return@launch
                        gate.entries = featured
                        if (featured.isEmpty()) error = "暂无推荐。请按名称搜索。"
                    } else {
                        val link = initial?.takeIf { requested.trim() == it.name }
                        val result =
                            client.searchSkillHub(
                                profile,
                                requested,
                                source = link?.hubSource() ?: "all",
                                limit = if (link == null) 20 else 50,
                            )
                        if (!current()) return@launch
                        gate.entries = if (link != null) result.results.filter(link::matchesSkill) else result.results
                        error =
                            when {
                                result.timedOut.isNotEmpty() -> "部分来源超时。请稍后再搜索。"
                                gate.entries.isEmpty() -> "本次结果没有匹配项。请核对名称和来源。"
                                else -> null
                            }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    if (current()) {
                        error = if (requested.isBlank()) err.message ?: "无法加载技能市场" else "搜索失败。检查连接后重试。"
                    }
                } finally {
                    if (gate.searchJob === owner) gate.searchJob = null
                }
            }
        gate.searchJob = job
        job.start()
    }

    LaunchedEffect(readScope) {
        if (initial == null && query.isBlank()) search("")
    }
    if (!gate.current) {
        SideEffect {
            gate.retire()
            preview = null
            scan = null
            error = null
            notice = null
        }
    }

    fun dismiss() {
        if (!gate.active || latestReadScope !== readScope) return
        gate.active = false
        gate.cancelReads()
        onDismiss()
    }

    val loading = gate.searchJob != null
    val sheetScheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = ::dismiss,
        sheetState = sheetState,
        containerColor = sheetScheme.surfaceContainerHigh,
        contentColor = sheetScheme.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .heightIn(max = 580.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val focus = LocalFocusManager.current
            Text(
                text = "技能市场",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            if (!gate.current) {
                SettingsNoticeCard("助手或访问权限已变化，请重新打开技能市场。", tone = HermesBadgeTone.Danger)
                HermesButton("关闭", style = HermesButtonStyle.Tonal, onClick = ::dismiss)
                return@Column
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CatalogSearchBar(
                    query = query,
                    onQueryChange = {
                        if (query != it) {
                            gate.cancelReads()
                            query = it
                            preview = null
                            scan = null
                            gate.entries = emptyList()
                            error = null
                            notice = null
                        }
                    },
                    placeholder = "搜索技能目录、标签或仓库",
                    modifier = Modifier.weight(1f).border(1.dp, sheetScheme.outlineVariant, CircleShape),
                    inputModifier = Modifier.testTag("skill-hub-search-input"),
                    onSearch = { focus.clearFocus() },
                )
                HermesButton(
                    text = "搜索",
                    enabled = !loading && !gate.busy,
                    onClick = {
                        focus.clearFocus()
                        search(query)
                    },
                )
            }

            val sourceHint =
                when {
                    initial == null -> "点「搜索」后，关键词会发送到技能市场。"
                    query.trim() == initial.name ->
                        "外部链接 · " + listOfNotNull(initial.name, initial.source).joinToString(" · ") + "。请搜索并核对来源。"
                    query.isBlank() -> "点「搜索」查看推荐技能。"
                    else -> "已修改名称。将在全部来源搜索。"
                }
            Text(sourceHint, style = MaterialTheme.typography.bodySmall, color = sheetScheme.onSurfaceVariant)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesButton(
                    text = "更新市场技能",
                    style = HermesButtonStyle.Tonal,
                    enabled = !loading && !gate.busy,
                    onClick = {
                        val targetGate = gate
                        val targetScope = readScope
                        val targetProfile = profile
                        val targetClient = client
                        if (latestReadScope !== targetScope || !targetGate.canStartSheetMutation()) {
                            return@HermesButton
                        }
                        targetGate.sheetBusy = true
                        error = null
                        notice = null
                        scope.launch {
                            if (latestReadScope !== targetScope || !targetGate.ownsSheetMutation()) {
                                if (latestReadScope === targetScope && targetGate.sheetBusy) {
                                    targetGate.sheetBusy = false
                                }
                                return@launch
                            }
                            try {
                                val receipt = targetClient.updateSkillsHub(targetProfile)
                                if (latestReadScope === targetScope && targetGate.current) {
                                    if (receipt.ok) {
                                        val pidNote = receipt.pid?.let { "（PID $it）" }.orEmpty()
                                        notice = "已提交市场技能更新任务$pidNote，完成后请点「重新发现」"
                                        onInstalled()
                                    } else {
                                        error = "服务端未确认更新任务启动"
                                    }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                if (latestReadScope === targetScope && targetGate.current) {
                                    error = capabilityActionNotice(resources, err, "市场技能更新请求未确认，请稍后核对。")
                                }
                            } finally {
                                if (latestReadScope === targetScope && targetGate.sheetBusy) {
                                    targetGate.sheetBusy = false
                                }
                            }
                        }
                    },
                )
                HermesButton(
                    text = "重新发现",
                    style = HermesButtonStyle.Tonal,
                    enabled = !loading && !gate.busy && client.supportsGatewayRpc,
                    onClick = {
                        val targetGate = gate
                        val targetScope = readScope
                        val targetProfile = profile
                        val targetClient = client
                        if (latestReadScope !== targetScope || !targetGate.canStartSheetMutation()) {
                            return@HermesButton
                        }
                        targetGate.sheetBusy = true
                        error = null
                        notice = null
                        scope.launch {
                            if (latestReadScope !== targetScope || !targetGate.ownsSheetMutation()) {
                                if (latestReadScope === targetScope && targetGate.sheetBusy) {
                                    targetGate.sheetBusy = false
                                }
                                return@launch
                            }
                            try {
                                val res = targetClient.reloadSkills(targetProfile)
                                if (latestReadScope === targetScope && targetGate.current) {
                                    if (res.ok) {
                                        notice = res.message.ifBlank { "已重新发现技能" }
                                        onInstalled()
                                    } else {
                                        error = res.message.ifBlank { "服务端未确认技能热重载完成" }
                                    }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                if (latestReadScope === targetScope && targetGate.current) {
                                    error = capabilityActionNotice(resources, err, "技能热重载失败，请检查网关连接后重试。")
                                }
                            } finally {
                                if (latestReadScope === targetScope && targetGate.sheetBusy) {
                                    targetGate.sheetBusy = false
                                }
                            }
                        }
                    },
                )
            }
            if (!client.supportsGatewayRpc) {
                Text(
                    text = "当前连接未开启实时网关，暂不支持热重载技能。",
                    style = MaterialTheme.typography.bodySmall,
                    color = sheetScheme.onSurfaceVariant,
                )
            }
            notice?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

            if (loading) {
                HermesShimmerList(count = 3, lines = 2)
            } else if (gate.entries.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
                ) {
                    itemsIndexed(gate.entries, key = { _, e -> e.identifier.ifBlank { e.name } }) { index, entry ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index, gate.entries.size)
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                HermesTonalBadge(
                                    text = entry.trustLevel.ifBlank { entry.source },
                                    tone =
                                        when (entry.trustLevel) {
                                            "builtin", "trusted" -> HermesBadgeTone.Success
                                            else -> HermesBadgeTone.Neutral
                                        },
                                    tabular = false,
                                )
                            }
                            if (initial != null) {
                                Text(
                                    text = listOf(entry.source, entry.identifier).filter(String::isNotBlank).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            if (entry.description.isNotBlank()) {
                                Text(
                                    text = entry.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                HermesButton(
                                    text = "预览",
                                    style = HermesButtonStyle.Text,
                                    enabled = !gate.busy,
                                    onClick = {
                                        readDetail(
                                            entry,
                                            "预览失败",
                                            request = { client.previewSkillHub(profile, entry.identifier) },
                                            display = { preview = it },
                                        )
                                    },
                                )
                                HermesButton(
                                    text = "安全扫描",
                                    style = HermesButtonStyle.Text,
                                    enabled = !gate.busy,
                                    onClick = {
                                        readDetail(
                                            entry,
                                            "安全扫描失败",
                                            request = { client.scanSkillHub(profile, entry.identifier) },
                                            display = { scan = it },
                                        )
                                    },
                                )
                                Spacer(Modifier.weight(1f))
                                if (entry.installed) {
                                    HermesButton(
                                        text = "卸载",
                                        style = HermesButtonStyle.Danger,
                                        enabled = !gate.busy,
                                        onClick = {
                                            val targetGate = gate
                                            val targetScope = readScope
                                            val targetProfile = profile
                                            val targetClient = client
                                            if (!canStartEntry(targetGate, targetScope, entry)) {
                                                return@HermesButton
                                            }
                                            targetGate.busyId = entry.identifier
                                            error = null
                                            scope.launch {
                                                if (latestReadScope !== targetScope || !targetGate.ownsRequest(entry)) {
                                                    if (latestReadScope === targetScope && targetGate.busyId == entry.identifier) {
                                                        targetGate.busyId = null
                                                    }
                                                    return@launch
                                                }
                                                try {
                                                    targetClient.uninstallSkillHub(targetProfile, entry.name)
                                                    if (latestReadScope === targetScope && targetGate.current) {
                                                        notice = "已提交卸载任务：${entry.name}"
                                                        onInstalled()
                                                    }
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (err: Exception) {
                                                    if (latestReadScope === targetScope && targetGate.current) {
                                                        error = err.message ?: "卸载失败"
                                                    }
                                                } finally {
                                                    if (latestReadScope === targetScope && targetGate.busyId == entry.identifier) {
                                                        targetGate.busyId = null
                                                    }
                                                }
                                            }
                                        },
                                    )
                                } else {
                                    HermesButton(
                                        text = if (gate.busyId == entry.identifier) "处理中…" else "安装",
                                        enabled = !gate.busy,
                                        onClick = {
                                            val targetGate = gate
                                            val targetScope = readScope
                                            val targetProfile = profile
                                            val targetClient = client
                                            if (!canStartEntry(targetGate, targetScope, entry)) {
                                                return@HermesButton
                                            }
                                            targetGate.busyId = entry.identifier
                                            error = null
                                            scope.launch {
                                                if (latestReadScope !== targetScope || !targetGate.ownsRequest(entry)) {
                                                    if (latestReadScope === targetScope && targetGate.busyId == entry.identifier) {
                                                        targetGate.busyId = null
                                                    }
                                                    return@launch
                                                }
                                                try {
                                                    targetClient.installSkillHub(targetProfile, entry.identifier)
                                                    if (latestReadScope === targetScope && targetGate.current) {
                                                        notice = "已提交安装任务：${entry.name}"
                                                        onInstalled()
                                                    }
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (err: Exception) {
                                                    if (latestReadScope === targetScope && targetGate.current) {
                                                        error = err.message ?: "安装失败"
                                                    }
                                                } finally {
                                                    if (latestReadScope === targetScope && targetGate.busyId == entry.identifier) {
                                                        targetGate.busyId = null
                                                    }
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

    if (!gate.current) return
    preview?.let { item ->
        val dialogScheme = MaterialTheme.colorScheme
        AlertDialog(
            onDismissRequest = { preview = null },
            containerColor = dialogScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text(item.name, style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (item.files.isNotEmpty()) {
                        Text(
                            text = "包含文件：${item.files.joinToString(", ")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                .padding(10.dp),
                    ) {
                        Text(
                            text = item.skillMd.ifBlank { "（无 SKILL.md 内容）" },
                            style = HermesCodeTextStyle,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            },
            confirmButton = { HermesButton("关闭", style = HermesButtonStyle.Tonal, onClick = { preview = null }) },
        )
    }

    scan?.let { result ->
        val dialogScheme = MaterialTheme.colorScheme
        AlertDialog(
            onDismissRequest = { scan = null },
            containerColor = dialogScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("安全扫描：${result.name}", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
            text = {
                Column(
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesTonalBadge(
                        text = "结论：${result.verdict} · 策略：${result.policy}",
                        tone =
                            when (result.policy) {
                                "allow" -> HermesBadgeTone.Success
                                "block" -> HermesBadgeTone.Danger
                                else -> HermesBadgeTone.Warning
                            },
                        tabular = false,
                    )
                    if (result.summary.isNotBlank()) {
                        Text(result.summary, style = MaterialTheme.typography.bodySmall)
                    }
                    if (result.policyReason.isNotBlank()) {
                        Text(
                            result.policyReason,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    result.findings.forEach { finding ->
                        Text(
                            text = "[${finding.severity}] ${finding.file}${finding.line?.let {
                                ":$it"
                            }.orEmpty()} — ${finding.description}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = { HermesButton("确定", onClick = { scan = null }) },
        )
    }
}

internal fun provenanceLabel(provenance: String): String =
    when (provenance) {
        "hub" -> "市场安装"
        "bundled" -> "内置"
        "external" -> "外部挂载"
        else -> "本地/学习"
    }

private fun formatCuratorHours(hours: Double?): String =
    when {
        hours == null -> "默认"
        hours == hours.toLong().toDouble() -> "${hours.toLong()} 小时"
        else -> "${String.format(Locale.US, "%.1f", hours)} 小时"
    }

private fun formatCuratorDays(days: Double?): String =
    when {
        days == null -> "默认"
        days == days.toLong().toDouble() -> "${days.toLong()} 天"
        else -> "${String.format(Locale.US, "%.1f", days)} 天"
    }

internal fun copyTextChecked(
    context: Context,
    label: String,
    text: String,
): Boolean =
    try {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        checkNotNull(clipboard).setPrimaryClip(ClipData.newPlainText(label, text))
        true
    } catch (_: RuntimeException) {
        false
    }

internal fun copyTextWithToast(
    context: Context,
    label: String,
    text: String,
    @Suppress("UNUSED_PARAMETER") toastMessage: String,
) {
    if (!copyTextChecked(context, label, text)) {
        Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
    }
}
