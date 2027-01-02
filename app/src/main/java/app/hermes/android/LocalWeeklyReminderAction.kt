package app.hermes.android

import android.content.Context
import androidx.annotation.StringRes
import app.hermes.android.gateway.LocalCalendarConfirmationHub
import app.hermes.android.gateway.LocalCalendarConfirmationRequest
import app.hermes.android.gateway.LocalCalendarConfirmer
import app.hermes.android.gateway.LocalCalendarOwnership
import app.hermes.android.gateway.LocalCalendarResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

internal fun weeklyReminderAction(
    context: Context,
    storage: AccountStorageScope,
    origin: String,
    account: String,
    profile: String,
    active: () -> Boolean,
): WeeklyReminderExecutor {
    val app = context.applicationContext
    val registration = MobileRegistration(app, storage, profile, previous = false)
    val phone = AndroidPhoneLock(app)
    return LocalWeeklyReminderAction(
        store = MobileGrantStore.forContext(app),
        registration = {
            if (!active() || storage.identity != account) {
                null
            } else {
                try {
                    val epoch = registration.sessionEpoch
                    val device = registration.activeDeviceId
                    if (device.isNullOrBlank() || registration.paused || epoch != registration.sessionEpoch) {
                        null
                    } else {
                        RegisteredReminderDevice(MobileGrantSubject(origin, account, device, profile), epoch)
                    }
                } catch (_: ClassCastException) {
                    // A damaged registration is never evidence of a pairing.
                    null
                }
            }
        },
        alarms = { AndroidMobileAlarmRequestHandler(app, it) },
        inForeground = { AndroidUpdates.isAppProcessForeground(app) },
        unlocked = phone::unlocked,
        locale = { resolveTakeoverLocale(app) },
        context = app,
    )
}

internal data class RegisteredReminderDevice(
    val subject: MobileGrantSubject,
    val sessionEpoch: Long,
)

private const val ACTION = "alarms.create"

private enum class Refusal(
    val code: String,
    val status: Int,
    val english: String,
    @StringRes val stringRes: Int,
    val outcome: MobileExecutionStatus = MobileExecutionStatus.DENIED,
) {
    INVALID(
        "invalid_request",
        400,
        "The reminder time, weekdays or holiday rule could not be verified.",
        R.string.sys_misc_weekly_refusal_invalid,
    ),
    GRANT(
        "authorization_required",
        403,
        "The Bot needs permission to create recurring reminders.",
        R.string.sys_misc_weekly_refusal_grant,
    ),
    REVOKED(
        "authorization_revoked",
        403,
        "Phone access or registration changed.",
        R.string.sys_misc_weekly_refusal_revoked,
        MobileExecutionStatus.CANCELLED_BY_REVOCATION,
    ),
    PERMISSION(
        "permission_required",
        403,
        "Check notification and exact alarm permissions for the app.",
        R.string.sys_misc_weekly_refusal_permission,
    ),
    CAPACITY(
        "capacity_reached",
        409,
        "The Bot's reminder list is full. Wait for a reminder or cancel one you no longer need.",
        R.string.sys_misc_weekly_refusal_capacity,
        MobileExecutionStatus.FAILED,
    ),
    STALE(
        "stale_schedule",
        409,
        "The first reminder time passed or the time zone changed. No reminder was created.",
        R.string.sys_misc_weekly_refusal_stale,
        MobileExecutionStatus.FAILED,
    ),
    CHECK(
        "check_unavailable",
        503,
        "The phone could not verify local reminders. No reminder was created.",
        R.string.sys_misc_weekly_refusal_check,
        MobileExecutionStatus.FAILED,
    ),
    FOREGROUND(
        "confirmation_unavailable",
        409,
        "Unlock the phone and return to the original conversation.",
        R.string.sys_misc_weekly_refusal_foreground,
    ),
    TIMEOUT(
        "confirmation_unavailable",
        408,
        "Confirmation timed out. No reminder was created.",
        R.string.sys_misc_weekly_refusal_timeout,
        MobileExecutionStatus.TIMED_OUT,
    ),
    DECLINED(
        "user_cancelled",
        409,
        "The user declined to create the reminder.",
        R.string.sys_misc_weekly_refusal_declined,
        MobileExecutionStatus.CANCELLED_BY_USER,
    ),
    STOPPED(
        "cancelled",
        409,
        "The task stopped.",
        R.string.sys_misc_weekly_refusal_stopped,
        MobileExecutionStatus.CANCELLED_BY_USER,
    ),
    FAILED(
        "bridge_error",
        500,
        "The phone could not prepare the reminder.",
        R.string.sys_misc_weekly_refusal_failed,
        MobileExecutionStatus.FAILED,
    ),
    UNKNOWN(
        "outcome_unknown",
        500,
        "Could not confirm creation. Check the phone's reminder list.",
        R.string.sys_misc_weekly_refusal_unknown,
        MobileExecutionStatus.FAILED,
    ),
    ;

    fun message(
        context: Context,
        locale: HermesLocale,
    ): String = context.forHermesLocale(locale).resources.getString(stringRes)

    fun response(consumed: Boolean = false) =
        LocalCalendarResponse(status, JSONObject().put("code", code).put("error", english), onceConsumedBySelf = consumed)
}

