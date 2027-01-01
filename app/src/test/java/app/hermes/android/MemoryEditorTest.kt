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

    @Test
    fun pendingMemoryListApproveDiscardAndGuardContractsMatchV112() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()

                // pending_count parsed from GET /api/memory (defaults to 0 when omitted).
                server.enqueue(jsonResponse("""{"active":"","providers":[],"builtin_files":{"memory":10,"user":5},"pending_count":3}"""))
                assertEquals(3, client.getMemoryStatus("alpha", includeConfig = false).pendingCount)
                server.takeRequest()

                server.enqueue(jsonResponse("""{"active":"","providers":[],"builtin_files":{"memory":10,"user":5}}"""))
                assertEquals(0, client.getMemoryStatus("alpha", includeConfig = false).pendingCount)
                server.takeRequest()

                // GET /api/memory/pending parses stale, unpinned, unreadable, mixed-batch & preserves newlines.
                val pendingPayload =
                    JSONObject()
                        .put("write_approval", true)
                        .put(
                            "items",
                            JSONArray()
                                .put(
                                    JSONObject()
                                        .put("id", "a1b2c3d4")
                                        .put("origin", "background_review")
                                        .put("target", "memory")
                                        .put("action", "patch")
                                        .put("created_at", 1735000000.0)
                                        .put("summary", "更新偏好")
                                        .put("stale", false)
                                        .put("unpinned", false)
                                        .put(
                                            "operations",
                                            JSONArray().put(
                                                JSONObject()
                                                    .put("action", "patch")
                                                    .put("target", "memory")
                                                    .put("before", "line1\nold\nline3")
                                                    .put("after", "line1\nnew\nline3")
                                                    .put("old_text", "old")
                                                    .put("new_text", "new")
                                                    .put("pinned", true)
                                                    .put("stale", false),
                                            ),
                                        ),
                                ).put(
                                    JSONObject()
                                        .put("id", "deadbeef")
                                        .put("origin", "foreground")
                                        .put("target", "user")
                                        .put("action", "batch")
                                        .put("stale", false)
                                        .put("unpinned", false)
                                        .put(
                                            "operations",
                                            JSONArray()
                                                .put(JSONObject().put("action", "add").put("target", "user").put("new_text", "称呼：小陈"))
                                                .put(JSONObject().put("action", "add").put("target", "memory").put("new_text", "额外改动")),
                                        ),
                                ).put(
                                    JSONObject()
                                        .put("id", "00112233")
                                        .put("stale", true)
                                        .put("unpinned", false)
                                        .put("operations", JSONArray().put(JSONObject().put("action", "add").put("target", "memory"))),
                                ).put(
                                    JSONObject()
                                        .put("id", "44556677")
                                        .put("stale", false)
                                        .put("unpinned", true)
                                        .put("operations", JSONArray()),
                                ),
                        )
                server.enqueue(jsonResponse(pendingPayload.toString()))
                val queue = client.getPendingMemoryWrites("alpha")
                assertTrue(queue.writeApproval)
                assertEquals(4, queue.items.size)
                assertEquals(
                    "line1\nold\nline3",
                    queue.items[0]
                        .operations
                        .single()
                        .before,
                )
                assertTrue(queue.items[0].canApprove)
                assertFalse(queue.items[0].isMixedBatch)
                assertTrue(queue.items[1].isMixedBatch)
                assertFalse(queue.items[2].canApprove)
                assertFalse(queue.items[3].canApprove)
                assertEquals("/api/memory/pending?profile=alpha", server.takeRequest().path)

                // Invalid IDs, bare "all", empty ids, and "current" profile send 0 outbound requests.
                val beforeGuards = server.requestCount
                for (badId in listOf("../x", "ABCDEF12", "1234567", "012345678", "all")) {
                    assertTrue(runCatching { client.approvePendingMemory("alpha", badId) }.isFailure)
                    assertTrue(runCatching { client.discardPendingMemory("alpha", badId) }.isFailure)
                }
                assertTrue(runCatching { client.approvePendingMemory("alpha", "all", ids = emptyList()) }.isFailure)
                assertTrue(runCatching { client.discardPendingMemory("alpha", "a1b2c3d4", ids = listOf("a1b2c3d4")) }.isFailure)
                assertTrue(runCatching { client.approvePendingMemory("current", "a1b2c3d4") }.isFailure)
                assertEquals(beforeGuards, server.requestCount)

                // Single-ID approve surfaces warnings even when ok=true.
                server.enqueue(
                    jsonResponse(
                        """{"ok":true,"applied":1,"failed":[],"warnings":["a1b2c3d4: cleanup skipped"],"remaining":3}""",
                    ),
                )
                val singleApprove = client.approvePendingMemory("alpha", "a1b2c3d4")
                assertTrue(singleApprove.ok)
                assertEquals(1, singleApprove.applied)
                assertEquals(listOf("a1b2c3d4: cleanup skipped"), singleApprove.warnings)
                assertEquals(3, singleApprove.remaining)
                val singleReq = server.takeRequest()
                assertEquals("POST", singleReq.method)
                assertEquals("/api/memory/pending/a1b2c3d4/approve?profile=alpha", singleReq.path)

                // Batch approve sends deduped explicit ids and keeps partial failures.
                server.enqueue(
                    jsonResponse(
                        """{"ok":false,"applied":1,"failed":[{"id":"deadbeef","error":"entry changed"}],"warnings":[],"remaining":2}""",
                    ),
                )
                val batchApprove = client.approvePendingMemory("alpha", "all", ids = listOf("a1b2c3d4", "deadbeef", "a1b2c3d4"))
                assertFalse(batchApprove.ok)
                assertEquals(1, batchApprove.applied)
                assertEquals("deadbeef", batchApprove.failed.single().id)
                val batchReq = server.takeRequest()
                assertEquals("/api/memory/pending/all/approve?profile=alpha", batchReq.path)
                val idsJson = JSONObject(batchReq.body.readUtf8()).getJSONArray("ids")
                assertEquals(listOf("a1b2c3d4", "deadbeef"), List(idsJson.length()) { idsJson.getString(it) })

                // Batch discard sends explicit ids.
                server.enqueue(jsonResponse("""{"ok":true,"discarded":1,"failed":[],"remaining":1}"""))
                val discard = client.discardPendingMemory("alpha", "all", ids = listOf("deadbeef"))
                assertTrue(discard.ok)
                assertEquals(1, discard.discarded)
                assertEquals(1, discard.remaining)
                val discReq = server.takeRequest()
                assertEquals("/api/memory/pending/all/discard?profile=alpha", discReq.path)
                assertEquals("deadbeef", JSONObject(discReq.body.readUtf8()).getJSONArray("ids").getString(0))

                // 404/405 preserve exact httpCode for legacy runtime fallback.
                for (code in listOf(404, 405)) {
                    server.enqueue(MockResponse().setResponseCode(code).setBody("""{"detail":"not found"}"""))
                    val err = runCatching { client.getPendingMemoryWrites("alpha") }.exceptionOrNull() as ApiException
                    assertEquals(code, err.httpCode)
                    server.takeRequest()
                }
            }
        }

    @Test
    fun resetMemoryHttp500MarksMaybeAcceptedAndTriggersReadbackBeforeNextConfirm() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()

                // Simulate partial HTTP 500 on POST /api/memory/reset after deleting MEMORY.md (leaving USER.md = 120 B).
                server.enqueue(
                    MockResponse()
                        .setResponseCode(500)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"detail":"partial reset error"}"""),
                )
                val resetErr = runCatching { client.resetMemory("alpha", MemoryResetTarget.ALL) }.exceptionOrNull() as ApiException
                assertEquals(500, resetErr.httpCode)
                assertTrue(resetErr.maybeAccepted)
                assertEquals("/api/memory/reset?profile=alpha", server.takeRequest().path)

                // Single-use reset helper surfaces partial-delete warning, finishes busy state, and triggers readback.
                server.enqueue(
                    MockResponse()
                        .setResponseCode(500)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"detail":"failed removing USER.md"}"""),
                )
                server.enqueue(
                    jsonResponse(
                        """{"active":"","providers":[],"builtin_files":{"memory":0,"user":120}}""",
                    ),
                )
                val events = mutableListOf<String>()
                var failureMessage = ""
                val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.ALL,
                    client = client,
                    onReloadAfter = { events.add("reload") },
                    onAccessDenied = { events.add("denied") },
                    onSuccess = { events.add("success:$it") },
                    onFailure = {
                        failureMessage = it
                        events.add("failure")
                    },
                    onFinish = { events.add("finish") },
                )
                assertEquals(listOf("failure", "finish", "reload"), events)
                assertTrue(failureMessage.contains("可能已部分删除"))
                assertEquals("/api/memory/reset?profile=alpha", server.takeRequest().path)
                val refreshedStatus = client.getMemoryStatus("alpha", includeConfig = false)
                assertEquals(0L, refreshedStatus.memoryBytes)
                assertEquals(120L, refreshedStatus.userBytes)
                assertEquals("/api/memory?profile=alpha", server.takeRequest().path)

                // 403 must call onAccessDenied and MUST NOT trigger reload.
                server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"forbidden"}"""))
                val deniedEvents = mutableListOf<String>()
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.MEMORY,
                    client = client,
                    onReloadAfter = { deniedEvents.add("reload") },
                    onAccessDenied = { deniedEvents.add("denied") },
                    onSuccess = { deniedEvents.add("success") },
                    onFailure = { deniedEvents.add("failure") },
                    onFinish = { deniedEvents.add("finish") },
                )
                assertEquals(listOf("denied"), deniedEvents)
            }
        }

    @Test
    fun resetMemoryEmpty202MissingDeletedOrOkFalseNeverReportsCompletedAndNeverAutoResends() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()

                // Empty 202, 202 with JSON body, empty 200, missing `deleted`, non-array `deleted`, missing `ok`, and malformed JSON.
                val uncertainResponses =
                    listOf(
                        202 to "",
                        202 to """{"ok":true,"deleted":["MEMORY.md"]}""",
                        200 to "",
                        200 to """{"ok":true}""",
                        200 to """{"ok":true,"deleted":"MEMORY.md"}""",
                        200 to """{"deleted":["MEMORY.md"]}""",
                        200 to """{"ok":true,"deleted":[123]}""",
                        200 to "{truncated",
                    )
                var expectedPostCount = 0
                val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
                for ((code, body) in uncertainResponses) {
                    server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                    val events = mutableListOf<String>()
                    executeSingleUseMemoryReset(
                        resources = zhRes,
                        profile = "alpha",
                        target = MemoryResetTarget.ALL,
                        client = client,
                        onReloadAfter = { events.add("reload") },
                        onAccessDenied = { events.add("denied") },
                        onSuccess = { events.add("success:$it") },
                        onFailure = { events.add("failure:$it") },
                        onFinish = { events.add("finish") },
                    )
                    expectedPostCount++
                    assertEquals(expectedPostCount, server.requestCount)
                    assertTrue(
                        "Expected failure (never success) for ($code, '$body'), got $events",
                        events.size == 3 && events[0].startsWith("failure:") && events[1] == "finish" && events[2] == "reload",
                    )
                }

                // Explicit ok=false with valid deleted array MUST also report failure (never completed) and never auto-resend.
                server.enqueue(jsonResponse("""{"ok":false,"deleted":["MEMORY.md"]}"""))
                val okFalseEvents = mutableListOf<String>()
                var okFalseMessage = ""
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.ALL,
                    client = client,
                    onReloadAfter = { okFalseEvents.add("reload") },
                    onAccessDenied = { okFalseEvents.add("denied") },
                    onSuccess = { okFalseEvents.add("success:$it") },
                    onFailure = {
                        okFalseMessage = it
                        okFalseEvents.add("failure")
                    },
                    onFinish = { okFalseEvents.add("finish") },
                )
                assertEquals(expectedPostCount + 1, server.requestCount)
                assertEquals(listOf("failure", "finish", "reload"), okFalseEvents)
                assertTrue(okFalseMessage.contains("未确认重置完成"))

                // Valid ok=true with empty deleted array reports completed (original files empty).
                server.enqueue(jsonResponse("""{"ok":true,"deleted":[]}"""))
                val emptyOkEvents = mutableListOf<String>()
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.MEMORY,
                    client = client,
                    onReloadAfter = { emptyOkEvents.add("reload") },
                    onAccessDenied = { emptyOkEvents.add("denied") },
                    onSuccess = { emptyOkEvents.add("success:$it") },
                    onFailure = { emptyOkEvents.add("failure:$it") },
                    onFinish = { emptyOkEvents.add("finish") },
                )
                assertEquals(expectedPostCount + 2, server.requestCount)
                assertEquals(3, emptyOkEvents.size)
                assertTrue(emptyOkEvents[0].startsWith("success:"))
                assertEquals("finish", emptyOkEvents[1])
                assertEquals("reload", emptyOkEvents[2])

                // Partial 500 followed by failing refresh: reset message remains separate from refresh error, zero auto-resends.
                val resetPostsBefore = server.requestCount
                server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"partial"}"""))
                var preservedResetFeedback: String? = null
                var refreshError: String? = null
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.ALL,
                    client = client,
                    onReloadAfter = {
                        refreshError = null // simulates loadAll() clearing only refresh error
                        refreshError = "refresh failed"
                    },
                    onAccessDenied = {},
                    onSuccess = { preservedResetFeedback = it },
                    onFailure = { preservedResetFeedback = it },
                    onFinish = {},
                )
                assertEquals(resetPostsBefore + 1, server.requestCount)
                assertTrue(preservedResetFeedback.orEmpty().contains("可能已部分删除"))
                assertEquals("refresh failed", refreshError)
            }
        }

    @Test
    fun pendingMemoryApproveAndDiscardRejectEmpty202204MissingFieldsAndMalformedJsonWithMaybeAccepted() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()
                val badApproveResponses =
                    listOf(
                        202 to "",
                        202 to """{"ok":true,"applied":1,"remaining":0}""",
                        204 to "",
                        200 to "",
                        200 to """{"applied":1,"remaining":0}""",
                        200 to """{"ok":true,"remaining":0}""",
                        200 to """{"ok":true,"applied":1}""",
                        200 to """{"ok":true,"applied":"1","remaining":0}""",
                        200 to """{"ok":true,"applied":-1,"remaining":0}""",
                        200 to "{truncated",
                    )
                var expectedRequests = 0
                for ((code, body) in badApproveResponses) {
                    server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                    val err = runCatching { client.approvePendingMemory("alpha", "a1b2c3d4") }.exceptionOrNull() as? ApiException
                    expectedRequests++
                    assertEquals(expectedRequests, server.requestCount)
                    assertTrue(
                        "Expected maybeAccepted ApiException for approve ($code, '$body'), got $err",
                        err != null && err.maybeAccepted && !err.retryable,
                    )
                }

                val badDiscardResponses =
                    listOf(
                        202 to "",
                        204 to "",
                        200 to "",
                        200 to """{"discarded":1,"remaining":0}""",
                        200 to """{"ok":true,"remaining":0}""",
                        200 to """{"ok":true,"discarded":1}""",
                        200 to """{"ok":true,"discarded":"1","remaining":0}""",
                        200 to "{truncated",
                    )
                for ((code, body) in badDiscardResponses) {
                    server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                    val err = runCatching { client.discardPendingMemory("alpha", "a1b2c3d4") }.exceptionOrNull() as? ApiException
                    expectedRequests++
                    assertEquals(expectedRequests, server.requestCount)
                    assertTrue(
                        "Expected maybeAccepted ApiException for discard ($code, '$body'), got $err",
                        err != null && err.maybeAccepted && !err.retryable,
                    )
                }

                // Valid ok=true with applied=0 (already handled by another client) parses cleanly without fabricating success.
                server.enqueue(jsonResponse("""{"ok":true,"applied":0,"failed":[],"warnings":[],"remaining":2}"""))
                val handledElsewhere = client.approvePendingMemory("alpha", "a1b2c3d4")
                assertTrue(handledElsewhere.ok)
                assertEquals(0, handledElsewhere.applied)
                assertEquals(2, handledElsewhere.remaining)
            }
        }

    @Test
    fun preSendBackoffAndDeferredErrorsArePreservedWithoutMaybeAcceptedAndConfigFailureIsNeverFabricated() =
        runTest {
            val backoff = AuthRefreshBackoffException(503, 15_000L)
            val mappedBackoffIo = mapMemoryTransportFailure(AuthRefreshBackoffIOException(backoff), isWrite = true)
            assertTrue(mappedBackoffIo is AuthRefreshBackoffApiException)
            assertFalse((mappedBackoffIo as ApiException).maybeAccepted)
            assertTrue(mappedBackoffIo.retryable)
            assertFalse(isUncertainMemoryNodeMutationError(mappedBackoffIo))

            val mappedBackoff = mapMemoryTransportFailure(backoff, isWrite = true)
            assertTrue(mappedBackoff is AuthRefreshBackoffApiException)
            assertFalse((mappedBackoff as ApiException).maybeAccepted)

            val deferred = ServiceReadDeferred(ServiceIssue.SERVER, 12_345L)
            val mappedDeferred = mapMemoryTransportFailure(DeferredServiceReadIOException(deferred), isWrite = true)
            assertTrue(mappedDeferred is ServiceReadDeferred)
            assertFalse((mappedDeferred as ApiException).maybeAccepted)
            assertFalse(isUncertainMemoryNodeMutationError(mappedDeferred))

            assertTrue(isUncertainMemoryNodeMutationError(ApiException("lost receipt", 503, retryable = true, maybeAccepted = true)))
            assertFalse(isUncertainMemoryNodeMutationError(ApiException("denied", 403, maybeAccepted = true)))
            assertFalse(isUncertainMemoryNodeMutationError(ApiException("bad request", 400, maybeAccepted = false)))

            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()

                // getMemoryStatus(includeConfig = true) must propagate transient GET /api/config failure
                // instead of fabricating writeApproval = false defaults.
                server.enqueue(jsonResponse("""{"active":"","providers":[],"builtin_files":{"memory":10,"user":5}}"""))
                server.enqueue(MockResponse().setResponseCode(503).setBody("""{"detail":"config temporarily unavailable"}"""))
                val statusErr = runCatching { client.getMemoryStatus("alpha", includeConfig = true) }.exceptionOrNull() as? ApiException
                assertEquals(503, statusErr?.httpCode)
                server.takeRequest()
                server.takeRequest()

                // updateMemoryConfig must also propagate transient follow-up GET /api/config failure.
                server.enqueue(jsonResponse("""{"ok":true}"""))
                server.enqueue(MockResponse().setResponseCode(503).setBody("""{"detail":"config readback failed"}"""))
                val updateErr = runCatching { client.updateMemoryConfig("alpha", writeApproval = true) }.exceptionOrNull() as? ApiException
                assertEquals(503, updateErr?.httpCode)
            }
        }

    @Test
    fun executeSingleUseMemoryResetSeparatesPreSendBackoffFromRealSentFailuresWithoutRetrying() =
        runTest {
            val backoffErr = AuthRefreshBackoffApiException(AuthRefreshBackoffException(503, 15_000L))
            val deferredErr = ServiceReadDeferred(ServiceIssue.SERVER, 12_345L)
            assertFalse(isUncertainMemoryResetError(backoffErr))
            assertFalse(isUncertainMemoryResetError(deferredErr))
            assertFalse(isUncertainMemoryResetError(ApiException("denied", 401, maybeAccepted = true)))
            assertFalse(isUncertainMemoryResetError(ApiException("forbidden", 403, maybeAccepted = true)))
            assertFalse(isUncertainMemoryResetError(ApiException("not implemented", 501, maybeAccepted = false)))
            assertFalse(isUncertainMemoryResetError(ApiException("bad request", 400, maybeAccepted = false)))
            assertTrue(isUncertainMemoryResetError(ApiException("sent 503", 503, retryable = true, maybeAccepted = true)))
            assertTrue(isUncertainMemoryResetError(ApiException("timeout", 408, retryable = true, maybeAccepted = false)))
            assertTrue(isUncertainMemoryResetError(ApiException("disconnect", 502, retryable = false, maybeAccepted = true)))

            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()

                // 1. Pre-send AuthRefreshBackoffApiException: never claims partial deletion, never reloads into backoff, never retries.
                var calls = 0
                var reloads = 0
                var finishes = 0
                var denied = 0
                var failureMsg: String? = null
                val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.ALL,
                    client = client,
                    onReloadAfter = { reloads++ },
                    onAccessDenied = { denied++ },
                    onSuccess = { error("unexpected success: $it") },
                    onFailure = { failureMsg = it },
                    onFinish = { finishes++ },
                    reset = {
                        calls++
                        throw backoffErr
                    },
                )
                assertEquals(1, calls)
                assertEquals(0, reloads)
                assertEquals(1, finishes)
                assertEquals(0, denied)
                assertFalse("Pre-send refresh 503 must not report partial deletion: $failureMsg", failureMsg.orEmpty().contains("可能已部分删除"))

                // 2. Pre-send ServiceReadDeferred: same non-partial behavior with zero reload and zero retry.
                calls = 0
                reloads = 0
                finishes = 0
                failureMsg = null
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.MEMORY,
                    client = client,
                    onReloadAfter = { reloads++ },
                    onAccessDenied = { denied++ },
                    onSuccess = { error("unexpected success: $it") },
                    onFailure = { failureMsg = it },
                    onFinish = { finishes++ },
                    reset = {
                        calls++
                        throw deferredErr
                    },
                )
                assertEquals(1, calls)
                assertEquals(0, reloads)
                assertEquals(1, finishes)
                assertEquals(0, denied)
                assertFalse("Deferred pre-send must not report partial deletion: $failureMsg", failureMsg.orEmpty().contains("可能已部分删除"))

                // 3. Real-sent HTTP 503 via MockWebServer: preserves unknown-outcome warning + readback reload, zero auto-retry.
                val startReqCount = server.requestCount
                server.enqueue(MockResponse().setResponseCode(503).setBody("""{"detail":"upstream error"}"""))
                reloads = 0
                finishes = 0
                failureMsg = null
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.ALL,
                    client = client,
                    onReloadAfter = { reloads++ },
                    onAccessDenied = { denied++ },
                    onSuccess = { error("unexpected success: $it") },
                    onFailure = { failureMsg = it },
                    onFinish = { finishes++ },
                )
                assertEquals(startReqCount + 1, server.requestCount)
                assertEquals(1, reloads)
                assertEquals(1, finishes)
                assertEquals(0, denied)
                assertTrue("Real-sent 503 must warn of possible partial deletion: $failureMsg", failureMsg.orEmpty().contains("可能已部分删除"))

                // 4. Real-sent disconnect after request: preserves unknown-outcome warning + readback reload, zero auto-retry.
                val discStartCount = server.requestCount
                server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST))
                reloads = 0
                finishes = 0
                failureMsg = null
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.USER,
                    client = client,
                    onReloadAfter = { reloads++ },
                    onAccessDenied = { denied++ },
                    onSuccess = { error("unexpected success: $it") },
                    onFailure = { failureMsg = it },
                    onFinish = { finishes++ },
                )
                assertEquals(discStartCount + 1, server.requestCount)
                assertEquals(1, reloads)
                assertEquals(1, finishes)
                assertEquals(0, denied)
                assertTrue("Disconnect must warn of possible partial deletion: $failureMsg", failureMsg.orEmpty().contains("可能已部分删除"))

                // 5. HTTP 401 (injected to avoid triggering auth-refresh round-trip) and 403 (real MockWebServer)
                // route to onAccessDenied without failure, reload, or retry.
                calls = 0
                reloads = 0
                finishes = 0
                denied = 0
                failureMsg = null
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.MEMORY,
                    client = client,
                    onReloadAfter = { reloads++ },
                    onAccessDenied = { denied++ },
                    onSuccess = { error("unexpected success: $it") },
                    onFailure = { failureMsg = it },
                    onFinish = { finishes++ },
                    reset = {
                        calls++
                        throw ApiException("denied", 401)
                    },
                )
                assertEquals(1, calls)
                assertEquals(1, denied)
                assertEquals(0, reloads)
                assertEquals(0, finishes)
                assertEquals(null, failureMsg)

                val deniedReqBefore = server.requestCount
                server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"denied"}"""))
                reloads = 0
                finishes = 0
                denied = 0
                failureMsg = null
                executeSingleUseMemoryReset(
                    resources = zhRes,
                    profile = "alpha",
                    target = MemoryResetTarget.MEMORY,
                    client = client,
                    onReloadAfter = { reloads++ },
                    onAccessDenied = { denied++ },
                    onSuccess = { error("unexpected success: $it") },
                    onFailure = { failureMsg = it },
                    onFinish = { finishes++ },
                )
                assertEquals(deniedReqBefore + 1, server.requestCount)
                assertEquals(1, denied)
                assertEquals(0, reloads)
                assertEquals(0, finishes)
                assertEquals(null, failureMsg)

                // 6. HTTP 501 and 400 show definite error without partial-deletion warning and reload once without retrying.
                for (code in listOf(501, 400)) {
                    val reqBefore = server.requestCount
                    server.enqueue(MockResponse().setResponseCode(code).setBody("""{"detail":"not allowed"}"""))
                    reloads = 0
                    finishes = 0
                    denied = 0
                    failureMsg = null
                    executeSingleUseMemoryReset(
                        resources = zhRes,
                        profile = "alpha",
                        target = MemoryResetTarget.MEMORY,
                        client = client,
                        onReloadAfter = { reloads++ },
                        onAccessDenied = { denied++ },
                        onSuccess = { error("unexpected success: $it") },
                        onFailure = { failureMsg = it },
                        onFinish = { finishes++ },
                    )
                    assertEquals(reqBefore + 1, server.requestCount)
                    assertEquals(1, reloads)
                    assertEquals(1, finishes)
                    assertEquals(0, denied)
                    assertFalse("HTTP $code must not claim partial deletion: $failureMsg", failureMsg.orEmpty().contains("可能已部分删除"))
                }
            }
        }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
}
