package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplicitImagesTest {
    private val image = ComposerAttachment("photo", "test.png", "image/png", 3)
    private val files = listOf(image)

    @Test
    fun sendsOneExplicitImageOnlyToTheRunningGeneration() =
        runBlocking {
            val fixture =
                AuthoritySocketFixture { _, params ->
                    JSONObject()
                        .put(
                            "status",
                            "queued",
                        ).put("text", params.getString("text"))
                        .put("execution_generation", 4)
                }
            val connection = fixture.attach()
            try {
                val staged =
                    connection.stageExplicitImages(fixture.owner, "a", files, {
                        byteArrayOf(1, 2, 3)
                    }) { true }
                val receipt = connection.steerImages(fixture.owner, fixture.target, "", staged) {}
                assertEquals(SteerDelivery.Accepted, receipt.steerDelivery("a", 4, ""))
                assertEquals(SteerDelivery.Accepted, receipt.steerDelivery(fixture.target, ""))
                val conflicting = JSONObject(receipt.toString()).put("ref", JSONObject().put("session_id", "another"))
                assertEquals(SteerDelivery.Unknown, conflicting.steerDelivery(fixture.target, ""))
                assertEquals(
                    listOf("session.resume", "runtime.describe", "image.attach_bytes", "session.steer"),
                    fixture.methods,
                )
                val params = fixture.frames.last().getJSONObject("params")
                assertEquals("a", params.getString("session_id"))
                assertEquals("default", params.getString("profile"))
                assertEquals(4, params.getInt("execution_generation"))
                assertEquals(
                    "/cache/staged.png",
                    params.getJSONArray("attachments").getJSONObject(0).getString("path"),
                )
                assertFalse(params.has("submission_id"))
            } finally {
                connection.close()
            }
        }

    @Test
    fun anotherBotsImageReceiptKeepsTheFilesForReviewAfterRestart() =
        runBlocking {
            val fixture =
                AuthoritySocketFixture { _, params ->
                    JSONObject()
                        .put("status", "queued")
                        .put("text", params.getString("text"))
                        .put("execution_generation", 4)
                        .put("profile_name", "other")
                }
            val connection = fixture.attach()
            try {
                val staged = connection.stageExplicitImages(fixture.owner, "a", files, { byteArrayOf(1, 2, 3) }) { true }
                val receipt = connection.steerImages(fixture.owner, fixture.target, "", staged) {}
                val delivery = receipt.steerDelivery(fixture.target, "")
                assertEquals(SteerDelivery.Unknown, delivery)
                val item = QueuedPrompt("image-only", "", files)
                val pending = ComposerQueue(steering = SteeringPrompt(item, null))
                val saved = pending.settleSteer(delivery, "new draft")
                val restored = ComposerQueue.decode(saved.queue.encode())
                assertEquals("new draft", saved.draft)
                assertTrue(restored.paused)
                assertTrue(restored.awaitingReview)
                assertEquals(item.copy(uncertain = true), restored.entries.single())
                assertEquals(1, fixture.methods.count { it == "session.steer" })
                assertFalse("prompt.submit" in fixture.methods)
            } finally {
                connection.close()
            }
        }

    @Test
    fun lateUploadAndWrongOwnerCannotAttachToAnotherGenerationOrSession() =
        runBlocking {
            val f = AuthoritySocketFixture()
            val connection = f.attach()
            try {
                val staged =
                    connection.stageExplicitImages(f.owner, "a", files, {
                        byteArrayOf(1, 2, 3)
                    }) { true }
                assertTrue(
                    runCatching {
                        connection.steerImages(
                            f.owner.copy(accountKey = "b"),
                            f.target,
                            "text",
                            staged,
                        ) {
                        }
                    }.isFailure,
                )
                assertTrue(
                    runCatching {
                        connection.steerImages(
                            f.owner,
                            f.target.copy(sessionId = "b"),
                            "text",
                            staged,
                        ) {
                        }
                    }.isFailure,
                )
                assertTrue(
                    runCatching {
                        connection.call(
                            "session.steer",
                            staged.imageSteerParams(f.owner, f.target, "text"),
                        )
                    }.isFailure,
                )
                assertTrue(connection.ownsExecution(f.target))
                f.event("message.complete", JSONObject().put("status", "completed"))
                assertFalse(connection.ownsExecution(f.target))
                assertTrue(
                    runCatching {
                        connection.steerImages(f.owner, f.target, "text", staged) {}
                    }.isFailure,
                )
                assertFalse("session.steer" in f.methods)
                assertFalse("prompt.submit" in f.methods)
            } finally {
                connection.close()
            }
        }

    @Test
    fun blockedOrDamagedSelectionCannotUploadAndRestartRestoresOnce() =
        runBlocking {
            val f = AuthoritySocketFixture()
            val connection = f.attach()
            try {
                val invalid = listOf(image.copy(mime = "application/pdf"))
                assertTrue(
                    runCatching {
                        connection.stageExplicitImages(f.owner, "a", invalid, { ByteArray(3) }) { true }
                    }.isFailure,
                )
                assertTrue(
                    runCatching {
                        connection.stageExplicitImages(f.owner, "a", files, { ByteArray(3) }) { false }
                    }.isFailure,
                )
                assertEquals(listOf("session.resume"), f.methods)
                val transfer =
                    SteeringPrompt(QueuedPrompt("once", "caption", files), null, keptDraft = true)
                val queue = ComposerQueue.decode(ComposerQueue(steering = transfer).encode())
                assertEquals(transfer, queue.steering)
                val recovered = queue.settleSteer(SteerDelivery.Unknown, "caption")
                assertEquals("caption", recovered.draft)
                assertEquals(ComposerQueue(), recovered.queue)
                val inFlight =
                    ComposerQueue.decode(
                        ComposerQueue(steering = transfer.copy(keptDraft = false)).encode(),
                    )
                val uncertain = inFlight.settleSteer(SteerDelivery.Unknown, "new draft")
                assertEquals("new draft", uncertain.draft)
                assertTrue(uncertain.queue.paused)
                assertTrue(uncertain.queue.awaitingReview)
                assertEquals(
                    files,
                    uncertain.queue.entries
                        .single()
                        .attachments,
                )
                assertEquals(
                    ComposerAction.AttachmentsQueue,
                    runningAction(ComposerQueue(), true, true, true, RunningInput.Interject, false),
                )
                assertEquals(
                    ComposerAction.ImageChoice,
                    runningAction(ComposerQueue(), true, true, true, RunningInput.Interject, true),
                )
            } finally {
                connection.close()
            }
        }

    @Test
    fun droppedImageAttachReplyThenRevokeAndColdStartUploadsOnceAndPreservesSteerDraft() =
        runBlocking {
            val f = AuthoritySocketFixture().apply { dropReply = "image.attach_bytes" }
            val connection = f.attach()
            try {
                val err =
                    runCatching {
                        connection.stageExplicitImages(f.owner, "a", files, { byteArrayOf(1, 2, 3) }) { true }
                    }.exceptionOrNull()
                assertTrue(err is NativeSubmissionUnconfirmed)
                assertEquals(1, f.methods.count { it == "image.attach_bytes" })
                assertFalse("session.steer" in f.methods)
                assertFalse("prompt.submit" in f.methods)

                val revoked =
                    runCatching {
                        connection.stageExplicitImages(f.owner, "a", files, { byteArrayOf(1, 2, 3) }) { false }
                    }.exceptionOrNull()
                assertTrue(revoked is NativeAttachmentInvalid)
                assertEquals(1, f.methods.count { it == "runtime.describe" })
                assertEquals(1, f.methods.count { it == "image.attach_bytes" })

                val item = QueuedPrompt("steer-drop", "caption", files)
                val transfer = SteeringPrompt(item, null, keptDraft = true)
                val restored = ComposerQueue.decode(ComposerQueue(steering = transfer).encode())
                assertEquals(transfer, restored.steering)
                val settled = restored.settleSteer(SteerDelivery.Unknown, "caption")
                assertEquals("caption", settled.draft)
                assertEquals(ComposerQueue(), settled.queue)

                val inFlight =
                    ComposerQueue.decode(
                        ComposerQueue(steering = transfer.copy(keptDraft = false)).encode(),
                    )
                val uncertain = inFlight.settleSteer(SteerDelivery.Unknown, "next draft")
                assertEquals("next draft", uncertain.draft)
                assertTrue(uncertain.queue.paused)
                assertTrue(uncertain.queue.awaitingReview)
                assertEquals(
                    files,
                    uncertain.queue.entries
                        .single()
                        .attachments,
                )
            } finally {
                connection.close()
            }
        }
}
