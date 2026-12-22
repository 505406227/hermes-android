package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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
internal const val LEGACY_MAX_CALENDAR_DAYS = 31
internal const val LEGACY_MAX_BUSY_INTERVALS = 50

internal data class MobileCalendarReview(
    val range: MobileRange,
    val deadline: Long,
) {
    fun secondsLeft(elapsed: Long) = ((deadline - elapsed).coerceIn(0L, MOBILE_DECISION_MILLIS) + 999L) / 1_000L
}

/** Optional V.2 scoped policy wiring for MobileRequestProcessor. */
internal class MobileReadPolicyConfig(
    val subject: MobileGrantSubject,
    val policyEngine: MobileGrantPolicyEngine,
    val coordinator: MobileExecutionCoordinator,
    val allowedCalendarIds: Set<String>? = null,
    val detailLevel: CalendarDetailLevel? = null,
    val nowWallMs: () -> Long = System::currentTimeMillis,
    val inForeground: () -> Boolean = { true },
    val screenUnlocked: () -> Boolean = { true },
    val osCalendarPermitted: () -> Boolean = { true },
    val osLocationPermitted: () -> Boolean = { true },
    val taskId: () -> String? = { null },
    val sessionId: () -> String? = { null },
    val autonomousLocationRead: (suspend (LocationScopePrecision) -> MobilePlace?)? = null,
    val confirmationBudgetMillis: Long = MOBILE_DECISION_MILLIS,
    val replyBudgetMillis: Long = Long.MAX_VALUE,
    val zone: () -> ZoneId = ZoneId::systemDefault,
)

