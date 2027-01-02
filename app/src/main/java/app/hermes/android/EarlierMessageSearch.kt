package app.hermes.android

import android.content.res.Resources
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesShimmerBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val DEFAULT_VISIBLE_EARLIER_TARGETS = 8

internal data class EarlierMessageTarget(
    val profile: String,
    val storedSessionId: String,
    val lineageRootId: String,
    val title: String,
    val lastActiveAt: Long,
    val messageCount: Int,
    val archived: Boolean,
    val source: String,
    val localMatched: Boolean = false,
    val multiHistory: Boolean = false,
    val botLabel: String = profile,
) {
    val key: String get() = "$profile\u0000$storedSessionId"
}

internal data class EarlierSearchSessionProgress(
    val nextOffset: Int,
    val reachedStart: Boolean = false,
    val pagesLoaded: Int = 0,
    val lastPageCount: Int = 0,
    val lastPageMatches: Int = 0,
    val loadedServerIds: Set<Long> = emptySet(),
)

internal sealed interface EarlierSearchPhase {
    data object Idle : EarlierSearchPhase

    data class Loading(
        val targetKey: String,
    ) : EarlierSearchPhase

    data class Loaded(
        val targetKey: String,
        val pageCount: Int,
        val matchedCount: Int,
        val reachedStart: Boolean,
    ) : EarlierSearchPhase

    data class Failed(
        val targetKey: String,
        val issue: EarlierSearchIssue,
        val retryable: Boolean,
    ) : EarlierSearchPhase
}

internal sealed interface EarlierSearchIssue {
    data object Network : EarlierSearchIssue

    data object Denied : EarlierSearchIssue

    data object AccessChanged : EarlierSearchIssue

    data object SignIn : EarlierSearchIssue

    data object Unavailable : EarlierSearchIssue

    data class Deferred(
        val issue: ServiceIssue,
        val retryAtMs: Long?,
    ) : EarlierSearchIssue

    data class History(
        val httpCode: Int? = null,
        val rateLimitHint: String? = null,
        val retryAtMs: Long? = null,
        val renewingLogin: Boolean = false,
    ) : EarlierSearchIssue

    fun message(
        resources: Resources,
        locale: HermesLocale,
        now: Long = System.nanoTime() / 1_000_000L,
    ): String? =
        when (this) {
            // The panel shows the current network state once. Reconnecting leaves the manual retry in place.
            Network -> null
            Denied -> resources.getString(R.string.chat_misc_earlier_denied)
            AccessChanged -> resources.getString(R.string.chat_misc_earlier_access_changed)
            SignIn -> resources.getString(R.string.chat_misc_earlier_sign_in)
            Unavailable -> resources.getString(R.string.chat_misc_earlier_unavailable)
            is Deferred ->
                serverRetryHint(resources, retryAtMs, now)?.let {
                    resources.getString(R.string.chat_misc_earlier_deferred_hint, it)
                } ?: resources.getString(connectionProblemKey(issue))
            is History -> {
                val wait = serverRetryHint(resources, retryAtMs, now)
                val hint =
                    when {
                        renewingLogin -> {
                            val retry = wait ?: resources.getString(R.string.chat_misc_earlier_retry_later)
                            resources.getString(R.string.chat_misc_earlier_renew_login, retry)
                        }
                        wait != null -> resources.getString(R.string.chat_misc_earlier_server_busy_wait, wait)
                        httpCode == null -> resources.getString(R.string.chat_misc_earlier_load_failed)
                        httpCode == 401 -> resources.getString(R.string.chat_misc_earlier_relogin)
                        httpCode == 429 ->
                            rateLimitHint?.let(locale::isolateTitle)
                                ?: resources.getString(R.string.chat_misc_earlier_server_busy)
                        else -> resources.getString(R.string.chat_misc_earlier_history_failed)
                    }
                resources.getString(R.string.chat_misc_earlier_history_wrapper, hint)
            }
        }
}

