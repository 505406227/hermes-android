package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal const val CAPABILITIES_RUNTIME_SECTION_TITLE: String = "当前网关连接摘要"
internal const val SKILLS_SEARCH_AUTO_EXPAND_THRESHOLD: Int = 6
internal const val BOT_CAPABILITIES_DESKTOP_HINT: String = "技能、MCP 与记忆配置的修改请在电脑端完成。"

@Immutable
internal data class BotCapabilitiesHeaderState(
    val runtimeSectionTitle: String,
    val displayBotName: String,
    val isSecondaryOrUnconfirmed: Boolean,
    val secondaryBotNotice: String?,
    val scopedCapabilitiesSubtitle: String?,
)

@Immutable
internal data class BotCapabilitiesReadOnlyPolicy(
    val allowSkillContentRead: Boolean = false,
    val allowSkillWriteActions: Boolean = false,
    val allowMcpWriteActions: Boolean = false,
    val allowMemoryWriteActions: Boolean = false,
)

internal val BOT_CAPABILITIES_READ_ONLY_POLICY = BotCapabilitiesReadOnlyPolicy()

internal fun resolveCapabilitiesHeaderState(
    targetProfile: String?,
    defaultProfile: String?,
    profileLabel: String,
    runtimeSummary: RuntimeSummary?,
): BotCapabilitiesHeaderState {
    val normalizedTarget = targetProfile?.trim()?.takeIf { it.isNotEmpty() }
    val normalizedDefault = defaultProfile?.trim()?.takeIf { it.isNotEmpty() }
    val safeRuntimeProfile = runtimeSummary?.profileName
    val displayBot =
        profileLabel.trim().ifEmpty {
            normalizedTarget?.takeIf(nativeProfileName::matches) ?: "当前 Bot"
        }
    val mismatchByRuntime =
        normalizedTarget != null &&
            safeRuntimeProfile != null &&
            normalizedTarget != safeRuntimeProfile
    val mismatchByDefault =
        normalizedTarget != null &&
            normalizedDefault != null &&
            normalizedTarget != normalizedDefault
    val unconfirmedRuntime =
        normalizedTarget != null &&
            runtimeSummary != null &&
            runtimeSummary.hasContent &&
            safeRuntimeProfile == null
    val isSecondaryOrUnconfirmed = mismatchByRuntime || mismatchByDefault || unconfirmedRuntime
    val notice =
        if (isSecondaryOrUnconfirmed) {
            "此处显示当前网关连接的初始实例摘要，而非「$displayBot」的独立配置；下方 Skills、MCP 与记忆状态均对应「$displayBot」。"
        } else {
            null
        }
    val scopedSubtitle =
        if (isSecondaryOrUnconfirmed) {
            "以下 3 项为「$displayBot」专属只读能力"
        } else {
            null
        }
    return BotCapabilitiesHeaderState(
        runtimeSectionTitle = CAPABILITIES_RUNTIME_SECTION_TITLE,
        displayBotName = displayBot,
        isSecondaryOrUnconfirmed = isSecondaryOrUnconfirmed,
        secondaryBotNotice = notice,
        scopedCapabilitiesSubtitle = scopedSubtitle,
    )
}

