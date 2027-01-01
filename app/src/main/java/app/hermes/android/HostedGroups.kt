package app.hermes.android

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Base64
import java.util.Collections
import java.util.UUID

internal class HostedGroups(
    context: Context,
    val accountKey: String,
    private val gatewayFor: (String) -> NativeGateway,
) {
    private val storage = context.accountPreferences("groups", accountKey)
    private val blobs = ComposerAttachmentStore(context)
    private val snapshots = HostedGroupSnapshots(context, accountKey)
    val resultInbox = ResultInboxStore.get(context, accountKey)
    var onForgetRoom: ((HostedGroupRoom) -> Unit)? = null
    internal var deliveryOwner: (String) -> String? = { "" }

    internal fun ownsDelivery(
        room: HostedGroupRoom,
        event: HostedGroupEvent,
    ): Boolean = deliveryOwner(room.profile) == event.sourceOwner.orEmpty()

    private val bindings = mutableStateMapOf<String, HostedGroupRoom>()
    private val intents = mutableStateMapOf<String, HostedGroupIntent>()
    private val followUps = mutableStateMapOf<String, GroupFollowUp>()
    private val directory = mutableStateMapOf<String, List<HostedGroupRoom>>()
    private val rosters = mutableStateMapOf<String, List<String>>()
    private val capabilitiesByProfile = mutableStateMapOf<String, GroupCapabilitiesSnapshot>()
    private val histories = mutableStateMapOf<String, HostedGroupHistory>()
    private val historyRequests = mutableMapOf<String, Any>()
    private val speakers = mutableStateMapOf<String, Pair<List<HostedGroupMember>, Map<String, GroupReplyStatus>>>()
    private val locks = mutableMapOf<String, Mutex>()
    private val directoryLock = Mutex()
    private val checkedAt = mutableMapOf<String, Long>()
    private val seatLocks = mutableMapOf<String, Mutex>()
    private val seatsCheckedAt = mutableMapOf<String, Long>()
    private val historyCheckedAt = mutableMapOf<String, Long>()
    private val following = mutableMapOf<String, Channel<Unit>>()
    private val profileVersions = mutableMapOf<String, Long>()
    private val roomVersions = mutableMapOf<String, Long>()
    private val draftVersions = mutableMapOf<String, Long>()
    private val historyVersions = mutableMapOf<String, Long>()
    private val directoryRoomVersions = mutableMapOf<String, Long>()
    private var noticeGrant: GroupNoticeGrant? = null
    private val historyUpdatedSeq = mutableMapOf<String, Long>()
    private val directoryUpdatedSeq = mutableMapOf<String, Long>()
    private var stateClock = 0L
    private val pendingClearedBoundedPersist = Collections.synchronizedSet(mutableSetOf<String>())
    private val actionLock = Any()
    private val inFlightActions = mutableSetOf<String>()
    private val seenBroadcastsLock = Any()
    private val seenBroadcasts = LinkedHashSet<String>()

    private data class InFlightRoomList(
        val version: Long?,
        val manual: Boolean,
        val job: Deferred<Unit>,
    )

    private val peerTimers = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val refreshScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val roomListLock = Any()
    private val inFlightRoomLists = mutableMapOf<String, InFlightRoomList>()
    private val activeRoomListJobs = mutableMapOf<String, MutableSet<Deferred<Unit>>>()
    private val peerVault = PeerGrantVault(elapsed = SystemClock::elapsedRealtime, cleanup = peerTimers)

    fun retainPeerLogin(revision: Int) = peerVault.retainLogin(revision)

    @Volatile
    private var allowedHosts: Set<String>? = null

    @Volatile
    private var closedFlag = false

    private var closed by mutableStateOf(false)

    private fun currentProfileVersion(profile: String): Long? = synchronized(roomListLock) { profileVersions[profile] }

    init {
        for ((key, value) in storage.all) {
            if (value !is String) continue
            if (key.startsWith("bind:")) {
                val data = JSONObject(value)
                bindings[key.removePrefix("bind:")] = readGroupRoom(data.getString("profile"), data)
            } else if (key.startsWith("send:")) {
                intents[key.removePrefix("send:")] = HostedGroupIntent.read(JSONObject(value))
            } else if (key.startsWith("reply:")) {
                followUps[key.removePrefix("reply:")] = GroupFollowUp.read(value)
            }
        }
        snapshots.initialize(bindings.values)
        directory.putAll(snapshots.rooms())
        rosters.putAll(snapshots.seats())
    }

    val rooms: List<HostedGroupRoom> get() =
        (directory.values.flatten() + bindings.filter { (slot, room) -> slot == room.key && !room.created && allowed(room.profile) }.values)
            .distinctBy { it.key }
            .sortedByDescending { it.updatedAt }

    fun cachedSeats(profile: String): List<String>? = rosters[profile]

    fun cachedCapabilities(profile: String): GroupCapabilitiesSnapshot? = if (allowed(profile)) capabilitiesByProfile[profile] else null

    fun canCreateAsHost(profile: String): Boolean = allowed(profile) && capabilitiesByProfile[profile]?.canCreateGroup == true

    fun supports(
        profile: String,
        method: String,
    ): Boolean = allowed(profile) && capabilitiesByProfile[profile]?.allows(method) == true

    fun peerLinkStatus(room: HostedGroupRoom): GroupPeerLinkStatus {
        if (!canReadRoom(room)) return GroupPeerLinkStatus()
        val capLink = capabilitiesByProfile[room.profile]?.roomLink ?: GroupPeerLinkStatus()
        val routes = history(room).peerRoutes
        return capLink.copy(peerRoutes = routes)
    }

    /**
     * Cross-server seats are immutable in Hermes. Create before the first message so that no
     * message or attachment leaves a partially authorized room. A lost response can only be read back.
     */
    suspend fun establishPeerRoom(
        draft: HostedGroupRoom,
        verifyOnly: Boolean,
        allowedByUser: DeliveryPermission,
    ): HostedGroupRoom =
        locks.getOrPut(draft.key) { Mutex() }.withLock {
            require(!draft.created && draft.authorityGateway != null && draft.members.any { it.isRemote })
            val current = captureDownload(draft)
            val guard = {
                check(current() && allowedByUser()) { "群聊权限已变化" }
            }
            guard()
            val reply =
                gatewayFor(draft.profile).withGroupConnection(beforeSend = guard) { call ->
                    if (verifyOnly) {
                        readGroupStateRoom(draft.profile, call("groups.state", JSONObject().put("room_id", draft.id)))
                    } else {
                        val caps = groupCapabilities(call)
                        guard()
                        if (!caps.supportsCreation ||
                            !caps.allows("groups.peer.register") ||
                            !caps.allows("groups.state") ||
                            caps.authorityGateway != draft.authorityGateway ||
                            draft.members.filter { it.isLocal }.any { it.profile !in caps.seats } ||
                            draft.members.filter { it.isRemote }.any { it.pin == null || it.pin.installation == caps.authorityGateway }
                        ) {
                            throw GroupPeerProblem("群主或可邀请的成员已变化。请重新选择。")
                        }
                        currentCoroutineContext().ensureActive()
                        guard()
                        readGroupRoom(draft.profile, call("groups.create", draft.createParams()).getJSONObject("room"))
                    }
                }
            guard()
            if (!reply.hasSameGroupSeats(draft)) throw GroupPeerProblem("群聊回执与原选择不一致。请刷新群列表。")
            rememberRoom(reply)
            bind(reply.key, reply)
            reply
        }

    fun peerExpiry(
        room: HostedGroupRoom,
        member: HostedGroupMember,
        choice: GroupPeerChoice,
    ): PeerGrantDeadline? = if (canReadRoom(room)) peerVault.expiresFor(room, member, choice) else null

    suspend fun changePeer(
        room: HostedGroupRoom,
        member: HostedGroupMember,
        choice: GroupPeerChoice,
        peer: NativeGateway,
        action: PeerGrantAction,
        current: DeliveryPermission,
    ) = locks.getOrPut(room.key) { Mutex() }.withLock {
        val permission = captureDownload(room)
        val host = gatewayFor(room.profile)
        val guard = {
            check(current() && permission() && room.created && peer.origin == choice.account.server.origin && peer.origin != host.origin)
        }
        guard()
        try {
            host.withGroupConnection(beforeSend = guard) { raw ->
                val hostCall: GroupRpc = { method, params ->
                    try {
                        raw(method, params)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        throw GroupPeerProblem(groupPeerNotice(error, "群主"))
                    }
                }
                try {
                    peer.withProfile(member.profile).withGroupConnection(beforeSend = guard) { call ->
                        updateGroupPeer(room, member, choice, hostCall, call, peerVault, action, guard)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    throw GroupPeerProblem(groupPeerNotice(error, "对端"))
                }
                guard()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw GroupPeerProblem(groupPeerNotice(error, "群主"))
        } finally {
            if (permission()) following[room.key]?.trySend(Unit)
        }
    }

    fun manageCapabilities(room: HostedGroupRoom): HostedGroupManageCapabilities {
        if (!room.created || !canReadRoom(room)) return HostedGroupManageCapabilities()
        val hist = history(room)
        if (!hist.driver) return HostedGroupManageCapabilities()
        val manage = capabilitiesByProfile[room.profile]?.manage ?: HostedGroupManageCapabilities()
        val snapshot = authoritativeRoomSnapshot(room)
        val latestRoom = snapshot.currentRoom
        val hasPendingActions = hist.actions.isNotEmpty() || latestRoom.needsAction
        return manage.copy(
            canStop = manage.canStop && hist.working,
            canUpdateMembers =
                manage.canUpdateMembers &&
                    !hist.warmOnly &&
                    hist.snapshotConsistent &&
                    hist.idleForMemberEdit &&
                    !hasPendingActions &&
                    snapshot.effectiveRevision != null &&
                    latestRoom.members.canKeepOriginalSeats(snapshot.hasPeerOrUnknownMembers) &&
                    snapshot.contextLoaded,
            canEditContext = manage.canEditContext && snapshot.contextLoaded,
            canContinue =
                manage.canContinue &&
                    !hist.warmOnly &&
                    hist.snapshotConsistent &&
                    !hist.working &&
                    hist.boundedState?.canContinue == true,
        )
    }

    fun memberEditState(room: HostedGroupRoom): HostedGroupMemberEditState {
        if (!canReadRoom(room)) {
            return HostedGroupMemberEditState(
                currentMembers = emptyList(),
                seatableProfiles = emptyList(),
                leadMemberId = null,
                hasPeerOrUnknownMembers = false,
                roomRevision = null,
                idle = false,
            )
        }
        val hist = history(room)
        val snapshot = authoritativeRoomSnapshot(room)
        val latestRoom = snapshot.currentRoom
        val leadId = if (snapshot.contextLoaded) snapshot.effectiveContext.leadMemberId else null
        return HostedGroupMemberEditState(
            currentMembers = latestRoom.members,
            seatableProfiles = rosters[room.profile].orEmpty(),
            leadMemberId = leadId,
            hasPeerOrUnknownMembers = snapshot.hasPeerOrUnknownMembers,
            roomRevision = snapshot.effectiveRevision,
            idle = hist.snapshotConsistent && hist.idleForMemberEdit && !latestRoom.needsAction,
        )
    }

    suspend fun probeCapabilities(
        profile: String,
        verifyNow: Boolean = false,
    ): GroupCapabilitiesSnapshot {
        seats(profile, verifyNow = verifyNow)
        return checkNotNull(capabilitiesByProfile[profile]) { "无法获取该 Bot 的托管群能力" }
    }

    /**
     * Handles a `groups.changed` hint strictly as a refresh wake-up for already authorized rooms.
     * Never creates rooms or grants authorization from push notifications.
     * Returns matched authorized room keys (or empty set if ignored/deduplicated/directory-wide).
     */
    fun handleGroupChangeHint(hint: GroupChangeHint): Set<String> {
        if (closed || !allowed(hint.profile)) return emptySet()
        if (!hint.broadcastId.isNullOrBlank()) {
            val dedupKey = "${hint.profile}:${hint.connectionGeneration}:${hint.broadcastId}"
            val novel =
                synchronized(seenBroadcastsLock) {
                    val added = seenBroadcasts.add(dedupKey)
                    if (added && seenBroadcasts.size > 256) {
                        val iter = seenBroadcasts.iterator()
                        if (iter.hasNext()) {
                            iter.next()
                            iter.remove()
                        }
                    }
                    added
                }
            if (!novel) return emptySet()
        }
        val authorizedRooms = directory[hint.profile].orEmpty()
        if (hint.roomIds.isEmpty()) {
            authorizedRooms.forEach { following[it.key]?.trySend(Unit) }
            return emptySet()
        }
        val matched = authorizedRooms.filter { it.id in hint.roomIds }
        matched.forEach { following[it.key]?.trySend(Unit) }
        return matched.mapTo(mutableSetOf()) { it.key }
    }

    fun roomForDraft(draftKey: String): HostedGroupRoom? {
        val room = bindings[draftKey] ?: return null
        return if (missing(room) || (room.created && !allowed(room.profile))) {
            room.copy(
                name = "不可访问的群聊",
                members = emptyList(),
                needsAction = false,
                context = HostedGroupRoomContext(),
                contextLoaded = false,
            )
        } else {
            room
        }
    }

    private fun missing(room: HostedGroupRoom) = room.created && directory[room.profile]?.none { it.key == room.key } == true

    fun canReadRoom(room: HostedGroupRoom) = allowed(room.profile) && !missing(room)

    fun captureRoomRead(room: HostedGroupRoom): DeliveryPermission {
        if (!canReadRoom(room)) return { false }
        val version = roomVersions[room.key]
        return { canReadRoom(room) && roomVersions[room.key] == version }
    }

    data class AttachmentScope(
        val groups: HostedGroups,
        val slot: String,
        val draftRevision: Long?,
        val roomKey: String?,
        val roomRevision: Long?,
        val profileRevision: Long?,
    )

    /** Includes the uncreated group bound to a Bot's otherwise private composer. */
    fun attachmentScope(slot: String): AttachmentScope {
        val room = bindings[slot]
        return AttachmentScope(
            this,
            slot,
            draftVersions[slot],
            room?.key,
            room?.let { roomVersions[it.key] },
            room?.let { profileVersions[it.profile] },
        )
    }

    fun captureDownload(room: HostedGroupRoom): DeliveryPermission {
        val profile = profileVersions[room.profile]
        val version = roomVersions[room.key]
        val access = gatewayFor(room.profile).phoneProfileAccess(room.profile)
        return {
            access.current &&
                !closed &&
                canReadRoom(room) &&
                profileVersions[room.profile] == profile &&
                roomVersions[room.key] == version
        }
    }

    /** Capture at tap time, before waiting for the profile directory or a previous group refresh. */
    fun captureNoticeRoom(source: ResultSource): DeliveryPermission {
        val profile = source.profile ?: return { false }
        val hostVersion = profileVersions[profile]
        val version = roomVersions[source.owner]
        val grant = GroupNoticeGrant(profile, source.owner, noticeRoom(source))
        noticeGrant = grant
        return {
            allowed(profile) &&
                noticeGrant === grant &&
                grant.current &&
                profileVersions[profile] == hostVersion &&
                roomVersions[source.owner] == version
        }
    }

    fun noticeRoom(source: ResultSource): HostedGroupRoom? {
        val profile = source.profile ?: return null
        if (!allowed(profile)) return null
        return directory[profile]?.singleOrNull { it.key == source.owner && it.profile == profile && it.created && it.members.isNotEmpty() }
    }

    /** Wait for an in-flight listing before looking up a cold target. Never bind or select a draft. */
    suspend fun verifyNoticeRoom(
        item: TaskResult,
        current: () -> Boolean,
        onInvalidState: () -> Unit,
    ): TaskResult? =
        directoryLock.withLock {
            val source = item.source
            val profile = source.profile ?: return@withLock null
            val grant = noticeGrant ?: return@withLock null
            val revision = directoryRoomVersions[source.owner]

            fun sameRoom() = noticeGrant === grant && current() && directoryRoomVersions[source.owner] == revision
            if (!sameRoom()) return@withLock null
            val cached = noticeRoom(source)
            val gateway = gatewayFor(profile)
            val verified =
                gateway.withGroupLookup(profile, gateway.authenticationGeneration, { check(sameRoom()) }) { call ->
                    val read = if (cached == null) call else checkedRoomRead(cached, call, ::sameRoom, onInvalidState)
                    readGroupNotice(item, cached, grant, ::sameRoom, ::forgetRoom, read)
                } ?: return@withLock null
            if (!sameRoom()) return@withLock null
            if (cached == null) {
                val rooms = directory[profile].orEmpty().filterNot { it.key == source.owner }
                rememberDirectory(profile, rooms + verified.room, changedKey = source.owner)
            }
            verified.result
        }

    fun draftKeyFor(room: HostedGroupRoom): String? = bindings.entries.firstOrNull { it.value.key == room.key }?.key

    fun attachmentIds(): Set<String> = intents.values.flatMapTo(mutableSetOf()) { it.files.map(ComposerAttachment::id) }

    fun pending(room: HostedGroupRoom): HostedGroupIntent? = intents[room.key]

    fun history(room: HostedGroupRoom) = histories[room.key] ?: HostedGroupHistory()

    fun followUp(room: HostedGroupRoom): GroupFollowUp? = if (canReadRoom(room)) followUps[room.key] else null

    fun setFollowUp(
        room: HostedGroupRoom,
        event: HostedGroupEvent?,
    ) {
        check(room.created && canReadRoom(room)) { "群聊已不可访问" }
        check(pending(room) == null) { "请先核对上一条群消息" }
        val selected = event?.let { GroupFollowUp.select(room, it) }
        if (selected != null) check(selected.resolve(room, history(room)) == event) { "原消息已变化，请重新选择" }
        write("reply:${room.key}", selected?.saved())
        if (selected == null) followUps.remove(room.key) else followUps[room.key] = selected
    }

    fun responding(room: HostedGroupRoom): Map<String, GroupReplyStatus>? {
        if (!canReadRoom(room) || !history(room).working) return emptyMap()
        return speakers[room.key]?.takeIf { it.first == room.members }?.second
    }

    fun bind(
        draftKey: String,
        room: HostedGroupRoom?,
    ) {
        check(!closed) { "登录状态已变化" }
        val stored =
            if (room != null && room.created && (!allowed(room.profile) || missing(room))) {
                room.copy(context = HostedGroupRoomContext(), contextLoaded = false)
            } else {
                room
            }
        val current = bindings[draftKey]
        if (stored == current) return
        require(current == null || current.key == stored?.key || intents[current.key] == null) { "请先确认待发送的群消息" }
        if (current != null && !current.created && stored != null && !stored.created && intents[current.key] != null) {
            require(current.members == stored.members) { "请先确认上次建群结果" }
        }
        write("bind:$draftKey", stored?.saved()?.toString())
        if (current?.key != stored?.key || current?.members != stored?.members) {
            draftVersions[draftKey] = (draftVersions[draftKey] ?: 0L) + 1L
        }
        if (stored == null) bindings.remove(draftKey) else bindings[draftKey] = stored
    }

    private fun write(
        key: String,
        value: String?,
    ) {
        check(!closed) { "登录状态已变化" }
        val editor = storage.edit()
        if (value == null) editor.remove(key) else editor.putString(key, value)
        check(editor.commit()) { "群聊草稿未能保存，请检查手机存储" }
    }

    private fun saveIntent(
        roomKey: String,
        value: HostedGroupIntent?,
    ) {
        write("send:$roomKey", value?.saved())
        if (value == null) intents.remove(roomKey) else intents[roomKey] = value
    }

    fun finishSend(draftKey: String) {
        val key = bindings[draftKey]?.key ?: return
        val sent = intents[key]?.takeIf { it.accepted } ?: return
        check(!closed) { "登录状态已变化" }
        val editor = storage.edit().remove("send:$key")
        val clearReply = sent.consumeDraft && followUps[key]?.threadId == sent.threadId
        if (clearReply) editor.remove("reply:$key")
        check(editor.commit()) { "群消息已送达，本机草稿未能清理" }
        intents.remove(key)
        if (clearReply) followUps.remove(key)
    }

    private fun allowed(profile: String) = !closed && allowedHosts?.contains(profile) != false

    private fun ensureHost(profile: String) {
        if (!allowed(profile)) throw NativeGatewayRpcException(4003, "permission_denied")
    }

    private fun publishHistory(
        roomKey: String,
        history: HostedGroupHistory,
    ): Long {
        speakers.remove(roomKey)
        histories[roomKey] = history
        val next = (historyVersions[roomKey] ?: 0L) + 1L
        historyVersions[roomKey] = next
        historyUpdatedSeq[roomKey] = ++stateClock
        return next
    }

    private data class AuthoritativeRoomSnapshot(
        val currentRoom: HostedGroupRoom,
        val effectiveRevision: Long?,
        val effectiveContext: HostedGroupRoomContext,
        val contextLoaded: Boolean,
        val hasPeerOrUnknownMembers: Boolean,
    )

    private fun authoritativeRoomSnapshot(room: HostedGroupRoom): AuthoritativeRoomSnapshot {
        val hist = history(room)
        val currentRoom = directory[room.profile]?.find { it.key == room.key } ?: room
        val histRev = hist.roomRevision
        val dirRev = currentRoom.revision
        val effectiveRevision = listOfNotNull(histRev, dirRev).maxOrNull() ?: room.revision
        val useDirContext =
            when {
                dirRev != null && (histRev == null || dirRev > histRev) -> true
                histRev != null && (dirRev == null || histRev > dirRev) -> false
                currentRoom.contextLoaded && !hist.contextLoaded -> true
                hist.contextLoaded && !currentRoom.contextLoaded -> false
                else -> (directoryUpdatedSeq[room.key] ?: 0L) > (historyUpdatedSeq[room.key] ?: 0L)
            }
        val effectiveContext = if (useDirContext) currentRoom.context else hist.roomContext
        val contextLoaded = if (useDirContext) currentRoom.contextLoaded else hist.contextLoaded
        return AuthoritativeRoomSnapshot(
            currentRoom = currentRoom,
            effectiveRevision = effectiveRevision,
            effectiveContext = effectiveContext,
            contextLoaded = contextLoaded,
            hasPeerOrUnknownMembers =
                hist.hasPeerOrUnknownMembers || currentRoom.hasPeerOrUnknownMembers || room.hasPeerOrUnknownMembers,
        )
    }

    private data class RoomWriteBaseline(
        val historyVersion: Long,
        val directoryRoomVersion: Long,
        val effectiveRevision: Long?,
        val roomRevision: Long?,
        val name: String,
        val working: Boolean,
        val needsAction: Boolean,
        val actions: List<HostedGroupAction>,
        val members: List<HostedGroupMember>,
        val roomContext: HostedGroupRoomContext,
        val roomContextLoaded: Boolean,
        val effectiveContext: HostedGroupRoomContext,
        val contextLoaded: Boolean,
        val hasPeerOrUnknownMembers: Boolean,
    ) {
        fun sameRoomStateAs(other: RoomWriteBaseline): Boolean =
            effectiveRevision == other.effectiveRevision &&
                roomRevision == other.roomRevision &&
                members == other.members &&
                roomContext == other.roomContext &&
                roomContextLoaded == other.roomContextLoaded &&
                effectiveContext == other.effectiveContext &&
                contextLoaded == other.contextLoaded &&
                hasPeerOrUnknownMembers == other.hasPeerOrUnknownMembers

        fun sameControlStateAs(other: RoomWriteBaseline): Boolean =
            sameRoomStateAs(other) &&
                name == other.name &&
                working == other.working &&
                needsAction == other.needsAction &&
                actions == other.actions
    }

    private fun currentRoomWriteBaseline(room: HostedGroupRoom): RoomWriteBaseline {
        val hist = history(room)
        val snapshot = authoritativeRoomSnapshot(room)
        val currentRoom = snapshot.currentRoom
        return RoomWriteBaseline(
            historyVersion = historyVersions[room.key] ?: 0L,
            directoryRoomVersion = directoryRoomVersions[room.key] ?: 0L,
            effectiveRevision = snapshot.effectiveRevision,
            roomRevision = currentRoom.revision,
            name = currentRoom.name,
            working = hist.working,
            needsAction = currentRoom.needsAction || hist.actions.isNotEmpty(),
            actions = hist.actions,
            members = currentRoom.members,
            roomContext = currentRoom.context,
            roomContextLoaded = currentRoom.contextLoaded,
            effectiveContext = snapshot.effectiveContext,
            contextLoaded = snapshot.contextLoaded,
            hasPeerOrUnknownMembers = snapshot.hasPeerOrUnknownMembers,
        )
    }

    private fun sameRoomContext(
        a: HostedGroupRoomContext,
        aLoaded: Boolean,
        b: HostedGroupRoomContext,
        bLoaded: Boolean,
    ): Boolean {
        if (!aLoaded || !bLoaded) return false
        val aRouting = a.routing?.trim()?.takeIf { it.isNotEmpty() }
        val bRouting = b.routing?.trim()?.takeIf { it.isNotEmpty() }
        val aLead = a.leadMemberId?.trim()?.takeIf { it.isNotEmpty() }
        val bLead = b.leadMemberId?.trim()?.takeIf { it.isNotEmpty() }
        return a.purpose == b.purpose &&
            a.notes == b.notes &&
            aRouting == bRouting &&
            aLead == bLead
    }

    private suspend fun persistPendingClearedBoundedIfNeeded(
        room: HostedGroupRoom,
        published: HostedGroupHistory,
        expectedHistoryVersion: Long,
        nonCancellable: Boolean = false,
    ) {
        if (published.boundedState != null || room.key !in pendingClearedBoundedPersist) return
        if (closed || !allowed(room.profile) || missing(room)) return
        val hostVersion = profileVersions[room.profile]
        val roomVersion = roomVersions[room.key]
        val saveBlock: suspend () -> Unit = {
            val encoded = withContext(Dispatchers.Default) { groupHistorySnapshot(room, published) }
            if (!closed &&
                allowed(room.profile) &&
                profileVersions[room.profile] == hostVersion &&
                roomVersions[room.key] == roomVersion &&
                !missing(room) &&
                histories[room.key] === published &&
                historyVersions[room.key] == expectedHistoryVersion &&
                room.key in pendingClearedBoundedPersist
            ) {
                snapshots.saveHistory(room, encoded)
                pendingClearedBoundedPersist.remove(room.key)
            }
        }
        if (nonCancellable) {
            withContext(NonCancellable) { saveBlock() }
        } else {
            saveBlock()
        }
    }

    private fun clearBoundRoomContexts(predicate: (HostedGroupRoom) -> Boolean) {
        val updates =
            bindings.entries.mapNotNull { (draftKey, bound) ->
                if (bound.created &&
                    predicate(bound) &&
                    (bound.contextLoaded || bound.context != HostedGroupRoomContext())
                ) {
                    draftKey to
                        bound.copy(
                            context = HostedGroupRoomContext(),
                            contextLoaded = false,
                        )
                } else {
                    null
                }
            }
        if (updates.isEmpty()) return
        val editor = storage.edit()
        for ((draftKey, scrubbed) in updates) {
            bindings[draftKey] = scrubbed
            editor.putString("bind:$draftKey", scrubbed.saved().toString())
        }
        editor.commit()
    }

    fun retainProfiles(allowed: Set<String>) {
        if (closed) return
        val previous = allowedHosts.orEmpty()
        allowedHosts = allowed
        val inFlightProfiles = synchronized(roomListLock) { inFlightRoomLists.keys.toSet() }
        val candidates =
            directory.keys +
                rosters.keys +
                previous +
                inFlightProfiles +
                bindings.values.map { it.profile }
        for (profile in candidates - allowed) {
            if (profile in previous ||
                profile in rosters ||
                profile in inFlightProfiles ||
                !directory[profile].isNullOrEmpty() ||
                bindings.values.any { it.profile == profile && it.created }
            ) {
                forgetProfile(profile)
            }
        }
    }

    private fun suspendHistory(room: HostedGroupRoom) {
        roomVersions[room.key] = (roomVersions[room.key] ?: 0) + 1
        historyVersions[room.key] = (historyVersions[room.key] ?: 0L) + 1L
        pendingClearedBoundedPersist.remove(room.key)
        speakers.remove(room.key)
        historyRequests.remove(room.key)
        histories.remove(room.key)
        checkedAt.remove(room.key)
        historyCheckedAt.remove(room.key)
    }

    private fun forgetHistory(room: HostedGroupRoom) {
        peerVault.forget(room.profile, room.id)
        suspendHistory(room)
        snapshots.saveHistory(room, null)
        onForgetRoom?.invoke(room)
        resultInbox.forget { it.kind == ResultKind.Group && it.owner == room.key }
        ListeningQueue.forgetRoom(accountKey, room.key)
    }

    private fun forgetRoom(room: HostedGroupRoom) {
        removeVisibleRoom(room, GroupRemoval.Confirmed)
    }

    private fun removeVisibleRoom(
        room: HostedGroupRoom,
        removal: GroupRemoval,
    ) {
        if (removal == GroupRemoval.Confirmed) forgetHistory(room) else suspendHistory(room)
        clearBoundRoomContexts { it.key == room.key }
        val remaining = directory[room.profile].orEmpty().filterNot { it.key == room.key }
        rememberDirectory(room.profile, remaining, changedKey = room.key)
    }

    private fun forgetProfile(
        profile: String,
        activeJob: Job? = null,
    ) {
        peerVault.forget(profile)
        val staleJobs =
            synchronized(roomListLock) {
                profileVersions[profile] = (profileVersions[profile] ?: 0L) + 1L
                inFlightRoomLists.remove(profile)
                activeRoomListJobs
                    .remove(profile)
                    .orEmpty()
                    .filter { it !== activeJob }
            }
        staleJobs.forEach { it.cancel() }
        val rooms = directory[profile].orEmpty() + bindings.values.filter { it.profile == profile && it.created }
        for (room in rooms.distinctBy { it.key }) forgetHistory(room)
        clearBoundRoomContexts { it.profile == profile }
        rememberDirectory(profile, emptyList(), changedKey = null)
        rosters.remove(profile)
        capabilitiesByProfile.remove(profile)
        seatsCheckedAt.remove(profile)
        snapshots.saveSeats(profile, null)
    }

    suspend fun seats(
        profile: String,
        verifyNow: Boolean = false,
    ): List<String> =
        seatLocks.getOrPut(profile) { Mutex() }.withLock {
            ensureHost(profile)
            val cached = rosters[profile]
            if (!verifyNow &&
                cached != null &&
                profile in capabilitiesByProfile &&
                seatsCheckedAt[profile]?.let { SystemClock.elapsedRealtime() - it < 30_000L } == true
            ) {
                return@withLock cached
            }
            val version = profileVersions[profile]
            try {
                val snapshot = gatewayFor(profile).withGroupConnection(::groupCapabilities)
                val names = snapshot.seats
                ensureHost(profile)
                if (profileVersions[profile] != version) throw NativeGatewayRpcException(4003, "permission_denied")
                capabilitiesByProfile[profile] = snapshot
                if (names != cached) {
                    rosters[profile] = names
                    snapshots.saveSeats(profile, names)
                }
                seatsCheckedAt[profile] = SystemClock.elapsedRealtime()
                names
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!closed && profileVersions[profile] == version) {
                    capabilitiesByProfile.remove(profile)
                    seatsCheckedAt.remove(profile)
                    val absent =
                        when (failure) {
                            is NativeGatewayRpcException -> failure.code == -32601 || failure.reason == "method_not_found"
                            is ApiException -> failure.httpCode in setOf(404, 405)
                            else -> false
                        }
                    if (absent || failure.groupAccessLost()) {
                        rosters[profile] = emptyList()
                        snapshots.saveSeats(profile, emptyList())
                    }
                }
                throw failure
            }
        }

    private fun rememberDirectory(
        profile: String,
        rooms: List<HostedGroupRoom>,
        changedKey: String?,
    ) {
        // A complete listing can revoke a room pinned by a failed lookup before it reached the cache.
        noticeGrant?.observeDirectory(profile, rooms, changedKey)
        val previous = directory[profile].orEmpty()
        if (previous == rooms) return
        val previousByKey = previous.associateBy { it.key }
        val nextByKey = rooms.associateBy { it.key }
        for ((key, room) in nextByKey) {
            if (previousByKey[key] != room) {
                directoryRoomVersions[key] = (directoryRoomVersions[key] ?: 0L) + 1L
                directoryUpdatedSeq[key] = ++stateClock
            }
        }
        for (removedKey in previousByKey.keys - nextByKey.keys) {
            directoryRoomVersions[removedKey] = (directoryRoomVersions[removedKey] ?: 0L) + 1L
            directoryUpdatedSeq[removedKey] = ++stateClock
        }
        directory[profile] = rooms
        snapshots.saveRooms(profile, rooms)
    }

    suspend fun refreshRooms(
        profile: String,
        manual: Boolean = true,
    ) {
        refreshRoomsWithRead(profile, manual) { isManual, block ->
            gatewayFor(profile).withRoomReads(profile, isManual, block = block)
        }
    }

    internal suspend fun refreshRoomsWithRead(
        profile: String,
        manual: Boolean = true,
        read: suspend (manual: Boolean, block: suspend (GroupRpc) -> Unit) -> Unit,
    ) {
        var retried = false
        while (true) {
            val (job, needsStart, retryOnDefer) =
                synchronized(roomListLock) {
                    ensureHost(profile)
                    val version = profileVersions[profile]
                    val existing = inFlightRoomLists[profile]
                    if (existing != null &&
                        existing.version == version &&
                        !existing.job.isCompleted &&
                        !existing.job.isCancelled &&
                        (!retried || existing.manual)
                    ) {
                        Triple(existing.job, false, manual && !existing.manual && !retried)
                    } else {
                        lateinit var created: Deferred<Unit>
                        created =
                            refreshScope.async(start = CoroutineStart.LAZY) {
                                val activeJob = currentCoroutineContext()[Job]
                                try {
                                    directoryLock.withLock {
                                        ensureHost(profile)
                                        val runVersion = currentProfileVersion(profile)
                                        if (closedFlag || runVersion != version) {
                                            throw NativeGatewayRpcException(4003, "permission_denied")
                                        }
                                        try {
                                            read(manual) { call ->
                                                refreshDirectory(profile, runVersion, call)
                                            }
                                        } catch (failure: Exception) {
                                            val stillSameVersion = currentProfileVersion(profile) == runVersion
                                            if (!closedFlag && stillSameVersion && failure.groupAccessLost()) {
                                                forgetProfile(profile, activeJob)
                                            }
                                            throw failure
                                        }
                                    }
                                } finally {
                                    synchronized(roomListLock) {
                                        if (inFlightRoomLists[profile]?.job === activeJob) {
                                            inFlightRoomLists.remove(profile)
                                        }
                                        activeRoomListJobs[profile]?.let { set ->
                                            set.remove(created)
                                            if (set.isEmpty()) activeRoomListJobs.remove(profile)
                                        }
                                    }
                                }
                            }
                        inFlightRoomLists[profile] = InFlightRoomList(version, manual, created)
                        activeRoomListJobs.getOrPut(profile) { mutableSetOf() }.add(created)
                        Triple(created, true, false)
                    }
                }
            if (needsStart) {
                job.start()
            }
            try {
                job.await()
                return
            } catch (deferred: ServiceReadDeferred) {
                if (!retryOnDefer) throw deferred
                retried = true
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                throw NativeGatewayRpcException(4003, "permission_denied")
            }
        }
    }

    /**
     * Immediately refreshes already-authorized rooms named in a `groups.changed` hint (including unopened
     * rooms). Unknown room IDs are ignored and never granted authorization.
     */
    suspend fun refreshRooms(
        profile: String,
        roomIds: Set<String>,
        manual: Boolean = true,
    ) {
        if (roomIds.isEmpty()) {
            refreshRooms(profile, manual)
            return
        }
        directoryLock.withLock {
            ensureHost(profile)
            val version = profileVersions[profile]
            val targets = directory[profile].orEmpty().filter { it.id in roomIds }
            if (targets.isEmpty()) return
            val unopened = mutableListOf<HostedGroupRoom>()
            for (target in targets) {
                val liveFollower = following[target.key]
                if (liveFollower != null) {
                    liveFollower.trySend(Unit)
                } else {
                    unopened.add(target)
                }
            }
            if (unopened.isEmpty()) return
            try {
                gatewayFor(profile).withRoomReads(profile, manual, unopened.mapTo(mutableSetOf()) { it.id }) { call ->
                    for (page in unopened.chunked(4)) {
                        coroutineScope {
                            for (target in page) {
                                launch {
                                    val rowVersion = roomVersions[target.key]
                                    try {
                                        restoreHistory(target)
                                        if (closed ||
                                            !allowed(profile) ||
                                            profileVersions[profile] != version ||
                                            roomVersions[target.key] != rowVersion ||
                                            target.key in following
                                        ) {
                                            return@launch
                                        }
                                        val refreshed = refreshHistory(target, call, warm = true)
                                        if (refreshed != null) {
                                            checkedAt[target.key] = SystemClock.elapsedRealtime()
                                        }
                                    } catch (failure: Exception) {
                                        if (failure is CancellationException ||
                                            (failure is ApiException && failure.httpCode == 401)
                                        ) {
                                            throw failure
                                        }
                                        if (failure.groupAccessLost(roomQuery = true) &&
                                            !closed &&
                                            roomVersions[target.key] == rowVersion &&
                                            directory[profile]?.any { it.key == target.key } == true
                                        ) {
                                            forgetRoom(target)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (failure: Exception) {
                if (!closed && profileVersions[profile] == version && failure.groupAccessLost()) forgetProfile(profile)
                throw failure
            }
        }
    }

    internal suspend fun refreshDirectory(
        profile: String,
        version: Long?,
        call: GroupRpc,
    ) {
        val previous = directory[profile].orEmpty().associateBy { it.key }
        val roomVersionsAtStart = roomVersions.toMap()
        val rows = listGroupRooms(profile, call = call)
        if (closedFlag || !allowed(profile) || currentProfileVersion(profile) != version) return
        val currentDir = directory[profile].orEmpty().associateBy { it.key }
        val concurrent = currentDir.filter { (key, item) -> previous[key] != item }
        val mutated = currentDir.filterKeys { key -> roomVersionsAtStart[key] != roomVersions[key] }
        val fetched =
            rows.filter { roomVersionsAtStart[it.key] == roomVersions[it.key] }.associate { row ->
                val prev = previous[row.key]
                val keepPrevContext = !row.contextLoaded && prev != null && prev.contextLoaded && prev.updatedAt == row.updatedAt
                row.key to
                    row.copy(
                        workroom = prev?.workroom == true || bindings[row.key]?.workroom == true,
                        needsAction = prev?.needsAction ?: (histories[row.key]?.actions?.isNotEmpty() == true),
                        context = if (keepPrevContext) prev.context else row.context,
                        contextLoaded = if (keepPrevContext) true else row.contextLoaded,
                    )
            }
        val available = fetched + mutated + concurrent.filterKeys { it in fetched || it !in previous }
        // A listing establishes current visibility. Only a room-specific denial or confirmed disband clears saved data.
        for (removed in previous.keys - available.keys) suspendHistory(previous.getValue(removed))
        clearBoundRoomContexts { bound ->
            bound.profile == profile &&
                (bound.key !in available.keys || available[bound.key]?.contextLoaded == false)
        }
        if (closedFlag || !allowed(profile) || currentProfileVersion(profile) != version) return
        rememberDirectory(profile, available.values.toList(), changedKey = null)
        val now = SystemClock.elapsedRealtime()
        val stale =
            rows.filter { row ->
                roomVersionsAtStart[row.key] == roomVersions[row.key] &&
                    (previous[row.key]?.updatedAt != row.updatedAt || checkedAt[row.key]?.let { now - it < 30_000L } != true)
            }
        for (page in stale.chunked(4)) {
            coroutineScope {
                for (row in page) {
                    launch {
                        val initial = directory[profile]?.find { it.key == row.key } ?: return@launch
                        val rowVersion = roomVersions[row.key]
                        try {
                            val read = checkedRoomRead(initial, call)
                            val state = read("groups.state", JSONObject().put("room_id", row.id))
                            if (closed ||
                                roomVersions[row.key] != rowVersion ||
                                directory[profile]?.find { it.key == row.key } != initial
                            ) {
                                return@launch
                            }
                            val room = readGroupStateRoom(profile, state)
                            if (room.id == row.id && room.updatedAt >= initial.updatedAt) {
                                rememberRoom(
                                    room.copy(
                                        workroom = initial.workroom,
                                        needsAction = groupActions(state.optJSONObject("driver_status")).isNotEmpty(),
                                    ),
                                )
                                checkedAt[row.key] = SystemClock.elapsedRealtime()
                            }
                        } catch (failure: Exception) {
                            if (failure is CancellationException ||
                                failure is ApiException &&
                                failure.httpCode == 401
                            ) {
                                throw failure
                            }
                            if (failure.groupAccessLost(roomQuery = true) &&
                                !closed &&
                                roomVersions[row.key] == rowVersion &&
                                directory[profile]?.any { it.key == row.key } == true
                            ) {
                                forgetRoom(row)
                            }
                        }
                    }
                }
            }
        }
        val rooms = directory[profile].orEmpty()
        val recent = rooms.maxByOrNull { it.updatedAt }
        for (room in rooms) {
            val changed = previous[room.key]?.updatedAt != room.updatedAt
            if (changed || room == recent || histories[room.key]?.hasMore == true) warmHistory(room, call, changed)
        }
    }

    private fun rememberRoom(room: HostedGroupRoom) {
        if (!allowed(room.profile)) return
        val items = directory[room.profile].orEmpty()
        if (items.find { it.key == room.key } != room) {
            rememberDirectory(room.profile, items.filterNot { it.key == room.key } + room, changedKey = room.key)
        }
        draftKeyFor(room)?.let { bind(it, room) }
    }

    private suspend fun restoreHistory(room: HostedGroupRoom) {
        if (!allowed(room.profile) || missing(room) || room.key in histories) return
        val version = roomVersions[room.key]
        val cached = withContext(Dispatchers.IO) { snapshots.history(room) }
        if (allowed(room.profile) && roomVersions[room.key] == version && room.key !in histories && cached != null) {
            cached.migrated?.let { snapshots.saveHistory(room, it) }
            publishHistory(room.key, cached.history)
        }
    }

    /** Recheck only a previously visible room on the same connection. Do not acquire directoryLock recursively. */
    private fun checkedRoomRead(
        room: HostedGroupRoom,
        call: GroupRpc,
        valid: () -> Boolean = { true },
        onInvalidNotice: (() -> Unit)? = null,
    ): GroupRpc {
        val known = directory[room.profile]?.find { it.key == room.key && it.created } ?: return call
        val profileVersion = profileVersions[room.profile]
        val version = roomVersions[room.key]
        val directoryVersion = directoryRoomVersions[room.key]
        val historyVersion = historyVersions[room.key]
        val follower = following[room.key]
        val request = historyRequests[room.key]

        fun current() =
            allowed(room.profile) &&
                profileVersions[room.profile] == profileVersion &&
                roomVersions[room.key] == version &&
                directoryRoomVersions[room.key] == directoryVersion &&
                historyVersions[room.key] == historyVersion &&
                following[room.key] === follower &&
                historyRequests[room.key] === request &&
                valid()

        return { method, params ->
            try {
                call(method, params)
            } catch (failure: NativeGatewayRpcException) {
                if (failure.reason == "invalid_params" && method == "groups.state" && params.opt("room_id") == room.id) {
                    onInvalidNotice?.invoke()
                    if (current()) {
                        val revision = authoritativeRoomSnapshot(known).effectiveRevision
                        val removal = confirmGroupRemoval(known.copy(revision = revision), onInvalidNotice == null, ::current, call)
                        currentCoroutineContext().ensureActive()
                        if (removal != null && current()) removeVisibleRoom(known, removal)
                    }
                }
                throw failure
            }
        }
    }

    internal suspend fun refreshHistory(
        room: HostedGroupRoom,
        call: GroupRpc,
        warm: Boolean,
    ): HostedGroupHistory? {
        val version = roomVersions[room.key]
        val historyVersion = historyVersions[room.key]
        val previous = histories[room.key]
        val source = deliveryOwner(room.profile)
        val changedSource = source != null && previous?.events?.any { it.sourceOwner.orEmpty() != source } == true
        // A cursor belongs to the physical room that supplied it. Keep its readable preview
        // until the ordinary foreground read can establish the new room's own history.
        if (warm && changedSource) return null
        val follower = following[room.key]
        val request = Any()
        if (!warm) historyRequests[room.key] = request
        var replies: Map<String, GroupReplyStatus>? = null

        fun sameSource() = deliveryOwner(room.profile) == source
        val read = checkedRoomRead(room, call, valid = { sameSource() && (!warm || room.key !in following) })
        val (fresh, history) =
            try {
                groupSnapshot(
                    room,
                    previous?.takeUnless { changedSource } ?: HostedGroupHistory(),
                    if (warm) 1 else Int.MAX_VALUE,
                    onReplies = if (warm) null else ({ replies = it }),
                    sourceOwner = source,
                ) { method, params ->
                    check(sameSource()) { "群聊来源已变化" }
                    read(method, params)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // A stale 403 or room-not-found must not retire the replacement owner's history.
                if (!sameSource()) return null
                throw failure
            }
        val hadPendingBoundedClear = room.key in pendingClearedBoundedPersist
        val encoded =
            if (changedSource ||
                history.cursor != (previous?.cursor ?: 0L) ||
                history.hasMore != (previous?.hasMore ?: false) ||
                history.boundedState != previous?.boundedState ||
                (hadPendingBoundedClear && history.boundedState == null)
            ) {
                withContext(Dispatchers.Default) { groupHistorySnapshot(room, history) }
            } else {
                null
            }
        if (!allowed(room.profile) ||
            roomVersions[room.key] != version ||
            historyVersions[room.key] != historyVersion ||
            deliveryOwner(room.profile) != source ||
            (!warm && (following[room.key] !== follower || historyRequests[room.key] !== request)) ||
            (warm && (room.key in following || histories[room.key] !== previous))
        ) {
            return null
        }
        val previousCursor = previous?.takeUnless { changedSource }?.cursor ?: 0L
        val shouldSaveDisk =
            encoded != null &&
                !history.needsBackfill &&
                (changedSource || history.cursor >= previousCursor) &&
                (!warm || !history.hasMore || previous == null || changedSource || previous.hasMore)
        if (shouldSaveDisk) {
            snapshots.saveHistory(room, encoded)
            pendingClearedBoundedPersist.remove(room.key)
        }
        resultInbox.observeGroup(fresh, history, previous?.cursor?.takeUnless { changedSource })
        val preserveFullMemory =
            previous != null &&
                !changedSource &&
                !previous.warmOnly &&
                !previous.needsBackfill &&
                !history.needsBackfill &&
                (!history.hasMore || previous.hasMore)
        publishHistory(
            room.key,
            if (warm && !preserveFullMemory) {
                history.copy(
                    events = history.events.takeLast(GROUP_PREVIEW_EVENTS),
                    actions = emptyList(),
                    working = false,
                    needsBackfill = history.needsBackfill || history.events.size > GROUP_PREVIEW_EVENTS,
                    warmOnly = true,
                )
            } else if (warm) {
                history.copy(
                    actions = emptyList(),
                    working = false,
                    warmOnly = false,
                )
            } else {
                history.copy(warmOnly = false)
            },
        )
        if (!warm && history.working) {
            replies?.let { speakers[room.key] = fresh.members to it }
        }
        historyCheckedAt[room.key] = SystemClock.elapsedRealtime()
        rememberRoom(fresh)
        return history
    }

    private suspend fun warmHistory(
        room: HostedGroupRoom,
        call: GroupRpc,
        changed: Boolean,
    ) {
        if (room.key in following) return
        if (!changed && historyCheckedAt[room.key]?.let { SystemClock.elapsedRealtime() - it < 30_000L } == true) return
        val version = roomVersions[room.key]
        try {
            restoreHistory(room)
            if (room.key !in following && allowed(room.profile) && roomVersions[room.key] == version) {
                refreshHistory(room, call, warm = true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!closed && failure.groupAccessLost(roomQuery = true) && roomVersions[room.key] == version) forgetRoom(room)
        }
    }

    suspend fun follow(
        room: HostedGroupRoom,
        report: (String?) -> Unit,
    ) {
        val wake = Channel<Unit>(Channel.CONFLATED)
        speakers.remove(room.key)
        historyRequests.remove(room.key)
        following[room.key] = wake
        try {
            restoreHistory(room)
            var pause = 1000L
            while (!closed && following[room.key] === wake) {
                var version = roomVersions[room.key]
                try {
                    ensureHost(room.profile)
                    val hostGateway = gatewayFor(room.profile)
                    coroutineScope {
                        val pushWatcher =
                            launch {
                                hostGateway.groupChanges.collect { hint ->
                                    handleGroupChangeHint(hint)
                                }
                            }
                        try {
                            hostGateway.withRoomReads(room.profile, manual = false, rooms = setOf(room.id)) { call ->
                                while (!closed && following[room.key] === wake) {
                                    version = roomVersions[room.key]
                                    val history = refreshHistory(room, call, warm = false)
                                    if (history == null) {
                                        if (allowed(room.profile) && !missing(room) && following[room.key] === wake) continue
                                        break
                                    }
                                    val pending = pending(room)?.takeUnless { it.accepted }
                                    if (pending != null && pending.confirmedIn(history.events)) {
                                        saveIntent(room.key, pending.copy(accepted = true))
                                    }
                                    report(null)
                                    pause = 1000L
                                    val interval =
                                        if (!history.snapshotConsistent) {
                                            1_000L
                                        } else if (history.changeEvents) {
                                            if (history.working || history.actions.isNotEmpty()) 5_000L else 15_000L
                                        } else {
                                            if (history.working || history.actions.isNotEmpty()) 1_000L else 2_500L
                                        }
                                    withTimeoutOrNull(interval) { wake.receive() }
                                }
                            }
                        } finally {
                            pushWatcher.cancel()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (following[room.key] !== wake) return
                    if (!closed && allowed(room.profile) && !missing(room) && roomVersions[room.key] != version) {
                        continue
                    }
                    if (!closed && (missing(room) || failure.groupAccessLost(roomQuery = true))) {
                        if (!missing(room) && roomVersions[room.key] == version) forgetRoom(room)
                        report(GROUP_ACCESS_LOST)
                        return
                    }
                    histories[room.key]?.let {
                        val updated = it.copy(working = false, driver = false, snapshotConsistent = false)
                        val expectedHistoryVersion = publishHistory(room.key, updated)
                        persistPendingClearedBoundedIfNeeded(room, updated, expectedHistoryVersion)
                    }
                    report(failure.message ?: "群聊暂时无法同步")
                    NativeReconnectWake.pause(pause)
                    pause = (pause * 2).coerceAtMost(15000L)
                }
            }
        } finally {
            var pendingClearPersist: Pair<HostedGroupHistory, Long>? = null
            if (following[room.key] === wake) {
                following.remove(room.key)
                speakers.remove(room.key)
                historyRequests.remove(room.key)
                histories[room.key]?.let {
                    val updated = it.copy(actions = emptyList(), working = false, driver = false, snapshotConsistent = false)
                    val expectedHistoryVersion = publishHistory(room.key, updated)
                    if (updated.boundedState == null && room.key in pendingClearedBoundedPersist) {
                        pendingClearPersist = updated to expectedHistoryVersion
                    }
                }
            }
            wake.close()
            pendingClearPersist?.let { (updated, expectedHistoryVersion) ->
                persistPendingClearedBoundedIfNeeded(room, updated, expectedHistoryVersion, nonCancellable = true)
            }
        }
    }

    private class GroupSendGuard(
        val draftKey: String,
        val profile: String,
        val hostVersion: Long?,
        initialRoom: HostedGroupRoom,
        initialRoomVersion: Long?,
        val followUp: GroupFollowUp?,
        val consumeDraft: Boolean,
    ) {
        @Volatile
        var room: HostedGroupRoom = initialRoom
            private set

        @Volatile
        var roomVersion: Long? = initialRoomVersion
            private set

        @Volatile
        var expectedMethod: String = if (initialRoom.created) "groups.send" else "groups.create"

        fun advanceCreated(
            createdRoom: HostedGroupRoom,
            newRoomVersion: Long?,
        ) {
            room = createdRoom
            roomVersion = newRoomVersion
        }
    }

    private fun verifySendGuard(
        guard: GroupSendGuard,
        method: String? = null,
        requireAttachmentsUpload: Boolean = false,
    ) {
        check(!closed) { "登录状态已变化，消息草稿已保留" }
        ensureHost(guard.profile)
        check(profileVersions[guard.profile] == guard.hostVersion) { "群聊权限或状态已变更，消息草稿已保留，请刷新核对" }
        val currentBound = roomForDraft(guard.draftKey)
        val targetRoom = guard.room
        check(currentBound?.key == targetRoom.key) { "群聊已切换，消息草稿已保留" }
        if (targetRoom.created) {
            check(!missing(targetRoom)) { "群聊已不可访问，消息草稿已保留" }
            check(roomVersions[targetRoom.key] == guard.roomVersion) { "群聊状态已变更，消息草稿已保留，请刷新核对" }
            if (guard.consumeDraft) {
                val source = guard.followUp
                check(source == followUps[targetRoom.key]) { "跟进目标已变化，请重新确认" }
                if (source != null) {
                    check(source.resolve(targetRoom, history(targetRoom)) != null) { "原消息暂不可用，请刷新或取消跟进" }
                }
            }
        } else {
            check(!currentBound.created && currentBound.members == targetRoom.members) {
                "群聊草稿已变更，消息草稿已保留，请重新确认"
            }
            check(roomVersions[targetRoom.key] == guard.roomVersion) { "群聊状态已变更，消息草稿已保留，请刷新核对" }
        }
        if (method != null) {
            val capabilityMessage =
                when (method) {
                    "groups.create" -> "当前群主无法创建群聊，草稿已保留"
                    "groups.attachment.upload" -> "当前群聊无法上传附件，草稿已保留"
                    "groups.send" -> "群聊当前只读，消息草稿已保留"
                    else -> "当前群聊暂不支持此发送操作，草稿已保留"
                }
            check(supports(guard.profile, method)) { capabilityMessage }
        }
        if (requireAttachmentsUpload) {
            check(supports(guard.profile, "groups.attachment.upload")) { "当前群聊无法上传附件，草稿已保留" }
        }
    }

    fun originDraftMarker(roomKey: String): String? = intents[roomKey]?.originDraftMarker

    fun originDraftSlot(roomKey: String): String? = intents[roomKey]?.originDraftSlot

    suspend fun send(
        draftKey: String,
        text: String,
        attachments: List<ComposerAttachment>,
        attempt: GroupSendAttempt,
        consumeDraft: Boolean = true,
        originDraftMarker: String? = null,
        originDraftSlot: String? = null,
    ): HostedGroupRoom {
        val room = requireNotNull(roomForDraft(draftKey)) { "请选择群成员" }
        val source = if (consumeDraft) followUp(room) else null
        return locks.getOrPut(room.key) { Mutex() }.withLock {
            check(!closed) { "登录状态已变化，消息草稿已保留" }
            check(roomForDraft(draftKey)?.key == room.key) { "群聊已切换，消息草稿已保留" }
            ensureHost(room.profile)
            check(!missing(room)) { "群聊已不可访问，消息草稿已保留" }
            val guard =
                GroupSendGuard(
                    draftKey = draftKey,
                    profile = room.profile,
                    hostVersion = profileVersions[room.profile],
                    initialRoom = room,
                    initialRoomVersion = roomVersions[room.key],
                    followUp = source,
                    consumeDraft = consumeDraft,
                )
            val previous = intents[room.key]
            val resuming = previous != null && previous.consumeDraft == consumeDraft && previous.sameDraft(text, attachments)
            attempt.verifyPrevious(previous?.takeIf { resuming })
            if (previous?.accepted == true && resuming) {
                attempt.confirmed()
                return@withLock room
            }
            groupAttachmentError(attachments)?.let { throw IllegalArgumentException(it) }
            if (text.toByteArray().size > 65_536) throw GroupSendBlocked("消息过长，请分段发送")
            val (intent, isNewIntent) =
                when {
                    previous == null ||
                        ((previous.accepted || (previous.payload == null && room.created)) && !resuming) -> {
                        // A plain message starts a new discussion. Reusing even the most recent
                        // thread bypasses lead/auto routing and can supersede an unfinished task.
                        HostedGroupIntent.prepare(
                            room.id,
                            text,
                            attachments,
                            source?.threadId.orEmpty(),
                            consumeDraft,
                            originDraftMarker = originDraftMarker,
                            originDraftSlot = originDraftSlot,
                        ) to true
                    }
                    resuming -> previous to false
                    else -> throw GroupSendBlocked("请先核对上一条群消息")
                }
            // A dropped photo has no other draft. Keep it before even the first network check.
            val keepDrop = isNewIntent && !consumeDraft && attachments.isNotEmpty()
            if (keepDrop) saveIntent(room.key, intent)
            val eligible = seats(room.profile, verifyNow = true)
            verifySendGuard(guard, method = "groups.send", requireAttachmentsUpload = attachments.isNotEmpty())
            if (!room.created) {
                verifySendGuard(guard, method = "groups.create")
                if (room.members.any { !it.isLocal || it.profile !in eligible }) throw GroupSendBlocked("可邀请成员已变更，请重新选择群成员")
            }
            deliver(guard, intent, isNewIntent && !keepDrop, attempt)
        }
    }

    private suspend fun deliver(
        guard: GroupSendGuard,
        intent: HostedGroupIntent,
        isNewIntent: Boolean,
        attempt: GroupSendAttempt,
    ): HostedGroupRoom {
        if (intent.accepted) {
            verifySendGuard(guard)
            return guard.room
        }
        var savedIntent = !isNewIntent
        var outboundFrameAuthorized = false
        val beforeSendCheck: () -> Unit = {
            verifySendGuard(guard, method = guard.expectedMethod)
            outboundFrameAuthorized = true
        }
        val beforeUploadCheck: () -> Unit = {
            guard.expectedMethod = "groups.attachment.upload"
            verifySendGuard(guard, method = "groups.attachment.upload")
        }

        fun ensureIntentSaved(method: String) {
            if (!savedIntent) {
                verifySendGuard(guard, method = method, requireAttachmentsUpload = intent.files.isNotEmpty())
                saveIntent(guard.room.key, intent)
                savedIntent = true
            }
        }

        return try {
            gatewayFor(guard.profile).withGroupConnection(
                beforeSend = beforeSendCheck,
                onMessageWritten = attempt::written,
            ) { call ->
                val created =
                    if (guard.room.created) {
                        guard.room
                    } else {
                        guard.expectedMethod = "groups.create"
                        verifySendGuard(guard, method = "groups.create", requireAttachmentsUpload = intent.files.isNotEmpty())
                        ensureIntentSaved("groups.create")
                        val title =
                            if (guard.room.workroom || guard.room.name != "群聊 · ${guard.room.members.size} 位 Bot") {
                                guard.room.name
                            } else {
                                nativeOpeningTitle(intent.text).ifBlank {
                                    nativeOpeningTitle(guard.room.members.joinToString("、") { it.label })
                                }
                            }
                        val request = guard.room.copy(name = title).createParams()
                        val result =
                            try {
                                call("groups.create", request).getJSONObject("room")
                            } catch (failure: NativeGatewayRpcException) {
                                if (failure.reason in
                                    setOf("invalid_params", "permission_denied", "profile_mismatch")
                                ) {
                                    if (!closed && profileVersions[guard.profile] == guard.hostVersion) {
                                        saveIntent(guard.room.key, null)
                                        savedIntent = false
                                    }
                                }
                                throw failure
                            }
                        val actual = readGroupRoom(guard.profile, result).copy(workroom = guard.room.workroom)
                        require(actual.id == guard.room.id) { "建群回执不匹配" }
                        verifySendGuard(guard)
                        val oldKey = guard.room.key
                        bind(guard.draftKey, actual)
                        rememberRoom(actual)
                        if (actual.key != oldKey && intents[oldKey]?.id == intent.id) {
                            saveIntent(actual.key, intents[oldKey])
                            saveIntent(oldKey, null)
                        }
                        guard.advanceCreated(actual, roomVersions[actual.key])
                        verifySendGuard(guard, method = "groups.send", requireAttachmentsUpload = intent.files.isNotEmpty())
                        actual
                    }
                val exact =
                    if (intent.payload != null) {
                        verifySendGuard(guard, method = "groups.send")
                        intent
                    } else {
                        if (intent.files.isNotEmpty()) {
                            guard.expectedMethod = "groups.attachment.upload"
                            verifySendGuard(guard, method = "groups.attachment.upload")
                            ensureIntentSaved("groups.attachment.upload")
                        } else {
                            guard.expectedMethod = "groups.send"
                            verifySendGuard(guard, method = "groups.send")
                        }
                        val prepared = prepareGroupPayload(intent, call, blobs::read, beforeUpload = beforeUploadCheck)
                        guard.expectedMethod = "groups.send"
                        verifySendGuard(guard, method = "groups.send")
                        intent.copy(payload = prepared).also {
                            saveIntent(created.key, it)
                            savedIntent = true
                        }
                    }
                if (intents[created.key]?.accepted != true) {
                    guard.expectedMethod = "groups.send"
                    verifySendGuard(guard, method = "groups.send")
                    ensureIntentSaved("groups.send")
                    attempt.send(exact, call)
                    verifySendGuard(guard)
                    saveIntent(created.key, exact.copy(accepted = true))
                    following[created.key]?.trySend(Unit)
                } else {
                    attempt.confirmed()
                }
                verifySendGuard(guard)
                created
            }
        } catch (failure: Exception) {
            val key = guard.room.key
            val current = intents[key]
            if (savedIntent && !closed && current?.id == intent.id && !current.accepted) {
                // Roll back a prepared payload only if this message never left the client
                // or the server explicitly denied admission. Keep the original id for uploads.
                if (attempt.delivery == GroupMessageDelivery.NotSent && intent.payload == null) {
                    val keep = if (isNewIntent && !outboundFrameAuthorized) null else intent
                    if (current != keep) runCatching { saveIntent(key, keep) }
                }
            }
            throw failure
        }
    }

    private suspend fun triggerFreshRefresh(
        room: HostedGroupRoom,
        expectedRoomVersion: Long?,
    ) {
        if (closed || !allowed(room.profile) || missing(room)) return
        val activeFollower = following[room.key]
        if (activeFollower != null) {
            activeFollower.trySend(Unit)
            return
        }
        val latestRoom = directory[room.profile]?.find { it.key == room.key } ?: room
        try {
            gatewayFor(room.profile).withGroupConnection { call ->
                refreshHistory(latestRoom, call, warm = false)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is ApiException && failure.httpCode == 401) throw failure
            if (!closed && failure.groupAccessLost(roomQuery = true) && roomVersions[room.key] == expectedRoomVersion) {
                forgetRoom(room)
            }
        }
    }

    suspend fun act(
        room: HostedGroupRoom,
        action: HostedGroupAction,
        choice: String = "",
    ) {
        check(!closed) { "登录状态已变化" }
        ensureHost(room.profile)
        check(room.created && !missing(room)) { "群聊已不可访问" }
        val startProfileVersion = profileVersions[room.profile]
        val startRoomVersion = roomVersions[room.key]
        val initialHistory = history(room)
        require(
            action.generation > 0 &&
                action.memberId.isNotBlank() &&
                action.taskId.isNotBlank() &&
                initialHistory.actions.any { it.sameCard(action) } &&
                action in initialHistory.actions,
        ) { "这个请求已更新" }
        val params = action.params(room.id)
        if (action.kind == "approval") {
            val approval = action.approval
            require(
                choice in groupApprovalChoices &&
                    action.requestId.isNotBlank() &&
                    approval != null &&
                    choice in approval.choices &&
                    (!approval.editUnavailable || choice == "deny"),
            ) { "当前群聊审批不支持此选项" }
            params.put("choice", choice).put("request_id", action.requestId)
        }
        val method = action.method
        check(supports(room.profile, method) && initialHistory.driver) { "当前群聊无法处理这项待办" }
        val dedupKey = "${room.key}:${action.kind}:${action.memberId}:${action.taskId}:${action.generation}:${action.requestId}"
        val acquired = synchronized(actionLock) { inFlightActions.add(dedupKey) }
        if (!acquired) return
        try {
            gatewayFor(room.profile).withGroupConnection(
                beforeSend = {
                    check(!closed) { "登录状态已变化" }
                    ensureHost(room.profile)
                    check(room.created && !missing(room)) { "群聊已不可访问" }
                    check(
                        profileVersions[room.profile] == startProfileVersion &&
                            roomVersions[room.key] == startRoomVersion,
                    ) { "群聊状态已变更，请刷新核对" }
                    val currentHistory = history(room)
                    check(supports(room.profile, method) && currentHistory.driver) { "当前群聊无法处理这项待办" }
                    val liveAction = currentHistory.actions.firstOrNull { it.sameCard(action) }
                    check(liveAction != null) { "这个请求已更新" }
                    if (action.kind == "approval") {
                        val currentApproval = liveAction.approval
                        check(
                            choice in groupApprovalChoices &&
                                action.requestId.isNotBlank() &&
                                currentApproval != null &&
                                choice in currentApproval.choices &&
                                (!currentApproval.editUnavailable || choice == "deny"),
                        ) { "当前群聊审批不支持此选项" }
                    }
                },
            ) { call ->
                call(method, params)
            }
            if (!closed && allowed(room.profile) && !missing(room)) {
                following[room.key]?.trySend(Unit)
            }
        } finally {
            synchronized(actionLock) { inFlightActions.remove(dedupKey) }
        }
    }

    suspend fun updateMembers(
        room: HostedGroupRoom,
        selectedProfiles: List<String>,
        labels: Map<String, String> = emptyMap(),
        eventId: String = UUID.randomUUID().toString(),
    ): HostedGroupRoom =
        locks.getOrPut(room.key) { Mutex() }.withLock {
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(room.created && !missing(room)) { "群聊已不可访问" }
            val currentRoom = directory[room.profile]?.find { it.key == room.key } ?: room
            val baseline = currentRoomWriteBaseline(room)
            val eligible = seats(room.profile, verifyNow = true)
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(!missing(room) && currentRoomWriteBaseline(room).sameRoomStateAs(baseline)) { "群聊状态已变更，请刷新核对" }
            check(room.members == baseline.members) { "群成员已变化，请重新核对" }
            check(manageCapabilities(room).canUpdateMembers) { "请在讨论结束后刷新并核对群成员" }
            val effectiveRoom =
                currentRoom.copy(
                    revision = baseline.effectiveRevision,
                    context = baseline.effectiveContext,
                    contextLoaded = baseline.contextLoaded,
                    hasPeerOrUnknownMembers = baseline.hasPeerOrUnknownMembers,
                )
            val expectedRevision = checkNotNull(baseline.effectiveRevision) { "缺少群聊版本号，请刷新核对" }
            val hostVersion = profileVersions[room.profile]
            val roomVersion = roomVersions[room.key]
            var writeSent = false
            val updated =
                gatewayFor(room.profile).withGroupConnection(
                    beforeSend = {
                        check(!closed) { "登录状态已变化" }
                        ensureHost(room.profile)
                        check(
                            !missing(room) &&
                                profileVersions[room.profile] == hostVersion &&
                                roomVersions[room.key] == roomVersion,
                        ) { "群聊状态已变更，请刷新核对" }
                        if (!writeSent) {
                            check(manageCapabilities(room).canUpdateMembers) {
                                "请在讨论结束后刷新并核对群成员"
                            }
                            check(currentRoomWriteBaseline(room).sameRoomStateAs(baseline)) {
                                "群聊状态已变更，请刷新核对"
                            }
                        }
                    },
                ) { call ->
                    updateGroupMembersRoom(
                        effectiveRoom,
                        expectedRevision,
                        selectedProfiles,
                        eligible,
                        eventId,
                        call = { method, params ->
                            call(method, params).also {
                                if (method == "groups.members.update") writeSent = true
                            }
                        },
                        labels = labels,
                    )
                }
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(profileVersions[room.profile] == hostVersion && roomVersions[room.key] == roomVersion && !missing(room)) {
                "群聊状态已变更，请刷新核对"
            }
            val live = currentRoomWriteBaseline(room)
            if (live.historyVersion != baseline.historyVersion ||
                live.directoryRoomVersion != baseline.directoryRoomVersion ||
                !live.sameRoomStateAs(baseline)
            ) {
                val liveMatchesUpdated =
                    sameRoomMembers(
                        live.members,
                        live.hasPeerOrUnknownMembers,
                        updated.members,
                        updated.hasPeerOrUnknownMembers,
                    )
                val liveMatchesBaseline =
                    sameRoomMembers(
                        live.members,
                        live.hasPeerOrUnknownMembers,
                        baseline.members,
                        baseline.hasPeerOrUnknownMembers,
                    ) &&
                        sameRoomContext(
                            live.effectiveContext,
                            live.contextLoaded,
                            baseline.effectiveContext,
                            baseline.contextLoaded,
                        )
                val revisionSurpassed =
                    live.effectiveRevision != null &&
                        updated.revision != null &&
                        live.effectiveRevision > updated.revision
                val benignRefresh =
                    liveMatchesUpdated ||
                        (!revisionSurpassed && live.effectiveRevision == baseline.effectiveRevision && liveMatchesBaseline)
                triggerFreshRefresh(room, roomVersion)
                check(benignRefresh) { "群聊状态已变更，请刷新核对" }
                return@withLock if (liveMatchesUpdated) {
                    directory[room.profile]?.find { it.key == room.key } ?: updated
                } else {
                    updated
                }
            }
            roomVersions[room.key] = (roomVersions[room.key] ?: 0) + 1
            rememberRoom(updated)
            following[room.key]?.trySend(Unit)
            updated
        }

    suspend fun updateContext(
        room: HostedGroupRoom,
        draft: HostedGroupContextDraft,
        eventId: String = UUID.randomUUID().toString(),
        expected: HostedGroupRoomContext? = null,
    ): HostedGroupRoom =
        locks.getOrPut(room.key) { Mutex() }.withLock {
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(room.created && !missing(room)) { "群聊已不可访问" }
            check(manageCapabilities(room).canEditContext) { "暂时无法编辑群目标和笔记" }
            val currentRoom = directory[room.profile]?.find { it.key == room.key } ?: room
            val baseline = currentRoomWriteBaseline(room)
            if (expected != null && !sameRoomContext(expected, true, baseline.effectiveContext, baseline.contextLoaded)) {
                throw ApiException("群信息已变化", 409)
            }
            val effectiveRoom =
                currentRoom.copy(
                    revision = baseline.effectiveRevision,
                    context = baseline.effectiveContext,
                    contextLoaded = baseline.contextLoaded,
                    hasPeerOrUnknownMembers = baseline.hasPeerOrUnknownMembers,
                )
            val hostVersion = profileVersions[room.profile]
            val roomVersion = roomVersions[room.key]
            var writeSent = false
            val updated =
                gatewayFor(room.profile).withGroupConnection(
                    beforeSend = {
                        check(!closed) { "登录状态已变化" }
                        ensureHost(room.profile)
                        check(
                            !missing(room) &&
                                profileVersions[room.profile] == hostVersion &&
                                roomVersions[room.key] == roomVersion,
                        ) { "群聊状态已变更，请刷新核对" }
                        if (!writeSent) {
                            check(manageCapabilities(room).canEditContext) { "暂时无法编辑群目标和笔记" }
                            check(currentRoomWriteBaseline(room).sameRoomStateAs(baseline)) {
                                "群聊状态已变更，请刷新核对"
                            }
                        }
                    },
                ) { call ->
                    // groups.context has no expected_revision. Check the live snapshot immediately before sending.
                    val fresh = readGroupStateRoom(room.profile, call("groups.state", JSONObject().put("room_id", room.id)))
                    if (fresh.id != room.id ||
                        !sameRoomContext(fresh.context, fresh.contextLoaded, baseline.effectiveContext, baseline.contextLoaded) ||
                        !sameRoomMembers(
                            fresh.members,
                            fresh.hasPeerOrUnknownMembers,
                            baseline.members,
                            baseline.hasPeerOrUnknownMembers,
                        ) ||
                        currentRoom.authorityGateway != null &&
                        currentRoom.authorityGateway != fresh.authorityGateway ||
                        currentRoom.authorityEpoch != null &&
                        currentRoom.authorityEpoch != fresh.authorityEpoch
                    ) {
                        return@withGroupConnection null
                    }
                    updateGroupContextRoom(
                        effectiveRoom,
                        draft,
                        eventId,
                        call = { method, params ->
                            call(method, params).also {
                                if (method == "groups.context") writeSent = true
                            }
                        },
                    )
                } ?: run {
                    triggerFreshRefresh(room, roomVersion)
                    throw ApiException("群信息已变化", 409)
                }
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(profileVersions[room.profile] == hostVersion && roomVersions[room.key] == roomVersion && !missing(room)) {
                "群聊状态已变更，请刷新核对"
            }
            val live = currentRoomWriteBaseline(room)
            if (live.historyVersion != baseline.historyVersion ||
                live.directoryRoomVersion != baseline.directoryRoomVersion ||
                !live.sameRoomStateAs(baseline)
            ) {
                val liveMatchesUpdated =
                    sameRoomContext(
                        live.effectiveContext,
                        live.contextLoaded,
                        updated.context,
                        updated.contextLoaded,
                    )
                val liveMatchesBaseline =
                    sameRoomContext(
                        live.effectiveContext,
                        live.contextLoaded,
                        baseline.effectiveContext,
                        baseline.contextLoaded,
                    ) &&
                        sameRoomMembers(
                            live.members,
                            live.hasPeerOrUnknownMembers,
                            baseline.members,
                            baseline.hasPeerOrUnknownMembers,
                        )
                val revisionSurpassed =
                    live.effectiveRevision != null &&
                        updated.revision != null &&
                        live.effectiveRevision > updated.revision
                val benignRefresh =
                    liveMatchesUpdated ||
                        (!revisionSurpassed && live.effectiveRevision == baseline.effectiveRevision && liveMatchesBaseline)
                triggerFreshRefresh(room, roomVersion)
                check(benignRefresh) { "群聊状态已变更，请刷新核对" }
                return@withLock if (liveMatchesUpdated) {
                    directory[room.profile]?.find { it.key == room.key } ?: updated
                } else {
                    updated
                }
            }
            roomVersions[room.key] = (roomVersions[room.key] ?: 0) + 1
            rememberRoom(updated)
            histories[room.key]?.let { current ->
                val updatedHistory =
                    current.copy(
                        roomContext = updated.context,
                        roomRevision = updated.revision,
                        contextLoaded = updated.contextLoaded,
                    )
                val expectedHistoryVersion = publishHistory(room.key, updatedHistory)
                persistPendingClearedBoundedIfNeeded(updated, updatedHistory, expectedHistoryVersion)
            }
            following[room.key]?.trySend(Unit)
            updated
        }

    suspend fun continueDiscussion(
        room: HostedGroupRoom,
        expectedDiscussionEventId: String? = null,
    ) = continueDiscussionInternal(room, expectedDiscussionEventId) { target, cleared ->
        withContext(Dispatchers.Default) { groupHistorySnapshot(target, cleared) }
    }

    internal suspend fun continueDiscussionInternal(
        room: HostedGroupRoom,
        expectedDiscussionEventId: String? = null,
        encodeHistory: suspend (HostedGroupRoom, HostedGroupHistory) -> String,
    ) {
        locks.getOrPut(room.key) { Mutex() }.withLock {
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(room.created && !missing(room)) { "群聊已不可访问" }
            check(manageCapabilities(room).canContinue) { "当前群聊未处于可继续讨论状态" }
            val bounded = history(room).boundedState
            if (expectedDiscussionEventId != null) {
                val requested = expectedDiscussionEventId.trim()
                check(requested.isNotEmpty() && bounded?.discussionEventId == requested) {
                    "该讨论状态已更新，请刷新后确认是否仍需继续"
                }
            }
            val targetId = checkNotNull(bounded?.discussionEventId?.takeIf { it.isNotBlank() }) { "当前没有可继续的受限讨论事件" }
            val hostVersion = profileVersions[room.profile]
            val roomVersion = roomVersions[room.key]
            gatewayFor(room.profile).withGroupConnection(
                beforeSend = {
                    check(!closed) { "登录状态已变化" }
                    ensureHost(room.profile)
                    check(
                        !missing(room) &&
                            profileVersions[room.profile] == hostVersion &&
                            roomVersions[room.key] == roomVersion,
                    ) { "群聊状态已变更，请刷新核对" }
                    check(manageCapabilities(room).canContinue) { "当前群聊未处于可继续讨论状态" }
                    check(history(room).boundedState?.discussionEventId == targetId) {
                        "该讨论状态已更新，请刷新后确认是否仍需继续"
                    }
                },
            ) { call ->
                continueGroupDiscussionRoom(room, bounded, call, expectedDiscussionEventId)
            }
            if (!closed &&
                allowed(room.profile) &&
                profileVersions[room.profile] == hostVersion &&
                roomVersions[room.key] == roomVersion &&
                !missing(room)
            ) {
                histories[room.key]?.let { current ->
                    if (current.boundedState?.discussionEventId == targetId) {
                        val updatedRoomVersion = (roomVersions[room.key] ?: 0) + 1
                        roomVersions[room.key] = updatedRoomVersion
                        val cleared = current.copy(boundedState = null)
                        pendingClearedBoundedPersist.add(room.key)
                        val expectedHistoryVersion = publishHistory(room.key, cleared)
                        val encoded = encodeHistory(room, cleared)
                        if (!closed &&
                            allowed(room.profile) &&
                            profileVersions[room.profile] == hostVersion &&
                            roomVersions[room.key] == updatedRoomVersion &&
                            !missing(room) &&
                            histories[room.key] === cleared &&
                            historyVersions[room.key] == expectedHistoryVersion
                        ) {
                            snapshots.saveHistory(room, encoded)
                            pendingClearedBoundedPersist.remove(room.key)
                        } else if (!closed &&
                            allowed(room.profile) &&
                            profileVersions[room.profile] == hostVersion &&
                            roomVersions[room.key] == updatedRoomVersion &&
                            !missing(room) &&
                            room.key in pendingClearedBoundedPersist
                        ) {
                            val latest = histories[room.key]
                            val latestVersion = historyVersions[room.key]
                            if (latest != null && latest.boundedState == null && latestVersion != null) {
                                persistPendingClearedBoundedIfNeeded(room, latest, latestVersion)
                            }
                        }
                    }
                }
            }
            if (!closed && allowed(room.profile) && !missing(room)) {
                following[room.key]?.trySend(Unit)
            }
        }
    }

    suspend fun renameRoom(
        room: HostedGroupRoom,
        newName: String,
        eventId: String = UUID.randomUUID().toString(),
    ): HostedGroupRoom =
        locks.getOrPut(room.key) { Mutex() }.withLock {
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(room.created && !missing(room)) { "群聊已不可访问" }
            check(manageCapabilities(room).canRename) { "暂时无法修改群名" }
            val baseline = currentRoomWriteBaseline(room)
            val hostVersion = profileVersions[room.profile]
            val roomVersion = roomVersions[room.key]
            var writeSent = false
            val updated =
                gatewayFor(room.profile).withGroupConnection(
                    beforeSend = {
                        check(!closed) { "登录状态已变化" }
                        ensureHost(room.profile)
                        check(room.created && !missing(room)) { "群聊已不可访问" }
                        check(
                            profileVersions[room.profile] == hostVersion &&
                                roomVersions[room.key] == roomVersion,
                        ) { "群聊状态已变更，请刷新核对" }
                        if (!writeSent) {
                            check(manageCapabilities(room).canRename) { "暂时无法修改群名" }
                        }
                    },
                ) { call ->
                    renameGroupRoom(
                        room,
                        newName,
                        eventId,
                        call = { method, params ->
                            call(method, params).also {
                                if (method == "groups.rename") writeSent = true
                            }
                        },
                    )
                }
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(profileVersions[room.profile] == hostVersion && roomVersions[room.key] == roomVersion && !missing(room)) {
                "群聊状态已变更，请刷新核对"
            }
            val live = currentRoomWriteBaseline(room)
            val foregroundAdvanced =
                live.historyVersion != baseline.historyVersion ||
                    live.directoryRoomVersion != baseline.directoryRoomVersion ||
                    !live.sameControlStateAs(baseline)
            if (foregroundAdvanced) {
                triggerFreshRefresh(room, roomVersion)
                return@withLock directory[room.profile]?.find { it.key == room.key } ?: updated
            }
            roomVersions[room.key] = (roomVersions[room.key] ?: 0) + 1
            rememberRoom(updated)
            following[room.key]?.trySend(Unit)
            updated
        }

    suspend fun stopRoom(
        room: HostedGroupRoom,
        cancelId: String = UUID.randomUUID().toString(),
    ) {
        locks.getOrPut(room.key) { Mutex() }.withLock {
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(room.created && !missing(room)) { "群聊已不可访问" }
            check(manageCapabilities(room).canStop) { "暂时无法停止全组任务" }
            val baseline = currentRoomWriteBaseline(room)
            val hostVersion = profileVersions[room.profile]
            val roomVersion = roomVersions[room.key]
            var writeSent = false
            val readback =
                gatewayFor(room.profile).withGroupConnection(
                    beforeSend = {
                        check(!closed) { "登录状态已变化" }
                        ensureHost(room.profile)
                        check(room.created && !missing(room)) { "群聊已不可访问" }
                        check(
                            profileVersions[room.profile] == hostVersion &&
                                roomVersions[room.key] == roomVersion,
                        ) { "群聊状态已变更，请刷新核对" }
                        if (!writeSent) {
                            check(manageCapabilities(room).canStop) { "暂时无法停止全组任务" }
                        }
                    },
                ) { call ->
                    stopGroupRoom(
                        room,
                        cancelId,
                        call = { method, params ->
                            call(method, params).also {
                                if (method == "groups.stop") writeSent = true
                            }
                        },
                    )
                }
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(profileVersions[room.profile] == hostVersion && roomVersions[room.key] == roomVersion && !missing(room)) {
                "群聊状态已变更，请刷新核对"
            }
            val live = currentRoomWriteBaseline(room)
            val foregroundAdvanced =
                live.historyVersion != baseline.historyVersion ||
                    live.directoryRoomVersion != baseline.directoryRoomVersion ||
                    !live.sameControlStateAs(baseline)
            if (foregroundAdvanced) {
                triggerFreshRefresh(room, roomVersion)
                val latestWorking = histories[room.key]?.working ?: readback.working
                check(!latestWorking) { "停止请求已发送，成员仍在工作，请刷新核对" }
                return@withLock
            }
            roomVersions[room.key] = (roomVersions[room.key] ?: 0) + 1
            rememberRoom(readback.room)
            histories[room.key]?.let { current ->
                val updatedHistory =
                    current.copy(
                        working = readback.working,
                        actions = readback.actions,
                    )
                val expectedHistoryVersion = publishHistory(room.key, updatedHistory)
                persistPendingClearedBoundedIfNeeded(readback.room, updatedHistory, expectedHistoryVersion)
            }
            following[room.key]?.trySend(Unit)
            check(!readback.working) { "停止请求已发送，成员仍在工作，请刷新核对" }
        }
    }

    suspend fun disbandRoom(
        room: HostedGroupRoom,
        cancelId: String = UUID.randomUUID().toString(),
    ) {
        locks.getOrPut(room.key) { Mutex() }.withLock {
            check(!closed) { "登录状态已变化" }
            ensureHost(room.profile)
            check(room.created && !missing(room)) { "群聊已不可访问" }
            check(manageCapabilities(room).canDisband) { "暂时无法解散群聊" }
            val hostVersion = profileVersions[room.profile]
            val roomVersion = roomVersions[room.key]
            var writeSent = false
            gatewayFor(room.profile).withGroupConnection(
                beforeSend = {
                    check(!closed) { "登录状态已变化" }
                    ensureHost(room.profile)
                    check(profileVersions[room.profile] == hostVersion) { "群聊状态已变更，请刷新核对" }
                    if (!writeSent) {
                        check(room.created && !missing(room)) { "群聊已不可访问" }
                        check(roomVersions[room.key] == roomVersion) { "群聊状态已变更，请刷新核对" }
                        check(manageCapabilities(room).canDisband) { "暂时无法解散群聊" }
                    }
                },
            ) { call ->
                disbandGroupRoom(
                    room,
                    cancelId,
                    call = { method, params ->
                        call(method, params).also {
                            if (method == "groups.disband") writeSent = true
                        }
                    },
                )
            }
            if (!closed && profileVersions[room.profile] == hostVersion && roomVersions[room.key] == roomVersion) {
                if (intents.containsKey(room.key)) saveIntent(room.key, null)
                if (room.key in followUps) {
                    write("reply:${room.key}", null)
                    followUps.remove(room.key)
                }
                draftKeyFor(room)?.let { bind(it, null) }
                forgetRoom(room)
            }
        }
    }

    suspend fun download(
        room: HostedGroupRoom,
        event: HostedGroupEvent,
        file: HostedGroupFile,
        allowed: () -> Boolean = { true },
    ): ByteArray {
        check(ownsDelivery(room, event) && allowed()) { "原消息已变化，请刷新群聊" }
        ensureHost(room.profile)
        val hostVersion = profileVersions[room.profile]
        val roomVersion = roomVersions[room.key]
        check(!missing(room)) { "来源群已不可访问" }
        check(supports(room.profile, "groups.attachment.download")) { "当前群聊无法下载附件" }
        require(file in event.files && file.size in 1L..MAX_COMPOSER_ATTACHMENT_BYTES.toLong()) { "附件超过手机连接可下载的大小" }
        val response =
            gatewayFor(room.profile).readGroupFile(
                room.profile,
                JSONObject()
                    .put("room_id", room.id)
                    .put("event_id", event.id)
                    .put("attachment_id", file.id),
            ) {
                profileVersions[room.profile] == hostVersion &&
                    roomVersions[room.key] == roomVersion &&
                    !missing(room) &&
                    ownsDelivery(room, event) &&
                    allowed()
            }
        require(groupFile(response) == file) { "群附件回执不匹配" }
        val bytes =
            withContext(Dispatchers.IO) {
                Base64.getDecoder().decode(response.getString("data_base64")).also {
                    require(it.size.toLong() == file.size) { "群附件大小不匹配" }
                }
            }
        ensureHost(room.profile)
        check(
            profileVersions[room.profile] == hostVersion &&
                roomVersions[room.key] == roomVersion &&
                !missing(room) &&
                ownsDelivery(room, event) &&
                allowed(),
        ) { "来源群已不可访问" }
        return bytes
    }

    /** Resolve a saved decision's attachment list even after the short history cache has rotated. */
    suspend fun sourceEvent(
        room: HostedGroupRoom,
        location: GroupEventLocation,
        seq: Long,
    ): HostedGroupEvent {
        val version = roomVersions[room.key]
        val hostVersion = profileVersions[room.profile]
        val source = checkNotNull(deliveryOwner(room.profile)) { "来源群待核对" }

        fun accessible() =
            !closed &&
                allowed(room.profile) &&
                roomVersions[room.key] == version &&
                profileVersions[room.profile] == hostVersion &&
                deliveryOwner(room.profile) == source &&
                rooms.any { it.key == location.roomKey && it.key == room.key }
        check(accessible() && seq > 0) { "来源群已不可访问" }

        fun matching(events: List<HostedGroupEvent>) = events.singleOrNull { it.seq == seq && it.id == location.eventId && !it.notice }
        restoreHistory(room)
        check(accessible()) { "来源群已不可访问" }
        matching(history(room).events)?.takeIf { it.files.isNotEmpty() && ownsDelivery(room, it) }?.let { return it }
        val response =
            try {
                gatewayFor(room.profile).callGroup(
                    "groups.log",
                    JSONObject().put("room_id", room.id).put("since_seq", seq - 1).put("limit", 1),
                )
            } catch (failure: Exception) {
                if (accessible() && failure.groupAccessLost(roomQuery = true)) forgetRoom(room)
                throw failure
            }
        check(accessible()) { "来源群已不可访问" }
        val event =
            checkNotNull(matching(groupObjects(response.getJSONArray("events")).mapNotNull { groupEvent(room, it) })) {
                "原始证据消息已不可访问"
            }
        return if (source.isEmpty()) event else event.copy(sourceOwner = source)
    }

    fun reading(room: HostedGroupRoom): Pair<Long, Int>? {
        val raw = storage.getString("position:${room.key}", null)?.split(",") ?: return null
        return (raw.firstOrNull()?.toLongOrNull() ?: return null) to (raw.getOrNull(1)?.toIntOrNull() ?: 0)
    }

    fun saveReading(
        room: HostedGroupRoom,
        seq: Long?,
        offset: Int,
    ) {
        if (closed) return
        val key = "position:${room.key}"
        val value = seq?.let { "$it,$offset" }
        if (storage.getString(key, null) != value) storage.edit().putString(key, value).apply()
    }

    fun close() {
        closedFlag = true
        closed = true
        noticeGrant = null
        for (roomKey in histories.keys.toList()) {
            historyVersions[roomKey] = (historyVersions[roomKey] ?: 0L) + 1L
            historyUpdatedSeq[roomKey] = ++stateClock
        }
        for (roomList in directory.values.toList()) {
            for (room in roomList) {
                directoryRoomVersions[room.key] = (directoryRoomVersions[room.key] ?: 0L) + 1L
                directoryUpdatedSeq[room.key] = ++stateClock
            }
        }
        pendingClearedBoundedPersist.clear()
        histories.clear()
        historyRequests.clear()
        speakers.clear()
        directory.clear()
        rosters.clear()
        capabilitiesByProfile.clear()
        synchronized(actionLock) { inFlightActions.clear() }
        synchronized(seenBroadcastsLock) { seenBroadcasts.clear() }
        val activeRoomLists =
            synchronized(roomListLock) {
                inFlightRoomLists.clear()
                activeRoomListJobs.values.flatten().also { activeRoomListJobs.clear() }
            }
        activeRoomLists.forEach { it.cancel() }
        refreshScope.cancel()
        peerVault.clear()
        peerTimers.cancel()
    }

    fun clearSnapshots() {
        close()
        val editor = storage.edit()
        for ((key, room) in bindings.toMap()) {
            if (room.created) {
                val destination =
                    room.copy(
                        name = "群聊",
                        members = emptyList(),
                        updatedAt = 0L,
                        needsAction = false,
                        context = HostedGroupRoomContext(),
                        contextLoaded = false,
                    )
                bindings[key] = destination
                editor.putString("bind:$key", destination.saved().toString())
            }
        }
        editor.apply()
        snapshots.clear()
    }
}

internal const val GROUP_ACCESS_LOST = "群聊已不可访问"
