package app.hermes.android

import org.json.JSONObject

internal class RelayGroupPage(
    val results: List<TaskResult>,
    val cursor: Long,
    val more: Boolean,
)

private fun JSONObject.checkRoomProfile(profile: String) {
    require(!has("profile") || opt("profile") == profile)
}

/** Parse only event identity, author class, timestamp and outcome. Background
 * discovery must not copy text, attachments, names or prompts to the inbox. */
internal fun JSONObject.relayGroupPage(
    room: HostedGroupRoom,
    after: Long,
    since: Long,
): RelayGroupPage {
    checkRoomProfile(room.profile)
    val rows = getJSONArray("events")
    val through = requireNotNull(nativeInteger("cursor"))
    val latest = requireNotNull(nativeInteger("latest_seq"))
    val more = get("has_more") as Boolean
    require(rows.length() <= 100 && through >= after && latest >= through && more == (through < latest))
    val results = mutableListOf<TaskResult>()
    val events = mutableSetOf<String>()
    var cursor = after
    for (index in 0 until rows.length()) {
        val row = rows.getJSONObject(index)
        row.checkRoomProfile(room.profile)
        require(row.opt("room_id") == room.id && row.nativeInteger("seq") == cursor + 1)
        cursor++
        val id = row.nativeText("event_id")
        require(id.isNotBlank() && id.length <= 512 && events.add(id))
        val at = (row.get("created_at") as Number).toDouble()
        require(at.isFinite() && at > 0)
        val occurred = (at * 1000).toLong()
        if (occurred < since) continue
        val actor = row.getJSONObject("actor")
        val kind = row.nativeText("kind")
        val failed = kind == "turn.failed" && actor.opt("kind") == "gateway"
        val member =
            when {
                failed -> row.getJSONObject("payload").nativeText("member_id")
                kind in setOf("message.member", "message") && actor.opt("kind") == "member" -> actor.nativeText("id")
                else -> continue
            }
        if (member.isBlank() || room.members.singleOrNull { it.id == member } == null) continue
        val source = ResultSource(ResultKind.Group, room.profile, room.key, id, "群聊")
        val label = if (failed) "成员任务失败" else "成员任务已完成"
        results.add(TaskResult(source, occurred, label, "", eventId = id, failed = failed, groupSequence = cursor))
    }
    require(cursor == through && (!more || cursor > after))
    return RelayGroupPage(results, cursor, more)
}

/** The server lists only rooms visible to the authenticated subject. A
 * fresh groups.state additionally fences disbanding and membership changes.
 * Every committed cursor follows durable local receipts for the entire page. */
internal suspend fun discoverRelayGroups(
    profile: String,
    since: Long,
    pending: Set<String>,
    current: () -> Boolean,
    cursor: (String) -> Long?,
    advance: (String, Long) -> Unit,
    capture: (TaskResult) -> Boolean,
    call: GroupRpc,
): Set<String> {
    fun guard() = check(current())

    val lookup: GroupRpc = { method, params ->
        guard()
        call(method, params).also {
            guard()
            it.checkRoomProfile(profile)
        }
    }
    val methods = groupCapabilities(lookup)
    if (!methods.canHostGroups || !methods.allows("groups.state") || !methods.allows("groups.log")) return emptySet()
    val positions = mutableMapOf<String, Long>()
    val rooms =
        listGroupRooms(profile) { method, params ->
            lookup(method, params).also { page ->
                for (row in groupObjects(page.getJSONArray("rooms"))) {
                    row.checkRoomProfile(profile)
                    require(row.isNull("disbanded_at"))
                    val latest = requireNotNull(row.nativeInteger("latest_seq"))
                    require(latest >= 0 && positions.put(row.getString("room_id"), latest) == null)
                }
            }
        }
    val authorized = mutableSetOf<String>()
    for (room in rooms) {
        guard()
        val latest = positions.getValue(room.id)
        val known = cursor(room.key)
        if (known != null && known > latest) continue
        var from = known ?: if (room.updatedAt in 1 until since) latest else 0L
        if (from == latest && room.key !in pending) {
            if (known == null) advance(room.key, from)
            continue
        }
        try {
            val query = JSONObject().put("room_id", room.id)
            val state = lookup("groups.state", query)
            val row = state.getJSONObject("room")
            row.checkRoomProfile(profile)
            require(row.opt("room_id") == room.id)
            if (!row.isNull("disbanded_at")) continue
            val currentRoom = readGroupStateRoom(profile, state)
            if (!currentRoom.created || currentRoom.members.isEmpty() || currentRoom.updatedAt < room.updatedAt) continue
            val through = requireNotNull(row.nativeInteger("latest_seq"))
            if (through < latest) continue
            authorized.add(room.key)
            while (from < through) {
                val params = JSONObject().put("room_id", room.id).put("since_seq", from).put("limit", 100)
                val page = lookup("groups.log", params).relayGroupPage(currentRoom, from, since)
                require(page.cursor > from)
                for (result in page.results) {
                    guard()
                    check(capture(result))
                }
                guard()
                advance(room.key, page.cursor)
                from = page.cursor
                if (!page.more) break
            }
        } catch (failure: Exception) {
            if (!failure.groupAccessLost(roomQuery = true)) throw failure
            authorized.remove(room.key)
        }
    }
    guard()
    return authorized
}
