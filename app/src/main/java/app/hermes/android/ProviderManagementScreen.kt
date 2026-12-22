package app.hermes.android

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private enum class ProviderTab(
    val label: String,
) {
    CATALOG("目录"),
    CUSTOM("自定义端点"),
    OAUTH("OAuth"),
    POOL("密钥池"),
}

private fun tierBadgeTone(tier: ProviderTier): HermesBadgeTone =
    when (tier) {
        ProviderTier.T1_OFFICIAL_BUILTIN -> HermesBadgeTone.Primary
        ProviderTier.T2_OFFICIAL_PLUGIN -> HermesBadgeTone.Secondary
        ProviderTier.T3_MODELS_DEV_CATALOG -> HermesBadgeTone.Tertiary
        ProviderTier.T4_CUSTOM_COMPATIBLE -> HermesBadgeTone.Neutral
    }

@Composable
internal fun ProviderManagementScreen(
    client: ProviderManagementClient,
    profile: String? = null,
    onBack: () -> Unit,
    onOpenVerificationUrl: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var activeTab by remember { mutableStateOf(ProviderTab.CATALOG) }
    var loading by remember { mutableStateOf(false) }
    var errorNotice by remember { mutableStateOf<String?>(null) }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    var endpointsSnapshot by remember { mutableStateOf<CustomEndpointsSnapshot?>(null) }
    var envStatus by remember { mutableStateOf<Map<String, ProviderEnvVarStatus>>(emptyMap()) }
    var oauthProviders by remember { mutableStateOf<List<OAuthProviderStatus>>(emptyList()) }
    var poolGroups by remember { mutableStateOf<List<CredentialPoolGroup>>(emptyList()) }
    var refreshTick by remember { mutableIntStateOf(0) }

    var catalogQuery by remember { mutableStateOf("") }
    var selectedTier by remember { mutableStateOf<ProviderTier?>(null) }
    var configuringCatalogEntry by remember { mutableStateOf<ProviderCatalogEntry?>(null) }
    var editingEndpoint by remember { mutableStateOf<CustomEndpointEntry?>(null) }
    var creatingEndpoint by remember { mutableStateOf(false) }
    var pendingDeleteEndpoint by remember { mutableStateOf<CustomEndpointEntry?>(null) }
    var pendingDisconnectOAuth by remember { mutableStateOf<OAuthProviderStatus?>(null) }
    var activeOAuthFlow by remember { mutableStateOf<Pair<OAuthProviderStatus, OAuthStartSession>?>(null) }
    var activeOAuthPoll by remember { mutableStateOf<OAuthPollResult?>(null) }
    var pkceSubmitProvider by remember { mutableStateOf<Pair<String, String>?>(null) }
    var inspectingAccountsFor by remember { mutableStateOf<OAuthProviderStatus?>(null) }
    var pooledAccounts by remember { mutableStateOf<List<OAuthPooledAccount>>(emptyList()) }
    var addingPoolEntry by remember { mutableStateOf(false) }
    var pendingRemovePool by remember { mutableStateOf<Pair<String, CredentialPoolEntry>?>(null) }

    fun triggerRefresh() {
        refreshTick++
    }

    LaunchedEffect(profile, refreshTick) {
        loading = true
        errorNotice = null
        val loadErrors = mutableListOf<String>()
        var authFailure: String? = null

        suspend fun <T> fetchSection(
            sectionName: String,
            block: suspend () -> T,
        ): T? {
            if (authFailure != null) return null
            return try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) {
                    authFailure = error.message?.takeIf { it.isNotBlank() } ?: "请重新登录"
                } else {
                    loadErrors += "$sectionName：${error.message?.takeIf { it.isNotBlank() } ?: "加载失败"}"
                }
                null
            } catch (error: Exception) {
                loadErrors += "$sectionName：${error.message?.takeIf { it.isNotBlank() } ?: "加载失败"}"
                null
            }
        }

        try {
            fetchSection("自定义端点") { client.listCustomEndpoints(profile) }?.let { endpointsSnapshot = it }
            fetchSection("密钥状态") { client.listProviderEnvStatus(profile) }?.let { envStatus = it }
            fetchSection("OAuth 账号") { client.listOAuthProviders(profile) }?.let { oauthProviders = it }
            fetchSection("密钥池") { client.listCredentialPool(profile) }?.let { poolGroups = it }
            errorNotice = authFailure ?: loadErrors.takeIf { it.isNotEmpty() }?.joinToString("；")
        } finally {
            loading = false
        }
    }

    LaunchedEffect(activeOAuthFlow) {
        val (provider, session) = activeOAuthFlow ?: return@LaunchedEffect
        activeOAuthPoll = null
        if (session.flow == "pkce") return@LaunchedEffect
        var intervalSeconds = session.pollIntervalSeconds.coerceIn(2, 30)
        while (true) {
            val result =
                try {
                    client.pollOAuthSession(
                        providerId = provider.id,
                        sessionId = session.sessionId,
                        waitSeconds = 5.0,
                        profile = profile,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    activeOAuthPoll =
                        OAuthPollResult(
                            sessionId = session.sessionId,
                            status = "error",
                            errorMessage = error.message ?: "轮询 OAuth 状态失败",
                        )
                    break
                }
            activeOAuthPoll = result
            when (val action = nextOAuthPollAction(result, intervalSeconds)) {
                OAuthPollAction.Approved -> {
                    statusNotice = "${provider.name} OAuth 授权已完成"
                    activeOAuthFlow = null
                    triggerRefresh()
                    break
                }

                is OAuthPollAction.Continue -> {
                    intervalSeconds = action.delaySeconds
                    delay(intervalSeconds * 1000L)
                }

                is OAuthPollAction.TerminalFailure -> {
                    activeOAuthPoll = result.copy(errorMessage = action.message)
                    break
                }
            }
        }
    }

    ProfileSettingsLayout(
        title = "AI 服务商与凭据",
        onBack = onBack,
        refreshing = loading,
        onRefresh = ::triggerRefresh,
        action = {
            HermesIconButton(
                icon = AppIconName.Refresh,
                contentDescription = "刷新服务商状态",
                onClick = ::triggerRefresh,
                enabled = !loading,
            )
        },
    ) {
        HermesSegmentedControl(
            options = ProviderTab.entries.map { it.label },
            selectedIndex = ProviderTab.entries.indexOf(activeTab),
            onSelect = { activeTab = ProviderTab.entries[it] },
            modifier = Modifier.fillMaxWidth(),
        )

        errorNotice?.let {
            SettingsNoticeCard(text = it, tone = HermesBadgeTone.Danger)
        }
        statusNotice?.let {
            SettingsNoticeCard(text = it, tone = HermesBadgeTone.Success)
        }

        if (loading && endpointsSnapshot == null && oauthProviders.isEmpty()) {
            SettingsProgress()
        }

        when (activeTab) {
            ProviderTab.CATALOG -> {
                CatalogTabContent(
                    query = catalogQuery,
                    onQueryChange = { catalogQuery = it },
                    selectedTier = selectedTier,
                    onSelectTier = { selectedTier = it },
                    envStatus = envStatus,
                    oauthProviders = oauthProviders,
                    onSelectEntry = { configuringCatalogEntry = it },
                )
            }

            ProviderTab.CUSTOM -> {
                CustomEndpointsTabContent(
                    snapshot = endpointsSnapshot,
                    onCreate = { creatingEndpoint = true },
                    onEdit = { editingEndpoint = it },
                    onActivate = { entry ->
                        scope.launch {
                            errorNotice = null
                            statusNotice = null
                            try {
                                val res = client.activateCustomEndpoint(entry.id, profile)
                                statusNotice = "已激活 ${res.provider}（模型 ${res.model}）"
                                triggerRefresh()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "激活自定义端点失败"
                            }
                        }
                    },
                    onDelete = { pendingDeleteEndpoint = it },
                )
            }

            ProviderTab.OAUTH -> {
                OAuthTabContent(
                    providers = oauthProviders,
                    onStart = { provider ->
                        scope.launch {
                            errorNotice = null
                            statusNotice = null
                            try {
                                val started = client.startOAuthLogin(provider.id, profile = profile)
                                activeOAuthFlow = provider to started
                                if (started.verificationUrl.isNotBlank()) {
                                    onOpenVerificationUrl(started.verificationUrl)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "启动 OAuth 登录失败"
                            }
                        }
                    },
                    onManageAccounts = { provider ->
                        scope.launch {
                            inspectingAccountsFor = provider
                            try {
                                pooledAccounts = client.listOAuthAccounts(provider.id, profile)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                pooledAccounts = emptyList()
                                errorNotice = error.message ?: "读取多账号池失败"
                            }
                        }
                    },
                    onDisconnect = { pendingDisconnectOAuth = it },
                )
            }

            ProviderTab.POOL -> {
                CredentialPoolTabContent(
                    groups = poolGroups,
                    onAdd = { addingPoolEntry = true },
                    onRemove = { provider, entry -> pendingRemovePool = provider to entry },
                )
            }
        }
    }

    configuringCatalogEntry?.let { entry ->
        CatalogSetupDialog(
            entry = entry,
            client = client,
            profile = profile,
            onDismiss = { configuringCatalogEntry = null },
            onSaved = { message ->
                configuringCatalogEntry = null
                statusNotice = message
                triggerRefresh()
            },
            onStartOAuth = { oauthId ->
                configuringCatalogEntry = null
                val matched = oauthProviders.firstOrNull { it.id == oauthId }
                if (matched != null) {
                    activeTab = ProviderTab.OAUTH
                    scope.launch {
                        try {
                            val started = client.startOAuthLogin(matched.id, profile = profile)
                            activeOAuthFlow = matched to started
                            if (started.verificationUrl.isNotBlank()) onOpenVerificationUrl(started.verificationUrl)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            errorNotice = error.message ?: "启动 OAuth 失败"
                        }
                    }
                } else {
                    activeTab = ProviderTab.OAUTH
                }
            },
        )
    }

    if (creatingEndpoint || editingEndpoint != null) {
        CustomEndpointEditorDialog(
            initial = editingEndpoint,
            client = client,
            profile = profile,
            onDismiss = {
                creatingEndpoint = false
                editingEndpoint = null
            },
            onSaved = { message ->
                creatingEndpoint = false
                editingEndpoint = null
                statusNotice = message
                triggerRefresh()
            },
        )
    }

    pendingDeleteEndpoint?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteEndpoint = null },
            title = { Text("删除自定义端点") },
            text = { Text("将删除「${target.name}」及其未被引用的端点密钥，已存在的对话历史不会删除。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteEndpoint = null
                        scope.launch {
                            try {
                                endpointsSnapshot = client.deleteCustomEndpoint(target.id, profile)
                                statusNotice = "已删除 ${target.name}"
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "删除失败"
                            }
                        }
                    },
                ) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteEndpoint = null }) { Text("取消") } },
        )
    }

    pendingDisconnectOAuth?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDisconnectOAuth = null },
            title = { Text("断开 ${target.name}") },
            text = { Text("确定清除 ${target.name} 在当前 Profile 下保存的 OAuth 授权凭据吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDisconnectOAuth = null
                        scope.launch {
                            try {
                                client.disconnectOAuthProvider(target.id, profile = profile)
                                statusNotice = "已断开 ${target.name}"
                                triggerRefresh()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "断开授权失败"
                            }
                        }
                    },
                ) { Text("断开") }
            },
            dismissButton = { TextButton(onClick = { pendingDisconnectOAuth = null }) { Text("取消") } },
        )
    }

    activeOAuthFlow?.let { (provider, session) ->
        OAuthSessionDialog(
            provider = provider,
            session = session,
            pollResult = activeOAuthPoll,
            onOpenUrl = { if (session.verificationUrl.isNotBlank()) onOpenVerificationUrl(session.verificationUrl) },
            onOpenSubmitCode = { pkceSubmitProvider = provider.id to session.sessionId },
            onCancel = {
                scope.launch {
                    runCatching { client.cancelOAuthSession(session.sessionId, profile = profile) }
                    activeOAuthFlow = null
                    activeOAuthPoll = null
                }
            },
        )
    }

    pkceSubmitProvider?.let { (providerId, sessionId) ->
        var codeInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pkceSubmitProvider = null },
            title = { Text("提交 OAuth 授权码") },
            text = {
                OutlinedTextField(
                    value = codeInput,
                    onValueChange = { codeInput = it },
                    label = { Text("授权码或完整回调 URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = codeInput.isNotBlank(),
                    onClick = {
                        val submitted = codeInput.trim()
                        pkceSubmitProvider = null
                        scope.launch {
                            try {
                                val res = client.submitOAuthCode(providerId, sessionId, submitted, profile = profile)
                                if (res.ok) {
                                    statusNotice = "授权码已提交并生效"
                                    activeOAuthFlow = null
                                    triggerRefresh()
                                } else {
                                    errorNotice = res.message.ifBlank { "授权码提交未通过（${res.status}）" }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "提交授权码失败"
                            }
                        }
                    },
                ) { Text("提交") }
            },
            dismissButton = { TextButton(onClick = { pkceSubmitProvider = null }) { Text("取消") } },
        )
    }

    inspectingAccountsFor?.let { provider ->
        AlertDialog(
            onDismissRequest = { inspectingAccountsFor = null },
            title = { Text("${provider.name} 账号列表") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (pooledAccounts.isEmpty()) {
                        Text("当前没有可列出的池化账号。")
                    } else {
                        pooledAccounts.forEach { acc ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(acc.label, fontWeight = FontWeight.Medium)
                                    Text(
                                        listOfNotNull(acc.email, acc.status.ifBlank { null }).joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            try {
                                                client.removeOAuthAccount(provider.id, acc.id, profile = profile)
                                                pooledAccounts = pooledAccounts.filterNot { it.id == acc.id }
                                                statusNotice = "已移除账号 ${acc.label}"
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (error: Exception) {
                                                errorNotice = error.message ?: "移除账号失败"
                                            }
                                        }
                                    },
                                ) { Text("移除") }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { inspectingAccountsFor = null }) { Text("关闭") } },
        )
    }

    if (addingPoolEntry) {
        AddCredentialPoolDialog(
            onDismiss = { addingPoolEntry = false },
            onSave = { providerId, apiKey, label ->
                addingPoolEntry = false
                scope.launch {
                    try {
                        val res = client.addCredentialPoolEntry(providerId, apiKey, label, profile = profile)
                        statusNotice = "已向 ${res.provider} 密钥池添加凭据（当前共 ${res.count} 条）"
                        triggerRefresh()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        errorNotice = error.message ?: "添加密钥池凭据失败"
                    }
                }
            },
        )
    }

    pendingRemovePool?.let { (providerId, entry) ->
        AlertDialog(
            onDismissRequest = { pendingRemovePool = null },
            title = { Text("移除密钥池条目 #${entry.index}") },
            text = { Text("将从 $providerId 移除「${entry.label}」(${entry.tokenPreview})，同时抑制自动重新导入。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingRemovePool = null
                        scope.launch {
                            try {
                                val res = client.removeCredentialPoolEntry(providerId, entry.index, profile = profile)
                                val hintText = res.hints.joinToString(" ").ifBlank { "" }
                                statusNotice = "已移除条目（剩余 ${res.count} 条）${if (hintText.isNotEmpty()) "：$hintText" else ""}"
                                triggerRefresh()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                errorNotice = error.message ?: "移除密钥池条目失败"
                            }
                        }
                    },
                ) { Text("移除") }
            },
            dismissButton = { TextButton(onClick = { pendingRemovePool = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun CatalogTabContent(
    query: String,
    onQueryChange: (String) -> Unit,
    selectedTier: ProviderTier?,
    onSelectTier: (ProviderTier?) -> Unit,
    envStatus: Map<String, ProviderEnvVarStatus>,
    oauthProviders: List<OAuthProviderStatus>,
    onSelectEntry: (ProviderCatalogEntry) -> Unit,
) {
    val entries = remember(query, selectedTier) { ProviderCatalog.search(query, selectedTier) }
    val oauthLoggedInIds = remember(oauthProviders) { oauthProviders.filter { it.loggedIn }.mapTo(mutableSetOf()) { it.id } }

    CatalogSearchBar(
        query = query,
        onQueryChange = onQueryChange,
        placeholder = "搜索服务商、别名或区域（如 Vertex / 智谱 / Ollama）",
    )

    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HermesFilterChip(
            label = "全部",
            selected = selectedTier == null,
            count = ProviderCatalog.entries.size,
            onClick = { onSelectTier(null) },
        )
        ProviderTier.entries.forEach { tier ->
            HermesFilterChip(
                label = "${tier.code} ${tier.badgeLabel}",
                selected = selectedTier == tier,
                count = ProviderCatalog.byTier(tier).size,
                onClick = { onSelectTier(if (selectedTier == tier) null else tier) },
            )
        }
    }

    SettingsNoticeCard(
        text = "分级严格对齐 Hermes v1.0.8：T1 官方内置 · T2 官方插件 · T3 models.dev 目录 · T4 自定义兼容模板。",
        tone = HermesBadgeTone.Neutral,
    )

    if (entries.isEmpty()) {
        SettingsNoticeCard(text = "没有匹配的服务商", tone = HermesBadgeTone.Neutral)
    } else {
        SettingsSegmentedGroup {
            entries.forEachIndexed { index, entry ->
                val configured =
                    entry.allApiKeyEnvVars.any { envStatus[it]?.isSet == true } ||
                        entry.id in oauthLoggedInIds ||
                        entry.regions.any { it.id in oauthLoggedInIds || envStatus[it.apiKeyEnvVar]?.isSet == true }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index, entries.size)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    HermesListRow(
                        title = entry.displayName,
                        subtitle =
                            buildString {
                                append(entry.id)
                                append(" · ")
                                append(entry.authMethods.joinToString("/") { it.label })
                                if (entry.quotaSupport != ProviderQuotaSupport.NONE) {
                                    append(" · ")
                                    append(entry.quotaSupport.label)
                                }
                            },
                        icon = if (entry.isLocalDefault) AppIconName.Server else AppIconName.Cloud,
                        trailingContent = {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (configured) {
                                    HermesTonalBadge("已配置", tone = HermesBadgeTone.Success)
                                }
                                HermesTonalBadge(entry.tier.badgeLabel, tone = tierBadgeTone(entry.tier))
                            }
                        },
                        onClick = { onSelectEntry(entry) },
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomEndpointsTabContent(
    snapshot: CustomEndpointsSnapshot?,
    onCreate: () -> Unit,
    onEdit: (CustomEndpointEntry) -> Unit,
    onActivate: (CustomEndpointEntry) -> Unit,
    onDelete: (CustomEndpointEntry) -> Unit,
) {
    HermesButton(
        text = "新增 OpenAI / Anthropic 兼容端点",
        leadingIcon = AppIconName.Add,
        onClick = onCreate,
        modifier = Modifier.fillMaxWidth(),
    )

    val endpoints = snapshot?.endpoints.orEmpty()
    if (endpoints.isEmpty()) {
        SettingsNoticeCard(
            text = "尚未配置自定义端点。可在此添加百度千帆、本地 Ollama、vLLM 或企业自建代理。",
            tone = HermesBadgeTone.Neutral,
        )
        return
    }

    SettingsSectionHeader("已配置端点（${endpoints.size}）")
    SettingsSegmentedGroup {
        endpoints.forEachIndexed { index, entry ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index, endpoints.size)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = entry.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (entry.isCurrent) HermesTonalBadge("当前默认", tone = HermesBadgeTone.Primary)
                        HermesTonalBadge(entry.apiMode.ifBlank { "自动协议" }, tone = HermesBadgeTone.Neutral)
                    }
                }
                Text(
                    text = "${entry.baseUrl} · 模型：${entry.model.ifBlank { "未指定" }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val keyText =
                    when {
                        !entry.apiKeyPreview.isNullOrBlank() -> "密钥：${entry.apiKeyPreview}"
                        entry.hasApiKey -> "密钥：已保存"
                        else -> "密钥：无"
                    }
                val ctxText = entry.contextLength?.let { " · 上下文 ${ModelDisplayFormatters.formatContextWindow(it.toLong())}" }.orEmpty()
                Text(
                    text = "$keyText$ctxText · 来源：${entry.source}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!entry.isCurrent) {
                        HermesButton(
                            text = "设为默认",
                            style = HermesButtonStyle.Tonal,
                            onClick = { onActivate(entry) },
                        )
                    }
                    HermesButton(
                        text = "编辑",
                        style = HermesButtonStyle.Text,
                        onClick = { onEdit(entry) },
                    )
                    HermesButton(
                        text = "删除",
                        style = HermesButtonStyle.Text,
                        destructive = true,
                        onClick = { onDelete(entry) },
                    )
                }
            }
        }
    }
}

@Composable
private fun OAuthTabContent(
    providers: List<OAuthProviderStatus>,
    onStart: (OAuthProviderStatus) -> Unit,
    onManageAccounts: (OAuthProviderStatus) -> Unit,
    onDisconnect: (OAuthProviderStatus) -> Unit,
) {
    if (providers.isEmpty()) {
        SettingsNoticeCard(text = "当前服务端未返回 OAuth 服务商列表。", tone = HermesBadgeTone.Neutral)
        return
    }

    SettingsSectionHeader("OAuth 与外部账号授权")
    SettingsSegmentedGroup {
        providers.forEachIndexed { index, provider ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index, providers.size)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = provider.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    HermesTonalBadge(
                        text = if (provider.loggedIn) "已登录" else "未登录",
                        tone = if (provider.loggedIn) HermesBadgeTone.Success else HermesBadgeTone.Neutral,
                    )
                }
                val details =
                    buildList {
                        add("方式：${provider.flow}")
                        if (provider.sourceLabel.isNotBlank()) add(provider.sourceLabel)
                        if (provider.inherited) add("继承自默认 Profile")
                        if (!provider.tokenPreview.isNullOrBlank()) add("令牌：${provider.tokenPreview}")
                    }.joinToString(" · ")
                Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                provider.disconnectHint?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (provider.flow in setOf("device_code", "pkce")) {
                        HermesButton(
                            text = if (provider.loggedIn) "重新授权" else "开始登录",
                            style = HermesButtonStyle.Tonal,
                            onClick = { onStart(provider) },
                        )
                    }
                    HermesButton(
                        text = "多账号池",
                        style = HermesButtonStyle.Text,
                        onClick = { onManageAccounts(provider) },
                    )
                    if (provider.loggedIn && provider.disconnectable) {
                        HermesButton(
                            text = "断开授权",
                            style = HermesButtonStyle.Text,
                            destructive = true,
                            onClick = { onDisconnect(provider) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CredentialPoolTabContent(
    groups: List<CredentialPoolGroup>,
    onAdd: () -> Unit,
    onRemove: (String, CredentialPoolEntry) -> Unit,
) {
    HermesButton(
        text = "向密钥池添加 API 密钥",
        leadingIcon = AppIconName.Add,
        onClick = onAdd,
        modifier = Modifier.fillMaxWidth(),
    )

    if (groups.isEmpty()) {
        SettingsNoticeCard(
            text = "密钥池为空。可为同一服务商配置多把 API 密钥实现自动轮换与限流切换。",
            tone = HermesBadgeTone.Neutral,
        )
        return
    }

    groups.forEach { group ->
        SettingsSectionHeader("${group.provider}（${group.entries.size}）")
        SettingsSegmentedGroup {
            group.entries.forEachIndexed { idx, entry ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(idx, group.entries.size)
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    HermesListRow(
                        title = "#${entry.index} ${entry.label}",
                        subtitle =
                            listOfNotNull(
                                entry.tokenPreview.ifBlank { null },
                                entry.authType,
                                entry.source.ifBlank { null },
                                "请求 ${entry.requestCount} 次",
                                entry.lastStatus.ifBlank { null },
                            ).joinToString(" · "),
                        trailingContent = {
                            HermesIconButton(
                                icon = AppIconName.Trash,
                                contentDescription = "移除 ${entry.label}",
                                compact = true,
                                onClick = { onRemove(group.provider, entry) },
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CatalogSetupDialog(
    entry: ProviderCatalogEntry,
    client: ProviderManagementClient,
    profile: String?,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
    onStartOAuth: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var selectedRegion by remember(entry) { mutableStateOf(entry.regions.firstOrNull()) }
    var apiKey by remember(entry) { mutableStateOf("") }
    var baseUrl by remember(entry, selectedRegion) {
        mutableStateOf(selectedRegion?.baseUrl ?: entry.defaultBaseUrl)
    }
    var modelId by remember(entry) { mutableStateOf("") }
    var apiMode by remember(entry, selectedRegion) {
        mutableStateOf(selectedRegion?.apiMode ?: entry.defaultApiMode)
    }
    var vertexProject by remember(entry) { mutableStateOf("") }
    var vertexRegion by remember(entry) { mutableStateOf("global") }
    var vertexCredentialsPath by remember(entry) { mutableStateOf("") }
    var azureAuthMode by remember(entry) { mutableStateOf("api_key") }
    var azureApiVersion by remember(entry) { mutableStateOf("") }
    var bedrockRegion by remember(entry) { mutableStateOf("us-east-1") }
    var bedrockGeoPrefix by remember(entry) { mutableStateOf("us.") }
    var bedrockApiKeyMode by remember(entry) { mutableStateOf(false) }
    var feedback by remember(entry) { mutableStateOf<String?>(null) }
    var busy by remember(entry) { mutableStateOf(false) }

    val effectiveEnvVar = selectedRegion?.apiKeyEnvVar?.ifBlank { null } ?: entry.primaryApiKeyEnvVar

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(entry.displayName)
                HermesTonalBadge("${entry.tier.code} · ${entry.tier.badgeLabel}", tone = tierBadgeTone(entry.tier))
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (entry.notes.isNotBlank()) {
                    Text(entry.notes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                entry.officialPluginPackage?.let {
                    Text("官方插件包：$it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                if (entry.quotaEndpointNote.isNotBlank()) {
                    Text("额度支持：${entry.quotaEndpointNote}", style = MaterialTheme.typography.labelSmall)
                }

                if (entry.regions.isNotEmpty()) {
                    Text("区域 / 方案", style = MaterialTheme.typography.labelMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        entry.regions.forEach { region ->
                            HermesFilterChip(
                                label = region.label,
                                selected = selectedRegion?.id == region.id,
                                onClick = {
                                    selectedRegion = region
                                    baseUrl = region.baseUrl
                                    apiMode = region.apiMode
                                },
                            )
                        }
                    }
                }

                if (entry.id == "vertex") {
                    OutlinedTextField(
                        value = vertexProject,
                        onValueChange = { vertexProject = it },
                        label = { Text("GCP Project ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = vertexRegion,
                        onValueChange = { vertexRegion = it },
                        label = { Text("Vertex Region（默认 global）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = vertexCredentialsPath,
                        onValueChange = { vertexCredentialsPath = it },
                        label = { Text("Service Account JSON 路径（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (vertexProject.isNotBlank()) {
                        val previewUrl =
                            runCatching { ProviderCatalog.buildVertexOpenAiEndpoint(vertexProject, vertexRegion) }.getOrNull()
                        if (previewUrl != null) {
                            Text("端点预览：$previewUrl", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                } else if (entry.id == "azure-foundry") {
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = {
                            baseUrl = it
                            apiMode = ProviderCatalog.resolveAzureApiMode(it, modelId)
                        },
                        label = { Text("Azure Resource Base URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    HermesSegmentedControl(
                        options = ProviderCatalog.AZURE_AUTH_MODES,
                        selectedIndex = ProviderCatalog.AZURE_AUTH_MODES.indexOf(azureAuthMode).coerceAtLeast(0),
                        onSelect = { azureAuthMode = ProviderCatalog.AZURE_AUTH_MODES[it] },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (azureAuthMode == "api_key") {
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = { Text("AZURE_FOUNDRY_API_KEY") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    HermesSegmentedControl(
                        options = ProviderCatalog.CUSTOM_API_MODES,
                        selectedIndex = ProviderCatalog.CUSTOM_API_MODES.indexOf(apiMode).coerceAtLeast(0),
                        onSelect = { apiMode = ProviderCatalog.CUSTOM_API_MODES[it] },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = azureApiVersion,
                        onValueChange = { azureApiVersion = it },
                        label = { Text("api-version（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (entry.id == "bedrock") {
                    OutlinedTextField(
                        value = bedrockRegion,
                        onValueChange = { bedrockRegion = it },
                        label = { Text("AWS Region（默认 us-east-1）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ProviderCatalog.BEDROCK_GEO_PREFIXES.forEach { prefix ->
                            HermesFilterChip(
                                label = prefix,
                                selected = bedrockGeoPrefix == prefix,
                                onClick = { bedrockGeoPrefix = prefix },
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = bedrockApiKeyMode, onCheckedChange = { bedrockApiKeyMode = it })
                        Text("使用 Bedrock API Key (Mantle 模式)")
                    }
                    if (bedrockApiKeyMode) {
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = { Text("AWS_BEARER_TOKEN_BEDROCK") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = modelId,
                            onValueChange = { modelId = it },
                            label = { Text("Mantle 默认模型 ID（可选）") },
                            placeholder = { Text("openai.gpt-oss-120b-1:0") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    val previewUrl =
                        runCatching { ProviderCatalog.buildBedrockEndpoint(bedrockRegion, bedrockApiKeyMode) }.getOrNull()
                    if (previewUrl != null) {
                        Text("端点预览：$previewUrl", style = MaterialTheme.typography.labelSmall)
                    }
                } else {
                    if (entry.storedAsCustomTemplate || entry.tier == ProviderTier.T3_MODELS_DEV_CATALOG || entry.regions.isNotEmpty()) {
                        OutlinedTextField(
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            label = { Text("接口地址 (Base URL)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (entry.storedAsCustomTemplate) {
                        OutlinedTextField(
                            value = modelId,
                            onValueChange = { modelId = it },
                            label = { Text("默认模型 ID") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (entry.supportsApiModeSelection) {
                        HermesSegmentedControl(
                            options = ProviderCatalog.CUSTOM_API_MODES,
                            selectedIndex = ProviderCatalog.CUSTOM_API_MODES.indexOf(apiMode).coerceAtLeast(0),
                            onSelect = { apiMode = ProviderCatalog.CUSTOM_API_MODES[it] },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (ProviderAuthMethod.API_KEY in entry.authMethods || ProviderAuthMethod.KEYLESS_OR_OPTIONAL in entry.authMethods) {
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = {
                                apiKey = it
                                if (entry.id == "kimi-coding") {
                                    val resolved =
                                        ProviderCatalog.resolveKimiConfiguration(
                                            apiKey = it,
                                            chinaRegion = selectedRegion?.regionCode == "cn",
                                        )
                                    baseUrl = resolved.baseUrl
                                    apiMode = resolved.apiMode
                                }
                            },
                            label = { Text(effectiveEnvVar.ifBlank { "API 密钥（可选）" }) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                if (ProviderAuthMethod.OAUTH_DEVICE_CODE in entry.authMethods ||
                    ProviderAuthMethod.OAUTH_PKCE in entry.authMethods ||
                    ProviderAuthMethod.OAUTH_EXTERNAL in entry.authMethods
                ) {
                    HermesButton(
                        text = "前往 OAuth 账号登录",
                        style = HermesButtonStyle.Tonal,
                        onClick = { onStartOAuth(selectedRegion?.id ?: entry.id) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                feedback?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary) }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (effectiveEnvVar.isNotBlank() && apiKey.isNotBlank() && !entry.storedAsCustomTemplate) {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                feedback = null
                                try {
                                    val check = client.validateProviderCredential(effectiveEnvVar, apiKey, profile = profile)
                                    feedback =
                                        when {
                                            check.ok && check.reachable -> "密钥校验通过"
                                            check.ok && !check.reachable -> "该服务商无在线探针，可直接保存"
                                            else -> check.message.ifBlank { "密钥校验失败" }
                                        }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    feedback = error.message ?: "校验失败"
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    ) { Text("校验") }
                }
                TextButton(
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            feedback = null
                            try {
                                when {
                                    entry.id == "vertex" -> {
                                        if (vertexProject.isBlank()) throw ApiException("请填写 GCP Project ID", 400)
                                        val cleanProject = vertexProject.trim()
                                        val cleanRegion = vertexRegion.trim().ifEmpty { "global" }
                                        client.saveProviderEnvVar("VERTEX_PROJECT_ID", cleanProject, true, profile)
                                        client.saveProviderEnvVar("VERTEX_REGION", cleanRegion, true, profile)
                                        if (vertexCredentialsPath.isNotBlank()) {
                                            client.saveProviderEnvVar("VERTEX_CREDENTIALS_PATH", vertexCredentialsPath.trim(), true, profile)
                                        }
                                        client.saveProviderConfigPatch(
                                            JSONObject().put(
                                                "vertex",
                                                JSONObject()
                                                    .put("project_id", cleanProject)
                                                    .put("region", cleanRegion),
                                            ),
                                            profile,
                                        )
                                        onSaved("已保存 Vertex AI 配置（$cleanProject / $cleanRegion）")
                                    }

                                    entry.id == "bedrock" -> {
                                        val cleanRegion = bedrockRegion.trim().ifEmpty { "us-east-1" }
                                        client.saveProviderEnvVar("AWS_REGION", cleanRegion, true, profile)
                                        client.saveProviderConfigPatch(
                                            JSONObject().put(
                                                "bedrock",
                                                JSONObject()
                                                    .put("region", cleanRegion)
                                                    .put("geo_prefix", bedrockGeoPrefix),
                                            ),
                                            profile,
                                        )
                                        if (bedrockApiKeyMode) {
                                            if (apiKey.isBlank()) throw ApiException("Mantle API Key 模式需要填写 AWS_BEARER_TOKEN_BEDROCK", 400)
                                            client.saveProviderEnvVar("AWS_BEARER_TOKEN_BEDROCK", apiKey.trim(), true, profile)
                                            client.upsertCustomEndpoint(
                                                CustomEndpointDraft(
                                                    id = "bedrock-mantle",
                                                    name = "AWS Bedrock Mantle ($cleanRegion)",
                                                    baseUrl = ProviderCatalog.buildBedrockEndpoint(cleanRegion, apiKeyMode = true),
                                                    model = modelId.trim().ifEmpty { "openai.gpt-oss-120b-1:0" },
                                                    apiKey = apiKey.trim(),
                                                    apiMode = app.hermes.android.gateway.Provider.API_MODE_CODEX_RESPONSES,
                                                ),
                                                profile = profile,
                                            )
                                        }
                                        onSaved("已保存 AWS Bedrock 配置（$cleanRegion / $bedrockGeoPrefix）")
                                    }

                                    entry.id == "azure-foundry" -> {
                                        val cleanBase = baseUrl.trim()
                                        if (cleanBase.isEmpty()) throw ApiException("请填写 Azure Resource Base URL", 400)
                                        client.saveProviderEnvVar("AZURE_FOUNDRY_BASE_URL", cleanBase, true, profile)
                                        if (azureAuthMode == "api_key" && apiKey.isNotBlank()) {
                                            client.saveProviderEnvVar("AZURE_FOUNDRY_API_KEY", apiKey.trim(), true, profile)
                                        }
                                        val azureBlock =
                                            JSONObject()
                                                .put("base_url", cleanBase)
                                                .put("auth_mode", azureAuthMode)
                                                .put("api_mode", apiMode)
                                                .apply {
                                                    if (azureApiVersion.isNotBlank()) put("api_version", azureApiVersion.trim())
                                                    if (azureAuthMode == "api_key") put("key_env", "AZURE_FOUNDRY_API_KEY")
                                                }
                                        client.saveProviderConfigPatch(
                                            JSONObject().put("providers", JSONObject().put("azure-foundry", azureBlock)),
                                            profile,
                                        )
                                        onSaved("已保存 Azure Foundry 配置（$azureAuthMode / $apiMode）")
                                    }

                                    entry.storedAsCustomTemplate -> {
                                        client.upsertCustomEndpoint(
                                            CustomEndpointDraft(
                                                id = entry.id.takeUnless { it == "custom" }.orEmpty(),
                                                name = entry.displayName,
                                                baseUrl = baseUrl,
                                                model = modelId,
                                                apiKey = apiKey.ifBlank { null },
                                                apiMode = apiMode,
                                            ),
                                            profile = profile,
                                        )
                                        onSaved("已保存自定义兼容端点：${entry.displayName}")
                                    }

                                    effectiveEnvVar.isNotBlank() && apiKey.isNotBlank() -> {
                                        val cleanKey = apiKey.trim()
                                        client.saveProviderEnvVar(effectiveEnvVar, cleanKey, true, profile)
                                        val cleanBase = baseUrl.trim()
                                        if (entry.baseUrlEnvVar.isNotBlank() && cleanBase.isNotEmpty() && cleanBase != entry.defaultBaseUrl) {
                                            client.saveProviderEnvVar(entry.baseUrlEnvVar, cleanBase, true, profile)
                                        }
                                        val needsProviderPatch =
                                            entry.tier == ProviderTier.T3_MODELS_DEV_CATALOG ||
                                                entry.regions.isNotEmpty() ||
                                                entry.supportsApiModeSelection ||
                                                cleanBase != entry.defaultBaseUrl ||
                                                apiMode != entry.defaultApiMode
                                        if (needsProviderPatch && cleanBase.isNotEmpty()) {
                                            val providerKey = selectedRegion?.id ?: entry.id
                                            val providerBlock =
                                                JSONObject()
                                                    .put("base_url", cleanBase)
                                                    .put("api_mode", apiMode)
                                                    .put("key_env", effectiveEnvVar)
                                            client.saveProviderConfigPatch(
                                                JSONObject().put("providers", JSONObject().put(providerKey, providerBlock)),
                                                profile,
                                            )
                                        }
                                        onSaved("已保存 ${entry.displayName} 凭据与路由（$effectiveEnvVar / $apiMode）")
                                    }

                                    else -> feedback = "请先填写所需凭据或改用 OAuth 登录"
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                feedback = error.message ?: "保存失败"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("保存") }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun CustomEndpointEditorDialog(
    initial: CustomEndpointEntry?,
    client: ProviderManagementClient,
    profile: String?,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var baseUrl by remember(initial) { mutableStateOf(initial?.baseUrl.orEmpty()) }
    var model by remember(initial) { mutableStateOf(initial?.model.orEmpty()) }
    var apiKey by remember(initial) { mutableStateOf("") }
    var clearSavedKey by remember(initial) { mutableStateOf(false) }
    var apiMode by remember(initial) { mutableStateOf(initial?.apiMode.orEmpty()) }
    var contextLengthText by remember(initial) { mutableStateOf(initial?.contextLength?.toString().orEmpty()) }
    var makeDefault by remember(initial) { mutableStateOf(initial?.isCurrent ?: false) }
    var discoveredModels by remember(initial) { mutableStateOf(initial?.models.orEmpty()) }
    var probeMessage by remember(initial) { mutableStateOf<String?>(null) }
    var busy by remember(initial) { mutableStateOf(false) }

    val apiModeOptions = listOf("" to "自动检测") + ProviderCatalog.CUSTOM_API_MODES.map { it to it }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (initial == null) "新建自定义端点" else "编辑自定义端点") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("显示名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("接口地址 (Base URL)") },
                    placeholder = { Text("https://api.example.com/v1") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("默认模型 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = {
                        apiKey = it
                        if (it.isNotBlank()) clearSavedKey = false
                    },
                    label = {
                        Text(
                            if (initial?.hasApiKey == true && !clearSavedKey) {
                                "API 密钥（留空保留现有 ${initial.apiKeyPreview.orEmpty()}）"
                            } else {
                                "API 密钥（可选）"
                            },
                        )
                    },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (initial?.hasApiKey == true) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = clearSavedKey, onCheckedChange = { clearSavedKey = it })
                        Text("清除已保存密钥")
                    }
                }
                Text("协议模式 (api_mode)", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    apiModeOptions.forEach { (value, label) ->
                        HermesFilterChip(
                            label = label,
                            selected = apiMode == value,
                            onClick = { apiMode = value },
                        )
                    }
                }
                OutlinedTextField(
                    value = contextLengthText,
                    onValueChange = { contextLengthText = it.filter(Char::isDigit) },
                    label = { Text("上下文上限覆盖（留空自动）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = makeDefault, onCheckedChange = { makeDefault = it })
                    Text("保存后设为默认模型端点")
                }
                probeMessage?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    enabled = !busy && baseUrl.isNotBlank(),
                    onClick = {
                        scope.launch {
                            busy = true
                            probeMessage = null
                            try {
                                val res =
                                    client.validateCustomEndpoint(
                                        baseUrl = baseUrl,
                                        model = model,
                                        apiKey = apiKey.ifBlank { null },
                                        apiMode = apiMode.ifBlank { null },
                                        name = name.ifBlank { "validate" },
                                    )
                                if (res.resolvedBaseUrl.isNotBlank()) baseUrl = res.resolvedBaseUrl
                                if (res.models.isNotEmpty()) {
                                    discoveredModels = res.models
                                    if (model.isBlank()) model = res.models.first()
                                }
                                probeMessage =
                                    if (res.ok) {
                                        "连通性验证成功，发现 ${res.models.size} 个模型（协议 ${res.transportChecked}）"
                                    } else {
                                        res.message.ifBlank { "连通性验证未通过" }
                                    }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                probeMessage = error.message ?: "连通性检测失败"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("测试连通") }
                TextButton(
                    enabled = !busy && name.isNotBlank() && baseUrl.isNotBlank() && model.isNotBlank(),
                    onClick = {
                        scope.launch {
                            busy = true
                            probeMessage = null
                            try {
                                val parsedCtx = contextLengthText.toIntOrNull()?.takeIf { it > 0 }
                                val keyToSend =
                                    when {
                                        apiKey.isNotBlank() -> apiKey.trim()
                                        clearSavedKey -> ""
                                        else -> null
                                    }
                                client.upsertCustomEndpoint(
                                    CustomEndpointDraft(
                                        id = initial?.id.orEmpty(),
                                        name = name,
                                        baseUrl = baseUrl,
                                        model = model,
                                        apiKey = keyToSend,
                                        apiMode = apiMode,
                                        contextLength = parsedCtx,
                                        includeContextLength = true,
                                        makeDefault = makeDefault,
                                        models = discoveredModels.ifEmpty { null },
                                    ),
                                    profile = profile,
                                )
                                onSaved("已保存自定义端点：$name")
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                probeMessage = error.message ?: "保存自定义端点失败"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("保存") }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun OAuthSessionDialog(
    provider: OAuthProviderStatus,
    session: OAuthStartSession,
    pollResult: OAuthPollResult?,
    onOpenUrl: () -> Unit,
    onOpenSubmitCode: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("${provider.name} OAuth 授权") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (session.userCode.isNotBlank()) {
                    Text("设备验证码：${session.userCode}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                if (session.verificationUrl.isNotBlank()) {
                    Text("授权地址：${session.verificationUrl}", style = MaterialTheme.typography.bodySmall)
                }
                val statusText =
                    when (val status = pollResult?.status) {
                        null, "pending" -> "等待浏览器完成授权…"
                        "approved" -> "授权成功！"
                        else -> pollResult.errorMessage ?: "状态：$status"
                    }
                Text(statusText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (session.verificationUrl.isNotBlank()) {
                    TextButton(onClick = onOpenUrl) { Text("打开授权页") }
                }
                if (session.flow == "pkce") {
                    TextButton(onClick = onOpenSubmitCode) { Text("粘贴授权码") }
                }
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}

@Composable
private fun AddCredentialPoolDialog(
    onDismiss: () -> Unit,
    onSave: (provider: String, apiKey: String, label: String?) -> Unit,
) {
    var provider by remember { mutableStateOf("openrouter") }
    var apiKey by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加密钥池条目") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = provider,
                    onValueChange = { provider = it },
                    label = { Text("服务商标识（如 openrouter / openai-api / deepseek）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API 密钥") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("备注名称（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = showKey, onCheckedChange = { showKey = it })
                    Text("明文核对密钥")
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = provider.isNotBlank() && apiKey.isNotBlank(),
                onClick = { onSave(provider.trim().lowercase(), apiKey.trim(), label.trim().ifEmpty { null }) },
            ) { Text("添加") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
