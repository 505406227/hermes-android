package app.hermes.android

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

/** Only fields that the create request actually sends belong to its identity.
 * The selected editor, pause mode and hidden controls must not bypass an unresolved POST. */
internal data class ScheduledCreation(
    val name: String,
    val prompt: String,
    val schedule: String,
    val timezone: String?,
    val deliver: String,
    val model: String?,
    val provider: String?,
    val repeat: Int?,
    val catchUp: Boolean?,
    val grace: Int?,
    val script: String? = null,
    val noAgent: Boolean = false,
) {
    override fun toString() = "ScheduledCreation(redacted)"

    companion object {
        fun from(payload: JSONObject): ScheduledCreation {
            fun field(key: String) = (payload.opt(key) as? String)?.trim()?.ifEmpty { null }

            val raw = requireNotNull(field("schedule"))
            val schedule =
                when {
                    raw.startsWith("every ") ->
                        cronIntervalMinutes(raw)?.let { "every ${it}m" } ?: raw
                    else -> taskInstant(raw)?.toString() ?: raw
                }
            val delivery = field("deliver")
            val scriptValue = field("script")
            val isNoAgent = payload.opt("no_agent") == true
            val isScriptOnly = isNoAgent && !scriptValue.isNullOrBlank()
            val promptValue = field("prompt") ?: if (isScriptOnly) "" else throw IllegalArgumentException("prompt required")
            return ScheduledCreation(
                name = requireNotNull(field("name")),
                prompt = promptValue,
                schedule = schedule,
                timezone = field("timezone"),
                deliver =
                    if (isLocalCronDeliver(
                            delivery,
                        )
                    ) {
                        CRON_DELIVER_LOCAL
                    } else {
                        requireNotNull(delivery)
                    },
                model = field("model"),
                provider = field("provider"),
                repeat = payload.nativeInteger("repeat")?.toInt(),
                catchUp = payload.opt("catch_up") as? Boolean,
                grace = payload.nativeInteger("grace_minutes")?.toInt(),
                script = scriptValue,
                noAgent = isNoAgent,
            )
        }
    }
}

internal val CronScheduleKind.usesCronClock: Boolean
    get() = this != CronScheduleKind.INTERVAL && this != CronScheduleKind.ONCE

/** Single source of truth for whether a visual or raw schedule uses a wall-clock cron expression. */
internal fun effectiveScheduleUsesCronClock(
    useRawSchedule: Boolean,
    rawScheduleExpr: String,
    visualKind: CronScheduleKind,
): Boolean {
    if (!useRawSchedule) return visualKind.usesCronClock
    val trimmed = rawScheduleExpr.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.startsWith("@")) {
        return trimmed.lowercase() in setOf("@yearly", "@annually", "@monthly", "@weekly", "@daily", "@midnight", "@hourly")
    }
    if (Regex("""^(?:every|in)\s+[1-9][0-9]*\s*[smhdw]$""", RegexOption.IGNORE_CASE).matches(trimmed)) {
        return false
    }
    if (taskInstant(trimmed) != null) return false
    return trimmed.split(Regex("\\s+")).size == 5
}

/** Single source of truth for whether a visual or raw schedule can repeat across runs. */
internal fun effectiveScheduleIsRecurring(
    useRawSchedule: Boolean,
    rawScheduleExpr: String,
    visualKind: CronScheduleKind,
): Boolean {
    if (!useRawSchedule) return visualKind != CronScheduleKind.ONCE
    val trimmed = rawScheduleExpr.trim()
    if (trimmed.isEmpty()) return false
    if (effectiveScheduleUsesCronClock(true, trimmed, visualKind)) return true
    return Regex("""^every\s+[1-9][0-9]*\s*[smhdw]$""", RegexOption.IGNORE_CASE).matches(trimmed)
}

/** Single source of truth for cron catch_up and grace_minutes wire semantics across drafts, editor, and payloads. */
internal fun resolveCronCatchUpAndGrace(
    usesCronClock: Boolean,
    catchUpEnabled: Boolean,
    catchUpUnlimited: Boolean,
    graceMinutes: Int,
): Pair<Boolean?, Int?> {
    if (!usesCronClock) return null to null
    return when {
        catchUpEnabled && catchUpUnlimited -> true to null
        catchUpEnabled -> false to graceMinutes.coerceIn(1, 1440)
        else -> false to 0
    }
}

/** Rebuild an older persisted submission without applying today's date or phone zone to it. */
internal fun ScheduledDraft.creationFields(): JSONObject {
    val input =
        CronScheduleInput(
            kind = kind,
            hour = time.hour,
            minute = time.minute,
            weekdays = weekdays,
            dayOfMonth = day,
            intervalValue = interval,
            intervalUnit = unit,
        )
    val zone = (timezone ?: phoneZone)?.let(ZoneId::of) ?: ZoneId.systemDefault()
    val cleanScript = script?.trim()?.takeIf(String::isNotEmpty)
    val hasRaw = !rawScheduleExpr.isNullOrBlank()
    val activeUsesCronClock = effectiveScheduleUsesCronClock(hasRaw, rawScheduleExpr.orEmpty(), kind)
    val isRecurring = effectiveScheduleIsRecurring(hasRaw, rawScheduleExpr.orEmpty(), kind)
    val (catchUpWire, graceWire) =
        resolveCronCatchUpAndGrace(
            usesCronClock = activeUsesCronClock,
            catchUpEnabled = catchUp,
            catchUpUnlimited = catchUpUnlimited,
            graceMinutes = grace,
        )
    return JSONObject().apply {
        put("name", title.trim().ifEmpty { taskNameFromPrompt(prompt.ifBlank { cleanScript.orEmpty() }) })
        put("prompt", prompt)
        put(
            "schedule",
            rawScheduleExpr?.trim()?.takeIf(String::isNotEmpty)
                ?: serializeCronSchedule(input, zone, Instant.MIN, date),
        )
        put("timezone", timezone)
        put("deliver", deliver)
        put("model", model)
        put("provider", provider)
        if (isRecurring) put("repeat", repeat.toIntOrNull())
        if (catchUpWire != null) put("catch_up", catchUpWire)
        if (graceWire != null) put("grace_minutes", graceWire)
        if (cleanScript != null) put("script", cleanScript)
        if (noAgent) put("no_agent", true)
    }
}
