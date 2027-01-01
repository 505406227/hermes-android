package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SubagentControlClientGuardTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val drafts = ComposerDraftStore(prefs)
    private lateinit var state: ChatState
    private lateinit var owner: SessionState
    private lateinit var initialTurn: LiveTurn

    private var route = 1L
    private var gatewayAuth = 10L
    private var canAttempt = true
    private var grant = 100L
    private var retained = true
    private var epoch = 20L
    private var hidden = false
    private var canReceive = true
    private var canStart = true
    private var selectionValid = true
    private var calls = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        state =
            ChatState(drafts).apply {
                logged = true
                authGeneration = 7
            }
        initialTurn = LiveTurn(createKey = "turn-1")
        owner =
            SessionState("local-1").apply {
                botProfile = "alpha"
                sessionId = "sid-1"
                storedSessionId = "stored-1"
                live = initialTurn
            }
        state.sessions[owner.key] = owner
        resetFlags()
    }

    @After
    fun tearDown() {
        state.appScope.cancel()
        Dispatchers.resetMain()
    }

    private fun resetFlags() {
        state.logged = true
        state.authGeneration = 7
        state.sessions.clear()
        state.sessions[owner.key] = owner
        owner.botProfile = "alpha"
        owner.sessionId = "sid-1"
        owner.storedSessionId = "stored-1"
        owner.stale = false
        owner.receiptEditorKey = null
        owner.live = initialTurn
        route = 1L
        gatewayAuth = 10L
        canAttempt = true
        grant = 100L
        retained = true
        epoch = 20L
        hidden = false
        canReceive = true
        canStart = true
        selectionValid = true
        calls = 0
    }

    private fun makeClient(
        beforeDispatch: () -> Unit = {},
        afterDispatch: () -> Unit = {},
    ): SubagentControlClient =
        createGuardedSubagentControlClient(
            state = state,
            routeEpoch = { route },
            gatewayAuthGeneration = { gatewayAuth },
            canAttemptTask = { _, _, _ -> canAttempt },
            profileGrant = { grant },
            captureSessionRecheck = { _, _ -> { retained } },
            captureSessionEpoch = { epoch },
            isSessionEpochCurrent = { _, expected -> epoch == expected },
            isSessionHidden = { _, _ -> hidden },
            canReceiveChat = { _, expectedGrant -> canReceive && grant == expectedGrant },
            canStartChat = { canStart },
            callParityTool = { _, _, _, checkBeforeSend ->
                beforeDispatch()
                checkBeforeSend()
                calls++
                afterDispatch()
                JSONObject()
                    .put("profile", "alpha")
                    .put("session_id", "sid-1")
                    .put("subagent_id", "sub-1")
                    .put("found", true)
                    .put("status", "interrupted")
            },
        )

    private suspend fun invokeInterrupt(client: SubagentControlClient): SubagentInterruptOutcome =
        client
            .guarded { selectionValid }
            .interruptSubagent(
                profile = "alpha",
                sessionId = "sid-1",
                subagentId = "sub-1",
            )

    private suspend fun assertUnconfirmed(
        label: String,
        expectedCalls: Int,
        action: suspend () -> Unit,
    ) {
        try {
            action()
            fail("Expected NativeTurnUnconfirmed for $label")
        } catch (_: NativeTurnUnconfirmed) {
            assertEquals(label, expectedCalls, calls)
        }
    }

    @Test
    fun allGuardsPassBeforeSendAndAfterResponseWhenStateIsStable() =
        runTest(dispatcher) {
            val client = makeClient()
            val result = invokeInterrupt(client)
            assertTrue(result.found)
            assertEquals("sub-1", result.subagentId)
            assertEquals(1, calls)
        }

    @Test
    fun everyPreSendGuardRejectsWithZeroTransportCalls() =
        runTest(dispatcher) {
            val mutations =
                listOf<Pair<String, () -> Unit>>(
                    "verifySelection" to { selectionValid = false },
                    "routeEpoch" to { route++ },
                    "canAttemptTask" to { canAttempt = false },
                    "logged" to { state.logged = false },
                    "authGeneration" to { state.authGeneration = 8 },
                    "sessionReplaced" to {
                        state.sessions[owner.key] =
                            SessionState(owner.key).apply {
                                botProfile = "alpha"
                                sessionId = "sid-1"
                                live = initialTurn
                            }
                    },
                    "gatewayAuthGeneration" to { gatewayAuth++ },
                    "accessRevision" to { owner.holdForAccessLoss() },
                    "liveTurnChanged" to { owner.live = LiveTurn(createKey = "turn-2") },
                    "stale" to { owner.stale = true },
                    "directoryViewOnly" to { owner.receiptEditorKey = "receipt-1" },
                    "botProfileChanged" to { owner.botProfile = "beta" },
                    "sessionIdChanged" to { owner.sessionId = "sid-other" },
                    "retainedRevoked" to { retained = false },
                    "sessionHidden" to { hidden = true },
                    "sessionEpochChanged" to { epoch++ },
                    "canReceiveChat" to { canReceive = false },
                    "canStartChat" to { canStart = false },
                )
            for ((label, mutate) in mutations) {
                resetFlags()
                val client = makeClient(beforeDispatch = mutate)
                assertUnconfirmed(label, expectedCalls = 0) { invokeInterrupt(client) }
            }
        }

    @Test
    fun postResponseGuardRejectsStaleResponseEvenAfterSend() =
        runTest(dispatcher) {
            val mutations =
                listOf<Pair<String, () -> Unit>>(
                    "verifySelection" to { selectionValid = false },
                    "routeEpoch" to { route++ },
                    "authGeneration" to { state.authGeneration = 8 },
                    "gatewayAuthGeneration" to { gatewayAuth++ },
                    "accessRevision" to { owner.holdForAccessLoss() },
                    "sessionEpochChanged" to { epoch++ },
                    "sessionHidden" to { hidden = true },
                    "canReceiveChat" to { canReceive = false },
                )
            for ((label, mutate) in mutations) {
                resetFlags()
                val client = makeClient(afterDispatch = mutate)
                assertUnconfirmed("post:$label", expectedCalls = 1) { invokeInterrupt(client) }
            }
        }

    @Test
    fun missingOrAmbiguousSessionOwnerFailsBeforeDispatch() =
        runTest(dispatcher) {
            state.sessions.clear()
            assertUnconfirmed("missingOwner", expectedCalls = 0) { invokeInterrupt(makeClient()) }

            state.sessions[owner.key] = owner
            val duplicate =
                SessionState("local-2").apply {
                    botProfile = "alpha"
                    sessionId = "sid-1"
                }
            state.sessions[duplicate.key] = duplicate
            assertUnconfirmed("ambiguousOwner", expectedCalls = 0) { invokeInterrupt(makeClient()) }
        }
}
