package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.HermesWallpaperArea
import kotlinx.coroutines.flow.distinctUntilChanged

internal class MessageHomeActions(
    val newPrivate: (String) -> Unit,
    val newGroup: (HostedGroupRoom) -> Unit,
    val newStage: (String, WorkgroupProposal) -> Unit,
    val refresh: () -> Unit,
    val fetchingRooms: Boolean = false,
    val loadArchived: () -> Unit,
    val settings: () -> Unit,
    val partners: () -> Unit,
    val directory: () -> Unit,
    val sites: ServerSwitcher,
    val pending: @Composable () -> Unit,
    val recheck: @Composable () -> Unit = {},
)

internal fun ConversationFilter.includes(row: MessageFeedRow): Boolean =
    !row.archived &&
        when (this) {
            ConversationFilter.Recent -> true
            ConversationFilter.Pinned -> row.pinned
            ConversationFilter.Drafts -> row.item.hasLocalDraft || row.local?.hasComposerDraft == true
            ConversationFilter.Groups -> row.room != null
        }

@Composable
internal fun ConversationPane(
    profiles: BotProfileStore,
    organization: SessionOrganization,
    markers: MessageReadState,
    mutations: SidebarMutationCallbacks,
    actions: HomeConversationActions,
    rows: List<MessageFeedRow>,
    active: Boolean,
    onNew: () -> Unit,
    showAll: () -> Unit,
    onRetry: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "最近对话",
                Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            HermesIconButton(AppIconName.Menu, "全部对话和筛选", showAll)
            HermesIconButton(AppIconName.NewChat, stringResource(R.string.parity_chat_new), onNew)
        }
        Box(Modifier.weight(1f).readingWallpaper(HermesWallpaperArea.Messages)) {
            MessageList(
                rows = rows.filter(ConversationFilter.Recent::includes),
                profiles = profiles,
                organization = organization,
                markers = markers,
                callbacks = mutations,
                actions = actions,
                minimal = false,
                active = active,
                emptyText =
                    when {
                        profiles.directoryDenied -> "当前账号无权读取伙伴"
                        profiles.directoryError.isNotBlank() -> "暂时无法读取伙伴"
                        !profiles.directoryVerified -> null
                        else -> "还没有最近对话"
                    },
                onRetry = onRetry?.takeIf { profiles.directoryError.isNotBlank() && !profiles.directoryDenied },
            )
        }
    }
}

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
    covered: Boolean,
    catalog: InboxProjects,
    gateway: NativeGateway,
    onUnauthorized: () -> Unit,
    search: @Composable () -> Unit,
    projects: @Composable () -> Unit,
    creationModels: ((String) -> BotCreationCatalog)? = null,
    onBackFromArchive: (() -> Unit)? = null,
    peerCoordinator: GroupPeerCoordinator? = null,
    onSearch: () -> Unit = { navigation.page = HomePage.Search },
) {
    val page = navigation.page
    val minimal = mode == UsageMode.Minimal
    val historyActions = remember(page) { ConversationSwipes() }

    fun back() {
        if (historyActions.dismissAll()) return
        if (page == HomePage.Archived && onBackFromArchive != null) return onBackFromArchive()
        if (page == HomePage.Projects) return navigation.closeProjects()
        navigation.page = if (minimal || page == HomePage.Messages) HomePage.Chat else HomePage.Messages
    }
    BackHandler(LocalPaneBackEnabled.current && !covered) { back() }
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
                else -> "还没有对话，点右上角的加号开始"
            }
        when (page) {
            HomePage.CreateBot -> BotCreateScreen(profiles, preferences, creator, ::back, home.newPrivate, creationModels)
            HomePage.Templates, HomePage.CreateGroup ->
                NewGroupScreen(page == HomePage.Templates, presets, groups, profiles, home.newGroup, home.newStage, ::back, peerCoordinator)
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
                            emptyText = error ?: if (archived) "暂无归档记录" else "暂无历史对话",
                            active = !covered,
                            swiped = historyActions,
                            onRetry = home.refresh.takeIf { error != null && !profiles.directoryDenied },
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
                val filters = ConversationFilter.entries
                val pager = rememberPagerState(initialPage = navigation.filter.ordinal) { filters.size }
                val position = { pager.currentPage + pager.currentPageOffsetFraction }
                val reducedMotion = rememberReducedMotion()

                fun selectTab(next: ConversationFilter) {
                    if (next == navigation.filter) return
                    navigation.filter = next
                    preferences.setMessageTab(navigation.groups)
                }
                var programmaticTarget by remember { mutableStateOf<Int?>(null) }
                LaunchedEffect(pager) {
                    snapshotFlow { Triple(pager.settledPage, pager.isScrollInProgress, programmaticTarget) }
                        .distinctUntilChanged()
                        .collect { (settled, scrolling, pending) ->
                            if (!scrolling && (pending == null || pending == settled)) {
                                selectTab(filters[settled])
                            }
                        }
                }
                LaunchedEffect(navigation.filter) {
                    val target = navigation.filter.ordinal
                    if (target != pager.currentPage || target != pager.settledPage) {
                        programmaticTarget = target
                        try {
                            if (reducedMotion) pager.scrollToPage(target) else pager.animateScrollToPage(target)
                        } finally {
                            if (programmaticTarget == target) programmaticTarget = null
                        }
                    }
                }
                ConversationListFrame(
                    position = position,
                    visible = !covered,
                    header = {
                        MessagesHeader(
                            navigation.filter,
                            screenWidth,
                            screenHeight,
                            bots,
                            !creator.denied && profiles.directoryVerified,
                            verifying = !profiles.directoryVerified && !profiles.directoryDenied && profiles.directoryError.isBlank(),
                            position = position,
                            onBackToChat = ::back,
                            onSelectTab = ::selectTab,
                            catalog = catalog,
                            filter = filter,
                            selectProject = {
                                navigation.projectFilter = it
                                selectTab(ConversationFilter.Recent)
                            },
                            manageProjects = navigation::openProjects,
                            onHistory = { navigation.page = HomePage.History },
                            onArchived = { navigation.page = HomePage.Archived },
                            onPartners = home.partners,
                            onDirectory = home.directory,
                            onSearch = onSearch,
                            onChat = home.newPrivate,
                            onCreateBot = { navigation.page = HomePage.CreateBot },
                            onCreateGroup = { navigation.page = HomePage.CreateGroup },
                            onTemplates = { navigation.page = HomePage.Templates },
                            sites = home.sites,
                        )
                        if (navigation.filter == ConversationFilter.Recent && filter == null) home.recheck()
                        state.hint?.let { hint ->
                            HermesStateBanner(
                                title = hint,
                                tone = HermesStateTone.Neutral,
                                icon = HermesIcon.Info,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            )
                        }
                    },
                ) {
                    PullToRefreshBox(
                        isRefreshing = directory.manualRefreshing || home.fetchingRooms,
                        onRefresh = {
                            if (filter != null && navigation.filter == ConversationFilter.Recent && !catalog.loading) catalog.refresh()
                            home.refresh()
                        },
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        HorizontalPager(
                            state = pager,
                            modifier = Modifier.fillMaxSize(),
                        ) { index ->
                            val current = filters[index]
                            val project = filter.takeIf { current == ConversationFilter.Recent }
                            val positionState = key(project?.project?.key) { rememberLazyListState() }
                            val (showing, emptyText) =
                                if (project != null) {
                                    projectFeed(gateway, catalog, project, rows, onUnauthorized)
                                } else {
                                    val label =
                                        when {
                                            error != null || empty == null || roster.isEmpty() -> empty
                                            current == ConversationFilter.Pinned -> "没有置顶对话。长按对话可置顶。"
                                            current == ConversationFilter.Drafts -> "没有未发出的草稿"
                                            current == ConversationFilter.Groups -> if (home.fetchingRooms) null else "暂无群聊"
                                            else -> empty
                                        }
                                    rows.filter(current::includes) to label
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
                                state = positionState,
                                active = pager.settledPage == index && !covered,
                                underNavigation = false,
                                onRetry =
                                    if (error != null && !profiles.directoryDenied) {
                                        {
                                            if (filter != null && navigation.filter == ConversationFilter.Recent && !catalog.loading) {
                                                catalog.refresh()
                                            }
                                            home.refresh()
                                        }
                                    } else {
                                        null
                                    },
                            )
                        }
                    }
                }
            }
            HomePage.Chat -> Unit
        }
    }
}
