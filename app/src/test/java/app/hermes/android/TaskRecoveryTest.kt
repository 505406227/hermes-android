package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskRecoveryTest {
    private val origin = TaskOwner("https://one.example", "account", 2, 3, "bot", 4, 5L to 6L)
    private val now = 1_700_000_000_000L
    private val limit =
        ErrorSignal(
            httpStatus = 429,
            headers = mapOf("Retry-After" to "30"),
            nowMs = now,
            partialState = ErrorPartialExecutionState(ErrorDeliveryState.NOT_SENT),
        )
    private val report = ErrorRecoveryClassifier.classify(limit)

    private fun failedSubmission(): SessionState =
        SessionState("local").apply {
            botProfile = origin.profile
            sessionId = "session"
            lastCreateKey = "submit"
            pendingText = "本轮原稿"
            input = "下一条消息"
            nativePending = NativeCheckpoint()
            live =
                LiveTurn().apply {
                    native =
                        NativeTurnStream(checkNotNull(nativePending)).apply {
                            recoveryAction = NativeRecoveryAction.BeforeAdmission
                        }
                }
        }

    private fun witness(session: SessionState) =
        RecoveryTicket(
            TaskLocation.capture(origin, session, 9),
            RecoveryKind.Submission,
            report,
            session,
        )

    private fun arm(
        scheduler: RetryAfterScheduler,
        ticket: RecoveryTicket,
    ): ArmedRetryTask =
        (scheduler.armRetryOnce(report, ticket.scope, ticket.request, "fixed test payload", nowMs = now) as ArmRetryOutcome.Armed).task

    @Test fun lateRepliesOrReceiptsPreventReplayingTheOldBody() {
        val session = failedSubmission()
        val ticket = witness(session)
        assertTrue(ticket.cleanOriginal())
        val turn = checkNotNull(session.live)
        turn.appendText("模型回复")
        assertFalse(ticket.cleanOriginal())
        val state = executionState(turn, session.nativePending, refused = false, draftRetained = false)
        assertTrue(state.hasPossibleSideEffects)
        assertTrue(state.hasPartialOutput)
        assertFalse(state.draftPreserved)
        val second = failedSubmission()
        val original = witness(second)
        second.live!!.native!!.bind("accepted", 18L)
        assertFalse(original.cleanOriginal())
        assertTrue(executionState(second.live!!, second.nativePending, true, false).hasPossibleSideEffects)
    }

    @Test fun changingEditorSubmissionQueueEpochOrAccessInvalidatesTheWitness() {
        listOf<SessionState.() -> Unit>(
            { input = "新草稿" },
            { lastCreateKey = "new" },
            { pendingText = "新内容" },
            { historyEpoch++ },
            { nativePending = nativePending!!.copy(maybeAccepted = true) },
            { check(saveComposer(queue.copy(paused = !queue.paused))) },
            { holdForAccessLoss() },
            { live = LiveTurn() },
        ).forEach { change ->
            val session = failedSubmission()
            val original = witness(session)
            assertTrue(original.cleanOriginal())
            session.change()
            assertFalse(original.cleanOriginal())
        }
    }

    @Test fun resolutionRequiresTheOriginalAccountProfileSessionAndExactGrantAndExecutionEpoch() =
        runTest {
            val ticket = witness(failedSubmission())
            val matching = ticket.context(false)
            val sid = ticket.scope.sessionId
            val epoch = ticket.scope.sessionTurnEpoch
            val contexts =
                listOf(
                    matching.copy(activeBotProfile = "bot2"),
                    matching.copy(activeAccountId = "account2"),
                    matching.copy(activeServerOrigin = "https://other.example"),
                    matching.copy(activeSessionId = "next"),
                    matching.copy(activeSessionId = null),
                    matching.copy(currentAuthEpoch = 9),
                    matching.copy(currentGrantRevision = 3),
                    matching.copy(currentGrantRevision = 5),
                    matching.copy(sessionTurnEpochs = emptyMap()),
                    matching.copy(sessionTurnEpochs = mapOf(sid to epoch - 1)),
                    matching.copy(sessionTurnEpochs = mapOf(sid to epoch + 1)),
                    matching.copy(revoked = true),
                )
            var calls = 0
            for (wrong in contexts) {
                val scheduler = RetryAfterScheduler(InMemoryRetryAfterTaskStore())
                val task = arm(scheduler, ticket)

                suspend fun run(context: RetryContextSnapshot) =
                    scheduler.triggerDueTask(
                        task.taskId,
                        context,
                        executor = {
                            calls++
                            Result.success(Unit)
                        },
                        nowMs = now + 31_000,
                    )
                assertTrue(run(wrong) is RetryExecutionOutcome.Invalidated)
                assertTrue(run(matching) is RetryExecutionOutcome.SkippedAlreadyHandled)
            }
            assertEquals(0, calls)
        }

    @Test fun successfulScopedRetryCannotDismissADifferentVisibleErrorOrUseTheOtherDraft() =
        runTest {
            val scheduler = RetryAfterScheduler(InMemoryRetryAfterTaskStore(), nowProvider = { now })
            val controller = ErrorRecoveryController(scheduler) { now }
            controller.presentError(limit)
            val ticket = witness(failedSubmission())
            val task = (controller.armRetryOnce(ticket.scope, ticket.request, "first") as ArmRetryOutcome.Armed).task
            val visible = controller.presentError(ErrorSignal(httpStatus = 401, nowMs = now + 1))
            val calls = mutableListOf<String>()
            repeat(2) {
                triggerDueParityRetries(
                    controller,
                    ticket.context(false),
                    isTurnRunning = { false },
                    executeRetry = {
                        assertTrue(scheduler.executing(it))
                        calls.add(it.taskId)
                    },
                    taskId = task.taskId,
                    nowMs = now + 31_000,
                )
            }
            assertSame(visible, controller.activeReport)
            assertEquals(listOf(task.taskId), calls)
            assertFalse(scheduler.executing(task))
        }

    @Test fun missingStaleOrUnregisteredBackgroundWitnessCannotClaimSuccess() =
        runTest {
            val task = arm(RetryAfterScheduler(InMemoryRetryAfterTaskStore()), witness(failedSubmission()))
            assertFalse(RetryAfterBackgroundRuntime.wake(task.taskId, task.idempotencyKey))
            var calls = 0
            val first = RetryAfterBackgroundRuntime.register(task) { error("stale host") }
            val second =
                RetryAfterBackgroundRuntime.register(task) {
                    calls++
                    true
                }
            try {
                first()
                assertFalse(RetryAfterBackgroundRuntime.wake(task.taskId, "wrong-key"))
                assertFalse(RetryAfterBackgroundRuntime.wake("wrong-id", task.idempotencyKey))
                assertTrue(RetryAfterBackgroundRuntime.wake(task.taskId, task.idempotencyKey))
            } finally {
                second()
            }
            assertFalse(RetryAfterBackgroundRuntime.wake(task.taskId, task.idempotencyKey))
            assertEquals(1, calls)
        }

    @Test fun interruptedProviderWaitNeverClaimsNotSentOrOffersAutomaticResend() {
        val session = failedSubmission()
        val turn = session.live!!
        val stream = turn.native!!
        stream.bind("accepted", 1)
        val detail = "Operation interrupted: waiting for the provider to recover (cycle 4/5)."
        val wire = "Your request was not processed. Send it again if you still want me to carry it out."
        val receipt =
            JSONObject()
                .put("ref", JSONObject().put("session_id", "session"))
                .put("status", "terminal")
                .put("admission_id", "accepted")
                .put("outcome", "interrupted")
                .put("result", JSONObject().put("final_response", wire).put("error", detail))
        assertTrue(
            runCatching {
                stream.completeFromReceipt(turn, "session", JSONObject(receipt.toString()).put("execution_generation", 2))
            }.isFailure,
        )
        val result = stream.completeFromReceipt(turn, "session", receipt.put("execution_generation", 1))
        assertEquals(PROVIDER_WAIT_INTERRUPTED, result.error)
        assertEquals(detail, result.providerInterruption)
        assertFalse(transcriptNotice(wire).orEmpty().contains("没有发出"))
        assertTrue(turn.parts.filterIsInstance<Part.Text>().none { it.text.contains("Operation interrupted") })
        val state = executionState(turn, session.nativePending, refused = false, draftRetained = false)
        assertFalse(ErrorRecoveryClassifier.classify(limit.copy(partialState = state)).retryPolicy.canArmAutoRetry)
        for (partial in listOf(state, null)) {
            val report =
                ErrorRecoveryClassifier.classify(
                    ErrorSignal(rawMessage = detail, isLocalRuntime = true, partialState = partial),
                )
            assertTrue(report.interruptedDuringModelWait)
            assertEquals(ErrorRecoveryCategory.PROVIDER, report.category)
            assertEquals(ErrorAttributionSource.MODEL_API, report.attribution.sourceKind)
            assertFalse(report.retryPolicy.canArmAutoRetry)
            assertFalse(report.retryPolicy.allowBlindManualRetry)
            assertFalse(report.hasAction(ErrorRecoveryActionKind.RECONNECT))
            assertEquals(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS, report.primaryAction?.kind)
            assertFalse(report.cause.contains("核对"))
        }
        val denied = ErrorRecoveryClassifier.classify(ErrorSignal(rawMessage = detail, httpStatus = 401))
        assertFalse(denied.interruptedDuringModelWait)
        assertEquals(ErrorRecoveryCategory.AUTH, denied.category)
    }

    @Test fun pillPrioritizesInspectingPartialResultsWhenSideEffectsArePossible() {
        val actions =
            listOf(
                ErrorRecoveryAction(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS),
                ErrorRecoveryAction(ErrorRecoveryActionKind.SWITCH_MODEL),
            )
        val withSideEffects =
            report.copy(
                partialState = ErrorPartialExecutionState(ErrorDeliveryState.MAYBE_ACCEPTED),
                actions = actions,
            )
        val withoutSideEffects =
            report.copy(
                partialState = ErrorPartialExecutionState(ErrorDeliveryState.NOT_SENT),
                actions = actions,
            )
        assertEquals(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS, selectPrimaryPillAction(withSideEffects)?.kind)
        assertEquals(ErrorRecoveryActionKind.SWITCH_MODEL, selectPrimaryPillAction(withoutSideEffects)?.kind)
    }

    @Test fun onlyTypedLimitResponseCanSupplyRecoveryTime() {
        assertEquals("30", gatewayHttpError(429, retryAfterHeader = " 30 ").retryAfterHeader)
        assertNull(gatewayHttpError(403, retryAfterHeader = "30").retryAfterHeader)
        assertNull(gatewayHttpError(429, retryAfterHeader = "1".repeat(80)).retryAfterHeader)
        assertFalse(
            ErrorRecoveryClassifier.classify(limit.copy(headers = emptyMap(), rawMessage = "retry after 30")).retryPolicy.canArmAutoRetry,
        )
    }

    @Test fun failedDurableClaimNeverMakesTheWrite() =
        runTest {
            val store =
                object : RetryAfterTaskStore {
                    var saved = RetryAfterPersistedState()

                    override fun load() = saved

                    override fun clear() = Unit

                    override fun save(state: RetryAfterPersistedState) {
                        if (state.terminalIdempotencyKeys.isNotEmpty()) error("disk unavailable")
                        saved = state
                    }
                }
            val scheduler = RetryAfterScheduler(store)
            val ticket = witness(failedSubmission())
            val task = arm(scheduler, ticket)
            var writes = 0
            val result =
                scheduler.triggerDueTask(
                    task.taskId,
                    ticket.context(false),
                    executor = {
                        writes++
                        Result.success(Unit)
                    },
                    nowMs = now + 31_000,
                )
            assertTrue(result is RetryExecutionOutcome.Invalidated)
            assertEquals(0, writes)
        }

    @Test fun inspectPartialResultsDismissesOnlyWhenCheckStarts() {
        var inspectAttempts = 0
        var dismissCount = 0

        fun dispatch(started: Boolean) {
            dispatchParityErrorRecoveryAction(
                action = ErrorRecoveryAction(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS),
                armedTask = null,
                onDismiss = { dismissCount++ },
                onRetryInPlace = {},
                onArmRetryAfter = {},
                onCancelArmedRetry = {},
                onRestoreDraft = {},
                onInspectPartialResults = {
                    inspectAttempts++
                    started
                },
                onCompactContext = {},
                onOpenRoute = {},
                onReconnectServer = {},
                onSwitchServer = {},
                onNewChat = {},
                onSessionModel = {},
            )
        }

        // Check could not start (e.g., placeholder SID / unassigned bot / revoked profile): keep error card open.
        dispatch(started = false)
        assertEquals(1, inspectAttempts)
        assertEquals(0, dismissCount)

        // Check started: dismiss once.
        inspectAttempts = 0
        dispatch(started = true)
        assertEquals(1, inspectAttempts)
        assertEquals(1, dismissCount)
    }
}
