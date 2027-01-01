package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM behavioral tests driving the extracted `TurnOrchestrator` controllers directly
 * through narrow role-separated ports (`RetirableTurnAccessGuard`, `TurnSettlementPorts`,
 * `TurnConnectPorts`, `TurnDispatchPorts`). Zero `error(...)` stubs (#1743, #1744, #1745, #1746).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TurnOrchestratorTest {
    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetMain() = Dispatchers.resetMain()

    private class FakePolicy {
        var displayAllowed: (String?) -> Boolean = { true }
        var chatAllowed: (String?) -> Boolean = { true }
        var denied: (SessionState) -> Boolean = { false }
        var hidden: (String?, String?) -> Boolean = { _, _ -> false }
        var attachmentHidden: (String?, NativeAttachment) -> Boolean = { _, _ -> false }
        var groupRoom: (SessionState) -> Boolean = { false }
        var activityStarted = true
        var directoryVerified = true
        var grantFor: (String) -> Long? = { 1L }
        var canReceiveChatHook: ((String, Long) -> Boolean)? = null
        var minimal = false
        var primaryBot: String? = "alpha"
        var workspaceOpen = false
        var inChatDestination = true

        fun snapshot(): TurnLivePolicySnapshot =
            TurnLivePolicySnapshot(
                isActivityStarted = { activityStarted },
                primaryBot = primaryBot,
                dashboardAccount = null,
                minimal = minimal,
                canDisplayProfile = { displayAllowed(it) },
                canChat = { chatAllowed(it) },
                isSessionDenied = { denied(it) },
                isSessionHidden = { profile, id -> hidden(profile, id) },
                isAttachmentHidden = { profile, attached -> attachmentHidden(profile, attached) },
                crossesForkBoundary = { false },
                crossesDirectoryForkBoundary = { false },
                isDirectoryVerified = { directoryVerified },
                avatarGrant = { grantFor(it) },
                canReceiveChat = { profile, grant ->
                    canReceiveChatHook?.invoke(profile, grant) ?: (chatAllowed(profile) && grantFor(profile) == grant)
                },
                captureSessionEpoch = { 1L },
                isSessionEpochCurrent = { _, epoch -> epoch == 1L },
                isServerQueueHeld = { false },
                isServerQueueResuming = { false },
                hasVerifiedWritableSource = { true },
                canEditTarget = { true },
                hasGroupRoom = { groupRoom(it) },
                routeEpoch = { 1L },
                isSingleEntryActive = { _, _ -> true },
                isSingleEntryStillSending = { _, _, _, _ -> true },
                mayDispatchRetryTicket = { _, _ -> true },
                isDirectoryArchived = { false },
                isDirectoryDenied = { false },
                isProfileChatUnavailable = { false },
                isAwaitingDirectoryCheck = { false },
                isAwaitingRecovery = { false },
                isHistoryProfileAllowed = { true },
                isStructuredReplyAllowed = { true },
                isReferenceAllowed = { true },
                allowsPhoneLocation = { _, _ -> false },
                matchesPromptSnapshot = { _, _, _, _ -> true },
                isInChatDestination = { inChatDestination },
                isWorkspaceOpen = { workspaceOpen },
            )
    }

    private class FakeSettlementPorts(
        override val state: ChatState,
        override val scope: CoroutineScope,
        override val prefs: SharedPreferences,
        val accountKey: String = "acct-test",
    ) : TurnSettlementPorts {
        var recordCommitCalls = 0
        var captureSubagentsHook: (SessionState, LiveTurn, NativeCompletion?) -> NativeSubagentCursor? = { _, _, _ -> null }
        var lastSuggestionCanShow: (() -> Boolean)? = null
        var unauthorizedCalls = 0
        var persistCalls = 0
        var inspectObservedCalls = 0
        var inspectDetachedCalls = 0
        var inspectObservedResult = true
        var inspectDetachedResult = true
        var evaluateRetryLastHook: (
            (SessionState, LiveTurn, NativeRecoveryAction, RetryLastRequest) -> RetryLastPlan
        )? = null
        var notifyDirectoryHook: (String?) -> Unit = {}
        override val ownerIdentity: () -> String = { accountKey }

        override fun artifactSourceVerified(
            source: ReplyArtifactSource?,
            s: SessionState,
        ): ((ChatMsg) -> ChatMsg)? = null

        override fun searchInvalidationEpoch(storedSessionId: String): Long = 0L

        override fun searchLocalSupersedeEpoch(storedSessionId: String): Long = 0L

        override fun recordCommitArtifacts(
            s: SessionState,
            turn: LiveTurn,
            message: ChatMsg,
            row: Long?,
            searchEntry: DirectorySession?,
            acceptedUser: ChatMsg?,
            notice: ChatMsg?,
            expectedSearchEpoch: Long?,
            expectedLocalSupersedeEpoch: Long?,
        ) {
            recordCommitCalls++
        }

        override fun recordCommitUserOrNoticeSearch(
            searchEntry: DirectorySession,
            acceptedUser: ChatMsg?,
            notice: ChatMsg?,
            expectedSearchEpoch: Long?,
            expectedLocalSupersedeEpoch: Long?,
        ) = Unit

        override fun captureSubagents(
            s: SessionState,
            turn: LiveTurn,
            completion: NativeCompletion?,
        ): NativeSubagentCursor? = captureSubagentsHook(s, turn, completion)

        override fun watchSubagents(
            s: SessionState,
            restart: Boolean,
        ) = Unit

        override fun fetchTitle(s: SessionState) = Unit

        override fun rememberSentPhotos(
            profile: String,
            stored: String,
            uploadSession: String,
            referenceRow: Long,
            checkpoint: NativeCheckpoint,
            pendingText: String,
        ) = Unit

        override fun rememberWorkgroupOriginals(
            s: SessionState,
            reply: ChatMsg,
            originalFiles: List<ComposerAttachment>,
        ) = Unit

        override fun notifyDirectoryChanged(profile: String?) = notifyDirectoryHook(profile)

        override fun completeRewindSubmittedRecovery(
            s: SessionState,
            submissionId: String,
        ) = Unit

        override fun recordTerminalFailure(
            s: SessionState,
            turn: LiveTurn,
            checkpoint: NativeCheckpoint?,
            result: NativeCompletion,
            refusal: Exception?,
            submissionId: String,
            recoveredNotice: String?,
        ) = Unit

        override fun captureTurnResult(
            s: SessionState,
            turn: LiveTurn,
            result: NativeCompletion,
        ) = Unit

        override fun startPromptSuggestions(
            s: SessionState,
            turn: LiveTurn,
            profile: String,
            canShow: () -> Boolean,
        ) {
            lastSuggestionCanShow = canShow
        }

        override fun persistWorkspace(
            sync: Boolean,
            editComposer: ((SharedPreferences.Editor) -> Unit)?,
        ): Boolean {
            persistCalls++
            return true
        }

        override fun clearDraft(
            slot: String,
            expected: PendingDraft,
        ) = Unit

        override fun findSubmissionDraft(
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ): PendingDraft? = null

        override fun clearTransferredDraft(
            original: PendingDraft?,
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ) = Unit

        override fun requestSessionHistory(
            s: SessionState,
            force: Boolean,
        ) = Unit

        override fun stopPhoneWork(
            owner: String,
            stopped: StopRecord,
        ): Boolean = true

        override fun reviewObservedPrompt(
            s: SessionState,
            turn: LiveTurn,
            finish: (NativeCompletion) -> Unit,
            unauthorized: (Int) -> Unit,
        ): Boolean {
            inspectObservedCalls++
            return inspectObservedResult
        }

        override fun reviewDetachedPrompt(
            s: SessionState,
            turn: LiveTurn,
            manual: Boolean,
            persist: () -> Boolean,
            finish: (NativeCompletion) -> Unit,
            unauthorized: (Int) -> Unit,
        ): Boolean {
            inspectDetachedCalls++
            return inspectDetachedResult
        }

        override fun serverQueueSupportsHold(sessionKey: String): Boolean = false

        override fun markServerQueueTemporarilyHeld(sessionKey: String) = Unit

        override fun evaluateRetryLast(
            s: SessionState,
            turn: LiveTurn,
            action: NativeRecoveryAction,
            request: RetryLastRequest,
        ): RetryLastPlan = evaluateRetryLastHook?.invoke(s, turn, action, request) ?: RetryLastPlan.Ignore

        override fun handle401(genAtRequest: Int) {
            unauthorizedCalls++
        }
    }

    private class FakeConnectPorts(
        override val state: ChatState,
        override val scope: CoroutineScope,
        override val prefs: SharedPreferences,
        private val displayAllowed: (String?) -> Boolean,
        override val accountKey: String = "acct-test",
    ) : TurnConnectPorts {
        var clearRevokedCalls = 0
        var gatewayAuth: Long = 10L
        var openCalls = 0
        var persistCalls = 0
        var contractObservedCalls = 0
        var unauthorizedCalls = 0
        var reportRouteFailureCalls = 0
        var recordSubmissionFailureCalls = 0
        var reportRouteFailureHook: ((String, Exception, Boolean, Long) -> Unit)? = null
        var openHook: suspend (String, Long, NativeReplayCursor?) -> NativeGatewayConnection = { _, _, _ ->
            throw ApiException("unexpected open")
        }
        override val ownerIdentity: () -> String = { accountKey }

        override fun gatewayAuthGeneration(profile: String): Long = gatewayAuth

        override suspend fun openGateway(
            profile: String,
            expectedAuthentication: Long,
            reconnect: NativeReplayCursor?,
        ): NativeGatewayConnection {
            openCalls++
            return openHook(profile, expectedAuthentication, reconnect)
        }

        override fun socketRouteEpoch(profile: String): Long = 1L

        override fun checkUserOpening(
            profile: String,
            sessionId: String,
        ) = Unit

        override suspend fun requireAuthorized(profile: String) = Unit

        override fun onContractObserved(
            profile: String,
            contract: NativeChatContract,
        ) {
            contractObservedCalls++
        }

        override fun quarantineForkSession(s: SessionState) = Unit

        override fun sessionAliases(
            profile: String,
            id: String?,
        ): Set<String> = emptySet()

        override fun reanchorArtifactSource(
            existing: ReplyArtifactSource?,
            s: SessionState,
            attached: NativeAttachment,
            requestedId: String?,
            aliases: Set<String>,
        ): ReplyArtifactSource? = existing

        override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? = null

        override fun recordAttachmentSnapshot(
            sessionKey: String,
            attached: NativeAttachment,
            profile: String,
        ) = Unit

        override fun seedSessionParameters(
            sessionKey: String,
            profile: String,
            attached: NativeAttachment,
            firstTurn: FirstTurnModel?,
            firstTurnVerified: Boolean,
        ) = Unit

        override fun searchInvalidationEpoch(storedSessionId: String): Long = 0L

        override fun searchLocalSupersedeEpoch(storedSessionId: String): Long = 0L

        override fun recordLocalSearchAccepted(
            entry: DirectorySession,
            accepted: ChatMsg,
            expectedEpoch: Long?,
            expectedSupersede: Long?,
        ) = Unit

        override fun persistWorkspace(sync: Boolean): Boolean {
            persistCalls++
            return true
        }

        override fun clearTransferredDraft(
            original: PendingDraft?,
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ) = Unit

        override fun observeRelay(
            attached: NativeAttachment,
            profile: String,
        ): RelayWindow? = null

        override fun readAttachment(attachment: ComposerAttachment): ByteArray = ByteArray(0)

        override suspend fun verifyPlacement(
            placement: ProjectPlacement,
            profile: String,
            attached: NativeAttachment,
            check: () -> Unit,
        ) = Unit

        override suspend fun checkReferences(
            selection: ReferenceSelection,
            destination: ReferenceTarget,
            connection: NativeGatewayConnection,
        ) = Unit

        override fun captureSubagents(
            s: SessionState,
            turn: LiveTurn,
        ) = Unit

        override fun markRewindSubmissionAccepted(
            s: SessionState,
            submissionId: String,
            admissionId: String,
        ) = Unit

        override fun requestSessionHistory(
            s: SessionState,
            force: Boolean,
        ) = Unit

        override fun handle401(genAtRequest: Int) {
            unauthorizedCalls++
        }

        override fun reportChatRouteFailure(
            profile: String,
            error: Exception,
            creating: Boolean,
            expectedGrant: Long,
        ) {
            reportRouteFailureCalls++
            reportRouteFailureHook?.invoke(profile, error, creating, expectedGrant)
        }

        override fun recordSubmissionFailure(
            s: SessionState,
            turn: LiveTurn,
            pending: NativeCheckpoint,
            error: Exception,
            safe: Boolean,
            submissionId: String,
        ) {
            recordSubmissionFailureCalls++
        }

        override fun clearRevokedSession(s: SessionState) {
            clearRevokedCalls++
            clearRevokedProfileHistory(listOf(s), awaitingDirectoryCheck = false, coordinator = state.turnExecution) {
                displayAllowed(it)
            }
        }

        override fun mergeResolvedAliasShell(
            s: SessionState,
            same: SessionState,
            cancelDuplicate: (SessionState) -> Unit,
        ): String? = null

        override fun branchPrefs(profile: String?): SharedPreferences = prefs

        override fun launchForkConfirm(work: suspend () -> Unit): Job = scope.launch { work() }
    }

    private class FakeDispatchPorts(
        override val state: ChatState,
        override val scope: CoroutineScope,
        override val prefs: SharedPreferences,
        override val accountKey: String = "acct-test",
    ) : TurnDispatchPorts {
        override val mobileActions: MobileActionChat? = null
        var sendGroupCalls = 0
        var persistNewDraftCalls = 0
        var persistWorkspaceCalls = 0
        var startedForegroundCalls = 0
        var unauthorizedCalls = 0
        var inputHistoryCalls = 0
        val contracts: MutableMap<String, NativeChatContract> = mutableMapOf()
        var preparePhoneHook: suspend (SessionState, String, Boolean, (PhonePromptPreview, String?) -> Unit) -> PreparedPhonePrompt? =
            { _, _, first, _ -> PreparedPhonePrompt(PhonePromptPreview(emptyList(), null), "fp-1", first) }
        var prepareProjectHook: (
            suspend (ProjectOpening, Boolean, FirstTurnModel?, () -> Boolean, (NativeAttachment) -> Boolean) -> PreparedProjectSession
        )? = null

        override fun captureProjectOpeningGuard(opening: ProjectOpening): () -> Boolean = { true }

        override fun persistWorkspace(
            sync: Boolean,
            editComposer: ((SharedPreferences.Editor) -> Unit)?,
        ): Boolean {
            persistWorkspaceCalls++
            return true
        }

        override fun sendGroup(
            s: SessionState,
            text: String,
            files: List<ComposerAttachment>,
            consumeDraft: Boolean,
            finishEdit: (Boolean) -> Unit,
        ): Boolean {
            sendGroupCalls++
            return true
        }

        override fun inputHistoryFor(target: SessionState): ComposerHistory? {
            inputHistoryCalls++
            return null
        }

        override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? = null

        override fun findSubmissionDraft(
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ): PendingDraft? = null

        override fun chatContract(profile: String?): NativeChatContract? = profile?.let(contracts::get)

        override fun setChatContract(
            profile: String,
            contract: NativeChatContract,
        ) {
            contracts[profile] = contract
        }

        override suspend fun preparePhonePrompt(
            session: SessionState,
            profile: String,
            first: Boolean,
            onOrdinary: (PhonePromptPreview, String?) -> Unit,
        ): PreparedPhonePrompt? = preparePhoneHook(session, profile, first, onOrdinary)

        override suspend fun prepareProjectOpening(
            opening: ProjectOpening,
            hasAttachments: Boolean,
            firstTurn: FirstTurnModel?,
            current: () -> Boolean,
            allowed: (NativeAttachment) -> Boolean,
        ): PreparedProjectSession {
            val hook =
                prepareProjectHook
                    ?: throw UnsupportedOperationException("prepareProjectHook not configured")
            return hook(opening, hasAttachments, firstTurn, current, allowed)
        }

        override fun persistNewSessionDraft(
            key: String,
            text: String,
            profile: String?,
            attachments: List<ComposerAttachment>,
            phonePrompt: String,
            phonePromptFingerprint: String?,
            phonePromptFirst: Boolean,
            locationUse: PhoneLocationPrecision?,
            fromQueue: Boolean,
            firstTurn: FirstTurnModel?,
            separateDraft: Boolean,
            onPersisted: (PendingDraft) -> Unit,
            editComposer: (SharedPreferences.Editor) -> Unit,
        ): Boolean {
            persistNewDraftCalls++
            return true
        }

        override fun rememberSentAttachments(
            sessionKey: String,
            attachments: List<ComposerAttachment>,
            profile: String?,
        ) = Unit

        override fun startedForegroundReply(
            s: SessionState,
            turn: LiveTurn,
            restoring: Boolean,
        ) {
            startedForegroundCalls++
        }

        override fun buildSingleQueueAction(
            s: SessionState,
            entry: QueuedPrompt,
        ): LocalQueueAction? {
            val owner = TaskOwner("https://test.invalid", "acct", 1, 1, s.botProfile ?: return null, 1, 1L to 1L)
            return LocalQueueAction(
                target = TaskLocation.capture(owner, s, 1L),
                queue = s.queue,
                operation = LocalQueueOperation.SendOne,
                entry = entry,
                route = 1L,
                server = null,
            )
        }

        override fun handle401(genAtRequest: Int) {
            unauthorizedCalls++
        }
    }

    private class Harness(
        scope: CoroutineScope,
        accountKey: String = "acct-a",
        authGeneration: Int = 1,
    ) {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val state =
            ChatState(ComposerDraftStore(prefs)).apply {
                logged = true
                this.authGeneration = authGeneration
            }
        val policy = FakePolicy()
        val guard = RetirableTurnAccessGuard(state, authGeneration, policy.snapshot())
        val settlement = FakeSettlementPorts(state, scope, prefs, accountKey)
        val connect = FakeConnectPorts(state, scope, prefs, displayAllowed = { guard.canDisplayProfile(it) }, accountKey)
        val dispatch = FakeDispatchPorts(state, scope, prefs, accountKey)
        val orchestrator = TurnOrchestrator(guard, settlement, connect, dispatch)
    }

    @Test
    fun commitTurnUsesSingleCommitLatchAndDropsHiddenSession() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope)
            val session =
                SessionState("s-hidden").apply {
                    botProfile = "alpha"
                    sessionId = "sid-1"
                }
            val turn =
                LiveTurn(createKey = "ck-1").apply {
                    parts += Part.Text("secret")
                    endedStatus = "completed"
                }
            session.live = turn
            session.approvalBusy = "req-1"
            h.policy.hidden = { _, sid -> sid == "sid-1" }

            h.orchestrator.commitTurn(session, turn)
            assertNull(session.live)
            assertNull(session.approvalBusy)
            assertEquals(0, h.settlement.recordCommitCalls)
            assertTrue(h.state.turnExecution.isCommitted(turn))

            // Second commit attempt with the same turn is ignored even if re-attached.
            session.live = turn
            h.policy.hidden = { _, _ -> false }
            h.orchestrator.commitTurn(session, turn)
            assertEquals(0, h.settlement.recordCommitCalls)
            assertSame(turn, session.live)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun finishNativeReleasesClaimWhenGuardThrowsAndAllowsRetry() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope)
            val session =
                SessionState("s-fin").apply {
                    botProfile = "alpha"
                    sessionId = "sid-fin"
                }
            val turn =
                LiveTurn(createKey = "ck-fin").apply {
                    native = NativeTurnStream(NativeCheckpoint())
                }
            session.live = turn
            var shouldThrow = true
            h.settlement.captureSubagentsHook = { _, _, _ ->
                if (shouldThrow) error("boom")
                null
            }

            assertTrue(
                runCatching {
                    h.orchestrator.finishNative(session, turn, NativeCompletion("completed"))
                }.isFailure,
            )
            assertFalse(h.state.turnExecution.isFinished(turn))

            shouldThrow = false
            h.policy.displayAllowed = { false }
            h.orchestrator.finishNative(session, turn, NativeCompletion("completed"))
            assertTrue(h.state.turnExecution.isFinished(turn))
            assertNull(session.live)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopPreSubmissionCancelsOnlyMatchingTurnAndLeavesBotBIntact() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val h = Harness(scope)
                val sA =
                    SessionState("a").apply {
                        botProfile = "alpha"
                        sessionId = "shared-sid"
                        lastCreateKey = "sub-a"
                        nativePending = NativeCheckpoint(maybeAccepted = false)
                    }
                val sB =
                    SessionState("b").apply {
                        botProfile = "beta"
                        sessionId = "shared-sid"
                        lastCreateKey = "sub-b"
                        nativePending = NativeCheckpoint(maybeAccepted = false)
                    }
                h.state.sessions[sA.key] = sA
                h.state.sessions[sB.key] = sB

                val turnA = LiveTurn(createKey = "sub-a").apply { native = NativeTurnStream(sA.nativePending!!) }
                val turnB = LiveTurn(createKey = "sub-b").apply { native = NativeTurnStream(sB.nativePending!!) }
                val jobA = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {}
                val jobB = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {}
                sA.live = turnA
                sB.live = turnB
                requireNotNull(h.state.turnExecution.attachJob(sA, ExecutionKind.TURN, jobA, turn = turnA))
                requireNotNull(h.state.turnExecution.attachJob(sB, ExecutionKind.TURN, jobB, turn = turnB))

                // Mismatched turn leaves Bot A untouched.
                h.orchestrator.stop(sA, LiveTurn(createKey = "wrong"))
                assertTrue(h.state.turnExecution.hasActiveOwner(sA))
                assertSame(turnA, sA.live)

                // Matching pre-submission stop cancels Bot A without touching Bot B.
                h.policy.displayAllowed = { it == "alpha" || it == "beta" }
                h.policy.hidden = { _, _ -> false }
                sA.pendingText = ""
                sA.nativePending = NativeCheckpoint(maybeAccepted = false)
                h.orchestrator.stop(sA, turnA)
                assertTrue(jobA.isCancelled)
                assertFalse(h.state.turnExecution.hasActiveOwner(sA))
                assertTrue(turnA.finished)
                assertEquals("cancelled", turnA.endedStatus)
                assertTrue(h.state.turnExecution.hasActiveOwner(sB))
                assertFalse(jobB.isCancelled)
                assertSame(turnB, sB.live)
                jobB.cancel()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun sendChecksSourcesAccessQueueAndGroupDelegation() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope)
            val session =
                SessionState("s-send").apply {
                    botProfile = "alpha"
                    sessionId = "sid-send"
                }

            val ref =
                ReferenceSelection(
                    target = ReferenceTarget("alpha", "proj", "sid-send"),
                    items = listOf(SessionReference("sid-other", "title")),
                )
            session.saveComposer(ComposerQueue(draftReferences = ref))
            h.orchestrator.send(session, "hi", fromEditor = false)
            assertTrue(session.feedback.hasIssue(SessionIssue.Sources))

            session.saveComposer(ComposerQueue())
            h.policy.chatAllowed = { false }
            h.orchestrator.send(session, "hi", fromEditor = true)
            assertTrue(session.feedback.hasIssue(SessionIssue.Access))

            h.policy.chatAllowed = { true }
            h.policy.groupRoom = { true }
            h.orchestrator.send(session, "hello group", fromEditor = true)
            assertEquals(1, h.dispatch.sendGroupCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun startNativeAndConnectNativeReleasePreflightLeaseOnEarlyReject() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val h = Harness(scope)
                val session =
                    SessionState("s-start").apply {
                        botProfile = "alpha"
                        sessionId = "sid-start"
                    }

                // Early guard failure (blank text) releases preflight lease automatically.
                assertFalse(h.orchestrator.startNative(session, "   ", "k-blank"))
                assertFalse(h.state.turnExecution.hasActiveOwner(session))

                // Concurrent startNative is rejected while preflight lease is held.
                val held = requireNotNull(h.state.turnExecution.tryAcquirePreflight(session))
                assertFalse(h.orchestrator.startNative(session, "hello", "k-dup"))
                held.release()
                assertFalse(h.state.turnExecution.hasActiveOwner(session))

                // connectNative rejects and releases preflight lease when bot cannot chat.
                val lease = requireNotNull(h.state.turnExecution.tryAcquirePreflight(session))
                val turn = LiveTurn(createKey = "k-conn").apply { native = NativeTurnStream(NativeCheckpoint()) }
                h.policy.chatAllowed = { false }
                var outcome: Result<Unit>? = null
                h.orchestrator.connectNative(session, turn, onAdmissionOutcome = { outcome = it }, preflightLease = lease)
                assertNotNull(outcome)
                assertTrue(outcome!!.isFailure)
                assertFalse(lease.isCurrent())
                assertFalse(h.state.turnExecution.hasActiveOwner(session))

                // Invalidated lease is also rejected without altering ownership.
                val stale = requireNotNull(h.state.turnExecution.tryAcquirePreflight(session))
                stale.release()
                h.policy.chatAllowed = { true }
                var staleOutcome: Result<Unit>? = null
                h.orchestrator.connectNative(session, turn, onAdmissionOutcome = { staleOutcome = it }, preflightLease = stale)
                assertTrue(staleOutcome!!.isFailure)
                assertFalse(h.state.turnExecution.hasActiveOwner(session))
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun observeDirectorySessionRevokesWhenDisallowedAndNeverLeaksOpeningFlag() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope)
            val session =
                SessionState("s-obs").apply {
                    botProfile = "alpha"
                    sessionId = "sid-obs"
                    directoryOpening = true
                }

            h.policy.displayAllowed = { false }
            h.orchestrator.observeDirectorySession(session)
            assertEquals(1, h.connect.clearRevokedCalls)
            assertFalse(session.directoryOpening)

            // Null grant aborts early without leaking directoryOpening = true.
            h.policy.displayAllowed = { true }
            h.policy.grantFor = { null }
            h.orchestrator.observeDirectorySession(session)
            assertFalse(session.directoryOpening)
            assertFalse(h.state.turnExecution.hasActiveOwner(session))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun oldOrchestratorAfterRetireOrAccountSwitchVetoesSuspendedWorkWithoutWritingToNewHost(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val enteredPrepare = CompletableDeferred<Unit>()
                val resumePrepare = CompletableDeferred<Unit>()
                try {
                    val hostA = Harness(scopeA, accountKey = "acct-a", authGeneration = 1)
                    val hostB = Harness(scopeB, accountKey = "acct-b", authGeneration = 2)
                    val sessionA =
                        SessionState("s-acct-a").apply {
                            botProfile = "alpha"
                            sessionId = "sid-a"
                        }
                    hostA.state.sessions[sessionA.key] = sessionA
                    hostA.state.currentKey = sessionA.key

                    hostA.dispatch.preparePhoneHook = { _, _, first, _ ->
                        enteredPrepare.complete(Unit)
                        resumePrepare.await()
                        PreparedPhonePrompt(
                            PhonePromptPreview(listOf(PromptPreviewRow(PromptPhase.Every, "stale", "stale")), null),
                            "fp-stale",
                            first,
                        )
                    }

                    val pendingSend =
                        launch(Dispatchers.Default) {
                            try {
                                val started = hostA.orchestrator.startNative(sessionA, "stale draft", "k-stale")
                                assertFalse(started)
                            } catch (error: Throwable) {
                                enteredPrepare.completeExceptionally(error)
                                throw error
                            }
                        }
                    enteredPrepare.await()

                    // Account switch / composition disposal retires A and advances auth generation before A resumes.
                    hostA.orchestrator.retire()
                    hostA.state.authGeneration = 2

                    resumePrepare.complete(Unit)
                    pendingSend.join()

                    assertTrue(hostA.guard.retired)
                    assertFalse(hostA.guard.isLogged)
                    assertFalse(hostA.guard.canChat("alpha"))
                    assertEquals(0, hostA.dispatch.persistNewDraftCalls)
                    assertEquals(0, hostA.dispatch.persistWorkspaceCalls)
                    assertEquals(0, hostA.dispatch.startedForegroundCalls)
                    assertEquals(0, hostA.connect.openCalls)
                    assertEquals(0, hostA.dispatch.unauthorizedCalls)
                    assertEquals(0, hostB.dispatch.persistNewDraftCalls)
                    assertEquals(0, hostB.dispatch.persistWorkspaceCalls)
                    assertEquals(0, hostB.dispatch.startedForegroundCalls)
                    assertEquals(0, hostB.connect.openCalls)
                    assertNull(sessionA.live)
                    assertNull(sessionA.nativePending)
                    assertFalse(hostA.state.turnExecution.hasActiveOwner(sessionA))

                    // Host B remains completely healthy and unaffected.
                    assertTrue(hostB.guard.isLogged)
                    assertTrue(hostB.guard.canChat("alpha"))
                    val sessionB =
                        SessionState("s-acct-b").apply {
                            botProfile = "alpha"
                            sessionId = "sid-b"
                        }
                    hostB.state.sessions[sessionB.key] = sessionB
                    hostB.state.currentKey = sessionB.key
                    assertTrue(hostB.orchestrator.startNative(sessionB, "fresh draft", "k-fresh"))
                    assertEquals(1, hostB.dispatch.startedForegroundCalls)
                    assertEquals(1, hostB.dispatch.persistWorkspaceCalls)
                    hostB.state.turnExecution.invalidateAndCancel(sessionB)
                } finally {
                    resumePrepare.complete(Unit)
                    scopeA.cancel()
                    scopeB.cancel()
                }
            }
        }

    @Test
    fun preparePhonePromptNullReportsChangedSettingsAndAbortsSend() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val h = Harness(scope)
                val session =
                    SessionState("s-prompt-changed").apply {
                        botProfile = "alpha"
                        sessionId = "sid-pc"
                    }
                h.state.sessions[session.key] = session
                h.state.currentKey = session.key
                h.dispatch.preparePhoneHook = { _, _, _, _ -> null }

                assertFalse(h.orchestrator.startNative(session, "hello", "k-pc"))
                assertTrue(session.feedback.hasIssue(SessionIssue.Sending))
                assertEquals(0, h.dispatch.persistWorkspaceCalls)
                assertEquals(0, h.dispatch.startedForegroundCalls)
                assertNull(session.live)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun promptSuggestionsTracksLiveWorkspaceOpenState() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope)
            val session =
                SessionState("s-sugg").apply {
                    botProfile = "alpha"
                    sessionId = "sid-sugg"
                }
            h.state.sessions[session.key] = session
            h.state.currentKey = session.key
            val turn =
                LiveTurn(createKey = "ck-sugg").apply {
                    native = NativeTurnStream(NativeCheckpoint())
                }
            session.live = turn

            h.orchestrator.finishNative(session, turn, NativeCompletion("completed"))
            val canShow = requireNotNull(h.settlement.lastSuggestionCanShow)
            assertTrue(canShow())

            // Opening a branch/workspace must immediately flip canShow() to false without recreating the orchestrator (#1745).
            h.policy.workspaceOpen = true
            assertFalse(canShow())

            h.policy.workspaceOpen = false
            assertTrue(canShow())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun ordinaryDirectoryRefreshAndExternalChannelTogglePreserveInFlightTurn() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope, accountKey = "acct-live", authGeneration = 1)
            val pollingV1 = mutableListOf<String?>()
            val pollingV2 = mutableListOf<String?>()
            var activePolling = pollingV1
            h.settlement.notifyDirectoryHook = { profile -> activePolling += profile }

            val session =
                SessionState("s-inflight").apply {
                    botProfile = "alpha"
                    sessionId = "sid-inflight"
                    lastCreateKey = "sub-1"
                    pendingText = "hello"
                    nativePending = NativeCheckpoint(admissionId = "adm-1", maybeAccepted = true)
                }
            h.state.sessions[session.key] = session
            h.state.currentKey = session.key
            val turn =
                LiveTurn(createKey = "sub-1").apply {
                    parts += Part.Text("reply")
                    native = NativeTurnStream(session.nativePending!!).apply { bind("adm-1", 1) }
                }
            session.live = turn

            // Simulate flipping includeExternalChannels / rebuilding directoryPolling and publishing updated read-only policy.
            activePolling = pollingV2
            h.orchestrator.publishPolicy(h.policy.snapshot())
            assertFalse(h.guard.retired)
            assertTrue(h.guard.isLogged)

            // Delayed normal receipt settles cleanly exactly once through the current polling ref.
            h.orchestrator.finishNative(session, turn, NativeCompletion("completed"))
            h.orchestrator.commitTurn(session, turn)
            h.orchestrator.commitTurn(session, turn)
            assertEquals(1, h.settlement.recordCommitCalls)
            assertEquals(0, pollingV1.size)
            assertEquals(listOf("alpha"), pollingV2)
            assertNull(session.live)
            assertNull(session.nativePending)
            assertFalse(h.state.turnExecution.hasActiveOwner(session))
            assertTrue(h.state.turnExecution.isCommitted(turn))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun retireAloneVetoesDelayedReceiptAndCommitWithoutAuthChange() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val hRetire = Harness(scope, accountKey = "acct-old", authGeneration = 1)
            val retiredPolling = mutableListOf<String?>()
            hRetire.settlement.notifyDirectoryHook = { profile -> retiredPolling += profile }
            val sOld =
                SessionState("s-old").apply {
                    botProfile = "alpha"
                    sessionId = "sid-old"
                    lastCreateKey = "sub-old"
                    pendingText = "hi"
                    nativePending = NativeCheckpoint(admissionId = "adm-old", maybeAccepted = true)
                }
            hRetire.state.sessions[sOld.key] = sOld
            hRetire.state.currentKey = sOld.key
            val turnOld =
                LiveTurn(createKey = "sub-old").apply {
                    parts += Part.Text("stale")
                    native = NativeTurnStream(sOld.nativePending!!).apply { bind("adm-old", 1) }
                }
            sOld.live = turnOld

            // Retire ONLY — authGeneration remains unchanged.
            hRetire.orchestrator.retire()
            hRetire.orchestrator.finishNative(sOld, turnOld, NativeCompletion("completed"))
            hRetire.orchestrator.commitTurn(sOld, turnOld)
            assertEquals(1, hRetire.state.authGeneration)
            assertEquals(0, hRetire.settlement.recordCommitCalls)
            assertEquals(0, hRetire.settlement.persistCalls)
            assertTrue(retiredPolling.isEmpty())
            assertFalse(hRetire.state.turnExecution.isCommitted(turnOld))
            assertTrue(hRetire.guard.isMinimalMode)
            assertTrue(hRetire.guard.isWorkspaceOpen())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun authGenerationAdvanceAloneVetoesDelayedReceiptAndCommitWithoutRetire() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val hAuth = Harness(scope, accountKey = "acct-auth", authGeneration = 1)
            val authPolling = mutableListOf<String?>()
            hAuth.settlement.notifyDirectoryHook = { profile -> authPolling += profile }
            val sOld =
                SessionState("s-auth-old").apply {
                    botProfile = "alpha"
                    sessionId = "sid-auth-old"
                    lastCreateKey = "sub-auth-old"
                    pendingText = "hi"
                    nativePending = NativeCheckpoint(admissionId = "adm-auth", maybeAccepted = true)
                }
            hAuth.state.sessions[sOld.key] = sOld
            hAuth.state.currentKey = sOld.key
            val turnOld =
                LiveTurn(createKey = "sub-auth-old").apply {
                    parts += Part.Text("stale")
                    native = NativeTurnStream(sOld.nativePending!!).apply { bind("adm-auth", 1) }
                }
            sOld.live = turnOld

            // Advance authGeneration ONLY — retire() has NOT been called yet.
            hAuth.state.authGeneration = 2
            assertFalse(hAuth.guard.retired)
            assertFalse(hAuth.guard.isLogged)
            hAuth.orchestrator.finishNative(sOld, turnOld, NativeCompletion("completed"))
            hAuth.orchestrator.commitTurn(sOld, turnOld)
            assertEquals(0, hAuth.settlement.recordCommitCalls)
            assertEquals(0, hAuth.settlement.persistCalls)
            assertTrue(authPolling.isEmpty())
            assertFalse(hAuth.state.turnExecution.isCommitted(turnOld))
            assertTrue(hAuth.guard.isMinimalMode)
            assertTrue(hAuth.guard.isWorkspaceOpen())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun submitRewoundTurnThrowsWhenRetiredInsteadOfReturningSilently() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val h = Harness(scope)
                val session =
                    SessionState("s-rewind-retired").apply {
                        botProfile = "alpha"
                        sessionId = "sid-rw"
                    }
                h.orchestrator.retire()
                val outcome =
                    runCatching {
                        h.orchestrator.submitRewoundTurn(session, "sub-rw", "draft", emptyList(), null)
                    }
                assertTrue(outcome.isFailure)
                assertTrue(outcome.exceptionOrNull() is IllegalStateException)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun routeFailure404MarkingBotUnavailableStillShowsBeforeAdmissionNoticeAndKeepsDraft(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val store =
                    BotProfileStore(
                        client = BotProfileClient { _, _, _ -> error("Unexpected RPC") },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    store.refreshDirectory()
                    val grant0 = requireNotNull(store.avatarGrant("alpha"))
                    val h = Harness(scope)
                    h.policy.grantFor = { store.avatarGrant(it) }
                    h.policy.chatAllowed = { store.canStartChat(it) }
                    h.policy.canReceiveChatHook = { p, g -> store.canReceiveChat(p, g) }
                    h.policy.displayAllowed = {
                        canDisplayBotProfile(it, store.directory, store.directoryVerified, store.directoryDenied)
                    }
                    h.connect.reportRouteFailureHook = { p, e, c, g ->
                        store.reportChatRouteFailure(p, e, creating = c, expectedGrant = g)
                    }
                    h.connect.openHook = { _, _, _ -> throw ApiException("not found", httpCode = 404) }

                    val pending = NativeCheckpoint(maybeAccepted = false)
                    val session =
                        SessionState("s-404-before").apply {
                            botProfile = "alpha"
                            sessionId = "sid-404-before"
                            pendingText = "important draft"
                            lastCreateKey = "sub-404-before"
                            nativePending = pending
                        }
                    val native = NativeTurnStream(pending)
                    val turn = LiveTurn(createKey = "sub-404-before").apply { this.native = native }
                    session.live = turn
                    h.state.sessions[session.key] = session

                    val outcome = CompletableDeferred<Result<Unit>>()
                    h.orchestrator.connectNative(session, turn, onAdmissionOutcome = { outcome.complete(it) })
                    val result = outcome.await()
                    session.runJob?.join()

                    assertTrue(result.isFailure)
                    assertTrue("alpha" in store.chatUnavailable)
                    assertFalse(store.canReceiveChat("alpha", grant0))
                    assertEquals(1, h.connect.openCalls)
                    assertEquals(1, h.connect.reportRouteFailureCalls)
                    assertEquals(1, h.connect.recordSubmissionFailureCalls)
                    assertEquals("发送中断。原稿已保留。", native.notice)
                    assertEquals(NativeRecoveryAction.BeforeAdmission, native.recoveryAction)
                    assertEquals("important draft", session.pendingText)
                } finally {
                    scope.cancel()
                    store.close()
                }
            }
        }

    @Test
    fun routeFailure404AfterMaybeAcceptedShowsReconnectOnlyWithoutAutoResend(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val store =
                    BotProfileStore(
                        client = BotProfileClient { _, _, _ -> error("Unexpected RPC") },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    store.refreshDirectory()
                    val grant0 = requireNotNull(store.avatarGrant("alpha"))
                    val h = Harness(scope)
                    h.policy.grantFor = { store.avatarGrant(it) }
                    h.policy.chatAllowed = { store.canStartChat(it) }
                    h.policy.canReceiveChatHook = { p, g -> store.canReceiveChat(p, g) }
                    h.policy.displayAllowed = {
                        canDisplayBotProfile(it, store.directory, store.directoryVerified, store.directoryDenied)
                    }
                    h.connect.reportRouteFailureHook = { p, e, c, g ->
                        store.reportChatRouteFailure(p, e, creating = c, expectedGrant = g)
                    }
                    h.connect.openHook = { _, _, _ -> throw ApiException("not found", httpCode = 404) }

                    val pending = NativeCheckpoint("0123456789abcdef0123456789abcdef", 1L, "", maybeAccepted = true)
                    val session =
                        SessionState("s-404-maybe").apply {
                            botProfile = "alpha"
                            sessionId = "sid-404-maybe"
                            pendingText = "maybe sent draft"
                            lastCreateKey = "sub-404-maybe"
                            nativePending = pending
                        }
                    val native = NativeTurnStream(pending)
                    val turn = LiveTurn(createKey = "sub-404-maybe").apply { this.native = native }
                    session.live = turn
                    h.state.sessions[session.key] = session

                    val outcome = CompletableDeferred<Result<Unit>>()
                    h.orchestrator.connectNative(session, turn, onAdmissionOutcome = { outcome.complete(it) })
                    val result = outcome.await()
                    session.runJob?.join()

                    assertTrue(result.isFailure)
                    assertTrue((result.exceptionOrNull() as? ApiException)?.maybeAccepted == true)
                    assertTrue("alpha" in store.chatUnavailable)
                    assertFalse(store.canReceiveChat("alpha", grant0))
                    assertEquals(1, h.connect.openCalls)
                    assertEquals(1, h.connect.reportRouteFailureCalls)
                    assertEquals(0, h.connect.recordSubmissionFailureCalls)
                    assertEquals("还不确定消息是否送达", native.notice)
                    assertEquals(NativeRecoveryAction.Reconnect, native.recoveryAction)
                    assertEquals("maybe sent draft", session.pendingText)
                    assertTrue(session.nativePending?.maybeAccepted == true)
                } finally {
                    scope.cancel()
                    store.close()
                }
            }
        }

    @Test
    fun accountSwitchOrRevokeDuringConnectFailureVetoesAllLocalNoticeAndFailureWrites(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                suspend fun assertVetoed(
                    maybeAccepted: Boolean,
                    mutate: suspend (Harness, BotProfileStore, MutableSet<String>) -> Unit,
                ) {
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val roster = linkedSetOf("alpha", "beta")
                    val store =
                        BotProfileStore(
                            client = BotProfileClient { _, _, _ -> error("Unexpected RPC") },
                            loadDirectory = { NativeProfileDirectory(roster.first(), roster.toList()) },
                            dispatcher = Dispatchers.Unconfined,
                        )
                    try {
                        store.refreshDirectory()
                        val h = Harness(scope)
                        h.policy.grantFor = { store.avatarGrant(it) }
                        h.policy.chatAllowed = { store.canStartChat(it) }
                        h.policy.canReceiveChatHook = { p, g -> store.canReceiveChat(p, g) }
                        h.policy.displayAllowed = {
                            canDisplayBotProfile(it, store.directory, store.directoryVerified, store.directoryDenied)
                        }
                        h.connect.reportRouteFailureHook = { p, e, c, g ->
                            store.reportChatRouteFailure(p, e, creating = c, expectedGrant = g)
                        }
                        var mutationApplied = false
                        h.connect.openHook = { _, _, _ ->
                            mutate(h, store, roster)
                            mutationApplied = true
                            throw ApiException("not found", httpCode = 404)
                        }

                        val pending =
                            if (maybeAccepted) {
                                NativeCheckpoint("0123456789abcdef0123456789abcdef", 1L, "", maybeAccepted = true)
                            } else {
                                NativeCheckpoint(maybeAccepted = false)
                            }
                        val session =
                            SessionState("s-veto-$maybeAccepted").apply {
                                botProfile = "alpha"
                                sessionId = "sid-veto-$maybeAccepted"
                                pendingText = "draft-veto"
                                lastCreateKey = "sub-veto"
                                nativePending = pending
                            }
                        val native = NativeTurnStream(pending)
                        val turn = LiveTurn(createKey = "sub-veto").apply { this.native = native }
                        session.live = turn
                        h.state.sessions[session.key] = session

                        val outcome = CompletableDeferred<Result<Unit>>()
                        h.orchestrator.connectNative(session, turn, onAdmissionOutcome = { outcome.complete(it) })
                        outcome.await()
                        session.runJob?.join()

                        assertEquals(1, h.connect.openCalls)
                        assertTrue(mutationApplied)
                        assertFalse("alpha" in store.chatUnavailable)
                        assertEquals(0, h.connect.reportRouteFailureCalls)
                        assertEquals(0, h.connect.recordSubmissionFailureCalls)
                        assertNull(native.notice)
                        assertNull(native.recoveryAction)
                        assertEquals("draft-veto", session.pendingText)
                    } finally {
                        scope.cancel()
                        store.close()
                    }
                }

                // All 6 (retire+authAdvance, revoke, revoke+regrant) x (BeforeAdmission, maybeAccepted) combinations.
                assertVetoed(maybeAccepted = false) { h, _, _ ->
                    h.orchestrator.retire()
                    h.state.authGeneration = 2
                }
                assertVetoed(maybeAccepted = true) { h, _, _ ->
                    h.orchestrator.retire()
                    h.state.authGeneration = 2
                }
                assertVetoed(maybeAccepted = false) { _, store, roster ->
                    roster.remove("alpha")
                    store.refreshDirectory()
                }
                assertVetoed(maybeAccepted = true) { _, store, roster ->
                    roster.remove("alpha")
                    store.refreshDirectory()
                }
                assertVetoed(maybeAccepted = false) { _, store, roster ->
                    roster.remove("alpha")
                    store.refreshDirectory()
                    roster.add("alpha")
                    store.refreshDirectory()
                }
                assertVetoed(maybeAccepted = true) { _, store, roster ->
                    roster.remove("alpha")
                    store.refreshDirectory()
                    roster.add("alpha")
                    store.refreshDirectory()
                }
            }
        }

    @Test
    fun refreshUnavailableRouteBeforeAdmissionClearsRouteWithFeedbackWithoutAutoResend(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val store =
                    BotProfileStore(
                        client = BotProfileClient { _, _, _ -> error("Unexpected RPC") },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    store.refreshDirectory()
                    val grant0 = requireNotNull(store.avatarGrant("alpha"))
                    store.reportChatRouteFailure("alpha", ApiException("not found", httpCode = 404), expectedGrant = grant0)
                    assertTrue("alpha" in store.chatUnavailable)

                    val native = NativeTurnStream(NativeCheckpoint(maybeAccepted = false))
                    native.notice = "发送中断。原稿已保留。"
                    native.recoveryAction = NativeRecoveryAction.BeforeAdmission
                    var refreshed = 0
                    var inspected = 0
                    var unauthorized = 0

                    val outcome =
                        refreshUnavailableRouteForTurn(
                            profile = "alpha",
                            native = native,
                            recoveryAction = NativeRecoveryAction.BeforeAdmission,
                            stillOwns = { store.avatarGrant("alpha") == grant0 },
                            refreshProfile = {
                                refreshed++
                                store.refreshDirectory()
                            },
                            clearUnavailable = { store.retryChat(it) },
                            onInspect = {
                                inspected++
                                true
                            },
                            onUnauthorized = { unauthorized++ },
                            formatError = { it.message ?: "error" },
                        )

                    assertEquals(UnavailableRouteRefreshResult.RefreshedBeforeAdmission, outcome)
                    assertEquals(1, refreshed)
                    assertEquals(0, inspected)
                    assertEquals(0, unauthorized)
                    assertFalse("alpha" in store.chatUnavailable)
                    assertTrue(store.canReceiveChat("alpha", grant0))
                    assertEquals("已刷新连接状态，未自动重发。请确认后手动重试。", native.notice)
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun refreshUnavailableRouteReconnectClearsRouteAndInspectsOnly(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val store =
                    BotProfileStore(
                        client = BotProfileClient { _, _, _ -> error("Unexpected RPC") },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    store.refreshDirectory()
                    val grant0 = requireNotNull(store.avatarGrant("alpha"))
                    store.reportChatRouteFailure("alpha", ApiException("not found", httpCode = 404), expectedGrant = grant0)

                    val nativeOk =
                        NativeTurnStream(NativeCheckpoint("0123456789abcdef0123456789abcdef", 1L, "", maybeAccepted = true))
                    var inspected = 0
                    val resultOk =
                        refreshUnavailableRouteForTurn(
                            profile = "alpha",
                            native = nativeOk,
                            recoveryAction = NativeRecoveryAction.Reconnect,
                            stillOwns = { store.avatarGrant("alpha") == grant0 },
                            refreshProfile = { store.refreshDirectory() },
                            clearUnavailable = { store.retryChat(it) },
                            onInspect = {
                                inspected++
                                true
                            },
                            onUnauthorized = {},
                            formatError = { it.message ?: "error" },
                        )
                    assertEquals(UnavailableRouteRefreshResult.InspectStarted, resultOk)
                    assertEquals(1, inspected)
                    assertFalse("alpha" in store.chatUnavailable)
                    assertEquals("已刷新连接状态，正在核对原消息…", nativeOk.notice)

                    // Fallback message when onInspect returns false.
                    store.reportChatRouteFailure("alpha", ApiException("not found", httpCode = 405), expectedGrant = grant0)
                    val nativeFallback =
                        NativeTurnStream(NativeCheckpoint("0123456789abcdef0123456789abcdef", 1L, "", maybeAccepted = true))
                    val resultFallback =
                        refreshUnavailableRouteForTurn(
                            profile = "alpha",
                            native = nativeFallback,
                            recoveryAction = NativeRecoveryAction.Reconnect,
                            stillOwns = { store.avatarGrant("alpha") == grant0 },
                            refreshProfile = { store.refreshDirectory() },
                            clearUnavailable = { store.retryChat(it) },
                            onInspect = { false },
                            onUnauthorized = {},
                            formatError = { it.message ?: "error" },
                        )
                    assertEquals(UnavailableRouteRefreshResult.InspectUnavailable, resultFallback)
                    assertFalse("alpha" in store.chatUnavailable)
                    assertEquals("已刷新连接状态，暂无法核对原消息。请点击「核对结果」或查看原会话。", nativeFallback.notice)
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun refreshUnavailableRouteFailureKeepsUnavailableAndShowsExplicitError(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val store =
                    BotProfileStore(
                        client = BotProfileClient { _, _, _ -> error("Unexpected RPC") },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    store.refreshDirectory()
                    val grant0 = requireNotNull(store.avatarGrant("alpha"))
                    store.reportChatRouteFailure("alpha", ApiException("not found", httpCode = 404), expectedGrant = grant0)

                    val nativeNet = NativeTurnStream(NativeCheckpoint(maybeAccepted = false))
                    var inspected = 0
                    var unauthorized = 0
                    val netResult =
                        refreshUnavailableRouteForTurn(
                            profile = "alpha",
                            native = nativeNet,
                            recoveryAction = NativeRecoveryAction.Reconnect,
                            stillOwns = { store.avatarGrant("alpha") == grant0 },
                            refreshProfile = { throw ApiException("服务器暂时不可用", httpCode = 503) },
                            clearUnavailable = { store.retryChat(it) },
                            onInspect = {
                                inspected++
                                true
                            },
                            onUnauthorized = { unauthorized++ },
                            formatError = { it.message ?: "error" },
                        )
                    assertEquals(UnavailableRouteRefreshResult.Failed, netResult)
                    assertTrue("alpha" in store.chatUnavailable)
                    assertEquals(0, inspected)
                    assertEquals(0, unauthorized)
                    assertEquals("刷新失败：服务器暂时不可用。原稿已保留。", nativeNet.notice)

                    // HTTP 401 delegates to onUnauthorized without clearing unavailable.
                    val native401 = NativeTurnStream(NativeCheckpoint(maybeAccepted = false))
                    native401.notice = "原提示"
                    val unauthResult =
                        refreshUnavailableRouteForTurn(
                            profile = "alpha",
                            native = native401,
                            recoveryAction = NativeRecoveryAction.BeforeAdmission,
                            stillOwns = { store.avatarGrant("alpha") == grant0 },
                            refreshProfile = { throw ApiException("登录已失效", httpCode = 401) },
                            clearUnavailable = { store.retryChat(it) },
                            onInspect = {
                                inspected++
                                true
                            },
                            onUnauthorized = { unauthorized++ },
                            formatError = { it.message ?: "error" },
                        )
                    assertEquals(UnavailableRouteRefreshResult.Unauthorized, unauthResult)
                    assertTrue("alpha" in store.chatUnavailable)
                    assertEquals(0, inspected)
                    assertEquals(1, unauthorized)
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun refreshUnavailableRouteAfterAccountSwitchOrRevokeVetoesClearAndNotice(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val roster = linkedSetOf("alpha", "beta")
                val store =
                    BotProfileStore(
                        client = BotProfileClient { _, _, _ -> error("Unexpected RPC") },
                        loadDirectory = { NativeProfileDirectory(roster.first(), roster.toList()) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    store.refreshDirectory()
                    val grant0 = requireNotNull(store.avatarGrant("alpha"))
                    store.reportChatRouteFailure("alpha", ApiException("not found", httpCode = 404), expectedGrant = grant0)

                    // Case 1: Stale button clicked after account switch.
                    val nativeStale = NativeTurnStream(NativeCheckpoint(maybeAccepted = false))
                    nativeStale.notice = "keep"
                    var refreshCalls = 0
                    var clearCalls = 0
                    var inspectCalls = 0
                    val staleResult =
                        refreshUnavailableRouteForTurn(
                            profile = "alpha",
                            native = nativeStale,
                            recoveryAction = NativeRecoveryAction.Reconnect,
                            stillOwns = { false },
                            refreshProfile = { refreshCalls++ },
                            clearUnavailable = { clearCalls++ },
                            onInspect = {
                                inspectCalls++
                                true
                            },
                            onUnauthorized = {},
                            formatError = { it.message ?: "error" },
                        )
                    assertEquals(UnavailableRouteRefreshResult.Ignored, staleResult)
                    assertEquals(0, refreshCalls)
                    assertEquals(0, clearCalls)
                    assertEquals(0, inspectCalls)
                    assertTrue("alpha" in store.chatUnavailable)
                    assertEquals("keep", nativeStale.notice)

                    // Case 2: Revoke and re-grant while refreshProfile is suspended -> vetoes clear & inspect.
                    val entered = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val midResult = CompletableDeferred<UnavailableRouteRefreshResult>()
                    val nativeMid = NativeTurnStream(NativeCheckpoint(maybeAccepted = false))
                    val job =
                        launch(Dispatchers.Default) {
                            try {
                                midResult.complete(
                                    refreshUnavailableRouteForTurn(
                                        profile = "alpha",
                                        native = nativeMid,
                                        recoveryAction = NativeRecoveryAction.Reconnect,
                                        stillOwns = { store.avatarGrant("alpha") == grant0 },
                                        refreshProfile = {
                                            refreshCalls++
                                            entered.complete(Unit)
                                            release.await()
                                        },
                                        clearUnavailable = {
                                            clearCalls++
                                            store.retryChat(it)
                                        },
                                        onInspect = {
                                            inspectCalls++
                                            true
                                        },
                                        onUnauthorized = {},
                                        formatError = { it.message ?: "error" },
                                    ),
                                )
                            } catch (error: Throwable) {
                                entered.completeExceptionally(error)
                                throw error
                            }
                        }
                    try {
                        entered.await()
                        roster.remove("alpha")
                        store.refreshDirectory()
                        roster.add("alpha")
                        store.refreshDirectory()
                        assertTrue(requireNotNull(store.avatarGrant("alpha")) > grant0)
                    } finally {
                        release.complete(Unit)
                    }
                    job.join()

                    assertEquals(UnavailableRouteRefreshResult.Ignored, midResult.await())
                    assertEquals(1, refreshCalls)
                    assertEquals(0, clearCalls)
                    assertEquals(0, inspectCalls)
                    assertEquals("正在刷新 Bot 状态…", nativeMid.notice)
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun refreshUnavailableRouteCancellationRestoresPreviousNoticeWithoutTextComparison(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val native = NativeTurnStream(NativeCheckpoint(maybeAccepted = false))
                native.notice = "custom-original-notice"
                val entered = CompletableDeferred<Unit>()
                val job =
                    launch(Dispatchers.Default) {
                        try {
                            refreshUnavailableRouteForTurn(
                                profile = "alpha",
                                native = native,
                                recoveryAction = NativeRecoveryAction.BeforeAdmission,
                                stillOwns = { true },
                                refreshProfile = {
                                    // Simulate external localized notice update before cancellation happens.
                                    native.notice = "localized-progress"
                                    entered.complete(Unit)
                                    CompletableDeferred<Unit>().await()
                                },
                                clearUnavailable = { error("must not clear on cancel") },
                                onInspect = { error("must not inspect on cancel") },
                                onUnauthorized = { error("must not sign out on cancel") },
                                formatError = { it.message ?: "error" },
                            )
                        } catch (error: Throwable) {
                            entered.completeExceptionally(error)
                            throw error
                        }
                    }
                entered.await()
                job.cancel()
                job.join()
                assertEquals("custom-original-notice", native.notice)
            }
        }

    @Test
    fun reloadDescribePermissionDeniedAnd503PreserveChatUnavailableAndEndWait(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                // Subcase 1: profiles.describe returns 403 while roster still lists alpha.
                val store403 =
                    BotProfileStore(
                        client =
                            BotProfileClient { _, method, _ ->
                                when (method) {
                                    "profiles.list" ->
                                        JSONObject().put("profiles", JSONArray().put(JSONObject().put("name", "alpha")))
                                    else -> throw ApiException("forbidden", httpCode = 403)
                                }
                            },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    store403.refreshDirectory()
                    val grant0 = requireNotNull(store403.avatarGrant("alpha"))
                    store403.reportChatRouteFailure("alpha", ApiException("not found", httpCode = 404), expectedGrant = grant0)
                    assertTrue("alpha" in store403.chatUnavailable)

                    val native = NativeTurnStream(NativeCheckpoint(maybeAccepted = false))
                    var clearCalls = 0
                    var inspectCalls = 0
                    val result =
                        refreshUnavailableRouteForTurn(
                            profile = "alpha",
                            native = native,
                            recoveryAction = NativeRecoveryAction.BeforeAdmission,
                            stillOwns = { store403.avatarGrant("alpha") == grant0 },
                            isPermissionDeniedSince = { store403.wasPermissionDeniedSince("alpha", grant0) },
                            refreshProfile = { store403.reload(it) },
                            clearUnavailable = {
                                clearCalls++
                                store403.retryChat(it)
                            },
                            onInspect = {
                                inspectCalls++
                                true
                            },
                            onUnauthorized = { error("403 must not sign out") },
                            formatError = { it.message ?: "error" },
                        )

                    assertEquals(UnavailableRouteRefreshResult.Failed, result)
                    assertEquals(0, clearCalls)
                    assertEquals(0, inspectCalls)
                    assertTrue("alpha" in store403.chatUnavailable)
                    assertTrue(store403.wasPermissionDeniedSince("alpha", grant0))
                    assertEquals("无法读取此 Bot 资料，原路由状态与草稿已保留。", native.notice)
                } finally {
                    store403.close()
                }

                // Subcase 2: profiles.describe returns 503 while roster still lists alpha -> must NOT falsely clear 404.
                val store503 =
                    BotProfileStore(
                        client =
                            BotProfileClient { _, method, _ ->
                                when (method) {
                                    "profiles.list" ->
                                        JSONObject().put("profiles", JSONArray().put(JSONObject().put("name", "alpha")))
                                    else -> throw ApiException("service unavailable", httpCode = 503)
                                }
                            },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    store503.refreshDirectory()
                    val grant0 = requireNotNull(store503.avatarGrant("alpha"))
                    store503.reportChatRouteFailure("alpha", ApiException("not found", httpCode = 404), expectedGrant = grant0)

                    val native = NativeTurnStream(NativeCheckpoint(maybeAccepted = false))
                    var clearCalls = 0
                    val result =
                        refreshUnavailableRouteForTurn(
                            profile = "alpha",
                            native = native,
                            recoveryAction = NativeRecoveryAction.BeforeAdmission,
                            stillOwns = { store503.avatarGrant("alpha") == grant0 },
                            isPermissionDeniedSince = { store503.wasPermissionDeniedSince("alpha", grant0) },
                            refreshProfile = { store503.reload(it) },
                            clearUnavailable = {
                                clearCalls++
                                store503.retryChat(it)
                            },
                            onInspect = { true },
                            onUnauthorized = { error("503 must not sign out") },
                            formatError = { it.message ?: "error" },
                        )

                    assertEquals(UnavailableRouteRefreshResult.Failed, result)
                    assertEquals(0, clearCalls)
                    assertTrue("alpha" in store503.chatUnavailable)
                    assertFalse(store503.wasPermissionDeniedSince("alpha", grant0))
                    assertEquals("刷新失败：网络或服务器暂不可用，请稍后重试。原稿已保留。", native.notice)
                } finally {
                    store503.close()
                }

                // Subcase 3: alpha NOT in chatUnavailable; profiles.describe 403 must NOT broaden into a global chat ban.
                val storeOnlyProfile403 =
                    BotProfileStore(
                        client =
                            BotProfileClient { _, method, _ ->
                                when (method) {
                                    "profiles.list" ->
                                        JSONObject().put("profiles", JSONArray().put(JSONObject().put("name", "alpha")))
                                    else -> throw ApiException("forbidden", httpCode = 403)
                                }
                            },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    storeOnlyProfile403.refreshDirectory()
                    val grant0 = requireNotNull(storeOnlyProfile403.avatarGrant("alpha"))
                    assertFalse("alpha" in storeOnlyProfile403.chatUnavailable)
                    assertTrue(runCatching { storeOnlyProfile403.reload("alpha") }.isFailure)
                    assertFalse("alpha" in storeOnlyProfile403.chatUnavailable)
                    assertTrue(storeOnlyProfile403.wasPermissionDeniedSince("alpha", grant0))
                } finally {
                    storeOnlyProfile403.close()
                }

                // Subcase 4: NativeGatewayRpcException(4003) on Reconnect preserves chatUnavailable and ends wait.
                val store4003 =
                    BotProfileStore(
                        client =
                            BotProfileClient { _, method, _ ->
                                when (method) {
                                    "profiles.list" ->
                                        JSONObject().put("profiles", JSONArray().put(JSONObject().put("name", "alpha")))
                                    else -> throw NativeGatewayRpcException(code = 4003, reason = "permission_denied")
                                }
                            },
                        loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    store4003.refreshDirectory()
                    val grant0 = requireNotNull(store4003.avatarGrant("alpha"))
                    store4003.reportChatRouteFailure("alpha", ApiException("not found", httpCode = 404), expectedGrant = grant0)
                    val native = NativeTurnStream(NativeCheckpoint("0123456789abcdef0123456789abcdef", 1L, "", maybeAccepted = true))
                    var clearCalls = 0
                    var inspectCalls = 0
                    val result =
                        refreshUnavailableRouteForTurn(
                            profile = "alpha",
                            native = native,
                            recoveryAction = NativeRecoveryAction.Reconnect,
                            stillOwns = { store4003.avatarGrant("alpha") == grant0 },
                            isPermissionDeniedSince = { store4003.wasPermissionDeniedSince("alpha", grant0) },
                            refreshProfile = { store4003.reload(it) },
                            clearUnavailable = {
                                clearCalls++
                                store4003.retryChat(it)
                            },
                            onInspect = {
                                inspectCalls++
                                true
                            },
                            onUnauthorized = { error("4003 must not sign out") },
                            formatError = { it.message ?: "error" },
                        )
                    assertEquals(UnavailableRouteRefreshResult.Failed, result)
                    assertEquals(0, clearCalls)
                    assertEquals(0, inspectCalls)
                    assertTrue("alpha" in store4003.chatUnavailable)
                    assertTrue(store4003.wasPermissionDeniedSince("alpha", grant0))
                    assertEquals("无法读取此 Bot 资料，原路由状态与草稿已保留。", native.notice)
                } finally {
                    store4003.close()
                }
            }
        }

    @Test
    fun retryLastUnacceptedWithChangedPhonePromptPreservesDraftAndCancelsArmedRetry() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope)
            val attachment = ComposerAttachment("att-1", "report.pdf", "application/pdf", 128L)
            val reference =
                ReferenceSelection(
                    target = ReferenceTarget(profile = "alpha", project = "proj-1", session = "sid-prompt"),
                    items = listOf(SessionReference(id = "sid-ref-1", title = "Prior note")),
                )
            val queued =
                QueuedPrompt(
                    id = "q-1",
                    text = "queued follow-up",
                    attachments = listOf(attachment),
                    references = reference,
                )
            val pending =
                NativeCheckpoint(
                    epoch = "ep-1",
                    firstSequence = 1L,
                    admissionId = "",
                    maybeAccepted = false,
                    attachments = listOf(attachment),
                    references = reference,
                    phonePrompt = "original phone context",
                    phonePromptFingerprint = "fp-original",
                    phonePromptFirst = true,
                )
            val session =
                SessionState("s-prompt-drift").apply {
                    botProfile = "alpha"
                    sessionId = "sid-prompt"
                    pendingText = "original message"
                    lastCreateKey = "sub-prompt"
                    saveComposer(
                        ComposerQueue(entries = listOf(queued), draftReferences = reference),
                        "unsent draft",
                        listOf(attachment),
                    )
                    nativePending = pending
                }
            val native = NativeTurnStream(pending).apply { recoveryAction = NativeRecoveryAction.BeforeAdmission }
            val turn = LiveTurn(createKey = "sub-prompt").apply { this.native = native }
            session.live = turn
            h.state.sessions[session.key] = session
            h.state.currentKey = session.key

            var cancelCalls = 0
            h.settlement.evaluateRetryLastHook = { s, t, action, request ->
                evaluateRetryLastPlan(
                    session = s,
                    turn = t,
                    currentSession = h.state.current,
                    action = action,
                    request = request,
                    isActionable = true,
                    maySubmit = true,
                    matchesPromptSnapshot = { _, _, _, _ -> false },
                    hasActiveArmedRetry = { true },
                    cancelArmedRetryAndDismiss = { cancelCalls++ },
                )
            }

            val dispatched =
                h.orchestrator.retryLast(
                    session,
                    RetryLastRequest.confirmReplay(turn, native, NativeRecoveryAction.BeforeAdmission),
                )

            assertFalse(dispatched)
            assertEquals(1, cancelCalls)
            assertEquals(0, h.connect.openCalls)
            assertEquals(0, h.settlement.inspectDetachedCalls)
            assertEquals("手机附加说明或自定义块设置已变更，原稿、附件与引用已保留，请核对后重新发送。", session.queueNotice)
            assertEquals("unsent draft", session.input)
            assertEquals("original message", session.pendingText)
            assertEquals(listOf(attachment), session.draftAttachments)
            assertEquals(listOf(queued), session.queue.entries)
            assertEquals(reference, session.queue.draftReferences)
            assertEquals(
                reference,
                session.queue.entries
                    .single()
                    .references,
            )
            assertSame(pending, session.nativePending)
            assertEquals(reference, session.nativePending?.references)
            assertEquals(listOf(attachment), session.nativePending?.attachments)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun retryLastMaybeAcceptedIsInspectOnlyEvenWhenConfirmReplayPassed() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope)
            val pending =
                NativeCheckpoint(
                    epoch = "0123456789abcdef0123456789abcdef",
                    firstSequence = 1L,
                    admissionId = "",
                    maybeAccepted = true,
                )
            val session =
                SessionState("s-maybe-inspect").apply {
                    botProfile = "alpha"
                    sessionId = "sid-maybe"
                    pendingText = "maybe sent"
                    lastCreateKey = "sub-maybe"
                    nativePending = pending
                }
            val native = NativeTurnStream(pending).apply { recoveryAction = NativeRecoveryAction.Reconnect }
            val turn = LiveTurn(createKey = "sub-maybe").apply { this.native = native }
            session.live = turn
            h.state.sessions[session.key] = session
            h.state.currentKey = session.key

            h.settlement.evaluateRetryLastHook = { s, t, action, request ->
                evaluateRetryLastPlan(
                    session = s,
                    turn = t,
                    currentSession = h.state.current,
                    action = action,
                    request = request,
                    isActionable = true,
                    maySubmit = true,
                    matchesPromptSnapshot = { _, _, _, _ -> true },
                    hasActiveArmedRetry = { false },
                    cancelArmedRetryAndDismiss = {},
                )
            }

            // Reconnect stays inspect-only even with confirmReplay = true.
            assertTrue(h.orchestrator.retryLast(session, confirmReplay = true))
            assertTrue(
                h.orchestrator.retryLast(
                    session,
                    RetryLastRequest.confirmReplay(turn, native, NativeRecoveryAction.Reconnect),
                ),
            )
            assertEquals(2, h.settlement.inspectDetachedCalls)
            assertEquals(0, h.connect.openCalls)

            // RetryMessage with an observed stream stays inspect-only even with ConfirmReplay.
            session.observedNative = pending
            native.recoveryAction = NativeRecoveryAction.RetryMessage
            assertTrue(
                h.orchestrator.retryLast(
                    session,
                    RetryLastRequest.confirmReplay(turn, native, NativeRecoveryAction.RetryMessage),
                ),
            )
            assertEquals(1, h.settlement.inspectObservedCalls)
            assertEquals(0, h.connect.openCalls)

            // BeforeAdmission with maybeAccepted = true refuses to resubmit.
            session.observedNative = null
            native.recoveryAction = NativeRecoveryAction.BeforeAdmission
            assertFalse(h.orchestrator.retryLast(session, confirmReplay = true))
            assertEquals("请先核对原任务和预约状态。", session.queueNotice)
            assertEquals(0, h.connect.openCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun retryLastExplicitConfirmReplaysOnce(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                try {
                    val h = Harness(scope)
                    val connectFlags = mutableListOf<Boolean>()
                    val settlementOnly =
                        TurnSettlementController(
                            access = h.guard,
                            ports = h.settlement,
                            connectNative = { _, turn, retrySubmission ->
                                connectFlags += retrySubmission
                                turn.native?.recoveryAction = null
                            },
                        )
                    val pending =
                        NativeCheckpoint(
                            epoch = "0123456789abcdef0123456789abcdef",
                            firstSequence = 1L,
                            admissionId = "",
                            maybeAccepted = true,
                        )
                    val session =
                        SessionState("s-explicit-once").apply {
                            botProfile = "alpha"
                            sessionId = "sid-explicit"
                            pendingText = "send once"
                            lastCreateKey = "sub-explicit"
                            nativePending = pending
                        }
                    val native = NativeTurnStream(pending).apply { recoveryAction = NativeRecoveryAction.RetryMessage }
                    val turn = LiveTurn(createKey = "sub-explicit").apply { this.native = native }
                    session.live = turn
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key

                    h.settlement.evaluateRetryLastHook = { s, t, action, request ->
                        evaluateRetryLastPlan(
                            session = s,
                            turn = t,
                            currentSession = h.state.current,
                            action = action,
                            request = request,
                            isActionable = true,
                            maySubmit = true,
                            matchesPromptSnapshot = { _, _, _, _ -> true },
                            hasActiveArmedRetry = { false },
                            cancelArmedRetryAndDismiss = {},
                        )
                    }

                    val confirmRequest =
                        RetryLastRequest.confirmReplay(turn, native, NativeRecoveryAction.RetryMessage)
                    assertTrue(settlementOnly.retryLast(session, confirmRequest))
                    assertEquals(listOf(true), connectFlags)
                    assertNull(native.recoveryAction)

                    // Re-invoking the same confirm request after dispatch cannot replay a second time.
                    assertFalse(settlementOnly.retryLast(session, confirmRequest))
                    assertEquals(listOf(true), connectFlags)

                    // The single-use replay token itself rejects a second consume.
                    val retryToken = NativeSubmissionRetry()
                    assertTrue(retryToken.available)
                    retryToken.consume()
                    assertFalse(retryToken.available)
                    assertTrue(runCatching { retryToken.consume() }.isFailure)

                    // End-to-end through TurnOrchestrator: real suspended unconfirmed failure restores
                    // RetryMessage, yet reusing the consumed confirmRequest is strictly rejected.
                    native.recoveryAction = NativeRecoveryAction.RetryMessage
                    val e2eConfirm =
                        RetryLastRequest.confirmReplay(turn, native, NativeRecoveryAction.RetryMessage)
                    val started = CompletableDeferred<Unit>()
                    val gate = CompletableDeferred<Unit>()
                    h.connect.openHook = { _, _, _ ->
                        started.complete(Unit)
                        gate.await()
                        throw NativeSubmissionUnconfirmed()
                    }
                    assertTrue(h.orchestrator.retryLast(session, e2eConfirm))
                    started.await()
                    assertTrue(e2eConfirm.isConsumed)
                    assertNull(native.recoveryAction)
                    assertFalse(h.orchestrator.retryLast(session, e2eConfirm))
                    assertEquals(1, h.connect.openCalls)
                    gate.complete(Unit)
                    session.runJob?.join()
                    assertEquals(NativeRecoveryAction.RetryMessage, native.recoveryAction)
                    assertFalse(h.orchestrator.retryLast(session, e2eConfirm))
                    assertEquals(1, h.connect.openCalls)

                    // A brand-new ConfirmReplay on the restored RetryMessage turn may proceed.
                    val freshConfirm =
                        RetryLastRequest.confirmReplay(turn, native, NativeRecoveryAction.RetryMessage)
                    val freshStarted = CompletableDeferred<Unit>()
                    val freshGate = CompletableDeferred<Unit>()
                    h.connect.openHook = { _, _, _ ->
                        freshStarted.complete(Unit)
                        freshGate.await()
                        throw NativeSubmissionUnconfirmed()
                    }
                    assertTrue(h.orchestrator.retryLast(session, freshConfirm))
                    freshStarted.await()
                    assertTrue(freshConfirm.isConsumed)
                    assertEquals(2, h.connect.openCalls)
                    freshGate.complete(Unit)
                    session.runJob?.join()
                    assertEquals(NativeRecoveryAction.RetryMessage, native.recoveryAction)
                    assertEquals(2, h.connect.openCalls)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun retryLastStopOrRevokePerformsZeroSubmit() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope)
            val connectFlags = mutableListOf<Boolean>()
            val settlementOnly =
                TurnSettlementController(
                    access = h.guard,
                    ports = h.settlement,
                    connectNative = { _, _, retrySubmission -> connectFlags += retrySubmission },
                )
            val beforePending = NativeCheckpoint(maybeAccepted = false)
            val session =
                SessionState("s-stop-revoke").apply {
                    botProfile = "alpha"
                    sessionId = "sid-stop-revoke"
                    pendingText = "blocked"
                    lastCreateKey = "sub-stop-revoke"
                    nativePending = beforePending
                }
            val native = NativeTurnStream(beforePending).apply { recoveryAction = NativeRecoveryAction.BeforeAdmission }
            val turn = LiveTurn(createKey = "sub-stop-revoke").apply { this.native = native }
            session.live = turn
            h.state.sessions[session.key] = session
            h.state.currentKey = session.key

            var actionable = true
            var maySubmit = true
            h.settlement.evaluateRetryLastHook = { s, t, action, request ->
                evaluateRetryLastPlan(
                    session = s,
                    turn = t,
                    currentSession = h.state.current,
                    action = action,
                    request = request,
                    isActionable = actionable,
                    maySubmit = maySubmit,
                    matchesPromptSnapshot = { _, _, _, _ -> true },
                    hasActiveArmedRetry = { false },
                    cancelArmedRetryAndDismiss = {},
                )
            }

            // Revoked submit on BeforeAdmission returns Notice and zero submit.
            maySubmit = false
            assertFalse(
                settlementOnly.retryLast(
                    session,
                    RetryLastRequest.confirmReplay(turn, native, NativeRecoveryAction.BeforeAdmission),
                ),
            )
            assertEquals("请先核对原任务和预约状态。", session.queueNotice)
            assertTrue(connectFlags.isEmpty())

            // Non-actionable (revoked/hidden/replaced) turn is ignored with zero submit and zero inspect.
            maySubmit = true
            actionable = false
            assertFalse(
                settlementOnly.retryLast(
                    session,
                    RetryLastRequest.confirmReplay(turn, native, NativeRecoveryAction.BeforeAdmission),
                ),
            )
            assertTrue(connectFlags.isEmpty())
            assertEquals(0, h.settlement.inspectDetachedCalls)

            // Active stop on BeforeAdmission blocks submit.
            actionable = true
            session.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, "stop-op-1")
            assertFalse(
                settlementOnly.retryLast(
                    session,
                    RetryLastRequest.confirmReplay(turn, native, NativeRecoveryAction.BeforeAdmission),
                ),
            )
            assertTrue(connectFlags.isEmpty())

            // Active stop on RetryMessage degrades even ConfirmReplay to read-only Inspect.
            val maybePending =
                NativeCheckpoint(
                    epoch = "0123456789abcdef0123456789abcdef",
                    firstSequence = 1L,
                    maybeAccepted = true,
                )
            val stoppedNative =
                NativeTurnStream(maybePending).apply { recoveryAction = NativeRecoveryAction.RetryMessage }
            val stoppedTurn = LiveTurn(createKey = "sub-stop-2").apply { this.native = stoppedNative }
            session.nativePending = maybePending
            session.live = stoppedTurn
            assertTrue(
                settlementOnly.retryLast(
                    session,
                    RetryLastRequest.confirmReplay(stoppedTurn, stoppedNative, NativeRecoveryAction.RetryMessage),
                ),
            )
            assertTrue(connectFlags.isEmpty())
            assertEquals(1, h.settlement.inspectDetachedCalls)

            // Retired guard denies retry completely.
            h.orchestrator.retire()
            assertFalse(
                settlementOnly.retryLast(
                    session,
                    RetryLastRequest.inspectOnly(stoppedTurn, stoppedNative, NativeRecoveryAction.RetryMessage),
                ),
            )
            assertTrue(connectFlags.isEmpty())
            assertEquals(1, h.settlement.inspectDetachedCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun retryLastInspectIntentNeverUpgradesToResendOnLateTurnStateChange() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope)
            val connectFlags = mutableListOf<Boolean>()
            val settlementOnly =
                TurnSettlementController(
                    access = h.guard,
                    ports = h.settlement,
                    connectNative = { _, _, retrySubmission -> connectFlags += retrySubmission },
                )
            val pending =
                NativeCheckpoint(
                    epoch = "0123456789abcdef0123456789abcdef",
                    firstSequence = 1L,
                    admissionId = "",
                    maybeAccepted = true,
                )
            val session =
                SessionState("s-late-upgrade").apply {
                    botProfile = "alpha"
                    sessionId = "sid-late"
                    pendingText = "do not resend"
                    lastCreateKey = "sub-late"
                    nativePending = pending
                }
            val native = NativeTurnStream(pending).apply { recoveryAction = NativeRecoveryAction.Reconnect }
            val turn = LiveTurn(createKey = "sub-late").apply { this.native = native }
            session.live = turn
            h.state.sessions[session.key] = session
            h.state.currentKey = session.key

            h.settlement.evaluateRetryLastHook = { s, t, action, request ->
                evaluateRetryLastPlan(
                    session = s,
                    turn = t,
                    currentSession = h.state.current,
                    action = action,
                    request = request,
                    isActionable = true,
                    maySubmit = true,
                    matchesPromptSnapshot = { _, _, _, _ -> true },
                    hasActiveArmedRetry = { false },
                    cancelArmedRetryAndDismiss = {},
                )
            }

            // Capture click-time read-only inspect request on Reconnect.
            val inspectClick = RetryLastRequest.inspectOnly(turn, native, NativeRecoveryAction.Reconnect)

            // Late transition to RetryMessage on the same turn must not execute or resend.
            native.recoveryAction = NativeRecoveryAction.RetryMessage
            assertFalse(settlementOnly.retryLast(session, inspectClick))
            assertTrue(connectFlags.isEmpty())

            // Late transition to BeforeAdmission (even without submission risk) must not submit.
            session.nativePending = NativeCheckpoint(maybeAccepted = false)
            native.recoveryAction = NativeRecoveryAction.BeforeAdmission
            assertFalse(settlementOnly.retryLast(session, inspectClick))
            assertTrue(connectFlags.isEmpty())

            // Even an unpinned InspectOnly intent never connects to resend on BeforeAdmission or RetryMessage.
            assertTrue(settlementOnly.retryLast(session, RetryLastRequest(RetryLastIntent.InspectOnly)))
            session.nativePending = pending
            native.recoveryAction = NativeRecoveryAction.RetryMessage
            assertTrue(settlementOnly.retryLast(session, RetryLastRequest(RetryLastIntent.InspectOnly)))
            assertTrue(connectFlags.isEmpty())
            assertEquals(2, h.settlement.inspectDetachedCalls)

            // Late admissionId/generation mutation invalidates both InspectOnly and ConfirmReplay clicks.
            val confirmBeforeBind =
                RetryLastRequest.confirmReplay(turn, native, NativeRecoveryAction.RetryMessage)
            native.recoveryAction = NativeRecoveryAction.Reconnect
            native.bind(admission = "adm-late", execution = 7L)
            assertFalse(settlementOnly.retryLast(session, inspectClick))
            native.recoveryAction = NativeRecoveryAction.RetryMessage
            assertFalse(settlementOnly.retryLast(session, confirmBeforeBind))
            assertTrue(connectFlags.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rapidRetryAfterTransientCanChatDenialUsesFreshRequestAndRejectsStaleDialogCallbacks(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val pending =
                        NativeCheckpoint(
                            epoch = "0123456789abcdef0123456789abcdef",
                            firstSequence = 1L,
                            admissionId = "",
                            maybeAccepted = true,
                        )
                    val session =
                        SessionState("s-rapid-retry").apply {
                            botProfile = "alpha"
                            sessionId = "sid-rapid-retry"
                            pendingText = "retry me"
                            lastCreateKey = "sub-rapid-retry"
                            nativePending = pending
                        }
                    val native =
                        NativeTurnStream(pending).apply { recoveryAction = NativeRecoveryAction.RetryMessage }
                    val turn = LiveTurn(createKey = "sub-rapid-retry").apply { this.native = native }
                    session.live = turn
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key

                    h.settlement.evaluateRetryLastHook = { s, t, action, request ->
                        evaluateRetryLastPlan(
                            session = s,
                            turn = t,
                            currentSession = h.state.current,
                            action = action,
                            request = request,
                            isActionable = true,
                            maySubmit = true,
                            matchesPromptSnapshot = { _, _, _, _ -> true },
                            hasActiveArmedRetry = { false },
                            cancelArmedRetryAndDismiss = {},
                        )
                    }

                    // Immutable identity remembered across rapid retries (never remember RetryLastRequest).
                    val retryIdentity =
                        RetryLastIdentity(
                            turn = turn,
                            native = native,
                            createKey = turn.createKey,
                            admissionId = native.admissionId,
                            generation = native.generation,
                            recoveryAction = NativeRecoveryAction.RetryMessage,
                        )

                    // 1. Cached bot list invalidates -> Connect exits early at canChat with RetryMessage intact.
                    h.policy.chatAllowed = { false }
                    val request1 = RetryLastRequest(RetryLastIntent.ConfirmReplay, retryIdentity)
                    var pendingConfirm: RetryLastRequest? = request1
                    val callback1: () -> Boolean = {
                        var dispatched = false
                        runIfPendingRetryCurrent(
                            current = { pendingConfirm },
                            expected = request1,
                            clear = { pendingConfirm = null },
                        ) { active ->
                            dispatched = h.orchestrator.retryLast(session, active)
                        }
                        dispatched
                    }
                    assertTrue(callback1())
                    assertTrue(request1.isConsumed)
                    assertNull(pendingConfirm)
                    assertEquals(NativeRecoveryAction.RetryMessage, native.recoveryAction)
                    assertEquals(0, h.connect.openCalls)

                    // 2. Re-invoking old callback #1 or consumed request1 does nothing.
                    assertFalse(callback1())
                    assertFalse(h.orchestrator.retryLast(session, request1))
                    assertEquals(0, h.connect.openCalls)

                    // 3. Bot list recovers -> second confirm creates fresh request2 on same identity and connects.
                    h.policy.chatAllowed = { true }
                    val request2 = RetryLastRequest(RetryLastIntent.ConfirmReplay, retryIdentity)
                    pendingConfirm = request2
                    val started = CompletableDeferred<Unit>()
                    val gate = CompletableDeferred<Unit>()
                    h.connect.openHook = { _, _, _ ->
                        started.complete(Unit)
                        gate.await()
                        throw NativeSubmissionUnconfirmed()
                    }
                    val callback2: () -> Boolean = {
                        var dispatched = false
                        runIfPendingRetryCurrent(
                            current = { pendingConfirm },
                            expected = request2,
                            clear = { pendingConfirm = null },
                        ) { active ->
                            dispatched = h.orchestrator.retryLast(session, active)
                        }
                        dispatched
                    }
                    assertTrue(callback2())
                    started.await()
                    assertTrue(request2.isConsumed)
                    assertNull(pendingConfirm)
                    assertEquals(1, h.connect.openCalls)
                    gate.complete(Unit)
                    session.runJob?.join()
                    assertEquals(NativeRecoveryAction.RetryMessage, native.recoveryAction)

                    // 4. Re-invoking callback #1 or #2 (or direct consumed requests) causes zero extra connects.
                    assertFalse(callback1())
                    assertFalse(callback2())
                    assertFalse(h.orchestrator.retryLast(session, request1))
                    assertFalse(h.orchestrator.retryLast(session, request2))
                    assertEquals(1, h.connect.openCalls)

                    // 5. Stale dialog A confirm/dismiss must never dismiss or confirm dialog B.
                    val dialogA = RetryLastRequest(RetryLastIntent.ConfirmReplay, retryIdentity)
                    val dialogB = RetryLastRequest(RetryLastIntent.ConfirmReplay, retryIdentity)
                    var activeDialog: RetryLastRequest? = dialogB
                    var actionCalls = 0
                    assertFalse(
                        runIfPendingRetryCurrent(
                            current = { activeDialog },
                            expected = dialogA,
                            clear = { activeDialog = null },
                            action = { actionCalls++ },
                        ),
                    )
                    assertSame(dialogB, activeDialog)
                    assertEquals(0, actionCalls)
                    assertFalse(
                        runIfPendingRetryCurrent(
                            current = { activeDialog },
                            expected = dialogA,
                            clear = { activeDialog = null },
                        ),
                    )
                    assertSame(dialogB, activeDialog)
                    assertFalse(dialogB.isConsumed)

                    // Current dialog B confirms once; repeated callback is ignored.
                    assertTrue(
                        runIfPendingRetryCurrent(
                            current = { activeDialog },
                            expected = dialogB,
                            clear = { activeDialog = null },
                            action = { actionCalls++ },
                        ),
                    )
                    assertNull(activeDialog)
                    assertEquals(1, actionCalls)
                    assertFalse(
                        runIfPendingRetryCurrent(
                            current = { activeDialog },
                            expected = dialogB,
                            clear = { activeDialog = null },
                            action = { actionCalls++ },
                        ),
                    )
                    assertEquals(1, actionCalls)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun chooseCardOptionDirectIsolatesFromIdenticalDraftAttachmentReferencesReplyAndHistory(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val attachment = ComposerAttachment("att-card-1", "brief.pdf", "application/pdf", 512L)
                    val reference =
                        ReferenceSelection(
                            target = ReferenceTarget(profile = "alpha", project = "proj-1", session = "sid-card"),
                            items = listOf(SessionReference(id = "sid-card-ref", title = "Prior context")),
                        )
                    val reply =
                        DraftReply(
                            profile = "alpha",
                            sessionId = "sid-card",
                            message = MessageReply("assistant", "prior excerpt", 42L, "msg-42"),
                        )
                    val inquiry =
                        ScheduledInquiry(
                            profile = "alpha",
                            jobId = "job-1",
                            session = "sid-card",
                            execution = "exec-1",
                            started = java.time.Instant.ofEpochSecond(1_700_000_000L),
                            ended = java.time.Instant.ofEpochSecond(1_700_000_060L),
                            message = "follow up?",
                        )
                    val session =
                        SessionState("s-card-direct").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card"
                            saveComposer(
                                next = ComposerQueue(draftReferences = reference, draftReply = reply),
                                draft = "北京",
                                attachments = listOf(attachment),
                            )
                            pendingInquiry = inquiry
                        }
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key

                    val started = CompletableDeferred<Unit>()
                    val gate = CompletableDeferred<Unit>()
                    h.connect.openHook = { _, _, _ ->
                        started.complete(Unit)
                        gate.await()
                        throw ApiException("rejected", httpCode = 400, maybeAccepted = false)
                    }

                    val settled = mutableListOf<ChoiceSelectionOutcome>()
                    assertTrue(h.orchestrator.chooseCardOption(session, "11:0", card, "北京") { settled += it })
                    started.await()

                    assertEquals(0, h.dispatch.inputHistoryCalls)
                    assertEquals(1, h.connect.openCalls)
                    assertEquals("北京", session.pendingText)
                    assertEquals(ChoiceCardPhase.Waiting(0), h.orchestrator.choicePhaseFor(session, "11:0"))
                    val checkpoint = requireNotNull(session.nativePending)
                    assertTrue(checkpoint.attachments.isEmpty())
                    assertNull(checkpoint.references)
                    assertNull(checkpoint.reply)
                    assertTrue(checkpoint.separateDraft)
                    assertEquals("北京", session.input)
                    assertEquals(listOf(attachment), session.draftAttachments)
                    assertEquals(reference, session.queue.draftReferences)
                    assertEquals(reply, session.queue.draftReply)
                    assertEquals(inquiry, session.pendingInquiry)

                    gate.complete(Unit)
                    session.runJob?.join()
                    assertEquals(listOf(ChoiceSelectionOutcome.Rejected), settled)
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "11:0"))
                    assertEquals("北京", session.input)
                    assertEquals(listOf(attachment), session.draftAttachments)
                    assertEquals(reference, session.queue.draftReferences)
                    assertEquals(reply, session.queue.draftReply)
                    assertEquals(inquiry, session.pendingInquiry)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun chooseCardOptionQueuedIsolatesPrefixCollisionFromComposerDraft(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val attachment = ComposerAttachment("att-card-q", "plan.txt", "text/plain", 64L)
                    val reference =
                        ReferenceSelection(
                            target = ReferenceTarget(profile = "alpha", project = "proj-1", session = "sid-card-q"),
                            items = listOf(SessionReference(id = "sid-card-q-ref", title = "Queue ref")),
                        )
                    val reply =
                        DraftReply(
                            profile = "alpha",
                            sessionId = "sid-card-q",
                            message = MessageReply("assistant", "queue excerpt", 9L, "msg-9"),
                        )
                    val inquiry =
                        ScheduledInquiry(
                            profile = "alpha",
                            jobId = "job-q",
                            session = "sid-card-q",
                            execution = null,
                            started = java.time.Instant.ofEpochSecond(1_700_000_100L),
                            ended = java.time.Instant.ofEpochSecond(1_700_000_120L),
                            message = "still waiting",
                        )
                    val existing = QueuedPrompt(id = "q-existing", text = "先发这条")
                    val session =
                        SessionState("s-card-queue").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card-q"
                            saveComposer(
                                next =
                                    ComposerQueue(
                                        entries = listOf(existing),
                                        paused = false,
                                        draftReferences = reference,
                                        draftReply = reply,
                                    ),
                                draft = "北京下周出发",
                                attachments = listOf(attachment),
                            )
                            pendingInquiry = inquiry
                        }
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key

                    val settled = mutableListOf<ChoiceSelectionOutcome>()
                    assertTrue(h.orchestrator.chooseCardOption(session, "12:0", card, "北京") { settled += it })
                    assertEquals(listOf(ChoiceSelectionOutcome.Enqueued), settled)
                    assertEquals(0, h.connect.openCalls)
                    assertEquals(0, h.dispatch.inputHistoryCalls)
                    assertEquals(2, session.queue.entries.size)
                    val added = session.queue.entries.last()
                    assertEquals(ChoiceCardPhase.Enqueued(0, added.id), h.orchestrator.choicePhaseFor(session, "12:0"))
                    assertEquals("北京", added.text)
                    assertTrue(added.attachments.isEmpty())
                    assertNull(added.references)
                    assertNull(added.reply)
                    assertTrue(added.separateDraft)
                    assertFalse(added.fromBubble)
                    assertEquals("北京下周出发", session.input)
                    assertEquals(listOf(attachment), session.draftAttachments)
                    assertEquals(reference, session.queue.draftReferences)
                    assertEquals(reply, session.queue.draftReply)
                    assertEquals(inquiry, session.pendingInquiry)

                    // Re-tapping the same cardKey after unmount/remount while Enqueued never enqueues a duplicate.
                    assertFalse(h.orchestrator.chooseCardOption(session, "12:0", card, "北京") { settled += it })
                    assertEquals(2, session.queue.entries.size)

                    // Even if a queue dispatcher forgets consumeDraft = !head.separateDraft,
                    // startNativeGuarded preserves separateDraft isolation from the queue entry.
                    session.saveComposer(session.queue.remove(existing.id))
                    h.connect.openHook = { _, _, _ ->
                        throw ApiException("stop after checkpoint", httpCode = 400, maybeAccepted = false)
                    }
                    assertTrue(
                        h.orchestrator.startNative(
                            s = session,
                            text = added.text,
                            key = added.id,
                            fromQueue = true,
                            attachments = added.attachments,
                            consumeDraft = true,
                        ),
                    )
                    session.runJob?.join()
                    val dispatchedCheckpoint = requireNotNull(session.nativePending)
                    assertTrue(dispatchedCheckpoint.separateDraft)
                    assertTrue(dispatchedCheckpoint.attachments.isEmpty())
                    assertNull(dispatchedCheckpoint.references)
                    assertNull(dispatchedCheckpoint.reply)
                    assertEquals("北京下周出发", session.input)
                    assertEquals(listOf(attachment), session.draftAttachments)
                    assertEquals(reference, session.queue.draftReferences)
                    assertEquals(reply, session.queue.draftReply)
                    assertEquals(inquiry, session.pendingInquiry)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun chooseCardOptionRefusesBlockedAndGroupSynchronously() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val h = Harness(scope)
            val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
            val session =
                SessionState("s-card-blocked").apply {
                    botProfile = "alpha"
                    sessionId = "sid-card-blocked"
                    input = "keep draft"
                }
            h.state.sessions[session.key] = session
            h.state.currentKey = session.key
            val settled = mutableListOf<ChoiceSelectionOutcome>()

            h.policy.chatAllowed = { false }
            assertFalse(h.orchestrator.chooseCardOption(session, "13:0", card, "北京") { settled += it })

            h.policy.chatAllowed = { true }
            assertFalse(h.orchestrator.chooseCardOption(session, "13:0", card, "/shell id") { settled += it })
            assertFalse(h.orchestrator.chooseCardOption(session, "13:0", card, "!ls") { settled += it })

            session.saveComposer(
                ComposerQueue(entries = listOf(QueuedPrompt("q-1", "wait")), paused = true),
                session.input,
                session.draftAttachments,
            )
            assertFalse(h.orchestrator.chooseCardOption(session, "13:0", card, "北京") { settled += it })
            assertEquals(1, session.queue.entries.size)
            session.saveComposer(ComposerQueue(), session.input, session.draftAttachments)

            h.policy.groupRoom = { true }
            assertFalse(h.orchestrator.chooseCardOption(session, "13:0", card, "北京") { settled += it })
            h.policy.groupRoom = { false }
            session.hostedRoomKey = "room-1"
            assertFalse(h.orchestrator.chooseCardOption(session, "13:0", card, "北京") { settled += it })

            assertTrue(settled.isEmpty())
            assertEquals(0, h.connect.openCalls)
            assertEquals("keep draft", session.input)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun chooseCardOptionHttp403SettlesRejectedAndRetryDispatchesExistingReturnedEntry(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val session =
                        SessionState("s-card-403").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card-403"
                            input = "keep draft"
                        }
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key
                    val settled = mutableListOf<ChoiceSelectionOutcome>()

                    h.connect.openHook = { _, _, _ ->
                        throw ApiException("forbidden", httpCode = 403, maybeAccepted = false)
                    }
                    assertTrue(h.orchestrator.chooseCardOption(session, "14:0", card, "北京") { settled += it })
                    session.runJob?.join()
                    session.live?.takeIf { it.finished }?.let { h.orchestrator.commitTurn(session, it) }
                    assertEquals(listOf(ChoiceSelectionOutcome.Rejected), settled)
                    assertEquals(1, h.connect.openCalls)
                    assertEquals(1, session.queue.entries.size)
                    assertTrue(session.queue.paused)
                    val returnedId =
                        session.queue.entries
                            .single()
                            .id
                    assertEquals(
                        "北京",
                        session.queue.entries
                            .single()
                            .text,
                    )
                    assertTrue(
                        session.queue.entries
                            .single()
                            .separateDraft,
                    )

                    // Append dropped photo B while A is paused in queue. Retrying A must use
                    // LocalQueueOperation.SendOne so B stays paused and is NOT auto-dispatched.
                    val droppedPhoto = ComposerAttachment("photo-b", "b.jpg", "image/jpeg", 256L)
                    assertTrue(session.enqueuePrompt("", attachments = listOf(droppedPhoto), consumeDraft = false))
                    assertEquals(2, session.queue.entries.size)
                    assertTrue(session.queue.paused)

                    val retryStarted = CompletableDeferred<Unit>()
                    val retryGate = CompletableDeferred<Unit>()
                    h.connect.openHook = { _, _, _ ->
                        retryStarted.complete(Unit)
                        retryGate.await()
                        throw ApiException("forbidden", httpCode = 403, maybeAccepted = false)
                    }
                    assertTrue(h.orchestrator.chooseCardOption(session, "14:0", card, "北京") { settled += it })
                    retryStarted.await()
                    assertEquals(2, h.connect.openCalls)
                    assertEquals("北京", session.pendingText)
                    assertTrue(session.queue.paused)
                    assertEquals(1, session.queue.entries.size)
                    assertEquals(
                        listOf(droppedPhoto),
                        session.queue.entries
                            .single()
                            .attachments,
                    )
                    retryGate.complete(Unit)
                    session.runJob?.join()
                    session.live?.takeIf { it.finished }?.let { h.orchestrator.commitTurn(session, it) }
                    assertEquals(listOf(ChoiceSelectionOutcome.Rejected, ChoiceSelectionOutcome.Rejected), settled)
                    assertTrue(session.queue.paused)
                    assertEquals(2, session.queue.entries.size)
                    assertEquals(
                        returnedId,
                        session.queue.entries
                            .first()
                            .id,
                    )
                    assertEquals(
                        listOf(droppedPhoto),
                        session.queue.entries
                            .last()
                            .attachments,
                    )
                    assertEquals("keep draft", session.input)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun chooseCardOptionDistinctCardKeysDoNotCollideAndSameCardKeyBlocksDuplicate(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val session =
                        SessionState("s-card-keys").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card-keys"
                            input = "keep draft"
                        }
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key
                    val settledOne = mutableListOf<ChoiceSelectionOutcome>()
                    val settledTwo = mutableListOf<ChoiceSelectionOutcome>()

                    // Card 1 rejected 403 -> paused returned entry scoped strictly to "msg-1:0".
                    h.connect.openHook = { _, _, _ ->
                        throw ApiException("forbidden", httpCode = 403, maybeAccepted = false)
                    }
                    assertTrue(h.orchestrator.chooseCardOption(session, "msg-1:0", card, "北京") { settledOne += it })
                    session.runJob?.join()
                    session.live?.takeIf { it.finished }?.let { h.orchestrator.commitTurn(session, it) }
                    assertEquals(listOf(ChoiceSelectionOutcome.Rejected), settledOne)
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "msg-1:0"))
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "msg-2:0"))
                    assertTrue(session.queue.paused)

                    // Identical "北京" card at a different cardKey must NOT steal card 1's returned entry.
                    assertFalse(h.orchestrator.chooseCardOption(session, "msg-2:0", card, "北京") { settledTwo += it })
                    assertTrue(settledTwo.isEmpty())
                    assertEquals(1, h.connect.openCalls)

                    // Retrying card 1 while Waiting blocks any duplicate tap on the same cardKey.
                    val started = CompletableDeferred<Unit>()
                    val gate = CompletableDeferred<Unit>()
                    h.connect.openHook = { _, _, _ ->
                        started.complete(Unit)
                        gate.await()
                        throw ApiException("forbidden", httpCode = 403, maybeAccepted = false)
                    }
                    assertTrue(h.orchestrator.chooseCardOption(session, "msg-1:0", card, "北京") { settledOne += it })
                    started.await()
                    assertEquals(ChoiceCardPhase.Waiting(0), h.orchestrator.choicePhaseFor(session, "msg-1:0"))
                    assertFalse(h.orchestrator.chooseCardOption(session, "msg-1:0", card, "北京") { settledOne += it })
                    assertEquals(2, h.connect.openCalls)
                    gate.complete(Unit)
                    session.runJob?.join()
                    session.live?.takeIf { it.finished }?.let { h.orchestrator.commitTurn(session, it) }
                    assertEquals(listOf(ChoiceSelectionOutcome.Rejected, ChoiceSelectionOutcome.Rejected), settledOne)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun chooseCardOptionRpc4003SettlesRejected(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val session =
                        SessionState("s-card-4003").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card-4003"
                            input = "keep draft"
                        }
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key
                    val settled = mutableListOf<ChoiceSelectionOutcome>()

                    h.connect.openHook = { _, _, _ ->
                        throw NativeGatewayRpcException(code = 4003, reason = "permission_denied")
                    }
                    assertTrue(h.orchestrator.chooseCardOption(session, "15:0", card, "北京") { settled += it })
                    session.runJob?.join()
                    assertEquals(listOf(ChoiceSelectionOutcome.Rejected), settled)
                    assertEquals(1, h.connect.openCalls)
                    assertEquals("keep draft", session.input)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun chooseCardOptionStopBeforeSubmissionSettlesRejected(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val session =
                        SessionState("s-card-stop-before").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card-stop-before"
                            input = "keep draft"
                        }
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key
                    val settled = mutableListOf<ChoiceSelectionOutcome>()
                    val started = CompletableDeferred<Unit>()
                    val gate = CompletableDeferred<Unit>()
                    h.connect.openHook = { _, _, _ ->
                        started.complete(Unit)
                        gate.await()
                        throw ApiException("unreachable", maybeAccepted = true)
                    }
                    assertTrue(h.orchestrator.chooseCardOption(session, "16:0", card, "北京") { settled += it })
                    started.await()
                    val activeTurn = requireNotNull(session.live)
                    assertTrue(session.stillBeforeSubmission(activeTurn))
                    h.orchestrator.stop(session, activeTurn)
                    gate.complete(Unit)
                    while (settled.isEmpty()) kotlinx.coroutines.delay(5L)
                    assertEquals(listOf(ChoiceSelectionOutcome.Rejected), settled)
                    assertEquals("keep draft", session.input)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun chooseCardOptionTimeoutAndStopAfterSubmissionSettleUncertain(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val timeoutSession =
                        SessionState("s-card-timeout").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card-timeout"
                            input = "keep draft"
                        }
                    h.state.sessions[timeoutSession.key] = timeoutSession
                    h.state.currentKey = timeoutSession.key
                    val timeoutSettled = mutableListOf<ChoiceSelectionOutcome>()
                    h.connect.openHook = { _, _, _ ->
                        throw ApiException("timeout", maybeAccepted = true)
                    }
                    assertTrue(h.orchestrator.chooseCardOption(timeoutSession, "17:0", card, "北京") { timeoutSettled += it })
                    timeoutSession.runJob?.join()
                    assertEquals(listOf(ChoiceSelectionOutcome.Uncertain), timeoutSettled)
                    assertEquals(ChoiceCardPhase.Uncertain(0), h.orchestrator.choicePhaseFor(timeoutSession, "17:0"))
                    assertEquals("keep draft", timeoutSession.input)

                    val postStopSession =
                        SessionState("s-card-stop-after").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card-stop-after"
                            input = "keep draft 2"
                        }
                    h.state.sessions[postStopSession.key] = postStopSession
                    h.state.currentKey = postStopSession.key
                    val postStopSettled = mutableListOf<ChoiceSelectionOutcome>()
                    val started = CompletableDeferred<Unit>()
                    val gate = CompletableDeferred<Unit>()
                    h.connect.openHook = { _, _, _ ->
                        started.complete(Unit)
                        gate.await()
                        throw ApiException("unreachable", maybeAccepted = false)
                    }
                    assertTrue(h.orchestrator.chooseCardOption(postStopSession, "18:0", card, "上海") { postStopSettled += it })
                    started.await()
                    val activeTurn = requireNotNull(postStopSession.live)
                    postStopSession.nativePending = requireNotNull(postStopSession.nativePending).copy(maybeAccepted = true)
                    h.state.turnExecution.invalidateAndCancel(postStopSession, expectedTurn = activeTurn)
                    gate.complete(Unit)
                    while (postStopSettled.isEmpty()) kotlinx.coroutines.delay(5L)
                    assertEquals(listOf(ChoiceSelectionOutcome.Uncertain), postStopSettled)
                    assertEquals(ChoiceCardPhase.Uncertain(1), h.orchestrator.choicePhaseFor(postStopSession, "18:0"))
                    assertEquals("keep draft 2", postStopSession.input)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun chooseCardOptionAsyncPreflightNullLocksThenSettlesRejected(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val session =
                        SessionState("s-card-preflight").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card-preflight"
                            input = "keep draft"
                        }
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key
                    val settled = mutableListOf<ChoiceSelectionOutcome>()
                    val preflightGate = CompletableDeferred<Unit>()
                    val preflightStarted = CompletableDeferred<Unit>()
                    h.dispatch.preparePhoneHook = { _, _, _, _ ->
                        preflightStarted.complete(Unit)
                        preflightGate.await()
                        null
                    }
                    assertTrue(h.orchestrator.chooseCardOption(session, "19:0", card, "北京") { settled += it })
                    preflightStarted.await()
                    assertTrue(settled.isEmpty())
                    assertEquals(ChoiceCardPhase.Waiting(0), h.orchestrator.choicePhaseFor(session, "19:0"))
                    preflightGate.complete(Unit)
                    while (settled.isEmpty()) kotlinx.coroutines.delay(5L)
                    assertEquals(listOf(ChoiceSelectionOutcome.Rejected), settled)
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "19:0"))
                    assertEquals(0, h.connect.openCalls)
                    assertEquals("keep draft", session.input)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun chooseCardOptionRemovalResetsOnlyMatchingEnqueuedCardAndNotDispatch(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val existing = QueuedPrompt(id = "q-existing", text = "先发这条")
                    val other = QueuedPrompt(id = "q-other", text = "其他待发")
                    val session =
                        SessionState("s-card-remove").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card-remove"
                            saveComposer(ComposerQueue(entries = listOf(existing, other), paused = false), draft = "保持草稿")
                        }
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key
                    val settled = mutableListOf<ChoiceSelectionOutcome>()

                    assertTrue(h.orchestrator.chooseCardOption(session, "20:0", card, "北京") { settled += it })
                    assertEquals(listOf(ChoiceSelectionOutcome.Enqueued), settled)
                    val added = session.queue.entries.last()
                    assertEquals(
                        ChoiceCardPhase.Enqueued(0, added.id),
                        h.orchestrator.choicePhaseFor(session, "20:0"),
                    )

                    // Removing a different queued prompt must NOT reset this card.
                    assertTrue(session.saveComposer(session.queue.remove(existing.id)))
                    assertEquals(
                        ChoiceCardPhase.Enqueued(0, added.id),
                        h.orchestrator.choicePhaseFor(session, "20:0"),
                    )

                    // Explicit removal via unified saveComposer resets the matching card back to Idle while keeping `other`.
                    assertTrue(session.saveComposer(session.queue.remove(added.id)))
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "20:0"))
                    assertEquals(listOf(other.id), session.queue.entries.map { it.id })

                    // Re-tapping takes the enqueue path because `other` is still queued.
                    assertTrue(h.orchestrator.chooseCardOption(session, "20:0", card, "北京") { settled += it })
                    assertEquals(listOf(ChoiceSelectionOutcome.Enqueued, ChoiceSelectionOutcome.Enqueued), settled)
                    val reAdded = session.queue.entries.last()
                    assertEquals(
                        ChoiceCardPhase.Enqueued(0, reAdded.id),
                        h.orchestrator.choicePhaseFor(session, "20:0"),
                    )
                    assertTrue(session.saveComposer(session.queue.remove(other.id)))
                    assertEquals(
                        ChoiceCardPhase.Enqueued(0, reAdded.id),
                        h.orchestrator.choicePhaseFor(session, "20:0"),
                    )
                    h.connect.openHook = { _, _, _ ->
                        throw ApiException("stop after checkpoint", httpCode = 400, maybeAccepted = false)
                    }
                    assertTrue(h.orchestrator.dispatchQueued(session, reAdded))
                    session.runJob?.join()
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "20:0"))
                    assertEquals("保持草稿", session.input)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun unifiedQueueRemovalCoversClearDiscardReturnSaveFailureAndProtectedUncertain(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val existing = QueuedPrompt(id = "q-lead", text = "先发这条")
                    val session =
                        SessionState("s-card-unified-remove").apply {
                            botProfile = "alpha"
                            sessionId = "sid-card-unified-remove"
                            saveComposer(ComposerQueue(entries = listOf(existing), paused = false), draft = "保持草稿")
                        }
                    h.state.sessions[session.key] = session
                    h.state.currentKey = session.key

                    // 1. clearPausedQueue unlocks matching Enqueued card.
                    assertTrue(h.orchestrator.chooseCardOption(session, "21:0", card, "北京") {})
                    val clearEntry = session.queue.entries.last()
                    assertTrue(session.saveComposer(session.queue.pauseWaiting()))
                    assertTrue(session.clearPausedQueue(session.queue))
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "21:0"))
                    assertTrue(session.queue.entries.none { it.id == clearEntry.id })

                    // 2. ComposerCommandDraft.discardWaiting unlocks non-uncertain Enqueued card, keeps uncertain locked.
                    assertTrue(session.saveComposer(ComposerQueue(entries = listOf(existing), paused = false), draft = "保持草稿"))
                    assertTrue(h.orchestrator.chooseCardOption(session, "21:1", card, "北京") {})
                    assertTrue(h.orchestrator.chooseCardOption(session, "21:2", card, "上海") {})
                    val clearable = session.queue.entries[1]
                    val protectedEntry = session.queue.entries[2].copy(uncertain = true)
                    assertTrue(
                        session.saveComposer(
                            session.queue.copy(
                                entries = listOf(existing, clearable, protectedEntry),
                                paused = false,
                            ),
                        ),
                    )
                    val draft = ComposerCommandDraft(session) { true }
                    assertTrue(draft.discardWaiting())
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "21:1"))
                    assertEquals(ChoiceCardPhase.Enqueued(1, protectedEntry.id), h.orchestrator.choicePhaseFor(session, "21:2"))

                    // 3. returnPrompt (toComposer) unlocks matching Enqueued card when input is empty.
                    assertTrue(session.saveComposer(ComposerQueue(entries = listOf(existing), paused = false), draft = ""))
                    assertTrue(h.orchestrator.chooseCardOption(session, "21:3", card, "北京") {})
                    val returned = session.queue.entries.last()
                    session.returnPrompt(returned.id)
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "21:3"))
                    assertEquals("北京", session.input)

                    // 4. Persisted save failure keeps Enqueued card locked.
                    val failingPrefs =
                        object : SharedPreferences by h.prefs {
                            override fun edit(): SharedPreferences.Editor =
                                object : SharedPreferences.Editor by h.prefs.edit() {
                                    override fun commit(): Boolean = false
                                }
                        }
                    val failingStore = ComposerDraftStore(failingPrefs)
                    val failSession =
                        h.state.trackSession("sid-card-save-fail", "alpha", fromNativeCreate = true).apply {
                            saveComposer(ComposerQueue(entries = listOf(existing), paused = false), draft = "保留")
                        }
                    assertTrue(h.orchestrator.chooseCardOption(failSession, "21:4", card, "北京") {})
                    val locked = failSession.queue.entries.last()
                    failSession.bindDraft(failingStore, localSessionSlot("alpha", "sid-card-save-fail", localArchive = false))
                    assertFalse(failSession.saveComposer(failSession.queue.remove(locked.id)))
                    assertEquals(ChoiceCardPhase.Enqueued(0, locked.id), h.orchestrator.choicePhaseFor(failSession, "21:4"))
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun automaticQueueDispatchAndSteerSettleEnqueuedChoiceCardsByEntryId(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val session =
                        h.state.trackSession("sid-card-auto", "alpha", fromNativeCreate = true).apply {
                            saveComposer(
                                ComposerQueue(entries = listOf(QueuedPrompt("q-head", "head")), paused = false),
                                draft = "keep",
                            )
                        }
                    h.state.currentKey = session.key

                    // Accepted via automatic queue dispatch (onAdmissionOutcome = null).
                    assertTrue(h.orchestrator.chooseCardOption(session, "22:0", card, "北京") {})
                    val acceptedEntry = session.queue.entries.last()
                    assertTrue(session.saveComposer(session.queue.remove("q-head")))
                    val autoEpoch = "0123456789abcdef0123456789abcdef"
                    val autoTarget = RunningTarget("alpha", "sid-card-auto", autoEpoch, NativeAdmission("adm-auto-1", 1L))
                    val autoFixture =
                        AuthoritySocketFixture(
                            owner = NativeUploadOwner("acct-a", "alpha"),
                            target = autoTarget,
                            reply = { method, _ ->
                                when (method) {
                                    "prompt.submit" ->
                                        JSONObject()
                                            .put("status", "accepted")
                                            .put("admission_id", "adm-auto-1")
                                            .put("execution_generation", 1L)
                                            .put("replay_epoch", autoEpoch)
                                            .put("ref", JSONObject().put("session_id", "sid-card-auto"))
                                    "prompt.receipt" ->
                                        JSONObject()
                                            .put("status", "accepted")
                                            .put("admission_id", "adm-auto-1")
                                            .put("execution_generation", 1L)
                                            .put("replay_epoch", autoEpoch)
                                            .put("ref", JSONObject().put("session_id", "sid-card-auto"))
                                    else -> JSONObject()
                                }
                            },
                        ).apply {
                            resumeSnapshot =
                                JSONObject()
                                    .put("session_id", "sid-card-auto")
                                    .put("stored_session_id", "sid-card-auto")
                                    .put("replay_epoch", autoEpoch)
                                    .put("last_sequence", 0L)
                                    .put("subscription_id", "sub")
                                    .put("pending", JSONArray())
                                    .put("authority_epoch", 1L)
                                    .put("execution_generation", 1L)
                                    .put("queue_held", false)
                        }
                    h.connect.openHook = { _, _, _ -> autoFixture.attach() }
                    assertTrue(h.orchestrator.dispatchQueued(session, acceptedEntry))
                    withTimeout(5_000L) {
                        while (h.orchestrator.choicePhaseFor(session, "22:0") != ChoiceCardPhase.Accepted(0)) {
                            kotlinx.coroutines.delay(5L)
                        }
                    }
                    autoFixture.event(
                        "message.complete",
                        JSONObject()
                            .put("status", "complete")
                            .put("text", "ok")
                            .put("persisted_turn", JSONObject().put("final_assistant_row_id", 101L)),
                        seq = 1,
                        source = autoTarget,
                    )
                    session.runJob?.join()
                    assertEquals(ChoiceCardPhase.Accepted(0), h.orchestrator.choicePhaseFor(session, "22:0"))
                    session.live?.let { h.orchestrator.commitTurn(session, it) }

                    // Uncertain via automatic queue dispatch.
                    assertTrue(
                        session.saveComposer(
                            ComposerQueue(entries = listOf(QueuedPrompt("q-head-2", "head2")), paused = false),
                            draft = "keep",
                        ),
                    )
                    assertTrue(h.orchestrator.chooseCardOption(session, "22:1", card, "上海") {})
                    val uncertainEntry = session.queue.entries.last()
                    assertTrue(session.saveComposer(session.queue.remove("q-head-2")))
                    h.connect.openHook = { _, _, _ -> throw ApiException("timeout", maybeAccepted = true) }
                    assertTrue(h.orchestrator.dispatchQueued(session, uncertainEntry))
                    session.runJob?.join()
                    assertEquals(ChoiceCardPhase.Uncertain(1, uncertainEntry.id), h.orchestrator.choicePhaseFor(session, "22:1"))
                    session.live = null
                    session.nativePending = null

                    // Rejected via automatic queue dispatch unlocks Idle and enables SendOne retry on the returned entry.
                    assertTrue(
                        session.saveComposer(
                            ComposerQueue(entries = listOf(QueuedPrompt("q-head-3", "head3")), paused = false),
                            draft = "keep",
                        ),
                    )
                    assertTrue(h.orchestrator.chooseCardOption(session, "22:2", card, "北京") {})
                    val rejectedEntry = session.queue.entries.last()
                    assertTrue(session.saveComposer(session.queue.remove("q-head-3")))
                    h.connect.openHook = { _, _, _ -> throw ApiException("bad request", httpCode = 400, maybeAccepted = false) }
                    assertTrue(h.orchestrator.dispatchQueued(session, rejectedEntry))
                    session.runJob?.join()
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "22:2"))

                    // Steer settlement updates matching Enqueued entries (Rejected keeps Enqueued; Unknown->Uncertain; Accepted->Accepted).
                    assertTrue(
                        session.saveComposer(
                            ComposerQueue(entries = listOf(QueuedPrompt("q-head-4", "head4")), paused = false),
                            draft = "keep",
                        ),
                    )
                    assertTrue(h.orchestrator.chooseCardOption(session, "22:3", card, "北京") {})
                    val steerEntry = session.queue.entries.last()
                    h.state.onQueuedEntrySteerSettled?.invoke(session, steerEntry.id, steerEntry.choiceOrigin, SteerDelivery.Rejected)
                    assertEquals(ChoiceCardPhase.Enqueued(0, steerEntry.id), h.orchestrator.choicePhaseFor(session, "22:3"))
                    h.state.onQueuedEntrySteerSettled?.invoke(session, steerEntry.id, steerEntry.choiceOrigin, SteerDelivery.Unknown)
                    assertEquals(ChoiceCardPhase.Uncertain(0, steerEntry.id), h.orchestrator.choicePhaseFor(session, "22:3"))

                    assertTrue(h.orchestrator.chooseCardOption(session, "22:4", card, "上海") {})
                    val steerAccepted = session.queue.entries.last()
                    h.state.onQueuedEntrySteerSettled?.invoke(session, steerAccepted.id, steerAccepted.choiceOrigin, SteerDelivery.Accepted)
                    assertEquals(ChoiceCardPhase.Accepted(1), h.orchestrator.choicePhaseFor(session, "22:4"))
                    assertEquals("keep", session.input)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun queuedChoiceCardOriginPersistsAcrossColdRestartWithoutTextMatching(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    // Encode/decode round-trip and malformed rejection.
                    val origin = QueuedChoiceCardOrigin("alpha", "sid-origin", "srv:11:p0:0", 0)
                    val encoded =
                        ComposerQueue(
                            entries =
                                listOf(
                                    QueuedPrompt("q-origin", "北京", separateDraft = true, choiceOrigin = origin),
                                    QueuedPrompt("q-manual", "北京", separateDraft = true),
                                ),
                            paused = false,
                        ).encode()
                    val decoded = ComposerQueue.decode(encoded)
                    assertEquals(origin, decoded.entries[0].choiceOrigin)
                    assertNull(decoded.entries[1].choiceOrigin)
                    assertNull(
                        QueuedChoiceCardOrigin.decode(
                            JSONObject()
                                .put("profile", "")
                                .put("sessionId", "s")
                                .put("cardKey", "k")
                                .put("optionIndex", 0),
                        ),
                    )
                    assertNull(
                        QueuedChoiceCardOrigin.decode(
                            JSONObject()
                                .put("profile", "a")
                                .put("sessionId", "s")
                                .put("cardKey", "k")
                                .put("optionIndex", -1),
                        ),
                    )
                    assertNull(
                        QueuedChoiceCardOrigin.decode(
                            JSONObject()
                                .put("profile", "a")
                                .put("sessionId", "")
                                .put("cardKey", "k")
                                .put("optionIndex", 0),
                        ),
                    )
                    assertNull(
                        QueuedChoiceCardOrigin.decode(
                            JSONObject()
                                .put("profile", JSONObject.NULL)
                                .put("sessionId", "s")
                                .put("cardKey", "k")
                                .put("optionIndex", 0),
                        ),
                    )

                    // Persist enqueued choice card under first ChatState/TurnOrchestrator instance.
                    val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val firstState =
                        ChatState(ComposerDraftStore(prefs)).apply {
                            logged = true
                            authGeneration = 1
                        }
                    val firstPolicy = FakePolicy()
                    val firstGuard = RetirableTurnAccessGuard(firstState, 1, firstPolicy.snapshot())
                    val firstOrchestrator =
                        TurnOrchestrator(
                            firstGuard,
                            FakeSettlementPorts(firstState, scope, prefs, "acct-a"),
                            FakeConnectPorts(
                                firstState,
                                scope,
                                prefs,
                                displayAllowed = { firstGuard.canDisplayProfile(it) },
                                accountKey = "acct-a",
                            ),
                            FakeDispatchPorts(firstState, scope, prefs, "acct-a"),
                        )
                    val firstSession =
                        firstState.trackSession("sid-cold", "alpha", fromNativeCreate = true).apply {
                            saveComposer(ComposerQueue(entries = listOf(QueuedPrompt("q-lead", "lead")), paused = false), draft = "keep")
                        }
                    assertNull(
                        QueuedChoiceCardOrigin.decode(
                            JSONObject()
                                .put("profile", "a")
                                .put("sessionId", "s")
                                .put("cardKey", "hist:0:p0:0")
                                .put("optionIndex", 0),
                        ),
                    )
                    assertNull(
                        QueuedChoiceCardOrigin.decode(
                            JSONObject()
                                .put("profile", "a")
                                .put("sessionId", "s")
                                .put("cardKey", "idx:0:p0:0")
                                .put("optionIndex", 0),
                        ),
                    )
                    assertTrue(firstOrchestrator.chooseCardOption(firstSession, "srv:11:p0:0", card, "北京") {})
                    val persistedChoiceId =
                        firstSession.queue
                            .entries
                            .last()
                            .id
                    assertEquals(
                        origin.copy(sessionId = "sid-cold"),
                        firstSession.queue
                            .entries
                            .last()
                            .choiceOrigin,
                    )
                    assertTrue(firstSession.enqueuePrompt("北京", attachments = emptyList(), consumeDraft = false))

                    // Simulated cold restart: brand-new ChatState + TurnOrchestrator sharing only persisted prefs.
                    val coldState =
                        ChatState(ComposerDraftStore(prefs)).apply {
                            logged = true
                            authGeneration = 2
                        }
                    val coldPolicy = FakePolicy()
                    val coldGuard = RetirableTurnAccessGuard(coldState, 2, coldPolicy.snapshot())
                    val coldConnect =
                        FakeConnectPorts(
                            coldState,
                            scope,
                            prefs,
                            displayAllowed = { coldGuard.canDisplayProfile(it) },
                            accountKey = "acct-a",
                        )
                    val coldOrchestrator =
                        TurnOrchestrator(
                            coldGuard,
                            FakeSettlementPorts(coldState, scope, prefs, "acct-a"),
                            coldConnect,
                            FakeDispatchPorts(coldState, scope, prefs, "acct-a"),
                        )
                    val coldSession = coldState.trackSession("sid-cold", "alpha", fromNativeCreate = true)
                    coldState.currentKey = coldSession.key
                    assertEquals(3, coldSession.queue.entries.size)

                    // 1. Original card restores as Enqueued and rejects duplicate tap (no extra entry or send).
                    assertEquals(
                        ChoiceCardPhase.Enqueued(0, persistedChoiceId),
                        coldOrchestrator.choicePhaseFor(coldSession, "srv:11:p0:0"),
                    )
                    assertFalse(coldOrchestrator.chooseCardOption(coldSession, "srv:11:p0:0", card, "北京") {})
                    assertEquals(3, coldSession.queue.entries.size)
                    assertEquals(0, coldConnect.openCalls)

                    // 2. Distinct card with identical option text stays Idle and remains clickable.
                    assertEquals(ChoiceCardPhase.Idle, coldOrchestrator.choicePhaseFor(coldSession, "srv:12:p0:0"))
                    assertTrue(coldOrchestrator.chooseCardOption(coldSession, "srv:12:p0:0", card, "北京") {})
                    val secondCardEntry = coldSession.queue.entries.last()
                    assertEquals(4, coldSession.queue.entries.size)

                    // 3. Manual queued prompt "北京" (no choiceOrigin) never locks unrelated card "srv:13:p0:0".
                    assertEquals(ChoiceCardPhase.Idle, coldOrchestrator.choicePhaseFor(coldSession, "srv:13:p0:0"))

                    // 4. Different Bot or different sessionId with same cardKey stays Idle.
                    val otherBotSession = coldState.trackSession("sid-cold", "beta", fromNativeCreate = true)
                    val otherSidSession = coldState.trackSession("sid-other", "alpha", fromNativeCreate = true)
                    assertEquals(ChoiceCardPhase.Idle, coldOrchestrator.choicePhaseFor(otherBotSession, "srv:11:p0:0"))
                    assertEquals(ChoiceCardPhase.Idle, coldOrchestrator.choicePhaseFor(otherSidSession, "srv:11:p0:0"))

                    // 5. Removing restored entry unlocks srv:12:p0:0 back to Idle.
                    assertTrue(coldSession.saveComposer(coldSession.queue.remove(secondCardEntry.id)))
                    assertEquals(ChoiceCardPhase.Idle, coldOrchestrator.choicePhaseFor(coldSession, "srv:12:p0:0"))

                    // 6. Out-of-order automatic dispatch behind q-lead is refused; removing q-lead keeps srv:11:p0:0 Enqueued.
                    val rejectedOriginEntry =
                        coldSession.queue.entries.first { it.id == persistedChoiceId }
                    assertFalse(coldOrchestrator.dispatchQueued(coldSession, rejectedOriginEntry))
                    assertTrue(coldSession.saveComposer(coldSession.queue.remove("q-lead")))
                    assertEquals(
                        ChoiceCardPhase.Enqueued(0, persistedChoiceId),
                        coldOrchestrator.choicePhaseFor(coldSession, "srv:11:p0:0"),
                    )

                    // 403 maybeAccepted=false triggers real pre-submit refusal settlement (TurnConnectController:518) without manual clear.
                    coldConnect.openHook = { _, _, _ ->
                        throw ApiException("forbidden", httpCode = 403, maybeAccepted = false)
                    }
                    assertTrue(coldOrchestrator.dispatchQueued(coldSession, rejectedOriginEntry))
                    coldSession.runJob?.join()
                    coldSession.live?.takeIf { it.finished }?.let { coldOrchestrator.commitTurn(coldSession, it) }
                    assertEquals(ChoiceCardPhase.Idle, coldOrchestrator.choicePhaseFor(coldSession, "srv:11:p0:0"))
                    assertTrue(coldSession.queue.entries.any { it.id == persistedChoiceId })

                    // Retry via chooseCardOption uses SendOne on the exact rejected entry and settles Accepted.
                    val autoEpoch = "0123456789abcdef0123456789abcdef"
                    val autoTarget = RunningTarget("alpha", "sid-cold", autoEpoch, NativeAdmission("adm-cold-1", 1L))
                    val autoFixture =
                        AuthoritySocketFixture(
                            owner = NativeUploadOwner("acct-a", "alpha"),
                            target = autoTarget,
                            reply = { method, _ ->
                                when (method) {
                                    "prompt.submit", "prompt.receipt" ->
                                        JSONObject()
                                            .put("status", "accepted")
                                            .put("admission_id", "adm-cold-1")
                                            .put("execution_generation", 1L)
                                            .put("replay_epoch", autoEpoch)
                                            .put("ref", JSONObject().put("session_id", "sid-cold"))
                                    else -> JSONObject()
                                }
                            },
                        ).apply {
                            resumeSnapshot =
                                JSONObject()
                                    .put("session_id", "sid-cold")
                                    .put("stored_session_id", "sid-cold")
                                    .put("replay_epoch", autoEpoch)
                                    .put("last_sequence", 0L)
                                    .put("subscription_id", "sub")
                                    .put("pending", JSONArray())
                                    .put("authority_epoch", 1L)
                                    .put("execution_generation", 1L)
                                    .put("queue_held", false)
                        }
                    coldConnect.openHook = { _, _, _ -> autoFixture.attach() }
                    val retrySettled = mutableListOf<ChoiceSelectionOutcome>()
                    assertTrue(
                        coldOrchestrator.chooseCardOption(coldSession, "srv:11:p0:0", card, "北京") {
                            retrySettled += it
                        },
                    )
                    withTimeout(5_000L) {
                        while (coldOrchestrator.choicePhaseFor(coldSession, "srv:11:p0:0") != ChoiceCardPhase.Accepted(0)) {
                            kotlinx.coroutines.delay(5L)
                        }
                    }
                    autoFixture.event(
                        "message.complete",
                        JSONObject()
                            .put("status", "complete")
                            .put("text", "ok")
                            .put("persisted_turn", JSONObject().put("final_assistant_row_id", 201L)),
                        seq = 1,
                        source = autoTarget,
                    )
                    coldSession.runJob?.join()
                    assertEquals(listOf(ChoiceSelectionOutcome.Accepted), retrySettled)
                    assertEquals(ChoiceCardPhase.Accepted(0), coldOrchestrator.choicePhaseFor(coldSession, "srv:11:p0:0"))
                    assertEquals("keep", coldSession.input)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun choiceCardKeysSeparatePartsDetachOnEditSurviveServerIdBackfillAndRestoreUncertain(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    // #1858(2): distinct documentPart values produce distinct card keys even at offset 0.
                    val partA = assistantChoiceCardKey("srv:11", 0, 0)
                    val partB = assistantChoiceCardKey("srv:11", 2, 0)
                    assertEquals("srv:11:p0:0", partA)
                    assertEquals("srv:11:p2:0", partB)

                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val session =
                        h.state.trackSession("sid-edge", "alpha", fromNativeCreate = true).apply {
                            saveComposer(ComposerQueue(entries = listOf(QueuedPrompt("q-lead", "lead")), paused = false), draft = "keep")
                        }
                    h.state.currentKey = session.key

                    assertTrue(h.orchestrator.chooseCardOption(session, partA, card, "北京") {})
                    assertTrue(h.orchestrator.chooseCardOption(session, partB, card, "上海") {})
                    assertEquals(3, session.queue.entries.size)

                    // #1858(3): unchanged edit and reorder keep choiceOrigin; text edit clears origin & resets card to Idle.
                    val entryA = session.queue.entries[1]
                    assertTrue(session.saveComposer(session.queue.edit(entryA.id, "北京")))
                    assertEquals(ChoiceCardPhase.Enqueued(0, entryA.id), h.orchestrator.choicePhaseFor(session, partA))
                    session.moveQueuedPrompt(entryA.id, session.queue.entries[2].id)
                    assertEquals(ChoiceCardPhase.Enqueued(0, entryA.id), h.orchestrator.choicePhaseFor(session, partA))

                    val editedQueue = session.queue.edit(entryA.id, "广州")
                    assertNull(editedQueue.entries.first { it.id == entryA.id }.choiceOrigin)
                    assertTrue(session.saveComposer(editedQueue))
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, partA))

                    // #1861: failed edit via composerQueueActions uses rollbackOnFailure=true so a later apply()
                    // never flushes unconfirmed text on reboot, preserving old text and choiceOrigin until retry succeeds.
                    val entryB = session.queue.entries.first { it.choiceOrigin?.cardKey == partB }
                    val tempRoot =
                        java.nio.file.Files
                            .createTempDirectory("queue-edit-rollback")
                            .toFile()
                    try {
                        val device = DeliveryPersistenceTest.Device(tempRoot)
                        val devicePrefs = device.getSharedPreferences("drafts", 0)
                        val deviceStore = ComposerDraftStore(devicePrefs)
                        val editSlot = localSessionSlot("alpha", "sid-edge", localArchive = false)
                        assertTrue(deviceStore.save(editSlot, session.queue, session.input, session.draftAttachments))
                        session.bindDraft(deviceStore, editSlot)
                        assertFalse(session.queue.paused)
                        val boundB = session.queue.entries.first { it.id == entryB.id }
                        assertEquals("上海", boundB.text)
                        assertEquals(partB, boundB.choiceOrigin?.cardKey)

                        device.failures = 1
                        composerQueueActions(h.state, session).edit(entryB.id, "深圳")
                        assertTrue(session.feedback.hasIssue(SessionIssue.DraftStore))
                        // Notice/secondary write triggers apply() after failed commit().
                        devicePrefs.edit().putString("other_key", "other_value").apply()
                        assertEquals(ChoiceCardPhase.Enqueued(1, entryB.id), h.orchestrator.choicePhaseFor(session, partB))
                        val currentB = session.queue.entries.first { it.id == entryB.id }
                        assertEquals("上海", currentB.text)

                        val rebootedPrefs = device.reboot().getSharedPreferences("drafts", 0)
                        val rebootedEntry =
                            ComposerDraftStore(rebootedPrefs)
                                .readQueue(editSlot)
                                .entries
                                .first { it.id == entryB.id }
                        assertEquals("上海", rebootedEntry.text)
                        assertEquals(partB, rebootedEntry.choiceOrigin?.cardKey)

                        // Retry succeeds and detaches choiceOrigin cleanly.
                        composerQueueActions(h.state, session).edit(entryB.id, "深圳")
                        assertFalse(session.feedback.hasIssue(SessionIssue.DraftStore))
                        assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, partB))
                        val retriedB = session.queue.entries.first { it.id == entryB.id }
                        assertEquals("深圳", retriedB.text)
                        assertNull(retriedB.choiceOrigin)
                    } finally {
                        tempRoot.deleteRecursively()
                    }

                    // #1859(A): loc/adm <-> srv backfill preserves lock, upgrade persists srv key, hist/idx are not persisted.
                    val rekeySession =
                        h.state.trackSession("sid-rekey", "alpha", fromNativeCreate = true).apply {
                            messages =
                                listOf(
                                    ChatMsg(
                                        "assistant",
                                        listOf(Part.Text("A")),
                                        localSubmissionId = "loc-42",
                                        nativeAdmissionId = "adm-42",
                                    ),
                                    ChatMsg("assistant", listOf(Part.Text("B")), serverId = 100L),
                                )
                            saveComposer(ComposerQueue(entries = listOf(QueuedPrompt("q-lead-r", "lead")), paused = false), draft = "keep")
                        }
                    assertTrue(h.orchestrator.chooseCardOption(rekeySession, "loc:loc-42:p0:0", card, "北京") {})
                    assertTrue(h.orchestrator.chooseCardOption(rekeySession, "hist:0:p0:0", card, "上海") {})
                    assertNull(
                        rekeySession.queue.entries
                            .last()
                            .choiceOrigin,
                    )
                    rekeySession.messages =
                        listOf(
                            rekeySession.messages[0].copy(serverId = 99L),
                            rekeySession.messages[1],
                        )
                    assertTrue(h.orchestrator.choicePhaseFor(rekeySession, "adm:adm-42:p0:0") is ChoiceCardPhase.Enqueued)
                    val rekeyed = h.orchestrator.choicePhaseFor(rekeySession, "srv:99:p0:0")
                    assertTrue(rekeyed is ChoiceCardPhase.Enqueued)
                    assertFalse(h.orchestrator.chooseCardOption(rekeySession, "srv:99:p0:0", card, "北京") {})
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(rekeySession, "srv:100:p0:0"))
                    val upgraded = rekeySession.queue.upgradeChoiceOriginServerId("adm-42", 99L, setOf("loc-42"))
                    assertEquals(
                        "srv:99:p0:0",
                        upgraded.entries
                            .first { it.text == "北京" }
                            .choiceOrigin
                            ?.cardKey,
                    )
                    assertTrue(rekeySession.saveComposer(upgraded))

                    // #1859(B): uncertain queued entry with verified origin restores as Uncertain, not Enqueued.
                    val uncertainQueue =
                        ComposerQueue(
                            entries =
                                listOf(
                                    QueuedPrompt(
                                        id = "q-unc",
                                        text = "北京",
                                        uncertain = true,
                                        separateDraft = true,
                                        choiceOrigin = QueuedChoiceCardOrigin("alpha", "sid-rekey", "srv:99:p0:0", 0),
                                    ),
                                ),
                            paused = true,
                        )
                    assertTrue(rekeySession.saveComposer(uncertainQueue))
                    val coldState =
                        ChatState(ComposerDraftStore(h.prefs)).apply {
                            logged = true
                            authGeneration = 2
                        }
                    val coldGuard = RetirableTurnAccessGuard(coldState, 2, FakePolicy().snapshot())
                    val coldOrchestrator =
                        TurnOrchestrator(
                            coldGuard,
                            FakeSettlementPorts(coldState, scope, h.prefs, "acct-a"),
                            FakeConnectPorts(
                                coldState,
                                scope,
                                h.prefs,
                                displayAllowed = { coldGuard.canDisplayProfile(it) },
                                accountKey = "acct-a",
                            ),
                            FakeDispatchPorts(coldState, scope, h.prefs, "acct-a"),
                        )
                    val coldRekey = coldState.trackSession("sid-rekey", "alpha", fromNativeCreate = true)
                    assertEquals(ChoiceCardPhase.Uncertain(0, "q-unc"), coldOrchestrator.choicePhaseFor(coldRekey, "srv:99:p0:0"))
                    assertFalse(coldOrchestrator.chooseCardOption(coldRekey, "srv:99:p0:0", card, "北京") {})
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun directChoiceCardRefusalCommitsFinishedTurnBeforeRetry(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val sid = "sid-card-refusal-retry"
                    val epoch = "0123456789abcdef0123456789abcdef"
                    val savedReply =
                        DraftReply(
                            profile = "alpha",
                            sessionId = sid,
                            message = MessageReply("assistant", "历史选项说明", 11L, "msg-11"),
                        )
                    val savedRefs =
                        ReferenceSelection(
                            target = ReferenceTarget(profile = "alpha", project = "proj-choice", session = sid),
                            items = listOf(SessionReference(id = "sid-ref-direct", title = "直发引用标题")),
                        )
                    val session =
                        h.state.trackSession(sid, "alpha", fromNativeCreate = true).apply {
                            saveComposer(
                                ComposerQueue(draftReply = savedReply, draftReferences = savedRefs),
                                draft = "北京",
                            )
                        }
                    h.state.currentKey = session.key

                    val submitAttempts = AtomicInteger(0)
                    val target = RunningTarget("alpha", sid, epoch, NativeAdmission("adm-retry-2", 2L))
                    h.connect.openHook = { _, _, _ ->
                        val fixture =
                            AuthoritySocketFixture(
                                owner = NativeUploadOwner("acct-a", "alpha"),
                                target = target,
                                reply = { method, _ ->
                                    when (method) {
                                        "prompt.submit" -> {
                                            val attempt = submitAttempts.incrementAndGet()
                                            if (attempt == 1) {
                                                throw NativeGatewayRpcException(-32602, "invalid_params")
                                            }
                                            JSONObject()
                                                .put("status", "accepted")
                                                .put("admission_id", "adm-retry-2")
                                                .put("execution_generation", 2L)
                                                .put("replay_epoch", epoch)
                                                .put("ref", JSONObject().put("session_id", sid))
                                        }
                                        "prompt.receipt" ->
                                            JSONObject()
                                                .put("status", "accepted")
                                                .put("admission_id", "adm-retry-2")
                                                .put("execution_generation", 2L)
                                                .put("replay_epoch", epoch)
                                                .put("ref", JSONObject().put("session_id", sid))
                                        else -> JSONObject()
                                    }
                                },
                            ).apply {
                                resumeSnapshot =
                                    JSONObject()
                                        .put("session_id", sid)
                                        .put("stored_session_id", sid)
                                        .put("replay_epoch", epoch)
                                        .put("last_sequence", 0L)
                                        .put("subscription_id", "sub")
                                        .put("pending", JSONArray())
                                        .put("authority_epoch", 1L)
                                        .put("execution_generation", 1L)
                                        .put("queue_held", false)
                            }
                        fixture.attach()
                    }

                    val settled1 = mutableListOf<ChoiceSelectionOutcome>()
                    assertTrue(h.orchestrator.chooseCardOption(session, "25:0", card, "北京") { settled1 += it })
                    session.runJob?.join()
                    assertEquals(1, submitAttempts.get())
                    assertEquals(listOf(ChoiceSelectionOutcome.Rejected), settled1)
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "25:0"))
                    // Pre-admission refusal leaves a finished non-null LiveTurn until committed.
                    assertNotNull(session.live)
                    assertTrue(session.live!!.finished)
                    val returnedEntry = session.queue.entries.single()
                    assertEquals("北京", returnedEntry.text)
                    assertTrue(returnedEntry.separateDraft)

                    // #1872: With the refused option still in the paused queue, tapping a different
                    // option must be blocked locally without silently dispatching either entry.
                    val settledOther = mutableListOf<ChoiceSelectionOutcome>()
                    assertFalse(h.orchestrator.chooseCardOption(session, "25:0", card, "上海") { settledOther += it })
                    assertEquals(1, submitAttempts.get())
                    assertTrue(settledOther.isEmpty())
                    assertEquals(listOf("北京"), session.queue.entries.map { it.text })
                    assertTrue(session.queue.paused)
                    assertEquals(ChoiceCardPhase.Idle, h.orchestrator.choicePhaseFor(session, "25:0"))

                    val settled2 = mutableListOf<ChoiceSelectionOutcome>()
                    assertTrue(h.orchestrator.chooseCardOption(session, "25:0", card, "北京") { settled2 += it })
                    withTimeout(5_000L) {
                        while (settled2.isEmpty()) kotlinx.coroutines.delay(5L)
                    }
                    assertEquals(2, submitAttempts.get())
                    assertEquals(listOf(ChoiceSelectionOutcome.Accepted), settled2)
                    assertEquals(ChoiceCardPhase.Accepted(0), h.orchestrator.choicePhaseFor(session, "25:0"))
                    assertEquals("北京", session.input)
                    assertEquals(savedReply, session.queue.draftReply)
                    assertEquals(savedRefs, session.queue.draftReferences)
                    assertTrue(session.queue.entries.isEmpty())
                    val activeTurn = session.live
                    assertNotNull(activeTurn)
                    h.state.turnExecution.invalidateAndCancel(session, expectedTurn = activeTurn!!)
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun steerUnknownChoiceCardReviewedAndSendOneAcceptedTransitionsToAccepted(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val sid = "sid-steer-unc-sendone"
                    val epoch = "0123456789abcdef0123456789abcdef"
                    val session =
                        h.state.trackSession(sid, "alpha", fromNativeCreate = true).apply {
                            saveComposer(
                                ComposerQueue(entries = listOf(QueuedPrompt("q-head", "head")), paused = false),
                                draft = "keep-draft",
                            )
                        }
                    h.state.currentKey = session.key
                    assertTrue(h.orchestrator.chooseCardOption(session, "srv:41:p0:0", card, "北京") {})
                    val steerEntry = session.queue.entries.last()
                    // Simulate steer returning Unknown while the entry remains queued with uncertain = true.
                    assertTrue(
                        session.saveComposer(
                            session.queue
                                .remove("q-head")
                                .copy(
                                    entries =
                                        session.queue.entries
                                            .filterNot { it.id == "q-head" }
                                            .map { if (it.id == steerEntry.id) it.copy(uncertain = true) else it },
                                    paused = true,
                                ),
                        ),
                    )
                    h.state.onQueuedEntrySteerSettled?.invoke(session, steerEntry.id, steerEntry.choiceOrigin, SteerDelivery.Unknown)
                    assertEquals(
                        ChoiceCardPhase.Uncertain(0, steerEntry.id),
                        h.orchestrator.choicePhaseFor(session, "srv:41:p0:0"),
                    )
                    // A mismatched entryId must never overwrite an unrelated Uncertain entry.
                    h.state.onQueuedEntrySteerSettled?.invoke(session, "other-id", null, SteerDelivery.Accepted)
                    assertEquals(
                        ChoiceCardPhase.Uncertain(0, steerEntry.id),
                        h.orchestrator.choicePhaseFor(session, "srv:41:p0:0"),
                    )
                    // User marks entry reviewed, then sends via SendOne -> Accepted transitions ? -> ✓.
                    assertTrue(session.saveComposer(session.queue.reviewed(steerEntry.id)))
                    val reviewedEntry = session.queue.entries.single { it.id == steerEntry.id }
                    assertFalse(reviewedEntry.uncertain)
                    val sendOneAction = requireNotNull(h.dispatch.buildSingleQueueAction(session, reviewedEntry))
                    val target = RunningTarget("alpha", sid, epoch, NativeAdmission("adm-unc-1", 1L))
                    val fixture =
                        AuthoritySocketFixture(
                            owner = NativeUploadOwner("acct-a", "alpha"),
                            target = target,
                            reply = { method, _ ->
                                when (method) {
                                    "prompt.submit", "prompt.receipt" ->
                                        JSONObject()
                                            .put("status", "accepted")
                                            .put("admission_id", target.admission.id)
                                            .put("execution_generation", 1L)
                                            .put("replay_epoch", epoch)
                                            .put("ref", JSONObject().put("session_id", sid))
                                    else -> JSONObject()
                                }
                            },
                        )
                    fixture.resumeSnapshot =
                        JSONObject()
                            .put("session_id", sid)
                            .put("stored_session_id", sid)
                            .put("replay_epoch", epoch)
                            .put("last_sequence", 0L)
                            .put("subscription_id", "sub")
                            .put("pending", JSONArray())
                            .put("authority_epoch", 1L)
                            .put("execution_generation", 1L)
                            .put("queue_held", false)
                    h.connect.openHook = { _, _, _ -> fixture.attach() }
                    assertTrue(h.orchestrator.dispatchQueued(session, reviewedEntry, singleEntry = sendOneAction))
                    withTimeout(5_000L) {
                        while (h.orchestrator.choicePhaseFor(session, "srv:41:p0:0") != ChoiceCardPhase.Accepted(0)) {
                            kotlinx.coroutines.delay(5L)
                        }
                    }
                    assertEquals(ChoiceCardPhase.Accepted(0), h.orchestrator.choicePhaseFor(session, "srv:41:p0:0"))
                    assertEquals("keep-draft", session.input)
                    session.live?.let { h.state.turnExecution.invalidateAndCancel(session, expectedTurn = it) }

                    // Cold-restart restore of uncertain queued entry -> reviewed -> SendOne accepted -> Accepted.
                    val coldEntryId = "q-unc-cold-send"
                    val coldOrigin = QueuedChoiceCardOrigin("alpha", "sid-unc-cold", "srv:52:p0:0", 1)
                    val coldSourceSession = h.state.trackSession("sid-unc-cold", "alpha", fromNativeCreate = true)
                    assertTrue(
                        coldSourceSession.saveComposer(
                            ComposerQueue(
                                entries =
                                    listOf(
                                        QueuedPrompt(
                                            id = coldEntryId,
                                            text = "上海",
                                            uncertain = true,
                                            separateDraft = true,
                                            choiceOrigin = coldOrigin,
                                        ),
                                    ),
                                paused = true,
                            ),
                        ),
                    )
                    val coldState =
                        ChatState(ComposerDraftStore(h.prefs)).apply {
                            logged = true
                            authGeneration = 2
                        }
                    val coldGuard = RetirableTurnAccessGuard(coldState, 2, FakePolicy().snapshot())
                    val coldConnect =
                        FakeConnectPorts(
                            coldState,
                            scope,
                            h.prefs,
                            displayAllowed = { coldGuard.canDisplayProfile(it) },
                            accountKey = "acct-a",
                        )
                    val coldDispatch = FakeDispatchPorts(coldState, scope, h.prefs, "acct-a")
                    val coldOrchestrator =
                        TurnOrchestrator(
                            coldGuard,
                            FakeSettlementPorts(coldState, scope, h.prefs, "acct-a"),
                            coldConnect,
                            coldDispatch,
                        )
                    val coldSession = coldState.trackSession("sid-unc-cold", "alpha", fromNativeCreate = true)
                    coldState.currentKey = coldSession.key
                    assertEquals(
                        ChoiceCardPhase.Uncertain(1, coldEntryId),
                        coldOrchestrator.choicePhaseFor(coldSession, "srv:52:p0:0"),
                    )
                    assertTrue(coldSession.saveComposer(coldSession.queue.reviewed(coldEntryId)))
                    val coldReviewed = coldSession.queue.entries.single { it.id == coldEntryId }
                    val coldSendOne = requireNotNull(coldDispatch.buildSingleQueueAction(coldSession, coldReviewed))
                    val coldTarget = RunningTarget("alpha", "sid-unc-cold", epoch, NativeAdmission("adm-unc-2", 1L))
                    val coldFixture =
                        AuthoritySocketFixture(
                            owner = NativeUploadOwner("acct-a", "alpha"),
                            target = coldTarget,
                            reply = { method, _ ->
                                when (method) {
                                    "prompt.submit", "prompt.receipt" ->
                                        JSONObject()
                                            .put("status", "accepted")
                                            .put("admission_id", coldTarget.admission.id)
                                            .put("execution_generation", 1L)
                                            .put("replay_epoch", epoch)
                                            .put("ref", JSONObject().put("session_id", "sid-unc-cold"))
                                    else -> JSONObject()
                                }
                            },
                        )
                    coldFixture.resumeSnapshot =
                        JSONObject()
                            .put("session_id", "sid-unc-cold")
                            .put("stored_session_id", "sid-unc-cold")
                            .put("replay_epoch", epoch)
                            .put("last_sequence", 0L)
                            .put("subscription_id", "sub")
                            .put("pending", JSONArray())
                            .put("authority_epoch", 1L)
                            .put("execution_generation", 1L)
                            .put("queue_held", false)
                    coldConnect.openHook = { _, _, _ -> coldFixture.attach() }
                    assertTrue(coldOrchestrator.dispatchQueued(coldSession, coldReviewed, singleEntry = coldSendOne))
                    withTimeout(5_000L) {
                        while (coldOrchestrator.choicePhaseFor(coldSession, "srv:52:p0:0") != ChoiceCardPhase.Accepted(1)) {
                            kotlinx.coroutines.delay(5L)
                        }
                    }
                    assertEquals(ChoiceCardPhase.Accepted(1), coldOrchestrator.choicePhaseFor(coldSession, "srv:52:p0:0"))
                    coldSession.live?.let { coldState.turnExecution.invalidateAndCancel(coldSession, expectedTurn = it) }

                    // A stale choiceOrigin with a different entryId must never hijack an active Enqueued entry.
                    val guardSession =
                        h.state.trackSession("sid-enq-guard", "alpha", fromNativeCreate = true).apply {
                            saveComposer(
                                ComposerQueue(entries = listOf(QueuedPrompt("q-guard-head", "head")), paused = false),
                            )
                        }
                    h.state.currentKey = guardSession.key
                    assertTrue(h.orchestrator.chooseCardOption(guardSession, "srv:63:p0:0", card, "上海") {})
                    val activeEntryId =
                        guardSession.queue.entries
                            .last()
                            .id
                    assertEquals(
                        ChoiceCardPhase.Enqueued(1, activeEntryId),
                        h.orchestrator.choicePhaseFor(guardSession, "srv:63:p0:0"),
                    )
                    val staleOrigin = QueuedChoiceCardOrigin("alpha", "sid-enq-guard", "srv:63:p0:0", 0)
                    h.state.onQueuedEntrySteerSettled?.invoke(
                        guardSession,
                        "stale-other-entry",
                        staleOrigin,
                        SteerDelivery.Accepted,
                    )
                    assertEquals(
                        ChoiceCardPhase.Enqueued(1, activeEntryId),
                        h.orchestrator.choicePhaseFor(guardSession, "srv:63:p0:0"),
                    )
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun chooseCardOptionPreAdmissionRefusalReleasesExecutionOwnerBeforeOnSettledRetry(): Unit =
        runBlocking {
            withTimeout(10_000L) {
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val h = Harness(scope)
                    val epoch = "0123456789abcdef0123456789abcdef"
                    val sid = "sid-refusal-release"
                    val card = AssistantCard.Choices("出发城市", listOf("北京", "上海"))
                    val session =
                        h.state.trackSession(sid, "alpha", fromNativeCreate = true).apply {
                            saveComposer(ComposerQueue(), draft = "北京")
                        }
                    h.state.currentKey = session.key

                    val submitAttempts = AtomicInteger(0)
                    val target = RunningTarget("alpha", sid, epoch, NativeAdmission("adm-sync-retry-2", 2L))
                    h.connect.openHook = { _, _, _ ->
                        AuthoritySocketFixture(
                            owner = NativeUploadOwner("acct-a", "alpha"),
                            target = target,
                            reply = { method, _ ->
                                when (method) {
                                    "prompt.submit" -> {
                                        val attempt = submitAttempts.incrementAndGet()
                                        if (attempt == 1) {
                                            throw NativeGatewayRpcException(-32602, "invalid_params")
                                        }
                                        JSONObject()
                                            .put("status", "accepted")
                                            .put("admission_id", "adm-sync-retry-2")
                                            .put("execution_generation", 2L)
                                            .put("replay_epoch", epoch)
                                            .put("ref", JSONObject().put("session_id", sid))
                                    }
                                    "prompt.receipt" ->
                                        JSONObject()
                                            .put("status", "accepted")
                                            .put("admission_id", "adm-sync-retry-2")
                                            .put("execution_generation", 2L)
                                            .put("replay_epoch", epoch)
                                            .put("ref", JSONObject().put("session_id", sid))
                                    else -> JSONObject()
                                }
                            },
                        ).apply {
                            resumeSnapshot =
                                JSONObject()
                                    .put("session_id", sid)
                                    .put("stored_session_id", sid)
                                    .put("replay_epoch", epoch)
                                    .put("last_sequence", 0L)
                                    .put("subscription_id", "sub")
                                    .put("pending", JSONArray())
                                    .put("authority_epoch", 1L)
                                    .put("execution_generation", 1L)
                                    .put("queue_held", false)
                        }.attach()
                    }

                    val retryDone = CompletableDeferred<ChoiceSelectionOutcome>()
                    val firstSettled = CompletableDeferred<ChoiceSelectionOutcome>()
                    var sawFinishedOrNullLive = false
                    var sawInactiveRunJob = false
                    var sawNoActiveOwner = false
                    var sawReturnedEntry = false
                    var retryStarted = false
                    assertTrue(
                        h.orchestrator.chooseCardOption(session, "26:0", card, "北京") { outcome ->
                            if (outcome == ChoiceSelectionOutcome.Rejected) {
                                sawFinishedOrNullLive = session.live == null || session.live?.finished == true
                                sawInactiveRunJob = session.runJob?.isActive != true
                                sawNoActiveOwner = !h.state.turnExecution.hasActiveOwner(session)
                                sawReturnedEntry =
                                    session.queue.entries.singleOrNull()?.let {
                                        it.text == "北京" && it.separateDraft
                                    } == true
                                retryStarted =
                                    h.orchestrator.chooseCardOption(session, "26:0", card, "北京") { second ->
                                        retryDone.complete(second)
                                    }
                            }
                            firstSettled.complete(outcome)
                        },
                    )

                    assertEquals(ChoiceSelectionOutcome.Rejected, firstSettled.await())
                    assertTrue(sawFinishedOrNullLive)
                    assertTrue(sawInactiveRunJob)
                    assertTrue(sawNoActiveOwner)
                    assertTrue(sawReturnedEntry)
                    assertTrue(retryStarted)
                    assertEquals(ChoiceSelectionOutcome.Accepted, retryDone.await())
                    assertEquals(2, submitAttempts.get())
                    assertEquals(ChoiceCardPhase.Accepted(0), h.orchestrator.choicePhaseFor(session, "26:0"))
                    session.live?.let { h.state.turnExecution.invalidateAndCancel(session, expectedTurn = it) }
                } finally {
                    scope.cancel()
                }
            }
        }
}
