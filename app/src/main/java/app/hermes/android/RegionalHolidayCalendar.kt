package app.hermes.android

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

internal const val MAX_ICS_FEED_BYTES = 4 * 1024 * 1024
internal const val MAX_ICS_FEED_EVENTS = 2_000
internal const val MAX_ICS_EVENT_SPAN_DAYS = 31L

internal enum class RegionalDayKind {
    REGULAR_WEEKDAY,
    WEEKEND,
    STATUTORY_HOLIDAY,
    ICS_HOLIDAY,
    CUSTOM_HOLIDAY,
    MAKEUP_WORKDAY,
}

internal enum class HolidayOverrideKind {
    HOLIDAY,
    MAKEUP_WORKDAY,
    WORKING_DAY,
}

internal data class HolidayDateOverride(
    val date: LocalDate,
    val kind: HolidayOverrideKind,
    val label: String? = null,
)

internal data class RegionalDayEvaluation(
    val date: LocalDate,
    val region: String,
    val kind: RegionalDayKind,
    val label: String? = null,
    val source: String = "builtin",
) {
    val isHoliday: Boolean
        get() =
            kind == RegionalDayKind.STATUTORY_HOLIDAY ||
                kind == RegionalDayKind.ICS_HOLIDAY ||
                kind == RegionalDayKind.CUSTOM_HOLIDAY

    val isMakeupWorkday: Boolean
        get() = kind == RegionalDayKind.MAKEUP_WORKDAY

    val isOffDay: Boolean
        get() = isHoliday || kind == RegionalDayKind.WEEKEND

    val isWorkingDay: Boolean
        get() = !isOffDay
}

internal data class RegionalHolidayRegionInfo(
    val code: String,
    val displayName: String,
    val supportsMakeupWorkdays: Boolean,
)

internal val SUPPORTED_HOLIDAY_REGIONS: List<RegionalHolidayRegionInfo> =
    listOf(
        RegionalHolidayRegionInfo("CN", "中国大陆 (法定节假日与调休补班)", supportsMakeupWorkdays = true),
        RegionalHolidayRegionInfo("US", "United States (Federal + Observed)", supportsMakeupWorkdays = false),
        RegionalHolidayRegionInfo("JP", "日本 (国民の祝日・振替休日)", supportsMakeupWorkdays = false),
        RegionalHolidayRegionInfo("UK", "United Kingdom (England & Wales Bank Holidays)", supportsMakeupWorkdays = false),
        RegionalHolidayRegionInfo("DE", "Deutschland (Bundesweite Feiertage)", supportsMakeupWorkdays = false),
        RegionalHolidayRegionInfo("SG", "Singapore (Public Holidays + Observed)", supportsMakeupWorkdays = false),
    )

internal fun normalizeHolidayRegion(raw: String): String {
    val cleaned = raw.trim().replace('_', '-').uppercase()
    return when (cleaned) {
        "CN", "ZH-CN", "ZH-HANS-CN", "CHINA" -> "CN"
        "US", "EN-US", "USA" -> "US"
        "JP", "JA-JP", "JAPAN" -> "JP"
        "UK", "GB", "EN-GB" -> "UK"
        "DE", "DE-DE" -> "DE"
        "SG", "EN-SG", "ZH-SG" -> "SG"
        else -> cleaned
    }
}

internal interface RegionalHolidayCalendar {
    fun isHoliday(
        date: LocalDate,
        region: String,
    ): Boolean

    fun holidayName(
        date: LocalDate,
        region: String,
    ): String?

    fun isMakeupWorkday(
        date: LocalDate,
        region: String,
    ): Boolean = false

    fun isWorkingDay(
        date: LocalDate,
        region: String,
    ): Boolean {
        if (isHoliday(date, region)) return false
        if (isMakeupWorkday(date, region)) return true
        return date.dayOfWeek != DayOfWeek.SATURDAY && date.dayOfWeek != DayOfWeek.SUNDAY
    }

    fun evaluateDay(
        date: LocalDate,
        region: String,
    ): RegionalDayEvaluation {
        val code = normalizeHolidayRegion(region)
        val name = holidayName(date, code)
        if (name != null) {
            return RegionalDayEvaluation(
                date = date,
                region = code,
                kind = RegionalDayKind.STATUTORY_HOLIDAY,
                label = name,
            )
        }
        if (isMakeupWorkday(date, code)) {
            return RegionalDayEvaluation(
                date = date,
                region = code,
                kind = RegionalDayKind.MAKEUP_WORKDAY,
                label = "调休补班",
            )
        }
        val weekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
        return RegionalDayEvaluation(
            date = date,
            region = code,
            kind = if (weekend) RegionalDayKind.WEEKEND else RegionalDayKind.REGULAR_WEEKDAY,
        )
    }
}

