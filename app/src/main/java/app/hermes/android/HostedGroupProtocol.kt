package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.UUID

internal suspend fun listGroupRooms(
    profile: String,
    onRoom: (HostedGroupRoom) -> Unit = {},
    call: GroupRpc,
): List<HostedGroupRoom> {
    val rooms = linkedMapOf<String, HostedGroupRoom>()
    var offset = 0
    while (true) {
        val page = call("groups.list", JSONObject().put("offset", offset).put("limit", 100))
        require(!page.has("profile") || page.opt("profile") == profile)
        require(!page.has("has_more") || page.opt("has_more") == !page.isNull("next_offset"))
        for (row in groupObjects(page.getJSONArray("rooms"))) {
            require(!row.has("profile") || row.opt("profile") == profile)
            val room = readGroupRoom(profile, row)
            onRoom(room)
            rooms[room.id] = room
        }
        if (page.isNull("next_offset")) return rooms.values.toList()
        val next = requireNotNull(page.nativeInteger("next_offset")?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }) { "群聊分页游标无效" }.toInt()
        require(next > offset) { "群聊列表没有继续向后翻页" }
        offset = next
    }
}

/** Group replies may contain protocol details, server paths or raw exception messages. */
internal fun Throwable.groupActionNotice(fallback: String): String =
    when {
        this is CancellationException -> throw this
        this is ApiException && httpCode == 401 -> "请重新登录"
        this is Exception && groupAccessLost(roomQuery = true) -> GROUP_ACCESS_LOST
        this is ApiException && httpCode == 409 -> "群信息已变化，请重新打开"
        message == "群聊状态已变更，请刷新核对" -> "群信息已变化，请重新打开"
        message == "群聊已不可访问" -> GROUP_ACCESS_LOST
        else -> fallback
    }

/** A reply for a different Bot fails the read but says nothing about access to the original room. */
internal fun Exception.groupAccessLost(roomQuery: Boolean = false): Boolean =
    when (this) {
        is NativeGatewayRpcException -> reason == "permission_denied" || (roomQuery && reason == "not_found")
        is ApiException -> httpCode == 403
        else -> false
    }

internal enum class GroupRemoval { Hidden, Confirmed }

/** Hermes 1.0.8 reports invalid_params for a disbanded room. The error alone proves nothing. */
internal suspend fun confirmGroupRemoval(
    room: HostedGroupRoom,
    includeDisbanded: Boolean,
    current: () -> Boolean,
    call: GroupRpc,
): GroupRemoval? {
    suspend fun query(
        method: String,
        params: JSONObject,
    ): JSONObject {
        currentCoroutineContext().ensureActive()
        check(current())
        val reply = call(method, params)
        currentCoroutineContext().ensureActive()
        check(current())
        return reply
    }

    try {
        if (includeDisbanded) {
            val state =
                try {
                    query("groups.state", JSONObject().put("room_id", room.id).put("include_disbanded", true))
                } catch (failure: NativeGatewayRpcException) {
                    if (failure.reason !in setOf("invalid_params", "not_found", "permission_denied")) throw failure
                    null
                }
            if (state != null) {
                val row = state.getJSONObject("room")
                if (row.opt("room_id") != room.id || listOf(state, row).any { it.has("profile") && it.opt("profile") != room.profile }) {
                    return null
                }
                val updated = (row.opt("updated_at") as? Number)?.toDouble() ?: return null
                val revision = row.nativeInteger("revision") ?: return null
                if (!updated.isFinite() || (updated * 1000).toLong() < room.updatedAt || revision < (room.revision ?: 0L)) return null
                if (!row.isNull("disbanded_at")) {
                    val ended = (row.opt("disbanded_at") as? Number)?.toDouble() ?: return null
                    if (!ended.isFinite() || ended <= 0 || (ended * 1000).toLong() < room.updatedAt || ended > updated) return null
                    return GroupRemoval.Confirmed
                }
            }
        }
        // A complete active listing may hide this one room. Its absence cannot justify erasing saved data.
        val visible = listGroupRooms(room.profile, call = ::query)
        return GroupRemoval.Hidden.takeIf { visible.none { it.key == room.key } }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (failure is ApiException && failure.httpCode == 401) throw failure
        return null
    }
}

internal data class GroupCapabilitiesSnapshot(
    val driver: Boolean,
    val methods: Set<String>,
    val seats: List<String>,
    val roomLink: GroupPeerLinkStatus = GroupPeerLinkStatus(),
) {
    fun allows(method: String): Boolean = driver && method in methods

    val canHostGroups: Boolean
        get() = driver && "groups.list" in methods

    val supportsCreation: Boolean
        get() = allows("groups.create") && allows("groups.send")

    val canCreateGroup: Boolean
        get() = supportsCreation && seats.size >= 2

    val hostUnsupportedReason: String?
        get() =
            when {
                !supportsCreation -> SECONDARY_BOT_MEMBER_ONLY_NOTICE
                seats.isEmpty() -> "尚无可邀请的 Bot"
                seats.size == 1 -> "还需 1 位 Bot 才能建群"
                else -> null
            }

    val manage: HostedGroupManageCapabilities
        get() =
            HostedGroupManageCapabilities(
                canRename = allows("groups.rename"),
                canStop = allows("groups.stop"),
                canDisband = allows("groups.disband"),
                canUpdateMembers = allows("groups.members.update"),
                canEditContext = allows("groups.context"),
                canContinue = allows("groups.continue"),
            )
}

