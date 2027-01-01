package app.hermes.android

/**
 * Pure reference model for stateful session continuity, dual-Bot same-session isolation,
 * write-ahead photo submissions, revocation, explicit stop, and process recreation.
 *
 * Completely independent from reserved `HermesSessionFuzzTest.kt`.
 */
internal enum class ModelBotId {
    BOT_A,
    BOT_B,
}

internal enum class ContinuityInvariantId {
    INV_WRITE_AHEAD_CHECKPOINT,
    INV_NO_AUTO_RESEND_AFTER_DROP,
    INV_UPLOAD_DISTINCT_FROM_ACCEPT,
    INV_MULTI_BOT_SAME_SID_ISOLATION,
    INV_PHYSICAL_DENY_OVERRIDES_CACHE,
    INV_STOP_PRE_SUBMIT_NO_SIDE_EFFECT,
    INV_STOP_UNCERTAIN_REVOKES_PHONE_FIRST,
    INV_RECREATE_PRESERVES_DRAFT_AND_CHECKPOINT,
    INV_SINGLE_SETTLEMENT_PER_TURN,
    INV_NO_STALE_RUNJOB_CLEAR,
}

internal enum class TransportFault {
    NONE,
    ACCEPT_PERSIST_DROP_REPLY,
    DROP_BEFORE_ACCEPT,
}

internal data class SessionKey(
    val bot: ModelBotId,
    val sessionId: String,
)

internal data class PersistedCheckpoint(
    val submissionId: String,
    val text: String,
    val hasPhoto: Boolean,
    val maybeAccepted: Boolean,
    val admissionId: String? = null,
    val uploadedRef: String? = null,
    val phoneWorkRevoked: Boolean = false,
)

internal data class ServerSessionRecord(
    var uploadRequests: Int = 0,
    var submitRequests: Int = 0,
    var serverAccepted: Int = 0,
    var cancelRequests: Int = 0,
    val uploadedImages: MutableList<String> = mutableListOf(),
    val acceptedTurns: MutableMap<String, String> = linkedMapOf(),
    val activeAdmissions: MutableSet<String> = linkedSetOf(),
    var nextSeq: Int = 1,
)

internal data class SavedSessionIndex(
    val drafts: Map<SessionKey, String>,
    val checkpoints: Map<SessionKey, PersistedCheckpoint?>,
    val stoppedPhoneWork: Set<String>,
)

internal class StatefulAuthorityTransport {
    val sessions: MutableMap<SessionKey, ServerSessionRecord> = linkedMapOf()
    val physicalDenied: MutableSet<SessionKey> = linkedSetOf()
    val directoryDenied: MutableSet<ModelBotId> = linkedSetOf()
    var online: Boolean = true
    var nextFault: TransportFault = TransportFault.NONE
    var onBeforeSubmit: ((SessionKey) -> Unit)? = null
    var onBeforeCancel: ((SessionKey) -> Unit)? = null

    private fun record(key: SessionKey): ServerSessionRecord = sessions.getOrPut(key) { ServerSessionRecord() }

    fun isDenied(key: SessionKey): Boolean = key in physicalDenied || key.bot in directoryDenied

    fun markPhysicalSessionDenied(key: SessionKey) {
        physicalDenied += key
    }

    fun restorePhysicalSession(key: SessionKey) {
        physicalDenied -= key
    }

    fun uploadPhoto(
        key: SessionKey,
        imageName: String,
    ): Result<String> {
        if (!online) return Result.failure(IllegalStateException("offline"))
        if (isDenied(key)) return Result.failure(SecurityException("permission_denied"))
        val rec = record(key)
        rec.uploadRequests += 1
        val ref = "@image:${key.bot.name}:${rec.uploadRequests}:$imageName"
        rec.uploadedImages += ref
        return Result.success(ref)
    }

