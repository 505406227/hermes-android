package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Only the keys visible when the drag began are acknowledged on release. */
internal data class UnreadSnapshot(
    val results: Set<String> = emptySet(),
    val notices: Set<String> = emptySet(),
    val marks: Set<String> = emptySet(),
    val count: Int = results.size + notices.size + marks.size,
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

    fun mark(snapshot: UnreadSnapshot) {
        if (!active()) return
        store.readAll(snapshot.results)
        markers.read(snapshot.notices)
        markers.clearMarks(snapshot.marks)
    }
}
