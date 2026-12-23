package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolLocationsTest {
    @Test
    fun approvalsUseVerifiedBuiltInRoutesAndDoNotInferTheDestinationFromFreeText() {
        val payload =
            JSONObject()
                .put("prompt_id", "request")
                .put("command", "echo 'device=user'")
                .put(
                    "choices",
                    org.json
                        .JSONArray()
                        .put("once")
                        .put("deny"),
                ).put("tool_name", "terminal")
        assertNull(nativeApproval(payload)?.device)
        payload.put("args", JSONObject().put("device", "user"))
        val verified = requireNotNull(nativeApproval(payload))
        assertEquals(ToolDevice.User, verified.toPart().device)
        assertEquals(listOf("once", "deny"), verified.choices)
        val plugin = requireNotNull(nativeApproval(payload.put("tool_name", "external_plugin")))
        assertNull(plugin.toPart().device)
    }

    @Test fun labelsSurviveCompletionWhenTheArgsAreGone() {
        val start = JSONObject("""{"name":"terminal","args":{"device":"user","command":"pwd"}}""")
        val live = LiveTurn()
        live.toolStarted("1", "terminal", "pwd", start.toolDevice())
        live.toolCompleted("1", "terminal", 0.1, false, "ok")
        val tool = live.parts.single() as Part.Tool
        assertEquals(ToolDevice.User, tool.device)
        assertEquals(ToolDevice.Phone, ToolLocations { (id, name) -> id == "1" && name == "terminal" }.resolve(tool.target()))
        assertEquals(ToolDevice.User, ToolLocations { (id) -> id == "2" }.resolve(tool.target()))
        assertEquals(ToolDevice.User, deviceFromArguments("computer_use", """{"device":"user"}"""))
        assertNull(JSONObject("""{"name":"terminal","args":{"command":"device=user"},"result":{"device":"user"}}""").toolDevice())
        assertNull(deviceFromArguments("terminal", """{"device":"server"}"""))
    }

    @Test fun flatHistoryBindsTheCallToOnlyOneMatchingResult() {
        val rows =
            readHistoryRows(
                JSONArray(
                    """[
            {"role":"assistant","tool_calls":[
                {"id":"a","function":{"name":"terminal","arguments":"{\"device\":\"user\"}"}},
                {"id":"b","function":{"name":"terminal","arguments":{"device":"user"}}}
            ]},
            {"role":"tool","tool_call_id":"z","content":"device=user"},
            {"role":"tool","tool_call_id":"a","content":"ok"},
            {"role":"tool","tool_call_id":"a","content":"other"},
            {"role":"user","content":"again"},
            {"role":"tool","tool_call_id":"b","content":"unrelated"}
        ]""",
                ),
            )
        val actual = mapHistory(rows).flatMap { it.parts }.filterIsInstance<Part.Tool>()
        assertEquals(listOf(null, ToolDevice.User, null, null), actual.map { it.device })
    }

    @Test fun structuredCallsAndMixedSummariesNeverLabelUnrelatedServers() {
        val call =
            orderedAssistantParts(
                JSONArray(
                    """[
            {"type":"tool_use","name":"read_file","id":"a","input":{"device":"user"}},
            {"type":"tool_result","tool_use_id":"a","content":"something"}
        ]""",
                ),
            ).single() as Part.Tool
        assertEquals(ToolDevice.User, call.device)
        val server = ToolTarget("b", "terminal", null)
        val phone = ToolLocations { (id, name) -> id == "a" && name == "read_file" }
        assertNull(phone.resolve(server))
        assertEquals(ToolCoverage(ToolDevice.Phone, true), phone.summary(listOf(server, call.target())))
        assertEquals(ToolDevice.Phone, ToolLocations(true).resolve(server))
        assertEquals(
            ToolCoverage(ToolDevice.Phone, true),
            phone.summary(listOf(call.target(), ToolTarget("c", "computer_use", ToolDevice.User))),
        )
        assertEquals(ToolCoverage(ToolDevice.Phone, false), phone.summary(listOf(call.target())))
        assertNull(phone.summary(listOf(server)))
        assertNull(ToolLocations(true).resolve(ToolTarget("z", "phone_third_party", null)))
        assertEquals(ToolDevice.Phone, ToolLocations(true).resolve(ToolTarget("z", "phone_office", null)))
        assertEquals(ToolDevice.Phone, ToolLocations(true).resolve(ToolTarget("z", "phone_folder", null)))
    }

    @Test fun onlyCanonicalToolsAndArgumentFieldsCanRequestAUserDevice() {
        val fallback = """   {"device":"user"}   """
        val event = JSONObject().put("name", "patch").put("args_text", fallback)
        for (missing in listOf(JSONObject.NULL, "", "  ", JSONObject(), "{}")) {
            assertEquals(ToolDevice.User, event.put("args", missing).toolDevice())
        }
        assertNull(event.put("args", JSONObject().put("device", "server")).toolDevice())
        assertNull(deviceFromArguments("mcp__terminal", fallback))
        assertNull(deviceFromArguments("plugin", fallback))
        assertNull(deviceFromArguments("search", fallback))
        assertNull(deviceFromArguments("phone_feed", fallback))
        assertEquals(ToolDevice.User, deviceFromArguments("computer_use", fallback))
        assertEquals(ToolDevice.User, deviceFromArguments("search_files", fallback))
    }

    @Test fun computerUseIsGenericUntilAnExactPhoneReceiptIsPresent() {
        val claimed = ToolLocations { (id, name) -> id == "call" && name == "terminal" }
        val first = Part.Tool("call", "terminal", "completed", "", "ok", 0, false, device = ToolDevice.User)
        assertEquals(ToolDevice.Phone, claimed.resolve(first.target()))
        assertEquals(ToolDevice.User, claimed.resolve(first.copy(name = "patch").target()))
        assertNull(claimed.resolve(first.copy(device = null).target()))
        val repeated = repeatedToolCalls(sequenceOf(first, first.copy(device = null), first.copy(name = "patch")))
        assertEquals(setOf("call" to "terminal"), repeated)
        val scoped = ToolLocations { (id, name) -> name == "terminal" && (id to name) !in repeated }
        assertEquals(ToolDevice.User, scoped.resolve(first.target()))
        val capture = first.copy(name = "computer_use")
        assertEquals(ToolDevice.User, scoped.resolve(capture.target()))
        assertEquals(ToolDevice.User, claimed.resolve(capture.target()))
        val phoneReceipt = ToolLocations { (id, name) -> id == "call" && name == "computer_use" }
        assertEquals(ToolDevice.Phone, phoneReceipt.resolve(capture.target()))
        assertEquals(ToolDevice.User, phoneReceipt.resolve(capture.copy(callId = "other").target()))
        assertNull(phoneReceipt.resolve(capture.copy(device = null).target()))
        assertEquals(ToolDevice.User, phoneReceipt.resolve(first.target()))
    }

    @Test fun flatAndStructuredPreviewPersistOnlyVerifiedRoutingWithoutArguments() {
        val rows =
            readHistoryRows(
                JSONArray(
                    """[
            {"role":"assistant","id":1,"content":"reading","tool_calls":[
                {"id":"a","function":{"name":"read_file","arguments":{"device":"user","path":"PRIVATE_A"}}},
                {"id":"b","function":{"name":"plugin","arguments":{"device":"user","key":"PRIVATE_B"}}}
            ]},
            {"role":"tool","id":2,"tool_call_id":"a","content":"ok"},
            {"role":"assistant","id":3,"content":[
                {"type":"tool_use","id":"c","name":"computer_use","input":{"device":"user","command":"PRIVATE_C"}},
                {"type":"tool_result","tool_use_id":"c","content":"done"}
            ]},
            {"role":"tool","id":4,"tool_name":"terminal","tool_call_id":"d","args":{"device":"user","command":"PRIVATE_D"},"content":"fine"}
        ]""",
                ),
            )
        val saved = JSONArray(rows.map { it.previewRow() })
        assertFalse(saved.toString().contains("PRIVATE"))
        assertFalse(saved.toString().contains("arguments"))
        assertEquals(1, saved.getJSONObject(0).getJSONArray("tool_calls").length())
        val restored = readHistoryRows(saved, fromPreview = true)
        assertEquals("reading", (restored[0].orderedParts.single() as Part.Interim).text)
        val parts = mapHistory(restored).flatMap { it.parts }.filterIsInstance<Part.Tool>()
        assertEquals(listOf(ToolDevice.User, ToolDevice.User, ToolDevice.User), parts.map { it.device })
        assertEquals(listOf("read_file", "computer_use", "terminal"), parts.map { it.name })
        assertTrue(parts.all { it.preview.isEmpty() })
        // The same text arriving on the wire cannot forge a local preview marker.
        assertTrue(mapHistory(readHistoryRows(saved)).flatMap { it.parts }.filterIsInstance<Part.Tool>().all { it.device == null })
        val routes = HistoryToolRoutes()
        val trimmed =
            JSONArray().put(
                rows
                    .take(2)
                    .map(routes::accept)
                    .last()
                    .previewRow(),
            )
        val retained = mapHistory(readHistoryRows(trimmed, fromPreview = true)).single().parts.single() as Part.Tool
        assertEquals(ToolDevice.User, retained.device)
    }

    @Test fun overlappingPageAndHiddenRequestRowsBindOnlyTheExactLeadingResult() =
        runBlocking {
            val request = SessionMessage("assistant", "", serverId = 1, toolDevices = mapOf("id" to ToolRoute.ReadFile))
            val result = SessionMessage("tool", "ok", toolCallId = "id", serverId = 2)
            val page = listOf(result, result.copy(serverId = 3))
            val host =
                object : LoadMoreHost {
                    override var loadingMore = false
                    override var noMore = false
                    override var serverLoaded = 2
                    override var messages = mapHistory(page)
                }
            // The only new physical row is an empty request. Resolving a badge must not shift the scroll anchor.
            assertFalse(runLoadMore(host, { HistoryPage(listOf(request, result), false) }))
            val actual = host.messages.map { it.parts.single() as Part.Tool }
            assertEquals(listOf(ToolDevice.User, null), actual.map { it.device })
            assertEquals("read_file", actual.first().name)
            assertTrue(host.noMore)
            val refreshed = mapHistory(page).retainToolOrigins(host.messages)
            assertEquals(ToolDevice.User, (refreshed.first().parts.single() as Part.Tool).device)
            val mismatched = mapHistory(listOf(result.copy(toolName = "patch"))).retainToolOrigins(host.messages)
            assertNull((mismatched.single().parts.single() as Part.Tool).device)
            val wrongId = mapHistory(listOf(result.copy(toolCallId = "unrelated"))).retainToolOrigins(host.messages)
            assertNull((wrongId.single().parts.single() as Part.Tool).device)
        }

    @Test fun noLinkAcrossHiddenRowsNewBatchesOrAmbiguousCallNames() {
        val request = SessionMessage("assistant", "", serverId = 1, toolDevices = mapOf("id" to ToolRoute.Terminal))
        val result = SessionMessage("tool", "ok", toolCallId = "id", serverId = 3)
        val steer = SessionMessage("user", "more", displayKind = "steer", serverId = 2)
        val pending = mapHistory(listOf(result))

        fun bound(vararg rows: SessionMessage) =
            (
                pending
                    .bindEarlierTools(rows.toList(), 3)
                    .single()
                    .parts
                    .single() as Part.Tool
            ).device
        assertEquals(ToolDevice.User, bound(request, steer))
        assertNull(bound(request, steer.copy(displayKind = null)))
        assertNull(bound(request, SessionMessage("hidden", "", serverId = 2)))
        assertNull(bound(request, SessionMessage("assistant", "", serverId = 2)))
        assertNull(bound(request, result.copy(toolName = "write_file", serverId = 2)))
        val duplicated =
            JSONObject(
                """{"tool_calls":[
            {"id":"id","name":"terminal","arguments":{"device":"user"}},
            {"id":"id","name":"terminal","arguments":{"device":"server"}}
        ]}""",
            )
        assertTrue(duplicated.historyToolDevices().isEmpty())
    }
}