internal suspend fun groupCapabilities(call: GroupRpc): GroupCapabilitiesSnapshot {
    val reply = call("groups.capabilities", JSONObject())
    val driver = reply.opt("driver") as? Boolean ?: error("群聊服务状态无效")

    fun strings(key: String): List<String> {
        val array = reply.optJSONArray(key) ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.opt(it) as? String }
    }
    val methods = strings("methods").toSet()
    val seats =
        if (driver && "groups.create" in methods && "groups.send" in methods) {
            strings("seatable_profiles").filter(nativeProfileName::matches).distinct()
        } else {
            emptyList()
        }
    val roomLinkObj = reply.optJSONObject("room_link")
    val roomLink =
        if (roomLinkObj != null) {
            GroupPeerLinkStatus(
                enabled = roomLinkObj.opt("enabled") == true,
                profile = (roomLinkObj.opt("profile") as? String)?.trim()?.takeIf(nativeProfileName::matches),
                reason = (roomLinkObj.opt("reason") as? String)?.let(::sanitizeFreeTextHostPaths)?.takeIf { it.isNotEmpty() }?.take(160),
                peerRoutes = emptyList(),
            )
        } else {
            GroupPeerLinkStatus()
        }
    return GroupCapabilitiesSnapshot(driver, methods, seats, roomLink)
}

internal data class GroupPeerLinkResult(
    val roomId: String,
    val peerOriginKey: String,
    val peerProfile: String,
    val memberId: String,
    val revocationHandle: String,
)

private data class PeerGrantRevocationRecord(
    val roomId: String,
    val memberId: String?,
    val grantId: String?,
) {
    override fun toString(): String = "PeerGrantRevocationRecord(redacted)"
}

/**
 * Keeps opaque revocation handles in memory ONLY (never persists or exposes raw `grant` secrets).
 */
internal class PeerGrantVault {
    private val lock = Any()
    private val handles = LinkedHashMap<String, PeerGrantRevocationRecord>()

    internal fun register(
        roomId: String,
        memberId: String?,
        grantId: String?,
    ): String {
        val handle = "peer-" + UUID.randomUUID().toString()
        synchronized(lock) {
            if (handles.size >= 128) {
                val first = handles.keys.firstOrNull()
                if (first != null) handles.remove(first)
            }
            handles[handle] = PeerGrantRevocationRecord(roomId = roomId, memberId = memberId, grantId = grantId)
        }
        return handle
    }

    internal fun resolve(
        handle: String,
        expectedRoomId: String,
    ): Pair<String?, String?>? =
        synchronized(lock) {
            val rec = handles[handle] ?: return@synchronized null
            if (rec.roomId != expectedRoomId) null else rec.memberId to rec.grantId
        }

    internal fun remove(handle: String) {
        synchronized(lock) { handles.remove(handle) }
    }

    fun clear() {
        synchronized(lock) { handles.clear() }
    }

    override fun toString(): String = "PeerGrantVault(redacted)"
}

/**
 * In-memory same-device cross-machine group pairing (`groups.peer.invite` -> `groups.peer.register`):
 * - Strictly requires `peerOrigin` to be an already-saved HTTPS server in `savedServers`.
 * - Never returns, logs, persists, or surfaces the raw `grant` token anywhere outside the local call stack.
 */