internal data class IcsHolidayEntry(
    val date: LocalDate,
    val summary: String,
    val isMakeupWorkday: Boolean = false,
)

internal data class IcsYearlyRecurringEntry(
    val month: Int,
    val dayOfMonth: Int,
    val summary: String,
    val isMakeupWorkday: Boolean = false,
    val fromYear: Int? = null,
    val untilDate: LocalDate? = null,
) {
    fun matches(date: LocalDate): Boolean {
        if (date.monthValue != month || date.dayOfMonth != dayOfMonth) return false
        if (fromYear != null && date.year < fromYear) return false
        if (untilDate != null && date.isAfter(untilDate)) return false
        return true
    }
}

internal data class IcsHolidayFeed(
    val region: String,
    val sourceName: String,
    val entriesByDate: Map<LocalDate, IcsHolidayEntry>,
    val yearlyRecurring: List<IcsYearlyRecurringEntry> = emptyList(),
) {
    fun lookup(date: LocalDate): IcsHolidayEntry? {
        entriesByDate[date]?.let { return it }
        val recurring = yearlyRecurring.firstOrNull { it.matches(date) } ?: return null
        return IcsHolidayEntry(date, recurring.summary, recurring.isMakeupWorkday)
    }
}

/**
 * Pure-Kotlin RFC 5545 ICS holiday feed parser supporting folded lines, `VALUE=DATE` & datetime
 * `DTSTART`/`DTEND` ranges, `RRULE:FREQ=YEARLY`, cancelled event skipping, and Chinese/English
 * makeup-workday classification (`(班)`, `补班`, `调休上班`, `X-HERMES-DAY-TYPE:WORKDAY`).
 */
internal fun parseIcsHolidayFeed(
    icsContent: String,
    region: String,
    sourceName: String = "imported.ics",
): IcsHolidayFeed {
    val bytes = icsContent.toByteArray(Charsets.UTF_8).size
    require(bytes <= MAX_ICS_FEED_BYTES) {
        "ICS holiday feed exceeds $MAX_ICS_FEED_BYTES byte limit"
    }
    val normalizedRegion = normalizeHolidayRegion(region)
    require(normalizedRegion.isNotEmpty()) { "Holiday feed region is required" }

    val unfoldedLines = unfoldIcsLines(icsContent)
    val entries = LinkedHashMap<LocalDate, IcsHolidayEntry>()
    val yearly = mutableListOf<IcsYearlyRecurringEntry>()

    var inEvent = false
    var nestedDepth = 0
    var eventCount = 0
    var dtStart: LocalDate? = null
    var dtEnd: LocalDate? = null
    var dtEndIsExclusive = false
    var summary: String? = null
    var status: String? = null
    var rrule: String? = null
    var customDayType: String? = null

    fun flushEvent() {
        val start = dtStart ?: return
        if (status?.equals("CANCELLED", ignoreCase = true) == true) return
        val label = summary?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val isWorkday = detectMakeupWorkday(label, customDayType)

        val ruleUpper = rrule?.uppercase().orEmpty()
        if ("FREQ=YEARLY" in ruleUpper) {
            val untilDate = parseRruleUntilDate(ruleUpper)
            yearly.add(
                IcsYearlyRecurringEntry(
                    month = start.monthValue,
                    dayOfMonth = start.dayOfMonth,
                    summary = label,
                    isMakeupWorkday = isWorkday,
                    fromYear = start.year,
                    untilDate = untilDate,
                ),
            )
            return
        }

        val inclusiveEnd =
            when {
                dtEnd == null -> start
                dtEndIsExclusive && dtEnd!!.isAfter(start) -> dtEnd!!.minusDays(1)
                dtEnd!!.isAfter(start) -> dtEnd!!
                else -> start
            }
        var cursor = start
        var span = 0L
        while (!cursor.isAfter(inclusiveEnd) && span < MAX_ICS_EVENT_SPAN_DAYS) {
            entries[cursor] = IcsHolidayEntry(cursor, label, isWorkday)
            cursor = cursor.plusDays(1)
            span++
        }
    }

    for (line in unfoldedLines) {
        val trimmed = line.trim()
        when {
            !inEvent && trimmed.equals("BEGIN:VEVENT", ignoreCase = true) -> {
                inEvent = true
                nestedDepth = 0
                eventCount++
                require(eventCount <= MAX_ICS_FEED_EVENTS) {
                    "ICS holiday feed exceeds $MAX_ICS_FEED_EVENTS events"
                }
                dtStart = null
                dtEnd = null
                dtEndIsExclusive = false
                summary = null
                status = null
                rrule = null
                customDayType = null
            }
            inEvent && trimmed.startsWith("BEGIN:", ignoreCase = true) -> {
                nestedDepth++
            }
            inEvent && nestedDepth > 0 && trimmed.startsWith("END:", ignoreCase = true) -> {
                nestedDepth--
            }
            inEvent && nestedDepth == 0 && trimmed.equals("END:VEVENT", ignoreCase = true) -> {
                flushEvent()
                inEvent = false
            }
            inEvent && nestedDepth == 0 -> {
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val keyPart = line.substring(0, colon).trim()
                val valuePart = line.substring(colon + 1).trim()
                val propName = keyPart.substringBefore(';').uppercase()
                val paramsUpper = keyPart.substringAfter(';', "").uppercase()
                when (propName) {
                    "DTSTART" -> dtStart = parseIcsLocalDate(valuePart)
                    "DTEND" -> {
                        dtEnd = parseIcsLocalDate(valuePart)
                        dtEndIsExclusive =
                            "VALUE=DATE" in paramsUpper ||
                            valuePart.length == 8 ||
                            isIcsMidnightDateTime(valuePart)
                    }
                    "SUMMARY" -> summary = unescapeIcsText(valuePart)
                    "STATUS" -> status = valuePart
                    "RRULE" -> rrule = valuePart
                    "X-HERMES-DAY-TYPE" -> customDayType = valuePart
                }
            }
        }
    }

    return IcsHolidayFeed(
        region = normalizedRegion,
        sourceName = sourceName.trim().ifEmpty { "imported.ics" },
        entriesByDate = entries,
        yearlyRecurring = yearly,
    )
}

