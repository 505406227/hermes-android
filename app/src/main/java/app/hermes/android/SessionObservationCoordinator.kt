package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal enum class SessionDisplayStatus(
    val label: String?,
    val messageStatus: MessageStatus,
) {
    Idle(null, MessageStatus.Idle),
    Thinking("思考中", MessageStatus.Working),
    NeedsConfirmation("待确认", MessageStatus.Waiting),

    /** Neutral observation / reconnect / transient load failure; never red error, never "待恢复". */
    Syncing(null, MessageStatus.Syncing),

    /** Submitted with uncertain delivery (RetryMessage / GroupMessageDelivery.Unconfirmed); never "未发出" or "失败". */
    Unconfirmed("送达待核对", MessageStatus.Syncing),

    /** Verified pre-submission draft / unsent message (BeforeAdmission / GroupMessageDelivery.NotSent). */
    Unsent("未发出", MessageStatus.Unsent),

    /** Confirmed terminal turn failure / confirmed failed TaskResult ONLY. */
    Failed("失败", MessageStatus.Failed),

    /** Read-only is owned by SessionWritePolicy banner, not execution pill. */
    ReadOnly(null, MessageStatus.Idle),
}

internal sealed interface ObservationReconcileOutcome {
    data class StillActive(
        val phase: DetachedPhase,
    ) : ObservationReconcileOutcome

    data class ClearedTerminal(
        val completion: NativeCompletion?,
    ) : ObservationReconcileOutcome

    data object ClearedStale : ObservationReconcileOutcome

    data object Unconfirmed : ObservationReconcileOutcome
}

internal enum class InlineQueueFetchMode {
    PassiveSnapshotOnly,
    ExplicitUserRefresh,
}

private fun LiveTurn.isWaitingForDirectoryInput(): Boolean = waitingApproval || hasOpenApproval || hasOpenClarification

