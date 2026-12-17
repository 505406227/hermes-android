package app.hermes.android

import java.net.URI
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId

/** Only explicit, single-purpose instructions typed or dictated in the foreground Do editor. */
internal enum class GuideDirectKind(val app: String, val displayFunction: String? = null) {
    Calendar("日历"),
    Map("地图"),
    Web("浏览器"),
    Alarms("时钟", "showAlarms"),
    Timers("时钟", "showTimers"),
    AlarmEditor("时钟"),
    TimerEditor("时钟"),
}

internal class GuideDirectCommand(
    val kind: GuideDirectKind,
    val value: String = "",
    val begin: Long? = null,
    val problem: String? = null,
) {
    val needsFill get() = kind == GuideDirectKind.Map || kind == GuideDirectKind.Calendar && (value.isNotEmpty() || begin != null)

    fun handoff(): String = when (kind) {
        GuideDirectKind.Calendar -> "请核对日程后保存"
        GuideDirectKind.Map -> "请在地图中查看"
        GuideDirectKind.Web -> "请在浏览器中查看"
        GuideDirectKind.Alarms -> "请在时钟里查看闹钟"
        GuideDirectKind.Timers -> "请在时钟里查看计时器"
        GuideDirectKind.AlarmEditor -> if (value.isBlank()) "请在时钟里设置闹钟" else "请在时钟里设置 $value 的闹钟"
        GuideDirectKind.TimerEditor -> if (value.isBlank()) "请在时钟里设置计时器" else "请在时钟里设置 $value 的计时器"
    }
}

private val courtesy = Regex("""^(?:请\s*)?(?:(?:麻烦你|帮我|替我|给我)\s*)?""")
private val mapRequest = Regex("""(?:在|用|打开)?地图(?:上|里)?(?:搜索|搜一下|搜|查找|查一下|查)\s*[：:]?\s*(.*)""")
private val calendarRequest = Regex("""(?:在日历(?:中|里)?)?(?:新建|创建|添加|准备)(?:一个|个)?(?:日程|日历事件)(?:草稿)?\s*[：:]?\s*(.*)""")
private val calendarTime = Regex("""(今天|明天|后天|\d{4}-\d{2}-\d{2})\s*(\d{1,2})[:：](\d{2})\s*(.*)""")
private val browserRequest = Regex("""(?:用浏览器)?打开(?:网页|网站|网址|链接)?\s*[：:]?\s*(https?://.*)""", RegexOption.IGNORE_CASE)
private const val CLOCK_PREFIX = """(?:设置|设|定|新建|准备)(?:一个|个)?\s*"""
private const val SPOKEN_NUMBER = """[零一二两三四五六七八九十]{1,3}"""
private val alarmRequest = Regex(
    CLOCK_PREFIX + """((?:(?:明天|今天|后天)?(?:明早|上午|下午|早上|晚上)?(?:[01]?\d|2[0-3]|$SPOKEN_NUMBER)(?:[:：][0-5]\d|点(?:半|(?:[0-5]?\d|$SPOKEN_NUMBER)分?)?))?)\s*的?闹钟""",
)
private val timerRequest = Regex(CLOCK_PREFIX + """((?:(?:[1-9]\d{0,3}|$SPOKEN_NUMBER)\s*(?:分钟|秒钟|小时|秒))?)\s*的?(?:计时器|倒计时)""")
private val multiple = Regex("""[;；]|然后|并且|接着|再帮我|[，,]\s*(?:再|帮我|打开|发送|提交|保存)""")

internal fun parseGuideDirect(
    input: GuideRequest,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(zone),
): GuideDirectCommand? {
    if (input.intent != GuideIntent.Do) return null
    val raw = input.text.trim()
    if (raw.length !in 2..480 || raw.any { it.isISOControl() } || privateGuideLabel(raw)) return null
    val text = raw.replaceFirst(courtesy, "").removeSuffix("。").trim()
    when (text) {
        "打开闹钟", "查看闹钟", "看看闹钟", "打开闹钟列表", "查看闹钟列表" -> return GuideDirectCommand(GuideDirectKind.Alarms)
        "打开计时器", "查看计时器", "打开倒计时", "查看倒计时", "打开计时器列表" -> return GuideDirectCommand(GuideDirectKind.Timers)
    }
    alarmRequest.matchEntire(text)?.let { return GuideDirectCommand(GuideDirectKind.AlarmEditor, it.groupValues[1]) }
    timerRequest.matchEntire(text)?.let { return GuideDirectCommand(GuideDirectKind.TimerEditor, it.groupValues[1]) }
    browserRequest.matchEntire(text)?.let {
        val value = it.groupValues[1]
        val url = runCatching { URI(value) }.getOrNull()
        if (url == null || !url.scheme.equals("https", ignoreCase = true) || url.host.isNullOrBlank() ||
            url.rawUserInfo != null || url.port !in setOf(-1, 443) || !url.host.contains('.') ||
            url.host.substringAfterLast('.').all(Char::isDigit) || url.host.endsWith(".local", ignoreCase = true)
        ) {
            return GuideDirectCommand(GuideDirectKind.Web, problem = "请提供完整的 HTTPS 网页地址")
        }
        return GuideDirectCommand(GuideDirectKind.Web, value)
    }
    mapRequest.matchEntire(text)?.let {
        val place = it.groupValues[1].trim()
        if (place.length !in 1..100 || multiple.containsMatchIn(place) || place.contains("://")) {
            return GuideDirectCommand(GuideDirectKind.Map, problem = "请只说一个要查的地点")
        }
        return GuideDirectCommand(GuideDirectKind.Map, place)
    }
    val heading = calendarRequest.matchEntire(text)?.groupValues?.get(1)?.trim() ?: return null
    if (heading.length > 140 || multiple.containsMatchIn(heading)) {
        return GuideDirectCommand(GuideDirectKind.Calendar, problem = "请一次只说一条日程")
    }
    val timed = calendarTime.matchEntire(heading) ?: return GuideDirectCommand(GuideDirectKind.Calendar, heading)
    val (day, hour, minute, title) = timed.destructured
    val begin = try {
        val date = when (day) {
            "今天" -> today
            "明天" -> today.plusDays(1)
            "后天" -> today.plusDays(2)
            else -> LocalDate.parse(day)
        }
        val local = date.atTime(hour.toInt(), minute.toInt())
        zone.rules.getValidOffsets(local).singleOrNull()?.let { local.toInstant(it).toEpochMilli() }
    } catch (_: DateTimeException) {
        null
    }
    return if (begin == null) {
        GuideDirectCommand(GuideDirectKind.Calendar, problem = "请核对日程日期和时间")
    } else {
        GuideDirectCommand(GuideDirectKind.Calendar, title, begin)
    }
}
