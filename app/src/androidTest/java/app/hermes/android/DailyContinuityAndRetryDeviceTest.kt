package app.hermes.android

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * API 34 instrumentation durability and resilience checks covering:
 * 1. Real [WorkManagerRetryAfterBackend] persistence and [RetryRestartPolicy.INVALIDATE_ON_RESTART]
 *    cancellation via [ErrorRecoveryController.invalidateUnwitnessedJobs].
 * 2. [NetworkEnvironment] transition semantics and live [DeviceNetwork.watch] /
 *    [DeviceNetwork.duringWork] subscription lifecycle without mutating singleton internals.
 *    (Note: `DeviceNetwork.Listener` is `private` and coupled to the global `DeviceNetwork`
 *    singleton, so deterministic `onAvailable -> onCapabilitiesChanged -> onBlockedStatusChanged ->
 *    onLost` callback interleaving remains a testability seam gap until extracted.)
 * 3. [ChatReadingPositionStore] disk durability, default LRU cap (80), multi-account key
 *    isolation, and corrupt/non-string self-healing on real Android [android.content.SharedPreferences].
 *
 * Uses UUID-isolated preference files and unique WorkManager names; never calls global
 * `cancelAllWork`, `cancelAllWorkByTag`, or `pruneWork`.
 */
@RunWith(AndroidJUnit4::class)
class DailyContinuityAndRetryDeviceTest {
    private fun appContext(): Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun isolatedPrefName(
        feature: String,
        accountKey: String,
    ): String = accountPreferenceName(feature, UUID.nameUUIDFromBytes(accountKey.encodeToByteArray()))

    private fun awaitWorkInfo(
        workManager: WorkManager,
        uniqueWorkName: String,
        timeoutMs: Long = 5_000L,
        predicate: (List<WorkInfo>) -> Boolean,
    ): List<WorkInfo> {
        val deadline = System.currentTimeMillis() + timeoutMs
        var latest = emptyList<WorkInfo>()
        while (System.currentTimeMillis() < deadline) {
            latest = workManager.getWorkInfosForUniqueWork(uniqueWorkName).get(5, TimeUnit.SECONDS)
            if (predicate(latest)) return latest
            Thread.sleep(25L)
        }
        return latest
    }

    private fun retryScope(
        accountKey: String,
        sessionId: String,
    ) = RetryExecutionScope(
        serverOrigin = "https://retry-continuity.invalid",
        accountId = accountKey,
        botProfile = "default",
        sessionId = sessionId,
        authEpoch = 3L,
        grantRevision = 7L,
        sessionTurnEpoch = 11L,
    )

    private fun retryContext(scope: RetryExecutionScope) =
        RetryContextSnapshot(
            activeServerOrigin = scope.serverOrigin,
            activeAccountId = scope.accountId,
            activeBotProfile = scope.botProfile,
            activeSessionId = scope.sessionId,
            currentAuthEpoch = scope.authEpoch,
            currentGrantRevision = scope.grantRevision,
            sessionTurnEpochs = mapOf(scope.sessionId to scope.sessionTurnEpoch),
            revoked = false,
        )

    private fun readingPosition(
        server: Long,
        scroll: Int = 120,
        line: ReadingLine? = null,
        part: String? = null,
    ) = ChatReadingPosition(
        candidates =
            listOf(
                ReadingMark(
                    row = ReadingRow(role = "assistant", server = server, admission = "adm-$server", time = 1_700_000_000L + server),
                    part = part,
                    top = 120,
                    height = 480,
                    line = line,
                ),
            ),
        scroll = scroll,
    )

