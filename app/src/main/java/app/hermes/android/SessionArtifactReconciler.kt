package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class VerifiedLiveReply(
    val parts: List<Part>,
    val row: ChatMsg?,
)

internal sealed interface DeliveryResolutionPlan {
    data class Resolved(
        val count: Int,
    ) : DeliveryResolutionPlan

    data class NeedsFlatHistoryRefresh(
        val reason: String,
    ) : DeliveryResolutionPlan

    data object Skipped : DeliveryResolutionPlan
}

internal class SessionArtifactReconciler(
    private val libraryIndex: LibraryArtifactIndex,
    private val confirmedDeliveries: ConfirmedDeliveries,
    private val maxLookbackPages: Int = Int.MAX_VALUE,
    private val pageLimit: Int = 100,
) {
    fun reanchorAfterAttachment(
        existing: ReplyArtifactSource?,
        session: SessionState,
        attached: NativeAttachment,
        requestedId: String?,
        aliases: Set<String>,
        access: TaskAccess,
        allowCaptureAfterVerifiedResume: Boolean,
    ): ReplyArtifactSource? {
        if (existing != null) {
            return existing.reanchorAfterAttachment(session, attached, requestedId, aliases, access, libraryIndex)
        }
        if (!allowCaptureAfterVerifiedResume) return null
        val matchesRequest =
            requestedId.isNullOrBlank() ||
                attached.matches(requestedId, aliases) ||
                attached.storedSessionId == requestedId ||
                attached.resumeSessionId == requestedId
        if (!matchesRequest) return null
        return ReplyArtifactSource.captureAfterVerifiedResume(session, attached, access, libraryIndex)
    }

    fun buildVerifiedLiveReply(
        session: SessionState,
        live: LiveTurn?,
        parts: List<Part>,
        access: TaskAccess,
        expectedOwner: String,
    ): VerifiedLiveReply? {
        if (live == null || !live.finished || live.endedStatus != "completed") return null
        val profile = session.botProfile ?: return null
        if (libraryIndex.sourceOwner(profile) != expectedOwner) return null
        val stamp = live.artifactSource?.verified(session, access, libraryIndex) ?: return null
        val rawRow =
            ChatMsg(
                role = "assistant",
                parts = parts,
                serverId = live.native?.completion?.assistantRowId,
                sentAt = live.startedAt,
                nativeAdmissionId = live.native?.admissionId?.ifBlank { null },
                completedReply = true,
            )
        val stamped = stamp(rawRow)
        if (stamped.sourceOwner != expectedOwner) return null
        return VerifiedLiveReply(stamped.parts, stamped)
    }

    fun canonicalHistorySessionId(
        session: SessionState,
        messages: List<ChatMsg>,
    ): String? =
        messages
            .asReversed()
            .firstNotNullOfOrNull { row ->
                row.sourceHistory?.takeIf { it.sessionProfile() == session.botProfile }?.rawSessionId()
            } ?: session.historySessionId ?: session.sessionId

    suspend fun fetchTurnWindow(
        profile: String,
        canonicalHistoryId: String,
        owner: String,
        requiredAnswerIds: Set<Long>,
        verify: () -> Unit,
        fetchPage: suspend (offset: Int, limit: Int) -> SessionMessagesOutcome,
    ): List<ChatMsg> {
        val rawId = canonicalHistoryId.rawSessionId()
        val history = profileSessionKey(profile, rawId)
        var offset = 0
        val pages = ArrayDeque<List<SessionMessage>>()
        val seenById = HashMap<Long, SessionMessage>()
        val neededAnswers = requiredAnswerIds.toMutableSet()
        val foundAnswers = mutableSetOf<Long>()
        val seenIdlessPages = HashSet<List<SessionMessage>>()
        var previousBatch: List<SessionMessage>? = null
        var pageIndex = 0
        while (pageIndex < maxLookbackPages) {
            verify()
            val outcome = fetchPage(offset, pageLimit)
            verify()
            if (outcome !is SessionMessagesOutcome.Success) break
            val batch = outcome.messages
            if (batch.isEmpty()) break
            val batchIds = batch.mapNotNull { it.serverId }
            val allIdsAlreadySeen = batchIds.isNotEmpty() && batchIds.all { it in seenById }
            val stamped =
                batch.map { msg ->
                    if (msg.sourceOwner == null && msg.sourceHistory == null) {
                        msg.withSourceOwner(owner, history)
                    } else {
                        msg
                    }
                }
            for (msg in stamped) {
                val id = msg.serverId ?: continue
                val existing = seenById[id]
                if (existing == null) {
                    seenById[id] = msg
                } else {
                    val sameProvenance =
                        existing.sourceOwner == msg.sourceOwner &&
                            existing.sourceHistory == msg.sourceHistory &&
                            existing.role == msg.role &&
                            existing.toolCallId == msg.toolCallId &&
                            existing.toolName == msg.toolName &&
                            existing.content == msg.content &&
                            existing.toolFailed == msg.toolFailed &&
                            existing.toolStatus == msg.toolStatus &&
                            existing.truncated == msg.truncated &&
                            existing.displayKind == msg.displayKind &&
                            (existing.writeCalls.isEmpty() || msg.writeCalls.isEmpty() || existing.writeCalls == msg.writeCalls)
                    if (!sameProvenance) return emptyList()
                    if (existing.writeCalls.isEmpty() && msg.writeCalls.isNotEmpty()) {
                        seenById[id] = existing.copy(writeCalls = msg.writeCalls)
                    }
                }
            }
            // Check duplicate-row consistency above before exiting on zero-progress repeated pages.
            if (batchIds.isEmpty() && !seenIdlessPages.add(batch)) break
            if (pageIndex > 0 && (batch == previousBatch || allIdsAlreadySeen)) {
                break
            }
            pages.addFirst(stamped)
            previousBatch = batch
            if (neededAnswers.isNotEmpty()) {
                for (index in stamped.lastIndex downTo 0) {
                    val msg = stamped[index]
                    val id = msg.serverId
                    if (msg.role == "assistant" && id != null && id in neededAnswers) {
                        foundAnswers.add(id)
                    } else if (msg.role == "user" && !msg.displayKind.equals("steer", ignoreCase = true) && foundAnswers.isNotEmpty()) {
                        neededAnswers.removeAll(foundAnswers)
                        foundAnswers.clear()
                        if (neededAnswers.isEmpty()) break
                    }
                }
            }
            if (requiredAnswerIds.isNotEmpty() && neededAnswers.isEmpty()) break
            if (!outcome.hasMore) break
            offset += batch.size
            pageIndex++
        }
        if (pages.isEmpty()) return emptyList()
        // Flatten once preserving exact original row order (including serverId == null rows).
        val emitted = HashSet<Long>(seenById.size)
        val ordered = ArrayList<SessionMessage>(pages.sumOf { it.size })
        for (page in pages) {
            for (msg in page) {
                val id = msg.serverId
                if (id == null) {
                    ordered.add(msg)
                } else if (emitted.add(id)) {
                    ordered.add(seenById.getValue(id))
                }
            }
        }
        return withContext(Dispatchers.Default) { mapHistoryWithTurnBoundaries(ordered) }
    }

    private fun mapHistoryWithTurnBoundaries(ordered: List<SessionMessage>): List<ChatMsg> {
        val segments = mutableListOf<Pair<SessionMessage?, List<SessionMessage>>>()
        var boundary: SessionMessage? = null
        var current = mutableListOf<SessionMessage>()
        for (msg in ordered) {
            val isTurnStart = msg.role == "user" && !msg.displayKind.equals("steer", ignoreCase = true)
            if (isTurnStart) {
                if (boundary != null || current.isNotEmpty()) {
                    segments += boundary to current
                    current = mutableListOf()
                }
                boundary = msg
            }
            current += msg
        }
        if (boundary != null || current.isNotEmpty()) segments += boundary to current
        val out = ArrayList<ChatMsg>(ordered.size)
        for ((turnStart, segment) in segments) {
            val mapped = mapHistory(segment)
            if (turnStart != null && mapped.firstOrNull()?.let { it.role == "user" && it.interjectionLabel == null } != true) {
                out +=
                    ChatMsg(
                        role = "user",
                        parts = emptyList(),
                        serverId = turnStart.serverId,
                        sourceHistory = turnStart.sourceHistory,
                        sourceOwner = turnStart.sourceOwner,
                    )
            }
            out += mapped
        }
        return out
    }

    suspend fun reconcileMessages(
        profile: String,
        canonicalHistoryId: String,
        sessionTitle: String,
        messages: List<ChatMsg>,
        verify: () -> Unit,
        fetchPage: suspend (offset: Int, limit: Int) -> SessionMessagesOutcome,
        expand: suspend (Long) -> ExpandedMessageResult,
        onVerifiedTools: (List<Part.Tool>) -> Unit = {},
        onAmbiguousCallId: () -> Unit = {},
    ): DeliveryResolutionPlan {
        val rawId = canonicalHistoryId.rawSessionId()
        val owner = libraryIndex.sourceOwner(profile) ?: return DeliveryResolutionPlan.Skipped
        val history = profileSessionKey(profile, rawId)
        val allPending = linkedMapOf<DeliveryLookup, Long>()
        for (message in messages.asReversed()) {
            if (!message.matchesArtifactSource(history, owner)) continue
            for (part in message.parts) {
                if (part !is Part.Tool) continue
                val key = part.deliveryLookup(profile, rawId, message) ?: continue
                if (confirmedDeliveries.get(key) == null) {
                    allPending[key] = message.sentAt
                }
            }
        }
        if (allPending.isEmpty()) return DeliveryResolutionPlan.Skipped
        var ambiguous = false
        var addedCount = 0
        for (chunk in allPending.entries.chunked(16)) {
            val requiredAnswers = chunk.filter { !it.key.expand }.mapTo(linkedSetOf()) { it.key.answer }
            val chunkAnswers = chunk.mapTo(mutableSetOf()) { it.key.answer }
            val chunkMessages = messages.filter { msg -> msg.serverId in chunkAnswers }
            confirmedDeliveries.resolve(
                messages = chunkMessages,
                profile = profile,
                session = rawId,
                title = sessionTitle,
                verify = verify,
                latest = {
                    fetchTurnWindow(profile, rawId, owner, requiredAnswers, verify, fetchPage)
                },
                expand = expand,
                add = { files ->
                    addedCount += files.size
                    libraryIndex.recordDeliveries(files)
                },
                onVerifiedTools = onVerifiedTools,
                onAmbiguousCallId = {
                    ambiguous = true
                    onAmbiguousCallId()
                },
            )
            if (ambiguous) return DeliveryResolutionPlan.NeedsFlatHistoryRefresh("duplicate_call_id")
        }
        return if (addedCount > 0) DeliveryResolutionPlan.Resolved(addedCount) else DeliveryResolutionPlan.Skipped
    }
}
