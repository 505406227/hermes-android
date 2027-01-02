package app.hermes.android

import android.content.res.Resources
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesShimmerPill
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.ensureMinimumContrast
import app.hermes.android.designsystem.hermesChevron
import app.hermes.android.designsystem.hermesSessionRowSwipe
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

internal const val SIDEBAR_SWIPE_EDGE_EXCLUSION_DP_VALUE: Float = 20f
private val SIDEBAR_SWIPE_ARCHIVE_WIDTH = 66.dp
private val SIDEBAR_SWIPE_DELETE_WIDTH = 66.dp

internal enum class SidebarBackLayer { Server, Row, Search, Selection, Archive }

internal fun sidebarBackLayer(
    server: Boolean,
    row: Boolean,
    search: Boolean,
    selecting: Boolean,
    archived: Boolean,
): SidebarBackLayer? =
    when {
        server -> SidebarBackLayer.Server
        selecting -> SidebarBackLayer.Selection
        search -> SidebarBackLayer.Search
        row -> SidebarBackLayer.Row
        archived -> SidebarBackLayer.Archive
        else -> null
    }

internal data class SessionSidebarItem(
    val key: String,
    val title: String,
    val status: String?,
    val selected: Boolean,
    val lastActiveAt: Long,
    val onSelect: () -> Unit,
    val directoryEntry: DirectorySession? = null,
    val sessionIds: Set<String> = emptySet(),
    val forkDepth: Int = 0,
    val isFork: Boolean = false,
    val isQuarantined: Boolean = false,
    val profileName: String? = null,
    val sourceChannel: String? = null,
    val cloudPinned: Boolean = false,
    val cloudArchived: Boolean = false,
    val hasLocalDraft: Boolean = false,
    val deletionBlockedReason: String? = null,
    @param:StringRes val deletionBlockedReasonRes: Int? = null,
    val hasPendingApproval: Boolean = false,
    val localHistoryKey: String? = null,
    val displayStatus: SessionDisplayStatus = SessionDisplayStatus.Idle,
    // Extra identities require permission. Other branches only widen the scope of deletion.
    val reviewAliases: Set<String> = emptySet(),
    val deletionAliases: Set<String> = emptySet(),
    val nonHistoryTarget: SidebarNonHistoryTarget? = null,
)

internal fun SessionSidebarItem.resolvedProfileName(): String? =
    profileName?.takeIf(String::isNotBlank)
        ?: directoryEntry?.sessionId?.sessionProfile()
        ?: sessionIds.firstNotNullOfOrNull { it.sessionProfile() }

internal fun effectiveSidebarForkKeys(
    baseForkKeys: Set<String>,
    localShelves: List<ShelvedSession>,
    items: List<SessionSidebarItem> = emptyList(),
): Set<String> =
    baseForkKeys +
        localShelves.mapNotNull { it.entry?.storedSessionId?.takeIf { _ -> it.isFork } } +
        items.mapNotNull { row ->
            (row.directoryEntry?.storedSessionId ?: row.localHistoryKey ?: row.sessionIds.singleOrNull())
                ?.takeIf { row.isFork || row.directoryEntry?.isRealFork(baseForkKeys) == true }
        }

internal fun SessionSidebarItem.accessReviewKeys(): Set<String> =
    (directoryEntry?.allKnownKeys().orEmpty() - deletionAliases) + sessionIds + reviewAliases

/** Access follows the chosen branch, including any unresolved or foreign aliases. */
internal fun SessionSidebarItem.allowsSessionAccess(
    profile: String?,
    denied: (String?, String?) -> Boolean,
): Boolean {
    val keys = accessReviewKeys()
    return keys.isNotEmpty() && keys.none { it.sessionProfile() != profile || denied(profile, it.rawSessionId()) }
}

internal fun SessionSidebarItem.matchesPendingApproval(
    keys: Set<String>,
    forkChildKeys: Set<String> = emptySet(),
): Boolean {
    if (isQuarantined || keys.isEmpty()) return false
    if (key in keys) return true
    val stripped =
        when {
            key.startsWith("session:") -> key.removePrefix("session:")
            key.startsWith("local:") -> key.removePrefix("local:")
            key.startsWith("archived:") -> key.removePrefix("archived:")
            else -> null
        }
    val dir = directoryEntry
    if (dir != null && (isFork || dir.isRealFork(forkChildKeys))) {
        val hasLegacyParent =
            dir.sessionId !in forkChildKeys &&
                dir.storedSessionId in forkChildKeys &&
                dir.branchedFrom.isNullOrBlank() &&
                dir.forkAfterRowId == null
        val sameSession = !hasLegacyParent && dir.sessionId in keys
        return sameSession || dir.storedSessionId in keys || (key.startsWith("local:") && stripped in keys)
    }
    if (dir == null) {
        val physical = localHistoryKey ?: sessionIds.singleOrNull()
        if (isFork || physical in forkChildKeys) {
            return physical in keys || (key.startsWith("local:") && stripped in keys)
        }
    }
    if (stripped != null && stripped in keys) return true
    if (sessionIds.any { it in keys && it !in forkChildKeys }) return true
    if (dir != null) {
        if (dir.sessionId in keys || (dir.lineageRootId !in forkChildKeys && dir.lineageRootId in keys)) return true
        val stored = dir.storedSessionId
        if (!stored.isNullOrBlank() && stored in keys) return true
    }
    return false
}

internal fun SessionSidebarItem.withActivityGuards(
    pending: Set<String>,
    running: Set<String> = emptySet(),
    forkChildKeys: Set<String> = emptySet(),
): SessionSidebarItem {
    if (pending.isEmpty() && running.isEmpty()) return this
    if (hasPendingApproval) return this
    if (matchesPendingApproval(pending, forkChildKeys)) return copy(hasPendingApproval = true)
    if (deletionBlockedReason != null || deletionBlockedReasonRes != null) return this
    if (deletionReviewKeys().any { it in pending || (it !in sessionIds && it in running) }) {
        return copy(deletionBlockedReasonRes = R.string.parity_delete_blocked_related)
    }
    return this
}

internal fun applyPendingApprovalFlags(
    items: List<SessionSidebarItem>,
    pendingApprovalSessionKeys: Set<String>,
    forkChildKeys: Set<String> = emptySet(),
): List<SessionSidebarItem> =
    if (pendingApprovalSessionKeys.isEmpty()) {
        items
    } else {
        items.map { it.withActivityGuards(pendingApprovalSessionKeys, forkChildKeys = forkChildKeys) }
    }

internal data class SidebarRow(
    val key: String,
    val title: String,
    val status: String?,
    val forkDepth: Int = 0,
    val isFork: Boolean = false,
    val displayStatus: SessionDisplayStatus = SessionDisplayStatus.Idle,
)

@Immutable
internal data class SidebarBotFilterOption(
    val profile: String,
    val label: String,
    val avatar: Bitmap? = null,
)

@Immutable
internal data class SidebarServerQuickOption(
    val originKey: String,
    val name: String,
    val address: String = "",
    val health: ServerHealthSnapshot? = null,
    val isCurrent: Boolean = false,
    val healthCheck: ServerCheck = ServerCheck(),
    val isLocal: Boolean = false,
)

@Immutable
internal data class SidebarProjectItem(
    val key: String,
    val id: String,
    val name: String,
    val profile: String? = null,
    val botLabel: String? = null,
    val subtitle: String? = null,
    val kind: ProjectKind = ProjectKind.Saved,
    val sessionCount: Int? = null,
    val sessionIds: Set<String> = emptySet(),
    val sessions: List<SessionSidebarItem> = emptyList(),
    val onOpenProject: (() -> Unit)? = null,
)

@Immutable
internal data class SessionDeleteAssessment(
    val canDelete: Boolean,
    val blockedReason: String?,
    val isPinnedWarning: Boolean,
    val hasLocalDraftWarning: Boolean,
    private val reviewedTitle: String?,
    @param:StringRes val blockedReasonRes: Int? = null,
) {
    val hasWarning: Boolean get() = reviewedTitle != null

    fun warningText(
        resources: Resources,
        locale: HermesLocale,
    ): String {
        val title = reviewedTitle ?: return ""
        val impact = resources.getString(R.string.parity_menu_delete_impact, locale.isolateTitle(title))
        return if (hasLocalDraftWarning) {
            impact + "\n" + resources.getString(R.string.parity_menu_handle_draft)
        } else {
            impact
        }
    }
}

internal fun HermesLocale.isolateTitle(title: String): String = if (isRtl) "\u2068${title}\u2069" else title

internal fun isVerifiedDirectSource(source: String?): Boolean {
    val clean = source?.trim()?.lowercase(Locale.ROOT) ?: return false
    return clean.isNotEmpty() && clean in directDirectorySources
}

internal fun isExternalChannelSource(source: String?): Boolean {
    val clean = source?.trim()?.lowercase(Locale.ROOT) ?: return false
    if (clean.isEmpty()) return false
    return clean !in directDirectorySources
}

internal fun SessionSidebarItem.isExternalChannelItem(): Boolean =
    isExternalChannelSource(sourceChannel) || directoryEntry?.isExternalChannel == true

internal fun SessionSidebarItem.hasUnknownSourceChannel(): Boolean {
    if (key.startsWith("group:") || key.startsWith("local:")) return false
    if (!sourceChannel.isNullOrBlank()) return false
    val dir = directoryEntry ?: return sessionIds.isNotEmpty() || key.startsWith("session:") || key.startsWith("archived:")
    return dir.isUnknownSource
}

internal fun externalChannelDisplayLabel(source: String?): String? {
    if (!isExternalChannelSource(source)) return null
    return when (val clean = source!!.trim().lowercase(Locale.ROOT)) {
        "telegram" -> "Telegram"
        "discord" -> "Discord"
        "slack" -> "Slack"
        "cron" -> "Cron"
        "whatsapp" -> "WhatsApp"
        "feishu", "lark" -> "飞书"
        "webhook" -> "Webhook"
        else -> clean.replaceFirstChar { it.uppercase(Locale.ROOT) }
    }
}

internal fun isLocalOnlyShelfEntry(
    item: SessionSidebarItem,
    localShelf: SessionShelf?,
): Boolean =
    (localShelf == SessionShelf.Pinned && !item.cloudPinned) ||
        (localShelf == SessionShelf.Archived && !item.cloudArchived)

internal fun sidebarCanonicalDedupKey(
    item: SessionSidebarItem,
    forkChildKeys: Set<String> = emptySet(),
): String {
    val entry = item.directoryEntry
    if (entry != null) {
        return if (item.isFork || entry.isRealFork(forkChildKeys)) {
            "fork:${entry.storedSessionId}"
        } else {
            "lineage:${entry.lineageRootId}"
        }
    }
    if (item.isFork) return "fork:${item.key}"
    if (item.key.startsWith("local:") || item.key.startsWith("group:")) return item.key
    return when {
        item.key.startsWith("archived:") -> "lineage:${item.key.removePrefix("archived:")}"
        item.key.startsWith("session:") -> "lineage:${item.key.removePrefix("session:")}"
        else -> item.key
    }
}

internal class ArchiveReview {
    val access = linkedSetOf<String>()
    val deletion = linkedSetOf<String>()
}

/** Review each version before normalization and merging remove aliases from the drawer row. */
internal fun SessionIdentityIndex.archiveReviewKeys(
    directory: SessionDirectory,
    archived: Collection<DirectorySession>,
): Map<String, ArchiveReview> {
    if (archived.isEmpty()) return emptyMap()
    val keys = mutableMapOf<String, ArchiveReview>()

    fun ArchiveReview.include(entry: DirectorySession) {
        access.addAll(entry.branchAccessKeys(normalizedForRouting(entry), forkChildKeys, forkParentsByChild))
        deletion.addAll(entry.allKnownKeys())
        deletion.addAll(entry.deletionLineage)
    }
    for (entry in archived) keys.getOrPut(canonicalKey(entry)) { ArchiveReview() }.include(entry)
    for (entry in directory.sessions()) keys[canonicalKey(entry)]?.include(entry)
    return keys
}

/** A room or local editor has its own identity. Neither can authorize a history read. */
internal class SidebarNonHistoryTarget private constructor(
    private val key: String,
    private val owner: String?,
    val room: HostedGroupRoom?,
    val editor: SessionState?,
    private val current: DeliveryPermission,
) {
    fun matches(
        row: SessionSidebarItem,
        profile: String?,
        denied: (String?, String?) -> Boolean,
    ): Boolean {
        if (key != row.key ||
            profile != owner ||
            row.profileName != owner ||
            row.directoryEntry != null ||
            row.localHistoryKey != null ||
            row.sessionIds.isNotEmpty() ||
            row.reviewAliases.isNotEmpty() ||
            row.deletionAliases.isNotEmpty() ||
            row.cloudArchived ||
            row.isFork ||
            row.isQuarantined ||
            !current()
        ) {
            return false
        }
        if (editor == null) return true
        return !editor.previewUnavailable &&
            !editor.stale &&
            !denied(owner, editor.sessionId) &&
            !denied(owner, editor.storedSessionId) &&
            !denied(owner, editor.confirmedRealSid)
    }

    companion object {
        fun group(
            room: HostedGroupRoom,
            read: DeliveryPermission,
        ) = SidebarNonHistoryTarget(room.key, room.profile, room, null, read)

        fun local(
            state: ChatState,
            editor: SessionState,
            visible: (String?) -> Boolean,
        ): SidebarNonHistoryTarget? {
            if (editor.hostedRoomKey != null ||
                editor.historySessionId != null ||
                editor.confirmedRealSid != null ||
                editor.stale
            ) {
                return null
            }
            val placeholder = editor.placeholderSid
            val id = editor.sessionId
            val stored = editor.storedSessionId
            if (!placeholder && (id != null || stored != null)) return null
            val profile = editor.botProfile
            val slot = editor.composerSlot
            val revision = editor.accessRevision
            val generation = state.authGeneration
            val key = if (placeholder) localSessionSlot(profile, id ?: return null, true) else "local:${editor.key}"
            return SidebarNonHistoryTarget(key, profile, null, editor) {
                val now = state.sessions[editor.key] ?: state.composer.takeIf { it.key == editor.key }
                now === editor &&
                    state.authGeneration == generation &&
                    editor.accessRevision == revision &&
                    editor.botProfile == profile &&
                    editor.composerSlot == slot &&
                    !editor.stale &&
                    editor.hostedRoomKey == null &&
                    editor.historySessionId == null &&
                    editor.placeholderSid == placeholder &&
                    editor.sessionId == id &&
                    editor.storedSessionId == stored &&
                    editor.confirmedRealSid == null &&
                    visible(profile)
            }
        }
    }
}

internal fun SessionSidebarItem.allowsNavigation(
    profile: String?,
    denied: (String?, String?) -> Boolean,
): Boolean = nonHistoryTarget?.matches(this, profile, denied) ?: allowsSessionAccess(profile, denied)

/** The displayed entry can omit an alias that still participates in the access decision. */
internal fun SessionSidebarItem.guardedForDrawer(
    state: ChatState,
    denied: (String?, String?) -> Boolean,
): SessionSidebarItem? {
    val generation = state.authGeneration
    val profile = resolvedProfileName()
    if (!allowsNavigation(profile, denied)) return null
    return copy(onSelect = {
        if (state.logged && state.authGeneration == generation && state.appScope.isActive && allowsNavigation(profile, denied)) {
            onSelect()
        }
    })
}

private fun SessionSidebarItem.retainingAccessReview(other: SessionSidebarItem): SessionSidebarItem {
    val extra = other.accessReviewKeys() - accessReviewKeys()
    val deletions = other.deletionReviewKeys() - deletionReviewKeys() - extra
    if (extra.isEmpty() && deletions.isEmpty()) return this
    return copy(reviewAliases = reviewAliases + extra, deletionAliases = deletionAliases + deletions)
}

