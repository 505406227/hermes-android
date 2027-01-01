package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * Compound reference-model + seeded fuzz tests and `TurnExecutionCoordinator` race checks.
 * Does NOT touch reserved `HermesSessionFuzzTest.kt`.
 */
class SessionContinuityFuzzTest {
    private val sharedSid = "sess-shared-1701"
    private val botA = SessionKey(ModelBotId.BOT_A, sharedSid)
    private val botB = SessionKey(ModelBotId.BOT_B, sharedSid)

    @Test
    fun scenario1_acceptThenDropPhotoRevokeRecreateNeverAutoResends() {
        val model = SessionContinuityReferenceModel()
        val ops =
            listOf(
                ContinuityOp.SetFault(TransportFault.ACCEPT_PERSIST_DROP_REPLY),
                ContinuityOp.Send(botA, "sub-1", "photo turn", withPhoto = true),
                ContinuityOp.SetOnline(false),
                ContinuityOp.RevokePhysical(botA),
                ContinuityOp.RecreateApp,
                ContinuityOp.SetOnline(true),
                ContinuityOp.ReconcileReceipt(botA),
                ContinuityOp.Send(botA, "sub-2", "blocked turn", withPhoto = false),
                ContinuityOp.RestorePhysical(botA),
                ContinuityOp.ReconcileReceipt(botA),
            )
        val violations = ops.flatMap(model::apply)
        assertTrue("Unexpected violations: $violations", violations.isEmpty())
        val ca = model.transport.counters(botA)
        assertEquals(1, ca.uploadRequests)
        assertEquals(1, ca.submitRequests)
        assertEquals(1, ca.serverAccepted)
        assertNotNull(model.checkpointOf(botA)?.admissionId)
    }

    @Test
    fun scenario2_uploadOnlyDropAndOfflineFaultNeverFalseFail() {
        val model = SessionContinuityReferenceModel()
        val ops =
            listOf(
                ContinuityOp.SetFault(TransportFault.DROP_BEFORE_ACCEPT),
                ContinuityOp.Send(botA, "sub-up", "photo upload only", withPhoto = true),
                ContinuityOp.SetOnline(false),
                ContinuityOp.RecreateApp,
                ContinuityOp.SetOnline(true),
                ContinuityOp.ReconcileReceipt(botA),
            )
        assertTrue(ops.flatMap(model::apply).isEmpty())
        val ca = model.transport.counters(botA)
        assertEquals(1, ca.uploadRequests)
        assertEquals(1, ca.submitRequests)
        assertEquals(0, ca.serverAccepted)
        assertTrue(model.checkpointOf(botA)?.maybeAccepted == true)
        assertEquals("photo upload only", model.draftOf(botA))

        // Offline send while DROP_BEFORE_ACCEPT is armed must NOT trigger a false violation (H2 regression).
        val offModel = SessionContinuityReferenceModel()
        assertTrue(offModel.apply(ContinuityOp.SetOnline(false)).isEmpty())
        assertTrue(offModel.apply(ContinuityOp.SetFault(TransportFault.DROP_BEFORE_ACCEPT)).isEmpty())
        assertTrue(offModel.apply(ContinuityOp.Send(botA, "sub-off", "offline draft", withPhoto = false)).isEmpty())
        assertEquals(0, offModel.transport.counters(botA).submitRequests)
    }

    @Test
    fun scenario3_dualBotSameSessionIdIsolationOnRevokeAndStop() {
        val model = SessionContinuityReferenceModel()
        assertTrue(model.apply(ContinuityOp.Send(botB, "sub-b1", "bot b turn", withPhoto = false)).isEmpty())
        assertTrue(model.apply(ContinuityOp.Send(botA, "sub-a1", "bot a turn", withPhoto = false)).isEmpty())
        assertTrue(model.apply(ContinuityOp.RevokePhysical(botA)).isEmpty())
        assertTrue(model.apply(ContinuityOp.Stop(botA)).isEmpty())

        val ca = model.transport.counters(botA)
        val cb = model.transport.counters(botB)
        assertTrue(model.transport.isDenied(botA))
        assertFalse(model.transport.isDenied(botB))
        assertEquals(1, cb.serverAccepted)
        assertEquals(0, cb.cancelRequests)
        assertEquals(1, cb.activeAdmissions.size)
        assertTrue(model.stoppedWork().any { it.startsWith("BOT_A:$sharedSid:") })
        assertTrue(model.stoppedWork().none { it.startsWith("BOT_B:") })
        assertEquals(0, ca.cancelRequests)
    }