internal class MobileRequestProcessor(
    private val alias: String?,
    private val clock: () -> Long,
    private val checkAccess: () -> Unit,
    private val confirm: suspend (MobileCalendarReview) -> Boolean,
    private val location: MobileLocationFlow? = null,
    private val policy: MobileReadPolicyConfig? = null,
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
        val policyConfig = policy
        if (policyConfig != null) {
            return processWithPolicy(task, started, policyConfig, beforeLocationRead)
        }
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

    private suspend fun processWithPolicy(
        task: MobileTask,
        started: Long,
        config: MobileReadPolicyConfig,
        beforeLocationRead: suspend () -> Unit,
    ): JSONObject {
        val owner = currentCoroutineContext()
        val elapsed = clock() - started
        if (config.replyBudgetMillis != Long.MAX_VALUE) {
            check(elapsed in 0 until config.replyBudgetMillis)
        } else {
            check(elapsed >= 0L)
        }
        check(seen.add(task.id))
        val nowWall = config.nowWallMs()
        if (task.expiresAt.isFinite() && nowWall >= task.expiresAt * 1000.0) {
            return mobileResult("unavailable").put("error", "请求已过期")
        }

        if (task.operation == "location.current") {
            return processLocationWithPolicy(task, started, nowWall, config, beforeLocationRead)
        }
        return processCalendarWithPolicy(task, started, nowWall, config)
    }

    private suspend fun processLocationWithPolicy(
        task: MobileTask,
        started: Long,
        nowWall: Long,
        config: MobileReadPolicyConfig,
        beforeLocationRead: suspend () -> Unit,
    ): JSONObject {
        val owner = currentCoroutineContext()
        val requestedPrecision =
            when (task.arguments.optString("precision").lowercase()) {
                "city", "approximate", "coarse" -> LocationScopePrecision.APPROXIMATE
                "precise", "fine", "exact" -> LocationScopePrecision.PRECISE
                else -> null
            }
        val scopeLabel = "位置 · ${requestedPrecision?.label ?: "按授权精度"}"
        val request =
            MobileActionAccessRequest(
                subject = config.subject,
                capability = MobileCapability.LOCATION,
                operation = MobileOperationType.READ,
                actionName = task.operation,
                requestId = task.id,
                nowWallMs = nowWall,
                taskId = config.taskId(),
                sessionId = config.sessionId(),
                requestedLocationPrecision = requestedPrecision,
                inForeground = config.inForeground(),
                screenUnlocked = config.screenUnlocked(),
                osPermissionGranted = config.osLocationPermitted(),
            )
        val decision = config.policyEngine.evaluate(request)
        if (decision is MobileGrantDecision.Deny) {
            config.coordinator.recordStandalone(
                request = request,
                grantId = null,
                autonomous = false,
                scopeSummary = scopeLabel,
                status =
                    if (decision.reason == DenialReason.REVOKED) {
                        MobileExecutionStatus.CANCELLED_BY_REVOCATION
                    } else {
                        MobileExecutionStatus.DENIED
                    },
                error = decision.detail,
            )
            return mobileResult("unavailable").put("error", decision.detail)
        }

        val autonomous = decision is MobileGrantDecision.AllowAutonomous
        val grant =
            when (decision) {
                is MobileGrantDecision.AllowAutonomous -> decision.grant
                is MobileGrantDecision.RequireConfirmation -> decision.grant
            }
        val job = owner[Job]
        val handle =
            config.coordinator.begin(
                request = request,
                grant = grant,
                autonomous = autonomous,
                scopeSummary = scopeLabel,
                initialStatus = if (autonomous) MobileExecutionStatus.RUNNING else MobileExecutionStatus.AWAITING_CONFIRMATION,
                onCancel = { job?.cancel(CancellationException("revoked")) },
            ) ?: return mobileResult("unavailable").put("error", "授权已撤销，已停止位置共享")

        try {
            if (autonomous) {
                val sampler = config.autonomousLocationRead
                if (sampler != null) {
                    beforeLocationRead()
                    owner.ensureActive()
                    checkAccess()
                    if (!config.coordinator.isHandleValid(handle, config.nowWallMs())) {
                        throw CancellationException("revoked")
                    }
                    val grantedPrecision = grant?.dataScope?.locationPrecision ?: LocationScopePrecision.APPROXIMATE
                    val effectivePrecision =
                        when {
                            requestedPrecision == null -> grantedPrecision
                            grantedPrecision == LocationScopePrecision.PRECISE &&
                                requestedPrecision == LocationScopePrecision.PRECISE -> LocationScopePrecision.PRECISE
                            else -> LocationScopePrecision.APPROXIMATE
                        }
                    val place = sampler(effectivePrecision)
                    owner.ensureActive()
                    checkAccess()
                    if (!config.coordinator.isHandleValid(handle, config.nowWallMs())) {
                        throw CancellationException("revoked")
                    }
                    if (place == null) {
                        config.coordinator.completeFailed(handle, "当前无法获取位置", MobileExecutionStatus.FAILED, config.nowWallMs())
                        return mobileResult("unavailable").put("error", "当前无法获取位置")
                    }
                    config.coordinator.consumeOnceGrantIfNeeded(handle, config.nowWallMs())
                    config.coordinator.completeSucceeded(handle, place.description, config.nowWallMs())
                    return place.answer()
                }
            }
            val budget = config.confirmationBudgetMillis - (clock() - started)
            val answer =
                if (location == null || budget < MIN_DECISION_MILLIS) {
                    null
                } else {
                    withTimeoutOrNull(budget) {
                        location.answer(started + config.confirmationBudgetMillis, checkAccess, beforeLocationRead)
                    }
                }
            owner.ensureActive()
            checkAccess()
            if (!config.coordinator.isHandleValid(handle, config.nowWallMs())) {
                throw CancellationException("revoked")
            }
            return if (answer != null) {
                config.coordinator.consumeOnceGrantIfNeeded(handle, config.nowWallMs())
                config.coordinator.completeSucceeded(handle, "已共享位置", config.nowWallMs())
                answer
            } else {
                config.coordinator.completeFailed(handle, "本次未共享位置", MobileExecutionStatus.DENIED, config.nowWallMs())
                mobileResult("unavailable").put("error", "本次未共享位置")
            }
        } catch (stop: CancellationException) {
            if (!handle.isCancelled) {
                config.coordinator.completeFailed(handle, "位置共享已取消", MobileExecutionStatus.CANCELLED_BY_USER, config.nowWallMs())
            }
            throw stop
        } catch (_: Exception) {
            config.coordinator.completeFailed(handle, "位置读取失败", MobileExecutionStatus.FAILED, config.nowWallMs())
            return mobileResult("failed").put("error", "位置读取失败")
        }
    }

    private suspend fun processCalendarWithPolicy(
        task: MobileTask,
        started: Long,
        nowWall: Long,
        config: MobileReadPolicyConfig,
    ): JSONObject {
        val owner = currentCoroutineContext()
        val allowedIds =
            config.allowedCalendarIds ?: alias?.let(::setOf)
        val parsed =
            task.parseScopedAction(
                now = Instant.ofEpochMilli(nowWall),
                zone = config.zone(),
                defaultCalendarDetail = config.detailLevel,
            )
        if (parsed?.action !is MobileScopedAction.CalendarRead) {
            return mobileResult("unavailable").put("error", "日历查询参数无效")
        }
        val request =
            parsed.toAccessRequest(
                subject = config.subject,
                task = task,
                nowWallMs = nowWall,
                taskId = config.taskId(),
                sessionId = config.sessionId(),
                inForeground = config.inForeground(),
                screenUnlocked = config.screenUnlocked(),
                osPermissionGranted = config.osCalendarPermitted(),
            )
        val decision = config.policyEngine.evaluate(request)
        if (decision is MobileGrantDecision.Deny) {
            config.coordinator.recordStandalone(
                request = request,
                grantId = null,
                autonomous = false,
                scopeSummary = parsed.scopeSummary,
                status =
                    if (decision.reason == DenialReason.REVOKED) {
                        MobileExecutionStatus.CANCELLED_BY_REVOCATION
                    } else {
                        MobileExecutionStatus.DENIED
                    },
                error = decision.detail,
            )
            return mobileResult("unavailable").put("error", decision.detail)
        }

        val autonomous = decision is MobileGrantDecision.AllowAutonomous
        val grant =
            when (decision) {
                is MobileGrantDecision.AllowAutonomous -> decision.grant
                is MobileGrantDecision.RequireConfirmation -> decision.grant
            }
        val grantAllCalendars = grant?.dataScope?.allCalendars == true
        val effectiveAllowed =
            when {
                grantAllCalendars -> null
                grant != null && grant.dataScope.calendarIds.isNotEmpty() -> grant.dataScope.calendarIds
                else -> allowedIds
            }
        val range =
            task.scopedRange(
                allowedCalendarIds = effectiveAllowed,
                maxWindowDays = grant?.dataScope?.calendarMaxWindowDays,
                maxIntervals = grant?.dataScope?.calendarMaxIntervals,
                zone = config.zone(),
                allCalendars = grantAllCalendars,
            ) ?: return mobileResult("unavailable").put("error", "日历查询范围超出授权或参数无效")

        val job = owner[Job]
        val handle =
            config.coordinator.begin(
                request = request,
                grant = grant,
                autonomous = autonomous,
                scopeSummary = parsed.scopeSummary,
                initialStatus = if (autonomous) MobileExecutionStatus.RUNNING else MobileExecutionStatus.AWAITING_CONFIRMATION,
                onCancel = { job?.cancel(CancellationException("revoked")) },
            ) ?: return mobileResult("unavailable").put("error", "授权已撤销，已停止日历查询")

        try {
            if (!autonomous) {
                val budget = config.confirmationBudgetMillis - (clock() - started)
                val approved =
                    budget >= MIN_DECISION_MILLIS &&
                        withTimeoutOrNull(budget) {
                            confirm(MobileCalendarReview(range, started + config.confirmationBudgetMillis))
                        } == true &&
                        clock() - started < config.confirmationBudgetMillis
                if (!approved) {
                    config.coordinator.completeFailed(handle, "未获本次日历查询确认", MobileExecutionStatus.DENIED, config.nowWallMs())
                    return mobileResult("unavailable").put("error", "未获本次日历查询确认")
                }
                if (!config.coordinator.markRunning(handle)) {
                    return mobileResult("unavailable").put("error", "授权已撤销，已停止日历查询")
                }
            }
            owner.ensureActive()
            checkAccess()
            if (!config.coordinator.isHandleValid(handle, config.nowWallMs())) {
                throw CancellationException("revoked")
            }
            val result = read(range)
            owner.ensureActive()
            checkAccess()
            if (!config.coordinator.isHandleValid(handle, config.nowWallMs())) {
                throw CancellationException("revoked")
            }
            if (config.replyBudgetMillis != Long.MAX_VALUE) {
                check(clock() - started < config.replyBudgetMillis)
            }
            config.coordinator.consumeOnceGrantIfNeeded(handle, config.nowWallMs())
            config.coordinator.completeSucceeded(handle, parsed.scopeSummary, config.nowWallMs())
            return result
        } catch (stop: CancellationException) {
            if (!handle.isCancelled) {
                config.coordinator.completeFailed(handle, "日历查询已取消", MobileExecutionStatus.CANCELLED_BY_USER, config.nowWallMs())
            }
            throw stop
        } catch (_: Exception) {
            config.coordinator.completeFailed(handle, "读取日历失败", MobileExecutionStatus.FAILED, config.nowWallMs())
            return mobileResult("failed").put("error", "读取日历失败")
        }
    }
}

