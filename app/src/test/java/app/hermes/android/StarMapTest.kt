package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import kotlin.math.abs
import kotlin.math.ceil

class StarMapTest {
    private fun sampleGraph(): StarMapGraph =
        StarMapGraph(
            nodes =
                listOf(
                    StarMapNode(
                        id = "skill-a",
                        label = "skill-a",
                        kind = StarMapNodeKind.SKILL,
                        category = "devops",
                        timestamp = 1_699_900_000L,
                        useCount = 7,
                        state = StarMapNodeState.ACTIVE,
                        createdBy = StarMapCreatedBy.AGENT,
                        pinned = true,
                    ),
                    StarMapNode(
                        id = "skill-b",
                        label = "skill-b",
                        kind = StarMapNodeKind.SKILL,
                        category = "devops",
                        timestamp = 1_699_950_000L,
                        useCount = 0,
                        state = StarMapNodeState.DRAFT,
                        createdBy = StarMapCreatedBy.LEARN,
                        pinned = false,
                    ),
                    StarMapNode(
                        id = "memory:profile:0:deadbeef1234",
                        label = "A fact",
                        kind = StarMapNodeKind.MEMORY,
                        category = "memory",
                        timestamp = 1_700_000_000L,
                        useCount = 0,
                        state = StarMapNodeState.ACTIVE,
                        createdBy = StarMapCreatedBy.NONE,
                        memorySource = StarMapMemorySource.PROFILE,
                        pinned = false,
                    ),
                ),
            edges =
                listOf(
                    StarMapEdge("skill-a", "skill-b"),
                    StarMapEdge("skill-b", "memory:profile:0:deadbeef1234"),
                ),
            memory =
                listOf(
                    StarMapMemoryCard(
                        source = StarMapMemorySource.PROFILE,
                        timestamp = 1_700_000_000L,
                        title = "Tone",
                        body = "Prefers concise answers. Private SSN 123-45-6789.",
                        fingerprint = "deadbeef1234",
                    ),
                    StarMapMemoryCard(
                        source = StarMapMemorySource.MEMORY,
                        timestamp = null,
                        title = "Env",
                        body = "Uses a worktree with private internal notes.",
                        fingerprint = "cafe01234567",
                    ),
                ),
        )

    private fun topology(graph: StarMapGraph): List<Pair<Int, Int>> {
        val indexById = graph.nodes.withIndex().associate { it.value.id to it.index }
        return graph.edges.map { indexById.getValue(it.source) to indexById.getValue(it.target) }
    }

    @Test
    fun hmlV3CodecPreservesVisualizationAndRebuildsClusters() {
        val original = sampleGraph()
        val code = StarMapShareCodec.encode(original)
        assertTrue(code.startsWith("HML"))

        val decoded = StarMapShareCodec.decode(code)
        val span = 1_700_000_000L - 1_699_900_000L
        val tolerance = ceil(span.toDouble() / 4095.0).toLong() + 1L

        assertTrue(decoded.stats.imported)
        assertEquals(original.nodes.size, decoded.nodes.size)
        decoded.nodes.forEachIndexed { idx, d ->
            val o = original.nodes[idx]
            assertEquals(o.kind, d.kind)
            assertEquals(o.label, d.label)
            assertEquals(o.useCount, d.useCount)
            assertEquals(o.state, d.state)
            assertEquals(o.pinned, d.pinned)
            assertEquals(o.category, d.category)
            assertEquals(o.memorySource, d.memorySource)
            assertEquals(o.createdBy, d.createdBy)
            val oTs = o.timestamp
            if (oTs == null) {
                assertNull(d.timestamp)
            } else {
                assertTrue(abs((d.timestamp ?: 0L) - oTs) <= tolerance)
            }
        }
        assertEquals(topology(original), topology(decoded))
        assertEquals(2, decoded.clusters.find { it.category == "devops" }?.count)
        assertEquals("s0", decoded.nodes[0].id)
        assertEquals("memory:profile:2", decoded.nodes[2].id)
    }

