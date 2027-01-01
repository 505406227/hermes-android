package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ParallelPlanSubmitterTest {
    private data class DiscardCall(
        val session: SessionState,
        val originalSessionId: String,
        val originalProfile: String?,
        val expectedStoredId: String?,
    )

    private data class StartCall(
        val target: SessionState,
        val text: String,
        val key: String,
    )

    private lateinit var state: ChatState
    private lateinit var ports: FakePorts
    private lateinit var submitter: ParallelPlanSubmitter

    private class FakePorts(
        private val state: ChatState,
    ) : ParallelPlanSubmitPorts {
        var logged = true
        var authGen = 7
        var canChatResult = true
        var hidden = false
        var receiptResult = true
        var canCreateLocalResult = true
        var directory = SessionDirectory(stored = emptyList())
        var archivedEntries: List<DirectorySession> = emptyList()
        var forkLinks: List<SessionForkLink> = emptyList()
        var policyOverride: ((SessionState, SessionIdentityIndex) -> SessionWritePolicy)? = null
        var onReceiptCheck: (suspend (String?, String, String) -> Boolean)? = null
        var onStartNative: (suspend (SessionState, String, String) -> Boolean)? = null
        var startNativeResult = true

        var receiptCalls = 0
        var trackCalls = 0
        var lastFromNativeCreate: Boolean? = null
        val quarantined = mutableListOf<SessionState>()
        val discarded = mutableListOf<DiscardCall>()
        val discardResults = mutableListOf<Boolean>()
        val started = mutableListOf<StartCall>()

        override fun isLogged(): Boolean = logged

        override fun authGeneration(): Int = authGen

        override fun canChat(profile: String?): Boolean = canChatResult

        override fun isSessionHidden(
            profile: String?,
            id: String,
        ): Boolean = hidden

        override suspend fun hasParallelReceipt(
            profile: String?,
            id: String,
            key: String,
        ): Boolean {
            receiptCalls++
            return onReceiptCheck?.invoke(profile, id, key) ?: receiptResult
        }

        override fun identityIndex(): SessionIdentityIndex =
            SessionIdentityIndex.from(
                directory = directory,
                archived = archivedEntries,
                forkLinks = forkLinks,
            )

        override fun resolveWritePolicy(
            session: SessionState,
            index: SessionIdentityIndex,
        ): SessionWritePolicy =
            policyOverride?.invoke(session, index)
                ?: resolveSessionWritePolicy(session, index, emptyMap())

        override fun quarantineForkSession(session: SessionState) {
            quarantined += session
            session.applyQuarantinedWritePolicy()
        }

        override fun sessions(): Map<String, SessionState> = state.sessions

        override fun canCreateLocal(profile: String?): Boolean = canCreateLocalResult

        override fun trackSession(
            id: String,
            profile: String?,
            fromNativeCreate: Boolean,
        ): SessionState {
            trackCalls++
            lastFromNativeCreate = fromNativeCreate
            return state.trackSession(
                id,
                profile,
                fromNativeCreate = fromNativeCreate,
                exactSlotOnly = true,
            )
        }

        override fun discardUnusedFreshSession(
            session: SessionState,
            originalSessionId: String,
            originalProfile: String?,
            expectedStoredId: String?,
        ): Boolean {
            discarded += DiscardCall(session, originalSessionId, originalProfile, expectedStoredId)
            return state
                .discardUnusedFreshSession(
                    session,
                    originalSessionId,
                    originalProfile,
                    expectedStoredId = expectedStoredId,
                ).also { discardResults += it }
        }

        override suspend fun startNative(
            target: SessionState,
            text: String,
            key: String,
        ): Boolean {
            started += StartCall(target, text, key)
            return onStartNative?.invoke(target, text, key) ?: startNativeResult
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        state = ChatState()
        ports = FakePorts(state)
        submitter = ParallelPlanSubmitter(ports)
    }

    @After
    fun tearDown() {
        state.dispose()
        Dispatchers.resetMain()
    }

    @Test
    fun preIoGuardsRejectWithoutCheckingReceipt() =
        runTest {
            ports.logged = false
            assertFalse(submitter.submit("alpha", 7, "child-1", "hello", "key-1"))
            assertEquals(0, ports.receiptCalls)

            ports.logged = true
            assertFalse(submitter.submit("alpha", 6, "child-1", "hello", "key-1"))
            assertEquals(0, ports.receiptCalls)

            assertFalse(submitter.submit("alpha", 7, "   ", "hello", "key-1"))
            assertEquals(0, ports.receiptCalls)

            assertFalse(submitter.submit("alpha", 7, profileSessionKey("alpha", "child-1"), "hello", "key-1"))
            assertEquals(0, ports.receiptCalls)

            ports.canChatResult = false
            assertFalse(submitter.submit("alpha", 7, "child-1", "hello", "key-1"))
            assertEquals(0, ports.receiptCalls)

            ports.canChatResult = true
            ports.hidden = true
            assertFalse(submitter.submit("alpha", 7, "child-1", "hello", "key-1"))
            assertEquals(0, ports.receiptCalls)
            assertTrue(ports.started.isEmpty())
        }

    @Test
    fun postIoRevocationRejectsBeforeStarting() =
        runTest {
            ports.onReceiptCheck = { _, _, _ ->
                ports.authGen = 8
                true
            }
            assertFalse(submitter.submit("alpha", 7, "child-1", "hello", "key-1"))
            assertEquals(1, ports.receiptCalls)
            assertEquals(0, ports.trackCalls)
            assertTrue(ports.started.isEmpty())

            ports.authGen = 7
            ports.onReceiptCheck = { _, _, _ ->
                ports.hidden = true
                true
            }
            assertFalse(submitter.submit("alpha", 7, "child-1", "hello", "key-2"))
            assertEquals(2, ports.receiptCalls)
            assertEquals(0, ports.trackCalls)
            assertTrue(ports.started.isEmpty())

            ports.hidden = false
            ports.onReceiptCheck = { _, _, _ ->
                ports.canChatResult = false
                true
            }
            assertFalse(submitter.submit("alpha", 7, "child-1", "hello", "key-3"))
            assertEquals(3, ports.receiptCalls)
            assertEquals(0, ports.trackCalls)
            assertTrue(ports.started.isEmpty())
        }

    @Test
    fun duplicateDirectoryEntriesAreRejected() =
        runTest {
            val qualified = profileSessionKey("alpha", "shared")
            val root = profileSessionKey("alpha", "root")
            ports.directory =
                SessionDirectory(
                    stored =
                        listOf(
                            DirectorySession(
                                sessionId = qualified,
                                aliases = emptySet(),
                                title = "First",
                                startedAt = 1L,
                                running = false,
                                storedSessionId = profileSessionKey("alpha", "stored-1"),
                                lineageRootId = root,
                                source = "cli",
                            ),
                            DirectorySession(
                                sessionId = qualified,
                                aliases = emptySet(),
                                title = "Second",
                                startedAt = 2L,
                                running = false,
                                storedSessionId = profileSessionKey("alpha", "stored-2"),
                                lineageRootId = root,
                                source = "cli",
                            ),
                        ),
                )

            assertFalse(submitter.submit("alpha", 7, "shared", "hello", "key-1"))
            assertEquals(0, ports.trackCalls)
            assertTrue(ports.started.isEmpty())
        }

    @Test
    fun duplicateExistingSessionsAreRejected() =
        runTest {
            state.trackSession("shared", "alpha", exactSlotOnly = true)
            state.trackSession("other", "alpha", exactSlotOnly = true).apply {
                storedSessionId = "shared"
            }

            assertFalse(submitter.submit("alpha", 7, "shared", "hello", "key-1"))
            assertEquals(0, ports.trackCalls)
            assertTrue(ports.started.isEmpty())
        }

    @Test
    fun archivedDirectoryEntryUpdatesExistingWritePolicyAndRejects() =
        runTest {
            val qualified = profileSessionKey("alpha", "old")
            val existing =
                state.trackSession("old", "alpha", exactSlotOnly = true).apply {
                    sourceChannel = "cli"
                    writePolicy = SessionWritePolicy.Writable
                }
            ports.directory =
                SessionDirectory(
                    stored =
                        listOf(
                            DirectorySession(
                                sessionId = qualified,
                                aliases = emptySet(),
                                title = "Archived",
                                startedAt = 1L,
                                running = false,
                                storedSessionId = qualified,
                                lineageRootId = qualified,
                                archived = true,
                                source = "cli",
                            ),
                        ),
                )

            assertFalse(submitter.submit("alpha", 7, "old", "hello", "key-1"))
            assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived), existing.writePolicy)
            assertTrue(ports.started.isEmpty())
        }

    @Test
    fun existingForkBoundarySessionIsQuarantinedAndRejected() =
        runTest {
            val parentKey = profileSessionKey("alpha", "parent")
            val childKey = profileSessionKey("alpha", "child")
            val existing =
                state.trackSession("parent", "alpha", exactSlotOnly = true).apply {
                    storedSessionId = "child"
                    sourceChannel = "cli"
                }
            ports.directory =
                SessionDirectory(
                    stored =
                        listOf(
                            DirectorySession(
                                sessionId = parentKey,
                                aliases = emptySet(),
                                title = "Parent",
                                startedAt = 1L,
                                running = false,
                                storedSessionId = parentKey,
                                lineageRootId = parentKey,
                                source = "cli",
                            ),
                            DirectorySession(
                                sessionId = childKey,
                                aliases = emptySet(),
                                title = "Child",
                                startedAt = 2L,
                                running = false,
                                storedSessionId = childKey,
                                lineageRootId = childKey,
                                source = "cli",
                                branchedFrom = parentKey,
                            ),
                        ),
                )
            ports.forkLinks =
                listOf(
                    SessionForkLink(
                        parentSessionId = parentKey,
                        childSessionId = childKey,
                        parentTitle = "Parent",
                        childTitle = "Child",
                    ),
                )

            assertFalse(submitter.submit("alpha", 7, "parent", "hello", "key-1"))
            assertEquals(listOf(existing), ports.quarantined)
            assertTrue(existing.forkQuarantined)
            assertTrue(ports.started.isEmpty())
        }

    @Test
    fun freshSessionRolledBackWhenStartNativeReturnsFalse() =
        runTest {
            ports.startNativeResult = false

            assertFalse(submitter.submit("alpha", 7, "fresh-1", "hello", "key-1"))
            assertEquals(1, ports.trackCalls)
            assertEquals(true, ports.lastFromNativeCreate)
            assertEquals(1, ports.started.size)
            assertEquals(1, ports.discarded.size)
            assertEquals("fresh-1", ports.discarded.single().originalSessionId)
            assertEquals("alpha", ports.discarded.single().originalProfile)
            assertNull(ports.discarded.single().expectedStoredId)
            assertTrue(state.sessions.isEmpty())
        }

    @Test
    fun freshLinearSessionBindsStoredIdAndRollsBackWithExpectedStoredId() =
        runTest {
            val logical = profileSessionKey("alpha", "root-1")
            val stored = profileSessionKey("alpha", "tip-1")
            ports.directory =
                SessionDirectory(
                    stored =
                        listOf(
                            DirectorySession(
                                sessionId = logical,
                                aliases = emptySet(),
                                title = "Linear",
                                startedAt = 1L,
                                running = false,
                                storedSessionId = stored,
                                lineageRootId = logical,
                                source = "cli",
                            ),
                        ),
                )
            ports.startNativeResult = false

            assertFalse(submitter.submit("alpha", 7, "root-1", "hello", "key-1"))
            assertEquals(false, ports.lastFromNativeCreate)
            assertEquals(1, ports.started.size)
            assertEquals(
                "tip-1",
                ports.started
                    .single()
                    .target.storedSessionId,
            )
            assertEquals(1, ports.discarded.size)
            assertEquals("tip-1", ports.discarded.single().expectedStoredId)
            assertTrue(state.sessions.isEmpty())
        }

    @Test
    fun freshLinearSessionCollidingOnResolvedStoredIsDiscarded() =
        runTest {
            val logical = profileSessionKey("alpha", "root-2")
            val stored = profileSessionKey("alpha", "tip-2")
            val other =
                state.trackSession("unrelated", "alpha", exactSlotOnly = true).apply {
                    forkQuarantined = true
                    confirmedRealSid = "tip-2"
                }
            ports.directory =
                SessionDirectory(
                    stored =
                        listOf(
                            DirectorySession(
                                sessionId = logical,
                                aliases = emptySet(),
                                title = "Linear",
                                startedAt = 1L,
                                running = false,
                                storedSessionId = stored,
                                lineageRootId = logical,
                                source = "cli",
                            ),
                        ),
                )

            assertFalse(submitter.submit("alpha", 7, "root-2", "hello", "key-1"))
            assertEquals(1, ports.trackCalls)
            assertEquals(1, ports.discarded.size)
            assertNull(ports.discarded.single().expectedStoredId)
            assertTrue(ports.started.isEmpty())
            assertSame(other, state.sessions[other.key])
            assertEquals(1, state.sessions.size)
        }

    @Test
    fun freshLinearSessionFailingPostBindPolicyCheckDiscardsWithExpectedStoredId() =
        runTest {
            val logical = profileSessionKey("alpha", "root-3")
            val stored = profileSessionKey("alpha", "tip-3")
            ports.directory =
                SessionDirectory(
                    stored =
                        listOf(
                            DirectorySession(
                                sessionId = logical,
                                aliases = emptySet(),
                                title = "Linear",
                                startedAt = 1L,
                                running = false,
                                storedSessionId = stored,
                                lineageRootId = logical,
                                source = "cli",
                            ),
                        ),
                )
            ports.policyOverride = { session, _ ->
                if (session.storedSessionId == "tip-3") {
                    SessionWritePolicy.PendingSourceVerification
                } else {
                    SessionWritePolicy.Writable
                }
            }

            assertFalse(submitter.submit("alpha", 7, "root-3", "hello", "key-1"))
            assertEquals(1, ports.discarded.size)
            assertEquals("tip-3", ports.discarded.single().expectedStoredId)
            assertTrue(ports.started.isEmpty())
            assertTrue(state.sessions.isEmpty())
        }

    @Test
    fun freshLocalCreateRequiresReceiptAndDirectoryReadiness() =
        runTest {
            ports.receiptResult = false
            assertFalse(submitter.submit("alpha", 7, "fresh-no-receipt", "hello", "key-1"))
            assertEquals(0, ports.trackCalls)

            ports.receiptResult = true
            ports.canCreateLocalResult = false
            assertFalse(submitter.submit("alpha", 7, "fresh-no-dir", "hello", "key-2"))
            assertEquals(0, ports.trackCalls)

            ports.canCreateLocalResult = true
            assertTrue(submitter.submit("alpha", 7, "fresh-ok", "hello", "key-3"))
            assertEquals(1, ports.trackCalls)
            assertEquals(1, ports.started.size)
            assertTrue(ports.discarded.isEmpty())
            assertNotNull(state.sessions.values.singleOrNull { it.sessionId == "fresh-ok" })
        }

    @Test
    fun idempotentLiveOrPendingMatchReturnsTrueWithoutRestarting() =
        runTest {
            val liveSession =
                state.trackSession("live-child", "alpha", exactSlotOnly = true).apply {
                    sourceChannel = "cli"
                    live = LiveTurn(createKey = "idem-live")
                }
            assertTrue(submitter.submit("alpha", 7, "live-child", "hello", "idem-live"))
            assertTrue(ports.started.isEmpty())
            assertSame(liveSession, state.sessions[liveSession.key])

            val pendingSession =
                state.trackSession("pending-child", "alpha", exactSlotOnly = true).apply {
                    sourceChannel = "cli"
                    nativePending = NativeCheckpoint()
                    lastCreateKey = "idem-pending"
                }
            assertTrue(submitter.submit("alpha", 7, "pending-child", "hello", "idem-pending"))
            assertTrue(ports.started.isEmpty())
            assertSame(pendingSession, state.sessions[pendingSession.key])

            pendingSession.nativePending = null
            assertTrue(submitter.submit("alpha", 7, "pending-child", "hello", "idem-pending"))
            assertEquals(1, ports.started.size)
            assertSame(pendingSession, ports.started.single().target)
        }

    @Test
    fun startNativeSuspendWithSlotSwapPreservesReplacementSession() =
        runTest {
            val gate = CompletableDeferred<Boolean>()
            ports.onStartNative = { _, _, _ -> gate.await() }

            var submitResult: Boolean? = null
            val job =
                launch {
                    submitResult = submitter.submit("alpha", 7, "fresh-swap", "hello", "key-swap")
                }
            runCurrent()

            val original = state.sessions.values.single { it.sessionId == "fresh-swap" }
            val replacement =
                SessionState(original.key).apply {
                    botProfile = "alpha"
                    sessionId = "fresh-swap"
                    sourceChannel = "local"
                }
            state.sessions[original.key] = replacement

            gate.complete(false)
            runCurrent()
            job.join()

            assertEquals(false, submitResult)
            assertEquals(1, ports.started.size)
            assertEquals(1, ports.discarded.size)
            assertEquals(listOf(false), ports.discardResults)
            assertSame(replacement, state.sessions[original.key])
            assertTrue(original.key in state.order)
        }

    @Test
    fun sameKeyApprovalAndPendingReentryRejectsWithoutDeletionOrResend() =
        runTest {
            val gate = CompletableDeferred<Boolean>()
            ports.onStartNative = { target, _, key ->
                target.live =
                    LiveTurn(createKey = key).apply {
                        parts =
                            listOf(
                                Part.Approval(
                                    requestId = "req-1",
                                    command = "echo hi",
                                    description = "Approve",
                                    choices = listOf("allow", "deny"),
                                ),
                            )
                    }
                target.nativePending = NativeCheckpoint()
                target.lastCreateKey = key
                gate.await()
            }

            var firstResult: Boolean? = null
            val firstJob =
                launch {
                    firstResult = submitter.submit("alpha", 7, "fresh-pending", "hello", "same-key")
                }
            runCurrent()

            val tracked = state.sessions.values.single { it.sessionId == "fresh-pending" }
            assertTrue(tracked.live?.hasOpenApproval == true)
            assertEquals(1, ports.started.size)

            assertTrue(submitter.submit("alpha", 7, "fresh-pending", "hello", "same-key"))
            assertEquals(1, ports.started.size)
            assertTrue(ports.discarded.isEmpty())
            assertSame(tracked, state.sessions[tracked.key])

            gate.complete(false)
            runCurrent()
            firstJob.join()

            assertEquals(false, firstResult)
            assertEquals(1, ports.started.size)
            assertEquals(1, ports.discarded.size)
            assertEquals(listOf(false), ports.discardResults)
            assertSame(tracked, state.sessions[tracked.key])
            assertTrue(tracked.key in state.order)
            assertTrue(tracked.live?.hasOpenApproval == true)
            assertNotNull(tracked.nativePending)
            assertEquals("same-key", tracked.lastCreateKey)
        }
}