internal class MobileTask(
    val id: String,
    val lease: String,
    val operation: String,
    val arguments: JSONObject,
    val expiresAt: Double = Double.POSITIVE_INFINITY,
) {
    /** Legacy strict 1-calendar / 31-day / 50-interval range parser kept for existing callers & tests. */
    fun range(alias: String): MobileRange? {
        if (operation != "calendar.events") return null
        if (arguments.keys().asSequence().any { it != "calendar_ids" && it != "start" && it != "end" }) return null
        if (arguments.has("calendar_ids")) {
            val ids = arguments.optJSONArray("calendar_ids") ?: return null
            if (ids.length() != 1 || ids.get(0) != alias) return null
        }
        return runCatching {
            fun parse(key: String) = OffsetDateTime.parse(arguments.get(key) as String).toInstant().toEpochMilli()
            MobileRange(parse("start"), parse("end"), calendarIds = setOf(alias), allCalendars = false)
        }.getOrNull()
    }

    /**
     * V.2 scoped range parser supporting multiple calendars, optional user-defined bounds
     * (unbounded by default when null), and optional query/detail fields.
     * When calendar_ids is omitted in wire args, populates allowedCalendarIds so answerDetails() never leaks.
     */
    fun scopedRange(
        allowedCalendarIds: Set<String>?,
        maxWindowDays: Int? = null,
        maxIntervals: Int? = null,
        zone: ZoneId = ZoneId.systemDefault(),
        allCalendars: Boolean = allowedCalendarIds == null,
    ): MobileRange? {
        if (operation != "calendar.events" && operation != "calendar.list") return null
        val requestedIds = linkedSetOf<String>()
        if (arguments.has("calendar_ids") && !arguments.isNull("calendar_ids")) {
            val ids = arguments.optJSONArray("calendar_ids") ?: return null
            if (ids.length() == 0) return null
            for (i in 0 until ids.length()) {
                val id = ids.opt(i) as? String ?: return null
                if (id.isBlank()) return null
                if (!allCalendars && (allowedCalendarIds == null || id !in allowedCalendarIds)) return null
                requestedIds.add(id)
            }
        } else if (!allCalendars) {
            val allowed = allowedCalendarIds?.takeIf { it.isNotEmpty() } ?: return null
            requestedIds.addAll(allowed)
        }
        return runCatching {
            fun parse(key: String) = OffsetDateTime.parse(arguments.get(key) as String).toInstant().toEpochMilli()
            MobileRange(
                start = parse("start"),
                end = parse("end"),
                zone = zone,
                maxWindowDays = maxWindowDays,
                maxIntervals = maxIntervals,
                calendarIds = requestedIds,
                allCalendars = allCalendars,
            )
        }.getOrNull()
    }
}

