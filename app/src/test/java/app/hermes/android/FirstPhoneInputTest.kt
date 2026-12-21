package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

class FirstPhoneInputTest {
    private val settings = PhonePrompts("首轮自定义", "每轮", mobileReading = true, language = true)
    private val source =
        PhoneContextSnapshot(ZonedDateTime.parse("2026-01-01T12:00:00Z"), language = "简体中文")
    private val first = previewPhonePrompt(settings, true, source)
    private val ordinary = previewPhonePrompt(settings, false, source)
    private val attempt = NativeCheckpoint(phonePrompt = first.text)

    private fun idle() =
        JSONObject()
            .put("session_id", "a")
            .put("replay_epoch", "epoch")
            .put("last_sequence", 4L)
            .put("subscription_id", "sub")
            .put("pending", JSONArray())
            .put("messages", JSONArray())
            .put("message_count", 0)
            .put("running", false)

    private fun attach(snapshot: JSONObject = idle()) = NativeAttachment("a", "a", snapshot)

    private fun bind(
        previous: FirstPhoneInput? = null,
        key: String = "one",
        snapshot: JSONObject = idle(),
        checkpoint: NativeCheckpoint = attempt,
        created: Boolean = true,
    ) = checkpoint.bindPhoneInput(
        "synthetic",
        "default",
        attach(snapshot),
        key,
        created,
        previous,
        ordinary,
    )

    @Test fun coldRetryRegeneratesTheFirstPreviewAndOnlyAnExactAdmissionRetiresIt() {
        val pending = bind().pending!!
        val text = pending.encode().toString()
        assertFalse(text.contains("synthetic"))
        assertFalse(text.contains("首轮"))
        val restored = FirstPhoneInput.decode(JSONObject(text))!!
        assertTrue(restored.belongsTo("synthetic", "default", "a"))
        assertFalse(restored.belongsTo("synthetic", "other", "a"))
        assertFalse(restored.belongsTo("synthetic", "default", "b"))
        assertFalse(restored.belongsTo("another", "default", "a"))
        val changed = previewPhonePrompt(settings.copy(firstTurn = "新首轮"), true, source)
        val second =
            bind(
                restored,
                "two",
                checkpoint = NativeCheckpoint(phonePrompt = changed.text),
                created = false,
            )
        val request = second.checkpoint.submitParams("a", "换图", "two", false)
        assertEquals(changed.text + "\n\n换图", request.getString("api_text"))
        assertEquals("换图", request.getString("text"))
        val marker = second.pending!!
        assertEquals("one", marker.original)
        assertEquals("two", marker.attempt)
        val uncertain = second.checkpoint.copy(maybeAccepted = true)
        val accepted = uncertain.copy(admissionId = "server-id")
        assertEquals(marker, marker.afterCheckpoint("two", uncertain))
        assertEquals(marker, marker.afterCheckpoint("one", accepted))
        assertNull(marker.afterCheckpoint("two", accepted))
        val next =
            bind(
                null,
                "three",
                checkpoint = NativeCheckpoint(phonePrompt = ordinary.text),
                created = false,
            )
        assertNull(next.pending)
        assertEquals(
            "每轮\n\n继续",
            next.checkpoint.submitParams("a", "继续", "three", false).getString("api_text"),
        )
    }

    @Test fun anotherDeviceOrPendingTaskSuppressesFirstContentAndUnknownSnapshotHolds() {
        val marker = bind().pending
        for (occupied in listOf(
            idle().put("running", true),
            idle().put("message_count", 1),
            idle().put("messages", JSONArray().put(JSONObject())),
            idle().put("pending", JSONArray().put(JSONObject())),
        )) {
            val next = bind(marker, "two", occupied, created = false)
            assertNull(next.pending)
            assertEquals(ordinary.text, next.checkpoint.phonePrompt)
            assertFalse(next.checkpoint.phonePrompt.contains("<mobile"))
        }
        for (snapshot in listOf(
            idle().put("messages_omitted", true),
            idle().apply {
                remove("pending")
            },
            idle().apply { remove("message_count") },
        )) {
            assertThrows(FirstPhoneInputChanged::class.java) {
                bind(marker, "two", snapshot, created = false)
            }
        }
        assertThrows(FirstPhoneInputChanged::class.java) {
            bind(marker!!.copy(scope = "different"), "two", created = false)
        }
    }

    @Test fun anotherDeviceTakingTheFirstTurnRetainsTheImageCaptionBoundary() {
        val image = ComposerAttachment("image", "pic.png", "image/png", 3)
        val receipt = NativeUploadReceipt(image.id, "/pic.png", image.mime)
        val prepared =
            NativeCheckpoint(
                phonePrompt = first.forMessage(true),
                attachments = listOf(image),
                uploads = NativeUploadState("a", listOf(receipt)),
            )
        val next = bind(snapshot = idle().put("message_count", 1), checkpoint = prepared).checkpoint
        val request = next.submitParams("a", "图文", "one", false)
        assertEquals("图文", request.getString("text"))
        assertEquals("<phone-context lines=\"1\">\n每轮\n</phone-context>\n\n图文", request.getString("api_text"))
        assertEquals("图文", imageCaption(request.getString("api_text")))
    }

    @Test fun aLostAcknowledgementNeverRewritesAnExistingCheckpoint() {
        val pending = bind().pending
        val uncertain =
            attempt.copy(
                maybeAccepted = true,
                locationUse = PhoneLocationPrecision.PRECISE,
            )
        val recovered =
            bind(
                pending,
                snapshot = idle().put("message_count", 3),
                checkpoint = uncertain,
                created = false,
            )
        assertSame(uncertain, recovered.checkpoint)
        assertEquals(pending, recovered.pending)
        assertFalse(settings.permitsSnapshot(uncertain.locationUse, coarse = false, fine = false))
    }

