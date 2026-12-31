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
    private val interrupted = mutableListOf<TaskResult>()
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
            onTerminalObserved = { target, record, result ->
                assertSame(session, target)
                record?.let(interrupted::add)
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
    fun interruptedReceiptKeepsTheCheckedAdmissionAndPausesDispatchBeforeRemovingTheObservation() =
        runBlocking {
            assertTrue(session.saveComposer(queue.copy(paused = false), "unsent draft"))
            val coordinator = observer { terminal().put("outcome", "interrupted") }
            assertTrue(coordinator.reconcile() is ObservationReconcileOutcome.ClearedTerminal)
            assertNull(session.observedNative)
            val item = interrupted.single()
            assertTrue(item.interrupted)
            assertEquals("done", item.body)
            assertEquals("known", item.source.task)
            assertEquals("chat", item.source.owner)
            assertEquals("default", item.source.profile)
            assertEquals(8L, item.interruptedUserRow)
            assertEquals(9L, item.discussionRow)
            assertEquals(ObservationReconcileOutcome.Unconfirmed, coordinator.reconcile())
            assertEquals(listOf("known"), reads)
            assertEquals(1, interrupted.size)
            assertPassive()
        }

    @Test
    fun unsavedInterruptedReceiptRetainsAvailableTextWithoutTheDiagnostic() =
        runBlocking {
            val wire = terminal().put("outcome", "interrupted")
            wire.getJSONObject("result").apply {
                put("final_response", "partial")
                put("error", "diagnostic")
                put("unsaved", "warning")
                getJSONObject("persisted_turn").remove("final_assistant_row_id")
            }
            assertTrue(observer { wire }.reconcile() is ObservationReconcileOutcome.ClearedTerminal)
            val item = interrupted.single()
            assertEquals("partial", item.body)
            assertEquals(ReplyStorageIssue.Unsaved, item.storageIssue)
            assertEquals(8L, item.discussionRow)
            assertPassive()
        }

    @Test
    fun providerWaitEchoKeepsOnlyThePublicInterruptionNotice() =
        runBlocking {
            val wire = terminal().put("outcome", "interrupted")
            val detail = "Operation interrupted: waiting for the provider to recover (private)"
            wire.getJSONObject("result").apply {
                put("final_response", detail)
                put("error", detail)
            }
            assertTrue(observer { wire }.reconcile() is ObservationReconcileOutcome.ClearedTerminal)
            assertEquals(PROVIDER_WAIT_INTERRUPTED, interrupted.single().body)
            assertPassive()
        }

    @Test
    fun passiveProviderWaitUsesBothResultDiagnosticsAndOnlyFillsMissingText() =
        runBlocking {
            val detail = "Operation interrupted: waiting for the provider to recover (private)"
            val cases = listOf("private diagnosis" to detail, detail to "disk_full", "other" to "private", "" to PROVIDER_WAIT_INTERRUPTED)
            for ((error, reason) in cases) {
                for (text in listOf("", "   ", error, reason, "received")) {
                    session.observedNative = checkpoint
                    val wire = terminal().put("outcome", "interrupted")
                    wire.getJSONObject("result").apply {
                        put("final_response", text)
                        put("error", error)
                        put("failure_reason", reason)
                        getJSONObject("persisted_turn").remove("final_assistant_row_id")
                    }
                    assertTrue(observer { wire }.reconcile() is ObservationReconcileOutcome.ClearedTerminal)
                    val item = interrupted.last()
                    val expected = if (reason == "private") "" else PROVIDER_WAIT_INTERRUPTED
                    assertEquals(expected, completions.last().error)
                    assertEquals(if (text == "received") text else expected, item.body)
                    assertFalse("private" in item.json())
                    assertEquals(if (reason == "disk_full") ReplyStorageIssue.DiskFull else null, item.storageIssue)
                    assertPassive()
                }
            }
            session.observedNative = checkpoint
            val invalid = terminal().put("outcome", "interrupted").put("error", detail)
            assertEquals(ObservationReconcileOutcome.Unconfirmed, observer { invalid }.reconcile())
            assertSame(checkpoint, session.observedNative)
        }

    @Test
    fun staleUnknownAndCancelledObservationsDoNotReportInterruption() =
        runBlocking {
            val stale = observer { terminal().put("outcome", "interrupted").put("admission_id", "different") }
            assertEquals(ObservationReconcileOutcome.Unconfirmed, stale.reconcile())
            assertTrue(observer { receipt("running") }.reconcile() is ObservationReconcileOutcome.StillActive)
            assertTrue(session.saveComposer(queue.copy(paused = false), "unsent draft"))
            assertTrue(observer { terminal().put("outcome", "cancelled") }.reconcile() is ObservationReconcileOutcome.ClearedTerminal)
            assertTrue(interrupted.isEmpty())
            assertPassive()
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

    private fun SessionObservationCoordinator.snapshot(
        states: Map<String, NativeSessionActivity>,
        canObserve: (SessionState) -> Boolean = { true },
        identityIndex: () -> SessionIdentityIndex = { SessionIdentityIndex.from(state.directory, forkLinks = state.knownForkLinks) },
        verified: Boolean = true,
    ): List<SessionState> {
        val observed = activity("default", 1L, 1L)
        observed.receiveSnapshot(state.sessions.values, states.mapKeys { profileSessionKey("default", it.key) }, canObserve)
        val check = if (verified) observed.beginDirectoryRead() else null
        return observed.reconcileActivitySnapshot(identityIndex, canObserve, check)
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
            assertTrue(coordinator.snapshot(states).isEmpty())
            assertEquals(checkpoint, session.observedNative)
        }
        val cleared = coordinator.snapshot(emptyMap())
        assertEquals(listOf(session), cleared)
        assertNull(session.observedNative)
        assertEquals(checkpoint, other.observedNative)
        assertEquals(checkpoint, active.observedNative)
        assertTrue(coordinator.snapshot(emptyMap()).isEmpty())
        assertTrue(reads.isEmpty())
        assertPassive()
    }

    @Test
    fun snapshotUsesTheCurrentForkBoundaryAndKeepsAnExactLocalObservation() {
        val coordinator = observer()
        session.storedSessionId = "child"
        val child = state.trackSession("child", "default", exactSlotOnly = true)
        child.observedNative = checkpoint.copy(admissionId = "branch")
        child.storedSessionId = "chat"
        val childBusy = mapOf("child" to NativeSessionActivity.Working)
        assertTrue(coordinator.snapshot(childBusy).isEmpty())

        val key = profileSessionKey("default", "child")
        val branch = DirectorySession(key, setOf(key), "Branch", 1L, true, branchedFrom = "chat")
        state.directory = SessionDirectory(stored = listOf(branch))
        assertEquals(listOf(session), coordinator.snapshot(childBusy))
        assertNull(session.observedNative)
        assertEquals("branch", child.observedNative?.admissionId)

        session.observedNative = checkpoint
        session.forkQuarantined = true
        assertEquals(listOf(child), coordinator.snapshot(mapOf("chat" to NativeSessionActivity.Waiting)))
        assertNull(child.observedNative)
        assertSame(checkpoint, session.observedNative)
        assertPassive()
    }

    @Test
    fun compressionKeepsAWorkingTipButAnUnrelatedAliasDoesNotOwnTheObservation() {
        val coordinator = observer()
        val root = profileSessionKey("default", "chat")
        val tip = profileSessionKey("default", "new")
        val entry = DirectorySession(tip, setOf(root, tip), "Merged", 2L, false, lineageRootId = root)
        session.storedSessionId = "old"
        state.directory = SessionDirectory(stored = listOf(entry))
        val busy = mapOf("new" to NativeSessionActivity.Working, "old" to NativeSessionActivity.Idle)
        assertTrue(coordinator.snapshot(busy).isEmpty())
        assertSame(checkpoint, session.observedNative)
        state.directory = SessionDirectory(stored = listOf(entry.copy(aliases = setOf(tip), lineageRootId = tip)))
        assertEquals(listOf(session), coordinator.snapshot(busy))
        assertNull(session.observedNative)
        assertPassive()
    }

    @Test
    fun lateOrUnavailableSnapshotsCannotClearUnownedObservations() {
        val coordinator = observer()
        val auth = state.authGeneration
        state.authGeneration++
        assertTrue(coordinator.snapshot(emptyMap(), canObserve = { state.authGeneration == auth }).isEmpty())
        assertTrue(coordinator.snapshot(emptyMap(), canObserve = { it !== session }).isEmpty())
        val other = mapOf(profileSessionKey("other", "chat") to NativeSessionActivity.Working)
        val activity = coordinator.activity("default", 1L, 1L)
        activity.receiveSnapshot(state.sessions.values, other) { true }
        assertTrue(activity.reconcileActivitySnapshot({ error("Wrong profile") }, { true }).isEmpty())
        session.previewUnavailable = true
        assertTrue(coordinator.snapshot(emptyMap()).isEmpty())
        session.previewUnavailable = false
        session.stale = true
        assertTrue(coordinator.snapshot(emptyMap()).isEmpty())
        session.stale = false
        assertSame(checkpoint, session.observedNative)
        assertPassive()
    }

    @Test
    fun activityIndexIsBuiltOncePerBatchAndOnlyForIndirectMatches() {
        val coordinator = observer()
        var builds = 0
        val index = {
            builds++
            SessionIdentityIndex.from(state.directory)
        }
        val busy = mapOf("chat" to NativeSessionActivity.Waiting)
        assertTrue(coordinator.snapshot(busy, identityIndex = index).isEmpty())
        assertEquals(0, builds)
        val others =
            List(20) {
                state.trackSession("s-$it", "default", exactSlotOnly = true).apply {
                    observedNative = checkpoint.copy(admissionId = "a-$it")
                }
            }
        assertEquals(others.toSet(), coordinator.snapshot(busy, identityIndex = index).toSet())
        assertEquals(1, builds)
        assertEquals(listOf(session), coordinator.snapshot(emptyMap(), identityIndex = index))
        assertEquals(1, builds)
        assertPassive()
    }

    @Test
    fun activeListBeforeDirectoryWaitsForThisBotAndHistoryCannotPreferAnIdleAlias() {
        val coordinator = observer()
        val activity = coordinator.activity("default", 1L, 1L)
        val root = profileSessionKey("default", "chat")
        val tip = profileSessionKey("default", "new")
        val entry = DirectorySession(tip, setOf(root, tip), "Merged", 2L, false, lineageRootId = root)
        val busy = mapOf("chat" to NativeSessionActivity.Idle, "new" to NativeSessionActivity.Working)
        val index = { SessionIdentityIndex.from(state.directory) }
        session.storedSessionId = "old"
        assertTrue(coordinator.snapshot(busy, verified = false).isEmpty())
        state.directory = SessionDirectory(stored = emptyList(), failedProfiles = setOf("default"))
        assertFalse(coordinator.reconcileAfterHistorySync(session, activity, index, { true }))
        val other = coordinator.activity("other", 1L, 1L)
        assertTrue(other.reconcileActivitySnapshot(index, { true }, other.beginDirectoryRead()).isEmpty())
        assertTrue(activity.reconcileActivitySnapshot(index, { true }).isEmpty())

        state.directory = SessionDirectory(stored = listOf(entry))
        assertTrue(activity.reconcileActivitySnapshot(index, { true }, activity.beginDirectoryRead()).isEmpty())
        assertFalse(coordinator.reconcileAfterHistorySync(session, activity, index, { true }))
        assertSame(checkpoint, session.observedNative)
        activity.invalidateDirectory()
        state.directory = SessionDirectory(stored = emptyList())
        assertTrue(activity.reconcileActivitySnapshot(index, { true }).isEmpty())
        assertEquals(listOf(session), activity.reconcileActivitySnapshot(index, { true }, activity.beginDirectoryRead()))
        assertNull(session.observedNative)
        assertPassive()
    }

    @Test
    fun deferredSnapshotCannotClearAReplacementOrOutliveItsGrantOrConnection() {
        val coordinator = observer()
        val busy = mapOf("other" to NativeSessionActivity.Working)
        val index = { SessionIdentityIndex.from(state.directory) }
        val activity = coordinator.activity("default", 1L, 1L)
        assertTrue(coordinator.snapshot(busy, verified = false).isEmpty())
        val replacement = checkpoint.copy(admissionId = "replacement")
        session.observedNative = replacement
        assertTrue(activity.reconcileActivitySnapshot(index, { true }, activity.beginDirectoryRead()).isEmpty())
        activity.invalidateDirectory()
        assertTrue(coordinator.snapshot(busy, verified = false).isEmpty())
        session.holdForAccessLoss()
        session.observedNative = replacement
        assertTrue(activity.reconcileActivitySnapshot(index, { true }, activity.beginDirectoryRead()).isEmpty())
        activity.invalidateDirectory()
        assertTrue(coordinator.snapshot(busy, verified = false).isEmpty())
        val renewed = coordinator.activity("default", 2L, 1L)
        assertTrue(renewed.reconcileActivitySnapshot(index, { true }, renewed.beginDirectoryRead()).isEmpty())
        renewed.receiveSnapshot(state.sessions.values, emptyMap()) { true }
        val connected = coordinator.activity("default", 2L, 2L)
        assertTrue(connected.reconcileActivitySnapshot(index, { true }, connected.beginDirectoryRead()).isEmpty())
        connected.receiveSnapshot(state.sessions.values, emptyMap()) { true }
        connected.receiveSnapshot(state.sessions.values, null) { true }
        assertTrue(connected.reconcileActivitySnapshot(index, { true }).isEmpty())
        connected.receiveSnapshot(state.sessions.values, busy.mapKeys { profileSessionKey("default", it.key) }) { true }
        assertTrue(connected.reconcileActivitySnapshot(index, { true }).isEmpty())
        assertSame(replacement, session.observedNative)
        coordinator.resetActivity()
        assertEquals(listOf(session), coordinator.snapshot(emptyMap(), verified = false))
        assertNull(session.observedNative)
        assertPassive()
    }

    @Test
    fun invalidatedFullDirectoryCannotClearANewlyActiveCompressedSession() {
        val coordinator = observer()
        val activity = coordinator.activity("default", 1L, 1L)
        val root = profileSessionKey("default", "chat")
        val tip = profileSessionKey("default", "tip")
        val index = { SessionIdentityIndex.from(state.directory) }
        session.storedSessionId = "old"
        val stale = activity.beginDirectoryRead()
        activity.invalidateDirectory()
        activity.receiveSnapshot(state.sessions.values, mapOf(tip to NativeSessionActivity.Working)) { true }
        state.directory = SessionDirectory(stored = emptyList())
        assertTrue(activity.reconcileActivitySnapshot(index, { true }, stale).isEmpty())
        assertFalse(coordinator.reconcileAfterHistorySync(session, activity, index, { true }))

        val current = activity.beginDirectoryRead()
        val entry = DirectorySession(tip, setOf(root, tip), "Merged", 2L, false, lineageRootId = root)
        state.directory = SessionDirectory(stored = listOf(entry))
        assertTrue(activity.reconcileActivitySnapshot(index, { true }, current).isEmpty())
        assertSame(checkpoint, session.observedNative)

        val promoted = activity.beginDirectoryRead()
        state.directory = SessionDirectory(stored = emptyList(), failedProfiles = setOf("default"))
        activity.invalidateDirectory()
        assertTrue(activity.reconcileActivitySnapshot(index, { true }, promoted).isEmpty())
        assertTrue(activity.reconcileActivitySnapshot(index, { true }).isEmpty())
        state.directory = SessionDirectory(stored = emptyList())
        assertEquals(listOf(session), activity.reconcileActivitySnapshot(index, { true }, activity.beginDirectoryRead()))
        assertPassive()
    }

    @Test
    fun matchingEpochFromAnOldGrantConnectionOrDifferentProfileCannotAuthorizeTheNewDirectory() {
        val coordinator = observer()
        val index = { SessionIdentityIndex.from(state.directory) }
        val busy = mapOf(profileSessionKey("default", "other") to NativeSessionActivity.Working)
        val old = coordinator.activity("default", 1L, 1L)
        val oldRead = old.beginDirectoryRead()
        val renewed = coordinator.activity("default", 2L, 1L)
        val renewedRead = renewed.beginDirectoryRead()
        val other = coordinator.activity("other", 1L, 1L).beginDirectoryRead()
        val connected = coordinator.activity("default", 2L, 2L)
        val disconnected = connected.beginDirectoryRead()
        connected.receiveSnapshot(state.sessions.values, null) { true }
        connected.receiveSnapshot(state.sessions.values, busy) { true }
        for (stale in listOf(oldRead, renewedRead, other, disconnected)) {
            assertTrue(connected.reconcileActivitySnapshot(index, { true }, stale).isEmpty())
        }
        old.receiveSnapshot(state.sessions.values, emptyMap()) { true }
        assertTrue(old.reconcileActivitySnapshot(index, { true }).isEmpty())
        assertSame(checkpoint, session.observedNative)
        assertEquals(listOf(session), connected.reconcileActivitySnapshot(index, { true }, connected.beginDirectoryRead()))
        assertPassive()
    }

    @Test
    fun directCompletedAdmissionDoesNotNeedPermissionToListTheDirectory() {
        val coordinator = observer()

        fun sync(allowed: Boolean) = coordinator.reconcileAfterHistorySync(session, null, { error("No directory access") }, { allowed })

        session.messages = listOf(ChatMsg("assistant", emptyList(), nativeAdmissionId = "other"))
        assertFalse(sync(true))
        session.messages = listOf(ChatMsg("assistant", emptyList(), nativeAdmissionId = checkpoint.admissionId))
        assertFalse(sync(false))
        assertSame(checkpoint, session.observedNative)
        assertTrue(sync(true))
        assertNull(session.observedNative)
        assertPassive()
    }

    @Test
    fun idleSnapshotAndHistoryCannotDiscardAnInterruptedReceiptInFlight() =
        runBlocking {
            lateinit var coordinator: SessionObservationCoordinator
            coordinator =
                observer {
                    val activity = coordinator.activity("default", 1L, 1L)
                    assertTrue(coordinator.snapshot(emptyMap()).isEmpty())
                    session.messages = listOf(ChatMsg("assistant", emptyList(), nativeAdmissionId = checkpoint.admissionId))
                    val index = { SessionIdentityIndex.from(state.directory) }
                    assertFalse(coordinator.reconcileAfterHistorySync(session, activity, index, { true }))
                    assertSame(checkpoint, session.observedNative)
                    terminal().put("outcome", "interrupted")
                }
            assertTrue(coordinator.reconcile() is ObservationReconcileOutcome.ClearedTerminal)
            assertEquals("interrupted", completions.single().status)
            assertNull(session.observedNative)
            assertPassive()
        }

    @Test
    fun missingAdmissionCannotRetireAConcurrentReadOfTheSameCheckpoint() =
        runBlocking {
            val release = CompletableDeferred<Unit>()
            var calls = 0
            val coordinator =
                observer {
                    if (++calls > 1) throw NativeGatewayRpcException(404, "not_found")
                    release.await()
                    terminal().put("outcome", "interrupted")
                }
            val pending = async(start = CoroutineStart.UNDISPATCHED) { coordinator.reconcile() }
            try {
                assertEquals(ObservationReconcileOutcome.Unconfirmed, coordinator.reconcile())
                assertSame(checkpoint, session.observedNative)
                assertTrue(refreshes.isEmpty())
            } finally {
                release.complete(Unit)
            }
            assertTrue(pending.await() is ObservationReconcileOutcome.ClearedTerminal)
            assertEquals("interrupted", completions.single().status)
            assertPassive()
        }

    @Test
    fun cancellationReleasesOnlyItsOwnReadAndAFreshSnapshotCanStillClearLater() =
        runBlocking {
            val release = CompletableDeferred<Unit>()
            val coordinator =
                observer {
                    release.await()
                    receipt("running")
                }
            val first = async(start = CoroutineStart.UNDISPATCHED) { coordinator.reconcile() }
            val second = async(start = CoroutineStart.UNDISPATCHED) { coordinator.reconcile() }
            try {
                first.cancel()
                first.join()
                assertTrue(coordinator.snapshot(emptyMap()).isEmpty())
                assertSame(checkpoint, session.observedNative)
            } finally {
                release.complete(Unit)
            }
            assertTrue(second.await() is ObservationReconcileOutcome.StillActive)
            assertEquals(listOf(session), coordinator.snapshot(emptyMap()))
            assertNull(session.observedNative)
            assertPassive()
        }

    @Test
    fun fullArchiveAndMatchingReplyRemainIndependentCompletionEvidence() {
        val coordinator = observer()
        val activity = coordinator.activity("default", 1L, 1L)
        val key = profileSessionKey("default", "chat")
        val archived = DirectorySession(key, setOf(key), "Archived", 1L, false, archived = true)
        val index = { SessionIdentityIndex.from(state.directory, archived = listOf(archived)) }

        fun sync() = coordinator.reconcileAfterHistorySync(session, activity, index, { true })

        assertFalse(sync())
        assertTrue(activity.reconcileActivitySnapshot(index, { true }, activity.beginDirectoryRead()).isEmpty())
        assertTrue(sync())
        activity.receiveSnapshot(state.sessions.values, mapOf(key to NativeSessionActivity.Working)) { true }
        session.observedNative = checkpoint
        assertFalse(sync())
        session.messages = listOf(ChatMsg("assistant", emptyList(), nativeAdmissionId = "other"))
        assertFalse(sync())
        session.messages = listOf(ChatMsg("assistant", emptyList(), nativeAdmissionId = checkpoint.admissionId))
        assertTrue(sync())
        assertNull(session.observedNative)
        assertPassive()
    }

    @Test
    fun historyAloneWithoutActivityEvidenceDoesNotDeclareCompletion() {
        val coordinator = observer()
        val activity = coordinator.activity("default", 1L, 1L)
        val sid = profileSessionKey("default", "chat")

        fun sync() = coordinator.reconcileAfterHistorySync(session, activity, { SessionIdentityIndex.from(state.directory) }, { true })

        assertFalse(sync())
        activity.receiveSnapshot(state.sessions.values, mapOf(sid to NativeSessionActivity.Waiting)) { true }
        assertFalse(sync())
        assertEquals(checkpoint, session.observedNative)
        activity.receiveSnapshot(state.sessions.values, mapOf(sid to NativeSessionActivity.Idle)) { true }
        assertTrue(sync())
        assertNull(session.observedNative)
        assertFalse(sync())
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
