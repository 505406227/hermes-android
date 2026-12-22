package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZoneId
import javax.net.ssl.SSLHandshakeException

class ErrorRecoveryTest {
    private val baseNowMs = Instant.parse("2026-12-22T05:00:00Z").toEpochMilli()

    private fun sampleScope(
        serverOrigin: String = "https://hermes.example.test",
        accountId: String = "acct-1",
        botProfile: String = "default",
        sessionId: String = "sess-1",
        authEpoch: Long = 1L,
        grantRevision: Long = 1L,
        sessionTurnEpoch: Long = 3L,
    ) = RetryExecutionScope(
        serverOrigin = serverOrigin,
        accountId = accountId,
        botProfile = botProfile,
        sessionId = sessionId,
        authEpoch = authEpoch,
        grantRevision = grantRevision,
        sessionTurnEpoch = sessionTurnEpoch,
    )

    private fun matchingContext(scope: RetryExecutionScope = sampleScope()) =
        RetryContextSnapshot(
            activeServerOrigin = scope.serverOrigin,
            activeAccountId = scope.accountId,
            activeBotProfile = scope.botProfile,
            activeSessionId = scope.sessionId,
            currentAuthEpoch = scope.authEpoch,
            currentGrantRevision = scope.grantRevision,
            sessionTurnEpochs = mapOf(scope.sessionId to scope.sessionTurnEpoch),
        )

    private fun rateLimitReport(
        retryAfterSec: Long = 120L,
        nowMs: Long = baseNowMs,
        partialState: ErrorPartialExecutionState? = null,
    ): StructuredErrorReport =
        ErrorRecoveryClassifier.classify(
            ErrorSignal(
                httpStatus = 429,
                headers = mapOf("Retry-After" to retryAfterSec.toString()),
                errorLayer = "provider",
                errorCode = "rate_limit",
                providerSlug = "openai",
                modelId = "openai/gpt-5.4",
                partialState = partialState,
                nowMs = nowMs,
            ),
        )

    @Test
    fun taxonomyDistinguishesAllFifteenErrorCategoriesWithCauseAttributionAndContextualActions() {
        val cases: List<Pair<ErrorRecoveryCategory, ErrorSignal>> =
            listOf(
                ErrorRecoveryCategory.MODEL to
                    ErrorSignal(errorLayer = "endpoint", errorCode = "context_overflow", modelId = "openai/gpt-5.4"),
                ErrorRecoveryCategory.PROVIDER to
                    ErrorSignal(errorLayer = "provider", errorCode = "overloaded", providerSlug = "anthropic"),
                ErrorRecoveryCategory.ENDPOINT to
                    ErrorSignal(
                        throwable = SSLHandshakeException("certificate mismatch"),
                        endpointHost = "custom-llm.internal",
                        isCustomEndpoint = true,
                    ),
                ErrorRecoveryCategory.AUTH to
                    ErrorSignal(httpStatus = 401, errorLayer = "auth", errorCode = "invalid_api_key"),
                ErrorRecoveryCategory.ACCOUNT to
                    ErrorSignal(errorLayer = "account", errorCode = "account_suspended"),
                ErrorRecoveryCategory.BILLING_PAYMENT to
                    ErrorSignal(httpStatus = 402, errorLayer = "billing", errorCode = "billing_unverified"),
                ErrorRecoveryCategory.QUOTA to
                    ErrorSignal(
                        errorLayer = "billing",
                        errorCode = "usage_window",
                        explicitRetryAfterDurationMs = 300_000L,
                        nowMs = baseNowMs,
                    ),
                ErrorRecoveryCategory.RATE_LIMIT to
                    ErrorSignal(
                        httpStatus = 429,
                        headers = mapOf("Retry-After" to "90"),
                        providerSlug = "openai",
                        nowMs = baseNowMs,
                    ),
                ErrorRecoveryCategory.NETWORK to
                    ErrorSignal(throwable = UnknownHostException("api.example.test")),
                ErrorRecoveryCategory.STREAM to
                    ErrorSignal(
                        throwable = IOException("unexpected EOF"),
                        isStreamingPhase = true,
                        errorLayer = "streaming",
                        errorCode = "stream_drop",
                    ),
                ErrorRecoveryCategory.GATEWAY to
                    ErrorSignal(
                        throwable = NativeGatewayRpcException(503, "gateway_connection"),
                        errorLayer = "gateway",
                        errorCode = "gateway_connection",
                    ),
                ErrorRecoveryCategory.LOCAL_RUNTIME to
                    ErrorSignal(errorLayer = "runtime", errorCode = "local_runtime_unavailable", isLocalRuntime = true),
                ErrorRecoveryCategory.DISK to
                    ErrorSignal(rawMessage = "write failed: ENOSPC (No space left on device)"),
                ErrorRecoveryCategory.TOOL to
                    ErrorSignal(toolName = "calendar.update_event", rawMessage = "tool timeout"),
                ErrorRecoveryCategory.PERMISSION to
                    ErrorSignal(throwable = MissingMobileBinding(), errorCode = "grant_revoked"),
            )

        assertEquals(ErrorRecoveryCategory.entries.toSet(), cases.map { it.first }.toSet())

        for ((expectedCategory, signal) in cases) {
            val report = ErrorRecoveryClassifier.classify(signal)
            assertEquals("Misclassified signal for $expectedCategory", expectedCategory, report.category)
            assertTrue("Title must be non-blank for $expectedCategory", report.title.isNotBlank())
            assertTrue("Cause must be non-blank for $expectedCategory", report.cause.isNotBlank())
            assertTrue(
                "Attribution summary must be non-blank for $expectedCategory",
                report.attribution.summaryLabel().isNotBlank(),
            )
            assertTrue("Recovery actions must be non-empty for $expectedCategory", report.actions.isNotEmpty())
            assertFalse(
                "autoResendOnScreenReturn must always be false for $expectedCategory",
                report.retryPolicy.autoResendOnScreenReturn,
            )
        }
    }