    @Test
    fun scenario4_coordinatorPreflightLeaseExpectedTurnMismatchAndSingleSettlement() =
        runBlocking {
            val coord = TurnExecutionCoordinator()
            val session = SessionState(key = "k-1").also { it.sessionId = sharedSid }
            val turn1 = LiveTurn(createKey = "ck-1")

            // 1) Preflight lease blocks concurrent startNative and second attachJob.
            val lease1 = coord.tryAcquirePreflight(session)
            assertNotNull(lease1)
            assertNull(coord.tryAcquirePreflight(session))

            // 2) Promote lease to job1, then verify mismatched expectedTurn NEVER cancels job1 (H1 regression).
            val gate1 = CompletableDeferred<Unit>()
            val job1Current = CompletableDeferred<Boolean>()
            val job1 = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { gate1.await() }
            val handle1 =
                coord.attachJob(
                    session,
                    ExecutionKind.TURN,
                    job1,
                    turn = turn1,
                    lease = lease1,
                    onCompleted = { _, wasCurrent -> job1Current.complete(wasCurrent) },
                )
            assertNotNull(handle1)
            assertTrue(session.runJob === job1)

            val wrongTurn = LiveTurn(createKey = "wrong")
            val mismatch = coord.invalidateAndCancel(session, expectedTurn = wrongTurn)
            assertFalse(mismatch.cancelled)
            assertNull(mismatch.handle)
            assertNull(mismatch.cancelledJob)
            assertFalse("Mismatched expectedTurn cancelled active turn!", job1.isCancelled)
            assertTrue(session.runJob === job1)

            // Unstarted LAZY job attached in handle1 MUST block preflight and second attachJob (#1723).
            assertTrue(coord.hasActiveOwner(session))
            assertNull(coord.tryAcquirePreflight(session))
            val rivalLazy = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {}
            assertNull(coord.attachJob(session, ExecutionKind.DIRECTORY_OBSERVE, rivalLazy, turn = wrongTurn))
            rivalLazy.cancel()

            // 3) Matching expectedTurn invalidates and cancels job1 cleanly.
            val matchedCancel = coord.invalidateAndCancel(session, expectedTurn = turn1)
            assertTrue(matchedCancel.cancelled)
            assertSame(handle1, matchedCancel.handle)
            assertSame(job1, matchedCancel.cancelledJob)
            assertNull(session.runJob)
            assertTrue(job1.isCancelled)
            job1.join()
            assertFalse(job1Current.await())

            // 4) New turn attaches immediately; stale handle1 release must NOT clear job2 (INV_NO_STALE_RUNJOB_CLEAR).
            val gate2 = CompletableDeferred<Unit>()
            val job2Current = CompletableDeferred<Boolean>()
            val job2 = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { gate2.await() }
            val turn2 = LiveTurn(createKey = "ck-2")
            val handle2 =
                coord.attachJob(
                    session,
                    ExecutionKind.TURN,
                    job2,
                    turn = turn2,
                    onCompleted = { _, wasCurrent -> job2Current.complete(wasCurrent) },
                )
            assertNotNull(handle2)
            val rejectedJob = launch(start = CoroutineStart.LAZY) {}
            assertNull(coord.attachJob(session, ExecutionKind.TURN, rejectedJob, turn = wrongTurn))
            rejectedJob.cancel()
            assertTrue(session.runJob === job2)
            assertFalse(coord.release(checkNotNull(handle1), session))
            assertTrue(session.runJob === job2)
            assertTrue(coord.isCurrent(checkNotNull(handle2)))

            gate2.complete(Unit)
            job2.join()
            assertTrue(job2Current.await())
            assertNull(session.runJob)

            // 5) Untracked legacy job must NOT be cancelled when expectedTurn != null (H1 regression).
            val legacyJob = launch(start = CoroutineStart.LAZY) {}
            session.runJob = legacyJob
            assertTrue(coord.hasActiveOwner(session))
            assertNull(coord.tryAcquirePreflight(session))
            val legacyMismatch = coord.invalidateAndCancel(session, expectedTurn = wrongTurn)
            assertFalse(legacyMismatch.cancelled)
            assertNull(legacyMismatch.handle)
            assertNull(legacyMismatch.cancelledJob)
            assertFalse(legacyJob.isCancelled)
            val legacyCancel = coord.invalidateAndCancel(session, expectedTurn = null)
            assertTrue(legacyCancel.cancelled)
            assertNull(legacyCancel.handle)
            assertSame(legacyJob, legacyCancel.cancelledJob)
            assertTrue(legacyJob.isCancelled)
            assertNull(session.runJob)

            // 6) Single-settlement, releaseFinishClaim, and single-commit latches (INV_SINGLE_SETTLEMENT_PER_TURN).
            assertTrue(coord.claimFinish(turn1))
            assertFalse(coord.claimFinish(turn1))
            coord.releaseFinishClaim(turn1)
            assertTrue(coord.claimFinish(turn1))
            assertTrue(coord.claimCommit(turn1))
            assertFalse(coord.claimCommit(turn1))
        }

