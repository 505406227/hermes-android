package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Opaque notification handles, valid only for a single authorized entry.
 * Do not refresh this snapshot while navigation or history loading waits. */
internal class EntryNotices(
    val profile: String,
    val device: String,
    val revision: Long,
    val generation: Long,
    val room: String?,
    val sessions: Set<String>,
    val remote: List<RelayItem>,
    val local: List<ResultNoticeLink>,
)

/** Only the keys visible when the drag began are acknowledged on release. */
internal data class UnreadSnapshot(
    val results: Set<String> = emptySet(),
    val notices: Set<String> = emptySet(),
    val marks: Set<String> = emptySet(),
    val count: Int = results.size + notices.size + marks.size,
    val alerts: EntryNotices? = null,
    val privateScope: PrivateReadScope? = null,
)

internal fun MessageFeedRow.unreadSnapshot(marked: Boolean): UnreadSnapshot =
    if (marked) {
        summary.unreadItems.copy(marks = setOf(key), count = summary.unread.coerceAtLeast(1))
    } else {
        summary.unreadItems
    }

/** Include results still waiting for their conversation to arrive from the paged directory. */
internal fun inboxUnread(
    rows: List<MessageFeedRow>,
    markers: MessageReadState,
    results: List<TaskResult>,
): UnreadSnapshot {
    val items = linkedSetOf<String>()
    val notices = linkedSetOf<String>()
    val marks = linkedSetOf<String>()
    var count = 0
    for (row in rows) {
        val unread = row.unreadSnapshot(markers.marked(row.key))
        items.addAll(unread.results)
        notices.addAll(unread.notices)
        marks.addAll(unread.marks)
        count += unread.count
    }
    for (item in results) {
        if (item.unread && item.source.kind != ResultKind.Schedule && items.add(item.key)) count++
    }
    return UnreadSnapshot(items, notices, marks, count)
}

/** A drag is a one-shot request. An old batch cannot be split across a change of grant. */
internal class PendingRead(
    private val snapshot: UnreadSnapshot,
    private val commit: () -> Boolean,
) {
    private var finished = false

    fun finish(visible: UnreadSnapshot): Boolean {
        if (finished) return false
        finished = true
        return visible.includes(snapshot) && commit()
    }
}

internal fun UnreadSnapshot.includes(other: UnreadSnapshot): Boolean =
    results.containsAll(other.results) && notices.containsAll(other.notices) && marks.containsAll(other.marks)

