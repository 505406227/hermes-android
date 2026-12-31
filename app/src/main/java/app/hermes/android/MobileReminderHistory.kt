package app.hermes.android

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private const val RECENT_LIMIT = 32
private const val RECENT_PREFIX = "recent:"
internal const val MOBILE_REMINDER_RETENTION = 24L * 60 * 60 * 1000

internal enum class MobileReminderOutcome(
    val label: String,
) {
    Submitted("已提交通知，实际提醒由系统决定"),
    Inactive("原账号未在使用，未通知"),
    Revoked("此 Bot 已不可用，未通知"),
    Unverified("无法核实此 Bot 的权限，未通知"),
    Blocked("未允许提醒通知"),
    Rebooted("手机已重启，原定时已失效"),
    Interrupted("系统定时不可用，提醒已失效"),
    Expired("本次提醒已过期，未补发通知"),
    Unknown("未能确认通知是否送达"),
}

/** Muting notifications does not withdraw an existing weekly plan. Never bypass the owner or exact-alarm checks. */
internal fun MobileReminderOutcome?.weeklyDenial() = this?.takeUnless { it == MobileReminderOutcome.Blocked }

internal fun MobileReminderOutcome?.pausesWeeklyPlan() = this == MobileReminderOutcome.Inactive || this == MobileReminderOutcome.Unverified

/** Kept outside the active alarm list. Never exposed by alarms.list or forwarded to the Bot. */
internal class MobileReminderRecord(
    val item: MobileReminder,
    val outcome: MobileReminderOutcome,
    val dueAt: Long?,
    val closedAt: Long,
) {
    val key get() = key(item.id)

    fun recent(now: Long) = closedAt > 0 && now >= closedAt && now - closedAt < MOBILE_REMINDER_RETENTION

    fun summary(zone: ZoneId): String {
        val format = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX").withZone(zone)
        val whenText = dueAt?.let { format.format(Instant.ofEpochMilli(it)) } ?: "原定时间不可核实"
        val kind = if (item.alarm) "提醒" else "倒计时"
        val suffix = item.id.takeLast(6)
        return "$kind · ${item.label}\n$whenText · ${zone.id}\n${outcome.label} · 尾号 $suffix"
    }

    fun encode(): String =
        JSONObject()
            .put("item", item.encode())
            .put("outcome", outcome.name)
            .put("due_at", dueAt)
            .put("closed_at", closedAt)
            .toString()

    companion object {
        fun key(id: String) = RECENT_PREFIX + id

        fun decode(
            key: String,
            raw: String,
        ): MobileReminderRecord? =
            runCatching {
                require(key.startsWith(RECENT_PREFIX))
                val data = StrictJsonReader(raw, maxDepth = 2, maxKeys = 4).read() as JSONObject
                MobileReminderRecord(
                    requireNotNull(
                        MobileReminder.decode(key.removePrefix(RECENT_PREFIX), data.nativeText("item")),
                    ),
                    MobileReminderOutcome.valueOf(data.nativeText("outcome")),
                    data.nativeInteger("due_at"),
                    requireNotNull(data.nativeInteger("closed_at")),
                )
            }.getOrNull()
    }
}

internal class MobileReminderHistory(
    raw: Map<String, *>,
    now: Long,
    newRecords: List<MobileReminderRecord> = emptyList(),
) {
    val changes = mutableMapOf<String, Any?>()
    private val kept: List<MobileReminderRecord>

    init {
        val records = mutableMapOf<String, MobileReminderRecord>()
        for ((key, value) in raw) {
            if (!key.startsWith(RECENT_PREFIX)) continue
            val row = (value as? String)?.let { MobileReminderRecord.decode(key, it) }
            if (row != null && row.recent(now)) records[key] = row else changes[key] = null
        }
        for (row in newRecords) {
            if (!row.recent(now)) continue
            records[row.key] = row
            changes[row.key] = row.encode()
        }
        kept =
            records.values.groupBy { it.item.owner }.values.flatMap { rows ->
                val latest = rows.sortedByDescending { it.closedAt }
                for (row in latest.drop(RECENT_LIMIT)) changes[row.key] = null
                latest.take(RECENT_LIMIT)
            }
    }

    fun forOwner(owner: String) = kept.filter { it.item.owner == owner }
}

internal class MobileReminderRecipient(
    val account: Any,
    val owner: String,
    val grant: PhoneProfileAccess,
    val confirmed: Boolean?,
)

/** Keep the same login and grant through posting or renewal, even after a rapid regrant. */
internal class MobileReminderAccess(
    private val entry: MobileReminder,
    private val current: () -> MobileReminderRecipient?,
    private val notificationsAllowed: () -> Boolean,
    private val scheduled: () -> Boolean = { true },
) {
    private val original = current()?.takeIf { it.owner == entry.owner }

    fun unavailable(): MobileReminderOutcome? {
        if (!scheduled()) return MobileReminderOutcome.Interrupted
        val owner = original ?: return MobileReminderOutcome.Inactive
        val actor = current() ?: return MobileReminderOutcome.Inactive
        return when {
            actor.account !== owner.account || actor.owner != entry.owner ->
                MobileReminderOutcome.Inactive
            !owner.grant.current ||
                actor.grant !== owner.grant ||
                owner.confirmed == false ||
                actor.confirmed == false -> MobileReminderOutcome.Revoked
            owner.confirmed == null || actor.confirmed == null -> MobileReminderOutcome.Unverified
            !notificationsAllowed() -> MobileReminderOutcome.Blocked
            else -> null
        }
    }

    /** A successful notify() only indicates submission to Android, never that someone saw it. */
    fun deliver(
        post: () -> Unit,
        retract: () -> Unit,
    ): MobileReminderOutcome {
        unavailable()?.let { return it }
        return try {
            post()
            unavailable()?.let {
                retract()
                return it
            }
            MobileReminderOutcome.Submitted
        } catch (_: Exception) {
            runCatching(retract)
            if (runCatching(
                    notificationsAllowed,
                ).getOrDefault(true)
            ) {
                MobileReminderOutcome.Unknown
            } else {
                MobileReminderOutcome.Blocked
            }
        }
    }
}

internal fun deliverMobileReminder(
    entry: MobileReminder,
    current: () -> MobileReminderRecipient?,
    notificationsAllowed: () -> Boolean,
    post: () -> Unit,
    retract: () -> Unit,
): MobileReminderOutcome = MobileReminderAccess(entry, current, notificationsAllowed).deliver(post, retract)
