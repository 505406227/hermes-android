package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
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
    actions: AgentQuickPanelNavigationActions,
) {
    SelfAppControlGuard.ProtectScreen()
    val scope = rememberCoroutineScope()
    val listScroll = rememberScrollState()
    val childStates = rememberSaveableStateHolder()
    var query by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableStateOf("") }
    var lifecycleTarget by remember(store) { mutableStateOf<TaskOwner?>(null) }
    var changingIdentity by remember(store) { mutableStateOf(false) }
    var quickPanelTarget by remember(store) { mutableStateOf<TaskOwner?>(null) }
    var actionProblem by remember(store) { mutableStateOf<String?>(null) }

    fun showActions(profile: String) {
        val owner = actions.ownerForBot(profile)
        if (owner == null || owner.profile != profile) {
            actionProblem = CHANGED_ROUTE_OWNER
        } else {
            actionProblem = null
            quickPanelTarget = owner
        }
    }
    var showHidden by rememberSaveable { mutableStateOf(false) }
    var sorting by remember(store) { mutableStateOf<List<BotSortItem>?>(null) }
    var savingOrder by remember(store) { mutableStateOf(false) }
    var pendingStatus by remember(store) { mutableStateOf(false) }
    val reorderMode = sorting != null
    var statusBanner by remember(store) { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var refreshing by remember(store) { mutableStateOf(false) }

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
            quickPanelTarget = null
            sorting = null
            statusBanner = null
            actionProblem = null
            childStates.removeState("create")
            childStates.removeState("approvals")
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
                store,
                preferences,
                creator,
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

    fun showReceipt(result: BotChangeReceipt) {
        lifecycleTarget = null
        page = ""
        actionProblem = null
        statusBanner = result.message
        pendingStatus = result.pending
        revision++
    }
    if (changingIdentity) {
        ProfileSettingsLayout("管理 Bot", onBack = {}, backEnabled = false) {
            HermesShimmerList(count = 4, lines = 2)
        }
        return
    }
    val editor = lifecycleTarget
    if (!revoked && page == "lifecycle") {
        if (editor == null || !actions.retains(editor)) {
            ProfileSettingsLayout("管理 Bot", onBack = {
                page = ""
                lifecycleTarget = null
            }) {
                SettingsNoticeCard(CHANGED_ROUTE_OWNER)
            }
            return
        }
        AgentLifecycleEditorScreen(
            owner = editor,
            actions = actions,
            store = store,
            distributionClient = distributionClient,
            onBack = {
                page = ""
                lifecycleTarget = null
            },
            onReceipt = ::showReceipt,
            onIdentityChange = { client, plan ->
                if (!changingIdentity && plan.owner == editor && actions.retains(editor)) {
                    changingIdentity = true
                    // Parent scope survives the intentional revocation of the editor's grant.
                    scope.launch {
                        try {
                            showReceipt(store.changeIdentity(client, plan) { actions.retains(editor) })
                        } catch (failure: Exception) {
                            if (failure is CancellationException) throw failure
                            showReceipt(BotChangeReceipt(botProfileFeedback(failure, writing = true), pending = true))
                        } finally {
                            changingIdentity = false
                        }
                    }
                } else {
                    showReceipt(BotChangeReceipt(CHANGED_ROUTE_OWNER, pending = true))
                }
            },
        )
        return
    }

    val allIds = store.directory?.profiles.orEmpty()
    val prefsById =
        allIds.associateWith { id ->
            store.summaries[id]?.let(::parseBotUiPreferences) ?: BotProfileUiPreferences()
        }
    val hiddenCount = prefsById.values.count { it.hidden }
    val ordered = sortBotProfileIds(allIds, prefsById, includeHidden = showHidden)
    val listChanged =
        sorting?.let { items ->
            items.map { it.owner.profile }.toSet() != allIds.toSet() ||
                items.any { !actions.retains(it.owner) || it.summary != store.summaries[it.owner.profile] }
        } == true
    val visible =
        if (reorderMode) {
            sorting.orEmpty().map { it.owner.profile }.filter { it in allIds }
        } else {
            ordered.filter { id ->
                val key = query.trim()
                key.isBlank() ||
                    id.contains(key, true) ||
                    store.summaries[id]?.label?.contains(key, true) == true ||
                    store.details[id]?.description?.contains(key, true) == true
            }
        }

    fun beginSort() {
        val ids = sortBotProfileIds(allIds, prefsById, includeHidden = true)
        val staged = startBotSort(ids, store.summaries, actions.ownerForBot)
        sorting = staged
        actionProblem = if (staged == null) "部分 Bot 暂时无法排序。请刷新并核对访问权限。" else null
    }

    fun saveSort() {
        val staged = sorting ?: return
        if (savingOrder || listChanged) return
        savingOrder = true
        actionProblem = null
        statusBanner = null
        var count = 0
        scope.launch {
            try {
                store.saveBotSort(staged, actions::retains) { count = it }
                statusBanner = "已保存顺序"
                pendingStatus = false
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (!store.loginExpired && !store.directoryDenied) {
                    actionProblem = "已确认 $count 项更改。${botProfileFeedback(failure, writing = true)}"
                }
            } finally {
                savingOrder = false
                sorting = null
                revision++
            }
        }
    }

    ProfileSettingsLayout(
        title = if (reorderMode) "排列全部 Bot" else "Bot 管理",
        backEnabled = !savingOrder,
        onBack = { if (reorderMode) sorting = null else onBack() },
        scrollState = listScroll,
        refreshing = refreshing,
        onRefresh =
            if (reorderMode) {
                null
            } else {
                { revision++ }
            },
        action = action@{
            if (reorderMode) return@action
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (distributionClient != null && store.directoryVerified) {
                    HermesIconButton(
                        AppIconName.Share,
                        "导入 Bot",
                        onClick = {
                            val owner = store.directory?.defaultProfile?.let(actions.ownerForBot)
                            val open = actions.onImport
                            actionProblem = if (owner == null || open == null) CHANGED_ROUTE_OWNER else actions.open(owner, open)
                        },
                    )
                }
                if (creator != null && !creator.denied && store.directoryVerified) {
                    HermesIconButton(AppIconName.Add, "创建 Bot", onClick = { page = "create" })
                }
            }
        },
    ) {
        actionProblem?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
        statusBanner?.let { banner ->
            SettingsNoticeCard(banner, tone = if (pendingStatus) HermesBadgeTone.Warning else HermesBadgeTone.Success)
        }
        if (reorderMode) {
            Text("包含已归档的 Bot。保存时逐项同步到服务器。")
            if (listChanged && !savingOrder) SettingsNoticeCard("列表已变化，请取消并重新排序。")
            if (savingOrder) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HermesButton("保存顺序", onClick = ::saveSort, enabled = !savingOrder && !listChanged)
                HermesButton("取消", onClick = { sorting = null }, style = HermesButtonStyle.Text, enabled = !savingOrder)
            }
        } else {
            val searchFocus = LocalFocusManager.current
            CatalogSearchBar(
                query = query,
                onQueryChange = { query = it },
                placeholder = "搜索名称、ID 或简介",
                inputModifier = Modifier.testTag("bot-management-search"),
                onSearch = { searchFocus.clearFocus() },
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HermesFilterChip(
                    label = "含已归档",
                    selected = showHidden,
                    count = hiddenCount.takeIf { it > 0 },
                    onClick = { showHidden = !showHidden },
                )
                if (allIds.size > 1) {
                    HermesFilterChip(label = "调整顺序", selected = false, onClick = ::beginSort)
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
        }
        if (store.directory != null && store.directoryError.isNotBlank()) {
            SettingsNoticeCard(store.directoryError, tone = HermesBadgeTone.Warning)
        }
        when {
            store.directory == null && store.directoryError.isNotBlank() && !refreshing -> {
                SettingsNoticeCard(store.directoryError)
                HermesButton("重试", onClick = { revision++ }, style = HermesButtonStyle.Text)
            }
            store.directory == null -> HermesShimmerList(count = 4, lines = 2)
            visible.isEmpty() -> Text(if (query.isBlank()) "暂无 Bot" else "没有匹配的 Bot")
        }
        SettingsSegmentedGroup {
            visible.forEachIndexed { index, id ->
                val uiPrefs = prefsById[id] ?: BotProfileUiPreferences()
                val subtitle =
                    listOfNotNull(
                        store.summaries[id]
                            ?.label
                            ?.takeIf { it != id }
                            ?.let { "@$id" },
                        store.details[id]?.description?.takeIf(String::isNotBlank),
                        if (uiPrefs.hidden) "已归档" else null,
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
                                onLongClick = { if (!reorderMode) showActions(id) },
                            ).padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AgentAvatarLongPressTarget(
                        profileId = id,
                        size = 36.dp,
                        bitmap = store.avatars[id],
                        accentColor = uiPrefs.accentColor,
                        onClick = { if (!reorderMode) onSelect(id) },
                        onLongPress = { if (!reorderMode) showActions(id) },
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
                            AppIconName.ChevronDown,
                            "上移 @$id",
                            modifier = Modifier.rotate(180f),
                            enabled = !savingOrder && !listChanged && index > 0,
                            onClick = { sorting = sorting?.moveBot(id, -1) },
                        )
                        HermesIconButton(
                            AppIconName.ChevronDown,
                            "下移 @$id",
                            enabled = !savingOrder && !listChanged && index < visible.lastIndex,
                            onClick = { sorting = sorting?.moveBot(id, 1) },
                        )
                    } else {
                        if (distributionClient != null || profileClient != null) {
                            HermesIconButton(
                                AppIconName.More,
                                "管理与快捷面板",
                                compact = true,
                                onClick = { showActions(id) },
                            )
                        } else {
                            AppIcon(AppIconName.ChevronRight, size = 16.dp, modifier = Modifier.padding(end = 10.dp))
                        }
                    }
                }
            }
        }
    }

    quickPanelTarget?.let { target ->
        AgentQuickPanelSheet(
            owner = target,
            actions =
                actions.copy(
                    onManageBot =
                        if (distributionClient == null && profileClient == null) {
                            null
                        } else {
                            { actor ->
                                lifecycleTarget = actor
                                page = "lifecycle"
                                null
                            }
                        },
                ),
            onDismiss = { quickPanelTarget = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentLifecycleEditorScreen(
    owner: TaskOwner,
    actions: AgentQuickPanelNavigationActions,
    store: BotProfileStore,
    distributionClient: AgentDistributionClient?,
    onBack: () -> Unit,
    onReceipt: (BotChangeReceipt) -> Unit,
    onIdentityChange: (AgentDistributionClient, ReviewedBotChange) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val id = owner.profile

    fun current() = actions.retains(owner) && store.avatarGrant(id) == owner.grant
    val client = distributionClient?.guarded(::current)
    // Only the login that issued this page's client can settle its own hold.
    val gateway = distributionClient?.issuingGateway()
    val summary = store.summaries[id]
    val details = store.details[id]
    val ui = summary?.let(::parseBotUiPreferences) ?: BotProfileUiPreferences()
    var custom by remember(owner, ui.accentColor) {
        mutableStateOf(
            ui.accentColor
                ?.takeIf { it.startsWith("custom:") }
                ?.substringAfter(':')
                .orEmpty(),
        )
    }
    var draft by remember(owner) { mutableStateOf("") }
    var renaming by remember(owner) { mutableStateOf(false) }
    var busy by remember(owner) { mutableStateOf(false) }
    var message by remember(owner) { mutableStateOf<String?>(null) }
    var error by remember(owner) { mutableStateOf<String?>(null) }
    var plan by remember(owner) { mutableStateOf<ReviewedBotChange?>(null) }
    var continuation by remember(owner) { mutableStateOf<UnsettledIdentityReview?>(null) }
    var unclear by remember(owner) { mutableStateOf(false) }

    fun run(
        writing: Boolean,
        action: suspend () -> Unit,
    ) {
        if (busy) return
        if (!current()) {
            continuation = null
            error = CHANGED_ROUTE_OWNER
            return
        }
        message = null
        error = null
        busy = true
        scope.launch {
            try {
                action()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                error = if (!current()) CHANGED_ROUTE_OWNER else botProfileFeedback(failure, writing)
                if (writing) unclear = true
            } finally {
                busy = false
            }
        }
    }

    fun refresh() =
        run(false) {
            store.reload(id)
            if (current()) unclear = false
        }

    fun editAppearance(next: BotProfileUiPreferences) {
        if (summary == null || unclear || ui == next) return
        run(true) {
            store.saveAppearance(summary, owner.grant, next, ::current)
            message =
                when {
                    next.hidden != ui.hidden -> if (next.hidden) "已归档 @$id" else "已恢复 @$id"
                    else -> "已保存标记色"
                }
        }
    }

    fun prepare(change: BotDirectoryChange) {
        if (client == null || unclear) return
        run(false) {
            val roster = client.listProfiles()
            if (current()) plan = reviewBotDirectoryChange(owner, roster, change, draft)
        }
    }

    val review = plan
    if (review != null && client != null) {
        val heading =
            when (review.change) {
                BotDirectoryChange.Describe -> "生成并保存简介"
                BotDirectoryChange.Delete -> "永久删除 Bot"
                BotDirectoryChange.Rename -> if (id == "default") "更改默认显示名称" else "更改 Bot ID"
            }
        ProfileSettingsLayout(heading, onBack = { plan = null }, backEnabled = !busy) {
            Text("@$id", style = MaterialTheme.typography.headlineSmall)
            Text(client.serverLabel, style = MaterialTheme.typography.bodyMedium)
            when (review.change) {
                BotDirectoryChange.Describe -> {
                    Text("服务器会把 Bot ID、模型、服务商和技能名发给辅助模型。可能产生费用。")
                    if (review.original.description.isNotBlank()) {
                        SettingsNoticeCard("这会覆盖现有简介。", tone = HermesBadgeTone.Warning)
                        Text(review.original.description)
                    }
                    Text("生成后立即保存。任务分派可能使用这段简介。")
                }
                BotDirectoryChange.Delete -> {
                    SettingsNoticeCard(
                        "服务器会停止独立网关，并永久删除此 Bot 的目录、配置和会话。无法撤销。",
                        tone = HermesBadgeTone.Danger,
                    )
                    Text("要保留这个 Bot，可以返回并选择归档。")
                }
                BotDirectoryChange.Rename -> {
                    Text("改为 ${review.newName}", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (id == "default") {
                            "默认 ID 不变。已设置的显示称呼仍优先使用。"
                        } else {
                            "这会更改服务器上的目录，并停止正在运行的独立网关。请先结束工作，之后核对任务、群聊和本机设置。"
                        },
                    )
                }
            }
            if (review.retiresIdentity) {
                Text("需要的文件请先到资料页另存。结果待核时会暂停访问。更改生效后，已保留的内容仍在本机，不能从新 Bot 打开。")
                SettingsNoticeCard(
                    "确认后会先停用 @$id 在本机的手机权限、后台连接和文件夹共享。即使服务器更改失败，也需重新授权。远端设备登记请另行核对。",
                    tone = HermesBadgeTone.Warning,
                )
            }
            if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
            HermesButton(
                heading,
                enabled = !busy,
                maxLines = 2,
                style = if (review.change == BotDirectoryChange.Delete) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                onClick = {
                    if (review.retiresIdentity) {
                        onIdentityChange(client, review)
                    } else {
                        run(true) {
                            try {
                                val receipt = client.applyReviewedBotChange(review)
                                if (!current()) throw BotProfileProblem(CHANGED_ROUTE_OWNER)
                                if (review.change == BotDirectoryChange.Describe) {
                                    message = receipt.message
                                    store.reload(id)
                                } else {
                                    onReceipt(receipt)
                                }
                            } finally {
                                plan = null
                            }
                        }
                    }
                },
            )
            HermesButton("取消", onClick = { plan = null }, style = HermesButtonStyle.Text, enabled = !busy)
        }
        return
    }

    val choice = continuation
    if (choice != null && client != null && gateway != null) {
        ProfileSettingsLayout("单独保存新成果", onBack = { continuation = null }, backEnabled = !busy) {
            Text("@$id", style = MaterialTheme.typography.headlineSmall)
            Text(client.serverLabel, style = MaterialTheme.typography.bodyMedium)
            SettingsNoticeCard(
                "无法确认上次对 @$id 的改名或删除是否已在服务器生效。不会重新提交这次更改。",
                tone = HermesBadgeTone.Warning,
            )
            Text("名单中现有的 @$id 可能是原 Bot，也可能是同名的新 Bot。")
            Text("确认后，新成果单独保存。原记录保留在本机，无法从现在的 @$id 打开。")
            Text("本机会移除旧文件的发现卡片，服务器上的文件不变。若服务器仍允许读取旧消息，重新加载后可能再次看到其中的文件。")
            Text("手机授权不变。此前停用的权限不会恢复。")
            if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
            HermesButton(
                "确认单独保存新成果",
                enabled = !busy,
                maxLines = 2,
                onClick = {
                    run(false) {
                        try {
                            val receipt = gateway.continueAsNewIdentity(client, choice, ::current)
                            if (current()) message = receipt.message
                        } finally {
                            continuation = null
                        }
                    }
                },
            )
            HermesButton("取消", onClick = { continuation = null }, style = HermesButtonStyle.Text, enabled = !busy)
        }
        return
    }

    val canWrite = !busy && !unclear && current()
    val canDisplay = canWrite && summary?.revision != null
    val reviewPending = store.identityChangePending(id)
    ProfileSettingsLayout(
        title = "管理 @$id",
        onBack = onBack,
        backEnabled = !busy,
        onRefresh = { refresh() },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BotAvatar(id, 56.dp, bitmap = store.avatars[id], contentDescription = null)
            Column(Modifier.weight(1f)) {
                Text(summary?.label ?: id, style = MaterialTheme.typography.headlineSmall)
                Text("@$id", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
        if (reviewPending) {
            SettingsNoticeCard("上次更改待核。旧成果已保留，暂时无法打开。请核对原服务器的记录。")
            HermesButton(
                "核对 Bot 名单",
                onClick = {
                    run(false) {
                        store.freshDirectory()
                        if (current() && store.identityChangePending(id)) {
                            error = "名单中仍有 @$id。同名不能证明是原 Bot。"
                        }
                    }
                },
                enabled = !busy,
            )
            if (client != null && gateway != null) {
                HermesButton(
                    "单独保存新成果…",
                    onClick = {
                        run(false) {
                            val review = gateway.prepareIdentityContinuation(client, owner, ::current)
                            if (current()) continuation = review else error = CHANGED_ROUTE_OWNER
                        }
                    },
                    enabled = !busy,
                    style = HermesButtonStyle.Text,
                )
            } else if (client != null) {
                Text("此页面无法核对待核身份。请从 Bot 管理重新打开。")
            }
        }
        message?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
        (error ?: store.errors[id])?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
        if (unclear || summary?.revision == null || store.errors[id] != null) {
            if (summary?.revision == null) Text("服务器尚未提供显示设置的版本，暂时不能修改标记色或归档。")
            HermesButton("刷新并核对", onClick = ::refresh, enabled = !busy, style = HermesButtonStyle.Tonal)
        }
        val routes =
            listOf(
                Triple("简介", details?.description, actions.onOpenDescription),
                Triple("角色设定", null, actions.onOpenPersona),
                Triple("默认模型", details?.model, actions.onSwitchModel),
                Triple("头像与完整资料", null, actions.onOpenSettings),
            ).filter { it.third != null }
        SettingsSegmentedGroup {
            routes.forEachIndexed { index, (title, detail, open) ->
                HermesListRow(
                    title = title,
                    subtitle = detail?.takeIf(String::isNotBlank),
                    modifier = Modifier.hermesSegmentedCard(index, routes.size),
                    trailingContent = { AppIcon(AppIconName.ChevronRight, size = 16.dp) },
                    enabled = !busy,
                    onClick = { if (open != null) error = actions.open(owner, open) },
                )
            }
        }
        if (client != null) {
            HermesButton(
                "用辅助模型生成简介",
                onClick = { prepare(BotDirectoryChange.Describe) },
                enabled = canWrite,
                leadingIcon = AppIconName.Sparkle,
                style = HermesButtonStyle.Tonal,
                maxLines = 2,
            )
        }
        SettingsSectionHeader("标记色")
        FlowRow(
            modifier = Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            OFFICIAL_AGENT_ACCENT_SWATCHES.forEachIndexed { index, swatch ->
                val color = resolveAgentAccentSwatchColor(swatch) ?: MaterialTheme.colorScheme.primary
                val selected = ui.accentColor == swatch
                val name = listOf("黑白", "绿色", "青色", "Nous", "紫色", "粉色", "红色", "橙色")[index]
                Box(
                    modifier =
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .semantics { contentDescription = name }
                            .selectable(selected, enabled = canDisplay, role = Role.RadioButton) {
                                editAppearance(ui.copy(accentColor = swatch))
                            }.padding(5.dp)
                            .border(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.onSurface else color, CircleShape)
                            .padding(5.dp)
                            .background(color, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selected) AppIcon(AppIconName.Check, size = 16.dp, tint = if (color.luminance() > .4f) Color.Black else Color.White)
                }
            }
        }
        OutlinedTextField(
            value = custom,
            onValueChange = { custom = it },
            enabled = !busy,
            singleLine = true,
            label = { Text("自定义色值") },
            placeholder = { Text("#RRGGBB") },
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow {
            val normalized = normalizeAgentAccentColor(custom)?.takeIf { it.startsWith("custom:") }
            HermesButton(
                "应用色值",
                style = HermesButtonStyle.Tonal,
                enabled = canDisplay && normalized != null && normalized != ui.accentColor,
                onClick = { if (normalized != null) editAppearance(ui.copy(accentColor = normalized)) },
            )
            HermesButton(
                "恢复默认色",
                style = HermesButtonStyle.Text,
                enabled = canDisplay && ui.accentColor != null,
                onClick = { editAppearance(ui.copy(accentColor = null)) },
            )
        }
        SettingsSectionHeader("列表与身份")
        HermesListRow(
            title = "归档",
            subtitle = "从 Bot 列表隐藏。保留配置和会话。",
            modifier = Modifier.hermesSegmentedCard(0, 1),
            trailingContent = {
                Switch(
                    checked = ui.hidden,
                    onCheckedChange = null,
                    enabled = canDisplay,
                    colors = hermesSwitchColors(LocalPalette.current),
                )
            },
            enabled = canDisplay,
            onClick = { editAppearance(ui.copy(hidden = !ui.hidden)) },
        )
        if (client != null) {
            val rename = if (id == "default") "更改默认显示名称" else "更改 Bot ID"
            if (!renaming) {
                HermesButton(
                    rename,
                    onClick = { renaming = true },
                    enabled = canWrite,
                    style = HermesButtonStyle.Tonal,
                    maxLines = 2,
                    leadingIcon = AppIconName.Edit,
                )
            } else {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    singleLine = true,
                    enabled = !busy,
                    label = { Text(if (id == "default") "新显示名称" else "新 Bot ID") },
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow {
                    HermesButton(
                        "核对更改",
                        onClick = { prepare(BotDirectoryChange.Rename) },
                        enabled =
                            canWrite && !reviewPending && draft.isNotBlank(),
                    )
                    HermesButton("取消", onClick = { renaming = false }, style = HermesButtonStyle.Text, enabled = !busy)
                }
            }
            if (id != "default") {
                HermesButton(
                    "删除 Bot",
                    onClick = { prepare(BotDirectoryChange.Delete) },
                    enabled = canWrite && !reviewPending,
                    style = HermesButtonStyle.Text,
                    destructive = true,
                    leadingIcon = AppIconName.Trash,
                )
            }
        }
    }
}

@Composable
internal fun AgentDistributionScreen(
    client: AgentDistributionClient,
    existingProfiles: Set<String>,
    initialExportProfile: String,
    onBack: () -> Unit,
    onImported: (String) -> Unit,
    initialImport: Boolean = false,
    authorized: DeliveryPermission,
    onSaveExportedArchive: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)? = null,
) {
    SelfAppControlGuard.ProtectScreen()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by rememberSaveable(initialImport) { mutableIntStateOf(if (initialImport) 1 else 0) }

    fun allowed() = authorized() && initialExportProfile in existingProfiles
    val exportProfile = initialExportProfile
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

    var scrubReport by remember { mutableStateOf<ScrubReport?>(null) }
    var exportedArchiveBytes by remember { mutableStateOf<ByteArray?>(null) }
    var exportedArchiveName by remember { mutableStateOf("") }
    var exportedYamlPreview by remember { mutableStateOf<String?>(null) }
    var exportedEnvTemplate by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    val saveDocumentLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
            val bytes = exportedArchiveBytes ?: return@rememberLauncherForActivityResult
            if (!allowed()) {
                error = CHANGED_ROUTE_OWNER
                return@rememberLauncherForActivityResult
            }
            if (uri == null) return@rememberLauncherForActivityResult
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        saveAgentArchiveBytesToUri(context, uri, bytes, ::allowed).getOrThrow()
                    }
                    if (allowed()) notice = "已保存归档 · ${bytes.size} 字节"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    error = "保存未完成。请检查文件权限，并删除未写完的文件。"
                } finally {
                    busy = false
                }
            }
        }

    val selectedFormat =
        if (formatIndex == 0) AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ else AgentExportFormat.DISTRIBUTION_YAML_BUNDLE

    val options =
        listOf(
            selectedFormat,
            includePersona,
            includeConfig,
            includeMcp,
            includeSkills,
            includeCron,
            includeDesktopOverlay,
            includePersonalMemory,
            includeUserProfile,
            includeSessions,
            distVersion,
            distAuthor,
            distLicense,
            distHermesRequires,
            distEnvNames,
        )
    var prepared by remember(client) { mutableStateOf<List<Any>?>(null) }
    LaunchedEffect(options) {
        if (prepared != null && prepared != options) {
            exportedArchiveBytes = null
            exportedArchiveName = ""
            exportedYamlPreview = null
            exportedEnvTemplate = null
            scrubReport = null
            prepared = null
            notice = null
        }
    }

    ProfileSettingsLayout(
        title = "导入与导出 Bot",
        onBack = onBack,
        backEnabled = !busy,
    ) {
        HermesSegmentedControl(
            options = listOf("导出", "导入"),
            selectedIndex = tab,
            onSelect = {
                if (!busy) {
                    tab = it
                    error = null
                    notice = null
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        notice?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
        error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
        if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
        if (!allowed()) {
            SettingsNoticeCard("请连接原实例并刷新 Bot 列表。")
            return@ProfileSettingsLayout
        }

        if (tab == 0) {
            Text("@$exportProfile · ${client.serverLabel}", style = MaterialTheme.typography.titleMedium)
            Text("从服务器读取归档，再按下方范围整理。自动过滤常见密钥和登录记录，分享前请核对内容。")
            DistributionMaintenance(client, exportProfile, ::allowed, busy) { busy = it }
            HermesSegmentedControl(
                options = AgentExportFormat.entries.map { it.label },
                selectedIndex = formatIndex,
                onSelect = { if (!busy) formatIndex = it },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text =
                    if (selectedFormat == AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ) {
                        "导出格式：官方 Profile 归档（.tar.gz）"
                    } else {
                        "导出格式：可分享分发包（distribution.yaml）"
                    },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SettingsSectionHeader("标准内容")
            ExportCheckboxRow("角色设定", includePersona, !busy) { includePersona = it }
            ExportCheckboxRow("通用配置（自动脱敏）", includeConfig, !busy) { includeConfig = it }
            ExportCheckboxRow("工具服务清单", includeMcp, !busy) { includeMcp = it }
            ExportCheckboxRow("技能包", includeSkills, !busy) { includeSkills = it }
            ExportCheckboxRow("定时任务定义", includeCron, !busy) { includeCron = it }
            ExportCheckboxRow("外观主题与布局", includeDesktopOverlay, !busy) { includeDesktopOverlay = it }

            if (selectedFormat == AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ) {
                SettingsSectionHeader("个人数据（默认关闭，须显式勾选）")
                ExportCheckboxRow("包含个人记忆", includePersonalMemory, !busy) { includePersonalMemory = it }
                ExportCheckboxRow("包含用户画像", includeUserProfile, !busy) { includeUserProfile = it }
                ExportCheckboxRow("包含历史会话", includeSessions, !busy) { includeSessions = it }
            } else {
                SettingsSectionHeader("分发信息")
                OutlinedTextField(
                    value = distVersion,
                    enabled = !busy,
                    onValueChange = { distVersion = it },
                    label = { Text("版本号（如 1.0.0）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = distHermesRequires,
                    enabled = !busy,
                    onValueChange = { distHermesRequires = it },
                    label = { Text("最低 Hermes 版本要求") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = distAuthor,
                    enabled = !busy,
                    onValueChange = { distAuthor = it },
                    label = { Text("作者（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = distLicense,
                    enabled = !busy,
                    onValueChange = { distLicense = it },
                    label = { Text("开源协议（如 MIT / Apache-2.0）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = distEnvNames,
                    enabled = !busy,
                    onValueChange = { distEnvNames = it },
                    label = { Text("所需环境变量（逗号分隔）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            HermesButton(
                text = if (selectedFormat == AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ) "生成脱敏 .tar.gz 归档" else "生成可分享分发包",
                enabled = !busy && nativeProfileName.matches(exportProfile.trim()) && exportProfile.trim() in existingProfiles && allowed(),
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    val target = exportProfile.trim()
                    if (busy || !allowed() || target !in existingProfiles || target != initialExportProfile) {
                        error = CHANGED_ROUTE_OWNER
                        return@HermesButton
                    }
                    busy = true
                    error = null
                    notice = null
                    prepared = options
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
                            if (!allowed()) {
                                error = CHANGED_ROUTE_OWNER
                                return@launch
                            }
                            if (selectedFormat == AgentExportFormat.PROFILE_ARCHIVE_TAR_GZ) {
                                val result = client.downloadProfileArchive(target, selection)
                                if (!allowed()) throw AgentArchiveProblem(CHANGED_ROUTE_OWNER)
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
                                if (!allowed()) throw AgentArchiveProblem(CHANGED_ROUTE_OWNER)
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
                Text("已选 ${report.includedFiles.size} 项 · 排除 ${report.excludedFiles.size} 项 · 遮盖 ${report.secretsScrubbedCount} 处疑似密钥")
                var inspectFiles by remember(report) { mutableStateOf(false) }
                ProfileSettingsRow("查看归档内容", if (inspectFiles) "收起" else "展开") { inspectFiles = !inspectFiles }
                if (inspectFiles) Text(report.includedFiles.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
            }
            val readyBytes = exportedArchiveBytes.takeIf { options == prepared }
            if (readyBytes != null) {
                HermesButton(
                    text = "保存 $exportedArchiveName",
                    leadingIcon = AppIconName.Download,
                    modifier = Modifier.fillMaxWidth().testTag("save-exported-archive-btn"),
                    maxLines = 2,
                    enabled = !busy,
                    onClick = {
                        if (!allowed()) {
                            error = CHANGED_ROUTE_OWNER
                            return@HermesButton
                        }
                        val save =
                            resolveArchiveSink(onSaveExportedArchive) { name, mime, _ ->
                                saveDocumentLauncher.launch(sanitizeExportArchiveFileName(name, mime))
                            }
                        try {
                            checkNotNull(save).invoke(exportedArchiveName, "application/gzip", readyBytes)
                        } catch (_: android.content.ActivityNotFoundException) {
                            error = "找不到可用的文件保存应用。"
                        }
                    },
                )
                exportedYamlPreview?.let { yamlText ->
                    HermesButton(
                        text = "复制 YAML",
                        style = HermesButtonStyle.Tonal,
                        leadingIcon = AppIconName.Copy,
                        enabled = !busy,
                        onClick = {
                            if (!allowed()) return@HermesButton
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText(DISTRIBUTION_MANIFEST_FILENAME, yamlText))
                            notice = "已复制 distribution.yaml"
                        },
                    )
                }
                exportedEnvTemplate?.takeIf(String::isNotBlank)?.let { envText ->
                    HermesButton(
                        text = "复制 .env.template",
                        style = HermesButtonStyle.Text,
                        leadingIcon = AppIconName.Copy,
                        onClick = {
                            if (!allowed()) return@HermesButton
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
            BotArchiveImport(client, initialExportProfile, existingProfiles, ::allowed, busy, { busy = it }, onImported)
        }
    }
}

@Composable
internal fun ExportCheckboxRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onCheckedChange)
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Text(
            label,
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

private data class ApprovalBatchOutcome(
    val mode: BotApprovalMode,
    val changeDefault: Boolean,
    val result: ApprovalBatchResult,
)

@Composable
private fun GlobalBotApprovalScreen(
    store: BotProfileStore,
    prefs: BotProfilePreferences,
    onBack: () -> Unit,
) {
    SelfAppControlGuard.ProtectScreen()
    val scope = rememberCoroutineScope()
    val batch = remember(store, prefs) { BotApprovalBatch(store, prefs) }
    var defaults by remember { mutableStateOf(prefs.approvalDefaults()) }
    var review by remember { mutableStateOf<ApprovalChange?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var last by remember { mutableStateOf<ApprovalBatchOutcome?>(null) }
    var independent by remember { mutableStateOf<Pair<String, Long>?>(null) }
    val profiles = store.directory?.profiles.orEmpty()
    var refreshing by remember { mutableStateOf(false) }

    suspend fun readModes(force: Boolean = false) =
        coroutineScope {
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
            } catch (cancelled: CancellationException) {
                throw cancelled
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
        val previousDefaults = prefs.approvalDefaults()
        busy = true
        last = null
        failure = null
        review = null
        scope.launch {
            try {
                if (change.changeDefault && change.targets.isEmpty()) {
                    prefs.saveApprovalDefaults(change.mode, previousDefaults.inheritNew)
                    defaults = prefs.approvalDefaults()
                    return@launch
                }
                // Never persist an unconfirmed default before all batch targets succeed.
                val result = batch.apply(change.targets, change.mode, expectedDefaultMode = previousDefaults.mode)
                last = ApprovalBatchOutcome(change.mode, change.changeDefault, result)
                if (change.changeDefault && result.failed.isEmpty()) {
                    val latest = prefs.approvalDefaults()
                    if (latest.mode == previousDefaults.mode) {
                        prefs.saveApprovalDefaults(change.mode, latest.inheritNew)
                    }
                    defaults = prefs.approvalDefaults()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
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
                        if (!store.directoryVerified) {
                            failure = "Bot 名单已变化，请重新选择"
                        } else if (defaults.mode != mode) {
                            review = ApprovalChange(mode, batch.targets(false), true)
                        }
                    },
                )
            }
        }
        Text(
            text = "仅更改默认审批模式，切回人工审批会保留已保存的始终允许规则，撤销需在对应 Bot 的 Hermes 配置里移除。",
            modifier = Modifier.padding(horizontal = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        HermesListRow(
            title = "新 Bot 自动继承",
            subtitle = "用于这个账号从本机创建的 Bot",
            trailingContent = {
                Switch(
                    checked = defaults.inheritNew,
                    onCheckedChange = null,
                    enabled = !busy,
                    colors = hermesSwitchColors(LocalPalette.current),
                )
            },
            enabled = !busy,
            onClick = {
                prefs.saveApprovalDefaults(defaults.mode, !defaults.inheritNew)
                defaults = prefs.approvalDefaults()
            },
        )
        HermesButton(
            "应用到所有现有 Bot",
            onClick = {
                val targets = batch.targets(true)
                if (!store.directoryVerified || targets.isEmpty()) {
                    failure = "Bot 名单已变化，请重新选择"
                } else {
                    review = ApprovalChange(defaults.mode, targets)
                }
            },
            enabled = !busy && !refreshing && store.directoryVerified && profiles.isNotEmpty(),
            style = HermesButtonStyle.Tonal,
        )
        failure?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
        if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
        val outcome = last
        if (outcome != null) {
            if (outcome.result.failed.isNotEmpty()) {
                val failedLabels =
                    outcome.result.failed.keys
                        .joinToString("、")
                SettingsNoticeCard("未应用「${outcome.mode.label}」  $failedLabels")
                HermesButton(
                    "仅重试未完成项",
                    onClick = { apply(ApprovalChange(outcome.mode, outcome.result.failed, outcome.changeDefault)) },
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
                            outcome?.result?.failed?.containsKey(id) == true -> "未应用"
                            following && mode == defaults.mode && prefs.approvalVerified(id) -> "跟随默认 · $reading"
                            following && reading != null -> "当前 · $reading"
                            reading != null -> "单独设置 · $reading"
                            else -> null
                        },
                    modifier = Modifier.hermesSegmentedCard(index, profiles.size),
                    enabled = store.directoryVerified && !busy && !refreshing,
                    onClick = {
                        val grant = if (store.directoryVerified) store.avatarGrant(id) else null
                        if (grant == null) {
                            failure = "Bot 名单已变化，请重新选择"
                        } else if (following) {
                            independent = id to grant
                        } else {
                            review = ApprovalChange(defaults.mode, mapOf(id to grant))
                        }
                    },
                )
            }
        }
    }
    review?.let { change ->
        val exceptions = change.targets.keys.filterNot(prefs::followsApproval)
        val riskWarning = change.mode.riskWarning(multiple = change.targets.size > 1)
        SettingsConfirmDialog(
            title = "应用「${change.mode.label}」？",
            confirmLabel = "确认应用",
            destructive = change.mode == BotApprovalMode.Off,
            onConfirm = { apply(change) },
            onDismiss = { review = null },
            body = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (riskWarning != null) Text(riskWarning)
                    Text(if (change.targets.isEmpty()) "只修改默认值。" else "本次更新  " + change.targets.keys.joinToString("、"))
                    if (exceptions.isNotEmpty()) Text("改为跟随默认  " + exceptions.joinToString("、"))
                }
            },
        )
    }
    independent?.let { (id, grant) ->
        SettingsConfirmDialog(
            title = "将 @$id 改为独立设置？",
            impact = "保留它目前的服务器设置。以后可在 Bot 资料中单独更改。",
            confirmLabel = "独立设置",
            onConfirm = {
                if (store.directoryVerified && store.avatarGrant(id) == grant) {
                    prefs.setApprovalFollow(id, false)
                    last = null
                } else {
                    failure = "Bot 名单已变化，请重新选择"
                }
                independent = null
            },
            onDismiss = { independent = null },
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
    SelfAppControlGuard.ProtectScreen()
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
        } catch (cancelled: CancellationException) {
            throw cancelled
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
            } catch (cancelled: CancellationException) {
                throw cancelled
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
            HermesShimmerList(count = 4, lines = 2)
            return@ProfileSettingsLayout
        }
        val existingIds =
            store.directory
                ?.profiles
                .orEmpty()
                .toSet()
        BotField("显示名称", title, !busy, tag = "bot-title") {
            title = it
            if (!edited) id = suggestBotId(it, existingIds)
        }
        BotField("Bot ID", id, !busy, tag = "bot-id") {
            edited = it.isNotEmpty()
            id = if (edited) it else suggestBotId(title, existingIds)
        }
        if ((id.isNotEmpty() || title.isNotBlank()) && problem != null) Text(problem, color = MaterialTheme.colorScheme.error)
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
        SettingsConfirmDialog(
            title = "清除 @$pendingId 的创建记录？",
            impact = "请先确认 Bot 没有创建成功。清除后可重新提交，之前的请求仍可能生效。",
            confirmLabel = "确认清除",
            destructive = true,
            confirmEnabled = !busy && allowed,
            onConfirm = {
                release = null
                busy = true
                error = null
                scope.launch {
                    try {
                        provisioner.clearUnresolvedAfterReview(pendingId)
                        result = null
                        revision++
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = botProfileFeedback(failure)
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = { release = null },
        )
    }
    review?.let { frozen ->
        val riskWarning = frozen.approval?.riskWarning(multiple = false)
        SettingsConfirmDialog(
            title = "创建 Bot",
            confirmLabel = "确认创建",
            destructive = frozen.approval == BotApprovalMode.Off,
            confirmEnabled = frozen == spec && store.directoryVerified && allowed && problem == null && !busy && !unresolved,
            onConfirm = { run { provisioner.create(frozen) } },
            onDismiss = { review = null },
            body = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(frozen.confirmation())
                    if (riskWarning != null) {
                        SettingsNoticeCard(
                            text = riskWarning,
                            tone = if (frozen.approval == BotApprovalMode.Off) HermesBadgeTone.Danger else HermesBadgeTone.Warning,
                        )
                    }
                }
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