/** Capture only on DOWN (or an explicit accessibility/menu action), not on every recomposition. */
internal class UnreadAccess(
    private val profiles: BotProfileStore,
    private val groups: HostedGroups,
    private val sprint: SprintWorkspaceController,
    private val markers: MessageReadState,
) {
    private var rows: List<MessageFeedRow> = emptyList()
    private var visible = UnreadSnapshot()

    fun update(
        rows: List<MessageFeedRow>,
        visible: UnreadSnapshot,
    ) {
        this.rows = rows
        this.visible = visible
    }

    fun capture(
        snapshot: UnreadSnapshot,
        results: List<TaskResult>,
    ): DeliveryPermission? {
        if (!visible.includes(snapshot)) return null
        val sessions = mutableMapOf<String, MutableSet<String>>()
        val guards = mutableListOf<DeliveryPermission>()
        val relevant = mutableSetOf<String>()
        val matchedNotices = mutableSetOf<String>()
        val matchedMarks = mutableSetOf<String>()

        fun room(
            profile: String,
            key: String,
        ): Boolean {
            val current = groups.rooms.singleOrNull { it.key == key && it.profile == profile && it.members.isNotEmpty() } ?: return false
            relevant += profile
            val retained = groups.captureRoomRead(current)
            guards.add {
                retained() && groups.rooms.any { it.key == key && it.profile == profile && it.members.isNotEmpty() }
            }
            return true
        }

        for (row in rows) {
            val rowUnread = row.unreadSnapshot(markers.marked(row.key))
            val notices = rowUnread.notices.intersect(snapshot.notices)
            val marks = rowUnread.marks.intersect(snapshot.marks)
            if (notices.isEmpty() && marks.isEmpty() && rowUnread.results.none(snapshot.results::contains)) continue
            matchedNotices += notices
            matchedMarks += marks
            val local = row.local
            if (local != null) {
                val access = local.accessRevision
                val bot = local.botProfile
                val slot = local.composerSlot
                guards.add {
                    local.accessRevision == access &&
                        local.botProfile == bot &&
                        local.composerSlot == slot &&
                        !local.previewUnavailable &&
                        !local.stale
                }
            }
            val group = row.room
            if (group != null) {
                if (!room(group.profile, group.key)) return null
            } else {
                val profile = row.profile
                if (profile == null) {
                    // An unbound local draft can only own its own manual marker.
                    if (local == null || notices.isNotEmpty() || row.item.sessionIds.isNotEmpty()) return null
                    continue
                }
                val ids = row.item.sessionIds + local?.knownSessionKeys().orEmpty()
                if (ids.any { it.sessionProfile() != profile }) return null
                sessions.getOrPut(profile) { mutableSetOf() }.addAll(ids.map { it.rawSessionId() })
            }
        }
        if (matchedNotices != snapshot.notices || matchedMarks != snapshot.marks) return null
        for (item in results) {
            val source = item.source
            when (source.kind) {
                ResultKind.Native -> {
                    val profile = source.profile ?: return null
                    if (source.owner.isBlank() || source.storedId.isBlank()) return null
                    sessions.getOrPut(profile) { mutableSetOf() }.addAll(listOf(source.owner, source.storedId))
                }
                ResultKind.Group -> if (!room(source.profile ?: return null, source.owner)) return null
                ResultKind.Legacy -> source.profile?.let { relevant += it }
                ResultKind.Schedule -> return null
            }
        }
        for ((profile, keys) in sessions) {
            relevant += profile
            val retained = sprint.captureSessionRecheck(profile, keys)
            guards.add {
                retained() && !sprint.isDirectoryDenied(profile) && keys.none { sprint.isPhysicalSessionDenied(profile, it) }
            }
        }
        for (profile in relevant) {
            val grant = profiles.avatarGrant(profile) ?: return null
            guards.add { profiles.avatarGrant(profile) == grant }
        }
        return { visible.includes(snapshot) && !profiles.directoryDenied && guards.all { it() } }
    }
}

