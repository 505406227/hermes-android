package app.hermes.android

import org.json.JSONObject

internal class GroupResultNotice(val room: HostedGroupRoom, val result: TaskResult)

/** A tap is a request to check one receipt. Its opaque key is not a room grant. */
internal suspend fun readGroupNotice(
    item: TaskResult,
    cached: HostedGroupRoom?,
    current: () -> Boolean,
    onDenied: (HostedGroupRoom) -> Unit,
    call: GroupRpc,
): GroupResultNotice? {
    val source = item.source
    val profile = source.profile ?: return null
    if (source.kind != ResultKind.Group || source.task != item.eventId || item.eventId.isBlank() || !current()) return null
    val room = cached ?: lookupNoticeRoom(profile, source.owner, current, call) ?: return null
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
        if (!fresh.created || fresh.members.isEmpty()) return null
        if (room.members.isNotEmpty() && room.noticeMembers() != fresh.noticeMembers()) return null
        val result =
            if (item.body.isNotBlank()) {
                item
            } else {
                item.readNoticeEvent(fresh, row.nativeInteger("latest_seq"), call) ?: return null
            }
        return GroupResultNotice(fresh, result).takeIf { current() }
    } catch (failure: Exception) {
        if (!failure.groupAccessLost(roomQuery = true)) throw failure
        if (current()) onDenied(room)
        return null
    }
}

private suspend fun lookupNoticeRoom(
    profile: String,
    key: String,
    current: () -> Boolean,
    call: GroupRpc,
): HostedGroupRoom? {
    val rooms =
        listGroupRooms(profile) { method, params ->
            check(current())
            call(method, params).also { page ->
                check(current())
                require(!page.has("profile") || page.opt("profile") == profile)
                for (row in groupObjects(page.getJSONArray("rooms"))) {
                    require(!row.has("profile") || row.opt("profile") == profile)
                }
            }
        }
    return rooms.singleOrNull { it.key == key }
}

private fun HostedGroupRoom.noticeMembers() = members.map { Triple(it.id, it.profile, it.targetKind) }.toSet()

/** The background worker kept no body. Resolve the exact event on demand only.
 * Older receipts have no sequence. Search one recent page, never the whole room. */
private suspend fun TaskResult.readNoticeEvent(
    room: HostedGroupRoom,
    latest: Long?,
    call: GroupRpc,
): TaskResult? {
    if (latest == null || latest <= 0 || groupSequence != null && groupSequence !in 1L..latest) return null
    val after = groupSequence?.minus(1) ?: (latest - 100).coerceAtLeast(0)
    val limit = if (groupSequence == null) 100 else 1
    val params = JSONObject().put("room_id", room.id).put("since_seq", after).put("limit", limit)
    val page = call("groups.log", params)
    val rows = page.getJSONArray("events")
    if (rows.length() > limit) return null
    val receipt = page.relayGroupPage(room, after, 0).results.singleOrNull { it.key == key } ?: return null
    if (receipt.occurred != occurred || receipt.failed != failed || receipt.eventId != eventId) return null
    val row = groupObjects(rows).singleOrNull { it.nativeText("event_id") == eventId } ?: return null
    val event = groupEvent(room, row) ?: return null
    val body = event.resultBody().takeIf(String::isNotBlank) ?: return null
    return copy(source = source.copy(title = "${room.name} · ${event.author}"), body = body)
}
