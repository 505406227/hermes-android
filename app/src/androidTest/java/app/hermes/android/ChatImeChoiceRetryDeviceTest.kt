package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies #1877 (390dp IME-open chat usability):
 * - Bottom composer/status chrome is height-bounded and internally scrollable so `chat-transcript`
 *   retains a usable viewport (`>= 120.dp` whenever the chat body allows).
 * - With `DraftReply`, `DraftReferences`, `ComposerAttachment`, returned paused `QueueCardFace`,
 *   and `SessionIssue.Sending` refusal banner all present alongside normal keyboard input
 *   (`performTextInput`, never dismissing the IME), a `-32602` refusal resets the choice card to
 *   retryable, scrolling back to `"北京"` and retrying accepts once with draft preserved.
 */
class ChatImeChoiceRetryDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val choiceMarkdown = "请选择出发城市：\n```mo-choices\ntitle=出发城市\n- 北京\n- 上海\n```"

    private fun hasRole(role: Role): SemanticsMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

    private fun choiceOptionMatcher(option: String): SemanticsMatcher =
        hasRole(Role.Button) and
            SemanticsMatcher("choiceOnClickLabel($option)") { node ->
                node.config.getOrNull(SemanticsActions.OnClick)?.label == "选择：$option"
            }

    @Test
    fun bottomSectionCapReservesTranscriptFloorAcrossCompactImeHeights() {
        assertEquals(Dp.Infinity, computeChatBottomSectionMaxHeight(Dp.Infinity, imeOpen = true))
        assertEquals(300.dp, computeChatBottomSectionMaxHeight(420.dp, imeOpen = true))
        assertEquals(240.dp, computeChatBottomSectionMaxHeight(360.dp, imeOpen = true))
        assertEquals(140.dp, computeChatBottomSectionMaxHeight(260.dp, imeOpen = true))
        assertEquals(120.dp, computeChatBottomSectionMaxHeight(240.dp, imeOpen = true))
        assertEquals(120.dp, computeChatBottomSectionMaxHeight(200.dp, imeOpen = true))
        assertEquals(72.dp, computeChatBottomSectionMaxHeight(120.dp, imeOpen = true))
        assertEquals(0.dp, computeChatBottomSectionMaxHeight(0.dp, imeOpen = true))
    }

    @Test
    fun normalKeyboardInputRefusalScrollBackRetryPreservesDraftWithoutDismissingIme() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sid = "sid-ime-choice"
        val ownerState =
            ChatState().apply {
                logged = true
                restored = true
                queueRestoreReady = true
            }
        val session =
            SessionState("ime-session").apply {
                botProfile = "default"
                sessionId = sid
                noMore = true
                messages =
                    listOf(
                        ChatMsg(
                            "assistant",
                            listOf(Part.Text(choiceMarkdown)),
                            serverId = 11L,
                            sentAt = 1_000L,
                        ),
                    )
            }
        ownerState.sessions[session.key] = session
        ownerState.currentKey = session.key
        val savedReply =
            DraftReply(
                profile = "default",
                sessionId = sid,
                message = MessageReply("assistant", "历史选项说明", 11L, "msg-11"),
            )
        val savedRefs =
            ReferenceSelection(
                target = ReferenceTarget(profile = "default", project = "proj-ime", session = sid),
                items = listOf(SessionReference(id = "sid-ref-ime", title = "IME 引用标题")),
            )
        val attachmentStore = ComposerAttachmentStore(context)
        val intake =
            AttachmentIntake(ownerState, attachmentStore) { target, items ->
                target.addDraftAttachments(items)
            }
        val body = (1..20).joinToString("\n") { "$sid 附件段落 $it" }
        assertTrue(intake.paste(session) { SmartPastePolicy.classifyClipboardEntries(emptyList(), body) })
        ui.waitUntil(5_000L) { session.draftAttachments.size == 1 }
        val savedAttachment = session.draftAttachments.single()

        val origin = "https://127.0.0.1:1/".toHttpUrl()
        val creds =
            object : NativeCredentialStore {
                private var value: NativeCredentials? =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000L + 3600L,
                        userId = "u-ime",
                        provider = "test",
                    )

                override fun read(): NativeCredentials? = value

                override fun write(credentials: NativeCredentials?) {
                    value = credentials
                }
            }
        val api = Api(origin, OkHttpClient(), HermesNativeAuth(origin, OkHttpClient(), creds))
        val profiles =
            BotProfileStore(
                BotProfileClient(api.nativeGateway),
                { NativeProfileDirectory("default", listOf("default")) },
            )
        val submitCount = AtomicInteger(0)
        val acceptedCount = AtomicInteger(0)
        val queueActions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        var cardPhase by mutableStateOf<ChoiceCardPhase>(ChoiceCardPhase.Idle)
        var capturedDensity: Density? = null
        val availableImeHeight = 360.dp

        try {
            ui.setContent {
                val scope = rememberCoroutineScope()
                val sprint =
                    remember {
                        SprintWorkspaceController(context, api, "ime-acct", scope, { ownerState.authGeneration }, { true })
                    }
                val taskAccess = remember { TaskAccess(api, ownerState, profiles, sprint) }
                val refAccess = remember { ReferenceAccess(api, taskAccess) { emptyList() } }
                val refs =
                    remember {
                        ConversationReferences(
                            session = session,
                            target = savedRefs.target,
                            access = refAccess,
                            current = { true },
                            unauthorized = {},
                            openSource = { _, _ -> },
                        )
                    }
                capturedDensity = LocalDensity.current
                HermesTheme {
                    Box(Modifier.width(390.dp).height(availableImeHeight)) {
                        ChatScreen(
                            p = LocalPalette.current,
                            session = session,
                            access =
                                ChatSessionAccess(
                                    allowHistory = true,
                                    allowDraft = true,
                                    allowChat = true,
                                    availableHeight = availableImeHeight,
                                ),
                            history =
                                ChatHistoryPaging(
                                    loadScope = scope,
                                    loadPage = { _, _ -> null },
                                    onRetryHistory = {},
                                ),
                            turns =
                                ChatTurnActions(
                                    onSend = { error("Must not consume composer draft") },
                                    onStop = {},
                                    onRetry = {},
                                    onSettled = {},
                                    onTogglePart = { _, _ -> },
                                    onApproval = { _, _, _ -> },
                                    onClarify = { _, _, _ -> },
                                ),
                            composer =
                                ChatComposerSlice(
                                    queue = session.queue,
                                    queueActions = queueActions,
                                    attachmentIntake = intake,
                                    onSendDroppedPhoto = { _, _ -> false },
                                    references = refs,
                                    features = HermesFeatures(patch = 8),
                                ),
                            choices =
                                ChoiceCardActions(
                                    cardPhaseFor = { cardPhase },
                                    onChooseOption = { _, card, option, onSettled ->
                                        val index = card.options.indexOf(option)
                                        val attempt = submitCount.incrementAndGet()
                                        if (attempt == 1) {
                                            // Simulate pre-admission -32602 refusal returning a paused card & refusal banner.
                                            cardPhase = ChoiceCardPhase.Idle
                                            session.saveComposer(
                                                session.queue.copy(
                                                    entries = listOf(QueuedPrompt("q-refused", option)),
                                                    paused = true,
                                                    draftReply = savedReply,
                                                    draftReferences = savedRefs,
                                                ),
                                            )
                                            session.feedback.report(
                                                SessionIssue.Sending,
                                                "请求被拒绝（-32602），原草稿已保留",
                                            )
                                            onSettled(ChoiceSelectionOutcome.Rejected)
                                        } else {
                                            acceptedCount.incrementAndGet()
                                            cardPhase = ChoiceCardPhase.Accepted(index)
                                            onSettled(ChoiceSelectionOutcome.Accepted)
                                        }
                                        true
                                    },
                                ),
                            controls =
                                ChatStatusAndControlsSlice(
                                    statusBarConfig = ChatStatusBarConfig(),
                                    liveMetrics = SessionLiveMetrics(model = "hermes-test", activeProfile = "default"),
                                ),
                            liveTasks =
                                ChatInlineTasksSlice(
                                    btwExchanges = listOf(BtwExchange("btw-1", "旁路提问", "旁路回复")),
                                ),
                        )
                    }
                }
            }

            ui.runOnIdle {
                assertTrue(
                    session.saveComposer(
                        session.queue.copy(draftReply = savedReply, draftReferences = savedRefs),
                    ),
                )
            }
            // Normal keyboard input (do NOT dismiss IME!).
            ui.onNodeWithTag("composer-text").performTextInput("北京")
            val optionBeijing = choiceOptionMatcher("北京")
            ui
                .onNode(optionBeijing)
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()

            // After -32602 refusal: refusal banner, paused queue card, reply, refs, and attachment all coexist.
            ui.waitUntil(5_000L) { submitCount.get() == 1 }
            ui.onNodeWithText("✓").assertDoesNotExist()
            ui.onNodeWithText("?").assertDoesNotExist()
            ui.onNodeWithTag("composer-text").assertIsDisplayed()
            ui.onNodeWithTag("composer-action").assertIsDisplayed().assertIsEnabled()

            // Bottom section stays bounded so transcript keeps >= 120.dp on 390dp IME-open viewport.
            val density = checkNotNull(capturedDensity)
            val transcriptHeightDp =
                with(density) {
                    ui
                        .onNodeWithTag("chat-transcript")
                        .fetchSemanticsNode()
                        .size.height
                        .toDp()
                        .value
                }
            val bottomHeightDp =
                with(density) {
                    ui
                        .onNodeWithTag("chat-bottom-section")
                        .fetchSemanticsNode()
                        .size.height
                        .toDp()
                        .value
                }
            assertTrue("Expected bottomHeight <= 240dp, was $bottomHeightDp", bottomHeightDp <= 240.5f)
            assertTrue("Expected transcriptHeight >= 120dp, was $transcriptHeightDp", transcriptHeightDp >= 119.5f)

            // Scroll back to "北京" and retry WITHOUT hiding IME.
            ui
                .onNode(optionBeijing)
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()
            ui.waitUntil(5_000L) { acceptedCount.get() == 1 }

            assertEquals(2, submitCount.get())
            assertEquals(1, acceptedCount.get())
            ui.runOnIdle {
                assertEquals("北京", session.input)
                assertEquals(listOf(savedAttachment), session.draftAttachments)
                assertEquals(savedReply, session.queue.draftReply)
                assertEquals(savedRefs, session.queue.draftReferences)
                assertFalse(session.queue.entries.isEmpty())
            }
        } finally {
            attachmentStore.discard(savedAttachment)
            api.deactivate()
        }
    }

    @Test
    fun stopSentPendingOnSameTurnDisablesApprovalAndClarifySubmitInChatScreen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val epoch = "0123456789abcdef0123456789abcdef"
        val ownerState =
            ChatState().apply {
                logged = true
                restored = true
                queueRestoreReady = true
            }
        val session =
            SessionState("stop-sent-session").apply {
                botProfile = "default"
                sessionId = "sid-stop-sent"
                lastCreateKey = "sub-stop-sent"
                noMore = true
            }
        val approvalPart =
            Part.Approval(
                requestId = "req-app-1",
                command = "echo safe",
                description = "确认执行测试命令",
                choices = listOf("once", "deny"),
            )
        val clarifyPart =
            Part.Clarify(
                requestId = "req-clar-1",
                questions =
                    listOf(
                        ClarifyQuestion(
                            qid = "q1",
                            question = "选择输出格式",
                            choices = listOf("JSON", "Text"),
                            multiSelect = false,
                        ),
                    ),
                batch = false,
            )
        val socket = NativeGatewaySocket(1_000L, profile = "default")
        val conn = NativeGatewayConnection(socket, NativeChatContract.SessionAuthority, receivePrompts = true)
        val stream =
            NativeTurnStream(
                NativeCheckpoint(epoch = epoch, admissionId = "adm-stop-1"),
                null,
            ).apply {
                bind("adm-stop-1", 1L)
                connection = conn
                stopping = false
            }
        val liveTurn =
            LiveTurn().apply {
                native = stream
                parts = listOf(approvalPart)
            }
        session.live = liveTurn
        val stopRecord =
            StopRecord(
                profile = "default",
                sid = "sid-stop-sent",
                epoch = epoch,
                admission = "adm-stop-1",
                generation = 1L,
                submission = "sub-stop-sent",
            )
        assertTrue(stream.canAnswer(approvalPart))
        assertTrue(stream.canAnswer(clarifyPart))

        val approvalCalls = AtomicInteger(0)
        val clarifyCalls = AtomicInteger(0)
        val queueActions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        try {
            ui.setContent {
                val scope = rememberCoroutineScope()
                HermesTheme {
                    CompositionLocalProvider(LocalPromptGuard provides { true }) {
                        Box(Modifier.width(390.dp).height(760.dp)) {
                            ChatScreen(
                                p = LocalPalette.current,
                                session = session,
                                access =
                                    ChatSessionAccess(
                                        allowHistory = true,
                                        allowDraft = true,
                                        allowChat = true,
                                        availableHeight = 760.dp,
                                    ),
                                history =
                                    ChatHistoryPaging(
                                        loadScope = scope,
                                        loadPage = { _, _ -> null },
                                        onRetryHistory = {},
                                    ),
                                turns =
                                    ChatTurnActions(
                                        onSend = {},
                                        onStop = {},
                                        onRetry = {},
                                        onSettled = {},
                                        onTogglePart = { _, _ -> },
                                        onApproval = { _, _, _ -> approvalCalls.incrementAndGet() },
                                        onClarify = { _, _, _ -> clarifyCalls.incrementAndGet() },
                                    ),
                                composer =
                                    ChatComposerSlice(
                                        queue = session.queue,
                                        queueActions = queueActions,
                                        attachmentIntake =
                                            AttachmentIntake(ownerState, ComposerAttachmentStore(context)) { _, _ -> true },
                                        onSendDroppedPhoto = { _, _ -> false },
                                    ),
                            )
                        }
                    }
                }
            }
            // Phase 1: Approval submit is enabled before STOP_SENT and disabled after STOP_SENT (native.stopping == false).
            val allowMatcher = hasRole(Role.Button) and hasText("允许一次")
            ui.waitUntil(5_000L) {
                runCatching { ui.onNode(allowMatcher).assertIsEnabled() }.isSuccess
            }
            ui.runOnIdle {
                session.feedback.report(SessionIssue.Stop, STOP_SENT, stopRecord.key(), stopDispatched = true)
                assertTrue(session.blocksPromptResponses(liveTurn))
                assertFalse(stream.stopping)
            }
            ui.onNode(allowMatcher).assertIsNotEnabled()
            assertEquals(0, approvalCalls.get())

            // Phase 2: Clarify skip and primary submit are enabled before STOP_SENT and disabled after STOP_SENT.
            ui.runOnIdle {
                session.feedback.resolve(SessionIssue.Stop, stopRecord.key())
                liveTurn.parts = listOf(clarifyPart)
                assertFalse(session.blocksPromptResponses(liveTurn))
            }
            val skipMatcher = hasRole(Role.Button) and hasText("跳过")
            val submitMatcher = hasRole(Role.Button) and hasText("确认并继续")
            ui.waitUntil(5_000L) {
                runCatching { ui.onNode(skipMatcher).assertIsEnabled() }.isSuccess
            }
            ui.onNodeWithText("JSON").performClick()
            ui.onNode(submitMatcher).assertIsEnabled()
            ui.runOnIdle {
                session.feedback.report(SessionIssue.Stop, STOP_SENT, stopRecord.key(), stopDispatched = true)
                assertTrue(session.blocksPromptResponses(liveTurn))
                assertFalse(stream.stopping)
            }
            ui.onNode(skipMatcher).assertIsNotEnabled()
            ui.onNode(submitMatcher).assertIsNotEnabled()
            ui.onNodeWithText("正在核对停止状态，已暂停提交。").assertIsDisplayed()
            assertEquals(0, approvalCalls.get())
            assertEquals(0, clarifyCalls.get())
        } finally {
            socket.close()
        }
    }
}