internal class SessionObservationCoordinator(
    private val readStoredReceipt: suspend (
        profile: String,
        sessionId: String,
        admissionId: String,
        current: () -> Boolean,
    ) -> JSONObject,
    private val onClearedStaleObserved: (SessionState, requestHistoryRefresh: Boolean) -> Unit,
    private val onTerminalObserved: (SessionState, LiveTurn?, NativeCompletion) -> Unit,
    private val onUnauthorized: (Int) -> Unit,
) {
    fun displayStatus(activity: NativeSessionActivity?): SessionDisplayStatus = activity.displayStatus()

    fun displayStatus(
        session: SessionState,
        activity: NativeSessionActivity? = null,
        hasPendingApproval: Boolean = false,
    ): SessionDisplayStatus = session.displayStatus(activity, hasPendingApproval)

    fun reconcileActivitySnapshot(
        profile: String,
        sessions: Collection<SessionState>,
        activeStates: Map<String, NativeSessionActivity>,
    ): List<SessionState> {
        val cleared = mutableListOf<SessionState>()
        for (session in sessions) {
            if (session.botProfile != profile || session.live != null || session.observedNative == null) continue
            val ids =
                listOfNotNull(
                    session.sessionId?.takeIf(String::isNotBlank),
                    session.storedSessionId?.takeIf(String::isNotBlank),
                )
            val stillActive =
                ids.any { id ->
                    val state = activeStates[id] ?: activeStates[profileSessionKey(profile, id)]
                    state != null && state != NativeSessionActivity.Idle
                }
            if (!stillActive) {
                session.observedNative = null
                cleared.add(session)
            }
        }
        return cleared
    }

    fun reconcileAfterHistorySync(
        session: SessionState,
        profileActiveKnown: Boolean,
        activity: NativeSessionActivity?,
        entry: DirectorySession?,
    ): Boolean {
        val observed = session.observedNative ?: return false
        if (session.live != null) return false
        val idle = profileActiveKnown && (activity == null || activity == NativeSessionActivity.Idle)
        val completed =
            session.messages.any {
                it.role == "assistant" &&
                    it.completedReply &&
                    observed.admissionId.isNotBlank() &&
                    it.nativeAdmissionId == observed.admissionId
            }
        val archivedIdle = entry?.archived == true && !entry.running
        if (!idle && !completed && !archivedIdle) return false
        session.observedNative = null
        return true
    }

    suspend fun reconcileObservedCheckpoint(
        session: SessionState,
        profile: String,
        authGen: Int,
        current: () -> Boolean,
    ): ObservationReconcileOutcome {
        val observed = session.observedNative ?: return ObservationReconcileOutcome.Unconfirmed
        val sid = session.sessionId?.takeIf(String::isNotBlank) ?: return ObservationReconcileOutcome.Unconfirmed
        if (observed.admissionId.isBlank() || session.previewUnavailable || session.stale) {
            return ObservationReconcileOutcome.Unconfirmed
        }
        val revision = session.accessRevision
        val historyId = session.historySessionId
        val checkCurrent = {
            current() &&
                session.botProfile == profile &&
                session.sessionId == sid &&
                session.historySessionId == historyId &&
                session.live == null &&
                session.observedNative === observed &&
                session.accessRevision == revision &&
                !session.previewUnavailable &&
                !session.stale
        }
        if (!checkCurrent()) return ObservationReconcileOutcome.Unconfirmed
        val receipt =
            try {
                readStoredReceipt(profile, sid, observed.admissionId, checkCurrent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: NativeGatewayRpcException) {
                if (!checkCurrent()) return ObservationReconcileOutcome.Unconfirmed
                if (failure.code == 404 || failure.reason in setOf("not_found", "invalid_request")) {
                    session.observedNative = null
                    onClearedStaleObserved(session, true)
                    return ObservationReconcileOutcome.ClearedStale
                }
                return ObservationReconcileOutcome.Unconfirmed
            } catch (failure: ApiException) {
                if (checkCurrent() && failure.httpCode == 401) onUnauthorized(authGen)
                return ObservationReconcileOutcome.Unconfirmed
            } catch (_: Exception) {
                return ObservationReconcileOutcome.Unconfirmed
            }
        if (!checkCurrent()) return ObservationReconcileOutcome.Unconfirmed
        val generation = receipt.nativeInteger("execution_generation")?.takeIf { it >= 0 }
        val valid =
            receipt.opt("admission_id") == observed.admissionId &&
                NativeAttachment(sid, sid, JSONObject()).acceptsPromptEnvelope(receipt, profile) &&
                listOfNotNull(receipt, receipt.optJSONObject("ref")).none {
                    it.has("replay_epoch") && it.opt("replay_epoch") != observed.epoch
                } &&
                !(receipt.has("execution_generation") && !receipt.isNull("execution_generation") && generation == null)
        if (!valid) return ObservationReconcileOutcome.Unconfirmed
        return when (receipt.opt("status")) {
            "queued" -> ObservationReconcileOutcome.StillActive(DetachedPhase.Queued)
            "admitted", "accepted" -> ObservationReconcileOutcome.StillActive(DetachedPhase.Accepted)
            "started", "running" -> ObservationReconcileOutcome.StillActive(DetachedPhase.Running)
            "terminal" -> {
                val outcome = nativeOutcome(receipt.clean("outcome")) ?: return ObservationReconcileOutcome.Unconfirmed
                val resultObj =
                    if (receipt.has("result") && !receipt.isNull("result")) {
                        receipt.optJSONObject("result") ?: return ObservationReconcileOutcome.Unconfirmed
                    } else {
                        null
                    }
                val persisted = resultObj?.optJSONObject("persisted_turn")
                val userRowId = persisted?.nativeInteger("user_row_id")?.takeIf { it > 0L }
                val assistantRowId = persisted?.nativeInteger("final_assistant_row_id")?.takeIf { it > 0L }
                val completion =
                    NativeCompletion(
                        status = outcome,
                        error = receipt.clean("error"),
                        userRowId = userRowId,
                        assistantRowId = assistantRowId,
                    )
                session.observedNative = null
                onTerminalObserved(session, session.live, completion)
                onClearedStaleObserved(session, true)
                ObservationReconcileOutcome.ClearedTerminal(completion)
            }
            else -> ObservationReconcileOutcome.Unconfirmed
        }
    }

    fun inlineQueueFetchMode(
        refreshTick: Int,
        explicitUserAction: Boolean,
    ): InlineQueueFetchMode =
        if (explicitUserAction && refreshTick > 0) {
            InlineQueueFetchMode.ExplicitUserRefresh
        } else {
            InlineQueueFetchMode.PassiveSnapshotOnly
        }
}