    @Test
    fun hmlV3StrictlyOmitsPersonalMemoryProseAndTrimsLongLabels() {
        val overlongLabel = "L".repeat(95)
        val sensitiveProse = "Private SSN 123-45-6789"
        val graph =
            sampleGraph().let { base ->
                base.copy(
                    nodes =
                        base.nodes.mapIndexed { idx, node ->
                            if (idx == 0) node.copy(label = overlongLabel) else node
                        },
                )
            }

        val code = StarMapShareCodec.encode(graph)
        val rawInflated = StarMapShareCodec.decodeRawPayloadBytes(code).toString(Charsets.UTF_8)
        val decoded = StarMapShareCodec.decode(code)

        // Personal memory prose MUST NEVER appear in either the encoded share code or the inflated bitstream!
        assertFalse(code.contains(sensitiveProse))
        assertFalse(rawInflated.contains(sensitiveProse))
        assertFalse(rawInflated.contains("Prefers concise answers"))
        assertFalse(rawInflated.contains("private internal notes"))
        assertTrue(decoded.memory.isEmpty())

        // Labels MUST be strictly trimmed to <= 64 characters.
        assertEquals(StarMapShareCodec.MAX_LABEL_LENGTH, decoded.nodes[0].label.length)

        // Contrast: explicit raw export DOES include personal memory prose and labels itself explicitly.
        val rawExport = formatRawStarMapExportJson(graph)
        assertTrue(rawExport.contains("\"includes_personal_memory_prose\": true"))
        assertTrue(rawExport.contains(sensitiveProse))
    }

    @Test
    fun sharingRedactsFirstLinesEvenWhenTheServiceAlsoUsesThemAsNodeLabels() {
        val secret = "周五带走书桌上的乐谱"
        val privateCategory = "私人日程"
        val base = sampleGraph()
        val masked =
            base.copy(
                nodes =
                    base.nodes.map {
                        if (it.kind == StarMapNodeKind.MEMORY) it.copy(label = secret, category = privateCategory) else it
                    },
                memory = base.memory.map { it.copy(title = secret, body = "$secret\nnever shared") },
            )
        for (graph in listOf(masked, masked.copy(memory = emptyList()))) {
            val code = StarMapShareCodec.encodeForSharing(graph)
            val inflated = StarMapShareCodec.decodeRawPayloadBytes(code).toString(Charsets.UTF_8)
            val preview = StarMapShareCodec.decode(code)
            assertFalse(inflated.contains(secret))
            assertFalse(inflated.contains("never shared"))
            assertFalse(inflated.contains(privateCategory))
            assertFalse(inflated.contains("deadbeef1234"))
            assertEquals("记忆 1", preview.nodes.last().label)
            assertEquals("memory", preview.nodes.last().category)
            assertEquals("skill-a", preview.nodes.first().label)
            assertEquals(topology(graph), topology(preview))
            assertEquals(graph.nodes.last().timestamp, preview.nodes.last().timestamp)
            assertTrue(preview.memory.isEmpty())
        }
        assertEquals(secret, masked.nodes.last().label)
        val raw = formatRawStarMapExportJson(masked)
        assertTrue(raw.contains(secret))
        assertTrue(JSONObject(raw).getBoolean("memory_cards_may_be_truncated"))
    }

