package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

internal enum class SidebarSearchMode {
    CloudFullText,
    CloudSearching,
    LocalOfflineFallback,
    LocalErrorFallback,
}

@Immutable
internal data class SidebarSearchMatchRow(
    val item: SessionSidebarItem,
    val snippet: String?,
    val fromCloud: Boolean,
    val archived: Boolean = false,
)

/**
 * Monotonic request guard ensuring late/stale search responses after a query change or Bot filter
 * switch are strictly discarded and never overwrite newer results.
 */
internal class SidebarSearchRequestGuard {
    private var generation: Long = 0L
    private var activeQuery: String = ""
    private var activeProfile: String? = null

    fun begin(
        query: String,
        profile: String?,
    ): Long {
        generation++
        activeQuery = query
        activeProfile = profile
        return generation
    }

    fun invalidate() {
        generation++
        activeQuery = ""
        activeProfile = null
    }

    fun isCurrent(
        token: Long,
        query: String,
        profile: String?,
    ): Boolean = token == generation && query == activeQuery && profile == activeProfile
}

internal fun mergeSidebarSearchResults(
    visible: List<SessionSidebarItem>,
    localHits: List<LocalSessionSearchHit>,
    remoteHits: List<RemoteSessionSearchHit>,
    terms: List<String>,
    selectedBotProfile: String? = null,
    includeExternalChannels: Boolean = false,
    onLocalHit: (LocalSessionSearchHit) -> Unit = {},
    onRemoteHit: (RemoteSessionSearchHit) -> Unit = {},
): List<SidebarSearchMatchRow> {
    fun profileAllowed(profile: String?): Boolean {
        if (selectedBotProfile == null) return true
        return profile == selectedBotProfile
    }

    fun channelAllowed(source: String?): Boolean = includeExternalChannels || !isExternalChannelSource(source)

    val filteredVisible =
        visible.filter { row ->
            profileAllowed(row.resolvedProfileName()) && channelAllowed(row.sourceChannel)
        }
    val identities = mutableMapOf<String, SessionSidebarItem>()
    filteredVisible.forEach { row ->
        row.sessionIds.forEach { identities.putIfAbsent(it, row) }
        row.directoryEntry?.allKnownKeys()?.forEach { identities.putIfAbsent(it, row) }
    }

    val mergedByKey = linkedMapOf<String, SidebarSearchMatchRow>()

    // 1) Cloud full-text hits first (authoritative snippets & remote archived matches)
    for (hit in remoteHits) {
        if (!profileAllowed(hit.profile) || !channelAllowed(hit.source)) continue
        val compositeId = profileSessionKey(hit.profile, hit.sessionId)
        val compositeRoot = profileSessionKey(hit.profile, hit.lineageRootId.ifBlank { hit.sessionId })
        val known = identities[compositeId] ?: identities[compositeRoot] ?: identities[hit.sessionId]
        val mergedSource =
            resolveSessionSourceChannel(hit.source, known?.sourceChannel, known?.directoryEntry?.source)
        val entry =
            known?.directoryEntry?.let { existing ->
                if (!mergedSource.isNullOrBlank()) existing.copy(source = mergedSource) else existing
            } ?: DirectorySession(
                sessionId = compositeId,
                aliases = setOf(compositeId, compositeRoot),
                title = hit.title.ifBlank { "未命名会话" },
                startedAt = hit.lastActiveAt,
                running = false,
                lastActiveAt = hit.lastActiveAt,
                storedSessionId = compositeId,
                lineageRootId = compositeRoot,
                source = hit.source,
            )
        val item =
            known?.copy(
                title = hit.title.ifBlank { known.title },
                onSelect = { onRemoteHit(hit) },
                directoryEntry = entry,
                sourceChannel = mergedSource,
                status = if (isExternalChannelSource(mergedSource)) "仅查看" else known.status,
                cloudArchived = hit.archived || known.cloudArchived,
                profileName = hit.profile.ifBlank { known.resolvedProfileName() },
            ) ?: SessionSidebarItem(
                key = "session:$compositeRoot",
                title = hit.title.ifBlank { "未命名会话" },
                status = if (isExternalChannelSource(hit.source)) "仅查看" else null,
                selected = false,
                lastActiveAt = hit.lastActiveAt,
                onSelect = { onRemoteHit(hit) },
                directoryEntry = entry,
                sessionIds = setOf(compositeId, compositeRoot),
                profileName = hit.profile,
                sourceChannel = hit.source.takeIf(String::isNotBlank),
                cloudArchived = hit.archived,
            )
        mergedByKey.putIfAbsent(
            item.key,
            SidebarSearchMatchRow(
                item = item,
                snippet = hit.snippet.takeIf(String::isNotBlank),
                fromCloud = true,
                archived = hit.archived,
            ),
        )
    }

    // 2) Local SQLite full-text hits (deduplicated against cloud hits by item key)
    val localIndexed = linkedMapOf<String, SidebarSearchMatchRow>()
    for (hit in localHits) {
        val entry = hit.entry
        val profile = entry.sessionId.sessionProfile()
        if (!profileAllowed(profile)) continue
        val known =
            identities[entry.storedSessionId] ?: identities[entry.sessionId] ?: identities[entry.lineageRootId]
                ?: entry.aliases.firstNotNullOfOrNull(identities::get)
        val localSource = resolveSessionSourceChannel(entry.source, known?.sourceChannel, known?.directoryEntry?.source)
        if (!channelAllowed(localSource)) continue
        if (known != null &&
            hit.snippet == null &&
            known.title != entry.title &&
            !terms.all(foldSessionSearchText(known.title)::contains)
        ) {
            continue
        }
        val item =
            known?.copy(
                onSelect = { onLocalHit(hit) },
                sourceChannel = localSource,
                directoryEntry =
                    known.directoryEntry?.let { existing ->
                        if (!localSource.isNullOrBlank()) existing.copy(source = localSource) else existing
                    },
                status = if (isExternalChannelSource(localSource)) "仅查看" else known.status,
            ) ?: SessionSidebarItem(
                key = "session:${entry.lineageRootId}",
                title = entry.title,
                status = if (entry.isExternalChannel) "仅查看" else null,
                selected = false,
                lastActiveAt = entry.lastActiveAt,
                onSelect = { onLocalHit(hit) },
                directoryEntry = entry,
                profileName = profile,
                sourceChannel = entry.source.takeIf(String::isNotBlank),
            )
        if (item.key !in mergedByKey) {
            localIndexed.putIfAbsent(
                item.key,
                SidebarSearchMatchRow(item = item, snippet = hit.snippet, fromCloud = false, archived = item.cloudArchived),
            )
        }
    }

    // 3) Preserve visible ordering for title/local matches, append cloud + remaining local matches
    return buildList {
        addAll(mergedByKey.values)
        val seenKeys = mergedByKey.keys.toMutableSet()
        for (item in filteredVisible) {
            if (item.key in seenKeys) continue
            val stored = localIndexed.remove(item.key)
            if (stored != null) {
                add(stored)
                seenKeys.add(item.key)
            } else if (terms.isNotEmpty() && terms.all(foldSessionSearchText(item.title)::contains)) {
                add(SidebarSearchMatchRow(item = item, snippet = null, fromCloud = false, archived = item.cloudArchived))
                seenKeys.add(item.key)
            }
        }
        localIndexed.values.forEach { row ->
            if (seenKeys.add(row.item.key)) add(row)
        }
    }
}