internal fun EarlierSearchIssue.panelMessage(
    resources: Resources,
    locale: HermesLocale,
    ui: EarlierSearchUiState,
    now: Long = System.nanoTime() / 1_000_000L,
): String? {
    if (this is EarlierSearchIssue.Deferred && serverRetryHint(resources, retryAtMs, now) == null) {
        if (ui.restricted && issue == ServiceIssue.APP_RESTRICTED) return null
        if (!ui.restricted && !ui.online && issue == ServiceIssue.OFFLINE) return null
    }
    return message(resources, locale, now)
}

internal fun SessionMessagesOutcome.Failure.earlierSearchIssue(): EarlierSearchIssue {
    retry?.deferredIssue?.let { return EarlierSearchIssue.Deferred(it, retry.atMs) }
    // Only an external 429 hint can be displayed verbatim. Dashboard and login messages use the current locale.
    val hint = message.takeIf { retry == null && httpCode == 429 && it.isNotBlank() }
    return EarlierSearchIssue.History(httpCode, hint, retry?.atMs, retry?.renewingLogin == true)
}

internal data class EarlierSearchUiState(
    val expanded: Boolean = false,
    val showAllTargets: Boolean = false,
    val selectedTargetKey: String? = null,
    val phase: EarlierSearchPhase = EarlierSearchPhase.Idle,
    val progressByTarget: Map<String, EarlierSearchSessionProgress> = emptyMap(),
    val deniedTargets: Set<String> = emptySet(),
    val online: Boolean = true,
    val restricted: Boolean = false,
    val directoryDenied: Boolean = false,
    val directoryVerified: Boolean = true,
)

internal interface EarlierHistoryPageFetcher {
    suspend fun resolveInitialOffset(target: EarlierMessageTarget): Int = 0

    suspend fun loadPage(
        target: EarlierMessageTarget,
        offset: Int,
        stillCurrent: () -> Boolean,
    ): SessionMessagesOutcome
}

internal class EarlierMessageSearchHost(
    val controller: EarlierMessageSearchController,
    val scopeKey: Any,
    val directoryEntries: List<DirectorySession>,
    val botLabels: Map<String, String>,
    val online: Boolean,
    val restricted: Boolean,
    val directoryDenied: Boolean,
    val directoryVerified: Boolean,
    val canListSessions: (String?) -> Boolean,
    val isDenied: (String?, String?) -> Boolean,
    val fetcher: EarlierHistoryPageFetcher,
) {
    fun isTargetAllowed(target: EarlierMessageTarget): Boolean =
        !directoryDenied &&
            canListSessions(target.profile) &&
            target.key !in controller.state.deniedTargets &&
            !isDenied(target.profile, target.storedSessionId.rawSessionId())
}

internal fun SessionMessage.matchesSearchTerms(terms: List<String>): Boolean {
    if (terms.isEmpty() || delegationNotice != null || (role != "user" && role != "assistant")) return false
    val structured = structuredSearchText
    if (structured != null) {
        if (structured.isBlank()) return false
        val folded = foldSessionSearchText(structured)
        return terms.all(folded::contains)
    }
    if (orderedParts.isEmpty()) {
        if (content.isBlank()) return false
        val folded = foldSessionSearchText(content)
        return terms.all(folded::contains)
    }
    val hasWhitespaceTerm = terms.any { term -> term.any(Char::isWhitespace) }
    if (hasWhitespaceTerm) {
        val joined = orderedParts.filterIsInstance<Part.Text>().joinToString("\n\n") { it.text }
        if (joined.isBlank()) return false
        val folded = foldSessionSearchText(joined)
        return terms.all(folded::contains)
    }
    val remaining = if (terms.size == 1) null else terms.toMutableSet()
    val singleTerm = if (terms.size == 1) terms[0] else null
    for (part in orderedParts) {
        if (part !is Part.Text || part.text.isBlank()) continue
        val folded = foldSessionSearchText(part.text)
        if (singleTerm != null) {
            if (singleTerm in folded) return true
        } else if (remaining != null) {
            remaining.removeAll { it in folded }
            if (remaining.isEmpty()) return true
        }
    }
    return false
}

