package app.hermes.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId

internal const val MOBILE_REPLY_MILLIS = 30_000L
private const val MOBILE_DECISION_MILLIS = 25_000L
private const val MIN_DECISION_MILLIS = 1_000L

internal data class MobileCalendarReview(
    val range: MobileRange,
    val deadline: Long,
) {
    fun secondsLeft(elapsed: Long) = ((deadline - elapsed).coerceIn(0L, MOBILE_DECISION_MILLIS) + 999L) / 1_000L
}

internal class MobileRequestProcessor(
    private val alias: String?,
    private val clock: () -> Long,
    private val checkAccess: () -> Unit,
    private val confirm: suspend (MobileCalendarReview) -> Boolean,
    private val location: MobileLocationFlow? = null,
    private val read: suspend (MobileRange) -> JSONObject,
) {
    private val seen = mutableSetOf<String>()

    suspend fun process(
        task: MobileTask,
        started: Long,
        beforeLocationRead: suspend () -> Unit = {},
    ): JSONObject {
        currentCoroutineContext().ensureActive()
        checkAccess()
        val elapsed = clock() - started
        check(elapsed in 0 until MOBILE_REPLY_MILLIS)
        check(seen.add(task.id))
        val budget = MOBILE_DECISION_MILLIS - elapsed
        if (task.operation == "location.current") {
            val answer =
                if (location == null || task.arguments.length() != 0 || budget < MIN_DECISION_MILLIS) {
                    null
                } else {
                    withTimeoutOrNull(budget) { location.answer(started + MOBILE_DECISION_MILLIS, checkAccess, beforeLocationRead) }
                }
            currentCoroutineContext().ensureActive()
            checkAccess()
            return answer ?: mobileResult("unavailable").put("error", "本次未共享位置")
        }
        val range = alias?.let(task::range)
        if (range == null ||
            budget < MIN_DECISION_MILLIS ||
            withTimeoutOrNull(budget) { confirm(MobileCalendarReview(range, started + MOBILE_DECISION_MILLIS)) } != true ||
            clock() - started >= MOBILE_DECISION_MILLIS
        ) {
            return mobileResult("unavailable").put("error", "未获本次忙闲共享许可或查询范围无效")
        }
        currentCoroutineContext().ensureActive()
        checkAccess()
        val result = read(range)
        currentCoroutineContext().ensureActive()
        checkAccess()
        check(clock() - started < MOBILE_REPLY_MILLIS)
        return result
    }
}

internal class MobileTask(
    val id: String,
    val lease: String,
    val operation: String,
    val arguments: JSONObject,
    val expiresAt: Double = Double.POSITIVE_INFINITY,
) {
    fun range(alias: String): MobileRange? {
        if (operation != "calendar.events") return null
        if (arguments.keys().asSequence().any { it != "calendar_ids" && it != "start" && it != "end" }) return null
        if (arguments.has("calendar_ids")) {
            val ids = arguments.optJSONArray("calendar_ids") ?: return null
            if (ids.length() != 1 || ids.get(0) != alias) return null
        }
        return runCatching {
            fun parse(key: String) = OffsetDateTime.parse(arguments.get(key) as String).toInstant().toEpochMilli()
            MobileRange(parse("start"), parse("end"))
        }.getOrNull()
    }
}

internal fun mobileResult(status: String): JSONObject = JSONObject().put("status", status).put("observed_at", Instant.now().toString())

internal class MobileRange(
    val start: Long,
    val end: Long,
    val zone: ZoneId = ZoneId.systemDefault(),
) {
    init {
        require(start < end && Math.subtractExact(end, start) <= 31L * 86400000)
    }

    fun answer(intervals: List<CalendarInterval>): JSONObject {
        val merged = mutableListOf<CalendarInterval>()
        for (item in intervals.sortedBy { it.start }) {
            val from = maxOf(item.start, start)
            val until = minOf(item.end, end)
            if (from >= until) continue
            val last = merged.lastOrNull()
            if (last == null || last.end < from) {
                if (merged.size == 50) return mobileResult("unavailable").put("error", "合并后的忙闲区间超过本机当前可返回的 50 段")
                merged.add(CalendarInterval(from, until))
            } else {
                merged[merged.lastIndex] = CalendarInterval(last.start, maxOf(last.end, until))
            }
        }
        val busy = JSONArray()
        for (item in merged) {
            busy.put(
                JSONObject()
                    .put("start", Instant.ofEpochMilli(item.start).toString())
                    .put("end", Instant.ofEpochMilli(item.end).toString()),
            )
        }
        val data =
            JSONObject()
                .put("coverage", "busy_only")
                .put("zone", zone.id)
                .put("busy", busy)
                .put("truncated", false)
        return mobileResult("succeeded").put("data", data)
    }
}
