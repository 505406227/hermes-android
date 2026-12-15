package app.hermes.android

import org.json.JSONObject

/** A link into an authorized room. Never store a second copy of a member's message. */
internal data class GroupFollowUp(
    val roomKey: String,
    val seq: Long,
    val eventId: String,
    val threadId: String,
) {
    fun resolve(
        room: HostedGroupRoom,
        history: HostedGroupHistory,
    ): HostedGroupEvent? {
        if (!room.created || room.key != roomKey || seq <= 0 || eventId.isBlank() || threadId.isBlank()) return null
        val row = history.events.singleOrNull { it.seq == seq || it.id == eventId } ?: return null
        return row.takeIf { it.seq == seq && it.id == eventId && it.threadId == threadId && it.canFollowUp }
    }

    fun saved(): String =
        JSONObject()
            .put("room", roomKey)
            .put("seq", seq)
            .put("event", eventId)
            .put("thread", threadId)
            .toString()

    companion object {
        fun select(
            room: HostedGroupRoom,
            event: HostedGroupEvent,
        ): GroupFollowUp {
            require(room.created && event.canFollowUp)
            return GroupFollowUp(room.key, event.seq, event.id, event.threadId)
        }

        // Corrupt metadata must not turn a reply into a new assignment. Keep it removable.
        fun read(raw: String): GroupFollowUp =
            runCatching {
                val data = JSONObject(raw)
                GroupFollowUp(groupText(data, "room"), data.nativeInteger("seq") ?: 0L, groupText(data, "event"), groupText(data, "thread"))
            }.getOrElse { GroupFollowUp("", 0, "", "") }
    }
}

internal val HostedGroupEvent.canFollowUp: Boolean
    get() = !notice && (mine || memberReply) && seq > 0 && id.isNotBlank() && threadId.isNotBlank()

/** The wire identifies a topic, never a specific reply inside it. Only link a proven first message. */
internal fun List<HostedGroupEvent>.groupTopicOrigins(): Map<String, HostedGroupEvent> =
    asSequence()
        .filter { it.mine && it.canFollowUp }
        .groupBy { it.threadId }
        .mapNotNull { (thread, users) ->
            val first = users.first()
            if (users.size > 1 && first.id == groupServerEventId(thread)) thread to first else null
        }.toMap()

private fun JSONObject.manifest(): List<HostedGroupFile> =
    if (has("attachments")) groupObjects(getJSONArray("attachments")).map(::groupFile) else emptyList()

/** Some older gateways only acknowledge IDs. An expanded receipt must agree with the sent payload. */
internal fun HostedGroupIntent.confirms(event: JSONObject): Boolean {
    if (groupText(event, "room_id") != roomId || groupText(event, "event_id") != groupServerEventId(id)) return false
    if (event.has("kind") && groupText(event, "kind") != "message.user") return false
    if (event.has("actor") && event.optJSONObject("actor")?.opt("kind") != "user") return false
    if (!event.has("payload")) return true
    val body = event.optJSONObject("payload") ?: return false
    return runCatching {
        body.opt("thread_id") == threadId &&
            body.opt("text") == text.trim() &&
            body.manifest() == JSONObject(requireNotNull(payload)).manifest()
    }.getOrDefault(false)
}

internal fun HostedGroupIntent.confirmedIn(rows: List<HostedGroupEvent>): Boolean {
    val expected = groupServerEventId(id)
    val event = rows.singleOrNull { it.id == expected } ?: return false
    return event.mine &&
        !event.notice &&
        event.threadId == threadId &&
        event.text == text.trim() &&
        runCatching { event.files == JSONObject(requireNotNull(payload)).manifest() }.getOrDefault(false)
}
