package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

internal const val REMINDERS_MAX_TITLE_LENGTH = 1000
internal const val REMINDERS_MAX_NOTES_LENGTH = 4000
internal const val REMINDERS_MAX_QUERY_LENGTH = 200
internal const val REMINDERS_MAX_LIST_IDS = 50
internal const val REMINDERS_DEFAULT_LIMIT = 50
internal const val REMINDERS_MAX_LIMIT = 100
internal const val REMINDERS_MAX_OFFSET = 100_000

/**
 * Full Android app-backed Reminders executor implementing all `hermes-mobile-app-connector` v2.0.4
 * operations (`reminders.list`, `reminders.create`, `reminders.complete`, `reminders.update`) plus
 * local deletion, recurrence expansion, and regional-holiday skipping.
 */
internal class MobileRemindersExecutor(
    private val store: MobileRemindersStore,
    private val holidayCalendar: RegionalHolidayCalendar = DefaultRegionalHolidayCalendar(),
    private val clock: () -> Instant = Instant::now,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault,
) {
    /** Executes v2.0.4 `reminders.list` with full filter/query/pagination semantics. */
    fun executeWireList(arguments: JSONObject): JSONObject {
        val status = arguments.optString("status", "incomplete").trim().lowercase()
        require(status in setOf("incomplete", "completed", "all")) {
            "status is incomplete, completed or all"
        }

        val dueStart = optionalIsoInstant(arguments, "due_start")
        val dueEnd = optionalIsoInstant(arguments, "due_end")
        if (dueStart != null && dueEnd != null) {
            require(dueEnd.isAfter(dueStart)) { "due_end must be after due_start" }
        }

        val completedStartArg = optionalIsoInstant(arguments, "completed_start")
        val completedEndArg = optionalIsoInstant(arguments, "completed_end")
        if (completedStartArg != null || completedEndArg != null) {
            require(status == "completed") { "completed_start and completed_end need status completed" }
        }
        if (completedStartArg != null && completedEndArg != null) {
            require(completedEndArg.isAfter(completedStartArg)) {
                "completed_end must be after completed_start"
            }
        }
        val effectiveCompletedStart =
            if (status == "completed") {
                completedStartArg ?: clock().minus(Duration.ofDays(365))
            } else {
                null
            }

        val hasDueRange = dueStart != null || dueEnd != null
        val includeUndated =
            if (arguments.has("include_undated") && !arguments.isNull("include_undated")) {
                val raw = arguments.get("include_undated")
                require(raw is Boolean) { "include_undated is true or false" }
                raw
            } else {
                !hasDueRange
            }

        val listIdsFilter = parseListIdsFilter(arguments)
        val query = parseOptionalText(arguments, "query", REMINDERS_MAX_QUERY_LENGTH, allowEmpty = false)
        val limit = parseBoundedInt(arguments, "limit", REMINDERS_DEFAULT_LIMIT, 1, REMINDERS_MAX_LIMIT)
        val offset = parseBoundedInt(arguments, "offset", 0, 0, REMINDERS_MAX_OFFSET)

        val zone = zoneProvider()
        val lists = store.listLists()
        val listTitles = lists.associate { it.id to it.title }

        val filtered =
            store
                .allItems()
                .filter { item ->
                    when (status) {
                        "incomplete" -> !item.completed
                        "completed" -> item.completed
                        else -> true
                    }
                }.filter { item ->
                    if (listIdsFilter != null && item.listId !in listIdsFilter) return@filter false
                    if (query != null) {
                        val matchTitle = item.title.contains(query, ignoreCase = true)
                        val matchNotes = item.notes?.contains(query, ignoreCase = true) == true
                        if (!matchTitle && !matchNotes) return@filter false
                    }
                    if (status == "completed") {
                        val comp = item.completedAt ?: return@filter false
                        if (effectiveCompletedStart != null && comp.isBefore(effectiveCompletedStart)) {
                            return@filter false
                        }
                        if (completedEndArg != null && !comp.isBefore(completedEndArg)) {
                            return@filter false
                        }
                    }
                    val dueInstant = item.effectiveDueInstant(zone)
                    if (dueInstant == null) {
                        includeUndated
                    } else {
                        val afterStart = dueStart == null || !dueInstant.isBefore(dueStart)
                        val beforeEnd = dueEnd == null || dueInstant.isBefore(dueEnd)
                        afterStart && beforeEnd
                    }
                }

        val sorted =
            when (status) {
                "completed" ->
                    filtered.sortedWith(
                        compareByDescending<MobileReminderItem> { it.completedAt ?: Instant.EPOCH }
                            .thenBy { it.id },
                    )
                else ->
                    filtered.sortedWith(
                        compareBy<MobileReminderItem> { it.effectiveDueInstant(zone) == null }
                            .thenBy { it.effectiveDueInstant(zone) ?: Instant.MAX }
                            .thenByDescending { it.priority.sortRank }
                            .thenBy { it.createdAt }
                            .thenBy { it.id },
                    )
            }

        val total = sorted.size
        val page =
            if (offset >= total) {
                emptyList()
            } else {
                sorted.subList(offset, minOf(offset + limit, total))
            }
        val nextOffset = if (offset + page.size < total) offset + page.size else null

        return JSONObject().apply {
            put(
                "reminders",
                JSONArray(page.map { it.toWireJson(listTitles[it.listId] ?: "Reminders") }),
            )
            put("lists", JSONArray(lists.map { it.toJson() }))
            put("total", total)
            if (nextOffset != null) put("next_offset", nextOffset) else put("next_offset", JSONObject.NULL)
        }
    }

    /** Executes v2.0.4 `reminders.create` (plus optional extended `recurrence`). */
    fun executeWireCreate(arguments: JSONObject): JSONObject {
        val title = requireNonBlankText(arguments, "title", REMINDERS_MAX_TITLE_LENGTH)
        val hasDue = arguments.has("due") && !arguments.isNull("due")
        val hasDueDate = arguments.has("due_date") && !arguments.isNull("due_date")
        require(!(hasDue && hasDueDate)) { "Give only one of due and due_date" }
        val hasListId = arguments.has("list_id") && !arguments.isNull("list_id")
        val hasList = arguments.has("list") && !arguments.isNull("list")
        require(!(hasListId && hasList)) {
            "Give either list_id or list, not both"
        }

        val due = if (hasDue) parseIsoInstantWithTimezone(arguments.getString("due"), "due") else null
        val dueDate = if (hasDueDate) parseDateOnly(arguments.getString("due_date"), "due_date") else null
        val notes = parseOptionalText(arguments, "notes", REMINDERS_MAX_NOTES_LENGTH, allowEmpty = true)
        val priority =
            if (arguments.has("priority") && !arguments.isNull("priority")) {
                ReminderPriority.fromWire(arguments.getString("priority"))
            } else {
                ReminderPriority.NONE
            }
        val recurrence = arguments.optJSONObject("recurrence")?.let { ReminderRecurrence.fromJson(it) }
        val targetList =
            resolveWritableList(
                listId = parseOptionalText(arguments, "list_id", 256, allowEmpty = false),
                listTitle = parseOptionalText(arguments, "list", 300, allowEmpty = false),
            )
        val now = clock()
        val item =
            MobileReminderItem(
                id = UUID.randomUUID().toString(),
                listId = targetList.id,
                title = title,
                notes = notes?.takeIf { it.isNotEmpty() },
                priority = priority,
                due = due,
                dueDate = dueDate,
                allDay = dueDate != null,
                completed = false,
                completedAt = null,
                recurrence = recurrence,
                createdAt = now,
                updatedAt = now,
            )
        store.upsertItem(item)
        return item.toWireJson(targetList.title).put("created", true)
    }

    /** Executes v2.0.4 `reminders.complete` (and advances recurring items skipping regional holidays). */
    fun executeWireComplete(arguments: JSONObject): JSONObject {
        val id = requireNonBlankText(arguments, "id", 256)
        val existing = requireNotNull(store.findItem(id)) { "Reminder not found: $id" }
        val now = clock()
        val completedItem =
            existing.copy(
                completed = true,
                completedAt = existing.completedAt ?: now,
                updatedAt = now,
            )
        store.upsertItem(completedItem)

        val listTitle = store.listLists().firstOrNull { it.id == completedItem.listId }?.title ?: "Reminders"
        val response = completedItem.toWireJson(listTitle)

        // When completing an incomplete recurring reminder, automatically schedule the next non-holiday occurrence.
        if (!existing.completed && existing.recurrence != null) {
            val next = buildNextRecurringItem(existing, now)
            if (next != null) {
                store.upsertItem(next)
                response.put("next_occurrence", next.toWireJson(listTitle))
            }
        }
        return response
    }

    /** Executes v2.0.4 `reminders.update` (partial field patch; never deletes). */
    fun executeWireUpdate(arguments: JSONObject): JSONObject {
        val id = requireNonBlankText(arguments, "id", 256)
        val nonNullableKeys =
            setOf("title", "notes", "due", "due_date", "clear_due", "list_id", "list", "priority", "completed")
        val mutableKeys = nonNullableKeys + "recurrence"
        require(mutableKeys.any { arguments.has(it) }) { "Name at least one field to change" }
        for (key in nonNullableKeys) {
            require(!(arguments.has(key) && arguments.isNull(key))) {
                "$key cannot be null"
            }
        }

        val dueKeysPresent = listOf("due", "due_date", "clear_due").count { arguments.has(it) }
        require(dueKeysPresent <= 1) { "Give only one of due, due_date and clear_due" }
        require(!(arguments.has("list_id") && arguments.has("list"))) {
            "Give either list_id or list, not both"
        }
        if (arguments.has("clear_due")) {
            require(arguments.get("clear_due") == true) { "clear_due is true to remove the due date" }
        }
        if (arguments.has("completed")) {
            require(arguments.get("completed") is Boolean) { "completed is true or false" }
        }

        val existing = requireNotNull(store.findItem(id)) { "Reminder not found: $id" }
        val nextTitle =
            if (arguments.has("title")) {
                requireNonBlankText(arguments, "title", REMINDERS_MAX_TITLE_LENGTH)
            } else {
                existing.title
            }
        val nextNotes =
            if (arguments.has("notes")) {
                val raw = parseOptionalText(arguments, "notes", REMINDERS_MAX_NOTES_LENGTH, allowEmpty = true)
                raw?.takeIf { it.isNotEmpty() }
            } else {
                existing.notes
            }
        val nextDue: Instant?
        val nextDueDate: LocalDate?
        val nextAllDay: Boolean
        when {
            arguments.has("clear_due") -> {
                nextDue = null
                nextDueDate = null
                nextAllDay = false
            }
            arguments.has("due") -> {
                val rawDue = arguments.opt("due")
                require(rawDue is String) { "due is an ISO 8601 date and time with timezone" }
                nextDue = parseIsoInstantWithTimezone(rawDue, "due")
                nextDueDate = null
                nextAllDay = false
            }
            arguments.has("due_date") -> {
                val rawDueDate = arguments.opt("due_date")
                require(rawDueDate is String) { "due_date is a date as YYYY-MM-DD" }
                nextDue = null
                nextDueDate = parseDateOnly(rawDueDate, "due_date")
                nextAllDay = true
            }
            else -> {
                nextDue = existing.due
                nextDueDate = existing.dueDate
                nextAllDay = existing.allDay
            }
        }
        val nextList =
            if (arguments.has("list_id") || arguments.has("list")) {
                resolveWritableList(
                    listId = parseOptionalText(arguments, "list_id", 256, allowEmpty = false),
                    listTitle = parseOptionalText(arguments, "list", 300, allowEmpty = false),
                )
            } else {
                store.listLists().firstOrNull { it.id == existing.listId }
                    ?: InMemoryMobileRemindersStore.DEFAULT_REMINDER_LIST
            }
        val nextPriority =
            if (arguments.has("priority")) {
                val rawPriority = arguments.opt("priority")
                require(rawPriority is String) { "priority is none, low, medium or high" }
                ReminderPriority.fromWire(rawPriority)
            } else {
                existing.priority
            }
        val now = clock()
        val nextCompleted =
            if (arguments.has("completed")) arguments.getBoolean("completed") else existing.completed
        val nextCompletedAt =
            when {
                nextCompleted && !existing.completed -> now
                !nextCompleted -> null
                else -> existing.completedAt
            }
        val nextRecurrence =
            when {
                !arguments.has("recurrence") -> existing.recurrence
                arguments.isNull("recurrence") -> null
                else -> {
                    val obj = arguments.optJSONObject("recurrence")
                    requireNotNull(obj) { "recurrence must be an object or null" }
                    ReminderRecurrence.fromJson(obj)
                }
            }

        val updated =
            existing.copy(
                listId = nextList.id,
                title = nextTitle,
                notes = nextNotes,
                priority = nextPriority,
                due = nextDue,
                dueDate = nextDueDate,
                allDay = nextAllDay,
                completed = nextCompleted,
                completedAt = nextCompletedAt,
                recurrence = nextRecurrence,
                updatedAt = now,
            )
        store.upsertItem(updated)
        return updated.toWireJson(nextList.title)
    }

    /** Local CRUD extension: permanently deletes one reminder by ID. */
    fun deleteReminder(id: String): Boolean {
        require(id.isNotBlank()) { "Reminder id is required" }
        return store.deleteItem(id)
    }

    fun evaluateDate(
        date: LocalDate,
        region: String = "CN",
    ): RegionalDayEvaluation = holidayCalendar.evaluateDay(date, region)

    /**
     * Computes the next date for [recurrence] strictly after [afterDate], skipping regional public
     * holidays when `recurrence.skipHolidays == true` (supports V.4 #5 weekly weekday + holiday skip)
     * and optionally including adjusted makeup workdays when `recurrence.includeMakeupWorkdays == true`.
     */
    fun nextOccurrenceDate(
        recurrence: ReminderRecurrence,
        afterDate: LocalDate,
        defaultRegion: String = "CN",
    ): LocalDate {
        val region = recurrence.holidayRegion ?: defaultRegion
        var candidate = advanceRecurrenceCandidate(recurrence, afterDate, region)
        var attempts = 0
        while (recurrence.skipHolidays && holidayCalendar.isHoliday(candidate, region) && attempts < 120) {
            candidate = advanceRecurrenceCandidate(recurrence, candidate, region)
            attempts++
        }
        return candidate
    }

    /** Returns every holiday skipped between [afterDate] and the next eligible occurrence date. */
    fun skippedHolidaysForNextOccurrence(
        recurrence: ReminderRecurrence,
        afterDate: LocalDate,
        defaultRegion: String = "CN",
    ): List<RegionalDayEvaluation> {
        if (!recurrence.skipHolidays) return emptyList()
        val region = recurrence.holidayRegion ?: defaultRegion
        val skipped = mutableListOf<RegionalDayEvaluation>()
        var candidate = advanceRecurrenceCandidate(recurrence, afterDate, region)
        var attempts = 0
        while (attempts < 120) {
            val eval = holidayCalendar.evaluateDay(candidate, region)
            if (!eval.isHoliday) break
            skipped.add(eval)
            candidate = advanceRecurrenceCandidate(recurrence, candidate, region)
            attempts++
        }
        return skipped
    }

    /** Computes upcoming fire instants (up to [count]) honoring recurrence, holiday skipping & makeup workdays. */
    fun upcomingOccurrences(
        recurrence: ReminderRecurrence,
        firstOrAnchorDate: LocalDate,
        timeOfDay: LocalTime,
        zone: ZoneId = zoneProvider(),
        count: Int = 5,
        includeAnchorIfEligible: Boolean = true,
        defaultRegion: String = "CN",
    ): List<ZonedDateTime> {
        require(count in 1..100) { "count must be 1..100" }
        val region = recurrence.holidayRegion ?: defaultRegion
        val anchorMatches =
            matchesWeekdayConstraint(recurrence, firstOrAnchorDate) ||
                (recurrence.includeMakeupWorkdays && holidayCalendar.isMakeupWorkday(firstOrAnchorDate, region))
        val results = mutableListOf<ZonedDateTime>()
        var cursor =
            if (includeAnchorIfEligible &&
                anchorMatches &&
                (!recurrence.skipHolidays || !holidayCalendar.isHoliday(firstOrAnchorDate, region))
            ) {
                firstOrAnchorDate
            } else {
                nextOccurrenceDate(recurrence, firstOrAnchorDate, defaultRegion)
            }
        while (results.size < count) {
            results.add(ZonedDateTime.of(cursor, timeOfDay, zone))
            cursor = nextOccurrenceDate(recurrence, cursor, defaultRegion)
        }
        return results
    }

    private fun buildNextRecurringItem(
        completed: MobileReminderItem,
        now: Instant,
    ): MobileReminderItem? {
        val recurrence = completed.recurrence ?: return null
        val zone = zoneProvider()
        val (nextDue, nextDueDate) =
            when {
                completed.due != null -> {
                    val zoned = completed.due.atZone(zone)
                    val nextDate = nextOccurrenceDate(recurrence, zoned.toLocalDate())
                    ZonedDateTime.of(nextDate, zoned.toLocalTime(), zone).toInstant() to null
                }
                completed.dueDate != null -> {
                    val nextDate = nextOccurrenceDate(recurrence, completed.dueDate)
                    null to nextDate
                }
                else -> {
                    val nextDate = nextOccurrenceDate(recurrence, now.atZone(zone).toLocalDate())
                    null to nextDate
                }
            }
        return completed.copy(
            id = UUID.randomUUID().toString(),
            due = nextDue,
            dueDate = nextDueDate,
            allDay = nextDueDate != null,
            completed = false,
            completedAt = null,
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun matchesWeekdayConstraint(
        recurrence: ReminderRecurrence,
        date: LocalDate,
    ): Boolean = recurrence.weekdays.isEmpty() || date.dayOfWeek in recurrence.weekdays

    private fun advanceRecurrenceCandidate(
        recurrence: ReminderRecurrence,
        from: LocalDate,
        region: String,
    ): LocalDate {
        val standardNext = advanceSingleStep(recurrence, from)
        if (!recurrence.includeMakeupWorkdays ||
            recurrence.frequency != ReminderRecurrenceFrequency.WEEKLY ||
            recurrence.weekdays.isEmpty()
        ) {
            return standardNext
        }
        // Scan days strictly between `from` and `standardNext` for adjusted weekend makeup workdays.
        var scan = from.plusDays(1)
        while (scan.isBefore(standardNext)) {
            if (holidayCalendar.isMakeupWorkday(scan, region)) {
                return scan
            }
            scan = scan.plusDays(1)
        }
        return standardNext
    }

    private fun advanceSingleStep(
        recurrence: ReminderRecurrence,
        from: LocalDate,
    ): LocalDate =
        when (recurrence.frequency) {
            ReminderRecurrenceFrequency.DAILY -> from.plusDays(recurrence.interval.toLong())
            ReminderRecurrenceFrequency.WEEKLY -> {
                if (recurrence.weekdays.isEmpty()) {
                    from.plusWeeks(recurrence.interval.toLong())
                } else {
                    // Check remaining weekdays in the same week first; otherwise jump interval weeks.
                    val sortedDays = DayOfWeek.entries.filter { it in recurrence.weekdays }
                    val laterInWeek = sortedDays.firstOrNull { it.value > from.dayOfWeek.value }
                    if (laterInWeek != null) {
                        from.plusDays((laterInWeek.value - from.dayOfWeek.value).toLong())
                    } else {
                        val weekStart = from.minusDays((from.dayOfWeek.value - 1).toLong())
                        val nextWeekStart = weekStart.plusWeeks(recurrence.interval.toLong())
                        val firstDay = sortedDays.first()
                        nextWeekStart.plusDays((firstDay.value - 1).toLong())
                    }
                }
            }
            ReminderRecurrenceFrequency.MONTHLY -> from.plusMonths(recurrence.interval.toLong())
            ReminderRecurrenceFrequency.YEARLY -> from.plusYears(recurrence.interval.toLong())
        }

    private fun resolveWritableList(
        listId: String?,
        listTitle: String?,
    ): MobileReminderList {
        val lists = store.listLists()
        val matched =
            when {
                listId != null -> lists.firstOrNull { it.id == listId }
                listTitle != null -> lists.firstOrNull { it.title.equals(listTitle, ignoreCase = true) }
                else -> lists.firstOrNull { it.isDefault } ?: lists.firstOrNull { it.writable }
            }
        requireNotNull(matched) { "Reminders list not found" }
        require(matched.writable) { "Reminders list '${matched.title}' is read-only" }
        return matched
    }

    private fun MobileReminderItem.effectiveDueInstant(zone: ZoneId): Instant? =
        due ?: dueDate?.atStartOfDay(zone)?.toInstant()

    private fun optionalIsoInstant(
        arguments: JSONObject,
        field: String,
    ): Instant? {
        if (!arguments.has(field) || arguments.isNull(field)) return null
        return parseIsoInstantWithTimezone(arguments.getString(field), field)
    }

    private fun parseDateOnly(
        raw: String,
        field: String,
    ): LocalDate {
        val trimmed = raw.trim()
        require(trimmed.length == 10) { "$field is a date as YYYY-MM-DD" }
        return try {
            LocalDate.parse(trimmed)
        } catch (_: Exception) {
            throw IllegalArgumentException("$field is a date as YYYY-MM-DD")
        }
    }

    private fun parseListIdsFilter(arguments: JSONObject): Set<String>? {
        if (!arguments.has("list_ids") || arguments.isNull("list_ids")) return null
        val arr = arguments.getJSONArray("list_ids")
        require(arr.length() in 1..REMINDERS_MAX_LIST_IDS) {
            "list_ids is a list of 1..50 list ids"
        }
        return buildSet {
            for (i in 0 until arr.length()) {
                val id = arr.getString(i)
                require(id.isNotEmpty() && id.length <= 256) { "Invalid list_id in list_ids" }
                add(id)
            }
        }
    }

    private fun parseOptionalText(
        arguments: JSONObject,
        field: String,
        maxLength: Int,
        allowEmpty: Boolean,
    ): String? {
        if (!arguments.has(field) || arguments.isNull(field)) return null
        val raw = arguments.get(field)
        require(raw is String && raw.length <= maxLength && (allowEmpty || raw.isNotBlank())) {
            "$field is text of at most $maxLength characters"
        }
        return raw
    }

    private fun requireNonBlankText(
        arguments: JSONObject,
        field: String,
        maxLength: Int,
    ): String {
        val raw = arguments.opt(field)
        require(raw is String && raw.isNotBlank() && raw.length <= maxLength) {
            "$field is required text of at most $maxLength characters"
        }
        return raw.trim()
    }

    private fun parseBoundedInt(
        arguments: JSONObject,
        field: String,
        defaultValue: Int,
        min: Int,
        max: Int,
    ): Int {
        if (!arguments.has(field) || arguments.isNull(field)) return defaultValue
        val raw = arguments.get(field)
        require(raw is Number && raw !is Boolean) { "$field is a whole number from $min to $max" }
        val dbl = raw.toDouble()
        require(dbl.isFinite() && dbl == dbl.toInt().toDouble() && dbl.toInt() in min..max) {
            "$field is a whole number from $min to $max"
        }
        return dbl.toInt()
    }
}
