package app.hermes.android

import org.json.JSONObject

// Old builds recorded a quiet hand-off as a completed reply, including in offline snapshots.
internal const val LEGACY_PASS_NOTICE = "成员已完成，本次没有发言"

internal val HostedGroupEvent.silent: Boolean
    get() = kind == "turn.settled" || kind == "authority.lost" || notice && text == LEGACY_PASS_NOTICE

internal fun groupAssignment(
    room: HostedGroupRoom,
    data: JSONObject,
): String? {
    fun name(id: String): String = room.members.firstOrNull { it.id == id }?.label?.ifBlank { null } ?: id

    val lead = groupText(data, "lead_member_id").takeIf(String::isNotBlank)?.let(::name) ?: return null
    if (data.opt("fallback") == true) return "$lead 亲自处理"
    val ids = data.optJSONArray("member_ids") ?: return null
    val chosen = (0 until ids.length()).mapNotNull { (ids.opt(it) as? String)?.takeIf(String::isNotBlank) }.distinct()
    if (chosen.isEmpty()) return null
    return "$lead 把这条交给了 " + chosen.joinToString("、", transform = ::name)
}

private val terminalTurns = setOf("turn.settled", "turn.failed", "turn.cancelled", "turn.deferred")

/** Match the Desktop transcript. An @mention alone is not proof of a handoff. */
internal fun groupHandoffs(
    events: List<HostedGroupEvent>,
    members: List<HostedGroupMember>,
): Map<Long, String> {
    val lastTurn = mutableMapOf<Pair<String, String>, Long>()
    for (event in events) {
        if (event.memberId.isBlank() || event.kind !in terminalTurns) continue
        lastTurn[event.memberId to event.discussionId] = event.seq
        lastTurn[event.memberId to ""] = event.seq
    }
    if (lastTurn.isEmpty()) return emptyMap()
    val patterns =
        members.filter { it.handle.isNotBlank() }.associateWith { member ->
            Regex("(^|[^A-Za-z0-9_@])@" + Regex.escape(member.handle) + "(?![A-Za-z0-9_-])", RegexOption.IGNORE_CASE)
        }
    return buildMap {
        for (event in events) {
            if (!event.memberReply || event.kind != "message.member" || '@' !in event.text) continue
            val names =
                patterns.mapNotNull { (member, pattern) ->
                    val end = lastTurn[member.id to event.discussionId]
                    if (end == null || end <= event.seq || member.id == event.memberId || !pattern.containsMatchIn(event.text)) {
                        null
                    } else {
                        member.label.ifBlank { member.handle }
                    }
                }
            if (names.isNotEmpty()) put(event.seq, event.author + " 请 " + names.joinToString("、") + " 接手")
        }
    }
}