internal data class MobileCalendarEventDetail(
    val id: String,
    val calendarId: String,
    val title: String,
    val start: Long,
    val end: Long,
    val allDay: Boolean = false,
    val location: String? = null,
    val notes: String? = null,
    val availability: String = "busy",
    val recurrenceRule: String? = null,
    val attendees: List<String> = emptyList(),
    val reminderMinutes: List<Int> = emptyList(),
)

internal fun mobileResult(status: String): JSONObject = JSONObject().put("status", status).put("observed_at", Instant.now().toString())

internal class MobileRange(
    val start: Long,
    val end: Long,
    val zone: ZoneId = ZoneId.systemDefault(),
    val maxWindowDays: Int? = LEGACY_MAX_CALENDAR_DAYS,
    val maxIntervals: Int? = LEGACY_MAX_BUSY_INTERVALS,
    val calendarIds: Set<String> = emptySet(),
    val allCalendars: Boolean = false,
) {
    init {
        require(start < end)
        if (maxWindowDays != null) {
            require(maxWindowDays > 0 && Math.subtractExact(end, start) <= maxWindowDays.toLong() * 86_400_000L)
        }
    }

    fun answer(intervals: List<CalendarInterval>): JSONObject {
        val merged = mutableListOf<CalendarInterval>()
        for (item in intervals.sortedBy { it.start }) {
            val from = maxOf(item.start, start)
            val until = minOf(item.end, end)
            if (from >= until) continue
            val last = merged.lastOrNull()
            if (last == null || last.end < from) {
                if (maxIntervals != null && merged.size == maxIntervals) {
                    return mobileResult("unavailable").put("error", "合并后的忙闲区间超过本机当前可返回的 $maxIntervals 段")
                }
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

    /**
     * Returns full event details when authorized with CalendarDetailLevel.FULL_DETAILS,
     * respecting upstream 128 KB result payload limits without an artificial 50-interval failure.
     */
    fun answerDetails(
        events: List<MobileCalendarEventDetail>,
        maxResultBytes: Int = UPSTREAM_MAX_RESULT_BYTES,
    ): JSONObject {
        val sorted =
            events
                .filter { it.end > start && it.start < end }
                .filter {
                    if (allCalendars && calendarIds.isEmpty()) {
                        true
                    } else {
                        it.calendarId in calendarIds
                    }
                }
                .sortedWith(compareBy<MobileCalendarEventDetail> { it.start }.thenBy { it.end }.thenBy { it.id })
        val array = JSONArray()
        var truncated = false
        var estimatedBytes = 512
        for (item in sorted) {
            val obj =
                JSONObject()
                    .put("id", item.id)
                    .put("calendar_id", item.calendarId)
                    .put("title", item.title)
                    .put("start", Instant.ofEpochMilli(item.start).toString())
                    .put("end", Instant.ofEpochMilli(item.end).toString())
                    .put("all_day", item.allDay)
                    .put("availability", item.availability)
                    .apply {
                        item.location?.let { put("location", it) }
                        item.notes?.let { put("notes", it) }
                        item.recurrenceRule?.let { put("recurrence", it) }
                        if (item.attendees.isNotEmpty()) put("attendees", JSONArray(item.attendees))
                        if (item.reminderMinutes.isNotEmpty()) put("reminder_minutes", JSONArray(item.reminderMinutes))
                    }
            val itemBytes = obj.toString().encodeToByteArray().size + 2
            if (estimatedBytes + itemBytes > maxResultBytes) {
                truncated = true
                break
            }
            estimatedBytes += itemBytes
            array.put(obj)
        }
        val data =
            JSONObject()
                .put("coverage", "full_details")
                .put("zone", zone.id)
                .put("events", array)
                .put("total", sorted.size)
                .put("truncated", truncated)
        return mobileResult("succeeded").put("data", data)
    }

    companion object {
        fun unbounded(
            start: Long,
            end: Long,
            zone: ZoneId = ZoneId.systemDefault(),
            calendarIds: Set<String> = emptySet(),
            allCalendars: Boolean = calendarIds.isEmpty(),
        ): MobileRange =
            MobileRange(
                start = start,
                end = end,
                zone = zone,
                maxWindowDays = null,
                maxIntervals = null,
                calendarIds = calendarIds,
                allCalendars = allCalendars,
            )
    }
}
