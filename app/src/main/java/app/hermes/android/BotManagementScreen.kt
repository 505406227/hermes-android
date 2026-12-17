package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun BotManagementScreen(
    store: BotProfileStore,
    preferences: BotProfilePreferences,
    creator: DashboardBotCreator?,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
    creationModels: ((String) -> BotCreationCatalog)? = null,
) {
    val listScroll = rememberScrollState()
    val childStates = rememberSaveableStateHolder()
    var query by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableStateOf("") }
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
            childStates.removeState("create")
            childStates.removeState("approvals")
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
    val visible =
        store.directory?.profiles.orEmpty().filter { id ->
            val key = query.trim()
            key.isEmpty() ||
                id.contains(key, true) ||
                store.summaries[id]?.label?.contains(key, true) == true ||
                store.details[id]?.description?.contains(key, true) == true
        }
    ProfileSettingsLayout(
        title = "Bot 管理",
        onBack = onBack,
        scrollState = listScroll,
        refreshing = refreshing,
        onRefresh = { revision++ },
        action = {
            if (creator != null && !creator.denied && store.directoryVerified) {
                HermesIconButton(AppIconName.Add, "创建 Bot", onClick = { page = "create" })
            }
        },
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("搜索名称、ID 或简介") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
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
                HermesListRow(
                    title = store.summaries[id]?.label ?: id,
                    subtitle = listOfNotNull(
                        store.summaries[id]?.label?.takeIf { it != id }?.let { "@$id" },
                        store.details[id]?.description?.takeIf(String::isNotBlank),
                    ).joinToString(" · ").ifBlank { null },
                    modifier = Modifier.hermesSegmentedCard(index, visible.size),
                    leadingContent = { BotAvatar(id, 36.dp, bitmap = store.avatars[id]) },
                    trailingContent = { AppIcon(AppIconName.ChevronRight, size = 16.dp) },
                    onClick = { onSelect(id) },
                )
            }
        }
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
