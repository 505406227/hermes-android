package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class DeliveryDefaultDirectoryTest {
    private val body = "report"
    private val windows = """C:\Dev\work\report.md"""

    private fun directory(
        path: String,
        changeable: Boolean = false,
    ) = JSONObject()
        .put("path", path)
        .put("can_change_path", changeable)
        .put("entries", JSONArray())
        .apply {
            if (!changeable) put("root", path).put("locked_root", path)
        }

    private fun download(
        directory: JSONObject,
        path: String = SAMPLE_FILE,
        statPath: String = path,
    ) = runBlocking {
        val result =
            JSONObject()
                .put("resolved_path", path)
                .put("files_modified", JSONArray().put(path))
                .put("bytes_written", body.encodeToByteArray().size)
                .put("verified", true)
                .toString()
        val tool = Part.Tool("call", "write_file", "completed", "", result, 1L, false, serverMessageId = 12L)
        val item = requireNotNull(ServerDelivery.from(tool)?.artifact("rose", "s1", "Budget", 1L))
        WorkspaceFixture().use { fixture ->
            fixture.message =
                ExpandedMessageResult.Loaded(
                    SessionMessage("tool", result, toolName = tool.name, toolCallId = tool.callId, serverId = tool.serverMessageId),
                )
            val stat = sampleStat(body, path = statPath)
            fixture.enqueue(directory.toString(), stat)
            fixture.add(
                MockResponse()
                    .setHeader("Content-Disposition", "attachment; filename=report.md")
                    .setHeader("Content-Type", "text/markdown")
                    .setBody(body),
            )
            fixture.enqueue(stat)
            val bytes = fixture.delivery.download(item) { true }
            assertEquals(body, bytes.decodeToString())
            val requests = fixture.requests()
            assertEquals(4, requests.size)
            assertEquals("/api/files?profile=rose", requests.first().path)
            for ((request, method) in requests.drop(1).zip(listOf("stat", "download", "stat"))) {
                val url = requireNotNull(request.requestUrl)
                assertEquals("/api/fs/$method", url.encodedPath)
                assertEquals("rose", url.queryParameter("profile"))
                assertEquals("s1", url.queryParameter("session_id"))
                assertEquals(path, url.queryParameter("path"))
            }
        }
    }

    @Test
    fun anExactManagedDirectoryAndAnExplicitlyUnlockedDefaultRemainUsable() {
        download(directory("/work"))
        download(directory("/work", changeable = true).put("root", JSONObject.NULL).put("locked_root", JSONObject.NULL))
        download(directory("""C:\Dev\work"""), windows)
    }

    @Test
    fun unixDirectoryWithTrailingSlashUsesTheSameFile() {
        download(directory("/work/"))
    }

    @Test
    fun windowsDirectoryWithTrailingSeparatorUsesTheSameFile() {
        download(directory("""C:\Dev\work\"""), windows)
    }

    @Test
    fun aChangeableDefaultCanOmitUnsetFields() {
        download(directory("/work", changeable = true))
    }

    @Test
    fun theDefaultCanAlsoBeReportedAsTheCurrentRootInAnUnlockedWorkspace() {
        download(directory("/work", changeable = true).put("root", "/work").put("locked_root", JSONObject.NULL))
    }

    @Test
    fun theWindowsDriveLetterInTheDefaultCanHaveDifferentCaseFromTheReceipt() {
        download(directory("""c:\Dev\work"""), windows)
    }

    @Test
    fun bothWindowsStatResponsesCanNormalizeTheDriveLetterWithoutChangingTheRequestedPath() {
        download(directory("""C:\Dev\work"""), windows, """c:\Dev\work\report.md""")
    }
}