    @Test
    fun deterministicErrorsSuppressBlindRetryAndOfferConcreteCorrectiveActions() {
        val auth = ErrorRecoveryClassifier.classify(ErrorSignal(httpStatus = 401, errorCode = "invalid_api_key"))
        assertEquals(RetryDisposition.DO_NOT_RETRY_BLINDLY, auth.retryPolicy.disposition)
        assertFalse(auth.retryPolicy.allowBlindManualRetry)
        assertFalse(auth.retryPolicy.canArmAutoRetry)
        assertFalse(auth.hasAction(ErrorRecoveryActionKind.RETRY_IN_PLACE))
        assertEquals(ErrorRecoveryActionKind.RELOGIN, auth.primaryAction?.kind)

        val billing = ErrorRecoveryClassifier.classify(ErrorSignal(httpStatus = 402, errorLayer = "billing"))
        assertEquals(RetryDisposition.DO_NOT_RETRY_BLINDLY, billing.retryPolicy.disposition)
        assertFalse(billing.hasAction(ErrorRecoveryActionKind.RETRY_IN_PLACE))
        assertEquals(ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA, billing.primaryAction?.kind)

        val overflow =
            ErrorRecoveryClassifier.classify(ErrorSignal(errorLayer = "endpoint", errorCode = "context_overflow"))
        assertEquals(ErrorRecoveryCategory.MODEL, overflow.category)
        assertEquals(RetryDisposition.DO_NOT_RETRY_BLINDLY, overflow.retryPolicy.disposition)
        assertFalse(overflow.hasAction(ErrorRecoveryActionKind.RETRY_IN_PLACE))
        assertEquals(ErrorRecoveryActionKind.COMPACT_CONTEXT, overflow.primaryAction?.kind)

        val modelNotFound =
            ErrorRecoveryClassifier.classify(ErrorSignal(errorLayer = "endpoint", errorCode = "model_not_found"))
        assertEquals(ErrorRecoveryCategory.MODEL, modelNotFound.category)
        assertFalse(modelNotFound.hasAction(ErrorRecoveryActionKind.RETRY_IN_PLACE))
        assertEquals(ErrorRecoveryActionKind.SWITCH_MODEL, modelNotFound.primaryAction?.kind)

        val disk = ErrorRecoveryClassifier.classify(ErrorSignal(rawMessage = "No space left on device"))
        assertEquals(RetryDisposition.DO_NOT_RETRY_BLINDLY, disk.retryPolicy.disposition)
        assertFalse(disk.hasAction(ErrorRecoveryActionKind.RETRY_IN_PLACE))
        assertEquals(ErrorRecoveryActionKind.FREE_STORAGE, disk.primaryAction?.kind)

        val perm = ErrorRecoveryClassifier.classify(ErrorSignal(throwable = SecurityException("denied")))
        assertEquals(RetryDisposition.DO_NOT_RETRY_BLINDLY, perm.retryPolicy.disposition)
        assertFalse(perm.hasAction(ErrorRecoveryActionKind.RETRY_IN_PLACE))
        assertEquals(ErrorRecoveryActionKind.OPEN_PERMISSIONS_OR_GRANTS, perm.primaryAction?.kind)

        // Gateway endpoint timeout should classify as NETWORK, not invalid Endpoint config
        val endpointTimeout =
            ErrorRecoveryClassifier.classify(
                ErrorSignal(
                    errorLayer = "endpoint",
                    errorCode = "timeout",
                    throwable = SocketTimeoutException("timeout"),
                ),
            )
        assertEquals(ErrorRecoveryCategory.NETWORK, endpointTimeout.category)
    }

    @Test
    fun partialExecutionAndMaybeAcceptedRequireInspectionBeforeRetryAndDisallowAutoRetry() {
        val streamDrop =
            ErrorRecoveryClassifier.classify(
                ErrorSignal(
                    errorLayer = "streaming",
                    errorCode = "stream_drop",
                    isStreamingPhase = true,
                    partialState =
                        ErrorPartialExecutionState(
                            deliveryState = ErrorDeliveryState.PARTIAL_OUTPUT_OR_TOOLS_RAN,
                            draftPreserved = true,
                            hasPartialOutput = true,
                            executedToolCount = 2,
                        ),
                ),
            )
        assertEquals(ErrorRecoveryCategory.STREAM, streamDrop.category)
        assertEquals(RetryDisposition.INSPECT_BEFORE_RETRY, streamDrop.retryPolicy.disposition)
        assertFalse(streamDrop.retryPolicy.canArmAutoRetry)
        assertFalse(streamDrop.hasAction(ErrorRecoveryActionKind.ARM_RETRY_AFTER))
        assertEquals(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS, streamDrop.primaryAction?.kind)
        assertTrue(streamDrop.hasAction(ErrorRecoveryActionKind.RECOVER_DRAFT))

        val maybeAcceptedRateLimit =
            rateLimitReport(
                partialState =
                    ErrorPartialExecutionState(
                        deliveryState = ErrorDeliveryState.MAYBE_ACCEPTED,
                        draftPreserved = true,
                    ),
            )
        assertFalse(maybeAcceptedRateLimit.retryPolicy.canArmAutoRetry)
        assertEquals(RetryDisposition.INSPECT_BEFORE_RETRY, maybeAcceptedRateLimit.retryPolicy.disposition)
    }

