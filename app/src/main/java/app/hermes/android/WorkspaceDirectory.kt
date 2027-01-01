package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesEmptyState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.HermesTopBar
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.ensureMinimumContrast
import app.hermes.android.designsystem.hermesChevron
import app.hermes.android.designsystem.rememberHermesReducedMotion
import app.hermes.android.designsystem.resolveHermesStateTonePalette

@Composable
internal fun WorkspaceHeader(
    title: String,
    instance: String?,
    onBack: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    HermesTopBar(
        title = title,
        modifier = modifier,
        subtitle = instance,
        navigation = { HermesIconTouchButton(HermesIcon.Back, stringResource(R.string.parity_top_back), onBack) },
        trailingExtra = {
            HermesIconTouchButton(HermesIcon.Search, stringResource(R.string.parity_setup_search), onSearch)
        },
    )
}

@Composable
internal fun DirectoryTitle(
    title: String,
    count: Int? = null,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .fillMaxWidth()
            .padding(top = 16.dp, bottom = 7.dp, start = 4.dp, end = 4.dp)
            .semantics(mergeDescendants = true) { heading() },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            color = scheme.onSurface,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (count != null && count > 0) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(scheme.surfaceContainerHigh)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(
                    text = count.toString(),
                    color = ensureMinimumContrast(scheme.primary, scheme.surfaceContainerHigh),
                    style = HermesDesign.textStyles.badgeTabular,
                    maxLines = 1,
                )
            }
        }
    }
}

