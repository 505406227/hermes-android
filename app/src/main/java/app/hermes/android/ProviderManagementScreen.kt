package app.hermes.android

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

private enum class ProviderTab(
    val label: String,
    val icon: AppIconName,
) {
    CATALOG("服务商", AppIconName.Cloud),
    CUSTOM("兼容接口", AppIconName.Server),
    OAUTH("账号授权", AppIconName.Shield),
    POOL("密钥池", AppIconName.Group),
}

private data class LoginRequest(
    val provider: OAuthProviderStatus,
    val account: String?,
    val accountLabel: String?,
)

private class ActiveLogin(
    val request: LoginRequest,
    val session: OAuthStartSession,
    val observation: ServiceObservation?,
) {
    val deadline =
        android.os.SystemClock.elapsedRealtime() +
            session.expiresInSeconds
                .takeIf { it > 0 }
                ?.times(1000L)
                .let { it ?: 900_000L }
    var interval = session.pollIntervalSeconds.coerceAtLeast(2)
    var nextRead = 0L

    fun remaining() = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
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
    onOpenVerificationUrl: (String) -> Boolean = { false },
    initialProvider: String? = null,
) {
    SelfAppControlGuard.ProtectScreen()
    val page = modelPageGate(client.access, "模型服务商", onBack) ?: return
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val requestedEndpoint = initialProvider?.takeIf { it.startsWith("custom:") }
    var filterEndpoint by remember(profile, initialProvider) { mutableStateOf(requestedEndpoint) }
    var activeTab by rememberSaveable(profile, initialProvider) {
        mutableStateOf(if (requestedEndpoint == null) ProviderTab.CATALOG else ProviderTab.CUSTOM)
    }
    var loading by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorNotice by remember { mutableStateOf<String?>(null) }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    var endpointsSnapshot by remember { mutableStateOf<CustomEndpointsSnapshot?>(null) }
    var envStatus by remember { mutableStateOf<Map<String, ProviderEnvVarStatus>>(emptyMap()) }
    var oauthProviders by remember { mutableStateOf<List<OAuthProviderStatus>>(emptyList()) }
    var poolGroups by remember { mutableStateOf<List<CredentialPoolGroup>>(emptyList()) }
    var refreshTick by remember { mutableIntStateOf(0) }

    var catalogQuery by remember(initialProvider) { mutableStateOf(initialProvider?.takeUnless { it == requestedEndpoint }.orEmpty()) }
    var selectedTier by remember { mutableStateOf<ProviderTier?>(null) }
    var configuringCatalogEntry by remember { mutableStateOf<ProviderCatalogEntry?>(null) }
    var editingEndpoint by remember { mutableStateOf<CustomEndpointEntry?>(null) }
    var creatingEndpoint by remember { mutableStateOf(false) }
    var pendingActivate by remember { mutableStateOf<CustomEndpointEntry?>(null) }
    var pendingDeleteEndpoint by remember { mutableStateOf<CustomEndpointEntry?>(null) }
    var pendingDisconnectOAuth by remember { mutableStateOf<OAuthProviderStatus?>(null) }
    var requestedProvider by remember { mutableStateOf<String?>(null) }
    var pendingLogin by remember { mutableStateOf<LoginRequest?>(null) }
    var activeLogin by remember { mutableStateOf<ActiveLogin?>(null) }
    var poll by remember { mutableStateOf<OAuthPollResult?>(null) }
    var pollTick by remember { mutableIntStateOf(0) }
    var inspectingAccountsFor by remember { mutableStateOf<OAuthProviderStatus?>(null) }
    var pendingRemoveAccount by remember { mutableStateOf<OAuthPooledAccount?>(null) }
    var addingPoolEntry by remember { mutableStateOf(false) }
    var pendingRemovePool by remember { mutableStateOf<Pair<String, CredentialPoolEntry>?>(null) }
    val scroll = rememberScrollState()

    fun triggerRefresh() {
        if (!busy) refreshTick++
    }

    fun choose(tab: ProviderTab) {
        if (busy) return
        if (tab != activeTab) {
            statusNotice = null
            errorNotice = null
            requestedProvider = null
            activeTab = tab
        }
        scope.launch { scroll.scrollTo(0) }
    }

    fun saved(message: String) {
        errorNotice = null
        statusNotice = message
        refreshTick++
        scope.launch { scroll.scrollTo(0) }
    }

    // Acquire the latch before launching. A second tap cannot start a second write.
    fun perform(task: suspend () -> String?) {
        if (busy) return
        busy = true
        errorNotice = null
        statusNotice = null
        scope.launch {
            try {
                task()?.let(::saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                errorNotice = providerOperationProblem(failure, "未确认操作结果。请刷新后核对。", resources)
                scroll.scrollTo(0)
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(client, activeTab, refreshTick) {
        // Opening a static catalog does not enumerate all credential pools, accounts
        // and endpoints. Each section owns its read, cancellation and last usable data.
        val tab = activeTab
        loading = true
        errorNotice = null
        try {
            when (tab) {
                ProviderTab.CATALOG -> envStatus = client.listProviderEnvStatus(profile)
                ProviderTab.CUSTOM -> endpointsSnapshot = client.listCustomEndpoints(profile)
                ProviderTab.OAUTH -> oauthProviders = client.listOAuthProviders(profile)
                ProviderTab.POOL -> poolGroups = client.listCredentialPool(profile)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is ApiException && failure.httpCode in setOf(401, 403)) {
                envStatus = emptyMap()
                endpointsSnapshot = null
                oauthProviders = emptyList()
                poolGroups = emptyList()
                inspectingAccountsFor = null
                activeLogin = null
            }
            errorNotice = providerOperationProblem(failure, "暂时无法读取${tab.label}。请刷新。", resources)
        } finally {
            loading = false
        }
    }

    fun finishLogin(login: ActiveLogin) {
        if (activeLogin !== login) return
        login.observation?.success()
        activeLogin = null
        poll = null
        saved("${login.request.provider.name} 已授权。请核对账号与默认模型。")
    }

    LaunchedEffect(lifecycle, activeLogin, pollTick) {
        val login = activeLogin ?: return@LaunchedEffect
        val session = login.session
        // Only inspect an existing session. Never restart authorization or submit a code here.
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (poll?.let { nextOAuthPollAction(it, login.interval) is OAuthPollAction.TerminalFailure } == true) {
                return@repeatOnLifecycle
            }
            while (activeLogin === login && !busy) {
                val left = login.remaining()
                if (left == 0L) {
                    poll = OAuthPollResult(session.sessionId, "expired", "授权已过期。请重新登录。")
                    break
                }
                val wait = login.nextRead - android.os.SystemClock.elapsedRealtime()
                if (wait > 0L) {
                    delay(minOf(wait, left))
                    continue
                }
                val result =
                    try {
                        client.pollOAuthSession(
                            providerId = login.request.provider.id,
                            sessionId = session.sessionId,
                            waitSeconds = 5.0,
                            profile = profile,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (activeLogin === login && !busy) {
                            poll =
                                OAuthPollResult(
                                    session.sessionId,
                                    "interrupted",
                                    providerOperationProblem(failure, "未取得授权状态。可重新核对。", resources),
                                )
                        }
                        break
                    }
                if (activeLogin !== login || busy) break
                poll = result.copy(verificationUrl = result.verificationUrl.ifBlank { poll?.verificationUrl.orEmpty() })
                when (val action = nextOAuthPollAction(result, login.interval)) {
                    OAuthPollAction.Approved -> {
                        finishLogin(login)
                        break
                    }
                    is OAuthPollAction.Continue -> {
                        login.interval = action.delaySeconds
                        login.nextRead = android.os.SystemClock.elapsedRealtime() + login.interval * 1000L
                    }
                    is OAuthPollAction.TerminalFailure -> {
                        if (result.status == "denied") login.observation?.failure(ServiceIssue.PERMISSION)
                        poll =
                            result.copy(
                                errorMessage =
                                    when (result.status) {
                                        "expired" -> "授权已过期。请重新登录。"
                                        "denied" -> "未获得授权。可取消后选择其他账号。"
                                        "cancelled" -> "授权已取消。"
                                        else -> "未能完成授权。请核对服务商账号。"
                                    },
                            )
                        break
                    }
                }
            }
        }
    }

    ProfileSettingsLayout(
        title = "模型服务商",
        onBack = onBack,
        scrollState = scroll,
        refreshing = loading,
        onRefresh = if (page.remote) ::triggerRefresh else null,
        action = {
            HermesIconButton(
                icon = AppIconName.Refresh,
                contentDescription = "刷新服务商状态",
                onClick = ::triggerRefresh,
                enabled = page.remote && !loading && !busy,
            )
        },
    ) {
        ModelWorkspaceSections(
            client.access,
            ProviderTab.entries.map { it.icon to it.label },
            activeTab.ordinal,
            enabled = !busy,
        ) { choose(ProviderTab.entries[it]) }
        ModelAccessNotice(client.access, page)
        if (loading || busy) {
            HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
        }
        if (page.remote) errorNotice?.let { ModelFeedback(it, error = true) }
        statusNotice?.let { ModelFeedback(it) }
        val ready = page.remote && !busy && !loading && errorNotice == null
        when (activeTab) {
            ProviderTab.CATALOG ->
                CatalogTabContent(
                    query = catalogQuery,
                    onQueryChange = { catalogQuery = it },
                    selectedTier = selectedTier,
                    onSelectTier = { selectedTier = it },
                    envStatus = envStatus,
                    oauthProviders = oauthProviders,
                    onSelectEntry = { if (!busy) configuringCatalogEntry = it },
                )
            ProviderTab.CUSTOM ->
                CustomEndpointsTabContent(
                    snapshot = endpointsSnapshot,
                    ready = ready,
                    onCreate = { creatingEndpoint = true },
                    requested = filterEndpoint,
                    showAll = { filterEndpoint = null },
                    onEdit = { editingEndpoint = it },
                    onActivate = { pendingActivate = it },
                    onDelete = { pendingDeleteEndpoint = it },
                )
            ProviderTab.OAUTH ->
                OAuthTabContent(
                    providers = oauthProviders,
                    ready = ready,
                    requested = requestedProvider,
                    onCheckHandoff = {
                        perform { client.getNousHandoffStatus(profile = profile).summary() }
                    },
                    onStart = { pendingLogin = LoginRequest(it, null, null) },
                    onManageAccounts = { inspectingAccountsFor = it },
                    onDisconnect = { pendingDisconnectOAuth = it },
                )
            ProviderTab.POOL ->
                CredentialPoolTabContent(
                    groups = poolGroups,
                    ready = ready,
                    onAdd = { addingPoolEntry = true },
                    onRemove = { provider, entry -> pendingRemovePool = provider to entry },
                )
        }
    }

    configuringCatalogEntry?.let { entry ->
        if (entry.storedAsCustomTemplate || entry.id == "llamacpp") {
            CustomEndpointEditorDialog(
                initial = null,
                template = entry,
                client = client,
                profile = profile,
                onDismiss = { configuringCatalogEntry = null },
                onSaved = { message ->
                    configuringCatalogEntry = null
                    saved(message)
                },
            )
        } else {
            CatalogSetupDialog(
                entry = entry,
                client = client,
                profile = profile,
                onDismiss = { configuringCatalogEntry = null },
                onSaved = { message ->
                    configuringCatalogEntry = null
                    saved(message)
                },
                onStartOAuth = { oauthId ->
                    configuringCatalogEntry = null
                    choose(ProviderTab.OAUTH)
                    requestedProvider = oauthId
                },
            )
        }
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
                saved(message)
            },
        )
    }

    pendingActivate?.let { target ->
        ModelDecision(
            "设为默认接口？",
            "${target.name} · ${target.model}\n${target.baseUrl}\n后续使用默认模型的对话将采用此接口。",
            "设为默认",
            { pendingActivate = null },
        ) {
            if (pendingActivate != target) return@ModelDecision
            pendingActivate = null
            perform {
                checkedEndpointId(client.listCustomEndpoints(profile).endpoints, target, target.name)
                val res = client.activateCustomEndpoint(target.id, profile)
                if (!res.ok || res.provider.isBlank() || res.model.isBlank()) throw ApiException("未确认默认接口。请刷新后核对。", 409)
                "默认模型已设为 ${res.provider} / ${res.model}。"
            }
        }
    }
    pendingDeleteEndpoint?.let { target ->
        ModelDecision(
            "删除接口？",
            "删除 ${target.name} 和不再被引用的密钥。\n${target.baseUrl}\n原对话记录会保留。",
            "删除接口",
            { pendingDeleteEndpoint = null },
            destructive = true,
        ) {
            if (pendingDeleteEndpoint != target) return@ModelDecision
            pendingDeleteEndpoint = null
            perform {
                checkedEndpointId(client.listCustomEndpoints(profile).endpoints, target, target.name)
                val updated = client.deleteCustomEndpoint(target.id, profile)
                if (updated.endpoints.any { it.id == target.id }) throw ApiException("接口仍在列表中。请刷新后核对。", 409)
                endpointsSnapshot = updated
                "已删除 ${target.name}。"
            }
        }
    }

    pendingDisconnectOAuth?.let { target ->
        ModelDecision(
            "断开 ${target.name}？",
            "清除当前 Bot 保存的授权凭据。使用这个账号的模型可能暂时不可用。",
            "断开授权",
            { pendingDisconnectOAuth = null },
            destructive = true,
        ) {
            if (pendingDisconnectOAuth != target) return@ModelDecision
            pendingDisconnectOAuth = null
            perform {
                val latest = client.listOAuthProviders(profile).singleOrNull { it.id == target.id }
                if (latest == null ||
                    !latest.disconnectable ||
                    !latest.loggedIn ||
                    latest.tokenPreview != target.tokenPreview ||
                    latest.source != target.source ||
                    latest.inherited != target.inherited
                ) {
                    throw ApiException("授权已变化。请刷新后重新选择。", 409)
                }
                if (!client.disconnectOAuthProvider(target.id, profile = profile)) {
                    throw ApiException("未确认断开结果。请刷新后核对。", 409)
                }
                "已断开 ${target.name}。"
            }
        }
    }

    pendingLogin?.let { request ->
        val provider = request.provider
        ModelDecision(
            "登录 ${provider.name}？",
            buildString {
                request.accountLabel?.let { append("$it\n") }
                append("当前 Hermes 实例将向服务商申请授权，并为这个 Bot 保存登录状态。")
                if (provider.cliLogin) append("\n授权将在实例上运行该服务商的登录工具。")
                if (provider.loggedIn && request.account != "new") append("\n重新登录可能替换原有授权。")
            },
            "开始授权",
            { pendingLogin = null },
        ) {
            if (pendingLogin != request || activeLogin != null) return@ModelDecision
            pendingLogin = null
            perform {
                val observation =
                    client.access?.let { owner ->
                        owner.verify()
                        val route =
                            owner.services.downstream(
                                ServiceId.OAUTH_HERMES,
                                ServiceAction.CONNECT,
                                ServiceScope.of(provider.id, request.account),
                                owner.profile,
                            )
                        owner.services.requireRead(route, manual = true)
                        owner.services.begin(route)
                    }
                val session = client.startOAuthLogin(provider.id, request.account, profile)
                poll = null
                activeLogin = ActiveLogin(request, session, observation)
                null
            }
        }
    }

    activeLogin?.let { login ->
        OAuthSessionDialog(
            provider = login.request.provider,
            session = login.session,
            pollResult = poll,
            busy = busy,
            onOpenUrl = onOpenVerificationUrl,
            onCheck = {
                if (login === activeLogin && !busy) {
                    poll = OAuthPollResult(login.session.sessionId, "pending", verificationUrl = poll?.verificationUrl.orEmpty())
                    pollTick++
                }
            },
            onSubmit = { code ->
                if (login === activeLogin && !busy && login.remaining() > 0L) {
                    perform {
                        try {
                            val result =
                                client.submitOAuthCode(
                                    login.request.provider.id,
                                    login.session.sessionId,
                                    code,
                                    profile,
                                )
                            if (login === activeLogin) {
                                when {
                                    result.ok && result.status == "approved" -> finishLogin(login)
                                    result.ok && result.status == "pending" -> {
                                        poll =
                                            OAuthPollResult(
                                                login.session.sessionId,
                                                "pending",
                                                verificationUrl = poll?.verificationUrl.orEmpty(),
                                            )
                                        pollTick++
                                    }
                                    else -> poll = OAuthPollResult(login.session.sessionId, "interrupted", "授权未确认。请核对状态。")
                                }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (login === activeLogin) {
                                poll =
                                    OAuthPollResult(
                                        login.session.sessionId,
                                        "interrupted",
                                        providerOperationProblem(failure, "请核对状态，不要重复提交。", resources),
                                    )
                            }
                        }
                        null
                    }
                }
            },
            onCancel = {
                if (activeLogin === login && !busy) {
                    activeLogin = null
                    poll = null
                    perform {
                        if (client.cancelOAuthSession(login.session.sessionId, profile)) {
                            "已取消授权。"
                        } else {
                            throw ApiException("未确认取消。请核对当前账号状态。", 409)
                        }
                    }
                }
            },
            onClose = {
                if (!busy) {
                    activeLogin = null
                    poll = null
                    triggerRefresh()
                }
            },
        )
    }

    inspectingAccountsFor?.let { provider ->
        var list by remember(provider) { mutableStateOf<List<OAuthPooledAccount>?>(null) }
        var issue by remember(provider) { mutableStateOf<String?>(null) }
        var revision by remember(provider) { mutableIntStateOf(0) }
        LaunchedEffect(provider, revision) {
            issue = null
            list = null
            try {
                list = client.listOAuthAccounts(provider.id, profile)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                issue = providerOperationProblem(failure, "暂时无法读取账号。", resources)
            }
        }

        fun close() {
            inspectingAccountsFor = null
            pendingRemoveAccount = null
        }
        ModelEditorPane("${provider.name} 的账号", ::close) {
            if (list == null && issue == null) HermesShimmerList(count = 2, lines = 2)
            issue?.let {
                ModelFeedback(it, error = true)
                TextButton(onClick = { revision++ }) { Text("重试") }
            }
            list?.let { accounts ->
                if (accounts.isEmpty()) Text("没有额外账号。")
                accounts.forEach { account ->
                    Text(account.label, style = MaterialTheme.typography.titleMedium)
                    val summary =
                        listOfNotNull(
                            "当前使用".takeIf { account.isCurrent },
                            account.email,
                            account.status.ifBlank { null },
                        ).joinToString(" · ")
                    if (summary.isNotEmpty()) Text(summary, style = MaterialTheme.typography.bodySmall)
                    ModelActions {
                        if (provider.cliLogin && account.canSignIn) {
                            TextButton(onClick = {
                                close()
                                pendingLogin = LoginRequest(provider, account.id, account.label)
                            }) { Text("重新授权") }
                        }
                        TextButton(onClick = { pendingRemoveAccount = account }) { Text("移除") }
                    }
                }
            }
            if (provider.multiAccount && provider.cliLogin) {
                HermesButton("添加账号", {
                    close()
                    pendingLogin = LoginRequest(provider, "new", "添加独立账号")
                }, leadingIcon = AppIconName.Add, maxLines = 2)
            }
            TextButton(onClick = ::close) { Text("关闭") }
        }
        pendingRemoveAccount?.let { account ->
            ModelDecision(
                "移除账号？",
                "从 ${provider.name} 移除 ${account.label}，并删除由 Hermes 为此账号创建的登录目录。",
                "移除",
                { pendingRemoveAccount = null },
                destructive = true,
            ) {
                if (pendingRemoveAccount != account) return@ModelDecision
                close()
                perform {
                    if (!client.removeOAuthAccount(provider.id, account.id, profile)) {
                        throw ApiException("未确认移除结果。请刷新后核对。", 409)
                    }
                    "已移除 ${account.label}。"
                }
            }
        }
    }

    if (addingPoolEntry) {
        AddCredentialPoolDialog(
            onDismiss = { addingPoolEntry = false },
            onSave = { providerId, apiKey, label ->
                addingPoolEntry = false
                perform {
                    val result = client.addCredentialPoolEntry(providerId, apiKey, label, profile = profile)
                    if (!result.ok) throw ApiException("未确认添加结果。请刷新密钥池。", 409)
                    "已添加到 ${result.provider}，现有 ${result.count} 条凭据。"
                }
            },
        )
    }

    pendingRemovePool?.let { (providerId, entry) ->
        ModelDecision(
            "移除密钥？",
            "从 $providerId 移除 ${entry.label}。Hermes 将停止自动导入该条目。",
            "移除",
            { pendingRemovePool = null },
            destructive = true,
        ) {
            if (pendingRemovePool != (providerId to entry)) return@ModelDecision
            pendingRemovePool = null
            perform {
                // DELETE is positional upstream. Re-read and compare identity immediately
                // before issuing it. A rotated, missing or ambiguous row must be reviewed.
                val latest = client.listCredentialPool(profile).singleOrNull { it.provider == providerId }
                if (!matchesCredentialRow(entry, latest?.entries.orEmpty())) {
                    throw ApiException("密钥顺序或内容已变化。请刷新后重新选择。", 409)
                }
                val res = client.removeCredentialPoolEntry(providerId, entry.index, profile = profile)
                if (!res.ok) throw ApiException("未确认移除结果。请刷新密钥池。", 409)
                "已移除密钥，剩余 ${res.count} 条。${res.hints.joinToString(" ")}"
            }
        }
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
    val entries =
        remember(query, selectedTier) {
            val exact = ProviderCatalog.entries.singleOrNull { it.id == query } ?: ProviderCatalog.byId(query)
            if (exact != null && selectedTier == null) listOf(exact) else ProviderCatalog.search(query, selectedTier)
        }
    val signedIn = remember(oauthProviders) { oauthProviders.filter { it.loggedIn }.mapTo(mutableSetOf()) { it.id } }
    CatalogSearchBar(query = query, onQueryChange = onQueryChange, placeholder = "搜索服务商、别名或区域")
    ModelActions {
        HermesFilterChip("全部", selectedTier == null, count = ProviderCatalog.entries.size, onClick = { onSelectTier(null) })
        ProviderTier.entries.forEach { tier ->
            HermesFilterChip(
                label = tier.badgeLabel,
                selected = selectedTier == tier,
                count = ProviderCatalog.byTier(tier).size,
                onClick = { onSelectTier(tier.takeUnless { it == selectedTier }) },
            )
        }
    }
    if (entries.isEmpty()) {
        Text("没有匹配的服务商。请修改搜索词或选择全部。")
        return
    }
    val (configured, others) =
        entries.partition { entry ->
            entry.allApiKeyEnvVars.any { envStatus[it]?.isSet == true } ||
                entry.id in signedIn ||
                entry.regions.any { it.id in signedIn || envStatus[it.apiKeyEnvVar]?.isSet == true }
        }
    for ((label, section) in listOf("已存凭据" to configured, "服务商目录" to others)) {
        if (section.isEmpty()) continue
        SettingsSectionHeader("$label · ${section.size}")
        SettingsSegmentedGroup {
            section.forEachIndexed { index, entry ->
                HermesListRow(
                    title = entry.displayName,
                    subtitle =
                        listOf(
                            entry.id,
                            entry.tier.badgeLabel,
                            entry.authMethods.joinToString(" / ") { it.label },
                        ).joinToString(" · "),
                    icon =
                        when {
                            entry.isLocalDefault -> AppIconName.Server
                            entry.storedAsCustomTemplate -> AppIconName.Tool
                            else -> AppIconName.Cloud
                        },
                    modifier = Modifier.hermesSegmentedCard(index, section.size),
                    onClick = { onSelectEntry(entry) },
                )
            }
        }
    }
}

@Composable
private fun CustomEndpointsTabContent(
    snapshot: CustomEndpointsSnapshot?,
    ready: Boolean,
    requested: String?,
    showAll: () -> Unit,
    onCreate: () -> Unit,
    onEdit: (CustomEndpointEntry) -> Unit,
    onActivate: (CustomEndpointEntry) -> Unit,
    onDelete: (CustomEndpointEntry) -> Unit,
) {
    HermesButton(
        text = "添加兼容接口",
        leadingIcon = AppIconName.Add,
        onClick = onCreate,
        modifier = Modifier.fillMaxWidth(),
        maxLines = 2,
    )
    val all = snapshot?.endpoints.orEmpty()
    val endpoints = if (requested == null) all else listOfNotNull(all.requestedEndpoint(requested))
    if (requested != null) {
        Text(requested, style = MaterialTheme.typography.labelLarge)
        HermesButton("显示全部接口", showAll, style = HermesButtonStyle.Text)
        if (endpoints.isEmpty() && ready) Text("原接口已变化或不再可用。请重新选择。")
    } else if (endpoints.isEmpty() && ready) {
        Text("可连接 OpenAI、Anthropic 兼容接口或本地模型服务器。")
    }
    if (!ready && endpoints.isNotEmpty()) Text("上次读取的接口。刷新后可更改默认值或删除。")
    endpoints.sortedByDescending { it.isCurrent }.forEach { entry ->
        SettingsControlSection(entry.name) {
            if (entry.isCurrent) HermesTonalBadge("当前默认", tone = HermesBadgeTone.Primary)
            Text(entry.model.ifBlank { "未指定模型" }, style = MaterialTheme.typography.titleMedium)
            Text(entry.baseUrl, style = MaterialTheme.typography.bodySmall)
            Text(
                listOfNotNull(
                    providerModeLabel(entry.apiMode),
                    if (entry.hasApiKey) "已存密钥" else "无密钥",
                    entry.contextLength?.let { "上下文 ${ModelDisplayFormatters.formatContextWindow(it.toLong())}" },
                    entry.source,
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ModelActions {
                if (!entry.isCurrent) {
                    HermesButton("设为默认", { onActivate(entry) }, style = HermesButtonStyle.Tonal, enabled = ready, maxLines = 2)
                }
                HermesButton("编辑", { onEdit(entry) }, style = HermesButtonStyle.Text, leadingIcon = AppIconName.Edit)
                HermesButton("删除", { onDelete(entry) }, style = HermesButtonStyle.Text, destructive = true, enabled = ready)
            }
        }
    }
}

@Composable
private fun OAuthTabContent(
    providers: List<OAuthProviderStatus>,
    ready: Boolean,
    requested: String?,
    onCheckHandoff: () -> Unit,
    onStart: (OAuthProviderStatus) -> Unit,
    onManageAccounts: (OAuthProviderStatus) -> Unit,
    onDisconnect: (OAuthProviderStatus) -> Unit,
) {
    if (providers.isEmpty()) {
        if (ready) Text("此实例没有可用的账号授权。可在服务商目录中选择密钥。")
        return
    }
    if (!ready) Text("正在读取授权状态，请稍后刷新。")
    if (ready && requested != null && providers.none { it.id == requested }) {
        Text("此实例未提供 $requested 的登录方式。可选择其他服务商。")
    }
    providers
        .sortedWith(compareByDescending<OAuthProviderStatus> { it.id == requested }.thenByDescending { it.loggedIn })
        .forEach { provider ->
            SettingsControlSection(provider.name) {
                val type =
                    when {
                        provider.cliLogin -> "实例登录工具"
                        provider.flow == "device_code" -> "设备码"
                        provider.flow == "pkce" -> "浏览器授权"
                        else -> "外部登录"
                    }
                Text(
                    listOfNotNull(
                        if (provider.loggedIn) "已登录" else "未登录",
                        type,
                        provider.id,
                        provider.accountTier,
                        "继承自默认 Bot".takeIf { provider.inherited },
                        provider.tokenPreview?.maskedProviderSuffix()?.let { "令牌 $it" },
                        provider.sourceLabel.ifBlank { null },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (provider.authVerified == false) Text("尚未核实授权。请检查账号或重新登录。")
                if (provider.flow == "external" && !provider.cliLogin) {
                    Text("请在 Hermes 实例上完成登录，再刷新此页。")
                    if (provider.cliCommand.isNotBlank()) Text(provider.cliCommand)
                }
                provider.disconnectHint?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                ModelActions {
                    if (provider.flow in setOf("device_code", "pkce") || provider.cliLogin) {
                        HermesButton(
                            if (provider.loggedIn) "重新授权" else "登录",
                            { onStart(provider) },
                            style = HermesButtonStyle.Tonal,
                            enabled = ready,
                            maxLines = 2,
                        )
                    }
                    if (provider.cliLogin || provider.multiAccount) {
                        HermesButton("账号列表", { onManageAccounts(provider) }, style = HermesButtonStyle.Text, enabled = ready)
                    }
                    if (provider.id == "nous") {
                        HermesButton(
                            "查看访客账号转接",
                            onCheckHandoff,
                            style = HermesButtonStyle.Text,
                            enabled = ready,
                            maxLines = 3,
                        )
                    }
                    if (provider.loggedIn && provider.disconnectable) {
                        HermesButton(
                            "断开授权",
                            { onDisconnect(provider) },
                            style = HermesButtonStyle.Text,
                            destructive = true,
                            enabled = ready,
                            maxLines = 2,
                        )
                    }
                }
            }
        }
}

@Composable
private fun CredentialPoolTabContent(
    groups: List<CredentialPoolGroup>,
    ready: Boolean,
    onAdd: () -> Unit,
    onRemove: (String, CredentialPoolEntry) -> Unit,
) {
    HermesButton("添加密钥", onAdd, Modifier.fillMaxWidth(), leadingIcon = AppIconName.Add, maxLines = 2)
    if (groups.isEmpty() && ready) Text("为同一服务商添加多把密钥，供 Hermes 轮换使用。")
    if (!ready && groups.isNotEmpty()) Text("上次读取的记录。请刷新后再移除密钥。")
    groups.forEach { group ->
        SettingsSectionHeader("${group.provider} · ${group.entries.size}")
        SettingsSegmentedGroup {
            group.entries.forEachIndexed { idx, entry ->
                HermesListRow(
                    title = "#${entry.index} ${entry.label}",
                    modifier = Modifier.hermesSegmentedCard(idx, group.entries.size),
                    subtitle =
                        listOfNotNull(
                            entry.authType,
                            entry.source.ifBlank { null },
                            "请求 ${entry.requestCount} 次",
                            entry.lastStatus.ifBlank { null },
                        ).joinToString(" · "),
                    trailingContent = {
                        HermesIconButton(
                            icon = AppIconName.Trash,
                            enabled = ready,
                            contentDescription = "移除 ${group.provider} 的 ${entry.label}",
                            onClick = { onRemove(group.provider, entry) },
                        )
                    },
                )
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
    val resources = LocalResources.current
    var selectedRegion by remember(entry) { mutableStateOf(entry.initialRoute()) }
    val route = entry.setupRoute(selectedRegion)
    val vertex = entry.id == "vertex"
    val bedrock = entry.id == "bedrock"
    val azure = entry.id == "azure-foundry"
    val local = entry.id == "lmstudio"
    val canConfigure = vertex || bedrock || azure || route.keyEnv.isNotBlank()
    val editableAddress = azure || local || entry.regions.isNotEmpty() || entry.tier == ProviderTier.T3_MODELS_DEV_CATALOG
    var baseUrl by remember(entry, selectedRegion) { mutableStateOf(selectedRegion?.baseUrl ?: entry.defaultBaseUrl) }
    var apiMode by remember(entry, selectedRegion) { mutableStateOf(selectedRegion?.apiMode ?: entry.defaultApiMode) }
    var vertexProject by remember(entry) { mutableStateOf("") }
    var vertexRegion by remember(entry) { mutableStateOf("global") }
    var vertexCredentialsPath by remember(entry) { mutableStateOf("") }
    var azureAuth by remember(entry) { mutableStateOf("api_key") }
    var azureVersion by remember(entry) { mutableStateOf("") }
    var entraScope by remember(entry) { mutableStateOf("") }
    var bedrockRegion by remember(entry) { mutableStateOf("us-east-1") }
    var prefix by remember(entry) { mutableStateOf("us.") }
    var mantle by remember(entry) { mutableStateOf(false) }
    var awsProfile by remember(entry) { mutableStateOf("") }
    var inferenceProfile by remember(entry) { mutableStateOf("") }
    var model by remember(entry) { mutableStateOf("") }
    // Never carry credentials into another region, protocol owner or authentication flow.
    var apiKey by remember(entry, selectedRegion, azureAuth, mantle) { mutableStateOf("") }
    val usesKey = route.keyEnv.isNotBlank() && (!bedrock || mantle) && (!azure || azureAuth == "api_key")
    val address =
        when {
            vertex -> runCatching { ProviderCatalog.buildVertexOpenAiEndpoint(vertexProject, vertexRegion) }.getOrNull()
            bedrock -> runCatching { ProviderCatalog.buildBedrockEndpoint(bedrockRegion, mantle) }.getOrNull()
            else -> baseUrl.trim().trimEnd('/').takeIf { checkedEndpointOrigin(it) != null }
        }
    var issue by remember(entry) { mutableStateOf<String?>(null) }
    var note by remember(entry) { mutableStateOf<String?>(null) }
    var busy by remember(entry) { mutableStateOf(false) }
    var confirmCheck by remember(entry) { mutableStateOf(false) }
    var confirmSave by remember(entry) { mutableStateOf(false) }

    fun clearResult() {
        note = null
        issue = null
    }

    fun problem(): String? =
        when {
            address == null && vertex -> "请核对项目 ID 和区域。"
            address == null && bedrock -> "请核对 AWS 区域。"
            address == null -> "请填写接口地址，移除账号、密钥或查询参数。"
            azure && checkedEndpointOrigin(address)?.isHttps != true -> "请填写 Azure 的 HTTPS 地址。"
            usesKey && apiKey.isBlank() && !local -> "先输入 ${route.keyEnv}。"
            usesKey && isRedactedSecretPreview(apiKey) -> "请输入完整的密钥。预览值不能用于保存或测试。"
            entry.id == "kimi-coding" &&
                apiKey.trim().startsWith("sk-kimi-") &&
                selectedRegion?.id != "kimi-coding-plan" -> "此密钥需要 Coding Plan。请切换后重新输入。"
            else -> null
        }

    fun check() {
        if (busy || !confirmCheck || !route.offersCheck || problem() != null) return
        confirmCheck = false
        busy = true
        clearResult()
        scope.launch {
            try {
                val reply = client.validateProviderCredential(route.keyEnv, apiKey, profile = profile)
                if (reply.ok) note = reply.credentialSummary() else issue = reply.credentialSummary()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                issue = providerOperationProblem(failure, "未能检查密钥。请检查实例网络。", resources)
            } finally {
                busy = false
            }
        }
    }

    fun save() {
        if (busy || !confirmSave || !canConfigure || problem() != null) return
        val target = address ?: return
        confirmSave = false
        busy = true
        clearResult()
        scope.launch {
            var completed = 0

            suspend fun env(
                name: String,
                value: String,
            ) {
                if (name.isBlank() || value.isBlank()) return
                client.saveProviderEnvVar(name, value.trim(), true, profile)
                completed++
            }

            suspend fun patch(
                group: String,
                values: JSONObject,
            ) {
                client.saveProviderConfigPatch(JSONObject().put(group, values), profile)
                completed++
            }
            try {
                when {
                    vertex -> {
                        val region = vertexRegion.trim().lowercase().ifBlank { "global" }
                        env("VERTEX_PROJECT_ID", vertexProject)
                        env("VERTEX_REGION", region)
                        env("VERTEX_CREDENTIALS_PATH", vertexCredentialsPath)
                        patch("vertex", JSONObject().put("project_id", vertexProject.trim()).put("region", region))
                    }
                    bedrock -> {
                        val region = bedrockRegion.trim().lowercase().ifBlank { "us-east-1" }
                        val name = "AWS Bedrock Mantle ($region)"
                        val endpoint =
                            if (mantle) {
                                checkedEndpointId(
                                    client.listCustomEndpoints(profile).endpoints,
                                    null,
                                    name,
                                    "bedrock-mantle",
                                )
                            } else {
                                null
                            }
                        env("AWS_REGION", region)
                        if (!mantle) env("AWS_PROFILE", awsProfile)
                        patch(
                            "bedrock",
                            JSONObject().put("region", region).put("geo_prefix", prefix).apply {
                                if (!mantle && inferenceProfile.isNotBlank()) put("inference_profile_arn", inferenceProfile.trim())
                            },
                        )
                        if (endpoint != null) {
                            env(route.keyEnv, apiKey)
                            val result =
                                client.upsertCustomEndpoint(
                                    CustomEndpointDraft(
                                        id = endpoint,
                                        name = name,
                                        baseUrl = target,
                                        model = model.trim().ifBlank { "openai.gpt-oss-120b-1:0" },
                                        apiKey = apiKey.trim(),
                                        apiMode = app.hermes.android.gateway.Provider.API_MODE_CODEX_RESPONSES,
                                    ),
                                    profile,
                                )
                            if (!result.ok || result.id != endpoint) throw ApiException("未确认 Mantle 接口。", 409)
                        }
                    }
                    else -> {
                        if (editableAddress) env(route.baseEnv, target)
                        if (usesKey) env(route.keyEnv, apiKey)
                        if (editableAddress || entry.supportsApiModeSelection) {
                            val block = JSONObject().put("base_url", target).put("api_mode", apiMode)
                            if (usesKey) block.put("key_env", route.keyEnv)
                            if (azure) {
                                block.put("auth_mode", azureAuth)
                                if (azureVersion.isNotBlank()) block.put("api_version", azureVersion.trim())
                                if (!usesKey && entraScope.isNotBlank()) {
                                    block.put("entra", JSONObject().put("scope", entraScope.trim()))
                                }
                            }
                            patch("providers", JSONObject().put(route.provider, block))
                        }
                    }
                }
                onSaved("${entry.displayName} 配置已保存。请在对话中核对所选模型。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val detail = providerOperationProblem(failure, "保存未完成。请核对当前配置。", resources)
                issue = if (completed == 0) detail else "已写入 $completed 项。$detail 请先刷新，避免重复提交。"
            } finally {
                busy = false
            }
        }
    }

    @Composable
    fun field(
        title: String,
        value: String,
        update: (String) -> Unit,
    ) {
        OutlinedTextField(
            value,
            {
                clearResult()
                update(it)
            },
            Modifier.fillMaxWidth(),
            label = { Text(title) },
            singleLine = true,
            enabled = !busy,
        )
    }

    ModelEditorPane(entry.displayName, { if (!busy) onDismiss() }) {
        SecureDialogWindowEffect()
        HermesTonalBadge(entry.tier.badgeLabel, tone = tierBadgeTone(entry.tier))
        entry.officialPluginPackage?.let { Text("需要插件 $it", style = MaterialTheme.typography.bodySmall) }
        if (entry.regions.isNotEmpty()) {
            SettingsSectionHeader("地区与方案")
            ModelActions {
                entry.regions.forEach { region ->
                    ModelRouteChoice(region.label, selectedRegion == region, {
                        if (region != selectedRegion) {
                            clearResult()
                            selectedRegion = region
                        }
                    }, enabled = !busy)
                }
            }
            Text("切换方案后需重新输入密钥。", style = MaterialTheme.typography.bodySmall)
        }
        if (entry.authMethods.any {
                it == ProviderAuthMethod.OAUTH_DEVICE_CODE ||
                    it == ProviderAuthMethod.OAUTH_PKCE ||
                    it == ProviderAuthMethod.OAUTH_EXTERNAL
            }
        ) {
            val oauthId = entry.regions.firstOrNull { it.apiKeyEnvVar.isBlank() }?.id ?: entry.id
            HermesButton(
                "查看账号授权",
                { onStartOAuth(oauthId) },
                enabled = !busy,
                style = HermesButtonStyle.Tonal,
                leadingIcon = AppIconName.Shield,
                maxLines = 2,
            )
        }
        when {
            vertex -> {
                field("Google Cloud 项目 ID", vertexProject) { vertexProject = it }
                field("区域", vertexRegion) { vertexRegion = it }
                field("实例上的凭据文件路径（可选）", vertexCredentialsPath) { vertexCredentialsPath = it }
                address?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            bedrock -> {
                field("AWS 区域", bedrockRegion) {
                    if (it != bedrockRegion) apiKey = ""
                    bedrockRegion = it
                }
                SettingsSectionHeader("跨区路由前缀")
                ModelActions {
                    ProviderCatalog.BEDROCK_GEO_PREFIXES.forEach { option ->
                        HermesFilterChip(option, prefix == option, {
                            clearResult()
                            prefix = option
                        }, enabled = !busy)
                    }
                }
                ModelToggle("使用 Mantle 密钥", mantle, !busy) {
                    clearResult()
                    mantle = it
                }
                if (mantle) {
                    field("默认模型 ID（可选）", model) { model = it }
                    if (model.isBlank()) Text("默认使用 openai.gpt-oss-120b-1:0。")
                } else {
                    field("AWS Profile（可选）", awsProfile) { awsProfile = it }
                    field("推理配置 ARN（可选）", inferenceProfile) { inferenceProfile = it }
                }
                address?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            canConfigure -> {
                if (editableAddress) {
                    field("接口地址", baseUrl) {
                        if (checkedEndpointOrigin(it) != checkedEndpointOrigin(baseUrl)) apiKey = ""
                        baseUrl = it
                        if (azure) apiMode = ProviderCatalog.resolveAzureApiMode(it, model)
                    }
                } else {
                    Text(baseUrl, style = MaterialTheme.typography.bodySmall)
                }
                if (azure) {
                    SettingsSectionHeader("认证方式")
                    ModelActions {
                        ProviderCatalog.AZURE_AUTH_MODES.forEach { mode ->
                            HermesFilterChip(
                                if (mode == "api_key") "API 密钥" else "Entra ID",
                                azureAuth == mode,
                                {
                                    clearResult()
                                    azureAuth = mode
                                },
                                enabled = !busy,
                            )
                        }
                    }
                    if (!usesKey) field("Entra 授权范围（可选）", entraScope) { entraScope = it }
                    field("接口版本（可选）", azureVersion) { azureVersion = it }
                    field("部署模型（仅推荐协议）", model) {
                        model = it
                        apiMode = ProviderCatalog.resolveAzureApiMode(baseUrl, it)
                    }
                }
                if (entry.supportsApiModeSelection) {
                    SettingsSectionHeader("接口协议")
                    ModelActions {
                        ProviderCatalog.CUSTOM_API_MODES.forEach { mode ->
                            ModelRouteChoice(providerModeLabel(mode), apiMode == mode, {
                                clearResult()
                                apiMode = mode
                            }, enabled = !busy)
                        }
                    }
                }
            }
        }
        if (usesKey) {
            OutlinedTextField(
                apiKey,
                {
                    clearResult()
                    apiKey = it
                },
                Modifier
                    .fillMaxWidth()
                    .testTag("catalog-api-key")
                    .semantics { password() }
                    .blockSecretCopyCut(),
                enabled = !busy,
                label = { Text(if (local) "API 密钥（可选）" else "API 密钥") },
                supportingText = { Text(route.keyEnv) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
            )
            if (route.offersCheck) {
                HermesButton("检查密钥", {
                    issue = problem()
                    if (issue == null) confirmCheck = true
                }, style = HermesButtonStyle.Tonal, enabled = !busy && apiKey.isNotBlank(), maxLines = 2)
            }
        }
        if (entry.notes.isNotBlank()) Text(entry.notes, style = MaterialTheme.typography.bodySmall)
        if (entry.quotaEndpointNote.isNotBlank()) Text(entry.quotaEndpointNote, style = MaterialTheme.typography.bodySmall)
        if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
        issue?.let { ModelFeedback(it, error = true) }
        note?.let { ModelFeedback(it) }
        ModelActions {
            if (canConfigure) {
                HermesButton("保存配置", {
                    issue = problem()
                    if (issue == null) confirmSave = true
                }, enabled = !busy, maxLines = 2)
            }
            TextButton(enabled = !busy, onClick = onDismiss) { Text("关闭") }
        }
    }

    if (confirmCheck) {
        ModelDecision(
            "检查密钥？",
            route.checkDisclosure(entry.displayName),
            "检查密钥",
            { confirmCheck = false },
            onConfirm = ::check,
        )
    }
    if (confirmSave) {
        ModelDecision(
            "保存 ${entry.displayName} 配置？",
            buildString {
                append("${profile?.takeIf { it.isNotBlank() } ?: "当前 Bot"} · ${route.provider}\n$address")
                if (usesKey && apiKey.isNotBlank()) append("\n将替换此 Bot 的 ${route.keyEnv}。")
                if (local && apiKey.isBlank()) append("\n保留现有密钥。请确认新地址可以使用该密钥。")
                if (mantle) append("\n将添加 Mantle 接口，允许 Hermes 读取模型目录。")
                if (address?.let { checkedEndpointOrigin(it)?.isHttps } == false) append("\n此地址使用明文 HTTP。请确认网络可信。")
                append("\n不切换默认模型。")
            },
            "确认保存",
            { confirmSave = false },
            onConfirm = ::save,
        )
    }
}

@Composable
private fun CustomEndpointEditorDialog(
    initial: CustomEndpointEntry?,
    template: ProviderCatalogEntry? = null,
    client: ProviderManagementClient,
    profile: String?,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var name by remember(initial, template) {
        mutableStateOf(initial?.name ?: template?.takeUnless { it.id == "custom" }?.displayName.orEmpty())
    }
    var baseUrl by remember(initial, template) { mutableStateOf(initial?.baseUrl ?: template?.defaultBaseUrl.orEmpty()) }
    var model by remember(initial) { mutableStateOf(initial?.model.orEmpty()) }
    var apiKey by remember(initial) { mutableStateOf("") }
    var clearSavedKey by remember(initial) { mutableStateOf(false) }
    var apiMode by remember(initial, template) { mutableStateOf(initial?.apiMode ?: template?.defaultApiMode.orEmpty()) }
    var contextLengthText by remember(initial) { mutableStateOf(initial?.contextLength?.toString().orEmpty()) }
    var makeDefault by remember(initial) { mutableStateOf(initial?.isCurrent ?: false) }
    var discoverModels by remember(initial) { mutableStateOf(initial?.discoverModels ?: true) }
    var directory by remember(initial) { mutableStateOf<EndpointValidationResult?>(null) }
    var probeMessage by remember(initial) { mutableStateOf<String?>(null) }
    var issue by remember(initial) { mutableStateOf<String?>(null) }
    var busy by remember(initial) { mutableStateOf(false) }
    var confirmTest by remember(initial) { mutableStateOf(false) }
    var confirmSave by remember(initial) { mutableStateOf(false) }

    fun clearProbe() {
        directory = null
        probeMessage = null
        issue = null
    }

    // Only the explicit fee confirmation below calls this function. Never run from
    // a composition effect or from the save path, including when restoring a draft.
    fun sendTest() {
        if (!confirmTest || busy) return
        confirmTest = false
        busy = true
        clearProbe()
        scope.launch {
            try {
                val result =
                    client.validateCustomEndpoint(
                        baseUrl = baseUrl,
                        model = model,
                        apiKey = apiKey.ifBlank { null },
                        apiMode = apiMode.ifBlank { null },
                        name = name.ifBlank { "validate" },
                    )
                if (result.reachable && result.models.isNotEmpty()) {
                    resolvedDiscoveryBase(baseUrl, result.resolvedBaseUrl)?.let { baseUrl = it }
                    directory = result
                    if (model.isBlank()) model = result.models.first()
                }
                if (result.ok && result.reachable && result.models.isNotEmpty()) {
                    probeMessage = result.discoverySummary()
                } else {
                    issue = result.discoverySummary()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                issue = endpointProbeProblem(failure, resources)
            } finally {
                busy = false
            }
        }
    }

    fun save() {
        if (!confirmSave || busy) return
        confirmSave = false
        busy = true
        issue = null
        val enteredKey =
            when {
                apiKey.isNotBlank() -> apiKey.trim()
                clearSavedKey -> ""
                else -> null
            }
        scope.launch {
            try {
                // The upstream endpoint API is an upsert. Never let a new display name
                // resolve to another saved entry, or edit a stale credential owner.
                val endpoints = client.listCustomEndpoints(profile).endpoints
                val id = checkedEndpointId(endpoints, initial, name)
                val saved =
                    client.upsertCustomEndpoint(
                        CustomEndpointDraft(
                            id = id,
                            name = name,
                            baseUrl = baseUrl,
                            model = model,
                            apiKey = enteredKey,
                            apiMode = apiMode,
                            contextLength = contextLengthText.toIntOrNull(),
                            includeContextLength = true,
                            makeDefault = makeDefault,
                            models = directory?.models,
                            modelDetails = directory?.modelDetails?.takeIf { it.isNotEmpty() },
                            discoverModels = discoverModels,
                        ),
                        profile = profile,
                    )
                if (!saved.ok || saved.id != id) throw ApiException("未确认保存结果。请刷新端点列表后核对。", 409)
                onSaved("已保存 $name。模型能否对话需在使用时核对。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                issue = providerOperationProblem(failure, "未能保存端点", resources)
            } finally {
                busy = false
            }
        }
    }

    ModelEditorPane(if (initial == null) "添加兼容接口" else "编辑兼容接口", { if (!busy) onDismiss() }) {
        SecureDialogWindowEffect()
        OutlinedTextField(
            name,
            {
                name = it
                issue = null
            },
            Modifier.fillMaxWidth(),
            enabled = !busy,
            label = { Text("显示名称") },
            singleLine = true,
        )
        OutlinedTextField(
            baseUrl,
            {
                if (checkedEndpointOrigin(baseUrl) != checkedEndpointOrigin(it)) apiKey = ""
                baseUrl = it
                clearProbe()
            },
            Modifier.fillMaxWidth().testTag("custom-endpoint-address"),
            enabled = !busy,
            label = { Text("接口地址") },
            placeholder = { Text("https://api.example.com/v1") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            singleLine = true,
        )
        OutlinedTextField(
            apiKey,
            {
                apiKey = it
                if (it.isNotBlank()) clearSavedKey = false
                clearProbe()
            },
            Modifier
                .fillMaxWidth()
                .semantics { password() }
                .blockSecretCopyCut(),
            enabled = !busy,
            label = { Text("API 密钥") },
            supportingText = {
                if (initial?.hasApiKey == true && !clearSavedKey) {
                    Text("留空保留现有密钥。测试时只用这次输入的密钥。")
                } else {
                    Text("无需密钥时可留空。")
                }
            },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            singleLine = true,
        )
        if (initial?.hasApiKey == true) {
            ModelToggle("保存时移除现有密钥", clearSavedKey, !busy) {
                clearSavedKey = it
                if (it) apiKey = ""
                clearProbe()
            }
        }
        SettingsSectionHeader("接口协议")
        ModelActions {
            (listOf("") + ProviderCatalog.CUSTOM_API_MODES).forEach { value ->
                ModelRouteChoice(
                    label = providerModeLabel(value),
                    selected = apiMode == value,
                    enabled = !busy,
                    onClick = {
                        if (apiMode != value) {
                            apiMode = value
                            clearProbe()
                        }
                    },
                )
            }
        }
        OutlinedTextField(
            model,
            {
                model = it
                probeMessage = null
                issue = null
            },
            Modifier.fillMaxWidth(),
            enabled = !busy,
            label = { Text("默认模型 ID") },
            singleLine = true,
        )
        directory?.let { result ->
            val matching = result.modelDetails.singleOrNull { it.id == model.trim() }
            if (matching?.canonicalModel != null && matching.canonicalModel != model.trim()) {
                ModelFeedback(
                    "实际模型 ${matching.canonicalModel}" +
                        (matching.reasoningEffort?.let { " · 思考 ${reasoningEffortLabel(it)}" } ?: ""),
                )
            }
        }
        HermesButton(
            "测试接口",
            {
                if (!busy) {
                    if (checkedEndpointOrigin(baseUrl) == null) {
                        issue = "请填写有效的接口地址，移除账号、密钥和查询参数。"
                    } else if (isRedactedSecretPreview(apiKey)) {
                        issue = "请输入完整的密钥，或留空。"
                    } else {
                        confirmTest = true
                    }
                }
            },
            style = HermesButtonStyle.Tonal,
            enabled = !busy && baseUrl.isNotBlank(),
            leadingIcon = AppIconName.Analytics,
            maxLines = 2,
        )
        probeMessage?.let { ModelFeedback(it) }
        OutlinedTextField(
            contextLengthText,
            {
                contextLengthText = it.filter(Char::isDigit)
                issue = null
            },
            Modifier.fillMaxWidth(),
            enabled = !busy,
            label = { Text("上下文上限") },
            supportingText = { Text("单位为 Token。留空自动判断。") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
        )
        ModelToggle("允许 Hermes 读取模型目录", discoverModels, !busy) { discoverModels = it }
        ModelToggle("保存后设为默认模型端点", makeDefault, !busy) { makeDefault = it }
        if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
        issue?.let { ModelFeedback(it, error = true) }
        ModelActions {
            HermesButton("保存", {
                issue = endpointDraftProblem(initial, baseUrl, apiKey, clearSavedKey, contextLengthText)
                if (issue == null && !busy) confirmSave = true
            }, enabled = !busy && name.isNotBlank() && baseUrl.isNotBlank() && model.isNotBlank())
            TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") }
        }
    }

    if (confirmTest) {
        ModelDecision(
            title = "发送测试请求？",
            message = endpointProbeDisclosure(baseUrl, model, apiMode, apiKey.isNotBlank()),
            confirm = "发送测试",
            cancel = "取消测试",
            onDismiss = { confirmTest = false },
            onConfirm = ::sendTest,
        )
    }
    if (confirmSave) {
        ModelDecision(
            title = "保存接口？",
            message =
                buildString {
                    append("${checkedEndpointOrigin(baseUrl)}\n${model.trim()} · ${providerModeLabel(apiMode)}")
                    if (clearSavedKey) {
                        append("\n将清除已保存的密钥。")
                    } else if (apiKey.isNotBlank()) {
                        append("\n将密钥保存到当前 Hermes 实例。")
                    }
                    if (makeDefault) append("\n此接口将成为默认端点。")
                    if (discoverModels) append("\nHermes 可向该接口查询模型目录。")
                    if (checkedEndpointOrigin(baseUrl)?.isHttps == false) append("\n此接口使用明文 HTTP。请确认所在网络可信。")
                },
            confirm = "确认保存",
            onDismiss = { confirmSave = false },
            destructive = clearSavedKey,
            onConfirm = ::save,
        )
    }
}

@Composable
private fun OAuthSessionDialog(
    provider: OAuthProviderStatus,
    session: OAuthStartSession,
    pollResult: OAuthPollResult?,
    busy: Boolean,
    onOpenUrl: (String) -> Boolean,
    onCheck: () -> Unit,
    onSubmit: (String) -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
) {
    var code by remember(session) { mutableStateOf("") }
    var problem by remember(session) { mutableStateOf<String?>(null) }
    val raw = pollResult?.verificationUrl.orEmpty().ifBlank { session.verificationUrl }
    val url = verifiedAuthorizationUrl(raw)
    val terminal = pollResult?.isTerminal() == true
    val interrupted = pollResult?.status == "interrupted"
    val status =
        when {
            terminal || interrupted -> pollResult?.errorMessage ?: "未能完成授权。"
            pollResult?.status == "slow_down" || pollResult?.reason == "slow_down" -> "服务商要求稍后核对。"
            session.flow == "pkce" -> "完成浏览器授权后，粘贴授权码或完整回调地址。"
            session.flow == "cli_login" -> "登录工具由当前实例运行。完成登录后返回此处。"
            else -> "在服务商页面输入设备码，完成后返回此处。"
        }
    ModelEditorPane("登录 ${provider.name}", {
        if (!busy) {
            if (terminal) onClose() else onCancel()
        }
    }) {
        SecureDialogWindowEffect()
        if (!terminal && session.userCode.isNotBlank()) {
            Text("设备码", style = MaterialTheme.typography.labelLarge)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(session.userCode, style = MaterialTheme.typography.headlineMedium)
            }
        }
        ModelFeedback(status, error = terminal || interrupted)
        if (!terminal && raw.isNotBlank()) {
            if (url != null) {
                val host =
                    android.net.Uri
                        .parse(url)
                        .host
                        .orEmpty()
                Text(host, style = MaterialTheme.typography.bodyMedium)
                HermesButton("打开授权页", {
                    problem = if (onOpenUrl(url)) null else "未能打开授权页。请检查浏览器或网络。"
                }, enabled = !busy, leadingIcon = AppIconName.Browser, maxLines = 3)
            } else {
                ModelFeedback("未收到可信的 HTTPS 授权地址。请核对实例。", error = true)
            }
        }
        if (!terminal && !interrupted && session.flow in setOf("pkce", "cli_login")) {
            OutlinedTextField(
                code,
                {
                    code = it
                    problem = null
                },
                Modifier
                    .fillMaxWidth()
                    .semantics { password() }
                    .blockSecretCopyCut(),
                enabled = !busy,
                label = { Text("授权码或回调地址") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            )
            HermesButton(
                "提交授权码",
                {
                    val value = code.trim()
                    code = ""
                    onSubmit(value)
                },
                enabled = !busy && code.isNotBlank(),
                maxLines = 3,
            )
        }
        if (interrupted) TextButton(onClick = onCheck, enabled = !busy) { Text("重新核对状态") }
        if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
        problem?.let { ModelFeedback(it, error = true) }
        TextButton(onClick = if (terminal) onClose else onCancel, enabled = !busy) {
            Text(if (terminal) "关闭" else "取消授权")
        }
    }
}

@Composable
private fun AddCredentialPoolDialog(
    onDismiss: () -> Unit,
    onSave: (provider: String, apiKey: String, label: String?) -> Unit,
) {
    var provider by remember { mutableStateOf("") }
    var apiKey by remember { mutableStateOf("") }
    var label by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    ModelEditorPane("添加密钥", onDismiss) {
        SecureDialogWindowEffect()
        OutlinedTextField(
            provider,
            { provider = it },
            Modifier.fillMaxWidth(),
            label = { Text("服务商标识") },
            placeholder = { Text("openrouter") },
            singleLine = true,
        )
        OutlinedTextField(
            apiKey,
            { apiKey = it },
            Modifier
                .fillMaxWidth()
                .then(if (!showKey) Modifier.semantics { password() } else Modifier)
                .blockSecretCopyCut(active = !showKey),
            label = { Text("API 密钥") },
            singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        )
        ModelToggle("显示密钥", showKey) { showKey = it }
        OutlinedTextField(
            label,
            { label = it },
            Modifier.fillMaxWidth(),
            label = { Text("备注名称（可选）") },
            singleLine = true,
        )
        Text("密钥将保存在当前 Hermes 实例，由这个服务商的密钥池使用。", style = MaterialTheme.typography.bodySmall)
        ModelActions {
            HermesButton(
                "添加",
                {
                    val submittedKey = apiKey.trim()
                    apiKey = ""
                    onSave(provider.trim().lowercase(), submittedKey, label.trim().ifEmpty { null })
                },
                enabled = provider.isNotBlank() && apiKey.isNotBlank(),
            )
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    }
}