internal suspend fun linkPeerGroupRoom(
    room: HostedGroupRoom,
    hostCall: GroupRpc,
    peerOrigin: HttpUrl,
    peerProfile: String,
    peerCall: GroupRpc,
    savedServers: List<DashboardServer>,
    hostOrigin: HttpUrl? = null,
    vault: PeerGrantVault? = null,
    handle: String = peerProfile,
    displayName: String = peerProfile,
): GroupPeerLinkResult {
    val cleanPeerProfile = peerProfile.trim()
    require(nativeProfileName.matches(cleanPeerProfile)) { "远端 Bot 名称无效" }
    val validPeer =
        (parseDashboardServer(peerOrigin.toString()) as? DashboardServerInput.Valid)?.server
            ?: throw IllegalArgumentException("跨机群聊仅支持已保存的 HTTPS 服务器地址")
    val savedKeys = savedServers.mapTo(HashSet()) { it.originKey }
    require(validPeer.originKey in savedKeys) { "目标服务器不在本机已保存的 HTTPS 列表中，无法配对" }
    if (hostOrigin != null) {
        val validHostOrigin =
            (parseDashboardServer(hostOrigin.toString()) as? DashboardServerInput.Valid)?.server?.originKey
                ?: hostOrigin.toString()
        require(validHostOrigin != validPeer.originKey) { "请选择另一台已保存的服务器进行跨机配对" }
    }
    val cleanHandle = handle.trim().ifBlank { cleanPeerProfile }.take(128)
    val cleanDisplay = displayName.trim().ifBlank { cleanPeerProfile }.take(200)
    val inviteReply =
        peerCall(
            "groups.peer.invite",
            JSONObject()
                .put("room_id", room.id)
                .put("target_profile", cleanPeerProfile)
                .put("handle", cleanHandle)
                .put("display_name", cleanDisplay)
                .put("expires_in_seconds", 120),
        )
    val rawGrant =
        (inviteReply.opt("grant") as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 4096 }
            ?: error("远端服务器未返回有效的跨机授权凭证")
    val grantId = (inviteReply.opt("grant_id") as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 }
    val registerReply =
        try {
            hostCall(
                "groups.peer.register",
                JSONObject()
                    .put("room_id", room.id)
                    .put("target_url", validPeer.originKey)
                    .put("grant", rawGrant)
                    .put("handle", cleanHandle)
                    .put("display_name", cleanDisplay),
            )
        } catch (failure: Throwable) {
            if (grantId != null) {
                runCatching {
                    withContext(NonCancellable) {
                        peerCall(
                            "groups.peer.revoke",
                            JSONObject()
                                .put("room_id", room.id)
                                .put("grant_id", grantId),
                        )
                    }
                }
            }
            throw failure
        }
    val memberId =
        (registerReply.opt("member_id") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (inviteReply.opt("member_id") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: "peer-$cleanPeerProfile"
    val resolvedGrantId =
        (registerReply.opt("grant_id") as? String)?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 }
            ?: grantId
    val revocationHandle = vault?.register(room.id, memberId, resolvedGrantId) ?: "peer-${UUID.randomUUID()}"
    return GroupPeerLinkResult(
        roomId = room.id,
        peerOriginKey = validPeer.originKey,
        peerProfile = cleanPeerProfile,
        memberId = memberId,
        revocationHandle = revocationHandle,
    )
}

internal suspend fun revokePeerGroupMember(
    room: HostedGroupRoom,
    hostCall: GroupRpc,
    confirmed: Boolean,
    memberId: String? = null,
    revocationHandle: String? = null,
    vault: PeerGrantVault? = null,
) {
    require(confirmed) { "撤销跨机远端成员需要二次确认" }
    val resolvedFromVault = revocationHandle?.let { vault?.resolve(it, room.id) }
    val targetMemberId = memberId?.trim()?.takeIf { it.isNotEmpty() } ?: resolvedFromVault?.first
    val targetGrantId = resolvedFromVault?.second
    require(!targetMemberId.isNullOrBlank() || !targetGrantId.isNullOrBlank()) { "缺少要撤销的远端成员标识" }
    val params =
        JSONObject().put("room_id", room.id).apply {
            if (!targetMemberId.isNullOrBlank()) put("member_id", targetMemberId)
            if (!targetGrantId.isNullOrBlank()) put("grant_id", targetGrantId)
        }
    hostCall("groups.peer.revoke", params)
    if (revocationHandle != null) vault?.remove(revocationHandle)
}

internal data class GroupControlReadback(
    val room: HostedGroupRoom,
    val working: Boolean,
    val actions: List<HostedGroupAction>,
)

internal suspend fun renameGroupRoom(
    room: HostedGroupRoom,
    newName: String,
    eventId: String,
    call: GroupRpc,
): HostedGroupRoom {
    val trimmed = newName.trim()
    require(trimmed.isNotEmpty() && trimmed.codePointCount(0, trimmed.length) <= 200) { "请输入 1 至 200 字的群聊名称" }
    require(eventId.isNotBlank()) { "群聊重命名标识无效" }
    call(
        "groups.rename",
        JSONObject()
            .put("room_id", room.id)
            .put("event_id", eventId)
            .put("name", trimmed),
    )
    val state = call("groups.state", JSONObject().put("room_id", room.id))
    val actual = readGroupStateRoom(room.profile, state)
    require(actual.id == room.id) { "群聊记录不匹配" }
    require(actual.name == trimmed) { "群聊名称回读与输入不一致，请刷新核对" }
    val actions = groupActions(state.optJSONObject("driver_status"))
    return actual.copy(workroom = room.workroom, needsAction = actions.isNotEmpty())
}

internal suspend fun stopGroupRoom(
    room: HostedGroupRoom,
    cancelId: String,
    call: GroupRpc,
): GroupControlReadback {
    require(cancelId.isNotBlank()) { "停止请求标识无效" }
    call(
        "groups.stop",
        JSONObject()
            .put("room_id", room.id)
            .put("cancel_id", cancelId),
    )
    val state = call("groups.state", JSONObject().put("room_id", room.id))
    val actual = readGroupStateRoom(room.profile, state)
    require(actual.id == room.id) { "群聊记录不匹配" }
    val driver = state.optJSONObject("driver_status")
    val actions = groupActions(driver)
    val working = driver?.opt("working") as? Boolean ?: error("当前无法确认成员是否已停止，请刷新群状态")
    return GroupControlReadback(
        room = actual.copy(workroom = room.workroom, needsAction = actions.isNotEmpty()),
        working = working,
        actions = actions,
    )
}

internal suspend fun disbandGroupRoom(
    room: HostedGroupRoom,
    cancelId: String,
    call: GroupRpc,
) {
    require(cancelId.isNotBlank()) { "解散请求标识无效" }
    val result = call("groups.disband", JSONObject().put("room_id", room.id).put("cancel_id", cancelId))
    val tombstone = result.optJSONObject("tombstone")
    if (tombstone != null) {
        check(tombstone.opt("room_id") == room.id && tombstone.opt("disbanded_at") is Number) { "群聊解散回执不匹配" }
    }
    val state =
        try {
            call("groups.state", JSONObject().put("room_id", room.id).put("include_disbanded", true))
        } catch (failure: NativeGatewayRpcException) {
            if (failure.reason == "not_found" && tombstone != null) return
            throw failure
        }
    val actual = state.getJSONObject("room")
    check(actual.opt("room_id") == room.id) { "群聊记录不匹配" }
    check(actual.opt("disbanded_at") is Number) { "群聊解散状态未确认，请刷新核对" }
}

internal fun buildUpdatedGroupMembers(
    room: HostedGroupRoom,
    selectedProfiles: List<String>,
    seatableProfiles: List<String>,
    labels: Map<String, String> = emptyMap(),
): List<HostedGroupMember> {
    require(!room.hasPeerOrUnknownMembers && room.members.all { it.isLocal }) {
        "当前群聊包含外部或来源不明成员，暂不支持在手机端修改成员"
    }
    require(room.contextLoaded) {
        "尚未完整读取房间上下文与领衔成员信息，请先刷新后再调整成员"
    }
    val distinctSelected = selectedProfiles.map(String::trim)
    require(
        distinctSelected.size in 2..6 &&
            distinctSelected.all(nativeProfileName::matches) &&
            distinctSelected.distinctBy { it.lowercase() }.size == distinctSelected.size,
    ) {
        "请选择 2 至 6 位不同的本地 Bot"
    }
    val validSeats = seatableProfiles.filter(nativeProfileName::matches).toSet()
    require(validSeats.size >= 2 && distinctSelected.all { it in validSeats }) {
        "所选成员不在当前群主可入席名单中，请刷新后重试"
    }
    val existingByProfile = room.members.associateBy { it.profile }
    val leadId = room.context.leadMemberId.takeIf { room.context.routing == "lead" }
    if (!leadId.isNullOrBlank()) {
        val leadMember = room.members.firstOrNull { it.id == leadId }
        if (leadMember != null) {
            require(leadMember.profile in distinctSelected) {
                "移除当前群主导成员前，请先在房间设置中更换主导成员"
            }
        }
    }
    val usedHandles = mutableSetOf("all", "everyone")
    val usedIds = mutableSetOf<String>()
    val retained =
        distinctSelected.mapNotNull { profile ->
            existingByProfile[profile]?.also { member ->
                usedHandles.add(member.handle.lowercase())
                usedIds.add(member.id)
            }
        }
    val retainedByProfile = retained.associateBy { it.profile }
    return distinctSelected.map { profile ->
        retainedByProfile[profile] ?: run {
            var memberId = profile
            while (!usedIds.add(memberId)) memberId = "member-$memberId"
            var handle = profile
            while (!usedHandles.add(handle.lowercase())) handle = "bot-$handle"
            val label = labels[profile]?.trim().orEmpty().ifBlank { profile }
            val end = label.offsetByCodePoints(0, minOf(200, label.codePointCount(0, label.length)))
            HostedGroupMember(profile = profile, id = memberId, handle = handle, label = label.substring(0, end), targetKind = "local")
        }
    }
}

internal data class HostedGroupSeatIdentity(
    val id: String,
    val profile: String,
    val targetKind: String,
)

internal fun HostedGroupMember.seatIdentity(): HostedGroupSeatIdentity? {
    val rawId = id.takeIf { it.isNotBlank() } ?: return null
    val normalizedKind =
        when (targetKind.trim()) {
            "local" -> if (isLocal) "local" else "unknown"
            "peer" -> "peer"
            else -> "unknown"
        }
    return HostedGroupSeatIdentity(
        id = rawId,
        profile = profile,
        targetKind = normalizedKind,
    )
}

internal fun sameRoomMembers(
    aMembers: List<HostedGroupMember>,
    aHasPeerOrUnknown: Boolean,
    bMembers: List<HostedGroupMember>,
    bHasPeerOrUnknown: Boolean,
): Boolean {
    if (aHasPeerOrUnknown != bHasPeerOrUnknown) return false
    if (aMembers.size != bMembers.size) return false
    val aIds = aMembers.map { it.seatIdentity() ?: return false }
    val bIds = bMembers.map { it.seatIdentity() ?: return false }
    if (aIds.distinct().size != aIds.size || bIds.distinct().size != bIds.size) return false
    if (aIds.map { it.id }.distinct().size != aIds.size || bIds.map { it.id }.distinct().size != bIds.size) return false
    return aIds.toSet() == bIds.toSet()
}

internal fun groupMembersMatchSubmittedSeats(
    actual: HostedGroupRoom,
    expected: List<HostedGroupMember>,
): Boolean {
    if (actual.hasPeerOrUnknownMembers) return false
    if (actual.members.size != expected.size) return false
    if (actual.members.any { !it.isLocal }) return false
    val expectedIdentities = expected.map { it.seatIdentity() ?: return false }
    val actualIdentities = actual.members.map { it.seatIdentity() ?: return false }
    if (actualIdentities.distinct().size != actualIdentities.size) return false
    if (actualIdentities.map { it.id }.distinct().size != actualIdentities.size) return false
    if (expectedIdentities.map { it.id }.distinct().size != expectedIdentities.size) return false
    return actualIdentities.toSet() == expectedIdentities.toSet()
}

internal suspend fun updateGroupMembersRoom(
    room: HostedGroupRoom,
    expectedRevision: Long,
    selectedProfiles: List<String>,
    seatableProfiles: List<String>,
    eventId: String,
    call: GroupRpc,
    labels: Map<String, String> = emptyMap(),
): HostedGroupRoom {
    require(expectedRevision >= 0L) { "缺少有效的群聊版本号，请刷新后再试" }
    require(eventId.isNotBlank()) { "群成员修改标识无效" }
    val updatedMembers = buildUpdatedGroupMembers(room, selectedProfiles, seatableProfiles, labels)
    call(
        "groups.members.update",
        JSONObject()
            .put("room_id", room.id)
            .put("event_id", eventId)
            .put("expected_revision", expectedRevision)
            .put("members", JSONArray(updatedMembers.map { it.wire() })),
    )
    val state = call("groups.state", JSONObject().put("room_id", room.id))
    val actual = readGroupStateRoom(room.profile, state)
    require(actual.id == room.id) { "群聊记录不匹配" }
    check(groupMembersMatchSubmittedSeats(actual, updatedMembers)) {
        "群成员已变化，未确认保存，草稿已保留"
    }
    val actions = groupActions(state.optJSONObject("driver_status"))
    return actual.copy(workroom = room.workroom, needsAction = actions.isNotEmpty())
}

internal suspend fun updateGroupContextRoom(
    room: HostedGroupRoom,
    draft: HostedGroupContextDraft,
    eventId: String,
    call: GroupRpc,
): HostedGroupRoom {
    require(room.contextLoaded) { "尚未完整读取房间目标与共享笔记，请先刷新后再保存" }
    require(eventId.isNotBlank()) { "群目标更新标识无效" }
    require(draft.purpose.codePointCount(0, draft.purpose.length) <= 500) { "群目标最多 500 字" }
    require(draft.notes.toByteArray(Charsets.UTF_8).size <= 4096) { "共享笔记不能超过 4096 UTF-8 字节" }
    val existingRouting =
        room.context.routing
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    val routing = draft.routing?.trim()?.takeIf { it.isNotEmpty() }
    if (routing != null && room.context.routingModes.isNotEmpty()) {
        require(routing in room.context.routingModes) { "所选路由模式不受当前群聊支持" }
    }
    val existingLead =
        room.context.leadMemberId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    val expectedRouting = routing ?: existingRouting
    val leadId = draft.leadMemberId?.trim()?.takeIf { expectedRouting == "lead" && it.isNotEmpty() }
    if (expectedRouting == "lead") {
        require(leadId != null) { "请指定一位已入席的负责人" }
        require(room.members.any { it.id == leadId }) { "主导成员必须是当前已入席成员" }
    }
    val params =
        JSONObject()
            .put("room_id", room.id)
            .put("event_id", eventId)
            .put("purpose", draft.purpose)
            .put("notes", draft.notes)
            .apply {
                if (routing != null && routing != existingRouting) put("routing", routing)
                if (leadId != null && (leadId != existingLead || existingRouting != "lead")) put("lead_member_id", leadId)
            }
    call("groups.context", params)
    val state = call("groups.state", JSONObject().put("room_id", room.id))
    val actual = readGroupStateRoom(room.profile, state)
    require(actual.id == room.id) { "群聊记录不匹配" }
    val actualRouting =
        actual.context.routing
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    val actualLead =
        actual.context.leadMemberId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    check(
        actual.contextLoaded &&
            actual.context.purpose == draft.purpose &&
            actual.context.notes == draft.notes &&
            actualRouting == expectedRouting &&
            actualLead == leadId,
    ) {
        "群上下文已变化，未确认保存，草稿已保留"
    }
    val actions = groupActions(state.optJSONObject("driver_status"))
    return actual.copy(workroom = room.workroom, needsAction = actions.isNotEmpty())
}

internal suspend fun continueGroupDiscussionRoom(
    room: HostedGroupRoom,
    boundedState: HostedGroupBoundedState?,
    call: GroupRpc,
    expectedDiscussionEventId: String? = null,
) {
    val target =
        requireNotNull(boundedState?.takeIf { it.canContinue && it.discussionEventId.isNotBlank() }) {
            "当前没有可继续的受限讨论事件"
        }
    if (expectedDiscussionEventId != null) {
        val requested = expectedDiscussionEventId.trim()
        require(requested.isNotEmpty() && target.discussionEventId == requested) {
            "该讨论状态已更新，请刷新后确认是否仍需继续"
        }
    }
    val reply =
        call(
            "groups.continue",
            JSONObject()
                .put("room_id", room.id)
                .put("discussion_event_id", target.discussionEventId),
        )
    verifyGroupContinueReceipt(room.id, target.discussionEventId, reply)
}

private val positiveContinueStatuses = setOf("ok", "continued", "accepted", "started", "resumed")

private fun verifyGroupContinueReceipt(
    expectedRoomId: String,
    expectedDiscussionEventId: String,
    reply: JSONObject,
) {
    require(!reply.has("error") || reply.isNull("error")) { "继续讨论失败，请刷新核对群状态" }
    require(!reply.has("ok") || reply.opt("ok") == true) { "请刷新确认讨论是否已继续" }
    require(!reply.has("continued") || reply.opt("continued") == true) { "请刷新确认讨论是否已继续" }
    require(!reply.has("accepted") || reply.opt("accepted") == true) { "请刷新确认讨论是否已继续" }
    if (reply.has("status") && !reply.isNull("status")) {
        val status = (reply.opt("status") as? String)?.trim()?.lowercase()
        require(status in positiveContinueStatuses) {
            "请刷新确认讨论是否已继续"
        }
    }
    if (reply.has("room_id")) {
        require(reply.opt("room_id") == expectedRoomId) { "继续讨论回执与当前群聊不匹配" }
    }
    if (reply.has("discussion_event_id")) {
        require(reply.opt("discussion_event_id") == expectedDiscussionEventId) { "继续讨论回执与目标讨论事件不匹配" }
    }
    if (reply.has("event") && !reply.isNull("event")) {
        val replyEvent = reply.optJSONObject("event")
        require(replyEvent != null && replyEvent.length() > 0) { "继续讨论回执事件无效，请刷新核对" }
        val hasEventId =
            groupText(replyEvent, "id").isNotBlank() ||
                groupText(replyEvent, "event_id").isNotBlank()
        val hasEventType =
            groupText(replyEvent, "type").isNotBlank() ||
                groupText(replyEvent, "kind").isNotBlank()
        require(hasEventId || hasEventType) { "继续讨论回执事件缺少有效标识，请刷新核对" }
        if (replyEvent.has("room_id")) {
            require(replyEvent.opt("room_id") == expectedRoomId) { "继续讨论回执与当前群聊不匹配" }
        }
        val eventPayload = replyEvent.optJSONObject("payload")
        if (eventPayload != null && eventPayload.has("discussion_event_id")) {
            require(eventPayload.opt("discussion_event_id") == expectedDiscussionEventId) {
                "继续讨论回执与目标讨论事件不匹配"
            }
        }
    }
    val confirmed =
        reply.opt("ok") == true ||
            reply.opt("continued") == true ||
            reply.opt("accepted") == true ||
            (reply.opt("status") as? String)?.trim()?.lowercase() in positiveContinueStatuses
    require(confirmed) { "请刷新确认讨论是否已继续" }
}

internal data class HostedGroupHistory(
    val cursor: Long = 0L,
    val events: List<HostedGroupEvent> = emptyList(),
    val actions: List<HostedGroupAction> = emptyList(),
    val working: Boolean = false,
    val driver: Boolean = false,
    val needsBackfill: Boolean = false,
    val hasMore: Boolean = false,
    val activeTasks: Set<GroupMemberTask> = emptySet(),
    val boundedState: HostedGroupBoundedState? = null,
    val changeEvents: Boolean = false,
    val roomRevision: Long? = null,
    val roomContext: HostedGroupRoomContext = HostedGroupRoomContext(),
    val hasPeerOrUnknownMembers: Boolean = false,
    val contextLoaded: Boolean = false,
    val warmOnly: Boolean = false,
    val snapshotConsistent: Boolean = true,
    val peerRoutes: List<Pair<String, String>> = emptyList(),
) {
    val idleForMemberEdit: Boolean
        get() = !warmOnly && snapshotConsistent && !working && actions.isEmpty() && activeTasks.isEmpty() && !hasMore
}

internal data class GroupMemberTask(
    val memberId: String,
    val taskId: String,
)

private fun MutableSet<GroupMemberTask>.observeTask(
    row: JSONObject,
    room: HostedGroupRoom,
) {
    val kind = row.getString("kind")
    val actor = row.optJSONObject("actor") ?: return
    val actorKind = groupText(actor, "kind")
    val stopped = kind == "room.stop_requested" && actorKind == "gateway"
    if (stopped || kind in setOf("room.disbanded", "authority.lost") && actorKind == "system") {
        clear()
        return
    }
    val data = row.getJSONObject("payload")
    val task = GroupMemberTask(groupText(data, "member_id"), groupText(data, "task_id"))
    if (task.taskId.isBlank() || room.members.none { it.id == task.memberId }) return
    val finished = kind in setOf("turn.settled", "turn.failed", "turn.cancelled", "turn.deferred", "turn.reassigned")
    when {
        kind == "turn.started" && actorKind == "gateway" -> add(task)
        finished && actorKind == "gateway" -> remove(task)
        kind == "message.member" && actorKind == "member" && groupText(actor, "id") == task.memberId -> remove(task)
    }
}

internal fun groupActions(driver: JSONObject?): List<HostedGroupAction> =
    groupObjects(driver?.optJSONArray("pending_actions"))
        .filter { row ->
            val generation = row.nativeInteger("execution_generation")
            groupText(row, "kind") in setOf("approval", "retry", "discard") &&
                generation != null &&
                generation in 1L..Int.MAX_VALUE.toLong() &&
                groupText(row, "member_id").isNotBlank() &&
                groupText(row, "task_id").isNotBlank()
        }.map(::groupAction)

internal suspend fun groupSnapshot(
    room: HostedGroupRoom,
    old: HostedGroupHistory,
    call: GroupRpc,
): Pair<HostedGroupRoom, HostedGroupHistory> = groupSnapshot(room, old, Int.MAX_VALUE, call = call)

internal suspend fun groupSnapshot(
    room: HostedGroupRoom,
    old: HostedGroupHistory,
    maxPages: Int,
    onReplies: ((Map<String, GroupReplyStatus>?) -> Unit)? = null,
    call: GroupRpc,
): Pair<HostedGroupRoom, HostedGroupHistory> {
    require(maxPages > 0)
    val query = JSONObject().put("room_id", room.id)
    val snapshot = call("groups.state", query)
    val driver = snapshot.optJSONObject("driver_status")
    val actions = groupActions(driver)
    val peerRoutes = readGroupPeerRoutes(driver)
    val roomState = snapshot.getJSONObject("room")
    val current = readGroupStateRoom(room.profile, snapshot).copy(workroom = room.workroom)
    require(current.id == room.id) { "群聊记录不匹配" }
    val changeEvents =
        snapshot.opt("change_events") == true ||
            driver?.opt("change_events") == true ||
            roomState.opt("change_events") == true
    // The wire cursor is forward-only. A foreground read rebuilds a clipped prefix without removing the published local tail.
    val base = if (old.needsBackfill && maxPages == Int.MAX_VALUE) HostedGroupHistory() else old
    var cursor = base.cursor
    val delta = mutableListOf<HostedGroupEvent>()
    val activeTasks = base.activeTasks.toMutableSet()
    var boundedDiscussionId: String? = base.boundedState?.discussionEventId
    var remaining = maxPages
    var more: Boolean
    var hasMoreDeclared = true
    do {
        val before = cursor
        val page = call("groups.log", JSONObject().put("room_id", room.id).put("since_seq", cursor).put("limit", 100))
        for (row in groupObjects(page.getJSONArray("events"))) {
            val seq = requireNotNull(row.nativeInteger("seq")) { "群聊历史序号无效" }
            require(seq > cursor) { "群聊历史顺序异常" }
            val kind = row.getString("kind")
            val data = row.optJSONObject("payload") ?: JSONObject()
            when {
                kind == "room.activity" && groupText(data, "status") == "bounded" ->
                    boundedDiscussionId = groupText(data, "discussion_event_id").ifBlank { null }
                kind == "room.activity" -> boundedDiscussionId = null
                kind in setOf("room.continued", "message", "message.user", "turn.started", "room.stop_requested", "room.disbanded") ->
                    boundedDiscussionId = null
            }
            groupEvent(current, row)?.let(delta::add)
            activeTasks.observeTask(row, current)
            cursor = seq
        }
        val reported = requireNotNull(page.nativeInteger("cursor")) { "群聊历史游标无效" }
        val hasMoreRaw = page.opt("has_more")
        if (!page.has("has_more") || hasMoreRaw !is Boolean) {
            hasMoreDeclared = false
        }
        more = (hasMoreRaw as? Boolean) == true
        require(cursor == reported && (!more || cursor > before)) { "群聊历史游标无效" }
        remaining--
    } while (more && remaining > 0)
    val latestSeq =
        if (roomState.has("latest_seq") && !roomState.isNull("latest_seq")) {
            roomState.nativeInteger("latest_seq")
        } else {
            null
        }
    val snapshotConsistent = hasMoreDeclared && !more && driver != null && latestSeq != null && latestSeq == cursor
    val driverWorking = driver?.opt("working") == true
    val working = if (snapshotConsistent) driverWorking else base.working || driverWorking
    val boundedState =
        if (!working && !more && boundedDiscussionId != null) {
            HostedGroupBoundedState(
                discussionEventId = boundedDiscussionId,
                canContinue = snapshotConsistent,
            )
        } else {
            null
        }
    val history =
        HostedGroupHistory(
            cursor = cursor,
            events = if (delta.isEmpty()) base.events else base.events + delta,
            actions = if (more) emptyList() else actions,
            working = working,
            driver = !more && driver != null,
            needsBackfill = base.needsBackfill,
            hasMore = more,
            activeTasks = if (working || !snapshotConsistent) activeTasks else emptySet(),
            boundedState = boundedState,
            changeEvents = changeEvents,
            roomRevision = current.revision,
            roomContext = current.context,
            hasPeerOrUnknownMembers = current.hasPeerOrUnknownMembers,
            contextLoaded = current.contextLoaded,
            snapshotConsistent = snapshotConsistent,
            peerRoutes = peerRoutes,
        )
    onReplies?.invoke(groupReplies(current, history, driver))
    return current.copy(needsAction = if (more) room.needsAction else actions.isNotEmpty()) to history
}

internal const val GROUP_ATTACHMENT_LIMIT = 8
internal const val GROUP_ATTACHMENT_BYTES = 25_000_000L
internal const val GROUP_ATTACHMENT_NOTICE = "每条群消息最多 8 个附件，合计 25 MB"

internal fun groupAttachmentError(files: List<ComposerAttachment>): String? =
    when {
        files.size > GROUP_ATTACHMENT_LIMIT -> GROUP_ATTACHMENT_NOTICE
        files.any { it.size !in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong() } ||
            files.distinctBy { it.id }.size != files.size -> "附件无效，请重新选择"
        files.sumOf { it.size } > GROUP_ATTACHMENT_BYTES -> GROUP_ATTACHMENT_NOTICE
        else -> null
    }

internal data class HostedGroupIntent(
    val id: String,
    val roomId: String,
    val text: String,
    val files: List<ComposerAttachment>,
    val threadId: String,
    val payload: String? = null,
    val accepted: Boolean = false,
    val consumeDraft: Boolean = true,
) {
    fun sameDraft(
        body: String,
        attachments: List<ComposerAttachment>,
    ) = text == body && files == attachments

    fun saved(): String =
        JSONObject()
            .put("id", id)
            .put("room_id", roomId)
            .put("text", text)
            .put("files", files.toAttachmentJson())
            .put("thread", threadId)
            .put("payload", payload)
            .put("accepted", accepted)
            .put("consume_draft", consumeDraft)
            .toString()

    companion object {
        fun read(data: JSONObject) =
            HostedGroupIntent(
                data.getString("id"),
                data.getString("room_id"),
                data.getString("text"),
                decodeComposerAttachments(data.optJSONArray("files")),
                data.getString("thread"),
                data.opt("payload") as? String,
                data.optBoolean("accepted"),
                data.optBoolean("consume_draft", true),
            )

        fun prepare(
            roomId: String,
            text: String,
            files: List<ComposerAttachment>,
            threadId: String = "",
            consumeDraft: Boolean = true,
        ): HostedGroupIntent {
            require(text.isNotBlank() || files.isNotEmpty()) { "请输入消息或选择附件" }
            require(text.toByteArray().size <= 65536) { "群消息过长，请分段发送" }
            groupAttachmentError(files)?.let { throw IllegalArgumentException(it) }
            val id = UUID.randomUUID().toString()
            return HostedGroupIntent(id, roomId, text, files, threadId.ifBlank { id }, consumeDraft = consumeDraft)
        }
    }
}

internal suspend fun prepareGroupPayload(
    intent: HostedGroupIntent,
    call: GroupRpc,
    read: (ComposerAttachment) -> ByteArray,
): String = prepareGroupPayload(intent, call, read) {}

internal suspend fun prepareGroupPayload(
    intent: HostedGroupIntent,
    call: GroupRpc,
    read: (ComposerAttachment) -> ByteArray,
    beforeUpload: () -> Unit,
): String {
    groupAttachmentError(intent.files)?.let { throw IllegalArgumentException(it) }
    val manifests = JSONArray()
    for (file in intent.files) {
        beforeUpload()
        val kind =
            when {
                file.mime.startsWith("image/") -> "image"
                file.mime == "application/pdf" -> "pdf"
                else -> "file"
            }
        val encoded =
            withContext(Dispatchers.IO) {
                val bytes = read(file)
                require(bytes.size.toLong() == file.size) { "附件已改变，请重新选择" }
                Base64.getEncoder().encodeToString(bytes)
            }
        beforeUpload()
        val uploadId = UUID.nameUUIDFromBytes("${intent.id}/${file.id}".toByteArray()).toString()
        val reply =
            call(
                "groups.attachment.upload",
                JSONObject()
                    .put("room_id", intent.roomId)
                    .put("upload_id", uploadId)
                    .put("name", file.name)
                    .put("mime", file.mime)
                    .put("kind", kind)
                    .put("data_base64", encoded),
            )
        val manifest = groupFile(reply)
        require(
            manifest.id.isNotBlank() &&
                manifest.kind == kind &&
                manifest.name == file.name &&
                manifest.mime == file.mime &&
                manifest.size == file.size,
        ) { "群附件上传回执不匹配" }
        manifests.put(manifest.wire())
    }
    return JSONObject()
        .put("text", intent.text)
        .put("thread_id", intent.threadId)
        .apply {
            if (manifests.length() > 0) put("attachments", manifests)
        }.toString()
}

internal suspend fun sendGroupPayload(
    intent: HostedGroupIntent,
    call: GroupRpc,
) {
    val reply =
        call(
            "groups.send",
            JSONObject()
                .put("room_id", intent.roomId)
                .put("event_id", intent.id)
                .put("payload", JSONObject(requireNotNull(intent.payload))),
        )
    val event = reply.optJSONObject("event")
    require(
        reply.opt("accepted") == true &&
            groupText(reply, "client_event_id") == intent.id &&
            event != null &&
            intent.confirms(event),
    ) {
        "群消息送达情况待确认"
    }
}