    @Test
    fun hmlV3HandlesEdgeCasesCompactnessWhitespaceAndCorruption() {
        // Empty graph
        val emptyDecoded = StarMapShareCodec.decode(StarMapShareCodec.encode(StarMapGraph()))
        assertTrue(emptyDecoded.nodes.isEmpty())
        assertTrue(emptyDecoded.edges.isEmpty())

        // Dangling edges dropped & null timestamps preserved
        val withDangling =
            sampleGraph().let { g ->
                g.copy(
                    nodes = g.nodes.mapIndexed { idx, n -> if (idx == 1) n.copy(timestamp = null) else n },
                    edges = g.edges + StarMapEdge("skill-a", "missing-node"),
                )
            }
        val decodedDangling = StarMapShareCodec.decode(StarMapShareCodec.encode(withDangling))
        assertEquals(2, decodedDangling.edges.size)
        assertNull(decodedDangling.nodes[1].timestamp)

        // Whitespace tolerance (internal wraps, tabs, spaces) & prefix-optional decode
        val code = StarMapShareCodec.encode(sampleGraph())
        val wrapped = "  ${code.take(18)}\n\t${code.drop(18)}  "
        assertEquals(3, StarMapShareCodec.decode(wrapped).nodes.size)
        assertEquals(3, StarMapShareCodec.decode(code.removePrefix("HML")).nodes.size)

        // Compactness on 500-node graph
        val largeNodes =
            List(500) { i ->
                StarMapNode(
                    id = "s$i",
                    label = "A fairly verbose skill label number $i",
                    kind = StarMapNodeKind.SKILL,
                    category = "cat-${i % 8}",
                    timestamp = 1_700_000_000L + i * 3600L,
                    useCount = i % 50,
                    state = StarMapNodeState.ACTIVE,
                    createdBy = StarMapCreatedBy.AGENT,
                )
            }
        val largeGraph = StarMapGraph(nodes = largeNodes)
        val largeCode = StarMapShareCodec.encode(largeGraph)
        val naiveJsonLen = formatRawStarMapExportJson(largeGraph).length
        assertTrue(
            "Expected compact HML code (${largeCode.length}) < naive JSON / 5 (${naiveJsonLen / 5})",
            largeCode.length < naiveJsonLen / 5,
        )

        // Rejects garbage, empty, and bit-flipped codes
        assertTrue(runCatching { StarMapShareCodec.decode("") }.exceptionOrNull() is StarMapShareCodeException)
        assertTrue(runCatching { StarMapShareCodec.decode("not a real code !!!") }.exceptionOrNull() is StarMapShareCodeException)

        val mid = code.length / 2
        val flipped = code.substring(0, mid) + (if (code[mid] == 'A') 'B' else 'A') + code.substring(mid + 1)
        val corruptErr = runCatching { StarMapShareCodec.decode(flipped) }.exceptionOrNull()
        assertTrue(corruptErr is StarMapShareCodeException)
    }

    @Test
    fun layoutFilteringAndTimelineReplayScrubberWorkDeterministically() {
        val graph = sampleGraph()
        val layout = computeStarMapLayout(graph)
        assertEquals(3, layout.positions.size)
        assertEquals(4, layout.rings.size)
        layout.positions.values.forEach { pt ->
            assertTrue(pt.x.isFinite() && pt.y.isFinite() && pt.radius > 0f)
        }

        // Timeline replay scrubber at 0% reveals only the earliest node (1_699_900_000) and drops hidden edges
        val startSlice = filterStarMapGraph(graph, StarMapFilter(timelineProgress = 0f))
        assertEquals(listOf("skill-a"), startSlice.nodes.map { it.id })
        assertTrue(startSlice.edges.isEmpty())

        // At 50%, skill-a and skill-b are visible along with their edge
        val midSlice = filterStarMapGraph(graph, StarMapFilter(timelineProgress = 0.5f))
        assertEquals(listOf("skill-a", "skill-b"), midSlice.nodes.map { it.id })
        assertEquals(1, midSlice.edges.size)

        // Category + state + search filters
        val draftOnly = filterStarMapGraph(graph, StarMapFilter(state = StarMapNodeState.DRAFT))
        assertEquals(listOf("skill-b"), draftOnly.nodes.map { it.id })

        val searchMem = filterStarMapGraph(graph, StarMapFilter(query = "fact"))
        assertEquals(listOf("memory:profile:0:deadbeef1234"), searchMem.nodes.map { it.id })

        // formatStarMapEpochDate handles both epoch-seconds and epoch-milliseconds identically
        assertEquals(formatStarMapEpochDate(1_700_000_000L), formatStarMapEpochDate(1_700_000_000_000L))
        assertEquals("全部时间", formatStarMapEpochDate(0L))
    }

