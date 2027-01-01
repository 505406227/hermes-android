package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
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
            assertNull(coord.invalidateAndCancel(session, expectedTurn = wrongTurn))
            assertFalse("Mismatched expectedTurn cancelled active turn!", job1.isCancelled)
            assertTrue(session.runJob === job1)

            // 3) Matching expectedTurn invalidates and cancels job1 cleanly.
            assertNotNull(coord.invalidateAndCancel(session, expectedTurn = turn1))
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
            assertNull(coord.invalidateAndCancel(session, expectedTurn = wrongTurn))
            assertFalse(legacyJob.isCancelled)
            assertNotNull(coord.invalidateAndCancel(session, expectedTurn = null))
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
}
