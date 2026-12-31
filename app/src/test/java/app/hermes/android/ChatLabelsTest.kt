package app.hermes.android

import app.hermes.android.designsystem.HermesStateTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLabelsTest {
    private val locales = listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)
    private val tool = Part.Tool("id", "terminal", "completed", "hidden command", "hidden output", 0L, false, device = ToolDevice.User)

    @Test
    fun deviceLabelsFollowEvidenceEvenWhenTheLanguageChanges() {
        val claimed = ToolLocations { it.id == "id" }
        val remote = tool.copy(callId = "other")
        val server = tool.copy(device = null)
        val phone = requireNotNull(claimed.resolve(tool.target()))
        val user = requireNotNull(claimed.resolve(remote.target()))
        assertEquals(listOf("这台手机", "This phone", "هذا الهاتف"), locales.map { phone.label(it) })
        assertEquals(listOf("用户设备", "Your device", "جهازك"), locales.map { user.label(it) })
        assertNull(claimed.resolve(server.target()))
        assertNull(claimed.summary(listOf(server.target())))
        val all = requireNotNull(claimed.summary(listOf(tool.target(), remote.target(), server.target())))
        val others = requireNotNull(claimed.summary(listOf(remote.target(), server.target())))
        assertEquals(listOf("含手机操作", "Includes this phone", "يشمل هذا الهاتف"), locales.map { all.device.label(it, all.mixed) })
        assertEquals(listOf("含设备操作", "Includes your device", "يشمل جهازك"), locales.map { others.device.label(it, others.mixed) })
        assertEquals("这台手机", phone.label(HermesLocale.SYSTEM))
    }

    @Test
    fun spokenLabelKeepsTheDestinationAndStateWithoutReadingTheCommand() {
        fun spoken(
            locale: HermesLocale,
            target: ToolDevice?,
        ) = toolHeaderDescription(locale, tool.action().title(locale), target, toolDisplayStateLabel(tool, locale))

        assertEquals("工具 执行命令，这台手机，完成", spoken(HermesLocale.ZH_CN, ToolDevice.Phone))
        assertEquals("Run command, Your device, Done", spoken(HermesLocale.EN, ToolDevice.User))
        assertEquals("Run command, Done", spoken(HermesLocale.EN, null))
        assertEquals("\u2068تنفيذ أمر\u2069، هذا الهاتف، اكتمل", spoken(HermesLocale.AR, ToolDevice.Phone))
        assertEquals("\u2068Build_2\u2069، متوقف مؤقتًا", toolHeaderDescription(HermesLocale.AR, "Build_2", null, "متوقف مؤقتًا"))
        for (action in ToolAction.entries) {
            assertFalse(action.title(HermesLocale.AR).startsWith("جارٍ"))
            assertEquals("جارٍ " + action.title(HermesLocale.AR), localizeLiveProcessLabel("正在" + action.label, HermesLocale.AR))
        }
    }

    @Test
    fun mcpLabelsKeepTheNamedConnectionAndNeverGuessTheActionFromText() {
        val call = tool.copy(name = "mcp__Office_1__phone_act", preview = """{"action":"click","text":"hidden command"}""")
        val click = listOf("点按控件", "Tap control", "النقر على عنصر")
        for ((locale, title) in locales.zip(click)) {
            val label = requireNotNull(call.mcpLabel(locale))
            assertTrue(label.contains(title))
            assertTrue(label.contains("Office_1"))
            assertFalse(label.contains("hidden"))
            assertTrue(toolHeaderDescription(locale, label, null, toolDisplayStateLabel(call, locale)).contains(label))
            val literal = call.copy(name = "mcp__Office_1__Tap.Control-3")
            assertTrue(requireNotNull(literal.mcpLabel(locale)).contains("Tap.Control-3"))
            val unknown = call.copy(preview = """{"text":"click"}""")
            assertTrue(requireNotNull(unknown.mcpLabel(locale)).contains(AppStrings.resolve(locale, AppStringKey.MOBILE_OP_GENERIC)))
            assertEquals(unknown.mcpLabel(locale), call.copy(preview = "{\"action\":\"click\"").mcpLabel(locale))
            assertNull(tool.mcpLabel(locale))
        }
    }

    @Test
    fun discoveryUsesTheIssueAtRenderTimeAndNeverMatchesTheTextOfAnError() {
        val literal = connectionProblem(ServiceIssue.DNS)
        val typed = LoginDiscoveryProblem(discoveryFailure(ServiceIssue.DNS, 0, 123L))
        val supplied = LoginDiscoveryProblem(NativeSignInException(literal, issue = ServiceIssue.DNS))
        for (locale in locales) {
            assertEquals(AppStrings.resolve(locale, AppStringKey.GUIDE_DNS), typed.message(locale))
            assertEquals(literal, supplied.message(locale))
            val custom = NativeSignInException("Office_1", issue = ServiceIssue.TLS)
            assertEquals("Office_1", LoginDiscoveryProblem(custom).message(locale))
            val offline = LoginDiscoveryProblem(ServiceIssue.OFFLINE)
            assertEquals(AppStrings.resolve(locale, AppStringKey.GUIDE_OFFLINE), offline.message(locale))
            val unsupported = LoginDiscoveryProblem(discoveryFailure(ServiceIssue.UNSUPPORTED, 404, null))
            assertEquals(AppStrings.resolve(locale, AppStringKey.START_NOT_SUPPORTED), unsupported.message(locale))
            assertNull(serverRetryHint(2_000L, 2_000L, locale))
        }
        assertEquals("Retry in 1 s", serverRetryHint(2_000L, 1_001L, HermesLocale.EN))
        assertEquals("Retry in 2 min", serverRetryHint(61_001L, 1_000L, HermesLocale.EN))
        assertTrue(requireNotNull(serverRetryHint(61_001L, 1_000L, HermesLocale.AR)).contains("دقيقة"))
    }

    @Test
    fun differentToolOutcomesAreNeverAnnouncedAsSuccess() {
        val states = listOf("running", "paused", "declined", "failed", "completed")

        fun labels(locale: HermesLocale) = states.map { toolDisplayStateLabel(tool.copy(status = it), locale) }

        assertEquals(listOf("运行中", "已暂停", "已拒绝", "失败", "完成"), labels(HermesLocale.ZH_CN))
        assertEquals(listOf("Running", "Paused", "Denied", "Failed", "Done"), labels(HermesLocale.EN))
        assertEquals(listOf("قيد التشغيل", "متوقف مؤقتًا", "مرفوض", "فشل", "اكتمل"), labels(HermesLocale.AR))
        assertEquals("Failed", toolDisplayStateLabel(tool.copy(failed = true), HermesLocale.EN))
    }

    @Test
    fun typedDiscoveryFailuresFollowTheCurrentLocaleAndKeepOtherDetailsLiteral() {
        val secure = LoginDiscoveryProblem(ServiceIssue.TLS, "old language")
        val literal = LoginDiscoveryProblem(ServiceIssue.REJECTED, "Check the certificate")
        for ((locale, term) in locales.zip(listOf("证书", "certificate", "الشهادة"))) {
            assertTrue(secure.message(locale).contains(term))
            assertEquals(AppStrings.resolve(locale, AppStringKey.GUIDE_TLS), secure.message(locale))
            assertEquals("Check the certificate", literal.message(locale))
            val date = mapOf(HermesLocale.ZH_CN to "日期", HermesLocale.EN to "date", HermesLocale.AR to "تاريخ")
            val website = AppStrings.resolve(locale, AppStringKey.START_LINK_TLS)
            val network = mapOf(HermesLocale.ZH_CN to "网络", HermesLocale.EN to "network", HermesLocale.AR to "شبكة")
            assertTrue(website.contains(date.getValue(locale)))
            assertTrue(website.contains(network.getValue(locale)))
        }
    }

    @Test
    fun sidebarKeepsLastKnownStatusSeparateFromTheCurrentCheck() {
        val previous = ServerHealthSnapshot("example", ServerHealthState.HEALTHY, checkedAt = 1L)
        val failure = ServerCheck(issue = ServiceIssue.TLS)
        for ((locale, status) in locales.zip(listOf("无法安全连接", "Secure connection failed", "تعذّر الاتصال بأمان"))) {
            fun label(
                check: ServerCheck,
                sample: ServerHealthSnapshot? = null,
            ) = serverConnectionStatus(locale, "example", sample, check, local = false, current = true)

            assertEquals(status, label(failure).text)
            val stale = label(failure, previous)
            assertEquals(HermesStateTone.Warn, stale.tone)
            assertEquals(
                AppStrings.resolve(locale, AppStringKey.SITE_PRIOR, status, AppStrings.resolve(locale, AppStringKey.SITE_ONLINE)),
                stale.text,
            )
            assertEquals(AppStrings.resolve(locale, AppStringKey.SITE_CHECKING), label(failure.copy(checking = true)).text)
            assertEquals(AppStrings.resolve(locale, AppStringKey.SITE_FAILED), label(ServerCheck(issue = ServiceIssue.DNS)).text)
        }
    }

    @Test
    fun sidebarLabelsNameTheActionsAndSeparateReviewFromApproval() {
        fun labels(key: AppStringKey) = locales.map { AppStrings.resolve(it, key) }

        assertEquals(listOf("收起会话栏", "Close sidebar", "إغلاق الشريط الجانبي"), labels(AppStringKey.SIDEBAR_CLOSE))
        assertEquals(listOf("刷新会话列表", "Refresh chat list", "تحديث قائمة المحادثات"), labels(AppStringKey.SIDEBAR_REFRESH))
        assertEquals(listOf("新对话", "New Chat", "محادثة جديدة"), labels(AppStringKey.CHAT_NEW))
        assertEquals("To review (1)", AppStrings.resolve(HermesLocale.EN, AppStringKey.SIDEBAR_REVIEW_COUNT, 1))
        val ar = AppStrings.resolve(HermesLocale.AR, AppStringKey.SIDEBAR_REVIEW_COUNT, 12)
        assertTrue(ar.contains("\u206812\u2069") || ar.contains("\u2068١٢\u2069"))
        assertTrue(ar.contains("للمراجعة"))
        assertEquals(listOf("新结果", "New results", "نتائج جديدة"), labels(AppStringKey.SIDEBAR_RESULTS))
        assertEquals(listOf("已有分支", "Branches", "الفروع"), labels(AppStringKey.SIDEBAR_BRANCHES))
        assertEquals("2", AppStrings.resolve(HermesLocale.EN, AppStringKey.SIDEBAR_ITEM_COUNT, 2))
        assertTrue(AppStrings.resolve(HermesLocale.AR, AppStringKey.SIDEBAR_CHAT_COUNT, 2).contains("\u2068"))
    }
}
