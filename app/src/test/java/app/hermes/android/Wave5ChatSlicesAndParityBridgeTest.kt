package app.hermes.android

import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class Wave5ChatSlicesAndParityBridgeTest {
    @get:Rule val temp = TemporaryFolder()

    private val profile = "rose"
    private var roster = listOf(profile, "other")
    private val origin = "https://example.invalid/".toHttpUrl()
    private val client = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
    private val auth =
        HermesNativeAuth(
            origin,
            client,
            object : NativeCredentialStore {
                override fun read() = NativeCredentials("test", "fixture", 4_000_000_000L, "local-reader")

                override fun write(credentials: NativeCredentials?) = error("No credential changes")
            },
        )
    private lateinit var api: Api
    private lateinit var account: String
    private lateinit var prefs: ChatReadingPositionStoreTest.InMemoryReadingPrefs
    private lateinit var profiles: BotProfileStore
    private lateinit var state: ChatState
    private lateinit var sprint: SprintWorkspaceController
    private lateinit var taskAccess: TaskAccess
    private lateinit var session: SessionState
    private lateinit var device: DeliveryPersistenceTest.Device
    private lateinit var groups: HostedGroups
    private lateinit var markers: MessageReadState
    private lateinit var navigation: MobileNavigation
    private lateinit var index: LibraryArtifactIndex

    @Before
    fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        roster = listOf(profile, "other")
        api = Api(origin, client, auth)
        account = "w5-5-${UUID.randomUUID()}"
        prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile requests") },
                loadDirectory = { NativeProfileDirectory(roster.first(), roster) },
                dispatcher = Dispatchers.Unconfined,
            )
        runBlocking { profiles.refreshDirectory() }
        state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        sprint =
            SprintWorkspaceController(
                OfflineComposerFixture(),
                api,
                account,
                state.appScope,
                { state.authGeneration },
                { state.logged },
            )
        taskAccess = TaskAccess(api, state, profiles, sprint)
        session =
            state.trackSession("sid-1", profile, fromNativeCreate = true).apply {
                sourceChannel = "cli"
            }
        state.currentKey = session.key
        device = DeliveryPersistenceTest.Device(temp.newFolder())
        groups = HostedGroups(device, account) { error("No gateway") }
        markers = MessageReadState(prefs, account)
        navigation = MobileNavigation(HomePage.Chat, account, state.authGeneration)
        index = LibraryArtifactIndex(device, account)
    }

    @After
    fun tearDown() {
        if (::state.isInitialized) state.appScope.cancel()
        if (::profiles.isInitialized) profiles.close()
        if (::api.isInitialized) api.deactivate()
        Dispatchers.resetMain()
    }

    private fun refreshRoster(next: List<String>) {
        roster = next
        runBlocking { profiles.refreshDirectory() }
    }

    private fun liveTurnWithNative(checkpoint: NativeCheckpoint = NativeCheckpoint()): LiveTurn =
        LiveTurn().apply {
            native =
                NativeTurnStream(checkpoint).apply {
                    recoveryAction = NativeRecoveryAction.BeforeAdmission
                }
        }

    @Test
    fun chatSessionAccessRetryAndReadStateEnforceForkAndAuthGuards() {
        val blocked =
            buildChatSessionAccess(
                hint = "hint",
                showVerifiedHistory = false,
                mixedForkHistory = true,
                showSessionHistory = true,
                currentRoom = null,
                directoryVerified = true,
                defaultProfile = "fallback",
                groups = groups,
                session = session,
                minimal = false,
                onDeviceEngine = true,
                availableHeight = 640.dp,
                canDisplayProfile = { true },
                canChat = { true },
            )
        assertFalse(blocked.allowHistory)
        assertEquals("这份草稿关联了两个会话。请从列表重新选择原会话。", blocked.historyBlockedMessage)
        assertTrue(blocked.allowAttachments)
        assertTrue(blocked.allowChat)
        assertEquals(profile, blocked.assistantProfile)
        assertTrue(blocked.onDeviceEngine)

        var retries = 0
        val retryAction = buildRetryHistoryAction(taskAccess, session) { retries++ }
        retryAction()
        assertEquals(1, retries)

        refreshRoster(listOf("other"))
        retryAction()
        assertEquals(1, retries)

        refreshRoster(listOf(profile, "other"))
        assertSame(markers, readStateForActiveChat(markers, true, state, state.authGeneration, navigation, session))
        assertNull(readStateForActiveChat(markers, false, state, state.authGeneration, navigation, session))
        assertNull(readStateForActiveChat(markers, true, state, state.authGeneration + 1, navigation, session))
        navigation.page = HomePage.Messages
        assertNull(readStateForActiveChat(markers, true, state, state.authGeneration, navigation, session))
        navigation.page = HomePage.Chat
        state.logged = false
        assertNull(readStateForActiveChat(markers, true, state, state.authGeneration, navigation, session))
    }

    @Test
    fun turnReviewTakeoverAndVerifiedLiveReplyGuardOwnershipAndRevocation() {
        val turn = liveTurnWithNative()
        session.live = turn
        var inspected = 0
        var retried = 0
        val review =
            buildChatTurnReviewAction(
                session = session,
                taskAccess = taskAccess,
                onInspectInterrupted = { _, _, manual ->
                    if (manual) inspected++
                },
                onRetryHistory = { retried++ },
            )
        review(turn)
        assertEquals(0, inspected)
        assertEquals(1, retried)

        review(LiveTurn())
        assertEquals(1, retried)

        val checkpoint = NativeCheckpoint(admissionId = "adm-1", maybeAccepted = true)
        session.nativePending = checkpoint
        performChatTurnTakeover(
            turn = turn,
            session = session,
            state = state,
            taskAccess = taskAccess,
            sprint = sprint,
            canChat = { true },
            isSessionDenied = { true },
            onObserveDirectorySession = { error("Should not observe denied session") },
            onConnectNative = { _, _, _ -> error("Should not connect denied session") },
        )
        assertEquals("当前无法接管。请先核对会话。", session.queueNotice)

        var capturedAllow: (() -> Boolean)? = null
        performChatTurnTakeover(
            turn = turn,
            session = session,
            state = state,
            taskAccess = taskAccess,
            sprint = sprint,
            canChat = { true },
            isSessionDenied = { false },
            onObserveDirectorySession = { error("Should not observe") },
            onConnectNative = { _, _, allow -> capturedAllow = allow },
        )
        val allowTakeover = requireNotNull(capturedAllow)
        assertTrue(allowTakeover())

        session.nativePending = checkpoint.copy(admissionId = "adm-2")
        assertFalse(allowTakeover())
        session.nativePending = checkpoint
        assertTrue(allowTakeover())

        refreshRoster(listOf("other"))
        assertFalse(allowTakeover())

        val verified =
            buildVerifiedLiveReplyAction(
                session,
                taskAccess,
                index,
                SessionArtifactReconciler(index, ConfirmedDeliveries(index::sourceOwner)),
            )
        assertNull(verified(turn, emptyList()))
    }

    @Test
    fun groupContinueAndKeepEnforceCancellationPostCallAuthAnd401() =
        runBlocking {
            assertEquals(
                Result.success(Unit),
                executeGroupContinueDiscussion(
                    eventId = "evt-1",
                    continueCall = {},
                    isAuthCurrent = { true },
                    onUnauthorized = { error("Unexpected 401") },
                ),
            )

            var unauthorizedCalls = 0
            var preDriftContinueCalls = 0
            val drifted =
                executeGroupContinueDiscussion(
                    eventId = "evt-2",
                    continueCall = { preDriftContinueCalls++ },
                    isAuthCurrent = { false },
                    onUnauthorized = { unauthorizedCalls++ },
                )
            assertTrue(drifted.isFailure)
            assertEquals("登录状态已变化", drifted.exceptionOrNull()?.message)
            assertEquals(401, (drifted.exceptionOrNull() as? ApiException)?.httpCode)
            assertEquals(0, preDriftContinueCalls)
            assertEquals(0, unauthorizedCalls)

            var postAuthCurrent = true
            val postDrifted =
                executeGroupContinueDiscussion(
                    eventId = "evt-2b",
                    continueCall = { postAuthCurrent = false },
                    isAuthCurrent = { postAuthCurrent },
                    onUnauthorized = { unauthorizedCalls++ },
                )
            assertTrue(postDrifted.isFailure)
            assertEquals("登录状态已变化", postDrifted.exceptionOrNull()?.message)
            assertEquals(401, (postDrifted.exceptionOrNull() as? ApiException)?.httpCode)
            assertEquals(0, unauthorizedCalls)

            val thrown401 =
                executeGroupContinueDiscussion(
                    eventId = "evt-3",
                    continueCall = { throw ApiException("expired", 401) },
                    isAuthCurrent = { true },
                    onUnauthorized = { unauthorizedCalls++ },
                )
            assertTrue(thrown401.isFailure)
            assertEquals(1, unauthorizedCalls)

            val thrown500 =
                executeGroupContinueDiscussion(
                    eventId = "evt-4",
                    continueCall = { throw ApiException("boom", 500) },
                    isAuthCurrent = { true },
                    onUnauthorized = { unauthorizedCalls++ },
                )
            assertTrue(thrown500.isFailure)
            assertEquals(1, unauthorizedCalls)

            var rethrown = false
            try {
                executeGroupContinueDiscussion(
                    eventId = "evt-5",
                    continueCall = { throw CancellationException("cancelled") },
                    isAuthCurrent = { true },
                    onUnauthorized = { unauthorizedCalls++ },
                )
            } catch (_: CancellationException) {
                rethrown = true
            }
            assertTrue(rethrown)

            val room =
                HostedGroupRoom(
                    profile = profile,
                    id = "room-1",
                    name = "Design",
                    members = emptyList(),
                    created = true,
                    updatedAt = 0L,
                )
            val inboxState = RootResultAndInboxState(state.authGeneration, { state.authGeneration }, { state.logged })
            var opened = false
            val openEvent = buildGroupOpenEventAction(groups, { false }, { opened = true }, inboxState, state)
            openEvent(room, "evt-9")
            assertFalse(opened)
            assertEquals("来源群已不可访问", state.hint)

            val privateProposal =
                buildPrivateWorkgroupProposalAction(
                    currentRoom = room,
                    session = session,
                    primaryBot = profile,
                    workgroupStore = WorkgroupDraftStore(device, account),
                    attachmentStore = ComposerAttachmentStore(device),
                    showMeeting = { _, _ -> },
                )
            assertNull(privateProposal)
        }

    @Test
    fun slashAllowWorkflowGuardAndComposerTargetCurrentEnforceInvariants() =
        runBlocking {
            val location = requireNotNull(taskAccess.locate(session))
            val route = taskAccess.routeEpoch
            assertTrue(isNativeComposerTargetCurrent(state, session) { false })
            assertFalse(isNativeComposerTargetCurrent(state, session) { true })

            assertTrue(
                isSlashCommandAllowed(
                    minimal = false,
                    chatOwnsKeyboard = true,
                    canEditTarget = true,
                    currentRoom = null,
                    showVerifiedHistory = true,
                    showSessionHistory = true,
                    canChat = true,
                    isImporting = false,
                    taskAccess = taskAccess,
                    commandRoute = route,
                    reviewedTask = location,
                    session = session,
                ),
            )
            assertFalse(
                isSlashCommandAllowed(
                    minimal = true,
                    chatOwnsKeyboard = true,
                    canEditTarget = true,
                    currentRoom = null,
                    showVerifiedHistory = true,
                    showSessionHistory = true,
                    canChat = true,
                    isImporting = false,
                    taskAccess = taskAccess,
                    commandRoute = route,
                    reviewedTask = location,
                    session = session,
                ),
            )
            assertFalse(
                isSlashCommandAllowed(
                    minimal = false,
                    chatOwnsKeyboard = true,
                    canEditTarget = true,
                    currentRoom = null,
                    showVerifiedHistory = false,
                    showSessionHistory = true,
                    canChat = true,
                    isImporting = false,
                    taskAccess = taskAccess,
                    commandRoute = route,
                    reviewedTask = location,
                    session = session,
                ),
            )
            assertFalse(
                isSlashCommandAllowed(
                    minimal = false,
                    chatOwnsKeyboard = true,
                    canEditTarget = true,
                    currentRoom = null,
                    showVerifiedHistory = true,
                    showSessionHistory = true,
                    canChat = true,
                    isImporting = false,
                    taskAccess = taskAccess,
                    commandRoute = route + 1,
                    reviewedTask = location,
                    session = session,
                ),
            )

            assertNull(
                buildConfirmWorkflowTurnAction(
                    isPrivateAuthority = false,
                    session = session,
                    state = state,
                    uiAuth = state.authGeneration,
                    activeChatProfile = profile,
                    isSessionDenied = { false },
                    crossesForkBoundary = { false },
                    onStartNative = { _, _, _, _ -> true },
                ),
            )
            var startedDisplay: String? = null
            val confirm =
                requireNotNull(
                    buildConfirmWorkflowTurnAction(
                        isPrivateAuthority = true,
                        session = session,
                        state = state,
                        uiAuth = state.authGeneration,
                        activeChatProfile = profile,
                        isSessionDenied = { false },
                        crossesForkBoundary = { false },
                        onStartNative = { _, _, _, display ->
                            startedDisplay = display
                            true
                        },
                    ),
                )
            val review = WorkflowReview("plan", "/plan go", "e1", "id1", prompt = "p", display = "shown")
            assertTrue(confirm(review))
            assertEquals("shown", startedDisplay)

            startedDisplay = null
            val forked =
                requireNotNull(
                    buildConfirmWorkflowTurnAction(
                        isPrivateAuthority = true,
                        session = session,
                        state = state,
                        uiAuth = state.authGeneration,
                        activeChatProfile = profile,
                        isSessionDenied = { false },
                        crossesForkBoundary = { true },
                        onStartNative = { _, _, _, _ ->
                            startedDisplay = "bad"
                            true
                        },
                    ),
                )
            assertFalse(forked(review))
            assertNull(startedDisplay)
        }

    @Test
    fun stopParityTurnCoversRefusedCompletedAcknowledgedAndUnconfirmed() {
        val location = requireNotNull(taskAccess.locate(session))
        val refused = stopParityTurn(location, taskAccess) { _, _ -> error("No live turn") }
        assertTrue(refused is TaskReceipt.Refused)
        assertEquals("任务已变化。请重新核对。", refused.message)

        val turn = liveTurnWithNative()
        session.nativePending = NativeCheckpoint(maybeAccepted = false)
        session.live = turn
        val liveLoc = requireNotNull(taskAccess.locate(session))
        val completed =
            stopParityTurn(liveLoc, taskAccess) { target, _ ->
                target.live = null
                target.nativePending = null
            }
        assertTrue(completed is TaskReceipt.Completed)
        assertEquals("已取消本机发送。", completed.message)

        val dispatchedTurn = liveTurnWithNative(NativeCheckpoint(admissionId = "adm-1", maybeAccepted = true))
        session.live = dispatchedTurn
        val dispatchedLoc = requireNotNull(taskAccess.locate(session))
        val ack =
            stopParityTurn(dispatchedLoc, taskAccess) { target, _ ->
                target.feedback.report(SessionIssue.Stop, "已发送停止", operation = "op-1", stopDispatched = true)
            }
        assertTrue(ack is TaskReceipt.Acknowledged)
        assertEquals("已发送停止", ack.message)

        session.feedback.resolve(SessionIssue.Stop)
        val unconfirmed =
            stopParityTurn(dispatchedLoc, taskAccess) { target, _ ->
                target.feedback.report(SessionIssue.Stop, "待核对", operation = "op-2", stopDispatched = false)
            }
        assertTrue(unconfirmed is TaskReceipt.Unconfirmed)
        assertEquals("待核对", unconfirmed.message)

        session.feedback.resolve(SessionIssue.Stop)
        val fallback = stopParityTurn(dispatchedLoc, taskAccess) { _, _ -> }
        assertTrue(fallback is TaskReceipt.Unconfirmed)
        assertEquals("尚未确认任务状态。请核对原会话。", fallback.message)
    }

    @Test
    fun runScheduledParityRecoveryChecksSchedulerEligibilityAndPromptSnapshot() =
        runBlocking {
            val now = 1_700_000_000_000L
            val report =
                ErrorRecoveryClassifier.classify(
                    ErrorSignal(
                        httpStatus = 429,
                        headers = mapOf("Retry-After" to "30"),
                        nowMs = now,
                        partialState = ErrorPartialExecutionState(ErrorDeliveryState.NOT_SENT),
                    ),
                )
            val checkpoint =
                NativeCheckpoint(
                    phonePrompt = "extra",
                    phonePromptFingerprint = "stale-fp",
                    phonePromptFirst = false,
                )
            session.lastCreateKey = "sub-1"
            session.pendingText = "hello"
            session.nativePending = checkpoint
            session.live = liveTurnWithNative(checkpoint)
            val location = requireNotNull(taskAccess.locate(session))
            val ticket =
                RecoveryTicket(
                    location,
                    RecoveryKind.Submission,
                    report,
                    session,
                    routeEpoch = taskAccess.routeEpoch,
                )
            val scheduler = RetryAfterScheduler(InMemoryRetryAfterTaskStore(), nowProvider = { now })
            val armed =
                (ticket.arm(scheduler, taskAccess) as ArmRetryOutcome.Armed).task
            val botPreferences = BotProfilePreferences(prefs, account)

            val notExecuting =
                runScheduledParityRecovery(
                    ticket = ticket,
                    task = armed,
                    scheduler = scheduler,
                    taskAccess = taskAccess,
                    botPreferences = botPreferences,
                    connectNative = { _, _, _, _, _, _ -> error("Must not connect") },
                )
            assertTrue(notExecuting.isFailure)
            assertEquals("原任务已变化。请先核对记录。", notExecuting.exceptionOrNull()?.message)

            val context =
                RetryContextSnapshot(
                    activeServerOrigin = ticket.scope.serverOrigin,
                    activeAccountId = ticket.scope.accountId,
                    activeBotProfile = ticket.scope.botProfile,
                    activeSessionId = ticket.scope.sessionId,
                    currentAuthEpoch = ticket.scope.authEpoch,
                    currentGrantRevision = ticket.scope.grantRevision,
                    sessionTurnEpochs = mapOf(ticket.scope.sessionId to ticket.scope.sessionTurnEpoch),
                )
            var capturedResult: Result<Unit>? = null
            val dueResult =
                scheduler.triggerDueTask(
                    taskId = armed.taskId,
                    context = context,
                    nowMs = armed.retryAtEpochMs,
                    executor = { liveTask ->
                        runScheduledParityRecovery(
                            ticket = ticket,
                            task = liveTask,
                            scheduler = scheduler,
                            taskAccess = taskAccess,
                            botPreferences = botPreferences,
                            connectNative = { _, _, _, _, _, _ -> error("Must not connect on prompt mismatch") },
                        ).also { capturedResult = it }
                    },
                )
            assertTrue(dueResult is RetryExecutionOutcome.Failed)
            val err = requireNotNull(capturedResult?.exceptionOrNull() as? ApiException)
            assertEquals(403, err.httpCode)
            assertFalse(err.maybeAccepted)
            assertEquals("手机附加说明或自定义块设置已变更，已取消旧预约并保留原稿。", err.message)
        }

    @Test
    fun paletteDraftAndWorkspaceOpenersEnforceRetentionAndOwnerGuards() {
        val actor = requireNotNull(taskAccess.owner(profile))
        val scheduleNavigation = ScheduleNavigation()
        val persistence =
            WorkspacePersistenceCoordinator(
                prefs = prefs,
                accountKey = account,
                isLogged = { state.logged },
                isRestored = { state.restored },
                currentSession = { state.current },
                composerSession = { state.composer },
                sessionOrder = { state.order },
                sessions = { state.sessions },
                saveReadingPosition = {},
                returningCheckpoints = { emptySet() },
                commitReturnedDraftsIfWaiting = { null },
            )
        val detach = scheduleNavigation.attach(inPane = true, ScheduleNavigation.Destination({ false }, { true }))
        val blocked =
            handlePaletteDraftAction(
                actor = actor,
                selectBot = false,
                taskAccess = taskAccess,
                scheduleNavigation = scheduleNavigation,
                privateDraftRecipient = { null },
                state = state,
                persistence = persistence,
                canChat = { true },
                openBotDraft = { _, _ -> },
                revealDestinationChat = {},
            )
        assertEquals("目标已变化。请先完成当前操作。", blocked)
        detach()

        val noRecipient =
            handlePaletteDraftAction(
                actor = actor,
                selectBot = false,
                taskAccess = taskAccess,
                scheduleNavigation = scheduleNavigation,
                privateDraftRecipient = { null },
                state = state,
                persistence = persistence,
                canChat = { true },
                openBotDraft = { _, _ -> },
                revealDestinationChat = {},
            )
        assertEquals("请先处理该 Bot 的工作组草稿或检查权限。", noRecipient)

        state.composer.botProfile = profile
        val slot = state.privateDraftSlot(profile)
        state.composer.bindDraft(state.drafts, slot)
        val recipient =
            PrivateDraftRecipient(
                owner = actor,
                binding = groups.attachmentScope(slot),
                editor = state.composer,
            )
        var revealed = false
        val opened =
            handlePaletteDraftAction(
                actor = actor,
                selectBot = false,
                taskAccess = taskAccess,
                scheduleNavigation = scheduleNavigation,
                privateDraftRecipient = { recipient },
                state = state,
                persistence = persistence,
                canChat = { true },
                openBotDraft = { _, _ -> },
                revealDestinationChat = { revealed = true },
            )
        assertNull(opened)
        assertTrue(revealed)
        assertSame(state.composer, state.current)

        var hint: String? = null
        openPaletteScheduledTasks("missing", null, taskAccess, navigation) { hint = it }
        assertEquals(CHANGED_ROUTE_OWNER, hint)
        hint = null
        openPaletteLibrary("missing", null, taskAccess, navigation) { hint = it }
        assertEquals(CHANGED_ROUTE_OWNER, hint)

        hint = null
        openPaletteScheduledTasks(profile, null, taskAccess, navigation) { hint = it }
        assertNull(hint)
        val schedPage = navigation.workspace as HermesWorkspace.Schedule
        assertEquals(profile, schedPage.sourceProfile)
        assertEquals(actor, schedPage.requestedOwner)

        hint = null
        openPaletteLibrary(profile, null, taskAccess, navigation) { hint = it }
        assertNull(hint)
        val libPage = navigation.workspace as HermesWorkspace.Library
        assertEquals(profile, libPage.profile)
        assertEquals(actor, libPage.requestedOwner)
    }
}
