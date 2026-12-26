package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import org.json.JSONObject

internal fun normalizeServiceTierForUi(raw: String?): String? =
    when (val clean = raw?.trim()?.lowercase()) {
        null, "" -> null
        "priority" -> "fast"
        else -> clean
    }

internal fun extractSessionModelAndProvider(
    snapshot: JSONObject,
    fallbackProvider: String = "",
    fallbackModel: String = "",
): Pair<String, String> {
    val info = snapshot.optJSONObject("info")
    val provider =
        (snapshot.opt("provider") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (info?.opt("provider") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackProvider
    val model =
        (snapshot.opt("model") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (info?.opt("model") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackModel
    return provider to model
}

internal fun computePromptCacheHitPercent(summary: SessionContextSummary?): Int? {
    val read = summary?.cacheReadTokens?.takeIf { it > 0L } ?: return null
    val write = summary.cacheWriteTokens?.coerceAtLeast(0L) ?: 0L
    val total = maxOf(read + write, summary.usedTokens.coerceAtLeast(read))
    if (total <= 0L) return null
    return ((read * 100L) / total).toInt().coerceIn(0, 100)
}

internal fun isPrivateAuthorityContract(contract: NativeChatContract?): Boolean = contract == NativeChatContract.SessionAuthority

internal fun ensureRewoundSubmitStarted(started: Boolean) {
    if (!started) {
        throw IllegalStateException("历史已回退，新消息暂未能发送，草稿已保留")
    }
}

internal fun resolveSessionSourceChannel(vararg candidates: String?): String? {
    val nonBlank = candidates.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
    return nonBlank.firstOrNull(::isExternalChannelSource) ?: nonBlank.firstOrNull()
}

internal fun shouldLockColdStartSessionViewOnly(item: SavedSession): Boolean =
    item.directoryViewOnly ||
        isExternalChannelSource(item.sourceChannel) ||
        (!item.localArchive && item.sourceChannel.isNullOrBlank())

internal fun shouldLockWorkspaceSessionViewOnly(
    resolvedSource: String?,
    unlockRoutine: Boolean,
    routineAlreadyUnlocked: Boolean,
): Boolean = !unlockRoutine && !routineAlreadyUnlocked && !isVerifiedDirectSource(resolvedSource)

internal fun SessionState.hasVerifiedWritableSource(
    directory: SessionDirectory,
    routinesSnapshots: Map<String, RoutinesInboxSnapshot> = emptyMap(),
): Boolean {
    if (placeholderSid) return false
    val sid = sessionId?.takeIf { it.isNotBlank() } ?: return !directoryViewOnly
    val qualified = profileSessionKey(botProfile, sid)
    val storedQualified = storedSessionId?.takeIf { it.isNotBlank() }?.let { profileSessionKey(botProfile, it) }
    val dirEntry =
        directory.sessions().firstOrNull {
            it.sessionId == qualified ||
                it.storedSessionId == qualified ||
                (storedQualified != null && (it.sessionId == storedQualified || it.storedSessionId == storedQualified))
        }
    val effectiveSource = resolveSessionSourceChannel(dirEntry?.source, sourceChannel)
    if (routineContinuationUnlocked) {
        if (isExternalChannelSource(effectiveSource) && !effectiveSource.equals("cron", ignoreCase = true)) {
            routineContinuationUnlocked = false
            directoryViewOnly = true
            return false
        }
        val snap = botProfile?.let(routinesSnapshots::get)
        val item = snap?.items?.firstOrNull { it.sessionId == sid || it.sessionId == storedSessionId }
        if (item == null || item.running) {
            routineContinuationUnlocked = false
            directoryViewOnly = true
            return false
        }
        return !directoryViewOnly
    }
    if (directoryViewOnly) return false
    return isVerifiedDirectSource(effectiveSource)
}

internal fun preserveNativePermissionError(
    error: Exception,
    fallbackMessage: String,
): Exception =
    when {
        error is ApiException && error.httpCode in setOf(401, 403) -> error
        error is NativeGatewayRpcException &&
            (error.code == 4003 || error.reason in setOf("permission_denied", "profile_mismatch", "profile_not_found")) -> error
        else -> ApiException(fallbackMessage, maybeAccepted = false)
    }

internal fun canUnlockRoutineContinuation(
    source: String?,
    allowRoutineContinuation: Boolean,
): Boolean =
    allowRoutineContinuation &&
        (source.isNullOrBlank() || source.equals("cron", ignoreCase = true))

internal fun shouldLockDirectorySessionViewOnly(
    entry: DirectorySession,
    routineContinuationUnlocked: Boolean,
): Boolean =
    entry.archived ||
        (entry.isExternalChannel && !(routineContinuationUnlocked && entry.source.equals("cron", ignoreCase = true))) ||
        (entry.isUnknownSource && !routineContinuationUnlocked)

internal fun buildSlashCommandCapabilities(
    isPrivateSession: Boolean,
    isReadOnly: Boolean,
    isSessionAuthority: Boolean,
    hasSessionId: Boolean,
    isStreaming: Boolean,
    params: SessionParameterState?,
    hasRewindableUserMessage: Boolean = true,
    canBackground: Boolean = false,
    canMoa: Boolean = false,
    supportedWorkflowCommands: Set<String> = emptySet(),
    canLoadHandoff: Boolean = false,
    routeIssue: ControlIssue? = null,
    contextAvailable: Boolean = true,
    contextIssue: ControlIssue? = null,
): SlashCommandCapabilities {
    val interactiveAuthority = isPrivateSession && !isReadOnly && isSessionAuthority && routeIssue == null
    return SlashCommandCapabilities(
        sessionAuthority = interactiveAuthority,
        isRunning = isStreaming,
        hasSession = hasSessionId,
        routeIssue = if (isReadOnly) ControlIssue.Denied else routeIssue,
        modelIssue = params?.modelIssue,
        fastIssue = params?.fastIssue,
        contextIssue = contextIssue,
        canSwitchModel = interactiveAuthority && params?.canSwitchModel == true,
        canSwitchReasoning = interactiveAuthority && params?.canSwitchReasoning == true,
        canToggleFast = interactiveAuthority && hasSessionId && params?.canToggleFast == true,
        canCompact = interactiveAuthority && hasSessionId && contextAvailable,
        canRewind = interactiveAuthority && hasSessionId && hasRewindableUserMessage,
        canBtw = interactiveAuthority && hasSessionId,
        canViewContext = interactiveAuthority && hasSessionId && contextAvailable,
        canNewChat = true,
        canBackground = interactiveAuthority && hasSessionId && canBackground,
        canMoa = interactiveAuthority && hasSessionId && canMoa,
        supportedWorkflowCommands =
            if (interactiveAuthority && hasSessionId) {
                supportedWorkflowCommands.filterTo(linkedSetOf(), ::isSafeWorkflowDispatchName)
            } else {
                emptySet()
            },
        canLoadHandoff = interactiveAuthority && hasSessionId && !isStreaming && canLoadHandoff,
    )
}

/** Tool call IDs can be reused by the provider. Only an identified history row owns its full result. */
internal data class ToolOutputKey(
    val row: Long?,
    val call: String,
    val name: String,
)

internal val Part.Tool.outputKey get() = ToolOutputKey(serverMessageId, callId, name)

internal data class ToolOutputPage(
    val owner: TimelineLocation,
    val rows: Map<ToolOutputKey, ToolFullOutputUiState>,
) {
    fun visible(session: SessionState): Map<ToolOutputKey, ToolFullOutputUiState> =
        if (owner.belongsTo(session) && !session.stale && session.hostedRoomKey == null) rows else emptyMap()
}

@Composable
internal fun rememberToolFullOutputMap(
    messages: List<ChatMsg>,
    live: LiveTurn?,
    loaded: Map<ToolOutputKey, ToolFullOutputUiState>,
): Map<ToolOutputKey, ToolFullOutputUiState> =
    remember(messages, live?.toolParts, loaded) { buildToolFullOutputMap(messages, live, loaded) }

internal fun buildToolFullOutputMap(
    messages: List<ChatMsg>,
    live: LiveTurn?,
    loaded: Map<ToolOutputKey, ToolFullOutputUiState>,
): Map<ToolOutputKey, ToolFullOutputUiState> {
    val out = LinkedHashMap<ToolOutputKey, ToolFullOutputUiState>()
    val seen = hashSetOf<Long>()
    val duplicate = hashSetOf<Long>()
    if (loaded.isNotEmpty()) {
        for (message in messages) message.serverId?.let { if (!seen.add(it)) duplicate.add(it) }
    }
    for (msg in messages) {
        for (part in msg.parts) {
            if (part !is Part.Tool || !part.truncated || part.callId.isBlank()) continue
            val key = part.outputKey
            val stored = key.row != null && key.row == msg.serverId && key.row !in duplicate
            out[key] = loaded[key]?.takeIf { stored } ?: ToolFullOutputUiState(truncated = true)
        }
    }
    live?.toolParts?.forEach { part ->
        if (part.callId.isNotBlank() && part.truncated) {
            out.putIfAbsent(part.outputKey, ToolFullOutputUiState(truncated = true))
        }
    }
    return out
}

internal fun findToolServerMessageId(
    messages: List<ChatMsg>,
    target: Part.Tool,
): Long? {
    val row = target.serverMessageId?.takeIf { it > 0L } ?: return null
    val original = messages.singleOrNull { it.serverId == row } ?: return null
    val result = original.parts.singleOrNull() as? Part.Tool ?: return null
    return row.takeIf { result.truncated && result.callId.isNotBlank() && result.outputKey == target.outputKey }
}

internal fun SessionMessage.matchesToolResult(key: ToolOutputKey): Boolean =
    role == "tool" &&
        !truncated &&
        serverId != null &&
        serverId == key.row &&
        !isInternalNotification &&
        (toolCallId?.takeIf { it.isNotBlank() } ?: "msg:$serverId") == key.call &&
        (toolName.isNullOrBlank() || toolName == key.name)

internal fun isRealUserTurnCandidate(msg: ChatMsg): Boolean {
    if (msg.role != "user") return false
    val body = msg.plainText.trim()
    if (body.isNotEmpty() && archivedDelegationText(body) != null) return false
    return body.isNotEmpty() ||
        msg.attachmentNames.isNotEmpty() ||
        msg.attachmentIds.isNotEmpty() ||
        msg.hasHiddenOriginalAttachments
}

internal fun isRealUserTurnRow(msg: ChatMsg): Boolean {
    if (!isRealUserTurnCandidate(msg)) return false
    val sid = msg.serverId ?: return false
    return sid > 0L
}

internal fun isRewindableUserRow(msg: ChatMsg): Boolean =
    isRealUserTurnRow(msg) &&
        !msg.partialUserInput &&
        !msg.hasHiddenOriginalAttachments &&
        msg.replyTo?.valid != false &&
        (msg.attachmentNames.isEmpty() || msg.attachmentNames.size == msg.attachmentIds.size) &&
        msg.attachmentIds.none(String::isBlank) &&
        msg.attachmentIds.distinct().size == msg.attachmentIds.size

internal fun ChatMsg.sameRewriteSource(other: ChatMsg): Boolean =
    serverId == other.serverId &&
        messageUid == other.messageUid &&
        isRewindableUserRow(this) &&
        isRewindableUserRow(other) &&
        replyTo == other.replyTo &&
        plainText == other.plainText &&
        attachmentIds == other.attachmentIds &&
        attachmentNames == other.attachmentNames

/** Count unavailable turns in the confirmation, but never offer an incomplete row as a replacement. */
internal fun rewindCandidatesById(
    history: List<ChatMsg>,
    timeline: List<SubagentTimelineMessage>,
    cached: ChatMsg?,
): Map<Long, RewindCandidateItem> {
    val turns = history.filter(::isRealUserTurnRow)
    val byId = mutableMapOf<Long, IndexedValue<ChatMsg>?>()
    for (item in turns.withIndex()) {
        val id = item.value.serverId ?: continue
        byId[id] = if (id in byId) null else item
    }
    val candidates = linkedMapOf<Long, RewindCandidateItem>()
    for (row in timeline) {
        val msg = row.message
        val id = msg.serverId ?: continue
        if (msg === cached || row.historyIndex == null) continue
        val (ordinal, original) = byId[id] ?: continue
        if (!original.sameRewriteSource(msg)) continue
        candidates[id] =
            RewindCandidateItem(
                message = msg,
                serverId = id,
                turnNumber = ordinal + 1,
                subsequentTurns = turns.lastIndex - ordinal,
                previewText = msg.plainText.trim().ifBlank { msg.attachmentNames.joinToString("、").ifBlank { "附件消息" } },
            )
    }
    return candidates
}

internal fun findPrecedingUserForRegenerate(
    messages: List<ChatMsg>,
    assistantMsg: ChatMsg,
): ChatMsg? {
    val index =
        messages.indexOfLast { candidate ->
            candidate === assistantMsg ||
                (assistantMsg.serverId != null && candidate.serverId == assistantMsg.serverId && candidate.role == "assistant")
        }
    if (index <= 0) return null
    for (i in index - 1 downTo 0) {
        val candidate = messages[i]
        if (isRealUserTurnCandidate(candidate)) {
            return candidate.takeIf(::isRewindableUserRow)
        }
    }
    return null
}

internal fun findLastRewindableUserMessage(messages: List<ChatMsg>): ChatMsg? {
    val latest = messages.lastOrNull(::isRealUserTurnCandidate) ?: return null
    return latest.takeIf(::isRewindableUserRow)
}

internal fun matchesSubmittedTurnInSnapshot(
    snapshot: JSONObject?,
    canonicalSid: String,
    submissionId: String,
    confirmedAdmissionId: String,
): Boolean {
    if (snapshot == null || (submissionId.isBlank() && confirmedAdmissionId.isBlank())) return false

    fun matchesRow(row: JSONObject?): Boolean {
        if (row == null) return false
        val refSid = row.optJSONObject("ref")?.clean("session_id").orEmpty()
        if (refSid.isNotBlank() && refSid != canonicalSid) return false
        val rowSid = row.clean("session_id")
        if (rowSid.isNotBlank() && rowSid != canonicalSid) return false
        val subMatched =
            submissionId.isNotBlank() &&
                listOf("input_id", "submission_id", "request_id", "client_request_id").any { row.clean(it) == submissionId }
        val admMatched =
            confirmedAdmissionId.isNotBlank() &&
                listOf("admission_id", "id").any { row.clean(it) == confirmedAdmissionId }
        return subMatched || admMatched
    }

    if (matchesRow(snapshot.optJSONObject("active_admission"))) return true
    val pending = snapshot.optJSONArray("pending")
    if (pending != null) {
        for (i in 0 until pending.length()) {
            if (matchesRow(pending.optJSONObject(i))) return true
        }
    }
    return false
}

internal fun matchesSubmittedTurnInReplay(
    replay: JSONObject?,
    canonicalSid: String,
    expectedReplayEpoch: String,
    submissionId: String,
    confirmedAdmissionId: String,
): Boolean {
    val events = replay?.optJSONArray("events") ?: return false
    if (submissionId.isBlank() && confirmedAdmissionId.isBlank()) return false
    for (i in 0 until events.length()) {
        val event = events.optJSONObject(i)?.let(NativeEvent::read) ?: continue
        if (event.sessionId != canonicalSid) continue
        if (expectedReplayEpoch.isNotBlank() && event.epoch.isNotBlank() && event.epoch != expectedReplayEpoch) continue
        val payload = event.payload
        if (event.type == "session.info" &&
            matchesSubmittedTurnInSnapshot(payload, canonicalSid, submissionId, confirmedAdmissionId)
        ) {
            return true
        }
        val subMatched =
            submissionId.isNotBlank() &&
                listOf("input_id", "submission_id", "request_id", "client_request_id").any { payload.clean(it) == submissionId }
        val admMatched =
            confirmedAdmissionId.isNotBlank() &&
                listOf("admission_id", "id").any { payload.clean(it) == confirmedAdmissionId }
        if (subMatched || admMatched) return true
    }
    return false
}

internal fun subagentThreadCacheKey(
    accountKey: String,
    profile: String,
    parentSessionKey: String,
    childKey: String,
): String = "$accountKey\u0000$profile\u0000$parentSessionKey\u0000$childKey"

internal fun pruneMessagesForRewind(
    messages: List<ChatMsg>,
    targetMessageId: Long,
    newHeadId: Long? = null,
): List<ChatMsg> {
    val cutIndex = messages.indexOfFirst { it.serverId != null && it.serverId >= targetMessageId }
    val byIndex = if (cutIndex >= 0) messages.subList(0, cutIndex) else messages
    return byIndex.filter { msg ->
        val id = msg.serverId
        when {
            id != null && id >= targetMessageId -> false
            newHeadId != null && id != null && id > newHeadId -> false
            else -> true
        }
    }
}

internal fun mergeSubagentThreadMessages(
    existing: List<SessionMessage>?,
    incoming: List<SessionMessage>,
    prepend: Boolean,
): List<SessionMessage> {
    val hiddenIds = incoming.filter { it.role == "hidden" }.mapNotNull { it.serverId }.toSet()
    val rawIncomingIds = incoming.mapNotNull { it.serverId }.toSet()
    val rawOldest = rawIncomingIds.minOrNull()
    val visibleIncoming = incoming.filterNot { it.role == "hidden" }
    if (existing.isNullOrEmpty()) return visibleIncoming
    val cleanedExisting =
        if (hiddenIds.isEmpty()) {
            existing
        } else {
            existing.filterNot { row -> row.serverId != null && row.serverId in hiddenIds }
        }
    if (prepend) {
        val existingIds = cleanedExisting.mapNotNull { it.serverId }.toSet()
        val novelPrefix =
            visibleIncoming.filter { row ->
                row.serverId == null || row.serverId !in existingIds
            }
        return novelPrefix + cleanedExisting
    }
    if (incoming.isEmpty()) return emptyList()
    // Latest-page refresh: evict any row whose physical serverId is in hiddenIds or >= rawOldest,
    // preserving only already-loaded earlier pages strictly older than the raw incoming window.
    if (rawOldest == null) return visibleIncoming
    val keptEarlier =
        cleanedExisting.filter { row ->
            val id = row.serverId
            id != null && id < rawOldest && id !in rawIncomingIds
        }
    return keptEarlier + visibleIncoming
}

internal fun mergeRoutinesInboxSnapshots(
    snapshots: Map<String, RoutinesInboxSnapshot>,
    filterProfile: String? = null,
): RoutinesInboxSnapshot {
    val scoped =
        if (filterProfile.isNullOrBlank()) {
            snapshots.values.toList()
        } else {
            listOfNotNull(snapshots[filterProfile])
        }
    if (scoped.isEmpty()) return RoutinesInboxSnapshot()
    val supported = scoped.any { it.supported }
    val loading = scoped.any { it.loading }
    val items =
        scoped
            .flatMap { it.items }
            .distinctBy { "${it.profile}\u0000${it.sessionId}" }
            .sortedByDescending { it.deliveredAtEpochSec }
    val serverUnreadSum =
        scoped.fold(0L) { acc, snap ->
            acc + maxOf(snap.unreadCount.coerceAtLeast(0), snap.items.count { it.unread }).toLong()
        }
    val unread = maxOf(serverUnreadSum, items.count { it.unread }.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val error = scoped.firstNotNullOfOrNull { it.error?.takeIf(String::isNotBlank) }.takeIf { items.isEmpty() }
    return RoutinesInboxSnapshot(
        supported = supported,
        items = items,
        unreadCount = unread,
        loading = loading,
        error = error,
    )
}

internal fun extractLatestAssistantReplyText(messages: List<SessionMessage>): String? =
    messages.asReversed().firstNotNullOfOrNull { row ->
        if (row.role != "assistant" || row.isInternalNotification) {
            null
        } else {
            val fromParts =
                row.orderedParts
                    .filterIsInstance<Part.Text>()
                    .joinToString("\n\n") { it.text.trim() }
                    .trim()
            fromParts.ifBlank { row.content.trim() }.takeIf { it.isNotBlank() }
        }
    }

internal fun resolveSidebarPhysicalSessionId(item: SessionSidebarItem): Pair<String, String>? {
    if (item.key.startsWith("group:") || item.key.startsWith("local:")) return null
    if (isExternalChannelSource(item.sourceChannel) ||
        item.directoryEntry?.isExternalChannel == true ||
        item.hasUnknownSourceChannel()
    ) {
        return null
    }
    val resolvedSource = resolveSessionSourceChannel(item.directoryEntry?.source, item.sourceChannel)
    if (!isVerifiedDirectSource(resolvedSource)) return null
    val profile = item.resolvedProfileName()?.takeIf(nativeProfileName::matches) ?: return null
    // Aliases identify a row, not a write target. A local row may list the root before the stored tip.
    val entry = item.directoryEntry
    val key =
        if (entry != null) {
            entry.storedSessionId.ifBlank { entry.sessionId }
        } else {
            val history = item.localHistoryKey ?: item.sessionIds.singleOrNull() ?: return null
            if (history !in item.sessionIds || item.sessionIds.any { it.sessionProfile() != profile }) return null
            history
        }
    // Search can pair a cached cloud hit with a newer local compression tip.
    if (item.localHistoryKey != null && item.localHistoryKey != key) return null
    if (key.sessionProfile()?.let { it != profile } == true) return null
    val rawId = key.rawSessionId()
    if (validatePhysicalSessionIdForMutation(rawId) != null) return null
    return profile to rawId
}

/**
 * Sequences `groups.context` (lead change) and `groups.members.update` safely so the server never
 * rejects removing the current lead:
 * - Switching lead to an already-seated member updates context first, then members.
 * - Switching lead to a newly added member while keeping old lead updates members first, then context.
 * - Replacing and removing the old lead with a newly added member executes: add new -> switch lead -> remove old.
 */
internal suspend fun applyGroupMemberAndLeadUpdate(
    room: HostedGroupRoom,
    draft: HostedGroupMemberUpdateDraft,
    labels: Map<String, String>,
    canEditContext: Boolean,
    updateMembers: suspend (HostedGroupRoom, List<String>, Map<String, String>) -> HostedGroupRoom,
    updateContext: suspend (HostedGroupRoom, HostedGroupContextDraft) -> HostedGroupRoom,
): HostedGroupRoom {
    val originalPeers = room.members.filter { !it.isLocal }
    check(originalPeers == draft.members.filter { !it.isLocal } && originalPeers.all { it.isRemote && it.pin != null }) {
        "对端身份已变化，请刷新后重新核对"
    }
    val selectedProfiles =
        draft.members
            .filter { it.isLocal }
            .map { it.profile }
            .distinct()
    val currentProfiles =
        room.members
            .filter { it.isLocal }
            .map { it.profile }
            .distinct()
    val membersChanged = selectedProfiles.toSet() != currentProfiles.toSet()
    val currentLeadId = room.context.leadMemberId?.takeIf { it.isNotBlank() }
    val newLeadId = draft.leadMemberId?.takeIf { it.isNotBlank() }
    val leadChanged = draft.leadChanged && newLeadId != currentLeadId

    if (!leadChanged) {
        return if (membersChanged) updateMembers(room, selectedProfiles, labels) else room
    }
    check(canEditContext) { "当前群聊不支持更换领衔成员" }

    fun contextDraftFor(
        targetRoom: HostedGroupRoom,
        leadId: String?,
    ): HostedGroupContextDraft =
        HostedGroupContextDraft(
            purpose = targetRoom.context.purpose,
            notes = targetRoom.context.notes,
            routing = targetRoom.context.routing,
            leadMemberId = leadId,
        )

    val currentLeadProfile = currentLeadId?.let { id -> room.members.singleOrNull { it.id == id && it.isLocal }?.profile }
    val removingOldLead = currentLeadProfile != null && currentLeadProfile !in selectedProfiles
    val newLeadAlreadySeated = newLeadId == null || room.members.any { it.id == newLeadId }

    var latest = room
    when {
        newLeadAlreadySeated -> {
            latest = updateContext(latest, contextDraftFor(latest, newLeadId))
            if (membersChanged) {
                latest = updateMembers(latest, selectedProfiles, labels)
            }
        }
        !removingOldLead -> {
            if (membersChanged) {
                latest = updateMembers(latest, selectedProfiles, labels)
            }
            val resolvedNewLead =
                latest.members.singleOrNull { it.id == newLeadId && it.isLocal }?.id ?: error("新负责人未确认，请刷新群成员")
            latest = updateContext(latest, contextDraftFor(latest, resolvedNewLead))
        }
        else -> {
            // Removing old lead while promoting a newly added member: add first (keep old lead), switch lead, then prune.
            val bridgeProfiles = (selectedProfiles + listOfNotNull(currentLeadProfile)).distinct()
            require(bridgeProfiles.size + originalPeers.size <= GROUP_MAX_MEMBERS) {
                "当前群聊已达 $GROUP_MAX_MEMBERS 人上限，请先更换为现有成员作领衔后再调整名单"
            }
            latest = updateMembers(latest, bridgeProfiles, labels)
            val resolvedNewLead =
                latest.members.singleOrNull { it.id == newLeadId && it.isLocal }?.id ?: error("新负责人未确认，请刷新群成员")
            latest = updateContext(latest, contextDraftFor(latest, resolvedNewLead))
            latest = updateMembers(latest, selectedProfiles, labels)
        }
    }
    return latest
}
