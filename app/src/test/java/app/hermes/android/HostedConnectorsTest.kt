package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HostedConnectorsTest {
    private val validUlid = "01JABCDEFGHJKMNPQRSTVWXYZ0"

    @Test
    fun catalogListAccountsConnectWakeRenameRemoveToolsAndPolicyFollowUpstreamContracts() =
        runBlocking {
            val recorded = mutableListOf<Pair<String, JSONObject>>()
            val rpc =
                HostedConnectorRpcCaller { method, params, beforeSend ->
                    beforeSend()
                    recorded += method to params
                    when (method) {
                        "connectors.catalog" ->
                            JSONObject(
                                """
                                {
                                  "connectors": [
                                    {
                                      "slug": "github",
                                      "name": "GitHub",
                                      "description": "Repositories and PRs",
                                      "category": "developer",
                                      "logo_url": "https://cdn.example.com/github.png"
                                    },
                                    {
                                      "slug": "linear",
                                      "name": "Linear",
                                      "description": "Issue tracking",
                                      "category": "productivity",
                                      "logo_url": "javascript:alert(1)"
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            )
                        "connectors.list" ->
                            JSONObject(
                                """
                                {
                                  "available": true,
                                  "connectors": [
                                    {
                                      "connector": "github",
                                      "enabled": true,
                                      "connected": true,
                                      "connection_status": "active",
                                      "status_reason": null,
                                      "gateway_disabled_tools": ["github_delete_repo"]
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            )
                        "connectors.accounts" ->
                            JSONObject(
                                """
                                {
                                  "accounts": [
                                    {
                                      "connection_id": "conn_1",
                                      "connector": "github",
                                      "status": "active",
                                      "status_reason": null,
                                      "label": "octocat",
                                      "alias": "work",
                                      "active": true,
                                      "disabled": false,
                                      "created_at": "2026-12-01T00:00:00Z",
                                      "updated_at": "2026-12-20T00:00:00Z"
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            )
                        "connectors.connect" ->
                            JSONObject(
                                """
                                {
                                  "op_id": "op_123",
                                  "seq": 2,
                                  "deadline_at": 1700000600.0,
                                  "settled": false,
                                  "status": "initiated",
                                  "targets": [
                                    {
                                      "name": "github",
                                      "kind": "connector",
                                      "action": "connect",
                                      "state": "initiated",
                                      "connect_url": "https://portal.nousresearch.com/oauth/start?state=secret123",
                                      "alias": "personal"
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            )
                        "connectors.operation.wake" -> JSONObject("""{"status":"ok"}""")
                        "connectors.operation.status" ->
                            JSONObject(
                                """
                                {
                                  "op_id": "op_123",
                                  "seq": 4,
                                  "deadline_at": 1700000600.0,
                                  "settled": true,
                                  "settled_at": 1700000050.0,
                                  "settled_by": "all_resolved",
                                  "targets": [
                                    {
                                      "name": "github",
                                      "kind": "connector",
                                      "action": "connect",
                                      "state": "connected",
                                      "resolved": true,
                                      "connection_id": "conn_2",
                                      "alias": "personal"
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            )
                        "connection.respond" -> JSONObject("""{"status":"ok","settled":true}""")
                        "connectors.accounts.rename" ->
                            JSONObject(
                                """
                                {
                                  "connection_id": "conn_2",
                                  "connector": "github",
                                  "status": "active",
                                  "label": "octocat2",
                                  "alias": "oss",
                                  "active": true,
                                  "disabled": false,
                                  "created_at": "2026-12-20T00:00:00Z",
                                  "updated_at": "2026-12-21T00:00:00Z"
                                }
                                """.trimIndent(),
                            )
                        "connectors.accounts.remove" ->
                            JSONObject("""{"connection_id":"conn_2","connector":"github","status":"removed"}""")
                        "connectors.tools" ->
                            JSONObject(
                                """
                                {
                                  "connector": "github",
                                  "toolkit_version": "1.4.0",
                                  "etag": "W/\"abc\"",
                                  "fetched_at": 1700000000.0,
                                  "source": "network",
                                  "stale": false,
                                  "tools": [
                                    {
                                      "slug": "github_list_issues",
                                      "name": "List Issues",
                                      "description": "Read issues",
                                      "facet": "read",
                                      "hints": ["readOnlyHint"],
                                      "categories": ["issues"],
                                      "no_auth": false,
                                      "deprecated": false
                                    },
                                    {
                                      "slug": "github_delete_repo",
                                      "name": "Delete Repo",
                                      "description": "Permanently delete",
                                      "facet": "destructive",
                                      "hints": ["destructiveHint"],
                                      "categories": ["repos"],
                                      "no_auth": false,
                                      "deprecated": false
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            )
                        "connectors.policy.get" ->
                            JSONObject(
                                """
                                {
                                  "layers": [
                                    {
                                      "kind": "org",
                                      "revision": "01J00000000000000000000001",
                                      "body": {"mode": "unrestricted"}
                                    },
                                    {
                                      "kind": "member",
                                      "revision": "$validUlid",
                                      "body": {
                                        "mode": "deny",
                                        "disabled_connectors": ["slack"],
                                        "tools": {"github": ["github_delete_repo"]},
                                        "tags": {"enable": ["read"], "disable": ["destructive"]}
                                      }
                                    }
                                  ],
                                  "effective": {
                                    "mode": "deny",
                                    "version": 1,
                                    "revision": "$validUlid",
                                    "issued_at_ms": 1700000000000,
                                    "disabled_connectors": ["slack"],
                                    "tools": {"github": ["github_delete_repo"]}
                                  }
                                }
                                """.trimIndent(),
                            )
                        "connectors.policy.set" ->
                            JSONObject(
                                """
                                {
                                  "revision": "01JABCDEFGHJKMNPQRSTVWXYZ1",
                                  "effective": {
                                    "mode": "deny",
                                    "version": 1,
                                    "revision": "01JABCDEFGHJKMNPQRSTVWXYZ1",
                                    "issued_at_ms": 1700000010000,
                                    "disabled_connectors": ["slack"],
                                    "tools": {"github": ["github_delete_repo"]}
                                  }
                                }
                                """.trimIndent(),
                            )
                        else -> error("unexpected method $method")
                    }
                }

            val client = HostedConnectorsClient(rpc, profile = "work")

            val catalog = client.fetchCatalog()
            assertEquals(2, catalog.size)
            assertEquals("https://cdn.example.com/github.png", catalog[0].logoUrl)
            assertNull(catalog[1].logoUrl) // javascript: URL rejected

            val list = client.listConnectors()
            assertTrue(list.available)
            assertEquals(listOf("github_delete_repo"), list.connectors.single().gatewayDisabledTools)

            val accounts = client.listAccounts("github")
            assertEquals("work", accounts.single().alias)

            val op = client.connect(listOf("github"), alias = "personal")
            assertEquals("op_123", op.opId)
            assertNotNull(op.targets.single().connectUrl)
            assertFalse(op.targets.single().toString().contains("secret123"))

            assertTrue(client.wakeOperation("op_123"))
            val updatedOp = client.fetchOperationStatus("op_123")
            assertTrue(updatedOp.settled)
            // Monotonic seq reconciliation rejects older op snapshots.
            assertEquals(4L, updatedOp.mergeNewer(op).seq)
            assertTrue(updatedOp.mergeNewer(op).settled)

            assertTrue(
                client.respondToOperation(
                    opId = "op_123",
                    targets = listOf(HostedConnectionAnswerTarget("github", approved = true)),
                    settledBy = "continue",
                ),
            )

            val renamed = client.renameAccount("conn_2", "oss")
            assertEquals("oss", renamed.alias)

            val removed = client.removeAccount("conn_2")
            assertEquals("removed", removed.status)

            val tools = client.fetchTools("github", refresh = true)
            assertEquals(2, tools.tools.size)
            assertEquals(HostedConnectorToolFacet.READ, tools.tools[0].facet)
            assertEquals(HostedConnectorToolFacet.DESTRUCTIVE, tools.tools[1].facet)

            val policy = client.fetchPolicy()
            assertEquals(validUlid, policy.memberRevision)
            assertTrue(policy.effective.body.isConnectorAllowed("github"))
            assertFalse(policy.effective.body.isConnectorAllowed("slack"))
            assertEquals(setOf("github_delete_repo"), policy.effective.body.disabledToolsFor("github"))

            val setRes =
                client.setPolicy(
                    change = HostedConnectorPolicyChange.SetDisabledTools("github", listOf("github_delete_repo")),
                    expectedRevision = policy.memberRevision,
                )
            assertEquals("01JABCDEFGHJKMNPQRSTVWXYZ1", setRes.revision)
            val updatedPolicy = policy.withUpdatedMemberPolicy(setRes.revision, setRes.effective)
            assertEquals("01JABCDEFGHJKMNPQRSTVWXYZ1", updatedPolicy.memberRevision)
            assertEquals(
                HostedConnectorErrorReason.POLICY_CONFLICT.userHint,
                resolveHostedConnectorErrorMessage(ApiException("RPC failed: POLICY_CONFLICT"), "fallback"),
            )

            assertTrue(recorded.all { it.second.optString("profile") == "work" })
        }

    @Test
    fun validatesSlugsAliasesConnectRulesUlidRevisionsUrlsAndRevocationFence() {
        assertTrue(isValidHostedConnectorSlug("google_calendar-2"))
        assertFalse(isValidHostedConnectorSlug("GitHub"))
        assertFalse(isValidHostedConnectorSlug("../bad"))

        assertTrue(isValidHostedConnectorAlias("work-1"))
        assertFalse(isValidHostedConnectorAlias("Work_1"))
        assertFalse(isValidHostedConnectorAlias("a".repeat(33)))

        assertTrue(isValidHostedPolicyRevision(validUlid))
        assertFalse(isValidHostedPolicyRevision("not-a-ulid"))

        assertNotNull(safeHostedConnectorAuthUrl("https://portal.nousresearch.com/auth"))
        assertNull(safeHostedConnectorAuthUrl("http://portal.nousresearch.com/auth"))
        assertNull(safeHostedConnectorAuthUrl("https://user:pass@portal.nousresearch.com/auth"))
        assertNull(safeHostedConnectorAuthUrl("javascript:alert(1)"))

        assertEquals(24, HostedConnectorErrorReason.entries.size)
        assertEquals(HostedConnectorErrorReason.POLICY_CONFLICT, HostedConnectorErrorReason.fromWire("policy_conflict"))
        assertEquals(HostedConnectorErrorReason.ALIAS_TAKEN, HostedConnectorErrorReason.fromWire("ALIAS_TAKEN"))

        val client = HostedConnectorsClient({ _, _, beforeSend -> beforeSend(); JSONObject() })
        // Alias requires single connector.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { client.connect(listOf("github", "linear"), alias = "work") }
        }
        // connection_id requires reconnect=true and no alias.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { client.connect(listOf("github"), reconnect = false, connectionId = "conn_1") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { client.connect(listOf("github"), reconnect = true, alias = "work", connectionId = "conn_1") }
        }
        // Invalid ULID revision rejected before RPC send.
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                client.setPolicy(HostedConnectorPolicyChange.ToggleConnector("github", true), expectedRevision = "bad")
            }
        }
        // Revocation beforeSend aborts immediately.
        assertThrows(CancellationException::class.java) {
            runBlocking {
                client.removeAccount("conn_1") { throw CancellationException("revoked") }
            }
        }
    }
}