/** Let secondary text reflow below its title. Trailing values must not squeeze the action off a narrow screen. */
@Composable
internal fun DirectoryRow(
    title: String,
    icon: HermesIcon,
    description: String? = null,
    tag: String? = null,
    emphasized: Boolean = false,
    problem: Boolean = false,
    expanded: Boolean? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val background =
        when {
            problem -> colors.errorContainer
            emphasized -> colors.primaryContainer
            else -> colors.surfaceContainerLow
        }
    val ink =
        when {
            problem -> colors.onErrorContainer
            emphasized -> colors.onPrimaryContainer
            else -> colors.onSurface
        }
    val expansion =
        when (expanded) {
            true -> stringResource(R.string.parity_setup_expanded)
            false -> stringResource(R.string.parity_setup_collapsed)
            null -> null
        }
    val accent = ensureMinimumContrast(if (problem) colors.error else colors.primary, background)
    val line = ensureMinimumContrast(if (problem || emphasized) ink else colors.onSurfaceVariant, background)
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .clip(shape)
            .background(background, shape)
            .then(if (tag == null) Modifier else Modifier.testTag(tag))
            .semantics {
                if (expansion != null) stateDescription = expansion
            }.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        HermesIconGlyph(icon, null, size = 21.dp, tint = accent)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                title,
                color = ink,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (!description.isNullOrBlank()) {
                Text(
                    description,
                    color = line,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        HermesIconGlyph(
            icon = HermesIcon.ChevronRight,
            contentDescription = null,
            size = 16.dp,
            tint = line,
            modifier =
                if (expanded != null) {
                    Modifier.hermesChevron(open = expanded, closedDegrees = 0f, openDegrees = 90f)
                } else {
                    Modifier
                },
        )
    }
}

internal fun activityReadProblem(
    denied: Boolean,
    verified: Boolean,
    configured: Boolean,
    profileError: Boolean,
    directory: SessionDirectory,
    issue: ServiceIssue?,
    resources: android.content.res.Resources,
): String? =
    when {
        denied -> "当前账号无权查看伙伴。"
        profileError || !verified && issue != null -> guidanceReadProblem(resources, issue) ?: "暂时无法读取伙伴列表。"
        !verified -> "正在加载伙伴…"
        !configured -> "当前实例还没有可用的伙伴。"
        directory.error != null -> if (directory.hasResult) "刷新失败。仍可查看上次载入的动态。" else "暂时无法读取动态。"
        directory.failedProfiles.isNotEmpty() -> "部分伙伴的动态未更新。"
        !directory.hasResult -> "正在加载动态…"
        else -> null
    }

internal fun resourcesReadProblem(
    denied: Boolean,
    verified: Boolean,
    configured: Boolean,
    profileError: Boolean,
    issue: ServiceIssue?,
    resources: android.content.res.Resources,
): String? =
    when {
        denied -> "当前账号无权查看伙伴。"
        profileError || !verified && issue != null -> guidanceReadProblem(resources, issue) ?: "暂时无法读取伙伴列表。"
        !verified -> "正在加载成果…"
        !configured -> "当前实例还没有可用的伙伴。"
        else -> null
    }

private fun isActivityLoading(
    denied: Boolean,
    verified: Boolean,
    configured: Boolean,
    profileError: Boolean,
    directory: SessionDirectory,
    issue: ServiceIssue?,
): Boolean =
    !denied &&
        !profileError &&
        issue == null &&
        (
            !verified ||
                (configured && directory.error == null && directory.failedProfiles.isEmpty() && !directory.hasResult)
        )

private fun isResourcesLoading(
    denied: Boolean,
    verified: Boolean,
    profileError: Boolean,
    issue: ServiceIssue?,
): Boolean = !denied && !profileError && issue == null && !verified

internal data class ActivityFeedSections(
    val actionNeeded: List<InboxItem>,
    val inProgress: List<MessageFeedRow>,
    val needsReview: List<TaskResult>,
    val recentCompleted: List<TaskResult>,
) {
    val isEmpty: Boolean
        get() = actionNeeded.isEmpty() && inProgress.isEmpty() && needsReview.isEmpty() && recentCompleted.isEmpty()
}

internal data class ResourcesFeedSections(
    val allByRecency: List<SafeLibraryArtifact>,
    val starred: List<SafeLibraryArtifact>,
) {
    val totalCount: Int get() = allByRecency.size
    val latestId: String? get() = allByRecency.firstOrNull()?.id
    val isEmpty: Boolean get() = allByRecency.isEmpty()

    fun visible(starredOnly: Boolean): List<SafeLibraryArtifact> = if (starredOnly && starred.isNotEmpty()) starred else allByRecency
}

/**
 * Canonical identity for actionable inbox entries so deduplication, Compose keys, and
 * MainActivity/preview lookup distinguish every real action inside the same group room
 * (pending send, member approval, member retry/discard) or conversation.
 */
internal sealed interface InboxTargetIdentity {
    data class Prompt(
        val sessionKey: String,
        val startedAt: Long?,
        val section: String?,
        val ownerProfile: String?,
        val sessionId: String?,
        val requestId: String?,
    ) : InboxTargetIdentity

    data class Directory(
        val profile: String?,
        val sessionId: String,
        val ownerAccount: String?,
    ) : InboxTargetIdentity

    data class Group(
        val profile: String,
        val roomKey: String,
        val pendingSend: Boolean,
        val actionKind: String?,
        val memberId: String?,
        val taskId: String?,
        val generation: Int?,
        val requestId: String?,
    ) : InboxTargetIdentity
}

internal fun InboxTarget.actionIdentity(): InboxTargetIdentity =
    when (this) {
        is InboxTarget.Prompt ->
            InboxTargetIdentity.Prompt(
                sessionKey = sessionKey,
                startedAt = startedAt,
                section = section,
                ownerProfile = location?.owner?.profile,
                sessionId = location?.sessionId,
                requestId =
                    when (val card = prompt) {
                        is Part.Approval -> card.requestId
                        is Part.Clarify -> card.requestId
                        else -> null
                    },
            )
        is InboxTarget.Directory ->
            InboxTargetIdentity.Directory(
                profile = owner?.profile ?: entry.sessionId.sessionProfile(),
                sessionId = entry.sessionId,
                ownerAccount = owner?.account,
            )
        is InboxTarget.Group ->
            InboxTargetIdentity.Group(
                profile = room.profile,
                roomKey = room.key,
                pendingSend = pendingSend,
                actionKind = action?.kind,
                memberId = action?.memberId,
                taskId = action?.taskId,
                generation = action?.generation,
                requestId = action?.requestId,
            )
    }

internal fun InboxItem.actionIdentity(): InboxTargetIdentity = target.actionIdentity()

internal fun InboxTargetIdentity.stableKey(): String =
    when (this) {
        is InboxTargetIdentity.Prompt ->
            "req:prompt:" + taskKey(sessionKey, startedAt?.toString(), section, ownerProfile, sessionId, requestId)
        is InboxTargetIdentity.Directory ->
            "req:dir:" + taskKey(profile, sessionId, ownerAccount)
        is InboxTargetIdentity.Group ->
            "req:group:" +
                taskKey(
                    profile,
                    roomKey,
                    pendingSend.toString(),
                    actionKind,
                    memberId,
                    taskId,
                    generation?.toString(),
                    requestId,
                )
    }

/** Strict identity match for MainActivity/preview re-verification without collapsing distinct group actions. */
internal fun InboxTarget.matchesExactIdentity(other: InboxTarget): Boolean {
    if (actionIdentity() != other.actionIdentity()) return false
    return when (this) {
        is InboxTarget.Prompt ->
            other is InboxTarget.Prompt &&
                (prompt == null || other.prompt == null || prompt === other.prompt)
        is InboxTarget.Directory ->
            other is InboxTarget.Directory &&
                owner == other.owner &&
                entry == other.entry
        is InboxTarget.Group ->
            other is InboxTarget.Group &&
                (
                    action == null &&
                        other.action == null ||
                        action != null &&
                        other.action != null &&
                        action.sameCard(other.action)
                )
    }
}

/** Resolve one exact live inbox item for a clicked target; returns null if missing or ambiguous. */
internal fun List<InboxItem>.findExactTarget(target: InboxTarget): InboxItem? = singleOrNull { it.target.matchesExactIdentity(target) }

private fun InboxTarget.Prompt.qualifiedSessionIds(): Set<String> =
    location
        ?.let { loc ->
            listOfNotNull(loc.sessionId, loc.historySessionId)
                .filter(String::isNotBlank)
                .mapTo(mutableSetOf()) { sid -> profileSessionKey(loc.owner.profile, sid) }
        }.orEmpty()

/** Remove running rows that already appear under action-needed, and collapse duplicate running rows. */
internal fun filterRunningNotInWaiting(
    running: List<MessageFeedRow>,
    waitingTargets: List<InboxTarget>,
): List<MessageFeedRow> {
    val waitingSessionKeys = mutableSetOf<String>()
    val waitingQualifiedIds = mutableSetOf<String>()
    val waitingRoomKeys = mutableSetOf<String>()
    for (target in waitingTargets) {
        when (target) {
            is InboxTarget.Prompt -> {
                waitingSessionKeys.add(target.sessionKey)
                waitingQualifiedIds.addAll(target.qualifiedSessionIds())
            }
            is InboxTarget.Directory -> waitingQualifiedIds.addAll(target.entry.allKnownKeys())
            is InboxTarget.Group -> waitingRoomKeys.add(target.room.key)
        }
    }
    val seenRowKeys = mutableSetOf<String>()
    val seenRooms = mutableSetOf<String>()
    val seenQualified = mutableSetOf<String>()
    val out = ArrayList<MessageFeedRow>(running.size)
    for (row in running) {
        val localKey = row.local?.key
        val roomKey = row.room?.key
        val rowQualified =
            buildSet {
                addAll(row.item.sessionIds)
                row.item.directoryEntry?.let { addAll(it.allKnownKeys()) }
            }
        val alreadyWaiting =
            row.key in waitingSessionKeys ||
                (localKey != null && localKey in waitingSessionKeys) ||
                (roomKey != null && roomKey in waitingRoomKeys) ||
                rowQualified.any { it in waitingQualifiedIds }
        if (alreadyWaiting) continue
        val duplicateRun =
            row.key in seenRowKeys ||
                (roomKey != null && roomKey in seenRooms) ||
                (rowQualified.isNotEmpty() && rowQualified.any { it in seenQualified })
        if (duplicateRun) continue
        seenRowKeys.add(row.key)
        if (roomKey != null) seenRooms.add(roomKey)
        seenQualified.addAll(rowQualified)
        out.add(row)
    }
    return out
}

/** Order Activity items into four non-overlapping groups: 需要操作, 进行中, 需要查看, 最近完成. */
internal fun buildActivityFeed(
    inbox: List<InboxItem>,
    running: List<MessageFeedRow>,
    results: List<TaskResult>,
): ActivityFeedSections {
    val seenIdentities = mutableSetOf<InboxTargetIdentity>()
    val uniqueByAction = inbox.filter { seenIdentities.add(it.actionIdentity()) }
    val promptQualifiedIds =
        uniqueByAction
            .mapNotNull { it.target as? InboxTarget.Prompt }
            .flatMapTo(mutableSetOf()) { it.qualifiedSessionIds() }
    val roomsWithConcreteActions =
        uniqueByAction
            .mapNotNull { it.target as? InboxTarget.Group }
            .filter { it.action != null }
            .mapTo(mutableSetOf()) { it.room.profile to it.room.key }
    val seenDirIds = mutableSetOf<String>()
    val actionNeeded =
        uniqueByAction.filter { item ->
            when (val target = item.target) {
                is InboxTarget.Prompt -> true
                is InboxTarget.Directory ->
                    target.entry.allKnownKeys().none { it in promptQualifiedIds } &&
                        seenDirIds.add(target.entry.sessionId)
                is InboxTarget.Group ->
                    target.pendingSend ||
                        target.action != null ||
                        (target.room.profile to target.room.key) !in roomsWithConcreteActions
            }
        }
    val inProgress = filterRunningNotInWaiting(running, actionNeeded.map { it.target })
    val uniqueResults =
        results
            .groupBy { it.key }
            .values
            .map { entries ->
                entries.maxWith(
                    compareBy(TaskResult::needsReview)
                        .thenBy { it.unread }
                        .thenBy { it.occurred },
                )
            }
    val (issues, completed) = uniqueResults.partition(TaskResult::needsReview)
    return ActivityFeedSections(
        actionNeeded = actionNeeded,
        inProgress = inProgress,
        needsReview = issues.sortedByDescending { it.occurred },
        recentCompleted = completed.sortedByDescending { it.occurred },
    )
}

internal fun shouldShowActivityEmptyState(
    readProblem: String?,
    checkingProfiles: Boolean,
    feed: ActivityFeedSections,
    deliveries: Int = 0,
): Boolean = readProblem == null && !checkingProfiles && feed.isEmpty && deliveries <= 0

internal fun buildResourcesFeed(artifacts: List<SafeLibraryArtifact>): ResourcesFeedSections {
    val unique =
        artifacts
            .groupBy { it.id }
            .values
            .map { duplicates ->
                val kept = duplicates.any { it.kept }
                val newest = duplicates.maxWith(compareBy<SafeLibraryArtifact> { it.timestampMs }.thenBy { it.kept })
                if (newest.kept == kept) newest else newest.copy(kept = kept)
            }.sortedWith(
                compareByDescending<SafeLibraryArtifact> { it.timestampMs }
                    .thenByDescending { it.kept }
                    .thenBy { it.id },
            )
    return ResourcesFeedSections(
        allByRecency = unique,
        starred = unique.filter { it.kept },
    )
}

internal data class ArtifactDisplayMeta(
    val typeLabel: String,
    val timeLabel: String?,
    val sourceLabel: String?,
)

internal fun formatArtifactSource(
    profile: String,
    sessionTitle: String,
    title: String,
    botLabels: Map<String, String>,
): String? {
    val bot = botLabels[profile]?.takeIf(String::isNotBlank) ?: profile.takeIf(String::isNotBlank)
    val cleanTitle = title.trim()
    val session = sessionTitle.trim().takeIf { it.isNotEmpty() && it != cleanTitle && it != bot }
    return listOfNotNull(bot, session).distinct().joinToString(" · ").ifBlank { null }
}

internal fun formatArtifactMeta(
    artifact: SafeLibraryArtifact,
    botLabels: Map<String, String>,
    formatTime: (Long) -> String = ::resultTime,
): ArtifactDisplayMeta {
    val source = formatArtifactSource(artifact.profile, artifact.sessionTitle, artifact.title, botLabels)
    val time =
        artifact.timestampMs
            .takeIf { it > 0L }
            ?.let(formatTime)
            ?.ifBlank { null }
    return ArtifactDisplayMeta(
        typeLabel = artifact.kind.label,
        timeLabel = time,
        sourceLabel = source,
    )
}

/**
 * Primary workspace surface for Activity ("动态") and Resources ("资料").
 * Narrow viewports keep the user's primary feed continuous and open grouped tools from one bottom dock;
 * wide viewports dedicate an independent right-hand column to auxiliary tools.
 * First-tapping a task invokes its review/detail callback directly without authorizing actions.
 */
@Composable
internal fun WorkspaceDirectory(
    tab: HomeTab,
    instance: String,
    services: ServiceAvailability,
    profiles: BotProfileStore,
    directory: SessionDirectory,
    inbox: List<InboxItem>,
    running: List<MessageFeedRow>,
    results: List<TaskResult>,
    deliveries: Int,
    artifacts: List<SafeLibraryArtifact>,
    bots: List<SidebarBotFilterOption>,
    onSearch: () -> Unit,
    onOpenModule: (ParityRoute) -> Unit,
    onOpenResult: (TaskResult) -> Unit,
    onOpenPrompt: (InboxTarget) -> Unit,
    onOpenRun: (MessageFeedRow) -> Unit,
    onOpenSchedule: (String) -> Unit,
    onOpenLibrary: (SafeLibraryArtifact?) -> Unit,
    onOpenProjects: () -> Unit,
    checkingProfiles: Boolean,
    onRetryDirectory: () -> Unit,
    onBack: () -> Unit,
    mobileHandoffs: List<ForegroundHandoffItem> = emptyList(),
    onOpenMobileHandoff: (ForegroundHandoffItem) -> Unit = {},
    onPreviewPrompt: ((InboxItem) -> Unit)? = null,
    onPreviewRun: ((MessageFeedRow) -> Unit)? = null,
) {
    val activity = tab == HomeTab.Activity

    fun canReadDeliveries() = profiles.directoryVerified && !profiles.directoryDenied && bots.isNotEmpty()
    val visibleDeliveries = if (canReadDeliveries()) deliveries else 0
    val botLabels = remember(bots) { bots.associate { it.profile to it.label } }
    val visibleHandoffs =
        mobileHandoffs.filter { item ->
            val profile = item.subject.botProfile
            profiles.directoryVerified && !profiles.directoryDenied && profile in botLabels && profiles.canStartChat(profile)
        }
    val activityFeed = remember(inbox, running, results) { buildActivityFeed(inbox, running, results) }
    val resourcesFeed = remember(artifacts) { buildResourcesFeed(artifacts) }
    val roster = services.rest("/api/profiles")
    val active = services.rest("/api/profiles/active")
    val rosterState = rememberServiceState(services, roster)
    val activeState = rememberServiceState(services, active)
    val issue = rosterState.issue ?: activeState.issue
    val directoryResources = androidx.compose.ui.platform.LocalResources.current
    val activityUnavailable =
        activityReadProblem(
            profiles.directoryDenied,
            profiles.directoryVerified,
            bots.isNotEmpty(),
            profiles.directoryError.isNotBlank(),
            directory,
            issue,
            directoryResources,
        )
    val resourcesUnavailable =
        resourcesReadProblem(
            profiles.directoryDenied,
            profiles.directoryVerified,
            bots.isNotEmpty(),
            profiles.directoryError.isNotBlank(),
            issue,
            directoryResources,
        )
    val activityLoading =
        isActivityLoading(
            profiles.directoryDenied,
            profiles.directoryVerified,
            bots.isNotEmpty(),
            profiles.directoryError.isNotBlank(),
            directory,
            issue,
        )
    val resourcesLoading =
        isResourcesLoading(
            profiles.directoryDenied,
            profiles.directoryVerified,
            profiles.directoryError.isNotBlank(),
            issue,
        )
    val retry =
        !checkingProfiles &&
            !profiles.directoryDenied &&
            !directory.manualRefreshing &&
            !directory.loading &&
            (directory.error != null || directory.failedProfiles.isNotEmpty() || profiles.directoryError.isNotBlank()) &&
            services.shouldCheck(roster, manual = true) &&
            services.shouldCheck(active, manual = true)

    var pickingBot by remember(tab, bots.map { it.profile }) { mutableStateOf(false) }
    var actionPanelOpen by remember(tab) { mutableStateOf(false) }
    var starredOnly by remember(tab) { mutableStateOf(false) }
    var browser by remember { mutableStateOf(false) }
    var restoreTriggerFocus by remember(tab) { mutableStateOf(false) }
    val effectiveStarredOnly = starredOnly && resourcesFeed.starred.isNotEmpty()
    val index = rememberLazyListState()
    val tools = rememberLazyListState()
    val triggerFocus = remember { FocusRequester() }

    fun dismissActionPanel(returnFocus: Boolean = true) {
        if (actionPanelOpen) {
            restoreTriggerFocus = returnFocus
            actionPanelOpen = false
            pickingBot = false
        }
    }

    fun runPanelAction(action: () -> Unit) {
        dismissActionPanel(returnFocus = false)
        action()
    }

    val groupedActions: LazyListScope.() -> Unit = {
        workspaceActionGroups(
            tab = tab,
            bots = bots,
            deliveries = visibleDeliveries,
            pickingBot = pickingBot,
            onTogglePickingBot = { pickingBot = !pickingBot },
            onOpenSchedule = { owner -> runPanelAction { onOpenSchedule(owner) } },
            onOpenModule = { route -> runPanelAction { onOpenModule(route) } },
            onOpenProjects = { runPanelAction(onOpenProjects) },
            onOpenBrowser = { runPanelAction { browser = true } },
        )
    }

    val primaryFeed: LazyListScope.() -> Unit = {
        if (activity) {
            if (activityUnavailable != null && !activityLoading) {
                item(key = "activity-notice") {
                    DirectoryNotice(
                        text = activityUnavailable,
                        retry = onRetryDirectory.takeIf { retry },
                    )
                }
            }
            val actionRows = activityFeed.actionNeeded.size + visibleHandoffs.size
            if (actionRows > 0) {
                item(key = "title-action-needed") {
                    DirectoryTitle("需要操作", activityFeed.actionNeeded.size + visibleHandoffs.sumOf { it.count })
                }
                itemsIndexed(visibleHandoffs, key = { _, item -> "mobile-handoff:${item.subject.storageKey()}" }) { idx, item ->
                    WorkspaceFeedCardRow(
                        title = "${item.count} 项手机请求待处理",
                        icon = HermesIcon.Phone,
                        tone = HermesStateTone.Warn,
                        shape = HermesDesign.dimens.radii.segmentedRowShape(idx, actionRows),
                        metaLine = item.botLabel(bots),
                        preview = "去私聊查看",
                        tag = "activity-mobile-handoff",
                        emphasizedContainer = true,
                        modifier = Modifier.padding(bottom = groupGap(idx, actionRows)),
                        onClick = { onOpenMobileHandoff(item) },
                    )
                }
                itemsIndexed(
                    activityFeed.actionNeeded,
                    key = { _, item -> item.actionIdentity().stableKey() },
                ) { idx, pending ->
                    val row = visibleHandoffs.size + idx
                    val shape = HermesDesign.dimens.radii.segmentedRowShape(row, actionRows)
                    val groupTarget = pending.target as? InboxTarget.Group
                    val icon =
                        when {
                            groupTarget?.pendingSend == true -> HermesIcon.Refresh
                            groupTarget?.action?.kind == "approval" -> HermesIcon.Shield
                            groupTarget?.action?.kind == "retry" -> HermesIcon.Refresh
                            groupTarget?.action?.kind == "discard" -> HermesIcon.Info
                            groupTarget != null -> HermesIcon.Group
                            pending.target is InboxTarget.Prompt && pending.target.prompt is Part.Clarify -> HermesIcon.Help
                            "问" in pending.label || "澄清" in pending.label -> HermesIcon.Help
                            else -> HermesIcon.Shield
                        }
                    val tone =
                        when {
                            groupTarget?.pendingSend == true || groupTarget?.action?.kind == "discard" -> HermesStateTone.Error
                            else -> HermesStateTone.Warn
                        }
                    val groupMember =
                        groupTarget?.action?.let { act ->
                            groupTarget.room.members
                                .find { it.id == act.memberId }
                                ?.label
                                ?.takeIf(String::isNotBlank)
                                ?: act.memberId.takeIf(String::isNotBlank)
                        }
                    val rawDetail =
                        pending.detail
                            .trim()
                            .takeIf { it.isNotEmpty() && it != pending.label.trim() && it != pending.source.trim() }
                    val preview = rawDetail ?: groupMember?.takeIf { it != pending.source.trim() }
                    val hostBot =
                        groupTarget
                            ?.room
                            ?.profile
                            ?.let { botLabels[it] ?: it }
                            ?.takeIf { it.isNotBlank() && it != pending.source.trim() }
                    val metaLine =
                        listOfNotNull(
                            pending.source.trim().takeIf(String::isNotEmpty),
                            hostBot,
                        ).distinct().joinToString(" · ").ifBlank { null }
                    val badge =
                        when {
                            groupTarget?.pendingSend == true && "待发" !in pending.label -> "待发"
                            else -> null
                        }
                    WorkspaceFeedCardRow(
                        title = pending.label,
                        icon = icon,
                        tone = tone,
                        shape = shape,
                        metaLine = metaLine,
                        preview = preview,
                        badge = badge,
                        tag = "activity-request",
                        emphasizedContainer = true,
                        modifier = Modifier.padding(bottom = groupGap(row, actionRows)),
                        onClick = {
                            if (onPreviewPrompt != null) onPreviewPrompt(pending) else onOpenPrompt(pending.target)
                        },
                    )
                }
            }
            if (activityFeed.inProgress.isNotEmpty()) {
                item(key = "title-in-progress") { DirectoryTitle("进行中", activityFeed.inProgress.size) }
                itemsIndexed(
                    activityFeed.inProgress,
                    key = { _, row -> "run:${row.key}" },
                ) { idx, row ->
                    val shape = HermesDesign.dimens.radii.segmentedRowShape(idx, activityFeed.inProgress.size)
                    val title = row.title.ifBlank { "进行中的任务" }
                    val bot = row.profile?.let { botLabels[it] ?: it }?.takeIf(String::isNotBlank)
                    val meta = listOfNotNull(bot, if (row.room != null) "工作组" else null).joinToString(" · ").ifBlank { null }
                    val preview =
                        row.summary.preview
                            .trim()
                            .takeIf { it.isNotEmpty() && it != title }
                    WorkspaceFeedCardRow(
                        title = title,
                        icon = if (row.room != null) HermesIcon.Group else HermesIcon.Bolt,
                        tone = HermesStateTone.Live,
                        shape = shape,
                        metaLine = meta,
                        preview = preview,
                        liveIndicator = true,
                        tag = "activity-running",
                        modifier = Modifier.padding(bottom = groupGap(idx, activityFeed.inProgress.size)),
                        onClick = {
                            if (onPreviewRun != null) onPreviewRun(row) else onOpenRun(row)
                        },
                    )
                }
            }
            if (activityFeed.needsReview.isNotEmpty()) {
                item(key = "title-needs-review") { DirectoryTitle("需要查看", activityFeed.needsReview.size) }
                itemsIndexed(
                    activityFeed.needsReview,
                    key = { _, item -> "issue:${item.key}" },
                ) { idx, item ->
                    val shape = HermesDesign.dimens.radii.segmentedRowShape(idx, activityFeed.needsReview.size)
                    val tone =
                        if (!item.failed &&
                            (item.storageIssue == ReplyStorageIssue.Settlement || item.interrupted && item.storageIssue == null)
                        ) {
                            HermesStateTone.Warn
                        } else {
                            HermesStateTone.Error
                        }
                    val bot =
                        item.source.profile
                            ?.let { botLabels[it] ?: it }
                            ?.takeIf(String::isNotBlank)
                    val title = item.displayLabel.ifBlank { item.source.title.ifBlank { "任务异常" } }
                    val sourceTitle =
                        item.source.title
                            .trim()
                            .takeIf { it.isNotEmpty() && it != title }
                    val time =
                        item.occurred
                            .takeIf { it > 0L }
                            ?.let(::resultTime)
                            ?.ifBlank { null }
                    val meta = listOfNotNull(sourceTitle, bot, time).distinct().joinToString(" · ").ifBlank { null }
                    val preview = item.body.trim().takeIf { it.isNotEmpty() && it != title }
                    WorkspaceFeedCardRow(
                        title = title,
                        icon = HermesIcon.Info,
                        tone = tone,
                        shape = shape,
                        metaLine = meta,
                        preview = preview,
                        emphasizedContainer = true,
                        tag = "activity-issue",
                        modifier = Modifier.padding(bottom = groupGap(idx, activityFeed.needsReview.size)),
                        onClick = { onOpenResult(item) },
                    )
                }
            }
            if (activityFeed.recentCompleted.isNotEmpty()) {
                item(key = "title-recent-completed") { DirectoryTitle("最近完成", activityFeed.recentCompleted.size) }
                itemsIndexed(
                    activityFeed.recentCompleted,
                    key = { _, item -> "done:${item.key}" },
                ) { idx, item ->
                    val shape = HermesDesign.dimens.radii.segmentedRowShape(idx, activityFeed.recentCompleted.size)
                    val title = item.source.title.ifBlank { item.displayLabel.ifBlank { "已完成任务" } }
                    val status = item.displayLabel.trim().takeIf { it.isNotEmpty() && it != title }
                    val bot =
                        item.source.profile
                            ?.let { botLabels[it] ?: it }
                            ?.takeIf(String::isNotBlank)
                    val time =
                        item.occurred
                            .takeIf { it > 0L }
                            ?.let(::resultTime)
                            ?.ifBlank { null }
                    val meta = listOfNotNull(status, bot, time).distinct().joinToString(" · ").ifBlank { null }
                    val preview = item.body.trim().takeIf { it.isNotEmpty() && it != title && it != status }
                    WorkspaceFeedCardRow(
                        title = title,
                        icon = HermesIcon.Check,
                        tone = if (item.unread) HermesStateTone.Ok else HermesStateTone.Neutral,
                        shape = shape,
                        metaLine = meta,
                        preview = preview,
                        badge = "未读".takeIf { item.unread },
                        tag = "activity-completed",
                        modifier = Modifier.padding(bottom = groupGap(idx, activityFeed.recentCompleted.size)),
                        onClick = { onOpenResult(item) },
                    )
                }
            }
            if (activityFeed.isEmpty && visibleDeliveries > 0) {
                item(key = "activity-deliveries") {
                    DirectoryRow(
                        title = "投递记录",
                        icon = HermesIcon.Inbox,
                        description = "$visibleDeliveries 条未读 · 查看定时运行的回复",
                        tag = "activity-deliveries",
                        emphasized = true,
                        onClick = { if (canReadDeliveries()) onOpenModule(ParityRoute.RoutinesInbox) },
                    )
                }
            } else if (visibleHandoffs.isEmpty() &&
                shouldShowActivityEmptyState(activityUnavailable, checkingProfiles, activityFeed, visibleDeliveries)
            ) {
                item(key = "activity-idle") {
                    HermesEmptyState(
                        icon = HermesIcon.Check,
                        title = "目前没有待处理或近期动态",
                        description = "需要操作、进行中或近期完成的事项会出现在这里",
                        modifier = Modifier.padding(top = 12.dp).testTag("activity-idle"),
                    )
                }
            } else if (visibleHandoffs.isEmpty() &&
                activityFeed.isEmpty &&
                (activityLoading || (activityUnavailable == null && checkingProfiles))
            ) {
                item(key = "activity-loading") {
                    HermesShimmerList(
                        count = 5,
                        lines = 2,
                        showLeadingCircle = true,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        } else {
            item(key = "resources-all") {
                ResourcesOverviewRow(
                    totalCount = resourcesFeed.totalCount,
                    onClick = { onOpenLibrary(null) },
                )
            }
            if (resourcesFeed.isEmpty) {
                when {
                    resourcesLoading || (resourcesUnavailable == null && checkingProfiles) -> {
                        item(key = "resources-loading") {
                            HermesShimmerList(
                                count = 5,
                                lines = 2,
                                showLeadingCircle = true,
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                    }
                    resourcesUnavailable != null -> {
                        item(key = "resources-notice") {
                            DirectoryNotice(
                                text = resourcesUnavailable,
                                retry = onRetryDirectory.takeIf { retry },
                            )
                        }
                    }
                    else -> {
                        item(key = "resources-empty") {
                            HermesEmptyState(
                                icon = HermesIcon.Folder,
                                title = "这台手机还没有保存对话成果",
                                description = "长按对话里的消息或导出文件后，会按收藏与最近整理在这里",
                                modifier = Modifier.padding(top = 12.dp).testTag("resources-empty"),
                            )
                        }
                    }
                }
            } else {
                val visibleArtifacts = resourcesFeed.visible(effectiveStarredOnly)
                item(key = "resources-feed-header") {
                    ResourcesFeedHeader(
                        starredOnly = effectiveStarredOnly,
                        visibleCount = visibleArtifacts.size,
                        starredCount = resourcesFeed.starred.size,
                        onToggleStarred = { starredOnly = !effectiveStarredOnly },
                    )
                }
                itemsIndexed(
                    visibleArtifacts,
                    key = { _, record -> "artifact:${record.id}" },
                ) { idx, record ->
                    ArtifactDirectoryRow(
                        artifact = record,
                        meta = formatArtifactMeta(record, botLabels),
                        shape = HermesDesign.dimens.radii.segmentedRowShape(idx, visibleArtifacts.size),
                        tag = if (record.id == resourcesFeed.latestId) "resource-latest" else null,
                        modifier = Modifier.padding(bottom = groupGap(idx, visibleArtifacts.size)),
                        onClick = { onOpenLibrary(record) },
                    )
                }
            }
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .readingWallpaper(HermesWallpaperArea.Workbench)
            .onPreviewKeyEvent { event ->
                if (actionPanelOpen && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    dismissActionPanel()
                    true
                } else {
                    false
                }
            },
    ) {
        val policy = resolveDirectoryViewportPolicy(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale)
        val panelShowing = !policy.splitColumns && actionPanelOpen
        LaunchedEffect(policy.splitColumns) {
            if (policy.splitColumns && actionPanelOpen) {
                actionPanelOpen = false
                pickingBot = false
            }
        }
        LaunchedEffect(panelShowing, restoreTriggerFocus) {
            if (!panelShowing && restoreTriggerFocus) {
                restoreTriggerFocus = false
                runCatching { triggerFocus.requestFocus() }
            }
        }
        BackHandler(enabled = panelShowing) { dismissActionPanel() }

        val header: @Composable () -> Unit = {
            WorkspaceHeader(
                title = tab.localizedTitle(),
                instance = instance,
                onBack = onBack,
                onSearch = onSearch,
                modifier =
                    if (policy.inlineHeader) {
                        Modifier.statusBarsPadding()
                    } else {
                        Modifier.background(MaterialTheme.colorScheme.surface).statusBarsPadding()
                    },
            )
        }
        val horizontalPadding = if (policy.compactChrome) 12.dp else 16.dp
        val backgroundModifier =
            if (panelShowing) {
                Modifier.fillMaxSize().focusProperties { canFocus = false }.clearAndSetSemantics {}
            } else {
                Modifier.fillMaxSize()
            }

        Column(backgroundModifier) {
            if (!policy.inlineHeader) header()
            Row(Modifier.weight(1f).fillMaxWidth()) {
                RefreshableContent(
                    refreshing = checkingProfiles || directory.manualRefreshing || directory.loading,
                    onRefresh = if (!profiles.directoryDenied) onRetryDirectory else null,
                    modifier = Modifier.weight(1f).fillMaxHeight().focusGroup(),
                ) {
                    Box(
                        Modifier.fillMaxSize(),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        LazyColumn(
                            state = index,
                            modifier =
                                Modifier
                                    .widthIn(max = if (policy.splitColumns) 720.dp else Dp.Unspecified)
                                    .fillMaxSize()
                                    .testTag("directory-${tab.name}"),
                            contentPadding =
                                PaddingValues(
                                    start = horizontalPadding,
                                    end = horizontalPadding,
                                    top = if (policy.inlineHeader) 0.dp else 6.dp,
                                    bottom = if (policy.splitColumns) 28.dp else 18.dp,
                                ),
                        ) {
                            if (policy.inlineHeader) {
                                item(key = "inline-header") { header() }
                            }
                            primaryFeed()
                        }
                    }
                }
                if (policy.splitColumns) {
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                    WorkspaceActionColumn(
                        tab = tab,
                        maxWidth = this@BoxWithConstraints.maxWidth,
                        inlineHeader = policy.inlineHeader,
                        listState = tools,
                        content = groupedActions,
                    )
                }
            }
            if (!policy.splitColumns) {
                WorkspaceActionTriggerBar(
                    tab = tab,
                    deliveries = visibleDeliveries,
                    open = actionPanelOpen,
                    compact = policy.compactChrome,
                    focusRequester = triggerFocus,
                    onClick = { actionPanelOpen = !actionPanelOpen },
                )
            }
        }

        if (!policy.splitColumns) {
            WorkspaceActionSheetOverlay(
                open = actionPanelOpen,
                tab = tab,
                maxHeight = maxHeight,
                compact = policy.compactChrome,
                listState = tools,
                onDismiss = ::dismissActionPanel,
                content = groupedActions,
            )
        }
    }
    if (browser) BrowserDialog { browser = false }
}

private fun groupGap(
    index: Int,
    count: Int,
): Dp = if (index < count - 1) 2.dp else 0.dp

@Composable
private fun LivePulseIndicator(color: Color) {
    val reducedMotion = rememberHermesReducedMotion()
    val alpha =
        if (reducedMotion) {
            1f
        } else {
            val transition = rememberInfiniteTransition(label = "workspaceLivePulse")
            val animated by transition.animateFloat(
                initialValue = 1f,
                targetValue = 0.35f,
                animationSpec =
                    infiniteRepeatable(
                        animation =
                            tween(
                                durationMillis = HermesMotionTokens.Durations.LiveDotPulseMs / 2,
                                easing = HermesMotionTokens.Easings.FastOutSlowIn,
                            ),
                        repeatMode = RepeatMode.Reverse,
                    ),
                label = "workspaceLivePulseAlpha",
            )
            animated
        }
    Box(
        Modifier
            .size(7.dp)
            .graphicsLayer { this.alpha = alpha }
            .clip(CircleShape)
            .background(color),
    )
}

@Composable
private fun WorkspaceFeedCardRow(
    title: String,
    icon: HermesIcon,
    tone: HermesStateTone,
    shape: Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    metaLine: String? = null,
    preview: String? = null,
    badge: String? = null,
    liveIndicator: Boolean = false,
    emphasizedContainer: Boolean = false,
    tag: String? = null,
) {
    val colors = HermesDesign.colors
    val palette = resolveHermesStateTonePalette(tone)
    val background = if (emphasizedContainer) palette.container else colors.surfaceContainerLow
    val titleColor = if (emphasizedContainer) palette.onContainer else colors.onSurface
    val metaColor = ensureMinimumContrast(if (emphasizedContainer) palette.onContainer else colors.onSurfaceVariant, background)
    val iconWellColor = if (emphasizedContainer) palette.badgeContainer else palette.container
    val iconTint = ensureMinimumContrast(if (emphasizedContainer) palette.onContainer else palette.accent, iconWellColor)

    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = HermesDesign.dimens.sizes.listRowMinHeight)
            .clip(shape)
            .background(background, shape)
            .then(if (tag == null) Modifier else Modifier.testTag(tag))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(iconWellColor),
            contentAlignment = Alignment.Center,
        ) {
            HermesIconGlyph(icon, null, size = 19.dp, tint = iconTint)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (liveIndicator) LivePulseIndicator(ensureMinimumContrast(palette.accent, background))
                Text(
                    text = title,
                    color = titleColor,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            if (!metaLine.isNullOrBlank()) {
                Text(
                    text = metaLine,
                    color = metaColor,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!preview.isNullOrBlank()) {
                Text(
                    text = preview,
                    color = metaColor,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!badge.isNullOrBlank()) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(palette.badgeContainer)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(
                    text = badge,
                    color = ensureMinimumContrast(palette.badgeContent, palette.badgeContainer),
                    style = HermesDesign.textStyles.badgeTabular,
                    maxLines = 1,
                )
            }
        }
        HermesIconGlyph(HermesIcon.ChevronRight, null, size = 15.dp, tint = metaColor)
    }
}

@Composable
private fun ResourcesOverviewRow(
    totalCount: Int,
    onClick: () -> Unit,
) {
    val colors = HermesDesign.colors
    val shape = RoundedCornerShape(20.dp)
    val background = colors.surfaceContainer
    val secondary = ensureMinimumContrast(colors.onSurfaceVariant, background)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .heightIn(min = 60.dp)
            .clip(shape)
            .background(background, shape)
            .testTag("resources-library")
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 15.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(13.dp))
                .background(colors.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            HermesIconGlyph(
                icon = HermesIcon.Folder,
                contentDescription = null,
                size = 20.dp,
                tint = ensureMinimumContrast(colors.onPrimaryContainer, colors.primaryContainer),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "全部成果",
                color = colors.onSurface,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "文档、图片、图表和链接",
                color = secondary,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (totalCount > 0) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(colors.primaryContainer)
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            ) {
                Text(
                    text = totalCount.toString(),
                    color = ensureMinimumContrast(colors.onPrimaryContainer, colors.primaryContainer),
                    style = HermesDesign.textStyles.badgeTabular,
                    maxLines = 1,
                )
            }
        }
        HermesIconGlyph(HermesIcon.ChevronRight, null, size = 16.dp, tint = secondary)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResourcesFeedHeader(
    starredOnly: Boolean,
    visibleCount: Int,
    starredCount: Int,
    onToggleStarred: () -> Unit,
) {
    val colors = HermesDesign.colors
    val title = if (starredOnly) "收藏" else "最近"
    val chipShape = CircleShape
    val chipBg = if (starredOnly) colors.primaryContainer else colors.surfaceContainerHigh
    val chipInk = ensureMinimumContrast(if (starredOnly) colors.onPrimaryContainer else colors.onSurfaceVariant, chipBg)
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp, start = 4.dp, end = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.heightIn(min = HermesDesign.dimens.sizes.minTouchTarget).semantics(mergeDescendants = true) { heading() },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                color = colors.onSurface,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (visibleCount > 0) {
                Box(
                    Modifier
                        .clip(CircleShape)
                        .background(colors.surfaceContainerHigh)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = visibleCount.toString(),
                        color = ensureMinimumContrast(colors.primary, colors.surfaceContainerHigh),
                        style = HermesDesign.textStyles.badgeTabular,
                        maxLines = 1,
                    )
                }
            }
        }
        if (starredCount > 0) {
            Box(
                Modifier
                    .heightIn(min = HermesDesign.dimens.sizes.minTouchTarget)
                    .testTag("resources-starred-filter")
                    .semantics {
                        stateDescription = if (starredOnly) "已筛选收藏" else "全部按时间"
                    }.clickable(role = Role.Button, onClick = onToggleStarred),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier
                        .clip(chipShape)
                        .background(chipBg, chipShape)
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HermesIconGlyph(
                        icon = if (starredOnly) HermesIcon.Check else HermesIcon.StarFill,
                        contentDescription = null,
                        size = 14.dp,
                        tint = if (starredOnly) chipInk else ensureMinimumContrast(HermesDesign.semanticColors.warning, chipBg),
                    )
                    Text(
                        text = if (starredOnly) "仅看收藏" else "收藏 $starredCount",
                        color = chipInk,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ArtifactDirectoryRow(
    artifact: SafeLibraryArtifact,
    meta: ArtifactDisplayMeta,
    shape: Shape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tag: String? = null,
) {
    val colors = HermesDesign.colors
    val semantic = HermesDesign.semanticColors
    val background = colors.surfaceContainerLow
    val secondary = ensureMinimumContrast(colors.onSurfaceVariant, background)
    val wellBg = if (artifact.kept) colors.primaryContainer else colors.surfaceContainerHigh
    val wellTint = ensureMinimumContrast(if (artifact.kept) colors.onPrimaryContainer else colors.primary, wellBg)
    val badgeBg = colors.surfaceContainerHigh
    val badgeInk = ensureMinimumContrast(colors.onSurfaceVariant, badgeBg)

    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = HermesDesign.dimens.sizes.listRowMinHeight)
            .clip(shape)
            .background(background, shape)
            .then(if (tag == null) Modifier else Modifier.testTag(tag))
            .semantics {
                if (artifact.kept) stateDescription = "已收藏"
            }.clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(wellBg),
            contentAlignment = Alignment.Center,
        ) {
            HermesIconGlyph(artifact.kind.icon(), null, size = 19.dp, tint = wellTint)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = artifact.title.ifBlank { meta.typeLabel },
                    color = colors.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (artifact.kept) {
                    HermesIconGlyph(
                        icon = HermesIcon.StarFill,
                        contentDescription = null,
                        size = 14.dp,
                        tint = ensureMinimumContrast(semantic.warning, background),
                    )
                }
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(badgeBg)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = meta.typeLabel,
                        color = badgeInk,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                    )
                }
                if (!meta.timeLabel.isNullOrBlank()) {
                    Text(
                        text = meta.timeLabel,
                        color = secondary,
                        style = HermesDesign.textStyles.badgeTabular,
                        maxLines = 1,
                    )
                }
                if (!meta.sourceLabel.isNullOrBlank()) {
                    Text(
                        text = meta.sourceLabel,
                        color = secondary,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        HermesIconGlyph(HermesIcon.ChevronRight, null, size = 15.dp, tint = secondary)
    }
}

@Composable
internal fun DirectoryNotice(
    text: String,
    retry: (() -> Unit)? = null,
) {
    val colors = HermesDesign.colors
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 4.dp)
            .clip(shape)
            .background(colors.surfaceContainerLow, shape)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = ensureMinimumContrast(colors.onSurfaceVariant, colors.surfaceContainerLow),
        )
        if (retry != null) {
            TextButton(onClick = retry, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("重新读取")
            }
        }
    }
}

private fun LibraryArtifactKind.icon(): HermesIcon =
    when (this) {
        LibraryArtifactKind.LINK -> HermesIcon.Browser
        LibraryArtifactKind.DIAGRAM -> HermesIcon.Branch
        LibraryArtifactKind.TABLE -> HermesIcon.Columns
        LibraryArtifactKind.ATTACHMENT -> HermesIcon.File
        LibraryArtifactKind.CALENDAR_OR_PROPOSAL -> HermesIcon.Calendar
        LibraryArtifactKind.TEXT -> HermesIcon.Comment
    }