    @Test
    fun workManagerRetryAfterPersistsAndRestartInvalidatesWithoutExecution() =
        runBlocking {
            val context = appContext()
            val workManager = WorkManager.getInstance(context)
            val accountKey = "w6c-retry-${UUID.randomUUID()}"
            val prefName = isolatedPrefName("retry_after_tasks", accountKey)
            val prefs = context.accountPreferences("retry_after_tasks", accountKey)
            val policy =
                RetryLifecyclePolicy(
                    restartPolicy = RetryRestartPolicy.INVALIDATE_ON_RESTART,
                    maxOverdueWindowMs = 30_000L,
                )
            val now = System.currentTimeMillis()
            val payloadMarker = "secret-free-synthetic-prompt-${UUID.randomUUID()}"
            val wakeCalls = AtomicInteger(0)
            val executorCalls = AtomicInteger(0)
            var unregisterWake: (() -> Unit)? = null
            var uniqueWorkName: String? = null

            try {
                val backend = WorkManagerRetryAfterBackend(context)
                val scheduler =
                    RetryAfterScheduler(
                        store = SharedPreferencesRetryAfterTaskStore(prefs),
                        backend = backend,
                        policy = policy,
                        nowProvider = { now },
                    )
                val controller = ErrorRecoveryController(scheduler) { now }
                val scope = retryScope(accountKey, sessionId = "sess-${UUID.randomUUID()}")
                val signal =
                    ErrorSignal(
                        httpStatus = 429,
                        headers = mapOf("Retry-After" to "3600"),
                        nowMs = now,
                        partialState = ErrorPartialExecutionState(ErrorDeliveryState.NOT_SENT),
                    )
                controller.presentError(signal)
                val armed =
                    controller.armRetryOnce(
                        scope = scope,
                        turnOrRequestId = "req-${UUID.randomUUID()}",
                        payloadText = payloadMarker,
                        allowBackgroundExecution = true,
                    ) as ArmRetryOutcome.Armed
                assertTrue(armed.backgroundScheduled)

                val task = armed.task
                val workName = RetryAfterScheduler.workName(task.taskId)
                uniqueWorkName = workName

                val spec =
                    RetryAfterWorkSpec(
                        uniqueWorkName = workName,
                        taskId = task.taskId,
                        idempotencyKey = task.idempotencyKey,
                        initialDelayMs = 3_600_000L,
                        requiresNetwork = false,
                        persistedAcrossReboot = true,
                    )
                assertEquals(
                    setOf(RetryAfterWorkSpec.KEY_TASK_ID, RetryAfterWorkSpec.KEY_IDEMPOTENCY_KEY),
                    spec.toInputDataMap().keys,
                )
                assertTrue(prefs.all.values.none { it.toString().contains(payloadMarker) })

                unregisterWake =
                    RetryAfterBackgroundRuntime.register(task) {
                        wakeCalls.incrementAndGet()
                        true
                    }

                val enqueued =
                    awaitWorkInfo(workManager, workName) { infos ->
                        infos.size == 1 && infos.first().state == WorkInfo.State.ENQUEUED
                    }
                assertEquals("Expected one persisted WorkManager retry job", 1, enqueued.size)
                assertEquals(WorkInfo.State.ENQUEUED, enqueued.single().state)
                assertTrue(WorkManagerRetryAfterBackend.WORK_TAG in enqueued.single().tags)
                assertEquals(0, enqueued.single().runAttemptCount)

                // Simulate dead process memory before cold-start reload.
                unregisterWake.invoke()
                unregisterWake = null
                assertFalse(RetryAfterBackgroundRuntime.wake(task.taskId, task.idempotencyKey))

                val restartedStore = SharedPreferencesRetryAfterTaskStore(prefs)
                val restartedScheduler =
                    RetryAfterScheduler(
                        store = restartedStore,
                        backend = backend,
                        policy = policy,
                        nowProvider = { now + 5_000L },
                    )
                assertEquals(
                    ArmedRetryStatus.ARMED,
                    restartedScheduler.tasks.value
                        .single { it.taskId == task.taskId }
                        .status,
                )

                val restartedController = ErrorRecoveryController(restartedScheduler) { now + 5_000L }
                restartedController.invalidateUnwitnessedJobs()
                // Calling restart invalidation twice must remain idempotent.
                restartedController.invalidateUnwitnessedJobs()

                val invalidated = restartedScheduler.tasks.value.single { it.taskId == task.taskId }
                assertEquals(ArmedRetryStatus.INVALIDATED, invalidated.status)
                assertEquals(RetryInvalidationReason.PROCESS_RESTARTED, invalidated.invalidationReason)

                val persistedAfterRestart = restartedStore.load().tasks.single { it.taskId == task.taskId }
                assertEquals(ArmedRetryStatus.INVALIDATED, persistedAfterRestart.status)
                assertEquals(RetryInvalidationReason.PROCESS_RESTARTED, persistedAfterRestart.invalidationReason)

                val cancelled =
                    awaitWorkInfo(workManager, workName) { infos ->
                        infos.isNotEmpty() && infos.all { it.state == WorkInfo.State.CANCELLED }
                    }
                assertEquals(1, cancelled.size)
                assertEquals(WorkInfo.State.CANCELLED, cancelled.single().state)
                assertEquals(0, cancelled.single().runAttemptCount)

                val dueOutcome =
                    restartedScheduler.triggerDueTask(
                        taskId = task.taskId,
                        context = retryContext(scope),
                        executor = {
                            executorCalls.incrementAndGet()
                            Result.success(Unit)
                        },
                        nowMs = task.retryAtEpochMs + 1_000L,
                    )
                assertTrue(dueOutcome is RetryExecutionOutcome.SkippedAlreadyHandled)
                assertEquals(0, executorCalls.get())
                assertEquals(0, wakeCalls.get())
            } finally {
                unregisterWake?.invoke()
                uniqueWorkName?.let { workName ->
                    runCatching { workManager.cancelUniqueWork(workName).result.get(5, TimeUnit.SECONDS) }.let { Unit }
                }
                context.deleteSharedPreferences(prefName)
            }
        }

