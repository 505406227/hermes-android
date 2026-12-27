package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.floor

internal data class MessageFeedRow(
    val item: SessionSidebarItem,
    val summary: MessageSummary,
    val shelf: SessionShelf?,
    val local: SessionState? = null,
    val room: HostedGroupRoom? = null,
    val running: Boolean = false,
) {
    val activeTurn: Boolean
        get() =
            !archived &&
                (
                    running ||
                        item.hasPendingApproval ||
                        summary.status == MessageStatus.Working ||
                        summary.status == MessageStatus.Waiting
                )
    val pinned: Boolean get() = item.cloudPinned || shelf == SessionShelf.Pinned
    val archived: Boolean get() = item.cloudArchived || shelf == SessionShelf.Archived
    val title: String get() = item.title.ifBlank { "新会话" }
    val key: String get() = sidebarCanonicalDedupKey(item)
    val profile: String? get() = item.resolvedProfileName()

    val tag: String get() {
        if (room != null) return "group-${room.profile}-${room.id}"
        val id = item.directoryEntry?.storedSessionId?.rawSessionId() ?: local?.historySessionId
        return if (id != null) "private-$profile-$id" else "local-${item.key}"
    }
}

/** Opening a group or editor must use exactly the object which supplied this row. */
internal fun MessageFeedRow.canOpenConversation(denied: (String?, String?) -> Boolean): Boolean {
    val target = item.nonHistoryTarget
    if (room !== target?.room || (target != null && local !== target.editor)) return false
    return item.allowsNavigation(profile, denied)
}

/** A shared fallback icon cannot distinguish conversations with the same title under different Bots. */
internal fun List<MessageFeedRow>.ambiguousTitles(): Set<String> {
    val owners = mutableMapOf<String, String>()
    val ambiguous = mutableSetOf<String>()
    for (row in this) {
        val owner = row.profile ?: continue
        val previous = owners.getOrPut(row.title) { owner }
        if (previous != owner) ambiguous += row.title
    }
    return ambiguous
}

internal fun List<MessageFeedRow>.orderedFeed(): List<MessageFeedRow> =
    distinctBy { it.key }
        .sortedWith(
            compareByDescending<MessageFeedRow> { it.pinned }
                .thenByDescending { it.summary.time }
                .thenBy { it.key },
        )

internal fun messageTimeLabel(
    time: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(zone),
): String {
    if (time <= 0) return ""
    val date = Instant.ofEpochMilli(time).atZone(zone)
    val day = date.toLocalDate()
    if (day == today.minusDays(1)) return "昨天"
    val pattern =
        when {
            day == today -> "HH:mm"
            day.year == today.year -> "M月d日"
            else -> "yy/M/d"
        }
    return date.format(DateTimeFormatter.ofPattern(pattern))
}

/** Keep the last row fully reachable at the end. No cut-off on a short list or a very short window. */
internal fun messageRowHeight(
    available: Dp,
    minimum: Dp,
    count: Int,
): Dp {
    if (available < minimum * 2 || count * minimum.value <= available.value) return minimum
    val whole = floor(available.value / minimum.value - 0.4f).toInt().coerceAtLeast(1)
    return (available.value / (whole + 0.4f)).dp.coerceIn(minimum, minimum * 1.12f)
}

internal fun botMenuListHeight(
    available: Dp,
    line: Dp,
    count: Int,
): Dp {
    if (line * count <= available) return line * count
    val whole = floor(available.value / line.value - 0.4f).toInt().coerceAtLeast(0)
    return (line * (whole + 0.4f)).coerceAtLeast(line).coerceAtMost(available.coerceAtLeast(0.dp))
}

