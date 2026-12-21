package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

internal class GroupResultNotice(
    val room: HostedGroupRoom,
    val result: TaskResult,
)

/** The first listing may establish an unknown room. A lost or replaced grant cannot be revived by a later listing. */
internal class GroupNoticeGrant(
    val profile: String,
    val key: String,
    initial: HostedGroupRoom?,
) {
    private var previous: HostedGroupRoom? = null
    var current by mutableStateOf(true)
        private set

    init {
        observe(initial)
    }

    fun observeDirectory(
        host: String,
        rooms: List<HostedGroupRoom>,
        changedKey: String?,
    ) {
        // A single-room refresh says nothing about an uncached tap in another room.
        if (host != profile || (changedKey != null && changedKey != key)) return
        observe(rooms.singleOrNull { it.key == key })
    }

    fun observe(room: HostedGroupRoom?) {
        if (!current) return
        if (previous == null && (room == null || room.members.isEmpty())) return
        if (room == null || room.profile != profile || room.key != key || !room.continuesNotice(previous)) {
            previous = null
            current = false
        } else {
            previous = room
        }
    }
}

private fun HostedGroupRoom.continuesNotice(previous: HostedGroupRoom?): Boolean {
    if (!created || members.isEmpty()) return false
    val prior = previous ?: this
    if (prior.key != key || updatedAt < prior.updatedAt) return false
    if (prior.revision != null && (revision == null || revision < prior.revision)) return false
    val seats = prior.takeIf { it.members.isNotEmpty() } ?: this
    return sameRoomMembers(members, hasPeerOrUnknownMembers, seats.members, seats.hasPeerOrUnknownMembers)
}

/** A tap is a request to check one receipt. Its opaque key is not a room grant. */
internal suspend fun readGroupNotice(
    item: TaskResult,
    cached: HostedGroupRoom?,
    grant: GroupNoticeGrant,
    valid: () -> Boolean,
    onDenied: (HostedGroupRoom) -> Unit,
    call: GroupRpc,
): GroupResultNotice? {
    val source = item.source
    val profile = source.profile ?: return null
    if (source.owner != grant.key || profile != grant.profile) return null

    fun current() = grant.current && valid()
    if (source.kind != ResultKind.Group || source.task != item.eventId || item.eventId.isBlank() || !current()) return null
    val room = cached ?: lookupNoticeRoom(grant, ::current, call) ?: return null
    if (room.key != source.owner || room.profile != profile || !room.created || !current()) return null

    try {
        val state = call("groups.state", JSONObject().put("room_id", room.id))
        if (!current()) return null
        val row = state.optJSONObject("room") ?: return null
        if (row.nativeText("room_id") != room.id ||
            listOf(state, row).any { it.has("profile") && it.nativeText("profile") != profile }
        ) {
            return null
        }
        val fresh = readGroupStateRoom(profile, state)
        if (fresh.key != room.key || fresh.updatedAt < room.updatedAt || !current()) return null
        if (!row.isNull("disbanded_at")) {
            val ended = (row.opt("disbanded_at") as? Number)?.toDouble()
            if (ended != null && ended.isFinite() && ended > 0) onDenied(room)
            return null
        }
        if (!fresh.continuesNotice(room)) return null
        val latest = row.nativeInteger("latest_seq")
        if (row.has("latest_seq") && (latest == null || latest <= 0)) return null
        if (item.groupSequence != null && (latest == null || item.groupSequence !in 1L..latest)) return null
        grant.observe(fresh)
        if (!current()) return null
        val result =
            if (item.body.isNotBlank()) {
                item
            } else {
                item.readNoticeEvent(fresh, latest ?: return null, call) ?: return null
            }
        return GroupResultNotice(fresh, result).takeIf { current() }
    } catch (failure: Exception) {
        if (!failure.groupAccessLost(roomQuery = true)) throw failure
        if (current()) onDenied(room)
        return null
    }
}

private suspend fun lookupNoticeRoom(
    grant: GroupNoticeGrant,
    current: () -> Boolean,
    call: GroupRpc,
): HostedGroupRoom? {
    val profile = grant.profile

    // Pin the first seats to this tap even if a later page, state or log request goes offline.
    fun listed(room: HostedGroupRoom) {
        if (room.key == grant.key && room.members.isNotEmpty() && current()) grant.observe(room)
    }

    val rooms =
        listGroupRooms(profile, ::listed) { method, params ->
            check(current())
            call(method, params).also { page ->
                check(current())
                require(!page.has("profile") || page.opt("profile") == profile)
                for (row in groupObjects(page.getJSONArray("rooms"))) {
                    require(!row.has("profile") || row.opt("profile") == profile)
                }
            }
        }
    return rooms.singleOrNull { it.key == grant.key }
}

/** The background worker kept no body. Resolve the exact event on demand only.
 * Older receipts have no sequence. Search one recent page, never the whole room. */
private suspend fun TaskResult.readNoticeEvent(
    room: HostedGroupRoom,
    latest: Long,
    call: GroupRpc,
): TaskResult? {
    val after = groupSequence?.minus(1) ?: (latest - 100).coerceAtLeast(0)
    val limit = if (groupSequence == null) 100 else 1
    val params = JSONObject().put("room_id", room.id).put("since_seq", after).put("limit", limit)
    val page = call("groups.log", params)
    if ((page.nativeInteger("latest_seq") ?: return null) < latest) return null
    val rows = page.getJSONArray("events")
    if (rows.length() > limit) return null
    val receipt = page.relayGroupPage(room, after, 0).results.singleOrNull { it.key == key } ?: return null
    if (receipt.occurred != occurred || receipt.failed != failed || receipt.eventId != eventId) return null
    val row = groupObjects(rows).singleOrNull { it.nativeText("event_id") == eventId } ?: return null
    val event = groupEvent(room, row) ?: return null
    val body = event.resultBody().takeIf(String::isNotBlank) ?: return null
    return copy(source = source.copy(title = "${room.name} · ${event.author}"), body = body)
}
