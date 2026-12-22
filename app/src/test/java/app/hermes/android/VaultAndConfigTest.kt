package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun envEditorEnforcesExplicitRevealConfirmationAndValidatesKeys() =
        runTest {
            withVaultConfigClient { server, client, _ ->
                server.enqueue(
                    MockResponse().setBody(
                        """{"vars":[{"key":"OPENAI_API_KEY","masked":"sk-••••99","is_set":true,"is_secret":true,"category":"provider"}]}""",
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"key":"OPENAI_API_KEY","value":"sk-real-secret-99"}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true}"""))
                server.enqueue(MockResponse().setBody("""{"deleted":true}"""))

                val vars = client.listEnvVars()
                assertEquals("OPENAI_API_KEY", vars.single().key)
                assertEquals("sk-••••99", vars.single().maskedValue)
                assertEquals("/api/env?profile=rose", server.takeRequest().path)

                // Fail-closed: reveal without user confirmation throws before touching network!
                try {
                    client.revealEnvVar("OPENAI_API_KEY", confirmedByUser = false)
                    fail("Expected confirmation requirement")
                } catch (_: IllegalArgumentException) {
                    // expected
                }

                val revealed = client.revealEnvVar("OPENAI_API_KEY", confirmedByUser = true)
                assertEquals("sk-real-secret-99", revealed.value)
                assertFalse(revealed.toString().contains("sk-real-secret-99"))
                val revealReq = server.takeRequest()
                assertTrue(revealReq.path!!.contains("reveal=true"))

                assertTrue(client.setEnvVar("CUSTOM_TOKEN", "abc123"))
                val setReq = server.takeRequest()
                assertEquals("PUT", setReq.method)
                assertEquals("CUSTOM_TOKEN", JSONObject(setReq.body.readUtf8()).getString("key"))

                assertTrue(client.deleteEnvVar("CUSTOM_TOKEN"))
                val delReq = server.takeRequest()
                assertEquals("DELETE", delReq.method)
                assertEquals("/api/env/CUSTOM_TOKEN?profile=rose", delReq.path)
            }
        }

    @Test
    fun rawYamlConfigEditorValidatesSyntaxBeforeSavingAndSupportsRoundTrip() =
        runTest {
            assertTrue(validateYamlBasicSyntax("model:\n  default: claude\n  prompt: |\n    \tindented block\n").valid)
            assertFalse(validateYamlBasicSyntax("model:\n\tdefault: bad-tab").valid)
            assertFalse(validateYamlBasicSyntax("name: \"unclosed quote").valid)
            assertFalse(validateYamlBasicSyntax("a: \u0000bad").valid)

            withVaultConfigClient { server, client, _ ->
                server.enqueue(MockResponse().setBody("""{"model":{"default":"gpt-5"},"memory":{"enabled":true}}"""))
                server.enqueue(MockResponse().setBody("""{"content":"model:\n  default: gpt-5\n","hash":"h1","path":"~/.hermes/config.yaml"}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true,"hash":"h2","restart_required":true}"""))

                val structured = client.getStructuredConfig()
                assertEquals(listOf("memory", "model"), structured.sections)
                server.takeRequest()

                val raw = client.getRawYamlConfig()
                assertEquals("h1", raw.hash)
                assertTrue(raw.yaml.contains("gpt-5"))
                server.takeRequest()

                // Invalid YAML rejected client-side without sending request!
                val invalidResult = client.saveRawYamlConfig("bad:\n\ttab: true", expectedHash = "h1")
                assertFalse(invalidResult.ok)
                assertEquals(0, server.requestCount - 2)

                val saved = client.saveRawYamlConfig("model:\n  default: claude-4\n", expectedHash = "h1")
                assertTrue(saved.ok)
                assertEquals("h2", saved.newHash)
                assertTrue(saved.restartRequired)
                val saveReq = server.takeRequest()
                assertEquals("PUT", saveReq.method)
                assertEquals("/api/config/raw?profile=rose", saveReq.path)
            }
        }

    @Test
    fun checkpointRollbackAndOpsCheckpointsWorkWithMandatoryRestoreConfirmation() =
        runTest {
            withVaultConfigClient(
                rpcHandler = { method, _ ->
                    when (method) {
                        "rollback.list" ->
                            JSONObject().put(
                                "checkpoints",
                                JSONArray().put(
                                    JSONObject().put("id", "cp-1").put("label", "Before refactor").put("files_count", 3),
                                ),
                            )
                        "rollback.diff" ->
                            JSONObject()
                                .put("summary", "3 files changed")
                                .put("files", JSONArray().put("App.kt"))
                                .put("diff", "-old\n+new")
                        "rollback.restore" ->
                            JSONObject()
                                .put("ok", true)
                                .put("restored_files", JSONArray().put("App.kt"))
                                .put("message", "Restored")
                        else -> JSONObject().put("ok", true)
                    }
                },
            ) { server, client, calls ->
                server.enqueue(
                    MockResponse().setBody(
                        """{"checkpoints":[{"id":"cp-1","label":"Snap 1","size_bytes":4096}],"total_bytes":4096,"retention_count":20}""",
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"ok":true,"pruned":3,"freed_bytes":12000}"""))

                val list = client.listRollbackCheckpoints(sessionId = "s-1")
                assertEquals("cp-1", list.single().id)
                val diff = client.diffRollbackCheckpoint("cp-1", sessionId = "s-1")
                assertEquals("-old\n+new", diff.unifiedDiff)

                try {
                    client.restoreRollbackCheckpoint("cp-1", confirmedByUser = false)
                    fail("Expected confirmation requirement")
                } catch (_: IllegalArgumentException) {
                    // expected
                }

                val restored = client.restoreRollbackCheckpoint("cp-1", sessionId = "s-1", confirmedByUser = true)
                assertTrue(restored.ok)
                assertEquals(listOf("App.kt"), restored.restoredFiles)
                assertEquals(listOf("rollback.list", "rollback.diff", "rollback.restore"), calls.map { it.first })

                val ops = client.listOpsCheckpoints()
                assertEquals(4096L, ops.totalBytes)
                assertEquals("/api/ops/checkpoints?profile=rose", server.takeRequest().path)

                val pruned = client.pruneOpsCheckpoints(keepCount = 5)
                assertEquals(3, pruned.prunedCount)
                assertEquals(12000L, pruned.freedBytes)
                assertEquals("/api/ops/checkpoints/prune?profile=rose", server.takeRequest().path)
            }
        }

    @Test
    fun inboundWebhooksCrudCoversEnableCoalesceWindowAndSignatureConfig() =
        runTest {
            val invalidCoalesce =
                WebhookRouteConfig(
                    name = "github-pr",
                    coalesce = WebhookCoalesceConfig(enabled = true, key = "pr.id", windowSeconds = 120, maxWaitSeconds = 60),
                )
            assertTrue(validateWebhookRouteConfig(invalidCoalesce).isNotEmpty())
            assertTrue(validateWebhookRouteConfig(WebhookRouteConfig(name = "INVALID NAME!")).isNotEmpty())

            withVaultConfigClient { server, client, _ ->
                server.enqueue(
                    MockResponse().setBody(
                        """{
                          "enabled": true,
                          "secret_configured": true,
                          "routes": [{
                            "name": "github-pr",
                            "enabled": true,
                            "profile": "rose",
                            "deliver": "inbox",
                            "signature_algorithm": "hmac-sha256",
                            "signature_header": "X-Hub-Signature-256",
                            "secret_env": "GH_WEBHOOK_SECRET",
                            "coalesce": {"key": "pull_request.id", "window_seconds": 30, "max_wait_seconds": 300}
                          }]
                        }""",
                    ),
                )
                server.enqueue(MockResponse().setBody("""{"enabled":true}"""))
                server.enqueue(MockResponse().setBody("""{"route":{"name":"ci-alerts","enabled":true,"deliver":"inbox"}}"""))
                server.enqueue(MockResponse().setBody("""{"enabled":false}"""))
                server.enqueue(MockResponse().setBody("""{"ok":true}"""))

                val snap = client.listWebhooks()
                assertTrue(snap.enabled)
                val gh = snap.routes.single()
                assertEquals("/p/rose/webhooks/github-pr", gh.inboundPath(profilePrefix = true))
                assertTrue(gh.coalesce.enabled)
                assertEquals(30, gh.coalesce.windowSeconds)
                assertEquals(300, gh.coalesce.maxWaitSeconds)
                assertEquals("/api/webhooks?profile=rose", server.takeRequest().path)

                assertTrue(client.setWebhooksEnabled(true))
                assertEquals("/api/webhooks/enable?profile=rose", server.takeRequest().path)

                val created =
                    client.upsertWebhookRoute(
                        WebhookRouteConfig(
                            name = "ci-alerts",
                            profile = "rose",
                            promptTemplate = "分析 CI 失败：{{payload}}",
                            deliver = "inbox",
                            signatureAlgorithm = WebhookSignatureAlgorithm.HMAC_SHA256,
                            signatureHeader = "X-CI-Signature",
                            secretEnv = "CI_SECRET",
                            coalesce = WebhookCoalesceConfig(enabled = true, key = "pipeline.id", windowSeconds = 45, maxWaitSeconds = 180),
                        ),
                    )
                assertEquals("ci-alerts", created.name)
                val postReq = server.takeRequest()
                assertEquals("POST", postReq.method)
                val sentJson = JSONObject(postReq.body.readUtf8())
                assertEquals(45, sentJson.getJSONObject("coalesce").getInt("window_seconds"))
                assertEquals(180, sentJson.getJSONObject("coalesce").getInt("max_wait_seconds"))
                assertEquals("X-CI-Signature", sentJson.getString("signature_header"))

                assertFalse(client.setWebhookRouteEnabled("ci-alerts", false))
                val toggleReq = server.takeRequest()
                assertEquals("PUT", toggleReq.method)
                assertEquals("/api/webhooks/ci-alerts/enabled?profile=rose", toggleReq.path)

                assertTrue(client.deleteWebhookRoute("ci-alerts"))
                val delReq = server.takeRequest()
                assertEquals("DELETE", delReq.method)
                assertEquals("/api/webhooks/ci-alerts?profile=rose", delReq.path)
            }
        }
}
