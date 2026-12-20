package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SelectedImagesTest {
    private val image = ComposerAttachment("image", "photo.png", "image/png", 3)
    private val other = image.copy(id = "other", name = "second.png")
    private val note = image.copy(id = "doc", mime = "text/plain", name = "note.txt")
    private fun selection(to: ImageDestination) = SelectedImages(to, "帮我看看", listOf(image))

    @Test fun dispatchesOnlyTheSelectedItemsThroughTheBoundControlHandle() = runBlocking {
        for (target in ImageDestination.entries) {
            val f = AuthoritySocketFixture { _, _ ->
                if (target.slash) JSONObject().put("type", "exec").put("attachments_used", true)
                else JSONObject().put("task_id", "task")
            }
            f.extraCapabilities = listOf(SLASH_MEDIA_CAPABILITY)
            val connection = f.attach(receivePrompts = false, control = true)
            try {
                val selected = selection(target)
                assertTrue(selected.belongsTo(listOf(other, note, image)))
                var prepared = false
                val reply = connection.sendSelectedImages(f.owner, "a", selected,
                    read = { assertEquals(image, it); byteArrayOf(1, 2, 3) }, allowed = { true },
                    prepare = { prepared = true }, beforeSend = { assertTrue(prepared) })
                assertEquals(true, selected.acknowledged(reply))
                assertEquals(listOf("session.resume", "runtime.describe", "image.attach_bytes", target.method), f.methods)
                val params = f.frames.last().getJSONObject("params")
                assertEquals("a", params.getString("session_id"))
                assertEquals("default", params.getString("profile"))
                assertEquals(1, params.getJSONArray("attachments").length())
                if (target.slash) assertEquals(target.command(selected.text), params.getString("command"))
                else assertEquals(selected.text, params.getString("text"))
            } finally {
                connection.close()
            }
        }
    }

    @Test fun missingCapabilityRevocationOrWrongOwnerCannotSubmit() = runBlocking {
        val f = AuthoritySocketFixture()
        val connection = f.attach(receivePrompts = false, control = true)
        suspend fun attempt(to: ImageDestination, owner: NativeUploadOwner = f.owner) = runCatching {
            var allowed = true
            connection.sendSelectedImages(owner, "a", selection(to), { byteArrayOf(1, 2, 3) }, { allowed },
                { allowed = false }, { fail("revoked") })
        }
        assertTrue(attempt(ImageDestination.Review).isFailure)
        assertEquals(listOf("session.resume", "runtime.describe"), f.methods)
        assertTrue(attempt(ImageDestination.Question, f.owner.copy(accountKey = "elsewhere")).isFailure)
        assertTrue(attempt(ImageDestination.Background).isFailure)
        assertFalse(f.methods.any { it.startsWith("prompt.") || it == "slash.exec" })
        connection.close()
    }

    @Test fun invalidReceiptOrIntentCannotConsumeAnything() {
        val review = selection(ImageDestination.Review)
        val question = selection(ImageDestination.Question)
        assertNull(review.acknowledged(JSONObject().put("task_id", "x")))
        assertNull(review.acknowledged(JSONObject().put("type", "send").put("attachments_used", true)))
        assertEquals(false, review.acknowledged(JSONObject().put("attachments_used", false)))
        assertNull(question.acknowledged(JSONObject().put("attachments_used", true)))
        assertFalse(review.copy(chosen = listOf(image, image)).belongsTo(listOf(image)))
        assertFalse(review.copy(chosen = listOf(note)).belongsTo(listOf(note)))
        assertFalse(review.belongsTo(listOf(other)))
        assertFalse(review.copy(text = "超".repeat(4001)).belongsTo(listOf(image)))
        assertEquals(ImageDestination.Question, ImageDestination.parse("/btw 你好"))
        assertEquals(ImageDestination.Background, ImageDestination.parse("/bg 你好"))
        assertNull(ImageDestination.parse("/review_other 你好"))
        val draft = SideImageDraft(null, "/review 原文", listOf(image, other, note), ImageDestination.Review)
        val stored = draft.remember(review)
        assertEquals(review, draft.restore(stored))
        assertNull(draft.copy(input = "新草稿").restore(stored))
        assertNull(draft.copy(files = listOf(other)).restore(stored))
        assertNull(draft.copy(initial = ImageDestination.Question).restore(stored))
    }

    @Test fun rawSideMediaAndUnrelatedSlashesAreRejected() = runBlocking {
        val f = AuthoritySocketFixture()
        val connection = f.attach()
        val files = JSONArray().put(JSONObject().put("path", "/cache/staged.png").put("mime", "image/png"))
        val raw = JSONObject().put("session_id", "a").put("attachments", files)
        for (target in ImageDestination.entries) {
            assertTrue(runCatching { connection.call(target.method, raw) }.isFailure)
        }
        for (bad in listOf("/goal do", "/reviewed do", "/review", "/shell do", "/review  do")) {
            assertFalse(chatCallAllowed(NativeChatContract.SessionAuthority, "slash.exec", raw.put("command", bad)))
        }
        assertFalse(chatCallAllowed(NativeChatContract.PlainDesktop, "slash.exec", raw.put("command", "/review ok")))
        assertEquals(listOf("session.resume"), f.methods)
        connection.close()
    }
}
