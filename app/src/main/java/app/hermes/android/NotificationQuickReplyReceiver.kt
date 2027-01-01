package app.hermes.android

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal const val ACTION_NOTIFICATION_QUICK_REPLY: String = "app.hermes.android.NOTIFICATION_QUICK_REPLY"
internal const val ACTION_OPEN_QUICK_REPLY_SESSION: String = "app.hermes.android.OPEN_QUICK_REPLY_SESSION"
internal const val KEY_NOTIFICATION_QUICK_REPLY_TEXT: String = "hermes_quick_reply_text"
internal const val EXTRA_QUICK_REPLY_RETURN_TOKEN: String = "hermes_qr_return_token"
internal const val EXTRA_QUICK_REPLY_ACCOUNT_HASH: String = "hermes_qr_account_hash"
internal const val EXTRA_QUICK_REPLY_ORIGIN: String = "hermes_qr_origin"
internal const val EXTRA_QUICK_REPLY_PROFILE: String = "hermes_qr_profile"
internal const val EXTRA_QUICK_REPLY_SESSION_ID: String = "hermes_qr_session_id"
internal const val EXTRA_QUICK_REPLY_NONCE: String = "hermes_qr_nonce"
internal const val EXTRA_QUICK_REPLY_NOTIF_TAG: String = "hermes_qr_notif_tag"
internal const val EXTRA_QUICK_REPLY_NOTIF_ID: String = "hermes_qr_notif_id"

internal const val MAX_QUICK_REPLY_CHARS: Int = 8_000
internal const val QUICK_REPLY_BROADCAST_TIMEOUT_MS: Long = 8_000L

private val QUICK_REPLY_POSITIVE_AUTHORITY_STATUSES =
    setOf("admitted", "queued", "running", "started", "accepted", "terminal")

private val QUICK_REPLY_AUTH_DENIED_RPC_CODES = setOf(401, 403, 4003, 4401, 4403)
private val QUICK_REPLY_AUTH_DENIED_RPC_REASONS =
    setOf(
        "permission_denied",
        "unauthorized",
        "unauthenticated",
        "auth_required",
        "token_expired",
        "session_expired",
        "profile_mismatch",
        "profile_not_found",
    )

internal fun isQuickReplyAuthDeniedRpc(rpc: NativeGatewayRpcException): Boolean {
    val reason = rpc.reason.trim().lowercase()
    return rpc.code in QUICK_REPLY_AUTH_DENIED_RPC_CODES || reason in QUICK_REPLY_AUTH_DENIED_RPC_REASONS
}

internal fun isQuickReplyAmbiguousRpc(rpc: NativeGatewayRpcException): Boolean =
    !isQuickReplyAuthDeniedRpc(rpc) && !rpc.isDefinitePreAdmissionRejection()

internal fun isQuickReplyPreservableRpc(rpc: NativeGatewayRpcException): Boolean {
    if (isQuickReplyAuthDeniedRpc(rpc)) return false
    return rpc.isDefinitePreAdmissionRejection()
}

internal class QuickReplyRejectedException(
    message: String,
) : Exception(message)

internal class QuickReplyDeferredToSessionException(
    message: String,
) : Exception(message)

internal fun parseQuickReplyInput(raw: CharSequence?): Pair<String, Boolean> {
    if (raw == null) return "" to false
    val buf = StringBuilder(minOf(raw.length, MAX_QUICK_REPLY_CHARS + 1))
    var started = false
    val pendingWhitespace = StringBuilder()
    for (ch in raw) {
        if (ch != '\n' && ch != '\t' && ch.isISOControl()) continue
        if (!started && ch.isWhitespace()) continue
        started = true
        if (ch.isWhitespace()) {
            if (pendingWhitespace.length <= MAX_QUICK_REPLY_CHARS) {
                pendingWhitespace.append(ch)
            }
            continue
        }
        if (pendingWhitespace.isNotEmpty()) {
            if (buf.length + pendingWhitespace.length > MAX_QUICK_REPLY_CHARS) {
                return "" to true
            }
            buf.append(pendingWhitespace)
            pendingWhitespace.setLength(0)
        }
        if (buf.length >= MAX_QUICK_REPLY_CHARS) {
            return "" to true
        }
        buf.append(ch)
    }
    return buf.toString().dropLastWhile { it.isHighSurrogate() }.trim() to false
}

/** A81: reject/defer before prompt.submit if session.resume shows held, paused, or ambiguous queue state. */
internal fun quickReplyResumeHoldReason(attached: NativeAttachment): String? {
    val snapshot = attached.snapshot
    if (attached.contract == NativeChatContract.PlainDesktop) {
        return if (snapshot.optBoolean("running")) "此会话正在运行，请稍后发送" else null
    }
    val infoHeld = snapshot.optJSONObject("info")?.let { it.has("queue_held") && it.opt("queue_held") != false } == true
    if ((snapshot.has("queue_held") && snapshot.opt("queue_held") != false) || infoHeld) {
        return "原会话排队已暂停，未自动继续；原文已保留在原会话草稿，请打开原会话核对"
    }
    val execState = snapshot.opt("execution_state")
    if (execState is String && execState.trim().lowercase() in setOf("paused", "held", "waiting", "unknown")) {
        return "原会话当前状态暂不能直接发送，原文已保留在原会话草稿，请打开原会话核对"
    }
    val snapshotGen = snapshot.nativeInteger("execution_generation")
    val invalidGen =
        snapshot.has("execution_generation") &&
            !snapshot.isNull("execution_generation") &&
            (snapshotGen == null || snapshotGen < 0L)
    val runningMissingGen = snapshot.opt("running") == true && (snapshotGen == null || snapshotGen < 0L)
    if (invalidGen || runningMissingGen) {
        return "原会话执行代次无法核对，未发送；原文已保留在原会话草稿，请打开原会话核对"
    }
    if (snapshot.has("pending") && !snapshot.isNull("pending")) {
        val pending =
            snapshot.opt("pending") as? JSONArray
                ?: return "原会话排队状态异常，未发送；原文已保留在原会话草稿，请打开原会话核对"
        for (i in 0 until pending.length()) {
            val row =
                pending.optJSONObject(i)
                    ?: return "原会话排队项格式异常，未发送；原文已保留在原会话草稿，请打开原会话核对"
            val status = (row.opt("status") as? String)?.trim()?.lowercase().orEmpty()
            when (status) {
                "unknown" -> return "原会话存在状态未明的消息，排队已暂停；原文已保留在原会话草稿，请打开原会话核对"
                "queued" -> return "原会话存在待发排队消息，未自动继续；原文已保留在原会话草稿，请打开原会话核对"
                "started" -> {
                    val rowGen = row.nativeInteger("execution_generation")
                    if (rowGen == null || rowGen < 0L || (snapshotGen != null && rowGen != snapshotGen)) {
                        return "原会话执行中的消息代次不匹配，未发送；原文已保留在原会话草稿，请打开原会话核对"
                    }
                }
            }
        }
    }
    return null
}

