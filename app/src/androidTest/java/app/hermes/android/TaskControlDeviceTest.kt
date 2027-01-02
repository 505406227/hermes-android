package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Real Compose controls and app storage, isolated identifiers. Never opens a gateway connection. */
class TaskControlDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun stoppedModelWaitDoesNotBlameTheGatewayOrHideActionsAtDoubleTextSize() {
        val report =
            ErrorRecoveryClassifier.classify(
                ErrorSignal(
                    rawMessage = "Operation interrupted: waiting for the provider to recover (cycle 4/5).",
                    isLocalRuntime = true,
                    partialState = ErrorPartialExecutionState(ErrorDeliveryState.MAYBE_ACCEPTED, draftPreserved = false),
                ),
            )
        val tapped = mutableListOf<ErrorRecoveryActionKind>()
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                HermesTheme {
                    Column(Modifier.width(262.dp).verticalScroll(rememberScrollState())) {
                        ErrorRecoveryCard(report = report, onAction = { tapped.add(it.kind) }, onDismiss = {})
                    }
                }
            }
        }
        ui.onNodeWithText("任务已中断").assertIsDisplayed()
        ui.onNodeWithText("Gateway 服务异常").assertDoesNotExist()
        ui.onNodeWithText("提供商异常").assertDoesNotExist()
        ui.onNodeWithText("服务商异常").assertDoesNotExist()
        ui.onNodeWithText("操作失败").assertDoesNotExist()
        ui
            .onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange),
                useUnmergedTree = true,
            ).assertCountEquals(0)
        assertTrue(report.actions.any { it.kind == ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS })
        val primary = requireNotNull(selectPrimaryPillAction(report))
        assertTrue(primary.kind != ErrorRecoveryActionKind.RETRY_IN_PLACE)
        val layouts = mutableListOf<TextLayoutResult>()
        ui
            .onNodeWithTag("error-action:${primary.kind.name}")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        val resources =
            InstrumentationRegistry
                .getInstrumentation()
                .targetContext
                .forHermesLocale(HermesLocale.ZH_CN)
                .resources
        val expectedLabel = compactErrorActionLabel(primary.kind, resources)
        ui
            .onNodeWithText(expectedLabel, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertFalse(
            "$expectedLabel height overflow: ${layout.size} / ${layout.multiParagraph.height}",
            layout.didOverflowHeight,
        )
        assertFalse(
            "$expectedLabel ellipsized: ${layout.size}",
            layout.isLineEllipsized(0),
        )
        assertTrue(
            "$expectedLabel right=${layout.getLineRight(0)} > width=${layout.size.width}",
            layout.getLineRight(0) <= layout.size.width + 1f,
        )
        assertEquals(expectedLabel.length, layout.getLineEnd(layout.lineCount - 1))
        ui.runOnIdle { assertEquals(listOf(primary.kind), tapped) }
    }

    @Test fun stackedRecoveryCentersTheIconWithTheLabelAndDoesNotStretchOrdinaryButtons() {
        val short = "核对部分结果"
        val long = "核对部分结果后切换到其他模型服务"
        var direction by mutableStateOf(LayoutDirection.Ltr)
        ui.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides direction,
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                HermesTheme {
                    // A 262 dp card has 14 dp of padding on each side.
                    Column(Modifier.width(234.dp).verticalScroll(rememberScrollState())) {
                        for (label in listOf(short, long)) {
                            HermesButton(
                                text = label,
                                onClick = {},
                                leadingIcon = AppIconName.Search,
                                maxLines = Int.MAX_VALUE,
                                centerWrappedLabel = true,
                                modifier = Modifier.fillMaxWidth().testTag("stacked:$label"),
                            )
                        }
                        HermesButton(text = "取消", onClick = {}, modifier = Modifier.testTag("ordinary"))
                    }
                }
            }
        }
        val density = ui.density.density
        for (rtl in listOf(false, true)) {
            ui.runOnIdle { direction = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr }
            val ordinary =
                ui
                    .onNodeWithTag("ordinary")
                    .performScrollTo()
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
            assertTrue(ordinary.size.width < 234f * density - 1f)
            for (label in listOf(short, long)) {
                val action = ui.onNodeWithTag("stacked:$label").performScrollTo().assertIsDisplayed()
                val bounds = action.fetchSemanticsNode().boundsInRoot
                assertEquals(234f * density, bounds.width, 1f)
                val body = ui.onNodeWithText(label, useUnmergedTree = true)
                val text = body.fetchSemanticsNode().boundsInRoot
                // 17 dp leading icon + 6 dp gap. Mirroring moves both to the opposite side.
                val offset = (if (rtl) -1 else 1) * 23f * density / 2
                assertEquals(bounds.center.x + offset, text.center.x, 2f)
                assertTrue(text.width <= 191f * density + 2f)
                val layouts = mutableListOf<TextLayoutResult>()
                body.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                assertFalse(layout.hasVisualOverflow)
                if (label == long) assertTrue(layout.lineCount > 1)
                for (line in 0 until layout.lineCount) {
                    assertFalse(layout.isLineEllipsized(line))
                    val center = (layout.getLineLeft(line) + layout.getLineRight(line)) / 2
                    assertEquals(layout.size.width / 2f, center, 2f)
                }
            }
        }
    }

    @Test fun coveredDesktopRequestStartsOnlyWhenTheDrawerAndSameWindowPanelClose() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "task-visibility-" + UUID.randomUUID()
        val store = MessageReadState(app.getSharedPreferences(name, 0), name)
        val turn = LiveTurn()
        val notice = MessageRequest("notice", "approval:request", 42)
        var close by mutableStateOf(false)
        var panel by mutableStateOf(false)
        var drawerClosed = false
        val methods = mutableListOf<String>()
        try {
            ui.setContent {
                HermesTheme {
                    val drawer = rememberDrawerState(DrawerValue.Open)
                    var width by androidx.compose.runtime.remember { mutableStateOf(0) }
                    LaunchedEffect(close) {
                        if (close) {
                            drawer.close()
                            drawerClosed = true
                        }
                    }
                    ModalNavigationDrawer(
                        drawerState = drawer,
                        drawerContent = {
                            ModalDrawerSheet(modifier = Modifier.onSizeChanged { width = it.width }) { Text("对话列表") }
                        },
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            fun uncovered() = !panel && drawer.leavesChatVisible(width)
                            VisibleRequestCard(
                                store.takeIf { uncovered() },
                                notice,
                                onVisible = { foreground ->
                                    turn.sendDesktopApprovalReceipt("request", "profile", "session", foreground) { method, params, check ->
                                        check()
                                        assertEquals("session", params.getString("session_id"))
                                        assertEquals("request", params.getString("request_id"))
                                        methods.add(method)
                                        JSONObject().put("acknowledged", true)
                                    }
                                },
                                permitted = ::uncovered,
                            ) { Text("审批内容") }
                            if (panel) ModalDrawerSheet { Text("侧栏") }
                        }
                    }
                }
            }
            ui.runOnIdle {
                assertTrue(methods.isEmpty())
                assertTrue(turn.shownDesktopApprovals.isEmpty())
                assertFalse(store.hasRead("notice"))
                panel = true
                close = true
            }
            ui.waitForIdle()
            ui.runOnIdle {
                assertTrue(drawerClosed)
                assertTrue(methods.isEmpty())
                assertFalse(store.hasRead("notice"))
                panel = false
            }
            ui.runOnIdle {
                assertEquals(listOf("approval.received"), methods)
                assertTrue(store.hasRead("notice"))
                panel = true
            }
            ui.runOnIdle { panel = false }
            ui.runOnIdle { assertEquals(listOf("approval.received"), methods) }
        } finally {
            app.deleteSharedPreferences(name)
        }
    }

    @Test fun childConfirmationAndDraftCannotFollowTheSameIdToAnotherExecution() {
        var stamp = 1234.5
        var writes = 0
        val client =
            SubagentControlClient { _, method, _ ->
                if (method != "subagent.list") writes++
                val item =
                    JSONObject()
                        .put("subagent_id", "child")
                        .put("status", "running")
                        .put("goal", "整理报告")
                        .put("started_at", stamp)
                JSONObject().put("subagents", JSONArray().put(item))
            }
        val controller = SubagentPaneControlController(client, "bot", "parent")
        val original = runBlocking { controller.refreshChildren().single() }
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SubagentInterventionBar(controller, controller.children.single(), rememberCoroutineScope())
                }
            }
        }
        ui.onNodeWithTag("subagent-steer-input").performTextInput("original")
        ui.onNodeWithTag("subagent-interrupt-btn").performScrollTo().performClick()
        ui.onNodeWithText("确认中断").assertIsDisplayed()
        ui.runOnIdle {
            stamp += 0.00001
            val replacement = runBlocking { controller.refreshChildren().single() }
            assertEquals("", replacement.draft)
            assertEquals("original", original.draft)
        }
        ui.onNodeWithText("确认中断").assertDoesNotExist()
        ui.onNodeWithTag("subagent-steer-send").assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(0, writes)
            assertSame(original, controller.detachedDrafts.single())
        }
    }

    @Test fun actualThreadKeepsPublicDetailsRefreshAndRevocationInOneReader() {
        val part =
            SubagentInfo(
                "one",
                "child",
                "检查资料",
                0,
                2,
                "model",
                "running",
                "",
                filesRead = listOf("source.txt"),
                filesWritten = listOf("out.txt"),
            ).toPart().copy(reasoning = "上游公开片段")
        val record = AgentActivity("id:one", "检查资料", SubState.RUNNING, task = part)
        var denied by mutableStateOf(false)
        var refreshes = 0
        ui.setContent {
            HermesTheme {
                SubagentThreadReader(
                    p = LocalPalette.current,
                    title = record.title,
                    summary = "正在处理",
                    status = record.status,
                    loading = false,
                    messages = emptyList(),
                    running = true,
                    hasMore = false,
                    onRefresh = { refreshes++ },
                    onDismiss = {},
                    denied = denied,
                    activity = record,
                    intervention = { Text("原任务操作") },
                )
            }
        }
        ui.onNodeWithContentDescription("刷新子任务记录").assertDoesNotExist()
        ui.onNodeWithText("详情").performClick()
        ui.onNodeWithText("上游公开片段").assertDoesNotExist()
        ui.onNodeWithContentDescription("展开思考内容").performScrollTo().performClick()
        ui.onNodeWithText("上游公开片段").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("subagent-files").performScrollTo().performClick()
        ui.onNodeWithText("source.txt").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("out.txt").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("干预").performClick()
        ui.onNodeWithText("原任务操作").assertIsDisplayed()
        ui.runOnIdle { denied = true }
        ui.onNodeWithText("无法查看这项任务").assertIsDisplayed()
        for (label in listOf("上游公开片段", "检查资料", "source.txt", "原任务操作", "干预", "详情")) {
            ui.onNodeWithText(label).assertDoesNotExist()
        }
        ui.onNodeWithContentDescription("刷新子任务记录").assertDoesNotExist()
        ui.runOnIdle { assertEquals(0, refreshes) }
    }

    @Test fun processChoiceNeverExpandsToItsParent() {
        val choices =
            buildGranularStopTargets(
                "B",
                turnRunning = true,
                executionGeneration = 8L,
                activeProcesses = listOf(ActiveStopProcess("one", "子进程")),
            )
        val process = choices.single { it.targetEntityId == "one" }
        val calls = mutableListOf<GranularStopTarget>()
        ui.setContent {
            HermesTheme {
                FourTierStopSheet(choices, owner = "目标 B", onConfirmStop = { calls.add(it) }, onDismiss = {})
            }
        }
        ui.onNodeWithText(process.title).performClick()
        ui.runOnIdle {
            assertSame(process, calls.single())
            assertEquals(
                "process.kill",
                calls
                    .single()
                    .steps
                    .single()
                    .method,
            )
            assertEquals(
                "one",
                calls
                    .single()
                    .steps
                    .single()
                    .params
                    .getString("process_id"),
            )
            assertEquals(
                "B",
                calls
                    .single()
                    .steps
                    .single()
                    .params
                    .getString("session_id"),
            )
        }
    }

    @Test fun longWaitKeepsReviewAndStopIndependentAndBoundToTheVisibleTurn() {
        val live =
            LiveTurn().apply {
                native = NativeTurnStream(NativeCheckpoint()).apply { bind("accepted", 3) }
            }
        var review: LiveTurn? = null
        var stop: LiveTurn? = null
        ui.setContent {
            HermesTheme {
                WaitingForTask(live, onDeviceEngine = true, onReviewRunning = { review = it }, onStop = { stop = it })
            }
        }
        ui.onNodeWithText("正在等待回复…").assertIsDisplayed()
        ui.onNodeWithTag("task.wait.review").performClick()
        ui.runOnIdle {
            assertSame(live, review)
            assertNull(stop)
        }
        ui.onNodeWithTag("task.wait.stop").performClick()
        ui.runOnIdle {
            assertSame(live, stop)
            live.native!!.stopping = true
        }
        ui.onNodeWithTag("task.wait.stop").assertIsNotEnabled()
        ui.onNodeWithTag("task.wait.review").assertIsNotEnabled()
    }

    @Test fun sendOnlyTheChosenQueueEntryAndExpireConfirmationOnRouteOrMessageChange() {
        val owner = TaskOwner("https://one.example", "account", 1, 2, "bot", 3, 4L to 5L)
        val entries = listOf(QueuedPrompt("one", "甲"), QueuedPrompt("two", "乙"))
        val session =
            SessionState("local").apply {
                botProfile = owner.profile
                sessionId = "s"
                saveComposer(ComposerQueue(entries, paused = true), "原稿")
            }
        val target = TaskLocation.capture(owner, session, 7)
        var route by mutableStateOf(1L)
        val sent = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    QueueExecutionPanel(
                        session,
                        target,
                        route,
                        canSubmit = true,
                        server = null,
                        serverReady = true,
                        busy = false,
                        notice = null,
                        onAction = { action ->
                            val item = requireNotNull(action.single(session))
                            sent.add(item.id)
                            session.saveComposer(action.remainingAfterSingle())
                        },
                    )
                }
            }
        }

        fun selectSecond() = ui.onNodeWithTag("queue.local.single.1").performScrollTo().performClick()
        selectSecond()
        ui.runOnIdle { route++ }
        ui.onNodeWithTag("queue.local.submit").assertDoesNotExist()
        selectSecond()
        ui.runOnIdle { session.saveComposer(session.queue.edit("two", "已修改")) }
        ui.onNodeWithTag("queue.local.submit").assertDoesNotExist()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
        selectSecond()
        ui.onNodeWithTag("queue.local.submit").performClick()
        ui.runOnIdle {
            assertEquals(listOf("two"), sent)
            assertTrue(session.queue.paused)
            assertEquals(listOf(entries[0]), session.queue.entries)
            assertEquals("原稿", session.input)
        }
    }

    @Test fun resolvingAnUnknownClaimShowsAllItsMessagesAndCancelSendsNothing() {
        fun row(
            id: String,
            n: Long,
        ) = ServerQueueRow(
            id,
            id,
            "本轮消息$n",
            "unknown",
            false,
            false,
            false,
            identity = QueueIdentity("profile", n, 3, 9, false),
        )
        val first = row("one", 1)
        val second = row("two", 2)
        val queue = ServerQueue("s", "e", null, false, listOf(first, second), 3, 9, true)
        val action = QueueDecision(queue, second)
        var open by mutableStateOf(true)
        var sent: QueueDecision? = null
        ui.setContent {
            HermesTheme {
                if (open) {
                    QueueConfirmation(
                        decision = action,
                        owner = "目标乙",
                        onSubmit = { sent = it },
                        onCancel = { open = false },
                    )
                }
            }
        }
        ui.onNodeWithText("本轮消息1").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("本轮消息2").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle {
            assertNull(sent)
            open = true
        }
        ui.onNodeWithTag("queue.server.submit").performClick()
        ui.runOnIdle {
            assertSame(action, sent)
            assertEquals("two", requireNotNull(sent).params().getString("admission_id"))
            assertEquals(9L, requireNotNull(sent).params().getLong("execution_generation"))
        }
    }

    @Test fun interjectionKeepsUnsentTextAndNeverDispatchesAfterAConnectionChange() {
        var issue by mutableStateOf<String?>(null)
        var open by mutableStateOf(true)
        val submitted = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                if (open) {
                    TaskInterjectionEditor(
                        "Bot · 原会话",
                        issue,
                        dismiss = { open = false },
                        onSend = {
                            submitted.add(it)
                            false
                        },
                    )
                }
            }
        }
        ui.onNodeWithText("本轮有运行中的目标时，插话会暂停目标。").assertExists()
        ui.onNodeWithTag("task.steer.send").assertIsNotEnabled()
        ui.onNodeWithTag("task.steer.text").performTextInput("补充内容一")
        ui.onNodeWithTag("task.steer.send").performClick()
        ui.runOnIdle {
            assertEquals(listOf("补充内容一"), submitted)
            issue = "原任务已变化。"
        }
        ui.onNodeWithText("补充内容一").assertExists()
        ui.onNodeWithTag("task.steer.send").assertIsNotEnabled()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle {
            assertFalse(open)
            assertEquals(1, submitted.size)
        }
    }

    @Test fun disconnectedApprovalNeverDispatchesAnAnswer() {
        val live = LiveTurn().apply { native = NativeTurnStream(NativeCheckpoint()) }
        val prompt = Part.Approval("one", "读取文件", "检查授权", listOf("once", "deny"))
        ui.setContent {
            HermesTheme {
                TargetPromptCard(
                    LocalPalette.current,
                    live,
                    prompt,
                    null,
                    null,
                    false,
                    null,
                    300.dp,
                    48.dp,
                    onApproval = { _, _, _ -> error("unavailable approval") },
                    onClarify = { _, _, _ -> error("unavailable clarification") },
                )
            }
        }
        ui.onNodeWithText("暂时无法提交。请核对原会话和连接。").assertExists()
        ui.onNodeWithText("允许一次").assertIsNotEnabled()
        ui.onNodeWithText("拒绝").assertIsNotEnabled()
    }

    @Test fun clarificationRequiresReviewAndKeepsSkipLocalUntilSubmit() {
        val prompt =
            Part.Clarify(
                "srq-example",
                listOf(
                    ClarifyQuestion("first", "选一个颜色", listOf("蓝", "红"), false),
                    ClarifyQuestion("second", "选择材料", listOf("纸", "木"), true),
                ),
                batch = true,
                lockedAnswers = mapOf("first" to listOf("蓝")),
            )
        var drafts by mutableStateOf(mapOf("first" to ClarifyDraft(choices = listOf("红"))))
        val sent = mutableListOf<Map<String, List<String>?>>()
        ui.setContent {
            HermesTheme {
                Column(Modifier.width(298.dp).verticalScroll(rememberScrollState())) {
                    ClarificationCard(
                        LocalPalette.current,
                        prompt,
                        drafts,
                        enabled = true,
                        feedback = CLARIFY_REVIEW_FEEDBACK,
                        bodyLimit = 260.dp,
                        onDraft = { id, draft -> drafts = drafts + (id to draft) },
                        onSubmit = { skip ->
                            assertFalse(skip)
                            sent.add(prompt.answers(drafts))
                        },
                    )
                }
            }
        }

        fun choose(title: String) {
            ui.onNodeWithText(title).performScrollTo().performClick()
            ui.waitForIdle()
        }
        ui.onNodeWithText("已存答案与本机草稿不同").assertExists()
        choose("保留草稿")
        choose("下一题")
        ui.onNodeWithText("确认并继续").assertIsNotEnabled()
        choose("纸")
        choose("木")
        choose("跳过")
        ui.onNodeWithText("已跳过本题").assertExists()
        choose("撤销跳过")
        ui.runOnIdle {
            assertEquals(listOf("纸", "木"), drafts["second"]?.answer())
            assertTrue(sent.isEmpty())
        }
        choose("上一题")
        choose("下一题")
        choose("跳过")
        choose("确认并继续")
        ui.runOnIdle {
            val answers = sent.single()
            assertEquals(listOf("红"), answers["first"])
            assertTrue("second" in answers)
            assertNull(answers["second"])
        }
    }

    @Test fun lostConnectionKeepsQuestionsReadableAndBlocksAllAnswers() {
        val prompt =
            Part.Clarify(
                "one",
                listOf(ClarifyQuestion("one", "选择时间", listOf("现在", "明天"), false)),
                false,
            )
        val live =
            LiveTurn().apply {
                native = NativeTurnStream(NativeCheckpoint())
                parts = listOf(prompt)
                clarifyDrafts["one"] = mapOf("one" to ClarifyDraft(choices = listOf("明天")))
            }
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    TargetPromptCard(
                        LocalPalette.current,
                        live,
                        prompt,
                        null,
                        null,
                        false,
                        null,
                        420.dp,
                        0.dp,
                        onApproval = { _, _, _ -> error("unexpected approval") },
                        onClarify = { _, _, _ -> error("disconnected clarification") },
                    )
                }
            }
        }
        ui.onNodeWithText("暂时无法提交。请核对原会话和连接。").assertExists()
        ui.onNodeWithText("选择时间").assertExists()
        ui.onNodeWithText("跳过").assertIsNotEnabled()
        ui.onNodeWithText("确认并继续").assertIsNotEnabled()
        ui.runOnIdle { assertEquals(listOf("明天"), live.clarifyDrafts["one"]?.get("one")?.answer()) }
    }

    @Test fun interruptedLiveAndPassiveReceiptsStayOneReadRecordAcrossReopen() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "task-" + UUID.randomUUID()
        var store = ResultInboxStore.get(app, owner)
        try {
            val session =
                SessionState("local").apply {
                    botProfile = "bot"
                    sessionId = "sid"
                    storedSessionId = "old"
                }
            val proof = NativeCheckpoint(admissionId = "accepted", maybeAccepted = true)
            val turn = LiveTurn().apply { native = NativeTurnStream(proof) }
            val end = NativeCompletion("interrupted", userRowId = 30L)
            store.captureTurn(session, turn, end)
            val item =
                store.state.value.entries
                    .single()
            assertTrue(item.interrupted)
            assertEquals("accepted", item.source.task)
            assertEquals("old", item.source.storedId)
            assertTrue(store.markTaskRead(item, true, store.generation))
            store.deactivate()
            store = ResultInboxStore.get(app, owner)
            val reopened =
                store.state.value.entries
                    .single()
            assertFalse(reopened.unread)
            assertEquals(30L, reopened.discussionRow)
            store.publish(requireNotNull(session.observedInterruption(proof, end)), completedTurn = false)
            assertEquals(listOf(reopened), store.state.value.entries)
            session.nativePending = NativeCheckpoint(admissionId = "other")
            store.captureTurn(session, LiveTurn(), end)
            val second = LiveTurn().apply { native = NativeTurnStream(proof.copy(admissionId = "second")) }
            store.captureTurn(session, second, NativeCompletion("cancelled"))
            assertEquals(listOf(reopened), store.state.value.entries)
            store.captureTurn(session, second, end.copy(userRowId = 40L))
            assertEquals(
                setOf("accepted", "second"),
                store.state.value.entries
                    .map { it.source.task }
                    .toSet(),
            )
        } finally {
            store.forget { true }
            store.deactivate()
            app.deleteSharedPreferences("mo.results." + UUID.nameUUIDFromBytes(owner.toByteArray()))
        }
    }

    @Test fun readingAndUndoCannotAcknowledgeAChangedResultOrAnotherAccountEpoch() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "task-" + UUID.randomUUID()
        val store = ResultInboxStore.get(app, owner)
        try {
            val result = TaskResult(ResultSource(ResultKind.Native, "bot", "session", "id", "回复"), 10L, "结果", "完成")
            store.publish(result, completedTurn = false)
            val epoch = store.generation
            assertTrue(store.currentResult(result, epoch))
            assertFalse(store.currentResult(result.copy(body = "改动"), epoch))
            assertFalse(store.readVisibleBatch(epoch, listOf(result.copy(body = "改动")), { true }) { error("wrong result") })
            assertFalse(store.readVisibleBatch(epoch, listOf(result), { false }) { error("no longer visible") })
            assertTrue(
                store.state.value.entries
                    .single()
                    .unread,
            )
            assertFalse(store.markTaskRead(result.copy(body = "改动"), true, epoch))
            assertTrue(store.markTaskRead(result, true, epoch))
            val seen =
                store.state.value.entries
                    .single()
            assertFalse(seen.unread)
            assertFalse(store.markTaskRead(result, false, epoch))
            assertTrue(store.markTaskRead(seen, false, epoch))
            store.retainProfiles(setOf("bot"))
            assertFalse(store.currentResult(result, epoch))
            assertFalse(store.readVisibleBatch(epoch, listOf(result), { true }) { error("stale account") })
            assertFalse(store.markTaskRead(result, true, epoch))
            assertTrue(
                store.state.value.entries
                    .single()
                    .unread,
            )
        } finally {
            store.forget { true }
            store.deactivate()
            app.deleteSharedPreferences("mo.results." + UUID.nameUUIDFromBytes(owner.toByteArray()))
        }
    }
}
