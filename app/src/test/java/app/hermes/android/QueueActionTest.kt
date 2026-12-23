package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueActionTest {
    private val row =
        ServerQueueRow(
            "admission",
            "original",
            "原消息",
            "queued",
            false,
            true,
            false,
            identity = QueueIdentity(phoneTextDigest("profile"), 18, 4, null, false),
        )
    private val queue = ServerQueue("s", "e", null, true, listOf(row), 4, 8, true)
    private val decision = QueueDecision(queue)

    private fun handle() =
        JSONObject()
            .put(
                "ref",
                JSONObject().put("session_id", "s").put("profile_id", "profile"),
            ).put("authority_epoch", 4)
            .put("instance_id", "real-instance")
            .put("revision", 1)
            .put("execution_generation", 8)
            .put("execution_state", "idle")

    @Test fun oneWriteRequiresCurrentReviewAndIndependentFreshRead() =
        runTest {
            val requests = mutableListOf<Pair<String, String>>()
            val reads = mutableListOf<Boolean>()
            var after: ServerQueue? = queue.copy(held = false)
            var first = queue
            var ack = handle()

            suspend fun submit() =
                decision.execute(
                    current = { true },
                    attach = { write, visit ->
                        reads += write
                        val read = if (write) first else after
                        if (read != null) {
                            visit(read) { method, params, guard ->
                                check(write)
                                guard()
                                requests += method to params.getString("session_id")
                                ack
                            }
                        }
                    },
                    onSnapshot = {},
                    onSubmitted = {},
                )
            assertTrue(submit() is TaskReceipt.Completed)
            assertEquals(listOf("prompt.resume_queue" to "s"), requests)
            assertEquals(listOf(true, false), reads)
            after = null
            assertTrue(submit() is TaskReceipt.Unconfirmed)
            after = queue
            assertTrue(submit() is TaskReceipt.Unconfirmed)
            after = queue.copy(held = false)
            ack = JSONObject()
            assertTrue(submit() is TaskReceipt.Unconfirmed)
            assertEquals(4, requests.size)
            for (changed in listOf(
                queue.copy(epoch = "new"),
                queue.copy(authorityEpoch = 8),
                queue.copy(generation = 9),
                queue.copy(sessionId = "other"),
                queue.copy(rows = listOf(row.copy(inputId = "new"))),
                queue.copy(held = false),
                queue.copy(rows = emptyList()),
            )) {
                first = changed
                assertTrue(submit() is TaskReceipt.Refused)
            }
            assertEquals(4, requests.size)
        }

    @Test fun revokedOrReissuedGrantBlocksSendAndLateSuccessWithoutReplay() =
        runTest {
            for (loss in listOf("attach", "send", "ack", "reread")) {
                var generation = 1
                var writes = 0
                val outcome =
                    runCatching {
                        decision.execute(
                            current = { generation == 1 },
                            attach = { write, visit ->
                                if (write && loss == "attach" || !write && loss == "reread") generation++
                                visit(if (write) queue else queue.copy(held = false)) { _, _, guard ->
                                    if (loss == "send") generation++
                                    guard()
                                    writes++
                                    if (loss == "ack") generation++
                                    handle()
                                }
                            },
                            onSnapshot = { check(generation == 1) },
                            onSubmitted = {},
                        )
                    }
                if (loss == "send") {
                    assertTrue(outcome.exceptionOrNull() is NativeTurnUnconfirmed)
                } else {
                    assertFalse(outcome.getOrThrow() is TaskReceipt.Completed)
                }
                assertEquals(if (loss in setOf("attach", "send")) 0 else 1, writes)
                generation++ // Authority restoration alone never renews the operation.
                assertEquals(if (loss in setOf("attach", "send")) 0 else 1, writes)
            }
        }

    @Test fun repeatedClickIsRejectedWhilePendingAndCancellationAlwaysReleasesTheGate() =
        runTest {
            val gate = TaskActionGate()
            val started = CompletableDeferred<Unit>()
            val reply = CompletableDeferred<TaskReceipt>()
            val pending =
                launch {
                    gate.run {
                        started.complete(Unit)
                        reply.await()
                    }
                }
            started.await()
            assertTrue(gate.busy)
            assertTrue(gate.run { error("duplicate") } is TaskReceipt.Refused)
            pending.cancelAndJoin()
            assertFalse(gate.busy)
        }
}