internal fun mergeSidebarAllItems(
    recent: List<SessionSidebarItem>,
    missing: List<SessionSidebarItem>,
    archived: List<SessionSidebarItem>,
    forkChildKeys: Set<String> = emptySet(),
): List<SessionSidebarItem> {
    // A draft can still have its editor key or the physical tip of a compressed conversation.
    // Only a scoped, unambiguous server identity may attach it to a different row.
    val resolvedForkChildKeys =
        forkChildKeys +
            sessionForkChildKeys(
                (recent.asSequence() + missing.asSequence() + archived.asSequence()).mapNotNull { it.directoryEntry },
                emptyList(),
            )
    val archivedKeys = mutableMapOf<String, String?>()
    for (row in archived) {
        if (!row.cloudArchived) continue
        val key = sidebarCanonicalDedupKey(row, resolvedForkChildKeys)
        val profile = row.resolvedProfileName() ?: continue
        for (id in row.sessionIds) {
            if (id.sessionProfile() != profile) continue
            archivedKeys[id] = if (id in archivedKeys && archivedKeys[id] != key) null else key
        }
    }
    val merged = LinkedHashMap<String, SessionSidebarItem>()
    for (row in recent.asSequence() + missing.asSequence()) {
        val archiveKey =
            if (row.directoryEntry == null && !row.isQuarantined && !row.key.startsWith("local:") && archivedKeys.isNotEmpty()) {
                val profile = row.resolvedProfileName()
                row.sessionIds
                    .mapNotNull { id ->
                        if (id.sessionProfile() == profile) archivedKeys[id] else null
                    }.distinct()
                    .singleOrNull()
                    ?.takeIf { key -> row.isFork == key.startsWith("fork:") }
            } else {
                null
            }
        val key = archiveKey ?: sidebarCanonicalDedupKey(row, resolvedForkChildKeys)
        merged[key] = merged[key]?.retainingAccessReview(row) ?: row
    }
    for (row in archived) {
        val canonical = sidebarCanonicalDedupKey(row, resolvedForkChildKeys)
        val existing = merged[canonical]
        if (existing == null) {
            merged[canonical] = row
        } else if (row.cloudArchived || existing.cloudArchived) {
            val base = if (!existing.cloudArchived) row else existing
            val other = if (!existing.cloudArchived) existing else row
            val externalSource =
                listOf(
                    base.sourceChannel,
                    other.sourceChannel,
                    base.directoryEntry?.source,
                    other.directoryEntry?.source,
                ).fold<String?, String?>(null) { acc, candidate ->
                    pickDeterministicExternalSource(acc, candidate)
                }
            val mergedSource =
                when {
                    externalSource != null -> externalSource
                    base.hasUnknownSourceChannel() || other.hasUnknownSourceChannel() -> null
                    else ->
                        resolveSessionSourceChannel(
                            base.sourceChannel,
                            other.sourceChannel,
                            base.directoryEntry?.source,
                            other.directoryEntry?.source,
                        )
                }
            val resolvedForkParents =
                sessionForkParentMap(
                    (recent.asSequence() + missing.asSequence() + archived.asSequence()).mapNotNull { it.directoryEntry },
                    emptyList(),
                )
            val baseDir = base.directoryEntry
            val otherDir = other.directoryEntry
            val mergedDir =
                when {
                    baseDir != null && otherDir != null -> {
                        val combined = mergeDuplicateStoredEntry(otherDir, baseDir, resolvedForkChildKeys, resolvedForkParents)
                        combined.copy(
                            archived = true,
                            source = mergedSource.orEmpty(),
                            deletionLineage = combined.deletionLineage + otherDir.deletionLineage + baseDir.deletionLineage,
                        )
                    }
                    baseDir != null -> baseDir.copy(archived = true, source = mergedSource.orEmpty())
                    otherDir != null -> otherDir.copy(archived = true, source = mergedSource.orEmpty())
                    else -> null
                }
            val mergedIsFork = base.isFork || other.isFork || mergedDir?.isRealFork(resolvedForkChildKeys) == true
            val mergedSessionIds =
                if (mergedIsFork) {
                    mergedDir?.routingKeys(resolvedForkChildKeys, resolvedForkParents) ?: (base.sessionIds + other.sessionIds)
                } else {
                    (base.sessionIds + other.sessionIds) - resolvedForkChildKeys
                }
            val mergedAccess = base.accessReviewKeys() + other.accessReviewKeys()
            merged[canonical] =
                base.copy(
                    selected = base.selected || other.selected,
                    localHistoryKey = base.localHistoryKey ?: other.localHistoryKey,
                    hasLocalDraft = base.hasLocalDraft || other.hasLocalDraft,
                    status = base.status ?: other.status,
                    directoryEntry = mergedDir,
                    sessionIds = mergedSessionIds,
                    reviewAliases = mergedAccess - mergedSessionIds,
                    deletionAliases = (base.deletionReviewKeys() + other.deletionReviewKeys()) - mergedAccess,
                    sourceChannel = mergedSource,
                    isFork = mergedIsFork,
                    hasPendingApproval = base.hasPendingApproval || other.hasPendingApproval,
                    deletionBlockedReason = base.deletionBlockedReason ?: other.deletionBlockedReason,
                    deletionBlockedReasonRes = base.deletionBlockedReasonRes ?: other.deletionBlockedReasonRes,
                )
        }
    }
    return merged.values.toList()
}

internal fun filterSidebarItems(
    items: List<SessionSidebarItem>,
    selectedBotProfile: String?,
    includeExternalChannels: Boolean,
    archivedView: Boolean,
    localShelves: List<ShelvedSession>,
    forkChildKeys: Set<String> = emptySet(),
): List<SessionSidebarItem> {
    val allForkKeys = effectiveSidebarForkKeys(forkChildKeys, localShelves, items)
    val filtered =
        items.filter { row ->
            val profileOk =
                selectedBotProfile == null ||
                    row.resolvedProfileName() == selectedBotProfile ||
                    (row.key.startsWith("local:") && row.resolvedProfileName() == null)
            val channelOk = includeExternalChannels || !row.isExternalChannelItem()
            profileOk && channelOk
        }
    val pinned = mutableListOf<SessionSidebarItem>()
    val normal = mutableListOf<SessionSidebarItem>()
    val archived = mutableListOf<SessionSidebarItem>()
    for (row in filtered) {
        val localShelf = localShelves.firstOrNull { it.matches(row, allForkKeys) }?.shelf
        val isArchived = row.cloudArchived || localShelf == SessionShelf.Archived
        val isPinned = !isArchived && (row.cloudPinned || localShelf == SessionShelf.Pinned)
        when {
            isArchived -> archived += row
            isPinned -> pinned += row
            else -> normal += row
        }
    }
    return if (archivedView) archived else pinned + normal
}

internal fun assessSessionDelete(
    item: SessionSidebarItem,
    localShelf: SessionShelf?,
): SessionDeleteAssessment {
    if (item.isQuarantined) {
        return SessionDeleteAssessment(
            canDelete = false,
            blockedReason = "这份草稿关联了两个会话，暂不可删除",
            isPinnedWarning = false,
            hasLocalDraftWarning = false,
            reviewedTitle = null,
        )
    }
    if (item.isExternalChannelItem() || item.hasUnknownSourceChannel()) {
        return SessionDeleteAssessment(
            canDelete = false,
            blockedReason = if (item.isExternalChannelItem()) "外部渠道会话仅支持查看，不可删除" else "会话来源尚未核实，暂不可删除",
            isPinnedWarning = false,
            hasLocalDraftWarning = false,
            reviewedTitle = null,
        )
    }
    if (item.key.startsWith("group:") || item.key.startsWith("local:")) {
        return SessionDeleteAssessment(
            canDelete = false,
            blockedReason = "此条目不支持私聊删除",
            isPinnedWarning = false,
            hasLocalDraftWarning = false,
            reviewedTitle = null,
        )
    }
    val activeStatusBlock =
        item.deletionBlockedReason
            ?: when {
                item.deletionBlockedReasonRes != null -> null
                item.hasPendingApproval ||
                    item.displayStatus == SessionDisplayStatus.NeedsConfirmation ||
                    item.status == "待批准" ||
                    item.status == "待确认" -> "请先处理待批准操作"
                item.displayStatus == SessionDisplayStatus.Thinking ||
                    item.status == RUNNING_LABEL -> "请先停止回复"
                item.displayStatus == SessionDisplayStatus.Unconfirmed -> "请先核对上一条消息的送达状态。"
                item.hasLocalDraft -> "请先处理尚未发送的草稿。"
                else -> null
            }
    val activeStatusBlockRes = item.deletionBlockedReasonRes.takeIf { item.deletionBlockedReason == null }
    val isPinned = item.cloudPinned || localShelf == SessionShelf.Pinned
    val blocked = activeStatusBlock != null || activeStatusBlockRes != null
    return SessionDeleteAssessment(
        canDelete = !blocked && !isPinned,
        blockedReason = activeStatusBlock ?: "请先取消置顶".takeIf { isPinned && activeStatusBlockRes == null },
        blockedReasonRes = activeStatusBlockRes,
        isPinnedWarning = isPinned,
        hasLocalDraftWarning = item.hasLocalDraft,
        reviewedTitle = item.title,
    )
}

internal data class SidebarRowActionPolicy(
    val isExternalChannel: Boolean,
    val canOrganize: Boolean,
    val canPin: Boolean,
    val canRename: Boolean,
    val canArchive: Boolean,
    val canDelete: Boolean,
    val showDeleteMenuItem: Boolean,
    val deleteAssessment: SessionDeleteAssessment?,
    val shelfIssue: ControlIssue? = null,
)

internal fun resolveSidebarRowActionPolicy(
    item: SessionSidebarItem?,
    hasOrganization: Boolean,
    mutations: SidebarMutationCallbacks,
    localShelf: SessionShelf?,
): SidebarRowActionPolicy {
    if (item == null) {
        return SidebarRowActionPolicy(
            isExternalChannel = false,
            canOrganize = false,
            canPin = false,
            canRename = false,
            canArchive = false,
            canDelete = false,
            showDeleteMenuItem = false,
            deleteAssessment = null,
        )
    }
    if (item.isQuarantined) {
        return SidebarRowActionPolicy(
            isExternalChannel = false,
            canOrganize = false,
            canPin = false,
            canRename = false,
            canArchive = false,
            canDelete = false,
            showDeleteMenuItem = false,
            deleteAssessment = null,
        )
    }
    if (item.isExternalChannelItem() || item.hasUnknownSourceChannel()) {
        return SidebarRowActionPolicy(
            isExternalChannel = item.isExternalChannelItem(),
            canOrganize = false,
            canPin = false,
            canRename = false,
            canArchive = false,
            canDelete = false,
            showDeleteMenuItem = false,
            deleteAssessment = assessSessionDelete(item, localShelf),
        )
    }
    val isGroupRow = item.key.startsWith("group:")
    val isLocalUnsent = item.key.startsWith("local:")
    val hasTarget = item.directoryEntry != null || item.sessionIds.isNotEmpty() || isGroupRow
    if (!hasTarget) {
        return SidebarRowActionPolicy(
            isExternalChannel = false,
            canOrganize = false,
            canPin = false,
            canRename = false,
            canArchive = false,
            canDelete = false,
            showDeleteMenuItem = false,
            deleteAssessment = null,
        )
    }
    val issue = if (isLocalUnsent) null else mutations.shelfIssue?.invoke(item)
    val canPin = issue == null && ((!isGroupRow && mutations.onCloudPin != null) || hasOrganization)
    val canRename = issue == null && !isGroupRow && !isLocalUnsent && mutations.onRename != null
    val canArchive = issue == null && ((!isGroupRow && mutations.onCloudArchive != null) || hasOrganization)
    val showDelete = !isGroupRow && !isLocalUnsent && mutations.onDelete != null
    val deleteAssess = if (showDelete) assessSessionDelete(item, localShelf) else null
    val canDelete = deleteAssess?.canDelete == true && (issue == null || issue == ControlIssue.Unsupported)
    val canOrganize = canPin || canRename || canArchive || showDelete || issue != null
    return SidebarRowActionPolicy(
        isExternalChannel = false,
        canOrganize = canOrganize,
        canPin = canPin,
        canRename = canRename,
        canArchive = canArchive,
        shelfIssue = issue,
        canDelete = canDelete,
        showDeleteMenuItem = showDelete,
        deleteAssessment = deleteAssess,
    )
}

internal fun sidebarAccessibilityActionLabels(
    policy: SidebarRowActionPolicy,
    isPinned: Boolean,
    isArchived: Boolean,
): List<String> {
    if (!policy.canOrganize || policy.isExternalChannel) return emptyList()
    return buildList {
        if (policy.canPin) add(if (isPinned) "取消置顶" else "置顶")
        if (policy.canRename) add("重命名")
        if (policy.canArchive) add(if (isArchived) "取消归档" else "归档")
        if (policy.canDelete) add("删除会话")
    }
}

@Immutable
internal data class SidebarRowSwipePolicy(
    val canSwipe: Boolean,
    val showArchive: Boolean,
    val archiveLabel: String,
    val showDelete: Boolean,
    val canPin: Boolean,
    val deleteAssessment: SessionDeleteAssessment?,
    val shelfIssue: ControlIssue? = null,
) {
    val canArchive get() = showArchive && shelfIssue == null
}

internal enum class SidebarSwipeStage {
    CLOSED,
    ARCHIVE_ONLY,
    FULL_REVEAL,
}

internal fun isSidebarSwipeStartAllowed(
    touchStartWindowX: Float,
    edgeExclusionPx: Float,
): Boolean = touchStartWindowX >= edgeExclusionPx

internal fun resolveSidebarRowSwipePolicy(
    item: SessionSidebarItem?,
    hasOrganization: Boolean,
    mutations: SidebarMutationCallbacks,
    localShelf: SessionShelf?,
): SidebarRowSwipePolicy {
    if (item == null || item.isQuarantined || item.isExternalChannelItem() || item.hasUnknownSourceChannel()) {
        return SidebarRowSwipePolicy(
            canSwipe = false,
            showArchive = false,
            archiveLabel = "归档",
            showDelete = false,
            canPin = false,
            deleteAssessment = item?.let { assessSessionDelete(it, localShelf) },
        )
    }
    val isGroupRow = item.key.startsWith("group:")
    val isLocalUnsent = item.key.startsWith("local:")
    val hasTarget = item.directoryEntry != null || item.sessionIds.isNotEmpty() || isGroupRow
    if (!hasTarget || isLocalUnsent) {
        return SidebarRowSwipePolicy(
            canSwipe = false,
            showArchive = false,
            archiveLabel = "归档",
            showDelete = false,
            canPin = false,
            deleteAssessment = null,
        )
    }
    val isArchived = item.cloudArchived || localShelf == SessionShelf.Archived
    val showArchive = (!isGroupRow && mutations.onCloudArchive != null) || hasOrganization
    val archiveLabel = if (isArchived) "取消归档" else "归档"
    val policy = resolveSidebarRowActionPolicy(item, hasOrganization, mutations, localShelf)
    // Running, pending approval, external channel, unknown source, and hosted groups NEVER reveal Delete.
    val showDelete = !isGroupRow && mutations.onDelete != null && policy.canDelete
    return SidebarRowSwipePolicy(
        canSwipe = showArchive || showDelete,
        showArchive = showArchive,
        archiveLabel = archiveLabel,
        showDelete = showDelete,
        canPin = policy.canPin,
        deleteAssessment = policy.deleteAssessment,
        shelfIssue = policy.shelfIssue,
    )
}

internal fun computeSidebarSwipeRevealBounds(
    showArchive: Boolean,
    showDelete: Boolean,
    archiveWidthPx: Float,
    deleteWidthPx: Float,
): Pair<Float, Float> {
    val archiveRevealPx = if (showArchive) archiveWidthPx else 0f
    val fullRevealPx = archiveRevealPx + (if (showDelete) deleteWidthPx else 0f)
    return archiveRevealPx to fullRevealPx
}

internal fun resolveSidebarSwipeStage(
    offsetPx: Float,
    velocityPxPerSec: Float,
    archiveRevealPx: Float,
    fullRevealPx: Float,
    showDelete: Boolean,
): SidebarSwipeStage {
    if (offsetPx <= 0f || fullRevealPx <= 0f) return SidebarSwipeStage.CLOSED
    if (velocityPxPerSec <= -450f) return SidebarSwipeStage.CLOSED
    if (archiveRevealPx <= 0f) {
        return if (showDelete && (velocityPxPerSec >= 450f || offsetPx >= fullRevealPx * 0.45f)) {
            SidebarSwipeStage.FULL_REVEAL
        } else {
            SidebarSwipeStage.CLOSED
        }
    }
    if (!showDelete) {
        return if (velocityPxPerSec >= 450f || offsetPx >= archiveRevealPx * 0.45f) {
            SidebarSwipeStage.ARCHIVE_ONLY
        } else {
            SidebarSwipeStage.CLOSED
        }
    }
    if (velocityPxPerSec >= 450f) {
        return if (offsetPx >= archiveRevealPx * 0.6f) {
            SidebarSwipeStage.FULL_REVEAL
        } else {
            SidebarSwipeStage.ARCHIVE_ONLY
        }
    }
    return when {
        offsetPx < archiveRevealPx * 0.45f -> SidebarSwipeStage.CLOSED
        offsetPx < (archiveRevealPx + fullRevealPx) * 0.5f -> SidebarSwipeStage.ARCHIVE_ONLY
        else -> SidebarSwipeStage.FULL_REVEAL
    }
}