internal fun countMatchesInHistoryPage(
    messages: List<SessionMessage>,
    terms: List<String>,
): Int {
    if (terms.isEmpty()) return 0
    return messages.count { it.matchesSearchTerms(terms) }
}

internal fun buildEarlierMessageTargets(
    directoryEntries: List<DirectorySession>,
    localHits: List<LocalSessionSearchHit>,
    botLabels: Map<String, String>,
    selectedBotProfile: String?,
    includeExternalChannels: Boolean,
    canListSessions: (String?) -> Boolean,
    isDenied: (String?, String?) -> Boolean,
    deniedTargets: Set<String>,
): List<EarlierMessageTarget> {
    val localHitEntries = linkedMapOf<String, DirectorySession>()
    for (hit in localHits) {
        val entry = hit.entry
        val profile = entry.sessionId.sessionProfile() ?: continue
        localHitEntries.putIfAbsent("$profile\u0000${entry.storedSessionId}", entry)
    }
    val combined = linkedMapOf<String, DirectorySession>()
    for ((key, entry) in localHitEntries) combined.putIfAbsent(key, entry)
    for (entry in directoryEntries) {
        val profile = entry.sessionId.sessionProfile() ?: continue
        if (entry.storedSessionId.isBlank()) continue
        combined.putIfAbsent("$profile\u0000${entry.storedSessionId}", entry)
    }
    val filtered =
        combined.entries.filter { (key, entry) ->
            val profile = entry.sessionId.sessionProfile() ?: return@filter false
            if (selectedBotProfile != null && profile != selectedBotProfile) return@filter false
            if (!canListSessions(profile)) return@filter false
            val sourceOk =
                if (includeExternalChannels) {
                    entry.source.isNotBlank()
                } else {
                    isVerifiedDirectSource(entry.source)
                }
            if (!sourceOk) return@filter false
            if (key in deniedTargets) return@filter false
            entry.allKnownKeys().none { isDenied(profile, it.rawSessionId()) }
        }
    val lineageCounts =
        filtered
            .map { (_, entry) -> "${entry.sessionId.sessionProfile().orEmpty()}\u0000${entry.lineageRootId}" }
            .groupingBy { it }
            .eachCount()
    val duplicateLabels =
        botLabels.values
            .filter(String::isNotBlank)
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys
    return filtered
        .map { (key, entry) ->
            val profile = entry.sessionId.sessionProfile().orEmpty()
            val rawLabel = botLabels[profile]?.ifBlank { profile } ?: profile
            val botLabel = if (rawLabel != profile && rawLabel in duplicateLabels) "$rawLabel ($profile)" else rawLabel
            val lineageKey = "$profile\u0000${entry.lineageRootId}"
            EarlierMessageTarget(
                profile = profile,
                storedSessionId = entry.storedSessionId,
                lineageRootId = entry.lineageRootId,
                title = entry.title.ifBlank { "未命名对话" },
                lastActiveAt = entry.lastActiveAt,
                messageCount = entry.messageCount,
                archived = entry.archived,
                source = entry.source,
                localMatched = key in localHitEntries,
                multiHistory = (lineageCounts[lineageKey] ?: 0) > 1,
                botLabel = botLabel,
            )
        }.sortedWith(
            compareByDescending<EarlierMessageTarget> { it.localMatched }
                .thenByDescending { it.lastActiveAt }
                .thenBy { it.profile }
                .thenBy { it.storedSessionId },
        )
}

internal class EarlierMessageSearchController {
    var state by mutableStateOf(EarlierSearchUiState())
        private set

    private var scopeEpoch: Long = 0L
    private var scopeKey: Any? = null
    private var requestToken: Long = 0L
    private var activeQuery: String = ""
    private var activeJob: Job? = null

