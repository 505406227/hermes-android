package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.Instant
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

internal enum class MobileActionGrant { Calendar, Reminders }

internal class WritableCalendar(
    val id: Long,
    val label: String,
    val fingerprint: String,
)

internal class MobileActionScope(
    val calendar: WritableCalendar? = null,
) {
    val grant = if (calendar == null) MobileActionGrant.Reminders else MobileActionGrant.Calendar
    val label = calendar?.let { "仅申请向「${it.label}」添加日程" } ?: "仅管理本应用为此 Bot 设置的单次提醒与倒计时"
}

internal sealed interface MobileAction {
    class Event(
        val title: String,
        val start: Instant,
        val end: Instant,
        val notes: String?,
    ) : MobileAction

    class Timer(
        val seconds: Long,
        val label: String,
    ) : MobileAction

    class Alarm(
        val whenDue: Instant,
        val label: String,
    ) : MobileAction

    class Cancel(
        val id: String,
    ) : MobileAction

    data object ListReminders : MobileAction
}

private val directionControl = Regex("[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]")

private fun JSONObject.allowed(vararg fields: String) = keys().asSequence().all { it in fields }

private fun JSONObject.input(
    key: String,
    limit: Int,
    default: String? = null,
): String {
    if (!has(key) && default != null) return default
    val value = get(key) as String
    if (value.isEmpty() && default != null) return default
    require(value.length in 1..limit && value.isNotBlank() && directionControl.find(value) == null)
    require(value.none { it.isISOControl() && !(key == "notes" && it == '\n') })
    return value
}

private fun JSONObject.instant(key: String): Instant =
    OffsetDateTime.parse(input(key, 64)).toInstant().also {
        require(it.nano % 1_000_000 == 0)
        it.toEpochMilli()
    }

private fun localAlarm(
    time: String,
    now: Instant,
    zone: ZoneId,
): Instant {
    require(time.matches(Regex("[0-2][0-9]:[0-5][0-9]")))
    val clock = LocalTime.parse(time)
    val phone = now.atZone(zone)
    val date =
        if (clock >
            phone.toLocalTime()
        ) {
            phone.toLocalDate()
        } else {
            phone.toLocalDate().plusDays(1)
        }
    val local = date.atTime(clock)
    // Ask for an absolute time when the local clock skips or repeats the requested minute.
    return local.toInstant(zone.rules.getValidOffsets(local).single())
}

internal fun MobileTask.action(
    grant: MobileActionGrant,
    alias: String?,
    now: Instant,
    zone: ZoneId,
): MobileAction? =
    runCatching {
        val args = arguments
        if (grant == MobileActionGrant.Calendar) {
            require(operation == "calendar.create" && alias != null && alias.isNotBlank())
            require(args.allowed("calendar_id", "title", "start", "end", "notes"))
            require(!args.has("calendar_id") || args.opt("calendar_id") == alias)
            val start = args.instant("start")
            val end = args.instant("end")
            require(start < end && end > now && end <= start.plusSeconds(31L * 86_400L))
            MobileAction.Event(
                args.input("title", 200),
                start,
                end,
                args.input("notes", 1200, "").ifBlank {
                    null
                },
            )
        } else {
            require(alias == null)
            when (operation) {
                "timers.start" -> {
                    require(args.allowed("duration_seconds", "label"))
                    val seconds = (args.get("duration_seconds") as Number).toDouble()
                    require(seconds in 1.0..86_400.0 && seconds == seconds.toLong().toDouble())
                    MobileAction.Timer(seconds.toLong(), args.input("label", 100, "倒计时"))
                }
                "alarms.create" -> {
                    require(
                        args.allowed("at", "time", "label") && args.has("at") != args.has("time"),
                    )
                    val target =
                        if (args.has("at")) {
                            args.instant("at")
                        } else {
                            localAlarm(args.input("time", 5), now, zone)
                        }
                    require(target > now)
                    MobileAction.Alarm(target, args.input("label", 100, "定时提醒"))
                }
                "alarms.cancel" -> {
                    require(args.allowed("id"))
                    val id = args.input("id", 36)
                    require(UUID.fromString(id).toString() == id)
                    MobileAction.Cancel(id)
                }
                "alarms.list" -> {
                    require(args.length() == 0)
                    MobileAction.ListReminders
                }
                else -> error("unsupported")
            }
        }
    }.getOrNull()

internal class MobileActionReview(
    val title: String,
    val details: String,
    val deadline: Long,
)