    @Test
    fun scenario5_seededFuzzAndShrinkerHoldAllInvariants() {
        val rng = Random(1701_2027L)
        repeat(200) { trace ->
            val model = SessionContinuityReferenceModel()
            val ops = mutableListOf<ContinuityOp>()
            repeat(18) { step ->
                val target = if (rng.nextBoolean()) botA else botB
                val op =
                    when (rng.nextInt(9)) {
                        0 -> ContinuityOp.SetOnline(rng.nextBoolean())
                        1 ->
                            ContinuityOp.SetFault(
                                when (rng.nextInt(3)) {
                                    0 -> TransportFault.NONE
                                    1 -> TransportFault.ACCEPT_PERSIST_DROP_REPLY
                                    else -> TransportFault.DROP_BEFORE_ACCEPT
                                },
                            )
                        2 -> ContinuityOp.Draft(target, "draft-$trace-$step")
                        3 -> ContinuityOp.Send(target, "sub-$trace-$step", "msg-$trace-$step", withPhoto = rng.nextBoolean())
                        4 -> ContinuityOp.Stop(target)
                        5 -> ContinuityOp.ReconcileReceipt(target)
                        6 -> ContinuityOp.RevokePhysical(target)
                        7 -> ContinuityOp.RestorePhysical(target)
                        else -> ContinuityOp.RecreateApp
                    }
                ops += op
                val found = model.apply(op)
                if (found.isNotEmpty()) {
                    val minimal =
                        SessionContinuityReferenceModel.shrink(ops, found.first().invariant) { seq ->
                            val fresh = SessionContinuityReferenceModel()
                            seq.flatMap(fresh::apply)
                        }
                    throw AssertionError("Trace $trace violated ${found.first()} minimal=$minimal")
                }
            }
        }
        val sample =
            listOf(
                ContinuityOp.Draft(botA, "noise-1"),
                ContinuityOp.Draft(botB, "noise-2"),
                ContinuityOp.SetFault(TransportFault.DROP_BEFORE_ACCEPT),
                ContinuityOp.Send(botA, "s1", "hello", withPhoto = true),
            )
        val shrunk =
            SessionContinuityReferenceModel.shrink(sample, ContinuityInvariantId.INV_UPLOAD_DISTINCT_FROM_ACCEPT) { seq ->
                if (seq.any { it is ContinuityOp.Send }) {
                    listOf(InvariantViolation(ContinuityInvariantId.INV_UPLOAD_DISTINCT_FROM_ACCEPT, "synthetic"))
                } else {
                    emptyList()
                }
            }
        assertEquals(1, shrunk.size)
        assertTrue(shrunk.single() is ContinuityOp.Send)
    }

    @Test
    fun scenario6_recreateAppPreservesTransportCallbacksAndChecks() {
        val model1 = SessionContinuityReferenceModel()
        val submitCb = checkNotNull(model1.transport.onBeforeSubmit)
        val cancelCb = checkNotNull(model1.transport.onBeforeCancel)
        assertTrue(model1.apply(ContinuityOp.RecreateApp).isEmpty())
        assertSame(submitCb, model1.transport.onBeforeSubmit)
        assertSame(cancelCb, model1.transport.onBeforeCancel)
        assertTrue(model1.apply(ContinuityOp.Send(botA, "sub-after-recreate", "hello", withPhoto = false)).isEmpty())
        assertNotNull(model1.checkpointOf(botA)?.admissionId)

        val model2 = SessionContinuityReferenceModel()
        val cancelCb2 = checkNotNull(model2.transport.onBeforeCancel)
        assertTrue(model2.apply(ContinuityOp.Send(botA, "sub-before-recreate", "msg", withPhoto = false)).isEmpty())
        assertTrue(model2.apply(ContinuityOp.RecreateApp).isEmpty())
        assertSame(cancelCb2, model2.transport.onBeforeCancel)
        assertTrue(model2.apply(ContinuityOp.Stop(botA)).isEmpty())
        assertEquals(1, model2.transport.counters(botA).cancelRequests)
        assertTrue(model2.stoppedWork().any { it.startsWith("BOT_A:$sharedSid:") })
    }

    @Test
    fun scenario7_botProfileStoreStaleRouteFailureBlockedByGrant() =
        runBlocking {
            var roster = NativeProfileDirectory("alpha", listOf("alpha", "beta"))
            val store =
                BotProfileStore(
                    client = BotProfileClient { _, _, _ -> error("Unexpected RPC") },
                    loadDirectory = { roster },
                    dispatcher = Dispatchers.Unconfined,
                )
            try {
                store.refreshDirectory()
                val grant0 = checkNotNull(store.avatarGrant("alpha"))
                assertTrue(store.canStartChat("alpha"))

                // Revoke then re-grant same Bot name -> grant increments.
                roster = NativeProfileDirectory("beta", listOf("beta"))
                store.refreshDirectory()
                assertNull(store.avatarGrant("alpha"))

                roster = NativeProfileDirectory("alpha", listOf("alpha", "beta"))
                store.refreshDirectory()
                val grant1 = checkNotNull(store.avatarGrant("alpha"))
                assertTrue("Expected incremented grant ($grant1 > $grant0)", grant1 > grant0)

                // Late route failures carrying old grant0 must NOT mark re-granted alpha unavailable.
                store.reportChatRouteFailure("alpha", ApiException("not found", httpCode = 404), expectedGrant = grant0)
                store.reportChatRouteFailure("alpha", ApiException("method not allowed", httpCode = 405), expectedGrant = grant0)
                store.reportChatRouteFailure(
                    "alpha",
                    NativeGatewayRpcException(code = 4064, reason = "profile_not_found"),
                    expectedGrant = grant0,
                )
                assertTrue(store.canStartChat("alpha"))
                assertFalse("alpha" in store.chatUnavailable)

                // Current failure with grant1 MUST still mark alpha unavailable until retryChat.
                store.reportChatRouteFailure(
                    "alpha",
                    NativeGatewayRpcException(code = 4064, reason = "profile_not_found"),
                    expectedGrant = grant1,
                )
                assertFalse(store.canStartChat("alpha"))
                assertTrue("alpha" in store.chatUnavailable)
                store.retryChat("alpha")
                assertTrue(store.canStartChat("alpha"))
            } finally {
                store.close()
            }
        }

