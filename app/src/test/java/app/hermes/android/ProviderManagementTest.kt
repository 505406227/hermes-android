package app.hermes.android

import app.hermes.android.gateway.Provider
import app.hermes.android.gateway.ProviderModels
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class ProviderManagementTest {
    @Test
    fun providerCatalogAccuratelyClassifiesAllUpstreamTiersWithoutMislabeling() {
        // T1: Official built-in / bundled in hermes-agent v1.0.8
        val t1Ids = ProviderCatalog.byTier(ProviderTier.T1_OFFICIAL_BUILTIN).map { it.id }.toSet()
        for (expected in listOf(
            "nous",
            "openai-api",
            "openai-codex",
            "anthropic",
            "vertex",
            "azure-foundry",
            "bedrock",
            "xai",
            "xai-oauth",
            "deepseek",
            "openrouter",
            "fireworks",
            "alibaba",
            "tencent-tokenhub",
            "zai",
            "kimi-coding",
            "minimax",
            "ollama-cloud",
            "lmstudio",
            "llamacpp",
            "opencode-go",
        )) {
            assertTrue("Expected T1 built-in: $expected", expected in t1Ids)
        }

        // T2: Official plugins (Google Gemini was cut out of core into official `google` plugin v1.2.0)
        val t2Ids = ProviderCatalog.byTier(ProviderTier.T2_OFFICIAL_PLUGIN).map { it.id }.toSet()
        assertTrue("gemini" in t2Ids)
        assertTrue("google-ai-ultra" in t2Ids)
        assertTrue("claude-subscription-directsdk-experimental" in t2Ids)
        assertFalse("gemini" in t1Ids)

        // T3: Dynamic via models.dev (NOT bundled plugins)
        val t3Ids = ProviderCatalog.byTier(ProviderTier.T3_MODELS_DEV_CATALOG).map { it.id }.toSet()
        for (expected in listOf("groq", "mistral", "togetherai", "siliconflow", "volcengine")) {
            assertTrue("Expected T3 models.dev: $expected", expected in t3Ids)
            assertFalse("$expected must not be labeled T1", expected in t1Ids)
        }

        // T4: Custom OpenAI/Anthropic-compatible templates (NEVER mislabeled as official upstream plugins)
        val t4Entries = ProviderCatalog.byTier(ProviderTier.T4_CUSTOM_COMPATIBLE)
        val t4Ids = t4Entries.map { it.id }.toSet()
        assertTrue("baidu-qianfan" in t4Ids)
        assertTrue("ollama-local" in t4Ids)
        assertTrue("self-hosted" in t4Ids)
        assertTrue("custom" in t4Ids)
        assertTrue(t4Entries.all { it.storedAsCustomTemplate })
        assertFalse("baidu-qianfan" in t1Ids)
        assertFalse("ollama-local" in t1Ids)

        // Exact 6 providers with official quota/usage endpoints in v1.0.8
        assertEquals(
            setOf("nous", "openai-codex", "anthropic", "openrouter", "opencode-go", "google-ai-ultra"),
            ProviderCatalog.QUOTA_SUPPORTED_PROVIDERS,
        )
        assertTrue(ProviderCatalog.hasOfficialQuotaApi("openrouter"))
        assertFalse(ProviderCatalog.hasOfficialQuotaApi("deepseek"))
        assertFalse(ProviderCatalog.hasOfficialQuotaApi("baidu-qianfan"))
    }

    @Test
    fun tailoredBuildersAndRegionalSmartDefaultsMatchUpstreamContracts() {
        // Vertex AI dynamic endpoint builder
        assertEquals(
            "https://aiplatform.googleapis.com/v1beta1/projects/demo-proj/locations/global/endpoints/openapi",
            ProviderCatalog.buildVertexOpenAiEndpoint("demo-proj", "global"),
        )
        assertEquals(
            "https://us-central1-aiplatform.googleapis.com/v1beta1/projects/demo-proj/locations/us-central1/endpoints/openapi",
            ProviderCatalog.buildVertexOpenAiEndpoint("demo-proj", "us-central1"),
        )
        assertTrue(runCatching { ProviderCatalog.buildVertexOpenAiEndpoint("   ", "global") }.isFailure)

        // AWS Bedrock standard vs Mantle API-key endpoint
        assertEquals(
            "https://bedrock-runtime.us-east-1.amazonaws.com",
            ProviderCatalog.buildBedrockEndpoint("us-east-1", apiKeyMode = false),
        )
        assertEquals(
            "https://bedrock-mantle.eu-west-1.api.aws/openai/v1",
            ProviderCatalog.buildBedrockEndpoint("eu-west-1", apiKeyMode = true),
        )

        // Azure Foundry wire auto-detection
        assertEquals(
            Provider.API_MODE_ANTHROPIC_MESSAGES,
            ProviderCatalog.resolveAzureApiMode("https://res.services.ai.azure.com/anthropic"),
        )
        assertEquals(
            Provider.API_MODE_CODEX_RESPONSES,
            ProviderCatalog.resolveAzureApiMode("https://res.openai.azure.com/openai/v1", "gpt-5.4"),
        )
        assertEquals(
            Provider.API_MODE_CHAT_COMPLETIONS,
            ProviderCatalog.resolveAzureApiMode("https://res.services.ai.azure.com/models", "llama-3.3-70b"),
        )

        // Zhipu exact 4-endpoint auto-probe priority order
        assertEquals(
            listOf(
                "https://api.z.ai/api/coding/paas/v4",
                "https://open.bigmodel.cn/api/coding/paas/v4",
                "https://api.z.ai/api/paas/v4",
                "https://open.bigmodel.cn/api/paas/v4",
            ),
            ProviderCatalog.ZHIPU_PROBE_ENDPOINTS,
        )

        // Kimi / Moonshot Global, CN, and sk-kimi- auto-route
        val kimiGlobal = ProviderCatalog.resolveKimiConfiguration("sk-normal", chinaRegion = false)
        assertEquals("https://api.moonshot.ai/v1", kimiGlobal.baseUrl)
        assertEquals(Provider.API_MODE_CHAT_COMPLETIONS, kimiGlobal.apiMode)
        val kimiCn = ProviderCatalog.resolveKimiConfiguration("sk-normal", chinaRegion = true)
        assertEquals("https://api.moonshot.cn/v1", kimiCn.baseUrl)
        val kimiCoding = ProviderCatalog.resolveKimiConfiguration("sk-kimi-secret123", chinaRegion = true)
        assertEquals("https://api.kimi.com/coding", kimiCoding.baseUrl)
        assertEquals(Provider.API_MODE_ANTHROPIC_MESSAGES, kimiCoding.apiMode)
        assertEquals("https://api.kimi.com/coding/v1/models", kimiCoding.modelDiscoveryPath)
        assertEquals("gzip", kimiCoding.requiredHeaders["Accept-Encoding"])

        // Multi-region providers expose Global & CN variants
        val alibabaRegions = ProviderCatalog.byId("alibaba")!!.regions.map { it.id }.toSet()
        assertTrue(setOf("alibaba", "alibaba-cn", "alibaba-coding-plan", "alibaba-coding-plan-cn", "qwen-oauth").all { it in alibabaRegions })
        val minimaxRegions = ProviderCatalog.byId("minimax")!!.regions.map { it.id }.toSet()
        assertTrue(setOf("minimax", "minimax-cn", "minimax-oauth").all { it in minimaxRegions })
        val siliconRegions = ProviderCatalog.byId("siliconflow")!!.regions.map { it.id }.toSet()
        assertEquals(setOf("siliconflow", "siliconflow-cn"), siliconRegions)
        val volcRegions = ProviderCatalog.byId("volcengine")!!.regions.map { it.id }.toSet()
        assertEquals(setOf("volcengine", "volcengine-coding-plan", "byteplus"), volcRegions)
    }

    @Test
    fun localProviderApiModeAndNativeOllamaLmStudioDiscoveryWork() {
        val anthropicProxy =
            Provider(
                url = "https://api.minimax.io/anthropic".toHttpUrl(),
                model = "MiniMax-M3",
                key = "sk-test-minimax",
                apiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
            )
        val decoded = Provider.decode(anthropicProxy.encode())
        assertEquals(Provider.API_MODE_ANTHROPIC_MESSAGES, decoded.apiMode)
        assertEquals(Provider.API_MODE_ANTHROPIC_MESSAGES, Provider.detectApiMode("https://api.kimi.com/coding".toHttpUrl()))
        assertEquals(Provider.API_MODE_CODEX_RESPONSES, Provider.detectApiMode("https://api.x.ai/v1".toHttpUrl()))

        // Backward compat: stored JSON without apiMode defaults to chat_completions
        val legacyJson = anthropicProxy.encode().apply { remove("apiMode") }
        assertEquals(Provider.API_MODE_CHAT_COMPLETIONS, Provider.decode(legacyJson).apiMode)
        assertTrue(runCatching { anthropicProxy.copy(apiMode = "invalid_transport") }.isFailure)

        // Anthropic custom endpoint discovery headers
        val anthropicReq = ProviderModels.request(anthropicProxy)
        assertEquals("https://api.minimax.io/anthropic/v1/models", anthropicReq.url.toString())
        assertEquals("sk-test-minimax", anthropicReq.header("x-api-key"))
        assertEquals("2023-06-01", anthropicReq.header("anthropic-version"))

        val oauthAnthropic = anthropicProxy.copy(key = "sk-ant-oat01-token")
        val oauthReq = ProviderModels.request(oauthAnthropic)
        assertEquals("Bearer sk-ant-oat01-token", oauthReq.header("Authorization"))
        assertEquals("oauth-2025-04-20", oauthReq.header("anthropic-beta"))

        // Native Ollama /api/tags & /api/show thinking capability
        val ollamaTags = ProviderModels.ollamaTagsRequest("http://localhost:11434/v1".toHttpUrl())
        assertEquals("http://localhost:11434/api/tags", ollamaTags.url.toString())
        val ollamaShow = ProviderModels.ollamaShowRequest("http://localhost:11434/v1".toHttpUrl(), "qwen3:32b")
        assertEquals("http://localhost:11434/api/show", ollamaShow.url.toString())
        assertTrue(ProviderModels.decodeOllamaThinkingCapability("""{"capabilities":["completion","thinking"]}"""))
        assertFalse(ProviderModels.decodeOllamaThinkingCapability("""{"capabilities":["completion"]}"""))

        // Native LM Studio /api/v1/models & /api/v1/models/load
        val lmReq = ProviderModels.lmStudioModelsRequest("http://127.0.0.1:1234/v1".toHttpUrl())
        assertEquals("http://127.0.0.1:1234/api/v1/models", lmReq.url.toString())
        val lmLoad = ProviderModels.lmStudioLoadRequest("http://127.0.0.1:1234/v1".toHttpUrl(), "qwen/qwen3-14b")
        assertEquals("http://127.0.0.1:1234/api/v1/models/load", lmLoad.url.toString())
        val lmModels =
            ProviderModels.decodeLmStudioModels(
                """
                {
                  "models": [
                    {
                      "key": "qwen/qwen3-14b",
                      "state": "loaded",
                      "max_context_length": 131072,
                      "capabilities": {
                        "reasoning": { "allowed": true, "allowed_options": ["low", "medium", "high"] }
                      }
                    }
                  ]
                }
                """.trimIndent(),
            )
        assertEquals(1, lmModels.size)
        assertEquals("qwen/qwen3-14b", lmModels[0].id)
        assertTrue(lmModels[0].loaded)
        assertTrue(lmModels[0].supportsReasoning)
        assertEquals(listOf("low", "medium", "high"), lmModels[0].reasoningOptions)
        assertEquals(131072L, lmModels[0].maxContextLength)
    }

    @Test
    fun providerManagementClientHandlesCustomEndpointsValidateOAuthAndPool() =
        runTest {
            withHttpsServer { server, http ->
                val client = ProviderManagementClient(server.url("/"), http) { "work" }

                // 1. Custom endpoints list + upsert + activate + delete + validate
                server.enqueue(
                    jsonResponse(
                        """
                        {
                          "endpoints": [
                            {
                              "id": "qianfan",
                              "name": "百度千帆",
                              "base_url": "https://qianfan.baidubce.com/v2",
                              "model": "ernie-4.5-turbo-128k",
                              "models": ["ernie-4.5-turbo-128k"],
                              "api_mode": "chat_completions",
                              "context_length": 128000,
                              "discover_models": true,
                              "has_api_key": true,
                              "api_key_preview": "${'$'}{CUSTOM_QIANFAN_API_KEY}",
                              "is_current": false,
                              "source": "providers"
                            }
                          ],
                          "current": { "provider": "openrouter", "model": "anthropic/claude-sonnet-4.6", "base_url": "" }
                        }
                        """.trimIndent(),
                    ),
                )
                val listed = client.listCustomEndpoints()
                assertEquals(1, listed.endpoints.size)
                assertEquals("qianfan", listed.endpoints[0].id)
                assertEquals(128000, listed.endpoints[0].contextLength)
                assertEquals("/api/providers/custom-endpoints?profile=work", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(
                    jsonResponse(
                        """{"ok":true,"id":"qianfan","endpoints":[],"current":{"provider":"qianfan","model":"ernie-4.5","base_url":"https://qianfan.baidubce.com/v2"}}""",
                    ),
                )
                val draft =
                    CustomEndpointDraft(
                        id = "qianfan",
                        name = "百度千帆",
                        baseUrl = "https://qianfan.baidubce.com/v2",
                        model = "ernie-4.5",
                        apiKey = "bce-v3-secret-token",
                        apiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                        contextLength = 131072,
                        includeContextLength = true,
                        makeDefault = true,
                    )
                assertFalse(draft.toString().contains("bce-v3-secret-token"))
                val saved = client.upsertCustomEndpoint(draft)
                assertTrue(saved.ok)
                val upsertReq = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("POST", upsertReq.method)
                assertEquals("/api/providers/custom-endpoints?profile=work", upsertReq.path)
                val upsertBody = JSONObject(upsertReq.body.readUtf8())
                assertEquals("chat_completions", upsertBody.getString("api_mode"))
                assertEquals(131072, upsertBody.getInt("context_length"))
                assertTrue(upsertBody.getBoolean("make_default"))

                server.enqueue(jsonResponse("""{"ok":true,"provider":"qianfan","model":"ernie-4.5"}"""))
                val activated = client.activateCustomEndpoint("qianfan")
                assertTrue(activated.ok)
                assertEquals("qianfan", activated.provider)
                assertEquals("/api/providers/custom-endpoints/qianfan/activate?profile=work", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(
                    jsonResponse(
                        """{"ok":true,"reachable":true,"message":"","models":["m1"],"transport_checked":"anthropic_messages","resolved_base_url":"https://proxy.example/anthropic"}""",
                    ),
                )
                val validated = client.validateCustomEndpoint("https://proxy.example/anthropic", apiMode = "anthropic_messages")
                assertTrue(validated.ok)
                assertEquals("anthropic_messages", validated.transportChecked)
                assertEquals("/api/providers/custom-endpoints/validate", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(jsonResponse("""{"ok":true,"endpoints":[],"current":{"provider":"","model":"","base_url":""}}"""))
                client.deleteCustomEndpoint("qianfan")
                val delReq = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("DELETE", delReq.method)
                assertEquals("/api/providers/custom-endpoints/qianfan?profile=work", delReq.path)

                // 2. Provider key validate & env save
                server.enqueue(jsonResponse("""{"ok":true,"reachable":true,"message":""}"""))
                val keyCheck = client.validateProviderCredential("OPENROUTER_API_KEY", "sk-or-test-key")
                assertTrue(keyCheck.ok && keyCheck.reachable)
                assertEquals("/api/providers/validate", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                // 3. OAuth list, start, poll, submit, accounts, disconnect
                server.enqueue(
                    jsonResponse(
                        """
                        {
                          "providers": [
                            {
                              "id": "openai-codex",
                              "name": "OpenAI Codex",
                              "flow": "device_code",
                              "disconnectable": true,
                              "status": { "logged_in": false, "source": "openai_codex", "has_refresh_token": false }
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
                )
                val oauthList = client.listOAuthProviders()
                assertEquals(1, oauthList.size)
                assertEquals("openai-codex", oauthList[0].id)
                assertEquals("/api/providers/oauth?profile=work", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(
                    jsonResponse(
                        """{"session_id":"sess-42","flow":"device_code","user_code":"ABCD-1234","verification_url":"https://auth.openai.com/codex/device","expires_in":900,"poll_interval":5}""",
                    ),
                )
                val started = client.startOAuthLogin("openai-codex")
                assertEquals("sess-42", started.sessionId)
                assertEquals("ABCD-1234", started.userCode)
                assertEquals("/api/providers/oauth/openai-codex/start?profile=work", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(jsonResponse("""{"session_id":"sess-42","status":"approved","account_email":"u@example.com","model":"gpt-5.4"}"""))
                val polled = client.pollOAuthSession("openai-codex", "sess-42", waitSeconds = 5.0)
                assertEquals("approved", polled.status)
                assertEquals("gpt-5.4", polled.model)
                assertEquals("/api/providers/oauth/openai-codex/poll/sess-42?profile=work&wait=5.0", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(jsonResponse("""{"ok":true,"status":"approved","message":""}"""))
                assertTrue(client.submitOAuthCode("openrouter", "pkce-1", "auth-code-xyz").ok)
                assertEquals("/api/providers/oauth/openrouter/submit?profile=work", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(jsonResponse("""{"provider":"claude-code","accounts":[{"id":"acc1","label":"Work","status":"ready","is_current":true}]}"""))
                val accounts = client.listOAuthAccounts("claude-code")
                assertEquals(1, accounts.size)
                assertEquals("acc1", accounts[0].id)
                assertEquals("/api/providers/oauth/claude-code/accounts?profile=work", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(jsonResponse("""{"ok":true,"provider":"claude-code"}"""))
                assertTrue(client.removeOAuthAccount("claude-code", "acc1"))
                val removeAccReq = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("DELETE", removeAccReq.method)
                assertEquals("/api/providers/oauth/claude-code/accounts/acc1?profile=work", removeAccReq.path)

                // 4. Multi-credential pool CRUD (1-based index)
                server.enqueue(
                    jsonResponse(
                        """
                        {
                          "providers": [
                            {
                              "provider": "openrouter",
                              "entries": [
                                { "index": 1, "id": "a1b2c3", "label": "Primary", "auth_type": "api_key", "source": "env", "request_count": 12, "token_preview": "sk-or-...99" },
                                { "index": 2, "id": "d4e5f6", "label": "Backup", "auth_type": "api_key", "source": "manual", "request_count": 3, "token_preview": "sk-or-...88" }
                              ]
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
                )
                val pool = client.listCredentialPool()
                assertEquals(1, pool.size)
                assertEquals(2, pool[0].entries.size)
                assertEquals(2, pool[0].entries[1].index)
                assertEquals("/api/credentials/pool?profile=work", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(jsonResponse("""{"ok":true,"provider":"openrouter","count":3}"""))
                val addedPool = client.addCredentialPoolEntry("openrouter", "sk-or-new-real-key", "Third")
                assertEquals(3, addedPool.count)
                assertEquals("/api/credentials/pool?profile=work", server.takeRequest(2, TimeUnit.SECONDS)!!.path)

                server.enqueue(jsonResponse("""{"ok":true,"provider":"openrouter","count":2,"cleaned":["manual"],"hints":[]}"""))
                val removedPool = client.removeCredentialPoolEntry("openrouter", 2)
                assertEquals(2, removedPool.count)
                val removePoolReq = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("DELETE", removePoolReq.method)
                assertEquals("/api/credentials/pool/openrouter/2?profile=work", removePoolReq.path)
            }
        }

    @Test
    fun providerManagementClientRejectsRedactedPreviewsAndInvalidSegments() =
        runTest {
            withHttpsServer { server, http ->
                val client = ProviderManagementClient(server.url("/"), http)
                assertTrue(runCatching { client.saveProviderEnvVar("OPENAI_API_KEY", "***") }.isFailure)
                assertTrue(runCatching { client.saveProviderEnvVar("OPENAI_API_KEY", "\${OPENAI_API_KEY}") }.isFailure)
                assertTrue(runCatching { client.addCredentialPoolEntry("openrouter", "...abcd") }.isFailure)
                assertTrue(runCatching { client.removeCredentialPoolEntry("openrouter", 0) }.isFailure)
                assertTrue(runCatching { client.deleteCustomEndpoint("../etc") }.isFailure)
                assertTrue(
                    runCatching {
                        client.upsertCustomEndpoint(
                            CustomEndpointDraft(
                                name = "Bad",
                                baseUrl = "https://example.com/v1",
                                model = "m1",
                                apiKey = "***",
                            ),
                        )
                    }.isFailure,
                )
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun oauthPollActionHandlesSlowDownBackoffAndRetryableTransientErrors() {
        val slowDown =
            nextOAuthPollAction(
                OAuthPollResult(sessionId = "s1", status = "slow_down"),
                currentIntervalSeconds = 5,
            )
        assertEquals(OAuthPollAction.Continue(10), slowDown)

        val slowDownReason =
            nextOAuthPollAction(
                OAuthPollResult(sessionId = "s1", status = "error", reason = "slow_down", retryAfterSeconds = 12),
                currentIntervalSeconds = 5,
            )
        assertEquals(OAuthPollAction.Continue(12), slowDownReason)

        val retryableTransient =
            nextOAuthPollAction(
                OAuthPollResult(sessionId = "s1", status = "error", retryable = true, retryAfterSeconds = 8),
                currentIntervalSeconds = 5,
            )
        assertEquals(OAuthPollAction.Continue(8), retryableTransient)

        assertEquals(
            OAuthPollAction.Approved,
            nextOAuthPollAction(OAuthPollResult(sessionId = "s1", status = "approved"), 5),
        )

        val denied =
            nextOAuthPollAction(
                OAuthPollResult(sessionId = "s1", status = "denied", retryable = true, errorMessage = "用户拒绝"),
                5,
            )
        assertTrue(denied is OAuthPollAction.TerminalFailure)
    }

    @Test
    fun saveProviderConfigPatchPersistsCloudAndRegionalProviderFields() =
        runTest {
            withHttpsServer { server, http ->
                val client = ProviderManagementClient(server.url("/"), http) { "work" }
                server.enqueue(jsonResponse("""{"ok":true}"""))
                client.saveProviderConfigPatch(
                    JSONObject()
                        .put("bedrock", JSONObject().put("region", "eu-west-1").put("geo_prefix", "eu."))
                        .put(
                            "providers",
                            JSONObject().put(
                                "azure-foundry",
                                JSONObject()
                                    .put("base_url", "https://res.services.ai.azure.com/models")
                                    .put("auth_mode", "entra_id")
                                    .put("api_mode", "codex_responses")
                                    .put("api_version", "2024-10-21"),
                            ),
                        ),
                )
                val req = server.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("PUT", req.method)
                assertEquals("/api/config?profile=work", req.path)
                val sent = JSONObject(req.body.readUtf8())
                assertEquals("work", sent.getString("profile"))
                val cfg = sent.getJSONObject("config")
                assertEquals("eu.", cfg.getJSONObject("bedrock").getString("geo_prefix"))
                val azure = cfg.getJSONObject("providers").getJSONObject("azure-foundry")
                assertEquals("entra_id", azure.getString("auth_mode"))
                assertEquals("codex_responses", azure.getString("api_mode"))
                assertEquals("2024-10-21", azure.getString("api_version"))

                assertTrue(runCatching { client.saveProviderConfigPatch(JSONObject()) }.isFailure)
            }
        }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse().addHeader("Content-Type", "application/json").setBody(body)

    private suspend fun withHttpsServer(block: suspend (MockWebServer, OkHttpClient) -> Unit) {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val http = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.start()
            block(server, http)
        }
    }
}