    @Test
    fun lastStarDoesNotAppearBeforeTheDisplayedCutoffAndUndatedNodesRemainVisible() {
        val undated = StarMapNode("undated", "No date", StarMapNodeKind.SKILL)
        val graph = sampleGraph().let { it.copy(nodes = it.nodes + undated) }
        val slice = filterStarMapGraph(graph, StarMapFilter(timelineProgress = 0.999f))
        assertEquals(listOf("skill-a", "skill-b", "undated"), slice.nodes.map { it.id })
        assertEquals(listOf(StarMapEdge("skill-a", "skill-b")), slice.edges)
        assertEquals(graph.nodes, filterStarMapGraph(graph, StarMapFilter(timelineProgress = 1f)).nodes)
        assertEquals(100L, starMapTimelineCutoff(100L, 200L, -0.5f))
        assertEquals(150L, starMapTimelineCutoff(100L, 200L, 0.5f))
        assertEquals(200L, starMapTimelineCutoff(100L, 200L, 1.5f))
    }

    @Test
    fun refreshCannotLeaveSearchConstrainedByInvisibleCategoryOrDisabledTimeline() {
        val graph = sampleGraph().let { it.copy(clusters = rebuildStarMapClusters(it.nodes)) }
        val filter = StarMapFilter(kind = StarMapNodeKind.MEMORY, category = "devops", query = "FACT", timelineProgress = 0.4f)
        assertEquals(filter, filter.forRefreshedGraph(graph))
        val single = graph.copy(nodes = graph.nodes.takeLast(1), clusters = graph.clusters.filter { it.category == "memory" })
        val refreshed = filter.forRefreshedGraph(single)
        assertEquals(filter.copy(category = null, timelineProgress = 1f), refreshed)
        assertEquals(single.nodes, filterStarMapGraph(single, refreshed).nodes)
        assertEquals(filter.copy(category = null), filter.copy(category = "retired").forRefreshedGraph(graph))
    }