    @Test
    fun strandedExecutingRetryTombstonesAndCancelsWorkOnRestart() {
        val context = appContext()
        val workManager = WorkManager.getInstance(context)
        val accountKey = "w6c-stranded-${UUID.randomUUID()}"
        val prefName = isolatedPrefName("retry_after_tasks", accountKey)
        val prefs = context.accountPreferences("retry_after_tasks", accountKey)
        val now = System.currentTimeMillis()
        val scope = retryScope(accountKey, sessionId = "sess-${UUID.randomUUID()}")
        val turnId = "req-${UUID.randomUUID()}"
        val payload = "stranded-payload-${UUID.randomUUID()}"
        val taskId = "task-${UUID.randomUUID()}"
        val workName = RetryAfterScheduler.workName(taskId)
        val payloadDigest = RetryAfterScheduler.sha256Base64Url(payload)
        val idempotencyKey = RetryAfterScheduler.computeIdempotencyKey(scope, turnId, payloadDigest)
        val policy =
            RetryLifecyclePolicy(
                restartPolicy = RetryRestartPolicy.INVALIDATE_ON_RESTART,
                maxOverdueWindowMs = 30_000L,
            )

        try {
            val store = SharedPreferencesRetryAfterTaskStore(prefs)
            val strandedTask =
                ArmedRetryTask(
                    taskId = taskId,
                    idempotencyKey = idempotencyKey,
                    scope = scope,
                    payloadDigest = payloadDigest,
                    errorCategory = ErrorRecoveryCategory.RATE_LIMIT,
                    retryAtEpochMs = now + 3_600_000L,
                    armedAtEpochMs = now,
                    allowBackgroundExecution = true,
                    status = ArmedRetryStatus.EXECUTING,
                )
            store.save(RetryAfterPersistedState(tasks = listOf(strandedTask)))

            val backend = WorkManagerRetryAfterBackend(context)
            assertTrue(
                backend.schedule(
                    RetryAfterWorkSpec(
                        uniqueWorkName = workName,
                        taskId = taskId,
                        idempotencyKey = idempotencyKey,
                        initialDelayMs = 3_600_000L,
                        requiresNetwork = false,
                        persistedAcrossReboot = true,
                    ),
                ),
            )
            val enqueued =
                awaitWorkInfo(workManager, workName) { infos ->
                    infos.size == 1 && infos.first().state == WorkInfo.State.ENQUEUED
                }
            assertEquals(WorkInfo.State.ENQUEUED, enqueued.single().state)

            val scheduler = RetryAfterScheduler(store = store, backend = backend, policy = policy, nowProvider = { now + 1_000L })
            ErrorRecoveryController(scheduler) { now + 1_000L }.invalidateUnwitnessedJobs()

            val after = scheduler.tasks.value.single { it.taskId == taskId }
            assertEquals(ArmedRetryStatus.INVALIDATED, after.status)
            assertEquals(RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS, after.invalidationReason)

            val cancelled =
                awaitWorkInfo(workManager, workName) { infos ->
                    infos.isNotEmpty() && infos.all { it.state == WorkInfo.State.CANCELLED }
                }
            assertEquals(WorkInfo.State.CANCELLED, cancelled.single().state)
            assertEquals(0, cancelled.single().runAttemptCount)

            val report =
                ErrorRecoveryClassifier.classify(
                    ErrorSignal(
                        httpStatus = 429,
                        headers = mapOf("Retry-After" to "3600"),
                        nowMs = now + 1_000L,
                        partialState = ErrorPartialExecutionState(ErrorDeliveryState.NOT_SENT),
                    ),
                )
            val rearm = scheduler.armRetryOnce(report, scope, turnId, payload, nowMs = now + 1_000L)
            assertTrue(rearm is ArmRetryOutcome.Rejected)
            assertEquals(RetryInvalidationReason.ALREADY_APPLIED_SIDE_EFFECTS, (rearm as ArmRetryOutcome.Rejected).reason)
        } finally {
            runCatching { workManager.cancelUniqueWork(workName).result.get(5, TimeUnit.SECONDS) }.let { Unit }
            context.deleteSharedPreferences(prefName)
        }
    }

