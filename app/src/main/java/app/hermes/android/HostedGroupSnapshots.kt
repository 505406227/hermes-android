package app.hermes.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Read-side data only. Pending writes and their idempotence keys live in HostedGroups. */
internal class HostedGroupSnapshots(
    private val context: Context,
    accountKey: String,
) {
    private val account = UUID.nameUUIDFromBytes(accountKey.toByteArray())
    private val index = context.accountPreferences("groups.index", accountKey)
    private val oldLogs = context.accountPreferences("groups.history", accountKey)

    private fun log(roomKey: String) =
        context.getSharedPreferences(
            accountPreferenceName("groups.log", account) + ".${UUID.nameUUIDFromBytes(roomKey.toByteArray())}",
            Context.MODE_PRIVATE,
        )

    fun initialize(boundRooms: Collection<HostedGroupRoom>) {
        if (index.getBoolean("initialized", false)) return
        val editor = index.edit()
        for ((profile, rooms) in boundRooms.filter { it.created }.distinctBy { it.key }.groupBy { it.profile }) {
            editor.putString("rooms:$profile", JSONArray(rooms.map { it.saved() }).toString())
        }
        editor.putBoolean("initialized", true).apply()
    }

    private fun <T> indexEntries(
        prefix: String,
        decode: (String, JSONArray) -> T,
    ): Map<String, T> =
        buildMap {
            for ((key, raw) in index.all) {
                if (!key.startsWith(prefix) || raw !is String) continue
                val profile = key.removePrefix(prefix)
                runCatching { decode(profile, JSONArray(raw)) }.getOrNull()?.let { put(profile, it) }
            }
        }

    fun rooms() =
        indexEntries("rooms:") { profile, array ->
            groupObjects(array).map { readGroupRoom(profile, it) }
        }

    fun seats() = indexEntries("seats:") { _, array -> List(array.length(), array::getString) }

    fun saveSeats(
        profile: String,
        seats: List<String>?,
    ) {
        index.edit().putString("seats:$profile", seats?.let { JSONArray(it).toString() }).apply()
    }

    fun saveRooms(
        profile: String,
        rooms: List<HostedGroupRoom>,
    ) {
        index.edit().putString("rooms:$profile", JSONArray(rooms.map { it.saved() }).toString()).apply()
    }

    data class StoredHistory(
        val history: HostedGroupHistory,
        val migrated: String? = null,
    )

    fun history(room: HostedGroupRoom): StoredHistory? {
        val recent = log(room.key).getString("tail", null)
        val raw = recent ?: oldLogs.getString(room.key, null) ?: return null
        return runCatching {
            val snapshot = JSONObject(raw)
            val history = readGroupHistorySnapshot(room, snapshot)
            val events = snapshot.getJSONArray("events")
            val needsRewrite = recent == null || (0 until events.length()).any { events.getJSONObject(it).has("summary") }
            if (!needsRewrite) {
                StoredHistory(history)
            } else {
                val bounded = groupHistorySnapshot(room, history)
                StoredHistory(readGroupHistorySnapshot(room, JSONObject(bounded)), bounded)
            }
        }.getOrNull()
    }

    fun saveHistory(
        room: HostedGroupRoom,
        snapshot: String?,
    ) {
        val registered = "history:${room.key}"
        if (snapshot == null) {
            if (index.contains(registered)) {
                log(room.key).edit().clear().apply()
                index.edit().remove(registered).apply()
            }
        } else {
            if (!index.contains(registered)) index.edit().putBoolean(registered, true).apply()
            log(room.key).edit().putString("tail", snapshot).apply()
        }
        if (oldLogs.contains(room.key)) oldLogs.edit().remove(room.key).apply()
    }

    fun clear() {
        for (key in index.all.keys.filter { it.startsWith("history:") }) {
            log(key.removePrefix("history:")).edit().clear().apply()
        }
        index
            .edit()
            .clear()
            .putBoolean("initialized", true)
            .apply()
        oldLogs.edit().clear().apply()
    }
}

internal const val GROUP_PREVIEW_EVENTS = 100
internal const val GROUP_PREVIEW_BYTES = 256 * 1024

private fun HostedGroupEvent.snapshotRow() =
    JSONObject()
        .put("seq", seq)
        .put("id", id)
        .put("member", memberId)
        .put("author", author)
        .put("text", text)
        .put("mine", mine)
        .put("thread", threadId)
        .put("files", JSONArray(files.map { it.wire() }))
        .put("notice", notice)
        .put("member_reply", memberReply)
        .put("scheduled", scheduled)
        .put("excerpt_only", excerptOnly)
        .apply {
            // This is local provenance, never a groups.log field.
            if (!sourceOwner.isNullOrEmpty()) put("source_owner", sourceOwner)
            if (kind.isNotEmpty()) put("kind", kind)
            if (discussionId.isNotEmpty()) put("discussion", discussionId)
            if (taskId.isNotEmpty()) put("task_id", taskId)
            if (!boundedDiscussionEventId.isNullOrBlank()) put("bounded_discussion_event_id", boundedDiscussionEventId)
        }

