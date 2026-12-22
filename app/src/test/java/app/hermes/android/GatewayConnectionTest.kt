package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

class GatewayConnectionTest {
    private val origin = "https://gateway-host.invalid/".toHttpUrl()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val replies = ConcurrentLinkedQueue<Pair<Int, String>>()

    private data class RecordedRequest(
        val method: String,
        val path: String,
        val query: String?,
        val body: String?,
        val cacheControl: String?,
        val oneShot: Boolean,
        val hasWriteGuard: Boolean,
    )

    private val client =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                val request: Request = chain.request()
                verifyNativeWriteGuard(request)
                val bodyText =
                    request.body?.let { reqBody ->
                        val buffer = Buffer()
                        reqBody.writeTo(buffer)
                        buffer.readUtf8()
                    }
                requests.add(
                    RecordedRequest(
                        method = request.method,
                        path = request.url.encodedPath,
                        query = request.url.encodedQuery,
                        body = bodyText,
                        cacheControl = request.header("Cache-Control"),
                        oneShot = request.body?.isOneShot() == true,
                        hasWriteGuard = request.tag(NativeWriteGuard::class.java) != null,
                    ),
                )
                val (code, body) = replies.remove()
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("")
                    .body(body.toResponseBody())
                    .build()
            }.build()

    @Test
    fun hermesCloudUrlDetectionMatchesProductionAndStagingOnly() {
        assertTrue(isHermesCloudUrl("https://my-bot.agents.nousresearch.com"))
        assertTrue(isHermesCloudUrl("https://demo.agents.staging-nousresearch.com/"))
        assertFalse(isHermesCloudUrl("http://my-bot.agents.nousresearch.com"))
        assertFalse(isHermesCloudUrl("https://agents.nousresearch.com.evil.example"))
        assertFalse(isHermesCloudUrl("https://hermes.selfhosted.example"))
        assertFalse(isHermesCloudUrl(null))
    }

    @Test
    fun hostedCloudAgentsListStartConnectAndMintTokenPreserveSecretBoundaries() =
        runBlocking {
            val cloud = MultiServerAndCloudClient(origin, client)

            replies.add(
                200 to
                    """
                    {
                      "agents": [
                        {
                          "id": "agent-1",
                          "name": "云端助手",
                          "status": "sleeping",
                          "asleep": true,
                          "dashboardUrl": "https://agent-1.agents.nousresearch.com",
                          "token": "must-be-stripped",
                          "secret": "hidden"
                        }
                      ]
                    }
                    """.trimIndent(),
            )
            val listed = cloud.fetchCloudAgents(org = "nous", account = "acc-1")
            assertTrue(listed.supported)
            assertEquals(1, listed.agents.size)
            assertEquals("agent-1", listed.agents.single().id)
            assertTrue(listed.agents.single().asleep)
            assertTrue(listed.agents.single().isCloudManaged)
            assertEquals("/api/cloud/agents", requests.last().path)
            assertEquals("org=nous&account=acc-1", requests.last().query)

            replies.add(
                200 to
                    """{"ok":true,"status":"starting","dashboard_url":"https://agent-1.agents.nousresearch.com","message":"waking"}""",
            )
            val started = cloud.startCloudAgent("agent-1", account = "acc-1")
            assertTrue(started.ok)
            assertEquals("starting", started.status)
            assertEquals("POST", requests.last().method)
            assertEquals("/api/cloud/agents/agent-1/start", requests.last().path)
            assertTrue(requests.last().oneShot)

            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "status": "connected",
                      "connectionId": "gw-cloud-1",
                      "dashboardUrl": "https://agent-1.agents.nousresearch.com"
                    }
                    """.trimIndent(),
            )
            val connected = cloud.connectCloudAgent("agent-1")
            assertTrue(connected.ok)
            assertEquals("gw-cloud-1", connected.connectionId)
            assertEquals("/api/cloud/agents/agent-1/connect", requests.last().path)

            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "token": "ephemeral-pass-xyz",
                      "dashboard_url": "https://agent-1.agents.nousresearch.com",
                      "expires_at": "2026-12-22T14:00:00Z",
                      "private_key": "must-drop"
                    }
                    """.trimIndent(),
            )
            val pass = cloud.mintCloudAgentToken("agent-1", actorType = "mobile")
            assertEquals("ephemeral-pass-xyz", pass.token)
            assertEquals("2026-12-22T14:00:00Z", pass.expiresAt)
            assertFalse(pass.toString().contains("ephemeral-pass-xyz"))
            assertEquals("/api/cloud/agents/agent-1/token", requests.last().path)
            assertTrue(requests.all { it.hasWriteGuard && it.cacheControl == "no-store" })

            // Path traversal IDs are rejected before touching the network.
            val badIdError = runCatching { cloud.startCloudAgent("../etc/passwd") }.exceptionOrNull()
            assertTrue(badIdError is IllegalArgumentException)
            val dotError = runCatching { cloud.mintCloudAgentToken("..") }.exceptionOrNull()
            assertTrue(dotError is IllegalArgumentException)
        }

    @Test
    fun savedGatewaysCrudLaunchModePrimaryAndTestProbeWorkEndToEnd() =
        runBlocking {
            val gw = GatewayConnectionClient(origin, client)

            val sampleRegistryJson =
                """
                {
                  "ok": true,
                  "registry": {
                    "primaryId": "gw-prod",
                    "lastUsedId": "gw-ssh",
                    "launchMode": "primary",
                    "revision": 7,
                    "connections": [
                      {
                        "id": "gw-prod",
                        "label": "生产集群",
                        "kind": "url",
                        "url": "https://prod.example.com",
                        "hasToken": true,
                        "tokenPreview": "herm…9a",
                        "token": "secret-must-be-dropped",
                        "oauth": {"connected": true, "provider": "nous", "accountLabel": "dev@example.com"}
                      },
                      {
                        "id": "gw-ssh",
                        "label": "开发机 SSH",
                        "kind": "ssh",
                        "ssh": {"host": "10.0.0.8", "port": 2222, "user": "hermes", "remote_port": 8642, "private_key": "never-read"}
                      }
                    ]
                  }
                }
                """.trimIndent()

            replies.add(200 to sampleRegistryJson)
            val listed = gw.listConnections()
            assertEquals(2, listed.connections.size)
            assertEquals(GatewayLaunchMode.PRIMARY, listed.launchMode)
            assertEquals("gw-prod", listed.primaryId)
            assertEquals("gw-ssh", listed.lastUsedId)
            assertEquals(7L, listed.revision)
            val prod = listed.connections[0]
            assertTrue(prod.isPrimary)
            assertTrue(prod.hasToken)
            assertEquals("herm…9a", prod.tokenPreview)
            assertFalse(prod.toString().contains("secret-must-be-dropped"))
            assertEquals(true, prod.oauth?.connected)
            val sshConn = listed.connections[1]
            assertEquals(GatewayConnectionKind.SSH, sshConn.kind)
            assertEquals("hermes@10.0.0.8:2222", sshConn.ssh?.displayTarget)
            assertEquals(8642, sshConn.ssh?.remotePort)

            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "connection": {
                        "id": "gw-new",
                        "label": "新节点",
                        "kind": "url",
                        "url": "https://new.example.com"
                      },
                      "registry": {
                        "connections": [
                          {
                            "id": "gw-new",
                            "label": "新节点",
                            "kind": "url",
                            "url": "https://new.example.com"
                          }
                        ]
                      }
                    }
                    """.trimIndent(),
            )
            val saved =
                gw.saveConnection(
                    GatewayConnectionDraft(
                        label = "新节点",
                        kind = GatewayConnectionKind.URL,
                        url = "new.example.com",
                        token = "tok-123",
                    ),
                )
            assertEquals("gw-new", saved.connection?.id)
            assertEquals("POST", requests.last().method)
            assertEquals("/api/gateway-connections", requests.last().path)
            val saveBody = JSONObject(requireNotNull(requests.last().body))
            assertEquals("https://new.example.com", saveBody.getString("url"))
            assertEquals("tok-123", saveBody.getString("token"))

            replies.add(200 to """{"ok":true,"registry":{"launchMode":"ask","connections":[]}}""")
            val modeRes = gw.setLaunchMode(GatewayLaunchMode.ASK)
            assertEquals(GatewayLaunchMode.ASK, modeRes.launchMode)
            assertEquals("/api/gateway-connections/launch-mode", requests.last().path)

            replies.add(200 to """{"ok":true,"registry":{"lastUsedId":"gw-prod","connections":[]}}""")
            gw.recordLastUsed("gw-prod")
            assertEquals("/api/gateway-connections/last-used", requests.last().path)

            replies.add(200 to """{"ok":true,"registry":{"primaryId":"gw-ssh","connections":[]}}""")
            gw.setPrimary("gw-ssh")
            assertEquals("/api/gateway-connections/gw-ssh/primary", requests.last().path)

            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "reachable": true,
                      "latency_ms": 42,
                      "version": "1.0.8",
                      "gateway_running": true,
                      "capabilities": ["session_authority", "groups"]
                    }
                    """.trimIndent(),
            )
            val probe = gw.testConnection("gw-prod")
            assertTrue(probe.ok && probe.reachable)
            assertEquals(42L, probe.latencyMs)
            assertEquals("1.0.8", probe.version)
            assertEquals(setOf("session_authority", "groups"), probe.capabilities)
            assertEquals("/api/gateway-connections/gw-prod/test", requests.last().path)

            replies.add(200 to """{"ok":true,"registry":{"connections":[]}}""")
            gw.deleteConnection("gw-new")
            assertEquals("DELETE", requests.last().method)
            assertEquals("/api/gateway-connections/gw-new", requests.last().path)
        }

    @Test
    fun gatewayOAuthAndSshSubRoutesEnforceHttpsAndStrictValidation() =
        runBlocking {
            val gw = GatewayConnectionClient(origin, client)

            replies.add(200 to """{"oauth":{"connected":false,"provider":"nous"}}""")
            assertFalse(gw.getOAuthStatus("gw-1").connected)
            assertEquals("/api/gateway-connections/gw-1/oauth", requests.last().path)

            // Reject insecure http:// authorize_url from a compromised or misconfigured server.
            replies.add(200 to """{"authorize_url":"http://insecure.example/auth"}""")
            val insecureErr = runCatching { gw.startOAuth("gw-1") }.exceptionOrNull()
            assertEquals(502, (insecureErr as? ApiException)?.httpCode)

            replies.add(
                200 to
                    """{"authorize_url":"https://portal.nousresearch.com/oauth/authorize?client_id=x","state":"st-1","provider":"nous"}""",
            )
            val started = gw.startOAuth("gw-1", redirectUri = "http://127.0.0.1:4312/cb")
            assertEquals("portal.nousresearch.com", started.authorizeUrl.host)
            assertEquals("st-1", started.state)
            assertEquals("/api/gateway-connections/gw-1/oauth/start", requests.last().path)

            replies.add(200 to """{"ok":true,"oauth":{"connected":true,"provider":"nous","accountLabel":"alice"}}""")
            val completed = gw.completeOAuth("gw-1", code = "auth-code-9", state = "st-1")
            assertTrue(completed.connected)
            assertEquals("alice", completed.accountLabel)
            assertEquals("/api/gateway-connections/gw-1/oauth/complete", requests.last().path)

            replies.add(200 to """{"ok":true,"oauth":{"connected":false}}""")
            assertFalse(gw.revokeOAuth("gw-1").connected)
            assertEquals("DELETE", requests.last().method)
            assertEquals("/api/gateway-connections/gw-1/oauth", requests.last().path)

            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "ssh": {
                        "host": "dev.internal",
                        "port": 22,
                        "user": "ops",
                        "remote_port": 8642,
                        "proxy_jump": "bastion.internal"
                      }
                    }
                    """.trimIndent(),
            )
            val sshSaved =
                gw.saveSshConfig(
                    "gw-ssh",
                    GatewaySshConfig(
                        host = "dev.internal",
                        port = 22,
                        username = "ops",
                        remotePort = 8642,
                        proxyJump = "bastion.internal",
                    ),
                )
            assertEquals("ops@dev.internal", sshSaved.displayTarget)
            assertEquals("bastion.internal", sshSaved.proxyJump)
            assertEquals("/api/gateway-connections/gw-ssh/ssh", requests.last().path)

            replies.add(200 to """{"ssh":{"host":"dev.internal","port":22,"user":"ops"}}""")
            assertNotNull(gw.getSshConfig("gw-ssh"))

            replies.add(200 to """{"ok":true}""")
            assertTrue(gw.deleteSshConfig("gw-ssh"))
            assertEquals("DELETE", requests.last().method)
            assertEquals("/api/gateway-connections/gw-ssh/ssh", requests.last().path)

            // Reject invalid SSH port & host injection.
            assertTrue(runCatching { validateGatewaySshConfig(GatewaySshConfig("bad host;rm", 22)) }.isFailure)
            assertTrue(runCatching { validateGatewaySshConfig(GatewaySshConfig("ok.host", 70_000)) }.isFailure)
            assertTrue(runCatching { gw.deleteConnection("../root") }.isFailure)
        }

    @Test
    fun launchResolverHonorsPrimaryLastUsedAskAndFallbacks() {
        val local = SavedGatewayConnection("local", "本机", GatewayConnectionKind.LOCAL)
        val prod = SavedGatewayConnection("prod", "生产", GatewayConnectionKind.URL, isPrimary = true)
        val staging = SavedGatewayConnection("staging", "预发", GatewayConnectionKind.URL)

        val regPrimary =
            GatewayConnectionsRegistry(
                connections = listOf(local, prod, staging),
                primaryId = "prod",
                lastUsedId = "staging",
                launchMode = GatewayLaunchMode.PRIMARY,
            )
        assertEquals("prod", GatewayLaunchResolver.resolveStartupTarget(regPrimary, "local")?.id)

        val regLastUsed = regPrimary.copy(launchMode = GatewayLaunchMode.LAST_USED)
        assertEquals("staging", GatewayLaunchResolver.resolveStartupTarget(regLastUsed, "local")?.id)

        val regAsk = regPrimary.copy(launchMode = GatewayLaunchMode.ASK)
        assertNull(GatewayLaunchResolver.resolveStartupTarget(regAsk, "local"))

        // If lastUsed was deleted, LAST_USED falls back cleanly to primary, then local fallback.
        val regDeletedLast =
            GatewayConnectionsRegistry(
                connections = listOf(local, prod),
                primaryId = "prod",
                lastUsedId = "deleted-id",
                launchMode = GatewayLaunchMode.LAST_USED,
            )
        assertEquals("prod", GatewayLaunchResolver.resolveStartupTarget(regDeletedLast, "local")?.id)
    }

    @Test
    fun deleteRoutesHandle204NoContentAndEmptyBodiesCleanly() =
        runBlocking {
            val gw = GatewayConnectionClient(origin, client)

            replies.add(204 to "")
            val deleted = gw.deleteConnection("gw-204")
            assertTrue(deleted.connections.isEmpty())
            assertEquals("DELETE", requests.last().method)
            assertEquals("/api/gateway-connections/gw-204", requests.last().path)

            replies.add(204 to "")
            assertFalse(gw.revokeOAuth("gw-204").connected)
            assertEquals("/api/gateway-connections/gw-204/oauth", requests.last().path)

            replies.add(204 to "")
            assertTrue(gw.deleteSshConfig("gw-204"))
            assertEquals("/api/gateway-connections/gw-204/ssh", requests.last().path)

            replies.add(200 to "   ")
            assertTrue(gw.deleteSshConfig("gw-empty-200"))
        }
}
