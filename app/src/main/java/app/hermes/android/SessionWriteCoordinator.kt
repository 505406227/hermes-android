package app.hermes.android

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class SessionWriteKey(
    val accountKey: String,
    val profile: String,
    val physicalSessionId: String,
) {
    val rewindSlot: String get() = "rec:${profile.length}:$profile:$physicalSessionId"
}

internal enum class RewindResendPhase {
    PREPARED,
    REWIND_UNCONFIRMED,
    REWIND_CONFIRMED,
    SUBMIT_UNCONFIRMED,
}

internal data class PendingRewindResend(
    val accountKey: String,
    val profile: String,
    val sessionId: String,
    val targetMessageId: Long,
    val rewindRequestId: String,
    val submitSubmissionId: String,
    val expectedRevision: Long,
    val expectedGeneration: Long,
    val userVisibleDraft: String,
    val attachmentIds: List<String>,
    val phase: RewindResendPhase,
    val rewoundRevision: Long? = null,
    val rewoundGeneration: Long? = null,
    val rewoundNewHeadId: Long? = null,
    val lastError: String = "",
    val confirmedAdmissionId: String = "",
) {
    val key: SessionWriteKey get() = SessionWriteKey(accountKey, profile, sessionId)

    fun toUiRecovery(): PendingRewindRecovery =
        PendingRewindRecovery(
            sessionId = sessionId,
            targetMessageId = targetMessageId,
            draftText = userVisibleDraft,
            attachmentIds = attachmentIds,
            rewoundConfirmed = phase == RewindResendPhase.REWIND_CONFIRMED || phase == RewindResendPhase.SUBMIT_UNCONFIRMED,
            reason =
                lastError.ifBlank {
                    when (phase) {
                        RewindResendPhase.PREPARED -> "待开始回退重发"
                        RewindResendPhase.REWIND_UNCONFIRMED -> "历史回退结果未确认，请先核对后再发送"
                        RewindResendPhase.REWIND_CONFIRMED -> "历史已回退，草稿待发送"
                        RewindResendPhase.SUBMIT_UNCONFIRMED -> "消息提交结果待核对，已保留草稿"
                    }
                },
            requiresLocalAttachments = phase != RewindResendPhase.SUBMIT_UNCONFIRMED && attachmentIds.isNotEmpty(),
            canCheckProgressOnly =
                phase == RewindResendPhase.REWIND_UNCONFIRMED || phase == RewindResendPhase.SUBMIT_UNCONFIRMED,
            rewoundNewHeadId = rewoundNewHeadId,
            submitSubmissionId = submitSubmissionId,
            confirmedAdmissionId = confirmedAdmissionId,
        )

    fun encode(): JSONObject =
        JSONObject()
            .put("account_key", accountKey)
            .put("profile", profile)
            .put("session_id", sessionId)
            .put("target_message_id", targetMessageId)
            .put("rewind_request_id", rewindRequestId)
            .put("submit_submission_id", submitSubmissionId)
            .put("expected_revision", expectedRevision)
            .put("expected_generation", expectedGeneration)
            .put("draft_text", userVisibleDraft)
            .put("attachment_ids", JSONArray(attachmentIds))
            .put("phase", phase.name)
            .apply {
                rewoundRevision?.let { put("rewound_revision", it) }
                rewoundGeneration?.let { put("rewound_generation", it) }
                rewoundNewHeadId?.let { put("rewound_new_head_id", it) }
                if (lastError.isNotEmpty()) put("last_error", lastError)
                if (confirmedAdmissionId.isNotEmpty()) put("confirmed_admission_id", confirmedAdmissionId)
            }

    companion object {
        fun decode(raw: JSONObject): PendingRewindResend? =
            runCatching {
                val accountKey = raw.getString("account_key")
                val profile = raw.getString("profile")
                val sessionId = raw.getString("session_id")
                val targetId = raw.getLong("target_message_id")
                val rewindId = raw.getString("rewind_request_id")
                val submitId = raw.getString("submit_submission_id")
                val rev = raw.getLong("expected_revision")
                val gen = raw.getLong("expected_generation")
                val draft = raw.optString("draft_text", "")
                val attachments = raw.optJSONArray("attachment_ids").toStringList()
                val phase = RewindResendPhase.valueOf(raw.getString("phase"))
                if (accountKey.isBlank() ||
                    profile.isBlank() ||
                    sessionId.isBlank() ||
                    targetId <= 0L ||
                    rewindId.isBlank() ||
                    submitId.isBlank() ||
                    rev < 0L ||
                    gen < 0L
                ) {
                    return null
                }
                val rewoundRevision =
                    if (!raw.has("rewound_revision") || raw.isNull("rewound_revision")) {
                        null
                    } else {
                        raw.longOrNull("rewound_revision")?.takeIf { it >= 0L } ?: return null
                    }
                val rewoundGeneration =
                    if (!raw.has("rewound_generation") || raw.isNull("rewound_generation")) {
                        null
                    } else {
                        raw.longOrNull("rewound_generation")?.takeIf { it >= 0L } ?: return null
                    }
                val rewoundNewHeadId =
                    if (!raw.has("rewound_new_head_id") || raw.isNull("rewound_new_head_id")) {
                        null
                    } else {
                        raw.longOrNull("rewound_new_head_id")?.takeIf { it >= 0L } ?: return null
                    }
                PendingRewindResend(
                    accountKey = accountKey,
                    profile = profile,
                    sessionId = sessionId,
                    targetMessageId = targetId,
                    rewindRequestId = rewindId,
                    submitSubmissionId = submitId,
                    expectedRevision = rev,
                    expectedGeneration = gen,
                    userVisibleDraft = draft,
                    attachmentIds = attachments,
                    phase = phase,
                    rewoundRevision = rewoundRevision,
                    rewoundGeneration = rewoundGeneration,
                    rewoundNewHeadId = rewoundNewHeadId,
                    lastError = raw.optString("last_error", ""),
                    confirmedAdmissionId = (raw.opt("confirmed_admission_id") as? String)?.trim().orEmpty(),
                )
            }.getOrNull()
    }
}

internal interface RewindRecoveryStore {
    fun get(key: SessionWriteKey): PendingRewindResend?

    fun save(record: PendingRewindResend): Boolean

    fun remove(key: SessionWriteKey)

    fun clearAccount(accountKey: String)

    fun clearRevokedProfiles(
        accountKey: String,
        allowedProfiles: Set<String>,
    )

    fun clearSessions(
        accountKey: String,
        profile: String,
        physicalSessionIds: Set<String>,
    )
}

internal class InMemoryRewindRecoveryStore : RewindRecoveryStore {
    private val lock = Any()
    private val records = LinkedHashMap<SessionWriteKey, PendingRewindResend>()

    override fun get(key: SessionWriteKey): PendingRewindResend? = synchronized(lock) { records[key] }

    override fun save(record: PendingRewindResend): Boolean {
        synchronized(lock) {
            records[record.key] = record
        }
        return true
    }

    override fun remove(key: SessionWriteKey) {
        synchronized(lock) { records.remove(key) }
    }

    override fun clearAccount(accountKey: String) {
        synchronized(lock) { records.keys.removeAll { it.accountKey == accountKey } }
    }

    override fun clearRevokedProfiles(
        accountKey: String,
        allowedProfiles: Set<String>,
    ) {
        synchronized(lock) {
            records.keys.removeAll { it.accountKey == accountKey && it.profile !in allowedProfiles }
        }
    }

