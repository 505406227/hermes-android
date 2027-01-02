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
        assertEquals(
            listOf("这台手机", "This phone", "هذا الهاتف"),
            locales.map { phone.label(TestXmlResources.resourcesFor(it)) },
        )
        assertEquals(
            listOf("用户设备", "Your device", "جهازك"),
            locales.map { user.label(TestXmlResources.resourcesFor(it)) },
        )
        assertNull(claimed.resolve(server.target()))
        assertNull(claimed.summary(listOf(server.target())))
        val all = requireNotNull(claimed.summary(listOf(tool.target(), remote.target(), server.target())))
        val others = requireNotNull(claimed.summary(listOf(remote.target(), server.target())))
        assertEquals(
            listOf("含手机操作", "Includes this phone", "يشمل هذا الهاتف"),
            locales.map { all.device.label(TestXmlResources.resourcesFor(it), all.mixed) },
        )
        assertEquals(
            listOf("含设备操作", "Includes your device", "يشمل جهازك"),
            locales.map { others.device.label(TestXmlResources.resourcesFor(it), others.mixed) },
        )
        assertEquals("这台手机", phone.label(TestXmlResources.resourcesFor(HermesLocale.SYSTEM)))
    }

    @Test
    fun spokenLabelKeepsTheDestinationAndStateWithoutReadingTheCommand() {
        fun spoken(
            locale: HermesLocale,
            target: ToolDevice?,
        ): String {
            val res = TestXmlResources.resourcesFor(locale)
            return toolHeaderDescription(
                res,
                locale,
                tool.action().title(res),
                target,
                toolDisplayStateLabel(tool, res),
            )
        }

        assertEquals("工具 执行命令，这台手机，完成", spoken(HermesLocale.ZH_CN, ToolDevice.Phone))
        assertEquals("Run command, Your device, Done", spoken(HermesLocale.EN, ToolDevice.User))
        assertEquals("Run command, Done", spoken(HermesLocale.EN, null))
        assertEquals("\u2068تنفيذ أمر\u2069، هذا الهاتف، اكتمل", spoken(HermesLocale.AR, ToolDevice.Phone))
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        assertEquals(
            "\u2068Build_2\u2069، متوقف مؤقتًا",
            toolHeaderDescription(arRes, HermesLocale.AR, "Build_2", null, "متوقف مؤقتًا"),
        )
        for (action in ToolAction.entries) {
            assertFalse(action.title(arRes).startsWith("جارٍ"))
            assertEquals("جارٍ " + action.title(arRes), localizeLiveProcessLabel("正在" + action.label, arRes))
        }
    }

    @Test
    fun mcpLabelsKeepTheNamedConnectionAndNeverGuessTheActionFromText() {
        val call = tool.copy(name = "mcp__Office_1__phone_act", preview = """{"action":"click","text":"hidden command"}""")
        val click = listOf("点按控件", "Tap control", "النقر على عنصر")
        for ((locale, title) in locales.zip(click)) {
            val ctx = TestXmlResources.contextFor(locale)
            val res = TestXmlResources.resourcesFor(locale)
            val label = requireNotNull(call.mcpLabel(ctx, locale))
            assertTrue(label.contains(title))
            assertTrue(label.contains("Office_1"))
            assertFalse(label.contains("hidden"))
            assertTrue(
                toolHeaderDescription(res, locale, label, null, toolDisplayStateLabel(call, res)).contains(label),
            )
            val literal = call.copy(name = "mcp__Office_1__Tap.Control-3")
            assertTrue(requireNotNull(literal.mcpLabel(ctx, locale)).contains("Tap.Control-3"))
            val unknown = call.copy(preview = """{"text":"click"}""")
            assertTrue(
                requireNotNull(unknown.mcpLabel(ctx, locale)).contains(
                    TestXmlResources.getString(locale, R.string.parity_mobile_op_generic),
                ),
            )
            assertEquals(unknown.mcpLabel(ctx, locale), call.copy(preview = "{\"action\":\"click\"").mcpLabel(ctx, locale))
            assertNull(tool.mcpLabel(ctx, locale))
        }
    }

    @Test
    fun discoveryUsesTheIssueAtRenderTimeAndNeverMatchesTheTextOfAnError() {
        val literal = connectionProblem(TestXmlResources.resourcesFor(HermesLocale.ZH_CN), ServiceIssue.DNS)
        val typed = LoginDiscoveryProblem(discoveryFailure(ServiceIssue.DNS, 0, 123L))
        val supplied = LoginDiscoveryProblem(NativeSignInException(literal, issue = ServiceIssue.DNS))
        for (locale in locales) {
            val res = TestXmlResources.resourcesFor(locale)
            assertEquals(TestXmlResources.getString(locale, R.string.parity_guide_dns), typed.message(res))
            assertEquals(literal, supplied.message(res))
            val custom = NativeSignInException("Office_1", issue = ServiceIssue.TLS)
            assertEquals("Office_1", LoginDiscoveryProblem(custom).message(res))
            val offline = LoginDiscoveryProblem(ServiceIssue.OFFLINE)
            assertEquals(TestXmlResources.getString(locale, R.string.parity_guide_offline), offline.message(res))
            val unsupported = LoginDiscoveryProblem(discoveryFailure(ServiceIssue.UNSUPPORTED, 404, null))
            assertEquals(TestXmlResources.getString(locale, R.string.parity_start_not_supported), unsupported.message(res))
            assertNull(serverRetryHint(res, 2_000L, 2_000L))
        }
        assertEquals("Retry in 1 s", serverRetryHint(TestXmlResources.resourcesFor(HermesLocale.EN), 2_000L, 1_001L))
        assertEquals("Retry in 2 min", serverRetryHint(TestXmlResources.resourcesFor(HermesLocale.EN), 61_001L, 1_000L))
        assertTrue(requireNotNull(serverRetryHint(TestXmlResources.resourcesFor(HermesLocale.AR), 61_001L, 1_000L)).contains("دقيقة"))
    }

    @Test
    fun differentToolOutcomesAreNeverAnnouncedAsSuccess() {
        val states = listOf("running", "paused", "declined", "failed", "completed")

        fun labels(locale: HermesLocale) =
            states.map { toolDisplayStateLabel(tool.copy(status = it), TestXmlResources.resourcesFor(locale)) }

        assertEquals(listOf("运行中", "已暂停", "已拒绝", "失败", "完成"), labels(HermesLocale.ZH_CN))
        assertEquals(listOf("Running", "Paused", "Denied", "Failed", "Done"), labels(HermesLocale.EN))
        assertEquals(listOf("قيد التشغيل", "متوقف مؤقتًا", "مرفوض", "فشل", "اكتمل"), labels(HermesLocale.AR))
        assertEquals("Failed", toolDisplayStateLabel(tool.copy(failed = true), TestXmlResources.resourcesFor(HermesLocale.EN)))
    }

    @Test
    fun typedDiscoveryFailuresFollowTheCurrentLocaleAndKeepOtherDetailsLiteral() {
        val secure = LoginDiscoveryProblem(ServiceIssue.TLS, "old language")
        val literal = LoginDiscoveryProblem(ServiceIssue.REJECTED, "Check the certificate")
        for ((locale, term) in locales.zip(listOf("证书", "certificate", "الشهادة"))) {
            val res = TestXmlResources.resourcesFor(locale)
            assertTrue(secure.message(res).contains(term))
            assertEquals(TestXmlResources.getString(locale, R.string.parity_guide_tls), secure.message(res))
            assertEquals("Check the certificate", literal.message(res))
            val date = mapOf(HermesLocale.ZH_CN to "日期", HermesLocale.EN to "date", HermesLocale.AR to "تاريخ")
            val website = TestXmlResources.getString(locale, R.string.parity_start_link_tls)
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
            val res = TestXmlResources.resourcesFor(locale)

            fun label(
                check: ServerCheck,
                sample: ServerHealthSnapshot? = null,
            ) = serverConnectionStatus(res, "example", sample, check, local = false, current = true)

            assertEquals(status, label(failure).text)
            val stale = label(failure, previous)
            assertEquals(HermesStateTone.Warn, stale.tone)
            assertEquals(
                TestXmlResources.getString(
                    locale,
                    R.string.parity_site_prior,
                    status,
                    TestXmlResources.getString(locale, R.string.parity_site_online),
                ),
                stale.text,
            )
            assertEquals(TestXmlResources.getString(locale, R.string.parity_site_checking), label(failure.copy(checking = true)).text)
            assertEquals(TestXmlResources.getString(locale, R.string.parity_site_failed), label(ServerCheck(issue = ServiceIssue.DNS)).text)
        }
    }

    @Test
    fun sidebarLabelsNameTheActionsAndSeparateReviewFromApproval() {
        fun labels(resId: Int) = locales.map { TestXmlResources.getString(it, resId) }

        assertEquals(listOf("收起会话栏", "Close sidebar", "إغلاق الشريط الجانبي"), labels(R.string.parity_sidebar_close))
        assertEquals(listOf("刷新会话列表", "Refresh chat list", "تحديث قائمة المحادثات"), labels(R.string.parity_sidebar_refresh))
        assertEquals(listOf("新对话", "New Chat", "محادثة جديدة"), labels(R.string.parity_chat_new))
        assertEquals("To review (1)", TestXmlResources.getString(HermesLocale.EN, R.string.parity_sidebar_review_count, 1))
        val ar = TestXmlResources.getString(HermesLocale.AR, R.string.parity_sidebar_review_count, 12)
        assertTrue(ar.contains("\u206812\u2069") || ar.contains("\u2068١٢\u2069"))
        assertTrue(ar.contains("للمراجعة"))
        assertEquals(listOf("新结果", "New results", "نتائج جديدة"), labels(R.string.parity_sidebar_results))
        assertEquals(listOf("已有分支", "Branches", "الفروع"), labels(R.string.parity_sidebar_branches))
        assertEquals("2", TestXmlResources.getString(HermesLocale.EN, R.string.parity_sidebar_item_count, 2))
        assertTrue(TestXmlResources.getString(HermesLocale.AR, R.string.parity_sidebar_chat_count, 2).contains("\u2068"))
    }
}
