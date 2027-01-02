package app.hermes.android

import android.content.res.Resources
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Full Section M & N Bot Capability Center:
 * - Eliminates the remote read-only wall when a [CapabilityManagementClient] / [MemoryEditorClient]
 *   is provided (explicitly, via CompositionLocal, or from on-device `LocalPhoneApi`), while preserving
 *   100% backwards compatibility with existing callers that supply only [ProfileCapabilitySnapshot].
 */
@Composable
internal fun BotProfileCapabilities(
    profile: String,
    label: String,
    snapshot: ProfileCapabilitySnapshot,
    onRefresh: (() -> Unit)?,
    store: BotProfileStore? = null,
    onSkillsChanged: (() -> Unit)? = null,
    onBack: () -> Unit,
    capabilityClient: CapabilityManagementClient? = null,
    memoryClient: MemoryEditorClient? = null,
    onSendSlashCommand: ((String) -> SlashDraftOutcome)? = null,
    onOpenSession: ((String) -> Unit)? = null,
    onOpenOAuthUrl: ((String) -> Unit)? = null,
    initialSkill: String? = null,
    initialMcp: String? = null,
    startOnMcp: Boolean = false,
    isCurrentPage: () -> Boolean = { true },
) {
    SelfAppControlGuard.ProtectScreen()
    BackHandler(onBack = onBack)
    val api = LocalPhoneApi.current?.takeIf { profile == "default" && it.phone?.identity != null }
    val context = LocalContext.current
    val resources = LocalResources.current
    val grant = store?.avatarGrant(profile)
    val phone =
        remember(store, api, grant) {
            if (api == null || grant == null) null else store?.phoneCapabilities(context, api)
        }
    val localCapClient = LocalCapabilityManagementClient.current
    val localMemClient = LocalMemoryEditorClient.current
    val effectiveCapClient =
        remember(capabilityClient, localCapClient, api) {
            capabilityClient ?: localCapClient ?: api?.capabilities?.management()
        }
    val effectiveMemClient =
        remember(memoryClient, localMemClient, api) {
            memoryClient ?: localMemClient ?: api?.capabilities?.memoryEditor()
        }

    var starMapOpen by remember(profile) { mutableStateOf(false) }
    if (starMapOpen && effectiveMemClient != null) {
        StarMapScreen(
            profile = profile,
            label = label,
            client = effectiveMemClient,
            onOpenSession = onOpenSession,
            onBack = { starMapOpen = false },
        )
        return
    }

    key(profile, phone != null, grant, effectiveCapClient != null, effectiveMemClient != null) {
        val tabs = listOf("技能", "MCP", "工具与插件", if (effectiveMemClient == null) "记忆" else "记忆与星图")
        val pager = rememberPagerState(initialPage = if (startOnMcp) 1 else 0) { tabs.size }
        val scope = rememberCoroutineScope()
        val reduced = rememberReducedMotion()
        val focus = LocalFocusManager.current
        val local = phone?.let { rememberPhoneSkills(it, snapshot, onSkillsChanged, visible = pager.currentPage == 0) }
        val manager = phone?.manager
        val directory = phone?.servers
        LaunchedEffect(directory) {
            if (directory != null) {
                snapshotFlow { pager.currentPage }.collect { page ->
                    if (page == 1) directory.refresh()
                }
            }
        }

        var addingPhoneMcp by remember(phone) { mutableStateOf(false) }
        var addingRemoteMcp by remember(effectiveCapClient, profile) { mutableStateOf(false) }
        var createSkillOpen by remember(effectiveCapClient, profile) { mutableStateOf(false) }
        var curatorOpen by remember(effectiveCapClient, profile) { mutableStateOf(false) }
        var skillsHubOpen by remember(effectiveCapClient, profile, store) { mutableStateOf(false) }
        var writeApprovalOpen by remember(effectiveCapClient, profile) { mutableStateOf(false) }
        var remoteSkills by remember(effectiveCapClient, profile) { mutableStateOf<List<ManagedSkillItem>?>(null) }
        var remoteSkillsLoading by remember(effectiveCapClient, profile) { mutableStateOf(false) }
        var remoteSkillsError by remember(effectiveCapClient, profile) { mutableStateOf<String?>(null) }
        var skillsReloadWarning by remember(effectiveCapClient, profile) { mutableStateOf<String?>(null) }
        var mcpRevision by remember(effectiveCapClient, profile) { mutableStateOf(0) }

        fun reloadRemoteSkills() {
            val client = effectiveCapClient ?: return
            scope.launch {
                remoteSkillsLoading = true
                remoteSkillsError = null
                try {
                    remoteSkills = client.listSkills(profile)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    remoteSkillsError = capabilityActionNotice(resources, err, "无法读取技能列表。下拉重试。")
                } finally {
                    remoteSkillsLoading = false
                }
            }
        }

        LaunchedEffect(effectiveCapClient, profile, pager.currentPage) {
            if (pager.currentPage == 0 && effectiveCapClient != null && remoteSkills == null && !remoteSkillsLoading) reloadRemoteSkills()
        }

        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).imePadding()) {
            HermesPageTopBar("Bot 能力", onBack) {
                Text(
                    label,
                    modifier = Modifier.widthIn(max = 120.dp).padding(end = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                when {
                    pager.currentPage == 0 && effectiveCapClient != null -> {
                        HermesIconButton(AppIconName.Sparkle, "技能养护器", onClick = { curatorOpen = true })
                        HermesIconButton(AppIconName.Add, "新建技能", onClick = { createSkillOpen = true })
                    }
                    pager.currentPage == 0 && local != null -> {
                        HermesIconButton(AppIconName.Add, "导入技能", onClick = local.pick)
                    }
                    pager.currentPage == 1 && phone != null -> {
                        HermesIconButton(AppIconName.Add, "添加 MCP 服务", onClick = { addingPhoneMcp = true })
                    }
                    pager.currentPage == 1 && effectiveCapClient != null -> {
                        HermesIconButton(AppIconName.Add, "添加远程 MCP 服务", onClick = { addingRemoteMcp = true })
                    }
                    pager.currentPage == 3 && effectiveMemClient != null -> {
                        HermesIconButton(AppIconName.Sparkle, "打开记忆星图", onClick = { starMapOpen = true })
                    }
                }
            }
            HermesSegmentedControl(
                options = tabs,
                selectedIndex = pager.currentPage,
                onSelect = {
                    focus.clearFocus()
                    scope.launch {
                        if (reduced) pager.scrollToPage(it) else pager.animateScrollToPage(it)
                    }
                },
                position = { pager.currentPage + pager.currentPageOffsetFraction },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            )
            val refreshing =
                when (pager.currentPage) {
                    0 -> remoteSkillsLoading || snapshot.skillsLoading || local?.loading == true
                    1 -> directory?.loading ?: snapshot.mcpLoading
                    3 -> snapshot.memoryLoading
                    else -> false
                }
            val refresh: (() -> Unit)? =
                when {
                    pager.currentPage == 0 && effectiveCapClient != null -> (
                        {
                            reloadRemoteSkills()
                            local?.refresh()
                            onRefresh?.invoke()
                        }
                    )
                    pager.currentPage == 0 && local != null -> (
                        {
                            local.refresh()
                            onRefresh?.invoke()
                        }
                    )
                    pager.currentPage == 1 && directory != null -> ({ scope.launch { directory.refresh(force = true) } })
                    pager.currentPage == 1 && effectiveCapClient != null -> (
                        {
                            mcpRevision++
                            onRefresh?.invoke()
                        }
                    )
                    else -> onRefresh
                }
            RefreshableContent(
                refreshing = refreshing,
                onRefresh = refresh,
                modifier = Modifier.fillMaxWidth().weight(1f).readingWallpaper(HermesWallpaperArea.Settings),
            ) {
                HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        when (page) {
                            0 ->
                                if (effectiveCapClient != null) {
                                    RemoteSkillsManagementSection(
                                        profile = profile,
                                        initialSkill = initialSkill,
                                        skills = remoteSkills,
                                        loading = remoteSkillsLoading,
                                        error = remoteSkillsError,
                                        client = effectiveCapClient,
                                        local = local,
                                        reloadWarning = skillsReloadWarning,
                                        onReloadWarning = { skillsReloadWarning = it },
                                        isCurrentPage = isCurrentPage,
                                        onReload = {
                                            reloadRemoteSkills()
                                            onSkillsChanged?.invoke()
                                        },
                                        onOpenCurator = { curatorOpen = true },
                                        onOpenHub = { skillsHubOpen = true },
                                        onOpenWriteApproval = { writeApprovalOpen = true },
                                    )
                                } else {
                                    SkillsSection(profile, snapshot, local, onRefresh != null)
                                }

                            1 ->
                                if (manager != null && directory != null) {
                                    PhoneMcpPage(manager, directory, addingPhoneMcp, initialMcp) { addingPhoneMcp = false }
                                } else if (effectiveCapClient != null) {
                                    RemoteMcpManagementSection(
                                        profile = profile,
                                        initialServer = initialMcp,
                                        client = effectiveCapClient,
                                        revision = mcpRevision,
                                        adding = addingRemoteMcp,
                                        onCloseAdd = { addingRemoteMcp = false },
                                        onOpenOAuthUrl = onOpenOAuthUrl,
                                    )
                                } else {
                                    McpServersSection(snapshot, onRefresh != null)
                                }

                            2 ->
                                if (effectiveCapClient != null) {
                                    PluginCenterScreen(
                                        profile = profile,
                                        client = effectiveCapClient,
                                        embedded = true,
                                    )
                                } else {
                                    CapabilityStatus(false, empty = "连接完整服务端后可管理工具集、插件与连接器")
                                }

                            else ->
                                if (effectiveMemClient != null) {
                                    MemoryEditorScreen(
                                        profile = profile,
                                        client = effectiveMemClient,
                                        embedded = true,
                                        onOpenStarMap = { starMapOpen = true },
                                        onSendSlashCommand = onSendSlashCommand,
                                    )
                                } else {
                                    MemorySummarySection(snapshot, onRefresh != null)
                                }
                        }
                    }
                }
            }
        }

        if (createSkillOpen && effectiveCapClient != null) {
            SkillEditorSheet(
                profile = profile,
                existing = null,
                client = effectiveCapClient,
                onSaved = {
                    skillsReloadWarning = null
                    reloadRemoteSkills()
                    onSkillsChanged?.invoke()
                },
                onReloadWarning = { skillsReloadWarning = it },
                onDismiss = { createSkillOpen = false },
            )
        }

        if (curatorOpen && effectiveCapClient != null) {
            SkillCuratorSheet(
                profile = profile,
                skills = remoteSkills.orEmpty(),
                client = effectiveCapClient,
                memoryClient = effectiveMemClient,
                onSkillsChanged = {
                    reloadRemoteSkills()
                    onSkillsChanged?.invoke()
                },
                onSendSlashCommand = onSendSlashCommand,
                onDismiss = { curatorOpen = false },
            )
        }

        if (skillsHubOpen && effectiveCapClient != null) {
            SkillHubBrowseSheet(
                profile = profile,
                client = effectiveCapClient,
                isCurrentTarget = skillHubTarget(store, profile, grant) { skillsHubOpen && isCurrentPage() },
                onInstalled = {
                    skillsReloadWarning = null
                    reloadRemoteSkills()
                    onSkillsChanged?.invoke()
                },
                onDismiss = { skillsHubOpen = false },
            )
        }

        if (writeApprovalOpen && effectiveCapClient != null) {
            SkillWriteApprovalDialog(
                profile = profile,
                client = effectiveCapClient,
                onSendSlashCommand = onSendSlashCommand,
                onDismiss = { writeApprovalOpen = false },
            )
        }
    }
}