private fun ReminderRefusal.weeklyRefusal(): Refusal =
    when (this) {
        ReminderRefusal.CAPACITY -> Refusal.CAPACITY
        ReminderRefusal.PERMISSION -> Refusal.PERMISSION
        ReminderRefusal.STALE -> Refusal.STALE
        ReminderRefusal.INVALID_RULE -> Refusal.INVALID
        ReminderRefusal.UNAVAILABLE -> Refusal.CHECK
    }

private fun MobileScopedAction.AlarmCreate.weeklyReview(
    locale: HermesLocale,
    zone: ZoneId,
    deadline: Long,
    reason: ConfirmationReason,
    reasonText: String,
    context: Context,
): MobileActionReview {
    val res = context.forHermesLocale(locale).resources
    if (locale == HermesLocale.ZH_CN) {
        return review(zone, deadline, reason, reasonText, existing = null, locale = locale, resources = res)
    }

    fun isolate(value: String) = if (locale.isRtl) "\u2068$value\u2069" else value

    val daySep =
        when (locale) {
            HermesLocale.AR -> "، "
            HermesLocale.JA -> "、"
            else -> ", "
        }
    val dayLocale = locale.pinnedResourceLocale()
    val days =
        DayOfWeek.entries
            .filter { it.name.lowercase() in alarm.weekdays }
            .joinToString(daySep) { it.getDisplayName(TextStyle.FULL, dayLocale) }
    val first = isolate(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX", Locale.ROOT).withZone(zone).format(alarm.whenDue))
    val local = isolate(requireNotNull(alarm.localTime))
    val details =
        buildList {
            add(reasonText)
            add(isolate(alarm.label))
            add(res.getString(R.string.sys_misc_weekly_review_schedule, days, local))
            add(res.getString(R.string.sys_misc_weekly_review_first, first))
            add(isolate(zone.id))
            if (alarm.skipHolidays) {
                val region = requireNotNull(alarm.holidayRegion)
                add(res.getString(R.string.sys_misc_weekly_review_skip_holidays, isolate(region)))
                weeklyHolidayYears(region)?.last?.let { year ->
                    add(res.getString(R.string.sys_misc_weekly_review_holiday_pause, year))
                }
            }
            add(res.getString(R.string.sys_misc_weekly_review_delivery))
        }
    val title = res.getString(R.string.sys_misc_weekly_review_title)
    return MobileActionReview(title, details.joinToString("\n"), deadline, reason)
}

private fun MobileAction.Alarm.confirmationReason(
    locale: HermesLocale,
    zone: ZoneId,
    ambiguous: Boolean,
    context: Context,
): String {
    val res = context.forHermesLocale(locale).resources
    return when {
        !ambiguous -> res.getString(R.string.sys_misc_weekly_confirm_setting)
        whenDue.atZone(zone).toLocalTime() == LocalTime.parse(localTime) ->
            res.getString(R.string.sys_misc_weekly_confirm_dst_repeat)
        else -> res.getString(R.string.sys_misc_weekly_confirm_dst_skip)
    }
}

private class Refused(
    val reason: Refusal,
) : RuntimeException()

internal class LocalWeeklyReminderAction(
    private val store: MobileGrantStore,
    private val registration: () -> RegisteredReminderDevice?,
    private val alarms: (MobileGrantSubject) -> MobileAlarmRequestHandler,
    private val inForeground: () -> Boolean,
    private val unlocked: () -> Boolean,
    private val locale: () -> HermesLocale,
    private val confirmer: LocalCalendarConfirmer = LocalCalendarConfirmationHub,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val context: Context,
) : WeeklyReminderExecutor {
    private val coordinator = MobileExecutionCoordinator(store, now)
    private val policy = MobileGrantPolicyEngine(store, coordinator)

    override fun access(): WeeklyReminderAccess? {
        val device = registration() ?: return null
        val subject = device.subject
        val epoch = store.sessionEpochFor(subject)
        val cap = store.activeSessionScopeCap(subject)
        val generation = store.transferGeneration(subject, MobileCapability.REMINDERS) ?: return null
        if (store.isRetired(subject) || store.isUnreadable(subject)) return null
        if (cap != null && (ACTION !in cap.allowedOperations || MobileCapability.REMINDERS !in cap.allowedCapabilities)) return null
        val grants = store.activeGrantsFor(subject, now()).filter { it.capability == MobileCapability.REMINDERS }
        if (grants.any {
                it.duration == MobileGrantDuration.DENY &&
                    (it.allowedOperations.isEmpty() || MobileOperationType.CREATE in it.allowedOperations)
            }
        ) {
            return null
        }
        val ids =
            grants
                .filter { grant ->
                    grant.duration != MobileGrantDuration.DENY &&
                        MobileOperationType.CREATE in grant.effectiveSupportedOperations() &&
                        grant.dataScope.allReminders &&
                        grant.dataScope.allowRecurringReminders &&
                        grant.dataScope.extraConstraints.isEmpty()
                }.map { it.grantId }
                .toSet()
        if (ids.isEmpty()) return null
        return WeeklyReminderAccess(subject, device.sessionEpoch, epoch, cap?.generation, generation, ids)
    }

    override suspend fun create(
        access: WeeklyReminderAccess,
        owner: LocalCalendarOwnership,
        request: JSONObject,
        isCancelled: () -> Boolean,
        beforeWrite: () -> Unit,
    ): LocalCalendarResponse {
        val context = currentCoroutineContext()
        if (!context.isActive || isCancelled()) return Refusal.STOPPED.response()
        val device = registration() ?: return Refusal.GRANT.response()
        val subject = device.subject
        if (!subject.matches(owner.subject) || owner.channel != WeeklyReminderProtocol.CHANNEL) return Refusal.REVOKED.response()
        // The ledger claim can wait for storage. A replacement grant is for later requests only.
        if (device.sessionEpoch != access.registrationEpoch || subject != access.subject || access != this.access()) {
            return Refusal.REVOKED.response()
        }
        val cap = store.activeSessionScopeCap(subject)
        if (cap?.generation != access.scopeGeneration) return Refusal.REVOKED.response()
        val start = now()
        val timeZone = zone()
        val parsed = parseScopedAlarm(request, Instant.ofEpochMilli(start), timeZone) ?: return Refusal.INVALID.response()
        val action = parsed.action as? MobileScopedAction.AlarmCreate ?: return Refusal.INVALID.response()
        if (action.systemClock || action.alarm.weekdays.isEmpty()) return Refusal.INVALID.response()
        val handler = alarms(subject)
        val blocked = handler.scheduleRefusal()
        if (blocked != null && blocked != ReminderRefusal.PERMISSION) return blocked.weeklyRefusal().response()
        val language = locale()
        val localizedRes = this@LocalWeeklyReminderAction.context.forHermesLocale(language).resources
        val requestAccess =
            MobileActionAccessRequest(
                subject = subject,
                capability = action.capability,
                operation = action.operation,
                actionName = ACTION,
                requestId = "weekly-" + phoneTextDigest(owner.scopedIdempotencyKey()),
                nowWallMs = start,
                taskId = owner.taskId,
                sessionId = owner.sessionId,
                requestedRecurringReminder = true,
                substantiveAmbiguity =
                    parsed.substantiveAmbiguity?.let {
                        action.alarm.confirmationReason(
                            language,
                            timeZone,
                            ambiguous = true,
                            context = this@LocalWeeklyReminderAction.context,
                        )
                    },
                inForeground = owner.inForeground && inForeground(),
                screenUnlocked = owner.screenUnlocked && unlocked(),
                osPermissionGranted = blocked == null,
            )
        val decision = policy.evaluate(requestAccess)
        val grant =
            when (decision) {
                is MobileGrantDecision.Deny ->
                    return when (decision.reason) {
                        DenialReason.OS_PERMISSION_MISSING -> Refusal.PERMISSION.response()
                        DenialReason.REVOKED -> Refusal.REVOKED.response()
                        else -> Refusal.GRANT.response()
                    }
                is MobileGrantDecision.AllowAutonomous -> decision.grant
                is MobileGrantDecision.RequireConfirmation -> decision.grant ?: return Refusal.GRANT.response()
            }
        if (grant.grantId !in access.grantIds) return Refusal.REVOKED.response()
        if (!grant.coversRequestAt(requestAccess, start)) {
            return (if (requestAccess.inForeground && requestAccess.screenUnlocked) Refusal.GRANT else Refusal.FOREGROUND).response()
        }
        val confirmation =
            when {
                decision is MobileGrantDecision.RequireConfirmation ->
                    decision.copy(
                        detail =
                            requestAccess.substantiveAmbiguity
                                ?: action.alarm.confirmationReason(
                                    language,
                                    timeZone,
                                    ambiguous = false,
                                    context = this@LocalWeeklyReminderAction.context,
                                ),
                    )
                cap?.requirePerActionConfirmation == true ->
                    MobileGrantDecision.RequireConfirmation(
                        ConfirmationReason.USER_ALWAYS_ASK,
                        grant,
                        localizedRes.getString(R.string.sys_misc_weekly_session_confirm),
                    )
                else -> null
            }
        val handle =
            coordinator.begin(
                request = requestAccess,
                grant = grant,
                autonomous = confirmation == null,
                scopeSummary = localizedRes.getString(R.string.sys_misc_weekly_scope_summary),
                initialStatus = if (confirmation == null) MobileExecutionStatus.RUNNING else MobileExecutionStatus.AWAITING_CONFIRMATION,
                expectedSubjectGeneration = access.generation.subject,
                expectedCapabilityGeneration = access.generation.capability,
                expectedGrant = grant,
            ) ?: return Refusal.REVOKED.response()
        val deadline = start + 165_000L

        fun refusal(): Refusal? =
            when {
                !context.isActive || isCancelled() -> Refusal.STOPPED
                handle.isCancelled &&
                    coordinator.entriesFor(subject).any {
                        it.entryId == handle.entryId &&
                            it.status == MobileExecutionStatus.CANCELLED_BY_USER
                    } -> Refusal.STOPPED
                device != registration() ||
                    access.sessionEpoch != store.sessionEpochFor(subject) ||
                    store.activeSessionScopeCap(subject)?.generation != access.scopeGeneration ||
                    !coordinator.isHandleValid(handle) -> Refusal.REVOKED
                (!inForeground() && (confirmation != null || !grant.allowBackground || cap?.allowBackground == false)) ||
                    (!unlocked() && (confirmation != null || !grant.allowBackground || !grant.allowScreenLocked)) -> Refusal.FOREGROUND
                timeZone != zone() || now() >= action.alarm.whenDue.toEpochMilli() -> Refusal.STALE
                else -> handler.scheduleRefusal()?.weeklyRefusal()
            }

        fun verify() {
            refusal()?.let { throw Refused(it) }
        }

        var writing = false

        fun fail(reason: Refusal): LocalCalendarResponse {
            val failure = if (writing) Refusal.UNKNOWN else reason
            val message = failure.message(this@LocalWeeklyReminderAction.context, language)
            coordinator.completeFailed(handle, message, failure.outcome, outcomeIfStopped = message)
            return failure.response(handle.consumedBySelf.get())
        }

        try {
            verify()
            if (confirmation != null) {
                val review =
                    action.weeklyReview(
                        language,
                        timeZone,
                        deadline,
                        confirmation.reason,
                        confirmation.detail,
                        this@LocalWeeklyReminderAction.context,
                    )
                val prompt =
                    LocalCalendarConfirmationRequest(
                        requestAccess.requestId,
                        owner,
                        action.operation,
                        ACTION,
                        review,
                        confirmation.copy(review = review),
                    )
                val result = withTimeoutOrNull(deadline - now()) { confirmer.confirm(prompt) { now() >= deadline || refusal() != null } }
                if (result == null || now() >= deadline) return fail(Refusal.TIMEOUT)
                verify()
                if (!result.approved) return fail(if (result.reasonCode == "user_cancelled") Refusal.DECLINED else Refusal.FOREGROUND)
                if (!coordinator.markRunning(handle)) return fail(Refusal.REVOKED)
            }
            val receipt =
                handler.createAlarm(action.alarm) {
                    verify()
                    // The alarm handler checks again before each storage and platform write.
                    if (!writing) {
                        if (!coordinator.consumeOnceGrantIfNeeded(handle)) throw Refused(Refusal.REVOKED)
                        verify()
                        beforeWrite()
                        writing = true
                        verify()
                    }
                }
            coordinator.completeSucceeded(
                handle,
                localizedRes.getString(R.string.sys_misc_weekly_created),
                outcomeIfStopped = localizedRes.getString(R.string.sys_misc_weekly_created_stopped),
            )
            return LocalCalendarResponse(200, receipt, committed = true, onceConsumedBySelf = handle.consumedBySelf.get())
        } catch (cancelled: CancellationException) {
            fail(Refusal.STOPPED)
            throw cancelled
        } catch (rejected: Refused) {
            return fail(rejected.reason)
        } catch (refused: ReminderScheduleRefused) {
            return fail(refused.reason.weeklyRefusal())
        } catch (_: PreWriteRefusalException) {
            return fail(Refusal.CHECK)
        } catch (_: Exception) {
            return fail(Refusal.FAILED)
        }
    }
}
