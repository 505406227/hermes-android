package app.hermes.android.gateway

import android.content.Context
import app.hermes.android.CalendarDetailLevel
import app.hermes.android.CalendarProviderBackend
import app.hermes.android.CalendarRecurrenceScope
import app.hermes.android.ConfirmationReason
import app.hermes.android.DEFAULT_PHONE_PROMPT_TIMEOUT_MILLIS
import app.hermes.android.DenialReason
import app.hermes.android.MobileActionAccessRequest
import app.hermes.android.MobileActionReview
import app.hermes.android.MobileCalendarCreateInput
import app.hermes.android.MobileCalendarEventRecord
import app.hermes.android.MobileCalendarExecutor
import app.hermes.android.MobileCalendarInfo
import app.hermes.android.MobileCalendarTargetOption
import app.hermes.android.MobileCalendarUpdateInput
import app.hermes.android.MobileCapability
import app.hermes.android.MobileCapabilityGrant
import app.hermes.android.MobileGrantDecision
import app.hermes.android.MobileGrantDuration
import app.hermes.android.MobileGrantPolicyEngine
import app.hermes.android.MobileGrantStore
import app.hermes.android.MobileGrantSubject
import app.hermes.android.MobileOperationType
import app.hermes.android.accountPreferences
import app.hermes.android.commitOrRestore
import app.hermes.android.formatCalendarSyncConsequenceZh
import app.hermes.android.formatCalendarTargetDisplayLabelZh
import app.hermes.android.mobileCalendarIdentityFingerprint
import app.hermes.android.phoneTextDigest
import app.hermes.android.reliableSinglePrimaryCalendar
import app.hermes.android.toCalendarProviderTimezoneId
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Protocol constants for the task-bound `phone_calendar` seam over official `plugin.request`.
 *
 * Channel isolation & reuse invariants (#1263, #1273, #1280):
 * - Dispatched strictly through upstream v1.1.2 `ctx.request_client` (`plugin.request`) with
 *   authenticated `(serverOrigin, accountIdentity, deviceId, botProfile, sessionId, taskId,
 *   callId, idempotencyKey)` ownership — zero standalone HTTP listener, zero `device.calendar`
 *   fallback, and zero `UserDeviceDescriptor` requirement for calendar-only users.
 * - Strictly isolated from `CONNECTOR_V2`.
 * - Reuses `MobileCalendarExecutor`, `CalendarProviderBackend`, `MobileGrantPolicyEngine`,
 *   and `MobileGrantStore` directly; system Calendar is the sole owner of events and
 *   `METHOD_ALERT` reminders (never double-written to `AlarmManager`).
 */
internal object LocalCalendarBridgeProtocol {
    const val PLUGIN_ID = "phone_calendar"
    const val CLIENT_REQUEST_NAME = "calendar.execute"
    const val CHANNEL = "LOCAL_CALENDAR_BRIDGE"
    const val REMINDER_OWNER = "system_calendar"
    const val MAX_RECEIPT_ENTRIES = 512
    const val MAX_REQUEST_BYTES = 65_536
    const val MAX_TITLE_LEN = 1_000
    const val MAX_NOTES_LEN = 4_000
    const val MAX_LOCATION_LEN = 1_000
    const val MAX_QUERY_LEN = 200
    const val MAX_RRULE_LEN = 512
    const val MAX_REMINDER_MINUTES = 40_320
    const val MAX_REMINDERS_COUNT = 16
    const val MAX_CALENDAR_IDS = 50
    const val MAX_LIST_LIMIT = 200
    const val MAX_ID_LEN = 256
    const val DEFAULT_FIND_WINDOW_DAYS = 365L

    val ISO_TZ_REGEX =
        Regex(
            "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d{1,9})?)?(?:Z|[+-]\\d{2}:\\d{2})",
        )
    val VALID_ACTIONS =
        setOf(
            "list_calendars",
            "list",
            "find",
            "create",
            "reschedule",
            "update",
            "delete",
        )
    val MUTATING_ACTIONS = setOf("create", "reschedule", "update", "delete")
    val FORBIDDEN_OWNERSHIP_KEYS =
        setOf(
            "device_id",
            "bot_profile",
            "profile",
            "session_id",
            "account_identity",
            "server_origin",
            "task_id",
            "call_id",
            "idempotency_key",
            "channel",
            "connector",
        )
    val ACTION_SUPPORTED_KEYS: Map<String, List<String>> =
        mapOf(
            "list_calendars" to listOf("action"),
            "list" to listOf("action", "start", "end", "calendar_ids", "query", "limit"),
            "find" to listOf("action", "query", "start", "end", "calendar_ids", "limit"),
            "create" to
                listOf(
                    "action",
                    "title",
                    "start",
                    "end",
                    "calendar_id",
                    "timezone",
                    "all_day",
                    "notes",
                    "location",
                    "rrule",
                    "reminder_minutes",
                ),
            "reschedule" to
                listOf(
                    "action",
                    "event_id",
                    "query",
                    "window_start",
                    "window_end",
                    "calendar_ids",
                    "new_start",
                    "new_end",
                    "timezone",
                    "reminder_minutes",
                    "recurrence_scope",
                ),
            "update" to
                listOf(
                    "action",
                    "event_id",
                    "query",
                    "window_start",
                    "window_end",
                    "calendar_ids",
                    "title",
                    "start",
                    "end",
                    "calendar_id",
                    "timezone",
                    "all_day",
                    "notes",
                    "clear_notes",
                    "location",
                    "clear_location",
                    "rrule",
                    "clear_rrule",
                    "reminder_minutes",
                    "recurrence_scope",
                ),
            "delete" to
                listOf(
                    "action",
                    "event_id",
                    "query",
                    "window_start",
                    "window_end",
                    "calendar_ids",
                    "recurrence_scope",
                ),
        )
    val ACTION_ALLOWED_KEYS: Map<String, Set<String>> =
        ACTION_SUPPORTED_KEYS.mapValues { (action, keys) ->
            if (action in setOf("reschedule", "update", "delete")) {
                keys.toSet() + "instance_start"
            } else {
                keys.toSet()
            }
        }
    val MUTABLE_UPDATE_FIELDS =
        setOf(
            "title",
            "start",
            "end",
            "calendar_id",
            "timezone",
            "all_day",
            "notes",
            "location",
            "rrule",
            "reminder_minutes",
        )
    val RRULE_FREQUENCIES = setOf("DAILY", "WEEKLY", "MONTHLY", "YEARLY")
    val RRULE_DAYS = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")
    val ALERT_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")
}

internal enum class LocalCalendarRecurrenceScope(
    val wireValue: String,
) {
    THIS_ONLY("this_only"),
    FOLLOWING("following"),
    ALL("all"),
    ;

    companion object {
        fun fromWire(value: String): LocalCalendarRecurrenceScope? = entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * Caller-bound ownership constructed exclusively by the authenticated `PhoneBridge` host.
 * Never populated from model-supplied JSON fields.
 */
internal data class LocalCalendarOwnership(
    val subject: MobileGrantSubject,
    val sessionId: String,
    val taskId: String,
    val callId: String,
    val idempotencyKey: String,
    val channel: String = LocalCalendarBridgeProtocol.CHANNEL,
    val inForeground: Boolean = true,
    val screenUnlocked: Boolean = true,
    val turnEpoch: String = "",
) {
    fun scopedIdempotencyKey(): String = "${subject.storageKey()}\u0000$sessionId\u0000$taskId\u0000$idempotencyKey"
}

internal const val IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE =
    "Hermes Android in-app calendar authorization has been revoked. " +
        "Manage it in Hermes Android Phone Data Permissions."

internal const val IN_APP_CALENDAR_ONCE_CONSUMED_MESSAGE =
    "Hermes Android one-time in-app calendar authorization has already been consumed. " +
        "Grant it again in Hermes Android Phone Data Permissions."

internal const val IN_APP_CALENDAR_AUTH_CHANGED_MESSAGE =
    "Hermes Android in-app calendar authorization changed before execution. " +
        "Review it in Hermes Android Phone Data Permissions."

internal data class LocalCalendarResponse(
    val status: Int,
    val body: JSONObject,
    val committed: Boolean = false,
    val onceConsumedBySelf: Boolean = false,
)

internal sealed interface LocalCalendarClaimResult {
    data object Claimed : LocalCalendarClaimResult

    data class Replay(
        val response: LocalCalendarResponse,
    ) : LocalCalendarClaimResult

    data object AlreadyInFlight : LocalCalendarClaimResult

    data class PreviousUnknown(
        val code: String,
        val message: String,
    ) : LocalCalendarClaimResult
}

internal interface LocalCalendarIdempotencyLedger {
    fun claimOrGet(
        scopedKey: String,
        nowWallMs: Long,
    ): LocalCalendarClaimResult

    fun complete(
        scopedKey: String,
        response: LocalCalendarResponse,
        nowWallMs: Long,
    )

    fun recordUnknown(
        scopedKey: String,
        code: String,
        message: String,
        nowWallMs: Long,
    )

    fun abortBeforeCommit(scopedKey: String)
}

internal class InMemoryLocalCalendarIdempotencyLedger : LocalCalendarIdempotencyLedger {
    private sealed interface Entry {
        data class InFlight(
            val startedAtWallMs: Long,
        ) : Entry

        data class Completed(
            val response: LocalCalendarResponse,
            val finishedAtWallMs: Long,
        ) : Entry

        data class Unknown(
            val code: String,
            val message: String,
            val finishedAtWallMs: Long,
        ) : Entry
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    override fun claimOrGet(
        scopedKey: String,
        nowWallMs: Long,
    ): LocalCalendarClaimResult {
        var result: LocalCalendarClaimResult = LocalCalendarClaimResult.Claimed
        entries.compute(scopedKey) { _, existing ->
            when (existing) {
                null -> {
                    result = LocalCalendarClaimResult.Claimed
                    Entry.InFlight(nowWallMs)
                }
                is Entry.InFlight -> {
                    result = LocalCalendarClaimResult.AlreadyInFlight
                    existing
                }
                is Entry.Completed -> {
                    result = LocalCalendarClaimResult.Replay(existing.response)
                    existing
                }
                is Entry.Unknown -> {
                    result = LocalCalendarClaimResult.PreviousUnknown(existing.code, existing.message)
                    existing
                }
            }
        }
        return result
    }

    override fun complete(
        scopedKey: String,
        response: LocalCalendarResponse,
        nowWallMs: Long,
    ) {
        entries[scopedKey] = Entry.Completed(response, nowWallMs)
    }

    override fun recordUnknown(
        scopedKey: String,
        code: String,
        message: String,
        nowWallMs: Long,
    ) {
        entries[scopedKey] = Entry.Unknown(code, message, nowWallMs)
    }

    override fun abortBeforeCommit(scopedKey: String) {
        entries.computeIfPresent(scopedKey) { _, existing -> if (existing is Entry.InFlight) null else existing }
    }
}

internal interface LocalCalendarReceiptStorage {
    val syncLock: Any
        get() = this

    fun readAll(): Map<String, String>

    fun writeEntry(
        key: String,
        value: String?,
    ): Boolean
}

internal class InMemoryLocalCalendarReceiptStorage : LocalCalendarReceiptStorage {
    private val map = ConcurrentHashMap<String, String>()

    override fun readAll(): Map<String, String> = map.toMap()

    override fun writeEntry(
        key: String,
        value: String?,
    ): Boolean {
        if (value == null) map.remove(key) else map[key] = value
        return true
    }
}

internal class SharedPrefsLocalCalendarReceiptStorage(
    context: Context,
    accountKey: String,
    feature: String = "phone_calendar_receipts",
) : LocalCalendarReceiptStorage {
    override val syncLock: Any = sharedLocks.computeIfAbsent(accountKey) { Any() }
    private val prefs = context.applicationContext.accountPreferences(feature, accountKey)

    // A damaged receipt represents an unknown outcome. Losing its key would authorize a duplicate write.
    override fun readAll(): Map<String, String> = prefs.all.mapValues { (_, value) -> value as? String ?: "" }

    override fun writeEntry(
        key: String,
        value: String?,
    ): Boolean = prefs.commitOrRestore(mapOf(key to value))

    private companion object {
        val sharedLocks = ConcurrentHashMap<String, Any>()
    }
}

/**
 * Durable receipt ledger surviving app backgrounding and process restarts (#1280).
 *
 * Persists only keyed digests and non-sensitive structural receipt fields (never event titles,
 * notes, or locations). Corrupt entries or pre-restart `in_flight` rows fail closed as
 * `outcome_unknown` so restarts never silently duplicate calendar writes. Only `completed`
 * entries are pruned at [maxEntries]; if all slots are `in_flight` or `unknown`, new claims
 * fail closed rather than silently dropping unresolved receipts or growing unboundedly.
 */
internal class DurableLocalCalendarIdempotencyLedger(
    private val storage: LocalCalendarReceiptStorage,
    private val maxEntries: Int = LocalCalendarBridgeProtocol.MAX_RECEIPT_ENTRIES,
    private val compactReceipt: ((LocalCalendarResponse) -> JSONObject)? = null,
    private val onPersistFailure: (String) -> Unit = {},
) : LocalCalendarIdempotencyLedger {
    private fun entryKey(scopedKey: String): String = "r:${phoneTextDigest(scopedKey)}"

    private fun minimalReceiptJson(response: LocalCalendarResponse): JSONObject {
        val src = response.body
        val out = JSONObject()
        val scalarFields =
            listOf(
                "channel",
                "reminder_owner",
                "created",
                "updated",
                "deleted",
                "silent",
                "applied_scope",
                "event_id",
                "delivery_status",
            )
        for (field in scalarFields) {
            if (src.has(field) && !src.isNull(field)) out.put(field, src.get(field))
        }
        src.optJSONObject("event")?.let { ev ->
            if (!out.has("event_id") && ev.has("id")) out.put("event_id", ev.get("id"))
            if (ev.has("calendar_id")) out.put("calendar_id", ev.get("calendar_id"))
        }
        if (src.has("calendar_id") && !out.has("calendar_id")) out.put("calendar_id", src.get("calendar_id"))
        for (listField in listOf("active_alert_times", "planned_alert_times", "silenced_alert_times", "removed_alert_times")) {
            src.optJSONArray(listField)?.let { out.put(listField, JSONArray(it.toString())) }
        }
        return out
    }

    private fun pruneCompletedIfNeeded(keepKey: String) {
        val all = storage.readAll()
        if (all.size < maxEntries) return
        val completed =
            all.entries
                .filter { it.key != keepKey }
                .mapNotNull { (k, raw) ->
                    runCatching {
                        val obj = JSONObject(raw)
                        if (obj.optString("state") == "completed") k to obj.optLong("ts", 0L) else null
                    }.getOrNull()
                }.sortedBy { it.second }
        val excess = all.size - maxEntries + 1
        var removed = 0
        completed.take(maxOf(0, excess)).forEach { (k, _) ->
            if (storage.writeEntry(k, null)) removed++ else onPersistFailure("prune")
        }
        check(all.size - removed < maxEntries) { "Calendar receipt storage is full" }
    }

    override fun claimOrGet(
        scopedKey: String,
        nowWallMs: Long,
    ): LocalCalendarClaimResult =
        synchronized(storage.syncLock) {
            val key = entryKey(scopedKey)
            val raw = storage.readAll()[key]
            if (raw != null) {
                val parsed = runCatching { JSONObject(raw) }.getOrNull()
                return@synchronized when (parsed?.optString("state")) {
                    "completed" -> {
                        val status = parsed.optInt("status", 200)
                        val body = parsed.optJSONObject("body")
                        if (body != null) {
                            LocalCalendarClaimResult.Replay(LocalCalendarResponse(status, body))
                        } else {
                            LocalCalendarClaimResult.PreviousUnknown(
                                "outcome_unknown",
                                "The write outcome could not be confirmed.",
                            )
                        }
                    }
                    "in_flight" -> LocalCalendarClaimResult.AlreadyInFlight
                    "unknown" ->
                        LocalCalendarClaimResult.PreviousUnknown(
                            parsed.optString("code", "outcome_unknown"),
                            parsed.optString("message", "The write outcome could not be confirmed."),
                        )
                    else ->
                        LocalCalendarClaimResult.PreviousUnknown(
                            "outcome_unknown",
                            "The write outcome could not be confirmed.",
                        )
                }
            }
            pruneCompletedIfNeeded(key)
            val row = JSONObject().put("state", "in_flight").put("ts", nowWallMs).toString()
            check(storage.writeEntry(key, row)) { "Failed to persist calendar receipt" }
            LocalCalendarClaimResult.Claimed
        }

    override fun complete(
        scopedKey: String,
        response: LocalCalendarResponse,
        nowWallMs: Long,
    ) {
        synchronized(storage.syncLock) {
            val row =
                JSONObject()
                    .put("state", "completed")
                    .put("status", response.status)
                    .put("body", compactReceipt?.invoke(response) ?: minimalReceiptJson(response))
                    .put("ts", nowWallMs)
                    .toString()
            if (!storage.writeEntry(entryKey(scopedKey), row)) onPersistFailure("complete")
        }
    }

    override fun recordUnknown(
        scopedKey: String,
        code: String,
        message: String,
        nowWallMs: Long,
    ) {
        synchronized(storage.syncLock) {
            val row =
                JSONObject()
                    .put("state", "unknown")
                    .put("code", code)
                    .put("message", message)
                    .put("ts", nowWallMs)
                    .toString()
            if (!storage.writeEntry(entryKey(scopedKey), row)) onPersistFailure("record_unknown")
        }
    }

    override fun abortBeforeCommit(scopedKey: String) {
        synchronized(storage.syncLock) {
            val key = entryKey(scopedKey)
            val raw = storage.readAll()[key] ?: return@synchronized
            val state = runCatching { JSONObject(raw).optString("state") }.getOrNull()
            if (state == "in_flight" && !storage.writeEntry(key, null)) {
                onPersistFailure("abort")
            }
        }
    }
}

/**
 * Policy seam backed by [MobileGrantPolicyEngine] and [MobileGrantStore] so Stage 4 shares one
 * grant system across connector and `LOCAL_CALENDAR_BRIDGE` without duplicating grant storage.
 */
internal interface CalendarGrantEvaluator {
    fun evaluate(request: MobileActionAccessRequest): MobileGrantDecision

    fun isRetired(subject: MobileGrantSubject): Boolean

    fun activeCalendarGrants(
        subject: MobileGrantSubject,
        nowWallMs: Long,
    ): List<MobileCapabilityGrant>

    fun consumeOnceGrant(
        subject: MobileGrantSubject,
        grantId: String,
        nowWallMs: Long,
    ): Boolean
}

internal class MobileGrantPolicyEvaluator(
    private val grantStore: MobileGrantStore,
    private val policyEngine: MobileGrantPolicyEngine,
) : CalendarGrantEvaluator {
    override fun evaluate(request: MobileActionAccessRequest): MobileGrantDecision =
        policyEngine.evaluate(request, localCalendarHandlerEnabled = true)

    override fun isRetired(subject: MobileGrantSubject): Boolean = grantStore.isRetired(subject)

    override fun activeCalendarGrants(
        subject: MobileGrantSubject,
        nowWallMs: Long,
    ): List<MobileCapabilityGrant> =
        grantStore
            .activeGrantsFor(subject, nowWallMs)
            .filter { it.capability == MobileCapability.CALENDAR && it.isPermittingAt(nowWallMs, localCalendarHandlerEnabled = true) }

    override fun consumeOnceGrant(
        subject: MobileGrantSubject,
        grantId: String,
        nowWallMs: Long,
    ): Boolean = grantStore.consumeOnceGrant(subject, grantId, nowWallMs, localCalendarHandlerEnabled = true)
}

/**
 * Optional recurrence-splitting extension wired in Stage 4 to `b4cdd815`'s
 * `CalendarRecurrenceScope` (`SINGLE_INSTANCE` / `THIS_AND_FOLLOWING` / `ALL_EVENTS`).
 * Without it, `THIS_ONLY` / `FOLLOWING` fail closed with `501 unsupported_recurrence_scope`.
 */
internal interface LocalCalendarRecurringBackend {
    fun updateRecurringEvent(
        input: MobileCalendarUpdateInput,
        scope: LocalCalendarRecurrenceScope,
        instanceStart: Instant?,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): MobileCalendarEventRecord

    fun deleteRecurringEvent(
        eventId: String,
        scope: LocalCalendarRecurrenceScope,
        instanceStart: Instant?,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): Boolean
}

internal data class LocalCalendarConfirmationRequest(
    val id: String,
    val ownership: LocalCalendarOwnership,
    val operation: MobileOperationType,
    val action: String,
    val review: MobileActionReview,
    val requireConfirmation: MobileGrantDecision.RequireConfirmation,
)

internal data class LocalCalendarConfirmationResult(
    val approved: Boolean,
    val selectedCalendarId: String? = null,
    val reasonCode: String? = null,
)

internal interface LocalCalendarConfirmer {
    suspend fun confirm(
        request: LocalCalendarConfirmationRequest,
        isCancelled: () -> Boolean,
    ): LocalCalendarConfirmationResult
}

/**
 * Process-local rendezvous connecting [PhoneCalendarTaskHandler] to the active foreground
 * [MobileForegroundActionConfirmDialog] host (even for calendar-only users with no CONNECTOR_V2
 * pairing). Serializes concurrent prompts so dialogs never overwrite each other.
 */
internal data class LocalCalendarDiffSpec(
    val action: String,
    val ownership: LocalCalendarOwnership,
    val existing: MobileCalendarEventRecord? = null,
    val title: String? = null,
    val start: Instant? = null,
    val end: Instant? = null,
    val zone: ZoneId? = null,
    val explicitTimezoneChange: ZoneId? = null,
    val allDay: Boolean? = null,
    val location: String? = null,
    val clearLocation: Boolean = false,
    val notes: String? = null,
    val clearNotes: Boolean = false,
    val rrule: String? = null,
    val clearRrule: Boolean = false,
    val reminderMinutes: List<Int>? = null,
    val recurrenceScope: LocalCalendarRecurrenceScope? = null,
    val sourceCalendar: MobileCalendarInfo? = null,
    val destinationCalendar: MobileCalendarInfo? = null,
    val allWritableCalendars: List<MobileCalendarInfo> = emptyList(),
    val query: String? = null,
)

private fun shortContextId(raw: String): String =
    raw
        .trim()
        .take(12)
        .ifBlank { "未命名" }

private fun snippetZh(raw: String): String {
    val clean =
        raw
            .trim()
            .replace("\n", " ")
    return if (clean.length > 40) clean.take(40) + "…" else clean
}

internal fun formatRecurrenceScopeZh(scope: LocalCalendarRecurrenceScope): String =
    when (scope) {
        LocalCalendarRecurrenceScope.THIS_ONLY -> "仅此一次"
        LocalCalendarRecurrenceScope.FOLLOWING -> "此日程及后续"
        LocalCalendarRecurrenceScope.ALL -> "整个重复系列"
    }

internal fun formatRruleZh(rrule: String): String {
    val parts =
        rrule
            .trim()
            .removePrefix("RRULE:")
            .split(';')
            .mapNotNull { segment ->
                val idx = segment.indexOf('=')
                if (idx <= 0) null else segment.substring(0, idx).uppercase() to segment.substring(idx + 1).uppercase()
            }.toMap()
    val interval = parts["INTERVAL"]?.toIntOrNull()?.takeIf { it > 1 } ?: 1
    val freqUnit =
        when (parts["FREQ"]) {
            "DAILY" -> if (interval == 1) "每天" else "每 $interval 天"
            "WEEKLY" -> if (interval == 1) "每周" else "每 $interval 周"
            "MONTHLY" -> if (interval == 1) "每月" else "每 $interval 个月"
            "YEARLY" -> if (interval == 1) "每年" else "每 $interval 年"
            else -> return "自定义重复"
        }
    val dayMap =
        mapOf(
            "MO" to "周一",
            "TU" to "周二",
            "WE" to "周三",
            "TH" to "周四",
            "FR" to "周五",
            "SA" to "周六",
            "SU" to "周日",
        )
    val byDay =
        parts["BYDAY"]
            ?.split(',')
            ?.mapNotNull { dayMap[it.trim()] }
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString("、")
    val count = parts["COUNT"]?.toIntOrNull()?.let { "共 $it 次" }
    val until =
        parts["UNTIL"]
            ?.takeIf { it.length >= 8 && it.take(8).all { ch -> ch in '0'..'9' } }
            ?.let { "至 ${it.substring(0, 4)}-${it.substring(4, 6)}-${it.substring(6, 8)}" }
    return listOfNotNull(freqUnit, byDay, count, until).joinToString("，")
}

internal fun formatRemindersZh(
    minutes: List<Int>,
    isCreate: Boolean,
): String {
    val clean =
        minutes
            .filter { it >= 0 }
            .distinct()
            .sorted()
    if (clean.isEmpty()) return if (isCreate) "不设置提醒" else "取消提醒"
    val labels =
        clean.map { m ->
            when {
                m == 0 -> "开始时"
                m % 1440 == 0 -> "提前 ${m / 1440} 天"
                m % 60 == 0 -> "提前 ${m / 60} 小时"
                else -> "提前 $m 分钟"
            }
        }
    return labels.joinToString("、") + "提醒"
}

private fun formatCalendarLabelZh(
    info: MobileCalendarInfo?,
    allWritable: List<MobileCalendarInfo>,
): String {
    if (info == null) return "未命名日历"
    return formatCalendarTargetDisplayLabelZh(info, allWritable)
}

/**
 * Single unified plain-Chinese review builder shared by `create`, `reschedule`, `update`,
 * and `delete` confirmations so the dialog always reflects the final resolved payload diff.
 */
internal fun buildCalendarConfirmationSummary(
    spec: LocalCalendarDiffSpec,
    includeSingleTargetCalendar: Boolean = true,
): String {
    val fmt: (Instant, ZoneId) -> String = { instant, zone ->
        LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(instant.atZone(zone))
    }
    val sessionLine = "会话：${shortContextId(spec.ownership.sessionId)} · 请求：${shortContextId(spec.ownership.callId)}"
    val lines = mutableListOf(sessionLine)
    val ev = spec.existing
    if (spec.action == "create" || ev == null) {
        val zone = spec.zone ?: ZoneOffset.UTC
        spec.title?.let { lines.add("标题：$it") }
        if (spec.start != null && spec.end != null) {
            val allDayTag = if (spec.allDay == true) "（全天）" else ""
            lines.add("时间：${fmt(spec.start, zone)} 至 ${fmt(spec.end, zone)}$allDayTag")
        }
        spec.location?.takeIf(String::isNotBlank)?.let { lines.add("地点：$it") }
        spec.notes?.takeIf(String::isNotBlank)?.let { lines.add("备注：${snippetZh(it)}") }
        spec.rrule?.takeIf(String::isNotBlank)?.let { lines.add("重复：${formatRruleZh(it)}") }
        spec.reminderMinutes?.let { lines.add("提醒：${formatRemindersZh(it, isCreate = true)}") }
        if (includeSingleTargetCalendar && spec.destinationCalendar != null) {
            lines.add("目标日历：${formatCalendarLabelZh(spec.destinationCalendar, spec.allWritableCalendars)}")
            lines.add(formatCalendarSyncConsequenceZh(spec.destinationCalendar.accountName, spec.destinationCalendar.accountType))
        }
        return lines.joinToString("\n")
    }
    val oldZone =
        ev.timezone.trim().let {
            if (it.equals("Z", ignoreCase = true) || it == "+00:00" || it == "-00:00") {
                ZoneId.of("UTC")
            } else {
                runCatching { ZoneId.of(it) }.getOrDefault(ZoneId.of("UTC"))
            }
        }
    val oldTimezoneId = oldZone.toCalendarProviderTimezoneId()
    val oldRange = "${fmt(ev.start, oldZone)} 至 ${fmt(ev.end, oldZone)}"
    val sourceLabel = formatCalendarLabelZh(spec.sourceCalendar, spec.allWritableCalendars)
    lines.add("日程：${ev.title}")
    lines.add("当前时间：$oldRange")
    lines.add("当前日历：$sourceLabel")
    if (spec.action == "delete") {
        spec.recurrenceScope?.let { lines.add("适用范围：${formatRecurrenceScopeZh(it)}") }
        lines.add("删除后系统日历提醒将一并取消。")
        return lines.joinToString("\n")
    }
    val newZone = spec.explicitTimezoneChange ?: oldZone
    val finalStart = spec.start ?: ev.start
    val finalEnd = spec.end ?: ev.end
    val newTitle = spec.title
    if (newTitle != null && newTitle != ev.title) {
        lines.add("标题：${ev.title} → $newTitle")
    }
    val changedTzId =
        spec.explicitTimezoneChange
            ?.toCalendarProviderTimezoneId()
            ?.takeIf { it != oldTimezoneId }
    if (finalStart != ev.start || finalEnd != ev.end || changedTzId != null) {
        lines.add("时间：$oldRange → ${fmt(finalStart, newZone)} 至 ${fmt(finalEnd, newZone)}")
    }
    if (spec.allDay != null && spec.allDay != ev.allDay) {
        val beforeAllDay = if (ev.allDay) "是" else "否"
        val afterAllDay = if (spec.allDay) "是" else "否"
        lines.add("全天：$beforeAllDay → $afterAllDay")
    }
    if (changedTzId != null) {
        lines.add("时区：$oldTimezoneId → $changedTzId")
    }
    when {
        spec.clearLocation && !ev.location.isNullOrBlank() ->
            lines.add("地点：${ev.location} → 无（清除）")
        spec.location != null && spec.location != ev.location ->
            lines.add("地点：${ev.location.orEmpty().ifBlank { "无" }} → ${spec.location}")
    }
    when {
        spec.clearNotes && !ev.notes.isNullOrBlank() ->
            lines.add("备注：${snippetZh(ev.notes)} → 无（清除）")
        spec.notes != null && spec.notes != ev.notes -> {
            val oldNote =
                ev.notes
                    ?.takeIf(String::isNotBlank)
                    ?.let(::snippetZh)
                    ?: "无"
            lines.add("备注：$oldNote → ${snippetZh(spec.notes)}")
        }
    }
    when {
        spec.clearRrule && !ev.rrule.isNullOrBlank() ->
            lines.add("重复：${formatRruleZh(ev.rrule)} → 不重复（清除）")
        spec.rrule != null && spec.rrule != ev.rrule -> {
            val oldRepeat =
                ev.rrule
                    ?.takeIf(String::isNotBlank)
                    ?.let(::formatRruleZh)
                    ?: "不重复"
            lines.add("重复：$oldRepeat → ${formatRruleZh(spec.rrule)}")
        }
    }
    if (spec.reminderMinutes != null) {
        val oldRem =
            ev.reminderMinutes
                .filter { it >= 0 }
                .distinct()
                .sorted()
        val newRem =
            spec.reminderMinutes
                .filter { it >= 0 }
                .distinct()
                .sorted()
        if (oldRem != newRem) {
            lines.add("提醒：${formatRemindersZh(oldRem, isCreate = false)} → ${formatRemindersZh(newRem, isCreate = false)}")
        }
    }
    val dest = spec.destinationCalendar
    if (dest != null && dest.id != ev.calendarId) {
        val destLabel = formatCalendarLabelZh(dest, spec.allWritableCalendars)
        lines.add("日历：$sourceLabel → $destLabel")
        lines.add(formatCalendarSyncConsequenceZh(dest.accountName, dest.accountType))
    } else if (includeSingleTargetCalendar && spec.sourceCalendar != null) {
        lines.add(formatCalendarSyncConsequenceZh(spec.sourceCalendar.accountName, spec.sourceCalendar.accountType))
    }
    spec.recurrenceScope?.let { lines.add("适用范围：${formatRecurrenceScopeZh(it)}") }
    return lines.joinToString("\n")
}

internal object LocalCalendarConfirmationHub : LocalCalendarConfirmer {
    private class HostEntry(
        val accountIdentity: String,
        val profile: String,
        val isActive: () -> Boolean,
        val activeSessionIdProvider: () -> String?,
        val presenter: suspend (LocalCalendarConfirmationRequest, () -> Boolean) -> LocalCalendarConfirmationResult,
    )

    private val hosts = CopyOnWriteArrayList<HostEntry>()
    private val promptMutex = Mutex()

    fun registerHost(
        accountIdentity: String,
        profile: String,
        isActive: () -> Boolean,
        activeSessionIdProvider: () -> String? = { null },
        presenter: suspend (LocalCalendarConfirmationRequest, () -> Boolean) -> LocalCalendarConfirmationResult,
    ): AutoCloseable {
        val entry = HostEntry(accountIdentity, profile, isActive, activeSessionIdProvider, presenter)
        hosts.add(entry)
        return AutoCloseable { hosts.remove(entry) }
    }

    override suspend fun confirm(
        request: LocalCalendarConfirmationRequest,
        isCancelled: () -> Boolean,
    ): LocalCalendarConfirmationResult {
        if (!request.ownership.inForeground || !request.ownership.screenUnlocked) {
            return LocalCalendarConfirmationResult(approved = false, reasonCode = "confirmation_unavailable")
        }
        val requiredSessionId = request.ownership.sessionId
        return promptMutex.withLock {
            if (isCancelled()) {
                return@withLock LocalCalendarConfirmationResult(approved = false, reasonCode = "cancelled")
            }
            val host =
                hosts.lastOrNull {
                    it.accountIdentity == request.ownership.subject.accountIdentity &&
                        it.profile == request.ownership.subject.botProfile &&
                        it.isActive() &&
                        (requiredSessionId.isBlank() || it.activeSessionIdProvider() == requiredSessionId)
                } ?: return@withLock LocalCalendarConfirmationResult(approved = false, reasonCode = "confirmation_unavailable")
            host.presenter(request, isCancelled)
        }
    }
}

internal class LocalCalendarTaskException(
    val status: Int,
    val code: String,
    override val message: String,
    val candidates: List<MobileCalendarEventRecord> = emptyList(),
) : RuntimeException(message)

/**
 * Task-bound `phone_calendar` handler for `PhoneBridge` (`plugin.request`).
 *
 * Delegates storage/reminders directly to [CalendarProviderBackend] / [MobileCalendarExecutor]
 * (where `b4cdd815`'s `AndroidCalendarProviderBackend` modifies only `Reminders.METHOD_ALERT`
 * rows and preserves non-alert reminders) and delegates authorization directly to
 * [MobileGrantPolicyEngine] / [MobileGrantStore].
 */
internal class PhoneCalendarTaskHandler(
    private val backend: CalendarProviderBackend,
    private val grantEvaluator: CalendarGrantEvaluator,
    private val executor: MobileCalendarExecutor = MobileCalendarExecutor(backend),
    private val recurringBackend: LocalCalendarRecurringBackend? = null,
    private val ledger: LocalCalendarIdempotencyLedger = InMemoryLocalCalendarIdempotencyLedger(),
    private val activeScopeCheck: (LocalCalendarOwnership) -> Boolean = { true },
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
    private val confirmer: LocalCalendarConfirmer? = null,
    private val confirmationTimeoutMs: Long = DEFAULT_PHONE_PROMPT_TIMEOUT_MILLIS,
) {
    constructor(
        backend: CalendarProviderBackend,
        grantStore: MobileGrantStore,
        policyEngine: MobileGrantPolicyEngine,
        executor: MobileCalendarExecutor = MobileCalendarExecutor(backend),
        recurringBackend: LocalCalendarRecurringBackend? = null,
        ledger: LocalCalendarIdempotencyLedger = InMemoryLocalCalendarIdempotencyLedger(),
        activeScopeCheck: (LocalCalendarOwnership) -> Boolean = { true },
        wallClock: () -> Long = System::currentTimeMillis,
        zoneProvider: () -> ZoneId = ZoneId::systemDefault,
        confirmer: LocalCalendarConfirmer? = null,
        confirmationTimeoutMs: Long = DEFAULT_PHONE_PROMPT_TIMEOUT_MILLIS,
    ) : this(
        backend = backend,
        grantEvaluator = MobileGrantPolicyEvaluator(grantStore, policyEngine),
        executor = executor,
        recurringBackend = recurringBackend,
        ledger = ledger,
        activeScopeCheck = activeScopeCheck,
        wallClock = wallClock,
        zoneProvider = zoneProvider,
        confirmer = confirmer,
        confirmationTimeoutMs = confirmationTimeoutMs,
    )

    private data class ParsedTimestamp(
        val instant: Instant,
        val offset: ZoneOffset,
    )

    private data class ApprovedConfirmation(
        val grantId: String,
        val selectedCalendarId: String? = null,
    )

    private data class AuthorizedGrant(
        val grant: MobileCapabilityGrant,
        val approval: ApprovedConfirmation? = null,
    )

    private data class ResolvedTarget(
        val event: MobileCalendarEventRecord,
        val grant: MobileCapabilityGrant,
        val scope: LocalCalendarRecurrenceScope?,
        val instanceStart: Instant?,
        val appliedScope: String,
        val approval: ApprovedConfirmation? = null,
    )

    fun handle(
        ownership: LocalCalendarOwnership,
        requestJson: JSONObject,
        isCancelled: () -> Boolean = { false },
    ): LocalCalendarResponse = runBlocking { handleSuspending(ownership, requestJson, isCancelled) }

    suspend fun handleSuspending(
        ownership: LocalCalendarOwnership,
        requestJson: JSONObject,
        isCancelled: () -> Boolean = { false },
    ): LocalCalendarResponse {
        val preflightError = validateOwnership(ownership)
        if (preflightError != null) return preflightError
        if (isCancelled()) {
            return errorResponse(409, "cancelled", "Calendar request cancelled.", ownership)
        }
        val action =
            try {
                val parsedAction =
                    if (requestJson.has("action") && !requestJson.isNull("action")) {
                        (requestJson.opt("action") as? String)?.trim()?.takeIf { it in LocalCalendarBridgeProtocol.VALID_ACTIONS }
                    } else {
                        null
                    }
                validateEnvelopeKeys(requestJson, parsedAction)
                requireString(requestJson, "action", 32).also {
                    if (it !in LocalCalendarBridgeProtocol.VALID_ACTIONS) {
                        throw LocalCalendarTaskException(400, "invalid_request", "Unsupported calendar action.")
                    }
                    validateActionKeys(requestJson, it)
                }
            } catch (err: LocalCalendarTaskException) {
                return errorResponse(err.status, err.code, err.message, ownership, err.candidates)
            }

        val isMutating = action in LocalCalendarBridgeProtocol.MUTATING_ACTIONS
        val scopedKey = ownership.scopedIdempotencyKey()
        val nowWallMs = wallClock()
        if (isMutating) {
            val claim =
                try {
                    ledger.claimOrGet(scopedKey, nowWallMs)
                } catch (_: Exception) {
                    return errorResponse(500, "bridge_error", "Calendar receipt storage unavailable.", ownership)
                }
            when (claim) {
                LocalCalendarClaimResult.Claimed -> Unit
                is LocalCalendarClaimResult.Replay -> {
                    val replayedBody = JSONObject(claim.response.body.toString()).put("replayed", true)
                    return LocalCalendarResponse(claim.response.status, replayedBody)
                }
                LocalCalendarClaimResult.AlreadyInFlight ->
                    return outcomeUnknownResponse(
                        ownership,
                        "A matching calendar request is already in flight.",
                    )
                is LocalCalendarClaimResult.PreviousUnknown ->
                    return outcomeUnknownResponse(ownership, claim.message)
            }
        }

        val commitAttempted = AtomicBoolean(false)
        val committed = AtomicBoolean(false)
        val onceConsumed = AtomicBoolean(false)
        return try {
            val result =
                when (action) {
                    "list_calendars" -> handleListCalendars(ownership, isCancelled, onceConsumed)
                    "list" -> handleList(ownership, requestJson, isCancelled, onceConsumed)
                    "find" -> handleFind(ownership, requestJson, isCancelled, onceConsumed)
                    "create" -> handleCreate(ownership, requestJson, isCancelled, commitAttempted, committed, onceConsumed)
                    "reschedule" -> handleReschedule(ownership, requestJson, isCancelled, commitAttempted, committed, onceConsumed)
                    "update" -> handleUpdate(ownership, requestJson, isCancelled, commitAttempted, committed, onceConsumed)
                    "delete" -> handleDelete(ownership, requestJson, isCancelled, commitAttempted, committed, onceConsumed)
                    else -> throw LocalCalendarTaskException(400, "invalid_request", "Unsupported calendar action.")
                }
            result
                .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
                .put("reminder_owner", LocalCalendarBridgeProtocol.REMINDER_OWNER)
                .put("call_id", ownership.callId)
                .put("idempotency_key", ownership.idempotencyKey)
                .put("replayed", false)
            val response =
                LocalCalendarResponse(
                    status = 200,
                    body = result,
                    committed = committed.get(),
                    onceConsumedBySelf = onceConsumed.get(),
                )
            if (isMutating) ledger.complete(scopedKey, response, wallClock())
            response
        } catch (err: LocalCalendarTaskException) {
            if (isMutating) {
                if (commitAttempted.get()) {
                    val unknownMsg = "The write outcome could not be confirmed."
                    ledger.recordUnknown(scopedKey, "outcome_unknown", unknownMsg, wallClock())
                    return outcomeUnknownResponse(ownership, unknownMsg, onceConsumedBySelf = onceConsumed.get())
                }
                ledger.abortBeforeCommit(scopedKey)
            }
            errorResponse(err.status, err.code, err.message, ownership, err.candidates, onceConsumedBySelf = onceConsumed.get())
        } catch (_: UnsupportedOperationException) {
            if (isMutating) {
                if (commitAttempted.get()) {
                    val unknownMsg = "The write outcome could not be confirmed."
                    ledger.recordUnknown(scopedKey, "outcome_unknown", unknownMsg, wallClock())
                    return outcomeUnknownResponse(ownership, unknownMsg, onceConsumedBySelf = onceConsumed.get())
                }
                ledger.abortBeforeCommit(scopedKey)
            }
            errorResponse(
                501,
                "unsupported_recurrence_scope",
                "Requested recurrence scope is not supported without modifying the master series.",
                ownership,
                onceConsumedBySelf = onceConsumed.get(),
            )
        } catch (_: IllegalArgumentException) {
            if (isMutating) {
                if (commitAttempted.get()) {
                    val unknownMsg = "The write outcome could not be confirmed."
                    ledger.recordUnknown(scopedKey, "outcome_unknown", unknownMsg, wallClock())
                    return outcomeUnknownResponse(ownership, unknownMsg, onceConsumedBySelf = onceConsumed.get())
                }
                ledger.abortBeforeCommit(scopedKey)
            }
            errorResponse(400, "invalid_request", "Invalid calendar request.", ownership, onceConsumedBySelf = onceConsumed.get())
        } catch (_: IllegalStateException) {
            if (isMutating) {
                if (commitAttempted.get()) {
                    val unknownMsg = "The write outcome could not be confirmed."
                    ledger.recordUnknown(scopedKey, "outcome_unknown", unknownMsg, wallClock())
                    return outcomeUnknownResponse(ownership, unknownMsg, onceConsumedBySelf = onceConsumed.get())
                }
                ledger.abortBeforeCommit(scopedKey)
            }
            errorResponse(
                403,
                "authorization_required",
                "Calendar permission or authorization is unavailable.",
                ownership,
                onceConsumedBySelf = onceConsumed.get(),
            )
        } catch (_: Exception) {
            if (isMutating) {
                if (commitAttempted.get()) {
                    val unknownMsg = "The write outcome could not be confirmed."
                    ledger.recordUnknown(scopedKey, "outcome_unknown", unknownMsg, wallClock())
                    return outcomeUnknownResponse(ownership, unknownMsg, onceConsumedBySelf = onceConsumed.get())
                }
                ledger.abortBeforeCommit(scopedKey)
            }
            errorResponse(500, "bridge_error", "Calendar bridge failed.", ownership, onceConsumedBySelf = onceConsumed.get())
        }
    }

    private fun validateOwnership(ownership: LocalCalendarOwnership): LocalCalendarResponse? {
        if (ownership.channel != LocalCalendarBridgeProtocol.CHANNEL) {
            return errorResponse(403, "origin_forbidden", "Calendar request rejected.", ownership)
        }
        val ids = listOf(ownership.sessionId, ownership.taskId, ownership.callId, ownership.idempotencyKey)
        if (ids.any { it.isBlank() || it.length > LocalCalendarBridgeProtocol.MAX_ID_LEN || it.any(Char::isISOControl) }) {
            return errorResponse(403, "ownership_required", "Verified session, task, call, and idempotency IDs are required.", ownership)
        }
        return null
    }

    private suspend fun handleListCalendars(
        ownership: LocalCalendarOwnership,
        isCancelled: () -> Boolean,
        onceConsumed: AtomicBoolean,
    ): JSONObject {
        checkLive(ownership, isCancelled)
        if (!backend.hasReadPermission()) {
            throw LocalCalendarTaskException(403, "authorization_required", "Calendar read permission is not granted.")
        }
        val auth =
            authorizeWithInlineConfirm(
                ownership = ownership,
                operation = MobileOperationType.READ,
                action = "list_calendars",
                requestedCalendarIds = emptySet(),
                writableCalendarIds = null,
                detailLevel = CalendarDetailLevel.FULL_DETAILS,
                reviewTitle = "查看系统日历列表",
                reviewDetails = "允许 ${ownership.subject.botProfile} 查看已授权的日历名称与写入属性。",
                isCancelled = isCancelled,
            )
        val visible =
            executor
                .listCalendars(includeReadOnly = true)
                .filter { auth.grant.dataScope.allCalendars || it.id in auth.grant.dataScope.calendarIds }
        checkLive(ownership, isCancelled)
        consumeOnceIfNeeded(ownership, auth.grant, onceConsumed)
        return JSONObject().put("calendars", JSONArray(visible.map(::calendarInfoJson)))
    }

    private suspend fun handleList(
        ownership: LocalCalendarOwnership,
        json: JSONObject,
        isCancelled: () -> Boolean,
        onceConsumed: AtomicBoolean,
    ): JSONObject {
        val start = parseTimestamp(json, "start")
        val end = parseTimestamp(json, "end")
        if (!end.instant.isAfter(start.instant)) {
            throw LocalCalendarTaskException(400, "invalid_request", "end must be after start.")
        }
        val requestedIds = optionalCalendarIds(json)
        val query = optionalString(json, "query", LocalCalendarBridgeProtocol.MAX_QUERY_LEN, allowNewline = false)
        val limit = optionalLimit(json)
        val windowDays = Duration.between(start.instant, end.instant).toMillis() / 86_400_000.0
        val (effectiveIds, grant) =
            resolveReadableCalendarIds(
                ownership = ownership,
                requestedIds = requestedIds,
                windowDays = windowDays,
                action = "list",
                reviewTitle = "查看日程",
                reviewDetails =
                    buildString {
                        append("时间范围：${start.instant} 至 ${end.instant}")
                        if (query != null) append("\n关键词：$query")
                    },
                isCancelled = isCancelled,
            )
        val matches =
            backend
                .queryEvents(effectiveIds, start.instant, end.instant, zoneProvider())
                .filter { it.end.isAfter(start.instant) && it.start.isBefore(end.instant) }
                .filter { matchesQuery(it, query) }
                .sortedWith(compareBy<MobileCalendarEventRecord> { it.start }.thenBy { it.end }.thenBy { it.id })
        checkLive(ownership, isCancelled)
        consumeOnceIfNeeded(ownership, grant, onceConsumed)
        val bounded = if (limit != null) matches.take(limit) else matches
        return JSONObject()
            .put("events", JSONArray(bounded.map(::eventJson)))
            .put("count", bounded.size)
            .put("total", matches.size)
            .put("calendar_ids", JSONArray(effectiveIds.sorted()))
    }

    private suspend fun handleFind(
        ownership: LocalCalendarOwnership,
        json: JSONObject,
        isCancelled: () -> Boolean,
        onceConsumed: AtomicBoolean,
    ): JSONObject {
        val query = optionalString(json, "query", LocalCalendarBridgeProtocol.MAX_QUERY_LEN, allowNewline = false)
        val (start, end) = optionalRange(json, "start", "end")
        if (query == null && start == null) {
            throw LocalCalendarTaskException(400, "invalid_request", "find requires query or both start and end.")
        }
        val now = Instant.ofEpochMilli(wallClock())
        val searchStart = start?.instant ?: now.minus(Duration.ofDays(LocalCalendarBridgeProtocol.DEFAULT_FIND_WINDOW_DAYS))
        val searchEnd = end?.instant ?: now.plus(Duration.ofDays(LocalCalendarBridgeProtocol.DEFAULT_FIND_WINDOW_DAYS))
        val windowDays = Duration.between(searchStart, searchEnd).toMillis() / 86_400_000.0
        val requestedIds = optionalCalendarIds(json)
        val limit = optionalLimit(json)
        val (effectiveIds, grant) =
            resolveReadableCalendarIds(
                ownership = ownership,
                requestedIds = requestedIds,
                windowDays = windowDays,
                action = "find",
                reviewTitle = "查找日程",
                reviewDetails =
                    buildString {
                        if (query != null) append("关键词：$query\n")
                        append("时间范围：$searchStart 至 $searchEnd")
                    },
                isCancelled = isCancelled,
            )
        val matches =
            backend
                .queryEvents(effectiveIds, searchStart, searchEnd, zoneProvider())
                .filter { it.end.isAfter(searchStart) && it.start.isBefore(searchEnd) }
                .filter { matchesQuery(it, query) }
                .sortedWith(compareBy<MobileCalendarEventRecord> { it.start }.thenBy { it.end }.thenBy { it.id })
        checkLive(ownership, isCancelled)
        consumeOnceIfNeeded(ownership, grant, onceConsumed)
        val bounded = if (limit != null) matches.take(limit) else matches
        return JSONObject()
            .put("events", JSONArray(bounded.map(::eventJson)))
            .put("count", bounded.size)
            .put("total", matches.size)
            .put("search_window_start", searchStart.toString())
            .put("search_window_end", searchEnd.toString())
            .put("calendar_ids", JSONArray(effectiveIds.sorted()))
    }

    private suspend fun handleCreate(
        ownership: LocalCalendarOwnership,
        json: JSONObject,
        isCancelled: () -> Boolean,
        commitAttempted: AtomicBoolean,
        committed: AtomicBoolean,
        onceConsumed: AtomicBoolean,
    ): JSONObject {
        val title = requireString(json, "title", LocalCalendarBridgeProtocol.MAX_TITLE_LEN)
        val start = parseTimestamp(json, "start")
        val end = parseTimestamp(json, "end")
        if (!end.instant.isAfter(start.instant)) {
            throw LocalCalendarTaskException(400, "invalid_request", "end must be after start.")
        }
        val requestedCalId = optionalString(json, "calendar_id", 128, allowNewline = false)
        val explicitZone = optionalTimezone(json)
        val allDay = optionalBoolean(json, "all_day") ?: false
        val notes = optionalString(json, "notes", LocalCalendarBridgeProtocol.MAX_NOTES_LEN, allowNewline = true)
        val location =
            optionalString(json, "location", LocalCalendarBridgeProtocol.MAX_LOCATION_LEN, allowNewline = false)
        val rrule = optionalRrule(json)
        if (rrule != null && explicitZone == null) {
            throw LocalCalendarTaskException(400, "missing_timezone", "timezone is required for recurring events.")
        }
        val reminderMinutes = optionalReminderMinutes(json) ?: emptyList()
        val effectiveZone = explicitZone ?: ZoneId.of(start.offset.toCalendarProviderTimezoneId())
        checkLive(ownership, isCancelled)
        if (!backend.hasWritePermission()) {
            throw LocalCalendarTaskException(403, "authorization_required", "Calendar write permission is not granted.")
        }
        val realWritable = backend.listCalendars(includeReadOnly = false).filter { it.writable }
        val realWritableIds = realWritable.mapTo(hashSetOf()) { it.id }
        val requestedFields =
            buildSet {
                add("title")
                add("start")
                add("end")
                if (notes != null) add("notes")
                if (location != null) add("location")
                if (rrule != null) add("rrule")
                if (reminderMinutes.isNotEmpty()) add("reminder_minutes")
            }
        val auth: AuthorizedGrant
        val authorizedIds: Set<String>
        if (requestedCalId == null) {
            if (grantEvaluator.isRetired(ownership.subject) || !activeScopeCheck(ownership)) {
                throw LocalCalendarTaskException(403, "authorization_revoked", IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE)
            }
            val createGrants =
                grantEvaluator
                    .activeCalendarGrants(ownership.subject, wallClock())
                    .filter { grant ->
                        grant.duration != MobileGrantDuration.DENY &&
                            MobileOperationType.CREATE in grant.effectiveSupportedOperations(localCalendarHandlerEnabled = true) &&
                            grant.matchesTask(ownership.taskId, ownership.sessionId)
                    }
            if (createGrants.isEmpty()) {
                authorizeWithInlineConfirm(
                    ownership = ownership,
                    operation = MobileOperationType.CREATE,
                    action = "create",
                    requestedCalendarIds = emptySet(),
                    writableCalendarIds = realWritableIds,
                    requestedFields = requestedFields,
                    allowPrompt = false,
                    isCancelled = isCancelled,
                )
                throw LocalCalendarTaskException(403, "authorization_required", "Calendar authorization is unavailable.")
            }
            authorizedIds =
                createGrants.flatMapTo(hashSetOf()) { grant ->
                    if (grant.dataScope.allCalendars) {
                        realWritableIds
                    } else {
                        grant.dataScope.calendarIds.intersect(realWritableIds)
                    }
                }
            if (authorizedIds.isEmpty()) {
                throw LocalCalendarTaskException(403, "calendar_not_authorized", "No writable calendars are authorized.")
            }
            val candidateInfos = realWritable.filter { it.id in authorizedIds }
            val targetOptions = buildCalendarTargetOptions(candidateInfos, realWritable)
            val baseDetails =
                buildCalendarConfirmationSummary(
                    LocalCalendarDiffSpec(
                        action = "create",
                        ownership = ownership,
                        title = title,
                        start = start.instant,
                        end = end.instant,
                        zone = effectiveZone,
                        allDay = allDay,
                        location = location,
                        notes = notes,
                        rrule = rrule,
                        reminderMinutes = reminderMinutes,
                        destinationCalendar = candidateInfos.singleOrNull(),
                        allWritableCalendars = realWritable,
                    ),
                    includeSingleTargetCalendar = authorizedIds.size == 1,
                )
            if (authorizedIds.size > 1) {
                if (confirmer == null || !ownership.inForeground || !ownership.screenUnlocked) {
                    throw LocalCalendarTaskException(
                        403,
                        "confirmation_unavailable",
                        "Foreground confirmation is unavailable for this calendar request.",
                    )
                }
                val review =
                    MobileActionReview(
                        title = "新增日程",
                        details = baseDetails,
                        deadline = wallClock() + confirmationTimeoutMs,
                        reason = ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
                        calendarTargets = targetOptions,
                        preselectedCalendarId = reliableSinglePrimaryCalendar(candidateInfos)?.id,
                        baseDetailsWithoutTarget = baseDetails,
                    )
                val firstGrant = createGrants.first()
                val prompt =
                    LocalCalendarConfirmationRequest(
                        id = "${ownership.callId}:${ownership.idempotencyKey}",
                        ownership = ownership,
                        operation = MobileOperationType.CREATE,
                        action = "phone_calendar.create",
                        review = review,
                        requireConfirmation =
                            MobileGrantDecision.RequireConfirmation(
                                ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
                                firstGrant,
                                "已授权多个可写日历，请选择目标日历。",
                                review,
                            ),
                    )
                val answer =
                    withTimeoutOrNull(confirmationTimeoutMs) {
                        confirmer.confirm(prompt, isCancelled)
                    } ?: throw LocalCalendarTaskException(409, "confirmation_timeout", "Calendar confirmation timed out.")
                if (!answer.approved) {
                    val code =
                        when {
                            isCancelled() -> "cancelled"
                            answer.reasonCode == "confirmation_unavailable" -> "confirmation_unavailable"
                            answer.reasonCode == "cancelled" -> "cancelled"
                            else -> "user_cancelled"
                        }
                    val message =
                        when (code) {
                            "cancelled" -> "Calendar request cancelled."
                            "confirmation_unavailable" -> "Foreground confirmation is unavailable for this calendar request."
                            else -> "Calendar action was cancelled by the user."
                        }
                    throw LocalCalendarTaskException(if (code == "cancelled") 409 else 403, code, message)
                }
                checkLive(ownership, isCancelled)
                val pickedCalId = answer.selectedCalendarId
                if (pickedCalId == null || pickedCalId !in authorizedIds) {
                    throw LocalCalendarTaskException(403, "calendar_not_authorized", "Selected calendar is not authorized.")
                }
                val matchingGrant =
                    createGrants.firstOrNull { it.dataScope.allCalendars || pickedCalId in it.dataScope.calendarIds }
                        ?: throw LocalCalendarTaskException(403, "authorization_revoked", IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE)
                val approval = ApprovedConfirmation(grantId = matchingGrant.grantId, selectedCalendarId = pickedCalId)
                val rechecked =
                    requireAuthorizedAfterDecision(
                        ownership = ownership,
                        operation = MobileOperationType.CREATE,
                        action = "create",
                        requestedCalendarIds = setOf(pickedCalId),
                        writableCalendarIds = realWritableIds,
                        requestedFields = requestedFields,
                        approved = approval,
                    )
                auth = AuthorizedGrant(rechecked, approval)
            } else {
                val singleCalId = authorizedIds.single()
                auth =
                    authorizeWithInlineConfirm(
                        ownership = ownership,
                        operation = MobileOperationType.CREATE,
                        action = "create",
                        requestedCalendarIds = setOf(singleCalId),
                        writableCalendarIds = realWritableIds,
                        requestedFields = requestedFields,
                        reviewTitle = "新增日程",
                        reviewDetails =
                            "$baseDetails\n目标日历：${targetOptions.single().displayLabel}\n" +
                                targetOptions.single().syncConsequence,
                        calendarTargets = targetOptions,
                        preselectedCalendarId = singleCalId,
                        isCancelled = isCancelled,
                    )
            }
        } else {
            val preAuth =
                authorizeWithInlineConfirm(
                    ownership = ownership,
                    operation = MobileOperationType.CREATE,
                    action = "create",
                    requestedCalendarIds = setOf(requestedCalId),
                    writableCalendarIds = realWritableIds,
                    requestedFields = requestedFields,
                    allowPrompt = false,
                    isCancelled = isCancelled,
                )
            authorizedIds =
                if (preAuth.grant.dataScope.allCalendars) {
                    realWritableIds
                } else {
                    preAuth.grant.dataScope.calendarIds
                        .intersect(realWritableIds)
                }
            if (requestedCalId !in authorizedIds) {
                throw LocalCalendarTaskException(403, "calendar_not_authorized", "Requested calendar is not authorized for writing.")
            }
            val candidateInfos = realWritable.filter { it.id == requestedCalId }
            val targetOptions = buildCalendarTargetOptions(candidateInfos, realWritable)
            val baseDetails =
                buildCalendarConfirmationSummary(
                    LocalCalendarDiffSpec(
                        action = "create",
                        ownership = ownership,
                        title = title,
                        start = start.instant,
                        end = end.instant,
                        zone = effectiveZone,
                        allDay = allDay,
                        location = location,
                        notes = notes,
                        rrule = rrule,
                        reminderMinutes = reminderMinutes,
                        destinationCalendar = candidateInfos.singleOrNull(),
                        allWritableCalendars = realWritable,
                    ),
                    includeSingleTargetCalendar = true,
                )
            auth =
                authorizeWithInlineConfirm(
                    ownership = ownership,
                    operation = MobileOperationType.CREATE,
                    action = "create",
                    requestedCalendarIds = setOf(requestedCalId),
                    writableCalendarIds = realWritableIds,
                    requestedFields = requestedFields,
                    reviewTitle = "新增日程",
                    reviewDetails = baseDetails,
                    calendarTargets = targetOptions,
                    preselectedCalendarId = requestedCalId,
                    isCancelled = isCancelled,
                )
        }
        val chosenCalId =
            auth.approval?.selectedCalendarId
                ?: resolveTargetWritableCalendar(requestedCalId, realWritable, authorizedIds)
        if (chosenCalId !in authorizedIds) {
            throw LocalCalendarTaskException(403, "calendar_not_authorized", "Selected calendar is not authorized for writing.")
        }
        val input =
            MobileCalendarCreateInput(
                title = title,
                start = start.instant,
                end = end.instant,
                notes = notes,
                location = location,
                calendarId = chosenCalId,
                allDay = allDay,
                timezone = effectiveZone,
                rrule = rrule,
                reminderMinutes = reminderMinutes,
            )
        val created =
            backend.createEvent(
                input = input,
                beforeCommit = {
                    checkLive(ownership, isCancelled)
                    val rechecked =
                        requireAuthorizedAfterDecision(
                            ownership = ownership,
                            operation = MobileOperationType.CREATE,
                            action = "create",
                            requestedCalendarIds = setOf(chosenCalId),
                            writableCalendarIds = realWritableIds,
                            requestedFields = requestedFields,
                            approved = auth.approval,
                        )
                    val stillAllowed =
                        rechecked.dataScope.allCalendars || chosenCalId in rechecked.dataScope.calendarIds
                    if (!stillAllowed) {
                        throw LocalCalendarTaskException(403, "authorization_revoked", IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE)
                    }
                    consumeOnceIfNeeded(ownership, rechecked, onceConsumed)
                    commitAttempted.set(true)
                },
                onCommitted = {
                    committed.set(true)
                },
            )
        val createdAlerts = alertPairs(created).map { it.second }
        return JSONObject()
            .put("created", true)
            .put("event", eventJson(created))
            .put("active_alert_times", JSONArray(createdAlerts))
            .put("planned_alert_times", JSONArray(createdAlerts))
            .put("delivery_status", reminderDeliveryStatus(createdAlerts))
    }

    private suspend fun handleReschedule(
        ownership: LocalCalendarOwnership,
        json: JSONObject,
        isCancelled: () -> Boolean,
        commitAttempted: AtomicBoolean,
        committed: AtomicBoolean,
        onceConsumed: AtomicBoolean,
    ): JSONObject {
        val newStart = parseTimestamp(json, "new_start")
        val newEnd =
            if (json.has("new_end") && !json.isNull("new_end")) {
                parseTimestamp(json, "new_end").also {
                    if (!it.instant.isAfter(newStart.instant)) {
                        throw LocalCalendarTaskException(400, "invalid_request", "new_end must be after new_start.")
                    }
                }
            } else {
                null
            }
        val explicitZone = optionalTimezone(json)
        val requestedReminders = optionalReminderMinutes(json)
        val requestedFields =
            buildSet {
                add("start")
                add("end")
                if (requestedReminders != null) add("reminder_minutes")
                if (explicitZone != null) add("timezone")
            }
        val target =
            resolveMutationTarget(
                ownership = ownership,
                json = json,
                operation = MobileOperationType.UPDATE,
                action = "reschedule",
                requestedFields = requestedFields,
                isCancelled = isCancelled,
                reviewTitle = "修改日程时间",
                reviewDetailBuilder = { ev, scope, allWritable ->
                    val duration = Duration.between(ev.start, ev.end).takeIf { !it.isNegative && !it.isZero } ?: Duration.ofHours(1)
                    val endInstant = newEnd?.instant ?: newStart.instant.plus(duration)
                    buildCalendarConfirmationSummary(
                        LocalCalendarDiffSpec(
                            action = "reschedule",
                            ownership = ownership,
                            existing = ev,
                            start = newStart.instant,
                            end = endInstant,
                            explicitTimezoneChange = explicitZone,
                            reminderMinutes = requestedReminders,
                            recurrenceScope = scope,
                            sourceCalendar = allWritable.firstOrNull { it.id == ev.calendarId },
                            allWritableCalendars = allWritable,
                        ),
                    )
                },
            )
        val existing = target.event
        val baseStart = target.instanceStart ?: existing.start
        val baseDuration =
            Duration.between(existing.start, existing.end).takeIf { !it.isNegative && !it.isZero }
                ?: Duration.ofHours(1)
        val targetEnd = newEnd?.instant ?: newStart.instant.plus(baseDuration)
        val previousReminders = normalizedReminders(existing.reminderMinutes)
        val previousZone = resolvedZone(existing.timezone)
        val previousAlerts = alertPairs(existing, baseStart)
        val executorScope =
            if (target.scope == LocalCalendarRecurrenceScope.ALL) CalendarRecurrenceScope.ALL_EVENTS else null
        // Keep reminderMinutes null when omitted so pure reschedule never deletes/recreates reminder rows
        // (preserving Reminders.MINUTES_DEFAULT (-1) and user-added alerts).
        val input =
            MobileCalendarUpdateInput(
                eventId = existing.id,
                start = newStart.instant,
                end = targetEnd,
                timezone = explicitZone,
                reminderMinutes = requestedReminders,
                recurrenceScope = executorScope,
            )
        val realWritableIds = backend.listCalendars(includeReadOnly = false).filter { it.writable }.mapTo(hashSetOf()) { it.id }
        val beforeCommit: () -> Unit = {
            verifyUnchangedAndAuthorized(
                ownership = ownership,
                expected = existing,
                operation = MobileOperationType.UPDATE,
                action = "reschedule",
                destinationCalendarId = null,
                writableCalendarIds = realWritableIds,
                requestedFields = requestedFields,
                approved = target.approval,
                isCancelled = isCancelled,
                commitAttempted = commitAttempted,
                onceConsumed = onceConsumed,
            )
        }
        val onCommitted: () -> Unit = {
            committed.set(true)
        }
        val updated = executeUpdate(input, target, setOf(existing.calendarId), beforeCommit, onCommitted)
        val activeAlerts = alertPairs(updated)
        val activeInstants = activeAlerts.mapTo(hashSetOf()) { it.first }
        val activeAlertTimes = activeAlerts.map { it.second }
        val removedAlertTimes = previousAlerts.filter { it.first !in activeInstants }.map { it.second }
        return JSONObject()
            .put("updated", true)
            .put("event", eventJson(updated))
            .put("previous_start", LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(baseStart.atZone(previousZone)))
            .put(
                "previous_end",
                LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(baseStart.plus(baseDuration).atZone(previousZone)),
            ).put("previous_reminder_minutes", JSONArray(previousReminders))
            .put("previous_alert_times", JSONArray(previousAlerts.map { it.second }))
            .put("active_alert_times", JSONArray(activeAlertTimes))
            .put("planned_alert_times", JSONArray(activeAlertTimes))
            .put("silenced_alert_times", JSONArray(removedAlertTimes))
            .put("removed_alert_times", JSONArray(removedAlertTimes))
            .put("delivery_status", reminderDeliveryStatus(activeAlertTimes, removedAlertTimes))
            .put("applied_scope", target.appliedScope)
    }

    private suspend fun handleUpdate(
        ownership: LocalCalendarOwnership,
        json: JSONObject,
        isCancelled: () -> Boolean,
        commitAttempted: AtomicBoolean,
        committed: AtomicBoolean,
        onceConsumed: AtomicBoolean,
    ): JSONObject {
        val clearNotes = optionalBoolean(json, "clear_notes") ?: false
        val clearLocation = optionalBoolean(json, "clear_location") ?: false
        val clearRrule = optionalBoolean(json, "clear_rrule") ?: false
        val hasMutation =
            clearNotes ||
                clearLocation ||
                clearRrule ||
                LocalCalendarBridgeProtocol.MUTABLE_UPDATE_FIELDS.any { json.has(it) && !json.isNull(it) }
        if (!hasMutation) {
            throw LocalCalendarTaskException(400, "invalid_request", "update requires at least one mutable field.")
        }
        val title = optionalString(json, "title", LocalCalendarBridgeProtocol.MAX_TITLE_LEN, allowNewline = false)
        val (start, end) = optionalRange(json, "start", "end")
        val targetCalId = optionalString(json, "calendar_id", 128, allowNewline = false)
        val explicitZone = optionalTimezone(json)
        val allDay = optionalBoolean(json, "all_day")
        val notes = optionalString(json, "notes", LocalCalendarBridgeProtocol.MAX_NOTES_LEN, allowNewline = true)
        if (clearNotes && notes != null) {
            throw LocalCalendarTaskException(400, "invalid_request", "Cannot specify both notes and clear_notes.")
        }
        val location =
            optionalString(json, "location", LocalCalendarBridgeProtocol.MAX_LOCATION_LEN, allowNewline = false)
        if (clearLocation && location != null) {
            throw LocalCalendarTaskException(400, "invalid_request", "Cannot specify both location and clear_location.")
        }
        val rrule = optionalRrule(json)
        if (clearRrule && rrule != null) {
            throw LocalCalendarTaskException(400, "invalid_request", "Cannot specify both rrule and clear_rrule.")
        }
        if (rrule != null && explicitZone == null) {
            throw LocalCalendarTaskException(400, "missing_timezone", "timezone is required when setting rrule.")
        }
        val reminderMinutes = optionalReminderMinutes(json)
        val requestedFields =
            buildSet {
                if (title != null) add("title")
                if (start != null) add("start")
                if (end != null) add("end")
                if (targetCalId != null) add("calendar_id")
                if (explicitZone != null) add("timezone")
                if (allDay != null) add("all_day")
                if (notes != null || clearNotes) add("notes")
                if (location != null || clearLocation) add("location")
                if (rrule != null || clearRrule) add("rrule")
                if (reminderMinutes != null) add("reminder_minutes")
            }
        val preWritable =
            if (targetCalId != null && backend.hasReadPermission() && backend.hasWritePermission()) {
                backend.listCalendars(includeReadOnly = false).filter { it.writable }
            } else {
                emptyList()
            }
        val preWritableIds = preWritable.mapTo(hashSetOf()) { it.id }
        val resolvedDestInfo =
            if (targetCalId != null) {
                val destPreAuth =
                    authorizeWithInlineConfirm(
                        ownership = ownership,
                        operation = MobileOperationType.UPDATE,
                        action = "update",
                        requestedCalendarIds = setOf(targetCalId),
                        writableCalendarIds = preWritableIds,
                        requestedFields = requestedFields,
                        allowPrompt = false,
                        isCancelled = isCancelled,
                    )
                val destPreAllowed =
                    if (destPreAuth.grant.dataScope.allCalendars) {
                        preWritableIds
                    } else {
                        destPreAuth.grant.dataScope.calendarIds
                            .intersect(preWritableIds)
                    }
                resolveTargetWritableCalendar(targetCalId, preWritable, destPreAllowed)
                preWritable.single { it.id == targetCalId }
            } else {
                null
            }
        val target =
            resolveMutationTarget(
                ownership = ownership,
                json = json,
                operation = MobileOperationType.UPDATE,
                action = "update",
                requestedFields = requestedFields,
                isCancelled = isCancelled,
                reviewTitle = "修改日程",
                destinationCalendar = resolvedDestInfo,
                reviewDetailBuilder = { ev, scope, allWritable ->
                    buildCalendarConfirmationSummary(
                        LocalCalendarDiffSpec(
                            action = "update",
                            ownership = ownership,
                            existing = ev,
                            title = title,
                            start = start?.instant,
                            end = end?.instant,
                            explicitTimezoneChange = explicitZone,
                            allDay = allDay,
                            location = location,
                            clearLocation = clearLocation,
                            notes = notes,
                            clearNotes = clearNotes,
                            rrule = rrule,
                            clearRrule = clearRrule,
                            reminderMinutes = reminderMinutes,
                            recurrenceScope = scope,
                            sourceCalendar = allWritable.firstOrNull { it.id == ev.calendarId },
                            destinationCalendar = resolvedDestInfo,
                            allWritableCalendars = allWritable,
                        ),
                    )
                },
            )
        val existing = target.event
        val realWritable = backend.listCalendars(includeReadOnly = false).filter { it.writable }
        val realWritableIds = realWritable.mapTo(hashSetOf()) { it.id }
        val authorizedWritable = linkedSetOf(existing.calendarId)
        var effectiveApproval = target.approval
        if (targetCalId != null) {
            val destOptions = resolvedDestInfo?.let { buildCalendarTargetOptions(listOf(it), realWritable) }.orEmpty()
            val destAuth =
                authorizeWithInlineConfirm(
                    ownership = ownership,
                    operation = MobileOperationType.UPDATE,
                    action = "update",
                    requestedCalendarIds = setOf(targetCalId),
                    writableCalendarIds = realWritableIds,
                    requestedFields = requestedFields,
                    approved = effectiveApproval,
                    allowPrompt = effectiveApproval == null,
                    reviewTitle = "修改日程",
                    reviewDetails =
                        buildCalendarConfirmationSummary(
                            LocalCalendarDiffSpec(
                                action = "update",
                                ownership = ownership,
                                existing = existing,
                                title = title,
                                start = start?.instant,
                                end = end?.instant,
                                explicitTimezoneChange = explicitZone,
                                allDay = allDay,
                                location = location,
                                clearLocation = clearLocation,
                                notes = notes,
                                clearNotes = clearNotes,
                                rrule = rrule,
                                clearRrule = clearRrule,
                                reminderMinutes = reminderMinutes,
                                recurrenceScope = target.scope,
                                sourceCalendar = realWritable.firstOrNull { it.id == existing.calendarId },
                                destinationCalendar = resolvedDestInfo,
                                allWritableCalendars = realWritable,
                            ),
                        ),
                    calendarTargets = destOptions,
                    preselectedCalendarId = targetCalId,
                    isCancelled = isCancelled,
                )
            val destGrant = destAuth.grant
            effectiveApproval = effectiveApproval ?: destAuth.approval
            val destAllowed =
                if (destGrant.dataScope.allCalendars) {
                    realWritableIds
                } else {
                    destGrant.dataScope.calendarIds
                        .intersect(realWritableIds)
                }
            resolveTargetWritableCalendar(targetCalId, realWritable, destAllowed)
            authorizedWritable.add(targetCalId)
        }
        val baseStart = target.instanceStart ?: existing.start
        val previousAlerts = alertPairs(existing, baseStart)
        val previousReminders = normalizedReminders(existing.reminderMinutes)
        val executorScope =
            if (target.scope == LocalCalendarRecurrenceScope.ALL) CalendarRecurrenceScope.ALL_EVENTS else null
        val input =
            MobileCalendarUpdateInput(
                eventId = existing.id,
                title = title,
                start = start?.instant,
                end = end?.instant,
                notes = notes,
                clearNotes = clearNotes,
                location = location,
                clearLocation = clearLocation,
                calendarId = targetCalId,
                allDay = allDay,
                timezone = explicitZone,
                rrule = rrule,
                clearRrule = clearRrule,
                reminderMinutes = reminderMinutes,
                recurrenceScope = executorScope,
            )
        val beforeCommit: () -> Unit = {
            verifyUnchangedAndAuthorized(
                ownership = ownership,
                expected = existing,
                operation = MobileOperationType.UPDATE,
                action = "update",
                destinationCalendarId = targetCalId,
                writableCalendarIds = realWritableIds,
                requestedFields = requestedFields,
                approved = effectiveApproval,
                isCancelled = isCancelled,
                commitAttempted = commitAttempted,
                onceConsumed = onceConsumed,
            )
        }
        val onCommitted: () -> Unit = {
            committed.set(true)
        }
        val updated = executeUpdate(input, target, authorizedWritable, beforeCommit, onCommitted)
        val activeAlerts = alertPairs(updated)
        val activeInstants = activeAlerts.mapTo(hashSetOf()) { it.first }
        val activeAlertTimes = activeAlerts.map { it.second }
        val removedAlertTimes = previousAlerts.filter { it.first !in activeInstants }.map { it.second }
        return JSONObject()
            .put("updated", true)
            .put("event", eventJson(updated))
            .put("previous_reminder_minutes", JSONArray(previousReminders))
            .put("previous_alert_times", JSONArray(previousAlerts.map { it.second }))
            .put("active_alert_times", JSONArray(activeAlertTimes))
            .put("planned_alert_times", JSONArray(activeAlertTimes))
            .put("silenced_alert_times", JSONArray(removedAlertTimes))
            .put("removed_alert_times", JSONArray(removedAlertTimes))
            .put("delivery_status", reminderDeliveryStatus(activeAlertTimes, removedAlertTimes))
            .put("applied_scope", target.appliedScope)
    }

    private suspend fun handleDelete(
        ownership: LocalCalendarOwnership,
        json: JSONObject,
        isCancelled: () -> Boolean,
        commitAttempted: AtomicBoolean,
        committed: AtomicBoolean,
        onceConsumed: AtomicBoolean,
    ): JSONObject {
        val target =
            resolveMutationTarget(
                ownership = ownership,
                json = json,
                operation = MobileOperationType.DELETE,
                action = "delete",
                requestedFields = emptySet(),
                isCancelled = isCancelled,
                reviewTitle = "删除日程",
                reviewDetailBuilder = { ev, scope, allWritable ->
                    buildCalendarConfirmationSummary(
                        LocalCalendarDiffSpec(
                            action = "delete",
                            ownership = ownership,
                            existing = ev,
                            recurrenceScope = scope,
                            sourceCalendar = allWritable.firstOrNull { it.id == ev.calendarId },
                            allWritableCalendars = allWritable,
                        ),
                    )
                },
            )
        val existing = target.event
        val baseStart = target.instanceStart ?: existing.start
        val silencedAlerts = alertPairs(existing, baseStart).map { it.second }
        val realWritableIds = backend.listCalendars(includeReadOnly = false).filter { it.writable }.mapTo(hashSetOf()) { it.id }
        val beforeCommit: () -> Unit = {
            verifyUnchangedAndAuthorized(
                ownership = ownership,
                expected = existing,
                operation = MobileOperationType.DELETE,
                action = "delete",
                destinationCalendarId = null,
                writableCalendarIds = realWritableIds,
                requestedFields = emptySet(),
                approved = target.approval,
                isCancelled = isCancelled,
                commitAttempted = commitAttempted,
                onceConsumed = onceConsumed,
            )
        }
        val onCommitted: () -> Unit = {
            committed.set(true)
        }
        val deleted = executeDelete(existing.id, target, setOf(existing.calendarId), beforeCommit, onCommitted)
        if (!deleted) {
            throw LocalCalendarTaskException(404, "event_not_found", "Target calendar event was not found.")
        }
        return JSONObject()
            .put("deleted", true)
            .put("silent", true)
            .put("event_id", existing.id)
            .put("calendar_id", existing.calendarId)
            .put("applied_scope", target.appliedScope)
            .put("active_alert_times", JSONArray())
            .put("planned_alert_times", JSONArray())
            .put("silenced_alert_times", JSONArray(silencedAlerts))
            .put("removed_alert_times", JSONArray(silencedAlerts))
            .put("delivery_status", reminderDeliveryStatus(emptyList(), silencedAlerts))
    }

    private fun executeUpdate(
        input: MobileCalendarUpdateInput,
        target: ResolvedTarget,
        writableCalendarIds: Set<String>,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): MobileCalendarEventRecord {
        val scope = target.scope
        return if (scope == LocalCalendarRecurrenceScope.THIS_ONLY || scope == LocalCalendarRecurrenceScope.FOLLOWING) {
            val ext =
                recurringBackend
                    ?: throw UnsupportedOperationException("Recurring split scope is not supported by this backend.")
            ext.updateRecurringEvent(input, scope, target.instanceStart, beforeCommit, onCommitted)
        } else {
            executor.updateEvent(input, writableCalendarIds, beforeCommit, onCommitted)
        }
    }

    private fun executeDelete(
        eventId: String,
        target: ResolvedTarget,
        writableCalendarIds: Set<String>,
        beforeCommit: () -> Unit,
        onCommitted: () -> Unit,
    ): Boolean {
        val scope = target.scope
        return if (scope == LocalCalendarRecurrenceScope.THIS_ONLY || scope == LocalCalendarRecurrenceScope.FOLLOWING) {
            val ext =
                recurringBackend
                    ?: throw UnsupportedOperationException("Recurring split scope is not supported by this backend.")
            ext.deleteRecurringEvent(eventId, scope, target.instanceStart, beforeCommit, onCommitted)
        } else {
            val executorScope = if (scope == LocalCalendarRecurrenceScope.ALL) CalendarRecurrenceScope.ALL_EVENTS else null
            executor.deleteEvent(
                eventId = eventId,
                writableCalendarIds = writableCalendarIds,
                beforeCommit = beforeCommit,
                onCommitted = onCommitted,
                recurrenceScope = executorScope,
                instanceStart = target.instanceStart,
            )
        }
    }

    private fun verifyUnchangedAndAuthorized(
        ownership: LocalCalendarOwnership,
        expected: MobileCalendarEventRecord,
        operation: MobileOperationType,
        action: String,
        destinationCalendarId: String?,
        writableCalendarIds: Set<String>,
        requestedFields: Set<String>,
        approved: ApprovedConfirmation?,
        isCancelled: () -> Boolean,
        commitAttempted: AtomicBoolean,
        onceConsumed: AtomicBoolean,
    ) {
        checkLive(ownership, isCancelled)
        val requested =
            if (destinationCalendarId != null) {
                setOf(expected.calendarId, destinationCalendarId)
            } else {
                setOf(expected.calendarId)
            }
        val rechecked =
            requireAuthorizedAfterDecision(
                ownership = ownership,
                operation = operation,
                action = action,
                requestedCalendarIds = requested,
                writableCalendarIds = writableCalendarIds,
                requestedFields = requestedFields,
                approved = approved,
            )
        val stillAllowed = rechecked.dataScope.allCalendars || requested.all { it in rechecked.dataScope.calendarIds }
        if (!stillAllowed) {
            throw LocalCalendarTaskException(403, "authorization_revoked", IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE)
        }
        val live =
            backend.getEventById(expected.id)
                ?: throw LocalCalendarTaskException(404, "event_not_found", "Target calendar event was deleted externally.")
        val sameZone = resolvedZone(live.timezone) == resolvedZone(expected.timezone)
        val identityChanged =
            live.calendarId != expected.calendarId ||
                live.title != expected.title ||
                live.start != expected.start ||
                live.end != expected.end ||
                live.allDay != expected.allDay ||
                !sameZone ||
                live.rrule != expected.rrule
        val isDelete = operation == MobileOperationType.DELETE
        val notesChanged = (isDelete || "notes" in requestedFields) && live.notes.orEmpty() != expected.notes.orEmpty()
        val locationChanged =
            (isDelete || "location" in requestedFields) && live.location.orEmpty() != expected.location.orEmpty()
        val remindersChanged =
            (isDelete || "reminder_minutes" in requestedFields) &&
                live.rawAlertReminderMinutes.sorted() != expected.rawAlertReminderMinutes.sorted()
        if (identityChanged || notesChanged || locationChanged || remindersChanged) {
            throw LocalCalendarTaskException(
                409,
                "event_conflict",
                "Target calendar event was modified externally; refresh before retrying.",
            )
        }
        consumeOnceIfNeeded(ownership, rechecked, onceConsumed)
        commitAttempted.set(true)
    }

    private fun consumeOnceIfNeeded(
        ownership: LocalCalendarOwnership,
        grant: MobileCapabilityGrant,
        onceConsumed: AtomicBoolean,
    ) {
        if (grant.duration == MobileGrantDuration.ONCE) {
            if (!grantEvaluator.consumeOnceGrant(ownership.subject, grant.grantId, wallClock())) {
                throw LocalCalendarTaskException(
                    403,
                    "authorization_revoked",
                    IN_APP_CALENDAR_ONCE_CONSUMED_MESSAGE,
                )
            }
            onceConsumed.set(true)
        }
    }

    private suspend fun resolveReadableCalendarIds(
        ownership: LocalCalendarOwnership,
        requestedIds: Set<String>,
        windowDays: Double,
        action: String,
        reviewTitle: String,
        reviewDetails: String,
        isCancelled: () -> Boolean,
    ): Pair<Set<String>, MobileCapabilityGrant> {
        checkLive(ownership, isCancelled)
        if (!backend.hasReadPermission()) {
            throw LocalCalendarTaskException(403, "authorization_required", "Calendar read permission is not granted.")
        }
        val auth =
            authorizeWithInlineConfirm(
                ownership = ownership,
                operation = MobileOperationType.READ,
                action = action,
                requestedCalendarIds = requestedIds,
                writableCalendarIds = null,
                detailLevel = CalendarDetailLevel.FULL_DETAILS,
                windowDays = windowDays,
                reviewTitle = reviewTitle,
                reviewDetails = reviewDetails,
                isCancelled = isCancelled,
            )
        val realIds = executor.listCalendars(includeReadOnly = true).mapTo(hashSetOf()) { it.id }
        val allowed =
            if (auth.grant.dataScope.allCalendars) {
                realIds
            } else {
                auth.grant.dataScope.calendarIds
                    .intersect(realIds)
            }
        if (allowed.isEmpty()) {
            throw LocalCalendarTaskException(403, "calendar_not_authorized", "No authorized calendars are available.")
        }
        if (requestedIds.isNotEmpty()) {
            if (!allowed.containsAll(requestedIds)) {
                throw LocalCalendarTaskException(403, "calendar_not_authorized", "Requested calendar is not authorized.")
            }
            return requestedIds to auth.grant
        }
        return allowed to auth.grant
    }

    private fun resolveTargetWritableCalendar(
        requestedId: String?,
        realWritable: List<MobileCalendarInfo>,
        authorizedWritableIds: Set<String>,
    ): String {
        val effective = realWritable.filter { it.writable && it.id in authorizedWritableIds }
        if (effective.isEmpty()) {
            throw LocalCalendarTaskException(403, "calendar_not_authorized", "No writable calendars are authorized.")
        }
        if (requestedId != null) {
            return effective.singleOrNull { it.id == requestedId }?.id
                ?: throw LocalCalendarTaskException(
                    403,
                    "calendar_not_authorized",
                    "Requested calendar is not authorized for writing.",
                )
        }
        if (effective.size == 1) return effective.single().id
        val primary = reliableSinglePrimaryCalendar(effective)
        return primary?.id
            ?: throw LocalCalendarTaskException(
                409,
                "ambiguous_calendar_target",
                "Multiple writable calendars are authorized; specify calendar_id.",
            )
    }

    private suspend fun resolveMutationTarget(
        ownership: LocalCalendarOwnership,
        json: JSONObject,
        operation: MobileOperationType,
        action: String,
        requestedFields: Set<String>,
        isCancelled: () -> Boolean,
        reviewTitle: String,
        destinationCalendar: MobileCalendarInfo? = null,
        reviewDetailBuilder: (MobileCalendarEventRecord, LocalCalendarRecurrenceScope?, List<MobileCalendarInfo>) -> String,
    ): ResolvedTarget {
        val eventId = optionalString(json, "event_id", LocalCalendarBridgeProtocol.MAX_ID_LEN, allowNewline = false)
        val query = optionalString(json, "query", LocalCalendarBridgeProtocol.MAX_QUERY_LEN, allowNewline = false)
        if (eventId == null && query == null) {
            throw LocalCalendarTaskException(400, "invalid_request", "Either event_id or query is required.")
        }
        val (windowStart, windowEnd) = optionalRange(json, "window_start", "window_end")
        val requestedIds = optionalCalendarIds(json)
        val scope = optionalRecurrenceScope(json)
        val instanceStart =
            if (json.has("instance_start") && !json.isNull("instance_start")) {
                parseTimestamp(json, "instance_start").instant
            } else {
                null
            }
        val needsInstanceStart =
            scope == LocalCalendarRecurrenceScope.THIS_ONLY ||
                scope == LocalCalendarRecurrenceScope.FOLLOWING
        if (needsInstanceStart && instanceStart == null) {
            throw LocalCalendarTaskException(
                400,
                "instance_start_required",
                "instance_start with explicit timezone is required for this_only or following.",
            )
        }
        checkLive(ownership, isCancelled)
        if (!backend.hasReadPermission() || !backend.hasWritePermission()) {
            throw LocalCalendarTaskException(403, "authorization_required", "Calendar read/write permission is not granted.")
        }
        val realWritable = backend.listCalendars(includeReadOnly = false).filter { it.writable }
        val realWritableIds = realWritable.mapTo(hashSetOf()) { it.id }
        val matched =
            if (eventId != null) {
                if (grantEvaluator.isRetired(ownership.subject) || !activeScopeCheck(ownership)) {
                    throw LocalCalendarTaskException(403, "authorization_revoked", IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE)
                }
                val opGrants =
                    grantEvaluator
                        .activeCalendarGrants(ownership.subject, wallClock())
                        .filter { grant ->
                            grant.duration != MobileGrantDuration.DENY &&
                                operation in grant.effectiveSupportedOperations(localCalendarHandlerEnabled = true) &&
                                grant.matchesTask(ownership.taskId, ownership.sessionId)
                        }
                if (opGrants.isEmpty()) {
                    throw LocalCalendarTaskException(403, "authorization_required", "Calendar authorization is unavailable.")
                }
                val authorizedWritableUnion =
                    opGrants.flatMapTo(hashSetOf()) { grant ->
                        if (grant.dataScope.allCalendars) {
                            realWritableIds
                        } else {
                            grant.dataScope.calendarIds.intersect(realWritableIds)
                        }
                    }
                if (authorizedWritableUnion.isEmpty()) {
                    throw LocalCalendarTaskException(403, "calendar_not_authorized", "No writable calendars are authorized.")
                }
                if (requestedIds.isNotEmpty()) {
                    if (!authorizedWritableUnion.containsAll(requestedIds)) {
                        throw LocalCalendarTaskException(
                            403,
                            "calendar_not_authorized",
                            "Requested calendar is not authorized for writing.",
                        )
                    }
                    authorizeWithInlineConfirm(
                        ownership = ownership,
                        operation = operation,
                        action = action,
                        requestedCalendarIds = requestedIds,
                        writableCalendarIds = realWritableIds,
                        requestedFields = requestedFields,
                        allowPrompt = false,
                        isCancelled = isCancelled,
                    )
                }
                val event =
                    backend.getEventById(eventId)
                        ?: throw LocalCalendarTaskException(404, "event_not_found", "Target calendar event was not found.")
                if (event.calendarId !in realWritableIds || event.calendarId !in authorizedWritableUnion) {
                    throw LocalCalendarTaskException(
                        403,
                        "calendar_not_authorized",
                        "Target event calendar is not authorized for writing.",
                    )
                }
                if (requestedIds.isNotEmpty() && event.calendarId !in requestedIds) {
                    throw LocalCalendarTaskException(
                        403,
                        "calendar_not_authorized",
                        "Target event calendar is not in the requested calendar_ids.",
                    )
                }
                authorizeWithInlineConfirm(
                    ownership = ownership,
                    operation = operation,
                    action = action,
                    requestedCalendarIds = setOf(event.calendarId),
                    writableCalendarIds = realWritableIds,
                    requestedFields = requestedFields,
                    allowPrompt = false,
                    isCancelled = isCancelled,
                )
                if (query != null && !event.title.contains(query, ignoreCase = true)) {
                    throw LocalCalendarTaskException(
                        409,
                        "event_target_mismatch",
                        "event_id does not match the supplied query.",
                    )
                }
                event
            } else {
                val readAuth =
                    authorizeWithInlineConfirm(
                        ownership = ownership,
                        operation = MobileOperationType.READ,
                        action = action,
                        requestedCalendarIds = requestedIds,
                        writableCalendarIds = null,
                        detailLevel = CalendarDetailLevel.FULL_DETAILS,
                        allowPrompt = true,
                        reviewTitle = "查找待修改日程",
                        reviewDetails =
                            buildString {
                                if (query != null) append("关键词：$query\n")
                                append("需要读取已授权日历以定位目标日程。")
                            },
                        isCancelled = isCancelled,
                    )
                val readAllowed =
                    if (readAuth.grant.dataScope.allCalendars) {
                        realWritableIds
                    } else {
                        readAuth.grant.dataScope.calendarIds
                            .intersect(realWritableIds)
                    }
                val searchCalendars =
                    if (requestedIds.isNotEmpty()) {
                        if (!readAllowed.containsAll(requestedIds)) {
                            throw LocalCalendarTaskException(
                                403,
                                "calendar_not_authorized",
                                "Requested calendar is not authorized for writing.",
                            )
                        }
                        requestedIds
                    } else {
                        readAllowed
                    }
                if (searchCalendars.isEmpty()) {
                    throw LocalCalendarTaskException(403, "calendar_not_authorized", "No writable calendars are authorized.")
                }
                val now = Instant.ofEpochMilli(wallClock())
                val from = windowStart?.instant ?: now.minus(Duration.ofDays(LocalCalendarBridgeProtocol.DEFAULT_FIND_WINDOW_DAYS))
                val until = windowEnd?.instant ?: now.plus(Duration.ofDays(LocalCalendarBridgeProtocol.DEFAULT_FIND_WINDOW_DAYS))
                val matchingRows =
                    backend
                        .queryEvents(searchCalendars, from, until, zoneProvider())
                        .filter { it.end.isAfter(from) && it.start.isBefore(until) }
                        .filter { matchesQuery(it, query) }
                val groupedById = matchingRows.groupBy { it.id }
                val resolved =
                    when {
                        groupedById.isEmpty() ->
                            throw LocalCalendarTaskException(404, "event_not_found", "No matching calendar event found.")
                        groupedById.size > 1 ->
                            throw LocalCalendarTaskException(
                                409,
                                "ambiguous_event_match",
                                "Multiple events match query; specify event_id or narrow the window.",
                                groupedById.values.map { it.first() }.take(20),
                            )
                        else -> {
                            val onlyId = groupedById.keys.single()
                            val rows = groupedById.getValue(onlyId)
                            backend.getEventById(onlyId) ?: rows.first()
                        }
                    }
                authorizeWithInlineConfirm(
                    ownership = ownership,
                    operation = operation,
                    action = action,
                    requestedCalendarIds = setOf(resolved.calendarId),
                    writableCalendarIds = realWritableIds,
                    requestedFields = requestedFields,
                    allowPrompt = false,
                    isCancelled = isCancelled,
                )
                resolved
            }
        val recurring = !matched.rrule.isNullOrBlank()
        if (recurring && scope == null) {
            throw LocalCalendarTaskException(
                409,
                "recurrence_scope_required",
                "Target event is recurring; specify recurrence_scope (this_only, following, or all).",
                listOf(matched),
            )
        }
        val effectiveScope = if (recurring) checkNotNull(scope) else null
        if ((effectiveScope == LocalCalendarRecurrenceScope.THIS_ONLY || effectiveScope == LocalCalendarRecurrenceScope.FOLLOWING) &&
            recurringBackend == null
        ) {
            throw UnsupportedOperationException("Recurring split scope is not supported by this backend.")
        }
        val targetInfo = realWritable.filter { it.id == (destinationCalendar?.id ?: matched.calendarId) }
        val targetOptions = buildCalendarTargetOptions(targetInfo, realWritable)
        val detailBody = reviewDetailBuilder(matched, effectiveScope, realWritable)
        val auth =
            authorizeWithInlineConfirm(
                ownership = ownership,
                operation = operation,
                action = action,
                requestedCalendarIds = setOf(matched.calendarId),
                writableCalendarIds = realWritableIds,
                requestedFields = requestedFields,
                reviewTitle = reviewTitle,
                reviewDetails = detailBody,
                calendarTargets = targetOptions,
                preselectedCalendarId = destinationCalendar?.id ?: matched.calendarId,
                allowPrompt = true,
                isCancelled = isCancelled,
            )
        return ResolvedTarget(
            event = matched,
            grant = auth.grant,
            scope = effectiveScope,
            instanceStart = if (recurring) instanceStart else null,
            appliedScope = effectiveScope?.wireValue ?: "single",
            approval = auth.approval,
        )
    }

    private fun buildCalendarTargetOptions(
        candidates: List<MobileCalendarInfo>,
        allWritable: List<MobileCalendarInfo>,
    ): List<MobileCalendarTargetOption> =
        candidates.map { info ->
            MobileCalendarTargetOption(
                id = info.id,
                title = info.title.ifBlank { "未命名日历" },
                accountName = info.accountName,
                accountType = info.accountType,
                primary = info.primary,
                fingerprint = mobileCalendarIdentityFingerprint(info),
                displayLabel = formatCalendarTargetDisplayLabelZh(info, allWritable),
                syncConsequence = formatCalendarSyncConsequenceZh(info.accountName, info.accountType),
            )
        }

    private fun buildAccessRequest(
        ownership: LocalCalendarOwnership,
        operation: MobileOperationType,
        action: String,
        requestedCalendarIds: Set<String>,
        writableCalendarIds: Set<String>?,
        detailLevel: CalendarDetailLevel?,
        windowDays: Double?,
        requestedFields: Set<String>,
    ): MobileActionAccessRequest =
        MobileActionAccessRequest(
            subject = ownership.subject,
            capability = MobileCapability.CALENDAR,
            operation = operation,
            actionName = "phone_calendar.$action",
            requestId = ownership.callId,
            nowWallMs = wallClock(),
            taskId = ownership.taskId,
            sessionId = ownership.sessionId,
            requestedCalendarIds = requestedCalendarIds,
            writableCalendarIds = writableCalendarIds,
            requestedCalendarDetails = detailLevel,
            requestedWindowDays = windowDays,
            requestedFields = requestedFields,
            inForeground = ownership.inForeground,
            screenUnlocked = ownership.screenUnlocked,
            osPermissionGranted =
                if (operation == MobileOperationType.READ) backend.hasReadPermission() else backend.hasWritePermission(),
        )

    private fun isInlineConfirmable(reason: ConfirmationReason): Boolean =
        reason == ConfirmationReason.USER_ALWAYS_ASK || reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY

    private suspend fun authorizeWithInlineConfirm(
        ownership: LocalCalendarOwnership,
        operation: MobileOperationType,
        action: String,
        requestedCalendarIds: Set<String>,
        writableCalendarIds: Set<String>?,
        detailLevel: CalendarDetailLevel? = null,
        windowDays: Double? = null,
        requestedFields: Set<String> = emptySet(),
        approved: ApprovedConfirmation? = null,
        allowPrompt: Boolean = true,
        reviewTitle: String = "确认日历操作",
        reviewDetails: String = "",
        baseDetailsWithoutTarget: String? = null,
        calendarTargets: List<MobileCalendarTargetOption> = emptyList(),
        preselectedCalendarId: String? = null,
        isCancelled: () -> Boolean = { false },
    ): AuthorizedGrant {
        if (grantEvaluator.isRetired(ownership.subject) || !activeScopeCheck(ownership)) {
            throw LocalCalendarTaskException(403, "authorization_revoked", IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE)
        }
        val request =
            buildAccessRequest(
                ownership = ownership,
                operation = operation,
                action = action,
                requestedCalendarIds = requestedCalendarIds,
                writableCalendarIds = writableCalendarIds,
                detailLevel = detailLevel,
                windowDays = windowDays,
                requestedFields = requestedFields,
            )
        return when (val decision = grantEvaluator.evaluate(request)) {
            is MobileGrantDecision.AllowAutonomous -> AuthorizedGrant(decision.grant, approved)
            is MobileGrantDecision.Deny -> {
                val code = if (decision.reason == DenialReason.REVOKED) "authorization_revoked" else "authorization_required"
                throw LocalCalendarTaskException(403, code, decision.detail)
            }
            is MobileGrantDecision.RequireConfirmation -> {
                if (approved != null) {
                    val grant = decision.grant
                    if (!isInlineConfirmable(decision.reason) || grant == null || grant.grantId != approved.grantId) {
                        throw LocalCalendarTaskException(
                            403,
                            "authorization_revoked",
                            IN_APP_CALENDAR_AUTH_CHANGED_MESSAGE,
                        )
                    }
                    return AuthorizedGrant(grant, approved)
                }
                if (!isInlineConfirmable(decision.reason)) {
                    throw LocalCalendarTaskException(403, "authorization_required", decision.detail)
                }
                val grant =
                    decision.grant
                        ?: throw LocalCalendarTaskException(403, "authorization_required", decision.detail)
                if (!allowPrompt) {
                    return AuthorizedGrant(grant, null)
                }
                if (confirmer == null || !ownership.inForeground || !ownership.screenUnlocked) {
                    throw LocalCalendarTaskException(
                        403,
                        "confirmation_unavailable",
                        "Foreground confirmation is unavailable for this calendar request.",
                    )
                }
                val review =
                    MobileActionReview(
                        title = reviewTitle,
                        details = reviewDetails.ifBlank { decision.detail },
                        deadline = wallClock() + confirmationTimeoutMs,
                        reason = decision.reason,
                        calendarTargets = calendarTargets,
                        preselectedCalendarId = preselectedCalendarId,
                        baseDetailsWithoutTarget = baseDetailsWithoutTarget,
                    )
                val prompt =
                    LocalCalendarConfirmationRequest(
                        id = "${ownership.callId}:${ownership.idempotencyKey}",
                        ownership = ownership,
                        operation = operation,
                        action = "phone_calendar.$action",
                        review = review,
                        requireConfirmation = decision.copy(review = review),
                    )
                val answer =
                    withTimeoutOrNull(confirmationTimeoutMs) {
                        confirmer.confirm(prompt, isCancelled)
                    } ?: throw LocalCalendarTaskException(409, "confirmation_timeout", "Calendar confirmation timed out.")
                if (!answer.approved) {
                    val code =
                        when {
                            isCancelled() -> "cancelled"
                            answer.reasonCode == "confirmation_unavailable" -> "confirmation_unavailable"
                            answer.reasonCode == "cancelled" -> "cancelled"
                            else -> "user_cancelled"
                        }
                    val message =
                        when (code) {
                            "cancelled" -> "Calendar request cancelled."
                            "confirmation_unavailable" -> "Foreground confirmation is unavailable for this calendar request."
                            else -> "Calendar action was cancelled by the user."
                        }
                    throw LocalCalendarTaskException(if (code == "cancelled") 409 else 403, code, message)
                }
                checkLive(ownership, isCancelled)
                val selectedCalId = answer.selectedCalendarId
                if (calendarTargets.size > 1) {
                    if (selectedCalId == null || calendarTargets.none { it.id == selectedCalId }) {
                        throw LocalCalendarTaskException(
                            403,
                            "calendar_not_authorized",
                            "Selected calendar is not authorized.",
                        )
                    }
                }
                val recheckCalIds =
                    if (selectedCalId != null && calendarTargets.size > 1) setOf(selectedCalId) else requestedCalendarIds
                val approval = ApprovedConfirmation(grantId = grant.grantId, selectedCalendarId = selectedCalId)
                val rechecked =
                    requireAuthorizedAfterDecision(
                        ownership = ownership,
                        operation = operation,
                        action = action,
                        requestedCalendarIds = recheckCalIds,
                        writableCalendarIds = writableCalendarIds,
                        detailLevel = detailLevel,
                        windowDays = windowDays,
                        requestedFields = requestedFields,
                        approved = approval,
                    )
                AuthorizedGrant(rechecked, approval)
            }
        }
    }

    private fun requireAuthorizedAfterDecision(
        ownership: LocalCalendarOwnership,
        operation: MobileOperationType,
        action: String,
        requestedCalendarIds: Set<String>,
        writableCalendarIds: Set<String>?,
        detailLevel: CalendarDetailLevel? = null,
        windowDays: Double? = null,
        requestedFields: Set<String> = emptySet(),
        approved: ApprovedConfirmation?,
    ): MobileCapabilityGrant {
        if (grantEvaluator.isRetired(ownership.subject) || !activeScopeCheck(ownership)) {
            throw LocalCalendarTaskException(403, "authorization_revoked", IN_APP_CALENDAR_AUTH_REVOKED_MESSAGE)
        }
        val request =
            buildAccessRequest(
                ownership = ownership,
                operation = operation,
                action = action,
                requestedCalendarIds = requestedCalendarIds,
                writableCalendarIds = writableCalendarIds,
                detailLevel = detailLevel,
                windowDays = windowDays,
                requestedFields = requestedFields,
            )
        return when (val decision = grantEvaluator.evaluate(request)) {
            is MobileGrantDecision.AllowAutonomous -> decision.grant
            is MobileGrantDecision.Deny -> {
                val code = if (decision.reason == DenialReason.REVOKED) "authorization_revoked" else "authorization_required"
                throw LocalCalendarTaskException(403, code, decision.detail)
            }
            is MobileGrantDecision.RequireConfirmation -> {
                val grant = decision.grant
                if (approved != null &&
                    isInlineConfirmable(decision.reason) &&
                    grant != null &&
                    grant.grantId == approved.grantId
                ) {
                    grant
                } else {
                    throw LocalCalendarTaskException(
                        403,
                        "authorization_revoked",
                        IN_APP_CALENDAR_AUTH_CHANGED_MESSAGE,
                    )
                }
            }
        }
    }

    private fun checkLive(
        ownership: LocalCalendarOwnership,
        isCancelled: () -> Boolean,
    ) {
        if (isCancelled()) {
            throw LocalCalendarTaskException(409, "cancelled", "Calendar request cancelled.")
        }
        if (!activeScopeCheck(ownership)) {
            throw LocalCalendarTaskException(403, "authorization_revoked", "Task or session scope is no longer active.")
        }
    }

    private fun validateEnvelopeKeys(
        json: JSONObject,
        validAction: String? = null,
    ) {
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key in LocalCalendarBridgeProtocol.FORBIDDEN_OWNERSHIP_KEYS) {
                val message =
                    if (validAction != null) {
                        val supported = LocalCalendarBridgeProtocol.ACTION_SUPPORTED_KEYS.getValue(validAction).joinToString(", ")
                        "Unsupported parameter for action '$validAction'. Supported parameters: $supported."
                    } else {
                        "Ownership and routing fields are not accepted from arguments."
                    }
                throw LocalCalendarTaskException(400, "invalid_request", message)
            }
        }
    }

    private fun validateActionKeys(
        json: JSONObject,
        action: String,
    ) {
        val allowed = LocalCalendarBridgeProtocol.ACTION_ALLOWED_KEYS.getValue(action)
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in allowed) {
                val supported = LocalCalendarBridgeProtocol.ACTION_SUPPORTED_KEYS.getValue(action).joinToString(", ")
                throw LocalCalendarTaskException(
                    400,
                    "invalid_request",
                    "Unsupported parameter for action '$action'. Supported parameters: $supported.",
                )
            }
        }
    }

    private fun requireString(
        json: JSONObject,
        key: String,
        maxLen: Int,
        allowNewline: Boolean = false,
    ): String {
        if (!json.has(key) || json.isNull(key)) {
            throw LocalCalendarTaskException(400, "invalid_request", "$key is required.")
        }
        val raw =
            json.opt(key) as? String
                ?: throw LocalCalendarTaskException(400, "invalid_request", "$key must be a string.")
        if (raw.any { it.isISOControl() && !(allowNewline && (it == '\n' || it == '\r')) }) {
            throw LocalCalendarTaskException(400, "invalid_request", "$key contains invalid control characters.")
        }
        val result = if (allowNewline) raw else raw.trim()
        if (result.isBlank() || result.length > maxLen) {
            throw LocalCalendarTaskException(400, "invalid_request", "$key length must be 1..$maxLen.")
        }
        return result
    }

    private fun optionalString(
        json: JSONObject,
        key: String,
        maxLen: Int,
        allowNewline: Boolean,
    ): String? {
        if (!json.has(key) || json.isNull(key)) return null
        return requireString(json, key, maxLen, allowNewline)
    }

    private fun parseTimestamp(
        json: JSONObject,
        key: String,
    ): ParsedTimestamp {
        if (!json.has(key) || json.isNull(key)) {
            throw LocalCalendarTaskException(400, "missing_timezone", "$key must be an ISO-8601 date-time with timezone.")
        }
        val raw =
            (json.opt(key) as? String)?.trim()
                ?: throw LocalCalendarTaskException(
                    400,
                    "missing_timezone",
                    "$key must be an ISO-8601 date-time with timezone.",
                )
        if (!LocalCalendarBridgeProtocol.ISO_TZ_REGEX.matches(raw)) {
            throw LocalCalendarTaskException(
                400,
                "missing_timezone",
                "$key requires an explicit timezone offset (Z or +/-HH:MM).",
            )
        }
        return try {
            val odt = OffsetDateTime.parse(raw)
            ParsedTimestamp(odt.toInstant(), odt.offset)
        } catch (_: Exception) {
            throw LocalCalendarTaskException(400, "invalid_request", "$key is not a valid ISO-8601 date-time.")
        }
    }

    private fun optionalRange(
        json: JSONObject,
        startKey: String,
        endKey: String,
    ): Pair<ParsedTimestamp?, ParsedTimestamp?> {
        val hasStart = json.has(startKey) && !json.isNull(startKey)
        val hasEnd = json.has(endKey) && !json.isNull(endKey)
        if (hasStart != hasEnd) {
            throw LocalCalendarTaskException(400, "invalid_request", "$startKey and $endKey must be supplied together.")
        }
        if (!hasStart) return null to null
        val start = parseTimestamp(json, startKey)
        val end = parseTimestamp(json, endKey)
        if (!end.instant.isAfter(start.instant)) {
            throw LocalCalendarTaskException(400, "invalid_request", "$endKey must be after $startKey.")
        }
        return start to end
    }

    private fun optionalTimezone(json: JSONObject): ZoneId? {
        if (!json.has("timezone") || json.isNull("timezone")) return null
        val raw =
            (json.opt("timezone") as? String)?.trim()
                ?: throw LocalCalendarTaskException(400, "invalid_timezone", "timezone must be an IANA timezone ID.")
        if (raw.isEmpty() || raw.contains("..") || raw.startsWith("/")) {
            throw LocalCalendarTaskException(400, "invalid_timezone", "timezone must be an IANA timezone ID.")
        }
        return try {
            ZoneId.of(raw)
        } catch (_: Exception) {
            throw LocalCalendarTaskException(400, "invalid_timezone", "timezone must be an IANA timezone ID.")
        }
    }

    private fun optionalReminderMinutes(json: JSONObject): List<Int>? {
        if (!json.has("reminder_minutes") || json.isNull("reminder_minutes")) return null
        val array =
            json.opt("reminder_minutes") as? JSONArray
                ?: throw LocalCalendarTaskException(
                    400,
                    "invalid_reminder_offset",
                    "reminder_minutes must be an array of integers.",
                )
        if (array.length() > LocalCalendarBridgeProtocol.MAX_REMINDERS_COUNT) {
            throw LocalCalendarTaskException(
                400,
                "invalid_reminder_offset",
                "reminder_minutes cannot exceed ${LocalCalendarBridgeProtocol.MAX_REMINDERS_COUNT} entries.",
            )
        }
        val result = sortedSetOf<Int>()
        for (i in 0 until array.length()) {
            val value = array.opt(i)
            val minutes =
                when (value) {
                    is Int -> value
                    is Long ->
                        if (value in 0L..LocalCalendarBridgeProtocol.MAX_REMINDER_MINUTES.toLong()) {
                            value.toInt()
                        } else {
                            -1
                        }
                    else -> -1
                }
            if (minutes !in 0..LocalCalendarBridgeProtocol.MAX_REMINDER_MINUTES) {
                throw LocalCalendarTaskException(
                    400,
                    "invalid_reminder_offset",
                    "reminder_minutes entries must be integers in 0..40320.",
                )
            }
            result.add(minutes)
        }
        return result.toList()
    }

    private fun optionalRrule(json: JSONObject): String? {
        val raw =
            optionalString(json, "rrule", LocalCalendarBridgeProtocol.MAX_RRULE_LEN, allowNewline = false)
                ?: return null
        val cleaned = if (raw.startsWith("RRULE:", ignoreCase = true)) raw.substring(6) else raw
        if (cleaned.isEmpty()) {
            throw LocalCalendarTaskException(400, "invalid_rrule", "rrule cannot be empty.")
        }
        val parts = linkedMapOf<String, String>()
        for (segment in cleaned.split(';')) {
            if (segment.isEmpty()) continue
            val eq = segment.indexOf('=')
            if (eq <= 0 || eq == segment.lastIndex) {
                throw LocalCalendarTaskException(400, "invalid_rrule", "Malformed rrule segment.")
            }
            val key = segment.substring(0, eq).trim().uppercase()
            val value = segment.substring(eq + 1).trim()
            if (key in parts || value.isEmpty()) {
                throw LocalCalendarTaskException(400, "invalid_rrule", "Malformed or duplicate rrule key.")
            }
            parts[key] = value
        }
        val freq = parts["FREQ"]?.uppercase()
        if (freq == null || freq !in LocalCalendarBridgeProtocol.RRULE_FREQUENCIES) {
            throw LocalCalendarTaskException(400, "invalid_rrule", "Unsupported rrule FREQ.")
        }
        if ((parts.keys - setOf("FREQ", "INTERVAL", "BYDAY", "COUNT", "UNTIL")).isNotEmpty()) {
            throw LocalCalendarTaskException(400, "invalid_rrule", "Unsupported rrule parameter.")
        }
        parts["INTERVAL"]?.let {
            val n = if (it.isNotEmpty() && it.all { ch -> ch in '0'..'9' }) it.toIntOrNull() else null
            if (n == null || n !in 1..365) {
                throw LocalCalendarTaskException(400, "invalid_rrule", "rrule INTERVAL must be 1..365.")
            }
        }
        if ("COUNT" in parts && "UNTIL" in parts) {
            throw LocalCalendarTaskException(400, "invalid_rrule", "rrule cannot specify both COUNT and UNTIL.")
        }
        parts["COUNT"]?.let {
            val n = if (it.isNotEmpty() && it.all { ch -> ch in '0'..'9' }) it.toIntOrNull() else null
            if (n == null || n !in 1..1000) {
                throw LocalCalendarTaskException(400, "invalid_rrule", "rrule COUNT must be 1..1000.")
            }
        }
        parts["BYDAY"]?.let { rawDays ->
            val days = rawDays.split(',').mapTo(mutableSetOf()) { it.trim().uppercase() }
            if (days.any { it !in LocalCalendarBridgeProtocol.RRULE_DAYS }) {
                throw LocalCalendarTaskException(400, "invalid_rrule", "Invalid rrule BYDAY token.")
            }
            parts["BYDAY"] = LocalCalendarBridgeProtocol.RRULE_DAYS.filter { it in days }.joinToString(",")
        }
        parts["UNTIL"]?.let { until ->
            if (!Regex("\\d{8}T\\d{6}Z|\\d{8}").matches(until)) {
                throw LocalCalendarTaskException(400, "invalid_rrule", "Invalid rrule UNTIL format.")
            }
        }
        // Use the same normalized values for review and writing. Keep date-only UNTIL as a date.
        return buildList {
            add("FREQ=$freq")
            parts["INTERVAL"]?.toInt()?.takeIf { it > 1 }?.let { add("INTERVAL=$it") }
            parts["BYDAY"]?.let { add("BYDAY=$it") }
            parts["COUNT"]?.let { add("COUNT=${it.toInt()}") }
            parts["UNTIL"]?.let { add("UNTIL=$it") }
        }.joinToString(";")
    }

    private fun optionalCalendarIds(json: JSONObject): Set<String> {
        if (!json.has("calendar_ids") || json.isNull("calendar_ids")) return emptySet()
        val array =
            json.opt("calendar_ids") as? JSONArray
                ?: throw LocalCalendarTaskException(400, "invalid_request", "calendar_ids must be an array.")
        if (array.length() == 0 || array.length() > LocalCalendarBridgeProtocol.MAX_CALENDAR_IDS) {
            throw LocalCalendarTaskException(400, "invalid_request", "calendar_ids must contain 1..50 entries.")
        }
        val ids = linkedSetOf<String>()
        for (i in 0 until array.length()) {
            val item =
                (array.opt(i) as? String)?.trim()
                    ?: throw LocalCalendarTaskException(400, "invalid_request", "calendar_ids must contain strings.")
            if (item.isEmpty() || item.length > 128 || item.any(Char::isISOControl)) {
                throw LocalCalendarTaskException(400, "invalid_request", "Invalid calendar_ids entry.")
            }
            ids.add(item)
        }
        return ids
    }

    private fun optionalBoolean(
        json: JSONObject,
        key: String,
    ): Boolean? {
        if (!json.has(key) || json.isNull(key)) return null
        return json.opt(key) as? Boolean
            ?: throw LocalCalendarTaskException(400, "invalid_request", "$key must be a boolean.")
    }

    private fun optionalLimit(json: JSONObject): Int? {
        if (!json.has("limit") || json.isNull("limit")) return null
        val value = json.opt("limit")
        val limit =
            when (value) {
                is Int -> value
                is Long -> if (value in 1L..LocalCalendarBridgeProtocol.MAX_LIST_LIMIT.toLong()) value.toInt() else -1
                else -> -1
            }
        if (limit !in 1..LocalCalendarBridgeProtocol.MAX_LIST_LIMIT) {
            throw LocalCalendarTaskException(400, "invalid_request", "limit must be an integer in 1..200.")
        }
        return limit
    }

    private fun optionalRecurrenceScope(json: JSONObject): LocalCalendarRecurrenceScope? {
        if (!json.has("recurrence_scope") || json.isNull("recurrence_scope")) return null
        val raw =
            json.opt("recurrence_scope") as? String
                ?: throw LocalCalendarTaskException(
                    400,
                    "invalid_recurrence_scope",
                    "recurrence_scope must be one of: this_only, following, all.",
                )
        return LocalCalendarRecurrenceScope.fromWire(raw)
            ?: throw LocalCalendarTaskException(
                400,
                "invalid_recurrence_scope",
                "recurrence_scope must be one of: this_only, following, all.",
            )
    }

    private fun matchesQuery(
        event: MobileCalendarEventRecord,
        query: String?,
    ): Boolean {
        if (query == null) return true
        return event.title.contains(query, ignoreCase = true) ||
            event.notes.orEmpty().contains(query, ignoreCase = true) ||
            event.location.orEmpty().contains(query, ignoreCase = true)
    }

    private fun resolvedZone(rawTimezone: String): ZoneId {
        val trimmed = rawTimezone.trim()
        if (trimmed.equals("Z", ignoreCase = true) || trimmed == "+00:00" || trimmed == "-00:00") {
            return ZoneId.of("UTC")
        }
        return runCatching { ZoneId.of(trimmed) }.getOrDefault(ZoneId.of("UTC"))
    }

    private fun reminderDeliveryStatus(
        plannedAlertTimes: List<String>,
        removedAlertTimes: List<String> = emptyList(),
    ): String =
        when {
            plannedAlertTimes.isNotEmpty() -> "scheduled_in_calendar_db"
            removedAlertTimes.isNotEmpty() -> "removed_from_calendar_db"
            else -> "no_reminders_scheduled"
        }

    private fun normalizedReminders(minutes: List<Int>): List<Int> =
        minutes
            .filter { it in 0..LocalCalendarBridgeProtocol.MAX_REMINDER_MINUTES }
            .distinct()
            .sorted()

    private fun alertPairs(
        event: MobileCalendarEventRecord,
        anchorStart: Instant = event.start,
    ): List<Pair<Instant, String>> {
        val zone = resolvedZone(event.timezone)
        return normalizedReminders(event.reminderMinutes).map { minutes ->
            val at = anchorStart.minusSeconds(minutes.toLong() * 60L)
            at to LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(at.atZone(zone))
        }
    }

    private fun calendarInfoJson(info: MobileCalendarInfo): JSONObject =
        JSONObject()
            .put("id", info.id)
            .put("title", info.title)
            .put("account_name", info.accountName)
            .put("account_type", info.accountType)
            .put("writable", info.writable)
            .put("primary", info.primary)

    private fun eventJson(event: MobileCalendarEventRecord): JSONObject {
        val zone = resolvedZone(event.timezone)
        val normalizedTimezone = zone.toCalendarProviderTimezoneId()
        val recurring = !event.rrule.isNullOrBlank()
        val plannedAlertTimes = alertPairs(event).map { it.second }
        return JSONObject()
            .put("id", event.id)
            .put("calendar_id", event.calendarId)
            .put("title", event.title)
            .put("start", LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(event.start.atZone(zone)))
            .put("end", LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(event.end.atZone(zone)))
            .put("all_day", event.allDay)
            .put("timezone", normalizedTimezone)
            .put("recurring", recurring)
            .put("reminder_minutes", JSONArray(normalizedReminders(event.reminderMinutes)))
            .put("alert_times", JSONArray(plannedAlertTimes))
            .put("planned_alert_times", JSONArray(plannedAlertTimes))
            .put("availability", event.availability)
            .put("status", event.status)
            .put("reminder_owner", LocalCalendarBridgeProtocol.REMINDER_OWNER)
            .apply {
                if (!event.notes.isNullOrEmpty()) put("notes", event.notes)
                if (!event.location.isNullOrEmpty()) put("location", event.location)
                if (!event.rrule.isNullOrEmpty()) put("rrule", event.rrule)
            }
    }

    private fun candidateJson(event: MobileCalendarEventRecord): JSONObject {
        val zone = resolvedZone(event.timezone)
        return JSONObject()
            .put("id", event.id)
            .put("calendar_id", event.calendarId)
            .put("title", event.title)
            .put("start", LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(event.start.atZone(zone)))
            .put("end", LocalCalendarBridgeProtocol.ALERT_FORMATTER.format(event.end.atZone(zone)))
            .put("timezone", zone.toCalendarProviderTimezoneId())
            .put("recurring", !event.rrule.isNullOrBlank())
            .put("reminder_minutes", JSONArray(normalizedReminders(event.reminderMinutes)))
    }

    private fun outcomeUnknownResponse(
        ownership: LocalCalendarOwnership,
        message: String,
        onceConsumedBySelf: Boolean = false,
    ): LocalCalendarResponse =
        LocalCalendarResponse(
            409,
            JSONObject()
                .put("error", message)
                .put("code", "outcome_unknown")
                .put("outcome_unknown", true)
                .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
                .put("call_id", ownership.callId)
                .put("idempotency_key", ownership.idempotencyKey)
                .put("retry_safe", false),
            onceConsumedBySelf = onceConsumedBySelf,
        )

    private fun errorResponse(
        status: Int,
        code: String,
        message: String,
        ownership: LocalCalendarOwnership,
        candidates: List<MobileCalendarEventRecord> = emptyList(),
        onceConsumedBySelf: Boolean = false,
    ): LocalCalendarResponse {
        val body =
            JSONObject()
                .put("error", message)
                .put("code", code)
                .put("channel", LocalCalendarBridgeProtocol.CHANNEL)
                .put("call_id", ownership.callId)
                .put("idempotency_key", ownership.idempotencyKey)
        if (candidates.isNotEmpty()) {
            body.put("candidates", JSONArray(candidates.map(::candidateJson)))
        }
        return LocalCalendarResponse(status, body, onceConsumedBySelf = onceConsumedBySelf)
    }
}
