package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

internal typealias GroupRpc = suspend (String, JSONObject) -> JSONObject

internal data class HostedGroupMember(
    val profile: String,
    val id: String = profile,
    val handle: String = profile,
    val label: String = profile,
    val targetKind: String = "local",
    val pin: GroupPeerPin? = null,
    val hasDisplayName: Boolean = true,
) {
    val isLocal: Boolean
        get() = targetKind == "local" && nativeProfileName.matches(profile)

    val isRemote: Boolean
        get() = targetKind == "peer"

    fun wire(): JSONObject {
        val kind =
            when (targetKind.trim()) {
                "local" -> "local"
                "peer" -> "peer"
                else -> "unknown"
            }
        val target =
            JSONObject().put("kind", kind).apply {
                if (kind == "local" || profile.isNotBlank()) {
                    put("profile", profile)
                }
                if (kind == "peer" && pin != null) {
                    put("peer_id", pin.peer)
                    put("installation_id", pin.installation)
                    put("capability_digest", pin.digest)
                }
            }
        return JSONObject()
            .put("member_id", id)
            .put("profile", profile)
            .put("handle", handle)
            .apply { if (hasDisplayName) put("display_name", label) }
            .put("target", target)
    }
}

internal data class HostedGroupRoom(
    val profile: String,
    val id: String,
    val name: String,
    val members: List<HostedGroupMember>,
    val created: Boolean,
    val updatedAt: Long,
    val needsAction: Boolean = false,
    val workroom: Boolean = false,
    val revision: Long? = null,
    val context: HostedGroupRoomContext = HostedGroupRoomContext(),
    val hasPeerOrUnknownMembers: Boolean = false,
    val contextLoaded: Boolean = false,
    val authorityGateway: String? = null,
    val authorityEpoch: Long? = null,
) {
    val key: String get() = "group:${profile.length}:$profile:$id"

    fun createParams(): JSONObject {
        require(members.any { it.isLocal } && members.all { it.isLocal || it.isRemote && it.pin != null }) {
            "请核对群主与对端成员的身份"
        }
        return JSONObject()
            .put("room_id", id)
            .put("name", name)
            .put("members", JSONArray(members.map { it.wire() }))
    }

    fun saved(): JSONObject =
        JSONObject()
            .put("room_id", id)
            .put("name", name)
            .put("members", JSONArray(members.map { it.wire() }))
            .put("profile", profile)
            .put("created", created)
            .put("updated_at", updatedAt / 1000.0)
            .put("needs_action", needsAction)
            .put("workroom", workroom)
            .put("context_loaded", contextLoaded)
            .apply {
                revision?.let { put("revision", it) }
                authorityGateway?.let { put("authority_gateway_id", it) }
                authorityEpoch?.let { put("authority_epoch", it) }
                if (contextLoaded) {
                    put(
                        "context",
                        JSONObject()
                            .put("purpose", context.purpose)
                            .put("notes", context.notes)
                            .apply {
                                context.routing?.let { put("routing", it) }
                                put("lead_member_id", context.leadMemberId.orEmpty())
                            },
                    )
                }
                if (context.routingModes.isNotEmpty()) put("routing_modes", JSONArray(context.routingModes))
            }
}

internal fun groupText(
    obj: JSONObject,
    key: String,
) = obj.opt(key) as? String ?: ""

internal fun groupObjects(array: JSONArray?): List<JSONObject> =
    if (array == null) emptyList() else List(array.length()) { array.getJSONObject(it) }

internal fun readGroupPeerRoutes(driver: JSONObject?): List<Pair<String, String>> {
    if (driver == null) return emptyList()
    val raw = driver.opt("peer_routes") ?: return emptyList()
    return when (raw) {
        is JSONObject ->
            buildList {
                for (memberId in raw.keys()) {
                    val cleanId = memberId.trim().takeIf { it.isNotEmpty() && '/' !in it && '\\' !in it } ?: continue
                    val value = raw.opt(memberId)
                    val status =
                        when (value) {
                            is String -> value.trim()
                            is JSONObject ->
                                (value.opt("status") as? String)?.trim()
                                    ?: (value.opt("state") as? String)?.trim()
                                    ?: ""
                            else -> ""
                        }
                    val safeStatus = sanitizeFreeTextHostPaths(status).ifBlank { "unknown" }.take(64)
                    add(cleanId to safeStatus)
                }
            }
        is JSONArray ->
            buildList {
                for (index in 0 until raw.length()) {
                    val row = raw.optJSONObject(index) ?: continue
                    val memberId =
                        (row.opt("member_id") as? String)?.trim()?.takeIf { it.isNotEmpty() && '/' !in it && '\\' !in it }
                            ?: continue
                    val rawStatus =
                        (row.opt("status") as? String)?.trim()
                            ?: (row.opt("state") as? String)?.trim()
                            ?: ""
                    val safeStatus = sanitizeFreeTextHostPaths(rawStatus).ifBlank { "unknown" }.take(64)
                    add(memberId to safeStatus)
                }
            }
        else -> emptyList()
    }
}