internal fun shouldShowSkillsSearch(skills: List<SkillCapabilityItem>?): Boolean =
    skills != null && skills.size >= SKILLS_SEARCH_AUTO_EXPAND_THRESHOLD

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BotCapabilitiesInlineContent(
    profileLabel: String,
    snapshot: ProfileCapabilitySnapshot,
    targetProfile: String? = null,
    defaultProfile: String? = null,
    onRefresh: (() -> Unit)? = null,
    showRuntimeSummary: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val anyLoading = snapshot.runtimeLoading || snapshot.skillsLoading || snapshot.mcpLoading || snapshot.memoryLoading
    val reducedMotion = rememberReducedMotion()
    val scheme = MaterialTheme.colorScheme
    val headerState =
        remember(targetProfile, defaultProfile, profileLabel, snapshot.runtimeSummary) {
            resolveCapabilitiesHeaderState(
                targetProfile = targetProfile,
                defaultProfile = defaultProfile,
                profileLabel = profileLabel,
                runtimeSummary = snapshot.runtimeSummary,
            )
        }
    val profileScopeKey = targetProfile ?: profileLabel

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (anyLoading) {
            Box(Modifier.fillMaxWidth().height(4.dp), contentAlignment = Alignment.Center) {
                if (reducedMotion) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
        if (onRefresh != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${headerState.displayBotName} · 只读能力清单",
                    color = scheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = if (anyLoading) "刷新中" else "刷新",
                    onClick = onRefresh,
                    style = HermesButtonStyle.Text,
                    enabled = !anyLoading,
                    leadingIcon = AppIconName.Refresh,
                )
            }
        }

        if (showRuntimeSummary && (snapshot.runtimeSummary != null || snapshot.runtimeLoading || !snapshot.runtimeError.isNullOrBlank())) {
            SettingsSectionHeader(headerState.runtimeSectionTitle)
            if (headerState.secondaryBotNotice != null) {
                SettingsNoticeCard(
                    text = headerState.secondaryBotNotice,
                    tone = HermesBadgeTone.Secondary,
                    iconRes = R.drawable.ic_info,
                )
            }
            RuntimeSummarySection(
                summary = snapshot.runtimeSummary,
                loading = snapshot.runtimeLoading,
                error = snapshot.runtimeError,
            )
        }

        if (headerState.scopedCapabilitiesSubtitle != null) {
            Text(
                text = headerState.scopedCapabilitiesSubtitle,
                modifier = Modifier.padding(start = 8.dp, top = 2.dp),
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
            )
        }

        SettingsSectionHeader("技能目录")
        SkillsSection(
            profileScopeKey = profileScopeKey,
            skills = snapshot.skills,
            loading = snapshot.skillsLoading,
            error = snapshot.skillsError,
        )

        SettingsSectionHeader("MCP 服务")
        McpServersSection(
            servers = snapshot.mcpServers,
            loading = snapshot.mcpLoading,
            error = snapshot.mcpError,
        )

        MemorySummarySection(
            profileScopeKey = profileScopeKey,
            summary = snapshot.memorySummary,
            loading = snapshot.memoryLoading,
            error = snapshot.memoryError,
        )

        Text(
            text = BOT_CAPABILITIES_DESKTOP_HINT,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            color = scheme.onSurfaceVariant,
            fontSize = 11.sp,
            lineHeight = 15.sp,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RuntimeSummarySection(
    summary: RuntimeSummary?,
    loading: Boolean,
    error: String?,
) {
    when {
        loading && summary == null -> CapabilityLoadingCard("正在读取当前网关连接摘要…", AppIconName.Server)
        !error.isNullOrBlank() -> SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger, iconRes = R.drawable.ic_info)
        summary == null || !summary.hasContent ->
            CapabilityNoteCard(
                text = "暂未获取到当前网关连接摘要，可点击刷新重试。",
                icon = AppIconName.Server,
            )
        else -> {
            val fields =
                buildList {
                    summary.instanceId?.takeIf { it.isNotBlank() }?.let { add(RuntimeField("网关实例", it, tabular = false)) }
                    summary.authorityEpoch?.takeIf { it.isNotBlank() }?.let { add(RuntimeField("运行代次", it, tabular = true)) }
                    // Security invariant: only render validated canonical profileName, never raw host profileId paths.
                    summary.profileName?.takeIf { it.isNotBlank() }?.let { add(RuntimeField("网关初始 Profile", it, tabular = false)) }
                    summary.model?.takeIf { it.isNotBlank() }?.let { add(RuntimeField("模型", it, tabular = false)) }
                    summary.provider?.takeIf { it.isNotBlank() }?.let { add(RuntimeField("服务商", it, tabular = false)) }
                }
            val capabilities = summary.capabilities.filter { it.isNotBlank() }
            val totalRows = fields.size + if (capabilities.isNotEmpty()) 1 else 0
            val scheme = MaterialTheme.colorScheme
            SettingsSegmentedGroup {
                fields.forEachIndexed { index, field ->
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = index, count = totalRows)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (index == 0) {
                            AppIcon(
                                name = AppIconName.Server,
                                size = 18.dp,
                                tint = scheme.primary,
                            )
                        }
                        Text(
                            text = field.label,
                            modifier = Modifier.weight(1f),
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = field.value,
                            color = scheme.onSurface,
                            style =
                                if (field.tabular) {
                                    MaterialTheme.typography.titleSmallEmphasized.tabular()
                                } else {
                                    MaterialTheme.typography.titleSmallEmphasized
                                },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (capabilities.isNotEmpty()) {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = fields.size, count = totalRows)
                                .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "已声明能力",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (capability in capabilities) {
                                HermesTonalBadge(text = capability, tone = HermesBadgeTone.Secondary, tabular = false)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BotProfileCapabilities(
    store: BotProfileStore,
    profile: String,
    snapshot: ProfileCapabilitySnapshot,
    onRefresh: (() -> Unit)?,
    onBack: () -> Unit,
) {
    var browsing by rememberSaveable(profile) { mutableStateOf(false) }
    val canRefresh = !(snapshot.skillsLoading || snapshot.mcpLoading || snapshot.memoryLoading)
    val refresh: @Composable () -> Unit = {
        if (onRefresh != null) {
            TextButton(enabled = canRefresh, onClick = onRefresh) { Text(if (canRefresh) "刷新" else "刷新中") }
        }
    }
    val overviewPosition = rememberScrollState()
    if (browsing) {
        BackHandler { browsing = false }
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).imePadding()) {
            HermesPageTopBar("技能目录", onBack = { browsing = false }, action = refresh)
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .readingWallpaper(WallArea.Settings)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SkillsSection(profile, snapshot.skills, snapshot.skillsLoading, snapshot.skillsError, embedded = false)
            }
        }
        return
    }
    ProfileSettingsLayout("能力概览", onBack, action = refresh, scrollState = overviewPosition) {
        BotProfileHeading(store, profile)
        val skillText =
            when {
                !snapshot.skillsError.isNullOrBlank() -> "读取失败"
                snapshot.skills != null -> "已启用 ${snapshot.skills.count { it.enabled }} / ${snapshot.skills.size}"
                snapshot.skillsLoading -> "读取中"
                else -> "未读取"
            }
        HermesListRow(
            title = "技能目录",
            modifier = Modifier.hermesSegmentedCard(0, 1),
            icon = AppIconName.Tool,
            trailingContent = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        skillText,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium.tabular(),
                    )
                    AppIcon(AppIconName.ChevronRight, size = 16.dp)
                }
            },
            onClick = { browsing = true },
        )
        SettingsSectionHeader("MCP 服务")
        McpServersSection(snapshot.mcpServers, snapshot.mcpLoading, snapshot.mcpError)
        MemorySummarySection(profile, snapshot.memorySummary, snapshot.memoryLoading, snapshot.memoryError)
    }
}

@Composable
private fun SkillsSection(
    profileScopeKey: String,
    skills: List<SkillCapabilityItem>?,
    loading: Boolean,
    error: String?,
    embedded: Boolean = true,
) {
    when {
        loading && skills == null -> CapabilityLoadingCard("正在读取技能目录…", AppIconName.Tool)
        !error.isNullOrBlank() -> SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger, iconRes = R.drawable.ic_skills)
        skills == null -> CapabilityNoteCard("尚未读取，点击刷新加载", AppIconName.Tool)
        skills.isEmpty() -> CapabilityNoteCard("当前 Bot 暂无可展示的已安装技能。", AppIconName.Tool)
        else -> SkillDirectory(profileScopeKey, skills, embedded = embedded)
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun McpServersSection(
    servers: List<McpServerCapabilityItem>?,
    loading: Boolean,
    error: String?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            loading && servers == null -> CapabilityLoadingCard("正在读取 MCP 配置状态…", AppIconName.Cloud)
            !error.isNullOrBlank() -> SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger, iconRes = R.drawable.ic_mcp)
            servers == null -> CapabilityNoteCard("尚未读取，点击刷新加载", AppIconName.Cloud)
            servers.isEmpty() -> CapabilityNoteCard("当前 Bot 尚未配置外部 MCP 服务。", AppIconName.Cloud)
            else -> {
                val scheme = MaterialTheme.colorScheme
                SettingsSegmentedGroup {
                    servers.forEachIndexed { index, server ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = index, count = servers.size)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AppIcon(
                                    name = AppIconName.Cloud,
                                    size = 18.dp,
                                    tint = if (server.enabled) scheme.primary else scheme.onSurfaceVariant,
                                )
                                Text(
                                    text = server.name,
                                    modifier = Modifier.weight(1f),
                                    color = scheme.onSurface,
                                    style = MaterialTheme.typography.titleSmallEmphasized,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                HermesTonalBadge(
                                    text = if (server.enabled) "已配置启用" else "已配置停用",
                                    tone = if (server.enabled) HermesBadgeTone.Success else HermesBadgeTone.Neutral,
                                    tabular = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MemorySummarySection(
    profileScopeKey: String,
    summary: MemoryCapabilitySummary?,
    loading: Boolean,
    error: String?,
) {
    when {
        loading && summary == null -> CapabilityLoadingCard("正在读取记忆状态…", AppIconName.Doc)
        !error.isNullOrBlank() -> SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger, iconRes = R.drawable.ic_memory)
        summary == null -> CapabilityNoteCard("尚未读取，点击刷新加载", AppIconName.Doc)
        else -> {
            val scheme = MaterialTheme.colorScheme
            val sizes = summary.builtinSizes.filterKeys { it in setOf("MEMORY.md", "USER.md") }.toSortedMap()
            var expanded by rememberSaveable(profileScopeKey) { mutableStateOf(false) }
            val canExpand = sizes.isNotEmpty() || summary.availableProviders.isNotEmpty()
            val shown = canExpand && expanded
            SettingsSegmentedGroup {
                HermesListRow(
                    title = "记忆",
                    modifier = Modifier.hermesSegmentedCard(0, if (shown) 2 else 1),
                    icon = AppIconName.Doc,
                    trailingContent = {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                summary.provider.ifBlank { "内置记忆" },
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.widthIn(max = 144.dp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (canExpand) {
                                AppIcon(
                                    AppIconName.ChevronDown,
                                    modifier = Modifier.hermesChevron(open = shown, openDegrees = 180f),
                                    size = 16.dp,
                                )
                            }
                        }
                    },
                    onClick = if (canExpand) ({ expanded = !expanded }) else null,
                )
                if (shown) {
                    Column(
                        Modifier.fillMaxWidth().hermesSegmentedCard(1, 2).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (summary.availableProviders.isNotEmpty()) {
                            Text(
                                "可用提供方  " + summary.availableProviders.joinToString("、"),
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                        sizes.forEach { (fileName, bytes) ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(fileName, Modifier.weight(1f), color = scheme.onSurface, style = MaterialTheme.typography.bodyMedium)
                                Text("$bytes B", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge.tabular())
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CapabilityLoadingCard(
    text: String,
    icon: AppIconName,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (reducedMotion) {
            AppIcon(name = icon, size = 18.dp, tint = scheme.primary)
        } else {
            LoadingIndicator(modifier = Modifier.size(20.dp))
        }
        Text(
            text = text,
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun CapabilityNoteCard(
    text: String,
    icon: AppIconName,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(name = icon, size = 18.dp, tint = scheme.onSurfaceVariant)
        Text(
            text = text,
            color = scheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

private data class RuntimeField(
    val label: String,
    val value: String,
    val tabular: Boolean,
)
