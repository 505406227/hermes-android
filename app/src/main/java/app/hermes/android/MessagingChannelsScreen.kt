package app.hermes.android

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private enum class ChannelFilterTab(
    val label: String,
) {
    ALL("全部渠道"),
    ENABLED("已启用"),
    BUNDLED("内置渠道"),
    CATALOG("插件目录"),
    PAIRING_RELAY("配对与中继"),
}

/**
 * Full Messaging Channels Management Screen (Section P):
 * - Bundled platforms CRUD (Telegram, Discord, Slack, WhatsApp, Email, Webhook, Signal, Matrix, etc.)
 * - Catalog one-tap install (Feishu, WeChat `weixin`, WeCom, DingTalk, QQ Bot, etc.)
 * - Native Telegram Quick Setup & WhatsApp QR Onboarding sheets
 * - Team Gateway Relay Linking & User Pairing Approve/Revoke
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MessagingChannelsScreen(
    client: MessagingChannelsClient,
    profile: String? = null,
    onBack: () -> Unit,
    beforeWrite: () -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()
    ProtectSetupSecrets(active = true)
    SecureDialogWindowEffect()
    val saveScopeKey = "${client.scopeKey.length}:${client.scopeKey}|${profile.orEmpty()}"
    var lastClientRef by remember { mutableStateOf(client) }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedTabName by rememberSaveable { mutableStateOf(ChannelFilterTab.ALL.name) }
    var selectedPlatformId by rememberSaveable(saveScopeKey) { mutableStateOf<String?>(null) }
    var showTelegramQuickSetup by rememberSaveable(saveScopeKey) { mutableStateOf(false) }
    var showWhatsAppQuickSetup by rememberSaveable(saveScopeKey) { mutableStateOf(false) }
    var telegramPendingApplyIds by rememberSaveable(saveScopeKey, stateSaver = pendingPairingIdsSaver) { mutableStateOf(emptySet()) }
    var whatsAppPendingApplyIds by rememberSaveable(saveScopeKey, stateSaver = pendingPairingIdsSaver) { mutableStateOf(emptySet()) }
    var manualPlatform by rememberSaveable(saveScopeKey) { mutableStateOf("telegram") }
    var manualCode by rememberSaveable(saveScopeKey) { mutableStateOf("") }
    LaunchedEffect(client) {
        if (lastClientRef !== client) {
            lastClientRef = client
            selectedPlatformId = null
            showTelegramQuickSetup = false
            showWhatsAppQuickSetup = false
            manualPlatform = "telegram"
            manualCode = ""
        }
    }
    val clientMatchesActive = lastClientRef === client

    key(client, profile) {
        MessagingChannelsScreenContent(
            client = client,
            profile = profile,
            onBack = onBack,
            beforeWrite = beforeWrite,
            query = query,
            onQueryChange = { query = it },
            selectedTabName = selectedTabName,
            onSelectedTabNameChange = { selectedTabName = it },
            selectedPlatformId = if (clientMatchesActive) selectedPlatformId else null,
            onSelectedPlatformIdChange = { selectedPlatformId = it },
            showTelegramQuickSetup = clientMatchesActive && showTelegramQuickSetup,
            onShowTelegramQuickSetupChange = { showTelegramQuickSetup = it },
            showWhatsAppQuickSetup = clientMatchesActive && showWhatsAppQuickSetup,
            onShowWhatsAppQuickSetupChange = { showWhatsAppQuickSetup = it },
            telegramPendingApplyIds = telegramPendingApplyIds,
            onTelegramPendingApplyIdsChange = { telegramPendingApplyIds = it },
            whatsAppPendingApplyIds = whatsAppPendingApplyIds,
            onWhatsAppPendingApplyIdsChange = { whatsAppPendingApplyIds = it },
            manualPlatform = if (clientMatchesActive) manualPlatform else "telegram",
            onManualPlatformChange = { manualPlatform = it },
            manualCode = if (clientMatchesActive) manualCode else "",
            onManualCodeChange = { manualCode = it },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MessagingChannelsScreenContent(
    client: MessagingChannelsClient,
    profile: String?,
    onBack: () -> Unit,
    beforeWrite: () -> Unit,
    query: String,
    onQueryChange: (String) -> Unit,
    selectedTabName: String,
    onSelectedTabNameChange: (String) -> Unit,
    selectedPlatformId: String?,
    onSelectedPlatformIdChange: (String?) -> Unit,
    showTelegramQuickSetup: Boolean,
    onShowTelegramQuickSetupChange: (Boolean) -> Unit,
    showWhatsAppQuickSetup: Boolean,
    onShowWhatsAppQuickSetupChange: (Boolean) -> Unit,
    telegramPendingApplyIds: Set<String>,
    onTelegramPendingApplyIdsChange: (Set<String>) -> Unit,
    whatsAppPendingApplyIds: Set<String>,
    onWhatsAppPendingApplyIdsChange: (Set<String>) -> Unit,
    manualPlatform: String,
    onManualPlatformChange: (String) -> Unit,
    manualCode: String,
    onManualCodeChange: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<MessagingPlatformsSnapshot?>(null) }
    var pairing by remember { mutableStateOf<PairingSnapshot?>(null) }
    var pairingError by remember { mutableStateOf<String?>(null) }
    var relay by remember { mutableStateOf<RelayLinksSnapshot?>(null) }
    var relayError by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var banner by remember { mutableStateOf<String?>(null) }
    var installingCatalogName by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableIntStateOf(0) }

    val selectedTab = ChannelFilterTab.entries.firstOrNull { it.name == selectedTabName } ?: ChannelFilterTab.ALL

    suspend fun reloadAll() {
        refreshing = true
        error = null
        try {
            snapshot = client.getPlatforms(profile)
            try {
                pairing = client.getPairing(profile)
                pairingError = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                pairingError = failure.message ?: "无法读取配对列表"
            }
            try {
                relay = client.getRelayLinks()
                relayError = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                relayError = failure.message ?: "无法读取中继绑定状态"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取消息渠道配置"
        } finally {
            refreshing = false
        }
    }

    LaunchedEffect(client, profile, revision) {
        reloadAll()
    }

    // Stat-cheap signature polling matching upstream Desktop/Dashboard behavior.
    LaunchedEffect(client, profile, snapshot?.signature) {
        val currentSig = snapshot?.signature?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
        var nextDelayMs = 8_000L
        while (isActive) {
            delay(nextDelayMs)
            val nextSig =
                try {
                    client.getPlatformsSignature(profile)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    nextDelayMs = resolveOnboardingPollRetryDelayMs(failure, defaultMs = 8_000L)
                    continue
                }
            nextDelayMs = 8_000L
            if (nextSig.isNotBlank() && nextSig != currentSig) {
                revision++
                break
            }
        }
    }

    val editingPlatform = selectedPlatformId?.let { id -> snapshot?.platforms?.firstOrNull { it.id == id } }
    if (editingPlatform != null) {
        MessagingPlatformDetailScreen(
            client = client,
            platform = editingPlatform,
            profile = profile,
            beforeWrite = beforeWrite,
            onBack = { onSelectedPlatformIdChange(null) },
            onOpenTelegramQuickSetup = { onShowTelegramQuickSetupChange(true) },
            onOpenWhatsAppQuickSetup = { onShowWhatsAppQuickSetupChange(true) },
            onUpdated = { message ->
                banner = message
                revision++
            },
        )
    } else {
        val pendingPairingCount = pairing?.pending?.size ?: 0

        ProfileSettingsLayout(
            title = "消息渠道",
            onBack = onBack,
            refreshing = refreshing,
            onRefresh = { revision++ },
        ) {
            banner?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }

            // Quick Setup bar
            SettingsSectionHeader("快速向导")
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HermesButton(
                    text = "Telegram 快速配置",
                    leadingIcon = AppIconName.Sparkle,
                    style = HermesButtonStyle.Primary,
                    onClick = { onShowTelegramQuickSetupChange(true) },
                    modifier = Modifier.testTag("channels-telegram-quick-setup"),
                )
                HermesButton(
                    text = "WhatsApp 扫码绑定",
                    leadingIcon = AppIconName.Share,
                    style = HermesButtonStyle.Tonal,
                    onClick = { onShowWhatsAppQuickSetupChange(true) },
                    modifier = Modifier.testTag("channels-whatsapp-quick-setup"),
                )
            }

            val searchFocus = LocalFocusManager.current
            CatalogSearchBar(
                query = query,
                onQueryChange = onQueryChange,
                placeholder = "搜索 Telegram、飞书、微信、Discord、邮件...",
                inputModifier = Modifier.testTag("channels-search"),
                onSearch = { searchFocus.clearFocus() },
            )

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ChannelFilterTab.entries.forEach { tab ->
                    val count =
                        when (tab) {
                            ChannelFilterTab.ALL -> (snapshot?.platforms?.size ?: 0) + (snapshot?.availableCatalog?.size ?: 0)
                            ChannelFilterTab.ENABLED -> snapshot?.platforms?.count { it.enabled } ?: 0
                            ChannelFilterTab.BUNDLED -> snapshot?.platforms?.size ?: 0
                            ChannelFilterTab.CATALOG -> snapshot?.availableCatalog?.size ?: 0
                            ChannelFilterTab.PAIRING_RELAY -> pendingPairingCount
                        }.takeIf { it > 0 }
                    HermesFilterChip(
                        label = tab.label,
                        selected = tab == selectedTab,
                        count = count,
                        onClick = { onSelectedTabNameChange(tab.name) },
                    )
                }
            }

            val current = snapshot
            if (current == null && refreshing) {
                HermesShimmerList(count = 4, lines = 2)
                return@ProfileSettingsLayout
            }

            if (selectedTab == ChannelFilterTab.PAIRING_RELAY) {
                MessagingPairingAndRelaySection(
                    client = client,
                    profile = profile,
                    pairing = pairing,
                    pairingError = pairingError,
                    relay = relay,
                    relayError = relayError,
                    manualPlatform = manualPlatform,
                    onManualPlatformChange = onManualPlatformChange,
                    manualCode = manualCode,
                    onManualCodeChange = onManualCodeChange,
                    onChanged = { msg ->
                        banner = msg
                        revision++
                    },
                    onError = { error = it },
                    beforeWrite = beforeWrite,
                )
                return@ProfileSettingsLayout
            }

            val q = query.trim()
            val platforms =
                current?.platforms.orEmpty().filter { item ->
                    val matchesTab =
                        when (selectedTab) {
                            ChannelFilterTab.ENABLED -> item.enabled
                            ChannelFilterTab.CATALOG -> false
                            else -> true
                        }
                    val matchesQuery =
                        q.isEmpty() ||
                            item.id.contains(q, true) ||
                            item.name.contains(q, true) ||
                            item.displayTitle.contains(q, true) ||
                            item.description.contains(q, true)
                    matchesTab && matchesQuery
                }

            if (platforms.isNotEmpty()) {
                SettingsSectionHeader("已安装与内置渠道 (${platforms.size})")
                SettingsSegmentedGroup {
                    platforms.forEachIndexed { index, item ->
                        val (badgeText, badgeTone) = channelStateBadge(item)
                        HermesListRow(
                            title = item.displayTitle,
                            subtitle =
                                listOfNotNull(
                                    if (item.relayFronted) "团队网关共享 Bot" else null,
                                    item.errorMessage?.takeIf(String::isNotBlank),
                                    item.description.takeIf(String::isNotBlank),
                                ).joinToString(" · ").ifBlank { null },
                            modifier = Modifier.hermesSegmentedCard(index, platforms.size).testTag("channel-row-${item.id}"),
                            icon = if (item.id == "email") AppIconName.Inbox else AppIconName.Cloud,
                            trailingContent = {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    HermesTonalBadge(text = badgeText, tone = badgeTone, tabular = false)
                                    AppIcon(AppIconName.ChevronRight, size = 16.dp)
                                }
                            },
                            onClick = { onSelectedPlatformIdChange(item.id) },
                        )
                    }
                }
            }

            val catalogItems =
                current?.availableCatalog.orEmpty().filter { item ->
                    val matchesTab = selectedTab in setOf(ChannelFilterTab.ALL, ChannelFilterTab.CATALOG)
                    val matchesQuery =
                        q.isEmpty() ||
                            item.name.contains(q, true) ||
                            item.title.contains(q, true) ||
                            item.displayTitle.contains(q, true) ||
                            item.summary.contains(q, true)
                    matchesTab && matchesQuery
                }

            if (catalogItems.isNotEmpty()) {
                SettingsSectionHeader("可扩展渠道插件（飞书 / 微信 / 企业微信 / 钉钉等）")
                SettingsSegmentedGroup {
                    catalogItems.forEachIndexed { index, item ->
                        val installing = installingCatalogName == item.name
                        HermesListRow(
                            title = item.displayTitle,
                            subtitle =
                                listOfNotNull(
                                    item.summary.takeIf(String::isNotBlank),
                                    if (!item.canInstall) item.blockedReason.ifBlank { "当前服务端禁用了自动安装：${item.installCommand}" } else null,
                                ).joinToString("\n").ifBlank { null },
                            modifier = Modifier.hermesSegmentedCard(index, catalogItems.size).testTag("catalog-row-${item.name}"),
                            icon = AppIconName.Download,
                            trailingContent = {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (item.badge.isNotBlank()) {
                                        HermesTonalBadge(
                                            text = if (item.badge == "official") "官方" else "已验证",
                                            tone = HermesBadgeTone.Secondary,
                                            tabular = false,
                                        )
                                    }
                                    HermesButton(
                                        text = if (installing) "安装中" else "安装",
                                        style = HermesButtonStyle.Tonal,
                                        enabled = item.canInstall && installingCatalogName == null,
                                        onClick = {
                                            if (!item.canInstall || installingCatalogName != null) return@HermesButton
                                            installingCatalogName = item.name
                                            error = null
                                            scope.launch {
                                                try {
                                                    beforeWrite()
                                                    if (!isActive) return@launch
                                                    val res = client.installCatalogPlatform(item.name, profile)
                                                    if (!isActive) return@launch
                                                    if (res.ok) {
                                                        banner =
                                                            if (res.restartRequired) {
                                                                "已安装 ${item.displayTitle}，重启 Hermes 后即可配置"
                                                            } else {
                                                                "已安装并启用 ${item.displayTitle}"
                                                            }
                                                        revision++
                                                    } else {
                                                        error = res.detail ?: res.reason ?: "安装失败：${res.installCommand.orEmpty()}"
                                                    }
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (failure: Exception) {
                                                    if (isActive) error = failure.message ?: "安装渠道插件失败"
                                                } finally {
                                                    if (isActive) installingCatalogName = null
                                                }
                                            }
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    if (showTelegramQuickSetup) {
        TelegramQuickSetupSheet(
            client = client,
            profile = profile,
            beforeWrite = beforeWrite,
            pendingApplyPairingIds = telegramPendingApplyIds,
            onPendingApplyPairingIdsChange = onTelegramPendingApplyIdsChange,
            onDismiss = { onShowTelegramQuickSetupChange(false) },
            onCompleted = {
                banner = "Telegram 快速配置已完成"
                revision++
            },
        )
    }
    if (showWhatsAppQuickSetup) {
        WhatsAppQuickSetupSheet(
            client = client,
            profile = profile,
            beforeWrite = beforeWrite,
            pendingApplyPairingIds = whatsAppPendingApplyIds,
            onPendingApplyPairingIdsChange = onWhatsAppPendingApplyIdsChange,
            onDismiss = { onShowWhatsAppQuickSetupChange(false) },
            onCompleted = {
                banner = "WhatsApp 扫码绑定已完成"
                revision++
            },
        )
    }
}

private fun channelStateBadge(item: MessagingPlatformItem): Pair<String, HermesBadgeTone> =
    when {
        item.disabledByRelay -> "团队网关" to HermesBadgeTone.Secondary
        item.state == "connected" -> "已连接" to HermesBadgeTone.Success
        item.state == "shared" -> "共享监听" to HermesBadgeTone.Secondary
        item.state == "retrying" || item.state == "connecting" -> "连接中" to HermesBadgeTone.Waiting
        item.state == "pending_restart" -> "待重启" to HermesBadgeTone.Warning
        item.state == "startup_failed" || item.state == "error" -> "启动失败" to HermesBadgeTone.Danger
        item.state == "unavailable" -> "暂不可用" to HermesBadgeTone.Warning
        item.state == "gateway_stopped" -> "网关未运行" to HermesBadgeTone.Neutral
        item.state == "disabled" || !item.enabled -> "已停用" to HermesBadgeTone.Neutral
        item.state == "not_configured" || !item.configured -> "待配置" to HermesBadgeTone.Warning
        else -> "未连接" to HermesBadgeTone.Neutral
    }

internal fun formatMessagingLiveOutcome(
    label: String,
    hotServed: Boolean,
    liveState: String?,
    liveDetail: String?,
): String {
    val detailSuffix = liveDetail?.takeIf(String::isNotBlank)?.let { "（$it）" }.orEmpty()
    return when (liveState?.trim()?.lowercase()) {
        "connected" -> "$label 配置已保存并已连接生效$detailSuffix"
        "disabled" -> "$label 已停用并生效$detailSuffix"
        "connecting" -> "$label 配置已保存，网关正在连接中，请稍后刷新核对$detailSuffix"
        "retrying" -> "$label 配置已保存，网关正在重试连接$detailSuffix"
        "not_configured" -> "$label 配置已保存，但尚缺少必要配置，暂未启动$detailSuffix"
        "shared" -> "$label 配置已保存，当前由共享监听承载$detailSuffix"
        "unavailable" -> "$label 配置已保存，但实时应用暂不可用$detailSuffix"
        null, "" ->
            if (hotServed) {
                "$label 配置已保存，已通知网关热加载，请刷新核对实际运行状态$detailSuffix"
            } else {
                "$label 配置已保存，请重启网关或刷新核对实际运行状态$detailSuffix"
            }
        else -> "$label 配置已保存（运行状态：$liveState）$detailSuffix"
    }
}

internal fun computeMessagingChannelEnvDiff(
    fields: List<MessagingEnvField>,
    initialValues: Map<String, String>,
    draftValues: Map<String, String>,
    dirtyKeys: Set<String>,
    clearedKeys: Set<String>,
): Pair<Map<String, String>, List<String>> {
    val envUpdates = LinkedHashMap<String, String>()
    val clearList = ArrayList<String>()
    val allKeys = (fields.map { it.key } + draftValues.keys + clearedKeys).distinct()
    for (key in allKeys) {
        if (key in clearedKeys) {
            clearList.add(key)
            continue
        }
        if (key !in dirtyKeys) continue
        val initial = initialValues[key].orEmpty()
        val current = draftValues[key].orEmpty()
        if (current == initial || current.isBlank()) continue
        envUpdates[key] = current
    }
    return envUpdates to clearList
}

internal fun hasMessagingChannelChanges(
    envUpdates: Map<String, String>,
    clearList: List<String>,
    sentEnabled: Boolean?,
): Boolean = envUpdates.isNotEmpty() || clearList.isNotEmpty() || sentEnabled != null

internal fun resolveMessagingChannelEnabledPatch(
    enabledDirty: Boolean,
    enabled: Boolean,
): Boolean? = if (enabledDirty) enabled else null

internal data class MessagingChannelRefreshMerge(
    val nextInitialValues: Map<String, String>,
    val nextDraftValues: Map<String, String>,
    val conflictKeys: Set<String>,
)

internal fun mergeRefreshedMessagingChannelValues(
    fields: List<MessagingEnvField>,
    previousInitial: Map<String, String>,
    currentDraft: Map<String, String>,
    dirtyKeys: Set<String>,
    clearedKeys: Set<String>,
): MessagingChannelRefreshMerge {
    val nextInitial = LinkedHashMap<String, String>()
    val nextDraft = LinkedHashMap<String, String>()
    val conflicts = LinkedHashSet<String>()
    for (field in fields) {
        val remote = if (field.isList && field.value != null) field.value else ""
        val prev = previousInitial[field.key].orEmpty()
        nextInitial[field.key] = remote
        val touched = field.key in dirtyKeys || field.key in clearedKeys
        if (touched) {
            nextDraft[field.key] = currentDraft[field.key].orEmpty()
            val userDraftDiffersFromRemote =
                field.key in clearedKeys || currentDraft[field.key].orEmpty() != remote
            if (remote != prev && userDraftDiffersFromRemote) {
                conflicts.add(field.key)
            }
        } else {
            nextDraft[field.key] = remote
        }
    }
    return MessagingChannelRefreshMerge(
        nextInitialValues = nextInitial,
        nextDraftValues = nextDraft,
        conflictKeys = conflicts,
    )
}

@Composable
private fun MessagingPlatformDetailScreen(
    client: MessagingChannelsClient,
    platform: MessagingPlatformItem,
    profile: String?,
    onBack: () -> Unit,
    onOpenTelegramQuickSetup: () -> Unit,
    onOpenWhatsAppQuickSetup: () -> Unit,
    onUpdated: (String) -> Unit,
    beforeWrite: () -> Unit = {},
) {
    key(client, profile, platform.id) {
        MessagingPlatformDetailScreenContent(
            client = client,
            platform = platform,
            profile = profile,
            onBack = onBack,
            onOpenTelegramQuickSetup = onOpenTelegramQuickSetup,
            onOpenWhatsAppQuickSetup = onOpenWhatsAppQuickSetup,
            onUpdated = onUpdated,
            beforeWrite = beforeWrite,
        )
    }
}

@Composable
private fun MessagingPlatformDetailScreenContent(
    client: MessagingChannelsClient,
    platform: MessagingPlatformItem,
    profile: String?,
    onBack: () -> Unit,
    onOpenTelegramQuickSetup: () -> Unit,
    onOpenWhatsAppQuickSetup: () -> Unit,
    onUpdated: (String) -> Unit,
    beforeWrite: () -> Unit = {},
) {
    ProtectSetupSecrets(active = true)
    SecureDialogWindowEffect()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(platform.enabled) }
    var lastRemoteEnabled by remember { mutableStateOf(platform.enabled) }
    var enabledDirty by remember { mutableStateOf(false) }
    var enabledConflict by remember { mutableStateOf(false) }
    val initialValues =
        remember {
            mutableStateMapOf<String, String>().apply {
                platform.envVars.forEach { field ->
                    put(field.key, if (field.isList && field.value != null) field.value else "")
                }
            }
        }
    val draftValues =
        remember {
            mutableStateMapOf<String, String>().apply {
                platform.envVars.forEach { field ->
                    // Never populate secret fields with redacted preview strings!
                    if (field.isList && field.value != null) {
                        put(field.key, field.value)
                    } else {
                        put(field.key, "")
                    }
                }
            }
        }
    val dirtyKeys = remember { mutableStateMapOf<String, Boolean>() }
    val clearedKeys = remember { mutableStateMapOf<String, Boolean>() }
    var conflictKeys by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(platform.id, platform.envVars) {
        val merged =
            mergeRefreshedMessagingChannelValues(
                fields = platform.envVars,
                previousInitial = initialValues.toMap(),
                currentDraft = draftValues.toMap(),
                dirtyKeys = dirtyKeys.filterValues { it }.keys,
                clearedKeys = clearedKeys.filterValues { it }.keys,
            )
        initialValues.clear()
        initialValues.putAll(merged.nextInitialValues)
        draftValues.clear()
        draftValues.putAll(merged.nextDraftValues)
        conflictKeys = conflictKeys + merged.conflictKeys
    }
    LaunchedEffect(platform.id, platform.enabled) {
        if (!enabledDirty) {
            enabled = platform.enabled
            enabledConflict = false
        } else if (platform.enabled != lastRemoteEnabled && platform.enabled != enabled) {
            enabledConflict = true
        }
        lastRemoteEnabled = platform.enabled
    }
    var showAdvanced by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var testResult by remember { mutableStateOf<MessagingPlatformTestResult?>(null) }
    var saveFeedback by remember { mutableStateOf<String?>(null) }

    fun saveChannelConfig() {
        if (busy) return
        val (envUpdates, clearList) =
            computeMessagingChannelEnvDiff(
                fields = platform.envVars,
                initialValues = initialValues.toMap(),
                draftValues = draftValues.toMap(),
                dirtyKeys = dirtyKeys.filterValues { it }.keys,
                clearedKeys = clearedKeys.filterValues { it }.keys,
            )
        // Upstream messaging.py:1161-62 mutates enabled whenever non-null; omit it unless the switch was toggled.
        val sentEnabled = resolveMessagingChannelEnabledPatch(enabledDirty = enabledDirty, enabled = enabled)
        // Upstream messaging.py:1175 triggers online apply on any PUT; skip outbound call on no-op edits.
        if (!hasMessagingChannelChanges(envUpdates, clearList, sentEnabled)) {
            saveFeedback = "未检测到需要保存的更改。"
            error = null
            return
        }
        busy = true
        error = null
        saveFeedback = null
        scope.launch {
            try {
                beforeWrite()
                if (!isActive) return@launch
                val res =
                    client.updatePlatform(
                        platformId = platform.id,
                        enabled = sentEnabled,
                        envUpdates = envUpdates,
                        clearEnvKeys = clearList,
                        profile = profile,
                    )
                if (!isActive) return@launch
                if (!res.ok || res.platform != platform.id) {
                    error = "服务端未返回明确保存确认，当前草稿已保留，请刷新核对。"
                    return@launch
                }
                val msg =
                    formatMessagingLiveOutcome(
                        label = platform.displayTitle,
                        hotServed = res.hotServed,
                        liveState = res.liveState,
                        liveDetail = res.liveDetail,
                    )
                envUpdates.forEach { (key, value) -> initialValues[key] = value }
                clearList.forEach { key ->
                    initialValues[key] = ""
                    draftValues[key] = ""
                }
                dirtyKeys.clear()
                clearedKeys.clear()
                conflictKeys = emptySet()
                if (sentEnabled != null) {
                    lastRemoteEnabled = sentEnabled
                    enabledDirty = false
                    enabledConflict = false
                }
                platform.envVars.forEach { field ->
                    if (field.isPassword) {
                        draftValues[field.key] = ""
                        initialValues[field.key] = ""
                    }
                }
                saveFeedback = msg
                onUpdated(msg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (isActive) error = failure.message ?: "保存渠道配置失败"
            } finally {
                if (isActive) busy = false
            }
        }
    }

    ProfileSettingsLayout(
        title = platform.displayTitle,
        onBack = onBack,
        backEnabled = !busy,
    ) {
        val (badgeText, badgeTone) = channelStateBadge(platform)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HermesTonalBadge(text = badgeText, tone = badgeTone, tabular = false)
            platform.ingressUrl?.let { url ->
                Text(url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        platform.errorMessage?.let { SettingsNoticeCard("最近错误：$it", tone = HermesBadgeTone.Danger) }
        if (conflictKeys.isNotEmpty() || enabledConflict) {
            val conflictLabels =
                buildList {
                    if (enabledConflict) add("启用开关")
                    platform.envVars
                        .filter { it.key in conflictKeys }
                        .forEach { add(it.prompt.ifBlank { it.key }) }
                }.joinToString("、")
            SettingsNoticeCard(
                text = "远端配置已更新（涉及：$conflictLabels）。未编辑项已同步远端值，当前草稿已保留；请采用远端值或确认覆盖后再保存。",
                tone = HermesBadgeTone.Warning,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (enabledConflict) {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            enabled = lastRemoteEnabled
                            enabledDirty = false
                            enabledConflict = false
                        },
                    ) {
                        Text("启用开关采用远端")
                    }
                }
                if (conflictKeys.isNotEmpty()) {
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            conflictKeys.forEach { key ->
                                draftValues[key] = initialValues[key].orEmpty()
                                dirtyKeys.remove(key)
                                clearedKeys.remove(key)
                            }
                            conflictKeys = emptySet()
                        },
                    ) {
                        Text("全部采用远端值")
                    }
                }
            }
        }
        saveFeedback?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Success) }
        error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Danger) }
        testResult?.let { result ->
            val tone =
                when {
                    result.needsAuthorizationWarning -> HermesBadgeTone.Warning
                    result.ok -> HermesBadgeTone.Success
                    else -> HermesBadgeTone.Danger
                }
            SettingsNoticeCard(
                text =
                    buildString {
                        result.authPosture?.let { append("[${it.label}] ") }
                        append(result.message)
                    },
                tone = tone,
            )
        }
        if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))

        if (platform.id == "telegram") {
            HermesButton(
                text = "使用 Telegram 扫码 / 深链接快速配置",
                leadingIcon = AppIconName.Sparkle,
                onClick = onOpenTelegramQuickSetup,
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (platform.id == "whatsapp") {
            HermesButton(
                text = "使用 WhatsApp 扫码绑定向导",
                leadingIcon = AppIconName.Share,
                onClick = onOpenWhatsAppQuickSetup,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        HermesListRow(
            title = "启用 ${platform.displayTitle}",
            subtitle = if (platform.relayExclusive) "团队网关独占该渠道，开启直连可能与中继冲突" else "保存后将尝试自动通知网关热加载",
            modifier = Modifier.hermesSegmentedCard(0, 1),
            trailingContent = {
                Switch(
                    checked = enabled,
                    onCheckedChange = null,
                    enabled = !busy,
                    colors = hermesSwitchColors(LocalPalette.current),
                )
            },
            enabled = !busy,
            onClick = {
                enabled = !enabled
                enabledDirty = enabled != lastRemoteEnabled
                if (!enabledDirty) enabledConflict = false
            },
        )

        val primaryFields = platform.envVars.filterNot { it.advanced }
        val advancedFields = platform.envVars.filter { it.advanced }

        val onFieldValueChange: (String, String) -> Unit = { key, next ->
            draftValues[key] = next
            dirtyKeys[key] = true
            if (next.isNotBlank()) clearedKeys.remove(key)
        }
        val onFieldToggleClear: (String) -> Unit = { key ->
            if (clearedKeys[key] == true) {
                clearedKeys.remove(key)
                draftValues[key] = initialValues[key].orEmpty()
                dirtyKeys.remove(key)
                conflictKeys = conflictKeys - key
            } else {
                clearedKeys[key] = true
                draftValues[key] = ""
            }
        }
        val onAdoptRemoteField: (String) -> Unit = { key ->
            draftValues[key] = initialValues[key].orEmpty()
            dirtyKeys.remove(key)
            clearedKeys.remove(key)
            conflictKeys = conflictKeys - key
        }

        if (primaryFields.isNotEmpty()) {
            SettingsSectionHeader("基础配置")
            primaryFields.forEach { field ->
                EnvVarFieldRow(
                    field = field,
                    value = draftValues[field.key].orEmpty(),
                    markedClear = clearedKeys[field.key] == true,
                    hasConflict = field.key in conflictKeys,
                    enabled = !busy,
                    onValueChange = { onFieldValueChange(field.key, it) },
                    onToggleClear = { onFieldToggleClear(field.key) },
                    onAdoptRemote = { onAdoptRemoteField(field.key) },
                )
            }
        }

        if (advancedFields.isNotEmpty()) {
            HermesListRow(
                title = if (showAdvanced) "收起高级选项" else "展开高级选项 (${advancedFields.size})",
                icon = AppIconName.Settings,
                onClick = { showAdvanced = !showAdvanced },
            )
            if (showAdvanced) {
                advancedFields.forEach { field ->
                    EnvVarFieldRow(
                        field = field,
                        value = draftValues[field.key].orEmpty(),
                        markedClear = clearedKeys[field.key] == true,
                        hasConflict = field.key in conflictKeys,
                        enabled = !busy,
                        onValueChange = { onFieldValueChange(field.key, it) },
                        onToggleClear = { onFieldToggleClear(field.key) },
                        onAdoptRemote = { onAdoptRemoteField(field.key) },
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val hasConflict = conflictKeys.isNotEmpty() || enabledConflict
            HermesButton(
                text = if (hasConflict) "确认覆盖远端并保存" else "保存配置",
                style = if (hasConflict) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                enabled = !busy,
                modifier = Modifier.weight(1f).testTag("channel-save-btn"),
                onClick = { saveChannelConfig() },
            )
            HermesButton(
                text = "测试连接",
                style = HermesButtonStyle.Tonal,
                enabled = !busy,
                modifier = Modifier.weight(1f).testTag("channel-test-btn"),
                onClick = {
                    if (busy) return@HermesButton
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            beforeWrite()
                            if (!isActive) return@launch
                            val res = client.testPlatform(platform.id, profile)
                            if (isActive) testResult = res
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (isActive) error = failure.message ?: "连通性测试失败"
                        } finally {
                            if (isActive) busy = false
                        }
                    }
                },
            )
        }

        platform.docsUrl?.let { docsUrl ->
            HermesButton(
                text = "查看官方配置说明",
                style = HermesButtonStyle.Text,
                leadingIcon = AppIconName.Browser,
                onClick = {
                    if (!openExternalDocsUrl(context, docsUrl)) {
                        error = "无法打开官方配置说明链接，请检查链接地址或浏览器设置"
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun EnvVarFieldRow(
    field: MessagingEnvField,
    value: String,
    markedClear: Boolean,
    hasConflict: Boolean,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
    onToggleClear: () -> Unit,
    onAdoptRemote: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val labelText =
            buildString {
                append(field.prompt)
                if (field.required) append(" *")
                if (field.isSet && !markedClear) append("（已配置）")
                if (markedClear) append("（保存时清除）")
                if (hasConflict) append("（远端已变更）")
            }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled && !markedClear,
            label = { Text(labelText) },
            placeholder = {
                val hint =
                    when {
                        markedClear -> "将在保存时移除该项"
                        field.isSet && field.redactedValue.isNotBlank() -> "当前已保存：${field.redactedValue}（留空保持不变）"
                        else -> field.description
                    }
                Text(hint)
            },
            singleLine = !field.isList,
            visualTransformation = if (field.isPassword) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions =
                if (field.isPassword) {
                    KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
                } else {
                    KeyboardOptions.Default
                },
            modifier =
                Modifier
                    .fillMaxWidth()
                    .then(if (field.isPassword) Modifier.semantics { password() } else Modifier)
                    .blockSecretCopyCut(active = field.isPassword),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = field.description.ifBlank { field.key },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (hasConflict) {
                TextButton(enabled = enabled, onClick = onAdoptRemote) {
                    Text("采用远端值")
                }
            }
            if (field.isSet) {
                TextButton(enabled = enabled, onClick = onToggleClear) {
                    Text(if (markedClear) "撤销清除" else "清除")
                }
            }
        }
    }
}

internal sealed interface RelayLinkPollStepResult {
    data class ContinueWaiting(
        val statusText: String,
    ) : RelayLinkPollStepResult

    data class Linked(
        val message: String,
    ) : RelayLinkPollStepResult

    data class Terminated(
        val message: String,
    ) : RelayLinkPollStepResult
}

private fun localizeServiceIssue(issue: ServiceIssue): String =
    when (issue) {
        ServiceIssue.OFFLINE -> "设备当前离线"
        ServiceIssue.APP_RESTRICTED -> "应用网络访问受限"
        ServiceIssue.CAPTIVE_PORTAL -> "当前网络需要登录认证"
        ServiceIssue.DNS -> "无法解析服务器地址"
        ServiceIssue.CONNECTION -> "无法连接服务器"
        ServiceIssue.TLS -> "安全连接校验失败"
        ServiceIssue.TIMEOUT -> "请求超时"
        ServiceIssue.INTERRUPTED -> "连接已中断"
        ServiceIssue.AUTHENTICATION -> "登录已失效，请重新登录后再绑定"
        ServiceIssue.PERMISSION -> "无权查询绑定状态"
        ServiceIssue.RATE_LIMITED -> "请求过于频繁"
        ServiceIssue.SERVER -> "服务端暂时异常"
        ServiceIssue.UNSUPPORTED -> "当前服务端不支持查询中继绑定状态"
        ServiceIssue.REJECTED -> "服务端拒绝了该查询请求"
        ServiceIssue.INVALID_RESPONSE -> "服务端返回了无效响应"
        ServiceIssue.GATEWAY_STOPPED -> "网关当前未运行"
    }

internal fun resolveRelayLinkPollStep(
    platform: String,
    code: String,
    result: RelayLinkPollResult,
): RelayLinkPollStepResult =
    when (classifyRelayLinkStatus(result.status)) {
        RelayLinkPollOutcome.LINKED -> {
            val target =
                result.displayName?.takeIf(String::isNotBlank)
                    ?: result.platformUserId?.takeIf(String::isNotBlank)
            val message =
                if (target != null) {
                    "已完成 $platform 中继绑定：$target"
                } else {
                    "已完成 $platform 中继绑定"
                }
            RelayLinkPollStepResult.Linked(message)
        }
        RelayLinkPollOutcome.PENDING ->
            RelayLinkPollStepResult.ContinueWaiting("正在等待你在 $platform 中发送指令完成绑定…")
        RelayLinkPollOutcome.EXPIRED ->
            RelayLinkPollStepResult.Terminated("绑定码已过期，请重新生成")
        RelayLinkPollOutcome.NOT_FOUND ->
            RelayLinkPollStepResult.Terminated("未找到该绑定码，可能已失效，请重新生成")
        RelayLinkPollOutcome.TERMINAL_ERROR -> {
            val safeStatus =
                sanitizeFreeTextHostPaths(result.status)
                    .trim()
                    .take(64)
                    .ifBlank { "未知" }
            RelayLinkPollStepResult.Terminated("绑定已终止（状态：$safeStatus），请重新生成")
        }
    }

internal sealed interface RelayLinkPollFailureAction {
    data class Stop(
        val message: String,
    ) : RelayLinkPollFailureAction

    data class Retry(
        val warning: String,
        val delayMs: Long,
    ) : RelayLinkPollFailureAction
}

internal fun resolveRelayLinkPollFailure(
    failure: Throwable,
    defaultRetryDelayMs: Long = 3_000L,
    nowMs: Long = System.currentTimeMillis(),
    nowElapsedMs: Long = System.nanoTime() / 1_000_000L,
): RelayLinkPollFailureAction {
    if (failure is ServiceReadDeferred) {
        when (failure.issue) {
            ServiceIssue.AUTHENTICATION,
            ServiceIssue.PERMISSION,
            ServiceIssue.UNSUPPORTED,
            -> return RelayLinkPollFailureAction.Stop(localizeServiceIssue(failure.issue))
            else -> {
                val delayMs =
                    resolveOnboardingPollRetryDelayMs(
                        failure = failure,
                        defaultMs = defaultRetryDelayMs,
                        nowMs = nowMs,
                        nowElapsedMs = nowElapsedMs,
                    )
                return RelayLinkPollFailureAction.Retry(
                    warning = "暂无法查询绑定状态（${localizeServiceIssue(failure.issue)}），将在 ${(delayMs + 999L) / 1_000L} 秒后重试",
                    delayMs = delayMs,
                )
            }
        }
    }
    if (failure is AuthRefreshBackoffApiException || failure is AuthRefreshBackoffException) {
        val detail =
            failure.message
                ?.takeIf(String::isNotBlank)
                ?.let { sanitizeFreeTextHostPaths(it).take(160) }
                ?: "认证状态正在刷新"
        val delayMs =
            resolveOnboardingPollRetryDelayMs(
                failure = failure,
                defaultMs = defaultRetryDelayMs,
                nowMs = nowMs,
                nowElapsedMs = nowElapsedMs,
            )
        return RelayLinkPollFailureAction.Retry(
            warning = "暂无法查询绑定状态（$detail），将在 ${(delayMs + 999L) / 1_000L} 秒后重试",
            delayMs = delayMs,
        )
    }
    val detail =
        failure.message
            ?.takeIf(String::isNotBlank)
            ?.let { sanitizeFreeTextHostPaths(it).take(160) }
    val suffix = detail?.let { "：$it" }.orEmpty()
    if (failure is ApiException) {
        when (failure.httpCode) {
            401 -> return RelayLinkPollFailureAction.Stop("登录已失效，请重新登录后再绑定$suffix")
            403 -> return RelayLinkPollFailureAction.Stop("无权查询绑定状态$suffix")
            404 -> return RelayLinkPollFailureAction.Stop("未找到该绑定码，可能已失效，请重新生成")
            410 -> return RelayLinkPollFailureAction.Stop("绑定码已过期，请重新生成")
            405, 501 -> return RelayLinkPollFailureAction.Stop("当前服务端不支持查询中继绑定状态$suffix")
            400, 422 -> return RelayLinkPollFailureAction.Stop("绑定请求或绑定码无效$suffix")
            407 -> return RelayLinkPollFailureAction.Stop("代理认证失败，已停止等待$suffix")
            else ->
                if (!failure.retryable) {
                    return RelayLinkPollFailureAction.Stop("无法继续查询绑定状态，已停止等待$suffix")
                }
        }
    }
    val delayMs =
        resolveOnboardingPollRetryDelayMs(
            failure = failure,
            defaultMs = defaultRetryDelayMs,
            nowMs = nowMs,
            nowElapsedMs = nowElapsedMs,
        )
    return RelayLinkPollFailureAction.Retry(
        warning = "暂无法查询绑定状态（${detail ?: "网络或服务暂时不可用"}），将在 ${(delayMs + 999L) / 1_000L} 秒后重试",
        delayMs = delayMs,
    )
}

internal fun resolveSafeRelayDmLink(
    issuedDmLink: String?,
    platformDmLink: String?,
): String? {
    val candidate =
        issuedDmLink?.trim()?.takeIf(String::isNotEmpty)
            ?: platformDmLink?.trim()?.takeIf(String::isNotEmpty)
            ?: return null
    return candidate.takeIf(::isSafeHttpsDocsUrl)
}

@Composable
private fun MessagingPairingAndRelaySection(
    client: MessagingChannelsClient,
    profile: String?,
    pairing: PairingSnapshot?,
    pairingError: String?,
    relay: RelayLinksSnapshot?,
    relayError: String?,
    manualPlatform: String,
    onManualPlatformChange: (String) -> Unit,
    manualCode: String,
    onManualCodeChange: (String) -> Unit,
    onChanged: (String) -> Unit,
    onError: (String) -> Unit,
    beforeWrite: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(client, profile) { mutableStateOf(false) }
    var confirmClearPending by remember(client, profile) { mutableStateOf(false) }
    var confirmRevoke by remember(client, profile) { mutableStateOf<PairingApprovedUser?>(null) }
    var confirmUnlinkRelay by remember(client, profile) { mutableStateOf<RelayLinkedAccount?>(null) }
    var activeRelayCode by remember(client, profile) { mutableStateOf<RelayLinkCodeResult?>(null) }
    var relayPollGeneration by remember(client, profile) { mutableIntStateOf(0) }
    var relayPollStatus by remember(client, profile) { mutableStateOf<String?>(null) }
    var relayPollError by remember(client, profile) { mutableStateOf<String?>(null) }

    LaunchedEffect(client, profile, activeRelayCode?.code, relayPollGeneration) {
        val issued = activeRelayCode ?: return@LaunchedEffect
        val code = issued.code
        val capturedGen = relayPollGeneration
        while (isActive) {
            try {
                val res = client.pollRelayLinkState(code)
                if (capturedGen != relayPollGeneration || activeRelayCode?.code != code) break
                when (val step = resolveRelayLinkPollStep(issued.platform, code, res)) {
                    is RelayLinkPollStepResult.Linked -> {
                        activeRelayCode = null
                        relayPollStatus = null
                        relayPollError = null
                        onChanged(step.message)
                        break
                    }
                    is RelayLinkPollStepResult.Terminated -> {
                        activeRelayCode = null
                        relayPollStatus = null
                        relayPollError = step.message
                        break
                    }
                    is RelayLinkPollStepResult.ContinueWaiting -> {
                        relayPollStatus = step.statusText
                        relayPollError = null
                        delay(2_500L)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (capturedGen != relayPollGeneration || activeRelayCode?.code != code) break
                when (val action = resolveRelayLinkPollFailure(failure, defaultRetryDelayMs = 3_000L)) {
                    is RelayLinkPollFailureAction.Stop -> {
                        activeRelayCode = null
                        relayPollStatus = null
                        relayPollError = action.message
                        break
                    }
                    is RelayLinkPollFailureAction.Retry -> {
                        relayPollError = action.warning
                        delay(action.delayMs)
                    }
                }
            }
        }
    }

    SettingsSectionHeader("待审批配对请求 (${pairing?.pending?.size ?: 0})")
    pairingError?.let {
        SettingsNoticeCard(
            text = if (pairing != null) "刷新配对列表失败（已保留上次数据）：$it" else "读取配对列表失败：$it",
            tone = if (pairing != null) HermesBadgeTone.Warning else HermesBadgeTone.Danger,
        )
    }
    if (pairing?.pending.isNullOrEmpty()) {
        Text("暂无待审批的配对请求", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        SettingsSegmentedGroup {
            pairing?.pending.orEmpty().forEachIndexed { index, req ->
                HermesListRow(
                    title = "${req.platform} · ${req.username.ifBlank { req.userId }}",
                    subtitle = "配对码：${req.code.ifBlank { req.requestId }}",
                    modifier = Modifier.hermesSegmentedCard(index, pairing?.pending?.size ?: 1),
                    trailingContent = {
                        HermesButton(
                            text = "批准",
                            style = HermesButtonStyle.Primary,
                            enabled = !busy,
                            onClick = {
                                if (busy) return@HermesButton
                                busy = true
                                scope.launch {
                                    try {
                                        beforeWrite()
                                        if (!isActive) return@launch
                                        val res =
                                            client.approvePairing(
                                                req.platform,
                                                requestId = req.requestId,
                                                code = req.code,
                                                profile = profile,
                                            )
                                        if (!isActive) return@launch
                                        if (!res.ok) {
                                            onError("服务端未确认批准 ${req.platform} 用户配对，请刷新核对")
                                        } else {
                                            val approvedLabel = res.username ?: res.userId ?: req.username.ifBlank { req.userId }
                                            onChanged("已批准 ${req.platform} 用户配对：$approvedLabel")
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (ex: Exception) {
                                        if (isActive) onError(ex.message ?: "批准配对失败")
                                    } finally {
                                        if (isActive) busy = false
                                    }
                                }
                            },
                        )
                    },
                )
            }
        }
        HermesButton(
            text = "清空全部待审批请求",
            style = HermesButtonStyle.Text,
            destructive = true,
            enabled = !busy,
            onClick = { if (!busy) confirmClearPending = true },
        )
    }

    SettingsSectionHeader("手动输入配对码批准")
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = manualPlatform,
            onValueChange = onManualPlatformChange,
            label = { Text("平台") },
            singleLine = true,
            modifier = Modifier.weight(0.9f),
        )
        OutlinedTextField(
            value = manualCode,
            onValueChange = onManualCodeChange,
            label = { Text("配对码") },
            singleLine = true,
            modifier = Modifier.weight(1.1f),
        )
        HermesButton(
            text = "批准",
            enabled = !busy && manualPlatform.isNotBlank() && manualCode.isNotBlank(),
            onClick = {
                if (busy || manualPlatform.isBlank() || manualCode.isBlank()) return@HermesButton
                busy = true
                scope.launch {
                    try {
                        beforeWrite()
                        if (!isActive) return@launch
                        val res = client.approvePairing(manualPlatform, code = manualCode, profile = profile)
                        if (!isActive) return@launch
                        if (!res.ok) {
                            onError("服务端未确认批准 $manualPlatform 配对码，请核对后重试")
                        } else {
                            onManualCodeChange("")
                            val approvedLabel = res.username ?: res.userId
                            val suffix = approvedLabel?.let { "：$it" }.orEmpty()
                            onChanged("已批准 $manualPlatform 配对码$suffix")
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (ex: Exception) {
                        if (isActive) onError(ex.message ?: "批准配对码失败")
                    } finally {
                        if (isActive) busy = false
                    }
                }
            },
        )
    }

    SettingsSectionHeader("已授权用户 (${pairing?.approved?.size ?: 0})")
    if (pairing?.approved.isNullOrEmpty()) {
        Text("暂无已配对授权用户", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        SettingsSegmentedGroup {
            pairing?.approved.orEmpty().forEachIndexed { index, user ->
                HermesListRow(
                    title = "${user.platform} · ${user.username.ifBlank { user.userId }}",
                    subtitle = "ID: ${user.userId}",
                    modifier = Modifier.hermesSegmentedCard(index, pairing?.approved?.size ?: 1),
                    trailingContent = {
                        HermesButton(
                            text = "撤销",
                            style = HermesButtonStyle.Danger,
                            enabled = !busy,
                            onClick = { confirmRevoke = user },
                        )
                    },
                )
            }
        }
    }

    if (
        activeRelayCode != null ||
        !relayError.isNullOrBlank() ||
        !relayPollError.isNullOrBlank() ||
        (relay != null && relay.platforms.isNotEmpty())
    ) {
        SettingsSectionHeader("团队网关中继绑定 (Relay)")
        relayError?.let {
            SettingsNoticeCard(
                text = if (relay != null) "刷新中继绑定失败（已保留上次数据）：$it" else "读取中继绑定失败：$it",
                tone = if (relay != null) HermesBadgeTone.Warning else HermesBadgeTone.Danger,
            )
        }
        val currentRelayCode = activeRelayCode
        if (currentRelayCode != null) {
            val issuedPlatform = relay?.platforms?.firstOrNull { it.platform == currentRelayCode.platform }
            val safeDmLink = resolveSafeRelayDmLink(currentRelayCode.dmLink, issuedPlatform?.botDmLink)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SettingsNoticeCard(
                    text = "请在 ${currentRelayCode.platform} 中向共享 Bot 发送：${currentRelayCode.command}",
                    tone = HermesBadgeTone.Primary,
                )
                Text(
                    text = relayPollStatus ?: "正在等待你在 ${currentRelayCode.platform} 中发送指令完成绑定…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                relayPollError?.let { warning ->
                    SettingsNoticeCard(
                        text = warning,
                        tone = HermesBadgeTone.Warning,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (safeDmLink != null) {
                        HermesButton(
                            text = "打开 Bot 对话",
                            style = HermesButtonStyle.Tonal,
                            leadingIcon = AppIconName.Browser,
                            onClick = {
                                if (!openExternalDocsUrl(context, safeDmLink)) {
                                    onError("无法打开机器人对话链接，请检查浏览器设置")
                                }
                            },
                            modifier = Modifier.testTag("relay-open-dm-link"),
                        )
                    }
                    HermesButton(
                        text = "取消等待",
                        style = HermesButtonStyle.Text,
                        onClick = {
                            relayPollGeneration++
                            activeRelayCode = null
                            relayPollStatus = null
                            relayPollError = null
                        },
                        modifier = Modifier.testTag("relay-cancel-wait"),
                    )
                }
            }
        } else {
            relayPollError?.let { terminalMessage ->
                SettingsNoticeCard(
                    text = terminalMessage,
                    tone = HermesBadgeTone.Danger,
                )
            }
        }
        relay?.platforms.orEmpty().forEach { rp ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(rp.platform, style = MaterialTheme.typography.titleSmall)
                    HermesButton(
                        text = "生成绑定码",
                        style = HermesButtonStyle.Tonal,
                        enabled = !busy,
                        onClick = {
                            if (busy) return@HermesButton
                            busy = true
                            val capturedGenBefore = relayPollGeneration
                            scope.launch {
                                var issuedGen: Int? = null
                                try {
                                    beforeWrite()
                                    if (!isActive || capturedGenBefore != relayPollGeneration) return@launch
                                    val gen = ++relayPollGeneration
                                    issuedGen = gen
                                    activeRelayCode = null
                                    relayPollStatus = null
                                    relayPollError = null
                                    val issued = client.requestRelayLink(rp.platform)
                                    if (isActive && gen == relayPollGeneration) {
                                        activeRelayCode = issued
                                        relayPollStatus = "正在等待你在 ${issued.platform} 中发送指令完成绑定…"
                                        relayPollError = null
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (ex: Exception) {
                                    if (isActive && (issuedGen ?: capturedGenBefore) == relayPollGeneration) {
                                        onError(ex.message ?: "生成中继绑定码失败")
                                    }
                                } finally {
                                    if (isActive) busy = false
                                }
                            }
                        },
                    )
                }
                rp.accounts.forEach { acc ->
                    HermesListRow(
                        title = acc.displayName,
                        subtitle = acc.platformUserId,
                        trailingContent = {
                            HermesButton(
                                text = "解绑",
                                style = HermesButtonStyle.Text,
                                destructive = true,
                                enabled = !busy,
                                onClick = { if (!busy) confirmUnlinkRelay = acc },
                            )
                        },
                    )
                }
            }
        }
    }

    if (confirmClearPending) {
        SettingsConfirmDialog(
            title = "清空全部待审批请求？",
            impact = "将移除当前全部 ${pairing?.pending?.size ?: 0} 条待审批配对请求，用户需重新发起配对。",
            confirmLabel = "确认清空",
            destructive = true,
            onDismiss = { confirmClearPending = false },
            onConfirm = {
                if (busy) return@SettingsConfirmDialog
                confirmClearPending = false
                busy = true
                scope.launch {
                    try {
                        beforeWrite()
                        if (!isActive) return@launch
                        val cleared = client.clearPendingPairing(profile)
                        if (isActive) onChanged("已清空 $cleared 条待审批请求")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (ex: Exception) {
                        if (isActive) onError(ex.message ?: "清空待审批失败")
                    } finally {
                        if (isActive) busy = false
                    }
                }
            },
        )
    }

    confirmRevoke?.let { user ->
        SettingsConfirmDialog(
            title = "撤销配对授权？",
            impact = "将移除 ${user.platform} 用户 ${user.username.ifBlank { user.userId }} 的访问权限。",
            confirmLabel = "确认撤销",
            destructive = true,
            onDismiss = { confirmRevoke = null },
            onConfirm = {
                if (busy) return@SettingsConfirmDialog
                confirmRevoke = null
                busy = true
                scope.launch {
                    try {
                        beforeWrite()
                        if (!isActive) return@launch
                        val revoked = client.revokePairing(user.platform, user.userId, profile = profile)
                        if (!isActive) return@launch
                        if (!revoked) {
                            onError("服务端未确认撤销 ${user.userId} 的配对授权，请刷新核对")
                        } else {
                            onChanged("已撤销 ${user.userId} 的配对授权")
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (ex: Exception) {
                        if (isActive) onError(ex.message ?: "撤销授权失败")
                    } finally {
                        if (isActive) busy = false
                    }
                }
            },
        )
    }

    confirmUnlinkRelay?.let { acc ->
        SettingsConfirmDialog(
            title = "解绑中继账号？",
            impact = "将解除 ${acc.platform} 账号 ${acc.displayName}（${acc.platformUserId}）与团队网关的绑定。",
            confirmLabel = "确认解绑",
            destructive = true,
            onDismiss = { confirmUnlinkRelay = null },
            onConfirm = {
                if (busy) return@SettingsConfirmDialog
                confirmUnlinkRelay = null
                busy = true
                scope.launch {
                    try {
                        beforeWrite()
                        if (!isActive) return@launch
                        val unlinked = client.unlinkRelayAccount(acc.platform, acc.platformUserId)
                        if (!isActive) return@launch
                        if (!unlinked) {
                            onError("服务端未确认解绑 ${acc.platform} 账号，请刷新核对")
                        } else {
                            onChanged("已解绑 ${acc.platform} 账号")
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (ex: Exception) {
                        if (isActive) onError(ex.message ?: "解绑失败")
                    } finally {
                        if (isActive) busy = false
                    }
                }
            },
        )
    }
}