internal fun readGroupRoom(
    profile: String,
    data: JSONObject,
): HostedGroupRoom {
    val id = data.getString("room_id")
    val name = data.getString("name")
    require(id.isNotBlank() && name.isNotBlank()) { "群聊记录不完整" }
    var hasPeerOrUnknown = false
    val members =
        groupObjects(data.optJSONArray("members")).map { row ->
            val handle = row.getString("handle")
            val memberProfile = groupText(row, "profile")
            val target = row.optJSONObject("target")
            val targetKind =
                if (target != null) {
                    val kind = groupText(target, "kind").trim()
                    val targetProfile = groupText(target, "profile")
                    if (kind == "local" && targetProfile == memberProfile && nativeProfileName.matches(memberProfile)) {
                        "local"
                    } else {
                        hasPeerOrUnknown = true
                        if (kind == "peer" || row.opt("remote") == true) "peer" else "unknown"
                    }
                } else if (row.opt("remote") == true) {
                    hasPeerOrUnknown = true
                    "peer"
                } else {
                    hasPeerOrUnknown = true
                    "unknown"
                }
            if (!nativeProfileName.matches(memberProfile)) hasPeerOrUnknown = true
            HostedGroupMember(
                profile = memberProfile,
                id = row.getString("member_id"),
                handle = handle,
                label = groupText(row, "display_name").ifBlank { handle },
                targetKind = targetKind,
                pin = target?.takeIf { targetKind == "peer" }?.let { groupPeerPin(it, memberProfile) },
                hasDisplayName = groupText(row, "display_name").isNotBlank(),
            )
        }
    val revision =
        when {
            data.has("revision") && !data.isNull("revision") -> data.nativeInteger("revision")?.takeIf { it >= 0L }
            data.has("room_revision") && !data.isNull("room_revision") -> data.nativeInteger("room_revision")?.takeIf { it >= 0L }
            else -> null
        }
    val nestedContext = data.optJSONObject("context")
    val routingModes = readRoutingModes(nestedContext, data)
    val (context, contextLoaded) = readRoomContextObject(nestedContext, data, routingModes)
    return HostedGroupRoom(
        profile = profile,
        id = id,
        name = name,
        members = members,
        created = data.optBoolean("created", true),
        updatedAt = (data.optDouble("updated_at", 0.0) * 1000).toLong(),
        needsAction = data.optBoolean("needs_action"),
        workroom = data.opt("workroom") == true,
        revision = revision,
        context = context,
        hasPeerOrUnknownMembers = hasPeerOrUnknown,
        contextLoaded = contextLoaded,
        authorityGateway = data.peerInstallation(),
        authorityEpoch = data.nativeInteger("authority_epoch")?.takeIf { it > 0L },
    )
}

internal fun readGroupStateRoom(
    profile: String,
    snapshot: JSONObject,
): HostedGroupRoom {
    val roomState = snapshot.getJSONObject("room")
    val parsedRoom = readGroupRoom(profile, roomState)
    val driver = snapshot.optJSONObject("driver_status")
    val rootContext = snapshot.optJSONObject("context")
    val roomContext = roomState.optJSONObject("context")
    val routingModes = readRoutingModes(driver, snapshot, rootContext, roomContext, roomState)
    val (context, contextLoaded) =
        when {
            rootContext != null -> readRoomContextObject(rootContext, null, routingModes)
            roomContext != null -> readRoomContextObject(roomContext, null, routingModes)
            parsedRoom.contextLoaded -> parsedRoom.context.copy(routingModes = routingModes) to true
            else -> parsedRoom.context.copy(routingModes = routingModes) to false
        }
    return parsedRoom.copy(
        context = context,
        contextLoaded = contextLoaded,
    )
}