internal fun sidebarSwipeAccessibilityActionLabels(
    policy: SidebarRowSwipePolicy,
    isPinned: Boolean,
    isArchived: Boolean,
): List<String> =
    buildList {
        if (policy.canArchive) add(if (isArchived) "取消归档" else "归档会话")
        if (policy.showDelete) add("删除会话")
        if (policy.canPin) add(if (isPinned) "取消置顶" else "置顶")
    }

internal fun resolveSidebarRowDisplayStatus(
    row: SidebarRow,
    item: SessionSidebarItem?,
    pendingApprovalSessionKeys: Set<String> = emptySet(),
    forkChildKeys: Set<String> = emptySet(),
): String? {
    val label = SessionDisplayStatus.NeedsConfirmation.label
    if (item?.hasPendingApproval == true ||
        item?.matchesPendingApproval(pendingApprovalSessionKeys, forkChildKeys) == true ||
        row.status == "待批准" ||
        row.status == label
    ) {
        return label
    }
    return row.status
}

internal data class SidebarMutationCallbacks(
    val onRename: (suspend (SessionSidebarItem, String) -> Result<Unit>)? = null,
    val onDelete: (suspend (SessionSidebarItem) -> Result<Unit>)? = null,
    val onCloudPin: ((SessionSidebarItem, Boolean) -> Unit)? = null,
    val onCloudArchive: ((SessionSidebarItem, Boolean) -> Unit)? = null,
    val onGroupArchive: ((SessionSidebarItem, Boolean) -> Unit)? = null,
    val retainEdit: ((String, Set<String>) -> () -> Boolean)? = null,
    val shelfIssue: ((SessionSidebarItem) -> ControlIssue?)? = null,
    val currentRow: ((SessionSidebarItem) -> SessionSidebarItem?)? = null,
)

private val LocalSessionOrganization = staticCompositionLocalOf<SessionOrganization?> { null }
internal val LocalShelfForkKeys = staticCompositionLocalOf<Set<String>> { emptySet() }
private val LocalForkParentsByChild = staticCompositionLocalOf<Map<String, Set<String>>> { emptyMap() }

/** Only permission-filtered entries from the current account may contribute to acknowledgements. */
internal data class DrawerDestinations(
    val total: UnreadSnapshot,
    val rows: Map<String, UnreadSnapshot>,
    val prepareMark: (UnreadSnapshot) -> PendingRead?,
    val select: (HomeTab) -> Unit,
    val minimal: Boolean = false,
    val onOpenProjects: (() -> Unit)? = null,
    val onOpenSchedule: (() -> Unit)? = null,
    val onOpenKanban: (() -> Unit)? = null,
    val pendingActivityCount: Int = 0,
)

private val LocalDrawerDestinations = staticCompositionLocalOf<DrawerDestinations?> { null }

private val LocalSidebarMutations = staticCompositionLocalOf<SidebarMutationCallbacks> { SidebarMutationCallbacks() }

internal val LocalSidebarUpdateBannerVisible = compositionLocalOf { false }

internal fun sidebarSessionKey(
    sessionId: String,
    local: SessionState?,
): String = if (local?.key?.startsWith("editor-") == true) "local:${local.key}" else "session:$sessionId"

internal fun sessionSidebarItems(
    state: ChatState,
    onLocal: (String) -> Unit,
    onRemote: (DirectorySession) -> Unit,
    forkLinks: List<SessionForkLink> = emptyList(),
    extraItems: List<SessionSidebarItem> = emptyList(),
    externalSelection: Boolean = false,
    canDisplayProfile: (String?) -> Boolean = { true },
    includeCached: Boolean = false,
    archivedEntries: List<DirectorySession> = emptyList(),
    index: SessionIdentityIndex = SessionIdentityIndex.from(state.directory, archived = archivedEntries, forkLinks = forkLinks),
    denied: (String?, String?) -> Boolean = { _, _ -> false },
): List<SessionSidebarItem> {
    val forkChildKeys = index.forkChildKeys
    val busy =
        state.directory.activities
            .filterValues { it != NativeSessionActivity.Idle }
            .keys
    val matched = mutableSetOf<String>()
    val matchedCanonicals = mutableSetOf<String>()
    val remote =
        state.directory.sessions().mapNotNull { entry ->
            if (entry.title.isBlank() || !canDisplayProfile(entry.sessionId.sessionProfile())) return@mapNotNull null
            val routed = index.normalizedForRouting(entry)
            val local = index.findLocalSession(routed, state.sessions.values)
            val routingIds = routed.routingKeys(forkChildKeys, index.forkParentsByChild)
            val accessIds = entry.branchAccessKeys(routed, forkChildKeys, index.forkParentsByChild)
            if (local != null && !matched.add(local.key)) return@mapNotNull null
            if (local != null) matchedCanonicals.add(index.canonicalKey(routed))
            val inFlight = local?.takeIf { it.isSidebarNativeActivity(state.directory.checkedThrough) }
            val activity =
                routed.activityIn(state.directory.activities, forkChildKeys) ?: NativeSessionActivity.Working.takeIf { routed.running }
            val typedStatus = local?.displayStatus(activity) ?: activity.displayStatus()
            SessionSidebarItem(
                key = sidebarSessionKey(index.stableSidebarId(routed), local),
                title = routed.title,
                status = typedStatus.label,
                selected = !externalSelection && local?.key == state.currentKey,
                lastActiveAt = maxOf(routed.lastActiveAt, inFlight?.localMessageActivityAt ?: 0L),
                onSelect = { onRemote(routed) },
                directoryEntry = routed,
                sessionIds = routingIds,
                reviewAliases = accessIds - routingIds,
                deletionAliases = entry.allKnownKeys() - accessIds,
                localHistoryKey = local?.sidebarHistoryKey(),
                profileName = routed.sessionId.sessionProfile(),
                sourceChannel = routed.source,
                cloudPinned = routed.pinned,
                cloudArchived = routed.archived,
                hasLocalDraft = local?.hasComposerDraft == true,
                displayStatus = typedStatus,
                isFork = index.isFork(routed),
            ).withActivityGuards(emptySet(), busy)
        }
    val local =
        state.sessions.values.mapNotNull { session ->
            if (!canDisplayProfile(session.botProfile)) return@mapNotNull null
            if (session.placeholderSid) {
                val id = session.sessionId ?: return@mapNotNull null
                if (session.input.isBlank() &&
                    session.pendingText.isBlank() &&
                    session.draftAttachments.isEmpty() &&
                    session.queue.entries.isEmpty()
                ) {
                    return@mapNotNull null
                }
                return@mapNotNull SessionSidebarItem(
                    key = localSessionSlot(session.botProfile, id, true),
                    title = session.title?.takeIf(String::isNotBlank) ?: "旧会话草稿",
                    status = "本机草稿",
                    selected = !externalSelection && session.key == state.currentKey,
                    lastActiveAt = session.updatedAt,
                    onSelect = { onLocal(session.key) },
                    profileName = session.botProfile,
                    nonHistoryTarget = SidebarNonHistoryTarget.local(state, session, canDisplayProfile),
                    hasLocalDraft = session.hasComposerDraft,
                    displayStatus = SessionDisplayStatus.Idle,
                )
            }
            val crossesFork = index.crossesForkBoundary(session)
            if (crossesFork && session.knownSessionKeys().any { denied(session.botProfile, it.rawSessionId()) }) {
                return@mapNotNull null
            }
            val keepQuarantinedDraft =
                crossesFork &&
                    (
                        session.hasComposerDraft ||
                            session.desktopUnconfirmed ||
                            session.pendingText.isNotEmpty() ||
                            session.nativePending != null ||
                            session.observedNative != null ||
                            session.firstPhoneInput != null
                    ) &&
                    !session.stale
            val cached =
                includeCached &&
                    (!session.previewUnavailable || keepQuarantinedDraft) &&
                    !session.stale &&
                    (
                        !state.directory.hasResult ||
                            session.botProfile in state.directory.failedProfiles ||
                            session.hasComposerDraft ||
                            session.live != null
                    ) &&
                    (session.sessionId != null || session.hasComposerDraft)
            val sessionCanonical = index.canonicalKey(session)
            val hasIndependentLocalState =
                session.hasComposerDraft ||
                    session.live != null ||
                    session.nativePending != null ||
                    session.observedNative != null
            if (session.hostedRoomKey != null ||
                session.key in matched ||
                (sessionCanonical != null && sessionCanonical in matchedCanonicals && !hasIndependentLocalState) ||
                (!cached && !keepQuarantinedDraft && !session.isSidebarNativeActivity(state.directory.checkedThrough))
            ) {
                return@mapNotNull null
            }
            val typedStatus = session.displayStatus()
            val ambiguousLocalDraft =
                hasIndependentLocalState &&
                    sessionCanonical != null &&
                    state.sessions.values.count {
                        !it.placeholderSid && it.hostedRoomKey == null && index.canonicalKey(it) == sessionCanonical
                    } > 1
            val itemKey =
                when {
                    crossesFork || ambiguousLocalDraft -> "local:${session.key}"
                    session.sessionId != null -> sidebarSessionKey(profileSessionKey(session.botProfile, session.sessionId!!), session)
                    else -> "local:${session.key}"
                }
            val ids = if (crossesFork) emptySet() else session.sidebarIds(index)
            val rowIsFork =
                !crossesFork &&
                    session.sessionId?.let { profileSessionKey(session.botProfile, it) in index.forkChildKeys } == true
            val localTarget =
                if (!crossesFork && !rowIsFork && itemKey == "local:${session.key}" && ids.isEmpty()) {
                    SidebarNonHistoryTarget.local(state, session, canDisplayProfile)
                } else {
                    null
                }
            SessionSidebarItem(
                key = itemKey,
                title = session.activeSidebarTitle(),
                status = typedStatus.label,
                selected = !externalSelection && session.key == state.currentKey,
                lastActiveAt = session.localMessageActivityAt,
                onSelect = { onLocal(session.key) },
                nonHistoryTarget = localTarget,
                // A mixed cache retains its editor, never a shortcut to either history.
                sessionIds = ids,
                reviewAliases = if (crossesFork) session.knownSessionKeys() else emptySet(),
                localHistoryKey = session.takeUnless { crossesFork }?.sidebarHistoryKey(),
                profileName = session.botProfile,
                sourceChannel = session.sourceChannel,
                hasLocalDraft = session.hasComposerDraft,
                displayStatus = typedStatus,
                isFork = rowIsFork,
                isQuarantined = crossesFork,
            )
        }
    val remoteKeys = remote.mapTo(mutableSetOf()) { it.key }
    val rank = compareByDescending<SessionSidebarItem> { it.lastActiveAt }.thenBy { it.key }
    val recent = (local.filterNot { it.key in remoteKeys } + remote).distinctBy { it.key }.sortedWith(rank)
    val composer = state.composer
    val editorSelected = !externalSelection && composer.key == state.currentKey
    val combined = if (extraItems.isEmpty()) recent else (recent + extraItems).distinctBy { it.key }.sortedWith(rank)
    val visibleLinks =
        forkLinks.filter { link ->
            val profile = link.childSessionId.sessionProfile()
            link.parentSessionId.sessionProfile() == profile &&
                (link.parentAlias == null || link.parentAlias.sessionProfile() == profile) &&
                canDisplayProfile(profile)
        }
    val withForks =
        sidebarForkTree(combined, visibleLinks) { id, fallback ->
            val entry = DirectorySession(id, setOf(id), fallback, 0L, false)
            val localSession = index.findLocalSession(entry, state.sessions.values)
            val typedStatus = localSession?.displayStatus() ?: SessionDisplayStatus.Idle
            SessionSidebarItem(
                key = sidebarSessionKey(id, localSession),
                title = localSession?.title?.takeIf(String::isNotBlank) ?: fallback,
                status = typedStatus.label,
                selected = !externalSelection && localSession?.key == state.currentKey,
                lastActiveAt = localSession?.localMessageActivityAt ?: 0L,
                onSelect = { onRemote(entry) },
                sessionIds = localSession?.takeUnless { index.crossesForkBoundary(it) }?.sidebarIds(index).orEmpty() + id,
                profileName = id.sessionProfile(),
                displayStatus = typedStatus,
            )
        }
    if (composer.hostedRoomKey != null ||
        (composer.botProfile != null && !canDisplayProfile(composer.botProfile)) ||
        composer.key in state.sessions ||
        (!editorSelected && !composer.hasComposerDraft)
    ) {
        return withForks
    }
    return listOf(
        SessionSidebarItem(
            key = "local:${composer.key}",
            title = "新会话",
            status = null,
            selected = editorSelected,
            lastActiveAt = 0L,
            onSelect = { onLocal(composer.key) },
            profileName = composer.botProfile,
            nonHistoryTarget = SidebarNonHistoryTarget.local(state, composer, canDisplayProfile),
            hasLocalDraft = composer.hasComposerDraft,
        ),
    ) + withForks
}

private fun SessionState.isSidebarNativeActivity(checkedThrough: Long): Boolean {
    if (placeholderSid) return false
    if (nativePending != null || observedNative != null) return true
    val turn = live
    return (turn?.native != null && !turn.finished) || (!sessionId.isNullOrBlank() && localMessageActivityAt > checkedThrough)
}

internal fun SessionState.sidebarHistoryKey(): String? = historySessionId?.let { profileSessionKey(botProfile, it) }

internal fun SessionState.pendingApprovalKeys(index: SessionIdentityIndex): Set<String> {
    if (index.crossesForkBoundary(this)) return setOf(key)
    return buildSet {
        add(key)
        val sidKey = sessionId?.takeIf(String::isNotBlank)?.let { profileSessionKey(botProfile, it) }
        sidKey?.let(::add)
        storedSessionId
            ?.takeIf(String::isNotBlank)
            ?.let { profileSessionKey(botProfile, it) }
            ?.takeUnless { sidKey !in index.forkChildKeys && it in index.forkChildKeys }
            ?.let(::add)
    }
}

private fun SessionState.sidebarIds(index: SessionIdentityIndex): Set<String> =
    buildSet {
        val sidKey = sessionId?.takeIf(String::isNotBlank)?.let { profileSessionKey(botProfile, it) }
        sidKey?.let(::add)
        if (!index.crossesForkBoundary(this@sidebarIds)) {
            storedSessionId
                ?.takeIf(String::isNotBlank)
                ?.let { profileSessionKey(botProfile, it) }
                ?.takeUnless { sidKey !in index.forkChildKeys && it in index.forkChildKeys }
                ?.let(::add)
        }
    }

private fun SessionState.activeSidebarTitle(): String {
    val submitted = live?.native?.userMessage?.plainText ?: pendingText.takeIf { nativePending != null }
    val fallback = submitted?.let(::nativeOpeningTitle) ?: if (localMessageActivityAt > 0L) localTitle else ""
    return title?.takeIf { it.isNotBlank() } ?: fallback.ifBlank { "未命名会话" }
}

internal fun DrawerState.leavesChatVisible(sheetWidth: Int): Boolean =
    currentValue == DrawerValue.Closed &&
        targetValue == DrawerValue.Closed &&
        !(sheetWidth > 0 && currentOffset > -sheetWidth)