/**
 * Full Regional Holiday Calendar Engine supporting:
 * 1. Explicit per-date user overrides (`HOLIDAY`, `MAKEUP_WORKDAY`, `WORKING_DAY`)
 * 2. Legacy custom holiday maps (backward-compatible)
 * 3. User-imported RFC 5545 ICS holiday & makeup-workday feeds
 * 4. Built-in statutory holidays + makeup workdays (`CN`, `US`, `JP`, `UK`, `DE`, `SG`)
 *
 * Precedence: date overrides > legacy custom holidays > imported ICS feeds > built-in datasets.
 */
internal class DefaultRegionalHolidayCalendar(
    private val customHolidaysByRegion: Map<String, Map<LocalDate, String>> = emptyMap(),
    private val dateOverridesByRegion: Map<String, Map<LocalDate, HolidayDateOverride>> = emptyMap(),
    private val importedFeedsByRegion: Map<String, List<IcsHolidayFeed>> = emptyMap(),
) : RegionalHolidayCalendar {
    private val normalizedCustom: Map<String, Map<LocalDate, String>> =
        buildMap {
            for ((region, map) in customHolidaysByRegion) {
                val code = normalizeHolidayRegion(region)
                put(code, get(code).orEmpty() + map)
            }
        }

    private val normalizedOverrides: Map<String, Map<LocalDate, HolidayDateOverride>> =
        buildMap {
            for ((region, map) in dateOverridesByRegion) {
                val code = normalizeHolidayRegion(region)
                put(code, get(code).orEmpty() + map)
            }
        }

    private val normalizedFeeds: Map<String, List<IcsHolidayFeed>> =
        buildMap {
            for ((region, feeds) in importedFeedsByRegion) {
                val code = normalizeHolidayRegion(region)
                put(code, get(code).orEmpty() + feeds)
            }
        }

    fun withImportedFeed(feed: IcsHolidayFeed): DefaultRegionalHolidayCalendar {
        val code = normalizeHolidayRegion(feed.region)
        val merged = normalizedFeeds.toMutableMap()
        val updated = merged[code].orEmpty().filterNot { it.sourceName == feed.sourceName } + feed
        merged[code] = updated
        return DefaultRegionalHolidayCalendar(
            customHolidaysByRegion = normalizedCustom,
            dateOverridesByRegion = normalizedOverrides,
            importedFeedsByRegion = merged,
        )
    }

    fun withOverride(
        region: String,
        override: HolidayDateOverride,
    ): DefaultRegionalHolidayCalendar {
        val code = normalizeHolidayRegion(region)
        val merged = normalizedOverrides.toMutableMap()
        val regionMap = merged[code].orEmpty().toMutableMap()
        regionMap[override.date] = override
        merged[code] = regionMap
        return DefaultRegionalHolidayCalendar(
            customHolidaysByRegion = normalizedCustom,
            dateOverridesByRegion = merged,
            importedFeedsByRegion = normalizedFeeds,
        )
    }

    override fun isHoliday(
        date: LocalDate,
        region: String,
    ): Boolean = evaluateDay(date, region).isHoliday

    override fun holidayName(
        date: LocalDate,
        region: String,
    ): String? {
        val eval = evaluateDay(date, region)
        return if (eval.isHoliday) eval.label else null
    }

    override fun isMakeupWorkday(
        date: LocalDate,
        region: String,
    ): Boolean = evaluateDay(date, region).isMakeupWorkday

    override fun isWorkingDay(
        date: LocalDate,
        region: String,
    ): Boolean = evaluateDay(date, region).isWorkingDay

    override fun evaluateDay(
        date: LocalDate,
        region: String,
    ): RegionalDayEvaluation {
        val code = normalizeHolidayRegion(region)

        // 1. Explicit per-date user overrides (highest priority, can also cancel a statutory holiday).
        normalizedOverrides[code]?.get(date)?.let { override ->
            return when (override.kind) {
                HolidayOverrideKind.HOLIDAY ->
                    RegionalDayEvaluation(
                        date = date,
                        region = code,
                        kind = RegionalDayKind.CUSTOM_HOLIDAY,
                        label = override.label?.trim()?.takeIf { it.isNotEmpty() } ?: "自定义节假日",
                        source = "override",
                    )
                HolidayOverrideKind.MAKEUP_WORKDAY ->
                    RegionalDayEvaluation(
                        date = date,
                        region = code,
                        kind = RegionalDayKind.MAKEUP_WORKDAY,
                        label = override.label?.trim()?.takeIf { it.isNotEmpty() } ?: "调休补班",
                        source = "override",
                    )
                HolidayOverrideKind.WORKING_DAY ->
                    RegionalDayEvaluation(
                        date = date,
                        region = code,
                        kind = RegionalDayKind.REGULAR_WEEKDAY,
                        label = override.label?.trim()?.takeIf { it.isNotEmpty() },
                        source = "override",
                    )
            }
        }

        // 2. Legacy custom holiday map.
        normalizedCustom[code]?.get(date)?.let { customName ->
            return RegionalDayEvaluation(
                date = date,
                region = code,
                kind = RegionalDayKind.CUSTOM_HOLIDAY,
                label = customName,
                source = "custom",
            )
        }

        // 3. User-imported ICS feeds (newest feed wins on conflict).
        val feeds = normalizedFeeds[code].orEmpty()
        for (feed in feeds.asReversed()) {
            val entry = feed.lookup(date) ?: continue
            return if (entry.isMakeupWorkday) {
                RegionalDayEvaluation(
                    date = date,
                    region = code,
                    kind = RegionalDayKind.MAKEUP_WORKDAY,
                    label = entry.summary,
                    source = "ics:${feed.sourceName}",
                )
            } else {
                RegionalDayEvaluation(
                    date = date,
                    region = code,
                    kind = RegionalDayKind.ICS_HOLIDAY,
                    label = entry.summary,
                    source = "ics:${feed.sourceName}",
                )
            }
        }

        // 4. Built-in statutory holidays & adjusted makeup workdays.
        val builtinHoliday = builtinStatutoryHoliday(date, code)
        if (builtinHoliday != null) {
            return RegionalDayEvaluation(
                date = date,
                region = code,
                kind = RegionalDayKind.STATUTORY_HOLIDAY,
                label = builtinHoliday,
                source = "builtin:$code",
            )
        }
        val builtinMakeup = builtinMakeupWorkday(date, code)
        if (builtinMakeup != null) {
            return RegionalDayEvaluation(
                date = date,
                region = code,
                kind = RegionalDayKind.MAKEUP_WORKDAY,
                label = builtinMakeup,
                source = "builtin:$code",
            )
        }

        // 5. Weekend vs regular weekday.
        val isWeekend = date.dayOfWeek == DayOfWeek.SATURDAY || date.dayOfWeek == DayOfWeek.SUNDAY
        return RegionalDayEvaluation(
            date = date,
            region = code,
            kind = if (isWeekend) RegionalDayKind.WEEKEND else RegionalDayKind.REGULAR_WEEKDAY,
            source = "builtin:$code",
        )
    }

    private fun builtinStatutoryHoliday(
        date: LocalDate,
        code: String,
    ): String? =
        when (code) {
            "CN" -> cnStatutoryHoliday(date)
            "US" -> usFederalHolidayWithObserved(date)
            "JP" -> jpNationalHoliday(date)
            "UK" -> ukBankHoliday(date)
            "DE" -> deFederalHoliday(date)
            "SG" -> sgPublicHoliday(date)
            else -> null
        }

    private fun builtinMakeupWorkday(
        date: LocalDate,
        code: String,
    ): String? =
        when (code) {
            "CN" -> CN_MAKEUP_WORKDAYS_2025_2027[date]
            else -> null
        }

    private fun cnStatutoryHoliday(date: LocalDate): String? {
        CN_STATUTORY_HOLIDAYS_2025_2027[date]?.let { return it }
        if (date.year in 2025..2027) return null
        // Outside verified annual schedules, keep only fixed Gregorian statutory days
        // per State Council Decree No. 795 Article 2:
        // https://app.www.gov.cn/govdata/gov/202411/12/521605/article.html
        // Jan 1, May 1..2 from 2025 onward (May 1 before 2025), Oct 1..3;
        // never extend to 5/5, 10/7, or guess makeup workdays.
        return when {
            date.month == Month.JANUARY && date.dayOfMonth == 1 -> "元旦"
            date.month == Month.MAY && (date.dayOfMonth == 1 || (date.year >= 2025 && date.dayOfMonth == 2)) -> "劳动节"
            date.month == Month.OCTOBER && date.dayOfMonth in 1..3 -> "国庆节"
            else -> null
        }
    }

    private fun usFederalHolidayWithObserved(date: LocalDate): String? {
        val year = date.year
        val fixedByYear =
            listOf(
                LocalDate.of(year, Month.JANUARY, 1) to "New Year's Day",
                LocalDate.of(year, Month.JUNE, 19) to "Juneteenth",
                LocalDate.of(year, Month.JULY, 4) to "Independence Day",
                LocalDate.of(year, Month.NOVEMBER, 11) to "Veterans Day",
                LocalDate.of(year, Month.DECEMBER, 25) to "Christmas Day",
                LocalDate.of(year + 1, Month.JANUARY, 1) to "New Year's Day",
            )
        for ((actual, name) in fixedByYear) {
            if (date == actual) return name
            val observed =
                when (actual.dayOfWeek) {
                    DayOfWeek.SATURDAY -> actual.minusDays(1)
                    DayOfWeek.SUNDAY -> actual.plusDays(1)
                    else -> actual
                }
            if (date == observed && observed != actual) return "$name (Observed)"
        }
        return when (date) {
            nthWeekdayOfMonth(year, Month.JANUARY, DayOfWeek.MONDAY, 3) -> "Martin Luther King Jr. Day"
            nthWeekdayOfMonth(year, Month.FEBRUARY, DayOfWeek.MONDAY, 3) -> "Presidents' Day"
            LocalDate.of(year, Month.MAY, 1).with(TemporalAdjusters.lastInMonth(DayOfWeek.MONDAY)) -> "Memorial Day"
            nthWeekdayOfMonth(year, Month.SEPTEMBER, DayOfWeek.MONDAY, 1) -> "Labor Day"
            nthWeekdayOfMonth(year, Month.OCTOBER, DayOfWeek.MONDAY, 2) -> "Columbus Day"
            nthWeekdayOfMonth(year, Month.NOVEMBER, DayOfWeek.THURSDAY, 4) -> "Thanksgiving Day"
            else -> null
        }
    }

    private fun jpNationalHoliday(date: LocalDate): String? {
        jpBaseHoliday(date)?.let { return it }
        // 振替休日 (Furikae Kyujitsu): substitute holiday on first non-holiday weekday after a Sunday holiday.
        if (date.dayOfWeek != DayOfWeek.SUNDAY) {
            var cursor = date.minusDays(1)
            while (jpBaseHoliday(cursor) != null) {
                if (cursor.dayOfWeek == DayOfWeek.SUNDAY) {
                    return "振替休日"
                }
                cursor = cursor.minusDays(1)
            }
        }
        // 国民の休日 (Citizens' holiday): weekday sandwiched between two national holidays.
        if (date.dayOfWeek != DayOfWeek.SUNDAY &&
            jpBaseHoliday(date.minusDays(1)) != null &&
            jpBaseHoliday(date.plusDays(1)) != null
        ) {
            return "国民の休日"
        }
        return null
    }

    private fun jpBaseHoliday(date: LocalDate): String? {
        val year = date.year
        val vernalDay = jpVernalEquinoxDay(year)
        val autumnalDay = jpAutumnalEquinoxDay(year)
        return when (date) {
            LocalDate.of(year, Month.JANUARY, 1) -> "元日"
            nthWeekdayOfMonth(year, Month.JANUARY, DayOfWeek.MONDAY, 2) -> "成人の日"
            LocalDate.of(year, Month.FEBRUARY, 11) -> "建国記念の日"
            LocalDate.of(year, Month.FEBRUARY, 23) -> "天皇誕生日"
            LocalDate.of(year, Month.MARCH, vernalDay) -> "春分の日"
            LocalDate.of(year, Month.APRIL, 29) -> "昭和の日"
            LocalDate.of(year, Month.MAY, 3) -> "憲法記念日"
            LocalDate.of(year, Month.MAY, 4) -> "みどりの日"
            LocalDate.of(year, Month.MAY, 5) -> "こどもの日"
            nthWeekdayOfMonth(year, Month.JULY, DayOfWeek.MONDAY, 3) -> "海の日"
            LocalDate.of(year, Month.AUGUST, 11) -> "山の日"
            nthWeekdayOfMonth(year, Month.SEPTEMBER, DayOfWeek.MONDAY, 3) -> "敬老の日"
            LocalDate.of(year, Month.SEPTEMBER, autumnalDay) -> "秋分の日"
            nthWeekdayOfMonth(year, Month.OCTOBER, DayOfWeek.MONDAY, 2) -> "スポーツの日"
            LocalDate.of(year, Month.NOVEMBER, 3) -> "文化の日"
            LocalDate.of(year, Month.NOVEMBER, 23) -> "勤労感謝の日"
            else -> null
        }
    }

    private fun ukBankHoliday(date: LocalDate): String? {
        val year = date.year
        val easter = gregorianEasterSunday(year)
        val newYear = LocalDate.of(year, Month.JANUARY, 1)
        val newYearObserved =
            when (newYear.dayOfWeek) {
                DayOfWeek.SATURDAY -> newYear.plusDays(2)
                DayOfWeek.SUNDAY -> newYear.plusDays(1)
                else -> newYear
            }
        val christmas = LocalDate.of(year, Month.DECEMBER, 25)
        val boxing = LocalDate.of(year, Month.DECEMBER, 26)
        val christmasSub: LocalDate?
        val boxingSub: LocalDate?
        when (christmas.dayOfWeek) {
            DayOfWeek.FRIDAY -> {
                christmasSub = null
                boxingSub = LocalDate.of(year, Month.DECEMBER, 28)
            }
            DayOfWeek.SATURDAY -> {
                christmasSub = LocalDate.of(year, Month.DECEMBER, 27)
                boxingSub = LocalDate.of(year, Month.DECEMBER, 28)
            }
            DayOfWeek.SUNDAY -> {
                christmasSub = LocalDate.of(year, Month.DECEMBER, 27)
                boxingSub = null
            }
            else -> {
                christmasSub = null
                boxingSub = null
            }
        }
        return when (date) {
            newYearObserved -> if (newYearObserved == newYear) "New Year's Day" else "New Year's Day (Substitute)"
            easter.minusDays(2) -> "Good Friday"
            easter.plusDays(1) -> "Easter Monday"
            nthWeekdayOfMonth(year, Month.MAY, DayOfWeek.MONDAY, 1) -> "Early May Bank Holiday"
            LocalDate.of(year, Month.MAY, 1).with(TemporalAdjusters.lastInMonth(DayOfWeek.MONDAY)) ->
                "Spring Bank Holiday"
            LocalDate.of(year, Month.AUGUST, 1).with(TemporalAdjusters.lastInMonth(DayOfWeek.MONDAY)) ->
                "Summer Bank Holiday"
            christmas -> "Christmas Day"
            boxing -> "Boxing Day"
            christmasSub -> "Christmas Day (Substitute)"
            boxingSub -> "Boxing Day (Substitute)"
            else -> null
        }
    }

    private fun deFederalHoliday(date: LocalDate): String? {
        val year = date.year
        val easter = gregorianEasterSunday(year)
        return when (date) {
            LocalDate.of(year, Month.JANUARY, 1) -> "Neujahr"
            easter.minusDays(2) -> "Karfreitag"
            easter.plusDays(1) -> "Ostermontag"
            LocalDate.of(year, Month.MAY, 1) -> "Tag der Arbeit"
            easter.plusDays(39) -> "Christi Himmelfahrt"
            easter.plusDays(50) -> "Pfingstmontag"
            LocalDate.of(year, Month.OCTOBER, 3) -> "Tag der Deutschen Einheit"
            LocalDate.of(year, Month.DECEMBER, 25) -> "1. Weihnachtstag"
            LocalDate.of(year, Month.DECEMBER, 26) -> "2. Weihnachtstag"
            else -> null
        }
    }

    private fun sgPublicHoliday(date: LocalDate): String? {
        sgBaseHoliday(date)?.let { return it }
        // In Singapore, when a public holiday falls on Sunday, the following Monday is a public holiday.
        if (date.dayOfWeek == DayOfWeek.MONDAY) {
            val sundayHoliday = sgBaseHoliday(date.minusDays(1))
            if (sundayHoliday != null) return "$sundayHoliday (Observed)"
        }
        return null
    }

    private fun sgBaseHoliday(date: LocalDate): String? {
        SG_MOVABLE_HOLIDAYS_2025_2027[date]?.let { return it }
        val year = date.year
        val easter = gregorianEasterSunday(year)
        return when (date) {
            LocalDate.of(year, Month.JANUARY, 1) -> "New Year's Day"
            easter.minusDays(2) -> "Good Friday"
            LocalDate.of(year, Month.MAY, 1) -> "Labour Day"
            LocalDate.of(year, Month.AUGUST, 9) -> "National Day"
            LocalDate.of(year, Month.DECEMBER, 25) -> "Christmas Day"
            else -> null
        }
    }

    private fun nthWeekdayOfMonth(
        year: Int,
        month: Month,
        dayOfWeek: DayOfWeek,
        nth: Int,
    ): LocalDate = LocalDate.of(year, month, 1).with(TemporalAdjusters.dayOfWeekInMonth(nth, dayOfWeek))

    private fun jpVernalEquinoxDay(year: Int): Int = (20.8431 + 0.242194 * (year - 1980) - ((year - 1980) / 4)).toInt()

    private fun jpAutumnalEquinoxDay(year: Int): Int = (23.2488 + 0.242194 * (year - 1980) - ((year - 1980) / 4)).toInt()

    companion object {
        private val CN_STATUTORY_HOLIDAYS_2025_2027: Map<LocalDate, String> =
            buildMap {
                // 2025 official State Council schedule
                put(LocalDate.of(2025, 1, 1), "元旦")
                (28..31).forEach { put(LocalDate.of(2025, 1, it), "春节") }
                (1..4).forEach { put(LocalDate.of(2025, 2, it), "春节") }
                (4..6).forEach { put(LocalDate.of(2025, 4, it), "清明节") }
                (1..5).forEach { put(LocalDate.of(2025, 5, it), "劳动节") }
                put(LocalDate.of(2025, 5, 31), "端午节")
                (1..2).forEach { put(LocalDate.of(2025, 6, it), "端午节") }
                (1..8).forEach { put(LocalDate.of(2025, 10, it), if (it == 6) "中秋节" else "国庆节") }

                // 2026 official State Council schedule
                (1..3).forEach { put(LocalDate.of(2026, 1, it), "元旦") }
                (15..23).forEach { put(LocalDate.of(2026, 2, it), "春节") }
                (4..6).forEach { put(LocalDate.of(2026, 4, it), "清明节") }
                (1..5).forEach { put(LocalDate.of(2026, 5, it), "劳动节") }
                (19..21).forEach { put(LocalDate.of(2026, 6, it), "端午节") }
                (25..27).forEach { put(LocalDate.of(2026, 9, it), "中秋节") }
                (1..7).forEach { put(LocalDate.of(2026, 10, it), "国庆节") }

                // 2027 official State Council schedule (国办发明电〔2026〕10号):
                // https://www.forestry.gov.cn/lyj/1/szxx/20261105/695102.html
                (1..3).forEach { put(LocalDate.of(2027, 1, it), "元旦") }
                (5..13).forEach { put(LocalDate.of(2027, 2, it), "春节") }
                (3..5).forEach { put(LocalDate.of(2027, 4, it), "清明节") }
                (1..5).forEach { put(LocalDate.of(2027, 5, it), "劳动节") }
                put(LocalDate.of(2027, 6, 9), "端午节")
                put(LocalDate.of(2027, 9, 15), "中秋节")
                (1..7).forEach { put(LocalDate.of(2027, 10, it), "国庆节") }
            }

        private val CN_MAKEUP_WORKDAYS_2025_2027: Map<LocalDate, String> =
            mapOf(
                // 2025 adjusted workdays (调休补班)
                LocalDate.of(2025, 1, 26) to "春节调休补班",
                LocalDate.of(2025, 2, 8) to "春节调休补班",
                LocalDate.of(2025, 4, 27) to "劳动节调休补班",
                LocalDate.of(2025, 9, 28) to "国庆节调休补班",
                LocalDate.of(2025, 10, 11) to "国庆节调休补班",
                // 2026 adjusted workdays (调休补班)
                LocalDate.of(2026, 1, 4) to "元旦调休补班",
                LocalDate.of(2026, 2, 14) to "春节调休补班",
                LocalDate.of(2026, 2, 28) to "春节调休补班",
                LocalDate.of(2026, 5, 9) to "劳动节调休补班",
                LocalDate.of(2026, 9, 20) to "国庆节调休补班",
                LocalDate.of(2026, 10, 10) to "国庆节调休补班",
                // 2027 adjusted workdays (国办发明电〔2026〕10号)
                LocalDate.of(2027, 1, 31) to "春节调休补班",
                LocalDate.of(2027, 2, 14) to "春节调休补班",
                LocalDate.of(2027, 5, 8) to "劳动节调休补班",
                LocalDate.of(2027, 9, 26) to "国庆节调休补班",
                LocalDate.of(2027, 10, 9) to "国庆节调休补班",
            )

        private val SG_MOVABLE_HOLIDAYS_2025_2027: Map<LocalDate, String> =
            mapOf(
                // 2025
                LocalDate.of(2025, 1, 29) to "Chinese New Year",
                LocalDate.of(2025, 1, 30) to "Chinese New Year",
                LocalDate.of(2025, 3, 31) to "Hari Raya Puasa",
                LocalDate.of(2025, 5, 12) to "Vesak Day",
                LocalDate.of(2025, 6, 7) to "Hari Raya Haji",
                LocalDate.of(2025, 10, 20) to "Deepavali",
                // 2026
                LocalDate.of(2026, 2, 17) to "Chinese New Year",
                LocalDate.of(2026, 2, 18) to "Chinese New Year",
                LocalDate.of(2026, 3, 21) to "Hari Raya Puasa",
                LocalDate.of(2026, 5, 31) to "Vesak Day",
                LocalDate.of(2026, 5, 27) to "Hari Raya Haji",
                LocalDate.of(2026, 11, 8) to "Deepavali",
                // 2027 (MOM press release):
                // https://www.mom.gov.sg/newsroom/press-releases/2026/0618-public-holidays-for-2027
                LocalDate.of(2027, 2, 6) to "Chinese New Year",
                LocalDate.of(2027, 2, 7) to "Chinese New Year",
                LocalDate.of(2027, 3, 10) to "Hari Raya Puasa",
                LocalDate.of(2027, 5, 20) to "Vesak Day",
                LocalDate.of(2027, 5, 17) to "Hari Raya Haji",
                LocalDate.of(2027, 10, 28) to "Deepavali",
            )
    }
}

