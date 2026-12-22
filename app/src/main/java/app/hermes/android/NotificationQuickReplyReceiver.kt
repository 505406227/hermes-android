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
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal const val ACTION_NOTIFICATION_QUICK_REPLY: String = "app.hermes.android.NOTIFICATION_QUICK_REPLY"
internal const val KEY_NOTIFICATION_QUICK_REPLY_TEXT: String = "hermes_quick_reply_text"
internal const val EXTRA_QUICK_REPLY_ACCOUNT_HASH: String = "hermes_qr_account_hash"
internal const val EXTRA_QUICK_REPLY_ORIGIN: String = "hermes_qr_origin"
internal const val EXTRA_QUICK_REPLY_PROFILE: String = "hermes_qr_profile"
internal const val EXTRA_QUICK_REPLY_SESSION_ID: String = "hermes_qr_session_id"
internal const val EXTRA_QUICK_REPLY_NONCE: String = "hermes_qr_nonce"
internal const val EXTRA_QUICK_REPLY_NOTIF_TAG: String = "hermes_qr_notif_tag"
internal const val EXTRA_QUICK_REPLY_NOTIF_ID: String = "hermes_qr_notif_id"

internal const val MAX_QUICK_REPLY_CHARS: Int = 8_000

internal data class QuickReplyTarget(
    val accountKeyHash: String,
    val origin: String,
    val profile: String,
    val sessionId: String,
    val nonce: String,
    val notificationTag: String,
    val notificationId: Int,
) {
    override fun toString(): String =
        "QuickReplyTarget(profile=$profile, sessionId=$sessionId, notificationId=$notificationId, nonce=redacted)"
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
    ) : QuickReplyOutcome
}

