package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SelectedImagesTest {
    private val header = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
    private val image = ComposerAttachment("image", "photo.png", "image/png", header.size.toLong())
    private val other = image.copy(id = "other", name = "second.png")
    private val note = image.copy(id = "doc", mime = "text/plain", name = "note.txt")

    private fun selection(to: SideDestination) = SelectedSideFiles(to, "帮我看看", listOf(image))

    @Test fun dispatchesOnlyTheSelectedItemsThroughTheBoundControlHandle() =
        runBlocking {
            for (target in SideDestination.entries) {
                val f =
                    AuthoritySocketFixture { _, _ ->
                        if (target.slash) {
                            JSONObject().put("type", "exec").put("output", "").put("attachments_used", true)
                        } else {
                            JSONObject().put("task_id", target.prefix.drop(1) + "_aa01bb")
                        }
                    }
                f.extraCapabilities = listOf(SLASH_MEDIA_CAPABILITY)
                val connection = f.attach(receivePrompts = false, control = true)
                try {
                    val selected = selection(target)
                    assertTrue(selected.belongsTo(listOf(other, note, image)))
                    var prepared = false
                    val reply =
                        connection.sendSideAttachments(
                            f.owner,
                            "a",
                            selected,
                            read = {
                                assertEquals(image, it)
                                header
                            },
                            allowed = { true },
                            prepare = { prepared = true },
                            beforeSend = { assertTrue(prepared) },
                        )
                    assertEquals(true, selected.acknowledged(reply))
                    assertEquals(
                        listOf(
                            "session.resume",
                            "runtime.describe",
                            "image.attach_bytes",
                            target.method,
                        ),
                        f.methods,
                    )
                    val params = f.frames.last().getJSONObject("params")
                    assertEquals("a", params.getString("session_id"))
                    assertEquals("default", params.getString("profile"))
                    assertEquals(1, params.getJSONArray("attachments").length())
                    if (target.slash) {
                        assertEquals(target.command(selected.text), params.getString("command"))
                    } else {
                        assertEquals(selected.text, params.getString("text"))
                    }
                } finally {
                    connection.close()
                }
            }
        }

    @Test fun missingCapabilityRevocationOrWrongOwnerCannotSubmit() =
        runBlocking {
            val f = AuthoritySocketFixture()
            val connection = f.attach(receivePrompts = false, control = true)

            suspend fun attempt(
                to: SideDestination,
                owner: NativeUploadOwner = f.owner,
            ) = runCatching {
                var allowed = true
                connection.sendSideAttachments(
                    owner,
                    "a",
                    selection(to),
                    { header },
                    { allowed },
                    { allowed = false },
                    { fail("revoked") },
                )
            }
            assertTrue(attempt(SideDestination.Review).isFailure)
            assertEquals(listOf("session.resume", "runtime.describe"), f.methods)
            assertTrue(
                attempt(SideDestination.Question, f.owner.copy(accountKey = "elsewhere")).isFailure,
            )
            assertTrue(attempt(SideDestination.Background).isFailure)
            assertFalse(f.methods.any { it.startsWith("prompt.") || it == "slash.exec" })
            connection.close()
        }

    @Test fun invalidReceiptOrIntentCannotConsumeAnything() {
        val review = selection(SideDestination.Review)
        val question = selection(SideDestination.Question)
        assertNull(review.acknowledged(JSONObject().put("task_id", "x")))
        assertNull(
            review.acknowledged(JSONObject().put("type", "send").put("attachments_used", true)),
        )
        assertNull(review.acknowledged(JSONObject().put("attachments_used", false)))
        assertEquals(
            false,
            review.acknowledged(
                JSONObject().put("type", "exec").put("output", "").put("attachments_used", false),
            ),
        )
        assertNull(question.acknowledged(JSONObject().put("attachments_used", true)))
        assertFalse(review.copy(chosen = listOf(image, image)).belongsTo(listOf(image)))
        assertTrue(review.copy(chosen = listOf(note)).belongsTo(listOf(note)))
        assertFalse(review.belongsTo(listOf(other)))
        assertFalse(review.copy(text = "超".repeat(4001)).belongsTo(listOf(image)))
        assertEquals(SideDestination.Question, SideDestination.parse("/btw 你好"))
        assertEquals(SideDestination.Background, SideDestination.parse("/bg 你好"))
        assertNull(SideDestination.parse("/review_other 你好"))
        val draft =
            SideAttachmentDraft(
                null,
                "/review 原文",
                listOf(image, other, note),
                SideDestination.Review,
            )
        val stored = draft.remember(review)
        assertEquals(review, draft.restore(stored))
        assertNull(draft.copy(input = "新草稿").restore(stored))
        assertNull(draft.copy(files = listOf(other)).restore(stored))
        assertNull(draft.copy(initial = SideDestination.Question).restore(stored))
    }

    @Test fun rawSideMediaAndUnrelatedSlashesAreRejected() =
        runBlocking {
            val f = AuthoritySocketFixture()
            val connection = f.attach()
            val files =
                JSONArray().put(
                    JSONObject().put("path", "/cache/staged.png").put("mime", "image/png"),
                )
            val raw = JSONObject().put("session_id", "a").put("attachments", files)
            for (target in SideDestination.entries) {
                assertTrue(runCatching { connection.call(target.method, raw) }.isFailure)
            }
            for (bad in listOf("/goal do", "/reviewed do", "/review", "/shell do", "/review  do")) {
                assertFalse(
                    chatCallAllowed(
                        NativeChatContract.SessionAuthority,
                        "slash.exec",
                        raw.put("command", bad),
                    ),
                )
            }
            assertFalse(
                chatCallAllowed(
                    NativeChatContract.PlainDesktop,
                    "slash.exec",
                    raw.put("command", "/review ok"),
                ),
            )
            assertEquals(listOf("session.resume"), f.methods)
            connection.close()
        }

    @Test fun droppedImageAttachReplyThenRevokePreservesSideDraftWithoutSubmitting() =
        runBlocking {
            for (target in SideDestination.entries) {
                val f = AuthoritySocketFixture().apply { dropReply = "image.attach_bytes" }
                f.extraCapabilities = listOf(SLASH_MEDIA_CAPABILITY)
                val connection = f.attach(receivePrompts = false, control = true)
                try {
                    val selected = selection(target)
                    val draft = SideAttachmentDraft(null, selected.text, selected.chosen, target, accessRevision = 0L)
                    val stored = draft.remember(selected)
                    var prepared = false
                    var sent = false
                    val err =
                        runCatching {
                            connection.sendSideAttachments(
                                f.owner,
                                "a",
                                selected,
                                read = { header },
                                allowed = { true },
                                prepare = { prepared = true },
                                beforeSend = { sent = true },
                            )
                        }.exceptionOrNull()
                    assertTrue(err is NativeSubmissionUnconfirmed)
                    assertEquals(1, f.methods.count { it == "image.attach_bytes" })
                    assertEquals(0, f.methods.count { it == target.method })
                    assertFalse(prepared)
                    assertFalse(sent)

                    val revokedErr =
                        runCatching {
                            connection.sendSideAttachments(
                                f.owner,
                                "a",
                                selected,
                                read = { header },
                                allowed = { false },
                                prepare = { prepared = true },
                                beforeSend = { sent = true },
                            )
                        }.exceptionOrNull()
                    assertTrue(revokedErr is NativeAttachmentInvalid)
                    assertEquals(1, f.methods.count { it == "runtime.describe" })
                    assertEquals(1, f.methods.count { it == "image.attach_bytes" })
                    assertEquals(0, f.methods.count { it == target.method })
                    assertFalse(prepared)
                    assertFalse(sent)

                    assertEquals(selected, draft.restore(stored))
                    assertNull(draft.copy(accessRevision = 1L).restore(stored))
                } finally {
                    connection.close()
                }
            }
        }
}