    fun syncScope(
        key: Any,
        online: Boolean,
        restricted: Boolean,
        directoryDenied: Boolean,
        directoryVerified: Boolean,
    ) {
        if (scopeKey != key) {
            scopeKey = key
            cancelJob()
            scopeEpoch++
            requestToken++
            activeQuery = ""
            state =
                EarlierSearchUiState(
                    online = online,
                    restricted = restricted,
                    directoryDenied = directoryDenied,
                    directoryVerified = directoryVerified,
                )
            return
        }
        val loading = state.phase as? EarlierSearchPhase.Loading
        val updatedPhase =
            if (loading != null && (!online || restricted || directoryDenied)) {
                cancelJob()
                requestToken++
                EarlierSearchPhase.Failed(
                    targetKey = loading.targetKey,
                    issue = if (directoryDenied) EarlierSearchIssue.Denied else EarlierSearchIssue.Network,
                    retryable = !directoryDenied,
                )
            } else {
                state.phase
            }
        state =
            state.copy(
                online = online,
                restricted = restricted,
                directoryDenied = directoryDenied,
                directoryVerified = directoryVerified,
                phase = updatedPhase,
            )
    }

    fun onQueryChanged(query: String) {
        val clean = query.trim()
        if (clean == activeQuery) return
        activeQuery = clean
        cancelJob()
        requestToken++
        state =
            if (clean.isEmpty()) {
                state.copy(
                    expanded = false,
                    showAllTargets = false,
                    selectedTargetKey = null,
                    phase = EarlierSearchPhase.Idle,
                )
            } else {
                state.copy(phase = EarlierSearchPhase.Idle)
            }
    }

    fun toggleExpanded() {
        val next = !state.expanded
        if (!next) {
            cancelJob()
            requestToken++
        }
        state =
            state.copy(
                expanded = next,
                phase = if (!next && state.phase is EarlierSearchPhase.Loading) EarlierSearchPhase.Idle else state.phase,
            )
    }

    fun showAllTargets() {
        state = state.copy(showAllTargets = true)
    }

    fun chooseAnotherTarget() {
        cancelJob()
        requestToken++
        state =
            state.copy(
                expanded = true,
                selectedTargetKey = null,
                phase = EarlierSearchPhase.Idle,
            )
    }

    fun onTargetUnavailable(targetKey: String) {
        val loading = state.phase as? EarlierSearchPhase.Loading
        val loaded = state.phase as? EarlierSearchPhase.Loaded
        val failed = state.phase as? EarlierSearchPhase.Failed
        val matchesPhase = loading?.targetKey == targetKey || loaded?.targetKey == targetKey || failed?.targetKey == targetKey
        if (loading?.targetKey == targetKey) {
            cancelJob()
            requestToken++
        }
        state =
            state.copy(
                selectedTargetKey = state.selectedTargetKey.takeUnless { it == targetKey },
                progressByTarget = state.progressByTarget - targetKey,
                phase = if (matchesPhase) EarlierSearchPhase.Idle else state.phase,
            )
    }

    fun cancelActive() {
        cancelJob()
        requestToken++
        if (state.phase is EarlierSearchPhase.Loading) {
            state = state.copy(phase = EarlierSearchPhase.Idle)
        }
    }