@Composable
internal fun SessionDrawer(
    palette: Palette,
    state: ChatState,
    onLocal: (String) -> Unit,
    onRemote: (DirectorySession) -> Unit,
    onNewChat: () -> Unit,
    onRefresh: () -> Unit,
    onOpenChanged: (Boolean) -> Unit = {},
    onVisibleSessionsChanged: (List<DirectorySession>) -> Unit = {},
    coveredByWorkspace: Boolean = false,
    drawer: DrawerState = rememberDrawerState(DrawerValue.Closed),
    localSearch: LocalSessionSearchSource? = null,
    onSearchHit: ((LocalSessionSearchHit) -> Unit)? = null,
    forkLinks: List<SessionForkLink> = emptyList(),
    extraItems: List<SessionSidebarItem> = emptyList(),
    externalSelection: Boolean = false,
    footer: (@Composable (open: Boolean, close: () -> Unit) -> Unit)? = null,
    organization: SessionOrganization? = null,
    canDisplayProfile: (String?) -> Boolean = { true },
    shelfVisible: (ShelvedSession) -> Boolean = { true },
    drawerCounts: DrawerCounts = DrawerCounts(),
    onOpenResults: (() -> Unit)? = null,
    onOpenBranchesLibrary: (() -> Unit)? = null,
    botFilterOptions: List<SidebarBotFilterOption> = emptyList(),
    selectedBotFilter: String? = null,
    onSelectBotFilter: ((String?) -> Unit)? = null,
    supportsExternalChannelsToggle: Boolean = false,
    includeExternalChannels: Boolean = false,
    onToggleExternalChannels: ((Boolean) -> Unit)? = null,
    remoteSearch: SessionQueryScope? = null,
    onRemoteSearchHit: ((RemoteSessionSearchHit) -> Unit)? = null,
    earlierMessageSearch: EarlierMessageSearchHost? = null,
    isOffline: Boolean = false,
    supportsCloudArchive: Boolean = false,
    cloudArchivedItems: List<SessionSidebarItem> = emptyList(),
    identityIndex: SessionIdentityIndex =
        SessionIdentityIndex.from(state.directory, cloudArchivedItems.mapNotNull { it.directoryEntry }, forkLinks),
    denied: (String?, String?) -> Boolean = { _, _ -> false },
    cloudArchivedLoading: Boolean = false,
    onLoadArchivedSessions: (() -> Unit)? = null,
    mutations: SidebarMutationCallbacks = SidebarMutationCallbacks(),
    serverName: String? = null,
    serverHealth: ServerHealthSnapshot? = null,
    currentServerOriginKey: String? = null,
    serverHealthCheck: ServerCheck = ServerCheck(),
    savedServers: List<SidebarServerQuickOption> = emptyList(),
    onQuickSwitchServer: ((String) -> Unit)? = null,
    onOpenServerSettings: (() -> Unit)? = null,
    multiSelectDeleteMode: Boolean = false,
    onExitMultiSelectDelete: (() -> Unit)? = null,
    onBulkDeleteSessions: (@Composable (List<SessionSidebarItem>, (Set<String>) -> Unit) -> Unit)? = null,
    pendingApprovalSessionKeys: Set<String> = emptySet(),
    minimalHistory: (() -> Unit)? = null,
    destinations: DrawerDestinations? = null,
    recentList: (@Composable () -> Unit)? = null,
    scheduleNavigation: ScheduleNavigation = remember { ScheduleNavigation() },
    projectItems: List<SidebarProjectItem> = emptyList(),
    projectsLoading: Boolean = false,
    projectsError: String? = null,
    onRefreshProjects: (() -> Unit)? = null,
    onCreateProject: (() -> Unit)? = null,
    onManageProjects: (() -> Unit)? = null,
    initialScopeTab: Int = 0,
    previewUnreadDragOffset: Offset? = null,
    content: @Composable (() -> Unit) -> Unit,
) {
    if (minimalHistory != null) {
        CompositionLocalProvider(
            LocalAvatarPageVisible provides !coveredByWorkspace,
            LocalPaneBackEnabled provides (LocalPaneBackEnabled.current && !coveredByWorkspace),
        ) { content(minimalHistory) }
        return
    }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var query by remember(state, localSearch) { mutableStateOf("") }
    var editingSearch by remember(state, localSearch) { mutableStateOf(false) }
    var sheetWidth by remember { mutableIntStateOf(0) }
    var preparedForOpen by remember { mutableStateOf(false) }
    var localBotFilter by remember(state) { mutableStateOf<String?>(null) }
    var localIncludeExternal by remember(state) { mutableStateOf(false) }
    val activeBotFilter = if (onSelectBotFilter != null) selectedBotFilter else localBotFilter
    val activeIncludeExternal = if (onToggleExternalChannels != null) includeExternalChannels else localIncludeExternal

    fun leaveTextInput() {
        keyboard?.hide()
        focus.clearFocus(force = true)
    }

    fun prepareToOpen() {
        if (!preparedForOpen) {
            preparedForOpen = true
            leaveTextInput()
        }
    }

    fun finishEditing() {
        if (editingSearch) {
            editingSearch = false
            leaveTextInput()
        }
    }

    LaunchedEffect(coveredByWorkspace) {
        if (coveredByWorkspace) {
            editingSearch = false
            leaveTextInput()
        }
    }

    LaunchedEffect(drawer, keyboard, focus) {
        snapshotFlow { sheetWidth > 0 && drawer.currentOffset > -sheetWidth }
            .collect { revealed ->
                if (revealed) prepareToOpen() else preparedForOpen = false
            }
    }
    val reportOpen by rememberUpdatedState(onOpenChanged)
    val drawerVisible = drawer.isOpen && !coveredByWorkspace
    // Selection is a destination as soon as it is requested. The sheet's own Back
    // handler is not enabled until its opening animation has actually settled.
    BackHandler(
        enabled = !coveredByWorkspace && !drawerVisible && multiSelectDeleteMode && onExitMultiSelectDelete != null,
    ) { onExitMultiSelectDelete?.invoke() }
    // A newly mounted closed drawer is not a dismissal of a pending multi-select request.
    if (drawerVisible) {
        DisposableEffect(drawer) {
            reportOpen(true)
            onDispose { reportOpen(false) }
        }
    }

    fun close() {
        finishEditing()
        scope.launch { drawer.close() }
    }
    LaunchedEffect(drawer.currentValue, drawer.targetValue) {
        if (drawer.targetValue == DrawerValue.Closed) {
            finishEditing()
            if (drawer.isClosed) query = ""
        }
    }
    val drawerAccess =
        if (coveredByWorkspace) {
            Modifier
                .clearAndSetSemantics {}
                .focusProperties { onEnter = { cancelFocusChange() } }
                .focusGroup()
        } else {
            Modifier
        }
    ModalNavigationDrawer(
        modifier = drawerAccess,
        drawerState = drawer,
        gesturesEnabled = !coveredByWorkspace && (drawer.isOpen || scheduleNavigation.canOpenDrawer()),
        drawerContent = {
            val recent =
                sessionSidebarItems(
                    state,
                    onLocal = {
                        close()
                        onLocal(it)
                    },
                    onRemote = {
                        close()
                        onRemote(it)
                    },
                    forkLinks = forkLinks,
                    extraItems =
                        extraItems.map { row ->
                            row.copy(onSelect = {
                                close()
                                row.onSelect()
                            })
                        },
                    externalSelection = externalSelection,
                    canDisplayProfile = canDisplayProfile,
                    includeCached = true,
                    index = identityIndex,
                    denied = denied,
                )
            val confirmed = organization?.entries.orEmpty().filter(shelfVisible)
            val shelfForkKeys = identityIndex.forkChildKeys
            val missing =
                confirmed.missingRows(recent, canDisplayProfile, shelfForkKeys, identityIndex.forkParentsByChild) {
                    close()
                    onRemote(it)
                }
            val archivedWithClose =
                cloudArchivedItems.map { row ->
                    row.copy(
                        cloudArchived = true,
                        onSelect = {
                            close()
                            row.onSelect()
                        },
                    )
                }
            val drawerForkKeys = effectiveSidebarForkKeys(shelfForkKeys, confirmed, recent + missing + archivedWithClose)
            val mergedItems =
                mergeSidebarAllItems(recent, missing, archivedWithClose, drawerForkKeys).mapNotNull { row ->
                    row.guardedForDrawer(state, denied)
                }
            val allItems =
                applyPendingApprovalFlags(mergedItems, pendingApprovalSessionKeys, drawerForkKeys)
            val projectsWithClose =
                projectItems.map { project ->
                    project.copy(
                        sessions =
                            project.sessions.map { row ->
                                row.copy(
                                    onSelect = {
                                        close()
                                        row.onSelect()
                                    },
                                )
                            },
                        onOpenProject =
                            project.onOpenProject?.let { open ->
                                {
                                    close()
                                    open()
                                }
                            },
                    )
                }
            CompositionLocalProvider(
                LocalAvatarPageVisible provides drawerVisible,
                LocalSessionOrganization provides organization,
                LocalShelfForkKeys provides drawerForkKeys,
                LocalForkParentsByChild provides identityIndex.forkParentsByChild,
                LocalSidebarMutations provides mutations,
                LocalDrawerDestinations provides destinations,
            ) {
                SessionSidebar(
                    palette = palette,
                    drawer = drawer,
                    drawerVisible = drawerVisible,
                    onSheetWidth = { sheetWidth = it },
                    items = allItems,
                    forkChildKeys = drawerForkKeys,
                    forkIndex = identityIndex,
                    directory = state.directory,
                    onClose = ::close,
                    onNewChat = {
                        close()
                        onNewChat()
                    },
                    onRefresh = onRefresh,
                    onOpenResults =
                        onOpenResults?.let { open ->
                            {
                                close()
                                open()
                            }
                        },
                    onOpenBranchesLibrary =
                        onOpenBranchesLibrary?.let { open ->
                            {
                                close()
                                open()
                            }
                        },
                    drawerCounts = drawerCounts,
                    localSearch = localSearch,
                    remoteSearch = remoteSearch,
                    earlierMessageSearch = earlierMessageSearch,
                    onRemoteSearchHit =
                        onRemoteSearchHit?.let { open ->
                            { hit ->
                                close()
                                open(hit)
                            }
                        },
                    isOffline = isOffline,
                    query = query,
                    onQuery = { query = it },
                    editingSearch = editingSearch,
                    onStartSearch = { if (drawer.targetValue == DrawerValue.Open) editingSearch = true },
                    onFinishEditing = ::finishEditing,
                    onSearchHit = { hit ->
                        close()
                        if (onSearchHit != null) onSearchHit(hit) else onRemote(hit.entry)
                    },
                    onVisibleSessionsChanged = onVisibleSessionsChanged,
                    botFilterOptions = botFilterOptions,
                    selectedBotFilter = activeBotFilter,
                    onSelectBotFilter = { next ->
                        if (onSelectBotFilter != null) onSelectBotFilter(next) else localBotFilter = next
                    },
                    supportsExternalChannelsToggle = supportsExternalChannelsToggle,
                    includeExternalChannels = activeIncludeExternal,
                    onToggleExternalChannels = { next ->
                        if (onToggleExternalChannels != null) onToggleExternalChannels(next) else localIncludeExternal = next
                    },
                    supportsCloudArchive = supportsCloudArchive,
                    cloudArchivedLoading = cloudArchivedLoading,
                    onLoadArchivedSessions = onLoadArchivedSessions,
                    serverName = serverName,
                    serverHealth = serverHealth,
                    currentServerOriginKey = currentServerOriginKey,
                    serverHealthCheck = serverHealthCheck,
                    savedServers = savedServers,
                    onQuickSwitchServer = onQuickSwitchServer,
                    onOpenServerSettings =
                        onOpenServerSettings?.let { open ->
                            {
                                close()
                                open()
                            }
                        },
                    multiSelectDeleteMode = multiSelectDeleteMode,
                    onExitMultiSelectDelete = onExitMultiSelectDelete,
                    onBulkDeleteSessions = onBulkDeleteSessions,
                    pendingApprovalSessionKeys = pendingApprovalSessionKeys,
                    projectItems = projectsWithClose,
                    projectsLoading = projectsLoading,
                    projectsError = projectsError,
                    onRefreshProjects = onRefreshProjects,
                    onCreateProject =
                        if (onCreateProject != null && onCreateProject !== onManageProjects) {
                            {
                                close()
                                onCreateProject()
                            }
                        } else {
                            null
                        },
                    onManageProjects =
                        onManageProjects?.let { manage ->
                            {
                                close()
                                manage()
                            }
                        },
                    initialScopeTab = initialScopeTab,
                    previewUnreadDragOffset = previewUnreadDragOffset,
                    footer = footer,
                )
            }
        },
    ) {
        val contentSemantics = if (drawer.isOpen) Modifier.clearAndSetSemantics {} else Modifier
        val backdrop = if (coveredByWorkspace) Modifier.drawWithContent { drawRect(palette.bg) } else Modifier
        Box(Modifier.fillMaxSize().then(contentSemantics).then(backdrop)) {
            CompositionLocalProvider(
                LocalAvatarPageVisible provides (!coveredByWorkspace && !drawer.isOpen),
                LocalDrawerLeavesChatVisible provides {
                    !coveredByWorkspace && !multiSelectDeleteMode && drawer.leavesChatVisible(sheetWidth)
                },
                LocalPaneBackEnabled provides (
                    LocalPaneBackEnabled.current &&
                        !coveredByWorkspace &&
                        !multiSelectDeleteMode &&
                        drawer.isClosed &&
                        drawer.targetValue == DrawerValue.Closed
                ),
            ) {
                ConversationPanes(recentList) {
                    content {
                        if (!coveredByWorkspace && scheduleNavigation.canOpenDrawer()) {
                            prepareToOpen()
                            scope.launch { drawer.open() }
                        }
                    }
                }
            }
        }
    }
}

