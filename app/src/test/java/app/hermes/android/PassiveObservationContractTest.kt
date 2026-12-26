package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PassiveObservationContractTest {
    private val checkpoint = NativeCheckpoint("a".repeat(32), 7L, "known", maybeAccepted = true)
    private val queue = ComposerQueue(listOf(QueuedPrompt("q", "same")), paused = true)
    private val refreshes = mutableListOf<Pair<String, Boolean>>()
    private val completions = mutableListOf<NativeCompletion>()
    private val unauthorized = mutableListOf<Int>()
    private val reads = mutableListOf<String>()
    private lateinit var state: ChatState
    private lateinit var session: SessionState

    @Before
    fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        state = ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())).apply { logged = true }
        session = state.trackSession("chat", "default")
        state.currentKey = session.key
        session.observedNative = checkpoint
        assertTrue(session.saveComposer(queue, "unsent draft"))
    }

    @After
    fun close() {
        state.appScope.cancel()
        Dispatchers.resetMain()
    }

    private fun observer(read: suspend () -> JSONObject = { error("Unexpected receipt lookup") }) =
        SessionObservationCoordinator(
            readStoredReceipt = { profile, id, admission, current ->
                assertTrue(current())
                assertEquals("default", profile)
                assertEquals("chat", id)
                assertEquals("known", admission)
                reads += admission
                read()
            },
            onClearedStaleObserved = { target, refresh -> refreshes.add(target.key to refresh) },
            onTerminalObserved = { target, _, result ->
                assertSame(session, target)
                completions.add(result)
            },
            onUnauthorized = { unauthorized.add(it) },
        )

    private suspend fun SessionObservationCoordinator.reconcile(current: () -> Boolean = { true }) =
        reconcileObservedCheckpoint(session, "default", state.authGeneration, current)

    private fun receipt(status: String) =
        JSONObject()
            .put("ref", JSONObject().put("session_id", "chat"))
            .put("admission_id", "known")
            .put("replay_epoch", checkpoint.epoch)
            .put("execution_generation", 3)
            .put("status", status)

    private fun terminal() =
        receipt("terminal")
            .put("outcome", "completed")
            .put(
                "result",
                JSONObject().put("final_response", "done").put(
                    "persisted_turn",
                    JSONObject().put("user_row_id", 8).put("final_assistant_row_id", 9),
                ),
            )

    private fun assertPassive() {
        assertEquals(queue, session.queue)
        assertEquals("unsent draft", session.input)
        assertNull(session.queueDispatch(true, NativeSessionActivity.Idle))
        assertNull(session.runJob)
        assertNull(session.nativePending)
        assertNull(session.live)
        assertEquals(AttachmentState.Detached, session.attachmentState)
    }

    @Test
    fun passiveDirectoryAndWorkspaceOpenNeverAttachEvenWhenDesktopIsActive() {
        val key = profileSessionKey("default", "chat")
        val entry = DirectorySession(key, setOf(key), "same", 1L, running = true, source = "desktop")
        state.directory = SessionDirectory(stored = listOf(entry), activities = mapOf(key to NativeSessionActivity.Working))
        val router =
            DirectorySessionRouter(
                state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        val directory = router.planDirectoryOpen(entry, passive = true)
        assertSame(session, directory.session)
        assertEquals(SessionOpenAction.ReconcileObservedReceipt, directory.action)
        val workspace = requireNotNull(router.planWorkspaceOpen("chat", "default", passive = true))
        assertSame(session, workspace.session)
        assertEquals(SessionOpenAction.ReconcileObservedReceipt, workspace.action)
        session.observedNative = null
        session.pendingForkSnapshot = "chat"
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, router.planDirectoryOpen(entry, passive = true).action)
        assertEquals("chat", session.pendingForkSnapshot)
        assertPassive()
    }

    @Test
    fun remountWithAnOldRefreshCounterIsNotAnExplicitQueueRequest() {
        val coordinator = observer()
        for (tick in listOf(0, 1, 7, Int.MAX_VALUE)) {
            assertEquals(InlineQueueFetchMode.PassiveSnapshotOnly, coordinator.inlineQueueFetchMode(tick, false))
        }
        assertEquals(InlineQueueFetchMode.ExplicitUserRefresh, coordinator.inlineQueueFetchMode(1, true))
        assertTrue(reads.isEmpty())
        assertPassive()
    }

    @Test
    fun storedReceiptUsesOnlyTheScopedReadOnAnAlreadySharedSocket() =
        runBlocking {
            val socket =
                AuthoritySocketFixture { method, params ->
                    if (method == "prompt.receipt") {
                        assertEquals("chat", params.getString("session_id"))
                        assertEquals("known", params.getString("admission_id"))
                        assertTrue(params.getBoolean("include_result"))
                        terminal()
                    } else {
                        JSONObject()
                    }
                }
            // Only the unrelated session "a" is attached before starting the observation.
            val unrelated = socket.attach()
            try {
                val baseline = socket.frames.size
                val coordinator =
                    observer {
                        val access = NativeWorkspaceAccess.StoredReceipt("default", "chat", "known")
                        val handle = socket.socket.acquire(false, workspace = access)
                        try {
                            assertNull(handle.subscription)
                            handle.call(
                                "prompt.receipt",
                                JSONObject()
                                    .put("session_id", "chat")
                                    .put("admission_id", "known")
                                    .put("include_result", true),
                            )
                        } finally {
                            handle.close()
                        }
                    }
                val terminal = coordinator.reconcile() as ObservationReconcileOutcome.ClearedTerminal
                assertEquals(9L, terminal.completion?.assistantRowId)
                assertNull(session.observedNative)
                assertEquals(listOf("prompt.receipt"), socket.methods.drop(baseline))
                assertEquals("a", unrelated.subscription?.sessionId)
                assertEquals(listOf("known"), reads)
                assertPassive()
            } finally {
                unrelated.close()
            }
        }

    @Test
    fun activeReceiptsPreserveDraftAndCheckpointWithoutStartingAJob() =
        runBlocking {
            for ((status, phase) in listOf(
                "queued" to DetachedPhase.Queued,
                "admitted" to DetachedPhase.Accepted,
                "accepted" to DetachedPhase.Accepted,
                "started" to DetachedPhase.Running,
                "running" to DetachedPhase.Running,
            )) {
                val coordinator = observer { receipt(status) }
                assertEquals(ObservationReconcileOutcome.StillActive(phase), coordinator.reconcile())
                assertEquals(checkpoint, session.observedNative)
                assertEquals(SessionDisplayStatus.Syncing, coordinator.displayStatus(session))
                assertPassive()
            }
            assertTrue(refreshes.isEmpty())
            assertTrue(completions.isEmpty())
        }

    @Test
    fun lostAccessOrReplacedCheckpointWhileReadingCannotPublishLateSuccessOrDenial() =
        runBlocking {
            for (changeAccount in listOf(false, true)) {
                for (denied in listOf(false, true)) {
                    session.observedNative = checkpoint
                    val auth = state.authGeneration
                    val next = checkpoint.copy(admissionId = "new")
                    val started = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val coordinator =
                        observer {
                            started.complete(Unit)
                            release.await()
                            if (denied) throw ApiException("expired", 401)
                            terminal()
                        }
                    val pending =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            coordinator.reconcile { state.authGeneration == auth }
                        }
                    try {
                        withTimeout(5_000L) { started.await() }
                        assertFalse(pending.isCompleted)
                        if (changeAccount) state.authGeneration++ else session.observedNative = next
                    } finally {
                        release.complete(Unit)
                    }
                    assertEquals(ObservationReconcileOutcome.Unconfirmed, withTimeout(5_000L) { pending.await() })
                    assertEquals(if (changeAccount) checkpoint else next, session.observedNative)
                    assertTrue(refreshes.isEmpty())
                    assertTrue(completions.isEmpty())
                    assertTrue(unauthorized.isEmpty())
                    assertPassive()
                }
            }
        }

    @Test
    fun revokedAccessBeforeStartAndDuringLookupCannotRestoreTheCheckpoint() =
        runBlocking {
            val coordinator = observer { terminal() }
            assertEquals(ObservationReconcileOutcome.Unconfirmed, coordinator.reconcile { false })
            assertTrue(reads.isEmpty())
            val revision = session.accessRevision
            val delayed =
                observer {
                    clearRevokedProfileHistory(listOf(session)) { false }
                    terminal()
                }
            assertEquals(ObservationReconcileOutcome.Unconfirmed, delayed.reconcile { session.accessRevision == revision })
            assertTrue(session.previewUnavailable)
            assertNull(session.observedNative)
            assertTrue(refreshes.isEmpty())
            assertTrue(completions.isEmpty())
            assertPassive()
        }

    @Test
    fun transientReadFailureKeepsCheckpointAndVerifiedMissingAdmissionClearsOnlyObservation() =
        runBlocking {
            val offline = observer { throw IOException("offline") }
            assertEquals(ObservationReconcileOutcome.Unconfirmed, offline.reconcile())
            assertEquals(checkpoint, session.observedNative)
            assertTrue(refreshes.isEmpty())
            val absent = observer { throw NativeGatewayRpcException(404, "not_found") }
            assertEquals(ObservationReconcileOutcome.ClearedStale, absent.reconcile())
            assertNull(session.observedNative)
            assertEquals(listOf(session.key), refreshes.map { it.first })
            assertTrue(completions.isEmpty())
            assertPassive()
        }

    @Test
    fun verifiedSnapshotUsesBothPhysicalIdsAndNeverClearsAnotherProfileOrLiveTurn() {
        val coordinator = observer()
        session.storedSessionId = "stored"
        val other = state.trackSession("chat", "other").apply { observedNative = checkpoint }
        val active =
            state.trackSession("active", "default").apply {
                observedNative = checkpoint
                live = LiveTurn()
            }
        for (id in listOf("stored", "chat")) {
            val states = mapOf(id to NativeSessionActivity.Working)
            assertTrue(coordinator.reconcileActivitySnapshot("default", state.sessions.values, states).isEmpty())
            assertEquals(checkpoint, session.observedNative)
        }
        val cleared = coordinator.reconcileActivitySnapshot("default", state.sessions.values, emptyMap())
        assertEquals(listOf(session), cleared)
        assertNull(session.observedNative)
        assertEquals(checkpoint, other.observedNative)
        assertEquals(checkpoint, active.observedNative)
        assertTrue(coordinator.reconcileActivitySnapshot("default", state.sessions.values, emptyMap()).isEmpty())
        assertTrue(reads.isEmpty())
        assertPassive()
    }

    @Test
    fun historyAloneWithoutActivityEvidenceDoesNotDeclareCompletion() {
        val coordinator = observer()
        assertFalse(coordinator.reconcileAfterHistorySync(session, false, null, null))
        assertFalse(coordinator.reconcileAfterHistorySync(session, true, NativeSessionActivity.Waiting, null))
        assertEquals(checkpoint, session.observedNative)
        assertTrue(coordinator.reconcileAfterHistorySync(session, true, NativeSessionActivity.Idle, null))
        assertNull(session.observedNative)
        assertFalse(coordinator.reconcileAfterHistorySync(session, true, NativeSessionActivity.Idle, null))
        assertTrue(completions.isEmpty())
        assertTrue(reads.isEmpty())
        assertPassive()
    }

    @Test
    fun approvalOutranksSyncAndOnlyConfirmedFailureGetsErrorStatus() {
        val coordinator = observer()
        assertEquals(SessionDisplayStatus.Thinking, coordinator.displayStatus(NativeSessionActivity.Starting))
        assertEquals(SessionDisplayStatus.NeedsConfirmation, coordinator.displayStatus(NativeSessionActivity.Waiting))
        assertEquals(SessionDisplayStatus.NeedsConfirmation, coordinator.displayStatus(session, hasPendingApproval = true))
        assertEquals(MessageStatus.Syncing, coordinator.displayStatus(session).messageStatus)
        session.observedNative = null
        session.historyError = "offline"
        assertEquals(MessageStatus.Syncing, coordinator.displayStatus(session).messageStatus)
        session.historyError = null
        session.nativePending = NativeCheckpoint()
        assertEquals(MessageStatus.Unsent, coordinator.displayStatus(session).messageStatus)
        session.nativePending = checkpoint
        assertEquals(MessageStatus.Syncing, coordinator.displayStatus(session).messageStatus)
        session.nativePending = null
        val stream = NativeTurnStream(checkpoint)
        val turn = LiveTurn().apply { native = stream }
        session.live = turn
        stream.recoveryAction = NativeRecoveryAction.Reconnect
        assertEquals(MessageStatus.Syncing, coordinator.displayStatus(session).messageStatus)
        // A recovery which needs confirmation may have reached the server. Only the
        // pre-admission case below has evidence that no message was submitted.
        session.nativePending = checkpoint
        stream.recoveryAction = NativeRecoveryAction.RetryMessage
        val uncertain = coordinator.displayStatus(session)
        assertFalse(uncertain.messageStatus in setOf(MessageStatus.Unsent, MessageStatus.Failed, MessageStatus.Idle))
        assertFalse(uncertain.messageStatus in setOf(MessageStatus.Working, MessageStatus.Waiting))
        assertFalse(uncertain.label.orEmpty().contains("未发"))
        assertEquals(SessionDisplayStatus.NeedsConfirmation, coordinator.displayStatus(session, hasPendingApproval = true))
        val unsubmitted = NativeCheckpoint()
        session.nativePending = unsubmitted
        turn.native = NativeTurnStream(unsubmitted).apply { recoveryAction = NativeRecoveryAction.BeforeAdmission }
        assertEquals(MessageStatus.Unsent, coordinator.displayStatus(session).messageStatus)
        session.nativePending = null
        turn.endedStatus = "failed"
        turn.finished = true
        assertEquals(MessageStatus.Failed, coordinator.displayStatus(session).messageStatus)
        session.live = null
        session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
        assertEquals(SessionDisplayStatus.ReadOnly, coordinator.displayStatus(session))
        assertTrue(reads.isEmpty())
    }
}