private const val QUICK_REPLY_NONCE_PREFS: String = "hermes_quick_reply_nonces_v1"
private const val KEY_QUICK_REPLY_NONCES: String = "nonces_v1"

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

    fun consumeIfMatching(target: QuickReplyTarget): Boolean =
        synchronized(lock) {
            loadFromPrefsLocked()
            val pruned = pruneLocked()
            val record = issued[target.nonce]
            if (record == null) {
                if (pruned) persistLocked()
                return false
            }
            val matches =
                record.accountKeyHash == target.accountKeyHash &&
                    record.origin == target.origin &&
                    record.profile == target.profile &&
                    record.sessionId == target.sessionId
            if (matches) {
                issued.remove(target.nonce)
                persistLocked()
            } else if (pruned) {
                persistLocked()
            }
            matches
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

    private fun persistLocked() {
        val storage = prefs ?: return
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
        storage.edit().putString(KEY_QUICK_REPLY_NONCES, arr.toString()).commit()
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
): QuickReplyOutcome {
    val cleanText = sanitizeCapturedExternalText(rawReplyText).take(MAX_QUICK_REPLY_CHARS)
    if (cleanText.isEmpty()) {
        return QuickReplyOutcome.Rejected("回复内容不能为空")
    }
    if (!nativeProfileName.matches(target.profile) || target.profile in setOf("all", "current")) {
        return QuickReplyOutcome.Rejected("目标 Agent 无效")
    }
    if (target.sessionId.isBlank() || target.sessionId.any(Char::isISOControl)) {
        return QuickReplyOutcome.Rejected("目标会话无效")
    }
    val active = activeScopeProvider() ?: return QuickReplyOutcome.Rejected("当前未登录原账号，已拒绝快捷回复")
    if (!active.hasActiveSession ||
        active.accountKeyHash != target.accountKeyHash ||
        active.origin != target.origin
    ) {
        return QuickReplyOutcome.Rejected("账号或服务器已切换，已拒绝快捷回复")
    }
    if (target.profile !in active.authorizedProfiles) {
        return QuickReplyOutcome.Rejected("当前无权访问该 Agent，已拒绝快捷回复")
    }
    if (!nonceStore.consumeIfMatching(target)) {
        return QuickReplyOutcome.Rejected("通知快捷回复已失效或已使用")
    }
    // Re-check scope immediately before dispatch to close account-switch TOCTOU window.
    if (!verifyQuickReplyScopeMatches(activeScopeProvider(), target)) {
        return QuickReplyOutcome.Rejected("账号或 Bot 权限在发送前已变化，已拒绝快捷回复")
    }
    return try {
        sender.sendReply(target.profile, target.sessionId, cleanText)
        QuickReplyOutcome.Sent(target.profile, target.sessionId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        QuickReplyOutcome.Failed("发送快捷回复失败，请打开应用核对")
    }
}

internal object NotificationQuickReplySupport {
    private val storeLock = Any()

    @Volatile
    private var persistentStore: QuickReplyNonceStore? = null

    @Volatile
    var customSender: QuickReplySender? = null

    fun nonceStore(context: Context): QuickReplyNonceStore =
        persistentStore ?: synchronized(storeLock) {
            persistentStore ?: QuickReplyNonceStore(
                prefs = context.applicationContext.getSharedPreferences(QUICK_REPLY_NONCE_PREFS, Context.MODE_PRIVATE),
            ).also { persistentStore = it }
        }

    fun clearOnAccountChange(context: Context? = null) {
        customSender = null
        persistentStore?.clearAll()
        context?.applicationContext
            ?.getSharedPreferences(QUICK_REPLY_NONCE_PREFS, Context.MODE_PRIVATE)
            ?.let { QuickReplyNonceStore(it).clearAll() }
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
        val remoteInput =
            RemoteInput
                .Builder(KEY_NOTIFICATION_QUICK_REPLY_TEXT)
                .setLabel("快捷回复…")
                .build()
        val intent =
            Intent(ACTION_NOTIFICATION_QUICK_REPLY)
                .setComponent(ComponentName(context, NotificationQuickReplyReceiver::class.java))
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
            )
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val dashboard = DashboardSessions.get(context.applicationContext)
                val outcome =
                    processNotificationQuickReply(
                        target = target,
                        rawReplyText = replyText,
                        nonceStore = NotificationQuickReplySupport.nonceStore(context),
                        activeScopeProvider = {
                            val account = dashboard.account ?: return@processNotificationQuickReply null
                            val profiles =
                                try {
                                    account.api.nativeGateway.profileDirectory().profiles
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    account.api.nativeGateway.knownDirectory?.profiles.orEmpty()
                                }.toSet()
                            QuickReplyActiveScope(
                                accountKeyHash = phoneTextDigest(account.storage.identity),
                                origin = account.api.origin.toString(),
                                hasActiveSession = account.api.hasSession(),
                                authorizedProfiles = profiles,
                            )
                        },
                        sender = { profile, sessionId, text ->
                            val account = checkNotNull(dashboard.account) { "Account not signed in" }
                            check(
                                account.api.hasSession() &&
                                    phoneTextDigest(account.storage.identity) == target.accountKeyHash &&
                                    account.api.origin.toString() == target.origin,
                            ) { "Account or origin changed before send" }
                            val custom = NotificationQuickReplySupport.customSender
                            if (custom != null) {
                                custom.sendReply(profile, sessionId, text)
                            } else {
                                val params =
                                    JSONObject()
                                        .put("session_id", sessionId)
                                        .put("text", text)
                                        .put("submission_id", UUID.randomUUID().toString())
                                account.api.nativeGateway.callProfile(profile, "prompt.submit", params)
                            }
                        },
                    )
                updateQuickReplyNotification(context.applicationContext, target, outcome)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun updateQuickReplyNotification(
        context: Context,
        target: QuickReplyTarget,
        outcome: QuickReplyOutcome,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (target.notificationId == 0) return
        val statusText =
            when (outcome) {
                is QuickReplyOutcome.Sent -> "已发送快捷回复"
                is QuickReplyOutcome.Rejected -> outcome.reason
                is QuickReplyOutcome.Failed -> outcome.reason
            }
        val notice =
            Notification
                .Builder(context, ResultReminders.CHANNEL)
                .setSmallIcon(R.drawable.ic_comment)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(statusText)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setAutoCancel(true)
                .setTimeoutAfter(8_000L)
                .build()
        runCatching {
            if (target.notificationTag.isNotEmpty()) {
                manager.notify(target.notificationTag, target.notificationId, notice)
            } else {
                manager.notify(target.notificationId, notice)
            }
        }
    }
}