internal fun highlightSearchSnippet(
    snippet: String,
    terms: List<String>,
    highlightColor: Color,
): AnnotatedString =
    buildAnnotatedString {
        if (terms.isEmpty() || snippet.isEmpty()) {
            append(snippet)
            return@buildAnnotatedString
        }
        val lower = snippet.lowercase()
        val ranges = mutableListOf<IntRange>()
        for (term in terms.filter { it.isNotBlank() }) {
            val t = term.lowercase()
            var start = 0
            while (start < lower.length) {
                val found = lower.indexOf(t, start)
                if (found < 0) break
                ranges += found until (found + t.length)
                start = found + t.length
            }
        }
        if (ranges.isEmpty()) {
            append(snippet)
            return@buildAnnotatedString
        }
        ranges.sortBy { it.first }
        var cursor = 0
        for (range in ranges) {
            val s = range.first.coerceAtLeast(cursor)
            val e = (range.last + 1).coerceAtMost(snippet.length)
            if (s >= e) continue
            if (s > cursor) append(snippet.substring(cursor, s))
            withStyle(SpanStyle(color = highlightColor, fontWeight = FontWeight.SemiBold)) {
                append(snippet.substring(s, e))
            }
            cursor = e
        }
        if (cursor < snippet.length) append(snippet.substring(cursor))
    }

