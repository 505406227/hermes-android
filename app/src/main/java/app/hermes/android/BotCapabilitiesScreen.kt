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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Both settings routes show only the selected Bot's metadata. */
@Composable
internal fun BotProfileCapabilities(
    profile: String,
    label: String,
    snapshot: ProfileCapabilitySnapshot,
    onRefresh: (() -> Unit)?,
    store: BotProfileStore? = null,
    onSkillsChanged: (() -> Unit)? = null,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val api = LocalPhoneApi.current?.takeIf { profile == "default" && it.phone?.identity != null }
    val context = LocalContext.current
    val grant = store?.avatarGrant(profile)
    val phone = remember(store, api, grant) {
        if (api == null || grant == null) null else store?.phoneCapabilities(context, api)
    }
    key(profile, phone != null, grant) {
        val tabs = listOf("技能", "MCP", "记忆")
        val pager = rememberPagerState { tabs.size }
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
            val refreshing = when (pager.currentPage) {
                0 -> snapshot.skillsLoading || local?.loading == true
                1 -> directory?.loading ?: snapshot.mcpLoading
                else -> snapshot.memoryLoading
            }
            val refresh: (() -> Unit)? = when {
                pager.currentPage == 1 && directory != null -> ({ scope.launch { directory.refresh(force = true) } })
                pager.currentPage == 0 && local != null -> ({ local.refresh(); onRefresh?.invoke() })
                else -> onRefresh
            }
            RefreshableContent(
                refreshing = refreshing,
                onRefresh = refresh,
                modifier = Modifier.fillMaxWidth().weight(1f).readingWallpaper(WallArea.Settings),
            ) {
                HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        when (page) {
                            0 -> SkillsSection(profile, snapshot, local, onRefresh != null)
                            1 -> if (manager != null && directory != null) {
                                PhoneMcpPage(manager, directory, adding) { adding = false }
                            } else {
                                McpServersSection(snapshot, onRefresh != null)
                            }
                            2 -> MemorySummarySection(snapshot, onRefresh != null)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SkillsSection(profile: String, snapshot: ProfileCapabilitySnapshot, local: PhoneSkillActions?, canRead: Boolean) {
    val skills = remember(local?.entries, local?.loading, local?.failed, snapshot.skills) {
        if (local == null || local.entries.isEmpty() && (local.loading || local.failed)) snapshot.skills
        else {
            val imported = local.entries.map { it.directoryItem }
            (imported + snapshot.skills.orEmpty().filter { it.category != "mobile-imports" }).distinctBy { it.name to it.category }
        }
    }
    when {
        !skills.isNullOrEmpty() -> SkillDirectory(profile, skills, local)
        local?.loading == true -> CapabilityStatus(true)
        local?.failed == true -> CapabilityStatus(false, failure = "无法读取技能")
        snapshot.skills == null -> CapabilityStatus(
            snapshot.skillsLoading || canRead && snapshot.skillsError == null,
            failure = snapshot.skillsError,
        )
        else -> CapabilityStatus(false, "暂无技能")
    }
}

@Composable
private fun McpServersSection(snapshot: ProfileCapabilitySnapshot, canRead: Boolean) {
    val servers = snapshot.mcpServers
    when {
        servers == null -> CapabilityStatus(snapshot.mcpLoading || canRead && snapshot.mcpError == null, failure = snapshot.mcpError)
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
private fun MemorySummarySection(snapshot: ProfileCapabilitySnapshot, canRead: Boolean) {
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