/** Anonymous Gregorian algorithm (Meeus/Jones/Butcher) for Easter Sunday. */
internal fun gregorianEasterSunday(year: Int): LocalDate {
    val a = year % 19
    val b = year / 100
    val c = year % 100
    val d = b / 4
    val e = b % 4
    val f = (b + 8) / 25
    val g = (b - f + 1) / 3
    val h = (19 * a + b - d - g + 15) % 30
    val i = c / 4
    val k = c % 4
    val l = (32 + 2 * e + 2 * i - h - k) % 7
    val m = (a + 11 * h + 22 * l) / 451
    val month = (h + l - 7 * m + 114) / 31
    val day = ((h + l - 7 * m + 114) % 31) + 1
    return LocalDate.of(year, month, day)
}

private fun unfoldIcsLines(raw: String): List<String> {
    val normalized = raw.replace("\r\n", "\n").replace("\r", "\n")
    val result = mutableListOf<String>()
    for (line in normalized.split('\n')) {
        if ((line.startsWith(' ') || line.startsWith('\t')) && result.isNotEmpty()) {
            result[result.lastIndex] = result.last() + line.substring(1)
        } else if (line.isNotEmpty()) {
            result.add(line)
        }
    }
    return result
}

private fun parseIcsLocalDate(raw: String): LocalDate? {
    val digits = raw.trim().takeWhile { it.isDigit() }
    if (digits.length < 8) return null
    return runCatching {
        LocalDate.parse(digits.substring(0, 8), DateTimeFormatter.BASIC_ISO_DATE)
    }.getOrNull()
}