internal fun resolveEffectiveSidebarServers(
    savedServers: List<SidebarServerQuickOption>,
    serverName: String?,
    serverHealth: ServerHealthSnapshot?,
    currentServerOriginKey: String? = null,
    serverHealthCheck: ServerCheck = ServerCheck(),
): List<SidebarServerQuickOption> =
    if (savedServers.isNotEmpty()) {
        savedServers
    } else if (!serverName.isNullOrBlank()) {
        val verifiedOrigin = currentServerOriginKey?.takeIf(String::isNotBlank)
        val fallbackOrigin = verifiedOrigin ?: serverName
        listOf(
            SidebarServerQuickOption(
                originKey = fallbackOrigin,
                name = serverName,
                health = if (verifiedOrigin != null) serverHealth?.takeIf { it.originKey == verifiedOrigin } else null,
                healthCheck = if (verifiedOrigin != null) serverHealthCheck else ServerCheck(),
                isCurrent = true,
                isLocal = verifiedOrigin == phoneOrigin.toString(),
            ),
        )
    } else {
        emptyList()
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SessionSidebar(
    palette: Palette,
    drawer: DrawerState,
    drawerVisible: Boolean,
    onSheetWidth: (Int) -> Unit,
    items: List<SessionSidebarItem>,
    directory: SessionDirectory,
    onClose: () -> Unit,
    onNewChat: () -> Unit,
    onRefresh: () -> Unit,
    onOpenResults: (() -> Unit)?,
    onOpenBranchesLibrary: (() -> Unit)?,
    drawerCounts: DrawerCounts,
    localSearch: LocalSessionSearchSource?,
    remoteSearch: SessionQueryScope?,
    earlierMessageSearch: EarlierMessageSearchHost?,
    onRemoteSearchHit: ((RemoteSessionSearchHit) -> Unit)?,
    isOffline: Boolean,
    query: String,
    onQuery: (String) -> Unit,
    editingSearch: Boolean,
    onStartSearch: () -> Unit,
    onFinishEditing: () -> Unit,
    onSearchHit: (LocalSessionSearchHit) -> Unit,
    onVisibleSessionsChanged: (List<DirectorySession>) -> Unit,
    botFilterOptions: List<SidebarBotFilterOption>,
    selectedBotFilter: String?,
    onSelectBotFilter: (String?) -> Unit,
    supportsExternalChannelsToggle: Boolean,
    includeExternalChannels: Boolean,
    onToggleExternalChannels: (Boolean) -> Unit,
    supportsCloudArchive: Boolean,
    cloudArchivedLoading: Boolean,
    onLoadArchivedSessions: (() -> Unit)?,
    serverName: String?,
    serverHealth: ServerHealthSnapshot?,
    currentServerOriginKey: String? = null,
    serverHealthCheck: ServerCheck = ServerCheck(),
    savedServers: List<SidebarServerQuickOption>,
    onQuickSwitchServer: ((String) -> Unit)?,
    onOpenServerSettings: (() -> Unit)?,
    multiSelectDeleteMode: Boolean,
    onExitMultiSelectDelete: (() -> Unit)?,
    onBulkDeleteSessions: (@Composable (List<SessionSidebarItem>, (Set<String>) -> Unit) -> Unit)?,
    pendingApprovalSessionKeys: Set<String>,
    projectItems: List<SidebarProjectItem>,
    projectsLoading: Boolean,
    projectsError: String?,
    onRefreshProjects: (() -> Unit)?,
    onCreateProject: (() -> Unit)?,
    onManageProjects: (() -> Unit)?,
    initialScopeTab: Int,
    previewUnreadDragOffset: Offset?,
    forkChildKeys: Set<String> = emptySet(),
    forkIndex: SessionIdentityIndex? = null,
    footer: (@Composable (Boolean, () -> Unit) -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val historyList = rememberLazyListState()
    val shelves = LocalSessionOrganization.current?.entries.orEmpty()
    val localForkKeys = LocalShelfForkKeys.current
    val effectiveForkKeys =
        remember(forkChildKeys, localForkKeys, shelves, items) {
            effectiveSidebarForkKeys(forkChildKeys + localForkKeys, shelves, items)
        }
    var showArchived by remember { mutableStateOf(false) }
    var sidebarScopeTab by remember(initialScopeTab) { mutableIntStateOf(initialScopeTab.coerceIn(0, 2)) }
    var serverSwitcherOpen by remember { mutableStateOf(false) }
    var allBurstActive by remember { mutableStateOf(false) }
    var revealedRowKey by remember { mutableStateOf<String?>(null) }
    var selectedDeleteKeys by remember(multiSelectDeleteMode) { mutableStateOf(emptySet<String>()) }
    var bulkReview by remember(multiSelectDeleteMode) { mutableStateOf<List<SessionSidebarItem>?>(null) }
    var blockedHintText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(drawerVisible) {
        if (!drawerVisible) {
            serverSwitcherOpen = false
            revealedRowKey = null
        }
    }
    LaunchedEffect(blockedHintText) {
        if (blockedHintText != null) {
            delay(2_200L)
            blockedHintText = null
        }
    }

    val activeItems =
        remember(items, selectedBotFilter, includeExternalChannels, shelves, effectiveForkKeys) {
            filterSidebarItems(
                items,
                selectedBotFilter,
                includeExternalChannels,
                archivedView = false,
                localShelves = shelves,
                forkChildKeys = effectiveForkKeys,
            )
        }
    val archivedItems =
        remember(items, selectedBotFilter, includeExternalChannels, shelves, effectiveForkKeys) {
            filterSidebarItems(
                items,
                selectedBotFilter,
                includeExternalChannels,
                archivedView = true,
                localShelves = shelves,
                forkChildKeys = effectiveForkKeys,
            )
        }
    LaunchedEffect(archivedItems.isEmpty(), supportsCloudArchive) {
        if (!supportsCloudArchive && archivedItems.isEmpty()) showArchived = false
    }
    LaunchedEffect(showArchived) {
        if (showArchived && supportsCloudArchive) onLoadArchivedSessions?.invoke()
    }

    val labels = rememberSidebarLabels()
    val destinations = LocalDrawerDestinations.current
    val showScopeTabs = destinations != null && !destinations.minimal
    LaunchedEffect(drawerVisible, showScopeTabs, sidebarScopeTab) {
        if (drawerVisible && showScopeTabs && sidebarScopeTab == 2) {
            onRefreshProjects?.invoke()
        }
    }
    val scopedActiveItems =
        remember(activeItems, showScopeTabs, sidebarScopeTab) {
            when {
                !showScopeTabs -> activeItems
                sidebarScopeTab == 1 -> activeItems.filter { it.key.startsWith("group:") }
                else -> activeItems.filterNot { it.key.startsWith("group:") }
            }
        }
    val displayedItems = if (showArchived) archivedItems else scopedActiveItems
    val selectedDeleteItems =
        remember(displayedItems, selectedDeleteKeys, shelves, effectiveForkKeys) {
            displayedItems.filter { item ->
                item.key in selectedDeleteKeys &&
                    assessBulkDeleteEligibility(item, shelves.firstOrNull { it.matches(item, effectiveForkKeys) }?.shelf).selectable
            }
        }
    val botLabels = remember(botFilterOptions) { botFilterOptions.associate { it.profile to it.label } }
    val showInlineBotBadge = selectedBotFilter == null && botFilterOptions.size >= 2
    val closed = drawer.currentValue == DrawerValue.Closed && drawer.targetValue == DrawerValue.Closed
    val effectiveServers =
        remember(savedServers, serverName, serverHealth, currentServerOriginKey, serverHealthCheck) {
            resolveEffectiveSidebarServers(
                savedServers = savedServers,
                serverName = serverName,
                serverHealth = serverHealth,
                currentServerOriginKey = currentServerOriginKey,
                serverHealthCheck = serverHealthCheck,
            )
        }
    val currentServer = effectiveServers.singleOrNull { it.isCurrent }
    val headerServerName =
        currentServer?.name?.trim()?.ifBlank { null }
            ?: currentServer?.address?.trim()?.ifBlank { null }
            ?: serverName?.trim()?.ifBlank { null }
            ?: "Hermes"
    val headerStatus = currentServer?.connectionStatus(LocalResources.current)
    val canExpandServers = effectiveServers.isNotEmpty() || onOpenServerSettings != null

    // The stateful sheet installs its own predictive Back callback. When covered, keep
    // its real position intact, but do not let that callback consume the workspace's Back.
    val inactiveDrawer = remember { DrawerState(DrawerValue.Closed) }
    ModalDrawerSheet(
        drawerState = if (drawer.isOpen && !drawerVisible) inactiveDrawer else drawer,
        modifier =
            Modifier
                .widthIn(max = HermesDesign.windowProfile.metrics.drawerWidth)
                .fillMaxWidth()
                .fillMaxHeight()
                .onSizeChanged { onSheetWidth(it.width) }
                .then(if (closed) Modifier.clearAndSetSemantics {} else Modifier),
        drawerShape = RoundedCornerShape(topEnd = 28.dp, bottomEnd = 28.dp),
        drawerContainerColor = scheme.surfaceContainerLow,
        drawerContentColor = scheme.onSurface,
    ) {
        if (multiSelectDeleteMode) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "取消",
                    onClick = {
                        selectedDeleteKeys = emptySet()
                        onExitMultiSelectDelete?.invoke()
                    },
                    style = HermesButtonStyle.Text,
                    enabled = bulkReview == null,
                )
                Text(
                    text = "已选 ${selectedDeleteItems.size} 项",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleSmallEmphasized.tabular(),
                    color = scheme.onSurface,
                    maxLines = 1,
                )
                HermesButton(
                    text = "全选可删",
                    onClick = {
                        selectedDeleteKeys = selectAllBulkDeleteKeys(displayedItems, shelves, forkChildKeys = effectiveForkKeys)
                    },
                    style = HermesButtonStyle.Text,
                    enabled = bulkReview == null,
                )
            }
            if (!blockedHintText.isNullOrBlank()) {
                Text(
                    text = blockedHintText.orEmpty(),
                    fontSize = 11.sp,
                    color = scheme.error,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                )
            }
        } else {
            SidebarServerHeader(
                serverName = headerServerName,
                status = headerStatus,
                expanded = serverSwitcherOpen,
                canExpand = canExpandServers,
                onToggleExpand = {
                    if (canExpandServers) {
                        revealedRowKey = null
                        serverSwitcherOpen = !serverSwitcherOpen
                    }
                },
                onNewChat = onNewChat,
                onClose = onClose,
            )
            AnimatedVisibility(
                visible = serverSwitcherOpen && canExpandServers,
                enter = if (reducedMotion) EnterTransition.None else fadeIn(tween(160)) + expandVertically(tween(160)),
                exit = if (reducedMotion) ExitTransition.None else fadeOut(tween(140)) + shrinkVertically(tween(140)),
            ) {
                DrawerServerSwitcher(
                    servers = effectiveServers,
                    onSelectServer = { originKey ->
                        serverSwitcherOpen = false
                        onQuickSwitchServer?.invoke(originKey)
                    },
                    onOpenServerSettings =
                        onOpenServerSettings?.let { open ->
                            {
                                serverSwitcherOpen = false
                                open()
                            }
                        },
                    onDismiss = { serverSwitcherOpen = false },
                )
            }
        }

        if (!multiSelectDeleteMode) {
            SidebarSearchField(
                palette = palette,
                query = query,
                onQuery = onQuery,
                editing = editingSearch,
                onActivate = onStartSearch,
                onFinishEditing = onFinishEditing,
                cloudSearchEnabled = remoteSearch?.remoteAvailable == true && !isOffline,
            )
            if (showScopeTabs && !editingSearch && !serverSwitcherOpen && !showArchived) {
                HermesSegmentedControl(
                    options = labels.tabs,
                    selectedIndex = sidebarScopeTab.coerceIn(0, 2),
                    onSelect = { idx ->
                        revealedRowKey = null
                        sidebarScopeTab = idx
                    },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp)
                            .testTag("sidebar-scope-tabs"),
                )
            }
        }

        val hasTotalUnread = destinations != null && destinations.total.count > 0
        if (!multiSelectDeleteMode && (botFilterOptions.size >= 2 || supportsExternalChannelsToggle || hasTotalUnread || allBurstActive)) {
            SidebarFilterBar(
                bots = botFilterOptions,
                selectedProfile = selectedBotFilter,
                onSelectProfile = onSelectBotFilter,
                showExternalToggle = supportsExternalChannelsToggle,
                includeExternal = includeExternalChannels,
                onToggleExternal = onToggleExternalChannels,
                totalUnread = destinations?.total,
                prepareMark = destinations?.prepareMark,
                previewUnreadDragOffset = previewUnreadDragOffset,
                allBurstActive = allBurstActive,
                onAllBurstActiveChanged = { allBurstActive = it },
            )
        }

        val layer =
            sidebarBackLayer(
                serverSwitcherOpen,
                revealedRowKey != null,
                editingSearch || query.isNotEmpty(),
                multiSelectDeleteMode,
                showArchived,
            )
        BackHandler(enabled = drawerVisible && layer != null) {
            when (layer) {
                SidebarBackLayer.Server -> serverSwitcherOpen = false
                SidebarBackLayer.Row -> revealedRowKey = null
                SidebarBackLayer.Search -> {
                    onFinishEditing()
                    onQuery("")
                }
                SidebarBackLayer.Selection ->
                    if (bulkReview == null) {
                        selectedDeleteKeys = emptySet()
                        onExitMultiSelectDelete?.invoke()
                    }
                SidebarBackLayer.Archive -> showArchived = false
                null -> Unit
            }
        }

        val listArea =
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .then(
                    if (footer == null && !multiSelectDeleteMode) {
                        Modifier.imePadding()
                    } else {
                        Modifier
                    },
                )
        if (!multiSelectDeleteMode && query.isNotBlank()) {
            SidebarSearchResults(
                palette = palette,
                query = query.trim(),
                visible = items,
                forkChildKeys = effectiveForkKeys,
                forkIndex = forkIndex,
                source = localSearch,
                onHit = onSearchHit,
                modifier = listArea,
                remoteSearch = remoteSearch,
                onRemoteHit = onRemoteSearchHit,
                selectedBotProfile = selectedBotFilter,
                onClearBotFilter = if (selectedBotFilter != null) ({ onSelectBotFilter(null) }) else null,
                includeExternalChannels = includeExternalChannels,
                isOffline = isOffline,
                botLabels = botLabels,
                showInlineBotBadge = showInlineBotBadge,
                earlierMessageSearch = earlierMessageSearch,
            )
        } else if (!multiSelectDeleteMode && !showArchived && showScopeTabs && sidebarScopeTab == 2) {
            val inlineManageProjects: (() -> Unit)? =
                onManageProjects
                    ?: destinations?.onOpenProjects?.let { open ->
                        {
                            onClose()
                            open()
                        }
                    }
            SidebarProjectList(
                palette = palette,
                projects = projectItems,
                activeSessions = activeItems,
                selectedBotProfile = selectedBotFilter,
                botLabels = botLabels,
                loading = projectsLoading,
                projectsError = projectsError,
                drawerVisible = drawerVisible,
                pendingApprovalSessionKeys = pendingApprovalSessionKeys,
                onRefresh = onRefreshProjects ?: onRefresh,
                onCreateProject = onCreateProject,
                onManageProjects = inlineManageProjects,
                modifier = listArea,
            )
        } else {
            if (showArchived) {
                ArchivedViewHeader(
                    loading = cloudArchivedLoading,
                    onBack = { showArchived = false },
                )
            }
            val shortcuts =
                if (showArchived || multiSelectDeleteMode) {
                    emptyList()
                } else {
                    buildList {
                        if (onOpenResults != null && drawerCounts.unreadResultCount > 0) {
                            add(
                                SidebarWorkspaceNavItem(
                                    key = "sidebar:nav:results",
                                    icon = AppIconName.Sparkle,
                                    labelRes = R.string.parity_sidebar_results,
                                    count = drawerCounts.unreadResultCount,
                                    showDot = false,
                                    onClick = onOpenResults,
                                ),
                            )
                        }
                        if (onOpenBranchesLibrary != null && drawerCounts.branchCount > 0) {
                            add(
                                SidebarWorkspaceNavItem(
                                    key = "sidebar:nav:branches",
                                    icon = AppIconName.Doc,
                                    labelRes = R.string.parity_sidebar_branches,
                                    count = drawerCounts.branchCount,
                                    showDot = false,
                                    onClick = onOpenBranchesLibrary,
                                ),
                            )
                        }
                    }
                }
            val archiveFooter: (@Composable () -> Unit)? =
                if (!multiSelectDeleteMode && !showArchived && (archivedItems.isNotEmpty() || supportsCloudArchive)) {
                    {
                        SidebarArchiveToggle(
                            archivedCount = archivedItems.size,
                            supportsCloudArchive = supportsCloudArchive,
                            expanded = false,
                            onToggle = { showArchived = true },
                        )
                    }
                } else {
                    null
                }
            SessionHistoryList(
                palette = palette,
                shortcuts = shortcuts,
                items = displayedItems,
                directory = directory,
                drawerOpen = drawerVisible,
                reportViewport = drawerVisible && !editingSearch,
                onRefresh = onRefresh,
                onVisibleSessionsChanged = onVisibleSessionsChanged,
                list = historyList,
                showInlineBotBadge = showInlineBotBadge,
                botLabels = botLabels,
                emptyMessage =
                    when {
                        showArchived -> labels.emptyArchive
                        showScopeTabs && sidebarScopeTab == 1 -> labels.emptyGroups
                        else -> null
                    },
                revealedRowKey = revealedRowKey,
                onRevealedRowKeyChange = { revealedRowKey = it },
                pendingApprovalSessionKeys = pendingApprovalSessionKeys,
                multiSelectMode = multiSelectDeleteMode,
                selectedKeysForDelete = selectedDeleteKeys,
                onToggleSelectForDelete = { item ->
                    val shelf = shelves.firstOrNull { it.matches(item, effectiveForkKeys) }?.shelf
                    val eligibility = assessBulkDeleteEligibility(item, shelf)
                    if (!eligibility.selectable) {
                        blockedHintText = eligibility.shortBlockedHint ?: "不可删除"
                    } else if (item.key in selectedDeleteKeys) {
                        selectedDeleteKeys = selectedDeleteKeys - item.key
                    } else if (selectedDeleteKeys.size < MAX_BULK_DELETE_BATCH) {
                        selectedDeleteKeys = selectedDeleteKeys + item.key
                    } else {
                        blockedHintText = "单次最多选 $MAX_BULK_DELETE_BATCH 条"
                    }
                },
                footerItem = archiveFooter,
                modifier = listArea,
            )
        }
        val bottomDestinations =
            destinations?.takeIf {
                !multiSelectDeleteMode &&
                    !editingSearch &&
                    !serverSwitcherOpen &&
                    !it.minimal
            }
        if (bottomDestinations != null) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 14.dp),
                color = scheme.outlineVariant.copy(alpha = 0.45f),
            )
            SidebarWorkbenchStrip(
                destinations = bottomDestinations,
                onClose = onClose,
            )
        }
        val appUpdates = rememberAppUpdates()
        val appUpdateState = appUpdates?.state?.collectAsState()?.value
        val showUpdateBanner =
            !multiSelectDeleteMode &&
                appUpdateState?.release != null &&
                appUpdateState.stage != UpdateStage.Blocked
        if (!multiSelectDeleteMode && appUpdates != null) {
            var showUpdateSheet by remember { mutableStateOf(false) }
            SidebarUpdateBanner(updates = appUpdates, onOpen = { showUpdateSheet = true })
            if (showUpdateSheet) {
                AppUpdateSheet(appUpdates) { showUpdateSheet = false }
            }
        }
        if (multiSelectDeleteMode) {
            Row(
                modifier = Modifier.fillMaxWidth().imePadding().padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesButton(
                    text = if (selectedDeleteItems.isEmpty()) "选择会话删除" else "删除已选 (${selectedDeleteItems.size})",
                    onClick = { bulkReview = selectedDeleteItems },
                    style = HermesButtonStyle.Danger,
                    enabled = selectedDeleteItems.isNotEmpty() && onBulkDeleteSessions != null,
                    leadingIcon = AppIconName.Trash,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else if (footer != null) {
            CompositionLocalProvider(LocalSidebarUpdateBannerVisible provides showUpdateBanner) {
                Box(Modifier.fillMaxWidth().imePadding()) { footer(drawerVisible, onClose) }
            }
        }
    }

    bulkReview?.let { initial ->
        onBulkDeleteSessions?.invoke(initial) { deleted ->
            bulkReview = null
            val removed =
                initial
                    .mapNotNull { item ->
                        val (profile, id) = resolveSidebarPhysicalSessionId(item) ?: return@mapNotNull null
                        item.key.takeIf { profileSessionKey(profile, id) in deleted }
                    }.toSet()
            selectedDeleteKeys = selectedDeleteKeys - removed
            if (selectedDeleteKeys.isEmpty()) onExitMultiSelectDelete?.invoke()
        }
    }
}

@Composable
private fun SidebarServerHeader(
    serverName: String,
    status: ServerConnectionStatus?,
    expanded: Boolean,
    canExpand: Boolean,
    onToggleExpand: () -> Unit,
    onNewChat: () -> Unit,
    onClose: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val statusDotColor = status?.dotColor() ?: scheme.onSurfaceVariant
    val locale = LocalHermesLocale.current
    val closeLabel = stringResource(R.string.parity_sidebar_close)
    val switchLabel = stringResource(R.string.parity_site_chooser, locale.isolateTitle(serverName))
    val expansion = stringResource(if (expanded) R.string.parity_setup_expanded else R.string.parity_setup_collapsed)
    val connection = status?.text ?: stringResource(R.string.parity_site_none)

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .semantics {
                    dismiss(closeLabel) {
                        onClose()
                        true
                    }
                }.padding(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier =
                    Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(enabled = canExpand, role = Role.Button, onClick = onToggleExpand)
                        .testTag("sidebar-server-switcher")
                        .semantics {
                            heading()
                            contentDescription = switchLabel
                            stateDescription = "$expansion · $connection"
                        }.padding(vertical = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Row(
                    modifier =
                        Modifier
                            .heightIn(min = 40.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(scheme.surfaceContainer, RoundedCornerShape(14.dp))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(statusDotColor, CircleShape)
                                .clearAndSetSemantics {},
                    )
                    Text(
                        text = locale.isolateTitle(serverName),
                        modifier = Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (canExpand) {
                        AppIcon(
                            name = AppIconName.ChevronDown,
                            size = 15.dp,
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.hermesChevron(open = expanded, closedDegrees = 0f, openDegrees = 180f),
                        )
                    }
                }
            }
        }
        HermesIconButton(
            icon = AppIconName.NewChat,
            contentDescription = stringResource(R.string.parity_chat_new),
            onClick = onNewChat,
        )
    }
}

// DropdownMenu already scrolls. Only the inline drawer needs a bounded, independent list.
@Composable
internal fun DrawerServerSwitcher(
    servers: List<SidebarServerQuickOption>,
    onSelectServer: (String) -> Unit,
    onOpenServerSettings: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val viewport = (maxHeight * 0.6f).coerceAtLeast(48.dp)
        Box(Modifier.heightIn(max = viewport).verticalScroll(rememberScrollState())) {
            SidebarServerQuickSwitcherPanel(servers, onSelectServer, onOpenServerSettings, onDismiss)
        }
    }
}