    @Test
    fun sanitizeErrorDetailRedactsBearerTokensAndApiKeys() {
        val raw =
            "HTTP 401 Authorization: Bearer eyJhbGciOi.secretTokenValue " +
                "api_key=sk-1234567890abcdef1234 cookie=sid=xyz999"
        val sanitized = ErrorRecoveryClassifier.sanitizeErrorDetail(raw)
        assertNotNull(sanitized)
        assertFalse(sanitized!!.contains("eyJhbGciOi"))
        assertFalse(sanitized.contains("sk-1234567890abcdef1234"))
        assertFalse(sanitized.contains("sid=xyz999"))
        assertTrue(sanitized.contains("[REDACTED]"))
    }

    @Test
    fun credibleRetryAfterParsesGatewayHeadersQuotaAndRejectsInvalidValues() {
        // 1. Gateway error_surface.resets_at (epoch seconds)
        val resetEpochSec = (baseNowMs + 180_000L) / 1_000L
        val surfaceJson =
            JSONObject().put(
                "error_surface",
                JSONObject()
                    .put("layer", "provider")
                    .put("code", "rate_limit")
                    .put("retryable", true)
                    .put("resets_at", resetEpochSec),
            )
        val fromSurface =
            ErrorRecoveryClassifier.extractCredibleRetryAfter(
                ErrorSignal(errorSurfaceJson = surfaceJson, nowMs = baseNowMs),
            )
        assertNotNull(fromSurface)
        assertEquals(RetryAfterSource.ERROR_SURFACE_RESETS_AT, fromSurface!!.source)
        assertEquals(resetEpochSec * 1_000L, fromSurface.retryAtEpochMs)
        assertTrue(fromSurface.autoRetryEligible)

        // 2. HTTP Retry-After RFC 1123 HTTP-date
        val httpDate =
            ErrorRecoveryClassifier.extractCredibleRetryAfter(
                ErrorSignal(headers = mapOf("Retry-After" to "Tue, 22 Dec 2026 05:05:00 GMT"), nowMs = baseNowMs),
            )
        assertNotNull(httpDate)
        assertEquals(RetryAfterSource.HTTP_RETRY_AFTER_DATE, httpDate!!.source)
        assertEquals(300_000L, httpDate.remainingMs(baseNowMs))

        // 3. Duration header ("1m30s")
        val durationHeader =
            ErrorRecoveryClassifier.extractCredibleRetryAfter(
                ErrorSignal(headers = mapOf("x-ratelimit-reset-requests" to "1m30s"), nowMs = baseNowMs),
            )
        assertNotNull(durationHeader)
        assertEquals(90_000L, durationHeader!!.remainingMs(baseNowMs))

        // 4. ProviderQuota reset timestamp
        val quota =
            ProviderQuota(
                readAt = baseNowMs,
                onDemand = false,
                unavailable = false,
                windows = listOf(QuotaWindow("5h", used = 100.0, reset = baseNowMs + 600_000L, modelOnly = false)),
                accounts = emptyList(),
                last = null,
            )
        val fromQuota =
            ErrorRecoveryClassifier.extractCredibleRetryAfter(
                ErrorSignal(providerQuota = quota, nowMs = baseNowMs),
            )
        assertNotNull(fromQuota)
        assertEquals(RetryAfterSource.QUOTA_WINDOW_RESET, fromQuota!!.source)
        assertEquals(600_000L, fromQuota.remainingMs(baseNowMs))

        // 5. Reject past, negative, absurd (>366d), and prose-only values
        assertNull(
            ErrorRecoveryClassifier.extractCredibleRetryAfter(
                ErrorSignal(explicitRetryAfterEpochMs = baseNowMs - 1_000L, nowMs = baseNowMs),
            ),
        )
        assertNull(
            ErrorRecoveryClassifier.extractCredibleRetryAfter(
                ErrorSignal(headers = mapOf("Retry-After" to "-10"), nowMs = baseNowMs),
            ),
        )
        assertNull(
            ErrorRecoveryClassifier.extractCredibleRetryAfter(
                ErrorSignal(explicitRetryAfterDurationMs = 400L * 86_400_000L, nowMs = baseNowMs),
            ),
        )
        assertNull(
            ErrorRecoveryClassifier.extractCredibleRetryAfter(
                ErrorSignal(rawMessage = "please try again in 30 seconds", nowMs = baseNowMs),
            ),
        )

        // 6. Horizon between 7d and 366d is displayable but NOT auto-retry eligible
        val longHorizon =
            ErrorRecoveryClassifier.extractCredibleRetryAfter(
                ErrorSignal(explicitRetryAfterDurationMs = 14L * 86_400_000L, nowMs = baseNowMs),
            )
        assertNotNull(longHorizon)
        assertFalse(longHorizon!!.autoRetryEligible)
    }