    @Test
    fun scenario8_holdForAccessLossRevokesPreflightLeaseAndLazyJob() =
        runBlocking {
            val coord = TurnExecutionCoordinator()
            val session = SessionState(key = "k-access").also { it.sessionId = sharedSid }
            val lease = checkNotNull(coord.tryAcquirePreflight(session))
            assertTrue(coord.hasActiveOwner(session))
            val beforeRev = session.accessRevision

            session.holdForAccessLoss(coord)
            assertEquals(beforeRev + 1L, session.accessRevision)
            assertFalse(lease.isCurrent())
            assertFalse(coord.hasActiveOwner(session))
            val staleJob = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {}
            assertNull(coord.attachJob(session, ExecutionKind.TURN, staleJob, lease = lease))
            staleJob.cancel()

            val nextLease = checkNotNull(coord.tryAcquirePreflight(session))
            val lazyJob = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {}
            assertNotNull(coord.attachJob(session, ExecutionKind.TURN, lazyJob, lease = nextLease))
            session.holdForAccessLoss(coord)
            assertTrue(lazyJob.isCancelled)
            assertNull(session.runJob)
            assertFalse(coord.hasActiveOwner(session))
        }

    private data class DifferentialFailure(
        val signature: String,
        val detail: String,
    )

    private fun <T> shrinkToSameFailure(
        ops: List<T>,
        targetSignature: String,
        run: (List<T>) -> DifferentialFailure?,
    ): List<T> {
        var best = ops
        var idx = 0
        while (idx < best.size && best.size > 1) {
            val candidate = best.subList(0, idx) + best.subList(idx + 1, best.size)
            if (run(candidate)?.signature == targetSignature) {
                best = candidate
            } else {
                idx++
            }
        }
        return best
    }

    private sealed interface DiffOp {
        data class AcquirePreflight(
            val bot: String,
        ) : DiffOp

        data class AttachLazyJob(
            val bot: String,
        ) : DiffOp

        data class StartDirectoryObserve(
            val bot: String,
        ) : DiffOp

        data class CompleteStaleObserve(
            val bot: String,
        ) : DiffOp

        data class HoldAccessLoss(
            val bot: String,
        ) : DiffOp

        data class RevokeBot(
            val bot: String,
        ) : DiffOp

        data class RegrantBot(
            val bot: String,
        ) : DiffOp

        data class ReportRouteFailure(
            val bot: String,
            val useStaleGrant: Boolean,
            val statusCode: Int,
        ) : DiffOp

        data class RetryRoute(
            val bot: String,
        ) : DiffOp

        data class SetPending(
            val bot: String,
            val submissionId: String,
        ) : DiffOp

        data class EndTurn(
            val bot: String,
            val status: String,
        ) : DiffOp

        data class CommitTurn(
            val bot: String,
        ) : DiffOp

        data class StopWithMismatch(
            val bot: String,
        ) : DiffOp
    }

    private data class OracleBotState(
        var inRoster: Boolean = true,
        var grant: Long = 0L,
        var unavailable: Boolean = false,
        var hasOwner: Boolean = false,
        var isPreflight: Boolean = false,
        var leaseValid: Boolean = false,
        var hasLiveTurn: Boolean = false,
        var turnFinished: Boolean = false,
        var directoryOpening: Boolean = false,
        var activeObserveSeq: Long? = null,
        var pendingKey: String = "",
        var accessRev: Long = 0L,
    )