@Composable
internal fun SidebarSearchField(
    palette: Palette,
    query: String,
    onQuery: (String) -> Unit,
    editing: Boolean,
    onActivate: () -> Unit,
    onFinishEditing: () -> Unit,
    cloudSearchEnabled: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val searchLabel = if (cloudSearchEnabled) "搜索全部会话与正文" else "搜索本机已缓存会话"
    val field =
        Modifier
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .fillMaxWidth()
            .clip(CircleShape)
            .background(scheme.surfaceContainerHighest, CircleShape)
            .testTag("sidebar-search")
            .semantics { contentDescription = searchLabel }
    if (editing) {
        val requester = remember { FocusRequester() }
        val keyboard = LocalSoftwareKeyboardController.current
        BasicTextField(
            value = query,
            onValueChange = onQuery,
            modifier = field.focusRequester(requester),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp, color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onFinishEditing() }),
            decorationBox = { inner ->
                SidebarSearchRow(scheme.onSurfaceVariant, query, { onQuery("") }, Modifier) {
                    if (query.isEmpty()) SidebarSearchLabel(searchLabel, scheme.onSurfaceVariant)
                    inner()
                }
            },
        )
        LaunchedEffect(requester) {
            requester.requestFocus()
            keyboard?.show()
        }
    } else {
        SidebarSearchRow(
            scheme.onSurfaceVariant,
            query,
            { onQuery("") },
            field.clickable(role = Role.Button, onClick = onActivate).semantics {
                if (query.isNotEmpty()) stateDescription = query
            },
        ) {
            SidebarSearchLabel(
                text = query.ifEmpty { searchLabel },
                color = if (query.isEmpty()) scheme.onSurfaceVariant else palette.ink,
            )
        }
    }
}