    fun loadEarlier(
        scope: CoroutineScope,
        target: EarlierMessageTarget,
        query: String,
        fetcher: EarlierHistoryPageFetcher,
        authorizedNow: (EarlierMessageTarget) -> Boolean,
    ) {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return
        if (state.directoryDenied || target.key in state.deniedTargets || !authorizedNow(target)) {
            state =
                state.copy(
                    expanded = true,
                    selectedTargetKey = null,
                    phase =
                        EarlierSearchPhase.Failed(
                            targetKey = target.key,
                            issue = EarlierSearchIssue.Denied,
                            retryable = false,
                        ),
                )
            return
        }
        if (state.restricted || !state.online) {
            state =
                state.copy(
                    expanded = true,
                    selectedTargetKey = target.key,
                    phase = EarlierSearchPhase.Failed(target.key, EarlierSearchIssue.Network, retryable = true),
                )
            return
        }
        val existing = state.progressByTarget[target.key]
        if (existing?.reachedStart == true) {
            state =
                state.copy(
                    expanded = true,
                    selectedTargetKey = target.key,
                    phase = EarlierSearchPhase.Loaded(target.key, pageCount = 0, matchedCount = 0, reachedStart = true),
                )
            return
        }
        cancelJob()
        activeQuery = cleanQuery
        val capturedEpoch = scopeEpoch
        val capturedToken = ++requestToken
        val capturedQuery = cleanQuery
        state =
            state.copy(
                expanded = true,
                selectedTargetKey = target.key,
                phase = EarlierSearchPhase.Loading(target.key),
            )

        fun isCurrent(): Boolean = capturedEpoch == scopeEpoch && capturedToken == requestToken && capturedQuery == activeQuery

        activeJob =
            scope.launch {
                val offset =
                    existing?.nextOffset ?: try {
                        fetcher.resolveInitialOffset(target).coerceAtLeast(0)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        0
                    }
                if (!isCurrent()) return@launch
                if (!authorizedNow(target) || state.directoryDenied || target.key in state.deniedTargets) {
                    state =
                        state.copy(
                            selectedTargetKey = null,
                            phase =
                                EarlierSearchPhase.Failed(
                                    targetKey = target.key,
                                    issue = EarlierSearchIssue.AccessChanged,
                                    retryable = false,
                                ),
                        )
                    return@launch
                }
                val outcome =
                    try {
                        fetcher.loadPage(target, offset) {
                            isCurrent() &&
                                authorizedNow(target) &&
                                state.online &&
                                !state.restricted &&
                                !state.directoryDenied
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (!isCurrent()) return@launch
                        val issue =
                            if (error is ServiceReadDeferred) {
                                EarlierSearchIssue.Deferred(error.issue, error.retryAtMs)
                            } else {
                                EarlierSearchIssue.History()
                            }
                        state = state.copy(phase = EarlierSearchPhase.Failed(target.key, issue, retryable = true))
                        return@launch
                    }
                if (!isCurrent()) return@launch
                when (outcome) {
                    is SessionMessagesOutcome.Unauthorized -> {
                        state =
                            state.copy(
                                phase = EarlierSearchPhase.Failed(target.key, EarlierSearchIssue.SignIn, retryable = false),
                            )
                    }
                    is SessionMessagesOutcome.Failure -> {
                        if (outcome.httpCode in setOf(403, 404)) {
                            state =
                                state.copy(
                                    selectedTargetKey = null,
                                    progressByTarget = state.progressByTarget - target.key,
                                    deniedTargets = state.deniedTargets + target.key,
                                    phase =
                                        EarlierSearchPhase.Failed(
                                            targetKey = target.key,
                                            issue = EarlierSearchIssue.Unavailable,
                                            retryable = false,
                                        ),
                                )
                        } else {
                            state =
                                state.copy(
                                    phase =
                                        EarlierSearchPhase.Failed(
                                            targetKey = target.key,
                                            issue = outcome.earlierSearchIssue(),
                                            retryable = outcome.retryable,
                                        ),
                                )
                        }
                    }
                    is SessionMessagesOutcome.Success -> {
                        val terms = sessionSearchTerms(capturedQuery)
                        val matched = countMatchesInHistoryPage(outcome.messages, terms)
                        val prior = state.progressByTarget[target.key] ?: EarlierSearchSessionProgress(nextOffset = offset)
                        val nextOffset = offset + outcome.messages.size
                        val reachedStart = !outcome.hasMore || outcome.messages.isEmpty()
                        val serverIds = outcome.messages.mapNotNull { it.serverId }
                        val updated =
                            EarlierSearchSessionProgress(
                                nextOffset = nextOffset,
                                reachedStart = reachedStart,
                                pagesLoaded = prior.pagesLoaded + 1,
                                lastPageCount = outcome.messages.size,
                                lastPageMatches = matched,
                                loadedServerIds = prior.loadedServerIds + serverIds,
                            )
                        state =
                            state.copy(
                                progressByTarget = state.progressByTarget + (target.key to updated),
                                phase = EarlierSearchPhase.Loaded(target.key, outcome.messages.size, matched, reachedStart),
                            )
                    }
                }
            }
    }

    private fun cancelJob() {
        activeJob?.cancel()
        activeJob = null
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EarlierMessageSearchPanel(
    host: EarlierMessageSearchHost,
    query: String,
    localHits: List<LocalSessionSearchHit>,
    selectedBotProfile: String?,
    includeExternalChannels: Boolean,
    modifier: Modifier = Modifier,
) {
    val locale = LocalHermesLocale.current
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val resources = remember(context, locale, configuration) { context.forHermesLocale(locale).resources }
    val labels = remember(locale, resources) { locale.sidebarLabels(resources) }
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val scaled = HermesDesign.windowProfile.metrics.isFontScaled
    val scope = rememberCoroutineScope()
    val controller = host.controller
    val ui = controller.state
    LaunchedEffect(host.scopeKey, host.online, host.restricted, host.directoryDenied, host.directoryVerified) {
        controller.syncScope(
            key = host.scopeKey,
            online = host.online,
            restricted = host.restricted,
            directoryDenied = host.directoryDenied,
            directoryVerified = host.directoryVerified,
        )
    }
    LaunchedEffect(query) {
        controller.onQueryChanged(query)
    }
    DisposableEffect(controller) {
        onDispose { controller.cancelActive() }
    }
    val targets =
        remember(
            host.directoryEntries,
            localHits,
            host.botLabels,
            selectedBotProfile,
            includeExternalChannels,
            host.canListSessions,
            host.isDenied,
            ui.deniedTargets,
        ) {
            buildEarlierMessageTargets(
                directoryEntries = host.directoryEntries,
                localHits = localHits,
                botLabels = host.botLabels,
                selectedBotProfile = selectedBotProfile,
                includeExternalChannels = includeExternalChannels,
                canListSessions = host.canListSessions,
                isDenied = host.isDenied,
                deniedTargets = ui.deniedTargets,
            )
        }
    if (query.isBlank() || ui.directoryDenied) return
    val selected = ui.selectedTargetKey?.let { key -> targets.firstOrNull { it.key == key } }
    LaunchedEffect(ui.selectedTargetKey, selected) {
        val missingKey = ui.selectedTargetKey
        if (missingKey != null && selected == null) {
            controller.onTargetUnavailable(missingKey)
        }
    }
    val loading = ui.phase is EarlierSearchPhase.Loading
    val selectedProgress = selected?.let { ui.progressByTarget[it.key] }
    val visibleTargets = if (ui.showAllTargets) targets else targets.take(DEFAULT_VISIBLE_EARLIER_TARGETS)
    val localTargets = visibleTargets.filter { it.localMatched }
    val remoteTargets = visibleTargets.filterNot { it.localMatched }

    Column(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextButton(
                onClick = controller::toggleExpanded,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(if (ui.expanded) labels.hideEarlier else labels.findEarlier)
            }
            if (selected != null && !ui.expanded && selectedProgress?.reachedStart != true) {
                TextButton(
                    onClick = { controller.loadEarlier(scope, selected, query, host.fetcher, host::isTargetAllowed) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(labels.earlierPage)
                }
            }
        }
        if (!ui.expanded) return@Column
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = colors.surfaceContainerLow,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    labels.earlierHint,
                    style = typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                if (ui.restricted) {
                    Text(
                        labels.restricted,
                        style = typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else if (!ui.online) {
                    Text(
                        labels.offline,
                        style = typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else if (!ui.directoryVerified) {
                    Text(
                        labels.unverified,
                        style = typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                when (val phase = ui.phase) {
                    is EarlierSearchPhase.Loading -> {
                        HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(36.dp))
                        TextButton(
                            onClick = controller::cancelActive,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(labels.cancel) }
                    }
                    is EarlierSearchPhase.Loaded -> {
                        val text = labels.earlierResult(selected?.title, phase.pageCount, phase.matchedCount, phase.reachedStart)
                        Text(text, style = typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    is EarlierSearchPhase.Failed -> {
                        phase.issue.panelMessage(resources, locale, ui)?.let {
                            Text(it, style = typography.bodySmall, color = colors.error)
                        }
                    }
                    EarlierSearchPhase.Idle -> Unit
                }
                if (selected != null) {
                    val physicalTag =
                        if (selected.multiHistory) labels.history(selected.storedSessionId.rawSessionId().takeLast(6)) else null
                    val meta =
                        listOfNotNull(
                            locale.isolateTitle(selected.botLabel),
                            physicalTag,
                            labels.archived.takeIf { selected.archived },
                            if (selected.localMatched) labels.matched else labels.needsConnection,
                            selectedProgress?.takeIf { it.pagesLoaded > 0 }?.let { labels.pages(it.pagesLoaded) },
                            labels.atStart.takeIf { selectedProgress?.reachedStart == true },
                        ).joinToString(" · ")
                    Text(
                        selected.title,
                        style = typography.titleSmall,
                        color = colors.onSurface,
                        maxLines = if (scaled) 3 else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(meta, style = typography.bodySmall, color = colors.onSurfaceVariant)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (!loading && selectedProgress?.reachedStart != true) {
                            OutlinedButton(
                                onClick = { controller.loadEarlier(scope, selected, query, host.fetcher, host::isTargetAllowed) },
                                enabled = ui.online && !ui.restricted,
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(if (ui.phase is EarlierSearchPhase.Failed) labels.retryPage else labels.earlierPage)
                            }
                        }
                        TextButton(
                            onClick = controller::chooseAnotherTarget,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(labels.chooseChat) }
                    }
                } else if (targets.isEmpty()) {
                    Text(
                        labels.noneAvailable,
                        style = typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    if (localTargets.isNotEmpty()) {
                        Text(
                            labels.deviceMatches,
                            modifier = Modifier.semantics { heading() },
                            style = typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                        localTargets.forEach { target ->
                            EarlierTargetRow(target, ui.progressByTarget[target.key], ui.online && !ui.restricted, scaled) {
                                controller.loadEarlier(scope, target, query, host.fetcher, host::isTargetAllowed)
                            }
                        }
                    }
                    if (remoteTargets.isNotEmpty()) {
                        Text(
                            labels.otherChats,
                            modifier = Modifier.semantics { heading() },
                            style = typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                        remoteTargets.forEach { target ->
                            EarlierTargetRow(target, ui.progressByTarget[target.key], ui.online && !ui.restricted, scaled) {
                                controller.loadEarlier(scope, target, query, host.fetcher, host::isTargetAllowed)
                            }
                        }
                    }
                    if (!ui.showAllTargets && targets.size > visibleTargets.size) {
                        TextButton(
                            onClick = controller::showAllTargets,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(labels.remaining(targets.size - visibleTargets.size)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun EarlierTargetRow(
    target: EarlierMessageTarget,
    progress: EarlierSearchSessionProgress?,
    networkReady: Boolean,
    scaled: Boolean,
    onClick: () -> Unit,
) {
    val locale = LocalHermesLocale.current
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val resources = remember(context, locale, configuration) { context.forHermesLocale(locale).resources }
    val labels = remember(locale, resources) { locale.sidebarLabels(resources) }
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val physicalTag = if (target.multiHistory) labels.history(target.storedSessionId.rawSessionId().takeLast(6)) else null
    val meta =
        listOfNotNull(
            locale.isolateTitle(target.botLabel),
            physicalTag,
            labels.archived.takeIf { target.archived },
            if (target.localMatched) labels.matched else labels.needsConnection,
            progress?.takeIf { it.pagesLoaded > 0 }?.let { labels.pages(it.pagesLoaded) },
            labels.atStart.takeIf { progress?.reachedStart == true },
        ).joinToString(" · ")
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(enabled = networkReady || progress?.reachedStart == true, role = Role.Button, onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            target.title,
            style = typography.bodyMedium,
            color = if (networkReady || progress?.reachedStart == true) colors.onSurface else colors.onSurfaceVariant,
            maxLines = if (scaled) 3 else 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            meta,
            style = typography.bodySmall,
            color = colors.onSurfaceVariant,
            maxLines = if (scaled) 3 else 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
