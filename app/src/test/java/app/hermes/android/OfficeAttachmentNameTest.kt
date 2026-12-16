package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficeAttachmentNameTest {
    @Test
    fun officeUploadsKeepTheQuestionFirstAndRestoreFileChipsAfterReopening() {
        val names = listOf("本月清单.xlsx", "对照.docx")
        val refs = names.map { "@file:.hermes/attachments/" + localOfficeUploadName(it) }
        val upload = NativeUploadState("s", refs.mapIndexed { i, ref -> NativeUploadReceipt(i.toString(), ref) })
        val submission = NativeCheckpoint(uploads = upload, phonePrompt = "<mobile/>")
            .submitParams("s", "比较两份文件\n\n保留金额", "turn", false)
        val body = submission.getString("text")
        assertEquals("比较两份文件", body.lineSequence().first())
        assertEquals("<mobile/>\n\n$body", submission.getString("api_text"))
        assertTrue(body.endsWith(refs.joinToString("\n")))
        val expanded = body + "\n\n--- Attached Context ---\n\n" + refs.first() + " (binary)"
        val rows = JSONArray().put(JSONObject().put("role", "user").put("content", expanded))
        val restored = readHistoryRows(rows).single()
        assertEquals(names, restored.attachmentNames)
        assertEquals("比较两份文件\n\n保留金额", restored.content)
        assertEquals("比较两份文件", nativeOpeningTitle(body))
    }

    @Test
    fun generatedFileLabelsNeverBecomeTitlesOrHideLiteralReferences() {
        val file = "@file:.hermes/attachments/" + localOfficeUploadName("预算.xlsx")
        val title = file.take(48) + "…"
        val entry = JSONObject().put("profile", "default").put("id", "first").put("title", title)
            .put("preview", file.take(60) + "...").put("source", "cli").put("message_count", 1)
            .put("started_at", 1L).directorySession("default", includeExternalSources = true)
        assertEquals("文档", entry?.title)
        assertEquals("预算.xlsx", nativeOpeningTitle(file))
        assertEquals("整理预算", nativeOpeningTitle("$file\n\n整理预算"))
        val literal = "这是一段示例\n\n@file:demo.txt"
        assertEquals(literal, officeUploadCaption(literal))
        val remote = NativeUploadState("s", listOf(NativeUploadReceipt("a", "@file:demo.txt")))
        assertEquals("@file:demo.txt\n\n问题", NativeCheckpoint(uploads = remote)
            .submitParams("s", "问题", "turn", false).getString("text"))
    }

    @Test
    fun onlyOfficeUploadsReceiveUnpredictableReferences() {
        val first = localOfficeUploadName("本月清单.xlsx")
        val second = localOfficeUploadName("本月清单.xlsx")
        assertNotEquals(first, second)
        assertTrue(first.matches(Regex("mobile_[0-9a-f]{32}_本月清单[.]xlsx")))
        assertEquals("本月清单.xlsx", officeAttachmentLabel(first))
        assertEquals("file.pdf", localOfficeUploadName("file.pdf"))
        val token = "@file:.hermes/attachments/$first"
        assertEquals("本月清单.xlsx", officeAttachmentLabel(token))
        assertEquals("请汇总", officeUploadCaption("$token\n\n请汇总"))
        assertEquals("", officeUploadCaption(token))
        assertEquals("原文\n$token", officeUploadCaption("原文\n$token"))
    }
}
