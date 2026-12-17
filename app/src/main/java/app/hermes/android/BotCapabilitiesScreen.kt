package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Both settings routes show only the selected Bot's metadata. */
@Composable
internal fun BotProfileCapabilities(
    profile: String,
    label: String,
    snapshot: ProfileCapabilitySnapshot,
    onRefresh: (() -> Unit)?,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    key(profile) {
        val tabs = listOf("技能", "MCP", "记忆")
        val pager = rememberPagerState { tabs.size }
        val scope = rememberCoroutineScope()
        val reduced = rememberReducedMotion()
        val focus = LocalFocusManager.current
        val local = rememberPhoneSkills(profile, snapshot, onRefresh)
        val phone = LocalPhoneApi.current?.takeIf { profile == "default" }
        var adding by remember(phone) { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).imePadding()) {
            HermesPageTopBar("Bot 能力", onBack) {
                Text(
                    label,
                    modifier = Modifier.widthIn(max = 136.dp).padding(end = 12.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (pager.currentPage == 0 && local != null) {
                    HermesIconButton(AppIconName.Add, "导入技能", onClick = local.pick)
                } else if (pager.currentPage == 1 && phone != null) {
                    HermesIconButton(AppIconName.Add, "添加 MCP 服务", onClick = { adding = true })
                }
            }
            SlidingChoices(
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
            RefreshableContent(
                refreshing = snapshot.skillsLoading || snapshot.mcpLoading || snapshot.memoryLoading,
                onRefresh = onRefresh,
                modifier = Modifier.fillMaxWidth().weight(1f).readingWallpaper(WallArea.Settings),
            ) {
                HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        when (page) {
                            0 -> SkillsSection(profile, snapshot, local)
                            1 -> if (phone != null) PhoneMcpPage(phone, adding, { adding = false }, snapshot.mcpLoading)
                            else McpServersSection(snapshot)
                            2 -> MemorySummarySection(snapshot)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SkillsSection(profile: String, snapshot: ProfileCapabilitySnapshot, local: PhoneSkillActions?) {
    val imported = local?.entries.orEmpty().map { it.directoryItem }
    val skills =
        if (local == null) snapshot.skills
        else (imported + snapshot.skills.orEmpty().filter { it.category != "mobile-imports" }).distinctBy { it.name to it.category }
    when {
        skills == null || (skills.isEmpty() && snapshot.skills == null) -> CapabilityStatus(snapshot.skillsLoading, failure = snapshot.skillsError)
        skills.isEmpty() -> CapabilityStatus(false, "暂无技能")
        else -> SkillDirectory(profile, skills, local)
    }
}

@Composable
private fun McpServersSection(snapshot: ProfileCapabilitySnapshot) {
    val servers = snapshot.mcpServers
    when {
        servers == null -> CapabilityStatus(snapshot.mcpLoading, failure = snapshot.mcpError)
        servers.isEmpty() -> CapabilityStatus(false, "暂无 MCP 服务")
        else -> LazyColumn(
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
private fun MemorySummarySection(snapshot: ProfileCapabilitySnapshot) {
    val summary = snapshot.memorySummary
    if (summary == null) {
        CapabilityStatus(snapshot.memoryLoading, failure = snapshot.memoryError)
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

@Composable
private fun CapabilityStatus(loading: Boolean, empty: String? = null, failure: String? = null) {
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center) {
        item {
            if (loading) {
                SettingsProgress()
                return@item
            }
            Text(
                when {
                    empty != null -> empty
                    failure == LOGIN_EXPIRED_MESSAGE -> LOGIN_EXPIRED_MESSAGE
                    failure == "当前账号无权查看此能力" -> "无权查看"
                    else -> "暂不可用"
                },
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
    }
}
