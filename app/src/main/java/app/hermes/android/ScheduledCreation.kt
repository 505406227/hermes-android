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
) {
    override fun toString() = "ScheduledCreation(redacted)"

    companion object {
        fun from(payload: JSONObject): ScheduledCreation {
            fun field(key: String) = (payload.opt(key) as? String)?.trim()?.ifEmpty { null }

            val raw = requireNotNull(field("schedule"))
            val schedule =
                when {
                    raw.startsWith("every ") -> "every ${requireNotNull(cronIntervalMinutes(raw))}m"
                    else -> taskInstant(raw)?.toString() ?: raw
                }
            val delivery = field("deliver")
            return ScheduledCreation(
                name = requireNotNull(field("name")),
                prompt = requireNotNull(field("prompt")),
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
            )
        }
    }
}

internal val CronScheduleKind.usesCronClock: Boolean
    get() = this != CronScheduleKind.INTERVAL && this != CronScheduleKind.ONCE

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
    return JSONObject().apply {
        put("name", title.trim().ifEmpty { taskNameFromPrompt(prompt) })
        put("prompt", prompt)
        put("schedule", serializeCronSchedule(input, zone, Instant.MIN, date))
        put("timezone", timezone)
        put("deliver", deliver)
        put("model", model)
        put("provider", provider)
        if (kind != CronScheduleKind.ONCE) put("repeat", repeat.toIntOrNull())
        if (kind.usesCronClock && catchUp) {
            put("catch_up", true)
            put("grace_minutes", grace)
        }
    }
}