@Composable
internal fun rememberMessageFeed(
    state: ChatState,
    groups: HostedGroups,
    transcripts: SessionTranscriptCache,
    organization: SessionOrganization,
    readState: MessageReadState,
    results: List<TaskResult>,
    archivedItems: List<SessionSidebarItem>,
    canDisplay: (String?) -> Boolean,
    canListSessions: (String?) -> Boolean,
    denied: (String?, String?) -> Boolean,
    onLocal: (String) -> Unit,
    onRemote: (DirectorySession) -> Unit,
    onGroup: (HostedGroupRoom) -> Unit,
    pendingApprovalSessionKeys: Set<String>,
    runningSessionIds: Set<String>,
    forkLinks: List<SessionForkLink>,
    identityIndex: SessionIdentityIndex,
): List<MessageFeedRow> {
    val revision by transcripts.revision.collectAsState()
    val previews =
        remember(transcripts, revision) {
            transcripts.summaries()
        }
    val sessionByKey = state.sessions.values.associateBy { it.key }
    val shelves = organization.entries
    val active =
        sessionSidebarItems(
            state,
            onLocal,
            onRemote,
            forkLinks = forkLinks,
            canDisplayProfile = canListSessions,
            includeCached = true,
            index = identityIndex,
            denied = denied,
            locale = LocalHermesLocale.current,
        )
    val items = mergeSidebarAllItems(active, emptyList(), archivedItems, identityIndex.forkChildKeys)
    val resultsByProfile = results.groupBy { it.source.profile }
    val privateRows =
        items.mapNotNull { row ->
            val profile = row.resolvedProfileName()
            if (!canListSessions(profile) ||
                row.isExternalChannelItem() ||
                !row.cloudArchived &&
                !row.inPrivateFeed() ||
                !row.allowsNavigation(profile, denied)
            ) {
                return@mapNotNull null
            }
            val entry = row.directoryEntry
            val local =
                if (entry != null) {
                    identityIndex.findLocalSession(entry, state.sessions.values)
                } else if (row.nonHistoryTarget != null) {
                    row.nonHistoryTarget.editor
                } else {
                    sessionByKey[row.key.removePrefix("local:")]
                        ?: state.composer.takeIf { row.key == "local:${it.key}" }
                        ?: state.sessions.values.firstOrNull {
                            it.botProfile == profile &&
                                it.sessionId?.let { sid -> profileSessionKey(profile, sid) in row.sessionIds } == true
                        }
                }
            if (local != null &&
                (
                    local.previewUnavailable ||
                        local.hostedRoomKey != null ||
                        local.botProfile != profile ||
                        denied(profile, local.sessionId) ||
                        denied(profile, local.storedSessionId)
                )
            ) {
                return@mapNotNull null
            }
            val shelf = shelves.firstOrNull { it.matches(row) }?.shelf
            val summary =
                privateMessageSummary(
                    row,
                    local,
                    resultsByProfile[profile].orEmpty(),
                    local?.messageRequests().orEmpty(),
                    index = identityIndex,
                    cached = entry?.transcriptFingerprint()?.let(previews::get),
                    read = readState::hasRead,
                )
            val running = row.sessionIds.any { it in runningSessionIds }
            val guarded =
                row.withActivityGuards(
                    pendingApprovalSessionKeys,
                    runningSessionIds,
                    identityIndex.forkChildKeys,
                    LocalHermesLocale.current,
                )
            val guardedItem =
                guarded.copy(
                    hasPendingApproval = guarded.hasPendingApproval || summary.status == MessageStatus.Waiting,
                    deletionBlockedReason =
                        if (running || summary.status == MessageStatus.Working) {
                            "请先停止回复"
                        } else {
                            guarded.deletionBlockedReason
                        },
                )
            MessageFeedRow(guardedItem, summary, shelf, local, running = running)
        }
    val rooms =
        groups.rooms
            .filter { room ->
                room.members.isNotEmpty() && canDisplay(room.profile) && groups.canReadRoom(room)
            }.map { room ->
                val history = groups.history(room)
                val summary =
                    groupMessageSummary(
                        room,
                        history,
                        resultsByProfile[room.profile].orEmpty(),
                        pendingDelivery = groups.pending(room)?.delivery,
                        read = readState::hasRead,
                    )
                val item =
                    SessionSidebarItem(
                        key = room.key,
                        title = room.name,
                        status = summary.preview,
                        selected = false,
                        lastActiveAt = summary.time,
                        profileName = room.profile,
                        onSelect = { onGroup(room) },
                        nonHistoryTarget =
                            groups.captureRoomRead(room).let { read ->
                                SidebarNonHistoryTarget.group(room) { read() && canDisplay(room.profile) }
                            },
                    )
                MessageFeedRow(item, summary, shelves.firstOrNull { it.matches(item) }?.shelf, room = room)
            }
    return (privateRows + rooms).orderedFeed()
}