    @Test
    fun networkEnvironmentTransitionsTrackEpochRevisionAndAccessIssues() {
        val initial = NetworkEnvironment()
        val offline = initial.transition(NetworkEnvironment(kind = RouteKind.NONE), changedRoute = false)
        assertEquals(ServiceIssue.OFFLINE, offline.accessIssue)
        assertTrue(offline.disconnected)
        assertFalse(offline.mayHaveInternet)
        assertEquals(0L, offline.epoch)
        assertEquals(0, offline.revision)

        val wifi =
            offline.transition(
                NetworkEnvironment(kind = RouteKind.WIFI, internet = true, validated = true, metered = false),
                changedRoute = true,
            )
        assertNull(wifi.accessIssue)
        assertFalse(wifi.disconnected)
        assertTrue(wifi.mayHaveInternet)
        assertEquals(1L, wifi.epoch)
        assertEquals(1, wifi.revision)

        // API 34 per-app restriction blocks access without losing the underlying transport.
        val blocked = wifi.transition(wifi.copy(blocked = true), changedRoute = false)
        assertEquals(ServiceIssue.APP_RESTRICTED, blocked.accessIssue)
        assertTrue(blocked.disconnected)
        assertFalse(blocked.mayHaveInternet)
        assertEquals(2L, blocked.epoch)
        assertEquals(1, blocked.revision)

        val unblocked = blocked.transition(wifi.copy(blocked = false), changedRoute = false)
        assertNull(unblocked.accessIssue)
        assertTrue(unblocked.mayHaveInternet)
        assertEquals(3L, unblocked.epoch)
        assertEquals(2, unblocked.revision)

        val captive = unblocked.transition(unblocked.copy(captive = true, validated = false), changedRoute = false)
        assertFalse(captive.disconnected)
        assertFalse(captive.mayHaveInternet)
        assertEquals(4L, captive.epoch)
        assertEquals(2, captive.revision)

        val portalCleared = captive.transition(captive.copy(captive = false, validated = true), changedRoute = false)
        assertTrue(portalCleared.mayHaveInternet)
        assertEquals(5L, portalCleared.epoch)
        assertEquals(3, portalCleared.revision)

        val unvalidated = portalCleared.transition(portalCleared.copy(internet = false, validated = false), changedRoute = false)
        assertFalse(unvalidated.mayHaveInternet)
        assertEquals(6L, unvalidated.epoch)
        assertEquals(3, unvalidated.revision)

        val revalidated = unvalidated.transition(unvalidated.copy(internet = true, validated = true), changedRoute = false)
        assertTrue(revalidated.mayHaveInternet)
        assertEquals(7L, revalidated.epoch)
        assertEquals(4, revalidated.revision)

        val mobile =
            revalidated.transition(
                NetworkEnvironment(kind = RouteKind.MOBILE, internet = true, validated = true, metered = true),
                changedRoute = true,
            )
        assertEquals(RouteKind.MOBILE, mobile.kind)
        assertEquals(8L, mobile.epoch)
        assertEquals(5, mobile.revision)

        val lost = mobile.transition(NetworkEnvironment(kind = RouteKind.NONE), changedRoute = true)
        assertEquals(ServiceIssue.OFFLINE, lost.accessIssue)
        assertEquals(9L, lost.epoch)
        assertEquals(5, lost.revision)
    }

    @Test
    fun deviceNetworkWatchAndDuringWorkSubscribeAndReleaseCleanlyOnApi34() =
        runBlocking {
            val context = appContext()
            val before = DeviceNetwork.state.value
            val observed =
                withTimeoutOrNull(3_000L) {
                    DeviceNetwork.watch(context).first { it.kind != RouteKind.UNKNOWN }
                }
            assertNotNull("Expected ConnectivityManager callback or offline snapshot on API 34", observed)

            val afterWatch = DeviceNetwork.state.value
            assertTrue(afterWatch.epoch >= before.epoch)
            if (afterWatch.kind == RouteKind.UNKNOWN) {
                assertTrue(afterWatch.epoch > before.epoch)
            }

            val workResult =
                DeviceNetwork.duringWork(context) {
                    "ok"
                }
            assertEquals("ok", workResult)
            assertTrue(DeviceNetwork.state.value.epoch >= afterWatch.epoch)
        }