private val icsMidnightDateTimeRegex = Regex("^\\d{8}T000000Z?$", RegexOption.IGNORE_CASE)

private fun isIcsMidnightDateTime(raw: String): Boolean = icsMidnightDateTimeRegex.matches(raw.trim())

private fun parseRruleUntilDate(rruleUpper: String): LocalDate? {
    val token = rruleUpper.split(';').firstOrNull { it.startsWith("UNTIL=") } ?: return null
    return parseIcsLocalDate(token.substringAfter("UNTIL="))
}

private fun unescapeIcsText(raw: String): String =
    buildString(raw.length) {
        var idx = 0
        while (idx < raw.length) {
            val ch = raw[idx]
            if (ch == '\\' && idx + 1 < raw.length) {
                when (val next = raw[idx + 1]) {
                    'n', 'N' -> append('\n')
                    ',', ';', '\\' -> append(next)
                    else -> {
                        append(ch)
                        append(next)
                    }
                }
                idx += 2
            } else {
                append(ch)
                idx++
            }
        }
    }

private fun detectMakeupWorkday(
    summary: String,
    customDayType: String?,
): Boolean {
    if (customDayType?.equals("WORKDAY", ignoreCase = true) == true) return true
    if (customDayType?.equals("HOLIDAY", ignoreCase = true) == true) return false
    val lower = summary.lowercase()
    return "(班)" in summary ||
        "（班）" in summary ||
        "补班" in summary ||
        "调休上班" in summary ||
        "调休工作" in summary ||
        "上班" in summary ||
        "makeup workday" in lower ||
        "adjusted workday" in lower
}