    @Test fun changedExecutionIsSeenAtTheSocketBeforeAnUploadCanSubmit() =
        runBlocking {
            val fixture = AuthoritySocketFixture().apply { resumeSnapshot = idle() }
            val c = fixture.attach()
            try {
                val empty = attach()
                assertTrue(c.allowsFirstInput(empty))
                fixture.event(
                    "session.info",
                    JSONObject().put("running", false).put("pending", JSONArray()),
                    seq = 5,
                )
                assertTrue(c.allowsFirstInput(empty))
                fixture.event("message.start", JSONObject(), seq = 6)
                assertFalse(c.allowsFirstInput(empty))
                fixture.event("message.complete", JSONObject(), seq = 7)
                assertFalse(c.allowsFirstInput(empty))
                assertFalse(c.allowsFirstInput(empty.copy(sessionId = "elsewhere")))
            } finally {
                c.close()
            }
        }

    @Test fun localAndRemoteSocketFramesCarryThePreviewOnlyOnTheIntendedTurn() =
        runBlocking {
            val model = PhonePrompts(firstEnabled = true, mobileReading = true)
            val preview = previewPhonePrompt(model, true, source)
            for (local in listOf(false, true)) {
                val fixture = AuthoritySocketFixture(onDevice = local).apply { resumeSnapshot = idle() }
                val connection = fixture.attach()
                try {
                    val first = NativeCheckpoint(phonePrompt = preview.forMessage(false))
                    connection.submitPrompt(first, null, "a", "我的原文", "one", false) {}
                    val ordinary = NativeCheckpoint(phonePrompt = previewPhonePrompt(model, false, source).forMessage(false))
                    connection.submitPrompt(ordinary, null, "a", "继续", "two", false) {}
                    val writes = fixture.frames.filter { it.getString("method") == "prompt.submit" }.map { it.getJSONObject("params") }
                    assertEquals(2, writes.size)
                    assertEquals("我的原文", writes[0].getString("text"))
                    assertEquals(preview.text + "\n\n我的原文", writes[0].getString("api_text"))
                    assertEquals("继续", writes[1].getString("text"))
                    assertFalse(writes[1].has("api_text"))
                } finally {
                    connection.close()
                }
            }
        }

    @Test fun aDroppedSubmitReplyDoesNotResendTheFirstPrompt() =
        runBlocking {
            val fixture =
                AuthoritySocketFixture().apply {
                    resumeSnapshot = idle()
                    dropReply =
                        "prompt.submit"
                }
            val c = fixture.attach()
            val planned = bind()
            var pending = planned.checkpoint
            val stream = NativeTurnStream(pending)
            try {
                val error =
                    runCatching {
                        stream.read(
                            c,
                            attach(),
                            LiveTurn(),
                            "首问",
                            "one",
                            false,
                            planned.checkpoint,
                            firstPhoneInput = planned.pending,
                        ) {
                            pending = it
                            true
                        }
                    }.exceptionOrNull()
                assertTrue(error is ApiException && error.maybeAccepted)
                assertTrue(pending.maybeAccepted)
                val writes = fixture.frames.filter { it.getString("method") == "prompt.submit" }
                val params = writes.single().getJSONObject("params")
                assertEquals(first.text + "\n\n首问", params.getString("api_text"))
                assertEquals("首问", params.getString("text"))
                assertEquals(planned.pending, planned.pending!!.afterCheckpoint("one", pending))
            } finally {
                c.close()
            }
        }

    @Test fun failedAttachmentCanBeChangedOnAManualFirstRetry() =
        runBlocking {
            val fixture =
                AuthoritySocketFixture().apply {
                    resumeSnapshot = idle()
                    dropReply =
                        "prompt.submit"
                }
            val c = fixture.attach()
            val image = ComposerAttachment("old", "old.png", "image/png", 3)
            try {
                val initial = bind(checkpoint = attempt.copy(attachments = listOf(image)))
                val error =
                    runCatching {
                        NativeTurnStream(initial.checkpoint).read(
                            c,
                            attach(),
                            LiveTurn(),
                            "图片",
                            "one",
                            false,
                            initial.checkpoint,
                            uploadOwner = fixture.owner,
                            firstPhoneInput = initial.pending,
                            readAttachment = { error("deleted") },
                        ) { true }
                    }.exceptionOrNull()
                assertTrue(error is NativeAttachmentInvalid)
                assertFalse("prompt.submit" in fixture.methods)
                val marker = FirstPhoneInput.decode(JSONObject(initial.pending!!.encode().toString()))
                val retry =
                    bind(
                        marker,
                        "two",
                        checkpoint = attempt.copy(attachments = listOf(image.copy(id = "new"))),
                        created = false,
                    )
                runCatching {
                    NativeTurnStream(retry.checkpoint).read(
                        c,
                        attach(),
                        LiveTurn(),
                        "图片",
                        "two",
                        false,
                        retry.checkpoint,
                        uploadOwner = fixture.owner,
                        firstPhoneInput = retry.pending,
                        readAttachment = {
                            assertEquals("new", it.id)
                            byteArrayOf(1, 2, 3)
                        },
                    ) { true }
                }
                val submitted =
                    fixture.frames
                        .single {
                            it.getString("method") == "prompt.submit"
                        }.getJSONObject("params")
                assertEquals(first.text + "\n\n图片", submitted.getString("api_text"))
                assertEquals(1, submitted.getJSONArray("attachments").length())
                assertEquals("two", submitted.getString("submission_id"))
            } finally {
                c.close()
            }
        }
}