    @Test
    fun chatReadingPositionRoundTripPersistsScrollAndReadingLineAcrossReinstantiation() {
        val context = appContext()
        val accountKey = "w6c-pos-${UUID.randomUUID()}"
        val prefName = isolatedPrefName("readingPositions", accountKey)
        val prefs = context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        val clock = AtomicLong(1_000L)

        try {
            val writer = ChatReadingPositionStore(prefs, accountKey, now = { clock.incrementAndGet() })
            val line = ReadingLine(block = 24, character = 135, top = 80, height = 32)
            val bodyPart = readingBodyKey(1, "paragraph-body")
            val row = ReadingRow(role = "assistant", server = 42L, admission = "adm-42", time = 1_700_000_042L, local = Any())
            val saved =
                ChatReadingPosition(
                    candidates = listOf(ReadingMark(row = row, part = bodyPart, top = 120, height = 480, line = line)),
                    scroll = 216,
                )
            writer.save("bot-a", "sess-anchor", saved)

            val reader =
                ChatReadingPositionStore(
                    context.getSharedPreferences(prefName, Context.MODE_PRIVATE),
                    accountKey,
                    now = { clock.incrementAndGet() },
                )
            val restored = requireNotNull(reader.read("bot-a", "sess-anchor"))
            val expectedMark = ReadingMark(row.copy(local = null), bodyPart, top = 120, height = 480, line = line)
            assertEquals(ChatReadingPosition(listOf(expectedMark), scroll = 216), restored)

            // Verify persisted line anchor participates in reflow target calculation.
            val reflowedContainer = expectedMark.copy(top = 200, height = 720, line = null)
            val reflowedLine = ReadingLine(block = 24, character = 130, top = 140, height = 64)
            assertEquals(
                372,
                restored.restore(listOf(reflowedContainer)) { _, requested ->
                    assertEquals(line, requested)
                    reflowedLine
                },
            )
        } finally {
            context.deleteSharedPreferences(prefName)
        }
    }

    @Test
    fun chatReadingPositionEnforcesDefaultLruCap80AndRefreshesOnRead() {
        val context = appContext()
        val accountKey = "w6c-lru-${UUID.randomUUID()}"
        val prefName = isolatedPrefName("readingPositions", accountKey)
        val prefs = context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        val clock = AtomicLong(100L)

        try {
            assertEquals(80, DEFAULT_READING_POSITION_CAP)
            val store = ChatReadingPositionStore(prefs, accountKey, now = { clock.incrementAndGet() })
            for (index in 0 until DEFAULT_READING_POSITION_CAP) {
                store.save("bot-a", "s-$index", readingPosition(server = index.toLong() + 1L, scroll = index))
            }

            // peek must not refresh s-0 recency, while read must move s-0 to MRU.
            assertNotNull(store.peek("bot-a", "s-0"))
            assertNotNull(store.read("bot-a", "s-0"))

            store.save("bot-a", "s-80", readingPosition(server = 81L, scroll = 80))

            val reloaded =
                ChatReadingPositionStore(
                    context.getSharedPreferences(prefName, Context.MODE_PRIVATE),
                    accountKey,
                    now = { clock.incrementAndGet() },
                )
            assertNotNull("s-0 was read and must stay retained", reloaded.peek("bot-a", "s-0"))
            assertNull("s-1 became the LRU victim after s-0 was read", reloaded.peek("bot-a", "s-1"))
            for (index in 2..80) {
                assertNotNull("Expected s-$index to remain within cap 80", reloaded.peek("bot-a", "s-$index"))
            }
            assertEquals(80, prefs.all.size)

            reloaded.save("bot-a", "s-81", readingPosition(server = 82L, scroll = 81))
            assertNotNull(reloaded.peek("bot-a", "s-0"))
            assertNull(reloaded.peek("bot-a", "s-2"))
            assertNotNull(reloaded.peek("bot-a", "s-81"))
            assertEquals(80, prefs.all.size)
        } finally {
            context.deleteSharedPreferences(prefName)
        }
    }

    @Test
    fun chatReadingPositionCorruptJsonAndOutOfBoundsLineSelfHealWithoutClobberingSiblings() {
        val context = appContext()
        val accountKey = "w6c-corrupt-${UUID.randomUUID()}"
        val prefName = isolatedPrefName("readingPositions", accountKey)
        val prefs = context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        val clock = AtomicLong(1_000L)

        try {
            val store = ChatReadingPositionStore(prefs, accountKey, now = { clock.incrementAndGet() })
            val siblingPos = readingPosition(server = 9L, scroll = 188)
            store.save("bot-a", "sibling", siblingPos)
            store.save("bot-a", "corrupt", readingPosition(server = 1L, scroll = 10))
            val corruptKey = prefs.all.keys.single { it.endsWith(":corrupt") }
            assertTrue(prefs.edit().putString(corruptKey, "{not-valid-json").commit())

            store.save("bot-a", "bad-line", readingPosition(server = 2L, scroll = 55, line = ReadingLine(1, 2, 10, 20)))
            val badLineKey = prefs.all.keys.single { it.endsWith(":bad-line") }
            val badLineJson = JSONObject(requireNotNull(prefs.getString(badLineKey, null)))
            badLineJson
                .getJSONArray("marks")
                .getJSONObject(0)
                .put(
                    "line",
                    JSONArray()
                        .put(1)
                        .put(2)
                        .put(999)
                        .put(20),
                )
            assertTrue(prefs.edit().putString(badLineKey, badLineJson.toString()).commit())

            val reloaded =
                ChatReadingPositionStore(
                    context.getSharedPreferences(prefName, Context.MODE_PRIVATE),
                    accountKey,
                    now = { clock.incrementAndGet() },
                )
            assertNull(reloaded.peek("bot-a", "corrupt"))
            assertFalse("Corrupt entry should be removed on peek", prefs.contains(corruptKey))

            val healedLinePos = requireNotNull(reloaded.read("bot-a", "bad-line"))
            assertEquals(55, healedLinePos.scroll)
            assertNull(healedLinePos.candidates.single().line)

            assertEquals(siblingPos, reloaded.peek("bot-a", "sibling"))
        } finally {
            context.deleteSharedPreferences(prefName)
        }
    }

