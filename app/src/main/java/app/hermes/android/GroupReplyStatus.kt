package app.hermes.android

import org.json.JSONObject

/** Used for the text next to the group activity indicator. Both represent a working member. */
internal enum class GroupReplyStatus { Replying, UsingTool }

/** Only a consistent foreground read can name responders. Never infer a speaker from old log events. */
internal fun groupReplies(
    room: HostedGroupRoom,
    history: HostedGroupHistory,
    driver: JSONObject?,
): Map<String, GroupReplyStatus>? {
    if (!history.working || history.warmOnly) return emptyMap()
    if (!history.snapshotConsistent || history.hasMore || history.needsBackfill || driver?.opt("working") != true) return null
    if (driver.has("room_id") && driver.opt("room_id") != room.id) return null
    val rows = driver.optJSONArray("member_activity") ?: return null
    if (rows.length() == 0) return null
    val roster = room.members.mapTo(mutableSetOf()) { it.id }
    if (roster.size != room.members.size || roster.any(String::isBlank)) return null
    if (driver.has("pending_actions") && driver.optJSONArray("pending_actions")?.length() != history.actions.size) return null
    if (history.actions.any { it.memberId !in roster }) return null

    val states = mutableMapOf<String, String>()
    val running = mutableMapOf<String, GroupReplyStatus>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: return null
        if (row.has("room_id") && row.opt("room_id") != room.id) return null
        val id = row.opt("member_id") as? String ?: return null
        val status = row.opt("status") as? String ?: return null
        if (id !in roster || status !in setOf("running", "queued", "stopping")) return null
        val previous = states.put(id, status)
        if (previous != null && previous != status) return null
        if (status == "running") {
            if ((row.opt("tool") as? String).isNullOrBlank()) {
                running.putIfAbsent(id, GroupReplyStatus.Replying)
            } else {
                running[id] = GroupReplyStatus.UsingTool
            }
        }
    }
    for (action in history.actions) running.remove(action.memberId)
    return running
}
