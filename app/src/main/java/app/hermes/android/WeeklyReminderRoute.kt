package app.hermes.android

import android.content.Context
import app.hermes.android.gateway.DurableLocalCalendarIdempotencyLedger
import app.hermes.android.gateway.LocalCalendarClaimResult
import app.hermes.android.gateway.LocalCalendarIdempotencyLedger
import app.hermes.android.gateway.LocalCalendarOwnership
import app.hermes.android.gateway.LocalCalendarReceiptStorage
import app.hermes.android.gateway.LocalCalendarResponse
import app.hermes.android.gateway.SharedPrefsLocalCalendarReceiptStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

internal object WeeklyReminderProtocol {
    const val PLUGIN_ID = "phone_weekly_reminder"
    const val CLIENT_REQUEST_NAME = "reminders.weekly"
    const val CHANNEL = "LOCAL_WEEKLY_REMINDER"
    const val ACCESS_UNAVAILABLE = "Reminder access is unavailable. Check Reminders in Phone data permissions."
}

/** One reminder grant snapshot. Revoking and regranting never resumes an older tool call. */
internal data class WeeklyReminderAccess(
    val subject: MobileGrantSubject,
    val registrationEpoch: Long,
    val sessionEpoch: Long,
    val scopeGeneration: Long?,
    val generation: GrantTransferGeneration,
    val grantIds: Set<String>,
)

internal interface LocalWeeklyReminderRoute {
    fun access(): WeeklyReminderAccess?

    suspend fun execute(
        access: WeeklyReminderAccess,
        owner: PhoneCallScope,
        payload: JSONObject,
        isCancelled: () -> Boolean,
    ): LocalCalendarResponse
}

internal interface WeeklyReminderExecutor {
    fun access(): WeeklyReminderAccess?

    suspend fun create(
        access: WeeklyReminderAccess,
        owner: LocalCalendarOwnership,
        request: JSONObject,
        isCancelled: () -> Boolean,
        beforeWrite: () -> Unit,
    ): LocalCalendarResponse
}

internal fun localWeeklyReminderRoute(
    context: Context,
    storage: AccountStorageScope,
    origin: String,
    account: String,
    profile: String,
    active: () -> Boolean,
): LocalWeeklyReminderRoute {
    val app = context.applicationContext
    val lock = AndroidPhoneLock(app)
    return WeeklyReminderRoute(
        action = weeklyReminderAction(app, storage, origin, account, profile, active),
        ledger = weeklyReminderLedger(SharedPrefsLocalCalendarReceiptStorage(app, account, "phone_weekly_receipts")),
        foreground = { AndroidUpdates.isAppProcessForeground(app) },
        unlocked = lock::unlocked,
    )
}

