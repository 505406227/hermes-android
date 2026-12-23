package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ForeignSessionReaderTest {
    private val token = "a".repeat(64)

    @Test
    fun nativePageCarriesUnreadableCountAndCursorEvenIfNothingWasParsed() {
        val empty = JSONObject().put("sessions", JSONArray()).put("unreadable", 20).put("next_offset", 40)
        val page = projectForeignSessionList(empty, offset = 20, limit = 20)
        assertEquals(40, page.nextOffset)
        assertEquals(20, page.unreadable)
        for (next in listOf(0, 20, 41)) {
            try {
                projectForeignSessionList(empty.put("next_offset", next), offset = 20, limit = 20)
                fail("invalid next page")
            } catch (failure: ApiException) {
                assertEquals(502, failure.httpCode)
            }
        }
    }

    @Test
    fun importRequiresAnUnchangedSourceAtTheSameHandle() {
        val row =
            JSONObject()
                .put("source", "codex")
                .put("mtime", 101.8)
                .put("id", token)
                .put("turn_count", 3)
                .put("title", "Examples")
                .put("cwd", "/home/private/folder")
        val list = JSONObject().put("sessions", JSONArray().put(row)).put("host", "private-host")
        val page = projectForeignSessionList(list)
        val reviewed = page.items.single()
        assertTrue(page.retains(reviewed))
        assertFalse(reviewed.toString().contains("private"))
        assertFalse(page.retains(reviewed.copy(modifiedAt = 101.9)))
        assertFalse(page.retains(reviewed.copy(turnCount = 4)))
        assertFalse(page.retains(reviewed.copy(source = "claude")))
        assertFalse(page.retains(reviewed.copy(id = "b".repeat(64))))
    }

    @Test
    fun previewUsesTheActualExistingSessionIdAndHonorsBoundedText() {
        val row = JSONObject().put("role", "user").put("content", "a".repeat(5000))
        val data = JSONObject().put("messages", JSONArray().put(row)).put("total", 42).put("already_imported", "local-id")
        val result = projectForeignSessionPreview(data, token)
        assertEquals("local-id", result.existingSessionId)
        assertTrue(result.alreadyImported)
        assertTrue(result.truncated)
        assertEquals(
            5000,
            result.messages
                .single()
                .second.length,
        )
        for (bad in listOf("unexpected/id", true, "../id")) {
            try {
                projectForeignSessionPreview(data.put("already_imported", bad), token)
                fail("invalid local id")
            } catch (failure: ApiException) {
                assertEquals(502, failure.httpCode)
            }
        }
    }

    @Test
    fun nativeWriteReceiptNeedsBothFieldsAndCannotUseTheForeignHandleAsFallback() {
        val response = JSONObject().put("id", token).put("already_imported", false)
        assertTrue(projectForeignImport(response) is SessionMutationOutcome.UnknownOutcome)
        response.put("session_id", "saved-42")
        val imported = projectForeignImport(response) as SessionMutationOutcome.Applied
        assertTrue(imported.value.imported)
        assertFalse(imported.value.alreadyImported)
        response.put("already_imported", true)
        val existing = projectForeignImport(response) as SessionMutationOutcome.Applied
        assertTrue(existing.value.alreadyImported)
        assertFalse(existing.value.imported)
        response.put("ok", false)
        assertTrue(projectForeignImport(response) is SessionMutationOutcome.UnknownOutcome)
    }
}
