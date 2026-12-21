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

internal class ConversationReads(
    private val store: ResultInboxStore,
    private val markers: MessageReadState,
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
            )
        if (session?.previewUnavailable == true || session?.hostedRoomKey != null) return visible
        if (directory != null && session != null && directory.findLocal(listOf(session)) !== session) return visible
        val profile = session?.botProfile ?: directory?.sessionId?.sessionProfile() ?: return visible
        val ids = session?.knownSessionKeys().orEmpty() + directory?.allKnownKeys().orEmpty()
        return visible.withAlerts(profile, ids, null)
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
        return visible.withAlerts(profile, ids, row.room?.key)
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

    fun entering(captured: Entry) {
        if (active() && captured.matches(captured.target)) entry = captured
    }

    @Composable
    fun AcknowledgeEntry(
        session: SessionState,
        visible: Boolean,
        allowed: Boolean,
        roomPermission: DeliveryPermission? = null,
    ) {
        val captured = entry ?: return
        if (!allowed || !captured.matches(session)) {
            SideEffect { if (entry === captured) entry = null }
        } else if (visible) {
            WhileReaderFocused(session, captured) {
                if (entry === captured && active() && captured.matches(session) && roomPermission?.invoke() != false) {
                    entry = null
                    captured.snapshot.alerts?.let { store.dismissEntryNotices(session, it) }
                    store.readOnEntry(captured.snapshot.results)
                    markNotes(captured.snapshot)
                }
            }
        }
    }

    fun mark(snapshot: UnreadSnapshot) {
        if (!active()) return
        store.readAll(snapshot.results)
        markNotes(snapshot)
    }

    private fun markNotes(snapshot: UnreadSnapshot) {
        markers.read(snapshot.notices)
        markers.clearMarks(snapshot.marks)
    }
}