@Composable
internal fun SidebarServerQuickSwitcherPanel(
    servers: List<SidebarServerQuickOption>,
    onSelectServer: (String) -> Unit,
    onOpenServerSettings: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val locale = LocalHermesLocale.current
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceContainer, RoundedCornerShape(16.dp))
                .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        servers.forEach { server ->
            val status = server.connectionStatus(LocalResources.current)
            val dotColor = status.dotColor()
            val rowShape = RoundedCornerShape(12.dp)
            val titleColor = if (server.isCurrent) scheme.onPrimaryContainer else scheme.onSurface
            val subtitleColor =
                if (server.isCurrent) {
                    scheme.onPrimaryContainer.copy(alpha = 0.78f)
                } else {
                    scheme.onSurfaceVariant
                }
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(rowShape)
                        .background(if (server.isCurrent) scheme.primaryContainer else Color.Transparent, rowShape)
                        .clickable(role = Role.Button) {
                            if (!server.isCurrent || server.isLocal) {
                                onSelectServer(server.originKey)
                            } else {
                                onDismiss()
                            }
                        }.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(dotColor, CircleShape),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = locale.isolateTitle(server.name.ifBlank { server.address.ifBlank { server.originKey } }),
                        color = titleColor,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontWeight = if (server.isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                    )
                    val duplicateName = server.address.isNotBlank() && servers.count { it.name == server.name } > 1
                    val detail = if (duplicateName) "${locale.isolateTitle(server.address)} · ${status.text}" else status.text
                    Text(
                        text = detail,
                        color = subtitleColor,
                        style = MaterialTheme.typography.bodySmall.tabular(),
                    )
                }
                if (server.isCurrent) {
                    AppIcon(
                        name = AppIconName.Check,
                        size = 18.dp,
                        tint = scheme.onPrimaryContainer,
                    )
                }
            }
        }
        if (onOpenServerSettings != null) {
            if (servers.isNotEmpty()) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    color = scheme.outlineVariant.copy(alpha = 0.6f),
                )
            }
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button, onClick = onOpenServerSettings)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AppIcon(name = AppIconName.Settings, size = 20.dp, tint = scheme.onSurface)
                Text(
                    text = stringResource(R.string.parity_site_settings),
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                AppIcon(
                    name = AppIconName.ChevronRight,
                    size = 16.dp,
                    tint = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Spacious 4-tile matte global Workbench strip inside Left Drawer (hidden in Minimal mode).
 * Gives 1-tap access to Activity/Command Center, Files/Artifacts, Scheduled Tasks, and Kanban.
 */
@Composable
internal fun SidebarWorkbenchStrip(
    destinations: DrawerDestinations,
    onClose: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val entries =
        listOf(
            Triple(stringResource(R.string.parity_menu_activity), HermesIcon.Inbox, "drawer-Activity") to {
                onClose()
                destinations.select(HomeTab.Activity)
            },
            Triple(stringResource(R.string.parity_menu_resources), HermesIcon.Folder, "drawer-Resources") to {
                onClose()
                destinations.select(HomeTab.Resources)
            },
            Triple(stringResource(R.string.parity_sidebar_schedule), HermesIcon.Clock, "drawer-Schedule") to {
                onClose()
                (destinations.onOpenSchedule ?: { destinations.select(HomeTab.Activity) }).invoke()
            },
            Triple(stringResource(R.string.parity_sidebar_kanban), HermesIcon.Columns, "drawer-Kanban") to {
                onClose()
                (destinations.onOpenKanban ?: { destinations.select(HomeTab.Activity) }).invoke()
            },
        )
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .testTag("sidebar-workbench-strip"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        entries.forEachIndexed { idx, (meta, action) ->
            val (label, icon, tag) = meta
            val badgeCount = if (idx == 0) destinations.pendingActivityCount else 0
            val reviewCount =
                if (badgeCount > 0) stringResource(R.string.parity_sidebar_review_count, badgeCount) else null
            val tileShape = RoundedCornerShape(14.dp)
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .heightIn(min = HandTarget)
                        .clip(tileShape)
                        .background(scheme.surfaceContainer, tileShape)
                        .border(1.dp, scheme.outlineVariant.copy(alpha = 0.45f), tileShape)
                        .testTag(tag)
                        .clickable(role = Role.Button, onClick = action)
                        .semantics {
                            if (reviewCount != null) stateDescription = reviewCount
                        }.padding(horizontal = 6.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Box {
                        HermesIconGlyph(icon, contentDescription = null, size = 18.dp, tint = scheme.primary)
                        if (badgeCount > 0) {
                            Box(
                                modifier =
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 6.dp, y = (-3).dp)
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(scheme.error, CircleShape)
                                        .clearAndSetSemantics {},
                            )
                        }
                    }
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun SidebarFilterBar(
    bots: List<SidebarBotFilterOption>,
    selectedProfile: String?,
    onSelectProfile: (String?) -> Unit,
    showExternalToggle: Boolean,
    includeExternal: Boolean,
    onToggleExternal: (Boolean) -> Unit,
    totalUnread: UnreadSnapshot? = null,
    prepareMark: ((UnreadSnapshot) -> PendingRead?)? = null,
    previewUnreadDragOffset: Offset? = null,
    allBurstActive: Boolean = false,
    onAllBurstActiveChanged: (Boolean) -> Unit = {},
) {
    val showAllSlot = bots.size >= 2 || (totalUnread != null && totalUnread.count > 0) || allBurstActive
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        contentPadding = PaddingValues(start = 14.dp, end = 28.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showAllSlot) {
            item(key = "filter:all") {
                SidebarAllFilterMorphSlot(
                    showChipWhenZero = bots.size >= 2,
                    selected = selectedProfile == null,
                    onSelectAll = { onSelectProfile(null) },
                    totalUnread = totalUnread,
                    prepareMark = prepareMark,
                    previewDragOffset = previewUnreadDragOffset,
                    onBurstActiveChanged = onAllBurstActiveChanged,
                )
            }
        }
        if (bots.size >= 2) {
            items(bots, key = { "filter:bot:${it.profile}" }) { bot ->
                HermesFilterChip(
                    label = bot.label.ifBlank { bot.profile },
                    selected = selectedProfile == bot.profile,
                    onClick = { onSelectProfile(bot.profile) },
                    leadingContent = {
                        BotAvatar(botKey = bot.profile, size = 18.dp)
                    },
                )
            }
        }
        if (showExternalToggle) {
            item(key = "filter:external") {
                val description = stringResource(R.string.parity_sidebar_show_channels)
                val state =
                    stringResource(if (includeExternal) R.string.parity_control_active else R.string.parity_control_off)
                val chipLabel =
                    stringResource(
                        if (includeExternal) R.string.parity_sidebar_with_channels else R.string.parity_sidebar_channels,
                    )
                HermesFilterChip(
                    label = chipLabel,
                    selected = includeExternal,
                    onClick = { onToggleExternal(!includeExternal) },
                    modifier =
                        Modifier.semantics {
                            contentDescription = description
                            stateDescription = state
                        },
                )
            }
        }
    }
}

@Composable
private fun SidebarAllFilterMorphSlot(
    showChipWhenZero: Boolean,
    selected: Boolean,
    onSelectAll: () -> Unit,
    totalUnread: UnreadSnapshot?,
    prepareMark: ((UnreadSnapshot) -> PendingRead?)?,
    previewDragOffset: Offset?,
    onBurstActiveChanged: (Boolean) -> Unit = {},
) {
    val reducedMotion = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val hasUnread = totalUnread != null && totalUnread.count > 0 && prepareMark != null

    var burstOffset by remember { mutableStateOf<Offset?>(null) }
    val burstProgress = remember { Animatable(0f) }
    var burstJob by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(Unit) {
        onDispose { onBurstActiveChanged(false) }
    }

    Box(contentAlignment = Alignment.Center) {
        AnimatedContent(
            targetState = hasUnread,
            transitionSpec = {
                if (reducedMotion) {
                    fadeIn(snap()) togetherWith fadeOut(snap()) using SizeTransform(clip = false)
                } else {
                    (
                        scaleIn(
                            initialScale = 0.72f,
                            animationSpec = spring(dampingRatio = 0.65f, stiffness = 480f),
                        ) + fadeIn(tween(150))
                    ) togetherWith (
                        scaleOut(targetScale = 0.72f, animationSpec = tween(120)) + fadeOut(tween(110))
                    ) using SizeTransform(clip = false)
                }
            },
            label = "allFilterUnreadMorph",
        ) { showingUnread ->
            if (showingUnread && totalUnread != null && prepareMark != null) {
                UnreadBadge(
                    unread = totalUnread,
                    tag = "unread-all",
                    prepare = prepareMark,
                    all = true,
                    prominent = true,
                    selected = selected,
                    onClick = onSelectAll,
                    onCommittedBurst = { releaseOffset ->
                        if (!reducedMotion) {
                            burstJob?.cancel()
                            burstOffset = releaseOffset
                            onBurstActiveChanged(true)
                            burstJob =
                                scope.launch {
                                    try {
                                        burstProgress.snapTo(0f)
                                        burstProgress.animateTo(1f, tween(240, easing = FastOutSlowInEasing))
                                    } finally {
                                        burstOffset = null
                                        onBurstActiveChanged(false)
                                    }
                                }
                        }
                    },
                    previewDragOffset = previewDragOffset,
                )
            } else if (showChipWhenZero) {
                HermesFilterChip(
                    label = stringResource(R.string.parity_sidebar_all),
                    selected = selected,
                    onClick = onSelectAll,
                )
            } else {
                Box(Modifier.size(0.dp))
            }
        }
        val activeBurst = burstOffset
        if (activeBurst != null) {
            UnreadWaterdropBurstPopup(
                offset = activeBurst,
                progress = burstProgress.value,
                color = scheme.error,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SidebarProjectList(
    palette: Palette,
    projects: List<SidebarProjectItem>,
    activeSessions: List<SessionSidebarItem>,
    selectedBotProfile: String?,
    botLabels: Map<String, String>,
    loading: Boolean,
    projectsError: String?,
    drawerVisible: Boolean,
    pendingApprovalSessionKeys: Set<String>,
    onRefresh: () -> Unit,
    onCreateProject: (() -> Unit)?,
    onManageProjects: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val labels = rememberSidebarLabels()
    val scheme = MaterialTheme.colorScheme
    val pull = rememberPullToRefreshState()
    var refreshing by remember { mutableStateOf(false) }
    var revealedRowKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(drawerVisible) {
        if (!drawerVisible) revealedRowKey = null
    }
    BackHandler(enabled = drawerVisible && revealedRowKey != null) {
        revealedRowKey = null
    }
    LaunchedEffect(refreshing) {
        if (refreshing) {
            delay(200L)
            refreshing = false
        }
    }
    val filteredProjects =
        remember(projects, selectedBotProfile) {
            if (selectedBotProfile == null) {
                projects
            } else {
                projects.filter { it.profile == null || it.profile == selectedBotProfile }
            }
        }
    var collapsedKeys by remember { mutableStateOf(emptySet<String>()) }

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = {
            if (!refreshing) {
                refreshing = true
                onRefresh()
            }
        },
        state = pull,
        modifier = modifier.clipToBounds(),
    ) {
        LazyColumn(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp)
                    .testTag("sidebar-project-list"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = 12.dp),
        ) {
            item(key = "sidebar:projects:header") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = labels.projectCount(filteredProjects.size),
                        style = MaterialTheme.typography.labelMedium.tabular(),
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (onCreateProject != null) {
                        HermesButton(
                            text = labels.create,
                            onClick = onCreateProject,
                            style = HermesButtonStyle.Text,
                            leadingIcon = AppIconName.Add,
                            modifier = Modifier.testTag("sidebar-projects-add"),
                        )
                    }
                    if (onManageProjects != null) {
                        HermesButton(
                            text = if (onCreateProject == null) labels.manageProjects else labels.manage,
                            onClick = onManageProjects,
                            style = HermesButtonStyle.Text,
                            modifier = Modifier.testTag("sidebar-projects-manage"),
                        )
                    }
                }
            }
            if (loading && filteredProjects.isEmpty()) {
                item(key = "sidebar:projects:loading") {
                    HermesShimmerList(
                        count = 3,
                        lines = 2,
                        showLeadingCircle = true,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            } else if (!projectsError.isNullOrBlank() && filteredProjects.isEmpty()) {
                item(key = "sidebar:projects:error") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp, horizontal = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HermesEmptyStateArt(size = 88.dp)
                        Text(
                            text = projectsError,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        HermesButton(
                            text = labels.reload,
                            onClick = onRefresh,
                            style = HermesButtonStyle.Tonal,
                        )
                    }
                }
            } else if (filteredProjects.isEmpty()) {
                item(key = "sidebar:projects:empty") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp, horizontal = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HermesEmptyStateArt(size = 96.dp)
                        Text(
                            text = labels.emptyProjects,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        val emptyAction = onCreateProject ?: onManageProjects
                        if (emptyAction != null) {
                            HermesButton(
                                text = if (onCreateProject != null) labels.newProject else labels.manageProjects,
                                onClick = emptyAction,
                                style = HermesButtonStyle.Tonal,
                                leadingIcon = AppIconName.Add,
                            )
                        }
                    }
                }
            } else {
                items(filteredProjects, key = { "project:${it.key}" }) { project ->
                    val resolvedSessions =
                        remember(project, activeSessions) {
                            if (project.sessions.isNotEmpty()) {
                                project.sessions
                            } else if (project.sessionIds.isNotEmpty()) {
                                activeSessions.filter { item ->
                                    item.sessionIds.any(project.sessionIds::contains)
                                }
                            } else {
                                emptyList()
                            }
                        }
                    val expanded = project.key !in collapsedKeys
                    SidebarProjectGroupCard(
                        palette = palette,
                        project = project,
                        sessions = resolvedSessions,
                        expanded = expanded,
                        botLabels = botLabels,
                        pendingApprovalSessionKeys = pendingApprovalSessionKeys,
                        revealedRowKey = revealedRowKey,
                        onRevealedRowKeyChange = { revealedRowKey = it },
                        onToggleExpanded = {
                            revealedRowKey = null
                            collapsedKeys =
                                if (expanded) {
                                    collapsedKeys + project.key
                                } else {
                                    collapsedKeys - project.key
                                }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SidebarProjectGroupCard(
    palette: Palette,
    project: SidebarProjectItem,
    sessions: List<SessionSidebarItem>,
    expanded: Boolean,
    botLabels: Map<String, String>,
    pendingApprovalSessionKeys: Set<String>,
    revealedRowKey: String?,
    onRevealedRowKeyChange: (String?) -> Unit,
    onToggleExpanded: () -> Unit,
) {
    val locale = LocalHermesLocale.current
    val labels = rememberSidebarLabels(locale)
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val cardShape = RoundedCornerShape(16.dp)
    val count = project.sessionCount ?: sessions.size
    val countLabel = if (count > 0) stringResource(R.string.parity_sidebar_chat_count, count) else null
    val botLabel = project.botLabel?.ifBlank { null } ?: project.profile?.let { botLabels[it]?.ifBlank { it } ?: it }
    val kindLabel =
        when (project.kind) {
            ProjectKind.Repository -> labels.repository
            ProjectKind.Unassigned -> labels.unassigned
            ProjectKind.Saved -> null
        }
    val metaLine =
        listOfNotNull(
            botLabel?.let(locale::isolateTitle),
            kindLabel,
            countLabel,
            project.subtitle?.takeIf(String::isNotBlank)?.let(locale::isolateTitle),
        ).joinToString(" · ")

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(scheme.surfaceContainer, cardShape)
                .border(1.dp, scheme.outlineVariant.copy(alpha = 0.45f), cardShape)
                .testTag("sidebar-project-${project.id}"),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = HandTarget)
                    .clickable(role = Role.Button, onClick = onToggleExpanded)
                    .semantics {
                        stateDescription = if (expanded) labels.expanded else labels.collapsed
                    }.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HermesIconGlyph(
                icon = if (project.kind == ProjectKind.Repository) HermesIcon.Folder else HermesIcon.Branch,
                contentDescription = null,
                size = 18.dp,
                tint = scheme.primary,
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = project.name,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (metaLine.isNotEmpty()) {
                    Text(
                        text = metaLine,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (project.onOpenProject != null) {
                HermesIconButton(
                    icon = AppIconName.ChevronRight,
                    contentDescription = labels.openProject(project.name),
                    compact = true,
                    onClick = project.onOpenProject,
                )
            }
            AppIcon(
                name = AppIconName.ChevronDown,
                size = 16.dp,
                tint = scheme.onSurfaceVariant,
                modifier =
                    Modifier
                        .padding(end = 6.dp)
                        .hermesChevron(open = expanded, closedDegrees = -90f, openDegrees = 0f),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = if (reducedMotion) EnterTransition.None else fadeIn(tween(140)) + expandVertically(tween(150)),
            exit = if (reducedMotion) ExitTransition.None else fadeOut(tween(110)) + shrinkVertically(tween(120)),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    color = scheme.outlineVariant.copy(alpha = 0.38f),
                )
                if (sessions.isEmpty()) {
                    Text(
                        text = labels.noLinkedChats,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                } else {
                    sessions.forEach { sessionItem ->
                        SidebarSessionRow(
                            palette = palette,
                            row =
                                SidebarRow(
                                    key = sessionItem.key,
                                    title = sessionItem.title,
                                    status = sessionItem.status,
                                    forkDepth = sessionItem.forkDepth,
                                    isFork = sessionItem.isFork,
                                ),
                            item = sessionItem,
                            botLabels = botLabels,
                            revealed = revealedRowKey == sessionItem.key,
                            onRevealChanged = { open ->
                                if (open) {
                                    onRevealedRowKeyChange(sessionItem.key)
                                } else if (revealedRowKey == sessionItem.key) {
                                    onRevealedRowKeyChange(null)
                                }
                            },
                            pendingApprovalSessionKeys = pendingApprovalSessionKeys,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ArchivedViewHeader(
    loading: Boolean,
    onBack: () -> Unit,
) {
    val backToChats = rememberSidebarLabels().backToChats
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp)
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.primaryContainer, RoundedCornerShape(16.dp))
                .clickable(role = Role.Button, onClick = onBack)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppIcon(
            name = AppIconName.Back,
            size = 18.dp,
            tint = scheme.onPrimaryContainer,
            contentDescription = backToChats,
        )
        Text(
            text = backToChats,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = scheme.onPrimaryContainer,
            modifier = Modifier.weight(1f),
        )
        if (loading) HermesShimmerPill(width = 56.dp, height = 14.dp)
    }
}

private data class SidebarWorkspaceNavItem(
    val key: String,
    val icon: AppIconName,
    @param:StringRes val labelRes: Int,
    val count: Int,
    val showDot: Boolean,
    val onClick: () -> Unit,
)

@Composable
private fun SidebarWorkspaceNavRow(
    item: SidebarWorkspaceNavItem,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val label = stringResource(item.labelRes)
    val count = if (item.count > 0) stringResource(R.string.parity_sidebar_item_count, item.count) else null
    HermesListRow(
        title = label,
        modifier =
            modifier.semantics {
                contentDescription = label
                if (count != null) stateDescription = count
            },
        leadingContent = {
            Box(modifier = Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                AppIcon(
                    name = item.icon,
                    size = 20.dp,
                    tint = scheme.onSurface,
                )
                if (item.showDot) {
                    Box(
                        modifier =
                            Modifier
                                .align(Alignment.TopEnd)
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(actionAccent, CircleShape)
                                .clearAndSetSemantics {},
                    )
                }
            }
        },
        trailingContent =
            if (item.count > 0) {
                {
                    HermesCountBadge(count = item.count, urgent = false, modifier = Modifier.clearAndSetSemantics {})
                }
            } else {
                {
                    AppIcon(
                        name = AppIconName.ChevronRight,
                        size = 16.dp,
                        tint = scheme.onSurfaceVariant,
                    )
                }
            },
        onClick = item.onClick,
    )
}

@Composable
private fun SidebarArchiveToggle(
    archivedCount: Int,
    supportsCloudArchive: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val labels = rememberSidebarLabels()
    val label =
        when {
            expanded -> labels.backToChats
            supportsCloudArchive && archivedCount > 0 -> labels.archiveCount(archivedCount)
            supportsCloudArchive -> labels.showArchive
            else -> labels.localArchiveCount(archivedCount)
        }
    HermesListRow(
        title = label,
        icon = AppIconName.Archive,
        trailingContent = {
            AppIcon(
                name = AppIconName.ChevronRight,
                size = 16.dp,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.hermesChevron(open = expanded, closedDegrees = 0f, openDegrees = 90f),
            )
        },
        onClick = onToggle,
        modifier = Modifier.padding(vertical = 2.dp),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionHistoryList(
    palette: Palette,
    shortcuts: List<SidebarWorkspaceNavItem>,
    items: List<SessionSidebarItem>,
    directory: SessionDirectory,
    drawerOpen: Boolean,
    reportViewport: Boolean,
    onRefresh: () -> Unit,
    onVisibleSessionsChanged: (List<DirectorySession>) -> Unit,
    list: LazyListState,
    showInlineBotBadge: Boolean = false,
    botLabels: Map<String, String> = emptyMap(),
    emptyMessage: String? = null,
    revealedRowKey: String? = null,
    onRevealedRowKeyChange: (String?) -> Unit = {},
    pendingApprovalSessionKeys: Set<String> = emptySet(),
    multiSelectMode: Boolean = false,
    selectedKeysForDelete: Set<String> = emptySet(),
    onToggleSelectForDelete: (SessionSidebarItem) -> Unit = {},
    footerItem: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val labels = rememberSidebarLabels()
    val pull = rememberPullToRefreshState()
    val rows = rememberSidebarRows(items, list, drawerOpen, headerCount = shortcuts.size)
    val trackEntry = drawerOpen && reportViewport && !multiSelectMode
    var userScrollCount by remember(list, trackEntry) { mutableIntStateOf(0) }
    val userScrollObserver = remember(list, trackEntry) { userInputScrollObserver { userScrollCount++ } }
    val organization = LocalSessionOrganization.current
    val listForkKeys =
        effectiveSidebarForkKeys(
            LocalShelfForkKeys.current,
            organization?.entries.orEmpty(),
            items,
        )
    ConversationListEntry(
        list,
        trackEntry,
        items.any {
            !it.cloudArchived &&
                (
                    it.status == RUNNING_LABEL ||
                        it.hasPendingApproval ||
                        it.matchesPendingApproval(pendingApprovalSessionKeys, listForkKeys)
                )
        },
        rows.firstOrNull()?.key,
        userScrollCount,
    )
    val current = items.associateBy { it.key }
    val drawerVisible by rememberUpdatedState(reportViewport)
    val reportVisibleSessions by rememberUpdatedState(onVisibleSessionsChanged)
    val directoryByKey by rememberUpdatedState(items.mapNotNull { item -> item.directoryEntry?.let { item.key to it } }.toMap())
    LaunchedEffect(list) {
        snapshotFlow {
            if (!drawerVisible) {
                emptyList()
            } else {
                list.layoutInfo.visibleItemsInfo
                    .mapNotNull { row -> (row.key as? String)?.let(directoryByKey::get) }
                    .distinctBy { it.storedSessionId }
            }
        }.collect { reportVisibleSessions(it) }
    }
    DisposableEffect(Unit) {
        onDispose {
            reportVisibleSessions(emptyList())
        }
    }
    var minimumRefreshVisible by remember { mutableStateOf(false) }
    LaunchedEffect(minimumRefreshVisible) {
        if (minimumRefreshVisible) {
            delay(180L)
            minimumRefreshVisible = false
        }
    }

    fun refreshManually(): Boolean {
        if (minimumRefreshVisible || directory.manualRefreshing) return false
        minimumRefreshVisible = true
        onRefresh()
        return true
    }

    val refreshLabel = stringResource(R.string.parity_sidebar_refresh)
    val refreshing = minimumRefreshVisible || directory.manualRefreshing
    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = { refreshManually() },
        state = pull,
        modifier = modifier.clipToBounds(),
        indicator = {
            SessionSidebarRefresh(pull, refreshing, palette, Modifier.align(Alignment.TopCenter))
        },
    ) {
        LazyColumn(
            modifier =
                Modifier
                    .fillMaxSize()
                    .offset {
                        IntOffset(0, (sidebarPullReveal.toPx() * pull.distanceFraction).roundToInt())
                    }.padding(horizontal = 14.dp)
                    .nestedScroll(userScrollObserver)
                    .testTag("session-history-list")
                    .semantics {
                        customActions = listOf(CustomAccessibilityAction(refreshLabel, ::refreshManually))
                    },
            state = list,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (shortcuts.isNotEmpty()) {
                val lastKey = shortcuts.last().key
                items(shortcuts, key = { it.key }) { shortcut ->
                    SidebarWorkspaceNavRow(
                        item = shortcut,
                        modifier = Modifier.padding(bottom = if (shortcut.key == lastKey) 4.dp else 0.dp),
                    )
                }
                item(key = "sidebar:nav:divider") {
                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                    )
                }
            }
            items(rows, key = { it.key }) { row ->
                val item = current[row.key]
                SidebarSessionRow(
                    palette = palette,
                    row = row,
                    item = item,
                    modifier = Modifier.animateItem(),
                    showInlineBotBadge = showInlineBotBadge,
                    botLabels = botLabels,
                    revealed = !multiSelectMode && revealedRowKey == row.key,
                    onRevealChanged = { open ->
                        if (open) {
                            onRevealedRowKeyChange(row.key)
                        } else if (revealedRowKey == row.key) {
                            onRevealedRowKeyChange(null)
                        }
                    },
                    pendingApprovalSessionKeys = pendingApprovalSessionKeys,
                    multiSelectMode = multiSelectMode,
                    selectedForDelete = item?.key in selectedKeysForDelete,
                    onToggleSelectForDelete = { if (item != null) onToggleSelectForDelete(item) },
                )
            }
            val feedback =
                when {
                    items.isNotEmpty() || rows.isNotEmpty() -> null
                    directory.error != null -> labels.chatsUnavailable
                    emptyMessage != null -> emptyMessage
                    directory.hasResult -> labels.emptyChats
                    else -> null
                }
            if (feedback == null && directory.loading && items.isEmpty() && rows.isEmpty()) {
                item(key = "directory:loading") {
                    HermesShimmerList(
                        count = 5,
                        lines = 2,
                        showLeadingCircle = true,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            } else if (feedback != null) {
                item(key = "directory:feedback") {
                    if (directory.error != null) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp, horizontal = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            HermesEmptyStateArt(size = 96.dp)
                            Text(
                                text = feedback,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            HermesButton(
                                text = labels.reload,
                                onClick = { refreshManually() },
                                style = HermesButtonStyle.Tonal,
                            )
                        }
                    } else if (!directory.loading) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp, horizontal = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            HermesEmptyStateArt(size = 112.dp)
                            Text(
                                text = feedback,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                            )
                        }
                    } else {
                        Text(
                            text = feedback,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(20.dp),
                        )
                    }
                }
            }
            if (footerItem != null) {
                item(key = "sidebar:archive-toggle") {
                    footerItem()
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SidebarSessionRow(
    palette: Palette,
    row: SidebarRow,
    item: SessionSidebarItem?,
    modifier: Modifier = Modifier,
    snippet: String? = null,
    annotatedSnippet: AnnotatedString? = null,
    showInlineBotBadge: Boolean = false,
    botLabels: Map<String, String> = emptyMap(),
    showArchivedTag: Boolean = false,
    revealed: Boolean = false,
    onRevealChanged: (Boolean) -> Unit = {},
    pendingApprovalSessionKeys: Set<String> = emptySet(),
    multiSelectMode: Boolean = false,
    selectedForDelete: Boolean = false,
    mutations: SidebarMutationCallbacks = LocalSidebarMutations.current,
    onToggleSelectForDelete: () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val reducedMotion = rememberReducedMotion()
    val organization = LocalSessionOrganization.current
    val forkParents = LocalForkParentsByChild.current
    val rowForkKeys =
        effectiveSidebarForkKeys(
            LocalShelfForkKeys.current,
            organization?.entries.orEmpty(),
            listOfNotNull(item),
        )
    val sidebarLocale = LocalHermesLocale.current
    val sidebarLabels = rememberSidebarLabels(sidebarLocale)
    val effectiveItem =
        remember(item, pendingApprovalSessionKeys, rowForkKeys) {
            item?.withActivityGuards(pendingApprovalSessionKeys, forkChildKeys = rowForkKeys)
        }
    val selected = effectiveItem?.selected == true
    val displayStatus = resolveSidebarRowDisplayStatus(row, effectiveItem, pendingApprovalSessionKeys, rowForkKeys)
    val isPendingApproval = displayStatus == SessionDisplayStatus.NeedsConfirmation.label
    val waitingForInput = displayStatus != null && displayStatus == NativeSessionActivity.Waiting.directoryStatus()
    val isGroupRow = effectiveItem?.key?.startsWith("group:") == true
    val localShelf =
        if (effectiveItem != null) organization?.entries?.firstOrNull { it.matches(effectiveItem, rowForkKeys) }?.shelf else null
    val actionPolicy = resolveSidebarRowActionPolicy(effectiveItem, organization != null, mutations, localShelf)
    val swipePolicy = resolveSidebarRowSwipePolicy(effectiveItem, organization != null, mutations, localShelf)
    val canOpenContextMenu =
        !multiSelectMode &&
            effectiveItem != null &&
            (actionPolicy.canPin || actionPolicy.canRename || actionPolicy.canArchive || actionPolicy.showDeleteMenuItem)
    val isPinned = effectiveItem != null && (effectiveItem.cloudPinned || localShelf == SessionShelf.Pinned)
    val isArchived = effectiveItem != null && (effectiveItem.cloudArchived || localShelf == SessionShelf.Archived)
    val showLocalOnlyPill = effectiveItem != null && isLocalOnlyShelfEntry(effectiveItem, localShelf)
    val externalLabel =
        (
            effectiveItem?.sourceChannel?.takeIf(::isExternalChannelSource)
                ?: effectiveItem?.directoryEntry?.takeIf { it.isExternalChannel }?.source
        )?.let(::externalChannelDisplayLabel)
    val botDisplay =
        if (showInlineBotBadge && effectiveItem != null) {
            effectiveItem.resolvedProfileName()?.let { pName -> botLabels[pName]?.ifBlank { pName } ?: pName }
        } else {
            null
        }
    val multiDeleteEligibility =
        remember(effectiveItem, localShelf, multiSelectMode) {
            if (multiSelectMode && effectiveItem != null) assessBulkDeleteEligibility(effectiveItem, localShelf) else null
        }

    val physical = effectiveItem?.let(::resolveSidebarPhysicalSessionId)
    var contextMenuOpen by remember(row.key, physical, multiSelectMode) { mutableStateOf(false) }
    var renameEditingId by remember(row.key, multiSelectMode) { mutableStateOf<Pair<String, String>?>(null) }
    val pressSide = remember(row.key) { MenuPressSide() }
    var deleteEditingId by remember(row.key, multiSelectMode) { mutableStateOf<Pair<String, String>?>(null) }

    val archiveWidthPx = with(density) { SIDEBAR_SWIPE_ARCHIVE_WIDTH.toPx() }
    val deleteWidthPx = with(density) { SIDEBAR_SWIPE_DELETE_WIDTH.toPx() }
    val (archiveRevealPx, fullRevealPx) =
        computeSidebarSwipeRevealBounds(
            showArchive = swipePolicy.showArchive,
            showDelete = swipePolicy.showDelete,
            archiveWidthPx = archiveWidthPx,
            deleteWidthPx = deleteWidthPx,
        )
    val edgeExclusionPx = with(density) { SIDEBAR_SWIPE_EDGE_EXCLUSION_DP_VALUE.dp.toPx() }
    val swipeOffset = remember(row.key) { Animatable(0f) }
    var activeDragOffsetPx by remember(row.key) { mutableFloatStateOf(0f) }
    var isDraggingSwipe by remember(row.key) { mutableStateOf(false) }
    val displayedOffsetPx = if (isDraggingSwipe) activeDragOffsetPx else swipeOffset.value
    var rowWindowStartPx by remember(row.key) { mutableFloatStateOf(0f) }
    val windowWidth = LocalWindowInfo.current.containerSize.width
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val latestOnRevealChanged by rememberUpdatedState(onRevealChanged)

    fun animateSwipeTo(target: Float) {
        scope.launch {
            if (reducedMotion) {
                swipeOffset.snapTo(target)
            } else {
                swipeOffset.animateTo(target, tween(160))
            }
        }
    }

    LaunchedEffect(revealed, multiSelectMode, swipePolicy.canSwipe, fullRevealPx) {
        if ((!revealed || multiSelectMode || !swipePolicy.canSwipe || fullRevealPx <= 0f) && !isDraggingSwipe && swipeOffset.value > 0f) {
            if (reducedMotion) {
                swipeOffset.snapTo(0f)
            } else {
                swipeOffset.animateTo(0f, tween(150))
            }
        }
    }

    fun performArchiveAction() {
        val targetItem = effectiveItem ?: return
        if (!swipePolicy.canArchive || mutations.shelfIssue?.invoke(targetItem) != null) return
        animateSwipeTo(0f)
        latestOnRevealChanged(false)
        if (!isGroupRow && mutations.onCloudArchive != null) {
            mutations.onCloudArchive.invoke(targetItem, !isArchived)
        } else if (isGroupRow && mutations.onGroupArchive != null) {
            mutations.onGroupArchive.invoke(targetItem, !isArchived)
        } else {
            organization?.change(targetItem, if (isArchived) null else SessionShelf.Archived, rowForkKeys, forkParents)
        }
    }

    fun performPinAction() {
        val targetItem = effectiveItem ?: return
        if (!swipePolicy.canPin || mutations.shelfIssue?.invoke(targetItem) != null) return
        if (!isGroupRow && mutations.onCloudPin != null) {
            mutations.onCloudPin.invoke(targetItem, !isPinned)
        } else {
            organization?.change(targetItem, if (isPinned) null else SessionShelf.Pinned, rowForkKeys, forkParents)
        }
    }

    val accessibilityActions =
        if (!multiSelectMode && effectiveItem != null) {
            buildList {
                if (swipePolicy.canArchive) {
                    add(
                        CustomAccessibilityAction(if (isArchived) "取消归档" else "归档会话") {
                            performArchiveAction()
                            true
                        },
                    )
                }
                if (swipePolicy.showDelete) {
                    add(
                        CustomAccessibilityAction("删除会话") {
                            deleteEditingId = physical
                            true
                        },
                    )
                }
                if (actionPolicy.canRename) {
                    add(
                        CustomAccessibilityAction("重命名") {
                            renameEditingId = physical
                            true
                        },
                    )
                }
                if (swipePolicy.canPin) {
                    add(
                        CustomAccessibilityAction(if (isPinned) "取消置顶" else "置顶") {
                            performPinAction()
                            true
                        },
                    )
                }
            }
        } else {
            emptyList()
        }

    val rowShape = RoundedCornerShape(16.dp)
    val foregroundBg =
        when {
            multiSelectMode && selectedForDelete -> scheme.primaryContainer
            !multiSelectMode && selected -> scheme.primaryContainer
            displayedOffsetPx > 0.5f -> scheme.surfaceContainerLow
            else -> Color.Transparent
        }
    val contentColor =
        when {
            (multiSelectMode && selectedForDelete) || (!multiSelectMode && selected) -> scheme.onPrimaryContainer
            multiSelectMode && multiDeleteEligibility?.selectable == false -> scheme.onSurfaceVariant.copy(alpha = 0.52f)
            else -> scheme.onSurface
        }

    val swipeGestureModifier =
        if (!multiSelectMode && swipePolicy.canSwipe && fullRevealPx > 0f) {
            Modifier
                .onGloballyPositioned { coords ->
                    val left = coords.positionInWindow().x
                    rowWindowStartPx = if (rtl) windowWidth - left - coords.size.width else left
                }.hermesSessionRowSwipe(
                    owner = row.key,
                    revealed = revealed,
                    distance = fullRevealPx,
                    allowStart = { x -> isSidebarSwipeStartAllowed(rowWindowStartPx + x, edgeExclusionPx) },
                    initialOffset = { swipeOffset.value },
                    onDrag = { offset ->
                        if (offset != null) activeDragOffsetPx = offset
                        isDraggingSwipe = offset != null
                    },
                    onRelease = { offset, velocity, _ ->
                        val stage =
                            resolveSidebarSwipeStage(
                                offsetPx = offset,
                                velocityPxPerSec = velocity,
                                archiveRevealPx = archiveRevealPx,
                                fullRevealPx = fullRevealPx,
                                showDelete = swipePolicy.showDelete,
                            )
                        val target =
                            when (stage) {
                                SidebarSwipeStage.CLOSED -> 0f
                                SidebarSwipeStage.ARCHIVE_ONLY -> archiveRevealPx
                                SidebarSwipeStage.FULL_REVEAL -> fullRevealPx
                            }
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            swipeOffset.snapTo(offset)
                            latestOnRevealChanged(stage != SidebarSwipeStage.CLOSED)
                            animateSwipeTo(target)
                        }
                    },
                )
        } else {
            Modifier
        }

    Box(
        modifier =
            modifier
                .padding(start = (row.forkDepth.coerceIn(0, 3) * 10).dp)
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(rowShape)
                .trackMenuPress(pressSide, enabled = canOpenContextMenu)
                .then(swipeGestureModifier),
    ) {
        // Underlying start-side swipe action rail (Archive tonal + optional Delete danger)
        if (!multiSelectMode && swipePolicy.canSwipe && displayedOffsetPx > 0.5f) {
            Row(
                modifier =
                    Modifier
                        .matchParentSize()
                        .padding(horizontal = 2.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.Start),
            ) {
                if (swipePolicy.showArchive) {
                    val archiveIssueLabel = swipePolicy.shelfIssue?.let { stringResource(it.labelRes) }
                    val archiveIssueReason = swipePolicy.shelfIssue?.let { stringResource(it.reasonRes) }
                    Box(
                        modifier =
                            Modifier
                                .width(SIDEBAR_SWIPE_ARCHIVE_WIDTH - 4.dp)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(14.dp))
                                .background(scheme.surfaceContainerHigh, RoundedCornerShape(14.dp))
                                .clickable(enabled = swipePolicy.canArchive, role = Role.Button) { performArchiveAction() }
                                .semantics {
                                    contentDescription =
                                        listOfNotNull(swipePolicy.archiveLabel, archiveIssueReason)
                                            .joinToString("，")
                                },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            AppIcon(
                                name = AppIconName.Archive,
                                size = 16.dp,
                                tint = if (swipePolicy.canArchive) scheme.onSurface else scheme.onSurfaceVariant,
                            )
                            Text(
                                text = archiveIssueLabel ?: if (isArchived) "还原" else "归档",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = scheme.onSurface,
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (swipePolicy.showDelete) {
                    val dangerFg = ensureMinimumContrast(semantic.danger, semantic.dangerContainer, 4.5)
                    Box(
                        modifier =
                            Modifier
                                .width(SIDEBAR_SWIPE_DELETE_WIDTH - 4.dp)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(14.dp))
                                .background(semantic.dangerContainer, RoundedCornerShape(14.dp))
                                .clickable(role = Role.Button) {
                                    animateSwipeTo(0f)
                                    latestOnRevealChanged(false)
                                    deleteEditingId = physical
                                }.semantics { contentDescription = "删除会话" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            AppIcon(
                                name = AppIconName.Trash,
                                size = 16.dp,
                                tint = dangerFg,
                            )
                            Text(
                                text = "删除",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = dangerFg,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .offset { IntOffset(displayedOffsetPx.roundToInt(), 0) }
                    .clip(rowShape)
                    .background(foregroundBg, rowShape)
                    .semantics(mergeDescendants = true) {
                        role = if (multiSelectMode) Role.Checkbox else Role.Tab
                        this.selected = if (multiSelectMode) selectedForDelete else selected
                        if (row.isFork) stateDescription = "分支会话"
                        if (accessibilityActions.isNotEmpty()) {
                            customActions = accessibilityActions
                        }
                    }.combinedClickable(
                        onClick = {
                            when {
                                multiSelectMode -> onToggleSelectForDelete()
                                displayedOffsetPx > 1f -> {
                                    animateSwipeTo(0f)
                                    latestOnRevealChanged(false)
                                }
                                else -> effectiveItem?.onSelect?.invoke()
                            }
                        },
                        onLongClick =
                            if (canOpenContextMenu) {
                                {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    if (displayedOffsetPx > 1f) {
                                        animateSwipeTo(0f)
                                        latestOnRevealChanged(false)
                                    }
                                    contextMenuOpen = true
                                }
                            } else {
                                null
                            },
                        onLongClickLabel = if (canOpenContextMenu) "更多会话操作" else null,
                    ).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (multiSelectMode) {
                val canPick = multiDeleteEligibility?.selectable == true
                Box(
                    modifier =
                        Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    selectedForDelete -> scheme.primary
                                    !canPick -> scheme.surfaceContainerHigh
                                    else -> Color.Transparent
                                },
                                CircleShape,
                            ).border(
                                width = 1.5.dp,
                                color =
                                    when {
                                        selectedForDelete -> scheme.primary
                                        canPick -> scheme.outline
                                        else -> scheme.outlineVariant
                                    },
                                shape = CircleShape,
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (selectedForDelete) {
                        AppIcon(name = AppIconName.Check, size = 14.dp, tint = scheme.onPrimary)
                    }
                }
            } else {
                when {
                    isGroupRow -> {
                        AppIcon(
                            name = AppIconName.Group,
                            size = 20.dp,
                            tint = if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
                        )
                    }
                    isPinned -> {
                        AppIcon(
                            name = AppIconName.Pin,
                            size = 20.dp,
                            tint = if (selected) scheme.onPrimaryContainer else LocalActionAccent.current,
                        )
                    }
                    else -> {
                        BotAvatar(
                            botKey = effectiveItem?.resolvedProfileName(),
                            size = 22.dp,
                            working = displayStatus == RUNNING_LABEL,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Crossfade(
                    targetState = row.title,
                    label = "会话标题",
                ) { title ->
                    Text(
                        text = title,
                        modifier =
                            if (title == row.title) {
                                Modifier
                            } else {
                                Modifier.clearAndSetSemantics {}
                            },
                        color = contentColor,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontWeight = if (selected && !multiSelectMode) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (botDisplay != null || externalLabel != null || showLocalOnlyPill || showArchivedTag) {
                    val metaColor =
                        if (selected && !multiSelectMode) {
                            scheme.onPrimaryContainer.copy(alpha = 0.78f)
                        } else {
                            scheme.onSurfaceVariant
                        }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        val subLabel =
                            listOfNotNull(
                                botDisplay?.let(sidebarLocale::isolateTitle),
                                externalLabel?.let(sidebarLocale::isolateTitle),
                            ).joinToString(" · ")
                        if (subLabel.isNotEmpty()) {
                            Text(
                                text = subLabel,
                                modifier = Modifier.weight(1f, fill = false),
                                color = metaColor,
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (showLocalOnlyPill) {
                            HermesTonalBadge(text = sidebarLabels.localOnly, tone = HermesBadgeTone.Neutral, tabular = false)
                        }
                        if (showArchivedTag) {
                            HermesTonalBadge(text = sidebarLabels.archived, tone = HermesBadgeTone.Neutral, tabular = false)
                        }
                    }
                }
                val snippetColor =
                    if (selected && !multiSelectMode) {
                        scheme.onPrimaryContainer.copy(alpha = 0.78f)
                    } else {
                        scheme.onSurfaceVariant
                    }
                if (annotatedSnippet != null) {
                    Text(
                        text = annotatedSnippet,
                        color = snippetColor,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (!snippet.isNullOrBlank()) {
                    Text(
                        text = snippet,
                        color = snippetColor,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (!multiSelectMode && item != null) {
                val destinations = LocalDrawerDestinations.current
                val id = sidebarCanonicalDedupKey(item)
                destinations?.rows?.get(id)?.let { unread ->
                    UnreadBadge(unread, "drawer-unread-$id", destinations.prepareMark)
                }
            }
            if (displayStatus != null) {
                SidebarSessionStatusLabel(
                    status = displayStatus,
                    isPendingApproval = isPendingApproval,
                    waitingForInput = waitingForInput,
                    selected = selected && !multiSelectMode,
                    palette = palette,
                )
            }
        }
        if (contextMenuOpen && effectiveItem != null && canOpenContextMenu) {
            PressedActionMenu(side = pressSide, close = { contextMenuOpen = false }) {
                if (actionPolicy.canPin) {
                    ContextActionItem(
                        label = if (isPinned) "取消置顶" else "置顶",
                        icon = simpleIcon(AppIconName.Pin),
                    ) {
                        contextMenuOpen = false
                        performPinAction()
                    }
                }
                if (actionPolicy.canRename) {
                    ContextActionItem(
                        label = "重命名",
                        icon = simpleIcon(AppIconName.Edit),
                    ) {
                        contextMenuOpen = false
                        renameEditingId = physical
                    }
                }
                if (actionPolicy.canArchive) {
                    ContextActionItem(
                        label = if (isArchived) "取消归档" else "归档会话",
                        icon = simpleIcon(AppIconName.Archive),
                    ) {
                        contextMenuOpen = false
                        performArchiveAction()
                    }
                }
                if (actionPolicy.showDeleteMenuItem && mutations.onDelete != null) {
                    ContextActionItem(
                        label = "删除会话",
                        icon = simpleIcon(AppIconName.Trash),
                        destructive = true,
                        enabled = actionPolicy.canDelete,
                    ) {
                        contextMenuOpen = false
                        deleteEditingId = physical
                    }
                }
            }
        }
    }

    if (renameEditingId != null) {
        SessionListEditDialog(
            operation = ChatEdit.Rename,
            shown = effectiveItem,
            editingId = renameEditingId,
            mutations = mutations,
            organization = organization,
            dismiss = { renameEditingId = null },
        )
    }

    if (deleteEditingId != null) {
        SessionListEditDialog(
            operation = ChatEdit.Delete,
            shown = effectiveItem,
            editingId = deleteEditingId,
            mutations = mutations,
            organization = organization,
            deleteTitle = stringResource(R.string.parity_menu_ask_this),
            deleteLabel = stringResource(R.string.parity_menu_confirm_delete),
            dismiss = { deleteEditingId = null },
        )
    }
}

@Composable
private fun SidebarSessionStatusLabel(
    status: String,
    isPendingApproval: Boolean,
    waitingForInput: Boolean,
    selected: Boolean,
    palette: Palette,
) {
    val labels = rememberSidebarLabels()
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val reducedMotion = rememberReducedMotion()
    val isRunning = status == RUNNING_LABEL
    val pulseAlpha =
        if (isRunning && !reducedMotion) {
            val transition = rememberInfiniteTransition(label = "runningDotPulse")
            val animated by transition.animateFloat(
                initialValue = 0.4f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(animation = tween(750), repeatMode = RepeatMode.Reverse),
                label = "runningDotAlpha",
            )
            animated
        } else {
            1f
        }
    val textColor =
        when {
            isPendingApproval -> semantic.warning
            waitingForInput -> palette.waitingInput
            isRunning -> scheme.primary
            selected -> scheme.onPrimaryContainer
            else -> scheme.onSurfaceVariant
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (isRunning) {
            Box(
                modifier =
                    Modifier
                        .size(6.dp)
                        .graphicsLayer { alpha = pulseAlpha }
                        .clip(CircleShape)
                        .background(scheme.primary, CircleShape)
                        .clearAndSetSemantics {},
            )
        }
        Text(
            text = labels.rowStatus(status),
            color = textColor,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            fontWeight = if (isPendingApproval || isRunning) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun rememberSidebarLabels(locale: HermesLocale = LocalHermesLocale.current): SessionSidebarLabels {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val resources = remember(context, locale, configuration) { context.forHermesLocale(locale).resources }
    return remember(locale, resources) { locale.sidebarLabels(resources) }
}