    override fun clearSessions(
        accountKey: String,
        profile: String,
        physicalSessionIds: Set<String>,
    ) {
        if (physicalSessionIds.isEmpty()) return
        synchronized(lock) {
            records.keys.removeAll {
                it.accountKey == accountKey && it.profile == profile && it.physicalSessionId in physicalSessionIds
            }
        }
    }
}

internal fun parseRewindRecoveryPrefProfile(prefKey: String): String? {
    if (!prefKey.startsWith("rec:")) return null
    val afterPrefix = prefKey.substring(4)
    val sep = afterPrefix.indexOf(':')
    if (sep <= 0) return null
    val length = afterPrefix.substring(0, sep).toIntOrNull() ?: return null
    if (length < 0) return null
    val profileStart = sep + 1
    val profileEnd = profileStart + length
    if (profileEnd >= afterPrefix.length || afterPrefix[profileEnd] != ':') return null
    return afterPrefix.substring(profileStart, profileEnd)
}

internal class SharedPreferencesRewindRecoveryStore(
    private val context: Context,
) : RewindRecoveryStore {
    private val lock = Any()

    private fun prefs(accountKey: String) = context.accountPreferences("rewind_recovery", accountKey)

    override fun get(key: SessionWriteKey): PendingRewindResend? =
        synchronized(lock) {
            val raw = prefs(key.accountKey).getString(key.rewindSlot, null) ?: return null
            runCatching { PendingRewindResend.decode(JSONObject(raw)) }.getOrNull()?.takeIf { it.key == key }
        }

    override fun save(record: PendingRewindResend): Boolean =
        synchronized(lock) {
            prefs(record.accountKey).edit().putString(record.key.rewindSlot, record.encode().toString()).commit()
        }

    override fun remove(key: SessionWriteKey) {
        synchronized(lock) {
            prefs(key.accountKey).edit().remove(key.rewindSlot).commit()
        }
    }

    override fun clearAccount(accountKey: String) {
        synchronized(lock) {
            prefs(accountKey).edit().clear().commit()
        }
    }

    override fun clearRevokedProfiles(
        accountKey: String,
        allowedProfiles: Set<String>,
    ) {
        synchronized(lock) {
            val store = prefs(accountKey)
            val entries = store.all
            val keysToRemove =
                entries.keys.filter { rawKey ->
                    val parsedProfile = parseRewindRecoveryPrefProfile(rawKey)
                    if (parsedProfile != null) {
                        parsedProfile !in allowedProfiles
                    } else {
                        val decoded =
                            (entries[rawKey] as? String)?.let { raw ->
                                runCatching { PendingRewindResend.decode(JSONObject(raw)) }.getOrNull()
                            }
                        decoded == null || decoded.profile !in allowedProfiles
                    }
                }
            if (keysToRemove.isNotEmpty()) {
                val editor = store.edit()
                keysToRemove.forEach(editor::remove)
                editor.commit()
            }
        }
    }

    override fun clearSessions(
        accountKey: String,
        profile: String,
        physicalSessionIds: Set<String>,
    ) {
        if (physicalSessionIds.isEmpty()) return
        synchronized(lock) {
            val store = prefs(accountKey)
            val editor = store.edit()
            var removedAny = false
            for (sid in physicalSessionIds) {
                if (sid.isBlank()) continue
                editor.remove(SessionWriteKey(accountKey, profile, sid).rewindSlot)
                removedAny = true
            }
            if (removedAny) editor.commit()
        }
    }
}

internal data class SessionModelApplied(
    val model: String,
    val provider: String,
    val revision: Long?,
)

internal data class RewindResult(
    val rewoundCount: Int,
    val newHeadId: Long?,
    val revision: Long,
    val executionGeneration: Long,
)

internal data class RewindAndResendResult(
    val rewind: RewindResult?,
    val submitSubmissionId: String,
    val recoveredSubmission: Boolean = false,
)

private class PendingModelConfirmation(
    val handle: String,
    val accountKey: String,
    val authGeneration: Long,
    val profile: String,
    val sessionId: String,
    val expectedRevision: Long,
    val expectedGeneration: Long,
    val targetModel: String,
    val targetProvider: String,
    val sha256Token: String,
    val originalRequestId: String,
) {
    override fun toString(): String = "PendingModelConfirmation(redacted)"
}

private val sha256ConfirmPattern = Regex("[0-9a-fA-F]{64}")
private const val REVOKED_MUTATION_MESSAGE = "账号或会话权限已变化，操作已取消"
private const val MODEL_OUTCOME_UNCONFIRMED_MESSAGE = "模型切换结果未确认，请刷新核对当前模型"
private const val REWIND_RECOVERY_SAVE_FAILED_MESSAGE = "历史已回退，但无法保存恢复记录，已暂停自动重发，请核对并手动发送草稿"
private val positiveModelMutationStatuses =
    setOf("applied", "ok", "updated", "deferred", "replayed", "succeeded", "unchanged")

/**
 * Coordinates HTTP and WS mutations per (account, profile, physicalSessionId):
 * - Local serial exclusion prevents HTTP PATCH/DELETE and WS session.mutate races.
 * - Never blindly retries on 409 / revision_conflict / stale_generation (refreshes once, asks user).
 * - Isolates session.mutate(model) SHA-256 confirm tokens from UI/logs and mints a fresh request_id.
 * - Persists two-step edit-resend / regenerate state across disconnects and restarts.
 */
