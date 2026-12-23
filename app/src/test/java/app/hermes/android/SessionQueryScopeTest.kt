package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SessionQueryScopeTest {
    @Test
    fun limitsByCodePointAndRejectsUnqualifiedSessionsOrWrongOwner() = runBlocking {
        assertTrue("😀".repeat(200).fitsRemoteSessionSearch())
        assertFalse("😀".repeat(201).fitsRemoteSessionSearch())
        withDashboardTestApi { server, api ->
            val client = api.sessionControl("local", GatewayCapabilityCache(), SessionWriteCoordinator())
            fun row(profile: String?, id: String, source: String) =
                JSONObject().put("profile", profile).put("session_id", id).put("source", source).put("title", "Test")
            val rows = JSONArray()
                .put(row("beta", "same", "cli"))
                .put(row("alpha", "same", "cli").put("archived", 1).put("lineage_root", "root"))
                .put(row("alpha", "file/other", "cli"))
                .put(row("alpha", "third", "telegram"))
                .put(row("alpha", "s4", "cli").put("id", "another"))
                .put(row(null, "missing", "cli"))
            fun enqueue() {
                server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                    .setBody(JSONObject().put("results", rows).toString()))
            }
            enqueue()
            val hit = client.searchSessions("alpha", "Test").single()
            assertEquals("same", hit.sessionId)
            assertEquals("root", hit.lineageRootId)
            assertTrue(hit.archived)
            assertEquals("alpha", server.takeRequest().requestUrl?.queryParameter("profile"))
            enqueue()
            val all = client.searchSessions("alpha", "Test", includeExternalSources = true)
            assertEquals(listOf("same", "third"), all.map { it.sessionId })
            try {
                client.searchSessions("alpha", "Test", guard = { throw CancellationException("changed") })
                fail("sent query after switching")
            } catch (_: CancellationException) {
                assertEquals(2, server.requestCount)
            }
        }
    }

    @Test
    fun drawerUsesExactLocalPositionAheadOfServerSnippetAndNeverMergesTwoBots() {
        val scoped = profileSessionKey("alpha", "same")
        val local = LocalSessionSearchHit(
            DirectorySession(scoped, setOf(scoped), "alpha", 100L, false), "line 9", 9,
        )
        val hits = listOf("alpha", "beta").map { RemoteSessionSearchHit("same", "same", it, it, "title", "cli") }
        var opened = ""
        val result = mergeSidebarSearchResults(
            emptyList(), listOf(local), hits, listOf("title"),
            onLocalHit = { opened = "local ${it.messageId}" }, onRemoteHit = { opened = it.profile },
        )
        assertEquals(2, result.size)
        result.single { !it.fromCloud }.item.onSelect()
        assertEquals("local 9", opened)
        result.single { it.fromCloud }.item.onSelect()
        assertEquals("beta", opened)
    }
}
