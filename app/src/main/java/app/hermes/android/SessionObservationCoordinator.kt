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
    private val onTerminalObserved: (SessionState, TaskResult?, NativeCompletion) -> Unit,
    private val onUnauthorized: (Int) -> Unit,
) {
    fun displayStatus(activity: NativeSessionActivity?): SessionDisplayStatus = activity.displayStatus()

    fun displayStatus(
        session: SessionState,
        activity: NativeSessionActivity? = null,
        hasPendingApproval: Boolean = false,
    ): SessionDisplayStatus = session.displayStatus(activity, hasPendingApproval)

    // Scoped to this login. A new grant or gateway cannot inherit the prior activity list.
    private val byProfile = mutableMapOf<String, ObservationActivity>()

    fun activity(
        profile: String,
        grant: Long,
        gateway: Long,
    ): ObservationActivity =
        byProfile[profile]?.takeIf { it.grant == grant && it.gateway == gateway }
            ?: ObservationActivity(profile, grant, gateway).also { byProfile[profile] = it }

    fun resetActivity(profile: String? = null) {
        if (profile == null) byProfile.clear() else byProfile.remove(profile)
    }

    class DirectoryCheck internal constructor(
        internal val owner: ObservationActivity,
        internal val epoch: Long,
    )

    private class Pending(
        val sid: String,
        val revision: Long,
        val checkpoint: NativeCheckpoint,
        val historyId: String?,
    ) {
        fun matches(session: SessionState): Boolean =
            session.sessionId == sid && session.accessRevision == revision && session.observedNative === checkpoint
    }

    // Reads can overlap. Cancelling one must not unlock another read of the same checkpoint.
    private val reading = mutableMapOf<SessionState, MutableSet<Pending>>()

    private fun readingReceipt(
        session: SessionState,
        except: Pending? = null,
    ): Boolean = reading[session]?.any { it !== except && it.matches(session) && session.historySessionId == it.historyId } == true

    fun reconcileAfterHistorySync(
        session: SessionState,
        activity: ObservationActivity?,
        identityIndex: () -> SessionIdentityIndex,
        canObserve: (SessionState) -> Boolean,
    ): Boolean {
        val observed = session.observedNative ?: return false
        if (session.live != null || !canObserve(session) || readingReceipt(session)) return false
        // Verified history for one physical conversation is independent of permission to list the directory.
        if (observed.admissionId.isNotBlank() &&
            session.messages.any { it.role == "assistant" && it.completedReply && it.nativeAdmissionId == observed.admissionId }
        ) {
            session.observedNative = null
            activity?.forget(session)
            return true
        }
        return activity?.reconcileHistoryActivity(session, identityIndex, canObserve) == true
    }

    inner class ObservationActivity(
        private val profile: String,
        val grant: Long,
        val gateway: Long,
    ) {
        private val pending = mutableMapOf<SessionState, Pending>()
        private var busy: Map<String, NativeSessionActivity>? = null
        private var directoryVerified = false
        private var directoryEpoch = 0L

        fun forget(session: SessionState) {
            pending.remove(session)
        }

        fun invalidateDirectory() {
            directoryVerified = false
            directoryEpoch++
        }

        fun beginDirectoryRead(): DirectoryCheck {
            invalidateDirectory()
            return DirectoryCheck(this, directoryEpoch)
        }

        private fun accepts(session: SessionState): Boolean =
            byProfile[profile] === this &&
                session.botProfile == profile &&
                session.live == null &&
                session.hostedRoomKey == null &&
                !session.placeholderSid &&
                !session.previewUnavailable &&
                !session.stale

        fun receiveSnapshot(
            sessions: Collection<SessionState>,
            qualifiedStates: Map<String, NativeSessionActivity>?,
            canObserve: (SessionState) -> Boolean,
        ) {
            pending.clear()
            busy = null
            if (qualifiedStates == null || qualifiedStates.keys.any { it.sessionProfile() != profile }) {
                invalidateDirectory()
                return
            }
            for (session in sessions) {
                val checkpoint = session.observedNative ?: continue
                if (!accepts(session) || !canObserve(session)) continue
                val sid = session.sessionId?.takeIf(String::isNotBlank) ?: continue
                if (!readingReceipt(session)) pending[session] = Pending(sid, session.accessRevision, checkpoint, session.historySessionId)
            }
            busy = qualifiedStates.filterValues { it != NativeSessionActivity.Idle }
        }

        fun reconcileActivitySnapshot(
            identityIndex: () -> SessionIdentityIndex,
            canObserve: (SessionState) -> Boolean,
            fullDirectory: DirectoryCheck? = null,
            only: SessionState? = null,
        ): List<SessionState> {
            if (byProfile[profile] !== this) return emptyList()
            if (fullDirectory != null) {
                if (fullDirectory.owner !== this || fullDirectory.epoch != directoryEpoch) return emptyList()
                directoryVerified = true
            }
            val active = busy ?: return emptyList()
            // A preview cannot disprove a linear compression. An empty full activity list can.
            if (!directoryVerified && active.isNotEmpty()) return emptyList()
            val index by lazy(LazyThreadSafetyMode.NONE, identityIndex)
            val activeOwners by lazy(LazyThreadSafetyMode.NONE) {
                active.keys.mapNotNullTo(mutableSetOf()) { index.canonicalKey(profile, it) }
            }
            val cleared = mutableListOf<SessionState>()
            val candidates = if (only == null) pending.keys else listOf(only)
            for (session in candidates) {
                val target = pending[session] ?: continue
                if (!target.matches(session) || readingReceipt(session) || !accepts(session) || !canObserve(session)) continue
                // Physical observations remain valid for a local or isolated session. Only
                // secondary IDs depend on the current fork boundary and compression lineage.
                if (active.isNotEmpty()) {
                    if (profileSessionKey(profile, target.sid) in active) continue
                    if (index.sessionActivity(session, active) != null) continue
                    if (index.canonicalKey(session)?.let(activeOwners::contains) == true) continue
                }
                session.observedNative = null
                cleared.add(session)
            }
            for (session in cleared) pending.remove(session)
            return cleared
        }

        fun reconcileHistoryActivity(
            session: SessionState,
            identityIndex: () -> SessionIdentityIndex,
            canObserve: (SessionState) -> Boolean,
        ): Boolean {
            if (!accepts(session) || readingReceipt(session)) return false
            if (reconcileActivitySnapshot(identityIndex, canObserve, only = session).isNotEmpty()) return true
            if (!directoryVerified || busy != null) return false
            val entry = identityIndex().findDirectoryEntry(session) ?: return false
            if (!entry.archived || entry.running) return false
            session.observedNative = null
            pending.remove(session)
            return true
        }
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
        val read = Pending(sid, revision, observed, historyId)
        val readers = reading.getOrPut(session) { mutableSetOf() }
        readers.add(read)
        byProfile[profile]?.forget(session)
        val receipt =
            try {
                readStoredReceipt(profile, sid, observed.admissionId, checkCurrent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: NativeGatewayRpcException) {
                if (!checkCurrent()) return ObservationReconcileOutcome.Unconfirmed
                if (failure.code == 404 || failure.reason in setOf("not_found", "invalid_request")) {
                    if (readingReceipt(session, except = read)) return ObservationReconcileOutcome.Unconfirmed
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
            } finally {
                readers.remove(read)
                if (readers.isEmpty()) reading.remove(session)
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
        val phase = parsePromptReceiptPhase(receipt) ?: return ObservationReconcileOutcome.Unconfirmed
        return when (phase) {
            DetachedPhase.Terminal -> {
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
                val interrupted =
                    if (outcome == "interrupted" && resultObj != null) {
                        InterruptedReply(
                            resultObj.nativeText("final_response"),
                            resultObj.nativeText("error"),
                            resultObj.nativeText("failure_reason"),
                        )
                    } else {
                        null
                    }
                val completion =
                    NativeCompletion(
                        status = outcome,
                        error = if (interrupted?.providerInterruption != null) PROVIDER_WAIT_INTERRUPTED else receipt.clean("error"),
                        userRowId = userRowId,
                        assistantRowId = assistantRowId,
                        storageIssue = resultObj?.replyStorageIssue(assistantRowId),
                        providerInterruption = interrupted?.providerInterruption,
                    )
                // Removing the observation unlocks dispatch. Hold the queue before publishing the terminal state.
                if (outcome == "interrupted" || outcome == "cancelled") session.pauseLocalDispatch()
                session.observedNative = null
                val record = session.observedInterruption(observed, completion, interrupted?.body.orEmpty())
                onTerminalObserved(session, record, completion)
                onClearedStaleObserved(session, true)
                ObservationReconcileOutcome.ClearedTerminal(completion)
            }
            DetachedPhase.Queued,
            DetachedPhase.Accepted,
            DetachedPhase.Running,
            DetachedPhase.Unknown,
            -> ObservationReconcileOutcome.StillActive(phase)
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