private fun readRoutingModes(vararg sources: JSONObject?): List<String> {
    for (source in sources) {
        val raw = source?.optJSONArray("routing_modes") ?: continue
        val modes =
            (0 until raw.length())
                .mapNotNull { (raw.opt(it) as? String)?.trim()?.takeIf(String::isNotEmpty) }
                .distinct()
        if (modes.isNotEmpty()) return modes
    }
    return emptyList()
}

private fun readRoomContextObject(
    contextObj: JSONObject?,
    legacyRoomObj: JSONObject?,
    routingModes: List<String>,
): Pair<HostedGroupRoomContext, Boolean> {
    if (contextObj != null) {
        val purposeRaw = contextObj.opt("purpose")
        val notesRaw = contextObj.opt("notes")
        val complete = purposeRaw is String && notesRaw is String && legacyRoomObj?.opt("context_loaded") != false
        val context =
            HostedGroupRoomContext(
                purpose = purposeRaw as? String ?: "",
                notes = notesRaw as? String ?: "",
                routing = groupText(contextObj, "routing").trim().ifBlank { null },
                leadMemberId = groupText(contextObj, "lead_member_id").trim().ifBlank { null },
                routingModes = routingModes,
            )
        return context to complete
    }
    if (legacyRoomObj != null) {
        val purposeRaw = legacyRoomObj.opt("purpose")
        val notesRaw = legacyRoomObj.opt("notes")
        val explicitLoaded = legacyRoomObj.opt("context_loaded") as? Boolean
        val loaded = explicitLoaded != false && purposeRaw is String && notesRaw is String
        val context =
            HostedGroupRoomContext(
                purpose = purposeRaw as? String ?: "",
                notes = notesRaw as? String ?: "",
                routing = groupText(legacyRoomObj, "routing").trim().ifBlank { null },
                leadMemberId = groupText(legacyRoomObj, "lead_member_id").trim().ifBlank { null },
                routingModes = routingModes,
            )
        return context to loaded
    }
    return HostedGroupRoomContext(routingModes = routingModes) to false
}

internal fun groupDraft(
    profile: String,
    selected: List<String>,
    existing: HostedGroupRoom?,
    labels: Map<String, String> = emptyMap(),
    peers: List<GroupPeerChoice> = emptyList(),
): HostedGroupRoom {
    require(
        selected.isNotEmpty() &&
            selected.size + peers.size in 2..6 &&
            selected.none(String::isBlank) &&
            selected.distinctBy { it.lowercase() }.size == selected.size,
    ) {
        "请选择 2 至 6 位不同的 Bot"
    }
    val used = mutableSetOf("all", "everyone")
    val members =
        selected.map { name ->
            var handle = name
            while (!used.add(handle.lowercase())) handle = "bot-$handle"
            val existingLabel = existing?.members?.firstOrNull { it.isLocal && it.profile == name }?.label
            val label = labels[name]?.trim().orEmpty().ifBlank { existingLabel ?: name }
            val end = label.offsetByCodePoints(0, minOf(200, label.codePointCount(0, label.length)))
            HostedGroupMember(name, handle = handle, label = label.substring(0, end))
        }
    val remote = groupPeerMembers(members, peers)
    val keep = existing?.takeIf { !it.created && it.profile == profile }
    return HostedGroupRoom(
        profile,
        keep?.id ?: UUID.randomUUID().toString(),
        "群聊 · ${members.size + remote.size} 位 Bot",
        members + remote,
        false,
        0,
        hasPeerOrUnknownMembers = remote.isNotEmpty(),
    )
}

