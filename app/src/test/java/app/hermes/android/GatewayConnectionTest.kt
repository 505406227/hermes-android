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
import java.io.IOException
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
    fun savedGatewaysCrudLaunchModePrimaryAndTestProbeMatchLiveV108WireContract() =
        runBlocking {
            val gw = GatewayConnectionClient(origin, client)

            // Exact live Hermes v1.0.8 GET /api/gateway-connections shape (top-level public_registry,
            // kind="remote", tokenSet, flat SSH fields, launchMode="primary"|"last-used").
            val liveV108RegistryJson =
                """
                {
                  "version": 2,
                  "primary": "gw-prod",
                  "launchMode": "primary",
                  "lastUsed": "gw-ssh",
                  "secureTokenStorage": true,
                  "connections": [
                    {
                      "id": "local",
                      "kind": "local",
                      "label": "This device",
                      "tokenSet": false,
                      "tokenPreview": null,
                      "headerNames": []
                    },
                    {
                      "id": "gw-prod",
                      "kind": "remote",
                      "label": "生产集群",
                      "url": "https://prod.example.com",
                      "authMode": "token",
                      "tokenSet": true,
                      "tokenPreview": "...9a0b1c",
                      "token": "secret-must-be-dropped",
                      "headerNames": ["X-Custom"]
                    },
                    {
                      "id": "gw-ssh",
                      "kind": "ssh",
                      "label": "开发机 SSH",
                      "host": "10.0.0.8",
                      "port": 2222,
                      "user": "hermes",
                      "keyPath": "~/.ssh/id_ed25519",
                      "remoteHermesPath": "/usr/local/bin/hermes",
                      "remoteProfile": "work",
                      "tokenSet": false,
                      "tokenPreview": null,
                      "headerNames": []
                    }
                  ],
                  "quarantined": []
                }
                """.trimIndent()

            replies.add(200 to liveV108RegistryJson)
            val listed = gw.listConnections()
            assertFalse(listed.surfaceUnsupported)
            assertEquals(3, listed.connections.size)
            assertEquals(GatewayLaunchMode.PRIMARY, listed.launchMode)
            assertEquals("gw-prod", listed.primaryId)
            assertEquals("gw-ssh", listed.lastUsedId)
            val prod = listed.connections[1]
            assertEquals(GatewayConnectionKind.URL, prod.kind)
            assertEquals("remote", prod.kind.wireValue)
            assertEquals("token", prod.authMode)
            assertTrue(prod.isPrimary)
            assertTrue(prod.hasToken)
            assertEquals("...9a0b1c", prod.tokenPreview)
            assertFalse(prod.toString().contains("secret-must-be-dropped"))
            val sshConn = listed.connections[2]
            assertEquals(GatewayConnectionKind.SSH, sshConn.kind)
            assertEquals("hermes@10.0.0.8:2222", sshConn.ssh?.displayTarget)
            assertEquals("~/.ssh/id_ed25519", sshConn.ssh?.identityFile)
            assertEquals("/usr/local/bin/hermes", sshConn.ssh?.remoteHermesPath)
            assertEquals("work", sshConn.ssh?.remoteProfile)
            assertFalse(sshConn.hasToken)

            // POST /api/gateway-connections for remote MUST send kind="remote" (never "url").
            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "connection": {
                        "id": "gw-new",
                        "label": "新节点",
                        "kind": "remote",
                        "url": "https://new.example.com",
                        "authMode": "token",
                        "tokenSet": true,
                        "tokenPreview": "set",
                        "headerNames": []
                      },
                      "registry": {
                        "version": 2,
                        "primary": "local",
                        "launchMode": "primary",
                        "lastUsed": "local",
                        "connections": [
                          {
                            "id": "gw-new",
                            "label": "新节点",
                            "kind": "remote",
                            "url": "https://new.example.com",
                            "authMode": "token",
                            "tokenSet": true,
                            "tokenPreview": "set"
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
            assertTrue(saved.connection?.hasToken == true)
            assertEquals("POST", requests.last().method)
            assertEquals("/api/gateway-connections", requests.last().path)
            val saveBody = JSONObject(requireNotNull(requests.last().body))
            assertEquals("remote", saveBody.getString("kind"))
            assertEquals("https://new.example.com", saveBody.getString("url"))
            assertEquals("token", saveBody.getString("authMode"))
            assertEquals("tok-123", saveBody.getString("token"))

            // POST /api/gateway-connections for SSH sends flat host/port/user/keyPath matching v1.0.8.
            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "connection": {
                        "id": "gw-ssh-new",
                        "label": "Dev SSH",
                        "kind": "ssh",
                        "host": "dev.internal",
                        "port": 2200,
                        "user": "ops",
                        "keyPath": "~/.ssh/ops_ed25519",
                        "tokenSet": false
                      },
                      "registry": {
                        "version": 2,
                        "primary": "local",
                        "launchMode": "primary",
                        "lastUsed": "local",
                        "connections": []
                      }
                    }
                    """.trimIndent(),
            )
            gw.saveConnection(
                GatewayConnectionDraft(
                    label = "Dev SSH",
                    kind = GatewayConnectionKind.SSH,
                    ssh =
                        GatewaySshConfig(
                            host = "dev.internal",
                            port = 2200,
                            username = "ops",
                            identityFile = "~/.ssh/ops_ed25519",
                        ),
                ),
            )
            val sshSaveBody = JSONObject(requireNotNull(requests.last().body))
            assertEquals("ssh", sshSaveBody.getString("kind"))
            assertEquals("dev.internal", sshSaveBody.getString("host"))
            assertEquals(2200, sshSaveBody.getInt("port"))
            assertEquals("ops", sshSaveBody.getString("user"))
            assertEquals("~/.ssh/ops_ed25519", sshSaveBody.getString("keyPath"))

            // POST /api/gateway-connections/launch-mode MUST send "last-used" (hyphen) or "primary".
            replies.add(200 to """{"ok":true,"registry":{"launchMode":"last-used","connections":[]}}""")
            val modeRes = gw.setLaunchMode(GatewayLaunchMode.LAST_USED)
            assertEquals(GatewayLaunchMode.LAST_USED, modeRes.launchMode)
            assertEquals("/api/gateway-connections/launch-mode", requests.last().path)
            assertEquals("last-used", JSONObject(requireNotNull(requests.last().body)).getString("mode"))
            assertEquals(listOf("last-used", "primary"), GatewayLaunchMode.entries.map { it.wireValue })
            assertEquals(GatewayLaunchMode.LAST_USED, GatewayLaunchMode.fromWire("last-used"))
            assertEquals(GatewayLaunchMode.LAST_USED, GatewayLaunchMode.fromWire("last_used"))
            assertEquals(GatewayLaunchMode.PRIMARY, GatewayLaunchMode.fromWire("primary"))

            replies.add(200 to """{"ok":true,"registry":{"lastUsed":"gw-prod","connections":[]}}""")
            gw.recordLastUsed("gw-prod")
            assertEquals("/api/gateway-connections/last-used", requests.last().path)
            assertEquals("gw-prod", JSONObject(requireNotNull(requests.last().body)).getString("id"))

            replies.add(200 to """{"ok":true,"registry":{"primary":"gw-ssh","connections":[]}}""")
            gw.setPrimary("gw-ssh")
            assertEquals("/api/gateway-connections/gw-ssh/primary", requests.last().path)

            // Live v1.0.8 POST /api/gateway-connections/{id}/test returns {ok, baseUrl, version}.
            replies.add(
                200 to """{"ok":true,"baseUrl":"https://prod.example.com","version":"1.0.8"}""",
            )
            val probe = gw.testConnection("gw-prod")
            assertTrue(probe.ok && probe.reachable)
            assertFalse(probe.surfaceUnsupported)
            assertEquals("1.0.8", probe.version)
            assertEquals("https://prod.example.com", probe.baseUrl)
            assertEquals("/api/gateway-connections/gw-prod/test", requests.last().path)

            replies.add(200 to """{"ok":true,"registry":{"connections":[]}}""")
            gw.deleteConnection("gw-new")
            assertEquals("DELETE", requests.last().method)
            assertEquals("/api/gateway-connections/gw-new", requests.last().path)
        }

    @Test
    fun gatewayOAuthAndSshSubRoutesMatchLiveV108AndEnforceValidation() =
        runBlocking {
            val gw = GatewayConnectionClient(origin, client)

            // Exact live v1.0.8 GET .../oauth (signed out: camelCase signedIn/userId/numeric expiresAt=0).
            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "signedIn": false,
                      "provider": "",
                      "userId": "",
                      "expiresAt": 0,
                      "pending": false,
                      "pendingAttemptIds": [],
                      "completedAttemptIds": []
                    }
                    """.trimIndent(),
            )
            val signedOut = gw.getOAuthStatus("gw-1")
            assertFalse(signedOut.connected)
            assertFalse(signedOut.surfaceUnsupported)
            assertNull(signedOut.provider)
            assertNull(signedOut.userId)
            assertNull(signedOut.expiresAt)
            assertNull(signedOut.expiresAtEpochSeconds)
            assertEquals("/api/gateway-connections/gw-1/oauth", requests.last().path)

            // Exact live v1.0.8 GET .../oauth (signed in: camelCase signedIn=true, userId, numeric expiresAt).
            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "signedIn": true,
                      "provider": "nous",
                      "userId": "usr_42",
                      "expiresAt": 1798000000,
                      "pending": true
                    }
                    """.trimIndent(),
            )
            val signedIn = gw.getOAuthStatus("gw-1")
            assertTrue(signedIn.connected)
            assertEquals("nous", signedIn.provider)
            assertEquals("usr_42", signedIn.userId)
            assertEquals("usr_42", signedIn.accountLabel)
            assertEquals("1798000000", signedIn.expiresAt)
            assertEquals(1798000000L, signedIn.expiresAtEpochSeconds)
            assertTrue(signedIn.pending)

            // Snake_case fallback compatibility on GET .../oauth.
            replies.add(
                200 to
                    """
                    {
                      "signed_in": true,
                      "provider": "nous",
                      "user_id": "usr_legacy",
                      "account_label": "alice@example.com",
                      "expires_at": "2026-12-22T14:00:00Z",
                      "can_refresh": true
                    }
                    """.trimIndent(),
            )
            val legacyOAuth = gw.getOAuthStatus("gw-1")
            assertTrue(legacyOAuth.connected)
            assertEquals("usr_legacy", legacyOAuth.userId)
            assertEquals("alice@example.com", legacyOAuth.accountLabel)
            assertEquals("2026-12-22T14:00:00Z", legacyOAuth.expiresAt)
            assertTrue(legacyOAuth.canRefresh)

            // Reject insecure http:// authorizeUrl from a compromised or misconfigured server.
            replies.add(200 to """{"ok":true,"authorizeUrl":"http://insecure.example/auth"}""")
            val insecureErr = runCatching { gw.startOAuth("gw-1") }.exceptionOrNull()
            assertEquals(502, (insecureErr as? ApiException)?.httpCode)

            // Exact live v1.0.8 POST .../oauth/start passes {"provider": ...} and parses camelCase fields.
            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "attemptId": "att-7",
                      "authorizeUrl": "https://portal.nousresearch.com/auth/native/authorize?state=st-1&provider=nous",
                      "redirectUri": "http://127.0.0.1:8642/webapp/gateway-connections/oauth/callback",
                      "expiresAt": 1798000600
                    }
                    """.trimIndent(),
            )
            val started = gw.startOAuth("gw-1", provider = "nous")
            assertEquals("portal.nousresearch.com", started.authorizeUrl.host)
            assertEquals("st-1", started.state)
            assertEquals("nous", started.provider)
            assertEquals("att-7", started.attemptId)
            assertEquals("http://127.0.0.1:8642/webapp/gateway-connections/oauth/callback", started.redirectUri)
            assertEquals(1798000600L, started.expiresAtEpochSeconds)
            assertEquals("/api/gateway-connections/gw-1/oauth/start", requests.last().path)
            assertEquals("nous", JSONObject(requireNotNull(requests.last().body)).getString("provider"))

            // Exact live v1.0.8 POST .../oauth/complete sends {"url": "<redirect-url>"} (NOT {"code", "state"}).
            val callbackUrl = "http://127.0.0.1:8642/webapp/gateway-connections/oauth/callback?code=auth-code-9&state=st-1"
            replies.add(
                200 to """{"ok":true,"connectionId":"gw-1","provider":"nous","userId":"usr_42"}""",
            )
            val completed = gw.completeOAuth("gw-1", redirectUrl = callbackUrl)
            assertTrue(completed.connected)
            assertEquals("nous", completed.provider)
            assertEquals("usr_42", completed.userId)
            assertEquals("usr_42", completed.accountLabel)
            assertEquals("/api/gateway-connections/gw-1/oauth/complete", requests.last().path)
            val completeBody = JSONObject(requireNotNull(requests.last().body))
            assertEquals(callbackUrl, completeBody.getString("url"))
            assertFalse(completeBody.has("code"))
            assertFalse(completeBody.has("state"))

            // Reject invalid non-URL callback string before touching the network.
            assertTrue(runCatching { gw.completeOAuth("gw-1", redirectUrl = "not-a-url") }.isFailure)

            replies.add(200 to """{"ok":true}""")
            assertFalse(gw.revokeOAuth("gw-1").connected)
            assertEquals("DELETE", requests.last().method)
            assertEquals("/api/gateway-connections/gw-1/oauth", requests.last().path)

            // Exact live v1.0.8 GET / POST / DELETE .../ssh tunnel status / bring-up / disconnect semantics.
            replies.add(200 to """{"ok":true,"connected":false}""")
            val tunnelDown = gw.getSshTunnelStatus("gw-ssh")
            assertFalse(tunnelDown.connected)
            assertFalse(tunnelDown.surfaceUnsupported)
            assertEquals("GET", requests.last().method)
            assertEquals("/api/gateway-connections/gw-ssh/ssh", requests.last().path)

            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "connected": true,
                      "localPort": 54321,
                      "remotePort": 8642,
                      "pid": 9876,
                      "reused": false,
                      "hermesVersion": "1.0.8",
                      "host": "dev.internal"
                    }
                    """.trimIndent(),
            )
            val tunnelUp = gw.connectSshTunnel("gw-ssh")
            assertTrue(tunnelUp.connected)
            assertEquals("dev.internal", tunnelUp.host)
            assertEquals(54321, tunnelUp.localPort)
            assertEquals(8642, tunnelUp.remotePort)
            assertEquals(9876L, tunnelUp.pid)
            assertEquals("1.0.8", tunnelUp.hermesVersion)
            assertEquals("POST", requests.last().method)
            assertEquals("/api/gateway-connections/gw-ssh/ssh", requests.last().path)

            replies.add(200 to """{"ok":true,"disconnected":true}""")
            assertTrue(gw.disconnectSshTunnel("gw-ssh"))
            assertEquals("DELETE", requests.last().method)
            assertEquals("/api/gateway-connections/gw-ssh/ssh", requests.last().path)

            replies.add(200 to """{"ok":true,"disconnected":false}""")
            assertFalse(gw.disconnectSshTunnel("gw-ssh"))

            // Backward-compatible saveSshConfig saves via POST /api/gateway-connections with flat SSH fields.
            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "connection": {
                        "id": "gw-ssh",
                        "kind": "ssh",
                        "label": "Dev SSH",
                        "host": "dev.internal",
                        "port": 22,
                        "user": "ops",
                        "keyPath": "~/.ssh/id_ed25519"
                      },
                      "registry": {
                        "version": 2,
                        "primary": "local",
                        "launchMode": "primary",
                        "lastUsed": "local",
                        "connections": []
                      }
                    }
                    """.trimIndent(),
            )
            val sshSaved =
                gw.saveSshConfig(
                    connectionId = "gw-ssh",
                    config =
                        GatewaySshConfig(
                            host = "dev.internal",
                            port = 22,
                            username = "ops",
                            identityFile = "~/.ssh/id_ed25519",
                        ),
                    label = "Dev SSH",
                )
            assertEquals("ops@dev.internal", sshSaved.displayTarget)
            assertEquals("~/.ssh/id_ed25519", sshSaved.identityFile)
            assertEquals("/api/gateway-connections", requests.last().path)

            // Reject invalid SSH port & host injection.
            assertTrue(runCatching { validateGatewaySshConfig(GatewaySshConfig("bad host;rm", 22)) }.isFailure)
            assertTrue(runCatching { validateGatewaySshConfig(GatewaySshConfig("ok.host", 70_000)) }.isFailure)
            assertTrue(runCatching { gw.deleteConnection("../root") }.isFailure)
        }

    @Test
    fun gatewayConnections404IsTreatedAsSurfaceUnsupportedExceptMissingConnection() =
        runBlocking {
            val gw = GatewayConnectionClient(origin, client)

            // Unmounted route on serve/dashboard/gateway surfaces -> graceful surfaceUnsupported=true on reads/probes.
            replies.add(404 to """{"detail":"Not Found"}""")
            val registry = gw.listConnections()
            assertTrue(registry.surfaceUnsupported)
            assertTrue(registry.connections.isEmpty())

            replies.add(404 to """{"detail":"Not Found"}""")
            val oauth = gw.getOAuthStatus("gw-1")
            assertTrue(oauth.surfaceUnsupported)
            assertFalse(oauth.connected)

            replies.add(404 to """{"detail":"Not Found"}""")
            val tunnel = gw.getSshTunnelStatus("gw-ssh")
            assertTrue(tunnel.surfaceUnsupported)
            assertFalse(tunnel.connected)

            replies.add(404 to """{"detail":"Not Found"}""")
            val probe = gw.testConnection("gw-1")
            assertTrue(probe.surfaceUnsupported)
            assertFalse(probe.ok)
            assertFalse(probe.reachable)
            assertNotNull(probe.error)

            // Unmounted route on mutating calls fails with GatewaySurfaceUnsupportedException (404).
            replies.add(404 to """{"detail":"Not Found"}""")
            val modeErr = runCatching { gw.setLaunchMode(GatewayLaunchMode.LAST_USED) }.exceptionOrNull()
            assertTrue(modeErr is GatewaySurfaceUnsupportedException)

            replies.add(404 to """{"detail":"Not Found"}""")
            val connectErr = runCatching { gw.connectSshTunnel("gw-ssh") }.exceptionOrNull()
            assertTrue(connectErr is GatewaySurfaceUnsupportedException)

            // Mounted webapp 404 for unknown connection id stays a regular ApiException(404), NOT surfaceUnsupported.
            replies.add(404 to """{"detail":"No connection with id \"missing\"."}""")
            val missingErr = runCatching { gw.getOAuthStatus("missing") }.exceptionOrNull()
            assertTrue(missingErr is ApiException)
            assertFalse(missingErr is GatewaySurfaceUnsupportedException)
            assertEquals(404, (missingErr as? ApiException)?.httpCode)
        }

    @Test
    fun launchResolverHonorsPrimaryLastUsedAndFallbacks() {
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

    @Test
    fun writeErrorsMarkMaybeAcceptedAndPreserveDateAdjustedRetryAfter() =
        runBlocking {
            val responses = ConcurrentLinkedQueue<() -> Response>()
            val testClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val producer = responses.remove()
                        producer().newBuilder().request(req).build()
                    }.build()
            val gw = GatewayConnectionClient(origin, testClient)

            fun buildResp(
                code: Int,
                bytes: ByteArray,
                headers: Map<String, String> = emptyMap(),
            ): Response =
                Response
                    .Builder()
                    .request(Request.Builder().url(origin).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("")
                    .apply { headers.forEach { (k, v) -> header(k, v) } }
                    .body(bytes.toResponseBody())
                    .build()

            // Transport IOException on write -> maybeAccepted=true, retryable=false.
            responses.add { throw IOException("reset") }
            val transportErr = runCatching { gw.deleteConnection("gw-1") }.exceptionOrNull() as ApiException
            assertTrue(transportErr.maybeAccepted)
            assertFalse(transportErr.retryable)

            // Oversized 200 on write -> maybeAccepted=true, retryable=false.
            responses.add { buildResp(200, ByteArray(1_100_000) { 'a'.code.toByte() }) }
            val oversizedErr = runCatching { gw.deleteConnection("gw-1") }.exceptionOrNull() as ApiException
            assertEquals(503, oversizedErr.httpCode)
            assertTrue(oversizedErr.maybeAccepted)
            assertFalse(oversizedErr.retryable)

            // Invalid UTF-8 on write -> maybeAccepted=true, retryable=false.
            responses.add { buildResp(200, byteArrayOf(0xC3.toByte(), 0x28.toByte())) }
            val utf8Err = runCatching { gw.deleteConnection("gw-1") }.exceptionOrNull() as ApiException
            assertEquals(502, utf8Err.httpCode)
            assertTrue(utf8Err.maybeAccepted)
            assertFalse(utf8Err.retryable)

            // Malformed JSON on write -> maybeAccepted=true, retryable=false.
            responses.add { buildResp(200, "{broken".encodeToByteArray()) }
            val jsonErr = runCatching { gw.deleteConnection("gw-1") }.exceptionOrNull() as ApiException
            assertEquals(502, jsonErr.httpCode)
            assertTrue(jsonErr.maybeAccepted)
            assertFalse(jsonErr.retryable)

            // 503 with Date-adjusted Retry-After on write -> maybeAccepted=true, retryable=false, retryAfterHeader preserved.
            responses.add {
                buildResp(
                    503,
                    "{}".encodeToByteArray(),
                    mapOf(
                        "Date" to "Wed, 21 Oct 2015 07:28:00 GMT",
                        "Retry-After" to "Wed, 21 Oct 2015 07:28:40 GMT",
                    ),
                )
            }
            val err503 = runCatching { gw.deleteConnection("gw-1") }.exceptionOrNull() as ApiException
            assertEquals(503, err503.httpCode)
            assertTrue(err503.maybeAccepted)
            assertFalse(err503.retryable)
            assertEquals("40", err503.retryAfterHeader)

            // 429 on write -> maybeAccepted=false, retryable=true, retryAfterHeader preserved.
            responses.add {
                buildResp(
                    429,
                    "{}".encodeToByteArray(),
                    mapOf(
                        "Date" to "Wed, 21 Oct 2015 07:28:00 GMT",
                        "Retry-After" to "Wed, 21 Oct 2015 07:28:12 GMT",
                    ),
                )
            }
            val err429 = runCatching { gw.deleteConnection("gw-1") }.exceptionOrNull() as ApiException
            assertEquals(429, err429.httpCode)
            assertFalse(err429.maybeAccepted)
            assertTrue(err429.retryable)
            assertEquals("12", err429.retryAfterHeader)

            // Transport IOException on GET -> maybeAccepted=false, retryable=true.
            responses.add { throw IOException("reset") }
            val getErr = runCatching { gw.listConnections() }.exceptionOrNull() as ApiException
            assertFalse(getErr.maybeAccepted)
            assertTrue(getErr.retryable)
        }

    @Test
    fun oauthStatusCompletionAndSshTunnelLifecycleHandleEdgeCasesAndErrors() =
        runBlocking {
            val gw = GatewayConnectionClient(origin, client)

            // Nested oauth envelope on GET .../oauth.
            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "oauth": {
                        "signedIn": true,
                        "provider": "nous",
                        "pending": true,
                        "userId": "usr_nested"
                      }
                    }
                    """.trimIndent(),
            )
            val nestedOAuth = gw.getOAuthStatus("gw-1")
            assertTrue(nestedOAuth.connected)
            assertTrue(nestedOAuth.pending)
            assertEquals("nous", nestedOAuth.provider)
            assertEquals("usr_nested", nestedOAuth.userId)

            // ok=false envelope on GET .../oauth surfaces ApiException(502).
            replies.add(200 to """{"ok":false,"error":"oauth_unavailable"}""")
            val oauthEnvelopeErr = runCatching { gw.getOAuthStatus("gw-1") }.exceptionOrNull() as ApiException
            assertEquals(502, oauthEnvelopeErr.httpCode)

            // 500 on GET .../oauth is retryable and not maybeAccepted.
            replies.add(500 to """{"detail":"internal"}""")
            val oauth500 = runCatching { gw.getOAuthStatus("gw-1") }.exceptionOrNull() as ApiException
            assertEquals(500, oauth500.httpCode)
            assertTrue(oauth500.retryable)
            assertFalse(oauth500.maybeAccepted)

            // completeOAuth accepts https:// callbacks and respects explicit signedIn=false.
            val httpsCallback = "https://gw.example.com/webapp/gateway-connections/oauth/callback?code=c1&state=s1"
            replies.add(200 to """{"ok":true,"signedIn":false,"pending":true,"provider":"nous"}""")
            val stillPending = gw.completeOAuth("gw-1", redirectUrl = httpsCallback)
            assertFalse(stillPending.connected)
            assertTrue(stillPending.pending)
            assertEquals(httpsCallback, JSONObject(requireNotNull(requests.last().body)).getString("url"))

            // completeOAuth rejects credential-bearing, blank, and control-character URLs before sending.
            val requestCountBeforeInvalid = requests.size
            assertTrue(
                runCatching {
                    gw.completeOAuth("gw-1", redirectUrl = "https://user:pass@gw.example.com/cb?code=1")
                }.isFailure,
            )
            assertTrue(runCatching { gw.completeOAuth("gw-1", redirectUrl = "   ") }.isFailure)
            assertTrue(
                runCatching {
                    gw.completeOAuth("gw-1", redirectUrl = "https://gw.example.com/cb?code=1\n")
                }.isFailure,
            )
            assertEquals(requestCountBeforeInvalid, requests.size)

            // completeOAuth propagates HTTP 400 and ok=false and marks 503 as maybeAccepted.
            replies.add(400 to """{"detail":"invalid state"}""")
            val complete400 = runCatching { gw.completeOAuth("gw-1", httpsCallback) }.exceptionOrNull() as ApiException
            assertEquals(400, complete400.httpCode)
            assertFalse(complete400.maybeAccepted)
            assertFalse(complete400.retryable)

            replies.add(200 to """{"ok":false,"error":"mismatch"}""")
            val completeEnvelopeErr = runCatching { gw.completeOAuth("gw-1", httpsCallback) }.exceptionOrNull() as ApiException
            assertEquals(502, completeEnvelopeErr.httpCode)

            replies.add(503 to """{}""")
            val complete503 = runCatching { gw.completeOAuth("gw-1", httpsCallback) }.exceptionOrNull() as ApiException
            assertEquals(503, complete503.httpCode)
            assertTrue(complete503.maybeAccepted)
            assertFalse(complete503.retryable)

            // Nested ssh envelope on GET .../ssh and 501 surfaceUnsupported fallback.
            replies.add(
                200 to
                    """
                    {
                      "ok": true,
                      "ssh": {
                        "connected": true,
                        "host": "dev.internal",
                        "localPort": 45678,
                        "remotePort": 8642,
                        "pid": 4321,
                        "reused": true,
                        "hermesVersion": "1.0.8"
                      }
                    }
                    """.trimIndent(),
            )
            val nestedTunnel = gw.getSshTunnelStatus("gw-ssh")
            assertTrue(nestedTunnel.connected)
            assertFalse(nestedTunnel.surfaceUnsupported)
            assertEquals("dev.internal", nestedTunnel.host)
            assertEquals(45678, nestedTunnel.localPort)
            assertEquals(8642, nestedTunnel.remotePort)
            assertEquals(4321L, nestedTunnel.pid)
            assertTrue(nestedTunnel.reused)
            assertEquals("1.0.8", nestedTunnel.hermesVersion)

            replies.add(501 to """{"detail":"Not Implemented"}""")
            val tunnel501 = gw.getSshTunnelStatus("gw-ssh")
            assertTrue(tunnel501.surfaceUnsupported)
            assertFalse(tunnel501.connected)

            // disconnectSshTunnel defaults omitted disconnected flag to true, rejects ok=false, handles 404/500 & bad ID.
            replies.add(200 to """{"ok":true}""")
            assertTrue(gw.disconnectSshTunnel("gw-ssh"))

            replies.add(200 to """{"ok":false,"error":"still running"}""")
            val disconnectEnvelopeErr = runCatching { gw.disconnectSshTunnel("gw-ssh") }.exceptionOrNull() as ApiException
            assertEquals(502, disconnectEnvelopeErr.httpCode)

            replies.add(404 to """{"detail":"Not Found"}""")
            assertTrue(runCatching { gw.disconnectSshTunnel("gw-ssh") }.exceptionOrNull() is GatewaySurfaceUnsupportedException)

            replies.add(500 to """{"detail":"boom"}""")
            val disconnect500 = runCatching { gw.disconnectSshTunnel("gw-ssh") }.exceptionOrNull() as ApiException
            assertEquals(500, disconnect500.httpCode)
            assertTrue(disconnect500.maybeAccepted)
            assertFalse(disconnect500.retryable)

            val requestCountBeforeBadId = requests.size
            assertTrue(runCatching { gw.disconnectSshTunnel("../bad") }.isFailure)
            assertEquals(requestCountBeforeBadId, requests.size)
        }

    @Test
    fun startupServerResolutionHonorsPolicyFallbacksAndSafetyInvariants() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = DashboardServerStore(prefs)
        val prod = DashboardServer("https://prod.example.com/".toHttpUrl())
        val staging = DashboardServer("https://staging.example.com/".toHttpUrl())
        val other = DashboardServer("https://other.example.com/".toHttpUrl())
        val lanHttp = DashboardServer("http://192.168.1.42:8642/".toHttpUrl())
        val servers = listOf(prod, staging, other, lanHttp)
        val creds = setOf(prod, staging, other, lanHttp)

        // Fresh install / phone local mode (active == null) never switches or probes credentials.
        var credentialChecks = 0
        val countCreds: (DashboardServer) -> Boolean = { server ->
            credentialChecks++
            server in creds
        }
        assertNull(
            store.resolveStartupServer(
                servers = servers,
                active = null,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, prod.originKey, staging.originKey),
                hasCredentials = countCreds,
            ),
        )
        assertEquals(0, credentialChecks)

        // Null policy preserves active without probing credentials.
        assertEquals(
            staging,
            store.resolveStartupServer(servers = servers, active = staging, policy = null, hasCredentials = countCreds),
        )
        assertEquals(0, credentialChecks)

        // PRIMARY vs LAST_USED normalize policy origins without trailing slash to DashboardServer.originKey.
        assertEquals(
            prod,
            store.resolveStartupServer(
                servers = servers,
                active = staging,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, prod.display, staging.display),
                hasCredentials = { it in creds },
            ),
        )
        assertEquals(
            staging,
            store.resolveStartupServer(
                servers = servers,
                active = prod,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.LAST_USED, prod.display, staging.display),
                hasCredentials = { it in creds },
            ),
        )

        // Deleted primary falls back to lastUsed; deleted lastUsed falls back to primary.
        assertEquals(
            staging,
            store.resolveStartupServer(
                servers = servers,
                active = other,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, "https://deleted.example.com", staging.originKey),
                hasCredentials = { it in creds },
            ),
        )
        assertEquals(
            prod,
            store.resolveStartupServer(
                servers = servers,
                active = other,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.LAST_USED, prod.originKey, "https://deleted.example.com"),
                hasCredentials = { it in creds },
            ),
        )

        // Missing credentials fail closed: ineligible primary falls back to credentialed lastUsed,
        // and when neither policy target is eligible we stay on active (even if active itself lacks credentials).
        val withoutProdCreds = setOf(staging, other)
        assertEquals(
            staging,
            store.resolveStartupServer(
                servers = servers,
                active = other,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, prod.originKey, staging.originKey),
                hasCredentials = { it in withoutProdCreds },
            ),
        )
        assertEquals(
            prod,
            store.resolveStartupServer(
                servers = servers,
                active = prod,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, "https://deleted.example.com", "https://gone.example.com"),
                hasCredentials = { it in setOf(other) },
            ),
        )
        assertEquals(
            staging,
            store.resolveStartupServer(
                servers = servers,
                active = staging,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, prod.originKey, staging.originKey),
                hasCredentials = { false },
            ),
        )

        // Servers not present in the saved list are never chosen.
        val unknown = DashboardServer("https://unknown.example.com/".toHttpUrl())
        assertEquals(
            staging,
            store.resolveStartupServer(
                servers = listOf(prod, staging),
                active = staging,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, unknown.originKey, null),
                hasCredentials = { true },
            ),
        )

        // Cleartext HTTP is rejected as policy target and as active server.
        assertEquals(
            staging,
            store.resolveStartupServer(
                servers = servers,
                active = staging,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, lanHttp.originKey, null),
                hasCredentials = { true },
            ),
        )
        assertNull(
            store.resolveStartupServer(
                servers = servers,
                active = lanHttp,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, prod.originKey, staging.originKey),
                hasCredentials = { true },
            ),
        )

        // Credentials are only probed for policy candidate origins, never unrelated saved servers.
        val probed = mutableSetOf<DashboardServer>()
        assertEquals(
            prod,
            store.resolveStartupServer(
                servers = servers,
                active = other,
                policy = GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, prod.originKey, staging.originKey),
                hasCredentials = { candidate ->
                    probed.add(candidate)
                    candidate in creds
                },
            ),
        )
        assertEquals(setOf(prod, staging), probed)
    }

    @Test
    fun launchPolicyStoreRoundTripSanitizesOriginsAndClearsRemovedOrInvalidEntries() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = DashboardServerStore(prefs)
        val prod = DashboardServer("https://prod.example.com/".toHttpUrl())
        val staging = DashboardServer("https://staging.example.com/".toHttpUrl())
        store.add(prod)
        store.add(staging)
        assertNull(store.launchPolicy())

        // Round-trip normalizes HTTPS origins and strips blank/HTTP/invalid values.
        store.saveLaunchPolicy(
            GatewayStartupPolicySnapshot(
                mode = GatewayLaunchMode.LAST_USED,
                primaryOrigin = "https://PROD.EXAMPLE.COM:443",
                lastUsedOrigin = "https://staging.example.com",
            ),
        )
        assertEquals(
            GatewayStartupPolicySnapshot(
                mode = GatewayLaunchMode.LAST_USED,
                primaryOrigin = prod.originKey,
                lastUsedOrigin = staging.originKey,
            ),
            store.launchPolicy(),
        )

        store.saveLaunchPolicy(
            GatewayStartupPolicySnapshot(
                mode = GatewayLaunchMode.PRIMARY,
                primaryOrigin = "http://192.168.1.42:8642",
                lastUsedOrigin = "   ",
            ),
        )
        assertEquals(
            GatewayStartupPolicySnapshot(mode = GatewayLaunchMode.PRIMARY, primaryOrigin = null, lastUsedOrigin = null),
            store.launchPolicy(),
        )
        assertFalse(prefs.contains("gateway_launch_primary_origin"))
        assertFalse(prefs.contains("gateway_launch_last_used_origin"))

        // Leading/trailing control or format characters are rejected before trimming.
        assertNull(normalizeGatewayStartupOriginKey("\nhttps://prod.example.com"))
        assertNull(normalizeGatewayStartupOriginKey("https://prod.example.com\r"))
        assertNull(normalizeGatewayStartupOriginKey("\u200Bhttps://prod.example.com"))
        store.saveLaunchPolicy(
            GatewayStartupPolicySnapshot(
                mode = GatewayLaunchMode.PRIMARY,
                primaryOrigin = "\nhttps://prod.example.com",
                lastUsedOrigin = "https://staging.example.com\r",
            ),
        )
        assertEquals(
            GatewayStartupPolicySnapshot(mode = GatewayLaunchMode.PRIMARY, primaryOrigin = null, lastUsedOrigin = null),
            store.launchPolicy(),
        )

        // Pre-existing invalid/blank string origins are cleared on read.
        prefs.edit().putString("gateway_launch_primary_origin", "http://10.0.0.2:8642").apply()
        prefs.edit().putString("gateway_launch_last_used_origin", "").apply()
        assertEquals(
            GatewayStartupPolicySnapshot(mode = GatewayLaunchMode.PRIMARY, primaryOrigin = null, lastUsedOrigin = null),
            store.launchPolicy(),
        )
        assertFalse(prefs.contains("gateway_launch_primary_origin"))
        assertFalse(prefs.contains("gateway_launch_last_used_origin"))

        // Removing a saved server clears any matching policy origin reference.
        store.saveLaunchPolicy(
            GatewayStartupPolicySnapshot(
                mode = GatewayLaunchMode.LAST_USED,
                primaryOrigin = prod.originKey,
                lastUsedOrigin = staging.originKey,
            ),
        )
        store.remove(staging)
        assertEquals(
            GatewayStartupPolicySnapshot(mode = GatewayLaunchMode.LAST_USED, primaryOrigin = prod.originKey, lastUsedOrigin = null),
            store.launchPolicy(),
        )

        // Unknown mode returns null without guessing PRIMARY.
        prefs.edit().putString("gateway_launch_mode", "unknown").apply()
        assertNull(store.launchPolicy())

        // Registry projection dispatches by kind: SSH/phone-LOCAL never leak non-null URLs,
        // remote-host LOCAL maps to activeOrigin, and unsupported surfaces return null.
        val hubOrigin = "https://hub.example.com/".toHttpUrl()
        val reg =
            GatewayConnectionsRegistry(
                connections =
                    listOf(
                        SavedGatewayConnection("local", "本机", GatewayConnectionKind.LOCAL, url = "https://local-url.example.com"),
                        SavedGatewayConnection("prod", "生产", GatewayConnectionKind.URL, url = "https://prod.example.com"),
                        SavedGatewayConnection("ssh", "开发机", GatewayConnectionKind.SSH, url = "https://ssh-proxy.example.com"),
                        SavedGatewayConnection("lan", "内网", GatewayConnectionKind.URL, url = "http://192.168.1.42:8642"),
                    ),
                primaryId = "local",
                lastUsedId = "ssh",
                launchMode = GatewayLaunchMode.LAST_USED,
            )
        assertEquals(
            GatewayStartupPolicySnapshot(GatewayLaunchMode.LAST_USED, hubOrigin.toString(), null),
            reg.toStartupPolicySnapshot(hubOrigin, isLocalPhone = false),
        )
        assertEquals(
            GatewayStartupPolicySnapshot(GatewayLaunchMode.LAST_USED, null, null),
            reg.toStartupPolicySnapshot(hubOrigin, isLocalPhone = true),
        )
        assertEquals(
            GatewayStartupPolicySnapshot(GatewayLaunchMode.PRIMARY, prod.originKey, null),
            reg
                .copy(launchMode = GatewayLaunchMode.PRIMARY, primaryId = "prod", lastUsedId = "lan")
                .toStartupPolicySnapshot(hubOrigin, isLocalPhone = false),
        )
        assertNull(reg.copy(surfaceUnsupported = true).toStartupPolicySnapshot(hubOrigin, isLocalPhone = false))
    }

    @Test
    fun launchTargetPreviewMatchesResolverAndFallbackStates() {
        val local = SavedGatewayConnection("local", "本机", GatewayConnectionKind.LOCAL)
        val prod = SavedGatewayConnection("prod", "生产集群", GatewayConnectionKind.URL, isPrimary = true)
        val staging = SavedGatewayConnection("staging", "预发环境", GatewayConnectionKind.URL)

        val regPrimary =
            GatewayConnectionsRegistry(
                connections = listOf(local, prod, staging),
                primaryId = "prod",
                lastUsedId = "staging",
                launchMode = GatewayLaunchMode.PRIMARY,
            )
        assertEquals("下次启动默认连接：生产集群", formatLaunchTargetPreview(regPrimary, "local"))
        assertEquals(
            "下次启动默认连接：预发环境",
            formatLaunchTargetPreview(regPrimary.copy(launchMode = GatewayLaunchMode.LAST_USED), "local"),
        )
        assertEquals(
            "下次启动默认连接：生产集群（上次使用的服务器已移除，已回退到主服务器）",
            formatLaunchTargetPreview(regPrimary.copy(launchMode = GatewayLaunchMode.LAST_USED, lastUsedId = "gone"), "local"),
        )
        assertEquals(
            "下次启动默认连接：预发环境（主服务器已移除，已回退到上次使用）",
            formatLaunchTargetPreview(
                GatewayConnectionsRegistry(
                    connections = listOf(local, staging),
                    primaryId = "gone",
                    lastUsedId = "staging",
                    launchMode = GatewayLaunchMode.PRIMARY,
                ),
                "local",
            ),
        )
        assertEquals(
            "下次启动默认连接：本机（主服务器已移除，已回退）",
            formatLaunchTargetPreview(
                GatewayConnectionsRegistry(
                    connections = listOf(local, staging),
                    primaryId = "gone",
                    lastUsedId = "gone-too",
                    launchMode = GatewayLaunchMode.PRIMARY,
                ),
                "local",
            ),
        )
        assertNull(formatLaunchTargetPreview(regPrimary.copy(surfaceUnsupported = true), "local"))
        assertNull(formatLaunchTargetPreview(GatewayConnectionsRegistry(), "local"))
    }
}