    @Test
    fun chatReadingPositionNonStringEntrySelfHealsWithoutClobberingSiblings() {
        // Exposes a real API 34 SharedPreferencesImpl bug: ChatReadingPositionStore.peek (line 1010)
        // and read (line 1040) call prefs.getString(key, null) without guarding non-string values,
        // throwing ClassCastException (masked on JVM by InMemoryReadingPrefs.getString using `as? String`).
        val context = appContext()
        val accountKey = "w6c-nonstr-${UUID.randomUUID()}"
        val prefName = isolatedPrefName("readingPositions", accountKey)
        val prefs = context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        val clock = AtomicLong(1_000L)

        try {
            val store = ChatReadingPositionStore(prefs, accountKey, now = { clock.incrementAndGet() })
            val siblingPos = readingPosition(server = 10L, scroll = 222)
            store.save("bot-a", "sibling", siblingPos)
            store.save("bot-a", "non-string", readingPosition(server = 3L, scroll = 30))
            val nonStringKey = prefs.all.keys.single { it.endsWith(":non-string") }
            assertTrue(prefs.edit().putInt(nonStringKey, 42).commit())

            val reloaded =
                ChatReadingPositionStore(
                    context.getSharedPreferences(prefName, Context.MODE_PRIVATE),
                    accountKey,
                    now = { clock.incrementAndGet() },
                )
            assertNull(reloaded.peek("bot-a", "non-string"))
            assertNull(reloaded.read("bot-a", "non-string"))
            assertFalse("Non-string entry should be removed on self-heal", prefs.contains(nonStringKey))
            assertEquals(siblingPos, reloaded.peek("bot-a", "sibling"))
        } finally {
            context.deleteSharedPreferences(prefName)
        }
    }

    @Test
    fun chatReadingPositionIsolatesAccountsSharingSharedPreferencesAndPrefixes() {
        val context = appContext()
        val seed = UUID.randomUUID().toString()
        val accountA = "w6c-acct-$seed"
        val accountAPrefixSibling = "w6c-acct-$seed-2"
        val prefName = isolatedPrefName("readingPositions", accountA)
        val prefs = context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        val clock = AtomicLong(5_000L)

        try {
            val storeA = ChatReadingPositionStore(prefs, accountA, now = { clock.incrementAndGet() })
            val storeB = ChatReadingPositionStore(prefs, accountAPrefixSibling, now = { clock.incrementAndGet() })
            val posA = readingPosition(server = 11L, scroll = 111)
            val posB = readingPosition(server = 22L, scroll = 222)

            storeA.save("bot-shared", "same-session", posA)
            storeB.save("bot-shared", "same-session", posB)

            val reloadedA =
                ChatReadingPositionStore(
                    context.getSharedPreferences(prefName, Context.MODE_PRIVATE),
                    accountA,
                    now = { clock.incrementAndGet() },
                )
            val reloadedB =
                ChatReadingPositionStore(
                    context.getSharedPreferences(prefName, Context.MODE_PRIVATE),
                    accountAPrefixSibling,
                    now = { clock.incrementAndGet() },
                )
            assertEquals(posA, reloadedA.read("bot-shared", "same-session"))
            assertEquals(posB, reloadedB.read("bot-shared", "same-session"))

            reloadedA.remove("bot-shared", "same-session")
            assertNull(reloadedA.peek("bot-shared", "same-session"))
            assertEquals(posB, reloadedB.peek("bot-shared", "same-session"))

            reloadedA.save("bot-shared", "extra", posA)
            reloadedA.clear()
            assertNull(reloadedA.peek("bot-shared", "extra"))
            assertEquals(posB, reloadedB.peek("bot-shared", "same-session"))
        } finally {
            context.deleteSharedPreferences(prefName)
        }
    }