    @Test
    fun countdownFormattingShowsLocalWallClockRemainingDurationAndCompactTimer() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        // baseNowMs = 2026-12-22T05:00:00Z = 13:00:00 Asia/Shanghai
        val sameDay = formatRetryCountdown(baseNowMs + 135_000L, nowMs = baseNowMs, zoneId = shanghai)
        assertEquals("13:02:15", sameDay.localWallClockText)
        assertEquals("2 分 15 秒", sameDay.remainingDurationText)
        assertEquals("02:15", sameDay.compactCountdownText)
        assertFalse(sameDay.isReady)

        val nextDay = formatRetryCountdown(baseNowMs + 16L * 3_600_000L, nowMs = baseNowMs, zoneId = shanghai)
        assertEquals("12月23日 05:00", nextDay.localWallClockText)
        assertEquals("16 小时 00 分", nextDay.remainingDurationText)
        assertEquals("16:00:00", nextDay.compactCountdownText)

        val ready = formatRetryCountdown(baseNowMs, nowMs = baseNowMs + 1_000L, zoneId = shanghai)
        assertTrue(ready.isReady)
        assertEquals("已到可重试时间", ready.remainingDurationText)
        assertEquals("00:00", ready.compactCountdownText)
    }

    @Test
    fun retryAfterSchedulerArmsPersistsExecutesOnceAndNeverAutoResendsOnScreenReturn() =
        runBlocking {
            val prefs = SectionGhFakeSharedPreferences()
            val store = SharedPreferencesRetryAfterTaskStore(prefs)
            val backend = RecordingRetryAfterBackgroundBackend()
            var now = baseNowMs
            val scheduler = RetryAfterScheduler(store, backend, nowProvider = { now })
            val scope = sampleScope()
            val report = rateLimitReport(retryAfterSec = 120L, nowMs = now)

            val armed =
                scheduler.armRetryOnce(
                    report = report,
                    scope = scope,
                    turnOrRequestId = "req-1",
                    payloadText = "帮我总结今天的工作",
                    nowMs = now,
                )
            assertTrue(armed is ArmRetryOutcome.Armed)
            val task = (armed as ArmRetryOutcome.Armed).task
            assertEquals(ArmedRetryStatus.ARMED, task.status)
            assertEquals(1, backend.scheduled.size)
            val spec = backend.scheduled.single()
            assertEquals(120_000L, spec.initialDelayMs)
            // Ensure no raw prompt or credentials leak into background work spec input map
            assertEquals(
                setOf(RetryAfterWorkSpec.KEY_TASK_ID, RetryAfterWorkSpec.KEY_IDEMPOTENCY_KEY),
                spec.toInputDataMap().keys,
            )
            assertEquals("hermes-retry-after", WorkManagerRetryAfterBackend.WORK_TAG)

            // Triggering early must NOT execute
            var execCount = 0
            val early =
                scheduler.triggerDueTask(
                    taskId = task.taskId,
                    context = matchingContext(scope),
                    executor = {
                        execCount++
                        Result.success(Unit)
                    },
                    nowMs = now + 60_000L,
                )
            assertTrue(early is RetryExecutionOutcome.NotDueYet)
            assertEquals(0, execCount)

            // Returning to screen even AFTER retryAt MUST NOT auto-resend on its own
            now = baseNowMs + 125_000L
            scheduler.onScreenReturned(matchingContext(scope), nowMs = now)
            assertEquals(0, execCount)

            // Simulate process restart from SharedPreferences persistence
            val coldBackend = RecordingRetryAfterBackgroundBackend()
            val coldScheduler =
                RetryAfterScheduler(
                    store = SharedPreferencesRetryAfterTaskStore(prefs),
                    backend = coldBackend,
                    nowProvider = { now },
                )
            coldScheduler.restoreAfterProcessRestart(matchingContext(scope), nowMs = now)
            assertEquals(0, execCount)
            assertNotNull(
                coldScheduler.activeTaskForSession(
                    scope.serverOrigin,
                    scope.accountId,
                    scope.botProfile,
                    scope.sessionId,
                ),
            )

            // Explicit due execution fires ONCE
            val outcome =
                coldScheduler.triggerDueTask(
                    taskId = task.taskId,
                    context = matchingContext(scope),
                    executor = {
                        execCount++
                        Result.success(Unit)
                    },
                    nowMs = now,
                )
            assertTrue(outcome is RetryExecutionOutcome.ExecutedOnce)
            assertEquals(1, execCount)

            // Duplicate trigger is strictly skipped (at-most-once idempotency)
            val second =
                coldScheduler.triggerDueTask(
                    taskId = task.taskId,
                    context = matchingContext(scope),
                    executor = {
                        execCount++
                        Result.success(Unit)
                    },
                    nowMs = now + 1_000L,
                )
            assertTrue(second is RetryExecutionOutcome.SkippedAlreadyHandled)
            assertEquals(1, execCount)

            // Attempting to re-arm the exact same idempotencyKey is rejected
            val rearm =
                coldScheduler.armRetryOnce(
                    report = rateLimitReport(retryAfterSec = 60L, nowMs = now),
                    scope = scope,
                    turnOrRequestId = "req-1",
                    payloadText = "帮我总结今天的工作",
                    nowMs = now,
                )
            assertTrue(rearm is ArmRetryOutcome.Rejected)
            assertEquals(RetryInvalidationReason.DUPLICATE_IDEMPOTENCY_KEY, (rearm as ArmRetryOutcome.Rejected).reason)
        }

    @Test
    fun cancelByUserStopsBackgroundJobAndPreventsExecution() =
        runBlocking {
            val backend = RecordingRetryAfterBackgroundBackend()
            val scheduler = RetryAfterScheduler(InMemoryRetryAfterTaskStore(), backend, nowProvider = { baseNowMs })
            val scope = sampleScope()
            val armed =
                scheduler.armRetryOnce(rateLimitReport(60L), scope, "req-cancel", "hello", nowMs = baseNowMs)
                    as ArmRetryOutcome.Armed

            assertTrue(scheduler.cancelByUser(armed.task.taskId))
            assertTrue(backend.cancelled.contains(RetryAfterScheduler.workName(armed.task.taskId)))

            var execCount = 0
            val outcome =
                scheduler.triggerDueTask(
                    taskId = armed.task.taskId,
                    context = matchingContext(scope),
                    executor = {
                        execCount++
                        Result.success(Unit)
                    },
                    nowMs = baseNowMs + 70_000L,
                )
            assertTrue(outcome is RetryExecutionOutcome.SkippedAlreadyHandled)
            assertEquals(0, execCount)
        }

    @Test
    fun revocationImmediatelyInvalidatesAndRegrantNeverReplays() =
        runBlocking {
            val backend = RecordingRetryAfterBackgroundBackend()
            val scheduler = RetryAfterScheduler(InMemoryRetryAfterTaskStore(), backend, nowProvider = { baseNowMs })
            val scope = sampleScope()
            val armed =
                scheduler.armRetryOnce(rateLimitReport(60L), scope, "req-revoke", "send report", nowMs = baseNowMs)
                    as ArmRetryOutcome.Armed

            val invalidatedCount =
                scheduler.onRevoked(serverOrigin = scope.serverOrigin, accountId = scope.accountId)
            assertEquals(1, invalidatedCount)
            val revokedTask =
                scheduler.taskForSession(
                    scope.serverOrigin,
                    scope.accountId,
                    scope.botProfile,
                    scope.sessionId,
                )
            assertEquals(ArmedRetryStatus.INVALIDATED, revokedTask?.status)
            assertEquals(
                RetryInvalidationReason.PERMISSION_OR_GRANT_REVOKED,
                revokedTask?.invalidationReason,
            )

            // Even after permission is restored, the revoked retry NEVER executes or re-arms
            var execCount = 0
            val afterRegrant =
                scheduler.triggerDueTask(
                    taskId = armed.task.taskId,
                    context = matchingContext(scope).copy(revoked = false),
                    executor = {
                        execCount++
                        Result.success(Unit)
                    },
                    nowMs = baseNowMs + 70_000L,
                )
            assertTrue(afterRegrant is RetryExecutionOutcome.SkippedAlreadyHandled)
            assertEquals(0, execCount)

            val rearm =
                scheduler.armRetryOnce(
                    report = rateLimitReport(60L, nowMs = baseNowMs + 70_000L),
                    scope = scope,
                    turnOrRequestId = "req-revoke",
                    payloadText = "send report",
                    nowMs = baseNowMs + 70_000L,
                )
            assertTrue(rearm is ArmRetryOutcome.Rejected)
            assertEquals(
                RetryInvalidationReason.PERMISSION_OR_GRANT_REVOKED,
                (rearm as ArmRetryOutcome.Rejected).reason,
            )
        }

    @Test
    fun sessionSwitchAccountSwitchNewInputRestartOverdueAndSideEffectsAllInvalidateCleanly() =
        runBlocking {
            val scope = sampleScope()

            // 1. Strict session switch policy invalidates on leaving session
            val strictBackend = RecordingRetryAfterBackgroundBackend()
            val strictScheduler =
                RetryAfterScheduler(
                    store = InMemoryRetryAfterTaskStore(),
                    backend = strictBackend,
                    policy = RetryLifecyclePolicy(sessionSwitchPolicy = RetrySessionSwitchPolicy.INVALIDATE_ON_SWITCH),
                    nowProvider = { baseNowMs },
                )
            val sTask =
                (
                    strictScheduler.armRetryOnce(
                        rateLimitReport(60L),
                        scope,
                        "req-s",
                        "msg",
                        nowMs = baseNowMs,
                    ) as ArmRetryOutcome.Armed
                ).task
            assertEquals(1, strictScheduler.onSessionSwitched("sess-1", "sess-2"))
            assertEquals(
                RetryInvalidationReason.SESSION_SWITCHED,
                strictScheduler.taskForSession(
                    scope.serverOrigin,
                    scope.accountId,
                    scope.botProfile,
                    scope.sessionId,
                )?.invalidationReason,
            )
            assertTrue(strictBackend.cancelled.contains(RetryAfterScheduler.workName(sTask.taskId)))

            // 2. Account switch invalidates original account retry
            val acctScheduler =
                RetryAfterScheduler(
                    InMemoryRetryAfterTaskStore(),
                    RecordingRetryAfterBackgroundBackend(),
                    nowProvider = { baseNowMs },
                )
            acctScheduler.armRetryOnce(rateLimitReport(60L), scope, "req-a", "msg", nowMs = baseNowMs)
            assertEquals(1, acctScheduler.onAccountOrServerSwitched(scope.serverOrigin, "acct-2"))
            assertEquals(
                RetryInvalidationReason.ACCOUNT_SWITCHED,
                acctScheduler.taskForSession(
                    scope.serverOrigin,
                    scope.accountId,
                    scope.botProfile,
                    scope.sessionId,
                )?.invalidationReason,
            )

            // 3. New user input invalidates armed retry
            val inputScheduler =
                RetryAfterScheduler(
                    InMemoryRetryAfterTaskStore(),
                    RecordingRetryAfterBackgroundBackend(),
                    nowProvider = { baseNowMs },
                )
            inputScheduler.armRetryOnce(rateLimitReport(60L), scope, "req-i", "msg", nowMs = baseNowMs)
            assertEquals(
                1,
                inputScheduler.onNewUserInput(
                    scope.serverOrigin,
                    scope.accountId,
                    scope.botProfile,
                    scope.sessionId,
                ),
            )
            assertEquals(
                RetryInvalidationReason.SUPERSEDED_BY_NEW_USER_INPUT,
                inputScheduler.taskForSession(
                    scope.serverOrigin,
                    scope.accountId,
                    scope.botProfile,
                    scope.sessionId,
                )?.invalidationReason,
            )

            // 4. Overdue restart expires stale armed retry instead of surprise-sending hours later
            val restartStore = InMemoryRetryAfterTaskStore()
            val restartScheduler =
                RetryAfterScheduler(
                    restartStore,
                    RecordingRetryAfterBackgroundBackend(),
                    nowProvider = { baseNowMs },
                )
            restartScheduler.armRetryOnce(rateLimitReport(60L), scope, "req-r", "msg", nowMs = baseNowMs)
            val hoursLater = baseNowMs + 3L * 3_600_000L
            val restarted =
                RetryAfterScheduler(
                    restartStore,
                    RecordingRetryAfterBackgroundBackend(),
                    nowProvider = { hoursLater },
                )
            restarted.restoreAfterProcessRestart(matchingContext(scope), nowMs = hoursLater)
            assertEquals(
                RetryInvalidationReason.EXPIRED_AFTER_RESTART,
                restarted.taskForSession(
                    scope.serverOrigin,
                    scope.accountId,
                    scope.botProfile,
                    scope.sessionId,
                )?.invalidationReason,
            )

            // 5. Preflight already-applied side effects blocks execution (and refuses arming when partial)
            val sideScheduler =
                RetryAfterScheduler(
                    InMemoryRetryAfterTaskStore(),
                    RecordingRetryAfterBackgroundBackend(),
                    nowProvider = { baseNowMs },
                )
            val partialRefusal =
                sideScheduler.armRetryOnce(
                    report =
                        rateLimitReport(
                            60L,
                            partialState =
                                ErrorPartialExecutionState(
                                    deliveryState = ErrorDeliveryState.PARTIAL_OUTPUT_OR_TOOLS_RAN,
                                    executedToolCount = 1,
                                ),
                        ),
                    scope = scope,
                    turnOrRequestId = "req-partial",
                    payloadText = "delete event",
                    nowMs = baseNowMs,
                )
            assertTrue(partialRefusal is ArmRetryOutcome.Rejected)

            val sideTask =
                (
                    sideScheduler.armRetryOnce(
                        rateLimitReport(60L),
                        scope,
                        "req-side",
                        "create event",
                        nowMs = baseNowMs,
                    ) as ArmRetryOutcome.Armed
                ).task
            var execCount = 0
            val preflightBlocked =
                sideScheduler.triggerDueTask(
                    taskId = sideTask.taskId,
                    context = matchingContext(scope),
                    preflightGuard = RetryAfterPreflightGuard { true },
                    executor = {
                        execCount++
                        Result.success(Unit)
                    },
                    nowMs = baseNowMs + 65_000L,
                )
            assertTrue(preflightBlocked is RetryExecutionOutcome.Invalidated)
            assertEquals(
                RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS,
                (preflightBlocked as RetryExecutionOutcome.Invalidated).reason,
            )
            assertEquals(0, execCount)
        }

    @Test
    fun failedSingleRetryIsTerminalAndDoesNotLoopInfinitely() =
        runBlocking {
            val scheduler =
                RetryAfterScheduler(
                    InMemoryRetryAfterTaskStore(),
                    RecordingRetryAfterBackgroundBackend(),
                    nowProvider = { baseNowMs },
                )
            val scope = sampleScope()
            val task =
                (
                    scheduler.armRetryOnce(
                        rateLimitReport(30L),
                        scope,
                        "req-fail",
                        "ping",
                        nowMs = baseNowMs,
                    ) as ArmRetryOutcome.Armed
                ).task

            var attempts = 0
            val first =
                scheduler.triggerDueTask(
                    taskId = task.taskId,
                    context = matchingContext(scope),
                    executor = {
                        attempts++
                        Result.failure(IOException("still failing bearer secret-token-abc"))
                    },
                    nowMs = baseNowMs + 35_000L,
                )
            assertTrue(first is RetryExecutionOutcome.Failed)
            assertEquals(1, attempts)
            val failedDetail = (first as RetryExecutionOutcome.Failed).detail
            assertFalse(failedDetail.contains("secret-token-abc"))

            val second =
                scheduler.triggerDueTask(
                    taskId = task.taskId,
                    context = matchingContext(scope),
                    executor = {
                        attempts++
                        Result.success(Unit)
                    },
                    nowMs = baseNowMs + 90_000L,
                )
            assertTrue(second is RetryExecutionOutcome.SkippedAlreadyHandled)
            assertEquals(1, attempts)
        }

    @Test
    fun revocationDuringPreflightBlocksDispatchAndStrandedExecutingRecoversOnRestart() =
        runBlocking {
            val prefs = SectionGhFakeSharedPreferences()
            val backend = RecordingRetryAfterBackgroundBackend()
            val scheduler =
                RetryAfterScheduler(
                    SharedPreferencesRetryAfterTaskStore(prefs),
                    backend,
                    nowProvider = { baseNowMs },
                )
            val scope = sampleScope()
            val task =
                (
                    scheduler.armRetryOnce(
                        rateLimitReport(30L),
                        scope,
                        "req-race",
                        "send",
                        nowMs = baseNowMs,
                    ) as ArmRetryOutcome.Armed
                ).task

            var executed = 0
            val raceOutcome =
                scheduler.triggerDueTask(
                    taskId = task.taskId,
                    context = matchingContext(scope),
                    preflightGuard =
                        RetryAfterPreflightGuard {
                            // Revocation arrives while preflight is suspended & status == EXECUTING
                            assertEquals(1, scheduler.onRevoked(scope.serverOrigin, scope.accountId))
                            false
                        },
                    executor = {
                        executed++
                        Result.success(Unit)
                    },
                    nowMs = baseNowMs + 35_000L,
                )
            assertTrue(raceOutcome is RetryExecutionOutcome.Invalidated)
            assertEquals(
                RetryInvalidationReason.PERMISSION_OR_GRANT_REVOKED,
                (raceOutcome as RetryExecutionOutcome.Invalidated).reason,
            )
            assertEquals(0, executed)

            // CancellationException during executor transitions out of EXECUTING and keeps tombstone
            val cancelArmMs = baseNowMs + 1_000L
            val cancelTask =
                (
                    scheduler.armRetryOnce(
                        rateLimitReport(30L, nowMs = cancelArmMs),
                        scope,
                        "req-cancel-exec",
                        "send2",
                        nowMs = cancelArmMs,
                    ) as ArmRetryOutcome.Armed
                ).task
            val caught =
                runCatching {
                    scheduler.triggerDueTask(
                        taskId = cancelTask.taskId,
                        context = matchingContext(scope),
                        executor = { throw CancellationException("job cancelled mid-flight") },
                        nowMs = cancelArmMs + 35_000L,
                    )
                }.exceptionOrNull()
            assertTrue(caught is CancellationException)
            assertEquals(
                ArmedRetryStatus.FAILED_EXECUTION,
                scheduler.taskForSession(
                    scope.serverOrigin,
                    scope.accountId,
                    scope.botProfile,
                    scope.sessionId,
                )?.status,
            )

            // Simulated crash leaving status == EXECUTING in persisted store recovers safely on restart
            val crashStore = InMemoryRetryAfterTaskStore()
            val strandedTask =
                ArmedRetryTask(
                    taskId = "stranded-1",
                    idempotencyKey = "idem-stranded-1",
                    scope = scope,
                    payloadDigest = "dig",
                    errorCategory = ErrorRecoveryCategory.RATE_LIMIT,
                    retryAtEpochMs = baseNowMs + 30_000L,
                    armedAtEpochMs = baseNowMs,
                    status = ArmedRetryStatus.EXECUTING,
                )
            crashStore.save(RetryAfterPersistedState(tasks = listOf(strandedTask)))
            val recovered =
                RetryAfterScheduler(
                    crashStore,
                    RecordingRetryAfterBackgroundBackend(),
                    nowProvider = { baseNowMs + 40_000L },
                )
            recovered.restoreAfterProcessRestart(matchingContext(scope), nowMs = baseNowMs + 40_000L)
            val afterCrash =
                recovered.taskForSession(
                    scope.serverOrigin,
                    scope.accountId,
                    scope.botProfile,
                    scope.sessionId,
                )
            assertEquals(ArmedRetryStatus.INVALIDATED, afterCrash?.status)
            assertEquals(RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS, afterCrash?.invalidationReason)
        }

    @Test
    fun tombstonePruningRetainsNewestEntriesAndCommitsDurably() {
        val prefs = SectionGhFakeSharedPreferences()
        val store = SharedPreferencesRetryAfterTaskStore(prefs)
        val tombstones =
            linkedMapOf<String, RetryInvalidationReason?>().apply {
                for (i in 1..215) {
                    put("key-$i", RetryInvalidationReason.PERMISSION_OR_GRANT_REVOKED)
                }
            }
        store.save(RetryAfterPersistedState(tasks = emptyList(), terminalIdempotencyKeys = tombstones))
        assertEquals(1, prefs.commitCount)

        val reloaded = SharedPreferencesRetryAfterTaskStore(prefs).load()
        assertEquals(200, reloaded.terminalIdempotencyKeys.size)
        assertFalse("key-1" in reloaded.terminalIdempotencyKeys)
        assertFalse("key-15" in reloaded.terminalIdempotencyKeys)
        assertTrue("key-16" in reloaded.terminalIdempotencyKeys)
        assertTrue("key-215" in reloaded.terminalIdempotencyKeys)
    }

    @Test
    fun resolveErrorTaskForReportIgnoresOlderHistoricalTasksAndAllowsSubsequentArming() {
        val scope = sampleScope()
        val oldCompleted =
            ArmedRetryTask(
                taskId = "old-1",
                idempotencyKey = "idem-old",
                scope = scope,
                payloadDigest = "d1",
                errorCategory = ErrorRecoveryCategory.RATE_LIMIT,
                retryAtEpochMs = baseNowMs + 30_000L,
                armedAtEpochMs = baseNowMs,
                status = ArmedRetryStatus.COMPLETED_ONCE,
            )
        val newerReport = rateLimitReport(retryAfterSec = 60L, nowMs = baseNowMs + 120_000L)
        assertNull(resolveErrorTaskForReport(listOf(oldCompleted), scope, newerReport))

        val sameReportTask = oldCompleted.copy(taskId = "cur-1", armedAtEpochMs = newerReport.occurredAtMs)
        val resolved = resolveErrorTaskForReport(listOf(oldCompleted, sameReportTask), scope, newerReport)
        assertEquals("cur-1", resolved?.taskId)
    }

    @Test
    fun quotedJsonSecretsBasicAuthUrlSecrets401RevokedAndAnchoredDurationHeaderWork() {
        val jsonSecret =
            """{"error":{"api_key":"sk_live_secret12345","token":'myToken99',""" +
                """"authorization":"Basic dXNlcjpwYXNz"},""" +
                """"url":"https://alice:pw123@api.test/v1?key=AIzaSySecretKey1234567890123"}"""
        val sanitized = ErrorRecoveryClassifier.sanitizeErrorDetail(jsonSecret)
        assertNotNull(sanitized)
        assertFalse(sanitized!!.contains("sk_live_secret12345"))
        assertFalse(sanitized.contains("myToken99"))
        assertFalse(sanitized.contains("dXNlcjpwYXNz"))
        assertFalse(sanitized.contains("alice:pw123"))
        assertFalse(sanitized.contains("AIzaSySecretKey"))

        // HTTP 401 "OAuth token has been revoked" must classify as AUTH, never PERMISSION
        val revoked401 =
            ErrorRecoveryClassifier.classify(
                ErrorSignal(httpStatus = 401, rawMessage = "OAuth token has been revoked"),
            )
        assertEquals(ErrorRecoveryCategory.AUTH, revoked401.category)
        assertEquals(ErrorRecoveryActionKind.RELOGIN, revoked401.primaryAction?.kind)

        // Prose in rate-limit header must NOT match unanchored duration tokens
        assertNull(
            ErrorRecoveryClassifier.extractCredibleRetryAfter(
                ErrorSignal(headers = mapOf("x-ratelimit-reset" to "retry in 5 days"), nowMs = baseNowMs),
            ),
        )
    }

    @Test
    fun supersedingArmCancelsOlderJobAndScopedSessionSwitchNormalizesOrigin() {
        val backend = RecordingRetryAfterBackgroundBackend()
        val scheduler =
            RetryAfterScheduler(
                store = InMemoryRetryAfterTaskStore(),
                backend = backend,
                policy = RetryLifecyclePolicy(sessionSwitchPolicy = RetrySessionSwitchPolicy.INVALIDATE_ON_SWITCH),
                nowProvider = { baseNowMs },
            )
        val scopeA = sampleScope(serverOrigin = "https://hermes.example.test/", sessionId = "sess-1")
        val scopeB =
            sampleScope(
                serverOrigin = "https://hermes.example.test",
                accountId = "acct-2",
                sessionId = "sess-1",
            )

        val first =
            (
                scheduler.armRetryOnce(
                    rateLimitReport(60L),
                    scopeA,
                    "req-1",
                    "m1",
                    nowMs = baseNowMs,
                ) as ArmRetryOutcome.Armed
            ).task
        val second =
            (
                scheduler.armRetryOnce(
                    rateLimitReport(60L),
                    scopeA,
                    "req-2",
                    "m2",
                    nowMs = baseNowMs + 1_000L,
                ) as ArmRetryOutcome.Armed
            ).task
        assertTrue(backend.cancelled.contains(RetryAfterScheduler.workName(first.taskId)))

        // Arming in acct-2 with identical sessionId "sess-1" must NOT be cancelled by acct-1 switch
        scheduler.armRetryOnce(rateLimitReport(60L), scopeB, "req-b", "mb", nowMs = baseNowMs + 2_000L)
        val cancelled =
            scheduler.onSessionSwitched(
                fromSessionId = "sess-1",
                toSessionId = "sess-2",
                serverOrigin = "https://hermes.example.test",
                accountId = "acct-1",
                botProfile = "default",
            )
        assertEquals(1, cancelled)
        assertEquals(
            ArmedRetryStatus.INVALIDATED,
            scheduler.taskForSession("https://hermes.example.test", "acct-1", "default", "sess-1")?.status,
        )
        assertEquals(
            ArmedRetryStatus.ARMED,
            scheduler.taskForSession("https://hermes.example.test/", "acct-2", "default", "sess-1")?.status,
        )
        assertTrue(backend.cancelled.contains(RetryAfterScheduler.workName(second.taskId)))
    }
}