internal fun groupServerEventId(id: String): String {
    val hash = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
    return "user:" + hash.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

internal data class HostedGroupFile(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    val kind: String,
) {
    fun wire(): JSONObject =
        JSONObject()
            .put("attachment_id", id)
            .put("kind", kind)
            .put("name", name)
            .put("mime", mime)
            .put("size", size)
}

internal fun groupFile(row: JSONObject) =
    HostedGroupFile(
        row.getString("attachment_id"),
        row.getString("name"),
        row.getString("mime"),
        row.getLong("size"),
        row.getString("kind"),
    )

internal data class HostedGroupEvent(
    val seq: Long,
    val id: String,
    val memberId: String,
    val author: String,
    val text: String,
    val mine: Boolean,
    val threadId: String,
    val files: List<HostedGroupFile>,
    val notice: Boolean = false,
    val memberReply: Boolean = false,
    val taskId: String = "",
    val boundedDiscussionEventId: String? = null,
    val scheduled: Boolean = false,
    val excerptOnly: Boolean = false,
    val kind: String = "",
    val discussionId: String = "",
    internal val sourceOwner: String? = null,
)

/** Hermes uses a user actor for scheduler delivery. Only the actor ID carries the distinction. */
internal fun scheduledGroupLabel(actorId: String): String? =
    when {
        actorId.startsWith("cron-notice:") -> "定时通知"
        actorId.startsWith("cron:") -> "定时投递"
        else -> null
    }

internal fun groupEvent(
    room: HostedGroupRoom,
    row: JSONObject,
): HostedGroupEvent? {
    require(row.getString("room_id") == room.id) { "收到其他群的消息" }
    val kind = row.getString("kind")
    val data = row.getJSONObject("payload")
    val message = kind in setOf("message", "message.user", "message.member")
    val boundedDiscussionId =
        if (kind == "room.activity" && groupText(data, "status") == "bounded") {
            // Only use the real discussion_event_id from bounded activity payload; never guess from row event_id.
            groupText(data, "discussion_event_id").ifBlank { null }
        } else {
            null
        }
    val text =
        when (kind) {
            "message", "message.user", "message.member" -> groupText(data, "text").ifEmpty { groupText(data, "content") }
            "member.unavailable" -> "成员暂时不可用"
            "turn.failed" -> "成员回复失败"
            "room.assignment" -> groupAssignment(room, data) ?: return null
            "turn.settled" -> ""
            "turn.deferred" -> "成员稍后回复"
            "turn.cancelled", "room.stop_requested" -> "讨论已停止"
            "authority.lost" -> ""
            "room.disbanded" -> "群聊已解散"
            "room.activity" -> if (groupText(data, "status") == "bounded") "本轮讨论已达到上限" else return null
            else -> return null
        }
    val actor = row.optJSONObject("actor") ?: JSONObject()
    val who = if (message) groupText(actor, "id") else groupText(data, "member_id")
    val user = groupText(actor, "kind") == "user"
    val delivery = if (user && message) scheduledGroupLabel(who) else null
    val mine = user && delivery == null
    val member = room.members.find { it.id == who }
    val label = if (message) groupText(actor, "display_name") else ""
    val author =
        when {
            delivery != null -> listOf(delivery, label).filter { it.isNotBlank() }.joinToString(" · ")
            mine -> "你"
            else -> label.ifBlank { member?.label ?: who }
        }
    return HostedGroupEvent(
        seq = row.getLong("seq"),
        id = row.getString("event_id"),
        memberId = who,
        author = author,
        text = text,
        mine = mine,
        threadId = groupText(data, "thread_id"),
        files = groupObjects(data.optJSONArray("attachments")).map(::groupFile),
        notice = !message,
        memberReply = kind in setOf("message", "message.member") && groupText(actor, "kind") == "member" && member != null,
        taskId = groupText(data, "task_id").takeIf { !message || (member != null && groupText(data, "member_id") == who) }.orEmpty(),
        boundedDiscussionEventId = boundedDiscussionId,
        scheduled = delivery != null,
        kind = kind,
        discussionId = groupText(data, "discussion_event_id"),
    )
}

internal data class HostedGroupAction(
    val kind: String,
    val memberId: String,
    val taskId: String,
    val generation: Int,
    val requestId: String,
    val approval: ApprovalInfo?,
) {
    val method: String
        get() =
            when (kind) {
                "approval" -> "groups.approve"
                "retry" -> "groups.retry"
                "discard" -> "groups.discard"
                else -> error("此操作不受支持")
            }

    fun params(roomId: String) =
        JSONObject()
            .put("room_id", roomId)
            .put("member_id", memberId)
            .put("task_id", taskId)
            .put("execution_generation", generation)
}

internal fun groupAction(row: JSONObject): HostedGroupAction {
    val requestId = groupText(row, "request_id")
    val rawApproval = row.optJSONObject("approval")?.let { nativeApproval(it) }?.takeIf { it.requestId == requestId }
    // P0-1 hard intersection: hosted group approvals only support once / deny (or deny-only if edit preview unavailable).
    val safeApproval =
        rawApproval?.let { info ->
            info.copy(choices = info.choices.filter { it in groupApprovalChoices })
        }
    val generation =
        requireNotNull(row.nativeInteger("execution_generation")?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }) {
            "群待办执行代数无效"
        }.toInt()
    return HostedGroupAction(
        row.getString("kind"),
        row.getString("member_id"),
        row.getString("task_id"),
        generation,
        requestId,
        safeApproval,
    )
}