    private fun runDifferentialTrace(ops: List<DiffOp>): DifferentialFailure? =
        runBlocking {
            val bots = listOf("alpha", "beta")
            val activeRoster = linkedSetOf("alpha", "beta")
            val store =
                BotProfileStore(
                    client = BotProfileClient { _, _, _ -> error("Unexpected RPC") },
                    loadDirectory = {
                        NativeProfileDirectory(
                            activeRoster.firstOrNull().orEmpty(),
                            activeRoster.toList(),
                        )
                    },
                    dispatcher = Dispatchers.Unconfined,
                )
            val jobs = mutableMapOf<String, Job?>()
            val staleObserveCompletions = mutableMapOf<String, ArrayDeque<() -> Unit>>()
            val traceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                store.refreshDirectory()
                val coord = TurnExecutionCoordinator()
                val sessions =
                    bots.associateWith { name ->
                        SessionState(key = "diff-$name").also {
                            it.botProfile = name
                            it.sessionId = sharedSid
                        }
                    }
                val oracle = bots.associateWith { OracleBotState() }.toMutableMap()
                val leases = mutableMapOf<String, ExecutionLease?>()
                val turns = mutableMapOf<String, LiveTurn?>()
                val staleGrants = mutableMapOf("alpha" to 0L, "beta" to 0L)
                var nextObserveSeq = 0L
                var step = 0
                for (op in ops) {
                    step++
                    when (op) {
                        is DiffOp.AcquirePreflight -> {
                            val s = sessions.getValue(op.bot)
                            val o = oracle.getValue(op.bot)
                            val acquired = coord.tryAcquirePreflight(s)
                            val expectedAcquire = !o.hasOwner
                            if ((acquired != null) != expectedAcquire) {
                                return@runBlocking DifferentialFailure(
                                    "AcquirePreflight:${op.bot}",
                                    "step $step AcquirePreflight(${op.bot}) expected=$expectedAcquire got=${acquired != null}",
                                )
                            }
                            if (acquired != null) {
                                leases[op.bot] = acquired
                                o.hasOwner = true
                                o.isPreflight = true
                                o.leaseValid = true
                            }
                        }
                        is DiffOp.AttachLazyJob -> {
                            val s = sessions.getValue(op.bot)
                            val o = oracle.getValue(op.bot)
                            val lease = leases[op.bot]
                            val turn = LiveTurn(createKey = "ck-$step")
                            val job = traceScope.launch(start = CoroutineStart.LAZY) {}
                            val handle =
                                coord.attachJob(
                                    session = s,
                                    kind = ExecutionKind.TURN,
                                    job = job,
                                    turn = turn,
                                    lease = lease,
                                )
                            val canAttach = if (lease != null) o.isPreflight && o.leaseValid else !o.hasOwner
                            if ((handle != null) != canAttach) {
                                job.cancel()
                                return@runBlocking DifferentialFailure(
                                    "AttachLazyJob:${op.bot}",
                                    "step $step AttachLazyJob(${op.bot}) expected=$canAttach got=${handle != null}",
                                )
                            }
                            if (handle != null) {
                                s.live = turn
                                leases[op.bot] = null
                                jobs[op.bot] = job
                                turns[op.bot] = turn
                                o.hasOwner = true
                                o.isPreflight = false
                                o.leaseValid = false
                                o.hasLiveTurn = true
                            } else {
                                if (lease != null && !o.leaseValid) leases[op.bot] = null
                                job.cancel()
                            }
                        }
                        is DiffOp.StartDirectoryObserve -> {
                            val s = sessions.getValue(op.bot)
                            val o = oracle.getValue(op.bot)
                            val job = traceScope.launch(start = CoroutineStart.LAZY) {}
                            val callbackRan = AtomicBoolean(false)
                            val handle =
                                coord.attachJob(
                                    session = s,
                                    kind = ExecutionKind.DIRECTORY_OBSERVE,
                                    job = job,
                                    onCompleted = { _, wasCurrent ->
                                        callbackRan.set(true)
                                        if (wasCurrent) s.directoryOpening = false
                                    },
                                )
                            val expectedAttach = !o.hasOwner
                            if ((handle != null) != expectedAttach) {
                                job.cancel()
                                return@runBlocking DifferentialFailure(
                                    "StartDirectoryObserve:${op.bot}",
                                    "step $step StartDirectoryObserve(${op.bot}) expected=$expectedAttach got=${handle != null}",
                                )
                            }
                            if (handle != null) {
                                s.directoryOpening = true
                                jobs[op.bot] = job
                                val mySeq = ++nextObserveSeq
                                o.hasOwner = true
                                o.isPreflight = false
                                o.leaseValid = false
                                o.directoryOpening = true
                                o.activeObserveSeq = mySeq
                                staleObserveCompletions
                                    .getOrPut(op.bot) { ArrayDeque() }
                                    .addLast {
                                        if (!callbackRan.get()) {
                                            val expectedWasCurrent = o.activeObserveSeq == mySeq
                                            val realWasCurrent = coord.release(handle, s)
                                            if (realWasCurrent != expectedWasCurrent) {
                                                throw AssertionError(
                                                    "CompleteStaleObserve:${op.bot} seq=$mySeq " +
                                                        "expected=$expectedWasCurrent got=$realWasCurrent",
                                                )
                                            }
                                            if (expectedWasCurrent) {
                                                s.directoryOpening = false
                                                o.hasOwner = false
                                                o.directoryOpening = false
                                                o.activeObserveSeq = null
                                                job.cancel()
                                            }
                                        }
                                    }
                            } else {
                                job.cancel()
                            }
                        }
                        is DiffOp.CompleteStaleObserve -> {
                            val queue = staleObserveCompletions[op.bot]
                            val pending = if (queue != null && queue.isNotEmpty()) queue.removeFirst() else null
                            try {
                                pending?.invoke()
                            } catch (mismatch: AssertionError) {
                                return@runBlocking DifferentialFailure(
                                    "CompleteStaleObserve:${op.bot}",
                                    "step $step ${mismatch.message}",
                                )
                            }
                        }
                        is DiffOp.HoldAccessLoss -> {
                            val s = sessions.getValue(op.bot)
                            val o = oracle.getValue(op.bot)
                            s.holdForAccessLoss(coord)
                            // Retain invalidated lease intentionally so subsequent AttachLazyJob exercises stale-lease rejection.
                            jobs[op.bot] = null
                            turns[op.bot] = null
                            o.hasOwner = false
                            o.isPreflight = false
                            o.leaseValid = false
                            o.hasLiveTurn = false
                            o.turnFinished = false
                            o.directoryOpening = false
                            o.activeObserveSeq = null
                            o.accessRev++
                        }
                        is DiffOp.RevokeBot -> {
                            val o = oracle.getValue(op.bot)
                            val s = sessions.getValue(op.bot)
                            if (op.bot in activeRoster && activeRoster.size > 1) {
                                staleGrants[op.bot] = o.grant
                                activeRoster.remove(op.bot)
                                store.refreshDirectory()
                                clearRevokedProfileHistory(
                                    listOf(s),
                                    awaitingDirectoryCheck = false,
                                    coordinator = coord,
                                ) { canDisplayBotProfile(it, store.directory, store.directoryVerified, store.directoryDenied) }
                                jobs[op.bot] = null
                                turns[op.bot] = null
                                o.inRoster = false
                                o.grant++
                                o.unavailable = false
                                o.hasOwner = false
                                o.isPreflight = false
                                o.leaseValid = false
                                o.hasLiveTurn = false
                                o.turnFinished = false
                                o.directoryOpening = false
                                o.activeObserveSeq = null
                                o.accessRev++
                            }
                        }
                        is DiffOp.RegrantBot -> {
                            val o = oracle.getValue(op.bot)
                            if (op.bot !in activeRoster) {
                                activeRoster.add(op.bot)
                                store.refreshDirectory()
                                o.inRoster = true
                            }
                        }
                        is DiffOp.ReportRouteFailure -> {
                            val o = oracle.getValue(op.bot)
                            val expectedGrant = if (op.useStaleGrant) staleGrants.getValue(op.bot) else o.grant
                            val err =
                                if (op.statusCode == 4064) {
                                    NativeGatewayRpcException(4064, "profile_not_found")
                                } else {
                                    ApiException("err", httpCode = op.statusCode)
                                }
                            store.reportChatRouteFailure(op.bot, err, expectedGrant = expectedGrant)
                            val marksUnavailable = op.statusCode in setOf(404, 405, 4064)
                            if (o.inRoster && expectedGrant == o.grant && marksUnavailable) {
                                o.unavailable = true
                            }
                        }
                        is DiffOp.RetryRoute -> {
                            val o = oracle.getValue(op.bot)
                            store.retryChat(op.bot)
                            o.unavailable = false
                        }
                        is DiffOp.SetPending -> {
                            val s = sessions.getValue(op.bot)
                            val o = oracle.getValue(op.bot)
                            s.nativePending = NativeCheckpoint("0123456789abcdef0123456789abcdef", 1L, "", maybeAccepted = true)
                            s.lastCreateKey = op.submissionId
                            o.pendingKey = op.submissionId
                        }
                        is DiffOp.EndTurn -> {
                            val s = sessions.getValue(op.bot)
                            val o = oracle.getValue(op.bot)
                            val turn = turns[op.bot]
                            if (turn != null && !turn.finished) {
                                applyRunEnded(s, turn, op.status, "err", step.toLong())
                                o.pendingKey = ""
                                o.turnFinished = true
                            }
                        }
                        is DiffOp.CommitTurn -> {
                            val s = sessions.getValue(op.bot)
                            val o = oracle.getValue(op.bot)
                            val turn = turns[op.bot]
                            if (turn != null && turn.finished && o.hasLiveTurn && o.turnFinished) {
                                if (!coord.claimCommit(turn)) {
                                    return@runBlocking DifferentialFailure(
                                        "CommitTurn:${op.bot}:missed",
                                        "step $step CommitTurn(${op.bot}) rejected first commit for finished turn",
                                    )
                                }
                                if (coord.claimCommit(turn)) {
                                    return@runBlocking DifferentialFailure(
                                        "CommitTurn:${op.bot}:double",
                                        "step $step CommitTurn(${op.bot}) allowed duplicate commit",
                                    )
                                }
                                s.live = null
                                turns[op.bot] = null
                                o.hasLiveTurn = false
                                o.turnFinished = false
                            }
                        }
                        is DiffOp.StopWithMismatch -> {
                            val s = sessions.getValue(op.bot)
                            val wrongTurn = LiveTurn(createKey = "wrong-$step")
                            val outcome = coord.invalidateAndCancel(s, expectedTurn = wrongTurn)
                            if (outcome.cancelled) {
                                return@runBlocking DifferentialFailure(
                                    "StopWithMismatch:${op.bot}",
                                    "step $step StopWithMismatch(${op.bot}) unexpectedly cancelled owner",
                                )
                            }
                        }
                    }
                    // Assert full production-vs-oracle equivalence across BOTH Bots after every op!
                    for (name in bots) {
                        val s = sessions.getValue(name)
                        val o = oracle.getValue(name)
                        val realGrant = store.avatarGrant(name)
                        val expectedGrant = if (o.inRoster) o.grant else null
                        if (realGrant != expectedGrant) {
                            return@runBlocking DifferentialFailure(
                                "invariant:$name:grant",
                                "step $step bot=$name grant real=$realGrant expected=$expectedGrant",
                            )
                        }
                        val realCanStart = store.canStartChat(name)
                        val expectedCanStart = o.inRoster && !o.unavailable
                        if (realCanStart != expectedCanStart) {
                            return@runBlocking DifferentialFailure(
                                "invariant:$name:canStartChat",
                                "step $step bot=$name canStartChat real=$realCanStart expected=$expectedCanStart",
                            )
                        }
                        if (coord.hasActiveOwner(s) != o.hasOwner) {
                            return@runBlocking DifferentialFailure(
                                "invariant:$name:hasActiveOwner",
                                "step $step bot=$name hasActiveOwner real=${coord.hasActiveOwner(s)} expected=${o.hasOwner}",
                            )
                        }
                        if (s.directoryOpening != o.directoryOpening) {
                            return@runBlocking DifferentialFailure(
                                "invariant:$name:directoryOpening",
                                "step $step bot=$name directoryOpening real=${s.directoryOpening} expected=${o.directoryOpening}",
                            )
                        }
                        if (s.accessRevision != o.accessRev) {
                            return@runBlocking DifferentialFailure(
                                "invariant:$name:accessRevision",
                                "step $step bot=$name accessRevision real=${s.accessRevision} expected=${o.accessRev}",
                            )
                        }
                        if (s.lastCreateKey != o.pendingKey) {
                            return@runBlocking DifferentialFailure(
                                "invariant:$name:pendingKey",
                                "step $step bot=$name pendingKey real='${s.lastCreateKey}' expected='${o.pendingKey}'",
                            )
                        }
                        if ((s.live != null) != o.hasLiveTurn) {
                            return@runBlocking DifferentialFailure(
                                "invariant:$name:hasLiveTurn",
                                "step $step bot=$name hasLiveTurn real=${s.live != null} expected=${o.hasLiveTurn}",
                            )
                        }
                        if ((s.live?.finished == true) != o.turnFinished) {
                            val actualFinished = s.live?.finished == true
                            return@runBlocking DifferentialFailure(
                                "invariant:$name:turnFinished",
                                "step $step bot=$name turnFinished real=$actualFinished expected=${o.turnFinished}",
                            )
                        }
                    }
                }
                null
            } finally {
                jobs.values.forEach { it?.cancel() }
                traceScope.cancel()
                store.close()
            }
        }

    @Test
    fun scenario9_productionVsOracleDifferentialFuzz() {
        val rng = Random(1724_2027L)
        val bots = listOf("alpha", "beta")
        repeat(200) { trace ->
            val ops =
                List(20) { step ->
                    val b = bots[rng.nextInt(bots.size)]
                    when (rng.nextInt(13)) {
                        0 -> DiffOp.AcquirePreflight(b)
                        1 -> DiffOp.AttachLazyJob(b)
                        2 -> DiffOp.StartDirectoryObserve(b)
                        3 -> DiffOp.CompleteStaleObserve(b)
                        4 -> DiffOp.HoldAccessLoss(b)
                        5 -> DiffOp.RevokeBot(b)
                        6 -> DiffOp.RegrantBot(b)
                        7 ->
                            DiffOp.ReportRouteFailure(
                                b,
                                useStaleGrant = rng.nextBoolean(),
                                statusCode = listOf(404, 405, 4064, 403, 500)[rng.nextInt(5)],
                            )
                        8 -> DiffOp.RetryRoute(b)
                        9 -> DiffOp.SetPending(b, "sub-$trace-$step")
                        10 -> DiffOp.EndTurn(b, listOf("done", "cancelled", "failed")[rng.nextInt(3)])
                        11 -> DiffOp.CommitTurn(b)
                        else -> DiffOp.StopWithMismatch(b)
                    }
                }
            val failure = runDifferentialTrace(ops)
            if (failure != null) {
                val minimal = shrinkToSameFailure(ops, failure.signature, ::runDifferentialTrace)
                throw AssertionError(
                    "Differential fuzz trace $trace failed (${failure.signature}): ${failure.detail} minimal=$minimal",
                )
            }
        }
    }

    @Test
    fun scenario10_directoryObserveRevokeRegrantDelayedCompletionDoesNotBlockAOrTouchB() =
        runBlocking {
            withTimeout(15_000L) {
                val activeRoster = linkedSetOf("alpha", "beta")
                val store =
                    BotProfileStore(
                        client = BotProfileClient { _, _, _ -> error("Unexpected RPC") },
                        loadDirectory = {
                            NativeProfileDirectory(
                                activeRoster.firstOrNull().orEmpty(),
                                activeRoster.toList(),
                            )
                        },
                        dispatcher = Dispatchers.Unconfined,
                    )
                try {
                    store.refreshDirectory()
                    val coord = TurnExecutionCoordinator()
                    val sA =
                        SessionState(key = "obs-a").apply {
                            botProfile = "alpha"
                            sessionId = sharedSid
                        }
                    val sB =
                        SessionState(key = "turn-b").apply {
                            botProfile = "beta"
                            sessionId = sharedSid
                        }
                    val oldJobStarted = CompletableDeferred<Unit>()
                    val oldCleanupReached = CompletableDeferred<Unit>()
                    val releaseOldCallback = CompletableDeferred<Unit>()
                    val newJobStarted = CompletableDeferred<Unit>()
                    val allowNewFinish = CompletableDeferred<Unit>()
                    val oldObserveFinished = CompletableDeferred<Boolean>()
                    val newObserveFinished = CompletableDeferred<Boolean>()
                    try {
                        val oldJob =
                            launch(Dispatchers.Default) {
                                try {
                                    oldJobStarted.complete(Unit)
                                    CompletableDeferred<Unit>().await()
                                } finally {
                                    withContext(NonCancellable) {
                                        oldCleanupReached.complete(Unit)
                                        releaseOldCallback.await()
                                    }
                                }
                            }
                        oldJobStarted.await()
                        sA.directoryOpening = true
                        val oldHandle =
                            requireNotNull(
                                coord.attachJob(
                                    session = sA,
                                    kind = ExecutionKind.DIRECTORY_OBSERVE,
                                    job = oldJob,
                                    onCompleted = { _, wasCurrent ->
                                        if (wasCurrent) sA.directoryOpening = false
                                        oldObserveFinished.complete(wasCurrent)
                                    },
                                ),
                            )
                        val turnB = LiveTurn(createKey = "b-turn")
                        val jobB = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {}
                        sB.live = turnB
                        requireNotNull(coord.attachJob(sB, ExecutionKind.TURN, jobB, turn = turnB))
                        assertTrue(sA.directoryOpening)
                        assertTrue(coord.hasActiveOwner(sA))
                        assertTrue(coord.hasActiveOwner(sB))

                        // Revoke Bot A via production path: clears directoryOpening & owner synchronously; old job stays blocked in cleanup.
                        activeRoster.remove("alpha")
                        store.refreshDirectory()
                        clearRevokedProfileHistory(
                            listOf(sA, sB),
                            awaitingDirectoryCheck = false,
                            coordinator = coord,
                        ) { canDisplayBotProfile(it, store.directory, store.directoryVerified, store.directoryDenied) }
                        assertFalse(sA.directoryOpening)
                        assertFalse(coord.hasActiveOwner(sA))
                        assertTrue(oldHandle.invalidated)
                        oldCleanupReached.await()
                        assertFalse(oldObserveFinished.isCompleted)
                        assertTrue(coord.hasActiveOwner(sB))
                        assertSame(turnB, sB.live)

                        // Re-grant Bot A and start a NEW directory observe BEFORE the delayed old cleanup/callback completes.
                        activeRoster.add("alpha")
                        store.refreshDirectory()
                        val newJob =
                            launch(Dispatchers.Default) {
                                newJobStarted.complete(Unit)
                                allowNewFinish.await()
                            }
                        newJobStarted.await()
                        sA.directoryOpening = true
                        val newHandle =
                            requireNotNull(
                                coord.attachJob(
                                    session = sA,
                                    kind = ExecutionKind.DIRECTORY_OBSERVE,
                                    job = newJob,
                                    onCompleted = { _, wasCurrent ->
                                        if (wasCurrent) sA.directoryOpening = false
                                        newObserveFinished.complete(wasCurrent)
                                    },
                                ),
                            )

                        // Old callback still has not fired while new observe is active.
                        assertFalse(oldObserveFinished.isCompleted)
                        // Release delayed completion of old invalidated observe: must NOT clear A's new directoryOpening/owner or touch B.
                        releaseOldCallback.complete(Unit)
                        assertFalse(oldObserveFinished.await())
                        assertTrue(sA.directoryOpening)
                        assertTrue(coord.hasActiveOwner(sA))
                        assertTrue(coord.isCurrent(newHandle))
                        assertTrue(coord.hasActiveOwner(sB))
                        assertSame(turnB, sB.live)

                        // Let the new observe finish and release A on its own without affecting B.
                        allowNewFinish.complete(Unit)
                        assertTrue(newObserveFinished.await())
                        assertFalse(sA.directoryOpening)
                        assertFalse(coord.hasActiveOwner(sA))
                        assertTrue(coord.hasActiveOwner(sB))
                        assertSame(turnB, sB.live)
                        jobB.cancel()
                    } finally {
                        releaseOldCallback.complete(Unit)
                        allowNewFinish.complete(Unit)
                    }
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun scenario11_shrinkerPreservesExactFailureSignature() {
        val ops = listOf("setup", "triggerA", "noise", "triggerB")

        fun run(candidate: List<String>): DifferentialFailure? =
            when {
                "setup" in candidate && "triggerB" in candidate -> DifferentialFailure("sig:B", "target failure")
                "triggerA" in candidate -> DifferentialFailure("sig:A", "unrelated failure")
                else -> null
            }

        val minimal = shrinkToSameFailure(ops, "sig:B", ::run)
        assertEquals(listOf("setup", "triggerB"), minimal)
        assertEquals("sig:B", run(minimal)?.signature)
    }
}
