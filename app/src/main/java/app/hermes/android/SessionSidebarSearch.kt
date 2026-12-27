package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest

internal enum class SidebarSearchMode {
    CloudFullText,
    CloudSearching,
    LocalResults,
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

/** A matching alias permits navigation, but cannot attest to the source or tip of a saved row. */
private fun SessionSidebarItem?.searchSource(
    hitSource: String?,
    hitId: String,
): String? {
    val source = resolveSessionSourceChannel(hitSource, this?.sourceChannel, this?.directoryEntry?.source)
    if (this == null || isExternalChannelSource(source)) return source
    val stored = directoryEntry?.storedSessionId ?: localHistoryKey ?: sessionIds.singleOrNull()
    if (directoryEntry?.isUnknownSource == true || stored.isNullOrBlank() || stored != hitId) return null
    if (localHistoryKey != null && localHistoryKey != stored) return null
    if (directoryEntry == null && (stored !in sessionIds || sessionIds.any { it.sessionProfile() != stored.sessionProfile() })) return null
    return source
}

private fun mergeForkParents(
    first: Map<String, Set<String>>?,
    second: Map<String, Set<String>>?,
): Map<String, Set<String>> {
    if (first.isNullOrEmpty()) return second.orEmpty()
    if (second.isNullOrEmpty()) return first
    val merged = LinkedHashMap<String, Set<String>>(first.size + second.size)
    merged.putAll(first)
    for ((child, parents) in second) {
        val existing = merged[child]
        merged[child] = if (existing.isNullOrEmpty()) parents else existing + parents
    }
    return merged
}

private fun SessionSidebarItem.physicalForkKey(): String? =
    directoryEntry?.storedSessionId?.takeIf(String::isNotBlank)
        ?: localHistoryKey?.takeIf(String::isNotBlank)
        ?: sessionIds.singleOrNull()?.takeIf(String::isNotBlank)

private fun SessionSidebarItem.isForkRow(children: Set<String>): Boolean =
    isFork || directoryEntry?.isRealFork(children) == true || physicalForkKey() in children

/** Archive labels are presentation only. A lineage root, a title or a different Bot is never an exact match. */
private fun searchArchiveLabels(
    visible: List<SessionSidebarItem>,
    remoteHits: List<RemoteSessionSearchHit>,
    includeExternalChannels: Boolean,
): Map<String, Boolean> =
    buildMap {
        for (row in visible) {
            if (!includeExternalChannels && row.isExternalChannelItem()) continue
            val id = row.physicalForkKey() ?: continue
            if (id.sessionProfile() == null || row.resolvedProfileName() != id.sessionProfile()) continue
            if (row.cloudArchived || row.directoryEntry?.archived == true) {
                put(id, true)
            } else if (row.directoryEntry != null) {
                putIfAbsent(id, false)
            }
        }
        for (hit in remoteHits) {
            // Some servers omit the flag. A missing positive signal does not undo an archive.
            if (hit.archived && (includeExternalChannels || !isExternalChannelSource(hit.source))) {
                put(profileSessionKey(hit.profile, hit.sessionId), true)
            }
        }
    }

private fun DirectorySession.searchArchived(labels: Map<String, Boolean>): Boolean =
    if (storedSessionId.sessionProfile() == sessionId.sessionProfile()) labels[storedSessionId] ?: archived else archived

internal fun mergeSidebarSearchResults(
    visible: List<SessionSidebarItem>,
    localHits: List<LocalSessionSearchHit>,
    remoteHits: List<RemoteSessionSearchHit>,
    terms: List<String>,
    selectedBotProfile: String? = null,
    includeExternalChannels: Boolean = false,
    confirmedTitles: Map<String, String> = emptyMap(),
    forkChildKeys: Set<String> = emptySet(),
    forkIndex: SessionIdentityIndex? = null,
    forkParentsByChild: Map<String, Set<String>> = emptyMap(),
    archiveLabels: Map<String, Boolean> = searchArchiveLabels(visible, remoteHits, includeExternalChannels),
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
    val parentsByChild = mergeForkParents(forkIndex?.forkParentsByChild, forkParentsByChild)
    val baseChildren =
        forkChildKeys +
            forkIndex?.forkChildKeys.orEmpty() +
            sessionForkChildKeys(localHits.asSequence().map { it.entry }, emptyList()) +
            sessionForkChildKeys(filteredVisible.asSequence().mapNotNull { it.directoryEntry }, emptyList()) +
            filteredVisible.mapNotNull { row ->
                if (row.isFork) row.physicalForkKey() else null
            }
    val children =
        baseChildren +
            filteredVisible.mapNotNull { row ->
                row.physicalForkKey()?.takeIf { row.isForkRow(baseChildren) }
            } +
            localHits.mapNotNull { hit ->
                hit.entry.storedSessionId.takeIf { it.isNotBlank() && hit.entry.isRealFork(baseChildren) }
            }

    fun isExcludedBranchIdentity(
        key: String,
        profile: String?,
        verifiedParents: Set<String>,
        ownSessionId: String? = null,
    ): Boolean =
        key.sessionProfile() == profile &&
            (key in verifiedParents || (key in children && key != ownSessionId))
    val identities = mutableMapOf<String, SessionSidebarItem>()
    filteredVisible.forEach { row ->
        val entry = row.directoryEntry
        val rowIsFork = row.isForkRow(children)
        val ids =
            if (rowIsFork) {
                setOfNotNull(row.physicalForkKey())
            } else {
                row.sessionIds.ifEmpty { setOfNotNull(entry?.storedSessionId?.takeIf(String::isNotBlank)) }
            }
        for (id in ids) {
            if (id in children && !rowIsFork && id != entry?.storedSessionId && id != row.localHistoryKey) continue
            identities.putIfAbsent(id, row)
        }
    }

    val mergedByKey = linkedMapOf<String, SidebarSearchMatchRow>()

    // 1) Cloud full-text hits first (authoritative snippets & remote archived matches)
    for (hit in remoteHits) {
        if (!profileAllowed(hit.profile) || !channelAllowed(hit.source)) continue
        val compositeId = profileSessionKey(hit.profile, hit.sessionId)
        val compositeRoot = profileSessionKey(hit.profile, hit.lineageRootId.ifBlank { hit.sessionId })
        val fork = compositeId in children
        val anchor = hit.searchAnchor(children)
        val known =
            (identities[compositeId] ?: identities[anchor])
                ?.takeIf { candidate ->
                    val candidateIsFork = candidate.isForkRow(children)
                    candidate.resolvedProfileName() == hit.profile &&
                        if (fork) {
                            candidate.directoryEntry?.storedSessionId == compositeId ||
                                (candidateIsFork && candidate.localHistoryKey == compositeId)
                        } else {
                            !candidateIsFork || candidate.directoryEntry?.storedSessionId == compositeId
                        }
                }
        val isFork = fork || known?.isForkRow(children) == true
        val remoteParents =
            parentsByChild[compositeId].orEmpty() +
                known?.directoryEntry?.declaredForkParents(parentsByChild).orEmpty()
        val ownSessionId = known?.directoryEntry?.sessionId
        val mergedSource = known.searchSource(hit.source, compositeId)
        val verifiedTitle =
            hit.title.takeIf {
                it.isNotBlank() && isVerifiedDirectSource(mergedSource) && known?.directoryEntry?.storedSessionId == compositeId
            }
        val entry =
            when {
                known?.directoryEntry != null ->
                    known.directoryEntry.copy(
                        source = mergedSource.orEmpty(),
                        title = verifiedTitle ?: known.directoryEntry.title,
                    )
                known != null && mergedSource.isNullOrBlank() -> null
                else ->
                    DirectorySession(
                        sessionId = compositeId,
                        aliases = if (isFork) setOf(compositeId) else setOf(compositeId, compositeRoot),
                        title = hit.title.ifBlank { "未命名会话" },
                        startedAt = hit.lastActiveAt,
                        running = false,
                        lastActiveAt = hit.lastActiveAt,
                        storedSessionId = compositeId,
                        lineageRootId = if (isFork) compositeId else compositeRoot,
                        source = mergedSource.orEmpty(),
                    )
            }
        val item =
            if (known != null) {
                if (isFork) {
                    val keptSessionIds = setOf(compositeId)
                    val candidateExtras =
                        (known.sessionIds - keptSessionIds) +
                            setOfNotNull(compositeRoot.takeIf { it.isNotBlank() && it != compositeId })
                    val extraDeletion =
                        (candidateExtras + (known.directoryEntry?.allKnownKeys().orEmpty() - keptSessionIds))
                            .filterTo(linkedSetOf()) {
                                isExcludedBranchIdentity(it, hit.profile, remoteParents, ownSessionId)
                            }
                    val extraReview = candidateExtras - extraDeletion
                    val mergedReview = known.reviewAliases + extraReview
                    val mergedDeletion = (known.deletionAliases + extraDeletion) - (mergedReview + keptSessionIds)
                    known.copy(
                        title = hit.title.ifBlank { known.title },
                        onSelect = { onRemoteHit(hit) },
                        directoryEntry = entry,
                        sessionIds = keptSessionIds,
                        reviewAliases = mergedReview,
                        deletionAliases = mergedDeletion,
                        isFork = true,
                        sourceChannel = mergedSource,
                        status = if (isExternalChannelSource(mergedSource)) "仅查看" else known.status,
                        cloudArchived = hit.archived || known.cloudArchived,
                        profileName = hit.profile.ifBlank { known.resolvedProfileName() },
                    )
                } else {
                    known.copy(
                        title = hit.title.ifBlank { known.title },
                        onSelect = { onRemoteHit(hit) },
                        directoryEntry = entry,
                        sessionIds =
                            known.sessionIds
                                .filterNot { it in children && it != compositeId }
                                .toSet()
                                .ifEmpty { setOf(compositeId) },
                        reviewAliases = known.reviewAliases,
                        deletionAliases = known.deletionAliases,
                        isFork = known.isFork,
                        sourceChannel = mergedSource,
                        status = if (isExternalChannelSource(mergedSource)) "仅查看" else known.status,
                        cloudArchived = hit.archived || known.cloudArchived,
                        profileName = hit.profile.ifBlank { known.resolvedProfileName() },
                    )
                }
            } else {
                val rootExtra = compositeRoot.takeIf { isFork && it.isNotBlank() && it != compositeId }
                val synthReview =
                    if (rootExtra != null && !isExcludedBranchIdentity(rootExtra, hit.profile, remoteParents)) {
                        setOf(rootExtra)
                    } else {
                        emptySet()
                    }
                val synthDeletion =
                    if (rootExtra != null && isExcludedBranchIdentity(rootExtra, hit.profile, remoteParents)) {
                        setOf(rootExtra)
                    } else {
                        emptySet()
                    }
                SessionSidebarItem(
                    key = "session:$anchor",
                    title = hit.title.ifBlank { "未命名会话" },
                    status = if (isExternalChannelSource(hit.source)) "仅查看" else null,
                    selected = false,
                    lastActiveAt = hit.lastActiveAt,
                    onSelect = { onRemoteHit(hit) },
                    directoryEntry = entry,
                    sessionIds = if (isFork) setOf(compositeId) else setOf(compositeId, anchor),
                    reviewAliases = synthReview,
                    deletionAliases = synthDeletion,
                    isFork = isFork,
                    profileName = hit.profile,
                    sourceChannel = hit.source.takeIf(String::isNotBlank),
                    cloudArchived = hit.archived,
                )
            }
        mergedByKey.putIfAbsent(
            item.key,
            SidebarSearchMatchRow(
                item = item,
                snippet = hit.snippet.takeIf(String::isNotBlank),
                fromCloud = true,
                archived = archiveLabels[compositeId] ?: hit.archived,
            ),
        )
    }

    // 2) Local SQLite full-text hits (deduplicated against cloud hits by item key)
    val localIndexed = linkedMapOf<String, Pair<Int, SidebarSearchMatchRow>>()
    for (hit in localHits) {
        val original = hit.entry
        val entry = original.normalizedForForks(children, parentsByChild)
        val profile = entry.sessionId.sessionProfile()
        if (!profileAllowed(profile)) continue
        val fork = entry.isRealFork(children)
        val anchor = entry.searchAnchor(children)
        val keys = entry.routingKeys(children, parentsByChild)
        val accessKeys = original.branchAccessKeys(entry, children, parentsByChild)
        val known =
            (identities[entry.storedSessionId] ?: keys.firstNotNullOfOrNull(identities::get))
                ?.takeIf { candidate ->
                    val candidateIsFork = candidate.isForkRow(children)
                    candidate.resolvedProfileName() == profile &&
                        if (fork) {
                            candidate.directoryEntry?.storedSessionId == entry.storedSessionId ||
                                (candidateIsFork && candidate.localHistoryKey == entry.storedSessionId)
                        } else {
                            !candidateIsFork || candidate.directoryEntry?.storedSessionId == entry.storedSessionId
                        }
                }
        val localSource = known.searchSource(entry.source, entry.storedSessionId)
        if (!channelAllowed(localSource)) continue
        if (known != null &&
            hit.snippet == null &&
            known.title != entry.title &&
            !terms.all(foldSessionSearchText(known.title)::contains)
        ) {
            continue
        }
        val fallbackKey =
            if (!profile.isNullOrBlank() && anchor.sessionProfile() == null) {
                "session:$profile:$anchor"
            } else {
                "session:$anchor"
            }
        // A cached snippet can locate a message, but cannot replace a newer title from the directory.
        val verifiedTitle =
            confirmedTitles[entry.storedSessionId]?.takeIf {
                it.isNotBlank() && isVerifiedDirectSource(localSource) && known?.directoryEntry?.storedSessionId == entry.storedSessionId
            }
        val isFork = fork || known?.isForkRow(children) == true
        val itemSessionIds =
            if (isFork) {
                setOfNotNull(entry.storedSessionId.takeIf(String::isNotBlank) ?: known?.physicalForkKey())
            } else {
                keys
            }
        val item =
            if (known != null) {
                if (isFork) {
                    val localParents =
                        original.declaredForkParents(parentsByChild) +
                            known.directoryEntry?.declaredForkParents(parentsByChild).orEmpty() +
                            parentsByChild[entry.storedSessionId].orEmpty()
                    val ownSessionId = known.directoryEntry?.sessionId ?: original.sessionId
                    val stripped = known.sessionIds - itemSessionIds
                    val extraDeletionFromKnown =
                        (stripped + (known.directoryEntry?.allKnownKeys().orEmpty() - itemSessionIds))
                            .filterTo(linkedSetOf()) {
                                isExcludedBranchIdentity(it, profile, localParents, ownSessionId)
                            }
                    val extraReviewFromKnown = stripped - extraDeletionFromKnown
                    val mergedReview = known.reviewAliases + (accessKeys - itemSessionIds) + extraReviewFromKnown
                    val mergedDeletion =
                        (known.deletionAliases + (original.allKnownKeys() - accessKeys) + extraDeletionFromKnown) -
                            (mergedReview + itemSessionIds)
                    known.copy(
                        title = verifiedTitle ?: known.title,
                        onSelect = { onLocalHit(hit) },
                        sessionIds = itemSessionIds,
                        reviewAliases = mergedReview,
                        deletionAliases = mergedDeletion,
                        isFork = true,
                        sourceChannel = localSource,
                        directoryEntry =
                            known.directoryEntry?.let {
                                it.copy(source = localSource.orEmpty(), title = verifiedTitle ?: it.title)
                            },
                        status = if (isExternalChannelSource(localSource)) "仅查看" else known.status,
                    )
                } else {
                    known.copy(
                        title = verifiedTitle ?: known.title,
                        onSelect = { onLocalHit(hit) },
                        sessionIds =
                            known.sessionIds
                                .filterNot { it in children && it != entry.storedSessionId }
                                .toSet()
                                .ifEmpty { keys },
                        reviewAliases = known.reviewAliases,
                        deletionAliases = known.deletionAliases,
                        isFork = known.isFork,
                        sourceChannel = localSource,
                        directoryEntry =
                            known.directoryEntry?.let {
                                it.copy(source = localSource.orEmpty(), title = verifiedTitle ?: it.title)
                            },
                        status = if (isExternalChannelSource(localSource)) "仅查看" else known.status,
                    )
                }
            } else {
                SessionSidebarItem(
                    key = fallbackKey,
                    title = entry.title,
                    status = if (entry.isExternalChannel) "仅查看" else null,
                    selected = false,
                    lastActiveAt = entry.lastActiveAt,
                    onSelect = { onLocalHit(hit) },
                    directoryEntry = entry,
                    sessionIds = itemSessionIds,
                    reviewAliases = accessKeys - itemSessionIds,
                    deletionAliases = original.allKnownKeys() - accessKeys,
                    isFork = isFork,
                    profileName = profile,
                    sourceChannel = entry.source.takeIf(String::isNotBlank),
                )
            }
        // Hermes returns the lineage tip and a snippet, never the matched message id.
        // A verified local row may jump to the precise message, so give it priority.
        if (hit.messageId != null && mergedByKey[item.key]?.item?.resolvedProfileName() == profile) {
            mergedByKey.remove(item.key)
        }
        if (item.key !in mergedByKey) {
            val priority =
                when {
                    hit.messageId != null -> 3
                    hit.source != null -> 2
                    hit.snippet != null -> 1
                    else -> 0
                }
            val current = localIndexed[item.key]
            if (current == null || priority > current.first) {
                val match =
                    SidebarSearchMatchRow(
                        item = item,
                        snippet = hit.snippet,
                        fromCloud = false,
                        archived = original.searchArchived(archiveLabels),
                    )
                localIndexed[item.key] = priority to match
            }
        }
    }

    // 3) Preserve visible ordering for title/local matches, append cloud + remaining local matches
    return buildList {
        addAll(mergedByKey.values)
        val seenKeys = mergedByKey.keys.toMutableSet()
        for (item in filteredVisible) {
            if (item.key in seenKeys) continue
            val stored = localIndexed.remove(item.key)?.second
            if (stored != null) {
                add(stored)
                seenKeys.add(item.key)
            } else if (terms.isNotEmpty() && terms.all(foldSessionSearchText(item.title)::contains)) {
                val archived = item.directoryEntry?.searchArchived(archiveLabels) ?: item.cloudArchived
                add(SidebarSearchMatchRow(item = item, snippet = null, fromCloud = false, archived = archived))
                seenKeys.add(item.key)
            }
        }
        localIndexed.values.forEach { (_, row) ->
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
        val ranges = findFoldedTermRanges(snippet, terms)
        if (ranges.isEmpty()) {
            append(snippet)
            return@buildAnnotatedString
        }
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
    val searchLabel = if (cloudSearchEnabled) "搜索本机或当前实例" else "搜索本机会话"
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
        if (query.isNotEmpty()) {
            IconButton(onClick = onClear, modifier = Modifier.size(48.dp)) {
                Icon(
                    painterResource(R.drawable.ic_session_search_clear),
                    "清空搜索",
                    Modifier.size(18.dp),
                    tint = iconTint,
                )
            }
        } else {
            Spacer(Modifier.width(14.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun SidebarSearchResults(
    palette: Palette,
    query: String,
    visible: List<SessionSidebarItem>,
    source: LocalSessionSearchSource?,
    onHit: (LocalSessionSearchHit) -> Unit,
    modifier: Modifier,
    remoteSearch: SessionLookup? = null,
    onRemoteHit: ((RemoteSessionSearchHit) -> Unit)? = null,
    selectedBotProfile: String? = null,
    onClearBotFilter: (() -> Unit)? = null,
    includeExternalChannels: Boolean = false,
    isOffline: Boolean = false,
    botLabels: Map<String, String> = emptyMap(),
    showInlineBotBadge: Boolean = false,
    onSearchEarlier: ((String) -> Unit)? = null,
    earlierMessageSearch: EarlierMessageSearchHost? = null,
    forkChildKeys: Set<String> = emptySet(),
    forkIndex: SessionIdentityIndex? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val scaled = HermesDesign.windowProfile.metrics.isFontScaled
    val remoteIndex = remoteSearch?.searchIndex
    val searchChildren = forkChildKeys + forkIndex?.forkChildKeys.orEmpty() + remoteIndex?.forkChildKeys.orEmpty()
    val mergedForkParents =
        remember(forkIndex, remoteIndex) {
            mergeForkParents(forkIndex?.forkParentsByChild, remoteIndex?.forkParentsByChild)
        }
    val effectiveForkIndex = forkIndex ?: remoteIndex
    var localHits by remember(source, query, remoteSearch, searchChildren) { mutableStateOf(emptyList<LocalSessionSearchHit>()) }
    var localHitsRevision by remember(source, query, remoteSearch, searchChildren) { mutableStateOf<Long?>(null) }
    var localLoaded by remember(source, query, remoteSearch) { mutableStateOf(source == null || query.isBlank()) }
    var localFailed by remember(source, query, remoteSearch) { mutableStateOf(false) }

    var remoteHits by remember(remoteSearch, query, selectedBotProfile, includeExternalChannels) {
        mutableStateOf(emptyList<RemoteSessionSearchHit>())
    }
    var remoteLoading by remember(remoteSearch, query, selectedBotProfile, includeExternalChannels) { mutableStateOf(false) }
    var remoteFailed by remember(remoteSearch, query, selectedBotProfile, includeExternalChannels) { mutableStateOf(false) }
    var localRetryTick by remember(query, selectedBotProfile) { mutableIntStateOf(0) }
    val localGuard = remember { SidebarSearchRequestGuard() }
    val requestGuard = remember { SidebarSearchRequestGuard() }

    val queryAllowed = query.fitsRemoteSessionSearch()
    val participants = remoteSearch?.participants.orEmpty().filter { selectedBotProfile == null || it == selectedBotProfile }
    val serverReady = participants.isNotEmpty() && queryAllowed && !isOffline
    val range = selectedBotProfile?.let { botLabels[it] ?: it } ?: "${participants.size} 个 Bot"
    val channels = if (includeExternalChannels) "私聊和外部渠道" else "私聊"
    var remoteRetryTick by remember(remoteSearch, query, selectedBotProfile, includeExternalChannels, serverReady) {
        mutableIntStateOf(0)
    }
    LaunchedEffect(source, query, remoteSearch, searchChildren, localRetryTick) {
        if (source == null || query.isBlank()) {
            localGuard.invalidate()
            localHits = emptyList()
            localHitsRevision = null
            localFailed = false
            localLoaded = true
            return@LaunchedEffect
        }
        source.revision.collectLatest { rev ->
            val scopeKey = "$rev:$localRetryTick"
            val token = localGuard.begin(query, scopeKey)
            try {
                val results = source.search(query, searchChildren).filter { remoteSearch?.canRead(it) != false }
                if (!localGuard.isCurrent(token, query, scopeKey)) return@collectLatest
                localHits = results
                localHitsRevision = rev
                localFailed = false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (!localGuard.isCurrent(token, query, scopeKey)) return@collectLatest
                if (localHitsRevision != rev) localHits = emptyList()
                localFailed = true
            }
            localLoaded = true
        }
    }

    LaunchedEffect(remoteSearch, query, selectedBotProfile, includeExternalChannels, isOffline, remoteRetryTick) {
        if (remoteSearch == null || !serverReady || remoteRetryTick == 0) {
            requestGuard.invalidate()
            remoteHits = emptyList()
            remoteLoading = false
            remoteFailed = false
            return@LaunchedEffect
        }
        val filterKey = "${selectedBotProfile.orEmpty()}:$includeExternalChannels:$remoteRetryTick"
        val token = requestGuard.begin(query, filterKey)
        remoteLoading = true
        remoteFailed = false
        if (!requestGuard.isCurrent(token, query, filterKey)) return@LaunchedEffect
        val outcome =
            try {
                remoteSearch.search(query, selectedBotProfile, includeExternalChannels, manual = true)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                Result.failure(e)
            }
        if (!requestGuard.isCurrent(token, query, filterKey)) return@LaunchedEffect
        remoteLoading = false
        outcome
            .onSuccess { list ->
                remoteHits = list.hits
                remoteFailed = list.unavailable > 0
            }.onFailure {
                remoteFailed = true
            }
    }

    val terms = remember(query) { sessionSearchTerms(query) }
    val titles =
        remember(remoteSearch, source, query, selectedBotProfile, includeExternalChannels, remoteRetryTick) { SearchResultTitles() }
    DisposableEffect(titles, remoteSearch) {
        val remove = remoteSearch?.titleUpdates?.observe(titles)
        onDispose { remove?.invoke() }
    }
    val readableLocal = localHits.filter { remoteSearch?.canRead(it) != false }.map(titles::current)
    val readableRemote = remoteHits.filter { remoteSearch?.canRead(it) == true }.map(titles::current)
    val archiveLabels =
        remember(visible, readableRemote, includeExternalChannels) {
            searchArchiveLabels(visible, readableRemote, includeExternalChannels)
        }
    val confirmedTitles = titles.confirmed.toMap()
    val matched =
        remember(
            visible,
            readableLocal,
            readableRemote,
            terms,
            selectedBotProfile,
            includeExternalChannels,
            remoteSearch,
            confirmedTitles,
            searchChildren,
            effectiveForkIndex,
            mergedForkParents,
            archiveLabels,
        ) {
            mergeSidebarSearchResults(
                visible = visible,
                localHits = readableLocal,
                remoteHits = readableRemote,
                terms = terms,
                selectedBotProfile = selectedBotProfile,
                includeExternalChannels = includeExternalChannels,
                confirmedTitles = confirmedTitles,
                forkChildKeys = searchChildren,
                forkIndex = effectiveForkIndex,
                forkParentsByChild = mergedForkParents,
                archiveLabels = archiveLabels,
                onLocalHit = { if (remoteSearch?.canRead(it) != false) onHit(it) },
                onRemoteHit = { hit ->
                    if (remoteSearch?.canRead(hit) != true) return@mergeSidebarSearchResults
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
    val duplicateBotLabels =
        remember(botLabels) {
            botLabels.values
                .filter(String::isNotBlank)
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        }
    val messageHits =
        remember(readableLocal, selectedBotProfile, includeExternalChannels) {
            val seen = mutableSetOf<String>()
            readableLocal.filter { hit ->
                val profile = hit.entry.sessionId.sessionProfile()
                val profileOk = selectedBotProfile == null || profile == selectedBotProfile
                val channelOk = includeExternalChannels || !isExternalChannelSource(hit.entry.source)
                hit.isMessageHit() && profileOk && channelOk && seen.add(hit.stableKey())
            }
        }
    val multiHistoryLineages =
        remember(messageHits, searchChildren) {
            messageHits
                .groupBy { it.entry.searchLineage(searchChildren) }
                .filterValues { hits -> hits.map { it.entry.storedSessionId }.distinct().size > 1 }
                .keys
        }
    val mode =
        when {
            !serverReady -> SidebarSearchMode.LocalOfflineFallback
            remoteRetryTick == 0 -> SidebarSearchMode.LocalResults
            remoteLoading -> SidebarSearchMode.CloudSearching
            remoteFailed -> SidebarSearchMode.LocalErrorFallback
            else -> SidebarSearchMode.CloudFullText
        }
    val list = rememberLazyListState()
    var revealedRowKey by remember(query) { mutableStateOf<String?>(null) }
    BackHandler(enabled = revealedRowKey != null) { revealedRowKey = null }
    LaunchedEffect(query) { list.requestScrollToItem(0) }
    LazyColumn(
        modifier.padding(horizontal = 14.dp).testTag("sidebar-search-results"),
        state = list,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (!queryAllowed && query.isNotBlank()) {
            item(key = "search:limit") { Text("服务器搜索限 200 字。已搜索本机记录。", style = typography.bodySmall) }
        }
        if (serverReady) {
            item(key = "search:range") {
                Text(
                    "实例搜索范围 · $range · $channels，含已归档",
                    style = typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        } else if (queryAllowed) {
            item(key = "search:local-only") {
                Text("当前仅搜索本机记录", style = typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
        if (mode == SidebarSearchMode.LocalResults || (onSearchEarlier != null && earlierMessageSearch == null && query.isNotBlank())) {
            item(key = "search:actions") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    if (mode == SidebarSearchMode.LocalResults) {
                        HermesButton(
                            text = "在当前实例中搜索",
                            style = HermesButtonStyle.Tonal,
                            onClick = { remoteRetryTick++ },
                        )
                    }
                    if (earlierMessageSearch == null && onSearchEarlier != null && query.isNotBlank()) {
                        HermesButton(
                            text = "查找更早消息",
                            style = HermesButtonStyle.Text,
                            onClick = { onSearchEarlier(query) },
                        )
                    }
                }
            }
        }
        if (mode == SidebarSearchMode.CloudSearching) {
            item(key = "search:loading") {
                HermesShimmerList(
                    count = 3,
                    lines = 2,
                    showLeadingCircle = true,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
        } else if (mode == SidebarSearchMode.LocalErrorFallback) {
            item(key = "search:retry") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(vertical = 4.dp),
                ) {
                    Text(
                        "部分记录未能读取。",
                        style = typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterVertically),
                    )
                    HermesButton(
                        text = "重新搜索",
                        style = HermesButtonStyle.Tonal,
                        onClick = { remoteRetryTick++ },
                    )
                }
            }
        }
        if (earlierMessageSearch != null && query.isNotBlank()) {
            item(key = "search:earlier") {
                EarlierMessageSearchPanel(
                    host = earlierMessageSearch,
                    query = query,
                    localHits = readableLocal,
                    selectedBotProfile = selectedBotProfile,
                    includeExternalChannels = includeExternalChannels,
                )
            }
        }

        if (matched.isNotEmpty() && messageHits.isNotEmpty()) {
            item(key = "search:header-sessions") {
                SettingsSectionHeader("会话 · ${matched.size}")
            }
        }

        items(matched, key = { it.item.key }) { row ->
            val annotatedSnippet =
                remember(row.snippet, terms, scheme.primary) {
                    row.snippet?.let { highlightSearchSnippet(it, terms, scheme.primary) }
                }
            SidebarSessionRow(
                palette = palette,
                row =
                    SidebarRow(
                        row.item.key,
                        row.item.title,
                        row.item.status,
                        row.item.forkDepth,
                        row.item.isFork,
                        row.item.displayStatus,
                    ),
                item = row.item,
                snippet = row.snippet,
                annotatedSnippet = annotatedSnippet,
                showInlineBotBadge = showInlineBotBadge,
                botLabels = botLabels,
                showArchivedTag = row.archived,
                revealed = revealedRowKey == row.item.key,
                onRevealChanged = { open ->
                    if (open) {
                        revealedRowKey = row.item.key
                    } else if (revealedRowKey == row.item.key) {
                        revealedRowKey = null
                    }
                },
            )
        }

        if (messageHits.isNotEmpty()) {
            item(key = "search:header-messages") {
                SettingsSectionHeader("消息 · ${messageHits.size}")
            }
            items(messageHits, key = { it.stableKey() }) { hit ->
                val profile = hit.entry.sessionId.sessionProfile()
                val label = profile?.let { botLabels[it]?.ifBlank { it } ?: it }
                val botDisplay =
                    if (profile != null && label != null) {
                        if (label != profile && label in duplicateBotLabels) "$label ($profile)" else label
                    } else {
                        null
                    }
                val lineageKey = hit.entry.searchLineage(searchChildren)
                val physicalTag =
                    if (lineageKey in multiHistoryLineages) {
                        "历史 ${hit.entry.storedSessionId.rawSessionId().takeLast(6)}"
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
                        botDisplay,
                        hit.entry.title.takeIf(String::isNotBlank),
                        physicalTag,
                        "已归档".takeIf { hit.entry.searchArchived(archiveLabels) },
                        "仅本机".takeIf { hit.messageId == null },
                    ).joinToString(" · ")
                val snippetText = hit.snippet ?: hit.entry.title
                val annotatedBody =
                    remember(snippetText, terms, scheme.primary) {
                        highlightSearchSnippet(snippetText, terms, scheme.primary)
                    }
                val annotatedSummary =
                    remember(summary, terms, scheme.primary) {
                        highlightSearchSnippet(summary, terms, scheme.primary)
                    }
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .clickable(role = Role.Button) {
                                if (remoteSearch?.canRead(hit) != false) onHit(hit)
                            }.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = annotatedBody,
                        color = scheme.onSurface,
                        style = typography.bodyMedium,
                        maxLines = if (scaled) 4 else 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = annotatedSummary,
                        color = scheme.onSurfaceVariant,
                        style = typography.bodySmall,
                        maxLines = if (scaled) 3 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        val finished = localLoaded && !remoteLoading
        if (localFailed) {
            item(key = "search:local-error") {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "本机记录暂时无法读取。",
                        color = scheme.onSurfaceVariant,
                        style = typography.bodySmall,
                    )
                    Text(
                        text = "请重试读取本机索引，或检查手机存储空间。",
                        color = scheme.onSurfaceVariant,
                        style = typography.bodySmall,
                    )
                    TextButton(
                        onClick = { localRetryTick++ },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("重新搜索本机") }
                }
            }
        } else if (finished && matched.isEmpty() && messageHits.isEmpty()) {
            item(key = "search:empty") {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val empty =
                        when (mode) {
                            SidebarSearchMode.CloudFullText -> "没有匹配的会话"
                            SidebarSearchMode.LocalErrorFallback -> "已读取的记录中没有匹配项"
                            else -> "本机没有匹配的会话"
                        }
                    Text(text = empty, color = scheme.onSurfaceVariant, style = typography.bodySmall)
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
