package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryEditorTest {
    @Test
    fun memoryStatusLimitsConfigTogglesAndResetTargetsMatchV108Contract() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()

                // GET /api/memory + GET /api/config
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("active", "")
                            .put(
                                "providers",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("name", "honcho")
                                            .put("description", "Honcho semantic memory")
                                            .put("available", true)
                                            .put("configured", false)
                                            .put("status", "needs_config"),
                                    ),
                            ).put("builtin_files", JSONObject().put("memory", 1420).put("user", 880))
                            .toString(),
                    ),
                )
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put(
                                "memory",
                                JSONObject()
                                    .put("memory_enabled", true)
                                    .put("user_profile_enabled", true)
                                    .put("write_approval", true)
                                    .put("memory_char_limit", 2200)
                                    .put("user_char_limit", 1375)
                                    .put("nudge_interval", 10),
                            ).toString(),
                    ),
                )

                val status = client.getMemoryStatus("alpha")
                assertEquals("", status.activeProvider)
                assertEquals(1420L, status.memoryBytes)
                assertEquals(880L, status.userBytes)
                assertEquals(DEFAULT_MEMORY_CHAR_LIMIT, status.memoryLimit)
                assertEquals(DEFAULT_USER_CHAR_LIMIT, status.userLimit)
                assertTrue(status.config.memoryEnabled)
                assertTrue(status.config.userProfileEnabled)
                assertTrue(status.config.writeApproval)
                assertEquals(1, status.providers.size)
                assertEquals("honcho", status.providers[0].name)
                assertEquals("/api/memory?profile=alpha", server.takeRequest().path)
                assertEquals("/api/config?profile=alpha", server.takeRequest().path)

                // PUT /api/config updating built-in toggles & write_approval
                server.enqueue(jsonResponse(JSONObject().put("ok", true).toString()))
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put(
                                "memory",
                                JSONObject()
                                    .put("memory_enabled", false)
                                    .put("user_profile_enabled", true)
                                    .put("write_approval", false)
                                    .put("memory_char_limit", 2200)
                                    .put("user_char_limit", 1375),
                            ).toString(),
                    ),
                )
                val updated = client.updateMemoryConfig("alpha", memoryEnabled = false, writeApproval = false)
                assertFalse(updated.memoryEnabled)
                assertFalse(updated.writeApproval)
                val putCfg = server.takeRequest()
                assertEquals("PUT", putCfg.method)
                assertEquals("/api/config?profile=alpha", putCfg.path)
                val patchMem = JSONObject(putCfg.body.readUtf8()).getJSONObject("config").getJSONObject("memory")
                assertFalse(patchMem.getBoolean("memory_enabled"))
                assertFalse(patchMem.getBoolean("write_approval"))
                server.takeRequest() // refresh GET /api/config

                // POST /api/memory/reset with explicit target memory | user | all
                for (target in MemoryResetTarget.entries) {
                    val deletedArr =
                        when (target) {
                            MemoryResetTarget.MEMORY -> JSONArray().put("MEMORY.md")
                            MemoryResetTarget.USER -> JSONArray().put("USER.md")
                            MemoryResetTarget.ALL -> JSONArray().put("MEMORY.md").put("USER.md")
                        }
                    server.enqueue(jsonResponse(JSONObject().put("ok", true).put("deleted", deletedArr).toString()))
                    val outcome = client.resetMemory("alpha", target)
                    assertTrue(outcome.ok)
                    assertEquals(deletedArr.length(), outcome.deletedFiles.size)
                    val resetReq = server.takeRequest()
                    assertEquals("POST", resetReq.method)
                    assertEquals("/api/memory/reset?profile=alpha", resetReq.path)
                    assertEquals(target.wireValue, JSONObject(resetReq.body.readUtf8()).getString("target"))
                }
            }
        }

    @Test
    fun externalProviderSwitchingConfigSchemaSecretRedactionAndSetup() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()

                // GET /api/memory/providers/{name}/config
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("name", "honcho")
                            .put("label", "Honcho")
                            .put(
                                "fields",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("key", "api_key")
                                            .put("label", "API Key")
                                            .put("kind", "secret")
                                            .put("value", "should-never-echo")
                                            .put("is_set", true)
                                            .put("required", true),
                                    ).put(
                                        JSONObject()
                                            .put("key", "mode")
                                            .put("label", "Mode")
                                            .put("kind", "select")
                                            .put("value", "cloud")
                                            .put("options", JSONArray().put(JSONObject().put("value", "cloud").put("label", "Cloud"))),
                                    ).put(
                                        JSONObject()
                                            .put("key", "base_url")
                                            .put("label", "Self-Hosted URL")
                                            .put("kind", "text")
                                            .put("when", JSONObject().put("mode", "self_hosted")),
                                    ),
                            ).put(
                                "setup",
                                JSONObject()
                                    .put("pip_dependencies", JSONArray().put("honcho-ai"))
                                    .put("dependencies_installed", false),
                            ).toString(),
                    ),
                )
                val schema = client.getMemoryProviderConfig("alpha", "honcho")
                assertEquals("Honcho", schema.label)
                assertEquals(3, schema.fields.size)
                // Secret fields MUST be cleared on read and redacted in toString()
                assertEquals("", schema.fields[0].value)
                assertTrue(schema.fields[0].isSet)
                assertTrue(schema.fields[0].toString().contains("<redacted>"))
                // Conditional `when` visibility evaluation
                assertFalse(isMemoryFieldVisible(schema.fields[2], mapOf("mode" to "cloud")))
                assertTrue(isMemoryFieldVisible(schema.fields[2], mapOf("mode" to "self_hosted")))
                assertEquals("/api/memory/providers/honcho/config?profile=alpha", server.takeRequest().path)

                // POST /api/memory/providers/{name}/setup
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("provider", "honcho")
                            .put(
                                "results",
                                JSONArray().put(
                                    JSONObject()
                                        .put("kind", "pip")
                                        .put("name", "honcho")
                                        .put("status", "installed")
                                        .put("command", "hermes pm install")
                                        .put("returncode", 0),
                                ),
                            ).put(
                                "status",
                                JSONObject()
                                    .put("name", "honcho")
                                    .put("available", true)
                                    .put("configured", true)
                                    .put("status", "ready"),
                            ).toString(),
                    ),
                )
                val setupOutcome = client.setupMemoryProvider("alpha", "honcho", mapOf("api_key" to "test-key"))
                assertTrue(setupOutcome.ok)
                assertEquals("installed", setupOutcome.results.single().status)
                assertEquals("ready", setupOutcome.updatedStatus?.status)
                assertEquals("/api/memory/providers/honcho/setup?profile=alpha", server.takeRequest().path)

                // PUT /api/memory/providers/{name}/config & PUT /api/memory/provider
                server.enqueue(jsonResponse(JSONObject().put("ok", true).put("active", "honcho").toString()))
                assertEquals("honcho", client.updateMemoryProviderConfig("alpha", "honcho", mapOf("mode" to "cloud")))
                val updateCfgReq = server.takeRequest()
                assertEquals("PUT", updateCfgReq.method)
                assertEquals("cloud", JSONObject(updateCfgReq.body.readUtf8()).getJSONObject("values").getString("mode"))

                server.enqueue(jsonResponse(JSONObject().put("ok", true).put("active", "").toString()))
                assertEquals("", client.setMemoryProvider("alpha", ""))
                val switchReq = server.takeRequest()
                assertEquals("PUT", switchReq.method)
                assertEquals("/api/memory/provider?profile=alpha", switchReq.path)
                assertEquals("", JSONObject(switchReq.body.readUtf8()).getString("provider"))
            }
        }

    @Test
    fun rejectsTraversalProviderNamesAndCurrentAliasWithZeroOutboundCalls() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()

                val traversal = runCatching { client.getMemoryProviderConfig("alpha", "../secrets") }.exceptionOrNull()
                assertTrue(traversal is IllegalArgumentException)
                assertEquals(0, server.requestCount)

                val currentReset = runCatching { client.resetMemory("current", MemoryResetTarget.ALL) }.exceptionOrNull()
                assertTrue(currentReset is ApiException)
                assertEquals(0, server.requestCount)

                api.clearSession()
                val signedOut = runCatching { client.setMemoryProvider("alpha", "honcho") }.exceptionOrNull()
                assertTrue(signedOut is ApiException && signedOut.httpCode == 401)
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun splitsMemoryAndUserEntriesAndMutatesViaLearningNodeApi() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()
                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put(
                                "nodes",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("id", "memory:memory:0:a1b2c3d4e5f6")
                                            .put("label", "Uses worktree")
                                            .put("kind", "memory")
                                            .put("memorySource", "memory")
                                            .put("category", "memory"),
                                    ).put(
                                        JSONObject()
                                            .put("id", "memory:profile:1:f6e5d4c3b2a1")
                                            .put("label", "Prefers concise replies")
                                            .put("kind", "memory")
                                            .put("memorySource", "profile")
                                            .put("category", "memory"),
                                    ),
                            ).put("edges", JSONArray())
                            .put(
                                "memory",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("source", "memory")
                                            .put("title", "Uses worktree")
                                            .put("body", "Uses git worktrees for isolated builds.")
                                            .put("fingerprint", "a1b2c3d4e5f6"),
                                    ).put(
                                        JSONObject()
                                            .put("source", "profile")
                                            .put("title", "Prefers concise replies")
                                            .put("body", "Keep answers concise and direct.")
                                            .put("fingerprint", "f6e5d4c3b2a1"),
                                    ),
                            ).toString(),
                    ),
                )

                val (memoryEntries, userEntries) = client.loadMemoryEntries("alpha")
                assertEquals(1, memoryEntries.size)
                assertEquals(1, userEntries.size)
                assertEquals("memory:memory:0:a1b2c3d4e5f6", memoryEntries[0].nodeId)
                assertEquals("memory:profile:1:f6e5d4c3b2a1", userEntries[0].nodeId)
                assertEquals("/api/learning/graph?profile=alpha", server.takeRequest().path)

                // Over-budget error from PUT /api/learning/node surfaces detail clearly
                server.enqueue(
                    MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"detail":"Replacement would put memory at 2,400/2,200 chars."}"""),
                )
                val overBudget =
                    runCatching {
                        client.updateLearningNode("alpha", "memory:memory:0:a1b2c3d4e5f6", "x".repeat(2400))
                    }.exceptionOrNull()
                assertTrue(overBudget is ApiException && overBudget.httpCode == 400)
                assertTrue(overBudget?.message.orEmpty().contains("2,200"))
            }
        }

    @Test
    fun splitMemoryChunkEntriesMatchesByFingerprintAndSourceEvenWhenNodesAreReordered() {
        val graph =
            StarMapGraph(
                nodes =
                    listOf(
                        // Intentionally reversed order: USER.md first, MEMORY.md second with shifted indices
                        StarMapNode(
                            id = "memory:profile:5:fp_user_1",
                            label = "User pref",
                            kind = StarMapNodeKind.MEMORY,
                            memorySource = StarMapMemorySource.PROFILE,
                        ),
                        StarMapNode(
                            id = "memory:memory:9:fp_mem_2",
                            label = "Second memory",
                            kind = StarMapNodeKind.MEMORY,
                            memorySource = StarMapMemorySource.MEMORY,
                        ),
                        StarMapNode(
                            id = "memory:memory:2:fp_mem_1",
                            label = "First memory",
                            kind = StarMapNodeKind.MEMORY,
                            memorySource = StarMapMemorySource.MEMORY,
                        ),
                    ),
                memory =
                    listOf(
                        StarMapMemoryCard(
                            source = StarMapMemorySource.MEMORY,
                            timestamp = null,
                            title = "First memory",
                            body = "First memory body",
                            fingerprint = "fp_mem_1",
                        ),
                        StarMapMemoryCard(
                            source = StarMapMemorySource.MEMORY,
                            timestamp = null,
                            title = "Second memory",
                            body = "Second memory body",
                            fingerprint = "fp_mem_2",
                        ),
                        StarMapMemoryCard(
                            source = StarMapMemorySource.PROFILE,
                            timestamp = null,
                            title = "User pref",
                            body = "User preference body",
                            fingerprint = "fp_user_1",
                        ),
                    ),
            )
        val (memEntries, userEntries) = splitMemoryChunkEntries(graph)
        assertEquals(listOf("memory:memory:2:fp_mem_1", "memory:memory:9:fp_mem_2"), memEntries.map { it.nodeId })
        assertEquals(listOf("memory:profile:5:fp_user_1"), userEntries.map { it.nodeId })
    }

    @Test
    fun aConflictingFingerprintNeverBorrowsAnotherCardsNodeEvenIfTheLabelMatches() {
        val source = StarMapMemorySource.MEMORY
        val other = StarMapNode("memory:memory:0:other", "Same", StarMapNodeKind.MEMORY, memorySource = source)
        val wrongSource = other.copy(id = "memory:profile:7:wanted")
        val cards =
            listOf(
                StarMapMemoryCard(source, null, "Same", "truncated", "wanted"),
                StarMapMemoryCard(source, null, "Same", "other", "other"),
            )
        val (entries, _) = splitMemoryChunkEntries(StarMapGraph(nodes = listOf(other, wrongSource), memory = cards))
        assertEquals(listOf("memory:memory:0:wanted", other.id), entries.map { it.nodeId })
        val fallback = cards.first().copy(fingerprint = "", title = "Unrelated")
        val (legacy, _) = splitMemoryChunkEntries(StarMapGraph(nodes = listOf(other), memory = listOf(fallback)))
        assertTrue(legacy.single().nodeId.isEmpty())
        val noConflict = StarMapGraph(memory = listOf(fallback))
        assertEquals("memory:memory:0", splitMemoryChunkEntries(noConflict).first.single().nodeId)
        val aligned = other.copy(label = fallback.title)

        fun target(vararg nodes: StarMapNode): String {
            val snapshot = noConflict.copy(nodes = nodes.toList())
            return splitMemoryChunkEntries(snapshot).first.single().nodeId
        }
        assertEquals(aligned.id, target(aligned))
        val duplicate = aligned.copy(id = "memory:memory:0:duplicate")
        assertTrue(target(aligned, duplicate).isEmpty())
        val profile = aligned.copy(id = "memory:profile:0:profile", memorySource = StarMapMemorySource.PROFILE)
        assertTrue(target(profile).isEmpty())
    }

    @Test
    fun repeatedTitlesAndFingerprintsKeepSeparateIdsAcrossSourcesAndUnorderedGraphs() {
        val memory = StarMapMemorySource.MEMORY
        val user = StarMapMemorySource.PROFILE
        val first = StarMapNode("memory:memory:1:shared", "Same", StarMapNodeKind.MEMORY, memorySource = memory)
        val last = first.copy(id = "memory:memory:7:shared")
        val profile = first.copy(id = "memory:profile:2:shared", memorySource = user)
        val card = StarMapMemoryCard(memory, null, "Same", "first", "shared")
        val cards = listOf(card, card.copy(body = "second"), card.copy(source = user), card.copy(fingerprint = ""))
        val graph = StarMapGraph(nodes = listOf(profile, first, last), memory = cards)
        val (regular, personal) = splitMemoryChunkEntries(graph)
        assertEquals(listOf(first.id, last.id, "memory:memory:3"), regular.map { it.nodeId })
        assertEquals(profile.id, personal.single().nodeId)
        val legacy = first.copy(id = "m1")
        val old = StarMapGraph(nodes = listOf(legacy), memory = listOf(card.copy(fingerprint = "")))
        assertEquals(legacy.id, splitMemoryChunkEntries(old).first.single().nodeId)
    }

    @Test
    fun detailRejectsExplicitMismatchesAndUsesTheGraphTypeOnlyWhenOmitted() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()
                val kind = StarMapNodeKind.MEMORY
                val malformed =
                    listOf(
                        """{"id":null}""",
                        """{"id":""}""",
                        """{"id":5}""",
                        """{"id":"other"}""",
                        """{"kind":"skill"}""",
                        """{"kind":"unknown"}""",
                        """{"kind":null}""",
                        """{"ok":"false"}""",
                    )
                for (raw in malformed) {
                    server.enqueue(jsonResponse(JSONObject(raw).put("content", "text").toString()))
                    val err = runCatching { client.getLearningNode("alpha", "item", kind) }.exceptionOrNull() as ApiException
                    assertEquals(502, err.httpCode)
                    assertEquals("GET", server.takeRequest().method)
                }
                server.enqueue(jsonResponse("""{"content":"  "}"""))
                val legacy = client.getLearningNode("alpha", "item", kind)
                assertEquals(kind, legacy.kind)
                assertEquals("  ", legacy.content)
                assertEquals(malformed.size + 1, server.requestCount)
            }
        }

    @Test
    fun ambiguousWriteReceiptsNeverDiscardTheDraftOrTriggerAnotherWrite() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()
                val replies = listOf("{}", """{"ok":"false"}""", """{"ok":true,"id":"other"}""", """{"ok":null}""")
                for (method in listOf("PUT", "DELETE")) {
                    for (raw in replies) {
                        server.enqueue(jsonResponse(raw))
                        val result =
                            runCatching {
                                if (method == "PUT") {
                                    client.updateLearningNode("alpha", "item", "changed")
                                } else {
                                    client.deleteLearningNode("alpha", "item")
                                }
                            }
                        val error = result.exceptionOrNull() as ApiException
                        assertTrue(error.maybeAccepted)
                        assertFalse(error.retryable)
                        assertEquals(method, server.takeRequest().method)
                    }
                }
                assertEquals(replies.size * 2, server.requestCount)
            }
        }

    @Test
    fun nodeWritesRequireAnExplicitReceiptExceptForNoContent() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()
                val replies = listOf(200 to "", 200 to "  ", 202 to "", 202 to """{"ok":true}""", 204 to "")
                for (method in listOf("PUT", "DELETE")) {
                    for ((code, body) in replies) {
                        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                        val result =
                            runCatching {
                                if (method == "PUT") {
                                    client.updateLearningNode("alpha", "item", "change")
                                } else {
                                    client.deleteLearningNode("alpha", "item")
                                }
                            }
                        if (code == 204) {
                            assertTrue(result.getOrThrow().ok)
                        } else {
                            val error = result.exceptionOrNull() as ApiException
                            assertTrue(error.maybeAccepted)
                            assertFalse(error.retryable)
                        }
                        assertEquals(method, server.takeRequest().method)
                    }
                }
                assertEquals(replies.size * 2, server.requestCount)
            }
        }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
}
