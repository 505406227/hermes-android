package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeCommandReceiptTest {
    private fun exec() = JSONObject().put("type", "exec").put("output", "")

    private fun send() = JSONObject().put("type", "send").put("message", "继续").put("display", "/goal resume")

    @Test fun nativeCommandFramesKeepMalformedWritesUnconfirmedAndPreserveOldAndNewShapes() =
        runBlocking {
            var response = JSONObject()
            val fixture = AuthoritySocketFixture { _, _ -> response }
            val handle = fixture.attach(receivePrompts = false, control = true)
            val local = "https://127.0.0.1/".toHttpUrl()
            val http = OkHttpClient()
            val gateway = NativeGateway(local, http, accountIdentity = { fixture.owner.accountKey })
            val client =
                SessionControlClient(
                    local,
                    http,
                    gateway,
                    fixture.owner.accountKey,
                    GatewayCapabilityCache(),
                    SessionWriteCoordinator(),
                )
            val before = WorkflowReview("goal", "/goal resume", "epoch", "operation")
            var pending: String? = null
            var writes = 0

            suspend fun perform(receipt: JSONObject): SafeWorkflowDispatchResult {
                response = receipt
                pending = null
                return client.dispatchSafeWorkflowCommand(
                    handle,
                    "default",
                    "a",
                    before.name,
                    before.argument,
                    0L,
                ) {
                    pending = before.copy(attempted = true).encode()
                    writes++
                }
            }
            try {
                for (bad in listOf(
                    JSONObject(),
                    JSONObject()
                        .put(
                            "type",
                            "unknown",
                        ).put("output", "done"),
                    JSONObject().put("type", "exec"),
                    exec().put(
                        "ok",
                        false,
                    ),
                    exec().put("output", 33),
                    exec().put("message", "also send"),
                    exec().put("error", "denied"),
                    exec().put("session_id", "other"),
                    send().put(
                        "message",
                        " ",
                    ),
                    send().put(
                        "ok",
                        false,
                    ),
                    send().put("error", true),
                    send().put("output", ""),
                    send().put(
                        "goal_resume",
                        7,
                    ),
                    send().put("ref", JSONObject().put("session_id", "another")),
                    send().put("ref", JSONObject().put("accepted", false)),
                    send().put("ref", JSONObject().put("message", "other")),
                    send().put("ref", JSONObject().put("type", "exec")),
                    send().put("ref", JSONObject().put("replay_epoch", "other")),
                    exec().put("ref", JSONObject().put("outcome", "failed")),
                    exec().put("ref", JSONObject().put("delivered", false)),
                    exec().put("ref", JSONObject().put("ref", JSONObject().put("ok", false))),
                )) {
                    assertEquals(SafeWorkflowDispatchResult.Unconfirmed, perform(bad))
                    assertEquals(before.copy(attempted = true), WorkflowReview.decode(pending))
                    assertEquals(writes, fixture.methods.count { it == "command.dispatch" })
                }
                // The socket rejects foreign Bot frames before the command decoder can inspect them.
                val foreign =
                    runCatching {
                        perform(exec().put("profile", "other"))
                    }.exceptionOrNull()
                assertTrue(
                    foreign is ApiException &&
                        foreign.maybeAccepted &&
                        !foreign.definitelyDeclined(NativeWrite.Workflow),
                )
                assertEquals(before.copy(attempted = true), WorkflowReview.decode(pending))
                assertEquals(SafeWorkflowDispatchResult.OutputNotice(""), perform(exec()))
                assertEquals(
                    SafeWorkflowDispatchResult.SendTurn("继续", "/goal resume"),
                    perform(send()),
                )
                assertEquals(
                    SafeWorkflowDispatchResult.SendTurn("继续", "/goal resume", "original-token"),
                    perform(send().put("goal_resume", "original-token")),
                )
                response = JSONObject().put("ok", false).put("task_id", "btw_112233")
                val question =
                    runCatching {
                        client.submitBtw(
                            handle,
                            "default",
                            "a",
                            0L,
                            "test",
                            BtwCorrelator(),
                            timeoutMillis = 1L,
                        )
                    }.exceptionOrNull()
                assertTrue(question is ApiException && question.maybeAccepted)
                response = JSONObject().put("ok", false).put("task_id", "bg_112233")
                val background =
                    runCatching {
                        client.submitBackgroundPrompt(
                            handle,
                            "default",
                            "a",
                            0L,
                            "test",
                            BackgroundTaskCorrelator(),
                            timeoutMillis = 1L,
                        )
                    }.exceptionOrNull()
                assertTrue(background is ApiException && background.maybeAccepted)
                assertEquals(1, fixture.methods.count { it == "prompt.btw" })
                assertEquals(1, fixture.methods.count { it == "prompt.background" })
                fixture.errorFor = { JSONObject().put("code", -32602) }
                assertTrue(perform(JSONObject()) is SafeWorkflowDispatchResult.Rejected)
                assertEquals(writes, fixture.methods.count { it == "command.dispatch" })
            } finally {
                handle.close()
                http.connectionPool.evictAll()
                http.dispatcher.executorService.shutdownNow()
            }
        }

    @Test fun sideTaskAndAttachmentAcknowledgementsRequireConsistentFieldsAndOwner() {
        val owner = NativeUploadOwner("synthetic", "default")
        val snapshot =
            NativeAttachment(
                "a",
                "a",
                JSONObject().put("replay_epoch", "epoch").put("last_sequence", 1L),
            )
        for (target in SideDestination.entries) {
            val request = SelectedSideFiles(target, "message", emptyList())

            fun valid() =
                if (target.slash) {
                    exec().put("attachments_used", true)
                } else {
                    JSONObject().put("task_id", target.prefix.drop(1) + "_abcdef")
                }
            assertEquals(true, request.acknowledged(valid()))
            assertEquals(true, request.acknowledged(valid().put("ref", valid().put("success", true))))
            for (identity in listOf(
                JSONObject().put("replay_epoch", "other"),
                JSONObject().put("profile_name", "other"),
                JSONObject().put("bot_profile", "other"),
                JSONObject().put("profile_id", "other"),
            )) {
                val changed = valid().put("ref", identity)
                assertTrue(runCatching { changed.requireSideOwner("a", owner, "epoch") }.isFailure)
                assertNull(SideTaskReceipt.accepted(owner, snapshot, "a".repeat(32), request, changed))
            }
            for (bad in listOf(
                valid().put("ok", false),
                valid().put("error", true),
                valid().put("ok", "true"),
                valid().put("accepted", false),
                valid().put("outcome", "failed"),
                valid().put("ref", JSONObject().put("outcome", "denied")),
                valid().put("ref", JSONObject().put("status", "unknown")),
                valid().put("ref", JSONObject().put("delivered", false)),
                valid().put("ref", JSONObject().put("accepted", false)),
                valid().put("ref", JSONObject().put("accepted", "true")),
                valid().put("ref", JSONObject().put("task_id", "btw_000001")),
                valid().put("ref", JSONObject().put("type", "send")),
                valid().put("ref", JSONObject().put("attachments_used", false)),
                valid().put("ref", JSONObject().put("ref", JSONObject().put("accepted", false))),
            )) {
                assertNull(request.acknowledged(bad))
                assertNull(SideTaskReceipt.accepted(owner, snapshot, "a".repeat(32), request, bad))
            }
            if (target.slash) {
                assertNull(
                    request.acknowledged(
                        JSONObject().put("type", "exec").put("attachments_used", true),
                    ),
                )
                assertNull(request.acknowledged(valid().put("message", "do not submit")))
                assertEquals(false, request.acknowledged(valid().put("attachments_used", false)))
            } else {
                assertNull(request.acknowledged(valid().put("type", "exec")))
                assertNull(request.acknowledged(valid().put("task_id", "wrong_abcdef")))
                assertNotNull(
                    SideTaskReceipt.accepted(owner, snapshot, "a".repeat(32), request, valid()),
                )
                assertNull(
                    SideTaskReceipt.accepted(
                        owner,
                        snapshot,
                        "a".repeat(32),
                        request,
                        valid().put("profile", "other"),
                    ),
                )
            }
        }
    }

    @Test fun contradictoryImageUploadCannotBeUsedAsAConfirmedReceipt() =
        runBlocking {
            val file = ComposerAttachment("image", "image.png", "image/png", 4)
            val failed =
                runCatching {
                    NativeCheckpoint(attachments = listOf(file)).stageAttachments(
                        "a",
                        { _, _ ->
                            JSONObject()
                                .put("attached", true)
                                .put("mime", "image/png")
                                .put("path", "/cache/upload_testpic.png")
                                .put("ok", false)
                        },
                        { ByteArray(4) },
                        null,
                        { true },
                        allowUpload = { true },
                    )
                }
            assertTrue(failed.exceptionOrNull() is NativeSubmissionUnconfirmed)
        }
}
