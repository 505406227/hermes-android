package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun BotManagementScreen(
    store: BotProfileStore,
    preferences: BotProfilePreferences,
    creator: DashboardBotCreator?,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
    creationModels: ((String) -> BotCreationCatalog)? = null,
    distributionClient: AgentDistributionClient? = null,
    profileClient: BotProfileClient? = null,
    onNewChat: ((String) -> Unit)? = null,
    onSwitchModel: ((String) -> Unit)? = null,
    onOpenTasks: ((String) -> Unit)? = null,
    onOpenMemory: ((String) -> Unit)? = null,
    onOpenCapabilities: ((String) -> Unit)? = null,
    onOpenStats: ((String) -> Unit)? = null,
    onSaveExportedArchive: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val listScroll = rememberScrollState()
    val childStates = rememberSaveableStateHolder()
    var query by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableStateOf("") }
    var lifecycleTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var distributionTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var quickPanelTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var showHidden by rememberSaveable { mutableStateOf(false) }
    var reorderMode by rememberSaveable { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var refreshing by remember(store) { mutableStateOf(false) }
    val localUiOverrides = remember { mutableStateMapOf<String, BotProfileUiPreferences>() }

    LaunchedEffect(store, revision) {
        refreshing = revision != 0 || store.directory == null
        try {
            if (revision == 0) store.refreshIfStale() else store.refresh()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // The store distinguishes a failed refresh from an empty directory.
        } finally {
            refreshing = false
        }
    }
    val revoked = store.directoryDenied || store.loginExpired
    LaunchedEffect(revoked) {
        if (revoked) {
            query = ""
            page = ""
            lifecycleTarget = null
            distributionTarget = null
            quickPanelTarget = null
            childStates.removeState("create")
            childStates.removeState("approvals")
            childStates.removeState("distribution")
            childStates.removeState("lifecycle")
        }
    }
    if (!revoked && page == "approvals") {
        childStates.SaveableStateProvider("approvals") {
            GlobalBotApprovalScreen(store, preferences) { page = "" }
        }
        return
    }
    if (!revoked && page == "create" && creator != null) {
        childStates.SaveableStateProvider("create") {
            BotCreateScreen(
                store, preferences, creator,
                onBack = { page = "" },
                onCreated = {
                    page = ""
                    onSelect(it)
                },
                creationModels = creationModels,
                onConfirmed = { childStates.removeState("create") },
            )
        }
        return
    }
    if (!revoked && page == "distribution" && distributionClient != null) {
        childStates.SaveableStateProvider("distribution") {
            AgentDistributionScreen(
                client = distributionClient,
                existingProfiles = store.directory?.profiles.orEmpty().toSet(),
                initialExportProfile = distributionTarget ?: store.directory?.defaultProfile ?: "default",
                onBack = {
                    page = ""
                    distributionTarget = null
                },
                onImported = { importedName ->
                    statusBanner = "已导入并校验 Agent @$importedName"
                    revision++
                },
                onSaveExportedArchive = onSaveExportedArchive,
            )
        }
        return
    }
    val editId = lifecycleTarget
    if (!revoked && page == "lifecycle" && editId != null) {
        childStates.SaveableStateProvider("lifecycle") {
            val summary = store.summaries[editId]
            val currentUi =
                localUiOverrides[editId]
                    ?: summary?.let(::parseBotUiPreferences)
                    ?: BotProfileUiPreferences()
            AgentLifecycleEditorScreen(
                profileId = editId,
                summary = summary,
                details = store.details[editId],
                uiPreferences = currentUi,
                distributionClient = distributionClient,
                profileClient = profileClient,
                onBack = {
                    page = ""
                    lifecycleTarget = null
                },
                onUpdated = { updatedPrefs ->
                    if (updatedPrefs != null) localUiOverrides[editId] = updatedPrefs
                    revision++
                },
                onRenamed = { oldId, newId ->
                    localUiOverrides.remove(oldId)?.let { localUiOverrides[newId] = it }
                    lifecycleTarget = newId
                    statusBanner = "已将 @$oldId 重命名为 @$newId"
                    revision++
                },
                onDeleted = { deletedId ->
                    localUiOverrides.remove(deletedId)
                    page = ""
                    lifecycleTarget = null
                    statusBanner = "已删除 Agent @$deletedId"
                    revision++
                },
            )
        }
        return
    }

    val allIds = store.directory?.profiles.orEmpty()
    val prefsById =
        remember(allIds, store.summaries.toMap(), localUiOverrides.toMap()) {
            allIds.associateWith { id ->
                localUiOverrides[id]
                    ?: store.summaries[id]?.let(::parseBotUiPreferences)
                    ?: BotProfileUiPreferences()
            }
        }
    val hiddenCount = prefsById.values.count { it.hidden }
    val ordered = sortBotProfileIds(allIds, prefsById, includeHidden = showHidden)
    val visible =
        ordered.filter { id ->
            val key = query.trim()
            key.isEmpty() ||
                id.contains(key, true) ||
                store.summaries[id]?.label?.contains(key, true) == true ||
                store.details[id]?.description?.contains(key, true) == true
        }

    fun moveAgent(
        id: String,
        delta: Int,
    ) {
        val currentList = ordered.toMutableList()
        val index = currentList.indexOf(id)
        val targetIndex = index + delta
        if (index < 0 || targetIndex !in currentList.indices) return
        currentList.removeAt(index)
        currentList.add(targetIndex, id)
        currentList.forEachIndexed { order, profileId ->
            val prev = prefsById[profileId] ?: BotProfileUiPreferences()
            localUiOverrides[profileId] = prev.copy(sortOrder = order)
        }
        if (profileClient != null) {
            scope.launch {
                currentList.forEachIndexed { order, profileId ->
                    val summary = store.summaries[profileId] ?: return@forEachIndexed
                    runCatching { profileClient.setSortOrder(summary, order) }
                }
            }
        }
    }

    ProfileSettingsLayout(
        title = "Bot 管理",
        onBack = onBack,
        scrollState = listScroll,
        refreshing = refreshing,
        onRefresh = { revision++ },
        action = {
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (distributionClient != null && store.directoryVerified) {
                    HermesIconButton(
                        AppIconName.Share,
                        "导入或导出 Agent",
                        onClick = {
                            distributionTarget = store.directory?.defaultProfile
                            page = "distribution"
                        },
                    )
                }
                if (creator != null && !creator.denied && store.directoryVerified) {
                    HermesIconButton(AppIconName.Add, "创建 Bot", onClick = { page = "create" })
                }
            }
        },
    ) {
        statusBanner?.let { banner ->
            SettingsNoticeCard(banner, tone = HermesBadgeTone.Success)
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("搜索名称、ID 或简介") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HermesFilterChip(
                label = if (showHidden) "显示全部" else "隐藏已归档",
                selected = showHidden,
                count = hiddenCount.takeIf { it > 0 },
                onClick = { showHidden = !showHidden },
            )
            HermesFilterChip(
                label = if (reorderMode) "完成排序" else "调整顺序",
                selected = reorderMode,
                onClick = { reorderMode = !reorderMode },
            )
            if (distributionClient != null) {
                HermesFilterChip(
                    label = "导出 / 导入",
                    selected = false,
                    onClick = {
                        distributionTarget = store.directory?.defaultProfile
                        page = "distribution"
                    },
                )
            }
        }
        SettingsSegmentedGroup {
            HermesListRow(
                title = "全局审批设置",
                modifier = Modifier.hermesSegmentedCard(0, 1),
                icon = AppIconName.Shield,
                trailingContent = { AppIcon(AppIconName.ChevronRight, size = 16.dp) },
                onClick = { page = "approvals" },
            )
        }
        when {
            store.directory == null && store.directoryError.isNotBlank() && !refreshing -> {
                SettingsNoticeCard(store.directoryError)
                HermesButton("重试", onClick = { revision++ }, style = HermesButtonStyle.Text)
            }
            store.directory == null -> SettingsProgress()
            visible.isEmpty() -> Text(if (query.isBlank()) "暂无 Bot" else "没有匹配的 Bot")
        }
        SettingsSegmentedGroup {
            visible.forEachIndexed { index, id ->
                val uiPrefs = prefsById[id] ?: BotProfileUiPreferences()
                val subtitle =
                    listOfNotNull(
                        store.summaries[id]?.label?.takeIf { it != id }?.let { "@$id" },
                        store.details[id]?.description?.takeIf(String::isNotBlank),
                        if (uiPrefs.hidden) "已隐藏" else null,
                    ).joinToString(" · ").ifBlank { null }
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index, visible.size)
                            .combinedClickable(
                                role = Role.Button,
                                onClickLabel = "打开 Bot 资料",
                                onLongClickLabel = "打开快捷面板",
                                onClick = { if (!reorderMode) onSelect(id) },
                                onLongClick = { quickPanelTarget = id },
                            ).padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AgentAvatarLongPressTarget(
                        profileId = id,
                        size = 36.dp,
                        bitmap = store.avatars[id],
                        accentColor = uiPrefs.accentColor,
                        onClick = { if (!reorderMode) onSelect(id) },
                        onLongPress = { quickPanelTarget = id },
                        modifier = Modifier.padding(start = 8.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = store.summaries[id]?.label ?: id,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (subtitle != null) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (reorderMode) {
                        HermesIconButton(
                            AppIconName.Back,
                            "上移",
                            compact = true,
                            enabled = index > 0,
                            onClick = { moveAgent(id, -1) },
                        )
                        HermesIconButton(
                            AppIconName.ChevronDown,
                            "下移",
                            compact = true,
                            enabled = index < visible.lastIndex,
                            onClick = { moveAgent(id, 1) },
                        )
                    } else {
                        if (distributionClient != null || profileClient != null) {
                            HermesIconButton(
                                AppIconName.More,
                                "管理与快捷面板",
                                compact = true,
                                onClick = { quickPanelTarget = id },
                            )
                        } else {
                            AppIcon(AppIconName.ChevronRight, size = 16.dp, modifier = Modifier.padding(end = 10.dp))
                        }
                    }
                }
            }
        }
    }

    val panelProfileId = quickPanelTarget
    if (panelProfileId != null) {
        val summary = store.summaries[panelProfileId]
        val detail = store.details[panelProfileId]
        val uiPrefs = prefsById[panelProfileId] ?: BotProfileUiPreferences()
        AgentQuickPanelSheet(
            model =
                AgentQuickPanelModel(
                    profileId = panelProfileId,
                    displayName = summary?.label ?: panelProfileId,
                    description = detail?.description.orEmpty(),
                    model = detail?.model.orEmpty(),
                    provider = detail?.provider.orEmpty(),
                    status = if (uiPrefs.hidden) AgentQuickStatus.HIDDEN else AgentQuickStatus.IDLE,
                    accentColor = uiPrefs.accentColor,
                    isDefault = panelProfileId == "default",
                    isHidden = uiPrefs.hidden,
                ),
            avatarBitmap = store.avatars[panelProfileId],
            onDismiss = { quickPanelTarget = null },
            onNewChat = onNewChat?.let { open -> { open(panelProfileId) } },
            onSwitchModel = onSwitchModel?.let { open -> { open(panelProfileId) } },
            onOpenTasks = onOpenTasks?.let { open -> { open(panelProfileId) } },
            onOpenMemory = onOpenMemory?.let { open -> { open(panelProfileId) } },
            onOpenCapabilities = onOpenCapabilities?.let { open -> { open(panelProfileId) } },
            onOpenStats = onOpenStats?.let { open -> { open(panelProfileId) } },
            onOpenExportImport =
                distributionClient?.let {
                    {
                        distributionTarget = panelProfileId
                        page = "distribution"
                    }
                },
            onOpenSettings = {
                if (distributionClient != null || profileClient != null) {
                    lifecycleTarget = panelProfileId
                    page = "lifecycle"
                } else {
                    onSelect(panelProfileId)
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentLifecycleEditorScreen(
    profileId: String,
    summary: BotProfileSummary?,
    details: BotProfileDetails?,
    uiPreferences: BotProfileUiPreferences,
    distributionClient: AgentDistributionClient?,
    profileClient: BotProfileClient?,
    onBack: () -> Unit,
    onUpdated: (BotProfileUiPreferences?) -> Unit,
    onRenamed: (oldId: String, newId: String) -> Unit = { _, _ -> },
    onDeleted: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var soulText by rememberSaveable(profileId) { mutableStateOf(details?.soul.orEmpty()) }
    var descriptionText by rememberSaveable(profileId) { mutableStateOf(details?.description.orEmpty()) }
    var providerText by rememberSaveable(profileId) { mutableStateOf(details?.provider.orEmpty()) }
    var modelText by rememberSaveable(profileId) { mutableStateOf(details?.model.orEmpty()) }
    var hidden by rememberSaveable(profileId) { mutableStateOf(uiPreferences.hidden) }
    var accentColor by rememberSaveable(profileId) { mutableStateOf(uiPreferences.accentColor) }
    var customHexInput by rememberSaveable(profileId) {
        mutableStateOf(uiPreferences.accentColor?.removePrefix("custom:")?.takeIf { it.startsWith("#") }.orEmpty())
    }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameDraft by remember(profileId) { mutableStateOf(summary?.label ?: profileId) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var settlementNotice by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(profileId, distributionClient) {
        if (distributionClient != null) {
            runCatching { distributionClient.getSoul(profileId) }.getOrNull()?.let { doc ->
                soulText = doc.content
            }
        }
    }

    fun launchAction(
        successMessage: String? = null,
        onFailure: (() -> Unit)? = null,
        block: suspend () -> Unit,
    ) {
        if (busy) return
        busy = true
        error = null
        feedback = null
        scope.launch {
            try {
                block()
                if (successMessage != null) feedback = successMessage
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                onFailure?.invoke()
                error = botProfileFeedback(failure, writing = true)
            } finally {
                busy = false
            }
        }
    }

    ProfileSettingsLayout(
        title = "管理 @$profileId",
        onBack = onBack,
        backEnabled = !busy,
    ) {
        feedback?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
        error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
        settlementNotice?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
        if (busy) SettingsProgress()

        SettingsSectionHeader("外观与显示")
        HermesListRow(
            title = "在列表中隐藏此 Agent",
            subtitle = "不会删除会话或配置，随时可重新显示",
            modifier = Modifier.hermesSegmentedCard(0, 1),
            trailingContent = { Switch(checked = hidden, onCheckedChange = null, enabled = !busy) },
            enabled = !busy,
            onClick = {
                val previous = hidden
                val next = !hidden
                hidden = next
                val updated = uiPreferences.copy(hidden = next, accentColor = accentColor)
                if (profileClient != null && summary != null) {
                    launchAction(
                        successMessage = if (next) "已隐藏 Agent" else "已恢复显示",
                        onFailure = { hidden = previous },
                    ) {
                        profileClient.setHidden(summary, next)
                        onUpdated(updated)
                    }
                } else {
                    onUpdated(updated)
                }
            },
        )

        SettingsSectionHeader("Agent 强调色")
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OFFICIAL_AGENT_ACCENT_SWATCHES.forEach { swatch ->
                val color = resolveAgentAccentSwatchColor(swatch) ?: MaterialTheme.colorScheme.primary
                val selected = accentColor == swatch
                Box(
                    modifier =
                        Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(color, CircleShape)
                            .border(
                                width = if (selected) 3.dp else 1.dp,
                                color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant,
                                shape = CircleShape,
                            ).clickable(enabled = !busy) {
                                val previous = accentColor
                                accentColor = swatch
                                val updated = uiPreferences.copy(hidden = hidden, accentColor = swatch)
                                if (profileClient != null && summary != null) {
                                    launchAction(
                                        successMessage = "已更新强调色",
                                        onFailure = { accentColor = previous },
                                    ) {
                                        profileClient.setAccentColor(summary, swatch)
                                        onUpdated(updated)
                                    }
                                } else {
                                    onUpdated(updated)
                                }
                            },
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) AppIcon(AppIconName.Check, size = 16.dp, tint = MaterialTheme.colorScheme.surface)
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = customHexInput,
                onValueChange = { customHexInput = it },
                label = { Text("自定义 Hex (#RRGGBB)") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            HermesButton(
                text = "应用色值",
                style = HermesButtonStyle.Tonal,
                enabled = !busy && normalizeAgentAccentColor(customHexInput) != null,
                onClick = {
                    val normalized = normalizeAgentAccentColor(customHexInput) ?: return@HermesButton
                    val previous = accentColor
                    accentColor = normalized
                    val updated = uiPreferences.copy(hidden = hidden, accentColor = normalized)
                    if (profileClient != null && summary != null) {
                        launchAction(
                            successMessage = "已保存自定义强调色",
                            onFailure = { accentColor = previous },
                        ) {
                            profileClient.setAccentColor(summary, normalized)
                            onUpdated(updated)
                        }
                    } else {
                        onUpdated(updated)
                    }
                },
            )
        }

        if (distributionClient != null) {
            SettingsSectionHeader("SOUL.md 角色设定")
            OutlinedTextField(
                value = soulText,
                onValueChange = { soulText = it },
                label = { Text("SOUL.md 内容") },
                minLines = 6,
                modifier = Modifier.fillMaxWidth().testTag("soul-editor-field"),
            )
            HermesButton(
                text = "保存 SOUL.md",
                enabled = !busy,
                onClick = {
                    launchAction("SOUL.md 已保存") {
                        distributionClient.updateSoul(profileId, soulText)
                        onUpdated(null)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            SettingsSectionHeader("简介与自动摘要")
            OutlinedTextField(
                value = descriptionText,
                onValueChange = { descriptionText = it },
                label = { Text("角色简介（用于多代理路由）") },
                minLines = 2,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                HermesButton(
                    text = "保存简介",
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        launchAction("简介已保存") {
                            descriptionText = distributionClient.updateDescription(profileId, descriptionText)
                            onUpdated(null)
                        }
                    },
                )
                HermesButton(
                    text = "AI 自动生成",
                    style = HermesButtonStyle.Tonal,
                    leadingIcon = AppIconName.Sparkle,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        launchAction {
                            val outcome = distributionClient.describeAuto(profileId, overwrite = true)
                            if (outcome.ok) {
                                descriptionText = outcome.description
                                feedback = "已自动生成并保存简介"
                                onUpdated(null)
                            } else {
                                error = outcome.reason ?: "自动生成简介未能完成"
                            }
                        }
                    },
                )
            }

            SettingsSectionHeader("默认模型配置")
            OutlinedTextField(
                value = providerText,
                onValueChange = { providerText = it },
                label = { Text("服务商 ID（如 anthropic / openai-api / nous）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = modelText,
                onValueChange = { modelText = it },
                label = { Text("默认模型 ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            HermesButton(
                text = "保存默认模型",
                style = HermesButtonStyle.Tonal,
                enabled = !busy && providerText.isNotBlank() && modelText.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    launchAction("已更新默认模型") {
                        distributionClient.updateModel(profileId, providerText, modelText)
                        onUpdated(null)
                    }
                },
            )

            SettingsSectionHeader("生命周期操作")
            SettingsSegmentedGroup {
                HermesListRow(
                    title = if (profileId == "default") "修改显示名称" else "重命名 Agent",
                    subtitle = if (profileId == "default") "仅修改展示称呼，保留 default 标识" else "同步迁移配置与目录",
                    icon = AppIconName.Edit,
                    modifier = Modifier.hermesSegmentedCard(0, if (profileId == "default") 1 else 2),
                    enabled = !busy,
                    onClick = { showRenameDialog = true },
                )
                if (profileId != "default") {
                    HermesListRow(
                        title = "删除 Agent",
                        subtitle = "永久删除此 Agent 配置与状态目录，不可恢复",
                        icon = AppIconName.Trash,
                        modifier = Modifier.hermesSegmentedCard(1, 2),
                        enabled = !busy,
                        onClick = { showDeleteDialog = true },
                    )
                }
            }
        }
    }

    if (showRenameDialog && distributionClient != null) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text(if (profileId == "default") "修改显示名称" else "重命名 @$profileId") },
            text = {
                OutlinedTextField(
                    value = renameDraft,
                    onValueChange = { renameDraft = it },
                    label = { Text(if (profileId == "default") "新显示名称" else "新 Agent ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && renameDraft.isNotBlank(),
                    onClick = {
                        showRenameDialog = false
                        launchAction("重命名已完成") {
                            val result = distributionClient.renameProfile(profileId, renameDraft)
                            if (profileId != "default" && result.name != profileId) {
                                onRenamed(profileId, result.name)
                            } else {
                                onUpdated(null)
                            }
                        }
                    },
                ) { Text("确认") }
            },
            dismissButton = { TextButton(onClick = { showRenameDialog = false }) { Text("取消") } },
        )
    }

    if (showDeleteDialog && distributionClient != null) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("确认删除 @$profileId？") },
            text = { Text("将停止该 Agent 的独立网关并移除其目录。请先确认已完成必要导出备份。") },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        showDeleteDialog = false
                        launchAction {
                            val result = distributionClient.deleteProfile(profileId)
                            if (result.settlementPending) {
                                settlementNotice =
                                    buildString {
                                        append("目录已删除，但身份清理仍在等待完成。")
                                        result.retryCommand?.let { append("\n可重试命令：$it") }
                                    }
                            }
                            onDeleted(profileId)
                        }
                    },
                ) { Text("确认删除") }
            },
            dismissButton = { TextButton(onClick = { showDeleteDialog = false }) { Text("取消") } },
        )
    }
}

@Composable
internal fun AgentDistributionScreen(
    client: AgentDistributionClient,
    existingProfiles: Set<String>,
    initialExportProfile: String,
    onBack: () -> Unit,
    onImported: (String) -> Unit,
    onSaveExportedArchive: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable { mutableIntStateOf(0) } // 0 = Export, 1 = Import
    var exportProfile by rememberSaveable { mutableStateOf(initialExportProfile.ifBlank { "default" }) }
    var formatIndex by rememberSaveable { mutableIntStateOf(0) }
    var includePersona by rememberSaveable { mutableStateOf(true) }
    var includeConfig by rememberSaveable { mutableStateOf(true) }
    var includeMcp by rememberSaveable { mutableStateOf(true) }
    var includeSkills by rememberSaveable { mutableStateOf(true) }
    var includeCron by rememberSaveable { mutableStateOf(true) }
    var includeDesktopOverlay by rememberSaveable { mutableStateOf(true) }
    // Explicit opt-in defaults to false.
    var includePersonalMemory by rememberSaveable { mutableStateOf(false) }
    var includeUserProfile by rememberSaveable { mutableStateOf(false) }
    var includeSessions by rememberSaveable { mutableStateOf(false) }
    var distVersion by rememberSaveable { mutableStateOf("1.0.0") }
    var distAuthor by rememberSaveable { mutableStateOf("") }
    var distLicense by rememberSaveable { mutableStateOf("MIT") }
    var distHermesRequires by rememberSaveable { mutableStateOf(">=1.0.8") }
    var distEnvNames by rememberSaveable { mutableStateOf("") }

    var importArchivePath by rememberSaveable { mutableStateOf("") }
    var importYamlText by rememberSaveable { mutableStateOf("") }
    var importTargetName by rememberSaveable { mutableStateOf("") }
    var preview by remember { mutableStateOf<AgentImportPreview?>(null) }
    var scrubReport by remember { mutableStateOf<ScrubReport?>(null) }
    var exportedArchiveBytes by remember { mutableStateOf<ByteArray?>(null) }
    var exportedArchiveName by remember { mutableStateOf("") }
    var exportedYamlPreview by remember { mutableStateOf<String?>(null) }
    var exportedEnvTemplate by remember { mutableStateOf<String?>(null) }
    var verification by remember { mutableStateOf<PostImportVerification?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    val saveDocumentLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
            val bytes = exportedArchiveBytes ?: return@rememberLauncherForActivityResult
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(bytes)
                            out.flush()
                        } ?: error("无法打开所选目标文件")
                    }
                    notice = "已将脱敏归档保存至所选位置（${bytes.size} 字节）"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (ex: Exception) {
                    error = ex.message ?: "保存导出归档失败"
                }
            }
        }

    val selectedFormat =
        if (formatIndex == 0) AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ else AgentExportFormat.DISTRIBUTION_YAML_BUNDLE

    ProfileSettingsLayout(
        title = "Agent 导出与导入",
        onBack = onBack,
        backEnabled = !busy,
    ) {
        HermesSegmentedControl(
            options = listOf("导出 Agent", "导入 Agent"),
            selectedIndex = tab,
            onSelect = { tab = it },
            modifier = Modifier.fillMaxWidth(),
        )
        notice?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
        error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
        if (busy) SettingsProgress()

        if (tab == 0) {
            SettingsNoticeCard(
                "安全脱敏保护：auth.json、.env、网关会话凭据与 SQLite 数据库将强制剔除；配置中的密钥封装将自动替换为 ***。",
                tone = HermesBadgeTone.Secondary,
            )
            OutlinedTextField(
                value = exportProfile,
                onValueChange = { exportProfile = it },
                label = { Text("待导出 Agent ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            HermesSegmentedControl(
                options = AgentExportFormat.entries.map { it.label },
                selectedIndex = formatIndex,
                onSelect = { formatIndex = it },
                modifier = Modifier.fillMaxWidth(),
            )
            SettingsSectionHeader("标准内容")
            ExportCheckboxRow("SOUL.md 角色设定", includePersona) { includePersona = it }
            ExportCheckboxRow("config.yaml 通用配置（自动脱敏）", includeConfig) { includeConfig = it }
            ExportCheckboxRow("mcp.json MCP 服务清单", includeMcp) { includeMcp = it }
            ExportCheckboxRow("skills/ 技能包", includeSkills) { includeSkills = it }
            ExportCheckboxRow("cron/jobs.json 定时任务定义", includeCron) { includeCron = it }
            ExportCheckboxRow("desktop.json 外观主题与布局叠层", includeDesktopOverlay) { includeDesktopOverlay = it }

            if (selectedFormat == AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ) {
                SettingsSectionHeader("个人数据（默认关闭，须显式勾选）")
                ExportCheckboxRow("包含个人记忆（memories/MEMORY.md）", includePersonalMemory) { includePersonalMemory = it }
                ExportCheckboxRow("包含用户画像（memories/USER.md）", includeUserProfile) { includeUserProfile = it }
                ExportCheckboxRow("包含历史会话（sessions/）", includeSessions) { includeSessions = it }
            } else {
                SettingsSectionHeader("distribution.yaml 分发元数据")
                OutlinedTextField(
                    value = distVersion,
                    onValueChange = { distVersion = it },
                    label = { Text("版本号 (SemVer)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = distHermesRequires,
                    onValueChange = { distHermesRequires = it },
                    label = { Text("最低 Hermes 版本约束 (hermes_requires)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = distAuthor,
                    onValueChange = { distAuthor = it },
                    label = { Text("作者（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = distLicense,
                    onValueChange = { distLicense = it },
                    label = { Text("开源协议（如 MIT / Apache-2.0）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = distEnvNames,
                    onValueChange = { distEnvNames = it },
                    label = { Text("所需环境变量 env_requires（逗号分隔，如 OPENAI_API_KEY）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            HermesButton(
                text = if (selectedFormat == AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ) "生成脱敏 .tar.gz 归档" else "生成可分享分发包",
                enabled = !busy && nativeProfileName.matches(exportProfile.trim()),
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    busy = true
                    error = null
                    notice = null
                    scrubReport = null
                    exportedArchiveBytes = null
                    exportedArchiveName = ""
                    exportedYamlPreview = null
                    exportedEnvTemplate = null
                    scope.launch {
                        try {
                            val selection =
                                AgentExportSelection(
                                    format = selectedFormat,
                                    includePersona = includePersona,
                                    includeConfig = includeConfig,
                                    includeMcp = includeMcp,
                                    includeSkills = includeSkills,
                                    includeCron = includeCron,
                                    includeDesktopOverlay = includeDesktopOverlay,
                                    includePersonalMemory = includePersonalMemory,
                                    includeUserProfile = includeUserProfile,
                                    includeSessions = includeSessions,
                                )
                            val target = exportProfile.trim()
                            if (selectedFormat == AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ) {
                                val result = client.downloadProfileArchive(target, selection)
                                scrubReport = result.report
                                exportedArchiveBytes = result.archiveBytes
                                exportedArchiveName = "$target.tar.gz"
                                notice =
                                    "已完成脱敏导出（${result.archiveBytes.size} 字节，包含 ${result.report.includedFiles.size} 个文件，拦截 ${result.report.excludedFiles.size} 项敏感/未选内容）"
                            } else {
                                val envReqs =
                                    distEnvNames
                                        .split(',', '\n')
                                        .map(String::trim)
                                        .filter(String::isNotEmpty)
                                        .map { DistributionEnvRequirement(name = it) }
                                val manifest =
                                    DistributionManifest(
                                        name = target,
                                        version = distVersion.trim().ifBlank { "1.0.0" },
                                        hermesRequires = distHermesRequires.trim(),
                                        author = distAuthor.trim(),
                                        license = distLicense.trim(),
                                        envRequires = envReqs,
                                    )
                                val bundle = client.exportDistributionBundle(target, manifest, selection)
                                scrubReport = bundle.report
                                exportedArchiveBytes = bundle.archiveBytes
                                exportedArchiveName = "$target-distribution.tar.gz"
                                exportedYamlPreview = bundle.manifestYaml
                                exportedEnvTemplate = bundle.envTemplate
                                notice = "已生成 distribution.yaml 与脱敏分发归档（${bundle.archiveBytes.size} 字节）"
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            error = botProfileFeedback(failure, writing = true)
                        } finally {
                            busy = false
                        }
                    }
                },
            )
            scrubReport?.let { report ->
                SettingsNoticeCard(
                    "脱敏报告：已打包 ${report.includedFiles.size} 项 · 已排除 ${report.excludedFiles.size} 项 · 已清洗密钥 ${report.secretsScrubbedCount} 处",
                    tone = HermesBadgeTone.Primary,
                )
            }
            val readyBytes = exportedArchiveBytes
            if (readyBytes != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "保存 $exportedArchiveName",
                        leadingIcon = AppIconName.Download,
                        modifier = Modifier.weight(1f).testTag("save-exported-archive-btn"),
                        onClick = {
                            if (onSaveExportedArchive != null) {
                                onSaveExportedArchive(exportedArchiveName, "application/gzip", readyBytes)
                            } else {
                                saveDocumentLauncher.launch(exportedArchiveName.ifBlank { "agent.tar.gz" })
                            }
                        },
                    )
                    exportedYamlPreview?.let { yamlText ->
                        HermesButton(
                            text = "复制 YAML",
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Copy,
                            onClick = {
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText(DISTRIBUTION_MANIFEST_FILENAME, yamlText))
                                notice = "已复制 distribution.yaml"
                            },
                        )
                    }
                }
                exportedEnvTemplate?.takeIf(String::isNotBlank)?.let { envText ->
                    HermesButton(
                        text = "复制 .env.template",
                        style = HermesButtonStyle.Text,
                        leadingIcon = AppIconName.Copy,
                        onClick = {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText(".env.template", envText))
                            notice = "已复制 .env.template"
                        },
                    )
                }
            }
            exportedYamlPreview?.let { yaml ->
                Text(yaml, style = HermesCodeTextStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            SettingsSectionHeader("导入来源与冲突预检")
            OutlinedTextField(
                value = importArchivePath,
                onValueChange = { importArchivePath = it },
                label = { Text("服务端 .tar.gz 归档路径（用于官方导入接口）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = importTargetName,
                onValueChange = { importTargetName = it },
                label = { Text("目标 Agent 名称覆盖（可选，禁止使用 default）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = importYamlText,
                onValueChange = { importYamlText = it },
                label = { Text("粘贴 distribution.yaml 以执行依赖与版本预检（可选）") },
                minLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                HermesButton(
                    text = "依赖与冲突预检",
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy && importYamlText.isNotBlank(),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        error = null
                        preview =
                            try {
                                inspectDistributionYamlForImport(
                                    yamlText = importYamlText,
                                    existingProfiles = existingProfiles,
                                    targetNameOverride = importTargetName.takeIf(String::isNotBlank),
                                )
                            } catch (ex: Exception) {
                                error = ex.message ?: "无法解析 distribution.yaml"
                                null
                            }
                    },
                )
                HermesButton(
                    text = "导入并校验",
                    enabled = !busy && importArchivePath.isNotBlank() && (preview == null || preview?.canImport == true),
                    modifier = Modifier.weight(1f),
                    onClick = {
                        busy = true
                        error = null
                        notice = null
                        verification = null
                        scope.launch {
                            try {
                                val reqs = preview?.manifest?.envRequires.orEmpty()
                                val verified =
                                    client.importAndVerifyProfile(
                                        archivePath = importArchivePath,
                                        overrideName = importTargetName.takeIf(String::isNotBlank),
                                        requiredEnvVars = reqs,
                                    )
                                verification = verified
                                if (verified.verified) {
                                    notice = "已导入并完成运行前校验：@${verified.profileName}"
                                    onImported(verified.profileName)
                                } else {
                                    error = verified.issues.joinToString("；")
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = botProfileFeedback(failure, writing = true)
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
            preview?.let { p ->
                SettingsSectionHeader("预检结果")
                SettingsNoticeCard(
                    text =
                        buildString {
                            append("目标名称：@${p.targetName}")
                            if (p.nameConflict) append("（与现有 Agent 冲突）")
                            p.manifest?.let { m -> append("\n版本：${m.version} · 约束：${m.hermesRequires.ifBlank { "无" }}") }
                            if (p.missingRequiredEnvVars.isNotEmpty()) {
                                append("\n缺少必需环境变量：${p.missingRequiredEnvVars.joinToString(", ")}")
                            }
                            if (p.warnings.isNotEmpty()) {
                                append("\n提示：\n• ${p.warnings.joinToString("\n• ")}")
                            }
                        },
                    tone = if (p.canImport && !p.nameConflict) HermesBadgeTone.Primary else HermesBadgeTone.Warning,
                )
            }
            verification?.let { v ->
                SettingsSectionHeader("导入后运行校验")
                SettingsNoticeCard(
                    text =
                        buildString {
                            append("名单登记：${if (v.profilePresent) "通过" else "缺失"}")
                            append(" · 配置可读：${if (v.soulReadable) "通过" else "异常"}")
                            if (v.desktopOverlay != null) append(" · 已识别外观叠层")
                            if (v.issues.isNotEmpty()) append("\n待处理：${v.issues.joinToString("；")}")
                        },
                    tone = if (v.verified) HermesBadgeTone.Success else HermesBadgeTone.Warning,
                )
            }
        }
    }
}

@Composable
private fun ExportCheckboxRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable { onCheckedChange(!checked) }
                .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
    }
}

private data class ApprovalChange(
    val mode: BotApprovalMode,
    val targets: Map<String, Long>,
    val changeDefault: Boolean = false,
)

@Composable
private fun GlobalBotApprovalScreen(
    store: BotProfileStore,
    prefs: BotProfilePreferences,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val batch = remember(store, prefs) { BotApprovalBatch(store, prefs) }
    var defaults by remember { mutableStateOf(prefs.approvalDefaults()) }
    var review by remember { mutableStateOf<ApprovalChange?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var last by remember { mutableStateOf<ApprovalBatchResult?>(null) }
    var independent by remember { mutableStateOf<Pair<String, Long>?>(null) }
    val profiles = store.directory?.profiles.orEmpty()
    var refreshing by remember { mutableStateOf(false) }

    suspend fun readModes(force: Boolean = false) = coroutineScope {
        for (id in store.directory?.profiles.orEmpty()) {
            launch {
                try {
                    store.readApprovalIfStale(id, force)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The store retains permitted values only for temporary read failures.
                }
            }
        }
    }

    LaunchedEffect(profiles, store.directoryVerified, busy, refreshing) {
        if (!busy && !refreshing && store.directoryVerified) readModes()
    }

    fun refresh() {
        if (busy || refreshing) return
        refreshing = true
        failure = null
        scope.launch {
            try {
                store.refreshDirectory()
                readModes(force = true)
            } catch (error: Exception) {
                failure = botProfileFeedback(error)
            } finally {
                refreshing = false
            }
        }
    }

    fun apply(change: ApprovalChange) {
        if (busy || refreshing) return
        if (!store.directoryVerified || change.targets.any { (id, grant) -> store.avatarGrant(id) != grant }) {
            review = null
            failure = "Bot 名单已变化，请重新选择"
            return
        }
        busy = true
        last = null
        failure = null
        review = null
        scope.launch {
            try {
                if (change.changeDefault) {
                    prefs.saveApprovalDefaults(change.mode, defaults.inheritNew)
                    defaults = prefs.approvalDefaults()
                }
                last = batch.apply(change.targets, change.mode)
            } catch (error: Exception) {
                failure = botProfileFeedback(error)
            } finally {
                busy = false
            }
        }
    }

    ProfileSettingsLayout("全局审批设置", onBack, backEnabled = !busy, refreshing = refreshing, onRefresh = ::refresh) {
        SettingsSectionHeader("默认审批模式")
        SettingsSegmentedGroup {
            BotApprovalMode.entries.forEachIndexed { index, mode ->
                HermesListRow(
                    title = mode.label,
                    modifier = Modifier.hermesSegmentedCard(index, BotApprovalMode.entries.size),
                    selected = mode == defaults.mode,
                    enabled = !busy && !refreshing && store.directoryVerified,
                    trailingContent = { if (mode == defaults.mode) AppIcon(AppIconName.Check, size = 18.dp) },
                    onClick = {
                        if (defaults.mode != mode) review = ApprovalChange(mode, batch.targets(false), true)
                    },
                )
            }
        }
        HermesListRow(
            title = "新 Bot 自动继承",
            subtitle = "用于这个账号从本机创建的 Bot",
            trailingContent = { Switch(checked = defaults.inheritNew, onCheckedChange = null, enabled = !busy) },
            enabled = !busy,
            onClick = {
                prefs.saveApprovalDefaults(defaults.mode, !defaults.inheritNew)
                defaults = prefs.approvalDefaults()
            },
        )
        HermesButton(
            "应用到所有现有 Bot",
            onClick = { review = ApprovalChange(defaults.mode, batch.targets(true)) },
            enabled = !busy && !refreshing && store.directoryVerified && profiles.isNotEmpty(),
            style = HermesButtonStyle.Tonal,
        )
        failure?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
        if (busy) SettingsProgress()
        val result = last
        if (result != null) {
            if (result.failed.isNotEmpty()) {
                SettingsNoticeCard("未完成  " + result.failed.keys.joinToString("、"))
                HermesButton(
                    "仅重试未完成项", onClick = { apply(ApprovalChange(defaults.mode, result.failed)) },
                    enabled = !busy && !refreshing && store.directoryVerified,
                )
            }
        }
        SettingsSectionHeader("单独设置")
        if (!store.directoryVerified && profiles.isEmpty() && store.directoryError.isNotBlank()) {
            Text("无法读取 Bot 名单，请下拉刷新")
        }
        SettingsSegmentedGroup {
            profiles.forEachIndexed { index, id ->
                val following = prefs.followsApproval(id)
                val mode = store.cachedApproval(id)
                val reading = mode?.label
                HermesListRow(
                    title = store.summaries[id]?.label ?: id,
                    subtitle =
                        when {
                            result?.failed?.containsKey(id) == true -> "未应用"
                            following && mode == defaults.mode && prefs.approvalVerified(id) -> "跟随默认 · $reading"
                            following && reading != null -> "当前 · $reading"
                            reading != null -> "单独设置 · $reading"
                            else -> null
                        },
                    modifier = Modifier.hermesSegmentedCard(index, profiles.size),
                    enabled = store.directoryVerified && !busy && !refreshing,
                    onClick = {
                        if (following) {
                            independent = id to store.profileGrant(id)
                        } else {
                            review = ApprovalChange(defaults.mode, mapOf(id to store.profileGrant(id)))
                        }
                    },
                )
            }
        }
    }
    review?.let { change ->
        val exceptions = change.targets.keys.filterNot(prefs::followsApproval)
        AlertDialog(
            onDismissRequest = { review = null },
            title = { Text("应用「${change.mode.label}」？") },
            text = {
                Column {
                    if (change.mode == BotApprovalMode.Off) Text("这些 Bot 将跳过常规审批。手机系统权限仍需单独授权。")
                    Text(if (change.targets.isEmpty()) "只修改默认值。" else "本次更新  " + change.targets.keys.joinToString("、"))
                    if (exceptions.isNotEmpty()) Text("改为跟随默认  " + exceptions.joinToString("、"))
                }
            },
            confirmButton = { TextButton(onClick = { apply(change) }) { Text("确认应用") } },
            dismissButton = { TextButton(onClick = { review = null }) { Text("取消") } },
        )
    }
    independent?.let { (id, grant) ->
        AlertDialog(
            onDismissRequest = { independent = null },
            title = { Text("将 @$id 改为独立设置？") },
            text = { Text("保留它目前的服务器设置。以后可在 Bot 资料中单独更改。") },
            confirmButton = {
                TextButton(onClick = {
                    if (store.directoryVerified && store.avatarGrant(id) == grant) {
                        prefs.setApprovalFollow(id, false)
                        last = null
                    } else {
                        failure = "Bot 名单已变化，请重新选择"
                    }
                    independent = null
                }) { Text("独立设置") }
            },
            dismissButton = { TextButton(onClick = { independent = null }) { Text("取消") } },
        )
    }
}

@Composable
internal fun BotCreateScreen(
    store: BotProfileStore,
    prefs: BotProfilePreferences,
    creator: DashboardBotCreator,
    onBack: () -> Unit,
    onCreated: (String) -> Unit,
    creationModels: ((String) -> BotCreationCatalog)? = null,
    onConfirmed: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val provisioner = remember(store, creator) { BotProvisioner(store, prefs, creator::submit) }
    val defaults = remember { prefs.approvalDefaults() }
    var title by rememberSaveable { mutableStateOf("") }
    var id by rememberSaveable { mutableStateOf("") }
    var edited by rememberSaveable { mutableStateOf(false) }
    var description by rememberSaveable { mutableStateOf("") }
    var soul by rememberSaveable { mutableStateOf("") }
    var provider by rememberSaveable { mutableStateOf("") }
    var model by rememberSaveable { mutableStateOf("") }
    var modelOwner by rememberSaveable { mutableStateOf<String?>(null) }
    var approval by rememberSaveable { mutableStateOf(if (defaults.inheritNew) "follow" else "server") }
    val source = store.directory?.defaultProfile
    var allowed by remember(creator, source) { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var review by remember { mutableStateOf<BotCreation?>(null) }
    var release by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<BotCreationResult?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val spec =
        BotCreation(
            source.orEmpty(),
            id.trim(),
            title.trim(),
            description.trim(),
            soul.trim(),
            model.trim(),
            provider.trim(),
            if (approval == "follow") defaults.mode else BotApprovalMode.entries.firstOrNull { it.wire == approval },
            approval == "follow",
        )
    val sourceChanged = (provider.isNotBlank() || model.isNotBlank()) && modelOwner != source
    val problem = if (sourceChanged) "默认 Bot 已变更，请重新选择模型或沿用服务器默认模型。" else store.directory?.let { spec.problem(it) }
    val unresolved = nativeProfileName.matches(spec.id) && prefs.hasUnconfirmedCreation(spec.id)
    LaunchedEffect(creator, revision, source) {
        allowed = false
        try {
            allowed = creator.verify()
            error = if (allowed) null else "暂时无法创建 Bot，请检查登录状态。"
        } catch (failure: Exception) {
            error = botProfileFeedback(failure)
        }
    }

    fun run(operation: suspend () -> BotCreationResult) {
        if (busy) return
        busy = true
        error = null
        review = null
        scope.launch {
            try {
                result = operation().also { if (it.confirmed) onConfirmed() }
            } catch (failure: Exception) {
                error = botProfileFeedback(failure, writing = true)
            } finally {
                busy = false
            }
        }
    }

    ProfileSettingsLayout("创建 Bot", onBack, backEnabled = !busy) {
        val outcome = result
        error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
        if (outcome != null) {
            Text(if (outcome.confirmed) "已创建 @${outcome.spec.id}" else "创建结果未确认", style = MaterialTheme.typography.titleMedium)
            if (!outcome.confirmed) {
                Text(
                    if (outcome.visible) {
                        "已有同名 Bot，未更改它的资料和审批。"
                    } else {
                        "暂未找到此 Bot，请重查名单，避免重复创建。"
                    },
                )
            } else {
                if (!outcome.visible) Text("暂未出现在名单中。")
                if ((outcome.receipt?.warningCount ?: 0) > 0) Text("请检查新 Bot 的资料。")
                if (outcome.failures.isNotEmpty()) {
                    Text("待核实  " + outcome.failures.joinToString("、") { it.label })
                }
                outcome.modelConfirmation?.let { prompt ->
                    Text(prompt)
                    HermesButton("确认模型", onClick = { run { provisioner.confirmModel(outcome) } }, enabled = !busy)
                }
            }
            if (!outcome.confirmed || outcome.failures.isNotEmpty()) {
                HermesButton(
                    if (outcome.confirmed && outcome.visible) "重试未完成的设置" else "重新核对名单",
                    onClick = { run { provisioner.retry(outcome) } },
                    enabled = !busy,
                )
            }
            if (!outcome.confirmed && !outcome.visible) {
                HermesButton("清除创建记录", onClick = { release = outcome.spec.id }, enabled = !busy)
            }
            if (outcome.confirmed && outcome.visible) HermesButton("打开 Bot", { onCreated(outcome.spec.id) }, enabled = !busy)
            return@ProfileSettingsLayout
        }
        if (busy) {
            SettingsProgress()
            return@ProfileSettingsLayout
        }
        BotField("显示名称", title, !busy, tag = "bot-title") {
            title = it
            if (!edited) id = suggestBotId(it)
        }
        BotField("Bot ID", id, !busy, tag = "bot-id") {
            edited = it.isNotEmpty()
            id = if (edited) it else suggestBotId(title)
        }
        if (id.isNotEmpty() && problem != null) Text(problem, color = MaterialTheme.colorScheme.error)
        BotField("简介（可选）", description, !busy, tag = "bot-description") { description = it }
        BotField("角色设定（可选）", soul, !busy, multiline = true, tag = "bot-soul") { soul = it }
        BotCreationModel(source?.takeIf { store.directoryVerified }, creationModels, provider, model) { service, selected ->
            provider = service
            model = selected
            modelOwner = source
        }
        SettingsSectionHeader("审批模式")
        val choices =
            listOf("server" to "保留服务器设置", "follow" to "跟随默认 · ${defaults.mode.label}") +
                BotApprovalMode.entries.map { it.wire to it.label }
        SettingsSegmentedGroup {
            choices.forEachIndexed { index, (key, label) ->
                HermesListRow(
                    title = label,
                    modifier = Modifier.hermesSegmentedCard(index, choices.size),
                    selected = key == approval,
                    enabled = !busy,
                    trailingContent = { if (key == approval) AppIcon(AppIconName.Check, size = 18.dp) },
                    onClick = { approval = key },
                )
            }
        }
        if (unresolved) {
            SettingsNoticeCard("上次创建结果未知，请先查看 Bot 名单。")
            if (spec.id !in store.directory?.profiles.orEmpty()) {
                HermesButton("清除创建记录", onClick = { release = spec.id }, enabled = !busy)
            }
        }
        if (!allowed && error != null && !creator.denied) HermesButton("重试", onClick = { revision++ })
        if (!creator.denied) {
            HermesButton(
                "创建 Bot",
                onClick = {
                    focus.clearFocus()
                    review = spec
                },
                enabled = !busy && allowed && !unresolved && problem == null && store.directoryVerified,
                modifier = Modifier.fillMaxWidth().testTag("review-bot"),
            )
        }
    }
    release?.let { pendingId ->
        AlertDialog(
            onDismissRequest = { release = null },
            title = { Text("清除 @$pendingId 的创建记录？") },
            text = {
                Text("请先确认 Bot 没有创建成功。清除后可重新提交，之前的请求仍可能生效。")
            },
            dismissButton = { TextButton(onClick = { release = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = !busy && allowed,
                    onClick = {
                        release = null
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                provisioner.clearUnresolvedAfterReview(pendingId)
                                result = null
                                revision++
                            } catch (failure: Exception) {
                                error = botProfileFeedback(failure)
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("确认清除") }
            },
        )
    }
    review?.let { frozen ->
        AlertDialog(
            onDismissRequest = { review = null },
            title = { Text("创建 Bot") },
            text = { Text(frozen.confirmation()) },
            dismissButton = { TextButton(onClick = { review = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    onClick = { run { provisioner.create(frozen) } },
                    enabled = frozen == spec && store.directoryVerified && allowed && problem == null && !busy && !unresolved,
                ) { Text("确认创建") }
            },
        )
    }
}

@Composable
private fun BotField(
    label: String,
    value: String,
    enabled: Boolean,
    multiline: Boolean = false,
    tag: String? = null,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        enabled = enabled,
        label = { Text(label) },
        singleLine = !multiline,
        minLines = if (multiline) 3 else 1,
        modifier = Modifier.fillMaxWidth().then(if (tag != null) Modifier.testTag(tag) else Modifier).padding(vertical = 2.dp),
    )
}
