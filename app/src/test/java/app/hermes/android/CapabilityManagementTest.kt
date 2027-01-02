package app.hermes.android

import kotlinx.coroutines.Job
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapabilityManagementTest {
    @Test
    fun skillsCrudHubCuratorAndWriteApprovalRoundTrip() =
        runTest {
            withDashboardTestApi { server, api ->
                val rpcCalls = mutableListOf<Pair<String, JSONObject>>()
                val client =
                    api.capabilities.management { _, method, params ->
                        rpcCalls.add(method to params)
                        JSONObject().put("ok", true).put("message", "reloaded")
                    }

                // 1. GET /api/skills
                server.enqueue(
                    jsonResponse(
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("name", "release-check")
                                    .put("category", "devops")
                                    .put("description", "Release verification steps")
                                    .put("enabled", true)
                                    .put("locked", true)
                                    .put("usage", 14)
                                    .put("provenance", "agent"),
                            ).toString(),
                    ),
                )
                val skills = client.listSkills("alpha")
                assertEquals(1, skills.size)
                assertEquals("release-check", skills[0].name)
                assertTrue(skills[0].locked)
                assertEquals(14, skills[0].usage)
                assertEquals("agent", skills[0].provenance)
                val reqList = server.takeRequest()
                assertEquals("GET", reqList.method)
                assertEquals("/api/skills?profile=alpha", reqList.path)

                // 2. GET /api/skills/content + PUT /api/skills/content + POST /api/skills
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("name", "release-check")
                            .put("content", "# Release Check\nVerify signatures.")
                            .put("path", "/home/user/.hermes/skills/devops/release-check/SKILL.md")
                            .toString(),
                    ),
                )
                val doc = client.getSkillContent("alpha", "release-check")
                assertEquals("# Release Check\nVerify signatures.", doc.content)
                assertFalse(doc.pathHint.contains("/home/user"))
                assertEquals("/api/skills/content?profile=alpha&name=release-check", server.takeRequest().path)

                server.enqueue(jsonResponse(JSONObject().put("success", true).put("name", "release-check").toString()))
                val edited = client.updateSkillContent("alpha", "release-check", "# Updated")
                assertTrue(edited.ok)
                val editReq = server.takeRequest()
                assertEquals("PUT", editReq.method)
                assertEquals("/api/skills/content?profile=alpha", editReq.path)
                val editBody = JSONObject(editReq.body.readUtf8())
                assertEquals("release-check", editBody.getString("name"))
                assertEquals("# Updated", editBody.getString("content"))
                assertEquals("alpha", editBody.getString("profile"))

                server.enqueue(jsonResponse(JSONObject().put("success", true).put("name", "deploy-notes").toString()))
                val created = client.createSkill("alpha", "deploy-notes", "# Deploy", category = "devops")
                assertTrue(created.ok)
                val createReq = server.takeRequest()
                assertEquals("POST", createReq.method)
                assertEquals("/api/skills?profile=alpha", createReq.path)
                val createBody = JSONObject(createReq.body.readUtf8())
                assertEquals("deploy-notes", createBody.getString("name"))
                assertEquals("devops", createBody.getString("category"))

                // 3. Toggle + Lock + Reload RPC + write_approval config
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("name", "release-check")
                            .put("enabled", false)
                            .toString(),
                    ),
                )
                val toggled = client.toggleSkill("alpha", "release-check", false)
                assertEquals(false, toggled.enabled)
                assertEquals("PUT", server.takeRequest().method)

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("name", "release-check")
                            .put("locked", false)
                            .toString(),
                    ),
                )
                val unlocked = client.lockSkill("alpha", "release-check", false)
                assertEquals(false, unlocked.locked)
                assertEquals("/api/skills/lock?profile=alpha", server.takeRequest().path)

                val reloaded = client.reloadSkills("alpha")
                assertTrue(reloaded.ok)
                assertEquals("skills.reload", rpcCalls.single().first)

                server.enqueue(jsonResponse(JSONObject().put("skills", JSONObject().put("write_approval", true)).toString()))
                assertTrue(client.getSkillsWriteApproval("alpha"))
                assertEquals("/api/config?profile=alpha", server.takeRequest().path)

                server.enqueue(jsonResponse(JSONObject().put("ok", true).toString()))
                assertTrue(client.setSkillsWriteApproval("alpha", true))
                val cfgReq = server.takeRequest()
                assertEquals("PUT", cfgReq.method)
                assertTrue(JSONObject(cfgReq.body.readUtf8()).getJSONObject("config").getJSONObject("skills").getBoolean("write_approval"))

                // 4. Skill Curator GET /api/curator, PUT /api/curator/paused, POST /api/curator/run
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("enabled", true)
                            .put("paused", false)
                            .put("interval_hours", 24)
                            .put("last_run_at", "2026-12-20T09:00:00Z")
                            .put("min_idle_hours", 4)
                            .put("stale_after_days", 14)
                            .put("archive_after_days", 30)
                            .toString(),
                    ),
                )
                val curator = client.getCuratorStatus("alpha")
                assertTrue(curator.enabled)
                assertFalse(curator.paused)
                assertEquals(24.0, curator.intervalHours)
                assertEquals("2026-12-20T09:00:00Z", curator.lastRunAt)
                assertEquals(4.0, curator.minIdleHours)
                assertEquals(14.0, curator.staleAfterDays)
                assertEquals(30.0, curator.archiveAfterDays)
                assertEquals("/api/curator?profile=alpha", server.takeRequest().path)

                server.enqueue(jsonResponse(JSONObject().put("ok", true).put("paused", true).toString()))
                assertTrue(client.setCuratorPaused("alpha", true))
                val pauseReq = server.takeRequest()
                assertEquals("PUT", pauseReq.method)
                assertEquals("/api/curator/paused?profile=alpha", pauseReq.path)
                assertTrue(JSONObject(pauseReq.body.readUtf8()).getBoolean("paused"))

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("pid", 9123)
                            .put("name", "curator-run")
                            .toString(),
                    ),
                )
                val runReceipt = client.runCuratorNow("alpha")
                assertTrue(runReceipt.ok)
                assertEquals(9123L, runReceipt.pid)
                assertEquals("curator-run", runReceipt.name)
                val runReq = server.takeRequest()
                assertEquals("POST", runReq.method)
                assertEquals("/api/curator/run?profile=alpha", runReq.path)

                // Slash command builders
                assertEquals("/skills pending", client.skillsPendingCommand())
                assertEquals("/skills approve 42", client.skillsApproveCommand("42"))
                assertEquals("/skills reject", client.skillsRejectCommand())
                assertEquals("/curator restore release-check", client.curatorRestoreCommand("release-check"))
            }
        }

    @Test
    fun remoteMcpCrudOAuthFlowAndToolFilter() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.management()

                // Credential redaction in toString()
                val secretInput =
                    McpServerCreateInput(
                        name = "docs",
                        url = "https://mcp.example.com/sse",
                        auth = McpAuthMode.HEADER,
                        bearerToken = "super-secret-bearer-token-999",
                    )
                assertFalse(secretInput.toString().contains("super-secret-bearer-token-999"))

                // GET /api/mcp/servers
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put(
                                "servers",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("name", "docs")
                                            .put("transport", "http")
                                            .put("url", "https://mcp.example.com/sse")
                                            .put("auth", "oauth")
                                            .put("enabled", true)
                                            .put("source", "config")
                                            .put("tools", JSONObject().put("exclude", JSONArray().put("delete_all"))),
                                    ).put(
                                        JSONObject()
                                            .put("name", "wiki-mcp")
                                            .put("transport", "stdio")
                                            .put("command", "uvx")
                                            .put("args", JSONArray().put("wiki-server"))
                                            .put("env", JSONObject().put("API_KEY", "sk-...redacted"))
                                            .put("enabled", true)
                                            .put("source", "plugin")
                                            .put("plugin", "memory-wiki"),
                                    ),
                            ).toString(),
                    ),
                )
                val servers = client.listMcpServers("default")
                assertEquals(2, servers.size)
                assertEquals(McpTransport.HTTP, servers[0].transport)
                assertEquals(McpAuthMode.OAUTH, servers[0].auth)
                assertEquals(listOf("delete_all"), servers[0].toolFilter.exclude)
                assertFalse(servers[0].isPluginOwned)
                assertTrue(servers[1].isPluginOwned)
                assertEquals("memory-wiki", servers[1].plugin)
                assertEquals("/api/mcp/servers?profile=default", server.takeRequest().path)

                // POST /api/mcp/servers
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("name", "docs")
                            .put("transport", "http")
                            .put("url", "https://mcp.example.com/sse")
                            .put("auth", "header")
                            .put("enabled", true)
                            .toString(),
                    ),
                )
                val added = client.addMcpServer("default", secretInput)
                assertEquals("docs", added.name)
                val addReq = server.takeRequest()
                assertEquals("POST", addReq.method)
                val addBody = JSONObject(addReq.body.readUtf8())
                assertEquals("header", addBody.getString("auth"))
                assertEquals("super-secret-bearer-token-999", addBody.getString("bearer_token"))

                // POST /api/mcp/servers/{name}/test
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put(
                                "tools",
                                JSONArray()
                                    .put(JSONObject().put("name", "search_docs").put("description", "Search documentation"))
                                    .put(JSONObject().put("name", "delete_all").put("description", "Dangerous")),
                            ).toString(),
                    ),
                )
                val tested = client.testMcpServer("default", "docs", refresh = true)
                assertTrue(tested.ok)
                assertEquals(2, tested.tools.size)
                assertEquals("search_docs", tested.tools[0].name)
                assertEquals("/api/mcp/servers/docs/test?profile=default&refresh=true", server.takeRequest().path)

                // OAuth flow start -> poll -> cancel
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("flow_id", "flow_abc123")
                            .put("server_name", "docs")
                            .put("status", "authorization_required")
                            .put("authorization_url", "https://auth.example.com/authorize?state=xyz")
                            .toString(),
                    ),
                )
                val flow = client.startMcpOAuth("default", "docs")
                assertEquals("flow_abc123", flow.flowId)
                assertEquals("authorization_required", flow.status)
                assertEquals("https://auth.example.com/authorize?state=xyz", flow.authorizationUrl)
                assertEquals("/api/mcp/servers/docs/auth?profile=default", server.takeRequest().path)

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("flow_id", "flow_abc123")
                            .put("server_name", "docs")
                            .put("status", "approved")
                            .put("tools", JSONArray().put(JSONObject().put("name", "search_docs")))
                            .toString(),
                    ),
                )
                val polled = client.pollMcpOAuthFlow("default", "flow_abc123")
                assertEquals("approved", polled.status)
                assertEquals(1, polled.tools.size)
                assertEquals("/api/mcp/oauth/flows/flow_abc123?profile=default", server.takeRequest().path)

                server.enqueue(jsonResponse(JSONObject().put("ok", true).put("status", "cancelled").toString()))
                assertEquals("cancelled", client.cancelMcpOAuthFlow("default", "flow_abc123"))
                val cancelReq = server.takeRequest()
                assertEquals("DELETE", cancelReq.method)
                assertEquals("/api/mcp/oauth/flows/flow_abc123?profile=default", cancelReq.path)

                // Enable toggle + Tool filter + Delete
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("name", "docs")
                            .put("enabled", false)
                            .toString(),
                    ),
                )
                assertFalse(client.setMcpServerEnabled("default", "docs", false))
                assertEquals("/api/mcp/servers/docs/enabled?profile=default", server.takeRequest().path)

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("tools", JSONObject().put("exclude", JSONArray().put("delete_all")))
                            .toString(),
                    ),
                )
                val filter = client.setMcpServerTools("default", "docs", exclude = listOf("delete_all"))
                assertEquals(listOf("delete_all"), filter.exclude)
                assertEquals("/api/mcp/servers/docs/tools?profile=default", server.takeRequest().path)

                server.enqueue(jsonResponse(JSONObject().put("ok", true).toString()))
                assertTrue(client.deleteMcpServer("default", "docs"))
                val delReq = server.takeRequest()
                assertEquals("DELETE", delReq.method)
                assertEquals("/api/mcp/servers/docs?profile=default", delReq.path)
            }
        }

    @Test
    fun toolsetsPluginsAndConnectorsMaintainDistinctMechanisms() =
        runTest {
            withDashboardTestApi { server, api ->
                val connectorCalls = mutableListOf<Pair<String, JSONObject>>()
                val client =
                    api.capabilities.management { _, method, params ->
                        connectorCalls.add(method to JSONObject(params.toString()))
                        when (method) {
                            "connectors.list" -> {
                                // Live v1.0.8 ConnectorsListParams requires owner={"type":"account"}
                                val owner = params.optJSONObject("owner")
                                require(owner?.optString("type") == "account") { "missing account owner" }
                                JSONObject()
                                    .put("available", true)
                                    .put(
                                        "connectors",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("connector", "google-workspace")
                                                .put("enabled", true)
                                                .put("connected", true)
                                                .put("connection_status", "active"),
                                        ),
                                    )
                            }
                            "connectors.accounts" -> {
                                require(params.optString("connector") == "google-workspace") { "expected connector slug" }
                                JSONObject().put(
                                    "accounts",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("connection_id", "conn_01")
                                            .put("connector", "google-workspace")
                                            .put("label", "work@example.com")
                                            .put("status", "active"),
                                    ),
                                )
                            }
                            "connectors.connect" -> {
                                require(params.optJSONObject("owner")?.optString("type") == "account") { "missing owner" }
                                val slugs = params.optJSONArray("connectors")
                                require(slugs != null && slugs.length() == 1 && slugs.getString(0) == "google-workspace")
                                JSONObject().put("status", "initiated").put("op_id", "op_123")
                            }
                            "connectors.accounts.remove" -> {
                                require(params.optString("connection_id") == "conn_01") { "expected connection_id" }
                                JSONObject()
                                    .put("connection_id", "conn_01")
                                    .put("connector", "google-workspace")
                                    .put("status", "removed")
                            }
                            "connectors.tools" -> {
                                require(params.optString("slug") == "google-workspace") { "expected slug" }
                                require(params.has("refresh")) { "expected refresh" }
                                JSONObject().put(
                                    "tools",
                                    JSONArray().put(JSONObject().put("slug", "gmail_search").put("name", "gmail_search")),
                                )
                            }
                            else -> JSONObject().put("ok", true)
                        }
                    }

                // Toolsets list + toggle + config + provider + env + models + post-setup
                server.enqueue(
                    jsonResponse(
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("name", "web")
                                    .put("label", "Web Tools")
                                    .put("description", "Search and extract")
                                    .put("platform", "cli")
                                    .put("platform_label", "CLI")
                                    .put("enabled", true)
                                    .put("available", true)
                                    .put("configured", true)
                                    .put("tools", JSONArray().put("web_search").put("web_extract")),
                            ).toString(),
                    ),
                )
                val toolsets = client.listToolsets("alpha")
                assertEquals(1, toolsets.size)
                assertEquals(listOf("web_search", "web_extract"), toolsets[0].tools)
                assertEquals("/api/tools/toolsets?profile=alpha", server.takeRequest().path)

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("name", "web")
                            .put("platform", "cli")
                            .put("enabled", true)
                            .put("post_setup_started", "playwright")
                            .toString(),
                    ),
                )
                val toggle = client.toggleToolset("alpha", "web", true)
                assertEquals("playwright", toggle.postSetupStarted)
                assertEquals("/api/tools/toolsets/web?profile=alpha", server.takeRequest().path)

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("name", "web")
                            .put("has_category", true)
                            .put("active_provider", "Firecrawl")
                            .put("active_search_backend", "firecrawl")
                            .put("search_via_nous", true)
                            .put(
                                "providers",
                                JSONArray().put(
                                    JSONObject()
                                        .put("name", "Firecrawl")
                                        .put("is_active", true)
                                        .put("status", "ready")
                                        .put("web_backend", "firecrawl")
                                        .put("capabilities", JSONArray().put("search").put("extract"))
                                        .put("env_vars", JSONArray().put(JSONObject().put("key", "FIRECRAWL_API_KEY").put("is_set", true))),
                                ),
                            ).toString(),
                    ),
                )
                val tsConfig = client.getToolsetConfig("alpha", "web")
                assertTrue(tsConfig.searchViaNous)
                assertEquals(listOf("search", "extract"), tsConfig.providers.single().capabilities)
                assertEquals("/api/tools/toolsets/web/config?profile=alpha", server.takeRequest().path)

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("name", "web")
                            .put("provider", "Firecrawl")
                            .put("capability", "search")
                            .put("needs_nous_auth", true)
                            .put("feature", "web_search")
                            .toString(),
                    ),
                )
                val provSel = client.selectToolsetProvider("alpha", "web", "Firecrawl", capability = "search")
                assertTrue(provSel.needsNousAuth)
                assertEquals("search", provSel.capability)
                assertEquals("/api/tools/toolsets/web/provider?profile=alpha", server.takeRequest().path)

                // Plugins Hub, Catalog, Auto-Update, Install with consent_required, Enable/Disable/Remove
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put(
                                "plugins",
                                JSONArray().put(
                                    JSONObject()
                                        .put("name", "spotify")
                                        .put("version", "1.2.0")
                                        .put("description", "Spotify playback")
                                        .put("source", "catalog")
                                        .put("runtime_status", "enabled")
                                        .put("can_remove", true)
                                        .put("can_update_git", true),
                                ),
                            ).put("orphan_dashboard_plugins", JSONArray())
                            .put(
                                "providers",
                                JSONObject()
                                    .put("memory_provider", "")
                                    .put("context_engine", "default")
                                    .put("context_options", JSONArray()),
                            ).toString(),
                    ),
                )
                val hub = client.getPluginsHub("alpha")
                assertEquals(1, hub.plugins.size)
                assertEquals("spotify", hub.plugins[0].name)
                assertEquals("/api/dashboard/plugins/hub?profile=alpha", server.takeRequest().path)

                server.enqueue(jsonResponse(JSONObject().put("auto_apply", true).put("check_hours", 12).toString()))
                val autoUpd = client.setPluginAutoUpdate(true)
                assertTrue(autoUpd.autoApply)
                assertEquals(12.0, autoUpd.checkHours)
                assertEquals("/api/dashboard/plugins/auto-update", server.takeRequest().path)

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", false)
                            .put("consent_required", true)
                            .put("capability_consent", JSONObject().put("sha", "deadbeef".repeat(5)).put("hash", "cap-hash-01"))
                            .put("warnings", JSONArray().put("Requests network access"))
                            .toString(),
                    ),
                )
                val installConsent = client.installAgentPlugin(catalogName = "spotify")
                assertTrue(installConsent.consentRequired)
                assertEquals("deadbeef".repeat(5), installConsent.consentSha)
                assertEquals("cap-hash-01", installConsent.consentHash)
                assertEquals(listOf("Requests network access"), installConsent.warnings)
                assertEquals("/api/dashboard/agent-plugins/install", server.takeRequest().path)

                // Retry install with capability_consent & inspected_sha (must hit install, NOT update)
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("plugin_name", "spotify")
                            .put("enabled", true)
                            .toString(),
                    ),
                )
                val confirmedInstall =
                    client.installAgentPlugin(
                        catalogName = "spotify",
                        inspectedSha = installConsent.consentSha,
                        consentSha = installConsent.consentSha,
                        consentHash = installConsent.consentHash,
                    )
                assertTrue(confirmedInstall.ok)
                val retryReq = server.takeRequest()
                assertEquals("POST", retryReq.method)
                assertEquals("/api/dashboard/agent-plugins/install", retryReq.path)
                val retryBody = JSONObject(retryReq.body.readUtf8())
                assertEquals("spotify", retryBody.getString("catalog_name"))
                assertEquals("deadbeef".repeat(5), retryBody.getString("inspected_sha"))
                assertEquals("cap-hash-01", retryBody.getJSONObject("capability_consent").getString("hash"))

                // Include allowlist filter preservation on PUT /api/mcp/servers/{name}/tools
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("tools", JSONObject().put("include", JSONArray().put("search_docs")))
                            .toString(),
                    ),
                )
                val includeFilter = client.setMcpServerTools("alpha", "docs", include = listOf("search_docs"))
                assertEquals(listOf("search_docs"), includeFilter.include)
                assertNull(includeFilter.exclude)
                val incReq = server.takeRequest()
                assertEquals("PUT", incReq.method)
                assertEquals("/api/mcp/servers/docs/tools?profile=alpha", incReq.path)
                assertEquals(1, JSONObject(incReq.body.readUtf8()).getJSONArray("include").length())

                // Distinct Connectors RPC surface aligned with live Hermes v1.0.8 contracts
                val connectors = client.listConnectors("alpha")
                assertEquals(1, connectors.size)
                assertEquals("google-workspace", connectors[0].id)
                assertEquals("active", connectors[0].status)
                val accounts = client.listConnectorAccounts("alpha", "google-workspace")
                assertEquals(1, accounts.size)
                assertEquals("conn_01", accounts[0].id)
                assertEquals("work@example.com", accounts[0].label)
                val connectReply = client.connectConnector("alpha", "google-workspace")
                assertEquals("op_123", connectReply.getString("op_id"))
                assertTrue(client.removeConnectorAccount("alpha", "google-workspace", "conn_01"))
                assertEquals(listOf("gmail_search"), client.listConnectorTools("alpha", "google-workspace"))
                assertEquals(
                    listOf(
                        "connectors.list",
                        "connectors.accounts",
                        "connectors.connect",
                        "connectors.accounts.remove",
                        "connectors.tools",
                    ),
                    connectorCalls.map { it.first },
                )
                assertEquals("account", connectorCalls[0].second.getJSONObject("owner").getString("type"))
                assertEquals("alpha", connectorCalls[0].second.getString("profile"))
            }
        }

    @Test
    fun rejectsInvalidProfilesAndAbortsWritesWhenIdentityChanges() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.management()
                val currentErr = runCatching { client.runCuratorNow("current") }.exceptionOrNull()
                assertNotNull(currentErr)
                assertEquals(0, server.requestCount)

                val traversalErr = runCatching { client.deleteMcpServer("default", "../secret") }.exceptionOrNull()
                assertTrue(traversalErr is IllegalArgumentException)
                assertEquals(0, server.requestCount)

                // Deactivating API clears identity -> write must refuse with 0 outbound HTTP calls
                api.clearSession()
                val unauthErr = runCatching { client.toggleSkill("default", "foo", false) }.exceptionOrNull()
                assertTrue(unauthErr is ApiException && unauthErr.httpCode == 401)
                assertEquals(0, server.requestCount)
                assertNull(api.identity)
            }
        }

    @Test
    fun updateSkillsHubReloadSkillsAndSaveBestEffortReloadReportHonestOutcomes() =
        runTest {
            withDashboardTestApi { server, api ->
                val noRpcClient = api.capabilities.management()
                assertFalse(noRpcClient.supportsGatewayRpc)

                // 1. updateSkillsHub ok=true with pid
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("pid", 42)
                            .put("name", "hub-update")
                            .toString(),
                    ),
                )
                val okReceipt = noRpcClient.updateSkillsHub("alpha")
                assertTrue(okReceipt.ok)
                assertEquals(42L, okReceipt.pid)
                val updReq = server.takeRequest()
                assertEquals("POST", updReq.method)
                assertEquals("/api/skills/hub/update?profile=alpha", updReq.path)
                assertEquals("alpha", JSONObject(updReq.body.readUtf8()).getString("profile"))

                // 2. updateSkillsHub explicit ok=false must stay false
                server.enqueue(jsonResponse(JSONObject().put("ok", false).toString()))
                val rejectedReceipt = noRpcClient.updateSkillsHub("alpha")
                assertFalse(rejectedReceipt.ok)
                server.takeRequest()

                // 3. updateSkillsHub HTTP 500 throws and never auto-retries
                server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"boom"}"""))
                val err = runCatching { noRpcClient.updateSkillsHub("alpha") }.exceptionOrNull()
                assertTrue(err is ApiException && err.httpCode == 500)
                assertEquals(3, server.requestCount)
                server.takeRequest()

                // 4. reloadSkills without RPC returns 405
                val noRpcErr = runCatching { noRpcClient.reloadSkills("alpha") }.exceptionOrNull()
                assertTrue(noRpcErr is ApiException && noRpcErr.httpCode == 405)

                // 5. saveSkillWithBestEffortReload without RPC skips reload cleanly
                server.enqueue(jsonResponse(JSONObject().put("success", true).put("name", "demo").toString()))
                val savedNoRpc =
                    saveSkillWithBestEffortReload("alpha", noRpcClient) {
                        noRpcClient.createSkill("alpha", "demo", "# Demo")
                    }
                assertTrue(savedNoRpc.saved)
                assertNull(savedNoRpc.error)
                assertNull(savedNoRpc.reloadWarning)
                server.takeRequest()

                // 6. RPC-enabled client: ok=true, ok=false, and reload failure warnings
                var nextReloadReply: () -> JSONObject = { JSONObject().put("ok", true).put("message", "reloaded") }
                var rpcCallCount = 0
                val rpcClient =
                    api.capabilities.management { _, method, _ ->
                        assertEquals("skills.reload", method)
                        rpcCallCount++
                        nextReloadReply()
                    }
                assertTrue(rpcClient.supportsGatewayRpc)

                val reloadOk = rpcClient.reloadSkills("alpha")
                assertTrue(reloadOk.ok)
                assertEquals("reloaded", reloadOk.message)

                nextReloadReply = { JSONObject().put("ok", false).put("message", "busy") }
                val reloadFalse = rpcClient.reloadSkills("alpha")
                assertFalse(reloadFalse.ok)
                assertEquals("busy", reloadFalse.message)

                // save ok=false must not invoke reload
                val beforeSkipped = rpcCallCount
                server.enqueue(jsonResponse(JSONObject().put("success", false).put("error", "locked").toString()))
                val saveFalse =
                    saveSkillWithBestEffortReload("alpha", rpcClient) {
                        rpcClient.createSkill("alpha", "demo", "# Demo")
                    }
                assertFalse(saveFalse.saved)
                assertEquals("locked", saveFalse.error)
                assertNull(saveFalse.reloadWarning)
                assertEquals(beforeSkipped, rpcCallCount)
                server.takeRequest()

                // save throws must not invoke reload
                server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"disk full"}"""))
                val saveErr =
                    saveSkillWithBestEffortReload("alpha", rpcClient) {
                        rpcClient.updateSkillContent("alpha", "demo", "# Demo")
                    }
                assertFalse(saveErr.saved)
                assertNotNull(saveErr.error)
                assertEquals(beforeSkipped, rpcCallCount)
                server.takeRequest()

                // save ok=true + reload ok=false -> saved=true with warning, single POST
                server.enqueue(jsonResponse(JSONObject().put("success", true).put("name", "demo").toString()))
                val beforeWarn = server.requestCount
                val savedWarnFalse =
                    saveSkillWithBestEffortReload("alpha", rpcClient) {
                        rpcClient.createSkill("alpha", "demo", "# Demo")
                    }
                assertTrue(savedWarnFalse.saved)
                assertNotNull(savedWarnFalse.reloadWarning)
                assertTrue(savedWarnFalse.reloadWarning!!.contains("busy"))
                assertTrue(savedWarnFalse.reloadWarning!!.contains("重新发现"))
                assertEquals(beforeWarn + 1, server.requestCount)
                server.takeRequest()

                // save ok=true + reload throws -> saved=true with warning, single PUT
                nextReloadReply = { throw ApiException("gateway down", 503) }
                server.enqueue(jsonResponse(JSONObject().put("success", true).put("name", "demo").toString()))
                val beforeThrow = server.requestCount
                val savedWarnErr =
                    saveSkillWithBestEffortReload(
                        profile = "alpha",
                        client = rpcClient,
                        formatError = { _, fallback -> "normalized:$fallback" },
                    ) {
                        rpcClient.updateSkillContent("alpha", "demo", "# Demo 2")
                    }
                assertTrue(savedWarnErr.saved)
                assertNotNull(savedWarnErr.reloadWarning)
                assertTrue(savedWarnErr.reloadWarning!!.contains("normalized:热重载请求失败"))
                assertTrue(savedWarnErr.reloadWarning!!.contains("重新发现"))
                assertEquals(beforeThrow + 1, server.requestCount)
                server.takeRequest()

                // save ok=true + reload ok=true -> saved=true, no warning
                nextReloadReply = { JSONObject().put("ok", true) }
                server.enqueue(jsonResponse(JSONObject().put("success", true).put("name", "demo").toString()))
                val savedClean =
                    saveSkillWithBestEffortReload("alpha", rpcClient) {
                        rpcClient.updateSkillContent("alpha", "demo", "# Demo 3")
                    }
                assertTrue(savedClean.saved)
                assertNull(savedClean.error)
                assertNull(savedClean.reloadWarning)
                server.takeRequest()

                // revocation (cleared identity) during RPC fails closed with 401 and sends 0 RPC calls
                val beforeRevoke = rpcCallCount
                api.clearSession()
                val revokedErr = runCatching { rpcClient.reloadSkills("alpha") }.exceptionOrNull()
                assertTrue(
                    "Expected 401 after clearSession, got $revokedErr",
                    revokedErr is ApiException && revokedErr.httpCode == 401,
                )
                assertEquals(beforeRevoke, rpcCallCount)
            }
        }

    @Test
    fun skillHubMutationGateEnforcesSheetBusyMutualExclusion() {
        var current = true
        val gate = SkillHubMutationGate { current }
        val entry = SkillHubEntry("Demo", "desc", "official", "catalog/demo", "trusted")
        gate.entries = listOf(entry)

        assertTrue(gate.canStartSheetMutation())
        assertFalse(gate.ownsSheetMutation())

        // sheetBusy blocks entry actions and duplicate sheet mutations; cancelReads leaves it intact
        gate.sheetBusy = true
        assertTrue(gate.busy)
        assertTrue(gate.ownsSheetMutation())
        assertFalse(gate.canStartSheetMutation())
        assertFalse(gate.canStart(entry))
        gate.cancelReads()
        assertTrue(gate.sheetBusy)
        assertTrue(gate.ownsSheetMutation())

        // searchJob blocks both canStartSheetMutation and ownsSheetMutation
        val search = Job()
        gate.searchJob = search
        try {
            assertFalse(gate.ownsSheetMutation())
            assertFalse(gate.canStartSheetMutation())
        } finally {
            search.cancel()
            gate.searchJob = null
        }

        // Losing target or retiring revokes ownership
        current = false
        assertFalse(gate.ownsSheetMutation())
        assertFalse(gate.canStartSheetMutation())
        current = true
        gate.sheetBusy = false

        // busyId and detailJob block sheet mutations
        gate.busyId = entry.identifier
        assertFalse(gate.canStartSheetMutation())
        gate.busyId = null
        val detail = Job()
        gate.detailJob = detail
        try {
            assertFalse(gate.canStartSheetMutation())
        } finally {
            detail.cancel()
            gate.detailJob = null
        }

        gate.retire()
        assertFalse(gate.canStartSheetMutation())
        assertFalse(gate.ownsSheetMutation())
    }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
}
