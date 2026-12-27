package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconTouchButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal class MessageSearchActions(
    val conversation: (MessageFeedRow) -> Unit,
    val bot: (String) -> Unit,
    val attachment: (SafeLibraryArtifact) -> Unit,
    val scheduled: (String, String) -> Unit,
    val local: (LocalSessionSearchHit) -> Unit,
    val remote: (RemoteSessionSearchHit) -> Unit,
    val search: SessionQueryScope,
    val canListSessions: (String?) -> Boolean,
    val denied: (String?, String?) -> Boolean,
)

internal data class HomeSearchHit(
    val id: String,
    val title: String,
    val summary: String,
    val open: () -> Unit,
)

internal data class MessageSearchJobItem(
    val profile: String,
    val id: String,
    val name: String,
)

internal fun buildMessageSearchSections(
    term: String,
    roster: List<String>,
    accessible: List<String>,
    verified: List<String>,
    botLabels: Map<String, String>,
    rows: List<MessageFeedRow>,
    cached: List<LocalSessionSearchHit>,
    matches: List<RemoteSessionSearchHit>,
    artifacts: List<SafeLibraryArtifact>,
    jobs: List<MessageSearchJobItem>,
    search: SessionLookup,
    denied: (String?, String?) -> Boolean,
    onConversation: (MessageFeedRow) -> Unit,
    onLocal: (LocalSessionSearchHit) -> Unit,
    onRemote: (RemoteSessionSearchHit) -> Unit,
    onBot: (String) -> Unit,
    onAttachment: (SafeLibraryArtifact) -> Unit,
    onScheduled: (String, String) -> Unit,
): Map<String, List<HomeSearchHit>> {
    if (term.isEmpty()) return emptyMap()
    val terms = sessionSearchTerms(term)
    if (terms.isEmpty()) return emptyMap()

    fun matchesAll(value: String): Boolean {
        val folded = foldSessionSearchText(value)
        return terms.all(folded::contains)
    }
    val duplicateLabels =
        botLabels.values
            .filter(String::isNotBlank)
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys

    fun botDisplay(profile: String): String {
        val label = botLabels[profile]?.ifBlank { profile } ?: profile
        return if (label != profile && label in duplicateLabels) "$label ($profile)" else label
    }
    val sections = linkedMapOf<String, MutableList<HomeSearchHit>>()

    fun add(
        label: String,
        id: String,
        title: String,
        description: String,
        open: () -> Unit,
    ) {
        val hits = sections.getOrPut(label) { mutableListOf() }
        if (hits.none { it.id == id }) hits.add(HomeSearchHit(id, title, description, open))
    }
    val index = search.searchIndex
    val children = index?.forkChildKeys.orEmpty()
    val known = mutableSetOf<String>()
    for (row in rows) {
        val profile = row.profile ?: continue
        if (profile !in roster || !matchesAll(row.item.title)) continue
        val group = row.room != null
        val section = if (group) "群聊" else "会话"
        if (!group) {
            row.item.sessionIds.forEach { key ->
                if (key.sessionProfile() == null || key.sessionProfile() == profile) {
                    known.add(if (key.sessionProfile() == null) profileSessionKey(profile, key) else key)
                }
            }
            row.item.directoryEntry
                ?.let { entry ->
                    (index?.normalizedForRouting(entry) ?: entry).routingKeys(children)
                }?.forEach { key ->
                    if (key.sessionProfile() == null || key.sessionProfile() == profile) {
                        known.add(if (key.sessionProfile() == null) profileSessionKey(profile, key) else key)
                    }
                }
        }
        add(section, "$profile:${row.key}", row.item.title, botDisplay(profile)) { onConversation(row) }
    }

    fun readable(hit: LocalSessionSearchHit): Boolean {
        val profile = hit.entry.sessionId.sessionProfile() ?: return false
        return profile in accessible &&
            search.canRead(hit) &&
            isVerifiedDirectSource(hit.entry.source) &&
            hit.canReadPhysicalHit(search.searchIndex) { id -> !denied(profile, id) }
    }
    val authorizedLocal = cached.filter(::readable)
    val multiHistoryLineages =
        authorizedLocal
            .filter(LocalSessionSearchHit::isMessageHit)
            .groupBy { it.entry.searchLineage(children) }
            .filterValues { hits -> hits.map { it.entry.storedSessionId }.distinct().size > 1 }
            .keys
    for (hit in authorizedLocal) {
        val entry = hit.entry
        val profile = entry.sessionId.sessionProfile() ?: continue
        if (hit.isMessageHit()) {
            val lineageKey = entry.searchLineage(children)
            val physicalTag =
                if (lineageKey in multiHistoryLineages) {
                    "历史 ${entry.storedSessionId.rawSessionId().takeLast(6)}"
                } else {
                    null
                }
            val roleLabel =
                when (hit.role) {
                    "user" -> "我"
                    "assistant" -> "助手"
                    else -> null
                }
            val summary =
                listOfNotNull(
                    roleLabel,
                    botDisplay(profile),
                    entry.title.takeIf(String::isNotBlank),
                    physicalTag,
                    "已归档".takeIf { entry.archived },
                    "仅本机".takeIf { hit.messageId == null },
                ).joinToString(" · ")
            add("消息", hit.stableKey(), hit.snippet ?: entry.title, summary) { if (readable(hit)) onLocal(hit) }
        } else {
            val routed = index?.normalizedForRouting(entry) ?: entry
            val scopedKeys =
                routed.routingKeys(children).map { key ->
                    if (key.sessionProfile() == null) profileSessionKey(profile, key) else key
                }
            if (scopedKeys.none { it in known }) {
                known.addAll(scopedKeys)
                val info = listOfNotNull(botDisplay(profile), "已归档".takeIf { entry.archived }).joinToString(" · ")
                add("会话", "$profile:${entry.searchAnchor(children)}", entry.title, info) { if (readable(hit)) onLocal(hit) }
            }
        }
    }

    fun readableRemote(hit: RemoteSessionSearchHit): Boolean =
        hit.profile in verified &&
            search.canRead(hit) &&
            !denied(hit.profile, hit.sessionId) &&
            !denied(hit.profile, hit.lineageRootId)
    for (hit in matches) {
        if (!readableRemote(hit)) continue
        val id = profileSessionKey(hit.profile, hit.sessionId)
        val root = hit.searchAnchor(children)
        if (id !in known && root !in known) {
            val info =
                listOfNotNull(
                    botDisplay(hit.profile),
                    "已归档".takeIf { hit.archived },
                    "实例摘要".takeIf { hit.snippet.isNotBlank() },
                    hit.snippet.takeIf(String::isNotBlank),
                ).joinToString(" · ")
            add("会话", root, hit.title.ifBlank { "未命名对话" }, info) { if (readableRemote(hit)) onRemote(hit) }
        }
    }
    for (profile in roster) {
        val label = botLabels[profile]?.ifBlank { profile } ?: profile
        if (matchesAll(profile) || matchesAll(label)) add("Bot", profile, label, profile) { onBot(profile) }
    }
    for (item in artifacts.mapNotNull(::sanitizeLibraryArtifactForDisplay)) {
        if (item.profile !in roster || denied(item.profile, item.sessionId)) continue
        if (matchesAll(item.title) || matchesAll(item.subtitle)) {
            add("成果", "${item.profile}:${item.sessionId}:${item.id}", item.title, "${botDisplay(item.profile)} · ${item.sessionTitle}") {
                onAttachment(item)
            }
        }
    }
    for (job in jobs) {
        if (matchesAll(job.name)) {
            add("定时任务", "${job.profile}:${job.id}", job.name, botDisplay(job.profile)) { onScheduled(job.profile, job.id) }
        }
    }
    return sections
}