internal fun preserveQuickReplyDraft(
    store: ComposerDraftStore,
    profile: String,
    sessionId: String,
    text: String,
): Boolean = store.preserveExternalDraft(localSessionSlot(profile, sessionId, localArchive = false), text)

internal suspend fun submitNativeQuickReply(
    gateway: NativeGateway,
    expectedAuthentication: Long,
    profile: String,
    sessionId: String,
    text: String,
    submissionId: String = Api.newIdempotencyKey(),
    verifyAuthorized: () -> Unit,
    onSubmitDispatched: () -> Unit = {},
    onSubmitDefinitelyNotAccepted: () -> Unit = {},
    openConnection: suspend () -> NativeGatewayConnection = {
        gateway
            .withProfile(profile)
            .open(expectedAuthentication = expectedAuthentication, receivePrompts = true)
    },
) {
    if (sessionId.isBlank() || sessionId.any(Char::isISOControl)) {
        throw QuickReplyRejectedException("目标会话无效")
    }
    verifyAuthorized()
    val connection = openConnection()
    try {
        verifyAuthorized()
        val attached =
            attachNative(
                connection = connection,
                sessionId = sessionId,
                requestId = submissionId,
                allowResolvedSession = false,
                beforeSend = verifyAuthorized,
            )
        if (!attached.matches(sessionId, emptySet()) || attached.resumeSessionId != sessionId) {
            throw ApiException("目标会话已变化，未发送快捷回复", maybeAccepted = false)
        }
        quickReplyResumeHoldReason(attached)?.let { reason ->
            throw QuickReplyDeferredToSessionException(reason)
        }

        fun beforeSubmitWireSend() {
            verifyAuthorized()
            onSubmitDispatched()
        }
        val reply =
            try {
                if (connection.contract == NativeChatContract.SessionAuthority) {
                    connection.submitPrompt(
                        checkpoint = NativeCheckpoint(),
                        owner = null,
                        sessionId = attached.sessionId,
                        text = text,
                        submissionId = submissionId,
                        batch = false,
                        beforeSend = ::beforeSubmitWireSend,
                    )
                } else {
                    connection.call(
                        "prompt.submit",
                        desktopSubmitParams(attached.sessionId, text),
                        beforeSend = ::beforeSubmitWireSend,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: QuickReplyRejectedException) {
                throw rejected
            } catch (rpc: NativeGatewayRpcException) {
                if (isQuickReplyPreservableRpc(rpc)) {
                    onSubmitDefinitelyNotAccepted()
                }
                throw rpc
            } catch (api: ApiException) {
                if (!api.maybeAccepted && api.httpCode != 401 && api.httpCode != 403) {
                    onSubmitDefinitelyNotAccepted()
                }
                throw api
            }
        val confirmed =
            if (connection.contract == NativeChatContract.SessionAuthority) {
                val ref = reply.optJSONObject("ref")
                val target = (ref?.opt("session_id") as? String)?.trim().orEmpty()
                val receiptStatus = (reply.opt("status") as? String)?.trim()?.lowercase().orEmpty()
                val receiptAdmissionId = (reply.opt("admission_id") as? String)?.trim().orEmpty()
                target == attached.sessionId &&
                    reply.matchesReplayEpoch(attached.snapshot.clean("replay_epoch")) &&
                    attached.acceptsPromptEnvelope(reply, connection.profile, submissionId) &&
                    receiptStatus in QUICK_REPLY_POSITIVE_AUTHORITY_STATUSES &&
                    receiptAdmissionId.isNotBlank()
            } else {
                reply.nativeText("status") == "streaming" &&
                    attached.acceptsPromptEnvelope(reply, connection.profile)
            }
        if (!confirmed) {
            throw ApiException("快捷回复结果未确认，请打开应用核对（不会自动重发）", maybeAccepted = true)
        }
    } finally {
        connection.close()
    }
}

internal data class QuickReplyTarget(
    val accountKeyHash: String,
    val origin: String,
    val profile: String,
    val sessionId: String,
    val nonce: String,
    val notificationTag: String,
    val notificationId: Int,
    val resultPublication: String? = null,
) {
    override fun toString(): String =
        "QuickReplyTarget(profile=$profile, sessionId=$sessionId, notificationId=$notificationId, nonce=redacted)"
}

internal data class QuickReplyBinding(
    val accountKeyHash: String,
    val origin: String,
    val profile: String,
    val sessionId: String,
    val notificationTag: String,
    val notificationId: Int,
    val requestCode: Int,
) {
    override fun toString(): String = "QuickReplyBinding(profile=$profile, sessionId=$sessionId, notificationId=$notificationId)"
}

internal fun stableQuickReplyRequestCode(
    notificationTag: String,
    notificationId: Int,
): Int {
    val raw = (31 * notificationId + notificationTag.hashCode()) and 0x7FFF_FFFF
    return if (raw == 0) 1 else raw
}

/**
 * Only private assistant reply events (`kind == "reply"`) with a valid session ID are eligible for
 * inline notification quick reply. Sensitive prompts (`approval`, `clarify`, `input`), errors
 * (`turn_error`), and scheduled deliveries (`delivery`) never expose quick reply.
 */
internal fun isEligibleRelayEventForQuickReply(event: RelayEvent): Boolean =
    event.kind == "reply" &&
        !event.prompt &&
        relaySession.matches(event.session) &&
        event.session.none(Char::isISOControl)

internal fun resolveRelayQuickReplyBinding(
    event: RelayEvent,
    registration: RelayRegistration?,
    registrationCurrent: Boolean,
    registrationBelongsToAccount: Boolean,
    accountIdentity: String?,
    origin: String?,
    profilePermitted: (String) -> Boolean,
    notificationTag: String,
    notificationId: Int,
): QuickReplyBinding? {
    if (!isEligibleRelayEventForQuickReply(event)) return null
    val reg = registration ?: return null
    if (reg.stage != RelayStage.Active || !registrationCurrent || !registrationBelongsToAccount || !reg.flags.results) {
        return null
    }
    val profile = reg.profile.trim()
    if (!nativeProfileName.matches(profile) || profile in setOf("all", "current") || !profilePermitted(profile)) {
        return null
    }
    val cleanIdentity = accountIdentity?.takeIf { it.isNotBlank() } ?: return null
    val cleanOrigin = origin?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val cleanTag = notificationTag.trim()
    if (cleanTag.isEmpty() || notificationId == 0) return null
    return QuickReplyBinding(
        accountKeyHash = externalHandoffAccountHash(cleanIdentity),
        origin = cleanOrigin,
        profile = profile,
        sessionId = event.session,
        notificationTag = cleanTag,
        notificationId = notificationId,
        requestCode = stableQuickReplyRequestCode(cleanTag, notificationId),
    )
}

/**
 * Only private unread non-failed native chat replies (`ResultKind.Native`, without storage warnings)
 * owned by the active signed-in account and an authorized Bot profile are eligible for inline quick
 * reply. Group chats (`ResultKind.Group`), scheduled jobs (`ResultKind.Schedule`), legacy items,
 * failed turns, and storage-warning items never expose quick reply.
 */
internal fun resolveTaskResultQuickReplyBinding(
    result: TaskResult?,
    owner: ResultReminderOwner?,
    notice: ResultNotice,
    accountIdentity: String?,
    origin: String?,
    profilePermitted: (String) -> Boolean,
    notificationId: Int,
): QuickReplyBinding? {
    val item = result ?: return null
    val activeOwner = owner ?: return null
    if (item.source.kind != ResultKind.Native) return null
    if (!item.unread || item.failed || item.scheduledGroupDelivery || item.storageIssue != null) return null
    if (item.noticeFor(activeOwner) != notice) return null
    val profile = item.source.profile?.trim() ?: return null
    if (!nativeProfileName.matches(profile) || profile in setOf("all", "current") || !profilePermitted(profile)) {
        return null
    }
    val sessionId = item.source.owner.trim()
    if (sessionId.isEmpty() || sessionId.any(Char::isISOControl)) return null
    val cleanIdentity = accountIdentity?.takeIf { it.isNotBlank() } ?: return null
    val cleanOrigin = origin?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (notice.tag.isBlank() || notificationId == 0) return null
    return QuickReplyBinding(
        accountKeyHash = externalHandoffAccountHash(cleanIdentity),
        origin = cleanOrigin,
        profile = profile,
        sessionId = sessionId,
        notificationTag = notice.tag,
        notificationId = notificationId,
        requestCode = stableQuickReplyRequestCode(notice.tag, notificationId),
    )
}

internal data class QuickReplyActiveScope(
    val accountKeyHash: String,
    val origin: String,
    val hasActiveSession: Boolean,
    val authorizedProfiles: Set<String>,
)

internal sealed interface QuickReplyOutcome {
    data class Sent(
        val profile: String,
        val sessionId: String,
    ) : QuickReplyOutcome

    data class Rejected(
        val reason: String,
    ) : QuickReplyOutcome

    data class Failed(
        val reason: String,
        val routeBackToSession: Boolean = false,
    ) : QuickReplyOutcome
}

private const val QUICK_REPLY_NONCE_PREFS: String = "hermes_quick_reply_nonces_v1"
private const val KEY_QUICK_REPLY_NONCES: String = "nonces_v1"
private const val QUICK_REPLY_RETURN_PREFS: String = "hermes_quick_reply_returns_v1"
private const val KEY_QUICK_REPLY_RETURNS: String = "returns_v1"

internal data class QuickReplyReturnRecord(
    val accountKeyHash: String,
    val origin: String,
    val profile: String,
    val sessionId: String,
)

/** One-shot return token bound to (accountKeyHash, origin, profile, sessionId). */
internal class QuickReplyReturnStore(
    private val prefs: SharedPreferences? = null,
    private val maxEntries: Int = 32,
    private val ttlMs: Long = 24L * 60L * 60L * 1000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(
        val record: QuickReplyReturnRecord,
        val issuedAtMs: Long,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()

    init {
        synchronized(lock) { loadLocked() }
    }

    fun issue(
        accountKeyHash: String,
        origin: String,
        profile: String,
        sessionId: String,
    ): String =
        synchronized(lock) {
            loadLocked()
            pruneLocked()
            val token = UUID.randomUUID().toString()
            entries[token] = Entry(QuickReplyReturnRecord(accountKeyHash, origin, profile, sessionId), clock())
            while (entries.size > maxEntries) {
                val oldest = entries.keys.firstOrNull() ?: break
                entries.remove(oldest)
            }
            persistLocked()
            token
        }

    fun consume(token: String?): QuickReplyReturnRecord? {
        val clean = token?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return synchronized(lock) {
            loadLocked()
            val pruned = pruneLocked()
            val removed = entries.remove(clean)
            if (removed != null || pruned) persistLocked()
            removed?.record
        }
    }

    fun clearAll() {
        synchronized(lock) {
            entries.clear()
            persistLocked()
        }
    }

    private fun pruneLocked(): Boolean {
        val cutoff = clock() - ttlMs
        return entries.entries.removeAll { it.value.issuedAtMs < cutoff }
    }

    private fun loadLocked() {
        val storage = prefs ?: return
        entries.clear()
        val raw = storage.getString(KEY_QUICK_REPLY_RETURNS, null) ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val token = row.optString("k").trim()
            val accountHash = row.optString("a").trim()
            val origin = row.optString("o").trim()
            val profile = row.optString("p").trim()
            val sessionId = row.optString("s").trim()
            val issuedAt = row.optLong("t", 0L)
            if (token.isEmpty() || accountHash.isEmpty() || origin.isEmpty() || profile.isEmpty() || sessionId.isEmpty()) {
                continue
            }
            entries[token] = Entry(QuickReplyReturnRecord(accountHash, origin, profile, sessionId), issuedAt)
        }
    }

    private fun persistLocked() {
        val storage = prefs ?: return
        val arr = JSONArray()
        for ((token, entry) in entries) {
            arr.put(
                JSONObject()
                    .put("k", token)
                    .put("a", entry.record.accountKeyHash)
                    .put("o", entry.record.origin)
                    .put("p", entry.record.profile)
                    .put("s", entry.record.sessionId)
                    .put("t", entry.issuedAtMs),
            )
        }
        storage.edit().putString(KEY_QUICK_REPLY_RETURNS, arr.toString()).commit()
    }

    companion object {
        fun consume(
            context: Context,
            intent: Intent?,
        ): QuickReplyReturnRecord? {
            if (intent?.action != ACTION_OPEN_QUICK_REPLY_SESSION) return null
            val token = intent.getStringExtra(EXTRA_QUICK_REPLY_RETURN_TOKEN)
            return NotificationQuickReplySupport.returnStore(context).consume(token)
        }
    }
}

/**
 * Persistent single-use nonce registry bound to `(accountKeyHash, origin, profile, sessionId)`.
 * Survives Android process death when backed by [SharedPreferences] (via synchronous `.commit()`),
 * and immediately invalidates on logout or account switch so stale notifications can never send.
 */
internal class QuickReplyNonceStore(
    private val prefs: SharedPreferences? = null,
    private val maxEntries: Int = 64,
    private val ttlMs: Long = 24L * 60L * 60L * 1000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Record(
        val accountKeyHash: String,
        val origin: String,
        val profile: String,
        val sessionId: String,
        val issuedAtMs: Long,
    )

    private val lock = Any()
    private val issued = LinkedHashMap<String, Record>()

    init {
        synchronized(lock) {
            loadFromPrefsLocked()
        }
    }

    fun issue(
        accountKeyHash: String,
        origin: String,
        profile: String,
        sessionId: String,
    ): String =
        synchronized(lock) {
            loadFromPrefsLocked()
            pruneLocked()
            val nonce = UUID.randomUUID().toString()
            issued[nonce] =
                Record(
                    accountKeyHash = accountKeyHash,
                    origin = origin,
                    profile = profile,
                    sessionId = sessionId,
                    issuedAtMs = clock(),
                )
            while (issued.size > maxEntries) {
                val oldest = issued.keys.firstOrNull() ?: break
                issued.remove(oldest)
            }
            persistLocked()
            nonce
        }

    enum class Consumption { Consumed, Invalid, StorageFailure }

    fun consumeIfMatching(target: QuickReplyTarget): Consumption =
        synchronized(lock) {
            loadFromPrefsLocked()
            val pruned = pruneLocked()
            val record = issued[target.nonce]
            if (record == null ||
                record.accountKeyHash != target.accountKeyHash ||
                record.origin != target.origin ||
                record.profile != target.profile ||
                record.sessionId != target.sessionId
            ) {
                if (pruned) persistLocked()
                return@synchronized Consumption.Invalid
            }
            issued.remove(target.nonce)
            // A restart can restore the previous record if the removal never reached disk.
            if (persistLocked()) Consumption.Consumed else Consumption.StorageFailure
        }

    fun revoke(nonce: String) {
        if (nonce.isBlank()) return
        synchronized(lock) {
            loadFromPrefsLocked()
            if (issued.remove(nonce) != null) {
                persistLocked()
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            issued.clear()
            persistLocked()
        }
    }

    fun clearForAccount(accountKeyHash: String) {
        synchronized(lock) {
            loadFromPrefsLocked()
            val removed = issued.entries.removeAll { it.value.accountKeyHash == accountKeyHash }
            if (removed) persistLocked()
        }
    }

    private fun pruneLocked(): Boolean {
        val cutoff = clock() - ttlMs
        return issued.entries.removeAll { it.value.issuedAtMs < cutoff }
    }

    private fun loadFromPrefsLocked() {
        val storage = prefs ?: return
        issued.clear()
        val raw = storage.getString(KEY_QUICK_REPLY_NONCES, null) ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val nonce = row.optString("n").trim()
            val accountHash = row.optString("a").trim()
            val origin = row.optString("o").trim()
            val profile = row.optString("p").trim()
            val sessionId = row.optString("s").trim()
            val issuedAt = row.optLong("t", 0L)
            if (nonce.isEmpty() || accountHash.isEmpty() || origin.isEmpty() || profile.isEmpty() || sessionId.isEmpty()) {
                continue
            }
            issued[nonce] = Record(accountHash, origin, profile, sessionId, issuedAt)
        }
    }

    private fun persistLocked(): Boolean {
        val storage = prefs ?: return true
        val arr = JSONArray()
        for ((nonce, rec) in issued) {
            arr.put(
                JSONObject()
                    .put("n", nonce)
                    .put("a", rec.accountKeyHash)
                    .put("o", rec.origin)
                    .put("p", rec.profile)
                    .put("s", rec.sessionId)
                    .put("t", rec.issuedAtMs),
            )
        }
        val encoded = arr.toString()
        return storage.commitRevocation { putString(KEY_QUICK_REPLY_NONCES, encoded) }
    }
}

internal fun verifyQuickReplyScopeMatches(
    active: QuickReplyActiveScope?,
    target: QuickReplyTarget,
): Boolean =
    active != null &&
        active.hasActiveSession &&
        active.accountKeyHash == target.accountKeyHash &&
        active.origin == target.origin &&
        target.profile in active.authorizedProfiles

internal fun interface QuickReplySender {
    suspend fun sendReply(
        profile: String,
        sessionId: String,
        text: String,
    )
}

/**
 * Verifies account/bot scope and single-use nonce before dispatching an inline notification reply.
 * Pure JVM-testable core invoked by [NotificationQuickReplyReceiver].
 */
internal suspend fun processNotificationQuickReply(
    target: QuickReplyTarget,
    rawReplyText: CharSequence?,
    nonceStore: QuickReplyNonceStore,
    activeScopeProvider: suspend () -> QuickReplyActiveScope?,
    sender: QuickReplySender,
    timeoutMs: Long = QUICK_REPLY_BROADCAST_TIMEOUT_MS,
    wasSubmitDispatched: () -> Boolean = { false },
    onPreserveUnsentText: ((String) -> Boolean)? = null,
): QuickReplyOutcome {
    val (cleanText, exceededLimit) = parseQuickReplyInput(rawReplyText)
    if (exceededLimit) {
        return QuickReplyOutcome.Rejected("快捷回复超过 $MAX_QUICK_REPLY_CHARS 字上限，未发送；请打开应用完整发送")
    }
    if (cleanText.isEmpty()) {
        return QuickReplyOutcome.Rejected("回复内容不能为空")
    }
    if (!nativeProfileName.matches(target.profile) || target.profile in setOf("all", "current")) {
        return QuickReplyOutcome.Rejected("目标 Agent 无效")
    }
    if (target.sessionId.isBlank() || target.sessionId.any(Char::isISOControl)) {
        return QuickReplyOutcome.Rejected("目标会话无效")
    }
    val preserveAttempted = AtomicBoolean(false)

    fun preserveOnce(): Boolean =
        if (preserveAttempted.compareAndSet(false, true)) {
            runCatching { onPreserveUnsentText?.invoke(cleanText) == true }.getOrDefault(false)
        } else {
            false
        }

    var authorizedAndConsumed = false
    return withTimeoutOrNull(timeoutMs) {
        val active = activeScopeProvider() ?: return@withTimeoutOrNull QuickReplyOutcome.Rejected("当前未登录原账号，已拒绝快捷回复")
        if (!active.hasActiveSession ||
            active.accountKeyHash != target.accountKeyHash ||
            active.origin != target.origin
        ) {
            return@withTimeoutOrNull QuickReplyOutcome.Rejected("账号或服务器已切换，已拒绝快捷回复")
        }
        if (target.profile !in active.authorizedProfiles) {
            return@withTimeoutOrNull QuickReplyOutcome.Rejected("当前无权访问该 Agent，已拒绝快捷回复")
        }
        when (nonceStore.consumeIfMatching(target)) {
            QuickReplyNonceStore.Consumption.Invalid ->
                return@withTimeoutOrNull QuickReplyOutcome.Rejected("通知快捷回复已失效或已使用")
            QuickReplyNonceStore.Consumption.StorageFailure ->
                return@withTimeoutOrNull QuickReplyOutcome.Failed(
                    "无法保存回复状态，未发送。请打开原会话核对",
                    routeBackToSession = true,
                )
            QuickReplyNonceStore.Consumption.Consumed -> authorizedAndConsumed = true
        }
        // Re-check scope immediately before dispatch to close account-switch TOCTOU window.
        if (!verifyQuickReplyScopeMatches(activeScopeProvider(), target)) {
            return@withTimeoutOrNull QuickReplyOutcome.Rejected("账号或 Bot 权限在发送前已变化，已拒绝快捷回复")
        }
        blockedCommandNotice(cleanText)?.let { blocked ->
            val preserved = preserveOnce()
            return@withTimeoutOrNull QuickReplyOutcome.Failed(
                reason =
                    if (preserved) {
                        "$blocked，原文已保留在原会话草稿"
                    } else {
                        "$blocked，请打开原会话核对"
                    },
                routeBackToSession = true,
            )
        }
        try {
            sender.sendReply(target.profile, target.sessionId, cleanText)
            QuickReplyOutcome.Sent(target.profile, target.sessionId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: QuickReplyRejectedException) {
            QuickReplyOutcome.Rejected(rejected.message ?: "账号或 Bot 权限在发送前已变化，已拒绝快捷回复")
        } catch (deferred: QuickReplyDeferredToSessionException) {
            val preserved = preserveOnce()
            QuickReplyOutcome.Failed(
                reason =
                    if (preserved) {
                        deferred.message ?: "原会话排队已暂停，原文已保留在原会话草稿"
                    } else {
                        "原会话排队已暂停，请打开原会话核对"
                    },
                routeBackToSession = true,
            )
        } catch (rpc: NativeGatewayRpcException) {
            if (isQuickReplyAuthDeniedRpc(rpc)) {
                QuickReplyOutcome.Rejected("当前无权访问该 Agent，已拒绝快捷回复")
            } else if (wasSubmitDispatched() && !isQuickReplyPreservableRpc(rpc)) {
                QuickReplyOutcome.Failed("快捷回复结果未确认，请打开应用核对（不会自动重发）", routeBackToSession = true)
            } else if (!wasSubmitDispatched() || isQuickReplyPreservableRpc(rpc)) {
                val preserved = preserveOnce()
                QuickReplyOutcome.Failed(
                    reason = if (preserved) "发送快捷回复失败，原文已保留在原会话草稿" else "发送快捷回复失败，请打开应用核对",
                    routeBackToSession = true,
                )
            } else {
                QuickReplyOutcome.Failed("发送快捷回复失败，请打开应用核对", routeBackToSession = true)
            }
        } catch (api: ApiException) {
            if (api.httpCode == 401) {
                QuickReplyOutcome.Rejected("当前登录状态已失效，已拒绝快捷回复")
            } else if (api.httpCode == 403) {
                QuickReplyOutcome.Rejected("当前无权访问该 Agent，已拒绝快捷回复")
            } else if (api.maybeAccepted && wasSubmitDispatched()) {
                QuickReplyOutcome.Failed("快捷回复结果未确认，请打开应用核对（不会自动重发）", routeBackToSession = true)
            } else {
                val preserved = preserveOnce()
                QuickReplyOutcome.Failed(
                    reason = if (preserved) "发送快捷回复失败，原文已保留在原会话草稿" else "发送快捷回复失败，请打开应用核对",
                    routeBackToSession = true,
                )
            }
        } catch (_: Exception) {
            if (!wasSubmitDispatched()) {
                val preserved = preserveOnce()
                QuickReplyOutcome.Failed(
                    reason = if (preserved) "发送快捷回复失败，原文已保留在原会话草稿" else "发送快捷回复失败，请打开应用核对",
                    routeBackToSession = true,
                )
            } else {
                QuickReplyOutcome.Failed("快捷回复结果未确认，请打开应用核对（不会自动重发）", routeBackToSession = true)
            }
        }
    } ?: if (wasSubmitDispatched()) {
        QuickReplyOutcome.Failed("快捷回复结果未确认，请打开应用核对（不会自动重发）", routeBackToSession = true)
    } else if (authorizedAndConsumed) {
        val preserved = preserveOnce()
        QuickReplyOutcome.Failed(
            reason = if (preserved) "发送快捷回复超时，原文已保留在原会话草稿" else "发送快捷回复超时，请打开应用核对",
            routeBackToSession = true,
        )
    } else {
        QuickReplyOutcome.Failed("发送快捷回复超时，请打开应用核对", routeBackToSession = true)
    }
}

internal object NotificationQuickReplySupport {
    private val storeLock = Any()

    @Volatile
    private var persistentStore: QuickReplyNonceStore? = null

    @Volatile
    private var persistentReturnStore: QuickReplyReturnStore? = null

    @Volatile
    var customSender: QuickReplySender? = null

    fun nonceStore(context: Context): QuickReplyNonceStore =
        persistentStore ?: synchronized(storeLock) {
            persistentStore ?: QuickReplyNonceStore(
                prefs = context.applicationContext.getSharedPreferences(QUICK_REPLY_NONCE_PREFS, Context.MODE_PRIVATE),
            ).also { persistentStore = it }
        }

    fun returnStore(context: Context): QuickReplyReturnStore =
        persistentReturnStore ?: synchronized(storeLock) {
            persistentReturnStore ?: QuickReplyReturnStore(
                prefs = context.applicationContext.getSharedPreferences(QUICK_REPLY_RETURN_PREFS, Context.MODE_PRIVATE),
            ).also { persistentReturnStore = it }
        }

    fun clearOnAccountChange(context: Context? = null) {
        customSender = null
        persistentStore?.clearAll()
        persistentReturnStore?.clearAll()
        context
            ?.applicationContext
            ?.getSharedPreferences(QUICK_REPLY_NONCE_PREFS, Context.MODE_PRIVATE)
            ?.let { QuickReplyNonceStore(it).clearAll() }
        context
            ?.applicationContext
            ?.getSharedPreferences(QUICK_REPLY_RETURN_PREFS, Context.MODE_PRIVATE)
            ?.let { QuickReplyReturnStore(it).clearAll() }
    }

    fun buildQuickReplyActionWithNonce(
        context: Context,
        binding: QuickReplyBinding,
        resultPublication: String? = null,
    ): Pair<Notification.Action, String> {
        val nonce =
            nonceStore(context).issue(
                binding.accountKeyHash,
                binding.origin,
                binding.profile,
                binding.sessionId,
            )
        val action =
            buildQuickReplyActionForNonce(
                context = context,
                accountKeyHash = binding.accountKeyHash,
                origin = binding.origin,
                profile = binding.profile,
                sessionId = binding.sessionId,
                nonce = nonce,
                notificationTag = binding.notificationTag,
                notificationId = binding.notificationId,
                requestCode = binding.requestCode,
                resultPublication = resultPublication,
            )
        return action to nonce
    }

    /**
     * Builds an Android 14+ compliant `Notification.Action` with `RemoteInput` and an explicit
     * `ComponentName` `FLAG_MUTABLE` `PendingIntent` (never implicit mutable intents).
     */
    fun buildQuickReplyAction(
        context: Context,
        accountKeyHash: String,
        origin: String,
        profile: String,
        sessionId: String,
        notificationTag: String,
        notificationId: Int,
        requestCode: Int,
    ): Notification.Action {
        val nonce = nonceStore(context).issue(accountKeyHash, origin, profile, sessionId)
        return buildQuickReplyActionForNonce(
            context = context,
            accountKeyHash = accountKeyHash,
            origin = origin,
            profile = profile,
            sessionId = sessionId,
            nonce = nonce,
            notificationTag = notificationTag,
            notificationId = notificationId,
            requestCode = requestCode,
        )
    }

    private fun buildQuickReplyActionForNonce(
        context: Context,
        accountKeyHash: String,
        origin: String,
        profile: String,
        sessionId: String,
        nonce: String,
        notificationTag: String,
        notificationId: Int,
        requestCode: Int,
        resultPublication: String? = null,
    ): Notification.Action {
        val remoteInput =
            RemoteInput
                .Builder(KEY_NOTIFICATION_QUICK_REPLY_TEXT)
                .setLabel("快捷回复…")
                .build()
        val intent =
            Intent(ACTION_NOTIFICATION_QUICK_REPLY)
                .setComponent(ComponentName(context, NotificationQuickReplyReceiver::class.java))
                .setIdentifier(resultPublication)
                .putExtra(EXTRA_QUICK_REPLY_ACCOUNT_HASH, accountKeyHash)
                .putExtra(EXTRA_QUICK_REPLY_ORIGIN, origin)
                .putExtra(EXTRA_QUICK_REPLY_PROFILE, profile)
                .putExtra(EXTRA_QUICK_REPLY_SESSION_ID, sessionId)
                .putExtra(EXTRA_QUICK_REPLY_NONCE, nonce)
                .putExtra(EXTRA_QUICK_REPLY_NOTIF_TAG, notificationTag)
                .putExtra(EXTRA_QUICK_REPLY_NOTIF_ID, notificationId)
        val pending =
            PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
        return Notification.Action
            .Builder(
                Icon.createWithResource(context, R.drawable.ic_send),
                "快捷回复",
                pending,
            ).addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .build()
    }
}

internal suspend fun executeQuickReplyRequest(
    target: QuickReplyTarget,
    rawReplyText: CharSequence?,
    nonceStore: QuickReplyNonceStore,
    currentAccount: () -> DashboardAccount?,
    draftStoreFactory: (DashboardAccount) -> ComposerDraftStore,
    customSender: QuickReplySender? = null,
    timeoutMs: Long = QUICK_REPLY_BROADCAST_TIMEOUT_MS,
    scopeProviderOverride: (suspend () -> QuickReplyActiveScope?)? = null,
    connectionOpener: (suspend (DashboardAccount, Long, String) -> NativeGatewayConnection)? = null,
    onSubmitDispatchedProbe: (() -> Unit)? = null,
): QuickReplyOutcome {
    val capturedAccount = currentAccount()
    val capturedAuthGen = capturedAccount?.api?.nativeGateway?.authenticationGeneration
    val submitDispatched = AtomicBoolean(false)

    fun verifyStillAuthorized() {
        val account = capturedAccount ?: throw QuickReplyRejectedException("当前未登录原账号，已拒绝快捷回复")
        val authGen = capturedAuthGen ?: throw QuickReplyRejectedException("当前未登录原账号，已拒绝快捷回复")
        if (currentAccount() !== account ||
            !account.api.hasSession() ||
            account.api.nativeGateway.authenticationGeneration != authGen ||
            externalHandoffAccountHash(account.storage.identity) != target.accountKeyHash ||
            account.api.origin.toString() != target.origin
        ) {
            throw QuickReplyRejectedException("账号或服务器已切换，已拒绝快捷回复")
        }
        val known =
            account.api.nativeGateway.knownDirectory
                ?.profiles
                .orEmpty()
        if (target.profile !in known) {
            throw QuickReplyRejectedException("当前无权访问该 Agent，已拒绝快捷回复")
        }
    }

    val defaultScopeProvider: suspend () -> QuickReplyActiveScope? = {
        val account = currentAccount()
        if (account == null) {
            null
        } else {
            val profiles =
                try {
                    account.api.nativeGateway
                        .profileDirectory()
                        .profiles
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    account.api.nativeGateway.knownDirectory
                        ?.profiles
                        .orEmpty()
                }.toSet()
            QuickReplyActiveScope(
                accountKeyHash = externalHandoffAccountHash(account.storage.identity),
                origin = account.api.origin.toString(),
                hasActiveSession = account.api.hasSession(),
                authorizedProfiles = profiles,
            )
        }
    }

    return processNotificationQuickReply(
        target = target,
        rawReplyText = rawReplyText,
        nonceStore = nonceStore,
        activeScopeProvider = scopeProviderOverride ?: defaultScopeProvider,
        sender = { profile, sessionId, text ->
            verifyStillAuthorized()
            if (customSender != null) {
                customSender.sendReply(profile, sessionId, text)
            } else {
                val account = checkNotNull(capturedAccount)
                val authGen = checkNotNull(capturedAuthGen)
                submitNativeQuickReply(
                    gateway = account.api.nativeGateway,
                    expectedAuthentication = authGen,
                    profile = profile,
                    sessionId = sessionId,
                    text = text,
                    verifyAuthorized = ::verifyStillAuthorized,
                    onSubmitDispatched = {
                        submitDispatched.set(true)
                        onSubmitDispatchedProbe?.invoke()
                    },
                    onSubmitDefinitelyNotAccepted = { submitDispatched.set(false) },
                    openConnection = {
                        connectionOpener?.invoke(account, authGen, profile)
                            ?: account.api.nativeGateway
                                .withProfile(profile)
                                .open(expectedAuthentication = authGen, receivePrompts = true)
                    },
                )
            }
        },
        timeoutMs = timeoutMs,
        wasSubmitDispatched = submitDispatched::get,
        onPreserveUnsentText = { unsent ->
            val account = capturedAccount ?: return@processNotificationQuickReply false
            val authGen = capturedAuthGen ?: return@processNotificationQuickReply false
            val known = account.api.nativeGateway.knownDirectory
            if (submitDispatched.get() ||
                currentAccount() !== account ||
                !account.api.hasSession() ||
                account.api.nativeGateway.authenticationGeneration != authGen ||
                externalHandoffAccountHash(account.storage.identity) != target.accountKeyHash ||
                account.api.origin.toString() != target.origin ||
                known == null ||
                target.profile !in known.profiles
            ) {
                return@processNotificationQuickReply false
            }
            preserveQuickReplyDraft(
                draftStoreFactory(account),
                target.profile,
                target.sessionId,
                unsent,
            )
        },
    )
}

/**
 * BroadcastReceiver handling `RemoteInput` inline quick replies from notifications.
 * Strictly verifies signed-in account, server origin, authorized bot profile, and single-use nonce.
 */
class NotificationQuickReplyReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != ACTION_NOTIFICATION_QUICK_REPLY) return
        val remoteInput = RemoteInput.getResultsFromIntent(intent) ?: return
        val replyText = remoteInput.getCharSequence(KEY_NOTIFICATION_QUICK_REPLY_TEXT)
        val target =
            QuickReplyTarget(
                accountKeyHash = intent.getStringExtra(EXTRA_QUICK_REPLY_ACCOUNT_HASH).orEmpty(),
                origin = intent.getStringExtra(EXTRA_QUICK_REPLY_ORIGIN).orEmpty(),
                profile = intent.getStringExtra(EXTRA_QUICK_REPLY_PROFILE).orEmpty(),
                sessionId = intent.getStringExtra(EXTRA_QUICK_REPLY_SESSION_ID).orEmpty(),
                nonce = intent.getStringExtra(EXTRA_QUICK_REPLY_NONCE).orEmpty(),
                notificationTag = intent.getStringExtra(EXTRA_QUICK_REPLY_NOTIF_TAG).orEmpty(),
                notificationId = intent.getIntExtra(EXTRA_QUICK_REPLY_NOTIF_ID, 0),
                resultPublication = intent.identifier,
            )
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                var originalAccount: DashboardAccount? = null
                var authentication: Long? = null
                val outcome =
                    try {
                        val dashboard = DashboardSessions.get(context.applicationContext)
                        originalAccount = dashboard.account
                        authentication = originalAccount?.api?.nativeGateway?.authenticationGeneration
                        executeQuickReplyRequest(
                            target = target,
                            rawReplyText = replyText,
                            nonceStore = NotificationQuickReplySupport.nonceStore(context),
                            currentAccount = { dashboard.account },
                            draftStoreFactory = { account -> ComposerDraftStore(context.applicationContext, account.storage) },
                            customSender = NotificationQuickReplySupport.customSender,
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        QuickReplyOutcome.Failed("发送快捷回复失败，请打开应用核对")
                    }
                runCatching {
                    val status = QuickReplyStatus(context.applicationContext, target, outcome)
                    ResultReminders.updateQuickReplyIfCurrent(
                        context.applicationContext,
                        originalAccount,
                        authentication,
                        target,
                        status::post,
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

internal class QuickReplyStatus(
    private val context: Context,
    private val target: QuickReplyTarget,
    private val outcome: QuickReplyOutcome,
) {
    fun post(stillCurrent: () -> Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (target.notificationId == 0) return
        val statusText =
            when (outcome) {
                is QuickReplyOutcome.Sent -> "已发送快捷回复"
                is QuickReplyOutcome.Rejected -> outcome.reason
                is QuickReplyOutcome.Failed -> outcome.reason
            }
        val builder =
            Notification
                .Builder(context, ResultReminders.CHANNEL)
                .setSmallIcon(R.drawable.ic_comment)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(statusText)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setAutoCancel(true)
                .setTimeoutAfter(8_000L)
        val token =
            if (outcome is QuickReplyOutcome.Failed && outcome.routeBackToSession) {
                NotificationQuickReplySupport.returnStore(context).issue(
                    accountKeyHash = target.accountKeyHash,
                    origin = target.origin,
                    profile = target.profile,
                    sessionId = target.sessionId,
                )
            } else {
                null
            }
        var posted = false
        try {
            if (token != null) {
                val openIntent =
                    Intent(ACTION_OPEN_QUICK_REPLY_SESSION)
                        .setComponent(ComponentName(context, MainActivity::class.java))
                        .setIdentifier(target.resultPublication)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(EXTRA_QUICK_REPLY_RETURN_TOKEN, token)
                val contentIntent =
                    PendingIntent.getActivity(
                        context,
                        stableQuickReplyRequestCode("ret:${target.notificationTag}", target.notificationId),
                        openIntent,
                        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
                    )
                builder.setContentIntent(contentIntent)
            }
            val notice = builder.build()
            // A swipe or revocation can race with building the notice or saving its return token.
            if (!stillCurrent()) return
            if (target.notificationTag.isNotEmpty()) {
                manager.notify(target.notificationTag, target.notificationId, notice)
            } else {
                manager.notify(target.notificationId, notice)
            }
            posted = true
        } finally {
            if (!posted && token != null) NotificationQuickReplySupport.returnStore(context).consume(token)
        }
    }
}