private fun HostedGroupEvent.shortPreview() =
    copy(
        text =
            text.take(4096).dropLastWhile(Char::isHighSurrogate) +
                if (text.length >
                    4096
                ) {
                    "…"
                } else {
                    ""
                },
        files = emptyList(),
        memberReply = false,
        excerptOnly = true,
    )

internal fun groupHistorySnapshot(
    room: HostedGroupRoom,
    history: HostedGroupHistory,
): String {
    val tail = ArrayDeque<JSONObject>()
    val snapshot = JSONObject().put("room", room.key).put("cursor", history.cursor).put("has_more", history.hasMore)
    history.boundedState?.takeIf { it.discussionEventId.isNotBlank() }?.let { bounded ->
        snapshot.put(
            "bounded",
            JSONObject()
                .put("discussion_event_id", bounded.discussionEventId)
                .put("can_continue", bounded.canContinue),
        )
    }
    snapshot.put("needs_backfill", false).put("events", JSONArray())
    var bytes = GROUP_PREVIEW_BYTES - snapshot.toString().toByteArray().size
    val first = (history.events.size - GROUP_PREVIEW_EVENTS).coerceAtLeast(0)
    var clipped = history.needsBackfill || first > 0
    for (index in history.events.lastIndex downTo first) {
        val event = history.events[index]
        var row = if (event.text.length <= bytes) event.snapshotRow() else null
        var cost = row?.toString()?.toByteArray()?.size ?: Int.MAX_VALUE
        if (cost >= bytes && tail.isEmpty()) {
            row = event.shortPreview().snapshotRow()
            cost = row.toString().toByteArray().size
            clipped = true
        }
        if (row == null || cost >= bytes) {
            clipped = true
            break
        }
        tail.addFirst(row)
        bytes -= cost + 1
    }
    return snapshot.put("needs_backfill", clipped).put("events", JSONArray(tail)).toString()
}

internal fun readGroupHistorySnapshot(
    room: HostedGroupRoom,
    snapshot: JSONObject,
): HostedGroupHistory {
    require(snapshot.getString("room") == room.key)
    val cursor = snapshot.getLong("cursor")
    require(cursor >= 0L)
    var last = 0L
    val rows = snapshot.getJSONArray("events")
    val first = (rows.length() - GROUP_PREVIEW_EVENTS).coerceAtLeast(0)
    val events =
        (first until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            val seq = row.getLong("seq")
            require(seq > last && seq <= cursor)
            last = seq
            val actor = row.getString("member")
            val reportedAsMine = row.getBoolean("mine")
            val delivery = if (reportedAsMine || row.optBoolean("scheduled")) scheduledGroupLabel(actor) else null
            HostedGroupEvent(
                seq,
                row.getString("id"),
                actor,
                if (delivery != null && reportedAsMine) delivery else row.getString("author"),
                row.getString("text"),
                reportedAsMine && delivery == null,
                row.getString("thread"),
                groupObjects(row.getJSONArray("files")).map(::groupFile),
                row.getBoolean("notice"),
                row.opt("member_reply") == true,
                groupText(row, "task_id"),
                groupText(row, "bounded_discussion_event_id").ifBlank { null },
                scheduled = delivery != null,
                excerptOnly = row.optBoolean("excerpt_only"),
                kind = groupText(row, "kind"),
                discussionId = groupText(row, "discussion"),
                sourceOwner = if (row.has("source_owner")) row.getString("source_owner") else null,
            )
        }
    val more = snapshot.optBoolean("has_more")
    val boundedState =
        snapshot.optJSONObject("bounded")?.let { row ->
            val discId = groupText(row, "discussion_event_id").trim()
            if (discId.isNotEmpty()) {
                HostedGroupBoundedState(
                    discussionEventId = discId,
                    canContinue = row.opt("can_continue") == true,
                )
            } else {
                null
            }
        }
    val needsActor =
        (first until rows.length()).any {
            val row = rows.getJSONObject(it)
            !row.has("member_reply") && !row.optBoolean("mine") && "mo-workroom" in row.optString("text")
        }
    return HostedGroupHistory(
        cursor = cursor,
        events = events,
        driver = false,
        needsBackfill = first > 0 || needsActor || snapshot.optBoolean("needs_backfill"),
        hasMore = more,
        boundedState = boundedState,
    )
}