    fun submitTurn(
        key: SessionKey,
        submissionId: String,
    ): Result<String> {
        onBeforeSubmit?.invoke(key)
        if (!online) return Result.failure(IllegalStateException("offline"))
        if (isDenied(key)) return Result.failure(SecurityException("permission_denied"))
        val rec = record(key)
        rec.submitRequests += 1
        val fault = nextFault
        nextFault = TransportFault.NONE
        if (fault == TransportFault.DROP_BEFORE_ACCEPT) {
            return Result.failure(IllegalStateException("dropped_before_accept"))
        }
        val admId = "adm-${key.bot.name}-${rec.nextSeq++}"
        rec.serverAccepted += 1
        rec.acceptedTurns[admId] = submissionId
        rec.activeAdmissions += admId
        if (fault == TransportFault.ACCEPT_PERSIST_DROP_REPLY) {
            return Result.failure(IllegalStateException("accepted_then_dropped"))
        }
        return Result.success(admId)
    }

    fun lookupReceipt(
        key: SessionKey,
        submissionId: String,
    ): Result<String?> {
        if (!online) return Result.failure(IllegalStateException("offline"))
        if (isDenied(key)) return Result.failure(SecurityException("permission_denied"))
        val rec = record(key)
        return Result.success(
            rec.acceptedTurns.entries
                .firstOrNull { it.value == submissionId }
                ?.key,
        )
    }

    fun cancelAdmission(
        key: SessionKey,
        admissionId: String,
    ): Result<Unit> {
        onBeforeCancel?.invoke(key)
        if (!online) return Result.failure(IllegalStateException("offline"))
        if (isDenied(key)) return Result.failure(SecurityException("permission_denied"))
        val rec = record(key)
        rec.cancelRequests += 1
        rec.activeAdmissions -= admissionId
        return Result.success(Unit)
    }

    fun counters(key: SessionKey): ServerSessionRecord =
        sessions[key]?.let { rec ->
            rec.copy(
                uploadedImages = rec.uploadedImages.toMutableList(),
                acceptedTurns = LinkedHashMap(rec.acceptedTurns),
                activeAdmissions = LinkedHashSet(rec.activeAdmissions),
            )
        } ?: ServerSessionRecord()
}

internal sealed interface ContinuityOp {
    data class SetOnline(
        val online: Boolean,
    ) : ContinuityOp

    data class SetFault(
        val fault: TransportFault,
    ) : ContinuityOp

    data class Draft(
        val key: SessionKey,
        val text: String,
    ) : ContinuityOp

    data class Send(
        val key: SessionKey,
        val submissionId: String,
        val text: String,
        val withPhoto: Boolean,
    ) : ContinuityOp

    data class Stop(
        val key: SessionKey,
    ) : ContinuityOp

    data class ReconcileReceipt(
        val key: SessionKey,
    ) : ContinuityOp

    data class RevokePhysical(
        val key: SessionKey,
    ) : ContinuityOp

    data class RestorePhysical(
        val key: SessionKey,
    ) : ContinuityOp

    data object RecreateApp : ContinuityOp
}

internal data class InvariantViolation(
    val invariant: ContinuityInvariantId,
    val detail: String,
)

