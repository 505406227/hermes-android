package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

internal class MessageHomeActions(
    val tab: (HomeTab) -> Unit,
    val newPrivate: (String) -> Unit,
    val newGroup: (HostedGroupRoom) -> Unit,
    val newStage: (String, WorkgroupProposal) -> Unit,
    val refresh: () -> Unit,
    val fetchingRooms: Boolean = false,
    val loadArchived: () -> Unit,
    val settings: () -> Unit,
    val sites: ServerSwitcher,
    val pending: @Composable () -> Unit,
    val recheck: @Composable () -> Unit = {},
)

@Composable
private fun HomeViewport(
    covered: Boolean,
    content: @Composable BoxWithConstraintsScope.() -> Unit,
) {
    val exposure = if (covered) Modifier.clearAndSetSemantics {} else Modifier
    CompositionLocalProvider(
        LocalAvatarPageVisible provides !covered,
        LocalPaneBackEnabled provides (LocalPaneBackEnabled.current && !covered),
    ) {
        BoxWithConstraints(
            exposure
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .systemBarsPadding()
                .imePadding(),
            content = content,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MobileHome(
    navigation: MobileNavigation,
    mode: UsageMode,
    state: ChatState,
    groups: HostedGroups,
    profiles: BotProfileStore,
    preferences: BotProfilePreferences,
    creator: DashboardBotCreator,
    presets: GroupPresets,
    organization: SessionOrganization,
    markers: MessageReadState,
    rows: List<MessageFeedRow>,
    mutations: SidebarMutationCallbacks,
    actions: HomeConversationActions,
    home: MessageHomeActions,
    navigationPosition: SlidingMotion,
    covered: Boolean,
    catalog: InboxProjects,
    gateway: NativeGateway,
    onUnauthorized: () -> Unit,
    search: @Composable () -> Unit,
    projects: @Composable () -> Unit,
    creationModels: ((String) -> BotCreationCatalog)? = null,
    onBackFromArchive: (() -> Unit)? = null,
) {
    val page = navigation.page
    val colors = MaterialTheme.colorScheme
    val minimal = mode == UsageMode.Minimal
    val historyActions = remember(page) { ConversationSwipes() }

    fun back() {
        if (historyActions.dismissAll()) return
        if (page == HomePage.Archived && onBackFromArchive != null) return onBackFromArchive()
        navigation.page = if (minimal) HomePage.Chat else HomePage.Messages
    }
    BackHandler(LocalPaneBackEnabled.current && !covered && page != HomePage.Messages) { back() }
    HomeViewport(covered) {
        val screenWidth = maxWidth
        val screenHeight = maxHeight
        val roster = profiles.directory?.profiles.orEmpty()
        val directory = state.directory
        val error =
            when {
                profiles.directoryDenied -> "当前账号没有读取 Bot 的权限"
                profiles.directoryError.isNotBlank() -> "暂时无法连接"
                directory.error != null -> "暂时无法打开会话"
                else -> null
            }
        val empty =
            when {
                error != null -> error
                !profiles.directoryVerified -> null
                roster.isEmpty() -> "当前账号还没有可用的 Bot"
                directory.loading && !directory.hasResult -> null
                else -> "暂无私聊"
            }
        when (page) {
            HomePage.CreateBot -> BotCreateScreen(profiles, preferences, creator, ::back, home.newPrivate, creationModels)
            HomePage.Templates, HomePage.CreateGroup ->
                NewGroupScreen(page == HomePage.Templates, presets, groups, profiles, home.newGroup, home.newStage, ::back)
            HomePage.Search -> search()
            HomePage.Projects -> projects()
            HomePage.Archived, HomePage.History -> {
                val archived = page == HomePage.Archived
                LaunchedEffect(archived) { if (archived) home.loadArchived() }
                Column {
                    HermesPageTopBar(if (archived) "已归档" else "历史会话", onBack = ::back) {
                        if (!archived) TextButton(onClick = home.settings) { Text("设置") }
                    }
                    if (minimal) home.pending()
                    if (!archived) home.recheck()
                    PullToRefreshBox(
                        isRefreshing = directory.manualRefreshing || home.fetchingRooms,
                        onRefresh = home.refresh,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        MessageList(
                            rows = rows.filter { it.archived == archived && (!minimal || it.room == null) },
                            profiles = profiles,
                            organization = organization,
                            markers = markers,
                            callbacks = mutations,
                            actions = actions,
                            minimal = minimal,
                            emptyText = error ?: if (archived) "暂无归档记录" else "暂无历史私聊",
                            active = !covered,
                            swiped = historyActions,
                        )
                    }
                }
            }
            HomePage.Messages -> {
                val lastUsed =
                    rows.filter { it.room == null }.groupBy { it.profile }.mapValues { (_, list) -> list.maxOf { it.summary.time } }
                val bots =
                    roster
                        .takeIf { profiles.directoryVerified && !profiles.directoryDenied }
                        .orEmpty()
                        .filterNot { it in profiles.chatUnavailable }
                        .sortedByDescending { lastUsed[it] ?: 0 }
                        .map { id ->
                            SidebarBotFilterOption(id, profiles.summaries[id]?.label ?: id, profiles.avatars[id])
                        }
                val filter = catalog.availableProjects().singleOrNull { it.project.key == navigation.projectFilter }
                val pager = rememberPagerState(initialPage = if (navigation.groups) 1 else 0) { 2 }
                val position = { pager.currentPage + pager.currentPageOffsetFraction }
                val reducedMotion = rememberReducedMotion()
                fun selectTab(group: Boolean) {
                    if (group == navigation.groups) return
                    navigation.groups = group
                    preferences.setMessageTab(group)
                }
                LaunchedEffect(pager.settledPage) { selectTab(pager.settledPage == 1) }
                LaunchedEffect(navigation.groups) {
                    val target = if (navigation.groups) 1 else 0
                    if (target != pager.settledPage) {
                        if (reducedMotion) pager.scrollToPage(target) else pager.animateScrollToPage(target)
                    }
                }
                val privatePosition = key(filter?.project?.key) { rememberLazyListState() }
                val groupPosition = rememberLazyListState()
                HomeFrame(
                    tab = HomeTab.Messages,
                    select = home.tab,
                reads = actions.reads,
                navigationPosition = navigationPosition,
                position = position,
                visible = !covered,
                    header = {
                        MessagesHeader(
                            navigation.groups,
                            screenWidth,
                            screenHeight,
                            bots,
                            !creator.denied && profiles.directoryVerified,
                            verifying = !profiles.directoryVerified && !profiles.directoryDenied && profiles.directoryError.isBlank(),
                            position = position,
                            onSelectTab = ::selectTab,
                            catalog = catalog,
                            filter = filter,
                            selectProject = { navigation.projectFilter = it },
                            manageProjects = { navigation.page = HomePage.Projects },
                            onSearch = { navigation.page = HomePage.Search },
                            onChat = home.newPrivate,
                            onCreateBot = { navigation.page = HomePage.CreateBot },
                            onCreateGroup = { navigation.page = HomePage.CreateGroup },
                            onTemplates = { navigation.page = HomePage.Templates },
                            sites = home.sites,
                        )
                        if (!navigation.groups && filter == null) home.recheck()
                        state.hint?.let { hint ->
                            Text(
                                hint,
                                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    },
                ) {
                    PullToRefreshBox(
                        isRefreshing = directory.manualRefreshing || home.fetchingRooms,
                        onRefresh = {
                            if (filter != null && !navigation.groups && !catalog.loading) catalog.refresh()
                            home.refresh()
                        },
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        HorizontalPager(
                            state = pager,
                            modifier = Modifier.fillMaxSize().underNavigation()
                                .fadeReadingEdges().recordReadingLayer(LocalReadingLayer.current),
                        ) { index ->
                            val group = index == 1
                            val (showing, emptyText) =
                                if (!group && filter != null) {
                                    projectFeed(gateway, catalog, filter, rows, onUnauthorized)
                                } else {
                                    val label = if (group && error == null) { if (home.fetchingRooms) null else "暂无群聊" } else empty
                                    rows.filter { !it.archived && (it.room != null) == group } to label
                                }
                            MessageList(
                                rows = showing,
                                profiles = profiles,
                                organization = organization,
                                markers = markers,
                                callbacks = mutations,
                                actions = actions,
                                minimal = false,
                                emptyText = emptyText,
                                state = if (group) groupPosition else privatePosition,
                                active = pager.settledPage == index && !covered,
                                underNavigation = true,
                            )
                        }
                    }
                }
            }
            HomePage.Chat -> Unit
        }
    }
}
