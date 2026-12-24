package app.hermes.android

import android.Manifest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger

class MobileGrantPolicyTest {
    private val baseWallMs = Instant.parse("2026-04-01T08:00:00Z").toEpochMilli()
    private val baseInstant = Instant.ofEpochMilli(baseWallMs)
    private val zone = ZoneId.of("Asia/Shanghai")

    private val subjectA =
        MobileGrantSubject(
            serverOrigin = "https://hermes-a.example/",
            accountIdentity = "account-aaa",
            deviceId = "phone-1",
            botProfile = "planner",
        )
    private val subjectOtherBot = subjectA.copy(botProfile = "assistant")
    private val subjectOtherDevice = subjectA.copy(deviceId = "phone-2")
    private val subjectOtherAccount = subjectA.copy(accountIdentity = "account-bbb")
    private val subjectOtherServer = subjectA.copy(serverOrigin = "https://hermes-b.example")

    private fun newFixture(
        nowMs: () -> Long = { baseWallMs },
    ): Triple<MobileGrantStore, MobileExecutionCoordinator, MobileGrantPolicyEngine> {
        val store = MobileGrantStore(InMemoryMobileGrantStorage(), nowMs)
        val coordinator = MobileExecutionCoordinator(store, nowMs)
        val engine = MobileGrantPolicyEngine(store, coordinator)
        return Triple(store, coordinator, engine)
    }

    private fun fullCalendarGrant(
        subject: MobileGrantSubject = subjectA,
        operations: Set<MobileOperationType> =
            setOf(
                MobileOperationType.READ,
                MobileOperationType.CREATE,
                MobileOperationType.UPDATE,
                MobileOperationType.DELETE,
            ),
        confirmationMode: MobileConfirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
        overrides: Map<MobileOperationType, MobileConfirmationMode> = emptyMap(),
        duration: MobileGrantDuration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        calendarIds: Set<String> = setOf("work", "personal"),
        allCalendars: Boolean = false,
        detailLevel: CalendarDetailLevel = CalendarDetailLevel.FULL_DETAILS,
        allowBackground: Boolean = true,
        allowScreenLocked: Boolean = false,
        expiresAtWallMs: Long? = null,
        boundTaskId: String? = null,
        boundSessionId: String? = null,
        maxWindowDays: Int? = null,
        maxIntervals: Int? = null,
        writableFields: Set<String>? = null,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            subject = subject,
            capability = MobileCapability.CALENDAR,
            allowedOperations = operations,
            dataScope =
                MobileDataScope(
                    calendarIds = calendarIds,
                    allCalendars = allCalendars,
                    calendarDetailLevel = detailLevel,
                    calendarMaxWindowDays = maxWindowDays,
                    calendarMaxIntervals = maxIntervals,
                    calendarWritableFields = writableFields,
                ),
            confirmationMode = confirmationMode,
            operationConfirmationOverrides = overrides,
            duration = duration,
            allowBackground = allowBackground,
            allowScreenLocked = allowScreenLocked,
            createdAtWallMs = baseWallMs,
            expiresAtWallMs = expiresAtWallMs,
            customDurationMs = expiresAtWallMs?.let { it - baseWallMs },
            boundTaskId = boundTaskId,
            boundSessionId = boundSessionId,
        )

    private class FakeScopedDevice : MobileScopedActionDevice {
        var allowed = true
        val reserved = mutableSetOf<String>()
        val executed = mutableListOf<MobileScopedAction>()
        var onExecute: (suspend (MobileScopedAction, () -> Unit) -> Unit)? = null

        override fun permitted(
            capability: MobileCapability,
            operation: MobileOperationType,
        ): Boolean = allowed

        override suspend fun describe(
            action: MobileScopedAction,
            zone: ZoneId,
        ): String? = null

        override suspend fun reserve(task: MobileTask): Boolean = reserved.add(task.id)

        override suspend fun execute(
            action: MobileScopedAction,
            zone: ZoneId,
            shown: String?,
            verify: () -> Unit,
        ): JSONObject {
            onExecute?.invoke(action, verify)
            verify()
            executed.add(action)
            return JSONObject().put("ok", true).put("step", executed.size)
        }
    }

    @Test
    fun autonomousMultiStepTaskRuns10Reads5EditsIncludingAutoDeleteAnd2VerificationReadsWithZeroPrompts() =
        runBlocking {
            var wallMs = baseWallMs
            var elapsedMs = 0L
            val (store, coordinator, engine) = newFixture { wallMs }
            store.upsert(
                fullCalendarGrant(
                    duration = MobileGrantDuration.DURING_TASK,
                    boundTaskId = "replan-next-week",
                    boundSessionId = "sess-1",
                    allowBackground = true,
                    allowScreenLocked = true,
                ),
            )
            val device = FakeScopedDevice()
            val promptCount = AtomicInteger(0)
            val flow =
                MobileScopedActionFlow(
                    subject = subjectA,
                    policyEngine = engine,
                    coordinator = coordinator,
                    device = device,
                    confirm = {
                        promptCount.incrementAndGet()
                        true
                    },
                    millis = { elapsedMs },
                    now = { Instant.ofEpochMilli(wallMs) },
                    zone = { zone },
                    inForeground = { false },
                    screenUnlocked = { false },
                    taskId = { "replan-next-week" },
                    sessionId = { "sess-1" },
                )

            // Simulate a long task (> 10 minutes — well beyond the old 5-minute & 25-second caps!)
            // Step 1..10: 10 multi-calendar full-detail queries
            for (i in 1..10) {
                elapsedMs += 60_000L
                wallMs += 60_000L
                val readTask =
                    MobileTask(
                        id = "read-$i",
                        lease = "1".repeat(32),
                        operation = "calendar.events",
                        arguments =
                            JSONObject()
                                .put("calendar_ids", JSONArray(listOf("work", "personal")))
                                .put("start", "2026-04-01T00:00:00Z")
                                .put("end", "2026-06-15T00:00:00Z")
                                .put("detail_level", "full_details"),
                        expiresAt = (wallMs / 1000.0) + 300.0,
                    )
                val res = flow.process(readTask, started = elapsedMs - 40_000L)
                assertEquals("succeeded", res.getString("status"))
            }

            // Step 11..15: 5 calendar mutations (2 creates with rich fields, 2 updates, 1 explicitly authorized auto-delete)
            val mutationSpecs =
                listOf(
                    "mut-1" to
                        Pair(
                            "calendar.create",
                            JSONObject()
                                .put("calendar_id", "personal")
                                .put("title", "深度学习")
                                .put("start", "2026-04-06T09:00:00+08:00")
                                .put("end", "2026-04-06T11:00:00+08:00")
                                .put("location", "书房")
                                .put("reminder_minutes", JSONArray(listOf(15)))
                                .put("recurrence", "FREQ=WEEKLY;BYDAY=MO,WE,FR")
                                .put("notes", "系统学习两小时"),
                        ),
                    "mut-2" to
                        Pair(
                            "calendar.create",
                            JSONObject()
                                .put("calendar_id", "work")
                                .put("title", "项目复盘")
                                .put("start", "2026-04-07T14:00:00+08:00")
                                .put("end", "2026-04-07T16:00:00+08:00")
                                .put("attendees", JSONArray(listOf("alice@example.invalid"))),
                        ),
                    "mut-3" to
                        Pair(
                            "calendar.update",
                            JSONObject()
                                .put("event_id", "ev-101")
                                .put("calendar_id", "personal")
                                .put("start", "2026-04-08T10:00:00+08:00")
                                .put("end", "2026-04-08T12:00:00+08:00")
                                .put("title", "调整后的任务"),
                        ),
                    "mut-4" to
                        Pair(
                            "calendar.update",
                            JSONObject()
                                .put("event_id", "ev-102")
                                .put("calendar_id", "work")
                                .put("location", "会议室 B"),
                        ),
                    "mut-5" to
                        Pair(
                            "calendar.delete",
                            JSONObject()
                                .put("event_id", "ev-old-conflict")
                                .put("calendar_id", "personal")
                                .put("delete_series", false),
                        ),
                )
            for ((id, spec) in mutationSpecs) {
                elapsedMs += 35_000L
                wallMs += 35_000L
                val task =
                    MobileTask(
                        id = id,
                        lease = "2".repeat(32),
                        operation = spec.first,
                        arguments = spec.second,
                        expiresAt = (wallMs / 1000.0) + 300.0,
                    )
                val res = flow.process(task, started = elapsedMs - 30_000L)
                assertEquals("succeeded", res.getString("status"))
            }

            // Step 16..17: 2 verification reads
            for (v in 1..2) {
                elapsedMs += 20_000L
                wallMs += 20_000L
                val verifyTask =
                    MobileTask(
                        id = "verify-$v",
                        lease = "3".repeat(32),
                        operation = "calendar.events",
                        arguments =
                            JSONObject()
                                .put("calendar_ids", JSONArray(listOf("work", "personal")))
                                .put("start", "2026-04-06T00:00:00+08:00")
                                .put("end", "2026-04-12T23:59:59+08:00")
                                .put("detail_level", "full_details"),
                        expiresAt = (wallMs / 1000.0) + 300.0,
                    )
                val res = flow.process(verifyTask, started = elapsedMs)
                assertEquals("succeeded", res.getString("status"))
            }

            // Core V.2 invariant: 17 steps (10 reads + 5 edits/delete + 2 verification reads) with ZERO prompts!
            assertEquals(0, promptCount.get())
            assertEquals(17, device.executed.size)
            assertEquals(5, device.reserved.size) // Only mutating ops reserved; reads never blocked!
            assertTrue(device.executed.any { it is MobileScopedAction.CalendarDelete })

            // Live execution ledger recorded every single step accurately
            val entries = coordinator.entriesFor(subjectA)
            assertEquals(17, entries.size)
            assertTrue(entries.all { it.autonomous && it.status == MobileExecutionStatus.SUCCEEDED })
            assertEquals(0, coordinator.activeCount())
        }