private val weeklyCallFields = setOf("channel", "call_id", "idempotency_key", "request")
private val weeklyFields = setOf("label", "time", "weekdays", "skip_holidays", "holiday_region")
private val weekdayNames = DayOfWeek.entries.map { it.name.lowercase() }.toSet()
private val weeklyClock = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
private val weeklyFireTime = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,9})?Z""")
private val weeklyCallKey = Regex("[0-9a-f]{64}")

private val unreadableControl = Regex("[\\p{Cc}\\p{Cs}\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]")

private fun String.usableId() =
    length in 1..512 && codePointCount(0, length) <= 256 && isNotBlank() && !unreadableControl.containsMatchIn(this)

private fun JSONObject.weeklyDays(): List<String>? {
    val raw = optJSONArray("weekdays") ?: return null
    if (raw.length() !in 1..7) return null
    val days = List(raw.length()) { raw.opt(it) as? String ?: return null }
    if (!days.all(weekdayNames::contains) || days.distinct().size != days.size) return null
    return days.sorted()
}

private class WeeklyCall(
    val callId: String,
    val key: String,
    val arguments: JSONObject,
    val digest: String,
)

private fun JSONObject.weeklyCall(): WeeklyCall? {
    if (opt("channel") != WeeklyReminderProtocol.CHANNEL || keys().asSequence().any { it !in weeklyCallFields }) return null
    val callId = (opt("call_id") as? String)?.takeIf { it.usableId() } ?: return null
    val key = (opt("idempotency_key") as? String)?.takeIf(weeklyCallKey::matches) ?: return null
    val source = optJSONObject("request") ?: return null
    if (source.keys().asSequence().any { it !in weeklyFields }) return null
    val time = (source.opt("time") as? String)?.takeIf(weeklyClock::matches) ?: return null
    val days = source.weeklyDays() ?: return null
    val label = source.opt("label") as? String ?: return null
    if (label.length > 200 || label.isBlank() || label.codePointCount(0, label.length) > 100 || unreadableControl.containsMatchIn(label)) {
        return null
    }
    val skip = if (source.has("skip_holidays")) source.opt("skip_holidays") as? Boolean ?: return null else false
    if (source.has("holiday_region") != skip) return null
    val region = source.opt("holiday_region") as? String
    if (skip && SUPPORTED_HOLIDAY_REGIONS.none { it.code == region }) return null
    val arguments =
        JSONObject()
            .put("time", time)
            .put("weekdays", JSONArray(days))
            .put("label", label)
            .put("skip_holidays", skip)
    if (skip) arguments.put("holiday_region", region)
    // Hermes task IDs may differ from the native admission. Bind the opaque plugin key to this exact local edit.
    val material =
        JSONArray()
            .put(key)
            .put(time)
            .put(JSONArray(days))
            .put(label)
            .put(skip)
            .put(region.orEmpty())
    return WeeklyCall(callId, key, arguments, phoneTextDigest(material.toString()))
}

private fun weeklyError(
    code: String,
    message: String,
    status: Int = 409,
): LocalCalendarResponse = LocalCalendarResponse(status, JSONObject().put("code", code).put("error", message))

private const val WEEKLY_UNCERTAIN = "The reminder could not be confirmed. Check the reminder list."
private const val WEEKLY_DIGEST = "request_digest"
private val weeklyReceiptFields =
    listOf(
        "id",
        "kind",
        "delivery",
        "state",
        "fire_at",
        "time",
        "weekdays",
        "skip_holidays",
        "holiday_region",
        "timezone",
        "holiday_calendar_through",
    )

private fun JSONObject.weeklyReceipt(): JSONObject =
    JSONObject().also { copy ->
        for (field in weeklyReceiptFields) {
            if (!isNull(field)) copy.put(field, opt(field))
        }
    }

internal fun weeklyReminderLedger(storage: LocalCalendarReceiptStorage): LocalCalendarIdempotencyLedger =
    DurableLocalCalendarIdempotencyLedger(
        storage,
        compactReceipt = { receipt ->
            receipt.body.weeklyReceipt().put(WEEKLY_DIGEST, receipt.body.getString(WEEKLY_DIGEST))
        },
    )

private fun JSONObject.matchesWeeklyPlan(args: JSONObject): Boolean {
    if (opt("state") != "scheduled" || opt("kind") != "alarm" || opt("delivery") != "app_notification") return false
    if (args.opt("time") != opt("time") || args.weeklyDays() != weeklyDays()) return false
    if (args.opt("skip_holidays") != opt("skip_holidays") || args.opt("holiday_region") != opt("holiday_region")) return false
    return try {
        val id = opt("id") as? String ?: return false
        val zone = opt("timezone") as? String ?: return false
        val whenDue = opt("fire_at") as? String ?: return false
        if (!zone.usableId() || !weeklyFireTime.matches(whenDue)) return false
        ZoneId.of(zone)
        // Instant.parse also accepts leap seconds and 24:00. The receipt uses a UTC calendar date and clock.
        if (LocalDateTime.parse(whenDue.dropLast(1)).year == 0) return false
        if (has("holiday_calendar_through")) {
            if (args.opt("holiday_region") !in listOf("CN", "SG")) return false
            val through = opt("holiday_calendar_through") as? String ?: return false
            if (through.length != 10 || LocalDate.parse(through).year == 0) return false
        }
        UUID.fromString(id).toString() == id
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: java.time.DateTimeException) {
        false
    }
}

/** The transport supplies the live account and admission. Only the reminder grant can authorize a schedule. */
internal class WeeklyReminderRoute(
    private val action: WeeklyReminderExecutor,
    private val ledger: LocalCalendarIdempotencyLedger,
    private val foreground: () -> Boolean,
    private val unlocked: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) : LocalWeeklyReminderRoute {
    override fun access(): WeeklyReminderAccess? = action.access()

    private fun unknown() = weeklyError("outcome_unknown", WEEKLY_UNCERTAIN)

    private fun unavailable() = weeklyError("authorization_revoked", WeeklyReminderProtocol.ACCESS_UNAVAILABLE, 403)

    private fun replay(
        response: LocalCalendarResponse,
        call: WeeklyCall,
    ): LocalCalendarResponse {
        val digest = response.body.opt(WEEKLY_DIGEST) as? String ?: return unknown()
        if (digest != call.digest) return weeklyError("call_conflict", "The earlier reminder request had different details.")
        if (response.status != 200 || !response.body.matchesWeeklyPlan(call.arguments)) return unknown()
        return LocalCalendarResponse(200, response.body.weeklyReceipt().put("replayed", true))
    }

    override suspend fun execute(
        access: WeeklyReminderAccess,
        owner: PhoneCallScope,
        payload: JSONObject,
        isCancelled: () -> Boolean,
    ): LocalCalendarResponse =
        withContext(Dispatchers.IO) {
            if (!owner.session.usableId() ||
                !owner.run.id.usableId() ||
                owner.epoch.isBlank() ||
                isCancelled() ||
                action.access() != access
            ) {
                return@withContext unavailable()
            }
            val call =
                payload.weeklyCall()
                    ?: return@withContext weeklyError("invalid_request", "Check the reminder time, weekdays and holiday region.", 400)
            val subject = access.subject
            val ownership =
                LocalCalendarOwnership(
                    subject = subject,
                    sessionId = owner.session,
                    taskId = owner.run.id,
                    turnEpoch = owner.epoch,
                    callId = call.callId,
                    idempotencyKey = call.key,
                    channel = WeeklyReminderProtocol.CHANNEL,
                    inForeground = foreground(),
                    screenUnlocked = unlocked(),
                )
            // A reconnect can change the socket epoch without creating a new admission.
            val slot = listOf(subject.storageKey(), owner.session, owner.run.id, call.callId).joinToString("\u0000")
            val claim =
                try {
                    ledger.claimOrGet(slot, now())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return@withContext weeklyError("storage_unavailable", "Could not save a reminder receipt. Check phone storage.", 503)
                }
            when (claim) {
                is LocalCalendarClaimResult.Replay -> {
                    currentCoroutineContext().ensureActive()
                    if (isCancelled() || action.access() != access) return@withContext unavailable()
                    return@withContext replay(claim.response, call)
                }
                is LocalCalendarClaimResult.PreviousUnknown, LocalCalendarClaimResult.AlreadyInFlight -> return@withContext unknown()
                LocalCalendarClaimResult.Claimed -> Unit
            }
            runClaimed(slot, access, ownership, call, isCancelled)
        }

    private suspend fun runClaimed(
        slot: String,
        access: WeeklyReminderAccess,
        owner: LocalCalendarOwnership,
        call: WeeklyCall,
        isCancelled: () -> Boolean,
    ): LocalCalendarResponse {
        var attempted = false
        var confirmed: LocalCalendarResponse? = null
        try {
            val context = currentCoroutineContext()
            context.ensureActive()
            if (isCancelled() || action.access() != access) return unavailable()
            val result =
                action.create(access, owner, JSONObject(call.arguments.toString()), isCancelled) {
                    context.ensureActive()
                    if (isCancelled()) throw CancellationException("Reminder cancelled")
                    attempted = true
                }
            if (result.committed || result.status in 200..299 || result.body.opt("code") == "outcome_unknown") attempted = true
            if (result.committed &&
                result.status == 200 &&
                result.body.opt("label") == call.arguments.opt("label") &&
                result.body.matchesWeeklyPlan(call.arguments)
            ) {
                val body = result.body.weeklyReceipt().put("label", call.arguments.opt("label"))
                val accepted = result.copy(body = body)
                confirmed = accepted
                return accepted
            }
            return if (attempted) unknown().copy(onceConsumedBySelf = result.onceConsumedBySelf) else result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return if (attempted) unknown() else weeklyError("bridge_error", "Could not prepare the reminder.", 503)
        } finally {
            // If settlement fails, the durable in-flight marker still prevents a second write.
            try {
                val result = confirmed
                when {
                    result != null -> {
                        val body = result.body.weeklyReceipt().put(WEEKLY_DIGEST, call.digest)
                        ledger.complete(slot, result.copy(body = body), now())
                    }
                    attempted -> ledger.recordUnknown(slot, "outcome_unknown", WEEKLY_UNCERTAIN, now())
                    else -> ledger.abortBeforeCommit(slot)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The actual Android result, if available, remains authoritative.
            }
        }
    }
}