@Composable
internal fun MessageSearchScreen(
    profiles: BotProfileStore,
    rows: List<MessageFeedRow>,
    local: LocalSessionSearchSource,
    artifacts: List<SafeLibraryArtifact>,
    workspaces: WorkspaceReadStores,
    actions: MessageSearchActions,
    initialSearch: HistorySearchRequest? = null,
    onInitialSearch: (HistorySearchRequest) -> Unit = {},
    onBack: () -> Unit,
    onSearchEarlier: ((String) -> Unit)? = null,
    earlierMessageSearch: EarlierMessageSearchHost? = null,
) {
    val roster =
        profiles.directory
            ?.profiles
            .orEmpty()
            .takeUnless { profiles.directoryDenied }
            .orEmpty()
    val botLabels =
        roster.associateWith { profile ->
            profiles.summaries[profile]?.label?.ifBlank { profile } ?: profile
        }
    val jobs =
        roster.flatMap { profile ->
            key(profile) {
                val cache = workspaces.forProfile(profile)
                val update by cache.accessRevision.collectAsState()
                remember(cache, update) {
                    cache
                        .cachedJobs()
                        .orEmpty()
                        .filter { (it.profile == null || it.profile == profile) && !cache.cannotReadJob(it.id) }
                        .map { MessageSearchJobItem(profile = profile, id = it.id, name = it.name) }
                }
            }
        }
    MessageSearchContent(
        roster = roster,
        directoryVerified = profiles.directoryVerified,
        directoryDenied = profiles.directoryDenied,
        botLabels = botLabels,
        rows = rows,
        local = local,
        artifacts = artifacts,
        jobs = jobs,
        search = actions.search,
        canListSessions = actions.canListSessions,
        denied = actions.denied,
        onConversation = actions.conversation,
        onBot = actions.bot,
        onAttachment = actions.attachment,
        onScheduled = actions.scheduled,
        onLocal = actions.local,
        onRemote = actions.remote,
        initialSearch = initialSearch,
        onInitialSearch = onInitialSearch,
        onBack = onBack,
        onSearchEarlier = onSearchEarlier,
        earlierMessageSearch = earlierMessageSearch,
    )
}