    @Test
    fun learningGraphAndNodeMutationsOverMockWebServer() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put(
                                "nodes",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", "deploy-helper")
                                        .put("label", "deploy-helper")
                                        .put("kind", "skill")
                                        .put("category", "devops")
                                        .put("timestamp", 1_700_000_000L)
                                        .put("useCount", 5)
                                        .put("state", "active")
                                        .put("createdBy", "agent")
                                        .put("pinned", true)
                                        .put("session_id", "sess_99"),
                                ),
                            ).put("edges", JSONArray())
                            .put("clusters", JSONArray().put(JSONObject().put("category", "devops").put("count", 1)))
                            .put("memory", JSONArray())
                            .put("stats", JSONObject().put("nodes", 1).put("learned_skills", 1))
                            .toString(),
                    ),
                )
                val graph = client.getLearningGraph("alpha")
                assertEquals(1, graph.nodes.size)
                assertEquals("sess_99", graph.nodes[0].linkedSessionId)
                assertEquals("/api/learning/graph?profile=alpha", server.takeRequest().path)

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("ok", true)
                            .put("kind", "skill")
                            .put("id", "deploy-helper")
                            .put("label", "deploy-helper")
                            .put("content", "# Deploy Helper")
                            .toString(),
                    ),
                )
                val detail = client.getLearningNode("alpha", "deploy-helper")
                assertEquals("# Deploy Helper", detail.content)
                assertEquals("/api/learning/node?profile=alpha&id=deploy-helper", server.takeRequest().path)

                // Deleting a pinned skill returns server's 400 unpin guidance cleanly
                server.enqueue(
                    MockResponse()
                        .setResponseCode(400)
                        .setHeader("Content-Type", "application/json")
                        .setBody("""{"detail":"'deploy-helper' is pinned — unpin it first"}"""),
                )
                val pinnedErr = runCatching { client.deleteLearningNode("alpha", "deploy-helper") }.exceptionOrNull()
                assertTrue(pinnedErr is ApiException && pinnedErr.httpCode == 400)
                assertTrue(pinnedErr?.message.orEmpty().contains("pinned"))
                val delReq = server.takeRequest()
                assertEquals("DELETE", delReq.method)
                assertEquals("deploy-helper", JSONObject(delReq.body.readUtf8()).getString("id"))
            }
        }

    @Test
    fun unreadableNodeDenialsRemainDefinitiveOnReadAndWrite() =
        runTest {
            // Exercise the raw response before the signed-in fixture can rotate credentials on a 401.
            MockWebServer().use { server ->
                server.start(InetAddress.getLoopbackAddress(), 0)
                val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
                try {
                    val client = MemoryEditorClient(server.url("/"), http) { NativeAccountIdentity("test", "local") }
                    for (code in listOf(401, 403)) {
                        for (oversized in listOf(false, true)) {
                            val body = if (oversized) Buffer().write(ByteArray(2 * 1024 * 1024 + 1)) else Buffer().writeByte(0xff)
                            server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                            val failure = runCatching { client.getLearningNode("alpha", "item") }.exceptionOrNull() as ApiException
                            assertEquals(code, failure.httpCode)
                            assertFalse(failure.retryable)
                            assertFalse(failure.maybeAccepted)
                            if (code == 401) assertEquals(LOGIN_EXPIRED_MESSAGE, failure.message)
                        }
                    }
                    assertEquals(4, server.requestCount)
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()
                server.enqueue(MockResponse().setResponseCode(403).setBody(Buffer().writeByte(0xff)))
                val denied = runCatching { client.updateLearningNode("alpha", "item", "change") }.exceptionOrNull() as ApiException
                assertEquals(403, denied.httpCode)
                assertFalse(denied.maybeAccepted)
                assertFalse(denied.retryable)
                assertEquals("PUT", server.takeRequest().method)
                assertEquals(1, server.requestCount)
            }
        }

    @Test
    fun nodeDetailsRequireStringContentButAllowEmptyTextAndBodylessWriteAcknowledgements() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.capabilities.memoryEditor()
                val invalid = listOf("", "  ", "{}", """{"ok":true}""", """{"content":null}""", """{"content":1}""", """{"content":[]}""")
                for (body in invalid) {
                    server.enqueue(jsonResponse(body))
                    val failure = runCatching { client.getLearningNode("alpha", "item") }.exceptionOrNull() as ApiException
                    assertEquals(502, failure.httpCode)
                    assertEquals("GET", server.takeRequest().method)
                }
                server.enqueue(jsonResponse("""{"content":"","sessionId":"legacy"}"""))
                val empty = client.getLearningNode("alpha", "item")
                assertTrue(empty.ok)
                assertEquals("", empty.content)
                assertEquals("item", empty.id)
                assertEquals("legacy", empty.linkedSessionId)
                server.enqueue(jsonResponse("""{"content":"  text  ","session_id":"source","kind":"memory"}"""))
                val memory = client.getLearningNode("alpha", "item")
                assertEquals("  text  ", memory.content)
                assertEquals("source", memory.linkedSessionId)
                assertEquals(StarMapNodeKind.MEMORY, memory.kind)
                server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"restricted node"}"""))
                val denied = runCatching { client.getLearningNode("alpha", "item") }.exceptionOrNull() as ApiException
                assertEquals(403, denied.httpCode)
                assertEquals("restricted node", denied.message)
                server.enqueue(MockResponse().setResponseCode(204))
                assertTrue(client.updateLearningNode("alpha", "item", "").ok)
                assertEquals(invalid.size + 4, server.requestCount)
            }
        }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)
}