@Composable
private fun SidebarSearchLabel(
    text: String,
    color: Color,
) {
    Text(
        text = text,
        modifier = Modifier.clearAndSetSemantics {},
        color = color,
        style = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.sp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun SidebarSearchRow(
    iconTint: Color,
    query: String,
    onClear: () -> Unit,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painterResource(R.drawable.ic_session_search),
            null,
            Modifier.padding(start = 16.dp, end = 10.dp).size(18.dp),
            tint = iconTint,
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) { content() }
        Box(Modifier.size(48.dp)) {
            if (query.isNotEmpty()) {
                IconButton(onClick = onClear, modifier = Modifier.fillMaxSize()) {
                    Icon(
                        painterResource(R.drawable.ic_session_search_clear),
                        "清空搜索",
                        Modifier.size(18.dp),
                        tint = iconTint,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SidebarSearchResults(
    palette: Palette,
    query: String,
    visible: List<SessionSidebarItem>,
    source: LocalSessionSearchSource?,
    onHit: (LocalSessionSearchHit) -> Unit,
    modifier: Modifier,
    remoteSearch: (suspend (query: String, profile: String?) -> Result<List<RemoteSessionSearchHit>>)? = null,
    onRemoteHit: ((RemoteSessionSearchHit) -> Unit)? = null,
    selectedBotProfile: String? = null,
    onClearBotFilter: (() -> Unit)? = null,
    includeExternalChannels: Boolean = false,
    isOffline: Boolean = false,
    botLabels: Map<String, String> = emptyMap(),
    showInlineBotBadge: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val reducedMotion = rememberReducedMotion()
    var localHits by remember(source, query) { mutableStateOf(emptyList<LocalSessionSearchHit>()) }
    var localLoaded by remember(source, query) { mutableStateOf(source == null) }
    var localFailed by remember(source, query) { mutableStateOf(false) }

    var remoteHits by remember(remoteSearch, query, selectedBotProfile) { mutableStateOf(emptyList<RemoteSessionSearchHit>()) }
    var remoteLoading by remember(remoteSearch, query, selectedBotProfile) { mutableStateOf(false) }
    var remoteFailed by remember(remoteSearch, query, selectedBotProfile) { mutableStateOf(false) }
    var remoteRetryTick by remember(query, selectedBotProfile) { mutableIntStateOf(0) }
    val requestGuard = remember { SidebarSearchRequestGuard() }

    LaunchedEffect(source, query) {
        source?.revision?.collectLatest {
            try {
                localHits = source.search(query)
                localFailed = false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                localFailed = true
            }
            localLoaded = true
        }
    }

    LaunchedEffect(remoteSearch, query, selectedBotProfile, isOffline, remoteRetryTick) {
        if (remoteSearch == null || isOffline) {
            requestGuard.invalidate()
            remoteHits = emptyList()
            remoteLoading = false
            remoteFailed = false
            return@LaunchedEffect
        }
        val token = requestGuard.begin(query, selectedBotProfile)
        remoteLoading = true
        remoteFailed = false
        delay(300L)
        if (!requestGuard.isCurrent(token, query, selectedBotProfile)) return@LaunchedEffect
        val outcome =
            try {
                remoteSearch(query, selectedBotProfile)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                Result.failure(e)
            }
        if (!requestGuard.isCurrent(token, query, selectedBotProfile)) return@LaunchedEffect
        remoteLoading = false
        outcome
            .onSuccess { list ->
                remoteHits = list
                remoteFailed = false
            }.onFailure {
                remoteHits = emptyList()
                remoteFailed = true
            }
    }

    val terms = remember(query) { sessionSearchTerms(query) }
    val matched =
        remember(visible, localHits, remoteHits, terms, selectedBotProfile, includeExternalChannels) {
            mergeSidebarSearchResults(
                visible = visible,
                localHits = localHits,
                remoteHits = remoteHits,
                terms = terms,
                selectedBotProfile = selectedBotProfile,
                includeExternalChannels = includeExternalChannels,
                onLocalHit = onHit,
                onRemoteHit = { hit ->
                    if (onRemoteHit != null) {
                        onRemoteHit(hit)
                    } else {
                        val compositeId = profileSessionKey(hit.profile, hit.sessionId)
                        val compositeRoot = profileSessionKey(hit.profile, hit.lineageRootId.ifBlank { hit.sessionId })
                        onHit(
                            LocalSessionSearchHit(
                                entry =
                                    DirectorySession(
                                        sessionId = compositeId,
                                        aliases = setOf(compositeId, compositeRoot),
                                        title = hit.title.ifBlank { "未命名会话" },
                                        startedAt = hit.lastActiveAt,
                                        running = false,
                                        lastActiveAt = hit.lastActiveAt,
                                        storedSessionId = compositeId,
                                        lineageRootId = compositeRoot,
                                        source = hit.source,
                                    ),
                                snippet = hit.snippet.takeIf(String::isNotBlank),
                                messageId = null,
                            ),
                        )
                    }
                },
            )
        }
    val mode =
        when {
            remoteSearch == null || isOffline -> SidebarSearchMode.LocalOfflineFallback
            remoteLoading -> SidebarSearchMode.CloudSearching
            remoteFailed -> SidebarSearchMode.LocalErrorFallback
            else -> SidebarSearchMode.CloudFullText
        }
    val list = rememberLazyListState()
    LaunchedEffect(query) { list.requestScrollToItem(0) }
    LazyColumn(
        modifier.padding(horizontal = 10.dp).testTag("sidebar-search-results"),
        state = list,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (remoteSearch != null || isOffline) {
            item(key = "search:mode-header") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (mode) {
                        SidebarSearchMode.CloudFullText -> {
                            HermesTonalBadge(text = "服务端全文搜索", tone = HermesBadgeTone.Primary, tabular = false)
                            Text(
                                text = "已检索服务器完整历史 · ${matched.size} 条",
                                style = typography.labelSmall.tabular(),
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SidebarSearchMode.CloudSearching -> {
                            HermesTonalBadge(text = "服务端全文搜索", tone = HermesBadgeTone.Primary, tabular = false)
                            if (!reducedMotion) {
                                LoadingIndicator(modifier = Modifier.size(14.dp), color = scheme.primary)
                            }
                            Text(
                                text = "正在检索服务器…",
                                style = typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        SidebarSearchMode.LocalOfflineFallback -> {
                            HermesTonalBadge(text = "本机离线缓存", tone = HermesBadgeTone.Warning, tabular = false)
                            Text(
                                text = "仅含本机打开过的记录",
                                style = typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SidebarSearchMode.LocalErrorFallback -> {
                            HermesTonalBadge(text = "本机离线缓存", tone = HermesBadgeTone.Warning, tabular = false)
                            Text(
                                text = "已回退至本机缓存搜索",
                                style = typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TextButton(
                                onClick = { remoteRetryTick++ },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text("重试云端", style = typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }

        items(matched, key = { it.item.key }) { row ->
            val annotatedSnippet =
                remember(row.snippet, terms, scheme.primary) {
                    row.snippet?.let { highlightSearchSnippet(it, terms, scheme.primary) }
                }
            SidebarSessionRow(
                palette = palette,
                row = SidebarRow(row.item.key, row.item.title, row.item.status, row.item.forkDepth, row.item.isFork),
                item = row.item,
                snippet = row.snippet,
                annotatedSnippet = annotatedSnippet,
                showInlineBotBadge = showInlineBotBadge,
                botLabels = botLabels,
                showArchivedTag = row.archived,
            )
        }

        val finished = localLoaded && !remoteLoading
        if (localFailed && matched.isEmpty()) {
            item(key = "search:local-error") {
                Text(
                    text = "本机记录暂时无法读取",
                    modifier = Modifier.padding(20.dp),
                    color = scheme.onSurfaceVariant,
                    style = typography.bodySmall,
                )
            }
        } else if (finished && matched.isEmpty()) {
            item(key = "search:empty") {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val emptyText =
                        when (mode) {
                            SidebarSearchMode.CloudFullText -> "服务器与本机中均未找到与「$query」匹配的会话"
                            SidebarSearchMode.LocalOfflineFallback, SidebarSearchMode.LocalErrorFallback ->
                                if (remoteSearch == null) {
                                    "没有找到匹配的本地会话"
                                } else {
                                    "本机已缓存的会话中未找到「$query」；联网后可搜索云端全部历史"
                                }
                            SidebarSearchMode.CloudSearching -> ""
                        }
                    if (emptyText.isNotEmpty()) {
                        Text(text = emptyText, color = scheme.onSurfaceVariant, style = typography.bodySmall)
                    }
                    if (selectedBotProfile != null && onClearBotFilter != null) {
                        OutlinedButton(
                            onClick = onClearBotFilter,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text("在全部 Bot 中搜索")
                        }
                    }
                }
            }
        }
    }
}