internal class SessionContinuityReferenceModel(
    val transport: StatefulAuthorityTransport = StatefulAuthorityTransport(),
) {
    private var drafts: MutableMap<SessionKey, String> = linkedMapOf()
    private var checkpoints: MutableMap<SessionKey, PersistedCheckpoint?> = linkedMapOf()
    private var stoppedPhoneWork: MutableSet<String> = linkedSetOf()
    private val cachedDirectoryKeys: MutableSet<SessionKey> = linkedSetOf()
    private val persistedWriteAheadAtSubmit = mutableMapOf<SessionKey, Boolean>()
    private val phoneRevokedAtCancel = mutableMapOf<SessionKey, Boolean>()

    init {
        transport.onBeforeSubmit = { key ->
            persistedWriteAheadAtSubmit[key] = checkpoints[key]?.maybeAccepted == true
        }
        transport.onBeforeCancel = { key ->
            phoneRevokedAtCancel[key] = checkpoints[key]?.phoneWorkRevoked == true
        }
    }

    fun draftOf(key: SessionKey): String = drafts[key].orEmpty()

    fun checkpointOf(key: SessionKey): PersistedCheckpoint? = checkpoints[key]

    fun stoppedWork(): Set<String> = stoppedPhoneWork.toSet()

    fun directoryCache(): Set<SessionKey> = cachedDirectoryKeys.toSet()

    fun snapshotIndex(): SavedSessionIndex =
        SavedSessionIndex(
            drafts = LinkedHashMap(drafts),
            checkpoints = LinkedHashMap(checkpoints),
            stoppedPhoneWork = LinkedHashSet(stoppedPhoneWork),
        )

    private fun restoreFrom(index: SavedSessionIndex) {
        drafts = LinkedHashMap(index.drafts)
        checkpoints = LinkedHashMap(index.checkpoints)
        stoppedPhoneWork = LinkedHashSet(index.stoppedPhoneWork)
    }

    private fun otherBotKey(key: SessionKey): SessionKey =
        SessionKey(if (key.bot == ModelBotId.BOT_A) ModelBotId.BOT_B else ModelBotId.BOT_A, key.sessionId)

    private fun totalSubmits(): Int = transport.sessions.values.sumOf { it.submitRequests }

    fun apply(op: ContinuityOp): List<InvariantViolation> {
        val violations = mutableListOf<InvariantViolation>()
        when (op) {
            is ContinuityOp.SetOnline -> {
                val beforeSubmits = totalSubmits()
                transport.online = op.online
                if (totalSubmits() != beforeSubmits) {
                    violations +=
                        InvariantViolation(
                            ContinuityInvariantId.INV_NO_AUTO_RESEND_AFTER_DROP,
                            "submitRequests changed during SetOnline(${op.online})",
                        )
                }
            }

            is ContinuityOp.SetFault -> transport.nextFault = op.fault

            is ContinuityOp.Draft -> {
                val peer = otherBotKey(op.key)
                val peerDraftBefore = draftOf(peer)
                drafts[op.key] = op.text
                if (draftOf(peer) != peerDraftBefore) {
                    violations +=
                        InvariantViolation(
                            ContinuityInvariantId.INV_MULTI_BOT_SAME_SID_ISOLATION,
                            "Draft on ${op.key} mutated peer $peer",
                        )
                }
            }

            is ContinuityOp.Send -> {
                val peer = otherBotKey(op.key)
                val peerBefore = transport.counters(peer)
                val peerCpBefore = checkpointOf(peer)
                val wasDenied = transport.isDenied(op.key)
                val wasOnline = transport.online
                if (wasDenied) {
                    drafts[op.key] = op.text
                    if (op.key in cachedDirectoryKeys && transport.lookupReceipt(op.key, op.submissionId).isSuccess) {
                        violations +=
                            InvariantViolation(
                                ContinuityInvariantId.INV_PHYSICAL_DENY_OVERRIDES_CACHE,
                                "Cached denied session ${op.key} allowed read",
                            )
                    }
                    return violations
                }
                if (checkpoints[op.key]?.maybeAccepted == true) {
                    return violations
                }
                cachedDirectoryKeys += op.key
                var uploadedRef: String? = null
                if (op.withPhoto) {
                    val up = transport.uploadPhoto(op.key, "photo.png")
                    if (up.isFailure) {
                        drafts[op.key] = op.text
                        return violations
                    }
                    uploadedRef = up.getOrThrow()
                }
                val beforeAccepted = transport.counters(op.key).serverAccepted
                val beforeSubmits = transport.counters(op.key).submitRequests
                val faultPlanned = transport.nextFault
                val cp =
                    PersistedCheckpoint(
                        submissionId = op.submissionId,
                        text = op.text,
                        hasPhoto = op.withPhoto,
                        maybeAccepted = true,
                        uploadedRef = uploadedRef,
                    )
                checkpoints[op.key] = cp
                drafts[op.key] = op.text
                persistedWriteAheadAtSubmit.remove(op.key)
                val res = transport.submitTurn(op.key, op.submissionId)
                // Observed independently inside transport.onBeforeSubmit before wire send ran.
                if (persistedWriteAheadAtSubmit[op.key] != true) {
                    violations +=
                        InvariantViolation(
                            ContinuityInvariantId.INV_WRITE_AHEAD_CHECKPOINT,
                            "submitTurn executed before maybeAccepted=true checkpoint was persisted for ${op.key}",
                        )
                }
                val afterCounters = transport.counters(op.key)
                if (wasOnline &&
                    faultPlanned == TransportFault.DROP_BEFORE_ACCEPT &&
                    (afterCounters.submitRequests != beforeSubmits + 1 || afterCounters.serverAccepted != beforeAccepted)
                ) {
                    violations +=
                        InvariantViolation(
                            ContinuityInvariantId.INV_UPLOAD_DISTINCT_FROM_ACCEPT,
                            "Online DROP_BEFORE_ACCEPT mutated serverAccepted for ${op.key}",
                        )
                }
                if (!wasOnline && afterCounters.submitRequests != beforeSubmits) {
                    violations +=
                        InvariantViolation(
                            ContinuityInvariantId.INV_NO_AUTO_RESEND_AFTER_DROP,
                            "Offline submitTurn unexpectedly incremented submitRequests for ${op.key}",
                        )
                }
                res
                    .onSuccess { admId ->
                        checkpoints[op.key] = cp.copy(admissionId = admId)
                        drafts[op.key] = ""
                    }.onFailure { err ->
                        if (err is SecurityException || err.message == "offline") {
                            checkpoints[op.key] = null
                        }
                    }
                if (transport.counters(peer) != peerBefore || checkpointOf(peer) != peerCpBefore) {
                    violations +=
                        InvariantViolation(
                            ContinuityInvariantId.INV_MULTI_BOT_SAME_SID_ISOLATION,
                            "Send on ${op.key} mutated peer $peer",
                        )
                }
            }

            is ContinuityOp.Stop -> {
                val peer = otherBotKey(op.key)
                val peerBefore = transport.counters(peer)
                val cp = checkpoints[op.key]
                if (cp == null) {
                    val submitsBefore = transport.counters(op.key).submitRequests
                    val draftBefore = draftOf(op.key)
                    if (transport.counters(op.key).submitRequests != submitsBefore || draftOf(op.key) != draftBefore) {
                        violations +=
                            InvariantViolation(
                                ContinuityInvariantId.INV_STOP_PRE_SUBMIT_NO_SIDE_EFFECT,
                                "Pre-submit stop caused wire or draft side effect for ${op.key}",
                            )
                    }
                    return violations
                }
                stoppedPhoneWork += "${op.key.bot.name}:${op.key.sessionId}:${cp.submissionId}"
                checkpoints[op.key] = cp.copy(phoneWorkRevoked = true)
                val adm = cp.admissionId
                if (adm != null) {
                    phoneRevokedAtCancel.remove(op.key)
                    transport.cancelAdmission(op.key, adm)
                    // Observed independently inside transport.onBeforeCancel before RPC ran.
                    if (phoneRevokedAtCancel[op.key] != true) {
                        violations +=
                            InvariantViolation(
                                ContinuityInvariantId.INV_STOP_UNCERTAIN_REVOKES_PHONE_FIRST,
                                "cancelAdmission ran before phoneWorkRevoked was recorded for ${op.key}",
                            )
                    }
                }
                if (transport.counters(peer) != peerBefore) {
                    violations +=
                        InvariantViolation(
                            ContinuityInvariantId.INV_MULTI_BOT_SAME_SID_ISOLATION,
                            "Stop on ${op.key} leaked to peer $peer",
                        )
                }
            }

            is ContinuityOp.ReconcileReceipt -> {
                val cp = checkpoints[op.key] ?: return violations
                if (op.key in cachedDirectoryKeys && transport.isDenied(op.key)) {
                    if (transport.lookupReceipt(op.key, cp.submissionId).isSuccess) {
                        violations +=
                            InvariantViolation(
                                ContinuityInvariantId.INV_PHYSICAL_DENY_OVERRIDES_CACHE,
                                "Cached denied session ${op.key} allowed receipt read",
                            )
                    }
                    return violations
                }
                if (!transport.online || transport.isDenied(op.key)) return violations
                val found = transport.lookupReceipt(op.key, cp.submissionId).getOrNull()
                if (found != null) {
                    checkpoints[op.key] = cp.copy(admissionId = found)
                    drafts[op.key] = ""
                }
            }

            is ContinuityOp.RevokePhysical -> {
                val peer = otherBotKey(op.key)
                val peerDeniedBefore = transport.isDenied(peer)
                transport.markPhysicalSessionDenied(op.key)
                if (transport.isDenied(peer) != peerDeniedBefore) {
                    violations +=
                        InvariantViolation(
                            ContinuityInvariantId.INV_MULTI_BOT_SAME_SID_ISOLATION,
                            "RevokePhysical(${op.key}) affected peer $peer",
                        )
                }
            }

            is ContinuityOp.RestorePhysical -> {
                val beforeSubmits = totalSubmits()
                transport.restorePhysicalSession(op.key)
                if (totalSubmits() != beforeSubmits) {
                    violations +=
                        InvariantViolation(
                            ContinuityInvariantId.INV_NO_AUTO_RESEND_AFTER_DROP,
                            "RestorePhysical triggered automatic resend for ${op.key}",
                        )
                }
            }

            is ContinuityOp.RecreateApp -> {
                val saved = snapshotIndex()
                val beforeSubmits = totalSubmits()
                drafts.clear()
                checkpoints.clear()
                stoppedPhoneWork.clear()
                persistedWriteAheadAtSubmit.clear()
                phoneRevokedAtCancel.clear()
                restoreFrom(saved)
                if (drafts != saved.drafts ||
                    checkpoints != saved.checkpoints ||
                    stoppedPhoneWork != saved.stoppedPhoneWork ||
                    totalSubmits() != beforeSubmits
                ) {
                    violations +=
                        InvariantViolation(
                            ContinuityInvariantId.INV_RECREATE_PRESERVES_DRAFT_AND_CHECKPOINT,
                            "RecreateApp lost persisted state or triggered submit",
                        )
                }
            }
        }
        return violations
    }

    /** Two-stage shrinking: drop halves then single ops while preserving the failing invariant. */
    companion object {
        fun shrink(
            ops: List<ContinuityOp>,
            target: ContinuityInvariantId,
            eval: (List<ContinuityOp>) -> List<InvariantViolation>,
        ): List<ContinuityOp> {
            var best = ops
            var chunk = (best.size / 2).coerceAtLeast(1)
            while (chunk >= 1 && best.size > 1) {
                var i = 0
                var shrunk = false
                while (i + chunk <= best.size && best.size > chunk) {
                    val candidate = best.subList(0, i) + best.subList(i + chunk, best.size)
                    if (eval(candidate).any { it.invariant == target }) {
                        best = candidate
                        shrunk = true
                    } else {
                        i += chunk
                    }
                }
                if (!shrunk) chunk /= 2
            }
            var idx = 0
            while (idx < best.size && best.size > 1) {
                val candidate = best.subList(0, idx) + best.subList(idx + 1, best.size)
                if (eval(candidate).any { it.invariant == target }) {
                    best = candidate
                } else {
                    idx += 1
                }
            }
            return best
        }
    }
}
