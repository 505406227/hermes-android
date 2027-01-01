package app.hermes.android

import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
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

@OptIn(ExperimentalCoroutinesApi::class)
class RootStartupAndHandoffHostTest {
    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDownMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun savePhoneEditorEnforcesEveryPhoneRoomDirectoryEpochAndDraftGuard() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val state =
            ChatState(ComposerDraftStore(prefs)).apply {
                logged = true
                queueRestoreReady = true
            }
        try {
            val editor = state.composerFor("alpha")
            state.openComposer()

            fun attempt(
                isPhone: Boolean = true,
                knownProfiles: Collection<String> = listOf("alpha"),
                denied: (String) -> Boolean = { false },
                hasRoom: (String) -> Boolean = { false },
                canEdit: (SessionState) -> Boolean = { true },
                epoch: (String) -> String? = { "epoch-1" },
            ): Boolean =
                savePhoneEditorIfAllowed(
                    isPhone = isPhone,
                    prefs = prefs,
                    accountKey = "acct-1",
                    state = state,
                    knownDirectoryProfiles = knownProfiles,
                    isDirectoryDenied = denied,
                    hasDraftGroupRoom = hasRoom,
                    canEditTarget = canEdit,
                    previewEpoch = epoch,
                )

            assertFalse(attempt(isPhone = false))
            assertFalse(attempt(knownProfiles = emptyList()))
            assertFalse(attempt(denied = { it == "alpha" }))
            assertFalse(attempt(hasRoom = { true }))
            assertFalse(attempt(canEdit = { false }))
            assertFalse(attempt(epoch = { null }))

            state.queueRestoreReady = false
            assertFalse(attempt())
            state.queueRestoreReady = true

            state.logged = false
            assertFalse(attempt())
            state.logged = true

            val other = state.trackSession("sid-other", "alpha")
            state.currentKey = other.key
            assertFalse(attempt())
            state.openComposer()
            assertNull(prefs.getString("mo_current_editor:acct-1", null))

            assertTrue(attempt())
            assertEquals(newComposerSlot("alpha"), prefs.getString("mo_current_editor:acct-1", null))
            assertEquals("epoch-1", prefs.getString("mo_phone_preview_owner:${editor.composerSlot}", null))
        } finally {
            state.dispose()
        }
    }

    @Test
    fun onStopFlushOrdersEditorDraftBeforeSavePhoneEditorAndReadingPosition() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        try {
            val editor = state.composerFor("alpha")
            val events = mutableListOf<String>()

            // Empty draft skips savePhoneEditor but still flushes reading position.
            flushPhoneEditorAndReadingPositionOnStop(
                isPhone = true,
                logged = true,
                current = editor,
                savePhoneEditor = { events += "saveEditor" },
                saveReadingPositionNow = { events += "saveReading:${it.key}" },
            )
            assertEquals(listOf("saveReading:${editor.key}"), events)

            // Non-empty draft on phone saves editor strictly before reading position.
            events.clear()
            editor.composerEditor.edit { append("hello") }
            flushPhoneEditorAndReadingPositionOnStop(
                isPhone = true,
                logged = true,
                current = editor,
                savePhoneEditor = {
                    assertTrue(editor.hasComposerDraft)
                    events += "saveEditor"
                },
                saveReadingPositionNow = { events += "saveReading:${it.key}" },
            )
            assertEquals(listOf("saveEditor", "saveReading:${editor.key}"), events)

            // Logged out or non-phone skips savePhoneEditor even when draft exists.
            events.clear()
            flushPhoneEditorAndReadingPositionOnStop(
                isPhone = false,
                logged = true,
                current = editor,
                savePhoneEditor = { events += "saveEditor" },
                saveReadingPositionNow = { events += "saveReading:${it.key}" },
            )
            assertEquals(listOf("saveReading:${editor.key}"), events)

            events.clear()
            flushPhoneEditorAndReadingPositionOnStop(
                isPhone = true,
                logged = false,
                current = editor,
                savePhoneEditor = { events += "saveEditor" },
                saveReadingPositionNow = { events += "saveReading:${it.key}" },
            )
            assertEquals(listOf("saveReading:${editor.key}"), events)
        } finally {
            state.dispose()
        }
    }

    @Test
    fun handoffAccountReadyAndPrivateChatFenceEveryCondition() =
        runBlocking {
            withDashboardTestApi { _, api ->
                val scope = AccountStorageScope.forAccount(api.origin, requireNotNull(api.identity))
                val account = DashboardAccount(api, scope, "test-owner")
                val otherAccount = DashboardAccount(api, scope, "other-owner")

                fun ready(
                    dashboardAccount: DashboardAccount? = account,
                    currentDashboardAccount: DashboardAccount? = account,
                    authGeneration: Int = 4,
                    uiAuth: Int = 4,
                    queueRestoreReady: Boolean = true,
                    taskAccessActive: Boolean = true,
                    directoryVerified: Boolean = true,
                    directoryDenied: Boolean = false,
                ): Boolean =
                    isHandoffAccountReady(
                        dashboardAccount = dashboardAccount,
                        api = api,
                        currentDashboardAccount = currentDashboardAccount,
                        authGeneration = authGeneration,
                        uiAuth = uiAuth,
                        queueRestoreReady = queueRestoreReady,
                        taskAccessActive = taskAccessActive,
                        directoryVerified = directoryVerified,
                        directoryDenied = directoryDenied,
                    )

                assertTrue(ready())
                assertFalse(ready(dashboardAccount = null))
                assertFalse(ready(currentDashboardAccount = otherAccount))
                assertFalse(ready(authGeneration = 3, uiAuth = 4))
                assertFalse(ready(queueRestoreReady = false))
                assertFalse(ready(taskAccessActive = false))
                assertFalse(ready(directoryVerified = false))
                assertFalse(ready(directoryDenied = true))

                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                val state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
                try {
                    val navigation = MobileNavigation(HomePage.Chat)
                    val composer = state.composerFor("alpha")
                    state.openComposer()
                    val room =
                        HostedGroupRoom(
                            profile = "alpha",
                            id = "room-1",
                            name = "Group",
                            members = listOf(HostedGroupMember("alpha", "m1")),
                            created = true,
                            updatedAt = 1L,
                        )

                    assertTrue(canHostHandoffPrivateChat(state, composer, navigation, null) { true })
                    assertFalse(canHostHandoffPrivateChat(state, composer, navigation, room) { true })
                    assertFalse(canHostHandoffPrivateChat(state, composer, navigation, null) { false })

                    navigation.workspace = HermesWorkspace.Directory(HomeTab.Activity)
                    assertFalse(canHostHandoffPrivateChat(state, composer, navigation, null) { true })
                } finally {
                    state.dispose()
                }
            }
        }

    @Test
    fun startupHandoffColdStartStatesWaitRegardlessOfQueueRestore() {
        val gate = StartupHandoffLifecycleGate(StartupHandoffLifecycleState())
        for (phase in listOf(Lifecycle.State.INITIALIZED, Lifecycle.State.CREATED, Lifecycle.State.STARTED)) {
            gate.state = gate.state.onState(phase)
            assertFalse(gate.state.seenResumed)
            assertFalse(gate.state.leftForeground)
            for (queueReady in listOf(false, true)) {
                assertEquals(
                    StartupHandoffDecision.Wait,
                    evaluateStartupHandoffGate(
                        logged = true,
                        sameAccount = true,
                        sameHome = true,
                        interacted = false,
                        previewEpochMatches = true,
                        unlocked = true,
                        lifecycleState = gate.state,
                        foreground = phase,
                        queueRestoreReady = queueReady,
                        currentMatchesSession = true,
                        composerAwaitingBot = false,
                    ),
                )
            }
        }
        assertTrue(gate.state.seenStarted)

        val eventGate =
            StartupHandoffLifecycleState()
                .onEvent(Lifecycle.Event.ON_CREATE)
                .onEvent(Lifecycle.Event.ON_ANY)
                .onEvent(Lifecycle.Event.ON_START)
        assertEquals(
            StartupHandoffLifecycleState(seenStarted = true, seenResumed = false, leftForeground = false),
            eventGate,
        )
        assertEquals(
            StartupHandoffDecision.Wait,
            evaluateStartupHandoffGate(
                logged = true,
                sameAccount = true,
                sameHome = true,
                interacted = false,
                previewEpochMatches = true,
                unlocked = true,
                lifecycleState = eventGate,
                foreground = Lifecycle.State.STARTED,
                queueRestoreReady = true,
                currentMatchesSession = true,
                composerAwaitingBot = false,
            ),
        )
    }

    @Test
    fun startupHandoffFirstResumedGatesAndReadyIncludingDirectoryDenied() {
        val resumedState =
            StartupHandoffLifecycleState()
                .onState(Lifecycle.State.INITIALIZED)
                .onState(Lifecycle.State.CREATED)
                .onState(Lifecycle.State.STARTED)
                .onState(Lifecycle.State.RESUMED)
        assertEquals(
            StartupHandoffLifecycleState(seenStarted = true, seenResumed = true, leftForeground = false),
            resumedState,
        )

        fun eval(
            queueRestoreReady: Boolean = true,
            currentMatchesSession: Boolean = true,
            composerAwaitingBot: Boolean = false,
        ): StartupHandoffDecision =
            evaluateStartupHandoffGate(
                logged = true,
                sameAccount = true,
                sameHome = true,
                interacted = false,
                previewEpochMatches = true,
                unlocked = true,
                lifecycleState = resumedState,
                foreground = Lifecycle.State.RESUMED,
                queueRestoreReady = queueRestoreReady,
                currentMatchesSession = currentMatchesSession,
                composerAwaitingBot = composerAwaitingBot,
            )

        assertEquals(StartupHandoffDecision.Wait, eval(queueRestoreReady = false))
        assertEquals(StartupHandoffDecision.Wait, eval(currentMatchesSession = false))
        assertEquals(StartupHandoffDecision.Wait, eval(composerAwaitingBot = true))
        assertEquals(StartupHandoffDecision.ApplyAndClear, eval())

        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val state = ChatState(ComposerDraftStore(prefs))
        try {
            val awaitingUnchecked = isComposerAwaitingBot(state = state, directoryDenied = false)
            val awaitingDenied = isComposerAwaitingBot(state = state, directoryDenied = true)
            assertTrue(awaitingUnchecked)
            assertFalse(awaitingDenied)
            assertEquals(StartupHandoffDecision.Wait, eval(composerAwaitingBot = awaitingUnchecked))
            assertEquals(StartupHandoffDecision.ApplyAndClear, eval(composerAwaitingBot = awaitingDenied))

            // Bound composer botProfile no longer waits for directory lookup.
            state.composerFor("alpha")
            state.openComposer()
            val boundComposerAwaiting = isComposerAwaitingBot(state = state, directoryDenied = false)
            assertFalse(boundComposerAwaiting)
            assertEquals(StartupHandoffDecision.ApplyAndClear, eval(composerAwaitingBot = boundComposerAwaiting))

            // Non-composer active session never awaits a bot profile even when botProfile is null.
            val nonComposer = state.trackSession("sid-non-composer", null)
            state.currentKey = nonComposer.key
            val nonComposerAwaiting = isComposerAwaitingBot(state = state, directoryDenied = false)
            assertFalse(nonComposerAwaiting)
            assertEquals(StartupHandoffDecision.ApplyAndClear, eval(composerAwaitingBot = nonComposerAwaiting))
        } finally {
            state.dispose()
        }
    }

    @Test
    fun startupHandoffGenuineLeavesLatchAndReentryStaysCleared() {
        val resumed =
            StartupHandoffLifecycleState()
                .onEvent(Lifecycle.Event.ON_CREATE)
                .onEvent(Lifecycle.Event.ON_START)
                .onEvent(Lifecycle.Event.ON_RESUME)

        fun eval(
            lifecycleState: StartupHandoffLifecycleState,
            foreground: Lifecycle.State,
        ): StartupHandoffDecision =
            evaluateStartupHandoffGate(
                logged = true,
                sameAccount = true,
                sameHome = true,
                interacted = false,
                previewEpochMatches = true,
                unlocked = true,
                lifecycleState = lifecycleState,
                foreground = foreground,
                queueRestoreReady = true,
                currentMatchesSession = true,
                composerAwaitingBot = false,
            )

        // RESUMED -> STARTED / ON_PAUSE (no STOPPED enum in AndroidX).
        val pausedByState = resumed.onState(Lifecycle.State.STARTED)
        assertTrue(pausedByState.leftForeground)
        assertEquals(StartupHandoffDecision.Clear, eval(pausedByState, Lifecycle.State.STARTED))
        assertEquals(StartupHandoffDecision.Clear, eval(resumed, Lifecycle.State.STARTED))
        val pausedByEvent = resumed.onEvent(Lifecycle.Event.ON_PAUSE)
        assertTrue(pausedByEvent.leftForeground)
        assertEquals(StartupHandoffDecision.Clear, eval(pausedByEvent, Lifecycle.State.STARTED))

        // RESUMED -> CREATED / ON_STOP.
        val stoppedByState = resumed.onState(Lifecycle.State.CREATED)
        assertTrue(stoppedByState.leftForeground)
        assertEquals(StartupHandoffDecision.Clear, eval(stoppedByState, Lifecycle.State.CREATED))
        val stoppedByEvent = resumed.onEvent(Lifecycle.Event.ON_STOP)
        assertTrue(stoppedByEvent.leftForeground)
        assertEquals(StartupHandoffDecision.Clear, eval(stoppedByEvent, Lifecycle.State.CREATED))

        // STARTED -> CREATED / ON_STOP before first RESUMED.
        val startedOnly = StartupHandoffLifecycleState().onState(Lifecycle.State.STARTED)
        val stoppedBeforeResumeState = startedOnly.onState(Lifecycle.State.CREATED)
        assertTrue(stoppedBeforeResumeState.leftForeground)
        assertEquals(StartupHandoffDecision.Clear, eval(stoppedBeforeResumeState, Lifecycle.State.CREATED))
        val stoppedBeforeResumeEvent = startedOnly.onEvent(Lifecycle.Event.ON_STOP)
        assertTrue(stoppedBeforeResumeEvent.leftForeground)
        assertEquals(StartupHandoffDecision.Clear, eval(stoppedBeforeResumeEvent, Lifecycle.State.CREATED))
        assertTrue(startedOnly.onState(Lifecycle.State.INITIALIZED).leftForeground)
        assertTrue(startedOnly.onEvent(Lifecycle.Event.ON_CREATE).leftForeground)

        // DESTROYED / ON_DESTROY (both cold start and after RESUMED).
        val destroyedByState = StartupHandoffLifecycleState().onState(Lifecycle.State.DESTROYED)
        assertTrue(destroyedByState.leftForeground)
        assertEquals(StartupHandoffDecision.Clear, eval(destroyedByState, Lifecycle.State.DESTROYED))
        val destroyedByEvent = resumed.onEvent(Lifecycle.Event.ON_DESTROY)
        assertTrue(destroyedByEvent.leftForeground)
        assertEquals(StartupHandoffDecision.Clear, eval(destroyedByEvent, Lifecycle.State.DESTROYED))
        assertTrue(StartupHandoffLifecycleState().onEvent(Lifecycle.Event.ON_PAUSE).leftForeground)
        assertTrue(StartupHandoffLifecycleState().onEvent(Lifecycle.Event.ON_STOP).leftForeground)

        // Re-entry RESUMED after every latched leave stays Clear.
        for (latched in listOf(
            pausedByState,
            pausedByEvent,
            stoppedByState,
            stoppedByEvent,
            stoppedBeforeResumeState,
            stoppedBeforeResumeEvent,
            destroyedByState,
            destroyedByEvent,
        )) {
            val reenteredState = latched.onState(Lifecycle.State.RESUMED)
            val reenteredEvent = latched.onEvent(Lifecycle.Event.ON_RESUME)
            assertTrue(reenteredState.leftForeground)
            assertTrue(reenteredEvent.leftForeground)
            assertEquals(StartupHandoffDecision.Clear, eval(reenteredState, Lifecycle.State.RESUMED))
            assertEquals(StartupHandoffDecision.Clear, eval(reenteredEvent, Lifecycle.State.RESUMED))
        }
    }

    @Test
    fun startupHandoffLockScreenAndHardInvalidationsClearAcrossStates() {
        val phases =
            listOf(
                Lifecycle.State.INITIALIZED,
                Lifecycle.State.CREATED,
                Lifecycle.State.STARTED,
                Lifecycle.State.RESUMED,
            )

        fun eval(
            phase: Lifecycle.State,
            logged: Boolean = true,
            sameAccount: Boolean = true,
            sameHome: Boolean = true,
            interacted: Boolean = false,
            previewEpochMatches: Boolean = true,
            unlocked: Boolean = true,
            lifecycleState: StartupHandoffLifecycleState = StartupHandoffLifecycleState(),
        ): StartupHandoffDecision =
            evaluateStartupHandoffGate(
                logged = logged,
                sameAccount = sameAccount,
                sameHome = sameHome,
                interacted = interacted,
                previewEpochMatches = previewEpochMatches,
                unlocked = unlocked,
                lifecycleState = lifecycleState,
                foreground = phase,
                queueRestoreReady = true,
                currentMatchesSession = true,
                composerAwaitingBot = false,
            )

        // Locked during startup and locked at RESUMED.
        for (phase in phases) {
            assertEquals(StartupHandoffDecision.Clear, eval(phase = phase, unlocked = false))
        }

        // Unlocked after screen-off latch stays Clear.
        val latchedAfterLock =
            StartupHandoffLifecycleState(seenStarted = true, seenResumed = true, leftForeground = true)
        assertEquals(
            StartupHandoffDecision.Clear,
            eval(phase = Lifecycle.State.RESUMED, unlocked = true, lifecycleState = latchedAfterLock),
        )

        // Every hard invalidation clears across INITIALIZED, CREATED, STARTED, and RESUMED.
        for (phase in phases) {
            assertEquals(StartupHandoffDecision.Clear, eval(phase = phase, sameAccount = false))
            assertEquals(StartupHandoffDecision.Clear, eval(phase = phase, logged = false))
            assertEquals(StartupHandoffDecision.Clear, eval(phase = phase, sameHome = false))
            assertEquals(StartupHandoffDecision.Clear, eval(phase = phase, previewEpochMatches = false))
            assertEquals(StartupHandoffDecision.Clear, eval(phase = phase, interacted = true))
        }
    }
}
