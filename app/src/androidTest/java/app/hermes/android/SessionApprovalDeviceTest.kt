package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SessionApprovalDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun anOldDismissalCannotClearAnotherAttemptOrAnotherSession() {
        val first = SessionState("first")
        val second = SessionState("second")
        val message = "原文已保留"
        first.queueNotice = message
        val shown = requireNotNull(first.queueFeedback)
        first.queueNotice = message
        second.queueNotice = message
        first.dismissQueueNotice(shown)
        second.dismissQueueNotice(shown)
        assertEquals(message, first.queueNotice)
        assertEquals(message, second.queueNotice)
        first.dismissQueueNotice(requireNotNull(first.queueFeedback))
        assertEquals(null, first.queueNotice)
        assertEquals(message, second.queueNotice)
    }

    @Test fun aHiddenSessionStopsWaitingWhenApprovalExpires() {
        val state =
            ChatState().apply {
                logged = true
                currentKey = "visible"
            }
        val turn = LiveTurn()
        state.sessions["hidden"] = SessionState("hidden").also { it.live = turn }
        state.sessions["visible"] = SessionState("visible")
        ui.setContent { ObservePromptDeadlines(state) }
        ui.runOnIdle {
            turn.addApproval(
                ApprovalInfo(
                    "pending",
                    "inspect",
                    "",
                    listOf("once", "deny"),
                    expiresAt = System.currentTimeMillis() + 300,
                ),
            )
            turn.waitingApproval = true
        }
        ui.waitUntil(5_000) { (turn.parts.single() as Part.Approval).resolved == "invalid" }
        ui.runOnIdle {
            assertTrue(!turn.waitingApproval)
            assertEquals("visible", state.currentKey)
        }
    }

    @Test fun sessionNeedsConfirmationAndDisconnectCancelsIt() {
        val connected = mutableStateOf(true)
        val choices = mutableListOf<String>()
        val prompt = Part.Approval("tap", "computer_use: tap", "", listOf("deny", "once", "session", "always"))
        ui.setContent {
            HermesTheme {
                ApprovalCard(
                    LocalPalette.current,
                    prompt,
                    busy = false,
                    available = connected.value,
                    allowSession = true,
                ) { choices.add(it) }
            }
        }
        val more = "本会话允许"
        ui.onNodeWithText(more).performClick()
        ui.onNodeWithTag("approval-confirm-session").assertExists()
        ui.onNodeWithText("其他设备", substring = true).assertExists()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText(more).performClick()
        ui.runOnIdle { connected.value = false }
        ui.onNodeWithTag("approval-confirm-session").assertDoesNotExist()
        ui.runOnIdle { connected.value = true }
        ui.onNodeWithTag("approval-confirm-session").assertDoesNotExist()
        ui.runOnIdle { assertTrue(choices.isEmpty()) }
        ui.onNodeWithText("允许一次").performClick()
        ui.onNodeWithText(more).performClick()
        ui.onNode(hasText("本会话允许") and hasAnyAncestor(hasTestTag("approval-confirm-session"))).performClick()
        ui.runOnIdle { assertEquals(listOf("once", "session"), choices) }
    }

    @Test fun permanentExpansionShowsFullLongCommandTailAndContextAndRespectsCancel() {
        val sharedPrefix =
            "python3 scripts/sync_records.py --workspace=release-pipeline --batch-size=50 --format=json --retry-limit=3 --region=ap-east-1 "
        val tail = "--mode=destructive-purge-tail-omega"
        val choices = mutableListOf<String>()
        val prompt =
            Part.Approval(
                requestId = "perm-1",
                command = sharedPrefix + tail,
                description = "清理构建缓存",
                choices = listOf("deny", "once", "always"),
                allowPermanent = true,
                toolName = "terminal",
                risk = "high",
            )
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalApprovalReviewContext provides
                        ApprovalReviewContext(
                            botName = "运维助手",
                            botProfile = "ops",
                            sessionLabel = "发布核对",
                            sessionId = "sess-7",
                        ),
                ) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ApprovalCard(
                            p = LocalPalette.current,
                            part = prompt,
                            busy = false,
                            available = true,
                            allowPermanent = true,
                            showSessionContext = true,
                        ) { choices.add(it) }
                    }
                }
            }
        }
        ui.onNodeWithText("运维助手", substring = true).assertExists()
        ui.onNodeWithText("发布核对", substring = true).assertExists()
        ui.onNodeWithText(tail, substring = true).assertExists()

        ui.onNodeWithText("始终允许").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-always").assertExists()
        ui.onNodeWithText(tail, substring = true).assertExists()
        ui.onNodeWithText("运维助手", substring = true).assertExists()
        ui.onNodeWithText("发布核对", substring = true).assertExists()
        ui.onNodeWithText("取消").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-always").assertDoesNotExist()
        ui.runOnIdle { assertTrue(choices.isEmpty()) }

        ui.onNodeWithText("始终允许").performScrollTo().performClick()
        ui.onNodeWithText("确认始终允许").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("always"), choices) }
    }

    @Test fun missingActionCardBlocksExpansionShowsUnspecifiedAndAllowsDeny() {
        val choices = mutableListOf<String>()
        val prompt =
            Part.Approval(
                requestId = "blank-1",
                command = "   ",
                description = "",
                choices = listOf("deny", "once", "session", "always"),
                allowPermanent = true,
            )
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ApprovalCard(
                        p = LocalPalette.current,
                        part = prompt,
                        busy = false,
                        available = true,
                        allowSession = true,
                        allowPermanent = true,
                    ) { choices.add(it) }
                }
            }
        }
        ui.onAllNodesWithText("本会话允许同类操作…").assertCountEquals(0)
        ui.onAllNodesWithText("始终允许…").assertCountEquals(0)
        ui.onNodeWithText("操作内容：$APPROVAL_UNSPECIFIED").assertExists()
        ui.onNodeWithText("拒绝").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("deny"), choices) }
    }

    @Test fun narrow320dpLargeFontApprovalCardScrollsAndKeepsAllControlsUsable() {
        val choices = mutableListOf<String>()
        val secret = "sk-live-1234567890abcdef123456"
        val tail = "--tail-320dp-check"
        val prompt =
            Part.Approval(
                requestId = "narrow-1",
                command =
                    "curl -sS https://api.example.com/v1/export --format=jsonl --chunk=64 --retry=2 " +
                        "API_KEY=$secret --keep-safe-flag=true $tail",
                description = "检查导出参数",
                choices = listOf("deny", "once", "session", "always"),
                allowPermanent = true,
                kind = "access",
                path = "docs/daily-notes.md",
                access = "read_write",
                risk = "high",
                toolName = "read_file",
            )
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, 1.6f),
                    LocalApprovalReviewContext provides
                        ApprovalReviewContext(
                            botName = "日常助手",
                            botProfile = "daily",
                            sessionLabel = "窄屏测试",
                            sessionId = "sess-320",
                        ),
                ) {
                    Column(Modifier.width(320.dp).height(420.dp).verticalScroll(rememberScrollState())) {
                        ApprovalCard(
                            p = LocalPalette.current,
                            part = prompt,
                            busy = false,
                            available = true,
                            allowSession = true,
                            allowPermanent = true,
                        ) { choices.add(it) }
                    }
                }
            }
        }
        ui.onAllNodesWithText(secret, substring = true).assertCountEquals(0)
        ui.onNodeWithText("[REDACTED]", substring = true).assertExists()
        ui.onNodeWithText(tail, substring = true).assertExists()
        ui.onNodeWithText("拒绝").performScrollTo().assertIsEnabled()
        ui.onNodeWithText("允许一次").performScrollTo().assertIsEnabled()

        ui.onNodeWithText("本会话允许").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-session").assertExists()
        ui.onNodeWithText(tail, substring = true).assertExists()
        ui
            .onNode(hasText("本会话允许") and hasAnyAncestor(hasTestTag("approval-confirm-session")))
            .performScrollTo()
            .performClick()
        ui.runOnIdle { assertEquals(listOf("session"), choices) }
    }

    @Test fun expiredApprovalStopsActionsAndCancelsOpenConfirmationWithoutAutoSubmit() {
        val choices = mutableListOf<String>()
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                val prompt =
                    remember {
                        Part.Approval(
                            requestId = "exp-1",
                            command = "git status",
                            description = "",
                            choices = listOf("deny", "once", "session"),
                            expiresAt = System.currentTimeMillis() + 5_000L,
                        )
                    }
                HermesTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ApprovalCard(
                            p = LocalPalette.current,
                            part = prompt,
                            busy = false,
                            available = true,
                            allowSession = true,
                        ) { choices.add(it) }
                    }
                }
            }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithText("本会话允许").performScrollTo().performClick()
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("approval-confirm-session").assertExists()
            ui.mainClock.advanceTimeBy(6_000L)
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithText("审批已超时", substring = true).assertExists()
            ui.onNodeWithTag("approval-confirm-session").assertDoesNotExist()
            ui.onNodeWithText("拒绝").assertIsNotEnabled()
            ui.onNodeWithText("允许一次").assertIsNotEnabled()
            ui.runOnIdle { assertFalse(choices.isNotEmpty()) }
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    @Test fun batchedCronJobsChecklistRendersAllJobsAndUsesRawIndicesWithoutDesktopPunt() {
        val submitted = mutableListOf<Triple<String, String?, List<Int>?>>()
        val store = ApprovalJobSelectionStore()
        val reviewContext =
            ApprovalReviewContext(
                accountKey = "acct-1",
                botName = "rose",
                botProfile = "rose",
                sessionLabel = "session-1",
                sessionId = "session-1",
                turnId = "turn-1",
            )
        val prompt =
            Part.Approval(
                requestId = "cron-batch-1",
                command = "cronjob_manage",
                description = "确认拟新增的定时任务",
                choices = listOf("deny", "once"),
                jobs =
                    listOf(
                        ApprovalJobInfo(index = 2, name = "任务A", summary = "摘要A"),
                        ApprovalJobInfo(index = 4, name = "任务B", summary = "摘要B"),
                        ApprovalJobInfo(index = 6, name = "任务C", summary = "摘要C"),
                        ApprovalJobInfo(index = 8, name = "任务D", summary = "摘要D"),
                    ),
            )
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalApprovalReviewContext provides reviewContext,
                    LocalApprovalJobSelectionStore provides store,
                ) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ApprovalCard(
                            p = LocalPalette.current,
                            part = prompt,
                            busy = false,
                            available = true,
                            onSubmitWithInclude = { choice, reason, include -> submitted.add(Triple(choice, reason, include)) },
                            onSubmit = { submitted.add(Triple(it, null, null)) },
                        )
                    }
                }
            }
        }
        ui.onNodeWithTag("approval-jobs-checklist").assertExists()
        ui.onNodeWithText("任务D").assertExists()
        ui.onNodeWithTag("approval-job-4").performScrollTo().performClick()
        ui.onNodeWithText("允许所选 (3)").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf(Triple("once", null, listOf(2, 6, 8))), submitted)
        }
        ui.onNodeWithTag("approval-jobs-clear-all").performScrollTo().performClick()
        ui.onNodeWithText("允许所选 (0)").assertIsNotEnabled()
        ui.onNodeWithText("桌面端", substring = true).assertDoesNotExist()
        ui.onNodeWithText("拒绝").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(Triple("deny", null, null), submitted.last())
        }
    }

    @Test fun batchedCronJobsSelectionSurvivesCollapseSwitchReconnectAndFailsClosedWhenChangedOrUnclear() {
        val store = ApprovalJobSelectionStore()
        val baseContext =
            ApprovalReviewContext(
                accountKey = "acct-1",
                botName = "rose",
                botProfile = "rose",
                sessionLabel = "session-1",
                sessionId = "session-1",
                turnId = "turn-1",
            )
        val promptA =
            Part.Approval(
                requestId = "cron-a",
                command = "cronjob_manage",
                description = "批量任务A",
                choices = listOf("deny", "once"),
                jobs =
                    listOf(
                        ApprovalJobInfo(index = 2, name = "任务A", summary = "摘要A"),
                        ApprovalJobInfo(index = 4, name = "任务B", summary = "摘要B"),
                        ApprovalJobInfo(index = 6, name = "任务C", summary = "摘要C"),
                    ),
            )
        val promptB =
            Part.Approval(
                requestId = "cron-b",
                command = "cronjob_manage",
                description = "批量任务B",
                choices = listOf("deny", "once"),
                jobs = listOf(ApprovalJobInfo(index = 1, name = "任务B1", summary = "摘要B1")),
            )
        val mutatedA =
            promptA.copy(
                jobs = promptA.jobs + ApprovalJobInfo(index = 8, name = "任务D", summary = "新增摘要D"),
            )
        val collapsed = mutableStateOf(false)
        val currentContext = mutableStateOf<ApprovalReviewContext?>(baseContext)
        val currentPrompt = mutableStateOf(promptA)
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalApprovalReviewContext provides currentContext.value,
                    LocalApprovalJobSelectionStore provides store,
                ) {
                    if (!collapsed.value) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            ApprovalCard(
                                p = LocalPalette.current,
                                part = currentPrompt.value,
                                busy = false,
                                available = true,
                                onSubmitWithInclude = { _, _, _ -> },
                                onSubmit = {},
                            )
                        }
                    }
                }
            }
        }
        // Uncheck index 4 -> 2 selected.
        ui.onNodeWithTag("approval-job-4").performScrollTo().performClick()
        ui.onNodeWithText("允许所选 (2)").assertIsEnabled()

        // Collapse and expand preserves exact selection.
        ui.runOnIdle { collapsed.value = true }
        ui.runOnIdle { collapsed.value = false }
        ui.onNodeWithText("允许所选 (2)").assertIsEnabled()

        // Switch to another approval card and back preserves exact selection.
        ui.runOnIdle { currentPrompt.value = promptB }
        ui.onNodeWithText("允许所选 (1)").assertIsEnabled()
        ui.runOnIdle { currentPrompt.value = promptA }
        ui.onNodeWithText("允许所选 (2)").assertIsEnabled()

        // Transient disconnect (missing session/profile) fails closed to 0 without overwriting stored selection.
        ui.runOnIdle { currentContext.value = baseContext.copy(botProfile = null, sessionId = null) }
        ui.onNodeWithText("允许所选 (0)").assertIsNotEnabled()
        ui.runOnIdle { currentContext.value = baseContext }
        ui.onNodeWithText("允许所选 (2)").assertIsEnabled()

        // Changed job list for same approval fails closed to 0 (never widens to select-all).
        ui.runOnIdle { currentPrompt.value = mutatedA }
        ui.onNodeWithText("允许所选 (0)").assertIsNotEnabled()
    }

    @Test fun batchedCronJobsWithoutIncludeHandlerOrUnavailableFailClosed() {
        val choices = mutableListOf<String>()
        val unavailable =
            Part.Approval(
                requestId = "cron-bad-1",
                command = "cronjob_manage",
                description = "批量任务",
                choices = listOf("deny", "once"),
                jobs = listOf(ApprovalJobInfo(index = 1, name = "任务1", summary = "摘要1")),
            )
        ui.setContent {
            HermesTheme {
                ApprovalMorphContent(
                    p = LocalPalette.current,
                    part = unavailable,
                    busy = false,
                    available = true,
                    onSubmitWithInclude = null,
                    onSubmit = { choices.add(it) },
                )
            }
        }
        ui.onNodeWithText("允许一次").assertDoesNotExist()
        ui.onNodeWithText("桌面端", substring = true).assertDoesNotExist()
        ui.onNodeWithText("当前入口暂不支持逐项勾选", substring = true).assertExists()
        ui.onNodeWithText("拒绝").performClick()
        ui.runOnIdle { assertEquals(listOf("deny"), choices) }
    }

    @Test fun batchedCronJobWithBlankTargetBlocksAllowAndStillDeniesOnce() {
        val submitted = mutableListOf<Triple<String, String?, List<Int>?>>()
        val targetless =
            Part.Approval(
                requestId = "cron-blank-1",
                command = "cronjob_manage",
                description = "批量任务",
                choices = listOf("deny", "once"),
                jobs = listOf(ApprovalJobInfo(index = 1, name = "   ", summary = "\u200B")),
            )
        ui.setContent {
            HermesTheme {
                ApprovalCard(
                    p = LocalPalette.current,
                    part = targetless,
                    busy = false,
                    available = true,
                    onSubmitWithInclude = { choice, reason, include -> submitted.add(Triple(choice, reason, include)) },
                    onSubmit = { submitted.add(Triple(it, null, null)) },
                )
            }
        }
        ui.onNodeWithTag("approval-jobs-checklist").assertDoesNotExist()
        ui.onNodeWithText("允许一次").assertDoesNotExist()
        ui.onNodeWithText("缺少名称或说明", substring = true).assertExists()
        ui.onNodeWithText("拒绝").performClick()
        ui.runOnIdle { assertEquals(listOf(Triple("deny", null, null)), submitted) }
    }

    @Test fun batchedCronJobsUnavailableFailsClosedWithoutDesktopPunt() {
        val unavailable =
            Part.Approval(
                requestId = "cron-unavail-1",
                command = "cronjob_manage",
                description = "批量任务",
                choices = listOf("deny", "once"),
                jobsUnavailable = true,
            )
        ui.setContent {
            HermesTheme {
                ApprovalCard(
                    p = LocalPalette.current,
                    part = unavailable,
                    busy = false,
                    available = true,
                    onSubmitWithInclude = { _, _, _ -> },
                    onSubmit = {},
                )
            }
        }
        ui.onNodeWithText("允许一次").assertDoesNotExist()
        ui.onNodeWithText("桌面端", substring = true).assertDoesNotExist()
        ui.onNodeWithText("任务清单数据不完整", substring = true).assertExists()
    }

    @Test fun expansionConfirmPanelKeepsButtonsReachableAndShowsLocalizedReasonAndRawDetailOnSmallKeyboardLargeFont() {
        val enManual =
            "Asked because approvals are set to Manual and no saved approval for this chat or profile covers this. " +
                "A session approval covers only the chat it was given in."
        val tail = "--focus-target-tail-check"
        val longCommand =
            "computer_use: focus '轻聊' --workspace=mobile-compare --batch=headphones " +
                "--source=group-chat --check-price=true --keep-draft=true $tail"
        val prompt =
            Part.Approval(
                requestId = "confirm-pin-1",
                command = longCommand,
                description = "切换到轻聊查看推荐",
                choices = listOf("deny", "once", "session", "always"),
                allowPermanent = true,
                toolName = "computer_use",
                why = enManual,
            )
        val choices = mutableListOf<String>()
        val fontScale = mutableStateOf(1.0f)
        val panelMaxHeight = mutableStateOf(250.dp)
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, fontScale.value),
                    LocalApprovalReviewContext provides
                        ApprovalReviewContext(
                            botName = "日常助手",
                            botProfile = "default",
                            sessionLabel = "耳机比价",
                            sessionId = "sess-confirm-pin",
                        ),
                ) {
                    Column(
                        Modifier
                            .width(320.dp)
                            .heightIn(max = panelMaxHeight.value)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        ApprovalMorphContent(
                            p = LocalPalette.current,
                            part = prompt,
                            busy = false,
                            available = true,
                            allowSession = true,
                            allowPermanent = true,
                            maxPanelHeight = panelMaxHeight.value,
                        ) { choices.add(it) }
                    }
                }
            }
        }

        // Case 1: keyboard-tight 320dp x 250dp panel pins Cancel + Confirm without outer scroll.
        ui.onNodeWithText("本会话允许").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-session").assertExists()
        ui.onNodeWithText("取消").assertIsDisplayed()
        ui
            .onNode(hasText("本会话允许") and hasAnyAncestor(hasTestTag("approval-confirm-session")))
            .assertIsDisplayed()
        ui.onNodeWithText("当前会话同类操作").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(tail, substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("当前为人工审批，且暂无匹配授权").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("approval-fact-detail-toggle-触发原因").performScrollTo().performClick()
        ui.onNodeWithTag("approval-fact-detail-raw-触发原因").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(enManual, substring = true).assertExists()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithTag("approval-confirm-session").assertDoesNotExist()
        ui.runOnIdle { assertTrue(choices.isEmpty()) }

        // Case 2: large font (1.75f) on 320dp x 360dp stacks and pins both buttons visibly.
        ui.runOnIdle {
            fontScale.value = 1.75f
            panelMaxHeight.value = 360.dp
        }
        ui.onNodeWithText("始终允许").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-always").assertExists()
        ui.onNodeWithText("取消").assertIsDisplayed()
        ui.onNodeWithText("确认始终允许").assertIsDisplayed()
        ui.onNodeWithText("当前 Bot 的后续同类操作").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(tail, substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("确认始终允许").performClick()
        ui.runOnIdle { assertEquals(listOf("always"), choices) }

        // Case 3: ultra-tight 136dp at 1.75f falls back to full-panel scroll so target, scope, risk & buttons remain reachable.
        ui.runOnIdle { panelMaxHeight.value = 136.dp }
        ui.onNodeWithText("始终允许").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-always").assertExists()
        ui.onNodeWithText("高风险：确认始终允许同类操作").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("当前 Bot 的后续同类操作").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(tail, substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("取消").performScrollTo().assertIsDisplayed()
        ui
            .onNodeWithText("确认始终允许")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.runOnIdle { assertEquals(listOf("always", "always"), choices) }

        // Case 4: very large font (2.0f) at 240dp falls back cleanly without crushing content to 0.dp.
        ui.runOnIdle {
            fontScale.value = 2.0f
            panelMaxHeight.value = 240.dp
        }
        ui.onNodeWithText("始终允许").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-always").assertExists()
        ui.onNodeWithText("高风险：确认始终允许同类操作").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("当前 Bot 的后续同类操作").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(tail, substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("取消").performScrollTo().assertIsDisplayed()
        ui
            .onNodeWithText("确认始终允许")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.runOnIdle { assertEquals(listOf("always", "always", "always"), choices) }
    }

    @Test fun computerUseApprovalDescriptionIsLocalizedInReviewCard() {
        val raw = "Allow computer_use to perform `focus_app`?"
        val prompt =
            Part.Approval(
                requestId = "cua-desc-1",
                command = "computer_use: focus '轻聊'",
                description = raw,
                choices = listOf("deny", "once", "session"),
                toolName = "computer_use",
            )
        val locale = mutableStateOf(HermesLocale.ZH_CN)
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = locale.value) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ApprovalMorphContent(
                            p = LocalPalette.current,
                            part = prompt,
                            busy = false,
                            available = true,
                            allowSession = true,
                            allowPermanent = false,
                        ) {}
                    }
                }
            }
        }
        ui
            .onNodeWithText("允许选定要操作的窗口吗？")
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText(raw, substring = true).assertDoesNotExist()
        ui.onNodeWithTag("approval-summary-detail-toggle").performScrollTo().performClick()
        ui.onNodeWithTag("approval-summary-detail-raw").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(raw, substring = true).assertExists()

        ui.runOnIdle { locale.value = HermesLocale.EN }
        ui
            .onNodeWithText("Allow selecting the target window?")
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test fun mcpApprovalDescriptionWithColonAndAtIsLocalizedInReviewCard() {
        val raw =
            "Server 'org:docs' is configured 'trust: untrusted'. " +
                "Approve to run 'send@v2' once, or deny to block it."
        val prompt =
            Part.Approval(
                requestId = "mcp-desc-1",
                command = "mcp: org:docs/send@v2",
                description = raw,
                choices = listOf("deny", "once"),
                toolName = "send@v2",
            )
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = HermesLocale.ZH_CN) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ApprovalMorphContent(
                            p = LocalPalette.current,
                            part = prompt,
                            busy = false,
                            available = true,
                            allowSession = false,
                            allowPermanent = false,
                        ) {}
                    }
                }
            }
        }
        ui
            .onNodeWithText("未信任 MCP 服务「org:docs」。允许它运行「send@v2」一次吗？")
            .performScrollTo()
            .assertIsDisplayed()
        ui.onNodeWithText("trust: untrusted", substring = true).assertDoesNotExist()
        ui.onNodeWithText("[REDACTED]", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("approval-summary-detail-toggle").performScrollTo().performClick()
        ui.onNodeWithTag("approval-summary-detail-raw").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(raw, substring = true).assertExists()
    }

    @Test fun approvalCardAndMorphUnifyLanguageWithInAppLocale() {
        val rawDesc = "Allow computer_use to perform `focus_app`?"
        val rawWhy =
            "Asked because approvals are set to Manual and no saved approval for this chat or profile covers this. " +
                "A session approval covers only the chat it was given in."
        val prompt =
            Part.Approval(
                requestId = "locale-unify-1",
                command = "computer_use: focus 'ChatApp'",
                description = rawDesc,
                why = rawWhy,
                runsOn = "device",
                choices = listOf("deny", "once", "session", "always"),
                allowPermanent = true,
                toolName = "computer_use",
                device = ToolDevice.Phone,
            )
        val locale = mutableStateOf(HermesLocale.ZH_CN)
        val morphMode = mutableStateOf(false)
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = locale.value) {
                    val reviewContext =
                        ApprovalReviewContext(countdownText = formatPromptCountdownLabel(300L, locale.value))
                    CompositionLocalProvider(LocalApprovalReviewContext provides reviewContext) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            if (morphMode.value) {
                                ApprovalMorphContent(
                                    p = LocalPalette.current,
                                    part = prompt,
                                    busy = false,
                                    available = true,
                                    allowSession = true,
                                    allowPermanent = true,
                                    headerTrailing = { ComposerPromptMinimizePill(onClick = {}) },
                                ) {}
                            } else {
                                ApprovalCard(
                                    p = LocalPalette.current,
                                    part = prompt,
                                    busy = false,
                                    available = true,
                                    allowSession = true,
                                    allowPermanent = true,
                                ) {}
                            }
                        }
                    }
                }
            }
        }

        // ZH_CN: card chrome & description are both Chinese.
        ui.onNodeWithText("操作审批").assertExists()
        ui.onNodeWithText("剩余约 5 分钟").assertExists()
        ui.onNodeWithText("这台手机").assertExists()
        ui.onNodeWithText("允许选定要操作的窗口吗？").performScrollTo().assertIsDisplayed()
        ui.onAllNodesWithText("查看原样").assertCountEquals(2)
        ui.onNodeWithText("拒绝").assertExists()
        ui.onNodeWithText("允许一次").assertExists()
        ui.onNodeWithText("本会话允许").assertExists()
        ui.onNodeWithText("Allow selecting the target window?").assertDoesNotExist()
        ui.onNodeWithTag("approval-summary-detail-toggle").performScrollTo().performClick()
        ui.onNodeWithTag("approval-summary-detail-raw").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("收起原样").assertExists()
        ui.onNodeWithTag("approval-summary-detail-toggle").performScrollTo().performClick()
        ui.onAllNodesWithText("查看原样").assertCountEquals(2)
        ui.onNodeWithText("本会话允许").performScrollTo().performClick()
        ui.onNodeWithText("确认本会话允许同类操作").assertExists()
        ui.onNodeWithText("取消").performScrollTo().performClick()

        // EN (card and morph): zero Chinese chrome inside English approval UI.
        for (isMorph in listOf(false, true)) {
            ui.runOnIdle {
                morphMode.value = isMorph
                locale.value = HermesLocale.EN
            }
            ui.onNodeWithText("Action approval").assertExists()
            ui.onNodeWithText("About 5 min left").assertExists()
            if (isMorph) {
                ui.onNodeWithText("Minimize").assertExists()
            }
            ui.onNodeWithText("This phone").assertExists()
            ui.onNodeWithText("Allow selecting the target window?").performScrollTo().assertIsDisplayed()
            ui.onAllNodesWithText("View original").assertCountEquals(2)
            ui.onNodeWithText("Deny").assertExists()
            ui.onNodeWithText("Allow once").assertExists()
            ui.onNodeWithText("Allow for session").assertExists()
            ui.onNodeWithText("Your device").assertExists()
            ui.onNodeWithTag("approval-summary-detail-toggle").performScrollTo().performClick()
            ui.onNodeWithTag("approval-summary-detail-raw").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("Hide original").assertExists()
            ui.onNodeWithTag("approval-summary-detail-toggle").performScrollTo().performClick()
            ui.onAllNodesWithText("View original").assertCountEquals(2)
            for (zhText in listOf("操作审批", "剩余约", "还剩", "收起", "查看原样", "拒绝", "允许一次", "本会话允许", "触发原因", "运行位置", "这台手机")) {
                ui.onNodeWithText(zhText, substring = true).assertDoesNotExist()
            }
            ui.onNodeWithText("Allow for session").performScrollTo().performClick()
            ui.onNodeWithText("Confirm session approval").assertExists()
            ui.onNodeWithText("Cancel").performScrollTo().performClick()
        }
    }
}