internal class ConversationReads(
    private val store: ResultInboxStore,
    private val markers: MessageReadState,
    private val onMarked: () -> Unit = {},
    private val authorize: (UnreadSnapshot, List<TaskResult>) -> DeliveryPermission? = { _, _ -> { true } },
    private val identities: (() -> SessionIdentityIndex)? = null,
    private val active: () -> Boolean,
) {
    var total by mutableStateOf(UnreadSnapshot())

    class Entry(
        val target: SessionState,
        val snapshot: UnreadSnapshot,
    ) {
        val profile = target.botProfile
        val access = target.accessRevision
        val room = target.hostedRoomKey
        val ids = target.knownSessionKeys()

        fun matches(session: SessionState): Boolean =
            target === session &&
                profile == session.botProfile &&
                room == session.hostedRoomKey &&
                access == session.accessRevision &&
                !session.previewUnavailable &&
                (ids.isEmpty() || session.knownSessionKeys().any(ids::contains))
    }

    private var entry by mutableStateOf<Entry?>(null)

    fun snapshot(
        session: SessionState?,
        directory: DirectorySession?,
        canPresent: (ResultSource) -> Boolean,
    ): UnreadSnapshot {
        val visible =
            privateEntrySnapshot(
                session,
                directory,
                store.state.value.entries
                    .filter { canPresent(it.source) },
                markers::marked,
                markers::hasRead,
                identities?.invoke() ?: SessionIdentityIndex.from(SessionDirectory(stored = listOfNotNull(directory))),
            )
        val scope = visible.privateScope ?: return visible
        val profile = session?.botProfile ?: directory?.sessionId?.sessionProfile() ?: return visible
        return visible.withAlerts(profile, scope.sessions, null)
    }

    fun snapshot(
        room: HostedGroupRoom,
        history: HostedGroupHistory,
    ): UnreadSnapshot =
        groupEntrySnapshot(room, history, store.state.value.entries, markers::marked, markers::hasRead)
            .withAlerts(room.profile, emptySet(), room.key)

    fun snapshot(row: MessageFeedRow): UnreadSnapshot {
        val visible = row.unreadSnapshot(markers.marked(row.key))
        val profile = row.room?.profile ?: row.profile ?: return visible
        val ids = row.item.sessionIds.toSet() + row.local?.knownSessionKeys().orEmpty()
        if (row.room != null) return visible.withAlerts(profile, emptySet(), row.room.key)
        val index = identities?.invoke() ?: SessionIdentityIndex.from(SessionDirectory(stored = listOfNotNull(row.item.directoryEntry)))
        if (row.local?.let(index::crossesForkBoundary) == true) return UnreadSnapshot()
        val results =
            store.state.value.entries
                .filter { it.key in visible.results }
        if (results.size != visible.results.size || results.any { !it.source.belongsToRead(ids, index) }) return UnreadSnapshot()
        val scope = PrivateReadScope.capture(profile, ids, results, index) ?: return UnreadSnapshot()
        return visible.copy(privateScope = scope).withAlerts(profile, scope.sessions, null)
    }

    private fun UnreadSnapshot.withAlerts(
        profile: String,
        ids: Set<String>,
        room: String?,
    ): UnreadSnapshot {
        if (!active()) return this
        val scoped = if (room == null) ids.filterTo(mutableSetOf()) { it.sessionProfile() == profile } else emptySet()
        val captured = store.captureEntryNotices(profile, scoped, room, results) ?: return this
        return copy(alerts = captured)
    }

    /** Capture before the navigation can fetch newer results. Consume only when the destination is visible. */
    fun entering(
        session: SessionState,
        snapshot: UnreadSnapshot,
    ) = entering(Entry(session, snapshot))

    private fun Entry.current(session: SessionState): Boolean {
        if (!matches(session)) return false
        val scope = snapshot.privateScope ?: return true
        val index = identities?.invoke() ?: return !session.forkQuarantined
        return scope.retains(session, index)
    }

    fun entering(captured: Entry) {
        entry = captured.takeIf { active() && it.current(it.target) }
    }

    @Composable
    fun AcknowledgeEntry(
        session: SessionState,
        visible: Boolean,
        allowed: Boolean,
        roomPermission: DeliveryPermission? = null,
    ) {
        val captured = entry ?: return
        if (!allowed || !captured.current(session)) {
            SideEffect { if (entry === captured) entry = null }
        } else if (visible) {
            WhileReaderFocused(session, captured) {
                if (entry === captured && active() && captured.current(session) && roomPermission?.invoke() != false) {
                    entry = null
                    captured.snapshot.alerts?.let { store.dismissEntryNotices(session, it) }
                    store.readOnEntry(captured.snapshot.results)
                    markNotes(captured.snapshot)
                }
            }
        }
    }

    fun mark(snapshot: UnreadSnapshot): Boolean = prepareMark(snapshot)?.finish(snapshot) == true

    fun prepareMark(snapshot: UnreadSnapshot): PendingRead? {
        if (!active()) return null
        val generation = store.generation
        val results =
            store.state.value.entries
                .filter { it.unread && it.key in snapshot.results }
        if (results.size != snapshot.results.size) return null
        val grant = authorize(snapshot, results) ?: return null
        if (!grant()) return null
        return PendingRead(snapshot) {
            val changed =
                snapshot.notices.any { !markers.hasRead(it) } ||
                    snapshot.marks.any(markers::marked) ||
                    results.isNotEmpty()
            if (!changed) return@PendingRead false
            val applied = store.readVisibleBatch(generation, results, { active() && grant() }) { markNotes(snapshot) }
            if (!applied) return@PendingRead false
            val confirmed =
                active() &&
                    generation == store.generation &&
                    snapshot.notices.all(markers::hasRead) &&
                    snapshot.marks.none(markers::marked) &&
                    store.state.value.entries
                        .none { it.unread && it.key in snapshot.results }
            if (confirmed) onMarked()
            confirmed
        }
    }

    private fun markNotes(snapshot: UnreadSnapshot) {
        markers.read(snapshot.notices)
        markers.clearMarks(snapshot.marks)
    }
}