@Composable
private fun RemoteSkillsManagementSection(
    profile: String,
    initialSkill: String?,
    skills: List<ManagedSkillItem>?,
    loading: Boolean,
    error: String?,
    client: CapabilityManagementClient,
    local: PhoneSkillActions?,
    reloadWarning: String?,
    onReloadWarning: (String?) -> Unit,
    isCurrentPage: () -> Boolean,
    onReload: () -> Unit,
    onOpenCurator: () -> Unit,
    onOpenHub: () -> Unit,
    onOpenWriteApproval: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var query by remember(profile, initialSkill) { mutableStateOf(initialSkill.orEmpty()) }
    var busySkill by remember(profile) { mutableStateOf<String?>(null) }
    var reloadingSkills by remember(client, profile) { mutableStateOf(false) }
    var actionError by remember(profile) { mutableStateOf<String?>(null) }
    var actionNotice by remember(profile) { mutableStateOf<String?>(null) }
    var editing by remember(profile) { mutableStateOf<ManagedSkillItem?>(null) }

    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HermesButton("技能市场", style = HermesButtonStyle.Tonal, onClick = onOpenHub)
        HermesButton(
            text = if (reloadingSkills) "重发现中…" else "重新发现",
            style = HermesButtonStyle.Tonal,
            enabled = busySkill == null && !reloadingSkills && client.supportsGatewayRpc && isCurrentPage(),
            onClick = {
                if (busySkill != null || reloadingSkills || !isCurrentPage()) return@HermesButton
                reloadingSkills = true
                actionError = null
                actionNotice = null
                scope.launch {
                    try {
                        val res = client.reloadSkills(profile)
                        if (!isCurrentPage()) return@launch
                        if (res.ok) {
                            onReloadWarning(null)
                            actionNotice = res.message.ifBlank { "已重新发现技能" }
                            onReload()
                        } else {
                            actionError = res.message.ifBlank { "服务端未确认技能热重载完成" }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (err: Exception) {
                        if (isCurrentPage()) {
                            actionError = capabilityActionNotice(resources, err, "技能热重载失败，请检查网关连接后重试。")
                        }
                    } finally {
                        reloadingSkills = false
                    }
                }
            },
        )
        HermesButton("养护器", style = HermesButtonStyle.Tonal, onClick = onOpenCurator)
        HermesButton("写入审批", style = HermesButtonStyle.Text, onClick = onOpenWriteApproval)
        if (local != null) {
            HermesButton("导入", style = HermesButtonStyle.Text, onClick = local.pick)
        }
    }
    if (!client.supportsGatewayRpc) {
        Text(
            text = "当前连接未开启实时网关，暂不支持热重载技能。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    val searchFocus = LocalFocusManager.current
    CatalogSearchBar(
        query = query,
        onQueryChange = { query = it },
        placeholder = "搜索技能名称、分类或说明",
        inputModifier = Modifier.testTag("managed-skills-search"),
        onSearch = { searchFocus.clearFocus() },
    )

    actionNotice?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
    reloadWarning?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
    (actionError ?: error)?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

    val items =
        remember(skills, query) {
            val all = skills.orEmpty()
            val needle = query.trim()
            if (needle == initialSkill) {
                all.filter { it.name == needle }
            } else if (needle.isEmpty()) {
                all
            } else {
                all.filter {
                    it.name.contains(needle, ignoreCase = true) ||
                        it.category.contains(needle, ignoreCase = true) ||
                        it.description.contains(needle, ignoreCase = true)
                }
            }
        }

    when {
        loading && skills == null -> CapabilityStatus(true)
        skills == null -> CapabilityStatus(false, empty = error)
        items.isEmpty() -> CapabilityStatus(false, empty = if (query.isBlank()) "暂无技能" else "没有匹配的技能")
        else ->
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
            ) {
                itemsIndexed(items, key = { _, s -> "${s.category}:${s.name}" }) { index, skill ->
                    HermesListRow(
                        title = skill.name,
                        subtitle =
                            buildString {
                                if (skill.description.isNotBlank()) append(skill.description)
                                val meta =
                                    listOfNotNull(
                                        skill.category.takeIf { it.isNotBlank() },
                                        provenanceLabel(skill.provenance),
                                        if (skill.locked) "已锁定" else null,
                                    ).joinToString(" · ")
                                if (meta.isNotBlank()) {
                                    if (isNotEmpty()) append("\n")
                                    append(meta)
                                }
                            },
                        modifier = Modifier.hermesSegmentedCard(index, items.size),
                        icon = if (skill.locked) AppIconName.Pin else AppIconName.Sparkle,
                        onClick = { editing = skill },
                        trailingContent = {
                            Switch(
                                checked = skill.enabled,
                                enabled = busySkill == null && !reloadingSkills,
                                colors = hermesSwitchColors(LocalPalette.current),
                                onCheckedChange = { enabled ->
                                    if (busySkill != null || reloadingSkills) return@Switch
                                    busySkill = skill.name
                                    actionError = null
                                    actionNotice = null
                                    scope.launch {
                                        try {
                                            client.toggleSkill(profile, skill.name, enabled)
                                            actionNotice = "${if (enabled) "已启用" else "已停用"} ${skill.name}"
                                            onReload()
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (err: Exception) {
                                            actionError = capabilityActionNotice(resources, err, "状态未确认。请刷新核对。")
                                        } finally {
                                            busySkill = null
                                        }
                                    }
                                },
                            )
                        },
                    )
                }
            }
    }

    editing?.let { skill ->
        SkillEditorSheet(
            profile = profile,
            existing = skill,
            client = client,
            onSaved = {
                onReloadWarning(null)
                onReload()
            },
            onReloadWarning = { onReloadWarning(it) },
            onDismiss = { editing = null },
        )
    }
}

@Composable
private fun RemoteMcpManagementSection(
    profile: String,
    initialServer: String?,
    client: CapabilityManagementClient,
    revision: Int,
    adding: Boolean,
    onCloseAdd: () -> Unit,
    onOpenOAuthUrl: ((String) -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resources = LocalResources.current
    var servers by remember(profile) { mutableStateOf<List<McpServerEntry>?>(null) }
    var loading by remember(profile) { mutableStateOf(true) }
    var busy by remember(profile) { mutableStateOf(false) }
    var error by remember(profile) { mutableStateOf<String?>(null) }
    var notice by remember(profile) { mutableStateOf<String?>(null) }
    var selected by remember(profile) { mutableStateOf<McpServerEntry?>(null) }

    fun load() {
        scope.launch {
            loading = true
            error = null
            try {
                val refreshed = client.listMcpServers(profile)
                servers = refreshed
                selected?.let { current ->
                    val matching = refreshed.firstOrNull { it.name == current.name }
                    if (matching == null || mcpServerTargetFingerprint(matching) != mcpServerTargetFingerprint(current)) {
                        selected = null
                        error = "MCP 服务「${current.name}」已变更或移除，已关闭旧详情，请重新核对。"
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                error = capabilityActionNotice(resources, err, "无法读取 MCP 服务。下拉重试。")
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(profile, client, revision) { load() }

    fun launchOAuthUrl(url: String) {
        if (onOpenOAuthUrl != null) {
            onOpenOAuthUrl(url)
            return
        }
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
        val allowed =
            uri.scheme.equals("https", true) ||
                (uri.scheme.equals("http", true) && uri.host in setOf("127.0.0.1", "localhost"))
        if (!allowed) return
        runCatching {
            CustomTabsIntent
                .Builder()
                .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                .build()
                .launchUrl(context, uri)
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "共 ${servers?.size ?: 0} 个服务",
            style = MaterialTheme.typography.labelMedium.tabular(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    notice?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
    error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

    var filter by remember(profile, initialServer) { mutableStateOf(initialServer) }
    filter?.let { name ->
        TextButton(onClick = { filter = null }) { Text("$name · 查看全部 MCP 服务") }
    }
    val list = servers?.filter { filter == null || it.name == filter }
    when {
        loading && list == null -> CapabilityStatus(true)
        list == null -> CapabilityStatus(false, empty = error)
        list.isEmpty() -> CapabilityStatus(false, empty = if (filter == null) "暂无远程 MCP 服务，点击右上角 + 添加" else "未找到这项 MCP 服务。请刷新。")
        else ->
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
            ) {
                itemsIndexed(list, key = { _, s -> s.name }) { index, server ->
                    HermesListRow(
                        title = server.name,
                        subtitle =
                            listOfNotNull(
                                server.transport.label,
                                server.auth.label,
                                if (server.isPluginOwned) "插件提供(${server.plugin.orEmpty()})" else "用户配置",
                                server.url ?: server.command,
                            ).joinToString(" · "),
                        modifier = Modifier.hermesSegmentedCard(index, list.size),
                        icon = AppIconName.Cloud,
                        onClick = { selected = server },
                        trailingContent = {
                            Switch(
                                checked = server.enabled,
                                enabled = !busy,
                                colors = hermesSwitchColors(LocalPalette.current),
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        busy = true
                                        error = null
                                        try {
                                            client.setMcpServerEnabled(profile, server.name, enabled)
                                            servers = servers?.map { if (it.name == server.name) it.copy(enabled = enabled) else it }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (err: Exception) {
                                            error = capabilityActionNotice(resources, err, "状态未确认。请刷新核对。")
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

    if (adding) {
        AddRemoteMcpDialog(
            profile = profile,
            client = client,
            onAdded = { created ->
                notice = "已添加 MCP 服务：${created.name}"
                onCloseAdd()
                load()
            },
            onDismiss = onCloseAdd,
        )
    }

    selected?.let { server ->
        RemoteMcpDetailDialog(
            profile = profile,
            server = server,
            client = client,
            onLaunchOAuth = ::launchOAuthUrl,
            onChanged = { msg ->
                notice = msg
                selected = null
                load()
            },
            onDismiss = { selected = null },
        )
    }
}

@Composable
private fun AddRemoteMcpDialog(
    profile: String,
    client: CapabilityManagementClient,
    onAdded: (McpServerEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var transportTab by remember { mutableStateOf(0) } // 0=HTTP, 1=stdio
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var authMode by remember { mutableStateOf(McpAuthMode.NONE) }
    var bearerToken by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var argsText by remember { mutableStateOf("") }
    var envText by remember { mutableStateOf("") }
    var showEnv by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val dialogScheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = dialogScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = { Text("添加远程 MCP 服务", style = MaterialTheme.typography.titleMedium, color = dialogScheme.onSurface) },
        text = {
            SecureDialogWindowEffect()
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesSegmentedControl(
                    options = listOf("HTTP / SSE", "Stdio 命令"),
                    selectedIndex = transportTab,
                    onSelect = { transportTab = it },
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("服务名称") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (transportTab == 0) {
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("服务地址 (URL)") },
                        placeholder = { Text("https://example.com/mcp") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        McpAuthMode.entries.forEach { mode ->
                            HermesFilterChip(
                                label = mode.label,
                                selected = authMode == mode,
                                enabled = !busy,
                                onClick = { authMode = mode },
                            )
                        }
                    }
                    if (authMode == McpAuthMode.HEADER) {
                        OutlinedTextField(
                            value = bearerToken,
                            onValueChange = { bearerToken = it },
                            label = { Text("Bearer Token") },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            singleLine = true,
                            enabled = !busy,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .semantics { password() }
                                    .blockSecretCopyCut(),
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = command,
                        onValueChange = { command = it },
                        label = { Text("命令 (command)") },
                        placeholder = { Text("npx / uvx / python") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = argsText,
                        onValueChange = { argsText = it },
                        label = { Text("参数（空格分隔，可选）") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = envText,
                        onValueChange = { envText = it },
                        label = { Text("环境变量（每行 KEY=VALUE，可选）") },
                        visualTransformation = if (showEnv) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, autoCorrectEnabled = false),
                        trailingIcon = {
                            TextButton(
                                onClick = { showEnv = !showEnv },
                                enabled = !busy,
                                modifier =
                                    Modifier.semantics {
                                        stateDescription = if (showEnv) "环境变量可见" else "环境变量已隐藏"
                                    },
                            ) {
                                Text(if (showEnv) "隐藏" else "显示", style = MaterialTheme.typography.labelMedium)
                            }
                        },
                        minLines = 2,
                        maxLines = 4,
                        enabled = !busy,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .then(if (!showEnv) Modifier.semantics { password() } else Modifier)
                                .blockSecretCopyCut(active = !showEnv),
                    )
                }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(
                enabled = !busy && name.isNotBlank() && (if (transportTab == 0) url.isNotBlank() else command.isNotBlank()),
                onClick = {
                    scope.launch {
                        busy = true
                        error = null
                        try {
                            val input =
                                if (transportTab == 0) {
                                    McpServerCreateInput(
                                        name = name.trim(),
                                        url = url.trim(),
                                        auth = authMode,
                                        bearerToken = if (authMode == McpAuthMode.HEADER) bearerToken.trim() else null,
                                    )
                                } else {
                                    val args = argsText.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                                    val envMap =
                                        envText
                                            .lineSequence()
                                            .mapNotNull { line ->
                                                val idx = line.indexOf('=')
                                                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                                            }.toMap()
                                    McpServerCreateInput(
                                        name = name.trim(),
                                        command = command.trim(),
                                        args = args,
                                        env = envMap,
                                    )
                                }
                            onAdded(client.addMcpServer(profile, input))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (err: Exception) {
                            error = capabilityActionNotice(resources, err, "未能添加。请核对名称和连接方式。")
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "添加中…" else "添加") }
        },
    )
}

internal fun mcpServerTargetFingerprint(server: McpServerEntry): String {
    val rawUrl = server.url?.trim().orEmpty()
    val redactedUrl = rawUrl.substringBefore('?').substringBefore('#')
    val payload =
        listOf(
            server.name,
            server.transport.name,
            server.auth.name,
            server.source,
            server.plugin.orEmpty(),
            redactedUrl,
            server.command.orEmpty(),
            server.args.joinToString("\u0000"),
            server.redactedEnv.keys
                .sorted()
                .joinToString(","),
        ).joinToString("\u0001")
    return phoneTextDigest(payload)
}

internal fun applyMcpOAuthCancelResult(
    current: McpOAuthFlowState?,
    flowId: String,
    returnedStatus: String,
): McpOAuthFlowState? {
    if (current?.flowId != flowId) return current
    val normalized = returnedStatus.trim().lowercase()
    return when (normalized) {
        "approved" -> current.copy(status = "approved", error = null)
        "expired" -> current.copy(status = "expired", error = null)
        "error", "cancelled", "" -> current.copy(status = "cancelled", error = null)
        else -> current.copy(status = normalized, error = null)
    }
}

internal fun applyMcpOAuthPollError(
    resources: Resources,
    current: McpOAuthFlowState?,
    flowId: String,
    error: Exception,
    consecutiveTransientErrors: Int = 0,
): Pair<McpOAuthFlowState?, Boolean> {
    if (current?.flowId != flowId) return current to false
    if (error is ApiException && error.httpCode == 404) {
        return current.copy(status = "expired", error = null) to true
    }
    if (error is ApiException && error.httpCode in setOf(401, 403, 409)) {
        return current.copy(
            status = "error",
            error = capabilityActionNotice(resources, error, "授权状态核对已停止"),
        ) to true
    }
    if (consecutiveTransientErrors >= 5) {
        return current.copy(
            status = "error",
            error = capabilityActionNotice(resources, error, "授权状态多次核对失败，请重试"),
        ) to true
    }
    return current to false
}

private fun localizeMcpOAuthStatus(status: String): String =
    when (status.trim().lowercase()) {
        "starting" -> "正在准备授权"
        "authorization_required" -> "等待浏览器授权"
        "approved" -> "已授权"
        "cancelled" -> "已取消"
        "expired" -> "已过期"
        "error" -> "授权失败"
        else -> status
    }

@Composable
private fun RemoteMcpDetailDialog(
    profile: String,
    server: McpServerEntry,
    client: CapabilityManagementClient,
    onLaunchOAuth: (String) -> Unit,
    onChanged: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var testResult by remember(profile, client, server.name) { mutableStateOf<McpServerTestResult?>(null) }
    var oauthFlow by remember(profile, client, server.name) { mutableStateOf<McpOAuthFlowState?>(null) }
    var oauthOpSeq by remember(profile, client, server.name) { mutableLongStateOf(0L) }
    var pollRestartSeq by remember(profile, client, server.name) { mutableLongStateOf(0L) }
    val useIncludeAllowlist = server.toolFilter.include != null
    val includedTools =
        remember(profile, client, server.name) {
            mutableStateListOf<String>().apply { addAll(server.toolFilter.include.orEmpty()) }
        }
    val excludedTools =
        remember(profile, client, server.name) {
            mutableStateListOf<String>().apply { addAll(server.toolFilter.exclude.orEmpty()) }
        }
    var busy by remember(profile, client, server.name) { mutableStateOf(false) }
    var confirmDelete by remember(profile, client, server.name) { mutableStateOf(false) }
    var error by remember(profile, client, server.name) { mutableStateOf<String?>(null) }

    val activeOAuthFlowId = oauthFlow?.flowId?.takeIf { it.isNotBlank() }
    val latestOAuthStatus by rememberUpdatedState(oauthFlow?.status)

    // Cancel any unfinished OAuth flow when the dialog is dismissed so the server-side slot is freed.
    DisposableEffect(profile, client, activeOAuthFlowId) {
        onDispose {
            val flowId = activeOAuthFlowId ?: return@onDispose
            if (latestOAuthStatus in setOf("starting", "authorization_required")) {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        withTimeoutOrNull(5_000L) {
                            client.cancelMcpOAuthFlow(profile, flowId)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Best-effort cancellation on dismiss.
                    }
                }
            }
        }
    }

    // Poll active OAuth flow every 2s until settled or dialog closes.
    LaunchedEffect(profile, client, activeOAuthFlowId, pollRestartSeq) {
        val activeFlowId = activeOAuthFlowId ?: return@LaunchedEffect
        val gen = oauthOpSeq
        var consecutivePollErrors = 0
        while (isActive) {
            val currentStatus = oauthFlow?.status
            if (currentStatus in setOf("approved", "error", "cancelled", "expired")) break
            delay(2000L)
            try {
                val updated = client.pollMcpOAuthFlow(profile, activeFlowId)
                if (oauthFlow?.flowId != activeFlowId || oauthOpSeq != gen) break
                consecutivePollErrors = 0
                oauthFlow = updated
                if (updated.status == "approved") {
                    onChanged("已完成 ${server.name} OAuth 授权")
                    break
                }
                if (updated.status in setOf("error", "cancelled", "expired")) break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                if (oauthFlow?.flowId != activeFlowId || oauthOpSeq != gen) break
                val isLocalDefer = err is ServiceReadDeferred
                if (!isLocalDefer) consecutivePollErrors++
                val (nextState, shouldStop) =
                    applyMcpOAuthPollError(resources, oauthFlow, activeFlowId, err, consecutivePollErrors)
                if (shouldStop) {
                    oauthFlow = nextState
                    break
                }
            }
        }
    }

    val dialogScheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = dialogScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                if (confirmDelete) "删除 MCP 服务 ${server.name}？" else server.name,
                style = MaterialTheme.typography.titleMedium,
                color = dialogScheme.onSurface,
            )
        },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
                if (confirmDelete) {
                    Text("确认后将从当前 Bot 配置中移除 ${server.name}。")
                } else {
                    Text(
                        text = "${server.transport.label} · ${server.auth.label}${server.url?.let {
                            "\n$it"
                        } ?: server.command?.let { "\n$it" }.orEmpty()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HermesButton(
                            text = "测试连接",
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    error = null
                                    try {
                                        testResult = client.testMcpServer(profile, server.name, refresh = true)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (err: Exception) {
                                        error = capabilityActionNotice(resources, err, "连接失败。请检查地址和授权。")
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                        if (server.transport == McpTransport.HTTP && server.auth != McpAuthMode.HEADER) {
                            val oauthActive = oauthFlow?.status in setOf("starting", "authorization_required")
                            HermesButton(
                                text = "OAuth 授权",
                                style = HermesButtonStyle.Primary,
                                enabled = !busy && !oauthActive,
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        error = null
                                        try {
                                            val gen = ++oauthOpSeq
                                            val flow = client.startMcpOAuth(profile, server.name)
                                            if (oauthOpSeq == gen) {
                                                oauthFlow = flow
                                                flow.authorizationUrl?.let(onLaunchOAuth)
                                            }
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (err: Exception) {
                                            error = capabilityActionNotice(resources, err, "无法发起授权。请核对服务设置。")
                                            if (oauthFlow?.status in setOf("starting", "authorization_required")) {
                                                pollRestartSeq++
                                            }
                                        } finally {
                                            busy = false
                                        }
                                    }
                                },
                            )
                        }
                    }

                    oauthFlow?.let { flow ->
                        val detail = listOfNotNull(flow.error, flow.discoveryError).joinToString(" · ")
                        SettingsNoticeCard(
                            text = "OAuth 状态：${localizeMcpOAuthStatus(flow.status)}${if (detail.isNotEmpty()) "（$detail）" else ""}",
                            tone =
                                when (flow.status) {
                                    "approved" -> HermesBadgeTone.Success
                                    "error" -> HermesBadgeTone.Danger
                                    else -> HermesBadgeTone.Primary
                                },
                        )
                        if (flow.status in setOf("starting", "authorization_required")) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                flow.authorizationUrl?.let { authUrl ->
                                    HermesButton(
                                        text = "打开授权页",
                                        style = HermesButtonStyle.Tonal,
                                        onClick = { onLaunchOAuth(authUrl) },
                                    )
                                }
                                HermesButton(
                                    text = "取消授权",
                                    style = HermesButtonStyle.Text,
                                    destructive = true,
                                    onClick = {
                                        scope.launch {
                                            val targetFlowId = flow.flowId
                                            val gen = ++oauthOpSeq
                                            error = null
                                            try {
                                                val settled = client.cancelMcpOAuthFlow(profile, targetFlowId)
                                                if (oauthOpSeq == gen) {
                                                    val next = applyMcpOAuthCancelResult(oauthFlow, targetFlowId, settled)
                                                    oauthFlow = next
                                                    if (next?.status == "approved") {
                                                        onChanged("已完成 ${server.name} OAuth 授权")
                                                    }
                                                }
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (err: Exception) {
                                                if (oauthOpSeq == gen) {
                                                    error = capabilityActionNotice(resources, err, "取消授权失败，请核对当前授权状态")
                                                    if (oauthFlow?.status in setOf("starting", "authorization_required")) {
                                                        pollRestartSeq++
                                                    }
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }

                    testResult?.let { result ->
                        SettingsNoticeCard(
                            text =
                                if (result.ok) {
                                    "连接正常，共发现 ${result.tools.size} 个工具"
                                } else {
                                    "连接失败：${result.error.orEmpty()}"
                                },
                            tone = if (result.ok) HermesBadgeTone.Success else HermesBadgeTone.Danger,
                        )
                        if (result.tools.isNotEmpty()) {
                            Text(
                                text =
                                    if (useIncludeAllowlist) {
                                        "工具白名单过滤（include 模式：仅勾选工具生效）"
                                    } else {
                                        "按工具勾选过滤（exclude 模式：取消勾选即排除）"
                                    },
                                style = MaterialTheme.typography.labelMedium,
                            )
                            result.tools.forEach { tool ->
                                val included =
                                    if (useIncludeAllowlist) {
                                        tool.name in includedTools
                                    } else {
                                        tool.name !in excludedTools
                                    }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = included,
                                        onCheckedChange = { allow ->
                                            if (useIncludeAllowlist) {
                                                if (allow) {
                                                    if (tool.name !in includedTools) includedTools.add(tool.name)
                                                } else {
                                                    includedTools.remove(tool.name)
                                                }
                                            } else {
                                                if (allow) {
                                                    excludedTools.remove(tool.name)
                                                } else if (tool.name !in excludedTools) {
                                                    excludedTools.add(tool.name)
                                                }
                                            }
                                        },
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(tool.name, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                        if (tool.description.isNotBlank()) {
                                            Text(
                                                tool.description,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                            HermesButton(
                                text = "保存工具过滤",
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        error = null
                                        try {
                                            if (useIncludeAllowlist) {
                                                client.setMcpServerTools(
                                                    profile = profile,
                                                    name = server.name,
                                                    include = includedTools.toList(),
                                                )
                                            } else {
                                                client.setMcpServerTools(
                                                    profile = profile,
                                                    name = server.name,
                                                    exclude = excludedTools.toList(),
                                                )
                                            }
                                            onChanged("已更新 ${server.name} 工具过滤规则")
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (err: Exception) {
                                            error = capabilityActionNotice(resources, err, "筛选未确认。请刷新核对。")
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
        },
        dismissButton = {
            if (!server.isPluginOwned) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (!confirmDelete) {
                            confirmDelete = true
                        } else {
                            scope.launch {
                                busy = true
                                error = null
                                try {
                                    // Upstream DELETE /api/mcp/servers/{name} has no atomic precondition; re-read before deleting.
                                    val expectedFingerprint = mcpServerTargetFingerprint(server)
                                    val live = client.listMcpServers(profile).firstOrNull { it.name == server.name }
                                    if (live == null || mcpServerTargetFingerprint(live) != expectedFingerprint) {
                                        confirmDelete = false
                                        error = "目标 MCP 服务已变化或移除，已取消删除，请刷新核对。"
                                    } else {
                                        client.deleteMcpServer(profile, server.name)
                                        onChanged("已删除 MCP 服务 ${server.name}")
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (err: Exception) {
                                    error = capabilityActionNotice(resources, err, "删除未确认。请刷新核对。")
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    },
                ) { Text(if (confirmDelete) "确认删除" else "移除服务", color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = { if (confirmDelete) confirmDelete = false else onDismiss() }) {
                Text(if (confirmDelete) "取消" else "完成")
            }
        },
    )
}

@Composable
private fun SkillsSection(
    profile: String,
    snapshot: ProfileCapabilitySnapshot,
    local: PhoneSkillActions?,
    canRead: Boolean,
) {
    val skills =
        remember(local?.entries, local?.loading, local?.failed, snapshot.skills) {
            if (local == null || local.entries.isEmpty() && (local.loading || local.failed)) {
                snapshot.skills
            } else {
                val imported = local.entries.map { it.directoryItem }
                (imported + snapshot.skills.orEmpty().filter { it.category != "mobile-imports" }).distinctBy { it.name to it.category }
            }
        }
    when {
        !skills.isNullOrEmpty() -> SkillDirectory(profile, skills, local)
        local?.loading == true -> CapabilityStatus(true)
        local?.failed == true -> CapabilityStatus(false, failure = "无法读取技能")
        snapshot.skills == null ->
            CapabilityStatus(
                snapshot.skillsLoading || canRead && snapshot.skillsError == null,
                failure = snapshot.skillsError,
            )
        else -> CapabilityStatus(false, "暂无技能")
    }
}

@Composable
private fun McpServersSection(
    snapshot: ProfileCapabilitySnapshot,
    canRead: Boolean,
) {
    val servers = snapshot.mcpServers
    when {
        servers == null -> CapabilityStatus(snapshot.mcpLoading || canRead && snapshot.mcpError == null, failure = snapshot.mcpError)
        servers.isEmpty() -> CapabilityStatus(false, "暂无 MCP 服务")
        else ->
            LazyColumn(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
            ) {
                itemsIndexed(servers) { index, server ->
                    HermesListRow(
                        title = server.name,
                        modifier = Modifier.hermesSegmentedCard(index, servers.size),
                        icon = AppIconName.Cloud,
                        trailingContent = {
                            HermesTonalBadge(
                                text = if (server.enabled) "已启用" else "已停用",
                                tone = if (server.enabled) HermesBadgeTone.Success else HermesBadgeTone.Neutral,
                                tabular = false,
                            )
                        },
                    )
                }
            }
    }
}

@Composable
private fun MemorySummarySection(
    snapshot: ProfileCapabilitySnapshot,
    canRead: Boolean,
) {
    val summary = snapshot.memorySummary
    if (summary == null) {
        CapabilityStatus(snapshot.memoryLoading || canRead && snapshot.memoryError == null, failure = snapshot.memoryError)
        return
    }
    val sizes = summary.builtinSizes.filterKeys { it == "MEMORY.md" || it == "USER.md" }.toSortedMap()
    val other = summary.availableProviders.filter { it.isNotBlank() && it != summary.provider }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            SettingsSegmentedGroup {
                ProfileSettingsRow(
                    title = "当前提供方",
                    value = summary.provider.ifBlank { "内置记忆" },
                    iconRes = R.drawable.ic_memory,
                    count = if (other.isEmpty()) 1 else 2,
                )
                if (other.isNotEmpty()) {
                    ProfileSettingsRow(
                        title = "其他可用提供方",
                        value = other.joinToString("、"),
                        iconRes = R.drawable.ic_mcp,
                        index = 1,
                        count = 2,
                    )
                }
            }
        }
        if (sizes.isNotEmpty()) {
            item {
                SettingsSegmentedGroup {
                    sizes.entries.forEachIndexed { index, (name, bytes) ->
                        ProfileSettingsRow(
                            title = name,
                            index = index,
                            count = sizes.size,
                            trailing = {
                                Text(
                                    "$bytes B",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium.tabular(),
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

// Native replies may contain configuration fragments, local paths or provider errors.
// Render only known status codes and messages authored by the client.
internal fun capabilityActionNotice(
    resources: Resources,
    failure: Exception,
    fallback: String,
): String =
    when {
        failure is CancellationException -> throw failure
        failure is ServiceReadDeferred ->
            serverRetryHint(resources, failure.retryAtMs) ?: connectionProblem(resources, failure.issue)
        failure is ApiException && failure.maybeAccepted -> "结果未确认。请先刷新核对。"
        failure is ApiException && failure.httpCode == 401 -> LOGIN_EXPIRED_MESSAGE
        failure is ApiException && failure.httpCode == 403 -> "无权访问。请核对 Bot 权限。"
        failure is ApiException && failure.httpCode in setOf(408, 429, 504) ->
            connectionProblem(resources, httpIssue(failure.httpCode))
        else -> fallback
    }

@Composable
private fun CapabilityStatus(
    loading: Boolean,
    empty: String? = null,
    failure: String? = null,
) {
    LazyColumn(
        Modifier.fillMaxSize(),
        verticalArrangement = if (loading) Arrangement.Top else Arrangement.Center,
    ) {
        item {
            if (loading) {
                HermesShimmerList(count = 4, lines = 2)
                return@item
            }
            Text(
                when {
                    empty != null -> empty
                    failure == LOGIN_EXPIRED_MESSAGE -> LOGIN_EXPIRED_MESSAGE
                    failure == "当前账号无权查看此能力" -> "无权查看"
                    failure == "无法读取技能" -> "无法读取技能。下拉重试。"
                    else -> "暂不可用"
                },
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
    }
}
