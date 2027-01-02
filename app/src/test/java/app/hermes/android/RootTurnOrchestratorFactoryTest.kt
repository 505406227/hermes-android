package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class RootTurnOrchestratorFactoryTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private lateinit var state: ChatState

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        state =
            ChatState(ComposerDraftStore(prefs)).apply {
                logged = true
                authGeneration = 4
            }
    }

    @After
    fun tearDown() {
        state.appScope.cancel()
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun policy(
        primaryBot: String? = "alpha",
        routeEpoch: Long = 10L,
        canDisplay: Boolean = true,
        canChat: Boolean = true,
        directoryDenied: Boolean = false,
        awaitingDirectoryCheck: Boolean = false,
    ): TurnLivePolicySnapshot =
        TurnLivePolicySnapshot(
            isActivityStarted = { true },
            primaryBot = primaryBot,
            dashboardAccount = null,
            minimal = false,
            canDisplayProfile = { canDisplay },
            canChat = { canChat },
            isSessionDenied = { false },
            isSessionHidden = { _, _ -> false },
            isAttachmentHidden = { _, _ -> false },
            crossesForkBoundary = { false },
            crossesDirectoryForkBoundary = { false },
            isDirectoryVerified = { true },
            avatarGrant = { 1L },
            canReceiveChat = { _, _ -> canChat },
            captureSessionEpoch = { 1L },
            isSessionEpochCurrent = { _, epoch -> epoch == 1L },
            isServerQueueHeld = { false },
            isServerQueueResuming = { false },
            hasVerifiedWritableSource = { true },
            canEditTarget = { true },
            hasGroupRoom = { false },
            routeEpoch = { routeEpoch },
            isSingleEntryActive = { _, _ -> true },
            isSingleEntryStillSending = { _, _, _, _ -> true },
            mayDispatchRetryTicket = { _, _ -> true },
            isDirectoryArchived = { false },
            isDirectoryDenied = { directoryDenied },
            isProfileChatUnavailable = { false },
            isAwaitingDirectoryCheck = { awaitingDirectoryCheck },
            isAwaitingRecovery = { false },
            isHistoryProfileAllowed = { true },
            isStructuredReplyAllowed = { true },
            isReferenceAllowed = { true },
            allowsPhoneLocation = { _, _ -> false },
            matchesPromptSnapshot = { _, _, _, _ -> true },
            isInChatDestination = { true },
            isWorkspaceOpen = { false },
        )

    private class StubSettlementPorts(
        override val state: ChatState,
        override val scope: CoroutineScope,
        override val prefs: SharedPreferences,
        override val ownerIdentity: () -> String,
        private val onNotifyDirectory: (String?) -> Unit = {},
    ) : TurnSettlementPorts {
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
        ) = Unit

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
        ): NativeSubagentCursor? = null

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

        override fun notifyDirectoryChanged(profile: String?) = onNotifyDirectory(profile)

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
        ) = Unit

        override fun persistWorkspace(
            sync: Boolean,
            editComposer: ((SharedPreferences.Editor) -> Unit)?,
        ): Boolean = true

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
        ): Boolean = false

        override fun reviewObservedPrompt(
            s: SessionState,
            turn: LiveTurn,
            finish: (NativeCompletion) -> Unit,
            unauthorized: (Int) -> Unit,
        ): Boolean = false

        override fun reviewDetachedPrompt(
            s: SessionState,
            turn: LiveTurn,
            manual: Boolean,
            persist: () -> Boolean,
            finish: (NativeCompletion) -> Unit,
            unauthorized: (Int) -> Unit,
        ): Boolean = false

        override fun serverQueueSupportsHold(sessionKey: String): Boolean = false

        override fun markServerQueueTemporarilyHeld(sessionKey: String) = Unit

        override fun evaluateRetryLast(
            s: SessionState,
            turn: LiveTurn,
            action: NativeRecoveryAction,
            request: RetryLastRequest,
        ): RetryLastPlan = RetryLastPlan.Ignore

        override fun handle401(genAtRequest: Int) = Unit
    }

    private class StubConnectPorts(
        override val state: ChatState,
        override val scope: CoroutineScope,
        override val prefs: SharedPreferences,
        override val accountKey: String,
        override val ownerIdentity: () -> String,
    ) : TurnConnectPorts {
        override fun gatewayAuthGeneration(profile: String): Long = 1L

        override suspend fun openGateway(
            profile: String,
            expectedAuthentication: Long,
            reconnect: NativeReplayCursor?,
        ): NativeGatewayConnection = error("Unused in factory lifecycle test")

        override fun socketRouteEpoch(profile: String): Long = 1L

        override fun checkUserOpening(
            profile: String,
            sessionId: String,
        ) = Unit

        override suspend fun requireAuthorized(profile: String) = Unit

        override fun onContractObserved(
            profile: String,
            contract: NativeChatContract,
        ) = Unit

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

        override fun persistWorkspace(sync: Boolean): Boolean = true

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

        override fun handle401(genAtRequest: Int) = Unit

        override fun reportChatRouteFailure(
            profile: String,
            error: Exception,
            creating: Boolean,
            expectedGrant: Long,
        ) = Unit

        override fun recordSubmissionFailure(
            s: SessionState,
            turn: LiveTurn,
            pending: NativeCheckpoint,
            error: Exception,
            safe: Boolean,
            submissionId: String,
        ) = Unit

        override fun clearRevokedSession(s: SessionState) = Unit

        override fun mergeResolvedAliasShell(
            s: SessionState,
            same: SessionState,
            cancelDuplicate: (SessionState) -> Unit,
        ): String? = null

        override fun branchPrefs(profile: String?): SharedPreferences = prefs

        override fun launchForkConfirm(work: suspend () -> Unit): Job = Job().apply { complete() }
    }

    private class StubDispatchPorts(
        override val state: ChatState,
        override val scope: CoroutineScope,
        override val prefs: SharedPreferences,
        override val accountKey: String,
    ) : TurnDispatchPorts {
        override val mobileActions: MobileActionChat? = null

        override fun captureProjectOpeningGuard(opening: ProjectOpening): () -> Boolean = { true }

        override fun persistWorkspace(
            sync: Boolean,
            editComposer: ((SharedPreferences.Editor) -> Unit)?,
        ): Boolean = true

        override fun sendGroup(
            s: SessionState,
            text: String,
            files: List<ComposerAttachment>,
            consumeDraft: Boolean,
            finishEdit: (Boolean) -> Unit,
        ): Boolean = false

        override fun inputHistoryFor(target: SessionState): ComposerHistory? = null

        override fun captureArtifactSource(s: SessionState): ReplyArtifactSource? = null

        override fun findSubmissionDraft(
            profile: String?,
            key: String,
            text: String,
            files: List<ComposerAttachment>,
            firstTurn: FirstTurnModel?,
        ): PendingDraft? = null

        override fun chatContract(profile: String?): NativeChatContract? = null

        override fun setChatContract(
            profile: String,
            contract: NativeChatContract,
        ) = Unit

        override suspend fun preparePhonePrompt(
            session: SessionState,
            profile: String,
            first: Boolean,
            onOrdinary: (PhonePromptPreview, String?) -> Unit,
        ): PreparedPhonePrompt? = null

        override suspend fun prepareProjectOpening(
            opening: ProjectOpening,
            hasAttachments: Boolean,
            firstTurn: FirstTurnModel?,
            current: () -> Boolean,
            allowed: (NativeAttachment) -> Boolean,
        ): PreparedProjectSession = error("Unused in factory lifecycle test")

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
        ): Boolean = true

        override fun rememberSentAttachments(
            sessionKey: String,
            attachments: List<ComposerAttachment>,
            profile: String?,
        ) = Unit

        override fun startedForegroundReply(
            s: SessionState,
            turn: LiveTurn,
            restoring: Boolean,
        ) = Unit

        override fun handle401(genAtRequest: Int) = Unit
    }

    @Test
    fun createRootTurnOrchestratorBindsOwnerIdentityAndPublishesPolicyUntilRetired() {
        var settlementOwner: (() -> String)? = null
        var connectOwner: (() -> String)? = null
        val orchestrator =
            createRootTurnOrchestrator(
                state = state,
                accountKey = "acct-fallback",
                initialPolicy = policy(primaryBot = "alpha", routeEpoch = 10L),
                settlementPorts = { _, ownerId ->
                    settlementOwner = ownerId
                    StubSettlementPorts(state, scope, prefs, ownerId)
                },
                connectPorts = { ownerId ->
                    connectOwner = ownerId
                    StubConnectPorts(state, scope, prefs, "acct-fallback", ownerId)
                },
                dispatchPorts = { StubDispatchPorts(state, scope, prefs, "acct-fallback") },
            )

        assertEquals("acct-fallback", settlementOwner?.invoke())
        assertEquals("acct-fallback", connectOwner?.invoke())
        assertEquals("alpha", orchestrator.access.primaryBot)
        assertEquals(10L, orchestrator.access.routeEpoch())
        assertTrue(orchestrator.access.isLogged)
        assertTrue(orchestrator.access.canDisplayProfile("alpha"))
        assertTrue(orchestrator.access.canChat("alpha"))

        orchestrator.publishPolicy(policy(primaryBot = "beta", routeEpoch = 22L, canChat = false))
        assertEquals("beta", orchestrator.access.primaryBot)
        assertEquals(22L, orchestrator.access.routeEpoch())
        assertTrue(orchestrator.access.canDisplayProfile("beta"))
        assertFalse(orchestrator.access.canChat("beta"))

        orchestrator.retire()
        assertTrue(orchestrator.access.retired)
        assertFalse(orchestrator.access.isLogged)
        assertNull(orchestrator.access.primaryBot)
        assertFalse(orchestrator.access.canDisplayProfile("beta"))
        assertFalse(orchestrator.access.canChat("beta"))
        assertTrue(orchestrator.access.isDirectoryDenied("beta"))
        assertTrue(orchestrator.access.isAwaitingDirectoryCheck())
        assertEquals(-1L, orchestrator.access.routeEpoch())

        orchestrator.publishPolicy(policy(primaryBot = "gamma", routeEpoch = 99L))
        assertEquals("beta", orchestrator.access.policy.primaryBot)
        assertEquals(22L, orchestrator.access.policy.routeEpoch())
    }

    @Test
    fun authGenerationMismatchAndRetiredGuardBlockDirectoryPollingRefNotifications() {
        var nowCallsA = 0
        var nowCallsB = 0
        var nowCallsC = 0
        val pollingA = DirectoryPolling(now = { nowCallsA++.let { 1_000L } }, load = { true }, showManualRefresh = {})
        val pollingB = DirectoryPolling(now = { nowCallsB++.let { 1_000L } }, load = { true }, showManualRefresh = {})
        val pollingC = DirectoryPolling(now = { nowCallsC++.let { 1_000L } }, load = { true }, showManualRefresh = {})
        val pollingRef = AtomicReference(pollingA)
        lateinit var capturedGuard: RetirableTurnAccessGuard
        lateinit var capturedSettlementPorts: StubSettlementPorts

        val orchestrator =
            createRootTurnOrchestrator(
                state = state,
                accountKey = "acct-1",
                initialPolicy = policy(routeEpoch = 5L),
                settlementPorts = { guard, ownerId ->
                    capturedGuard = guard
                    StubSettlementPorts(
                        state = state,
                        scope = scope,
                        prefs = prefs,
                        ownerIdentity = ownerId,
                        onNotifyDirectory = { profile ->
                            notifyDirectoryPollingIfActive(guard, { pollingRef.get() }, profile)
                        },
                    ).also { capturedSettlementPorts = it }
                },
                connectPorts = { ownerId -> StubConnectPorts(state, scope, prefs, "acct-1", ownerId) },
                dispatchPorts = { StubDispatchPorts(state, scope, prefs, "acct-1") },
            )

        val jobA = scope.launch { pollingA.whileVisible() }
        val jobB = scope.launch { pollingB.whileVisible() }
        val jobC = scope.launch { pollingC.whileVisible() }
        try {
            nowCallsA = 0
            nowCallsB = 0
            nowCallsC = 0

            // Simulate SideEffect syncing a newer DirectoryPolling instance.
            pollingRef.set(pollingB)
            capturedSettlementPorts.notifyDirectoryChanged("alpha")
            assertEquals(0, nowCallsA)
            assertTrue(nowCallsB > 0)
            assertFalse(capturedGuard.retired)

            // Auth generation advance immediately invalidates the guard even before retire().
            state.authGeneration = 5
            assertFalse(orchestrator.access.isLogged)
            assertEquals(-1L, orchestrator.access.routeEpoch())

            // Once retired, notifications must never reach any polling instance (use fresh armed pollingC).
            nowCallsA = 0
            nowCallsB = 0
            nowCallsC = 0
            pollingRef.set(pollingC)
            orchestrator.retire()
            assertTrue(capturedGuard.retired)
            capturedSettlementPorts.notifyDirectoryChanged("alpha")
            assertEquals(0, nowCallsA)
            assertEquals(0, nowCallsB)
            assertEquals(0, nowCallsC)

            // Sanity-check that pollingC was active and armed (changedAt was null).
            pollingC.changed("alpha")
            assertTrue(nowCallsC > 0)
        } finally {
            jobA.cancel()
            jobB.cancel()
            jobC.cancel()
        }
    }
}