    @Test
    fun combinedLargeHistoryMultiAttachmentDraftNetworkSwitchAndColdReopenPreservesState() =
        runBlocking {
            val context = appContext()
            val seed = UUID.randomUUID().toString()
            val accountKey = "b16-combined-$seed"
            val otherAccountKey = "b16-other-$seed"
            val draftPrefName = isolatedPrefName("composer_drafts", accountKey)
            val otherDraftPrefName = isolatedPrefName("composer_drafts", otherAccountKey)
            val posPrefName = isolatedPrefName("readingPositions", accountKey)
            val draftPrefs = context.getSharedPreferences(draftPrefName, Context.MODE_PRIVATE)
            val otherDraftPrefs = context.getSharedPreferences(otherDraftPrefName, Context.MODE_PRIVATE)
            val posPrefs = context.getSharedPreferences(posPrefName, Context.MODE_PRIVATE)
            val clock = AtomicLong(10_000L)
            val bot = "default"
            val sessionA = "sess-a-$seed"
            val sessionB = "sess-b-$seed"
            val slotA = localSessionSlot(bot, sessionA, localArchive = false)
            val slotB = localSessionSlot(bot, sessionB, localArchive = false)
            val attachments =
                listOf(
                    ComposerAttachment("att-1-$seed", "report.pdf", "application/pdf", 2048L),
                    ComposerAttachment("att-2-$seed", "photo.jpg", "image/jpeg", 4096L),
                )
            val draftText = "长历史多附件草稿-$seed"

            try {
                // Persist large-history reading positions and multi-attachment draft before network switch.
                val posStore = ChatReadingPositionStore(posPrefs, accountKey, now = { clock.incrementAndGet() })
                val expectedPosA = readingPosition(server = 1_500L, scroll = 840, part = "part-9")
                val expectedPosB = readingPosition(server = 42L, scroll = 12)
                posStore.save(bot, sessionA, expectedPosA)
                posStore.save(bot, sessionB, expectedPosB)

                val draftStore = ComposerDraftStore(draftPrefs, accountKey = accountKey)
                assertTrue(draftStore.save(slotA, ComposerQueue(), draftText, attachments))

                // Exercise real DeviceNetwork.watch lifecycle alongside NetworkEnvironment transitions.
                val observed =
                    withTimeoutOrNull(3_000L) {
                        DeviceNetwork.watch(context).first { it.kind != RouteKind.UNKNOWN }
                    }
                assertNotNull(observed)
                val wifi =
                    NetworkEnvironment(kind = RouteKind.WIFI, internet = true, validated = true, metered = false)
                val offline = wifi.transition(NetworkEnvironment(kind = RouteKind.NONE), changedRoute = true)
                val onlineAgain = offline.transition(wifi, changedRoute = true)
                assertTrue(offline.disconnected)
                assertTrue(onlineAgain.mayHaveInternet)

                // Cold reopen with brand-new store instances + isolated sibling account.
                val reopenedDraftStore =
                    ComposerDraftStore(
                        context.getSharedPreferences(draftPrefName, Context.MODE_PRIVATE),
                        accountKey = accountKey,
                    )
                val siblingDraftStore =
                    ComposerDraftStore(
                        context.getSharedPreferences(otherDraftPrefName, Context.MODE_PRIVATE),
                        accountKey = otherAccountKey,
                    )
                val reopenedPosStore =
                    ChatReadingPositionStore(
                        context.getSharedPreferences(posPrefName, Context.MODE_PRIVATE),
                        accountKey,
                        now = { clock.incrementAndGet() },
                    )

                assertEquals(draftText, reopenedDraftStore.read(slotA))
                assertEquals(attachments, reopenedDraftStore.readAttachments(slotA))
                assertEquals("", reopenedDraftStore.read(slotB))
                assertTrue(reopenedDraftStore.readAttachments(slotB).isEmpty())
                assertEquals("", siblingDraftStore.read(slotA))
                assertTrue(siblingDraftStore.readAttachments(slotA).isEmpty())
                assertEquals(expectedPosA, reopenedPosStore.peek(bot, sessionA))
                assertEquals(expectedPosB, reopenedPosStore.peek(bot, sessionB))
            } finally {
                context.deleteSharedPreferences(draftPrefName)
                context.deleteSharedPreferences(otherDraftPrefName)
                context.deleteSharedPreferences(posPrefName)
            }
        }

