package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class SessionLinkPreviewsTest {
    private val github = "https://github.com/alpha/reader/pull/9"
    private val linear = "https://linear.app/team_one/issue/RD-123"

    @Test
    fun acceptsOnlyExactOfficialTargetsWithoutForwardingQueryOrFragment() {
        assertEquals(github, safeExternalPreviewOpenUrl("$github/files?filter=abc#discussion"))
        assertEquals(linear, safeExternalPreviewOpenUrl("$linear/test-name?source=a"))
        for (bad in listOf(
            "https://github.com.example.org/alpha/reader/pull/9",
            "http://github.com/alpha/reader/pull/9",
            "https://guest@github.com/alpha/reader/pull/9",
            "https://github.com:8443/alpha/reader/pull/9",
            "https://github.com/alpha--beta/reader/pull/9",
            "https://github.com/alpha/%2e%2e/pull/9",
            "https://github.com/alpha/reader/pull/2147483648",
            "$github/other",
            "https://linear.app/team/issue/TOOLONGIDENTIFIER-9",
            "https://linear.app/team/issue/RD-0",
        )) {
            assertNull(bad, parseExternalPreviewUrl(bad))
        }
    }

    @Test
    fun authenticatedReadSendsOnlyThatResourceAndProfileAndRevalidatesAfterResponse() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.analyticsAndPreview("local", GatewayCapabilityCache())
                val ref = requireNotNull(parseExternalPreviewUrl("$github#private"))
                val pr =
                    JSONObject()
                        .put("owner", "Alpha")
                        .put("repo", "reader")
                        .put("number", 9)
                        .put("url", github)
                        .put("title", "Question")
                        .put("state", "open")

                fun enqueue(body: JSONObject) {
                    server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(body.toString()))
                }
                try {
                    client.fetchExternalPreview("alpha", ref) { throw CancellationException("revoked") }
                    fail("request after revocation")
                } catch (_: CancellationException) {
                    assertEquals(0, server.requestCount)
                }
                enqueue(pr)
                val result = client.fetchExternalPreview("alpha", ref) {}
                assertEquals(ref.cacheKey, result.cacheKey)
                assertEquals(github, result.url)
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("/api/git/github-pr?owner=alpha&repo=reader&number=9&profile=alpha", request.path)
                val issue =
                    JSONObject()
                        .put("workspace", "Team_one")
                        .put("identifier", "RD-123")
                        .put("title", "Read")
                        .put("url", "$linear/some-label")
                enqueue(issue)
                val untracked = requireNotNull(parseExternalPreviewUrl("$linear?tracking=private"))
                assertEquals(linear, client.fetchExternalPreview("beta", untracked) {}.url)
                assertEquals("/api/linear/issue?workspace=team_one&identifier=RD-123&profile=beta", server.takeRequest().path)
                enqueue(pr)
                try {
                    client.fetchExternalPreview("alpha", ref) {
                        if (server.requestCount == 3) throw CancellationException("switched")
                    }
                    fail("published response after switch")
                } catch (_: CancellationException) {
                    assertEquals(3, server.requestCount)
                }
                enqueue(pr.put("profile", "beta"))
                try {
                    client.fetchExternalPreview("alpha", ref) {}
                    fail("accepted another profile")
                } catch (failure: ApiException) {
                    assertEquals(502, failure.httpCode)
                }
            }
        }

    @Test
    fun rejectsMismatchedIdentitiesAndDoesNotInventOpenStatus() {
        val row = JSONObject().put("title", "Task").put("owner", "alpha").put("repo", "reader")

        fun read() = projectGitHubPrPreview(row, "alpha", "reader", 9, requireIdentity = true)
        assertNull(read())
        row.put("number", 9)
        assertFalse(read()?.state == "open")
        assertNotNull(read())
        row.put("url", github.replace("/9", "/10"))
        assertNull(read())
        row.put("url", github).put("owner", "other")
        assertNull(read())
        val issue = JSONObject().put("title", "Work").put("identifier", "RD-123").put("workspace", "other")
        assertNull(projectLinearIssuePreview(issue, "team_one", "RD-123"))
        issue.put("workspace", "team_one").put("url", "https://linear.app/team_one/issue/RD-99")
        assertNull(projectLinearIssuePreview(issue, "team_one", "RD-123"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sessionLinkPreviewsHidesStatesAfterSessionSwitchOrHistoryEpochChange() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                withDashboardTestApi { _, api ->
                    val state =
                        ChatState(
                            ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()),
                        ).apply { logged = true }
                    val first = state.trackSession("sid-1", "alpha")
                    val second = state.trackSession("sid-2", "alpha")
                    state.currentKey = first.key
                    val profiles =
                        BotProfileStore(
                            BotProfileClient { _, _, _ -> error("No profile requests") },
                            loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                            dispatcher = Dispatchers.Unconfined,
                        )
                    profiles.refreshDirectory()
                    val account = requireNotNull(api.taskAccountKey())
                    val sprint =
                        SprintWorkspaceController(
                            OfflineComposerFixture(),
                            api,
                            account,
                            state.appScope,
                            { state.authGeneration },
                            { state.logged },
                        )
                    val access = TaskAccess(api, state, profiles, sprint)
                    val target = requireNotNull(access.locate(first))
                    val client = api.analyticsAndPreview("local", GatewayCapabilityCache())
                    val previews = SessionLinkPreviews(api, client, state.appScope, target, access, state) {}
                    val ref = requireNotNull(parseExternalPreviewUrl(github))

                    previews.request(ref) { false }
                    assertEquals(emptyMap<String, LinkPreviewState>(), previews.states)

                    first.historyEpoch++
                    previews.request(ref) { true }
                    assertEquals(emptyMap<String, LinkPreviewState>(), previews.states)

                    state.currentKey = second.key
                    previews.request(ref) { true }
                    assertEquals(emptyMap<String, LinkPreviewState>(), previews.states)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
}