@Composable
internal fun MessageSearchContent(
    roster: List<String>,
    directoryVerified: Boolean,
    directoryDenied: Boolean,
    botLabels: Map<String, String>,
    rows: List<MessageFeedRow>,
    local: LocalSessionSearchSource,
    artifacts: List<SafeLibraryArtifact>,
    jobs: List<MessageSearchJobItem>,
    search: SessionLookup,
    canListSessions: (String?) -> Boolean,
    denied: (String?, String?) -> Boolean,
    onConversation: (MessageFeedRow) -> Unit,
    onBot: (String) -> Unit,
    onAttachment: (SafeLibraryArtifact) -> Unit,
    onScheduled: (String, String) -> Unit,
    onLocal: (LocalSessionSearchHit) -> Unit,
    onRemote: (RemoteSessionSearchHit) -> Unit,
    initialSearch: HistorySearchRequest? = null,
    onInitialSearch: (HistorySearchRequest) -> Unit = {},
    onBack: () -> Unit,
    onSearchEarlier: ((String) -> Unit)? = null,
    earlierMessageSearch: EarlierMessageSearchHost? = null,
) {
    val colors = MaterialTheme.colorScheme
    val scaled = HermesDesign.windowProfile.metrics.isFontScaled
    var text by rememberSaveable { mutableStateOf("") }
    val term = text.trim()
    val terms = remember(term) { sessionSearchTerms(term) }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    val queryAllowed = term.fitsRemoteSessionSearch()
    var localAttempt by remember(term) { mutableIntStateOf(0) }
    val accessible = roster.filter(canListSessions)
    val verified = accessible.filter { directoryVerified && it in search.participants }
    // Never queue a keyword for a future grant, resume, rotation or reconnect.
    var requestedTerm by remember(search, verified) { mutableStateOf<String?>(null) }
    var attempt by remember(search, verified) { mutableIntStateOf(0) }
    val localGuard = remember { SidebarSearchRequestGuard() }
    val remoteGuard = remember { SidebarSearchRequestGuard() }

    fun lookup(keyword: String) {
        requestedTerm = keyword.takeIf { it.fitsRemoteSessionSearch() && verified.isNotEmpty() }
        attempt++
    }
    LaunchedEffect(initialSearch) {
        if (initialSearch != null) {
            category = null
            text = initialSearch.query
            requestedTerm = null
            if (initialSearch.search === search) lookup(text.trim())
            onInitialSearch(initialSearch)
        }
    }
    val requested = requestedTerm == term && queryAllowed && verified.isNotEmpty()
    val revision by local.revision.collectAsState()
    val localBranches = search.searchIndex?.forkChildKeys.orEmpty()
    var cached by remember(local, search, roster, term, localBranches) { mutableStateOf(emptyList<LocalSessionSearchHit>()) }
    var cachedRevision by remember(local, search, roster, term, localBranches) { mutableStateOf<Long?>(null) }
    var matches by remember(search, verified, term) { mutableStateOf(emptyList<RemoteSessionSearchHit>()) }
    var failed by remember(search, verified, term) { mutableIntStateOf(0) }
    var localError by remember(local, term) { mutableStateOf(false) }
    var readingLocal by remember(local, term) { mutableStateOf(term.isNotEmpty()) }
    var loading by remember(search, verified, term) { mutableStateOf(false) }
    val indexPosition = rememberLazyListState()
    val expandedPosition = rememberLazyListState()

    LaunchedEffect(local, term, search, roster, revision, localAttempt, localBranches) {
        if (term.isEmpty()) {
            localGuard.invalidate()
            cached = emptyList()
            cachedRevision = null
            localError = false
            readingLocal = false
            return@LaunchedEffect
        }
        val scopeKey = "$revision:$localAttempt:${roster.joinToString(",")}"
        val token = localGuard.begin(term, scopeKey)
        readingLocal = true
        delay(150)
        if (!localGuard.isCurrent(token, term, scopeKey)) return@LaunchedEffect
        try {
            val results = local.search(term, localBranches)
            coroutineContext.ensureActive()
            if (!localGuard.isCurrent(token, term, scopeKey)) return@LaunchedEffect
            cached = results
            cachedRevision = revision
            localError = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!localGuard.isCurrent(token, term, scopeKey)) return@LaunchedEffect
            if (cachedRevision != revision) cached = emptyList()
            localError = true
        }
        if (localGuard.isCurrent(token, term, scopeKey)) readingLocal = false
    }
    LaunchedEffect(term, search, verified, attempt, requested) {
        if (!requested) {
            remoteGuard.invalidate()
            matches = emptyList()
            failed = 0
            loading = false
            return@LaunchedEffect
        }
        val scopeKey = "${verified.joinToString(",")}:$attempt"
        val token = remoteGuard.begin(term, scopeKey)
        loading = true
        failed = 0
        // One request scope fixes the network epoch for all authorized Bots.
        val result = search.search(term, profile = null, external = false, manual = true)
        coroutineContext.ensureActive()
        if (!remoteGuard.isCurrent(token, term, scopeKey)) return@LaunchedEffect
        if (result.isSuccess) {
            val page = result.getOrThrow()
            failed = page.unavailable
            matches = page.hits.filter { it.profile in verified && isVerifiedDirectSource(it.source) }
        } else {
            failed = verified.size
        }
        loading = false
    }

    fun back() {
        if (category != null) category = null else onBack()
    }
    BackHandler(enabled = LocalPaneBackEnabled.current) { back() }
    val sections =
        buildMessageSearchSections(
            term = term,
            roster = roster,
            accessible = accessible,
            verified = verified,
            botLabels = botLabels,
            rows = rows,
            cached = cached,
            matches = matches,
            artifacts = artifacts,
            jobs = jobs,
            search = search,
            denied = denied,
            onConversation = onConversation,
            onLocal = onLocal,
            onRemote = onRemote,
            onBot = onBot,
            onAttachment = onAttachment,
            onScheduled = onScheduled,
        )
    val incomplete = !directoryVerified || accessible.size != roster.size || failed > 0 || localError
    LaunchedEffect(term) {
        indexPosition.requestScrollToItem(0)
        expandedPosition.requestScrollToItem(0)
    }
    Column(Modifier.fillMaxSize()) {
        HermesPageTopBar(category ?: "搜索", ::back)
        OutlinedTextField(
            value = text,
            onValueChange = {
                if (term != it.trim()) requestedTerm = null
                text = it
                category = null
            },
            label = { Text("搜索会话、消息或 Bot") },
            trailingIcon = {
                if (text.isNotEmpty()) {
                    HermesIconTouchButton(
                        icon = HermesIcon.Close,
                        contentDescription = "清空搜索",
                        onClick = {
                            localGuard.invalidate()
                            remoteGuard.invalidate()
                            requestedTerm = null
                            text = ""
                            category = null
                        },
                    )
                }
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp).testTag("message-search-results"),
            state = if (category == null) indexPosition else expandedPosition,
        ) {
            if (term.isEmpty()) {
                item(key = "hint") {
                    Text(
                        "输入关键词查找对话、群聊、消息、Bot、成果或定时任务。",
                        modifier = Modifier.padding(vertical = 12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                // Render direct hits first so large fonts + IME never bury results under scope banners.
                for (label in listOf("会话", "消息", "Bot", "群聊", "成果", "定时任务")) {
                    val hits = sections[label].orEmpty()
                    if (hits.isEmpty() || category != null && label != category) continue
                    if (category == null) {
                        item(key = "section-$label") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SettingsSectionHeader("$label · ${hits.size}", Modifier.weight(1f))
                                if (hits.size > 3) {
                                    TextButton(
                                        onClick = { category = label },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) { Text("更多") }
                                }
                            }
                        }
                    } else {
                        item(key = "expanded-header-$label") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SettingsSectionHeader("$label · ${hits.size}", Modifier.weight(1f))
                                TextButton(
                                    onClick = { category = null },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("全部结果") }
                            }
                        }
                    }
                    items(if (category == null) hits.take(3) else hits, key = { "$label:${it.id}" }) { hit ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(onClick = {
                                    if (term == text.trim()) hit.open()
                                })
                                .padding(horizontal = 8.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                highlightSearchSnippet(hit.title, terms, colors.primary),
                                maxLines = if (scaled) 4 else 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                highlightSearchSnippet(hit.summary, terms, colors.primary),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = if (scaled) 3 else 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                if (localError) {
                    item(key = "local-error") {
                        Column {
                            Text(
                                "本机消息暂时无法读取。请重试读取或检查手机存储空间。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                            TextButton(
                                onClick = { localAttempt++ },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text("重新搜索本机") }
                        }
                    }
                }
                if (!loading &&
                    !readingLocal &&
                    !localError &&
                    (sections.isEmpty() || category?.let { sections[it].isNullOrEmpty() } == true)
                ) {
                    item(key = "empty") {
                        Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            val status =
                                when {
                                    directoryDenied -> "没有查看权限"
                                    !requested -> "本机没有匹配的记录"
                                    incomplete -> "已读取的记录中没有匹配项"
                                    else -> "没有匹配的记录"
                                }
                            Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                            if (category != null) {
                                TextButton(
                                    onClick = { category = null },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("全部结果") }
                            }
                        }
                    }
                }
                item(key = "local-scope") {
                    Text(
                        "本机结果仅包含已加载并保存的消息，不会自动联网读取私聊。",
                        modifier = Modifier.padding(top = 8.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                if (!queryAllowed) {
                    item(key = "query-limit") {
                        Text(
                            "服务器搜索限 200 字。已搜索本机已加载记录，可缩短关键词后再搜索实例。",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (directoryDenied) {
                    item(key = "directory-denied") {
                        Text(
                            "没有查看权限。请刷新名单或联系管理员恢复权限，本机草稿与阅读位置已保留。",
                            modifier = Modifier.padding(vertical = 6.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                } else if (!directoryVerified) {
                    item(key = "directory-unverified") {
                        Text(
                            "Bot 名单尚未核实，当前仅搜索本机已加载记录。请检查网络后刷新目录。",
                            modifier = Modifier.padding(vertical = 4.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                } else if (accessible.size < roster.size) {
                    item(key = "partial-access") {
                        Text(
                            "部分 Bot 暂无查看权限，未纳入搜索。",
                            modifier = Modifier.padding(vertical = 4.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (queryAllowed && verified.isNotEmpty()) {
                    item(key = "server-search") {
                        Text(
                            "实例搜索范围 · ${verified.size} 个 Bot 的私聊，含已归档",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                        when {
                            loading -> ResponseWaitingDots(LocalPalette.current, "正在搜索当前实例")
                            failed > 0 ->
                                Column {
                                    Text(
                                        "$failed 个 Bot 未能返回结果。请检查连接后重试，本机草稿和阅读位置不受影响。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                    TextButton(
                                        onClick = { lookup(term) },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) { Text("重新搜索当前实例") }
                                }
                            !requested ->
                                TextButton(
                                    onClick = { lookup(term) },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) { Text("在当前实例中搜索") }
                            else -> Text("已搜索当前实例", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    }
                }
                if (queryAllowed && verified.isEmpty() && !directoryDenied) {
                    item(key = "local-only") {
                        Text(
                            "当前仅搜索本机记录",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                if (earlierMessageSearch != null && !directoryDenied) {
                    item(key = "search-earlier") {
                        val readableLocalHits = cached.filter { search.canRead(it) }
                        EarlierMessageSearchPanel(
                            host = earlierMessageSearch,
                            query = term,
                            localHits = readableLocalHits,
                            selectedBotProfile = null,
                            includeExternalChannels = false,
                        )
                    }
                } else if (onSearchEarlier != null && !directoryDenied && accessible.isNotEmpty()) {
                    item(key = "search-earlier") {
                        TextButton(
                            onClick = { if (term == text.trim()) onSearchEarlier(term) },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text("查找更早消息") }
                    }
                }
            }
        }
    }
}
