package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal const val MAX_SAFE_INBOX_EPOCH_SEC = 253_402_300_799L // 9999-12-31T23:59:59Z

internal fun sanitizeInboxEpochSec(raw: Any?): Long {
    val candidate =
        when (raw) {
            is Long -> raw
            is Int -> raw.toLong()
            is Double ->
                if (raw.isFinite() && raw > 0.0 && raw <= MAX_SAFE_INBOX_EPOCH_SEC.toDouble()) {
                    raw.toLong()
                } else {
                    0L
                }
            else -> 0L
        }
    return if (candidate in 1L..MAX_SAFE_INBOX_EPOCH_SEC) candidate else 0L
}

internal fun RoutinesInboxItem.normalizedForComparison(): RoutinesInboxItem {
    val cleanJobId = jobId.trim()
    val cleanJobName = jobName.trim().ifBlank { cleanJobId.ifBlank { "定时任务" } }
    return copy(
        jobId = cleanJobId,
        jobName = cleanJobName,
        preview = preview.trim(),
        unread = !running && unread,
    )
}

internal fun RoutinesInboxItem.matchesVerifiedSchedule(
    other: RoutinesInboxItem,
    requireSameUnread: Boolean = true,
): Boolean =
    sessionId == other.sessionId &&
        profile == other.profile &&
        jobId.trim() == other.jobId.trim() &&
        jobName.trim() == other.jobName.trim() &&
        deliveredAtEpochSec == other.deliveredAtEpochSec &&
        preview.trim() == other.preview.trim() &&
        running == other.running &&
        (!requireSameUnread || unread == other.unread)

internal fun parseRoutinesInboxItem(
    profile: String,
    row: JSONObject,
): RoutinesInboxItem? {
    if (row.has("profile") && row.opt("profile") != profile) {
        throw NativeGatewayRpcException(4003, "profile_mismatch")
    }
    val sid =
        (row.opt("session_id") as? String)
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.any(Char::isISOControl) }
            ?: return null
    val jobId = (row.opt("job_id") as? String)?.trim().orEmpty()
    val jobName = (row.opt("job_name") as? String)?.trim().orEmpty().ifBlank { jobId.ifBlank { "定时任务" } }
    val deliveredAt = sanitizeInboxEpochSec(row.opt("delivered_at"))
    val preview = (row.opt("preview") as? String)?.trim().orEmpty()
    // Fail-closed: missing or non-Boolean `running` never marks a run completed or continuable.
    val running = (row.opt("running") as? Boolean) ?: true
    val unread = !running && (row.opt("unread") as? Boolean ?: false)
    return RoutinesInboxItem(
        sessionId = sid,
        profile = profile,
        jobId = jobId,
        jobName = jobName,
        deliveredAtEpochSec = deliveredAt,
        preview = preview,
        unread = unread,
        running = running,
    )
}

internal fun deduplicateRoutinesInboxItems(items: List<RoutinesInboxItem>): List<RoutinesInboxItem> {
    if (items.size <= 1) return items.map { it.normalizedForComparison() }
    val byKey = LinkedHashMap<Pair<String, String>, RoutinesInboxItem>(items.size)
    for (raw in items) {
        val candidate = raw.normalizedForComparison()
        val key = candidate.profile to candidate.sessionId
        val existing = byKey[key]
        if (existing == null || shouldReplaceInboxItem(existing, candidate)) {
            byKey[key] = candidate
        }
    }
    return byKey.values.sortedWith(
        compareByDescending<RoutinesInboxItem> { it.deliveredAtEpochSec }
            .thenBy { it.profile }
            .thenBy { it.sessionId },
    )
}

private fun shouldReplaceInboxItem(
    existing: RoutinesInboxItem,
    candidate: RoutinesInboxItem,
): Boolean {
    if (candidate.deliveredAtEpochSec != existing.deliveredAtEpochSec) {
        return candidate.deliveredAtEpochSec > existing.deliveredAtEpochSec
    }
    // Fail-closed at identical delivery timestamp: keep running visibility rather than assuming completion.
    if (candidate.running != existing.running) return candidate.running
    if (candidate.preview.length != existing.preview.length) {
        return candidate.preview.length > existing.preview.length
    }
    return candidate.unread && !existing.unread
}

internal interface RoutinesInboxGateway {
    val dashboardOrigin: String
    val authenticationGeneration: Long