internal class SessionWriteCoordinator(
    private val recoveryStore: RewindRecoveryStore = InMemoryRewindRecoveryStore(),
    private val newRequestId: () -> String = { UUID.randomUUID().toString().replace("-", "") },
) {
    private data class RevocationSnapshot(
        val accountGen: Long,
        val profileGen: Long,
        val sessionGen: Long,
    )

    private enum class SaveIfCurrentResult {
        SAVED,
        STORE_FAILED,
        REVOKED,
    }

    private val lock = Any()
    private val sessionLocks = HashMap<SessionWriteKey, Mutex>()
    private val pendingConfirmations = LinkedHashMap<String, PendingModelConfirmation>()
    private val accountRevocations = HashMap<String, Long>()
    private val profileRevocations = HashMap<Pair<String, String>, Long>()
    private val sessionRevocations = HashMap<SessionWriteKey, Long>()
    private val knownProfilesByAccount = HashMap<String, MutableSet<String>>()

    private fun mutexFor(key: SessionWriteKey): Mutex =
        synchronized(lock) {
            sessionLocks.getOrPut(key) { Mutex() }
        }

    private fun captureRevocationSnapshot(key: SessionWriteKey): RevocationSnapshot =
        synchronized(lock) {
            knownProfilesByAccount.getOrPut(key.accountKey) { HashSet() }.add(key.profile)
            RevocationSnapshot(
                accountGen = accountRevocations[key.accountKey] ?: 0L,
                profileGen = profileRevocations[key.accountKey to key.profile] ?: 0L,
                sessionGen = sessionRevocations[key] ?: 0L,
            )
        }

    private fun isRevocationCurrentLocked(
        key: SessionWriteKey,
        snapshot: RevocationSnapshot,
    ): Boolean =
        (accountRevocations[key.accountKey] ?: 0L) == snapshot.accountGen &&
            (profileRevocations[key.accountKey to key.profile] ?: 0L) == snapshot.profileGen &&
            (sessionRevocations[key] ?: 0L) == snapshot.sessionGen

    private fun isRevocationCurrent(
        key: SessionWriteKey,
        snapshot: RevocationSnapshot,
    ): Boolean = synchronized(lock) { isRevocationCurrentLocked(key, snapshot) }

    private fun saveRecoveryIfCurrent(
        key: SessionWriteKey,
        snapshot: RevocationSnapshot,
        record: PendingRewindResend,
    ): SaveIfCurrentResult =
        synchronized(lock) {
            if (!isRevocationCurrentLocked(key, snapshot)) return SaveIfCurrentResult.REVOKED
            if (recoveryStore.save(record)) SaveIfCurrentResult.SAVED else SaveIfCurrentResult.STORE_FAILED
        }

    private fun removeRecoveryIfCurrent(
        key: SessionWriteKey,
        snapshot: RevocationSnapshot,
    ): Boolean =
        synchronized(lock) {
            if (!isRevocationCurrentLocked(key, snapshot)) return false
            recoveryStore.remove(key)
            true
        }

    fun clearAccount(accountKey: String) {
        synchronized(lock) {
            accountRevocations[accountKey] = (accountRevocations[accountKey] ?: 0L) + 1L
            pendingConfirmations.values.removeAll { it.accountKey == accountKey }
            recoveryStore.clearAccount(accountKey)
        }
    }

    fun invalidateAccount(accountKey: String) {
        synchronized(lock) {
            accountRevocations[accountKey] = (accountRevocations[accountKey] ?: 0L) + 1L
            pendingConfirmations.values.removeAll { it.accountKey == accountKey }
        }
    }

    fun invalidateProfile(
        accountKey: String,
        profile: String,
    ) {
        synchronized(lock) {
            val profileKey = accountKey to profile
            profileRevocations[profileKey] = (profileRevocations[profileKey] ?: 0L) + 1L
            pendingConfirmations.values.removeAll {
                it.accountKey == accountKey && it.profile == profile
            }
        }
    }

    fun clearPendingConfirmationsForProfile(
        accountKey: String,
        profile: String,
    ) {
        synchronized(lock) {
            pendingConfirmations.values.removeAll {
                it.accountKey == accountKey && it.profile == profile
            }
        }
    }

    fun clearRevokedProfiles(
        accountKey: String,
        allowedProfiles: Set<String>,
    ) {
        synchronized(lock) {
            val profilesToBump =
                buildSet {
                    knownProfilesByAccount[accountKey]?.forEach {
                        if (it !in allowedProfiles) add(it)
                    }
                    pendingConfirmations.values.forEach {
                        if (it.accountKey == accountKey && it.profile !in allowedProfiles) add(it.profile)
                    }
                    sessionLocks.keys.forEach {
                        if (it.accountKey == accountKey && it.profile !in allowedProfiles) add(it.profile)
                    }
                }
            for (profile in profilesToBump) {
                val profileKey = accountKey to profile
                profileRevocations[profileKey] = (profileRevocations[profileKey] ?: 0L) + 1L
            }
            if (allowedProfiles.isEmpty()) {
                accountRevocations[accountKey] = (accountRevocations[accountKey] ?: 0L) + 1L
            }
            pendingConfirmations.values.removeAll { it.accountKey == accountKey && it.profile !in allowedProfiles }
            recoveryStore.clearRevokedProfiles(accountKey, allowedProfiles)
        }
    }

    fun clearSessions(
        accountKey: String,
        profile: String,
        physicalSessionIds: Set<String>,
    ) {
        if (physicalSessionIds.isEmpty()) return
        synchronized(lock) {
            for (sid in physicalSessionIds) {
                if (sid.isBlank()) continue
                val sessionKey = SessionWriteKey(accountKey, profile, sid)
                sessionRevocations[sessionKey] = (sessionRevocations[sessionKey] ?: 0L) + 1L
            }
            pendingConfirmations.values.removeAll {
                it.accountKey == accountKey && it.profile == profile && it.sessionId in physicalSessionIds
            }
            recoveryStore.clearSessions(accountKey, profile, physicalSessionIds)
        }
    }

    fun invalidateAuthGeneration(authGeneration: Long) {
        synchronized(lock) {
            pendingConfirmations.values.removeAll { it.authGeneration != authGeneration }
        }
    }

    fun pendingRecovery(key: SessionWriteKey): PendingRewindRecovery? = synchronized(lock) { recoveryStore.get(key)?.toUiRecovery() }

    fun dismissPendingRecovery(key: SessionWriteKey) {
        synchronized(lock) {
            recoveryStore.remove(key)
        }
    }

    fun markSubmissionAccepted(
        key: SessionWriteKey,
        submissionId: String,
        admissionId: String,
    ) {
        val cleanSubmissionId = submissionId.trim()
        val cleanAdmissionId = admissionId.trim()
        if (cleanSubmissionId.isEmpty() || cleanAdmissionId.isEmpty()) return
        synchronized(lock) {
            val current = recoveryStore.get(key) ?: return
            if (current.phase != RewindResendPhase.SUBMIT_UNCONFIRMED ||
                current.submitSubmissionId != cleanSubmissionId ||
                current.confirmedAdmissionId == cleanAdmissionId
            ) {
                return
            }
            recoveryStore.save(current.copy(confirmedAdmissionId = cleanAdmissionId))
        }
    }

    fun completeSubmittedRecovery(
        key: SessionWriteKey,
        submissionId: String,
    ) {
        val cleanSubmissionId = submissionId.trim()
        if (cleanSubmissionId.isEmpty()) return
        synchronized(lock) {
            val current = recoveryStore.get(key) ?: return
            if (current.phase != RewindResendPhase.SUBMIT_UNCONFIRMED ||
                current.submitSubmissionId != cleanSubmissionId
            ) {
                return
            }
            recoveryStore.remove(key)
        }
    }

    suspend fun <T> runSerializedMutation(
        key: SessionWriteKey,
        allowIdempotentSatisfaction: Boolean,
        execute: suspend () -> T,
        refreshOnce: suspend () -> T?,
        isAlreadySatisfied: (T) -> Boolean = { false },
    ): SessionMutationOutcome<T> {
        val revocation = captureRevocationSnapshot(key)
        return mutexFor(key).withLock {
            if (!isRevocationCurrent(key, revocation)) {
                return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            }
            try {
                SessionMutationOutcome.Applied(execute())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                when {
                    error.isAuthOrPermissionError() -> throw error
                    error.isVersionConflict() -> {
                        if (!isRevocationCurrent(key, revocation)) {
                            return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                        }
                        val latest =
                            try {
                                refreshOnce()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (refreshError: Exception) {
                                if (refreshError.isAuthOrPermissionError()) throw refreshError
                                null
                            }
                        if (!isRevocationCurrent(key, revocation)) {
                            SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                        } else if (allowIdempotentSatisfaction && latest != null && isAlreadySatisfied(latest)) {
                            SessionMutationOutcome.Applied(latest)
                        } else {
                            SessionMutationOutcome.Conflict(
                                reason = "会话已被其他设备更新，已刷新最新状态，请确认后再操作",
                                refreshed = latest != null,
                            )
                        }
                    }
                    error.isSessionBusy() ->
                        SessionMutationOutcome.Rejected("当前会话正在运行，请等待回复完成后再试")
                    error.isCompactedRejection() ->
                        SessionMutationOutcome.Rejected("目标消息位于已压缩历史之前，无法回退", compacted = true)
                    error is NativeGatewayRpcException && error.code == -32601 ->
                        SessionMutationOutcome.Unavailable
                    error is ApiException && error.httpCode in setOf(404, 405, 501) && !error.maybeAccepted ->
                        SessionMutationOutcome.Unavailable
                    error.isUnknownOutcome() ->
                        SessionMutationOutcome.UnknownOutcome("请求结果未确认，请先刷新核对当前状态")
                    else ->
                        SessionMutationOutcome.Rejected(error.message.orEmpty().ifBlank { "操作未能完成" })
                }
            }
        }
    }

    suspend fun mutateSessionModel(
        key: SessionWriteKey,
        authGeneration: Long,
        expectedRevision: Long = 0L,
        expectedGeneration: Long = 0L,
        model: String,
        provider: String?,
        allowedCatalog: ModelCatalogSnapshot,
        sendMutate: suspend (requestId: String, payload: JSONObject) -> JSONObject = { _, _ ->
            error("sendMutate or sendMutateWithVersion must be provided")
        },
        refreshOnce: suspend () -> Unit = {},
        fetchSnapshot: (suspend () -> Pair<Long, Long>?)? = null,
        sendMutateWithVersion: (suspend (requestId: String, rev: Long, gen: Long, payload: JSONObject) -> JSONObject)? = null,
    ): SessionMutationOutcome<SessionModelApplied> {
        val revocation = captureRevocationSnapshot(key)
        val cleanModel = model.trim()
        val cleanProvider = provider?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanModel.isEmpty() || cleanModel.codePointCount(0, cleanModel.length) > 200) {
            return SessionMutationOutcome.Rejected("无效的模型名称")
        }
        val inCatalog =
            allowedCatalog.providers.any { entry ->
                (cleanProvider == null || entry.slug == cleanProvider) && cleanModel in entry.models
            }
        if (!inCatalog) {
            return SessionMutationOutcome.Rejected("所选模型不在当前 Bot 的可用目录中")
        }
        return mutexFor(key).withLock {
            if (!isRevocationCurrent(key, revocation)) {
                return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            }
            val (resolvedRevision, resolvedGeneration) =
                if (fetchSnapshot != null) {
                    val snap =
                        try {
                            fetchSnapshot()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (error.isPermissionDeniedError()) removeRecoveryIfCurrent(key, revocation)
                            if (error.isAuthOrPermissionError()) throw error
                            if (error is ApiException && error.httpCode in setOf(404, 405, 501) && !error.maybeAccepted) {
                                return@withLock SessionMutationOutcome.Unavailable
                            }
                            return@withLock SessionMutationOutcome.Rejected(error.message.orEmpty().ifBlank { "无法读取会话版本快照" })
                        }
                            ?: return@withLock SessionMutationOutcome.Rejected("当前会话在服务端尚不可修改")
                    if (snap.first < 0L || snap.second < 0L) {
                        return@withLock SessionMutationOutcome.Rejected("无效的会话版本参数")
                    }
                    snap
                } else {
                    expectedRevision to expectedGeneration
                }
            if (!isRevocationCurrent(key, revocation)) {
                return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            }
            val requestId = newRequestId()
            val payload =
                JSONObject().put("model", cleanModel).apply {
                    if (cleanProvider != null) put("provider", cleanProvider)
                }
            executeModelMutation(
                key = key,
                revocation = revocation,
                authGeneration = authGeneration,
                expectedRevision = resolvedRevision,
                expectedGeneration = resolvedGeneration,
                requestedModel = cleanModel,
                requestedProvider = cleanProvider.orEmpty(),
                requestId = requestId,
                payload = payload,
                sendMutate = { reqId, body ->
                    if (sendMutateWithVersion != null) {
                        sendMutateWithVersion(reqId, resolvedRevision, resolvedGeneration, body)
                    } else {
                        sendMutate(reqId, body)
                    }
                },
                refreshOnce = refreshOnce,
            )
        }
    }

    suspend fun confirmModelMutation(
        confirmationHandle: String,
        key: SessionWriteKey,
        authGeneration: Long,
        currentRevision: Long,
        currentGeneration: Long,
        sendMutate: suspend (requestId: String, payload: JSONObject) -> JSONObject,
        refreshOnce: suspend () -> Unit = {},
    ): SessionMutationOutcome<SessionModelApplied> {
        val revocation = captureRevocationSnapshot(key)
        val pending =
            synchronized(lock) {
                val entry = pendingConfirmations[confirmationHandle] ?: return SessionMutationOutcome.Rejected("确认信息已失效，请重新选择模型")
                val matches =
                    entry.accountKey == key.accountKey &&
                        entry.authGeneration == authGeneration &&
                        entry.profile == key.profile &&
                        entry.sessionId == key.physicalSessionId &&
                        entry.expectedRevision == currentRevision &&
                        entry.expectedGeneration == currentGeneration
                if (!matches) {
                    return SessionMutationOutcome.Rejected("会话状态或身份已变化，请重新选择模型并确认")
                }
                pendingConfirmations.remove(confirmationHandle)
                entry
            }
        return mutexFor(key).withLock {
            if (!isRevocationCurrent(key, revocation)) {
                return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            }
            // Confirmation must use a fresh request_id distinct from the guarded attempt.
            var freshRequestId = newRequestId()
            if (freshRequestId == pending.originalRequestId) freshRequestId = newRequestId()
            val payload =
                JSONObject()
                    .put("model", pending.targetModel)
                    .put("confirm", pending.sha256Token)
                    .apply {
                        if (pending.targetProvider.isNotBlank()) put("provider", pending.targetProvider)
                    }
            executeModelMutation(
                key = key,
                revocation = revocation,
                authGeneration = authGeneration,
                expectedRevision = pending.expectedRevision,
                expectedGeneration = pending.expectedGeneration,
                requestedModel = pending.targetModel,
                requestedProvider = pending.targetProvider,
                requestId = freshRequestId,
                payload = payload,
                sendMutate = sendMutate,
                refreshOnce = refreshOnce,
            )
        }
    }

    private suspend fun executeModelMutation(
        key: SessionWriteKey,
        revocation: RevocationSnapshot,
        authGeneration: Long,
        expectedRevision: Long,
        expectedGeneration: Long,
        requestedModel: String,
        requestedProvider: String,
        requestId: String,
        payload: JSONObject,
        sendMutate: suspend (requestId: String, payload: JSONObject) -> JSONObject,
        refreshOnce: suspend () -> Unit,
    ): SessionMutationOutcome<SessionModelApplied> =
        try {
            val reply = sendMutate(requestId, payload)
            val returnedSessionId = (reply.opt("session_id") as? String)?.trim().orEmpty()
            val operation = (reply.opt("operation") as? String)?.trim().orEmpty()
            val profileMismatch =
                reply.has("profile") && !reply.isNull("profile") && reply.opt("profile") != key.profile
            val hasOkField = reply.has("ok")
            val okTrue = hasOkField && reply.opt("ok") == true
            val hasError =
                if (reply.has("error") && !reply.isNull("error")) {
                    when (val rawError = reply.opt("error")) {
                        is Boolean -> rawError
                        is String -> rawError.isNotBlank()
                        else -> true
                    }
                } else {
                    false
                }
            val identityMatches =
                returnedSessionId.isNotEmpty() &&
                    returnedSessionId == key.physicalSessionId &&
                    operation == "model" &&
                    !profileMismatch
            val hasStatusField = reply.has("status") && !reply.isNull("status")
            val normalizedStatus = (reply.opt("status") as? String)?.trim()?.lowercase().orEmpty()
            val isConfirmationBranch =
                normalizedStatus == "confirmation_required" ||
                    reply.opt("confirm_required") == true ||
                    reply.opt("requires_confirmation") == true
            if (isConfirmationBranch) {
                if (!identityMatches || hasError) {
                    SessionMutationOutcome.UnknownOutcome(MODEL_OUTCOME_UNCONFIRMED_MESSAGE)
                } else {
                    val token = (reply.opt("confirm") as? String)?.trim()
                    if (token == null || !sha256ConfirmPattern.matches(token)) {
                        SessionMutationOutcome.Rejected("网关返回的模型确认令牌无效")
                    } else {
                        val targetModel = reply.nativeText("target_model").ifBlank { requestedModel }
                        val targetProvider = reply.nativeText("target_provider").ifBlank { requestedProvider }
                        val summary = sanitizeFreeTextHostPaths(reply.nativeText("confirm_message")).ifBlank { "切换该模型前需要二次确认" }
                        val warnings = parseModelWarnings(reply.optJSONArray("warnings"))
                        val handle = newRequestId()
                        val stored =
                            synchronized(lock) {
                                if (!isRevocationCurrentLocked(key, revocation)) {
                                    false
                                } else {
                                    if (pendingConfirmations.size >= 32) {
                                        val oldest = pendingConfirmations.keys.firstOrNull()
                                        if (oldest != null) pendingConfirmations.remove(oldest)
                                    }
                                    pendingConfirmations[handle] =
                                        PendingModelConfirmation(
                                            handle = handle,
                                            accountKey = key.accountKey,
                                            authGeneration = authGeneration,
                                            profile = key.profile,
                                            sessionId = key.physicalSessionId,
                                            expectedRevision = expectedRevision,
                                            expectedGeneration = expectedGeneration,
                                            targetModel = targetModel,
                                            targetProvider = targetProvider,
                                            sha256Token = token,
                                            originalRequestId = requestId,
                                        )
                                    true
                                }
                            }
                        if (!stored) {
                            SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                        } else {
                            SessionMutationOutcome.ConfirmationRequired(
                                targetModel = targetModel,
                                targetProvider = targetProvider,
                                summary = summary,
                                warnings = warnings,
                                confirmationHandle = handle,
                            )
                        }
                    }
                }
            } else {
                val hasPositiveStatus = normalizedStatus in positiveModelMutationStatuses
                val echoedModel = (reply.opt("model") as? String)?.trim().orEmpty()
                val echoedRequestedModel = echoedModel.isNotEmpty() && echoedModel == requestedModel
                val confirmed =
                    identityMatches &&
                        (!hasOkField || okTrue) &&
                        !hasError &&
                        (!hasStatusField || hasPositiveStatus) &&
                        (hasPositiveStatus || echoedRequestedModel)
                if (!confirmed) {
                    SessionMutationOutcome.UnknownOutcome(MODEL_OUTCOME_UNCONFIRMED_MESSAGE)
                } else if (!isRevocationCurrent(key, revocation)) {
                    SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                } else {
                    val deferred = normalizedStatus == "deferred"
                    val appliedModel = echoedModel.ifBlank { requestedModel }
                    val appliedProvider = reply.nativeText("provider").ifBlank { requestedProvider }
                    val revision = reply.nativeInteger("revision")
                    SessionMutationOutcome.Applied(
                        value = SessionModelApplied(appliedModel, appliedProvider, revision),
                        deferred = deferred,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            when {
                error.isAuthOrPermissionError() -> throw error
                error.isVersionConflict() -> {
                    if (!isRevocationCurrent(key, revocation)) {
                        return SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                    }
                    val refreshed =
                        try {
                            refreshOnce()
                            true
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (refreshError: Exception) {
                            if (refreshError.isAuthOrPermissionError()) throw refreshError
                            false
                        }
                    SessionMutationOutcome.Conflict("会话版本已变化，请确认最新状态后再切换模型", refreshed = refreshed)
                }
                error.isSessionBusy() ->
                    SessionMutationOutcome.Rejected("会话正在生成回复，请完成后再切换模型")
                error is NativeGatewayRpcException && error.code == -32601 ->
                    SessionMutationOutcome.Unavailable
                error.isUnknownOutcome() ->
                    SessionMutationOutcome.UnknownOutcome("模型切换结果未确认，请刷新核对当前模型")
                else ->
                    SessionMutationOutcome.Rejected(error.message.orEmpty().ifBlank { "切换模型失败" })
            }
        }

    suspend fun executeRewindAndResend(
        key: SessionWriteKey,
        targetMessageId: Long,
        targetIsVisibleUserRow: Boolean,
        expectedRevision: Long = 0L,
        expectedGeneration: Long = 0L,
        userVisibleDraft: String,
        attachmentIds: List<String>,
        attachmentsReady: Boolean,
        sendRewind: suspend (requestId: String, rev: Long, gen: Long, targetId: Long) -> JSONObject,
        checkExternalMessageSinceRewind: suspend (rewoundRevision: Long?, newHeadId: Long?) -> Boolean = { _, _ -> false },
        sendSubmit: suspend (submissionId: String, draft: String, attachmentIds: List<String>) -> Unit,
        refreshOnce: suspend () -> Unit = {},
        checkExternalActivity: (
            suspend (rewoundRevision: Long?, rewoundGeneration: Long?, rewoundNewHeadId: Long?) -> Boolean
        )? = null,
        fetchSnapshot: (suspend () -> Pair<Long, Long>?)? = null,
    ): SessionMutationOutcome<RewindAndResendResult> {
        val revocation = captureRevocationSnapshot(key)
        if (targetMessageId <= 0L || !targetIsVisibleUserRow) {
            return SessionMutationOutcome.Rejected("只能回退到已核实的可见用户消息")
        }
        if (userVisibleDraft.isBlank() && attachmentIds.isEmpty()) {
            return SessionMutationOutcome.Rejected("重发内容不能为空，请补充原稿或附件")
        }
        if (!attachmentsReady) {
            return SessionMutationOutcome.Rejected("部分原附件已不可读取，请重新选择后再发送")
        }
        return mutexFor(key).withLock {
            if (!isRevocationCurrent(key, revocation)) {
                return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            }
            val existing = synchronized(lock) { recoveryStore.get(key) }
            if (existing != null && existing.phase != RewindResendPhase.PREPARED) {
                return@withLock SessionMutationOutcome.Conflict(
                    reason = existing.toUiRecovery().reason,
                    refreshed = false,
                )
            }
            val (resolvedRevision, resolvedGeneration) =
                if (fetchSnapshot != null) {
                    val snap =
                        try {
                            fetchSnapshot()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (error.isPermissionDeniedError()) removeRecoveryIfCurrent(key, revocation)
                            if (error.isAuthOrPermissionError()) throw error
                            if (error is ApiException && error.httpCode in setOf(404, 405, 501) && !error.maybeAccepted) {
                                return@withLock SessionMutationOutcome.Unavailable
                            }
                            return@withLock SessionMutationOutcome.Rejected(error.message.orEmpty().ifBlank { "无法读取会话版本快照" })
                        }
                            ?: return@withLock SessionMutationOutcome.Rejected("当前会话暂不支持回退重发")
                    if (snap.first < 0L || snap.second < 0L) {
                        return@withLock SessionMutationOutcome.Rejected("无效的会话版本参数")
                    }
                    snap
                } else {
                    expectedRevision to expectedGeneration
                }
            val prepared =
                PendingRewindResend(
                    accountKey = key.accountKey,
                    profile = key.profile,
                    sessionId = key.physicalSessionId,
                    targetMessageId = targetMessageId,
                    rewindRequestId = newRequestId(),
                    submitSubmissionId = newRequestId(),
                    expectedRevision = resolvedRevision,
                    expectedGeneration = resolvedGeneration,
                    userVisibleDraft = userVisibleDraft,
                    attachmentIds = attachmentIds,
                    phase = RewindResendPhase.PREPARED,
                )
            when (saveRecoveryIfCurrent(key, revocation, prepared)) {
                SaveIfCurrentResult.SAVED -> Unit
                SaveIfCurrentResult.REVOKED -> return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                SaveIfCurrentResult.STORE_FAILED -> return@withLock SessionMutationOutcome.Rejected("无法保存回退恢复记录，操作已取消")
            }
            runRewindThenSubmit(
                key = key,
                revocation = revocation,
                record = prepared,
                sendRewind = sendRewind,
                checkExternalMessageSinceRewind = checkExternalMessageSinceRewind,
                checkExternalActivity = checkExternalActivity,
                sendSubmit = sendSubmit,
                recoverSubmittedTurn = null,
                refreshOnce = refreshOnce,
            )
        }
    }

    suspend fun inspectPendingRewindProgress(
        key: SessionWriteKey,
        verifyRewindApplied: suspend (PendingRewindRecovery) -> Boolean? = { null },
        verifySubmittedTurn: suspend (PendingRewindRecovery) -> Boolean = { false },
    ): SessionMutationOutcome<RewindAndResendResult> {
        val revocation = captureRevocationSnapshot(key)
        return mutexFor(key).withLock {
            if (!isRevocationCurrent(key, revocation)) {
                return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            }
            val saved =
                synchronized(lock) { recoveryStore.get(key) }
                    ?: return@withLock SessionMutationOutcome.Rejected("没有待核对的回退重发记录")
            val uiRecovery = saved.toUiRecovery()
            when (saved.phase) {
                RewindResendPhase.REWIND_UNCONFIRMED -> {
                    val applied =
                        try {
                            verifyRewindApplied(uiRecovery)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (error.isPermissionDeniedError()) removeRecoveryIfCurrent(key, revocation)
                            if (error.isAuthOrPermissionError()) throw error
                            null
                        }
                    if (!isRevocationCurrent(key, revocation)) {
                        return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                    }
                    when (applied) {
                        true -> {
                            val confirmed =
                                saved.copy(
                                    phase = RewindResendPhase.REWIND_CONFIRMED,
                                    lastError = "服务端已确认历史回退，可将草稿带回输入框或继续重发",
                                )
                            when (saveRecoveryIfCurrent(key, revocation, confirmed)) {
                                SaveIfCurrentResult.SAVED ->
                                    SessionMutationOutcome.UnknownOutcome("服务端已确认历史回退，可将草稿带回输入框或继续重发")
                                SaveIfCurrentResult.REVOKED ->
                                    SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                                SaveIfCurrentResult.STORE_FAILED ->
                                    SessionMutationOutcome.UnknownOutcome(REWIND_RECOVERY_SAVE_FAILED_MESSAGE)
                            }
                        }
                        false -> {
                            // Keep draft & attachmentIds persisted in PREPARED so nothing is ever lost before user brings back draft.
                            val unapplied =
                                saved.copy(
                                    phase = RewindResendPhase.PREPARED,
                                    lastError = "服务端尚未执行此次回退，草稿已保留，未重复发送",
                                )
                            when (saveRecoveryIfCurrent(key, revocation, unapplied)) {
                                SaveIfCurrentResult.SAVED ->
                                    SessionMutationOutcome.Rejected("服务端尚未执行此次回退，草稿已保留，未重复发送")
                                SaveIfCurrentResult.REVOKED ->
                                    SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                                SaveIfCurrentResult.STORE_FAILED ->
                                    SessionMutationOutcome.UnknownOutcome(REWIND_RECOVERY_SAVE_FAILED_MESSAGE)
                            }
                        }
                        null -> {
                            val held = saved.copy(lastError = "历史回退结果仍待核对，已保留草稿，未重复发送")
                            if (saveRecoveryIfCurrent(key, revocation, held) == SaveIfCurrentResult.REVOKED) {
                                SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                            } else {
                                SessionMutationOutcome.UnknownOutcome(held.lastError)
                            }
                        }
                    }
                }
                RewindResendPhase.SUBMIT_UNCONFIRMED -> {
                    val recovered =
                        if (saved.confirmedAdmissionId.isNotBlank()) {
                            true
                        } else {
                            try {
                                verifySubmittedTurn(uiRecovery)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                if (error.isPermissionDeniedError()) removeRecoveryIfCurrent(key, revocation)
                                if (error.isAuthOrPermissionError()) throw error
                                false
                            }
                        }
                    if (!isRevocationCurrent(key, revocation)) {
                        return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                    }
                    if (recovered) {
                        if (!removeRecoveryIfCurrent(key, revocation)) {
                            SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                        } else {
                            SessionMutationOutcome.Applied(
                                RewindAndResendResult(
                                    rewind = null,
                                    submitSubmissionId = saved.submitSubmissionId,
                                    recoveredSubmission = true,
                                ),
                            )
                        }
                    } else {
                        val held = saved.copy(lastError = "消息提交结果仍待核对，已保留草稿，未重复发送")
                        if (saveRecoveryIfCurrent(key, revocation, held) == SaveIfCurrentResult.REVOKED) {
                            SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                        } else {
                            SessionMutationOutcome.UnknownOutcome(held.lastError)
                        }
                    }
                }
                RewindResendPhase.REWIND_CONFIRMED ->
                    SessionMutationOutcome.UnknownOutcome("服务端已确认历史回退，可将草稿带回输入框或继续重发")
                RewindResendPhase.PREPARED ->
                    SessionMutationOutcome.Rejected("上次编辑重发尚未发出，可将草稿带回输入框或继续重发")
            }
        }
    }

    suspend fun recoverPendingRewindResend(
        key: SessionWriteKey,
        sendRewind: suspend (requestId: String, rev: Long, gen: Long, targetId: Long) -> JSONObject,
        checkExternalMessageSinceRewind: suspend (rewoundRevision: Long?, newHeadId: Long?) -> Boolean = { _, _ -> false },
        sendSubmit: suspend (submissionId: String, draft: String, attachmentIds: List<String>) -> Unit,
        recoverSubmittedTurn: suspend (submissionId: String) -> Boolean = { false },
        refreshOnce: suspend () -> Unit = {},
        checkExternalActivity: (
            suspend (rewoundRevision: Long?, rewoundGeneration: Long?, rewoundNewHeadId: Long?) -> Boolean
        )? = null,
        verifyAttachmentsReady: (List<String>) -> Boolean = { true },
        recoverSubmittedTurnWithContext: (suspend (PendingRewindRecovery) -> Boolean)? = null,
    ): SessionMutationOutcome<RewindAndResendResult> {
        val revocation = captureRevocationSnapshot(key)
        return mutexFor(key).withLock {
            if (!isRevocationCurrent(key, revocation)) {
                return@withLock SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            }
            val saved =
                synchronized(lock) { recoveryStore.get(key) }
                    ?: return@withLock SessionMutationOutcome.Rejected("没有待恢复的回退重发记录")
            runRewindThenSubmit(
                key = key,
                revocation = revocation,
                record = saved,
                sendRewind = sendRewind,
                checkExternalMessageSinceRewind = checkExternalMessageSinceRewind,
                checkExternalActivity = checkExternalActivity,
                sendSubmit = sendSubmit,
                recoverSubmittedTurn = recoverSubmittedTurn,
                recoverSubmittedTurnWithContext = recoverSubmittedTurnWithContext,
                refreshOnce = refreshOnce,
                verifyAttachmentsReady = verifyAttachmentsReady,
            )
        }
    }

    private suspend fun runRewindThenSubmit(
        key: SessionWriteKey,
        revocation: RevocationSnapshot,
        record: PendingRewindResend,
        sendRewind: suspend (requestId: String, rev: Long, gen: Long, targetId: Long) -> JSONObject,
        checkExternalMessageSinceRewind: suspend (rewoundRevision: Long?, newHeadId: Long?) -> Boolean,
        checkExternalActivity: (
            suspend (rewoundRevision: Long?, rewoundGeneration: Long?, rewoundNewHeadId: Long?) -> Boolean
        )?,
        sendSubmit: suspend (submissionId: String, draft: String, attachmentIds: List<String>) -> Unit,
        recoverSubmittedTurn: (suspend (submissionId: String) -> Boolean)?,
        recoverSubmittedTurnWithContext: (suspend (PendingRewindRecovery) -> Boolean)? = null,
        refreshOnce: suspend () -> Unit,
        verifyAttachmentsReady: (List<String>) -> Boolean = { true },
    ): SessionMutationOutcome<RewindAndResendResult> {
        var current = record
        var rewindResult: RewindResult? = null

        if (current.phase == RewindResendPhase.SUBMIT_UNCONFIRMED) {
            if (!isRevocationCurrent(key, revocation)) {
                return SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            }
            val recovered =
                if (current.confirmedAdmissionId.isNotBlank()) {
                    true
                } else {
                    try {
                        val recoveryContext = current.toUiRecovery()
                        (recoverSubmittedTurnWithContext?.invoke(recoveryContext) == true) ||
                            (recoverSubmittedTurn?.invoke(current.submitSubmissionId) == true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (error.isPermissionDeniedError()) removeRecoveryIfCurrent(key, revocation)
                        if (error.isAuthOrPermissionError()) throw error
                        false
                    }
                }
            return if (recovered) {
                if (!removeRecoveryIfCurrent(key, revocation)) {
                    SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                } else {
                    SessionMutationOutcome.Applied(
                        RewindAndResendResult(
                            rewind = null,
                            submitSubmissionId = current.submitSubmissionId,
                            recoveredSubmission = true,
                        ),
                    )
                }
            } else if (!isRevocationCurrent(key, revocation)) {
                SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            } else {
                SessionMutationOutcome.UnknownOutcome("消息提交结果仍待核对，已保留原 submission_id，不会重复回退")
            }
        }

        if (current.phase == RewindResendPhase.PREPARED || current.phase == RewindResendPhase.REWIND_UNCONFIRMED) {
            if (current.attachmentIds.isNotEmpty() && !verifyAttachmentsReady(current.attachmentIds)) {
                return SessionMutationOutcome.Rejected("部分原附件已不可读取，请重新选择后再发送")
            }
            val inFlight = current.copy(phase = RewindResendPhase.REWIND_UNCONFIRMED)
            when (saveRecoveryIfCurrent(key, revocation, inFlight)) {
                SaveIfCurrentResult.SAVED -> Unit
                SaveIfCurrentResult.REVOKED -> return SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                SaveIfCurrentResult.STORE_FAILED -> return SessionMutationOutcome.Rejected("无法保存回退恢复记录，操作已取消")
            }
            val reply =
                try {
                    // Exact replay only: same rewindRequestId, expectedRevision, expectedGeneration, targetMessageId.
                    sendRewind(
                        inFlight.rewindRequestId,
                        inFlight.expectedRevision,
                        inFlight.expectedGeneration,
                        inFlight.targetMessageId,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (error.isPermissionDeniedError()) removeRecoveryIfCurrent(key, revocation)
                    if (error.isAuthOrPermissionError()) throw error
                    return when {
                        error.isCompactedRejection() -> {
                            if (!removeRecoveryIfCurrent(key, revocation)) {
                                SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                            } else {
                                SessionMutationOutcome.Rejected("目标消息位于已压缩历史之前，无法回退", compacted = true)
                            }
                        }
                        error.isVersionConflict() -> {
                            if (!removeRecoveryIfCurrent(key, revocation)) {
                                return SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                            }
                            val refreshed =
                                try {
                                    refreshOnce()
                                    true
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (refreshError: Exception) {
                                    if (refreshError.isAuthOrPermissionError()) throw refreshError
                                    false
                                }
                            SessionMutationOutcome.Conflict("会话已被其他设备更新，已停止回退，请刷新后重新确认", refreshed = refreshed)
                        }
                        error.isUnknownOutcome() -> {
                            val held = inFlight.copy(lastError = "历史回退结果未确认，已暂停发送，请核对原回退请求")
                            if (saveRecoveryIfCurrent(key, revocation, held) == SaveIfCurrentResult.REVOKED) {
                                SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                            } else {
                                SessionMutationOutcome.UnknownOutcome(held.lastError)
                            }
                        }
                        error is NativeGatewayRpcException && error.code == -32601 -> {
                            if (!removeRecoveryIfCurrent(key, revocation)) {
                                SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                            } else {
                                SessionMutationOutcome.Unavailable
                            }
                        }
                        else -> {
                            if (!removeRecoveryIfCurrent(key, revocation)) {
                                SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                            } else {
                                SessionMutationOutcome.Rejected(error.message.orEmpty().ifBlank { "历史回退失败" })
                            }
                        }
                    }
                }
            // Deliberately ignore reply.opt("target_message") so hidden prompt wrappers never leak into draft.
            // Strictly require explicit rewind confirmation fields; never treat empty {} as confirmed rewind.
            val parsed = parseRewindReceipt(reply, key)
            if (parsed == null) {
                val held = inFlight.copy(lastError = "历史回退回执缺少确认字段，已暂停发送，请刷新核对")
                return if (saveRecoveryIfCurrent(key, revocation, held) == SaveIfCurrentResult.REVOKED) {
                    SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                } else {
                    SessionMutationOutcome.UnknownOutcome(held.lastError)
                }
            }
            rewindResult = parsed
            current =
                inFlight.copy(
                    phase = RewindResendPhase.REWIND_CONFIRMED,
                    rewoundRevision = parsed.revision,
                    rewoundGeneration = parsed.executionGeneration,
                    rewoundNewHeadId = parsed.newHeadId,
                    lastError = "",
                )
            when (saveRecoveryIfCurrent(key, revocation, current)) {
                SaveIfCurrentResult.SAVED -> Unit
                SaveIfCurrentResult.REVOKED -> return SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                SaveIfCurrentResult.STORE_FAILED ->
                    return SessionMutationOutcome.UnknownOutcome(REWIND_RECOVERY_SAVE_FAILED_MESSAGE)
            }
        }

        // Guard against concurrent cross-device messages landing between Step 1 (rewind) and Step 2 (submit).
        if (!isRevocationCurrent(key, revocation)) {
            return SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
        }
        if (current.attachmentIds.isNotEmpty() && !verifyAttachmentsReady(current.attachmentIds)) {
            return SessionMutationOutcome.Rejected("部分原附件已不可读取，请重新选择后再发送")
        }
        val externalActivity =
            try {
                if (checkExternalActivity != null) {
                    checkExternalActivity(current.rewoundRevision, current.rewoundGeneration, current.rewoundNewHeadId)
                } else {
                    checkExternalMessageSinceRewind(current.rewoundRevision, current.rewoundNewHeadId)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error.isPermissionDeniedError()) removeRecoveryIfCurrent(key, revocation)
                if (error.isAuthOrPermissionError()) throw error
                val held = current.copy(lastError = "历史已回退，但暂时无法核对会话最新状态，草稿已保留")
                return if (saveRecoveryIfCurrent(key, revocation, held) == SaveIfCurrentResult.REVOKED) {
                    SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                } else {
                    SessionMutationOutcome.UnknownOutcome(held.lastError)
                }
            }
        if (externalActivity) {
            val held = current.copy(lastError = "检测到其他设备已发送新消息，已暂停自动重发，草稿已保留")
            return if (saveRecoveryIfCurrent(key, revocation, held) == SaveIfCurrentResult.REVOKED) {
                SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            } else {
                SessionMutationOutcome.Conflict(held.lastError, refreshed = true)
            }
        }

        val submitting = current.copy(phase = RewindResendPhase.SUBMIT_UNCONFIRMED, lastError = "")
        when (saveRecoveryIfCurrent(key, revocation, submitting)) {
            SaveIfCurrentResult.SAVED -> Unit
            SaveIfCurrentResult.REVOKED -> return SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            SaveIfCurrentResult.STORE_FAILED ->
                return SessionMutationOutcome.UnknownOutcome(REWIND_RECOVERY_SAVE_FAILED_MESSAGE)
        }
        if (!isRevocationCurrent(key, revocation)) {
            return SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
        }
        return try {
            sendSubmit(submitting.submitSubmissionId, submitting.userVisibleDraft, submitting.attachmentIds)
            if (!removeRecoveryIfCurrent(key, revocation)) {
                SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
            } else {
                SessionMutationOutcome.Applied(
                    RewindAndResendResult(
                        rewind = rewindResult,
                        submitSubmissionId = submitting.submitSubmissionId,
                        recoveredSubmission = false,
                    ),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error.isPermissionDeniedError()) removeRecoveryIfCurrent(key, revocation)
            if (error.isAuthOrPermissionError()) throw error
            val acceptedAdmissionId =
                synchronized(lock) {
                    if (!isRevocationCurrentLocked(key, revocation)) {
                        return SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                    }
                    val latest = recoveryStore.get(key)
                    if (latest != null &&
                        latest.phase == RewindResendPhase.SUBMIT_UNCONFIRMED &&
                        latest.submitSubmissionId == submitting.submitSubmissionId
                    ) {
                        latest.confirmedAdmissionId
                    } else {
                        ""
                    }
                }
            if (error.isUnknownOutcome() || acceptedAdmissionId.isNotBlank()) {
                val held =
                    submitting.copy(
                        confirmedAdmissionId = acceptedAdmissionId,
                        lastError = "历史已回退，新消息提交结果待核对，原草稿已保留",
                    )
                if (saveRecoveryIfCurrent(key, revocation, held) == SaveIfCurrentResult.REVOKED) {
                    SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                } else {
                    SessionMutationOutcome.UnknownOutcome(held.lastError)
                }
            } else {
                val held = current.copy(phase = RewindResendPhase.REWIND_CONFIRMED, lastError = "历史已回退，草稿待发送")
                if (saveRecoveryIfCurrent(key, revocation, held) == SaveIfCurrentResult.REVOKED) {
                    SessionMutationOutcome.Rejected(REVOKED_MUTATION_MESSAGE)
                } else {
                    SessionMutationOutcome.Rejected(held.lastError)
                }
            }
        }
    }
}

private fun parseModelWarnings(array: JSONArray?): List<SessionModelWarning> {
    if (array == null) return emptyList()
    return buildList {
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: continue
            val kind = row.nativeText("kind").ifBlank { "warning" }
            val title = sanitizeFreeTextHostPaths(row.nativeText("title")).ifBlank { "模型切换提示" }
            val message = sanitizeFreeTextHostPaths(row.nativeText("message")).ifBlank { continue }
            add(SessionModelWarning(kind = kind, title = title, message = message))
        }
    }
}

internal fun parseRewindReceipt(
    reply: JSONObject,
    expectedKey: SessionWriteKey,
): RewindResult? = parseRewindReceipt(reply, expectedKey.physicalSessionId, expectedKey.profile)

internal fun parseRewindReceipt(
    reply: JSONObject,
    expectedSessionId: String,
    expectedProfile: String? = null,
): RewindResult? {
    if (expectedSessionId.isBlank()) return null
    if (expectedProfile != null && reply.has("profile") && reply.opt("profile") != expectedProfile) return null
    if (reply.has("ok") && reply.opt("ok") != true) return null
    if (reply.has("error") && !reply.isNull("error")) {
        val rawError = reply.opt("error")
        val hasError =
            when (rawError) {
                is Boolean -> rawError
                is String -> rawError.isNotBlank()
                else -> true
            }
        if (hasError) return null
    }
    val returnedSessionId = (reply.opt("session_id") as? String)?.trim()
    if (returnedSessionId.isNullOrEmpty() || returnedSessionId != expectedSessionId) return null
    val operation = (reply.opt("operation") as? String)?.trim()
    if (operation != "rewind") return null
    if (reply.has("status") && !reply.isNull("status")) {
        val status = (reply.opt("status") as? String)?.trim()?.lowercase()
        if (status !in setOf("applied", "ok", "rewound", "replayed")) return null
    }
    val revision =
        if (reply.has("revision") && !reply.isNull("revision")) {
            reply.nativeInteger("revision")?.takeIf { it >= 0L } ?: return null
        } else {
            return null
        }
    if (reply.has("runtime_revision") && !reply.isNull("runtime_revision")) {
        val runtimeRevision = reply.nativeInteger("runtime_revision")?.takeIf { it >= 0L } ?: return null
        if (runtimeRevision != revision) return null
    }
    val executionGeneration =
        if (reply.has("execution_generation") && !reply.isNull("execution_generation")) {
            reply.nativeInteger("execution_generation")?.takeIf { it >= 0L } ?: return null
        } else {
            return null
        }
    if (reply.has("runtime_generation") && !reply.isNull("runtime_generation")) {
        val runtimeGeneration = reply.nativeInteger("runtime_generation")?.takeIf { it >= 0L } ?: return null
        if (runtimeGeneration != executionGeneration) return null
    }
    val rewoundCount =
        reply.nativeInteger("rewound_count")?.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()
            ?: return null
    val newHeadId =
        if (!reply.has("new_head_id") || reply.isNull("new_head_id")) {
            null
        } else {
            reply.nativeInteger("new_head_id")?.takeIf { it >= 0L } ?: return null
        }
    return RewindResult(
        rewoundCount = rewoundCount,
        newHeadId = newHeadId,
        revision = revision,
        executionGeneration = executionGeneration,
    )
}

private fun Exception.isPermissionDeniedError(): Boolean =
    (this is ApiException && httpCode == 403) ||
        (
            this is NativeGatewayRpcException &&
                (code == 4003 || reason in setOf("permission_denied", "profile_mismatch", "profile_not_found"))
        )

private fun Exception.isAuthOrPermissionError(): Boolean = (this is ApiException && httpCode == 401) || isPermissionDeniedError()

private fun Exception.isVersionConflict(): Boolean =
    (this is ApiException && httpCode == 409) ||
        (this is NativeGatewayRpcException && reason in setOf("revision_conflict", "stale_generation"))

private fun Exception.isSessionBusy(): Boolean = this is NativeGatewayRpcException && reason == "session_busy"

private fun Exception.isCompactedRejection(): Boolean = this is NativeGatewayRpcException && reason == "compacted"

private fun Exception.isUnknownOutcome(): Boolean =
    (this is ApiException && (maybeAccepted || retryable || httpCode == 0 || httpCode >= 500 || httpCode == 408)) ||
        (this is NativeGatewayRpcException && code == 5001)
