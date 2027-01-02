package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VaultAndConfigTest {
    private suspend fun withVaultConfigClient(
        rpcHandler: (String, JSONObject) -> JSONObject = { _, _ -> JSONObject().put("ok", true) },
        block: suspend (MockWebServer, VaultAndConfigClient, MutableList<Pair<String, JSONObject>>) -> Unit,
    ) {
        val rpcCalls = mutableListOf<Pair<String, JSONObject>>()
        val rpc =
            GatewayRpcCaller { method, params, beforeSend ->
                beforeSend()
                rpcCalls.add(method to JSONObject(params.toString()))
                rpcHandler(method, params)
            }
        val http = OkHttpClient.Builder().build()
        MockWebServer().use { server ->
            server.start()
            val client = VaultAndConfigClient(server.url("/"), http, rpc, profile = "rose")
            try {
                block(server, client, rpcCalls)
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun vaultRpcCrudSourcesAndLockLifecycleWorkEndToEnd() =
        runTest {
            withVaultConfigClient(
                rpcHandler = { method, params ->
                    when (method) {
                        "vault.list" ->
                            JSONObject()
                                .put("locked", false)
                                .put("active_source", "local")
                                .put(
                                    "items",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("id", "v-1")
                                            .put("name", "GitHub Token")
                                            .put("kind", "api_key")
                                            .put("username", "alice")
                                            .put("source", "local"),
                                    ),
                                ).put(
                                    "sources",
                                    JSONArray().put(
                                        JSONObject().put("id", "local").put("label", "本地加密库").put("active", true),
                                    ),
                                )
                        "vault.add" ->
                            JSONObject().put(
                                "item",
                                JSONObject().put("id", "v-2").put("name", params.getString("name")).put("kind", "login"),
                            )
                        "vault.update" ->
                            JSONObject().put(
                                "item",
                                JSONObject().put("id", params.getString("id")).put("name", params.getString("name")),
                            )
                        "vault.remove" -> JSONObject().put("removed", true)
                        "vault.sources" ->
                            JSONObject().put(
                                "sources",
                                JSONArray()
                                    .put(JSONObject().put("id", "local").put("label", "Local").put("active", true))
                                    .put(JSONObject().put("id", "1password").put("label", "1Password").put("active", false)),
                            )
                        "vault.source.set" -> JSONObject().put("ok", true)
                        "vault.unlock" -> JSONObject().put("locked", false).put("unlocked_until", 999999L)
                        "vault.lock" -> JSONObject().put("locked", true)
                        else -> JSONObject().put("ok", true)
                    }
                },
            ) { _, client, calls ->
                val list = client.listVault()
                assertFalse(list.locked)
                assertEquals(1, list.items.size)
                assertEquals("GitHub Token", list.items.single().name)

                val addInput = VaultEntryWriteInput(name = "OpenAI", secret = "sk-super-secret", username = "bot")
                assertFalse(addInput.toString().contains("sk-super-secret"))
                val added = client.addVaultEntry(addInput)
                assertEquals("v-2", added.id)

                val updated = client.updateVaultEntry(addInput.copy(id = "v-2", name = "OpenAI Prod"))
                assertEquals("OpenAI Prod", updated.name)

                assertTrue(client.removeVaultEntry("v-2"))
                assertEquals(2, client.listVaultSources().size)
                assertTrue(client.setVaultSource("1password"))
                assertFalse(client.unlockVault("pass-123").locked)
                assertTrue(client.lockVault().locked)

                assertEquals(
                    listOf(
                        "vault.list",
                        "vault.add",
                        "vault.update",
                        "vault.remove",
                        "vault.sources",
                        "vault.source.set",
                        "vault.unlock",
                        "vault.lock",
                    ),
                    calls.map { it.first },
                )
            }
        }

    @Test
    fun envEditorMatchesLiveV108RootMapRevealPostAndDeleteBody() =
        runTest {
            withVaultConfigClient { server, client, _ ->
                // Live v1.0.8 GET /api/env returns a root-level map `{KEY: {is_set, redacted_value, description, category, is_password}}`
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "OPENAI_API_KEY": {
                            "is_set": true,
                            "redacted_value": "sk-••••99",
                            "description": "OpenAI API key",
                            "category": "provider",
                            "is_password": true,
                            "provider": "openai-api"
                          },
                          "OPENAI_BASE_URL": {
                            "is_set": false,
                            "redacted_value": "",
                            "description": "Override URL",
                            "category": "provider",
                            "is_password": false
                          }
                        }""",
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"key":"OPENAI_API_KEY","value":"sk-real-secret-99"}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true,"found":true}"""))

                val vars = client.listEnvVars()
                assertEquals(2, vars.size)
                val openAi = vars.single { it.key == "OPENAI_API_KEY" }
                assertEquals("sk-••••99", openAi.maskedValue)
                assertTrue(openAi.isSet)
                assertTrue(openAi.isSecret)
                assertEquals("openai-api", openAi.provider)
                val baseUrl = vars.single { it.key == "OPENAI_BASE_URL" }
                assertFalse(baseUrl.isSet)
                assertFalse(baseUrl.isSecret)
                assertEquals("/api/env?profile=rose", server.takeRequest().path)

                // Fail-closed: reveal without user confirmation throws before touching network!
                try {
                    client.revealEnvVar("OPENAI_API_KEY", confirmedByUser = false)
                    fail("Expected confirmation requirement")
                } catch (_: IllegalArgumentException) {
                    // expected
                }

                // Live v1.0.8 reveal calls POST /api/env/reveal FIRST with {"key": ...}
                val revealed = client.revealEnvVar("OPENAI_API_KEY", confirmedByUser = true)
                assertEquals("sk-real-secret-99", revealed.value)
                assertFalse(revealed.toString().contains("sk-real-secret-99"))
                val revealReq = server.takeRequest()
                assertEquals("POST", revealReq.method)
                assertEquals("/api/env/reveal?profile=rose", revealReq.path)
                assertEquals("OPENAI_API_KEY", JSONObject(revealReq.body.readUtf8()).getString("key"))

                assertTrue(client.setEnvVar("CUSTOM_TOKEN", "abc123"))
                val setReq = server.takeRequest()
                assertEquals("PUT", setReq.method)
                assertEquals("CUSTOM_TOKEN", JSONObject(setReq.body.readUtf8()).getString("key"))

                // Live v1.0.8 delete calls DELETE /api/env with JSON body {"key": ..., "profile": ...}
                assertTrue(client.deleteEnvVar("CUSTOM_TOKEN"))
                val delReq = server.takeRequest()
                assertEquals("DELETE", delReq.method)
                assertEquals("/api/env?profile=rose", delReq.path)
                val delBody = JSONObject(delReq.body.readUtf8())
                assertEquals("CUSTOM_TOKEN", delBody.getString("key"))
                assertEquals("rose", delBody.getString("profile"))
            }
        }

    @Test
    fun rawYamlAndStructuredConfigMatchLiveV108Bodies() =
        runTest {
            assertTrue(validateYamlBasicSyntax("model:\n  default: claude\n  prompt: |\n    \tindented block\n").valid)
            assertFalse(validateYamlBasicSyntax("model:\n\tdefault: bad-tab").valid)
            assertFalse(validateYamlBasicSyntax("name: \"unclosed quote").valid)
            assertFalse(validateYamlBasicSyntax("a: \u0000bad").valid)

            withVaultConfigClient { server, client, _ ->
                server.enqueue(MockResponse().setBody("""{"model":{"default":"gpt-5"},"memory":{"enabled":true}}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                server.enqueue(MockResponse().setBody("""{"yaml":"model:\n  default: gpt-5\n","path":"~/.hermes/config.yaml"}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true,"hash":"h2","restart_required":true}"""))

                val structured = client.getStructuredConfig()
                assertEquals(listOf("memory", "model"), structured.sections)
                server.takeRequest()

                // PUT /api/config wraps patch in {"config": patch, "profile": "rose"}
                assertTrue(client.updateStructuredConfig(JSONObject().put("memory", JSONObject().put("enabled", false))))
                val putCfgReq = server.takeRequest()
                assertEquals("PUT", putCfgReq.method)
                val putCfgBody = JSONObject(putCfgReq.body.readUtf8())
                assertFalse(putCfgBody.getJSONObject("config").getJSONObject("memory").getBoolean("enabled"))
                assertEquals("rose", putCfgBody.getString("profile"))

                val raw = client.getRawYamlConfig()
                assertTrue(raw.yaml.contains("gpt-5"))
                assertEquals("~/.hermes/config.yaml", raw.path)
                server.takeRequest()

                // Invalid YAML rejected client-side without sending request!
                val invalidResult = client.saveRawYamlConfig("bad:\n\ttab: true", expectedHash = "h1")
                assertFalse(invalidResult.ok)
                assertEquals(0, server.requestCount - 3)

                // PUT /api/config/raw sends {"yaml_text": yaml, "profile": "rose"}
                val saved = client.saveRawYamlConfig("model:\n  default: claude-4\n", expectedHash = "h1")
                assertTrue(saved.ok)
                assertEquals("h2", saved.newHash)
                assertTrue(saved.restartRequired)
                val saveReq = server.takeRequest()
                assertEquals("PUT", saveReq.method)
                assertEquals("/api/config/raw?profile=rose", saveReq.path)
                val saveBody = JSONObject(saveReq.body.readUtf8())
                assertEquals("model:\n  default: claude-4\n", saveBody.getString("yaml_text"))
                assertEquals("rose", saveBody.getString("profile"))
            }
        }

    @Test
    fun checkpointRollbackAndOpsCheckpointsFollowV112Contracts() =
        runTest {
            withVaultConfigClient(
                rpcHandler = { method, params ->
                    when (method) {
                        "rollback.list" -> {
                            assertEquals("s-1", params.getString("session_id"))
                            JSONObject()
                                .put("enabled", true)
                                .put(
                                    "checkpoints",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("hash", "abc12345")
                                            .put("timestamp", "2026-12-28T08:00:00Z")
                                            .put("message", "Before refactor"),
                                    ),
                                )
                        }
                        "rollback.diff" -> {
                            assertEquals("s-1", params.getString("session_id"))
                            assertEquals("abc12345", params.getString("hash"))
                            assertFalse(params.has("checkpoint_id"))
                            assertFalse(params.has("id"))
                            JSONObject()
                                .put("stat", "1 file changed")
                                .put("diff", "-old\n+new")
                        }
                        "rollback.restore" -> {
                            assertEquals("s-1", params.getString("session_id"))
                            assertEquals("abc12345", params.getString("hash"))
                            assertFalse(params.has("checkpoint_id"))
                            assertFalse(params.has("id"))
                            assertFalse(params.has("confirm"))
                            if (params.optBoolean("all")) {
                                JSONObject()
                                    .put("success", false)
                                    .put("error", "container refused restore")
                            } else {
                                JSONObject()
                                    .put("success", true)
                                    .put("restored_to", "abc12345")
                                    .put("restored_files", JSONArray().put("App.kt"))
                                    .put("skipped_user_edits", JSONArray().put("Notes.md"))
                                    .put("skipped_oversize", JSONArray().put("big.bin"))
                                    .put("failed_deletes", JSONArray())
                                    .put("history_removed", 2)
                            }
                        }
                        else -> JSONObject().put("ok", true)
                    }
                },
            ) { server, client, calls ->
                server.enqueue(
                    MockResponse().setBody(
                        """{"sessions":[{"session":"store","files":7,"bytes":4096}],"total_bytes":4096}""",
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"ok":true,"pid":12345,"name":"checkpoints-prune"}"""))

                val listed = client.listRollbackCheckpoints(sessionId = "s-1")
                assertTrue(listed.enabled)
                val cp = listed.checkpoints.single()
                assertEquals("abc12345", cp.id)
                assertEquals("Before refactor", cp.label)
                assertEquals("2026-12-28T08:00:00Z", cp.timestampIso)

                val diff = client.diffRollbackCheckpoint("abc12345", sessionId = "s-1")
                assertEquals("1 file changed", diff.summary)
                assertEquals("-old\n+new", diff.unifiedDiff)

                try {
                    client.listRollbackCheckpoints(sessionId = "   ")
                    fail("Expected blank session_id rejection")
                } catch (_: IllegalArgumentException) {
                    // expected
                }
                try {
                    client.restoreRollbackCheckpoint("abc12345", sessionId = "s-1", confirmedByUser = false)
                    fail("Expected confirmation requirement")
                } catch (_: IllegalArgumentException) {
                    // expected
                }

                val restored = client.restoreRollbackCheckpoint("abc12345", sessionId = "s-1", confirmedByUser = true)
                assertTrue(restored.ok)
                assertEquals("abc12345", restored.restoredTo)
                assertEquals(listOf("App.kt"), restored.restoredFiles)
                assertEquals(listOf("Notes.md"), restored.skippedUserEdits)
                assertEquals(listOf("big.bin"), restored.skippedOversize)
                assertEquals(2, restored.historyRemoved)

                // RPC OK with success=false must fail closed.
                val failed = client.restoreRollbackCheckpoint("abc12345", sessionId = "s-1", revertAll = true, confirmedByUser = true)
                assertFalse(failed.ok)
                assertEquals("container refused restore", failed.error)
                // Single-file restore cannot combine file_path with revertAll=true.
                try {
                    client.restoreRollbackCheckpoint(
                        "abc12345",
                        sessionId = "s-1",
                        filePath = "App.kt",
                        revertAll = true,
                        confirmedByUser = true,
                    )
                    fail("Expected file_path + revertAll rejection")
                } catch (_: IllegalArgumentException) {
                    // expected
                }
                assertEquals(listOf("rollback.list", "rollback.diff", "rollback.restore", "rollback.restore"), calls.map { it.first })

                val ops = client.listOpsCheckpoints()
                assertEquals(1, ops.checkpoints.size)
                assertEquals("store", ops.checkpoints.single().sessionId)
                assertEquals(7, ops.checkpoints.single().filesCount)
                assertEquals(4096L, ops.checkpoints.single().sizeBytes)
                assertEquals(4096L, ops.totalBytes)
                assertEquals("/api/ops/checkpoints?profile=rose", server.takeRequest().path)

                val prune = client.pruneOpsCheckpoints()
                assertTrue(prune.started)
                assertEquals(12345L, prune.pid)
                assertEquals("checkpoints-prune", prune.jobName)
                val pruneReq = server.takeRequest()
                assertEquals("/api/ops/checkpoints/prune?profile=rose", pruneReq.path)
                val pruneBody = JSONObject(pruneReq.body.readUtf8())
                assertFalse(pruneBody.has("keep"))
            }
        }

    @Test
    fun inboundWebhooksUsePlatformToggleRuntimeStateAndStrictWebhookCreate() =
        runTest {
            assertTrue(validateWebhookRouteConfig(WebhookRouteConfig(name = "INVALID NAME!")).isNotEmpty())
            assertTrue(validateWebhookRouteConfig(WebhookRouteConfig(name = "ok-hook", deliver = "log", deliverOnly = true)).isNotEmpty())
            assertTrue(validateWebhookRouteConfig(WebhookRouteConfig(name = "ok-hook", deliver = "telegram", deliverOnly = true)).isEmpty())

            withVaultConfigClient { server, client, _ ->
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "enabled": true,
                          "base_url": "http://127.0.0.1:8644",
                          "subscriptions": [{
                            "name": "github-pr",
                            "description": "GitHub PR reviews",
                            "events": ["pull_request"],
                            "enabled": true,
                            "deliver": "log",
                            "deliver_only": false,
                            "prompt": "Review PR {{payload}}",
                            "script": "jq .",
                            "skills": ["code-review"],
                            "signature": "github",
                            "secret_set": true,
                            "url": "http://127.0.0.1:8644/webhooks/github-pr"
                          }]
                        }""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "platforms": [
                            {"id": "telegram", "enabled": false, "configured": false, "gateway_running": true, "state": "disabled"},
                            {
                              "id": "webhook",
                              "enabled": true,
                              "configured": true,
                              "gateway_running": true,
                              "state": "connected",
                              "ingress_url": "https://example.invalid/webhooks"
                            }
                          ]
                        }""",
                    ),
                )
                // Disable global webhook via PUT /api/messaging/platforms/webhook (NEVER /api/webhooks/enable).
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"platform":"webhook","hot_served":true,"live":{"applied":true,"state":"disabled"}}""",
                    ),
                )
                // Enable returning hot_served=true while live.state=connecting must NOT be reported as connected.
                server.enqueue(
                    MockResponse().setBody(
                        """{"ok":true,"platform":"webhook","hot_served":true,"live":{"applied":true,"state":"connecting","detail":"warming"}}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "name": "ci-alerts",
                          "enabled": true,
                          "deliver": "telegram",
                          "deliver_only": false,
                          "prompt": "分析 CI 失败：{{payload}}",
                          "signature": "generic",
                          "secret_set": true,
                          "secret": "whsec-once-only"
                        }""",
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"ok":true,"name":"ci-alerts","enabled":false}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true}"""))

                val snap = client.listWebhooks()
                assertTrue(snap.enabled)
                val gh = snap.routes.single()
                assertEquals("github-pr", gh.name)
                assertEquals(WebhookSignatureScheme.GITHUB, gh.signatureScheme)
                assertEquals("jq .", gh.script)
                assertEquals(listOf("code-review"), gh.skills)
                assertEquals("/api/webhooks?profile=rose", server.takeRequest().path)

                val runtime = client.getWebhookPlatformStatus()
                assertEquals("connected", runtime?.state)
                assertEquals("https://example.invalid/webhooks", runtime?.ingressUrl)
                assertEquals("/api/messaging/platforms?profile=rose", server.takeRequest().path)

                val disabled = client.setWebhooksEnabled(false)
                assertTrue(disabled.ok)
                assertFalse(disabled.enabled)
                assertEquals("disabled", disabled.liveState)
                val disableReq = server.takeRequest()
                assertEquals("PUT", disableReq.method)
                assertEquals("/api/messaging/platforms/webhook?profile=rose", disableReq.path)
                val disableBody = JSONObject(disableReq.body.readUtf8())
                assertFalse(disableBody.getBoolean("enabled"))
                assertEquals(0, disableBody.getJSONObject("env").length())
                assertEquals(0, disableBody.getJSONArray("clear_env").length())
                assertEquals(setOf("enabled", "env", "clear_env", "profile"), disableBody.keys().asSequence().toSet())

                val enabled = client.setWebhooksEnabled(true)
                assertTrue(enabled.hotServed)
                assertEquals("connecting", enabled.liveState)
                val msg = formatMessagingLiveOutcome("入站 Webhook", enabled.hotServed, enabled.liveState, enabled.liveDetail)
                assertTrue(msg.contains("连接中"))
                assertFalse(msg.contains("已连接生效"))
                server.takeRequest()

                val created =
                    client.upsertWebhookRoute(
                        WebhookRouteConfig(
                            name = "ci-alerts",
                            promptTemplate = "分析 CI 失败：{{payload}}",
                            deliver = "telegram",
                            deliverOnly = false,
                            deliverChatId = "chat-42",
                            signatureScheme = WebhookSignatureScheme.GENERIC,
                            secret = "my-custom-secret",
                        ),
                    )
                assertEquals("ci-alerts", created.route.name)
                assertNull(created.route.secret)
                assertEquals("whsec-once-only", created.oneTimeSecret)
                assertFalse(created.toString().contains("whsec-once-only"))
                val postReq = server.takeRequest()
                assertEquals("POST", postReq.method)
                val sentJson = JSONObject(postReq.body.readUtf8())
                assertEquals("分析 CI 失败：{{payload}}", sentJson.getString("prompt"))
                assertEquals("generic", sentJson.getString("signature"))
                assertEquals("my-custom-secret", sentJson.getString("secret"))
                assertEquals("chat-42", sentJson.getString("deliver_chat_id"))
                assertFalse(sentJson.has("enabled"))
                assertFalse(sentJson.has("coalesce"))
                assertFalse(sentJson.has("signature_header"))
                assertFalse(sentJson.has("secret_env"))
                assertFalse(sentJson.has("batch_enabled"))
                assertFalse(sentJson.has("profile"))

                assertFalse(client.setWebhookRouteEnabled("ci-alerts", false))
                val toggleReq = server.takeRequest()
                assertEquals("PUT", toggleReq.method)
                assertEquals("/api/webhooks/ci-alerts/enabled?profile=rose", toggleReq.path)

                assertTrue(client.deleteWebhookRoute("ci-alerts"))
                val delReq = server.takeRequest()
                assertEquals("DELETE", delReq.method)
                assertEquals("/api/webhooks/ci-alerts?profile=rose", delReq.path)

                // Verify ok!=true fails closed on route toggle & delete.
                server.enqueue(MockResponse().setBody("""{"ok":false,"detail":"route locked"}"""))
                try {
                    client.setWebhookRouteEnabled("ci-alerts", true)
                    fail("Expected ApiException on ok=false")
                } catch (_: ApiException) {
                    // expected
                }
                server.enqueue(MockResponse().setBody("""{"ok":false,"detail":"delete failed"}"""))
                try {
                    client.deleteWebhookRoute("ci-alerts")
                    fail("Expected ApiException on ok=false")
                } catch (_: ApiException) {
                    // expected
                }
                assertTrue(formatMessagingLiveOutcome("Webhook", true, "disabled", null).contains("已停用"))
                assertTrue(formatMessagingLiveOutcome("Webhook", true, "shared", null).contains("共享监听"))
                assertTrue(formatMessagingLiveOutcome("Webhook", false, "unavailable", null).contains("暂不可用"))
                assertFalse(formatMessagingLiveOutcome("Webhook", true, null, null).contains("已连接生效"))
            }
        }

    @Test
    fun createWebhookRouteBlocksDuplicateNamesLocallyAndAgainstLiveList() =
        runTest {
            assertTrue(
                validateWebhookRouteConfig(
                    route = WebhookRouteConfig(name = "github-pr", deliver = "log"),
                    existingNames = setOf("GITHUB-PR"),
                    allowOverwrite = false,
                ).isNotEmpty(),
            )
            assertTrue(
                validateWebhookRouteConfig(
                    route = WebhookRouteConfig(name = "github-pr", deliver = "log"),
                    existingNames = setOf("github-pr"),
                    allowOverwrite = true,
                ).isEmpty(),
            )

            withVaultConfigClient { server, client, _ ->
                // Local known-name collision -> 0 HTTP requests.
                try {
                    client.createWebhookRoute(
                        route = WebhookRouteConfig(name = "github-pr", deliver = "log"),
                        existingRouteNames = setOf("github-pr"),
                    )
                    fail("Expected local duplicate rejection")
                } catch (_: IllegalArgumentException) {
                    // expected
                }
                assertEquals(0, server.requestCount)

                // Live server collision -> 1 GET, 0 POST, HTTP 409 ApiException.
                server.enqueue(
                    MockResponse().setBody(
                        """{"enabled":true,"subscriptions":[{"name":"race-hook","enabled":true,"deliver":"log"}]}""",
                    ),
                )
                try {
                    client.createWebhookRoute(
                        route = WebhookRouteConfig(name = "race-hook", deliver = "log"),
                        existingRouteNames = setOf("other-hook"),
                    )
                    fail("Expected live duplicate rejection")
                } catch (err: ApiException) {
                    assertEquals(409, err.httpCode)
                }
                assertEquals(1, server.requestCount)
                val getReq = server.takeRequest()
                assertEquals("GET", getReq.method)
                assertEquals("/api/webhooks?profile=rose", getReq.path)

                // Non-duplicate create -> GET + POST succeeds.
                server.enqueue(
                    MockResponse().setBody(
                        """{"enabled":true,"subscriptions":[{"name":"race-hook","enabled":true,"deliver":"log"}]}""",
                    ),
                )
                server.enqueue(
                    MockResponse().setBody(
                        """{"name":"fresh-hook","enabled":true,"deliver":"telegram","secret_set":true,"secret":"whsec-new"}""",
                    ),
                )
                val created =
                    client.createWebhookRoute(
                        route = WebhookRouteConfig(name = "fresh-hook", deliver = "telegram"),
                        existingRouteNames = setOf("race-hook"),
                    )
                assertEquals("fresh-hook", created.route.name)
                assertEquals("whsec-new", created.oneTimeSecret)
                assertEquals(3, server.requestCount)
                assertEquals("GET", server.takeRequest().method)
                assertEquals("POST", server.takeRequest().method)

                // Malformed GET missing subscriptions must block POST to prevent silent overwrite.
                server.enqueue(MockResponse().setBody("""{"enabled":true}"""))
                try {
                    client.createWebhookRoute(route = WebhookRouteConfig(name = "another-hook", deliver = "log"))
                    fail("Expected missing subscriptions rejection")
                } catch (err: ApiException) {
                    assertEquals(502, err.httpCode)
                }
                assertEquals(4, server.requestCount)
                assertEquals("GET", server.takeRequest().method)
            }
        }

    @Test
    fun rollbackRestoreOutcomeSeparatesFileChangesFromSessionHistoryRewind() =
        runTest {
            withVaultConfigClient(
                rpcHandler = { method, _ ->
                    check(method == "rollback.restore")
                    JSONObject()
                        .put("success", true)
                        .put("restored_to", "abc12345")
                        .put("reason", "nothing to restore (all changed files were user-edited)")
                        .put("restored_files", JSONArray())
                        .put("skipped_user_edits", JSONArray().put("a.kt"))
                        .put("history_removed", 2)
                },
            ) { _, client, _ ->
                val result = client.restoreRollbackCheckpoint("abc12345", sessionId = "s-1", confirmedByUser = true)
                assertTrue(result.ok)
                assertTrue(result.restoredFilesReported)
                assertTrue(result.restoredFiles.isEmpty())
                val outcome = formatRollbackRestoreOutcome(result)
                assertFalse(outcome.filesChanged)
                assertTrue(outcome.historyChanged)
                assertTrue(outcome.warning)
                assertFalse(outcome.summary.contains("已恢复至"))
                assertTrue(outcome.summary.contains("文件未改动"))
                assertTrue(outcome.summary.contains("保留手改 1 个"))
                assertTrue(outcome.summary.contains("会话已撤回最新 2 条对话记录"))

                val noHistoryOutcome = formatRollbackRestoreOutcome(result.copy(historyRemoved = 0))
                assertFalse(noHistoryOutcome.filesChanged)
                assertFalse(noHistoryOutcome.historyChanged)
                assertTrue(noHistoryOutcome.warning)
                assertTrue(noHistoryOutcome.summary.contains("文件未改动"))
                assertTrue(noHistoryOutcome.summary.contains("会话未改动"))

                val partialOutcome =
                    formatRollbackRestoreOutcome(
                        result.copy(
                            restoredFiles = listOf("b.kt"),
                            failedDeletes = listOf("c.kt"),
                            historyRemoved = 0,
                        ),
                    )
                assertTrue(partialOutcome.filesChanged)
                assertFalse(partialOutcome.historyChanged)
                assertTrue(partialOutcome.warning)
                assertTrue(partialOutcome.summary.contains("文件已恢复：1 个"))
                assertTrue(partialOutcome.summary.contains("保留手改 1 个"))
                assertTrue(partialOutcome.summary.contains("未能删除 1 个"))
                assertTrue(partialOutcome.summary.contains("会话未改动"))

                val fullCheckoutOutcome =
                    formatRollbackRestoreOutcome(
                        RollbackRestoreResult(
                            ok = true,
                            checkpointId = "def67890",
                            restoredTo = "def67890",
                            restoredFilesReported = false,
                            historyRemoved = 1,
                        ),
                    )
                assertTrue(fullCheckoutOutcome.filesChanged)
                assertTrue(fullCheckoutOutcome.historyChanged)
                assertFalse(fullCheckoutOutcome.warning)
                assertTrue(fullCheckoutOutcome.summary.contains("文件已整树覆盖"))
                assertTrue(fullCheckoutOutcome.summary.contains("会话已撤回最新 1 条对话记录"))

                val singleFileOutcome =
                    formatRollbackRestoreOutcome(
                        RollbackRestoreResult(
                            ok = true,
                            checkpointId = "def67890",
                            restoredTo = "def67890",
                            file = "App.kt",
                            restoredFilesReported = false,
                            historyRemoved = 0,
                        ),
                    )
                assertTrue(singleFileOutcome.filesChanged)
                assertFalse(singleFileOutcome.historyChanged)
                assertTrue(singleFileOutcome.summary.contains("文件已覆盖：App.kt"))
                assertTrue(singleFileOutcome.summary.contains("会话未改动"))
            }
        }

    @Test
    fun webhookRuntimeLabelOmitsUnprovableDisabledStateAndKeepsConfirmedStates() {
        val base =
            WebhookPlatformRuntime(
                enabled = false,
                configured = true,
                gatewayRunning = true,
                state = "disabled",
            )
        assertNull(webhookRuntimeLabel(base, runtimeError = null))
        assertNull(webhookRuntimeLabel(base.copy(enabled = true, state = "disabled"), runtimeError = null))
        assertNull(webhookRuntimeLabel(base.copy(enabled = false, state = "connected"), runtimeError = null))
        assertNull(webhookRuntimeLabel(runtime = null, runtimeError = null))
        assertEquals(
            "由团队网关托管",
            webhookRuntimeLabel(base.copy(disabledByRelay = true), runtimeError = null)?.first,
        )
        assertEquals(
            "运行中",
            webhookRuntimeLabel(base.copy(enabled = true, state = "connected"), runtimeError = null)?.first,
        )
        assertEquals(
            "待重启生效",
            webhookRuntimeLabel(base.copy(enabled = true, state = "pending_restart"), runtimeError = null)?.first,
        )
        assertEquals(
            "运行状态读取失败",
            webhookRuntimeLabel(base, runtimeError = "timeout")?.first,
        )
    }

    @Test
    fun executeJsonMarksWriteUncertainAndValidatesEnvKeysRedactionAndWebhookReceipts() =
        runTest {
            withVaultConfigClient { server, client, _ ->
                // 1. Write 408 and 500 mark maybeAccepted=true, retryable=false; 501 marks both false.
                server.enqueue(MockResponse().setResponseCode(408).setBody("""{"detail":"timeout"}"""))
                val err408 = runCatching { client.setEnvVar("VALID_KEY", "real-value-1") }.exceptionOrNull() as ApiException
                assertEquals(408, err408.httpCode)
                assertTrue(err408.maybeAccepted)
                assertFalse(err408.retryable)

                server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"boom"}"""))
                val err500 = runCatching { client.setEnvVar("VALID_KEY", "real-value-1") }.exceptionOrNull() as ApiException
                assertEquals(500, err500.httpCode)
                assertTrue(err500.maybeAccepted)
                assertFalse(err500.retryable)

                server.enqueue(MockResponse().setResponseCode(501).setBody("""{"detail":"nope"}"""))
                val err501 = runCatching { client.setEnvVar("VALID_KEY", "real-value-1") }.exceptionOrNull() as ApiException
                assertEquals(501, err501.httpCode)
                assertFalse(err501.maybeAccepted)
                assertFalse(err501.retryable)

                // 2. Write socket disconnect / IO error marks maybeAccepted=true, retryable=false.
                server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START))
                val ioErr = runCatching { client.setEnvVar("VALID_KEY", "real-value-1") }.exceptionOrNull() as ApiException
                assertTrue(ioErr.maybeAccepted)
                assertFalse(ioErr.retryable)

                // 3. Invalid UTF-8 & blank 2xx GET fail closed.
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(okio.Buffer().write(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))),
                )
                val utf8Err = runCatching { client.listEnvVars() }.exceptionOrNull() as ApiException
                assertEquals(502, utf8Err.httpCode)
                assertTrue(utf8Err.retryable)
                assertFalse(utf8Err.maybeAccepted)

                server.enqueue(MockResponse().setResponseCode(200).setBody("   "))
                val blankGetErr = runCatching { client.listEnvVars() }.exceptionOrNull() as ApiException
                assertEquals(502, blankGetErr.httpCode)
                assertTrue(blankGetErr.retryable)

                server.enqueue(MockResponse().setResponseCode(200).setBody("   "))
                val blankWriteErr = runCatching { client.setEnvVar("VALID_KEY", "real-value-1") }.exceptionOrNull() as ApiException
                assertEquals(502, blankWriteErr.httpCode)
                assertFalse(blankWriteErr.retryable)
                assertTrue(blankWriteErr.maybeAccepted)

                // 4. listEnvVars filters invalid env var keys (including padded whitespace) on both map and array shapes.
                assertFalse(isValidEnvVarKey(" GOOD_KEY "))
                assertFalse(isValidEnvVarKey("GOOD_KEY\n"))
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "GOOD_KEY": {"is_set": true, "redacted_value": "ab••••yz", "is_password": true},
                          " GOOD_KEY ": {"is_set": true, "redacted_value": "padded"},
                          "BAD-KEY": {"is_set": true, "redacted_value": "no"},
                          "1STARTS_DIGIT": {"is_set": true, "redacted_value": "no"}
                        }""",
                    ),
                )
                assertEquals(listOf("GOOD_KEY"), client.listEnvVars().map { it.key })

                server.enqueue(
                    MockResponse().setBody(
                        """{"vars":[
                          {"key":"ARRAY_GOOD","is_set":true,"redacted_value":"x"},
                          {"key":"bad key!","is_set":true,"redacted_value":"y"}
                        ]}""",
                    ),
                )
                assertEquals(listOf("ARRAY_GOOD"), client.listEnvVars().map { it.key })

                // 5. setEnvVar rejects redacted previews locally with zero HTTP requests.
                val countBefore = server.requestCount
                for (redacted in listOf("sk-••••99", "1234...5678", "1234***abcd", "«redacted:1»", "\${OPENAI_API_KEY}")) {
                    try {
                        client.setEnvVar("OPENAI_API_KEY", redacted)
                        fail("Expected redacted preview rejection for $redacted")
                    } catch (_: IllegalArgumentException) {
                        // expected
                    }
                }
                assertEquals(countBefore, server.requestCount)

                // 6. setWebhooksEnabled requires ok == true and platform == "webhook".
                for (badBody in listOf(
                    """{"platform":"webhook"}""",
                    """{"ok":false,"platform":"webhook"}""",
                    """{"ok":true}""",
                    """{"ok":true,"platform":"telegram"}""",
                )) {
                    server.enqueue(MockResponse().setBody(badBody))
                    val err = runCatching { client.setWebhooksEnabled(true) }.exceptionOrNull() as ApiException
                    assertEquals(502, err.httpCode)
                    assertFalse(err.retryable)
                    assertTrue("Expected maybeAccepted for $badBody", err.maybeAccepted)
                }

                // 7. setWebhookRouteEnabled and deleteWebhookRoute mark unconfirmed receipts maybeAccepted=true.
                server.enqueue(MockResponse().setBody("""{"ok":false,"detail":"locked"}"""))
                val toggleErr = runCatching { client.setWebhookRouteEnabled("ci-alerts", true) }.exceptionOrNull() as ApiException
                assertFalse(toggleErr.retryable)
                assertTrue(toggleErr.maybeAccepted)

                server.enqueue(MockResponse().setBody("""{"ok":false,"detail":"busy"}"""))
                val delErr = runCatching { client.deleteWebhookRoute("ci-alerts") }.exceptionOrNull() as ApiException
                assertFalse(delErr.retryable)
                assertTrue(delErr.maybeAccepted)
            }
        }

    @Test
    fun vaultAndYamlClientRejectExplicitFailuresAndMissingPayloads() =
        runTest {
            var nextRpc = JSONObject()
            withVaultConfigClient(
                rpcHandler = { _, _ -> nextRpc },
            ) { server, client, _ ->
                val writeInput = VaultEntryWriteInput(id = "v-1", name = "Prod Key", secret = "secret-value")
                for (badBody in listOf(
                    JSONObject().put("ok", false),
                    JSONObject().put("ok", false).put("detail", "denied"),
                    JSONObject().put("error", "vault locked"),
                )) {
                    nextRpc = badBody
                    val addErr = runCatching { client.addVaultEntry(writeInput) }.exceptionOrNull() as ApiException
                    assertFalse("add should not mark maybeAccepted for $badBody", addErr.maybeAccepted)
                    val updErr = runCatching { client.updateVaultEntry(writeInput) }.exceptionOrNull() as ApiException
                    assertFalse("update should not mark maybeAccepted for $badBody", updErr.maybeAccepted)
                }

                // Missing/empty 2xx receipt must fail closed with maybeAccepted=true (never claim original unchanged).
                for (emptyReceipt in listOf(
                    JSONObject().put("ok", true),
                    JSONObject().put("item", JSONObject()),
                    JSONObject(),
                )) {
                    nextRpc = emptyReceipt
                    val addErr = runCatching { client.addVaultEntry(writeInput) }.exceptionOrNull() as ApiException
                    assertTrue("add should mark maybeAccepted for $emptyReceipt", addErr.maybeAccepted)
                    val updErr = runCatching { client.updateVaultEntry(writeInput) }.exceptionOrNull() as ApiException
                    assertTrue("update should mark maybeAccepted for $emptyReceipt", updErr.maybeAccepted)
                }

                // removeVaultEntry / setVaultSource / unlockVault / lockVault
                nextRpc = JSONObject().put("ok", false).put("error", "entry busy")
                val removeErr = runCatching { client.removeVaultEntry("v-1") }.exceptionOrNull() as ApiException
                assertEquals("entry busy", removeErr.message)
                assertFalse(removeErr.maybeAccepted)

                nextRpc = JSONObject().put("error", "remove failed /home/alice/.hermes/vault")
                val removeNoOkErr = runCatching { client.removeVaultEntry("v-1") }.exceptionOrNull() as ApiException
                assertFalse(removeNoOkErr.maybeAccepted)
                assertFalse(removeNoOkErr.message.orEmpty().contains("/home/alice"))

                nextRpc = JSONObject().put("ok", false)
                assertFalse(client.removeVaultEntry("v-1"))
                nextRpc = JSONObject().put("removed", false)
                assertFalse(client.removeVaultEntry("v-1"))

                nextRpc = JSONObject().put("ok", false).put("detail", "source missing")
                val srcErr = runCatching { client.setVaultSource("1password") }.exceptionOrNull() as ApiException
                assertEquals("source missing", srcErr.message)
                nextRpc = JSONObject().put("error", "source failed /home/alice/.hermes/src")
                val srcNoOkErr = runCatching { client.setVaultSource("1password") }.exceptionOrNull() as ApiException
                assertFalse(srcNoOkErr.maybeAccepted)
                assertFalse(srcNoOkErr.message.orEmpty().contains("/home/alice"))
                nextRpc = JSONObject().put("ok", false)
                assertFalse(client.setVaultSource("1password"))

                nextRpc = JSONObject().put("ok", false).put("error", "bad passphrase")
                val unlockErr = runCatching { client.unlockVault("pw") }.exceptionOrNull() as ApiException
                assertEquals("bad passphrase", unlockErr.message)
                nextRpc = JSONObject().put("error", "unlock denied /home/alice/.hermes/vault")
                val unlockNoOkErr = runCatching { client.unlockVault("pw") }.exceptionOrNull() as ApiException
                assertFalse(unlockNoOkErr.maybeAccepted)
                assertFalse(unlockNoOkErr.message.orEmpty().contains("/home/alice"))
                nextRpc = JSONObject().put("ok", false)
                assertTrue(client.unlockVault("pw").locked)
                nextRpc = JSONObject().put("locked", true).put("message", "口令错误")
                val lockedReply = client.unlockVault("pw")
                assertTrue(lockedReply.locked)
                assertEquals("口令错误", lockedReply.message)

                nextRpc = JSONObject().put("ok", false).put("detail", "lock failed")
                val lockErr = runCatching { client.lockVault() }.exceptionOrNull() as ApiException
                assertEquals("lock failed", lockErr.message)
                nextRpc = JSONObject().put("error", "lock denied /home/alice/.hermes/vault")
                val lockNoOkErr = runCatching { client.lockVault() }.exceptionOrNull() as ApiException
                assertFalse(lockNoOkErr.maybeAccepted)
                assertFalse(lockNoOkErr.message.orEmpty().contains("/home/alice"))
                nextRpc = JSONObject().put("ok", false)
                assertFalse(client.lockVault().locked)
                nextRpc = JSONObject().put("locked", false)
                assertFalse(client.lockVault().locked)

                // setEnvVar / deleteEnvVar
                server.enqueue(MockResponse().setBody("""{"ok":false,"error":"readonly env"}"""))
                val setEnvErr = runCatching { client.setEnvVar("MY_TOKEN", "real-1") }.exceptionOrNull() as ApiException
                assertEquals("readonly env", setEnvErr.message)
                server.enqueue(MockResponse().setBody("""{"error":"env denied /home/alice/.env"}"""))
                val setEnvNoOkErr = runCatching { client.setEnvVar("MY_TOKEN", "real-1") }.exceptionOrNull() as ApiException
                assertFalse(setEnvNoOkErr.maybeAccepted)
                assertFalse(setEnvNoOkErr.message.orEmpty().contains("/home/alice"))
                server.enqueue(MockResponse().setBody("""{"ok":false}"""))
                assertFalse(client.setEnvVar("MY_TOKEN", "real-1"))

                server.enqueue(MockResponse().setBody("""{"ok":false,"detail":"env locked"}"""))
                val delEnvErr = runCatching { client.deleteEnvVar("MY_TOKEN") }.exceptionOrNull() as ApiException
                assertEquals("env locked", delEnvErr.message)
                server.enqueue(MockResponse().setBody("""{"error":"env delete denied /home/alice/.env"}"""))
                val delEnvNoOkErr = runCatching { client.deleteEnvVar("MY_TOKEN") }.exceptionOrNull() as ApiException
                assertFalse(delEnvNoOkErr.maybeAccepted)
                assertFalse(delEnvNoOkErr.message.orEmpty().contains("/home/alice"))
                server.enqueue(MockResponse().setBody("""{"ok":false}"""))
                assertFalse(client.deleteEnvVar("MY_TOKEN"))
                server.enqueue(MockResponse().setBody("""{"deleted":false}"""))
                assertFalse(client.deleteEnvVar("MY_TOKEN"))
                server.enqueue(MockResponse().setBody("""{"ok":true,"deleted":false}"""))
                assertFalse(client.deleteEnvVar("MY_TOKEN"))
                server.enqueue(MockResponse().setBody("""{"ok":true,"found":false}"""))
                assertFalse(client.deleteEnvVar("MY_TOKEN"))

                // getRawYamlConfig rejects missing/non-string YAML payloads, while allowing legitimate empty strings.
                for (badYaml in listOf("""{}""", """{"yaml":null}""", """{"yaml":123}""")) {
                    server.enqueue(MockResponse().setBody(badYaml))
                    val yamlErr = runCatching { client.getRawYamlConfig() }.exceptionOrNull() as ApiException
                    assertEquals(502, yamlErr.httpCode)
                    assertTrue(yamlErr.retryable)
                }
                for (emptyKey in listOf("yaml", "yaml_text", "content", "raw")) {
                    server.enqueue(MockResponse().setBody("""{"$emptyKey":"","path":"/tmp/config.yaml"}"""))
                    assertEquals("", client.getRawYamlConfig().yaml)
                }

                // saveRawYamlConfig handles error without ok, ok=false with detail, and sanitizes error/warnings.
                server.enqueue(MockResponse().setBody("""{"error":"bad yaml /home/alice/.hermes/config.yaml"}"""))
                val yamlNoOk = client.saveRawYamlConfig("model: test\n")
                assertFalse(yamlNoOk.ok)
                assertFalse(yamlNoOk.errorMessage.orEmpty().contains("/home/alice"))

                server.enqueue(MockResponse().setBody("""{"ok":false,"detail":"rejected /home/alice/.hermes/config.yaml"}"""))
                val yamlDetail = client.saveRawYamlConfig("model: test\n")
                assertFalse(yamlDetail.ok)
                assertFalse(yamlDetail.errorMessage.orEmpty().contains("/home/alice"))

                server.enqueue(
                    MockResponse().setBody("""{"ok":true,"warnings":["deprecated /home/alice/.hermes/config.yaml"]}"""),
                )
                val yamlWarn = client.saveRawYamlConfig("model: test\n")
                assertTrue(yamlWarn.ok)
                assertEquals(1, yamlWarn.warnings.size)
                assertFalse(yamlWarn.warnings.single().contains("/home/alice"))
            }
        }

    @Test
    fun applyVaultConfigRefreshSeparatesInitialFailurePreservesPriorValuesAndRejectsStaleSeq() {
        val initial = VaultAndConfigUiState(loading = true, notice = "上次提示")
        val initialFailed =
            applyVaultConfigRefresh(
                current = initial,
                requestSeq = 1,
                latestSeq = 1,
                results =
                    VaultConfigRefreshResults(
                        vault = Result.failure(RuntimeException()),
                        env = Result.failure(RuntimeException()),
                        yaml = Result.failure(RuntimeException()),
                        checkpoints = Result.failure(RuntimeException()),
                        opsCheckpoints = Result.failure(RuntimeException()),
                        webhooks = Result.failure(RuntimeException()),
                        webhookRuntime = Result.failure(RuntimeException()),
                    ),
            )
        assertFalse(initialFailed.loading)
        assertNull(initialFailed.error)
        assertEquals("上次提示", initialFailed.notice)
        assertFalse(initialFailed.vaultLoaded)
        assertEquals("读取保险箱失败", initialFailed.vaultError)
        assertFalse(initialFailed.envLoaded)
        assertEquals("读取环境变量失败", initialFailed.envError)
        assertFalse(initialFailed.yamlLoaded)
        assertEquals("读取 YAML 配置失败", initialFailed.yamlError)
        assertFalse(initialFailed.checkpointsLoaded)
        assertEquals("读取检查点失败", initialFailed.checkpointsError)
        assertFalse(initialFailed.opsCheckpointsLoaded)
        assertEquals("读取检查点存储失败", initialFailed.opsCheckpointsError)
        assertFalse(initialFailed.webhooksLoaded)
        assertEquals("读取 Webhook 配置失败", initialFailed.webhooksError)
        assertEquals("读取 Webhook 运行状态失败", initialFailed.webhookRuntimeError)

        val localSource = VaultSourceInfo(id = "local", label = "本地", active = true)
        val opSource = VaultSourceInfo(id = "1password", label = "1Password", active = false)
        val loadedVault =
            VaultListResult(
                locked = false,
                activeSource = "local",
                items = listOf(VaultEntrySummary(id = "v-1", name = "Token")),
                sources = emptyList(),
            )
        val loadedEnv = listOf(EnvVarEntry(key = "API_KEY", maskedValue = "sk-••••12"))
        val loadedYaml = RawYamlConfigDocument(yaml = "model:\n  default: test\n", hash = "h1")
        val loadedCheckpoints = listOf(RollbackCheckpoint(id = "cp-1", label = "Before edit"))
        val loadedOps = OpsCheckpointsSnapshot(checkpoints = listOf(RollbackCheckpoint(id = "dir-1", label = "dir-1")), totalBytes = 8192L)
        val loadedWebhooks = WebhooksSnapshot(enabled = true, routes = listOf(WebhookRouteConfig(name = "ci")))
        val loadedRuntime = WebhookPlatformRuntime(enabled = true, configured = true, gatewayRunning = true, state = "connected")

        val loaded =
            applyVaultConfigRefresh(
                current = initialFailed,
                requestSeq = 2,
                latestSeq = 2,
                results =
                    VaultConfigRefreshResults(
                        vault = Result.success(loadedVault),
                        vaultSources = Result.success(listOf(localSource, opSource)),
                        env = Result.success(loadedEnv),
                        yaml = Result.success(loadedYaml),
                        checkpoints = Result.success(RollbackListResult(enabled = false, checkpoints = loadedCheckpoints)),
                        opsCheckpoints = Result.success(loadedOps),
                        webhooks = Result.success(loadedWebhooks),
                        webhookRuntime = Result.success(loadedRuntime),
                    ),
            )
        assertTrue(loaded.vaultLoaded)
        assertFalse(loaded.vault.locked)
        assertEquals(listOf(localSource, opSource), loaded.vault.sources)
        assertNull(loaded.vaultError)
        assertNull(loaded.vaultSourcesError)
        assertTrue(loaded.envLoaded)
        assertTrue(loaded.yamlLoaded)
        assertTrue(loaded.checkpointsLoaded)
        assertFalse(loaded.checkpointsEnabled)
        assertTrue(loaded.opsCheckpointsLoaded)
        assertEquals(8192L, loaded.opsCheckpointsTotalBytes)
        assertTrue(loaded.webhooksLoaded)
        assertEquals("connected", loaded.webhookRuntime?.state)

        // Subsequent refresh fails everywhere -> prior snapshots preserved!
        val refreshFailed =
            applyVaultConfigRefresh(
                current = loaded,
                requestSeq = 3,
                latestSeq = 3,
                results =
                    VaultConfigRefreshResults(
                        vault = Result.failure(ApiException("vault offline", 503)),
                        env = Result.failure(ApiException("env offline", 503)),
                        yaml = Result.failure(ApiException("yaml offline", 503)),
                        checkpoints = Result.failure(ApiException("cp offline", 503)),
                        opsCheckpoints = Result.failure(ApiException("ops offline", 503)),
                        webhooks = Result.failure(ApiException("wh offline", 503)),
                        webhookRuntime = Result.failure(ApiException("rt offline", 503)),
                    ),
            )
        assertNull(refreshFailed.error)
        assertEquals("上次提示", refreshFailed.notice)
        assertEquals(loaded.vault, refreshFailed.vault)
        assertEquals("vault offline", refreshFailed.vaultError)
        assertEquals(loadedEnv, refreshFailed.envVars)
        assertEquals("env offline", refreshFailed.envError)
        assertEquals(loadedYaml, refreshFailed.rawYaml)
        assertEquals("yaml offline", refreshFailed.yamlError)
        assertEquals(loadedCheckpoints, refreshFailed.checkpoints)
        assertFalse(refreshFailed.checkpointsEnabled)
        assertEquals("cp offline", refreshFailed.checkpointsError)
        assertEquals(loadedOps.checkpoints, refreshFailed.opsCheckpoints)
        assertEquals(8192L, refreshFailed.opsCheckpointsTotalBytes)
        assertEquals("ops offline", refreshFailed.opsCheckpointsError)
        assertEquals(loadedWebhooks, refreshFailed.webhooks)
        assertEquals("wh offline", refreshFailed.webhooksError)
        assertEquals(loadedRuntime, refreshFailed.webhookRuntime)
        assertEquals("rt offline", refreshFailed.webhookRuntimeError)

        // vault succeeds with empty sources, vaultSources fails -> prior sources preserved and vaultSourcesError set.
        val sourcesFailed =
            applyVaultConfigRefresh(
                current = loaded,
                requestSeq = 4,
                latestSeq = 4,
                results =
                    VaultConfigRefreshResults(
                        vault = Result.success(loadedVault.copy(sources = emptyList())),
                        vaultSources = Result.failure(ApiException("sources timeout", 504)),
                        env = Result.success(loadedEnv),
                        yaml = Result.success(loadedYaml),
                        checkpoints = Result.success(RollbackListResult(enabled = false, checkpoints = loadedCheckpoints)),
                        opsCheckpoints = Result.success(loadedOps),
                        webhooks = Result.success(loadedWebhooks),
                        webhookRuntime = Result.success(null),
                    ),
            )
        assertEquals(listOf(localSource, opSource), sourcesFailed.vault.sources)
        assertEquals("sources timeout", sourcesFailed.vaultSourcesError)
        assertNull(sourcesFailed.webhookRuntime)
        assertNull(sourcesFailed.webhookRuntimeError)

        // When vault itself fails on a subsequent refresh, prior vaultSourcesError is preserved honestly.
        val vaultAfterSourcesFailed =
            applyVaultConfigRefresh(
                current = sourcesFailed,
                requestSeq = 5,
                latestSeq = 5,
                results =
                    VaultConfigRefreshResults(
                        vault = Result.failure(ApiException("vault down", 503)),
                        vaultSources = null,
                        env = Result.success(loadedEnv),
                        yaml = Result.success(loadedYaml),
                        checkpoints = Result.success(RollbackListResult(enabled = false, checkpoints = loadedCheckpoints)),
                        opsCheckpoints = Result.success(loadedOps),
                        webhooks = Result.success(loadedWebhooks),
                        webhookRuntime = Result.success(null),
                    ),
            )
        assertEquals(listOf(localSource, opSource), vaultAfterSourcesFailed.vault.sources)
        assertEquals("vault down", vaultAfterSourcesFailed.vaultError)
        assertEquals("sources timeout", vaultAfterSourcesFailed.vaultSourcesError)

        // Stale refresh sequence is ignored completely.
        val staleIgnored =
            applyVaultConfigRefresh(
                current = loaded,
                requestSeq = 3,
                latestSeq = 6,
                results =
                    VaultConfigRefreshResults(
                        vault = Result.failure(ApiException("stale")),
                        env = Result.success(emptyList()),
                        yaml = Result.success(RawYamlConfigDocument(yaml = "stale")),
                        opsCheckpoints = Result.success(OpsCheckpointsSnapshot()),
                        webhooks = Result.success(WebhooksSnapshot()),
                        webhookRuntime = Result.success(null),
                    ),
            )
        assertEquals(loaded, staleIgnored)
    }

    @Test
    fun mutationVerifiersAndErrorFormattersFailClosedAndDistinguishUncertainWrites() {
        assertEquals("已解锁", verifyUnlockVaultResult(VaultLockStatus(locked = false, message = "已解锁")))
        val unlockDefaultErr = runCatching { verifyUnlockVaultResult(VaultLockStatus(locked = true)) }.exceptionOrNull() as ApiException
        assertEquals("解锁未成功，保险箱仍保持锁定", unlockDefaultErr.message)
        val unlockMsgErr =
            runCatching { verifyUnlockVaultResult(VaultLockStatus(locked = true, message = "口令错误")) }.exceptionOrNull() as ApiException
        assertEquals("口令错误", unlockMsgErr.message)
        val unlockSanitized =
            verifyUnlockVaultResult(VaultLockStatus(locked = false, message = "unlocked /home/alice/.hermes/vault"))
        assertFalse(unlockSanitized.contains("/home/alice"))

        assertEquals("环境保险箱已锁定", verifyLockVaultResult(VaultLockStatus(locked = true)))
        val lockSanitized =
            verifyLockVaultResult(VaultLockStatus(locked = true, message = "locked /home/alice/.hermes/vault"))
        assertFalse(lockSanitized.contains("/home/alice"))
        val lockErr = runCatching { verifyLockVaultResult(VaultLockStatus(locked = false)) }.exceptionOrNull() as ApiException
        assertEquals("锁定未确认，请刷新核对当前状态", lockErr.message)
        assertTrue(lockErr.maybeAccepted)

        assertEquals("已切换来源至 1password", verifyVaultSourceChange(true, "1password", "local"))
        val srcErr = runCatching { verifyVaultSourceChange(false, "1password", "local") }.exceptionOrNull() as ApiException
        assertEquals("切换来源至 1password 失败，当前仍为 local", srcErr.message)

        assertEquals("已删除「OpenAI」", verifyVaultEntryRemoved(true, "OpenAI"))
        val removeErr = runCatching { verifyVaultEntryRemoved(false, "OpenAI") }.exceptionOrNull() as ApiException
        assertEquals("服务端未确认删除该凭据，原条目保留", removeErr.message)

        assertEquals("已保存环境变量 TOKEN", verifyEnvVarSaved(true, "TOKEN", "sk-••••12"))
        val envErr = runCatching { verifyEnvVarSaved(false, "TOKEN", "sk-••••12") }.exceptionOrNull() as ApiException
        assertEquals("保存 TOKEN 失败，原值（sk-••••12）未变更", envErr.message)
        val envUnsetErr = runCatching { verifyEnvVarSaved(false, "NEW_TOKEN", null) }.exceptionOrNull() as ApiException
        assertEquals("保存 NEW_TOKEN 失败，原值（未设置）未变更", envUnsetErr.message)

        assertEquals("已删除环境变量 TOKEN", verifyEnvVarDeleted(true, "TOKEN"))
        val envDelErr = runCatching { verifyEnvVarDeleted(false, "TOKEN") }.exceptionOrNull() as ApiException
        assertEquals("删除 TOKEN 未确认，原变量保留", envDelErr.message)

        val yamlFailErr =
            runCatching {
                verifyRawYamlSaved(RawYamlSaveResult(ok = false, errorMessage = "syntax error"))
            }.exceptionOrNull() as ApiException
        assertEquals("syntax error", yamlFailErr.message)
        val yamlFailDefault = runCatching { verifyRawYamlSaved(RawYamlSaveResult(ok = false)) }.exceptionOrNull() as ApiException
        assertEquals("保存 YAML 失败，服务端原配置未变更", yamlFailDefault.message)
        val yamlOkNotice =
            verifyRawYamlSaved(
                RawYamlSaveResult(
                    ok = true,
                    newHash = "h2",
                    restartRequired = true,
                    warnings = listOf("unknown field foo"),
                ),
            )
        assertTrue(yamlOkNotice.contains("YAML 配置已保存"))
        assertTrue(yamlOkNotice.contains("需重启生效"))
        assertTrue(yamlOkNotice.contains("unknown field foo"))

        val uncertain = ApiException("网络中断", 503, retryable = false, maybeAccepted = true)
        assertTrue(formatVaultConfigMutationError(uncertain, "失败").contains("结果尚未确认，请刷新核对"))
        val alreadyUncertain = ApiException("结果尚未确认，请刷新核对", 503, retryable = false, maybeAccepted = true)
        assertEquals("结果尚未确认，请刷新核对", formatVaultConfigMutationError(alreadyUncertain, "失败"))
        assertEquals("默认失败", formatVaultConfigMutationError(RuntimeException(), "默认失败"))

        assertTrue(formatVaultEntrySaveFailure("GitHub", uncertain).contains("保存「GitHub」失败"))
        assertTrue(formatVaultEntrySaveFailure("GitHub", uncertain).contains("结果尚未确认，请刷新核对"))
        assertTrue(formatVaultEntrySaveFailure("GitHub", ApiException("locked")).contains("原条目未变更"))

        assertTrue(formatEnvVarSaveFailure("API_KEY", "sk-••••99", uncertain).contains("结果尚未确认，请刷新核对"))
        assertTrue(formatEnvVarSaveFailure("API_KEY", "sk-••••99", ApiException("bad")).contains("原值（sk-••••99）未变更"))
    }
}