    suspend fun <T> withProfileWorkspace(
        profile: String,
        expectedAuthentication: Long,
        block: suspend (
            contract: NativeChatContract,
            connectionGeneration: Long,
            call: suspend (method: String, params: JSONObject) -> JSONObject,
        ) -> T,
    ): T

    suspend fun callInboxRead(
        profile: String,
        sessionId: String,
        read: Boolean,
        expectedAuthentication: Long,
        beforeSend: () -> Unit,
    ): JSONObject
}

private class NativeRoutinesInboxGateway(
    private val gateway: NativeGateway,
) : RoutinesInboxGateway {
    override val dashboardOrigin: String get() = gateway.origin.toString()
    override val authenticationGeneration: Long get() = gateway.authenticationGeneration

    override suspend fun <T> withProfileWorkspace(
        profile: String,
        expectedAuthentication: Long,
        block: suspend (
            contract: NativeChatContract,
            connectionGeneration: Long,
            call: suspend (method: String, params: JSONObject) -> JSONObject,
        ) -> T,
    ): T =
        gateway.withProfileWorkspace(profile, expectedAuthentication = expectedAuthentication) { handle, connGen ->
            block(handle.contract, connGen) { method, params -> handle.call(method, params) }
        }

    override suspend fun callInboxRead(
        profile: String,
        sessionId: String,
        read: Boolean,
        expectedAuthentication: Long,
        beforeSend: () -> Unit,
    ): JSONObject =
        gateway.callInboxRead(
            profile = profile,
            sessionId = sessionId,
            read = read,
            expectedAuthentication = expectedAuthentication,
            beforeSend = beforeSend,
        )
}

internal data class InboxContinuationRequest(
    val profile: String,
    val sessionId: String,
    val userText: String,
)

internal data class RoutinesInboxForgetResult(
    val snapshot: RoutinesInboxSnapshot?,
    val needsUnreadRefresh: Boolean,
)

/**
 * v1.0.0 Routines Inbox client (`inbox.list` / dedicated-lease `inbox.read`):
 * - `list()` is read-only and NEVER triggers `inbox.read`.
 * - `markRead()` uses dedicated `NativeWorkspaceAccess.InboxRead(profile, sessionId)` and ONLY accepts
 *   items previously returned by `inbox.list` for the same bot & account generation.
 * - Running items (`running == true`) are strictly read-only and forbidden from continuation.
 */