    @Test
    fun confirmationIsStillRequiredForUnauthorizedOutOfScopeAlwaysAskOsMandatedAndAmbiguousRequests() =
        runBlocking {
            val (store, coordinator, engine) = newFixture()
            val device = FakeScopedDevice()
            val observedReasons = mutableListOf<ConfirmationReason?>()
            var nextApproval = false
            var osMandated = false
            var ambiguity: String? = null
            var inForeground = true
            var screenUnlocked = true

            val flow =
                MobileScopedActionFlow(
                    subject = subjectA,
                    policyEngine = engine,
                    coordinator = coordinator,
                    device = device,
                    confirm = { review ->
                        observedReasons.add(review.reason)
                        nextApproval
                    },
                    millis = { 1_000L },
                    now = { baseInstant },
                    zone = { zone },
                    inForeground = { inForeground },
                    screenUnlocked = { screenUnlocked },
                    osMandatesInteractiveConsent = { osMandated },
                    extraAmbiguity = { ambiguity },
                )

            fun task(
                id: String,
                op: String,
                args: JSONObject,
            ) = MobileTask(id, "a".repeat(32), op, args, (baseWallMs / 1000.0) + 600.0)

            // 1. Unauthorized (NO_GRANT) -> must prompt
            val readArgs =
                JSONObject()
                    .put("calendar_ids", JSONArray(listOf("work")))
                    .put("start", "2026-04-02T00:00:00Z")
                    .put("end", "2026-04-03T00:00:00Z")
                    .put("detail_level", "full_details")
            assertEquals("unavailable", flow.process(task("r-nogrant", "calendar.events", readArgs), 0L).getString("status"))
            assertEquals(ConfirmationReason.NO_GRANT, observedReasons.last())

            // Grant READ/CREATE/UPDATE auto on "work" (BUSY_ONLY, foreground-only, unlocked-only) and DELETE = ALWAYS_ASK
            store.upsert(
                fullCalendarGrant(
                    operations =
                        setOf(
                            MobileOperationType.READ,
                            MobileOperationType.CREATE,
                            MobileOperationType.UPDATE,
                            MobileOperationType.DELETE,
                        ),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    overrides = mapOf(MobileOperationType.DELETE to MobileConfirmationMode.ALWAYS_ASK),
                    calendarIds = setOf("work"),
                    detailLevel = CalendarDetailLevel.BUSY_ONLY,
                    allowBackground = false,
                    allowScreenLocked = false,
                    maxWindowDays = 14,
                ),
            )

            // 2. Out of scope: requesting FULL_DETAILS when only BUSY_ONLY granted
            assertEquals("unavailable", flow.process(task("r-detail", "calendar.events", readArgs), 0L).getString("status"))
            assertEquals(ConfirmationReason.OUT_OF_SCOPE, observedReasons.last())

            // 3. Out of scope: requesting calendar "personal" when only "work" granted
            val wrongCal =
                JSONObject()
                    .put("calendar_ids", JSONArray(listOf("personal")))
                    .put("start", "2026-04-02T00:00:00Z")
                    .put("end", "2026-04-03T00:00:00Z")
                    .put("detail_level", "busy_only")
            assertEquals("unavailable", flow.process(task("r-cal", "calendar.events", wrongCal), 0L).getString("status"))
            assertEquals(ConfirmationReason.OUT_OF_SCOPE, observedReasons.last())

            // 4. Out of scope: exceeding user's custom 14-day cap
            val tooLong =
                JSONObject()
                    .put("calendar_ids", JSONArray(listOf("work")))
                    .put("start", "2026-04-02T00:00:00Z")
                    .put("end", "2026-04-30T00:00:00Z")
                    .put("detail_level", "busy_only")
            assertEquals("unavailable", flow.process(task("r-win", "calendar.events", tooLong), 0L).getString("status"))
            assertEquals(ConfirmationReason.OUT_OF_SCOPE, observedReasons.last())

            // 5. User override ALWAYS_ASK on DELETE -> prompts even though READ/CREATE/UPDATE are AUTO_IN_SCOPE
            val delArgs = JSONObject().put("event_id", "ev-1").put("calendar_id", "work")
            assertEquals("unavailable", flow.process(task("r-del", "calendar.delete", delArgs), 0L).getString("status"))
            assertEquals(ConfirmationReason.USER_ALWAYS_ASK, observedReasons.last())

            // 6. Background blocked when allowBackground = false
            val validRead =
                JSONObject()
                    .put("calendar_ids", JSONArray(listOf("work")))
                    .put("start", "2026-04-02T00:00:00Z")
                    .put("end", "2026-04-03T00:00:00Z")
                    .put("detail_level", "busy_only")
            inForeground = false
            assertEquals("unavailable", flow.process(task("r-bg", "calendar.events", validRead), 0L).getString("status"))
            assertEquals(ConfirmationReason.BACKGROUND_NOT_ALLOWED, observedReasons.last())
            inForeground = true

            // 7. Screen locked blocked when allowScreenLocked = false
            screenUnlocked = false
            assertEquals("unavailable", flow.process(task("r-lock", "calendar.events", validRead), 0L).getString("status"))
            assertEquals(ConfirmationReason.SCREEN_LOCKED_NOT_ALLOWED, observedReasons.last())
            screenUnlocked = true

            // 8. OS-mandated interactive consent -> prompts even when AUTO_IN_SCOPE
            osMandated = true
            assertEquals("unavailable", flow.process(task("r-os", "calendar.events", validRead), 0L).getString("status"))
            assertEquals(ConfirmationReason.OS_MANDATED, observedReasons.last())
            osMandated = false

            // 9. Substantive ambiguity -> prompts even when AUTO_IN_SCOPE
            ambiguity = "检测到 2 个同名会议「周会」，请确认目标日程"
            assertEquals("unavailable", flow.process(task("r-ambig", "calendar.events", validRead), 0L).getString("status"))
            assertEquals(ConfirmationReason.SUBSTANTIVE_AMBIGUITY, observedReasons.last())
            ambiguity = null

            // 10. OS permission missing -> hard DENY (0 prompts, 0 executions!)
            val promptsBeforeOsDeny = observedReasons.size
            device.allowed = false
            assertEquals("unavailable", flow.process(task("r-noperm", "calendar.events", validRead), 0L).getString("status"))
            assertEquals(promptsBeforeOsDeny, observedReasons.size)
            device.allowed = true

            // 11. Explicit DENY grant takes strict precedence over allow grant (0 prompts, 0 executions!)
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.DENY,
                    createdAtWallMs = baseWallMs,
                ),
            )
            assertEquals("unavailable", flow.process(task("r-deny", "calendar.events", validRead), 0L).getString("status"))
            assertEquals(promptsBeforeOsDeny, observedReasons.size)
            assertEquals(0, device.executed.size)
        }

    @Test
    fun immediateRevocationCancelsInFlightAndQueuedActionsAndReGrantNeverReplaysThem() =
        runBlocking {
            val (store, coordinator, engine) = newFixture()
            val grant = store.upsert(fullCalendarGrant())
            val device = FakeScopedDevice()
            val startedRunning = CompletableDeferred<Unit>()
            val releaseDevice = CompletableDeferred<Unit>()
            device.onExecute = { _, verify ->
                startedRunning.complete(Unit)
                releaseDevice.await()
                verify()
            }

            val flow =
                MobileScopedActionFlow(
                    subject = subjectA,
                    policyEngine = engine,
                    coordinator = coordinator,
                    device = device,
                    confirm = { true },
                    millis = { 100L },
                    now = { baseInstant },
                    zone = { zone },
                )

            val inFlightTask =
                MobileTask(
                    id = "req-inflight",
                    lease = "1".repeat(32),
                    operation = "calendar.create",
                    arguments =
                        JSONObject()
                            .put("calendar_id", "work")
                            .put("title", "将被撤销的日程")
                            .put("start", "2026-04-02T09:00:00Z")
                            .put("end", "2026-04-02T10:00:00Z"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )

            // Queue a second action in coordinator waiting to start
            val queuedCancelled = AtomicInteger(0)
            val queuedRequest =
                MobileActionAccessRequest(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    operation = MobileOperationType.UPDATE,
                    actionName = "calendar.update",
                    requestId = "req-queued",
                    nowWallMs = baseWallMs,
                    requestedCalendarIds = setOf("work"),
                )
            val queuedHandle =
                requireNotNull(
                    coordinator.begin(
                        request = queuedRequest,
                        grant = grant,
                        autonomous = true,
                        scopeSummary = "排队中的日程修改",
                        initialStatus = MobileExecutionStatus.QUEUED,
                        onCancel = { queuedCancelled.incrementAndGet() },
                    ),
                )

            val runningJob = async { flow.process(inFlightTask, started = 0L) }
            startedRunning.await()
            assertEquals(2, coordinator.activeCount())

            // REVOKE IMMEDIATELY!
            val cancelledCount = coordinator.revokeGrant(subjectA, grant.grantId, baseWallMs + 500L)
            assertEquals(2, cancelledCount)
            assertEquals(1, queuedCancelled.get())
            assertTrue(queuedHandle.isCancelled)
            assertEquals(0, coordinator.activeCount())

            releaseDevice.complete(Unit)
            val outcome = runCatching { runningJob.await() }
            assertTrue(outcome.exceptionOrNull() is CancellationException)
            assertEquals(0, device.executed.size)

            // Re-grant the EXACT same capability + scope immediately after revocation!
            device.onExecute = null
            store.upsert(fullCalendarGrant())

            // Revoked in-flight request (even with a rotated lease) MUST NEVER replay or resume!
            val replayInFlight =
                MobileTask(
                    id = "req-inflight",
                    lease = "9".repeat(32),
                    operation = inFlightTask.operation,
                    arguments = inFlightTask.arguments,
                    expiresAt = (baseWallMs / 1000.0) + 600.0,
                )
            val replayResult = flow.process(replayInFlight, started = 0L)
            assertEquals("unavailable", replayResult.getString("status"))
            assertTrue(replayResult.getString("error").contains("撤销"))

            // Revoked queued request MUST NEVER replay or resume either!
            val replayQueued =
                MobileTask(
                    id = "req-queued",
                    lease = "8".repeat(32),
                    operation = "calendar.update",
                    arguments =
                        JSONObject()
                            .put("event_id", "ev-1")
                            .put("calendar_id", "work")
                            .put("title", "新标题"),
                    expiresAt = (baseWallMs / 1000.0) + 600.0,
                )
            val replayQueuedResult = flow.process(replayQueued, started = 0L)
            assertEquals("unavailable", replayQueuedResult.getString("status"))
            assertEquals(0, device.executed.size)

            // A genuinely NEW request under the fresh grant succeeds cleanly with 0 prompts!
            val freshTask =
                MobileTask(
                    id = "req-brand-new",
                    lease = "7".repeat(32),
                    operation = "calendar.create",
                    arguments = inFlightTask.arguments,
                    expiresAt = (baseWallMs / 1000.0) + 600.0,
                )
            val freshResult = flow.process(freshTask, started = 0L)
            assertEquals("succeeded", freshResult.getString("status"))
            assertEquals(1, device.executed.size)
        }

    @Test
    fun grantsAreStrictlyIsolatedAcrossServerAccountDeviceAndBot() {
        val (store, coordinator, engine) = newFixture()
        store.upsert(fullCalendarGrant(subject = subjectA, allCalendars = true))

        fun eval(subject: MobileGrantSubject): MobileGrantDecision =
            engine.evaluate(
                MobileActionAccessRequest(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    operation = MobileOperationType.READ,
                    actionName = "calendar.events",
                    requestId = "iso-${subject.storageKey()}",
                    nowWallMs = baseWallMs,
                    requestedCalendarIds = setOf("work"),
                    requestedCalendarDetails = CalendarDetailLevel.FULL_DETAILS,
                ),
            )

        assertTrue(eval(subjectA) is MobileGrantDecision.AllowAutonomous)
        for (foreign in listOf(subjectOtherBot, subjectOtherDevice, subjectOtherAccount, subjectOtherServer)) {
            val decision = eval(foreign)
            assertTrue(
                "Foreign subject $foreign must NOT inherit grant from subjectA",
                decision is MobileGrantDecision.RequireConfirmation && decision.reason == ConfirmationReason.NO_GRANT,
            )
        }

        // Revoking a foreign subject must NOT affect subjectA
        coordinator.revokeSubject(subjectOtherBot, baseWallMs + 100L)
        assertTrue(eval(subjectA) is MobileGrantDecision.AllowAutonomous)

        // Normalized trailing slash on server origin matches same subject
        val sameWithNoSlash = subjectA.copy(serverOrigin = "https://hermes-a.example")
        assertTrue(eval(sameWithNoSlash) is MobileGrantDecision.AllowAutonomous)
    }

    @Test
    fun onceTimedCustomAndDuringTaskLifecycleAndWindowRenewalBehaveCorrectly() =
        runBlocking {
            var wallMs = baseWallMs
            val (store, coordinator, engine) = newFixture { wallMs }

            // 1. ONCE grant allows exactly 1 autonomous execution then consumes itself
            store.upsert(fullCalendarGrant(duration = MobileGrantDuration.ONCE))
            val device = FakeScopedDevice()
            val prompts = AtomicInteger(0)
            val flow =
                MobileScopedActionFlow(
                    subject = subjectA,
                    policyEngine = engine,
                    coordinator = coordinator,
                    device = device,
                    confirm = {
                        prompts.incrementAndGet()
                        false
                    },
                    millis = { 0L },
                    now = { Instant.ofEpochMilli(wallMs) },
                    zone = { zone },
                )
            val readArgs =
                JSONObject()
                    .put("calendar_ids", JSONArray(listOf("work")))
                    .put("start", "2026-04-02T00:00:00Z")
                    .put("end", "2026-04-03T00:00:00Z")
            val first = flow.process(MobileTask("once-1", "1".repeat(32), "calendar.events", readArgs, (wallMs / 1000.0) + 300), 0L)
            assertEquals("succeeded", first.getString("status"))
            assertEquals(0, prompts.get())
            val second = flow.process(MobileTask("once-2", "1".repeat(32), "calendar.events", readArgs, (wallMs / 1000.0) + 300), 0L)
            assertEquals("unavailable", second.getString("status"))
            assertEquals(1, prompts.get())

            // 2. TIMED_CUSTOM supports > 5 minutes (e.g., 2 hours) and expires cleanly at boundary
            val twoHoursMs = 2 * 3_600_000L
            store.upsert(
                fullCalendarGrant(
                    duration = MobileGrantDuration.TIMED_CUSTOM,
                    expiresAtWallMs = wallMs + twoHoursMs,
                ),
            )
            wallMs += 30 * 60_000L // 30 minutes later (old 5-min cap would have expired!)
            val at30Min =
                engine.evaluate(
                    MobileActionAccessRequest(
                        subject = subjectA,
                        capability = MobileCapability.CALENDAR,
                        operation = MobileOperationType.READ,
                        actionName = "calendar.events",
                        requestId = "timed-30m",
                        nowWallMs = wallMs,
                        requestedCalendarIds = setOf("work"),
                    ),
                )
            assertTrue(at30Min is MobileGrantDecision.AllowAutonomous)

            wallMs = baseWallMs + twoHoursMs // Exactly expired
            val atExpiry =
                engine.evaluate(
                    MobileActionAccessRequest(
                        subject = subjectA,
                        capability = MobileCapability.CALENDAR,
                        operation = MobileOperationType.READ,
                        actionName = "calendar.events",
                        requestId = "timed-exp",
                        nowWallMs = wallMs,
                        requestedCalendarIds = setOf("work"),
                    ),
                )
            assertTrue(atExpiry is MobileGrantDecision.RequireConfirmation && atExpiry.reason == ConfirmationReason.NO_GRANT)

            // 3. MobileActionWindow lifts 5-min foreground-only cap for persistent, background, lockscreen, and renewable timed grants
            val access = PhoneProfileAccess()
            var inForeground = false
            var screenUnlocked = false
            val persistentWindow =
                MobileActionWindow(
                    grant = access,
                    accepted = 1_000L,
                    present = { inForeground },
                    policy = MobileWindowPolicy.persistent(allowBackground = true, allowScreenLocked = true),
                    unlocked = { screenUnlocked },
                )
            // Survives 10 hours, background, and screen lock!
            assertEquals(Long.MAX_VALUE, persistentWindow.remaining(1_000L + 10 * 3_600_000L))
            // Revoking PhoneProfileAccess kills it immediately and permanently!
            access.revoke()
            assertEquals(0L, persistentWindow.remaining(1_000L + 10 * 3_600_000L + 1L))

            // Renewable custom timed window extends cleanly while live, but refuses renewal once closed
            val liveAccess = PhoneProfileAccess()
            val timedWindow =
                MobileActionWindow(
                    grant = liveAccess,
                    accepted = 10_000L,
                    present = { false },
                    policy = MobileWindowPolicy.customTimed(durationMs = 3_600_000L, allowBackground = true, renewable = true),
                )
            assertEquals(3_590_000L, timedWindow.remaining(20_000L))
            assertTrue(timedWindow.renew(now = 20_000L, extraMillis = 7_200_000L))
            assertEquals(7_200_000L, timedWindow.remaining(20_000L))
            timedWindow.close()
            assertFalse(timedWindow.renew(now = 20_001L, extraMillis = 7_200_000L))
            assertEquals(0L, timedWindow.remaining(20_001L))
        }

    @Test
    fun legacyMigrationPreservesAlwaysAskBlocksInterruptedTemporaryWindowsAndIsIdempotent() {
        val storage = InMemoryMobileGrantStorage()
        val store = MobileGrantStore(storage) { baseWallMs }

        // 1. Interrupted legacy 5-min temporary window NEVER auto-restores & bumps generation
        val interrupted =
            store.migrateLegacyWindowState(
                subject = subjectA,
                legacy =
                    LegacyMobileWindowState(
                        registrationState = "temporary",
                        legacyGrant = MobileActionGrant.Calendar,
                        acceptedAtWallMs = baseWallMs - 60_000L,
                        expiresAtWallMs = baseWallMs + 240_000L,
                        calendarId = "cal-1",
                    ),
                nowWallMs = baseWallMs,
            )
        assertFalse(interrupted.alreadyMigrated)
        assertTrue(interrupted.migratedGrants.isEmpty())
        assertTrue(interrupted.requiresReauthorization)
        assertTrue(interrupted.generationBumped)
        assertEquals(1L, store.generationFor(subjectA))

        // 2. Active non-expired legacy 5-min window migrates to TIMED_CUSTOM with ALWAYS_ASK (NEVER escalates!)
        val activeTimed =
            store.migrateLegacyWindowState(
                subject = subjectOtherBot,
                legacy =
                    LegacyMobileWindowState(
                        registrationState = "registered",
                        legacyGrant = MobileActionGrant.Calendar,
                        acceptedAtWallMs = baseWallMs - 60_000L,
                        expiresAtWallMs = baseWallMs + 240_000L,
                        calendarId = "work",
                    ),
                nowWallMs = baseWallMs,
            )
        assertEquals(1, activeTimed.migratedGrants.size)
        val calGrant = activeTimed.migratedGrants.single()
        assertEquals(MobileConfirmationMode.ALWAYS_ASK, calGrant.confirmationMode)
        assertEquals(MobileGrantDuration.TIMED_CUSTOM, calGrant.duration)
        assertFalse(calGrant.allowBackground)
        assertFalse(calGrant.allowScreenLocked)
        assertEquals(CalendarDetailLevel.BUSY_ONLY, calGrant.dataScope.calendarDetailLevel)

        // Re-running migration after user revoked the migrated grant MUST NOT revive it!
        store.revokeGrant(subjectOtherBot, calGrant.grantId, baseWallMs + 10L)
        val rerun =
            store.migrateLegacyWindowState(
                subject = subjectOtherBot,
                legacy =
                    LegacyMobileWindowState(
                        registrationState = "registered",
                        legacyGrant = MobileActionGrant.Calendar,
                        acceptedAtWallMs = baseWallMs - 60_000L,
                        expiresAtWallMs = baseWallMs + 240_000L,
                        calendarId = "work",
                    ),
                nowWallMs = baseWallMs + 20L,
            )
        assertTrue(rerun.alreadyMigrated)
        assertTrue(store.activeGrantsFor(subjectOtherBot, baseWallMs + 20L).isEmpty())

        // 3. Legacy persistent read + location registration migrates cleanly to PERSISTENT_UNTIL_REVOKED + ALWAYS_ASK
        val persistentLegacy =
            store.migrateLegacyWindowState(
                subject = subjectOtherDevice,
                legacy =
                    LegacyMobileWindowState(
                        registrationState = "registered",
                        legacyGrant = null,
                        readCalendarId = "primary",
                        includeLocation = true,
                    ),
                nowWallMs = baseWallMs,
            )
        assertEquals(2, persistentLegacy.migratedGrants.size)
        assertTrue(persistentLegacy.migratedGrants.all { it.confirmationMode == MobileConfirmationMode.ALWAYS_ASK })
        assertTrue(persistentLegacy.migratedGrants.all { it.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED })

        // 4. Reloading from persisted storage preserves grants identically; corrupted payload fails closed
        val reloaded = MobileGrantStore(storage) { baseWallMs }
        assertEquals(2, reloaded.activeGrantsFor(subjectOtherDevice, baseWallMs).size)
        storage.write(subjectOtherAccount.storageKey(), "{corrupted-json")
        assertTrue(reloaded.activeGrantsFor(subjectOtherAccount, baseWallMs).isEmpty())

        // 5. Legacy PhoneFolder migrates idempotently to SPECIFIC_FOLDERS + ALWAYS_ASK and never revives after revoke
        val folderMig = store.migrateLegacyPhoneFolder(subjectOtherServer, "content://tree/docs", editable = true, baseWallMs)
        assertFalse(folderMig.alreadyMigrated)
        val folderGrant = requireNotNull(folderMig.grant)
        assertEquals(FileAccessTier.SPECIFIC_FOLDERS, folderGrant.dataScope.fileAccessTier)
        assertEquals(setOf("content://tree/docs"), folderGrant.dataScope.fileRoots)
        assertEquals(MobileConfirmationMode.ALWAYS_ASK, folderGrant.confirmationMode)
        assertTrue(MobileOperationType.UPDATE in folderGrant.allowedOperations)
        store.revokeGrant(subjectOtherServer, folderGrant.grantId, baseWallMs + 10L)
        val folderRerun = store.migrateLegacyPhoneFolder(subjectOtherServer, "content://tree/docs", editable = true, baseWallMs + 20L)
        assertTrue(folderRerun.alreadyMigrated)
        assertNull(folderRerun.grant)
        assertTrue(store.activeGrantsFor(subjectOtherServer, baseWallMs + 20L).isEmpty())

        // 6. Legacy "registration" (unacknowledged) & clock-skewed active window are handled safely
        val unacked =
            store.migrateLegacyWindowState(
                subject = subjectA.copy(botProfile = "unacked-bot"),
                legacy = LegacyMobileWindowState(registrationState = "registration", legacyGrant = MobileActionGrant.Reminders),
                nowWallMs = baseWallMs,
            )
        assertTrue(unacked.requiresReauthorization && unacked.generationBumped && unacked.migratedGrants.isEmpty())
        val skewed =
            store.migrateLegacyWindowState(
                subject = subjectA.copy(botProfile = "skewed-bot"),
                legacy =
                    LegacyMobileWindowState(
                        registrationState = "registered",
                        legacyGrant = MobileActionGrant.Calendar,
                        acceptedAtWallMs = baseWallMs + 600_000L,
                        expiresAtWallMs = baseWallMs + 120_000L,
                        calendarId = "work",
                    ),
                nowWallMs = baseWallMs,
            )
        assertEquals(1, skewed.migratedGrants.size)
        assertTrue(skewed.migratedGrants.single().createdAtWallMs < skewed.migratedGrants.single().expiresAtWallMs!!)
    }

    @Test
    fun requestProcessorUnboundedRangeFullDetailsAndAutonomousLocationWorkWithZeroPrompts() =
        runBlocking {
            val (store, coordinator, engine) = newFixture()
            store.upsert(fullCalendarGrant(allCalendars = true, detailLevel = CalendarDetailLevel.FULL_DETAILS))
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.LOCATION,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    allowBackground = true,
                    createdAtWallMs = baseWallMs,
                ),
            )

            // Unbounded MobileRange handles >31 days (120 days) and >50 intervals (80 intervals) without failing!
            val longRange =
                MobileRange.unbounded(
                    start = 0L,
                    end = 120L * 86_400_000L,
                    zone = zone,
                    calendarIds = setOf("work", "personal"),
                )
            val eightyIntervals = List(80) { CalendarInterval(it * 10_000L, it * 10_000L + 5_000L) }
            val busyAnswer = longRange.answer(eightyIntervals)
            assertEquals("succeeded", busyAnswer.getString("status"))
            assertEquals(80, busyAnswer.getJSONObject("data").getJSONArray("busy").length())

            // Full details answer returns full titles, notes, locations, recurrence, reminders!
            val detailAnswer =
                longRange.answerDetails(
                    listOf(
                        MobileCalendarEventDetail(
                            id = "e1",
                            calendarId = "work",
                            title = "项目 A 评审",
                            start = 1_000L,
                            end = 7_200_000L,
                            location = "A301",
                            notes = "带季度数据",
                            recurrenceRule = "FREQ=WEEKLY;BYDAY=MO",
                            reminderMinutes = listOf(15),
                        ),
                    ),
                )
            assertEquals("full_details", detailAnswer.getJSONObject("data").getString("coverage"))
            assertEquals(
                "项目 A 评审",
                detailAnswer
                    .getJSONObject("data")
                    .getJSONArray("events")
                    .getJSONObject(0)
                    .getString("title"),
            )

            // Autonomous calendar + location read via MobileRequestProcessor runs with ZERO confirmation prompts!
            val prompts = AtomicInteger(0)
            val sampleFix =
                PhoneLocationFix(
                    latitude = 31.2304,
                    longitude = 121.4737,
                    accuracyMeters = 25f,
                    timestampMillis = baseWallMs,
                    elapsedNanos = 1_000_000L,
                )
            val cityPlace = requireNotNull(MobilePlace.city(sampleFix, "Shanghai"))
            val processor =
                MobileRequestProcessor(
                    alias = null,
                    clock = { 100_000L },
                    checkAccess = {},
                    confirm = {
                        prompts.incrementAndGet()
                        false
                    },
                    policy =
                        MobileReadPolicyConfig(
                            subject = subjectA,
                            policyEngine = engine,
                            coordinator = coordinator,
                            nowWallMs = { baseWallMs },
                            inForeground = { false },
                            autonomousLocationRead = { precision ->
                                assertEquals(LocationScopePrecision.APPROXIMATE, precision)
                                cityPlace
                            },
                            zone = { zone },
                        ),
                ) { range ->
                    assertEquals(setOf("work", "personal"), range.calendarIds)
                    range.answerDetails(emptyList())
                }

            val calTask =
                MobileTask(
                    id = "cal-120d",
                    lease = "1".repeat(32),
                    operation = "calendar.events",
                    arguments =
                        JSONObject()
                            .put("calendar_ids", JSONArray(listOf("work", "personal")))
                            .put("start", "2026-04-01T00:00:00Z")
                            .put("end", "2026-07-30T00:00:00Z")
                            .put("detail_level", "full_details"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            // Notice elapsed = 100_000 - 0 > 30s legacy cap — succeeds cleanly because replyBudgetMillis = Long.MAX_VALUE!
            val calRes = processor.process(calTask, started = 0L)
            assertEquals("succeeded", calRes.getString("status"))

            val locTask =
                MobileTask(
                    id = "loc-city",
                    lease = "2".repeat(32),
                    operation = "location.current",
                    arguments = JSONObject().put("precision", "city"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val locRes = processor.process(locTask, started = 0L)
            assertEquals("succeeded", locRes.getString("status"))
            assertEquals("Shanghai", locRes.getJSONObject("data").getString("city"))
            assertEquals(0, prompts.get())
        }

    @Test
    fun phoneFilePolicyAllowsAutonomousReadAndSaveInGrantedMultiFoldersAndBlocksUnselectedFolders() {
        val (store, coordinator, engine) = newFixture()
        val folderA = "content://com.android.externalstorage.documents/tree/primary%3AWork"
        val folderB = "content://com.android.externalstorage.documents/tree/primary%3ANotes"
        val folderOther = "content://com.android.externalstorage.documents/tree/primary%3ASecret"
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.FILES,
                allowedOperations =
                    setOf(
                        MobileOperationType.READ,
                        MobileOperationType.CREATE,
                        MobileOperationType.UPDATE,
                        MobileOperationType.EXECUTE,
                    ),
                dataScope =
                    MobileDataScope(
                        fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                        fileRoots = setOf(folderA, folderB),
                        allowMultiFileWrite = true,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = true,
                allowScreenLocked = true,
                createdAtWallMs = baseWallMs,
            ),
        )
        val policyCtx =
            PhoneFilePolicyContext(
                subject = subjectA,
                policyEngine = engine,
                coordinator = coordinator,
                inForeground = { false },
                screenUnlocked = { false },
                nowWallMs = { baseWallMs },
            )
        val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read plan.md", "plan.md", edit = true))
        val saveWrite = PhoneWrite("plan.md", "updated".encodeToByteArray(), "old".encodeToByteArray(), null)

        // Folder A & B: autonomous with 0 prompts for both read AND save (eliminating double confirmation!)
        val readDecision = evaluatePhoneFileAccess(folderA, folderEditable = true, readReq, policyCtx, "file-r1")
        assertTrue(readDecision is PhoneFileAccessDecision.AllowAutonomous)
        val saveDecision = evaluatePhoneFileSave(folderB, folderEditable = true, saveWrite, policyCtx, "file-w1", fileCount = 3)
        assertTrue(saveDecision is PhoneFileAccessDecision.AllowAutonomous)

        // Unselected folder: out-of-scope -> prompts user!
        val outsideDecision = evaluatePhoneFileAccess(folderOther, folderEditable = true, readReq, policyCtx, "file-r2")
        assertTrue(outsideDecision is PhoneFileAccessDecision.PromptUser && outsideDecision.reason == ConfirmationReason.OUT_OF_SCOPE)

        // Revoke FILES -> immediately stops autonomous access
        coordinator.revokeCapability(subjectA, MobileCapability.FILES, baseWallMs + 10L)
        val afterRevoke = evaluatePhoneFileAccess(folderA, folderEditable = true, readReq, policyCtx, "file-r3")
        assertTrue(afterRevoke is PhoneFileAccessDecision.PromptUser && afterRevoke.reason == ConfirmationReason.NO_GRANT)
    }

    @Test
    fun connectorWireRegistrationCombinesMultiGrantsExactUpstreamScopesAndFeatures() {
        val (store, _, _) = newFixture()
        store.upsert(fullCalendarGrant(calendarIds = setOf("work", "personal")))
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.REMINDERS,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(allReminders = true, allowRecurringReminders = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.LOCATION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.PRECISE),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.CONTACTS,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(contactFields = setOf("phone", "email", "ignored_field")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.HEALTH,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope =
                    MobileDataScope(
                        healthReadMetrics = setOf("steps", "workouts", "stand_minutes"),
                        healthWriteMetrics = setOf("water", "weight"),
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )

        val wire = ConnectorWireRegistration.fromActiveGrants(store.activeGrantsFor(subjectA, baseWallMs))
        assertEquals(
            setOf(
                "calendar.read",
                "calendar.write",
                "reminders.read",
                "reminders.write",
                "alarms.manage",
                "location.read",
                "contacts.read",
                "health.read",
                "health.write",
            ),
            wire.grants,
        )
        assertEquals(setOf("reminders.query", "reminders.update"), wire.features)
        assertEquals(setOf("phone", "email"), wire.contactFields)
        // stand_minutes is filtered out because Android Health Connect does not provide it
        assertEquals(setOf("steps", "workouts"), wire.healthMetrics)
        assertEquals(setOf("water", "weight"), wire.healthWriteMetrics)

        val payload = wire.toJson(token = "t".repeat(40))
        assertEquals(9, payload.getJSONArray("grants").length())
        assertEquals(2, payload.getJSONObject("scope").getJSONArray("calendar_ids").length())
        assertEquals(2, payload.getJSONArray("features").length())

        // Scope-churn guard (#41): local-only changes skip redundant PUT, additive changes defer during in-flight,
        // and narrowing/revocation syncs immediately!
        val sameWireDifferentOrder =
            wire.copy(
                grants = wire.grants.reversed().toSet(),
                calendarAliases = wire.calendarAliases.reversed(),
            )
        assertEquals(
            ConnectorWireSyncAction.SKIP_UNCHANGED,
            sameWireDifferentOrder.planRemoteSync(previous = wire, hasInFlightRequests = true),
        )
        val expanded = wire.copy(healthMetrics = wire.healthMetrics + "sleep")
        assertEquals(
            ConnectorWireSyncAction.DEFER_UNTIL_IDLE,
            expanded.planRemoteSync(previous = wire, hasInFlightRequests = true),
        )
        assertEquals(
            ConnectorWireSyncAction.SYNC_IMMEDIATELY,
            expanded.planRemoteSync(previous = wire, hasInFlightRequests = false),
        )
        val narrowed = wire.copy(grants = wire.grants - "calendar.write")
        assertEquals(
            ConnectorWireSyncAction.SYNC_IMMEDIATELY,
            narrowed.planRemoteSync(previous = wire, hasInFlightRequests = true),
        )
        assertEquals(
            ConnectorWireSyncAction.SYNC_IMMEDIATELY,
            ConnectorWireRegistration.empty().planRemoteSync(previous = wire, hasInFlightRequests = true),
        )
    }

    @Test
    fun dstAmbiguousLocalAlarmTriggersSubstantiveAmbiguityInsteadOfSilentGuessing() {
        val nyZone = ZoneId.of("America/New_York")
        val dstSpringForward = Instant.parse("2026-03-08T06:00:00Z")
        val task =
            MobileTask(
                id = "alarm-dst",
                lease = "1".repeat(32),
                operation = "alarms.create",
                arguments = JSONObject().put("time", "02:30").put("label", "早起"),
                expiresAt = (dstSpringForward.epochSecond + 600).toDouble(),
            )
        val parsed = requireNotNull(task.parseScopedAction(dstSpringForward, nyZone))
        assertNotNull(parsed.substantiveAmbiguity)
        assertTrue(parsed.substantiveAmbiguity!!.contains("夏令时"))

        val (store, coordinator, engine) = newFixture { dstSpringForward.toEpochMilli() }
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.REMINDERS,
                allowedOperations = setOf(MobileOperationType.CREATE),
                dataScope = MobileDataScope(allReminders = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = dstSpringForward.toEpochMilli(),
            ),
        )
        val decision = engine.evaluate(parsed.toAccessRequest(subjectA, task, dstSpringForward.toEpochMilli()))
        assertTrue(
            decision is MobileGrantDecision.RequireConfirmation &&
                decision.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
        )
    }

    @Test
    fun persistentRegistrationLiftsFirstSendHoldAndViewFormattersRenderAccurately() {
        assertNull(mobileFirstSendHold(newChat = true, registeredAt = 1_000L, now = 1_500L, persistentRegistration = true))
        assertNull(mobileFirstSendHold(newChat = true, registeredAt = null, now = 1_500L, toolsVerified = true))
        assertTrue(mobileDiscoveryNotice(true, 1_000L, 1_500L, persistentRegistration = true).contains("持续登记"))

        val grant = fullCalendarGrant()
        assertEquals("持续至主动撤销", formatGrantDurationSummary(grant, baseWallMs))
        assertEquals("读取 / 创建 / 修改 / 删除", formatOperationSummary(grant.allowedOperations))
        assertTrue(formatScopeSummary(MobileCapability.CALENDAR, grant.dataScope).contains("完整日程详情"))
        assertTrue(formatGrantStatusBadge(grant, baseWallMs).contains("范围内自动执行"))
        assertEquals("撤权已停", formatLedgerStatusLabel(MobileExecutionStatus.CANCELLED_BY_REVOCATION))
    }

    @Test
    fun updateGrantToDenyOrNarrowScopeCancelsInFlightAndRejectsResurrectingRevokedGrantId() {
        val (store, coordinator, _) = newFixture()
        val grant = store.upsert(fullCalendarGrant(calendarIds = setOf("work", "personal")))
        val cancelled = AtomicInteger(0)
        val req =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.DELETE,
                actionName = "calendar.delete",
                requestId = "narrow-1",
                nowWallMs = baseWallMs,
                requestedCalendarIds = setOf("personal"),
            )
        val handle =
            requireNotNull(
                coordinator.begin(req, grant, autonomous = true, scopeSummary = "删除日程", onCancel = { cancelled.incrementAndGet() }),
            )
        assertTrue(coordinator.isHandleValid(handle, baseWallMs))

        // Narrowing grant to remove "personal" immediately cancels the in-flight handle!
        val narrowed = grant.copy(dataScope = grant.dataScope.copy(calendarIds = setOf("work")))
        val (_, cancelCount) = coordinator.updateGrant(narrowed, baseWallMs + 100L)
        assertEquals(1, cancelCount)
        assertEquals(1, cancelled.get())
        assertFalse(coordinator.isHandleValid(handle, baseWallMs + 100L))

        // Editing to DENY makes isGrantStillActive return false and cancels in-flight handle!
        val workReq = req.copy(requestId = "deny-1", requestedCalendarIds = setOf("work"))
        val handle2 = requireNotNull(coordinator.begin(workReq, narrowed, autonomous = true, scopeSummary = "工作日程"))
        val denied = narrowed.copy(duration = MobileGrantDuration.DENY)
        val (savedDeny, cancelCount2) = coordinator.updateGrant(denied, baseWallMs + 200L)
        assertEquals(1, cancelCount2)
        assertFalse(store.isGrantStillActive(subjectA, savedDeny.grantId, baseWallMs + 200L))
        assertFalse(coordinator.isHandleValid(handle2, baseWallMs + 200L))

        // Tightening AUTO_IN_SCOPE -> ALWAYS_ASK also cancels autonomous in-flight handle
        val freshGrant = store.upsert(fullCalendarGrant(calendarIds = setOf("work")))
        val autoReq = req.copy(requestId = "tighten-1", requestedCalendarIds = setOf("work"))
        val handle3 = requireNotNull(coordinator.begin(autoReq, freshGrant, autonomous = true, scopeSummary = "自动"))
        // Remove the DENY first by revoking it so freshGrant is active
        coordinator.revokeGrant(subjectA, savedDeny.grantId, baseWallMs + 250L)
        val (_, cancelCount3) =
            coordinator.updateGrant(
                freshGrant.copy(confirmationMode = MobileConfirmationMode.ALWAYS_ASK),
                baseWallMs + 300L,
            )
        assertEquals(1, cancelCount3)
        assertFalse(coordinator.isHandleValid(handle3, baseWallMs + 300L))

        // Attempting to resurrect a revoked grantId via upsert() MUST fail!
        assertTrue(runCatching { store.upsert(savedDeny.copy(revokedAtWallMs = null)) }.isFailure)
    }

    @Test
    fun revokedRequestTombstonesSurviveProcessRestartAcrossStoreAndCoordinatorRecreation() {
        val sharedStorage = InMemoryMobileGrantStorage()
        var wallMs = baseWallMs
        val store1 = MobileGrantStore(sharedStorage) { wallMs }
        val coord1 = MobileExecutionCoordinator(store1) { wallMs }
        val grant = store1.upsert(fullCalendarGrant())
        val req =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.CREATE,
                actionName = "calendar.create",
                requestId = "persist-revoked-req",
                nowWallMs = wallMs,
                requestedCalendarIds = setOf("work"),
            )
        requireNotNull(coord1.begin(req, grant, autonomous = true, scopeSummary = "日程"))
        assertEquals(1, coord1.revokeGrant(subjectA, grant.grantId, wallMs + 50L))

        // Simulate full process restart: brand-new Store, Coordinator, and PolicyEngine reading same storage
        wallMs += 24L * 3_600_000L // 24 hours later (within bridge.db 24h window and 48h tombstone TTL)
        val store2 = MobileGrantStore(sharedStorage) { wallMs }
        val coord2 = MobileExecutionCoordinator(store2) { wallMs }
        val engine2 = MobileGrantPolicyEngine(store2, coord2)
        store2.upsert(fullCalendarGrant()) // User re-grants after restart

        val decision = engine2.evaluate(req.copy(nowWallMs = wallMs))
        assertTrue(decision is MobileGrantDecision.Deny && decision.reason == DenialReason.REVOKED)
        assertNull(coord2.begin(req.copy(nowWallMs = wallMs), null, autonomous = false, scopeSummary = "replay"))

        // Fresh requestId succeeds under re-granted policy
        val freshDecision = engine2.evaluate(req.copy(requestId = "fresh-after-restart", nowWallMs = wallMs))
        assertTrue(freshDecision is MobileGrantDecision.AllowAutonomous)
    }

    @Test
    fun omittedCalendarIdsMultiListIdsAndMissingMutationCalendarFailClosedWithoutScopeLeak() =
        runBlocking {
            val (store, coordinator, engine) = newFixture()
            store.upsert(
                fullCalendarGrant(
                    calendarIds = setOf("work"),
                    allCalendars = false,
                    detailLevel = CalendarDetailLevel.FULL_DETAILS,
                ),
            )

            // 1. Omitted calendar_ids populates authorized calendarIds so answerDetails NEVER leaks "personal"!
            val omittedTask =
                MobileTask(
                    id = "cal-omitted",
                    lease = "1".repeat(32),
                    operation = "calendar.events",
                    arguments =
                        JSONObject()
                            .put("start", "2026-04-01T00:00:00Z")
                            .put("end", "2026-04-10T00:00:00Z"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val allEvents =
                listOf(
                    MobileCalendarEventDetail("e1", "work", "工作会议", baseWallMs + 1_000L, baseWallMs + 3_600_000L),
                    MobileCalendarEventDetail("e2", "personal", "私人安排", baseWallMs + 1_000L, baseWallMs + 3_600_000L),
                )
            val processor =
                MobileRequestProcessor(
                    alias = null,
                    clock = { 0L },
                    checkAccess = {},
                    confirm = { error("should be autonomous") },
                    policy =
                        MobileReadPolicyConfig(
                            subject = subjectA,
                            policyEngine = engine,
                            coordinator = coordinator,
                            nowWallMs = { baseWallMs },
                            zone = { zone },
                        ),
                ) { range ->
                    assertEquals(setOf("work"), range.calendarIds)
                    assertFalse(range.allCalendars)
                    range.answerDetails(allEvents)
                }
            val result = processor.process(omittedTask, started = 0L)
            val returned = result.getJSONObject("data").getJSONArray("events")
            assertEquals(1, returned.length())
            assertEquals("work", returned.getJSONObject(0).getString("calendar_id"))

            // 2. calendar.delete / calendar.update omitting calendar_id when !allCalendars requires confirmation!
            val deleteWithoutCal =
                MobileTask(
                    id = "del-no-cal",
                    lease = "1".repeat(32),
                    operation = "calendar.delete",
                    arguments = JSONObject().put("event_id", "ev-9"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val parsedDel = requireNotNull(deleteWithoutCal.parseScopedAction(baseInstant, zone))
            val delDecision = engine.evaluate(parsedDel.toAccessRequest(subjectA, deleteWithoutCal, baseWallMs))
            assertTrue(
                delDecision is MobileGrantDecision.RequireConfirmation &&
                    delDecision.reason == ConfirmationReason.OUT_OF_SCOPE,
            )

            // 3. reminders.list with 2+ list_ids checks ALL ids (never bypassed by singleOrNull!)
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.REMINDERS,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(allReminders = false, reminderListIds = setOf("list-work")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
            val multiListTask =
                MobileTask(
                    id = "rem-multi",
                    lease = "1".repeat(32),
                    operation = "reminders.list",
                    arguments = JSONObject().put("list_ids", JSONArray(listOf("list-work", "list-secret"))),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val parsedRem = requireNotNull(multiListTask.parseScopedAction(baseInstant, zone))
            val remDecision = engine.evaluate(parsedRem.toAccessRequest(subjectA, multiListTask, baseWallMs))
            assertTrue(
                remDecision is MobileGrantDecision.RequireConfirmation &&
                    remDecision.reason == ConfirmationReason.OUT_OF_SCOPE,
            )
        }

    @Test
    fun partialCapabilityRevocationDoesNotKillUnrelatedActiveCapabilities() {
        val (store, coordinator, _) = newFixture()
        val calGrant = store.upsert(fullCalendarGrant())
        val remGrant =
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.REMINDERS,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(allReminders = true),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
        val calReq =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.READ,
                actionName = "calendar.events",
                requestId = "active-cal",
                nowWallMs = baseWallMs,
                requestedCalendarIds = setOf("work"),
            )
        val remReq =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.REMINDERS,
                operation = MobileOperationType.READ,
                actionName = "reminders.list",
                requestId = "active-rem",
                nowWallMs = baseWallMs,
            )
        val calCancelled = AtomicInteger(0)
        val remCancelled = AtomicInteger(0)
        val calHandle =
            requireNotNull(coordinator.begin(calReq, calGrant, true, "日历", onCancel = { calCancelled.incrementAndGet() }))
        val remHandle =
            requireNotNull(coordinator.begin(remReq, remGrant, true, "提醒", onCancel = { remCancelled.incrementAndGet() }))

        // Revoking REMINDERS cancels ONLY remHandle; calHandle remains completely valid!
        assertEquals(1, coordinator.revokeCapability(subjectA, MobileCapability.REMINDERS, baseWallMs + 50L))
        assertEquals(1, remCancelled.get())
        assertEquals(0, calCancelled.get())
        assertFalse(coordinator.isHandleValid(remHandle, baseWallMs + 50L))
        assertTrue(coordinator.isHandleValid(calHandle, baseWallMs + 50L))
    }

    @Test
    fun omittedUpstreamDetailAndPrecisionSucceedUnderBusyOnlyAndApproximateAndWireHonorsAllCalendarsAndDeny() =
        runBlocking {
            val (store, coordinator, engine) = newFixture()
            store.upsert(
                fullCalendarGrant(
                    calendarIds = emptySet(),
                    allCalendars = true,
                    detailLevel = CalendarDetailLevel.BUSY_ONLY,
                ),
            )
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.LOCATION,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )

            // Omitted detail_level on calendar.events succeeds autonomously against BUSY_ONLY grant!
            val calTask =
                MobileTask(
                    id = "up-cal",
                    lease = "1".repeat(32),
                    operation = "calendar.events",
                    arguments = JSONObject().put("start", "2026-04-01T00:00:00Z").put("end", "2026-04-02T00:00:00Z"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val parsedCal = requireNotNull(calTask.parseScopedAction(baseInstant, zone))
            assertNull(parsedCal.requestedCalendarDetails)
            assertTrue(engine.evaluate(parsedCal.toAccessRequest(subjectA, calTask, baseWallMs)) is MobileGrantDecision.AllowAutonomous)

            // Omitted precision on location.current succeeds autonomously against APPROXIMATE grant, and errors clean up handle!
            val locTask =
                MobileTask(
                    id = "up-loc-err",
                    lease = "1".repeat(32),
                    operation = "location.current",
                    arguments = JSONObject(),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val processor =
                MobileRequestProcessor(
                    alias = null,
                    clock = { 0L },
                    checkAccess = {},
                    confirm = { error("should be autonomous") },
                    policy =
                        MobileReadPolicyConfig(
                            subject = subjectA,
                            policyEngine = engine,
                            coordinator = coordinator,
                            nowWallMs = { baseWallMs },
                            autonomousLocationRead = { precision ->
                                assertEquals(LocationScopePrecision.APPROXIMATE, precision)
                                throw IllegalStateException("GPS failed")
                            },
                            zone = { zone },
                        ),
                ) { error("unused") }
            val locErrResult = processor.process(locTask, started = 0L)
            assertEquals("failed", locErrResult.getString("status"))
            assertEquals(0, coordinator.activeCount()) // Zero leaked handles!

            // Wire registration expands allCalendars=true against availableCalendarIds AND subtracts DENY grants!
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.CREATE, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.DENY,
                    createdAtWallMs = baseWallMs,
                ),
            )
            val wire =
                ConnectorWireRegistration.fromActiveGrants(
                    grants = store.activeGrantsFor(subjectA, baseWallMs),
                    availableCalendarIds = setOf("cal-a", "cal-b"),
                )
            assertTrue("calendar.read" in wire.grants)
            assertFalse("calendar.write" in wire.grants)
            assertEquals(setOf("cal-a", "cal-b"), wire.calendarAliases.map { it.id }.toSet())
        }

    @Test
    fun phoneFileLeaseRemainsRunningUntilFinishAndCancelsOnMidFlightRevocation() {
        val (store, coordinator, engine) = newFixture()
        val folderRoot = "content://com.android.externalstorage.documents/tree/primary%3AWork"
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderRoot)),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        val revokedCallbackCount = AtomicInteger(0)
        val policyCtx =
            PhoneFilePolicyContext(
                subject = subjectA,
                policyEngine = engine,
                coordinator = coordinator,
                nowWallMs = { baseWallMs },
                onCancelActive = { revokedCallbackCount.incrementAndGet() },
            )
        val req = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", edit = true))
        val decision =
            evaluatePhoneFileAccess(folderRoot, folderEditable = true, req, policyCtx, "lease-req-1")
                as PhoneFileAccessDecision.AllowAutonomous
        val lease = PhoneFileExecutionLease(true, true, "lease-req-1", decision.handle, coordinator) { baseWallMs }
        // Handle stays RUNNING while executing (NOT prematurely marked SUCCEEDED!)
        assertEquals(1, coordinator.activeCount())
        assertTrue(lease.isStillValid())

        // Revoking FILES mid-flight cancels handle & fires callback immediately!
        assertEquals(1, coordinator.revokeCapability(subjectA, MobileCapability.FILES, baseWallMs + 10L))
        assertEquals(1, revokedCallbackCount.get())
        assertFalse(lease.isStillValid())
        assertEquals(0, coordinator.activeCount())
        assertEquals(MobileExecutionStatus.CANCELLED_BY_REVOCATION, coordinator.entriesFor(subjectA).first().status)
    }

    @Test
    fun permanentRevocationAndSameNameRepairStartEmptyWithoutRestoringHighRiskGrants() {
        val (store, coordinator, _) = newFixture()
        val metadata = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
        store.upsert(fullCalendarGrant(subject = subjectA, allowBackground = true, allowScreenLocked = true))
        store.upsert(fullCalendarGrant(subject = subjectOtherBot, allowBackground = true, allowScreenLocked = false))

        assertTrue(hasPersistentBackgroundGrant(store, subjectA, baseWallMs))
        assertTrue(hasPersistentBackgroundGrant(store, subjectOtherBot, baseWallMs))

        // Permanent revocation clears subjectA grants without touching subjectOtherBot.
        coordinator.revokeSubject(subjectA, baseWallMs + 10L)
        assertTrue(store.activeGrantsFor(subjectA, baseWallMs + 10L).isEmpty())
        assertTrue(ConnectorWireRegistration.fromActiveGrants(store.activeGrantsFor(subjectA, baseWallMs + 10L)).grants.isEmpty())
        assertFalse(hasPersistentBackgroundGrant(store, subjectA, baseWallMs + 10L))
        assertTrue(hasPersistentBackgroundGrant(store, subjectOtherBot, baseWallMs + 10L))

        // Retiring subjectA (e.g., same-name Bot rebuild) leaves subjectOtherBot untouched and re-pairs empty.
        retireMobileSubjects(
            exit = MobileProfileExit(subjectA.normalizedOrigin, subjectA.accountIdentity) { it == subjectA.botProfile },
            store = store,
            metadata = metadata,
            registrations = listOf(subjectA),
        )
        assertTrue(store.isRetired(subjectA))
        assertFalse(store.isRetired(subjectOtherBot))
        val gen = store.subjectGenerationFor(subjectA)
        store.pairedEmpty(subjectA, gen)
        assertFalse(store.isRetired(subjectA))
        assertTrue(store.activeGrantsFor(subjectA, baseWallMs + 20L).isEmpty())
        assertFalse(hasPersistentBackgroundGrant(store, subjectA, baseWallMs + 20L))
    }

    @Test
    fun hasAnyPermittingGrantReflectsActiveRevokedDenyAndRetiredStates() {
        val (store, coordinator, _) = newFixture()
        assertFalse(hasAnyPermittingGrant(store, subjectA, baseWallMs))

        store.upsert(fullCalendarGrant(subject = subjectA, allowBackground = false))
        assertTrue(hasAnyPermittingGrant(store, subjectA, baseWallMs))

        // DENY on the only granted capability causes hasAnyPermittingGrant to return false.
        val deny =
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = emptySet(),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.DENY,
                    createdAtWallMs = baseWallMs,
                ),
            )
        assertFalse(hasAnyPermittingGrant(store, subjectA, baseWallMs))

        // Revoking DENY restores permitting state; revoking subject clears it immediately.
        coordinator.revokeGrant(subjectA, deny.grantId, baseWallMs + 10L)
        assertTrue(hasAnyPermittingGrant(store, subjectA, baseWallMs + 10L))
        coordinator.revokeSubject(subjectA, baseWallMs + 20L)
        assertFalse(hasAnyPermittingGrant(store, subjectA, baseWallMs + 20L))
    }

    @Test
    fun singleCalendarCreateWithoutCalendarIdMatchesScopeWhileMultiCalendarAndUpdateDeleteFailClosed() {
        val (store, _, engine) = newFixture()
        store.upsert(fullCalendarGrant(calendarIds = setOf("cal-only"), allCalendars = false))

        // Single authorized calendar: omitting calendar_id on calendar.create is unambiguous and in-scope.
        val createWithoutCal =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.CREATE,
                actionName = "calendar.create",
                requestId = "single-create-omit",
                nowWallMs = baseWallMs,
                requestedCalendarIds = emptySet(),
            )
        assertTrue(engine.evaluate(createWithoutCal) is MobileGrantDecision.AllowAutonomous)

        // Single authorized calendar: omitting calendar_id on calendar.update/delete still fails closed!
        val updateWithoutCal =
            createWithoutCal.copy(
                operation = MobileOperationType.UPDATE,
                actionName = "calendar.update",
                requestId = "single-upd-omit",
            )
        val updateDecision = engine.evaluate(updateWithoutCal)
        assertTrue(updateDecision is MobileGrantDecision.RequireConfirmation && updateDecision.reason == ConfirmationReason.OUT_OF_SCOPE)

        val deleteWithoutCal =
            createWithoutCal.copy(
                operation = MobileOperationType.DELETE,
                actionName = "calendar.delete",
                requestId = "single-del-omit",
            )
        val deleteDecision = engine.evaluate(deleteWithoutCal)
        assertTrue(deleteDecision is MobileGrantDecision.RequireConfirmation && deleteDecision.reason == ConfirmationReason.OUT_OF_SCOPE)

        // Multiple authorized calendars: omitting calendar_id on calendar.create is ambiguous -> OutOfScope.
        val (storeMulti, _, engineMulti) = newFixture()
        storeMulti.upsert(fullCalendarGrant(calendarIds = setOf("cal-1", "cal-2"), allCalendars = false))
        val multiCreateDecision = engineMulti.evaluate(createWithoutCal.copy(requestId = "multi-create-omit"))
        assertTrue(
            multiCreateDecision is MobileGrantDecision.RequireConfirmation && multiCreateDecision.reason == ConfirmationReason.OUT_OF_SCOPE,
        )
    }

    @Test
    fun wireRegistrationRespectsReadOnlyCalendarsCreateOnlyWriteDuringTaskExclusionAndMinimalReminderFeatures() {
        // 1. UPDATE/DELETE-only calendar grant must NOT emit calendar.write (2.0.4 only supports calendar.create).
        val updateDeleteOnly =
            fullCalendarGrant(
                operations = setOf(MobileOperationType.UPDATE, MobileOperationType.DELETE),
                calendarIds = setOf("cal-rw"),
            )
        val wireUpdateDelete = ConnectorWireRegistration.fromActiveGrants(listOf(updateDeleteOnly))
        assertTrue(wireUpdateDelete.grants.isEmpty())
        assertTrue(wireUpdateDelete.calendarAliases.isEmpty())

        val readUpdateDelete =
            fullCalendarGrant(
                operations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                calendarIds = setOf("cal-rw"),
            )
        val wireReadNoCreate = ConnectorWireRegistration.fromActiveGrants(listOf(readUpdateDelete))
        assertEquals(setOf("calendar.read"), wireReadNoCreate.grants)
        assertFalse(wireReadNoCreate.calendarAliases.single().writable)

        // 2. Read-only calendar must NOT emit calendar.write even when CREATE is granted.
        val readCreateGrant =
            fullCalendarGrant(
                operations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                calendarIds = setOf("cal-ro"),
            )
        val wireReadOnlyCal =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(readCreateGrant),
                writableCalendarIds = setOf("cal-rw"),
            )
        assertEquals(setOf("calendar.read"), wireReadOnlyCal.grants)
        assertEquals(1, wireReadOnlyCal.calendarAliases.size)
        assertFalse(wireReadOnlyCal.calendarAliases.single().writable)

        // Write-only on a read-only calendar emits nothing at all.
        val createOnlyReadOnlyCal =
            fullCalendarGrant(
                operations = setOf(MobileOperationType.CREATE),
                calendarIds = setOf("cal-ro"),
            )
        val wireEmptyRo =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(createOnlyReadOnlyCal),
                writableCalendarIds = setOf("cal-rw"),
            )
        assertTrue(wireEmptyRo.grants.isEmpty())
        assertTrue(wireEmptyRo.calendarAliases.isEmpty())

        // Mixed writable + read-only calendars report accurate per-calendar writable flags.
        val mixedAllCals =
            fullCalendarGrant(
                operations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                calendarIds = emptySet(),
                allCalendars = true,
            )
        val wireMixed =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(mixedAllCals),
                availableCalendarIds = setOf("cal-rw", "cal-ro"),
                writableCalendarIds = setOf("cal-rw"),
            )
        assertEquals(setOf("calendar.read", "calendar.write"), wireMixed.grants)
        val byId = wireMixed.calendarAliases.associateBy { it.id }
        assertEquals(true, byId["cal-rw"]?.writable)
        assertEquals(false, byId["cal-ro"]?.writable)

        // Resolver marking a calendar read-only also prevents calendar.write even when writableCalendarIds is null.
        val wireResolverRo =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(readCreateGrant),
                calendarAliasResolver = { id, _ -> ConnectorCalendarAlias(id, "只读节假日", writable = false) },
            )
        assertEquals(setOf("calendar.read"), wireResolverRo.grants)
        assertFalse(wireResolverRo.calendarAliases.single().writable)

        // 3. DURING_TASK grants are excluded from connector v2.0.4 wire (no task_id/session_id in 2.0.4).
        val duringTaskCal =
            fullCalendarGrant(
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "task-local-1",
            )
        val wireDuringTask = ConnectorWireRegistration.fromActiveGrants(listOf(duringTaskCal))
        assertTrue(wireDuringTask.grants.isEmpty())
        assertTrue(wireDuringTask.calendarAliases.isEmpty())

        // 4. REMINDERS emits minimal grants & features per operation (DELETE only -> alarms.manage, CREATE only -> no reminders.update).
        fun remGrant(ops: Set<MobileOperationType>) =
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.REMINDERS,
                allowedOperations = ops,
                dataScope = MobileDataScope(allReminders = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            )
        val remDeleteOnly = ConnectorWireRegistration.fromActiveGrants(listOf(remGrant(setOf(MobileOperationType.DELETE))))
        assertEquals(setOf("alarms.manage"), remDeleteOnly.grants)
        assertTrue(remDeleteOnly.features.isEmpty())

        val remCreateOnly = ConnectorWireRegistration.fromActiveGrants(listOf(remGrant(setOf(MobileOperationType.CREATE))))
        assertEquals(setOf("reminders.write", "alarms.manage"), remCreateOnly.grants)
        assertEquals(setOf("reminders.query"), remCreateOnly.features)

        val remUpdateOnly = ConnectorWireRegistration.fromActiveGrants(listOf(remGrant(setOf(MobileOperationType.UPDATE))))
        assertEquals(setOf("reminders.write"), remUpdateOnly.grants)
        assertEquals(setOf("reminders.update"), remUpdateOnly.features)

        // 5. FILES, NOTIFICATIONS, DEVICE_EXECUTION never map to connector wire.
        val nonConnectorGrants =
            listOf(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf("content://tree/a")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.NOTIFICATIONS,
                    allowedOperations = setOf(MobileOperationType.SEND),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.DEVICE_EXECUTION,
                    allowedOperations = setOf(MobileOperationType.EXECUTE),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
        assertTrue(ConnectorWireRegistration.fromActiveGrants(nonConnectorGrants).grants.isEmpty())
    }

    @Test
    fun editorGrantSanitizationPreventsDenyInheritanceEnforcesLockDependencyAndRejectsUnsupportedDuringTask() {
        // 1. Saving DENY strips all previous ops, scope, overrides, confirmation mode, and bg/lock flags.
        val denied =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    duration = MobileGrantDuration.DENY,
                    selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.DELETE),
                    dataScope =
                        MobileDataScope(
                            allCalendars = true,
                            calendarIds = setOf("cal-1"),
                            calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS,
                        ),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    operationConfirmationOverrides = mapOf(MobileOperationType.DELETE to MobileConfirmationMode.ALWAYS_ASK),
                    allowBackground = true,
                    allowScreenLocked = true,
                    nowWallMs = baseWallMs,
                ),
            )
        assertEquals(MobileGrantDuration.DENY, denied.duration)
        assertTrue(denied.allowedOperations.isEmpty())
        assertEquals(MobileDataScope(), denied.dataScope)
        assertEquals(MobileConfirmationMode.ALWAYS_ASK, denied.confirmationMode)
        assertTrue(denied.operationConfirmationOverrides.isEmpty())
        assertFalse(denied.allowBackground)
        assertFalse(denied.allowScreenLocked)

        // 2. allowScreenLocked requires allowBackground in editor sanitization, JSON deserialization, and policy engine.
        val lockWithoutBg =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(calendarIds = setOf("cal-1")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    allowBackground = false,
                    allowScreenLocked = true,
                    nowWallMs = baseWallMs,
                ),
            )
        assertFalse(lockWithoutBg.allowBackground)
        assertFalse(lockWithoutBg.allowScreenLocked)

        val brokenJson =
            fullCalendarGrant(allowBackground = false, allowScreenLocked = true).toJson()
        val parsed = requireNotNull(MobileCapabilityGrant.fromJson(brokenJson))
        assertFalse(parsed.allowBackground)
        assertFalse(parsed.allowScreenLocked)

        val (store, _, engine) = newFixture()
        store.upsert(fullCalendarGrant(allowBackground = false, allowScreenLocked = true))
        val lockedDecision =
            engine.evaluate(
                MobileActionAccessRequest(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    operation = MobileOperationType.READ,
                    actionName = "calendar.events",
                    requestId = "locked-no-bg",
                    nowWallMs = baseWallMs,
                    requestedCalendarIds = setOf("work"),
                    inForeground = true,
                    screenUnlocked = false,
                ),
            )
        assertTrue(
            lockedDecision is MobileGrantDecision.RequireConfirmation &&
                lockedDecision.reason == ConfirmationReason.SCREEN_LOCKED_NOT_ALLOWED,
        )

        // 3. LOCATION and FILES clamp background & lockscreen to false due to OS/PhoneBridge constraints.
        val locGrant =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.LOCATION,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    allowBackground = true,
                    allowScreenLocked = true,
                    nowWallMs = baseWallMs,
                ),
            )
        assertFalse(locGrant.allowBackground)
        assertFalse(locGrant.allowScreenLocked)

        val filesGrant =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.FILES,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf("content://tree/a")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    allowBackground = true,
                    allowScreenLocked = true,
                    nowWallMs = baseWallMs,
                ),
            )
        assertFalse(filesGrant.allowBackground)
        assertFalse(filesGrant.allowScreenLocked)

        // 4. DURING_TASK is rejected on connector capabilities (never silently replaced with permanent),
        //    and allowed on FILES only when hostProvidesTaskLifecycle == true with a non-blank taskId.
        assertFalse(supportsDuringTaskDuration(MobileCapability.CALENDAR, "task-1", hostProvidesTaskLifecycle = true))
        assertNull(
            buildSanitizedEditorGrant(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                duration = MobileGrantDuration.DURING_TASK,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(calendarIds = setOf("cal-1")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                nowWallMs = baseWallMs,
                boundTaskId = "task-1",
                hostProvidesTaskLifecycle = true,
            ),
        )
        assertFalse(supportsDuringTaskDuration(MobileCapability.FILES, "task-1", hostProvidesTaskLifecycle = false))
        assertTrue(supportsDuringTaskDuration(MobileCapability.FILES, "task-1", hostProvidesTaskLifecycle = true))
        val filesDuringTask =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.FILES,
                    duration = MobileGrantDuration.DURING_TASK,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf("content://tree/a")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    nowWallMs = baseWallMs,
                    boundTaskId = "task-1",
                    boundSessionId = "sess-1",
                    hostProvidesTaskLifecycle = true,
                ),
            )
        assertEquals(MobileGrantDuration.DURING_TASK, filesDuringTask.duration)
        assertEquals("task-1", filesDuringTask.boundTaskId)

        // 5. Unavailable capabilities cannot build grants; REMINDERS clamps allowSystemReminders=false.
        assertNull(
            buildSanitizedEditorGrant(
                subject = subjectA,
                capability = MobileCapability.NOTIFICATIONS,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                selectedOperations = setOf(MobileOperationType.SEND),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                nowWallMs = baseWallMs,
            ),
        )
        assertNull(
            buildSanitizedEditorGrant(
                subject = subjectA,
                capability = MobileCapability.DEVICE_EXECUTION,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                selectedOperations = setOf(MobileOperationType.EXECUTE),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                nowWallMs = baseWallMs,
            ),
        )
        val remGrant =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.REMINDERS,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(allReminders = true, allowSystemReminders = true),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    nowWallMs = baseWallMs,
                ),
            )
        assertFalse(remGrant.dataScope.allowSystemReminders)
    }

    @Test
    fun nonV2ServerPreservesLocalFilesChannelAndSeparatesUnavailableCapabilities() {
        assertEquals(
            CapabilityAvailabilityState.LOCAL_ONLY_WITHOUT_V2,
            resolveCapabilityAvailability(MobileCapability.FILES, SharingAvailability.NotSupported),
        )
        assertEquals(
            CapabilityAvailabilityState.LOCAL_ONLY_WITHOUT_V2,
            resolveCapabilityAvailability(MobileCapability.FILES, SharingAvailability.ReadOnly),
        )
        assertEquals(
            CapabilityAvailabilityState.READ_ONLY_V202,
            resolveCapabilityAvailability(MobileCapability.CALENDAR, SharingAvailability.ReadOnly),
        )
        assertEquals(
            CapabilityAvailabilityState.READ_ONLY_V202,
            resolveCapabilityAvailability(MobileCapability.LOCATION, SharingAvailability.ReadOnly),
        )
        assertEquals(
            CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE,
            resolveCapabilityAvailability(MobileCapability.CONTACTS, SharingAvailability.ReadOnly),
        )
        assertEquals(
            CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE,
            resolveCapabilityAvailability(MobileCapability.CALENDAR, SharingAvailability.NotSupported),
        )
        assertEquals(
            CapabilityAvailabilityState.NOT_OPEN_IN_BUILD,
            resolveCapabilityAvailability(MobileCapability.NOTIFICATIONS, SharingAvailability.Ready),
        )
        assertEquals(
            CapabilityAvailabilityState.AVAILABLE,
            resolveCapabilityAvailability(MobileCapability.DEVICE_EXECUTION, SharingAvailability.Ready),
        )
        assertEquals(
            CapabilityAvailabilityState.LOCAL_ONLY_WITHOUT_V2,
            resolveCapabilityAvailability(MobileCapability.DEVICE_EXECUTION, SharingAvailability.NotSupported),
        )
    }

    @Test
    fun onDemandPermissionEvaluatorCoversAllStatesRecoveryAndFallbacksWithoutBatchRequests() {
        // 1. Pure runtime state classifier covers all 5 transitions.
        assertEquals(RuntimePermissionState.UNAVAILABLE, classifyRuntimePermissionState(false, false, false, available = false))
        assertEquals(RuntimePermissionState.GRANTED, classifyRuntimePermissionState(true, false, true))
        assertEquals(RuntimePermissionState.NOT_REQUESTED, classifyRuntimePermissionState(false, false, false))
        assertEquals(RuntimePermissionState.DENIED_RETRYABLE, classifyRuntimePermissionState(false, true, true))
        assertEquals(RuntimePermissionState.PERMANENTLY_DENIED, classifyRuntimePermissionState(false, false, true))

        // 2. Contacts: first ask -> runtime READ_CONTACTS; permanent denial -> APP_DETAILS settings + fallback.
        val contactsFresh =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.CONTACTS,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(contactFields = setOf("phone")),
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(contactsReadGranted = false),
            ).single()
        assertEquals(RuntimePermissionState.NOT_REQUESTED, contactsFresh.state)
        assertEquals(
            GrantPermissionActionKind.RequestRuntimePermissions(listOf(Manifest.permission.READ_CONTACTS)),
            contactsFresh.action,
        )
        assertNotNull(contactsFresh.fallbackGuidance)

        val contactsPermDenied =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.CONTACTS,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(contactFields = setOf("phone")),
                allowBackground = false,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        contactsReadGranted = false,
                        requestedPermissions = setOf(Manifest.permission.READ_CONTACTS),
                    ),
            ).single()
        assertEquals(RuntimePermissionState.PERMANENTLY_DENIED, contactsPermDenied.state)
        assertEquals(
            GrantPermissionActionKind.OpenSystemSettings(SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS)),
            contactsPermDenied.action,
        )

        // 3. Location: service disabled -> OPEN_LOCATION_SETTINGS; APPROXIMATE asks ONLY COARSE; PRECISE asks COARSE+FINE.
        val locDisabledItems =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.LOCATION,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(locationServiceEnabled = false),
            )
        assertEquals(GrantPermissionActionKind.OpenLocationSettings, locDisabledItems.first { it.id == "location.source" }.action)
        assertEquals(
            GrantPermissionActionKind.RequestRuntimePermissions(listOf(Manifest.permission.ACCESS_COARSE_LOCATION)),
            locDisabledItems.first { it.id == "location.access" }.action,
        )

        val locPrecisePartial =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.LOCATION,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.PRECISE),
                allowBackground = false,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        locationServiceEnabled = true,
                        locationCoarseGranted = true,
                        locationFineGranted = false,
                    ),
            ).single()
        assertEquals("仅获大致位置", locPrecisePartial.statusLabel)
        assertEquals(
            GrantPermissionActionKind.RequestRuntimePermissions(
                listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
            ),
            locPrecisePartial.action,
        )

        // 4. Reminders: channel disabled routes straight to NOTIFICATION_CHANNEL; missing alarm routes to EXACT_ALARM.
        val remItems =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.REMINDERS,
                selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(allReminders = true),
                allowBackground = false,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        postNotificationsGranted = true,
                        reminderChannelEnabled = false,
                        exactAlarmGranted = false,
                    ),
            )
        val remNotif = remItems.first { it.id == "reminders.notifications" }
        assertEquals(
            GrantPermissionActionKind.OpenSystemSettings(
                SystemPermissionRequest(SystemPermissionDestination.NOTIFICATION_CHANNEL, channelId = MOBILE_REMINDER_CHANNEL),
            ),
            remNotif.action,
        )
        val remAlarm = remItems.first { it.id == "reminders.exact_alarm" }
        assertEquals(
            GrantPermissionActionKind.OpenSystemSettings(SystemPermissionRequest(SystemPermissionDestination.EXACT_ALARM)),
            remAlarm.action,
        )

        // 5. Health Connect: unavailable gives clear fallback; available requests only selected metrics + bg read + optional history.
        val hcUnavailable =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.HEALTH,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(healthConnectAvailability = HealthConnectAvailability.Unavailable),
            ).single()
        assertEquals(RuntimePermissionState.UNAVAILABLE, hcUnavailable.state)
        assertNotNull(hcUnavailable.fallbackGuidance)

        val stepsPerm = HealthConnectPermissionCatalog.requiredReadPermissions(listOf("steps"))
        val waterWritePerm = HealthConnectPermissionCatalog.requiredWritePermissions(listOf("water"))
        val hcItems =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.HEALTH,
                selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps"), healthWriteMetrics = setOf("water")),
                allowBackground = true,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        healthConnectAvailability = HealthConnectAvailability.Available,
                        healthConnectGrantedPermissions = stepsPerm,
                        healthConnectPermissionsLoaded = true,
                    ),
            )
        assertEquals(RuntimePermissionState.GRANTED, hcItems.first { it.id == "health.read" }.state)
        assertEquals(
            GrantPermissionActionKind.RequestHealthConnectPermissions(waterWritePerm),
            hcItems.first { it.id == "health.write" }.action,
        )
        assertEquals(
            GrantPermissionActionKind.RequestHealthConnectPermissions(setOf(HealthConnectPermissionCatalog.backgroundReadPermission)),
            hcItems.first { it.id == "health.background" }.action,
        )
        val historyItem = hcItems.first { it.id == "health.history" }
        assertFalse(historyItem.requiredForSelectedConfig)

        // Overview OS readiness ignores optional history permission when all required permissions are granted.
        val healthGrant =
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.HEALTH,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = false,
                createdAtWallMs = baseWallMs,
            )
        assertNull(
            summarizeCapabilityOsReadiness(
                capability = MobileCapability.HEALTH,
                grant = healthGrant,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        healthConnectAvailability = HealthConnectAvailability.Available,
                        healthConnectGrantedPermissions = stepsPerm,
                        healthConnectPermissionsLoaded = true,
                    ),
            ),
        )
        assertNotNull(
            summarizeCapabilityOsReadiness(
                capability = MobileCapability.HEALTH,
                grant = healthGrant.copy(allowBackground = true),
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        healthConnectAvailability = HealthConnectAvailability.Available,
                        healthConnectGrantedPermissions = stepsPerm,
                        healthConnectPermissionsLoaded = true,
                    ),
            ),
        )
    }

    @Test
    fun updateGrantNarrowingCancelsNonAutonomousHandleImmediatelyWhileExpansionPreservesConfirmedHandle() {
        val (store, coordinator, _) = newFixture()
        val grant = store.upsert(fullCalendarGrant(calendarIds = setOf("work", "personal")))
        val cancelled = AtomicInteger(0)
        val personalReq =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.DELETE,
                actionName = "calendar.delete",
                requestId = "narrow-manual-1",
                nowWallMs = baseWallMs,
                requestedCalendarIds = setOf("personal"),
            )
        val manualHandle =
            requireNotNull(
                coordinator.begin(
                    personalReq,
                    grant,
                    autonomous = false,
                    scopeSummary = "手动确认删除日程",
                    onCancel = { cancelled.incrementAndGet() },
                ),
            )
        val narrowed = grant.copy(dataScope = grant.dataScope.copy(calendarIds = setOf("work")))
        val (_, cancelCount) = coordinator.updateGrant(narrowed, baseWallMs + 100L)
        assertEquals(1, cancelCount)
        assertEquals(1, cancelled.get())
        assertFalse(coordinator.isHandleValid(manualHandle, baseWallMs + 100L))

        val askGrant =
            store.upsert(
                fullCalendarGrant(
                    calendarIds = setOf("work"),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                ),
            )
        val workCancelled = AtomicInteger(0)
        val workReq =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.UPDATE,
                actionName = "calendar.update",
                requestId = "expand-manual-2",
                nowWallMs = baseWallMs + 150L,
                requestedCalendarIds = setOf("work"),
            )
        val confirmedHandle =
            requireNotNull(
                coordinator.begin(
                    workReq,
                    askGrant,
                    autonomous = false,
                    scopeSummary = "已确认更新工作日程",
                    onCancel = { workCancelled.incrementAndGet() },
                ),
            )
        val expanded = askGrant.copy(dataScope = askGrant.dataScope.copy(calendarIds = setOf("work", "personal")))
        val (_, expandCancelCount) = coordinator.updateGrant(expanded, baseWallMs + 200L)
        assertEquals(0, expandCancelCount)
        assertEquals(0, workCancelled.get())
        assertEquals(confirmedHandle.grantId, expanded.grantId)
    }
}
