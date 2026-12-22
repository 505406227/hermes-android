package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import okhttp3.HttpUrl

/**
 * Portrait-first Hosted OAuth Connectors management screen:
 * - Browses `connectors.catalog` + `connectors.list` status + `connectors.accounts`
 * - Multi-account OAuth connect/reconnect via Custom Tabs (`launchHostedConnectorAuthTab`) + `connectors.operation.wake`
 * - Account rename (`connectors.accounts.rename`) & confirmed removal (`connectors.accounts.remove`)
 * - Per-tool approval/disable policy (`connectors.tools` + `connectors.policy.get`/`set`) with facet badges.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HostedConnectorsScreen(
    client: HostedConnectorsClient,
    onBack: () -> Unit,
    beforeSend: () -> Unit = {},
    onOpenAuthUrl: ((HttpUrl) -> Boolean)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var catalog by remember { mutableStateOf<List<HostedConnectorCatalogItem>>(emptyList()) }
    var listResult by remember { mutableStateOf<HostedConnectorsListResult?>(null) }
    var accounts by remember { mutableStateOf<List<HostedConnectorAccount>>(emptyList()) }
    var policy by remember { mutableStateOf<HostedConnectorPolicySnapshot?>(null) }

    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<String?>(null) }
    var selectedSlug by remember { mutableStateOf<String?>(null) }
    var toolsListing by remember { mutableStateOf<HostedConnectorToolsListing?>(null) }
    var loadingTools by remember { mutableStateOf(false) }

    var activeOperation by remember { mutableStateOf<HostedConnectionOperation?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    var connectAliasDialogSlug by remember { mutableStateOf<String?>(null) }
    var connectAliasInput by remember { mutableStateOf("") }
    var connectDialogError by remember { mutableStateOf<String?>(null) }

    var renameAccountTarget by remember { mutableStateOf<HostedConnectorAccount?>(null) }
    var renameAliasInput by remember { mutableStateOf("") }
    var renameDialogError by remember { mutableStateOf<String?>(null) }

    var removeAccountTarget by remember { mutableStateOf<HostedConnectorAccount?>(null) }

    val openAuth: (HttpUrl) -> Boolean =
        onOpenAuthUrl ?: { url -> launchHostedConnectorAuthTab(context, url) }

    suspend fun refreshOverview() {
        error = null
        try {
            val status = client.listConnectors(beforeSend = beforeSend)
            listResult = status
            if (!status.available) {
                catalog = emptyList()
                accounts = emptyList()
                policy = null
                return
            }
            val partialErrors = mutableListOf<String>()
            catalog =
                try {
                    client.fetchCatalog(beforeSend)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    partialErrors += resolveHostedConnectorErrorMessage(e, "连接器目录读取失败")
                    catalog
                }
            accounts =
                try {
                    client.listAccounts(beforeSend = beforeSend)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    partialErrors += resolveHostedConnectorErrorMessage(e, "连接账号读取失败")
                    accounts
                }
            policy =
                try {
                    client.fetchPolicy(beforeSend)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    partialErrors += resolveHostedConnectorErrorMessage(e, "权限策略读取失败")
                    policy
                }
            if (partialErrors.isNotEmpty()) error = partialErrors.first()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            error = resolveHostedConnectorErrorMessage(e, "无法加载托管连接器")
        } finally {
            loading = false
        }
    }

    suspend fun refreshTools(
        slug: String,
        force: Boolean = false,
    ) {
        loadingTools = true
        try {
            toolsListing = client.fetchTools(slug = slug, refresh = force, beforeSend = beforeSend)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            error = resolveHostedConnectorErrorMessage(e, "无法读取工具列表")
        } finally {
            loadingTools = false
        }
    }

    LaunchedEffect(client) {
        loading = true
        refreshOverview()
    }

    LaunchedEffect(selectedSlug) {
        val slug = selectedSlug
        if (slug != null) {
            toolsListing = null
            refreshTools(slug, force = false)
        }
    }

    fun startOAuth(
        slug: String,
        reconnect: Boolean = false,
        alias: String? = null,
        connectionId: String? = null,
        onDialogSuccess: () -> Unit = {},
        onDialogError: ((String) -> Unit)? = null,
    ) {
        if (busy) return
        busy = true
        error = null
        notice = null
        scope.launch {
            try {
                val op =
                    client.connect(
                        connectors = listOf(slug),
                        reconnect = reconnect,
                        alias = alias,
                        connectionId = connectionId,
                        beforeSend = beforeSend,
                    )
                activeOperation = activeOperation?.mergeNewer(op) ?: op
                onDialogSuccess()
                val authUrl = op.targets.firstNotNullOfOrNull { it.connectUrl }
                if (authUrl != null) {
                    val launched = openAuth(authUrl)
                    notice = if (launched) "已在浏览器打开授权页，完成后返回点击「同步授权结果」" else "无法打开浏览器，请重试"
                } else {
                    notice = op.note ?: "已更新连接器状态"
                    refreshOverview()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                val msg = resolveHostedConnectorErrorMessage(e, "发起授权失败")
                if (onDialogError != null) onDialogError(msg) else error = msg
            } finally {
                busy = false
            }
        }
    }

    fun applyPolicyChange(
        change: HostedConnectorPolicyChange,
        successMessage: String,
    ) {
        val currentPolicy = policy
        val revision = currentPolicy?.memberRevision?.takeIf(::isValidHostedPolicyRevision)
        if (revision == null) {
            error = "未获取到有效策略版本，请先下拉刷新"
            return
        }
        if (busy) return
        busy = true
        error = null
        notice = null
        scope.launch {
            try {
                val updated = client.setPolicy(change = change, expectedRevision = revision, beforeSend = beforeSend)
                policy = currentPolicy.withUpdatedMemberPolicy(updated.revision, updated.effective)
                notice = successMessage
                refreshOverview()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                error = resolveHostedConnectorErrorMessage(e, "保存连接器权限失败")
            } finally {
                busy = false
            }
        }
    }

    val statusBySlug = remember(listResult) { listResult?.connectors.orEmpty().associateBy { it.connector } }
    val detailSlug = selectedSlug

    ProfileSettingsLayout(
        title = if (detailSlug != null) "连接器 · $detailSlug" else "托管连接器",
        onBack = {
            if (detailSlug != null) {
                selectedSlug = null
                toolsListing = null
            } else {
                onBack()
            }
        },
        refreshing = loading,
        onRefresh = {
            scope.launch {
                loading = true
                refreshOverview()
                if (detailSlug != null) refreshTools(detailSlug, force = true)
            }
        },
    ) {
        if (error != null) SettingsNoticeCard(error.orEmpty(), tone = HermesBadgeTone.Danger)
        if (notice != null) SettingsNoticeCard(notice.orEmpty(), tone = HermesBadgeTone.Success)

        activeOperation?.takeIf { !it.settled }?.let { op ->
            SettingsControlSection("待完成的 OAuth 授权") {
                op.targets.forEach { target ->
                    Text(
                        "${target.name} · ${target.action} · ${target.state}",
                        fontWeight = FontWeight.Medium,
                    )
                    target.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    op.targets.firstNotNullOfOrNull { it.connectUrl }?.let { url ->
                        Button(
                            onClick = {
                                if (!openAuth(url)) {
                                    error = "无法打开系统浏览器进行授权，请检查已安装的浏览器"
                                }
                            },
                        ) { Text("打开浏览器授权") }
                    }
                    FilledTonalButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    client.wakeOperation(op.opId, beforeSend = beforeSend)
                                    val fresh = client.fetchOperationStatus(op.opId, beforeSend = beforeSend)
                                    activeOperation = op.mergeNewer(fresh)
                                    if (fresh.settled) {
                                        notice = "授权已同步完成"
                                    }
                                    refreshOverview()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (e: Exception) {
                                    error = resolveHostedConnectorErrorMessage(e, "同步授权状态失败")
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    ) { Text("同步授权结果") }
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    client.respondToOperation(
                                        opId = op.opId,
                                        settledBy = "interrupt",
                                        beforeSend = beforeSend,
                                    )
                                    activeOperation = null
                                    notice = "已取消本次授权流程"
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (e: Exception) {
                                    activeOperation = null
                                    error = resolveHostedConnectorErrorMessage(e, "已关闭授权提示")
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    ) { Text("取消") }
                }
            }
        }

        if (loading && listResult == null) {
            SettingsProgress()
            return@ProfileSettingsLayout
        }
        if (listResult?.available == false) {
            SettingsNoticeCard("当前服务器或账号未启用托管 OAuth 连接器（需要支持 connectors.* RPC 并完成 Nous 授权）。")
            return@ProfileSettingsLayout
        }

        if (detailSlug != null) {
            val catalogItem = catalog.firstOrNull { it.slug == detailSlug }
            val statusRow = statusBySlug[detailSlug]
            val connectorAccounts = accounts.filter { it.connector == detailSlug && !it.disabled }
            val currentPolicy = policy
            val disabledTools =
                currentPolicy?.effective?.body?.disabledToolsFor(detailSlug)
                    ?: statusRow?.gatewayDisabledTools.orEmpty().toSet()

            SettingsControlSection(catalogItem?.name ?: detailSlug) {
                catalogItem?.description?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("为当前 Agent 启用该连接器", style = MaterialTheme.typography.bodyMedium)
                    val connectorEnabled =
                        statusRow?.enabled
                            ?: (currentPolicy?.effective?.body?.isConnectorAllowed(detailSlug) == true)
                    Switch(
                        checked = connectorEnabled,
                        enabled = !busy && currentPolicy != null,
                        onCheckedChange = { enabled ->
                            applyPolicyChange(
                                HostedConnectorPolicyChange.ToggleConnector(detailSlug, enabled),
                                if (enabled) "已启用 $detailSlug" else "已禁用 $detailSlug",
                            )
                        },
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !busy,
                        onClick = {
                            connectAliasDialogSlug = detailSlug
                            connectAliasInput = ""
                            connectDialogError = null
                        },
                    ) { Text("连接新账号") }
                    OutlinedButton(
                        enabled = !loadingTools,
                        onClick = { scope.launch { refreshTools(detailSlug, force = true) } },
                    ) { Text("刷新工具列表") }
                }
            }

            SettingsControlSection("已连接账号（${connectorAccounts.size}）") {
                if (connectorAccounts.isEmpty()) {
                    Text("尚未连接此应用的账号。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    connectorAccounts.forEach { account ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val title = account.alias?.let { "$it（${account.label}）" } ?: account.label.ifBlank { account.connectionId }
                            Text(title, fontWeight = FontWeight.Medium)
                            Text(
                                buildList {
                                    add(account.status.label)
                                    if (account.active) add("活跃")
                                    account.statusReason?.let(::add)
                                }.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = {
                                        renameAccountTarget = account
                                        renameAliasInput = account.alias.orEmpty()
                                        renameDialogError = null
                                    },
                                ) { Text("重命名") }
                                if (account.status != HostedConnectorAccountStatus.ACTIVE) {
                                    FilledTonalButton(
                                        enabled = !busy,
                                        onClick = {
                                            startOAuth(
                                                slug = detailSlug,
                                                reconnect = true,
                                                connectionId = account.connectionId,
                                            )
                                        },
                                    ) { Text("重新授权") }
                                }
                                TextButton(
                                    enabled = !busy,
                                    onClick = { removeAccountTarget = account },
                                ) { Text("移除", color = MaterialTheme.colorScheme.error) }
                            }
                        }
                    }
                }
            }

            SettingsControlSection("工具权限策略") {
                if (currentPolicy != null) {
                    val layerSummary =
                        currentPolicy.layers.joinToString(" → ") { "${it.kind}:${it.body.mode.label}" }
                    Text(
                        "生效模式：${currentPolicy.effective.body.mode.label}" +
                            if (layerSummary.isNotBlank()) "（$layerSummary）" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (loadingTools) {
                    SettingsProgress()
                } else {
                    val tools = toolsListing?.tools.orEmpty()
                    if (tools.isEmpty()) {
                        Text("暂无工具记录（连接账号后可查看并按工具细粒度控制）。", style = MaterialTheme.typography.bodySmall)
                    } else {
                        val destructiveSlugs =
                            tools
                                .filter { it.facet == HostedConnectorToolFacet.DESTRUCTIVE }
                                .map { it.slug }
                        if (destructiveSlugs.isNotEmpty() && currentPolicy != null) {
                            OutlinedButton(
                                enabled = !busy,
                                onClick = {
                                    val nextDisabled = (disabledTools + destructiveSlugs).toList()
                                    applyPolicyChange(
                                        HostedConnectorPolicyChange.SetDisabledTools(detailSlug, nextDisabled),
                                        "已禁用全部高危破坏性工具",
                                    )
                                },
                            ) { Text("一键禁用全部高危破坏性工具") }
                        }
                        tools.forEach { tool ->
                            val enabled = tool.slug !in disabledTools
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("${tool.name} · ${tool.facet.label}", fontWeight = FontWeight.Medium)
                                    if (tool.description.isNotBlank()) {
                                        Text(
                                            tool.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Switch(
                                    checked = enabled,
                                    enabled = !busy && currentPolicy != null,
                                    onCheckedChange = { allow ->
                                        val nextDisabled =
                                            if (allow) disabledTools - tool.slug else disabledTools + tool.slug
                                        applyPolicyChange(
                                            HostedConnectorPolicyChange.SetDisabledTools(detailSlug, nextDisabled.toList()),
                                            if (allow) "已允许工具 ${tool.name}" else "已禁用工具 ${tool.name}",
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
            return@ProfileSettingsLayout
        }

        SettingsControlSection("搜索与筛选") {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                label = { Text("搜索连接器名称、标识或用途") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val categories = remember(catalog) { catalog.map { it.category }.filter(String::isNotBlank).distinct().sorted() }
            if (categories.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = selectedCategory == null,
                        onClick = { selectedCategory = null },
                        label = { Text("全部") },
                    )
                    categories.forEach { category ->
                        FilterChip(
                            selected = selectedCategory == category,
                            onClick = { selectedCategory = if (selectedCategory == category) null else category },
                            label = { Text(category) },
                        )
                    }
                }
            }
        }

        val queryLower = searchQuery.trim().lowercase()
        val items =
            remember(catalog, statusBySlug, queryLower, selectedCategory) {
                val merged =
                    if (catalog.isNotEmpty()) {
                        catalog
                    } else {
                        statusBySlug.keys.sorted().map { slug ->
                            HostedConnectorCatalogItem(slug = slug, name = slug, description = "", category = "")
                        }
                    }
                merged.filter { item ->
                    (selectedCategory == null || item.category == selectedCategory) &&
                        (
                            queryLower.isEmpty() ||
                                item.slug.lowercase().contains(queryLower) ||
                                item.name.lowercase().contains(queryLower) ||
                                item.description.lowercase().contains(queryLower)
                        )
                }
            }

        if (items.isEmpty()) {
            SettingsNoticeCard("未找到匹配的托管连接器。")
        } else {
            items.forEach { item ->
                val row = statusBySlug[item.slug]
                val accountCount = accounts.count { it.connector == item.slug && !it.disabled }
                SettingsControlSection(item.name) {
                    if (item.description.isNotBlank()) {
                        Text(item.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text(
                        buildList {
                            if (item.category.isNotBlank()) add(item.category)
                            add(if (row?.connected == true || accountCount > 0) "已连接 $accountCount 个账号" else "未连接")
                            if (row?.enabled == true) add("已启用")
                        }.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { selectedSlug = item.slug }) { Text("管理账号与策略") }
                        if (accountCount == 0) {
                            OutlinedButton(
                                enabled = !busy,
                                onClick = { startOAuth(item.slug) },
                            ) { Text("连接") }
                        }
                    }
                }
            }
        }
    }

    connectAliasDialogSlug?.let { slug ->
        val aliasTrimmed = connectAliasInput.trim()
        val aliasValid = aliasTrimmed.isEmpty() || isValidHostedConnectorAlias(aliasTrimmed)
        AlertDialog(
            onDismissRequest = { if (!busy) connectAliasDialogSlug = null },
            title = { Text("连接 $slug 账号") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("可为多账号设置别名（小写字母、数字、短横线），留空则使用默认账号名。")
                    OutlinedTextField(
                        value = connectAliasInput,
                        onValueChange = {
                            connectAliasInput = it
                            connectDialogError = null
                        },
                        label = { Text("账号别名（可选）") },
                        singleLine = true,
                        isError = !aliasValid || connectDialogError != null,
                    )
                    if (!aliasValid) {
                        Text("仅支持小写字母、数字和短横线（1-32 位）", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    connectDialogError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && aliasValid,
                    onClick = {
                        startOAuth(
                            slug = slug,
                            alias = aliasTrimmed.takeIf { it.isNotEmpty() },
                            onDialogSuccess = { connectAliasDialogSlug = null },
                            onDialogError = { connectDialogError = it },
                        )
                    },
                ) { Text("前往授权") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { connectAliasDialogSlug = null }) { Text("取消") }
            },
        )
    }

    renameAccountTarget?.let { account ->
        val aliasTrimmed = renameAliasInput.trim()
        val valid = isValidHostedConnectorAlias(aliasTrimmed)
        AlertDialog(
            onDismissRequest = { if (!busy) renameAccountTarget = null },
            title = { Text("重命名连接账号") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = renameAliasInput,
                        onValueChange = {
                            renameAliasInput = it
                            renameDialogError = null
                        },
                        label = { Text("新别名（如 work、personal）") },
                        singleLine = true,
                        isError = aliasTrimmed.isNotEmpty() && !valid || renameDialogError != null,
                    )
                    renameDialogError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && valid,
                    onClick = {
                        busy = true
                        renameDialogError = null
                        scope.launch {
                            try {
                                client.renameAccount(account.connectionId, aliasTrimmed, beforeSend)
                                renameAccountTarget = null
                                notice = "已更新账号别名为 $aliasTrimmed"
                                refreshOverview()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                renameDialogError = resolveHostedConnectorErrorMessage(e, "重命名失败")
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { renameAccountTarget = null }) { Text("取消") }
            },
        )
    }

    removeAccountTarget?.let { account ->
        AlertDialog(
            onDismissRequest = { if (!busy) removeAccountTarget = null },
            title = { Text("移除托管连接账号？") },
            text = { Text("将断开 ${account.alias ?: account.label}（${account.connector}）的 OAuth 授权，Agent 将无法再调用该账号下的工具。") },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        val id = account.connectionId
                        removeAccountTarget = null
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                client.removeAccount(id, beforeSend)
                                notice = "已移除连接账号"
                                refreshOverview()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (e: Exception) {
                                error = resolveHostedConnectorErrorMessage(e, "移除失败")
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("确认移除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { removeAccountTarget = null }) { Text("取消") }
            },
        )
    }
}