internal fun MobileAction.review(
    scope: MobileActionScope,
    zone: ZoneId,
    deadline: Long,
    existing: String?,
): MobileActionReview? {
    val fmt = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX").withZone(zone)

    fun display(instant: Instant) =
        if (instant.nano == 0) {
            fmt.format(instant)
        } else {
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS XXX").withZone(zone).format(instant)
        }
    val whenText = "时区 · ${zone.id}"
    return when (this) {
        is MobileAction.Event ->
            MobileActionReview(
                "添加这条日程？",
                "目标日历 · ${scope.calendar?.label ?: return null}\n$whenText" +
                    "\n${display(start)}\n至 ${display(end)}" +
                    "\n标题 · $title" + (notes?.let { "\n备注 · $it" } ?: "") +
                    "\n\n日历可能会同步到其他设备。仅向 Bot 回报是否写入和请求的时间。",
                deadline,
            )
        is MobileAction.Timer ->
            MobileActionReview(
                "开始本应用倒计时？",
                "$label\n确认后开始 · $seconds 秒\n$whenText\n结束时发送应用通知。",
                deadline,
            )
        is MobileAction.Alarm ->
            MobileActionReview(
                "设置本应用提醒？",
                "$label\n${display(whenDue)}\n$whenText\n仅提醒一次，按系统通知设置响铃。",
                deadline,
            )
        is MobileAction.Cancel -> MobileActionReview("取消这条提醒？", existing ?: return null, deadline)
        MobileAction.ListReminders ->
            MobileActionReview(
                "共享这些应用提醒？",
                "仅发送此 Bot 在本应用设置的提醒编号、标题和时间。\n${existing ?: "暂无提醒"}",
                deadline,
            )
    }
}

internal interface MobileActionDevice {
    fun permitted(): Boolean

    suspend fun describe(
        action: MobileAction,
        zone: ZoneId,
    ): String?

    suspend fun reserve(task: MobileTask): Boolean

    suspend fun execute(
        action: MobileAction,
        zone: ZoneId,
        shown: String?,
        verify: () -> Unit,
    ): JSONObject
}

internal class MobileActionFlow(
    private val scope: MobileActionScope,
    private val device: MobileActionDevice,
    private val confirm: suspend (MobileActionReview) -> Boolean,
    private val millis: () -> Long,
    private val now: () -> Instant = Instant::now,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val expires: Long = Long.MAX_VALUE,
) {
    suspend fun process(
        task: MobileTask,
        alias: String?,
        started: Long,
        access: () -> Unit,
        verifyRemote: suspend () -> Unit,
    ): JSONObject {
        val currentZone = zone()
        val owner = currentCoroutineContext()
        val deadline = minOf(started + 25_000L, expires)

        fun valid() =
            device.permitted() &&
                millis() in started until deadline &&
                zone() == currentZone &&
                task.expiresAt.isFinite() &&
                now().toEpochMilli() < task.expiresAt * 1000

        fun checkAccess() {
            owner.ensureActive()
            access()
            check(valid())
        }

        fun reject(reason: String) = mobileResult("unavailable").put("error", reason)
        owner.ensureActive()
        access()
        if (!valid()) return reject("请求已过期或系统权限不可用")
        val action =
            task.action(scope.grant, alias, now(), currentZone)
                ?: return reject("请求超出本次选择的范围。仅支持单条日程、单次提醒和整数秒倒计时")
        val shown = device.describe(action, currentZone)
        checkAccess()
        val review =
            action.review(scope, currentZone, deadline, shown) ?: return reject("没有找到此 Bot 的提醒")
        val budget = deadline - millis()
        if (budget < 1000 || withTimeoutOrNull(budget) { confirm(review) } != true || !valid()) {
            return reject("未获得本次确认")
        }
        checkAccess()
        verifyRemote()
        checkAccess()
        if (action != MobileAction.ListReminders && !device.reserve(task)) {
            return reject("此请求已处理或结果待核对，未重复执行")
        }
        checkAccess()
        return try {
            val data = device.execute(action, currentZone, shown, ::checkAccess)
            owner.ensureActive()
            access()
            mobileResult("succeeded").put("data", data)
        } catch (stop: CancellationException) {
            throw stop
        } catch (_: Exception) {
            mobileResult("failed").put("error", "操作未完成或结果未确认，请先在手机核对，勿自动重试")
        }
    }
}