    @Test
    fun inFlight429RetryAfterPreservesDraftAndCancelsWorkWithoutAutoResendAcrossOfflineReopen() =
        runBlocking {
            val context = appContext()
            val workManager = WorkManager.getInstance(context)
            val seed = UUID.randomUUID().toString()
            val accountKey = "b16-429-$seed"
            val retryPrefName = isolatedPrefName("retry_after_tasks", accountKey)
            val draftPrefName = isolatedPrefName("composer_drafts", accountKey)
            val retryPrefs = context.accountPreferences("retry_after_tasks", accountKey)
            val draftPrefs = context.getSharedPreferences(draftPrefName, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val sessionId = "sess-429-$seed"
            val slot = localSessionSlot("default", sessionId, localArchive = false)
            val unsentText = "未发送的 429 稿件-$seed"
            val policy =
                RetryLifecyclePolicy(
                    restartPolicy = RetryRestartPolicy.INVALIDATE_ON_RESTART,
                    maxOverdueWindowMs = 30_000L,
                )
            var uniqueWorkName: String? = null
            val executorCalls = AtomicInteger(0)

            try {
                // Save unsent draft and arm a 429 Retry-After retry job.
                val draftStore = ComposerDraftStore(draftPrefs, accountKey = accountKey)
                assertTrue(draftStore.save(slot, ComposerQueue(), unsentText))

                val backend = WorkManagerRetryAfterBackend(context)
                val scheduler =
                    RetryAfterScheduler(
                        store = SharedPreferencesRetryAfterTaskStore(retryPrefs),
                        backend = backend,
                        policy = policy,
                        nowProvider = { now },
                    )
                val controller = ErrorRecoveryController(scheduler) { now }
                val scope = retryScope(accountKey, sessionId = sessionId)
                controller.presentError(
                    ErrorSignal(
                        httpStatus = 429,
                        headers = mapOf("Retry-After" to "3600"),
                        nowMs = now,
                        partialState = ErrorPartialExecutionState(ErrorDeliveryState.NOT_SENT),
                    ),
                )
                val armed =
                    controller.armRetryOnce(
                        scope = scope,
                        turnOrRequestId = "req-429-$seed",
                        payloadText = unsentText,
                        allowBackgroundExecution = true,
                    ) as ArmRetryOutcome.Armed
                uniqueWorkName = RetryAfterScheduler.workName(armed.task.taskId)

                val enqueued =
                    awaitWorkInfo(workManager, uniqueWorkName) { infos ->
                        infos.size == 1 && infos.first().state == WorkInfo.State.ENQUEUED
                    }
                assertEquals(WorkInfo.State.ENQUEUED, enqueued.single().state)

                // Simulate offline transition and process restart before reconnecting.
                val offline = NetworkEnvironment(kind = RouteKind.NONE)
                assertTrue(offline.disconnected)
                val restartedScheduler =
                    RetryAfterScheduler(
                        store = SharedPreferencesRetryAfterTaskStore(retryPrefs),
                        backend = backend,
                        policy = policy,
                        nowProvider = { now + 5_000L },
                    )
                ErrorRecoveryController(restartedScheduler) { now + 5_000L }.invalidateUnwitnessedJobs()
                val reconnected =
                    offline.transition(
                        NetworkEnvironment(kind = RouteKind.WIFI, internet = true, validated = true, metered = false),
                        changedRoute = true,
                    )
                assertTrue(reconnected.mayHaveInternet)

                val cancelled =
                    awaitWorkInfo(workManager, uniqueWorkName) { infos ->
                        infos.isNotEmpty() && infos.all { it.state == WorkInfo.State.CANCELLED }
                    }
                assertEquals(WorkInfo.State.CANCELLED, cancelled.single().state)
                val due =
                    restartedScheduler.triggerDueTask(
                        taskId = armed.task.taskId,
                        context = retryContext(scope),
                        executor = {
                            executorCalls.incrementAndGet()
                            Result.success(Unit)
                        },
                        nowMs = armed.task.retryAtEpochMs + 1_000L,
                    )
                assertTrue(due is RetryExecutionOutcome.SkippedAlreadyHandled)
                assertEquals(0, executorCalls.get())

                // Draft survives offline reopen untouched with zero auto-resend.
                val reopenedDraftStore =
                    ComposerDraftStore(
                        context.getSharedPreferences(draftPrefName, Context.MODE_PRIVATE),
                        accountKey = accountKey,
                    )
                assertEquals(unsentText, reopenedDraftStore.read(slot))
            } finally {
                uniqueWorkName?.let { workName ->
                    runCatching { workManager.cancelUniqueWork(workName).result.get(5, TimeUnit.SECONDS) }.let { Unit }
                }
                context.deleteSharedPreferences(retryPrefName)
                context.deleteSharedPreferences(draftPrefName)
            }
        }
}