internal class RoutinesInboxClient internal constructor(
    private val gateway: RoutinesInboxGateway,
    private val accountKey: String,
    private val capabilityCache: GatewayCapabilityCache,
) {
    constructor(
        gateway: NativeGateway,
        accountKey: String,
        capabilityCache: GatewayCapabilityCache,
    ) : this(NativeRoutinesInboxGateway(gateway), accountKey, capabilityCache)

    private val lock = Any()
    private val verifiedByProfile = HashMap<String, LinkedHashMap<String, RoutinesInboxItem>>()
    private val snapshotsByProfile = HashMap<String, RoutinesInboxSnapshot>()
    private val listGenerationByProfile = HashMap<String, Long>()
    private val listRequestSeqByProfile = HashMap<String, Long>()
    private val latestAppliedListSeqByProfile = HashMap<String, Long>()
    private var nextListGeneration = 0L
    private var nextListRequestSeq = 0L
    private var clearListGeneration = 0L
    private var clearListSeq = 0L
    private var allowedProfiles: Set<String>? = null
    private var authEpoch: Long = gateway.authenticationGeneration

    private fun bumpListGenerationLocked(profile: String): Long = (++nextListGeneration).also { listGenerationByProfile[profile] = it }

    private fun nextListRequestSeqLocked(profile: String): Long {
        val next = ++nextListRequestSeq
        listRequestSeqByProfile[profile] = next
        return next
    }

    private fun isStaleListSeqLocked(
        profile: String,
        requestSeq: Long,
    ): Boolean =
        requestSeq <= clearListSeq ||
            requestSeq < (latestAppliedListSeqByProfile[profile] ?: 0L)

    fun retainProfiles(allowed: Set<String>) {
        synchronized(lock) {
            allowedProfiles = allowed
            val removed =
                (
                    verifiedByProfile.keys +
                        snapshotsByProfile.keys +
                        listGenerationByProfile.keys +
                        listRequestSeqByProfile.keys +
                        latestAppliedListSeqByProfile.keys
                ).filter { it !in allowed }
            for (profile in removed) {
                verifiedByProfile.remove(profile)
                snapshotsByProfile.remove(profile)
                bumpListGenerationLocked(profile)
                latestAppliedListSeqByProfile[profile] = nextListRequestSeqLocked(profile)
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            authEpoch = gateway.authenticationGeneration
            clearListGeneration = ++nextListGeneration
            clearListSeq = ++nextListRequestSeq
            verifiedByProfile.clear()
            snapshotsByProfile.clear()
            listGenerationByProfile.clear()
            listRequestSeqByProfile.clear()
            latestAppliedListSeqByProfile.clear()
            allowedProfiles = null
        }
    }

    fun currentListSeq(profile: String): Long =
        synchronized(lock) {
            maxOf(clearListSeq, latestAppliedListSeqByProfile[profile] ?: 0L)
        }

    fun currentListGeneration(profile: String): Long =
        synchronized(lock) {
            maxOf(clearListGeneration, listGenerationByProfile[profile] ?: 0L)
        }

    fun forgetSessions(
        profile: String,
        deletedIds: Set<String>,
    ): RoutinesInboxSnapshot? = forgetSessionsWithRefreshHint(profile, deletedIds).snapshot

    fun forgetSessionsWithRefreshHint(
        profile: String,
        deletedIds: Set<String>,
    ): RoutinesInboxForgetResult {
        val cleanIds = deletedIds.filterTo(HashSet()) { it.isNotBlank() }
        if (cleanIds.isEmpty()) return RoutinesInboxForgetResult(snapshot = null, needsUnreadRefresh = false)
        return synchronized(lock) {
            if (!isProfileAllowedLocked(profile)) {
                return RoutinesInboxForgetResult(snapshot = null, needsUnreadRefresh = false)
            }
            verifiedByProfile[profile]?.keys?.removeAll(cleanIds)
            var needsUnreadRefresh = false
            val updatedSnapshot =
                snapshotsByProfile[profile]?.let { current ->
                    val loadedIds = current.items.mapTo(HashSet()) { it.sessionId }
                    val hasUnloadedDeletedId = cleanIds.any { it !in loadedIds }
                    val remaining = current.items.filterNot { it.sessionId in cleanIds }
                    val nextSnapshot =
                        if (remaining.size != current.items.size) {
                            val removedUnread = current.items.count { it.sessionId in cleanIds && it.unread }
                            val nextUnread =
                                maxOf((current.unreadCount - removedUnread).coerceAtLeast(0), remaining.count { it.unread })
                            current.copy(items = remaining, unreadCount = nextUnread).also {
                                snapshotsByProfile[profile] = it
                            }
                        } else {
                            current
                        }
                    if (hasUnloadedDeletedId && nextSnapshot.unreadCount > nextSnapshot.items.count { it.unread }) {
                        needsUnreadRefresh = true
                    }
                    nextSnapshot
                }
            bumpListGenerationLocked(profile)
            latestAppliedListSeqByProfile[profile] = nextListRequestSeqLocked(profile)
            RoutinesInboxForgetResult(snapshot = updatedSnapshot, needsUnreadRefresh = needsUnreadRefresh)
        }
    }

    fun cachedSnapshot(profile: String): RoutinesInboxSnapshot =
        synchronized(lock) {
            if (!isProfileAllowedLocked(profile)) {
                RoutinesInboxSnapshot()
            } else {
                snapshotsByProfile[profile] ?: RoutinesInboxSnapshot()
            }
        }

    private fun isProfileAllowedLocked(profile: String): Boolean =
        nativeProfileName.matches(profile) &&
            profile != "current" &&
            allowedProfiles?.contains(profile) != false

    private fun checkProfileAllowed(profile: String) {
        val permitted = synchronized(lock) { isProfileAllowedLocked(profile) }
        if (!permitted) throw NativeGatewayRpcException(4003, "permission_denied")
    }

    suspend fun list(
        profile: String,
        limit: Int = 50,
    ): RoutinesInboxSnapshot {
        val startAuth = gateway.authenticationGeneration
        val requestSeq =
            synchronized(lock) {
                if (!isProfileAllowedLocked(profile)) {
                    throw NativeGatewayRpcException(4003, "permission_denied")
                }
                if (limit !in 1..200) throw IllegalArgumentException("收件箱查询数量必须在 1 至 200 之间")
                nextListRequestSeqLocked(profile)
            }
        val probed =
            try {
                gateway.withProfileWorkspace(profile, expectedAuthentication = startAuth) { contract, connGen, call ->
                    val key =
                        GatewayCapabilityKey(
                            dashboardOrigin = gateway.dashboardOrigin,
                            accountKey = accountKey,
                            authGeneration = startAuth,
                            canonicalProfile = profile,
                            connectionGeneration = connGen,
                            methodOrEndpoint = "inbox.list",
                        )
                    capabilityCache.probeWsOnce(key, contract) {
                        call("inbox.list", JSONObject().put("limit", limit))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                GatewayCapabilityCache.classifyWsException("inbox.list", error)
            }
        // Discard stale responses if auth generation changed or bot was revoked while in flight.
        if (gateway.authenticationGeneration != startAuth) {
            return RoutinesInboxSnapshot()
        }
        val stillAllowed = synchronized(lock) { isProfileAllowedLocked(profile) }
        if (!stillAllowed) {
            return RoutinesInboxSnapshot()
        }
        return when (probed) {
            CachedProbeResult.Unsupported ->
                synchronized(lock) {
                    if (gateway.authenticationGeneration != startAuth || !isProfileAllowedLocked(profile)) {
                        RoutinesInboxSnapshot()
                    } else if (isStaleListSeqLocked(profile, requestSeq)) {
                        snapshotsByProfile[profile] ?: RoutinesInboxSnapshot()
                    } else {
                        val unsupported = RoutinesInboxSnapshot(supported = false)
                        verifiedByProfile.remove(profile)
                        bumpListGenerationLocked(profile)
                        latestAppliedListSeqByProfile[profile] = requestSeq
                        snapshotsByProfile[profile] = unsupported
                        unsupported
                    }
                }
            is CachedProbeResult.Denied -> {
                recordDeniedSnapshot(profile, requestSeq = requestSeq, expectedAuth = startAuth)
            }
            is CachedProbeResult.ResourceUnavailable ->
                synchronized(lock) {
                    if (gateway.authenticationGeneration != startAuth || !isProfileAllowedLocked(profile)) {
                        RoutinesInboxSnapshot()
                    } else if (isStaleListSeqLocked(profile, requestSeq)) {
                        snapshotsByProfile[profile] ?: RoutinesInboxSnapshot()
                    } else {
                        RoutinesInboxSnapshot(supported = false, error = probed.reason)
                    }
                }
            is CachedProbeResult.TransientFailure -> {
                val message =
                    probed.error.message
                        .orEmpty()
                        .ifBlank { "定时收件箱加载失败，请重试" }
                synchronized(lock) {
                    if (gateway.authenticationGeneration != startAuth || !isProfileAllowedLocked(profile)) {
                        RoutinesInboxSnapshot()
                    } else if (isStaleListSeqLocked(profile, requestSeq)) {
                        snapshotsByProfile[profile] ?: RoutinesInboxSnapshot()
                    } else {
                        (snapshotsByProfile[profile] ?: RoutinesInboxSnapshot()).copy(loading = false, error = message)
                    }
                }
            }
            is CachedProbeResult.Available -> {
                val parsed =
                    try {
                        parseInboxList(profile, probed.value)
                    } catch (error: NativeGatewayRpcException) {
                        if (error.code == 4003 || error.reason in setOf("permission_denied", "profile_mismatch", "profile_not_found")) {
                            return recordDeniedSnapshot(profile, requestSeq = requestSeq, expectedAuth = startAuth)
                        }
                        throw error
                    }
                synchronized(lock) {
                    if (gateway.authenticationGeneration != startAuth || !isProfileAllowedLocked(profile)) {
                        return RoutinesInboxSnapshot()
                    }
                    if (isStaleListSeqLocked(profile, requestSeq)) {
                        return snapshotsByProfile[profile] ?: RoutinesInboxSnapshot()
                    }
                    val map = LinkedHashMap<String, RoutinesInboxItem>(parsed.items.size)
                    parsed.items.forEach { map[it.sessionId] = it }
                    verifiedByProfile[profile] = map
                    bumpListGenerationLocked(profile)
                    latestAppliedListSeqByProfile[profile] = requestSeq
                    snapshotsByProfile[profile] = parsed
                }
                parsed
            }
        }
    }

    private fun recordDeniedSnapshot(
        profile: String,
        requestSeq: Long? = null,
        expectedAuth: Long? = null,
    ): RoutinesInboxSnapshot {
        val denied = RoutinesInboxSnapshot(supported = false, error = "当前账号无权查看此 Bot 的定时收件箱")
        synchronized(lock) {
            if (expectedAuth != null && gateway.authenticationGeneration != expectedAuth) {
                return RoutinesInboxSnapshot()
            }
            if (requestSeq != null && isStaleListSeqLocked(profile, requestSeq)) {
                return snapshotsByProfile[profile] ?: RoutinesInboxSnapshot()
            }
            verifiedByProfile.remove(profile)
            bumpListGenerationLocked(profile)
            latestAppliedListSeqByProfile[profile] = requestSeq ?: nextListRequestSeqLocked(profile)
            snapshotsByProfile[profile] = denied
        }
        return denied
    }

    /**
     * Marks a verified inbox item read/unread via dedicated `NativeWorkspaceAccess.InboxRead` lease.
     * Refuses with 0 outbound calls if `sessionId` was not returned by `inbox.list` for this exact `profile`,
     * or if the bot's inbox list generation changed before send.
     */
    suspend fun markRead(
        profile: String,
        sessionId: String,
        read: Boolean = true,
        reviewed: RoutinesInboxItem? = null,
        retained: () -> Boolean = { true },
    ): RoutinesInboxItem {
        checkProfileAllowed(profile)
        val startAuth = gateway.authenticationGeneration
        val (expectedGen, existing) =
            synchronized(lock) {
                if (gateway.authenticationGeneration != startAuth || !isProfileAllowedLocked(profile)) {
                    null to null
                } else {
                    val gen = listGenerationByProfile[profile]
                    val item = verifiedByProfile[profile]?.get(sessionId)
                    gen to item
                }
            }
        if (expectedGen == null ||
            existing == null ||
            existing.profile != profile ||
            (reviewed != null && !reviewed.matchesVerifiedSchedule(existing, requireSameUnread = true)) ||
            !retained()
        ) {
            throw NativeGatewayRpcException(4003, "permission_denied")
        }
        if (existing.running || reviewed?.running == true) {
            throw ApiException("该定时任务仍在运行中，完成后才可标记状态", 409)
        }
        var abortedBeforeSend = false
        val reply =
            try {
                gateway.callInboxRead(
                    profile = profile,
                    sessionId = sessionId,
                    read = read,
                    expectedAuthentication = startAuth,
                    beforeSend = {
                        synchronized(lock) {
                            if (gateway.authenticationGeneration != startAuth) {
                                abortedBeforeSend = true
                                throw nativeAuthenticationChanged()
                            }
                            val currentGen = listGenerationByProfile[profile]
                            val currentItem = verifiedByProfile[profile]?.get(sessionId)
                            if (currentItem?.running == true) {
                                abortedBeforeSend = true
                                throw ApiException("该定时任务仍在运行中，完成后才可标记状态", 409)
                            }
                            if (!isProfileAllowedLocked(profile) ||
                                currentGen != expectedGen ||
                                currentItem == null ||
                                !currentItem.matchesVerifiedSchedule(existing, requireSameUnread = true) ||
                                !retained()
                            ) {
                                abortedBeforeSend = true
                                throw NativeGatewayRpcException(4003, "permission_denied")
                            }
                        }
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (!abortedBeforeSend && error.httpCode == 403) {
                    recordDeniedSnapshot(profile, expectedAuth = startAuth)
                }
                throw error
            } catch (error: NativeGatewayRpcException) {
                if (!abortedBeforeSend &&
                    (error.code == 4003 || error.reason in setOf("permission_denied", "profile_mismatch", "profile_not_found"))
                ) {
                    recordDeniedSnapshot(profile, expectedAuth = startAuth)
                }
                throw error
            }
        if (gateway.authenticationGeneration != startAuth) throw nativeAuthenticationChanged()
        val returnedUnread = checkInboxReadReceipt(reply, existing, read).unread
        if (!retained()) throw NativeTurnUnconfirmed()
        synchronized(lock) {
            if (gateway.authenticationGeneration == startAuth &&
                isProfileAllowedLocked(profile) &&
                listGenerationByProfile[profile] == expectedGen
            ) {
                val verified = verifiedByProfile[profile]
                val currentItem = verified?.get(sessionId)
                if (currentItem != null &&
                    !currentItem.running &&
                    currentItem.matchesVerifiedSchedule(existing, requireSameUnread = true) &&
                    retained()
                ) {
                    val refreshedItem = currentItem.copy(unread = returnedUnread)
                    verified[sessionId] = refreshedItem
                    snapshotsByProfile[profile]?.let { current ->
                        val wasUnread = currentItem.unread
                        val newItems = current.items.map { if (it.sessionId == sessionId) refreshedItem else it }
                        val loadedUnread = newItems.count { it.unread }
                        val nextUnreadCount =
                            when {
                                wasUnread && !returnedUnread -> (current.unreadCount - 1).coerceAtLeast(loadedUnread)
                                !wasUnread && returnedUnread -> maxOf(current.unreadCount + 1, loadedUnread)
                                else -> maxOf(current.unreadCount, loadedUnread)
                            }
                        snapshotsByProfile[profile] = current.copy(items = newItems, unreadCount = nextUnreadCount)
                    }
                    return refreshedItem
                }
            }
        }
        throw NativeTurnUnconfirmed()
    }

    fun canContinue(
        profile: String,
        sessionId: String,
        reviewed: RoutinesInboxItem? = null,
    ): Boolean =
        synchronized(lock) {
            if (!isProfileAllowedLocked(profile)) return false
            val item = verifiedByProfile[profile]?.get(sessionId) ?: return false
            item.profile == profile &&
                !item.running &&
                (reviewed == null || reviewed.matchesVerifiedSchedule(item, requireSameUnread = false))
        }

    fun prepareContinuation(
        profile: String,
        sessionId: String,
        userText: String,
    ): InboxContinuationRequest {
        checkProfileAllowed(profile)
        val item =
            synchronized(lock) { verifiedByProfile[profile]?.get(sessionId) }
                ?: throw NativeGatewayRpcException(4003, "permission_denied")
        if (item.profile != profile) throw NativeGatewayRpcException(4003, "permission_denied")
        if (item.running) throw ApiException("该定时任务仍在运行中，完成后才可回复继续对话", 409)
        val cleanText = userText.trim()
        require(cleanText.isNotEmpty()) { "请输入要回复的内容" }
        return InboxContinuationRequest(profile = profile, sessionId = sessionId, userText = cleanText)
    }

    private fun parseInboxList(
        profile: String,
        json: JSONObject,
    ): RoutinesInboxSnapshot {
        if (json.has("profile") && json.opt("profile") != profile) {
            throw NativeGatewayRpcException(4003, "profile_mismatch")
        }
        val rows = json.optJSONArray("items") ?: throw ApiException("定时收件箱数据格式无效", 502)
        val rawUnreadRunningIds = HashSet<String>()
        val rawItems =
            buildList {
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    val parsed = parseRoutinesInboxItem(profile, row) ?: continue
                    if (parsed.running && row.opt("unread") == true) {
                        rawUnreadRunningIds.add(parsed.sessionId)
                    }
                    add(parsed)
                }
            }
        val items = deduplicateRoutinesInboxItems(rawItems)
        val rawRunningUnreadCount = items.count { it.running && it.sessionId in rawUnreadRunningIds }
        val serverUnreadCount =
            json
                .nativeInteger("unread_count")
                ?.takeIf { it in 0L..Int.MAX_VALUE.toLong() }
                ?.toInt()
                ?.let { (it - rawRunningUnreadCount).coerceAtLeast(0) }
        val loadedUnread = items.count { it.unread }
        val unreadCount = maxOf(serverUnreadCount ?: loadedUnread, loadedUnread)
        return RoutinesInboxSnapshot(
            supported = true,
            items = items,
            unreadCount = unreadCount,
            loading = false,
            error = null,
        )
    }
}

internal fun checkInboxReadReceipt(
    reply: JSONObject,
    reviewed: RoutinesInboxItem,
    read: Boolean,
): RoutinesInboxItem {
    if (reviewed.running ||
        !reply.actionSignalsAgree() ||
        !reply.matchesActionOwner(reviewed.profile, reviewed.sessionId) ||
        reply.opt("session_id") != reviewed.sessionId ||
        reply.opt("unread") != !read ||
        listOfNotNull(reply, reply.optJSONObject("ref")).any { row ->
            row.has("unread") &&
                row.opt("unread") != !read ||
                row.has("running") &&
                row.opt("running") != false ||
                row.has("job_id") &&
                (row.opt("job_id") as? String)?.trim() != reviewed.jobId.trim() ||
                row.has("delivered_at") &&
                sanitizeInboxEpochSec(row.opt("delivered_at")) != reviewed.deliveredAtEpochSec
        }
    ) {
        throw ApiException("未确认已读状态。请刷新收件箱。", maybeAccepted = true)
    }
    return reviewed.copy(unread = !read)
}
