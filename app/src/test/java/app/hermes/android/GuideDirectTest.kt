package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class GuideDirectTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.of(2026, 12, 31)

    private fun command(text: String, intent: GuideIntent = GuideIntent.Do) =
        parseGuideDirect(GuideRequest(intent, text), zone, today)

    @Test
    fun onlyExplicitCommandsFromDoAreDirect() {
        for (intent in listOf(GuideIntent.Talk, GuideIntent.Show)) {
            assertNull(command("查看闹钟", intent))
            assertNull(command("地图搜索西湖", intent))
        }
        assertNull(command("页面上写着“查看闹钟”"))
        assertNull(command("不要打开计时器"))
        assertNull(command("打开计时器，然后删除闹钟"))
        assertNull(command("打开闹钟\n确认"))
        assertNull(command("https://example.org"))
        assertNull(command("新建日程：密码 123456"))
        assertNotNull(command("在地图里查公园，然后发送给朋友")!!.problem)
    }

    @Test
    fun queryAndCalendarDraftRequireExplicitFillPermission() {
        val search = command("请帮我在地图上搜索西湖。")!!
        assertEquals(GuideDirectKind.Map, search.kind)
        assertEquals("西湖", search.value)
        assertTrue(search.needsFill)
        val event = command("新建日程：明天 14:00 讨论方案")!!
        assertEquals(GuideDirectKind.Calendar, event.kind)
        assertEquals("讨论方案", event.value)
        assertEquals(Instant.parse("2027-01-01T06:00:00Z").toEpochMilli(), event.begin)
        assertTrue(event.needsFill)
        assertTrue(command("添加日程 今天 15:00")!!.needsFill)
        assertFalse(command("新建一个日程")!!.needsFill)
        assertNull(command("新建日程：下周开会")!!.begin)
        assertNotNull(command("新建日程：2027-02-29 09:00 会议")!!.problem)
        assertNotNull(command("添加日程 今天 24:00 夜班")!!.problem)
    }

    @Test
    fun doNotGuessAmbiguousLocalTimesOrFollowEmbeddedHandlers() {
        for (value in listOf("2027-03-14 02:30", "2027-11-07 01:30")) {
            val input = GuideRequest(GuideIntent.Do, "新建日程：$value 讨论方案")
            assertNotNull(parseGuideDirect(input, ZoneId.of("America/New_York"), today)!!.problem)
        }
        val web = command("打开网页 https://example.org/news")!!
        assertEquals("https://example.org/news", web.value)
        assertNull(web.problem)
        assertNull(command("打开网页 intent://example.org"))
        for (url in listOf("http://example.org", "https://me@example.org", "https://127.0.0.1", "https://localhost", "https://a.local")) {
            assertNotNull(command("打开网页 $url")!!.problem)
        }
    }

    @Test
    fun onlyClockListsAreEligibleForArgumentFreeAppFunctions() {
        assertEquals("showAlarms", command("查看闹钟")!!.kind.displayFunction)
        assertEquals("showTimers", command("打开倒计时")!!.kind.displayFunction)
        assertEquals("07:30", command("帮我设个07:30的闹钟")!!.value)
        assertEquals("明天早上七点半", command("请帮我定个明天早上七点半的闹钟")!!.value)
        assertEquals("十五分钟", command("设置十五分钟倒计时")!!.value)
        assertEquals("5 分钟", command("设个 5 分钟的计时器")!!.value)
        assertEquals(
            setOf(GuideDirectKind.Alarms, GuideDirectKind.Timers),
            GuideDirectKind.entries.filter { it.displayFunction != null }.toSet(),
        )
        assertNull(command("取消闹钟"))
        assertNull(command("立即开始计时"))
    }

    @Test
    fun onlyAuthorizedLaunchableAndUnambiguousHandlersCanOpen() {
        val packages = setOf("clock", "other")
        val handlers = mapOf("A" to "clock", "B" to "other", "C" to "hidden")
        val follow = GuideGrant(readAll = true, controlAll = true)
        assertEquals("A", guideDirectTarget(follow, packages, handlers, "A"))
        assertNull(guideDirectTarget(follow, packages, handlers, null))
        assertNull(guideDirectTarget(follow, packages, handlers, "C"))
        assertNull(guideDirectTarget(GuideGrant(readAll = true), packages, handlers, "A"))
        assertNull(guideDirectTarget(GuideGrant(controlAll = true), packages, handlers, "A"))
        val one = GuideGrant(apps = packages, controls = setOf("clock"))
        assertEquals("A", guideDirectTarget(one, packages, handlers, "AndroidResolver"))
        assertNull(guideDirectTarget(one, setOf("other"), handlers, "B"))
    }

    @Test
    fun unavailableFunctionsMayUseIntentButRevocationOrSubmissionNeverReplays() = runTest {
        var called = 0
        var allowed = true
        val kind = GuideDirectKind.Alarms
        suspend fun route(probe: suspend (String) -> Boolean) =
            guideDisplayFunction(kind, { allowed }, probe) { called++; false }
        assertNull(route { false })
        assertNull(route { throw SecurityException() })
        assertNull(route { delay(1200); true })
        assertEquals(0, called)
        assertNotNull(route { allowed = false; true })
        assertEquals(0, called)
        allowed = true
        assertNotNull(route { true })
        assertEquals(1, called)
        assertNotNull(guideDisplayFunction(kind, { true }, { true }) { called++; delay(5000); true })
        assertEquals(2, called)
        assertNotNull(guideDisplayFunction(kind, { true }, { true }) { called++; throw SecurityException() })
        assertEquals(3, called)
    }

    @Test
    fun displayExecutionReceivesOnlyTheExactIdAndHonorsCancellation() = runTest {
        var didProbe = false
        assertNull(guideDisplayFunction(GuideDirectKind.AlarmEditor, { true }, { didProbe = true; true }) { error("unexpected") })
        assertFalse(didProbe)
        val result = guideDisplayFunction(GuideDirectKind.Timers, { true }, { it == "showTimers" }) {
            assertEquals("showTimers", it)
            true
        }
        assertNotNull(result)
        val cancellation = runCatching {
            guideDisplayFunction(GuideDirectKind.Timers, { true }, { true }) { throw CancellationException() }
        }.exceptionOrNull()
        assertTrue(cancellation is CancellationException)
    }
}
