package app.hermes.android

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal fun filterParityRouteCatalog(
    query: String,
    group: ParityRouteGroup? = null,
): List<ParityRouteCatalogEntry> {
    val clean = query.trim().lowercase()
    return PARITY_ROUTE_CATALOG.filter { entry ->
        (group == null || entry.group == group) &&
            (
                clean.isEmpty() ||
                    entry.title.lowercase().contains(clean) ||
                    entry.subtitle.lowercase().contains(clean) ||
                    entry.group.title.lowercase().contains(clean) ||
                    entry.keywords.any { it.lowercase().contains(clean) }
            )
    }
}

/**
 * Chapter 5 progressive-disclosure Settings Hub: exposes every verified v1.0.8 capability,
 * developer tool, and diagnostic view organized by clean collapsible categories + search,
 * while ordinary users stay in the simplified Settings surface.
 */
@Composable
internal fun ParitySettingsHubScreen(
    onOpenRoute: (ParityRoute) -> Unit,
    onOpenCommandPalette: () -> Unit,
    onBack: () -> Unit,
    onReplayOnboarding: (() -> Unit)? = null,
    onReplayDiscoveryTips: (() -> Unit)? = null,
    onOpenWhatsNew: (() -> Unit)? = null,
) {
    var search by remember { mutableStateOf("") }
    var selectedGroup by remember { mutableStateOf<ParityRouteGroup?>(null) }
    val filtered = remember(search, selectedGroup) { filterParityRouteCatalog(search, selectedGroup) }
    val grouped = remember(filtered) { filtered.groupBy { it.group } }

    ProfileSettingsLayout(
        title = "全部功能与开发者工具",
        onBack = onBack,
        action = {
            TextButton(onClick = onOpenCommandPalette) { Text("⌘K 搜索") }
        },
    ) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            singleLine = true,
            label = { Text("搜索设置、模型、插件、Git、终端、日志…") },
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().testTag("parity-settings-hub-search"),
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(
                selected = selectedGroup == null,
                onClick = { selectedGroup = null },
                label = { Text("全部 (${PARITY_ROUTE_CATALOG.size})") },
            )
            ParityRouteGroup.entries.forEach { grp ->
                FilterChip(
                    selected = selectedGroup == grp,
                    onClick = { selectedGroup = if (selectedGroup == grp) null else grp },
                    label = { Text(grp.title) },
                )
            }
        }
        if (grouped.isEmpty()) {
            SettingsNoticeCard(text = "未找到匹配的功能入口，试试输入英文关键字或清空筛选。", tone = HermesBadgeTone.Neutral)
        } else {
            ParityRouteGroup.entries.forEach { grp ->
                val entries = grouped[grp].orEmpty()
                if (entries.isNotEmpty()) {
                    SettingsSectionHeader(grp.title)
                    SettingsSegmentedGroup {
                        entries.forEachIndexed { idx, entry ->
                            ProfileSettingsRow(
                                title = entry.title,
                                value = entry.subtitle,
                                index = idx,
                                count = entries.size,
                                onClick = { onOpenRoute(entry.route) },
                            )
                        }
                    }
                }
            }
        }
        if (onReplayOnboarding != null && onReplayDiscoveryTips != null && onOpenWhatsNew != null) {
            OnboardingReplaySettingsSection(
                onReplayOnboarding = onReplayOnboarding,
                onReplayDiscoveryTips = onReplayDiscoveryTips,
                onOpenWhatsNew = onOpenWhatsNew,
            )
        }
    }
}

/**
 * Compact progressive-disclosure trigger bar hosted cleanly alongside `ProfileSettingsScreen`
 * so ordinary Settings stay clean while power users reach every v1.0.8 module in 1 tap.
 */
@Composable
internal fun ParitySettingsHubTriggerBar(
    onOpenHub: () -> Unit,
    onOpenRoute: (ParityRoute) -> Unit,
    onOpenCommandPalette: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "扩展能力与开发者中心",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = onOpenCommandPalette) { Text("⌘K") }
                    TextButton(
                        onClick = onOpenHub,
                        modifier = Modifier.testTag("open-parity-hub-button"),
                    ) { Text("全部 (${PARITY_ROUTE_CATALOG.size})") }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val quickLinks =
                    listOf(
                        "主题画廊" to ParityRoute.ThemeGallery,
                        "语言/RTL" to ParityRoute.LanguageSettings,
                        "供应商" to ParityRoute.Providers,
                        "本机模型" to ParityRoute.LocalModels,
                        "手机授权" to ParityRoute.MobileGrants,
                        "插件/技能" to ParityRoute.Plugins,
                        "记忆/星图" to ParityRoute.MemoryEditor,
                        "消息渠道" to ParityRoute.MessagingChannels,
                        "密钥库" to ParityRoute.VaultAndConfig(),
                        "系统诊断" to ParityRoute.SystemDiagnostics,
                    )
                quickLinks.forEach { (label, route) ->
                    FilterChip(
                        selected = false,
                        onClick = { onOpenRoute(route) },
                        label = { Text(label) },
                    )
                }
            }
        }
    }
}

/**
 * Compact Workbench quick strip giving 1-tap access to Kanban, Routines Inbox (with live unread),
 * Analytics, Command Center, Files, Git, Terminal, Bot Screen, Templates, and Foreign Session Import.
 */
@Composable
internal fun ParityWorkbenchQuickBar(
    routinesUnreadCount: Int,
    onOpenRoute: (ParityRoute) -> Unit,
    onOpenCommandPalette: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val inboxLabel = if (routinesUnreadCount > 0) "收件箱 ($routinesUnreadCount)" else "收件箱"
        val items =
            listOf(
                "⌘K" to null,
                "指挥中心" to ParityRoute.CommandCenter,
                "看板" to ParityRoute.Kanban,
                inboxLabel to ParityRoute.RoutinesInbox,
                "用量统计" to ParityRoute.Analytics,
                "工作区文件" to ParityRoute.WorkspaceFiles(),
                "实时语音" to ParityRoute.LiveVoice,
                "Git" to ParityRoute.GitReview,
                "终端" to ParityRoute.Terminal,
                "Bot 桌面" to ParityRoute.BotScreen,
                "模板" to ParityRoute.TaskTemplates,
                "外部导入" to ParityRoute.ForeignSessionImport,
            )
        items.forEach { (label, route) ->
            FilterChip(
                selected = false,
                onClick = {
                    if (route == null) onOpenCommandPalette() else onOpenRoute(route)
                },
                label = { Text(label) },
            )
        }
    }
}
