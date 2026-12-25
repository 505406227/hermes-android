package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class PhoneComputerTest {
    private val socket = "/tmp/hcua-0123456789.sock"

    private fun script(
        name: String,
        payload: String,
    ): String {
        val quote = "'\\''"
        val inner = "touch $socket.alive; cua-driver call $name '" + payload.replace("'", "'\"'\"'") + "' --socket $socket"
        return "source snapshot\neval '" + inner.replace("'", quote) + "\n\n__hermes_rc=0'\nexit 0"
    }

    private val get = script("get_window_state", """{"session":"hermes-0123456789ab","window_id":2,"pid":3}""")
    private val click = script("click", """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"element_index":1,"button":"left"}""")

    private suspend fun PhoneExecution.run(command: String) = execute(command, null, null, 20)

    @Test fun acceptsUpstreamTransportButOnlyTheGrantedActionOnce() =
        runBlocking {
            val seen = mutableListOf<String>()
            val call =
                requireNotNull(
                    phoneComputerExecution("""{"action":"click","element":1,"capture_after":true}""", { true }) {
                        seen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            assertFalse(call.run(click).getString("output").contains("isError"))
            call.run(click)
            call.run(get)
            call.run(get)
            assertEquals(listOf("click", "get_window_state"), seen)
        }

    @Test fun quotedChineseInputNeverReachesAShellOrChangesTheRequest() =
        runBlocking {
            val text = "It’s John's 茶"
            val detail = JSONObject().put("action", "set_value").put("element", 1).put("value", text)
            var value: String? = null
            val call =
                requireNotNull(
                    phoneComputerExecution(detail.toString(), { true }) {
                        value = it.args.getString("value")
                        JSONObject()
                    },
                )
            val payload = JSONObject().put("session", "hermes-0123456789ab").put("element_index", 1)
            call.run(script("set_value", payload.put("value", "other").toString()))
            assertNull(value)
            call.run(script("set_value", payload.put("value", text).toString()))
            assertEquals(text, value)
        }

    @Test fun captureOnlyNeverActsAndRevokingStopsFurtherReads() =
        runBlocking {
            var active = true
            val modes = mutableListOf<String>()
            val call =
                requireNotNull(
                    phoneComputerExecution("""{"action":"capture","mode":"ax"}""", { active }) {
                        modes += it.mode
                        JSONObject()
                    },
                )
            call.run(click)
            call.run("other")
            call.run(get)
            active = false
            assertTrue(runCatching { call.run(get) }.isFailure)
            assertEquals(listOf("ax"), modes)
            assertNull(phoneComputerExecution("""{"action":"terminal"}""", { true }) { JSONObject() })
            assertNull(phoneComputerExecution("""{"action":"capture","mode":"who"}""", { true }) { JSONObject() })
        }

    @Test fun waitActionIsReadOnlyAndBoundsSeconds() =
        runBlocking {
            var active = true
            var performCalls = 0
            val defaultWait =
                requireNotNull(
                    phoneComputerExecution("""{"action":"wait"}""", { active }) {
                        performCalls++
                        JSONObject()
                    },
                )
            val zeroWait =
                requireNotNull(
                    phoneComputerExecution("""{"action":"wait","seconds":0}""", { active }) {
                        performCalls++
                        JSONObject()
                    },
                )
            val maxWait =
                requireNotNull(
                    phoneComputerExecution("""{"action":"wait","seconds":30}""", { active }) {
                        performCalls++
                        JSONObject()
                    },
                )
            val boundedWait =
                requireNotNull(
                    phoneComputerExecution("""{"action":"wait","seconds":2.5,"capture_after":true}""", { active }) {
                        performCalls++
                        JSONObject()
                    },
                )
            val listWindows = script("list_windows", """{"session":"hermes-0123456789ab"}""")
            val listApps = script("list_apps", """{"session":"hermes-0123456789ab"}""")
            val getDesktop = script("get_desktop_state", """{"session":"hermes-0123456789ab"}""")
            val bringToFront = script("bring_to_front", """{"session":"hermes-0123456789ab","app":"Chrome"}""")
            val rightClick = script("right_click", """{"session":"hermes-0123456789ab","element_index":1}""")
            val doubleClick = script("double_click", """{"session":"hermes-0123456789ab","element_index":1}""")
            val scroll = script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":1}""")
            val drag = script("drag", """{"session":"hermes-0123456789ab","from_element":1,"to_element":2}""")
            val setValue = script("set_value", """{"session":"hermes-0123456789ab","element_index":1,"value":"x"}""")
            val pressKey = script("press_key", """{"session":"hermes-0123456789ab","key":"enter"}""")
            val typeText = script("type_text", """{"session":"hermes-0123456789ab","text":"hi"}""")
            for (cmd in listOf(
                click,
                listWindows,
                listApps,
                getDesktop,
                bringToFront,
                rightClick,
                doubleClick,
                scroll,
                drag,
                setValue,
                pressKey,
                typeText,
            )) {
                assertTrue("Expected refused for $cmd", defaultWait.run(cmd).getString("output").contains("isError"))
            }
            assertTrue(boundedWait.run(get).getString("output").contains("isError"))
            assertTrue(boundedWait.run(getDesktop).getString("output").contains("isError"))
            assertFalse(
                zeroWait
                    .run(script("start_session", """{"session":"hermes-0123456789ab"}"""))
                    .getString("output")
                    .contains("isError"),
            )
            assertFalse(
                maxWait
                    .run(script("end_session", """{"session":"hermes-0123456789ab"}"""))
                    .getString("output")
                    .contains("isError"),
            )
            assertEquals(0, performCalls)
            for (bad in listOf(
                """{"action":"wait","app":"Chrome"}""",
                """{"action":"wait","app":null}""",
                """{"action":"wait","app":""}""",
                """{"action":"wait","seconds":-0.0}""",
                """{"action":"wait","seconds":-1}""",
                """{"action":"wait","seconds":31}""",
                """{"action":"wait","seconds":1e400}""",
                """{"action":"wait","seconds":-1e400}""",
                """{"action":"wait","seconds":"NaN"}""",
                """{"action":"wait","seconds":"Infinity"}""",
                """{"action":"wait","seconds":"-Infinity"}""",
                """{"action":"wait","seconds":{}}""",
                """{"action":"wait","seconds":[]}""",
                """{"action":"wait","seconds":null}""",
                """{"action":"wait","seconds":true}""",
                """{"action":"wait","seconds":"2"}""",
                """{"action":"wait","seconds":1234567890123456789012345678901234567890}""",
                """{"action":"wait","seconds":${BigDecimal("30.0000000000000000001")}}""",
            )) {
                assertNull("Expected wait rejected: $bad", phoneComputerExecution(bad, { true }) { JSONObject() })
            }
            active = false
            assertTrue(
                runCatching {
                    defaultWait.run(script("start_session", """{"session":"hermes-0123456789ab"}"""))
                }.exceptionOrNull() is SecurityException,
            )
        }

    @Test fun scrollAcceptsUpstreamDefaultAmountThreeAndCleanStopTeardown() =
        runBlocking {
            val seen = mutableListOf<Long>()
            val call =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"down"}""", { true }) {
                        seen += it.args.optLong("amount", -1L)
                        JSONObject().put("ok", true)
                    },
                )
            val scrollThree = script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":3}""")
            val scrollTwo = script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":2}""")
            val stopCmd =
                "source snapshot\neval 'cua-driver stop --socket $socket >/dev/null 2>&1; " +
                    "rm -f $socket.alive '\\''$socket.log'\\''\n__hermes_rc=0'\nexit 0"
            assertTrue(call.run(scrollTwo).getString("output").contains("isError"))
            assertFalse(call.run(scrollThree).getString("output").contains("isError"))
            assertFalse(call.run(stopCmd).getString("output").contains("isError"))
            assertEquals(listOf(3L), seen)
            assertNull(phoneComputerExecution("""{"action":"scroll","direction":"down","amount":11}""", { true }) { JSONObject() })
        }

    @Test fun runStepsValidatesBatchOrderRejectsUnsafeArgsAndStopsOnError() =
        runBlocking {
            val seen = mutableListOf<String>()
            val batchFlags = mutableListOf<Boolean>()
            val batchJson =
                """{
                    "action":"run_steps",
                    "capture_after":true,
                    "steps":[
                        {"action":"click","element":1},
                        {"action":"wait","seconds":0.5},
                        {"action":"type","text":"hello"},
                        {"action":"key","keys":"enter"}
                    ]
                }"""
            val call =
                requireNotNull(
                    phoneComputerExecution(batchJson, { true }) {
                        seen += it.name
                        batchFlags += it.batchStep
                        JSONObject().put("ok", true)
                    },
                )
            val click1 = script("click", """{"session":"hermes-0123456789ab","element_index":1,"button":"left"}""")
            val typeHello = script("type_text", """{"session":"hermes-0123456789ab","text":"hello"}""")
            val enter = script("press_key", """{"session":"hermes-0123456789ab","key":"enter"}""")
            assertFalse(call.run(click1).getString("output").contains("isError"))
            // Mid-batch capture must be refused.
            assertTrue(call.run(get).getString("output").contains("isError"))
            assertFalse(call.run(typeHello).getString("output").contains("isError"))
            assertFalse(call.run(enter).getString("output").contains("isError"))
            assertFalse(call.run(get).getString("output").contains("isError"))
            assertEquals(listOf("click", "type_text", "press_key", "get_window_state"), seen)
            assertEquals(listOf(false, true, true, false), batchFlags)

            // Batch stops immediately after first failing step (isError).
            val failingSeen = mutableListOf<String>()
            val failingCall =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"type","text":"nope"}]}""",
                        { true },
                    ) {
                        failingSeen += it.name
                        computerFailure("stale_element", "changed")
                    },
                )
            val failType = script("type_text", """{"session":"hermes-0123456789ab","text":"nope"}""")
            assertTrue(failingCall.run(click1).getString("output").contains("isError"))
            assertTrue(failingCall.run(failType).getString("output").contains("isError"))
            assertEquals(listOf("click"), failingSeen)

            // Batch stops on mismatch, ok:false without isError, and thrown exceptions.
            val mismatchSeen = mutableListOf<String>()
            val mismatchCall =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"type","text":"hi"}]}""",
                        { true },
                    ) {
                        mismatchSeen += it.name
                        JSONObject().put("ok", true)
                    },
                )
            val wrongClick = script("click", """{"session":"hermes-0123456789ab","element_index":2,"button":"left"}""")
            assertTrue(mismatchCall.run(wrongClick).getString("output").contains("isError"))
            assertTrue(mismatchCall.run(click1).getString("output").contains("isError"))
            assertEquals(emptyList<String>(), mismatchSeen)

            val okFalseSeen = mutableListOf<String>()
            val okFalseCall =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"type","text":"hi"}]}""",
                        { true },
                    ) {
                        okFalseSeen += it.name
                        JSONObject().put("ok", false)
                    },
                )
            assertTrue(okFalseCall.run(click1).getString("output").contains("false"))
            val typeHi = script("type_text", """{"session":"hermes-0123456789ab","text":"hi"}""")
            assertTrue(okFalseCall.run(typeHi).getString("output").contains("isError"))
            assertEquals(listOf("click"), okFalseSeen)

            val thrownSeen = mutableListOf<String>()
            val thrownCall =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"type","text":"hi"}]}""",
                        { true },
                    ) {
                        thrownSeen += it.name
                        throw IllegalStateException("boom")
                    },
                )
            var threw = false
            try {
                thrownCall.run(click1)
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            assertTrue(thrownCall.run(typeHi).getString("output").contains("isError"))
            assertEquals(listOf("click"), thrownSeen)

            // cua-driver stop accepts only exact socket teardown forms.
            val badStopSocket = "source snapshot\neval 'cua-driver stop --socket /tmp/other.sock\n__hermes_rc=0'\nexit 0"
            val badStopTrail =
                "source snapshot\neval 'cua-driver stop --socket $socket >/dev/null 2>&1; " +
                    "rm -f $socket.alive '\\''$socket.log'\\''; echo evil\n__hermes_rc=0'\nexit 0"
            assertTrue(call.run(badStopSocket).getString("output").contains("isError"))
            assertTrue(call.run(badStopTrail).getString("output").contains("isError"))

            // Reject invalid / desktop-only / opaque batch payloads upfront.
            for (bad in listOf(
                """{"action":"program","code":"shot()"}""",
                """{"action":"run_steps","steps":[]}""",
                """{"action":"run_steps","bring_to_front":true,"steps":[{"action":"click","element":1}]}""",
                """{"action":"run_steps","bring_to_front":"true","steps":[{"action":"click","element":1}]}""",
                """{"action":"run_steps","extra":1,"steps":[{"action":"wait","seconds":0.1}]}""",
                """{"action":"run_steps","capture_after":true,"steps":[{"action":"wait","seconds":0.1}]}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":0.1},{"action":"click","element":1}]}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":0.1},{"action":"drag","from_element":1,"to_element":2}]}""",
                """{"action":"run_steps","steps":[{"action":"click","element":1},{"action":"drag","from_element":1,"to_element":2}]}""",
                """{"action":"run_steps","steps":[{"action":"list_apps"}]}""",
                """{"action":"run_steps","steps":[{"action":"list_windows"}]}""",
                """{"action":"run_steps","steps":[{"action":"focus_app","app":"Chrome"}]}""",
                """{"action":"run_steps","steps":[{"action":"bring_to_front","app":"Chrome"}]}""",
                """{"action":"run_steps","steps":[{"action":"click","element":1,"unknown":1}]}""",
                """{"action":"click","element":1,"button":null}""",
                """{"action":"click","element":1,"button":123}""",
                """{"action":"scroll","direction":null,"amount":1}""",
                """{"action":"scroll","direction":123,"amount":1}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":1.500001}]}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":-0.0}]}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":null}]}""",
                """{"action":"run_steps","steps":[{"action":"wait","seconds":1.6}]}""",
                """{"action":"run_steps","steps":[{"action":"move","coordinate":[10,10]}]}""",
                """{"action":"run_steps","steps":[{"action":"drag","path":[[1,1],[2,2]]}]}""",
                """{"action":"run_steps","steps":[{"action":"capture"}]}""",
                """{"action":"run_steps","steps":[""" + (1..17).joinToString(",") { """{"action":"wait","seconds":0.1}""" } + """]}""",
            )) {
                assertNull("Expected batch rejected: $bad", phoneComputerExecution(bad, { true }) { JSONObject() })
            }
            assertNotNull(
                phoneComputerExecution("""{"action":"run_steps","steps":[{"action":"wait","seconds":1.5}]}""", { true }) { JSONObject() },
            )
        }

    @Test fun openingAnotherGrantDoesNotReviveAnEarlierRequest() =
        runBlocking {
            fun access() =
                PhoneComputerAccess("account", "iris", "phone", PhoneProfileAccess()) { _, _, _ -> error("stale call reached the screen") }
            val issuer = access()
            val replacement = access()
            val scope = PhoneCallScope("session", "epoch", NativeAdmission("run", 1))
            val detail = """{"action":"capture"}"""
            try {
                issuer.register()
                assertSame(issuer, PhoneComputerAccess.lookup("account", "iris"))
                assertNull(PhoneComputerAccess.lookup("account", "other"))
                assertNull(PhoneComputerAccess.lookup("other", "iris"))
                val request = requireNotNull(issuer.execution(scope, detail) { true })
                issuer.close()
                replacement.register()
                assertNull(issuer.execution(scope, detail) { true })
                assertTrue(runCatching { request.run(get) }.exceptionOrNull() is SecurityException)
            } finally {
                issuer.close()
                replacement.close()
            }
        }

    @Test fun removalAndImmediateReturnCannotReannounceOrExecuteTheOldGrant() =
        runBlocking {
            val grants = PhoneProfileGrants()
            grants.retain(listOf("iris", "lily"))
            val access = grants.capture("iris")
            val other = grants.capture("lily")
            var stops = 0
            val subscription = access.onRevoked { stops++ }
            val issuer = PhoneComputerAccess("account", "iris", "phone", access) { _, _, _ -> error("revoked read") }
            val scope = PhoneCallScope("s", "e", NativeAdmission("r", 1))
            val detail = """{"action":"capture"}"""
            try {
                issuer.register()
                val request = requireNotNull(issuer.execution(scope, detail) { true })
                grants.retain(listOf("lily"))
                grants.retain(listOf("lily", "iris"))
                assertEquals(1, stops)
                assertFalse(access.current)
                assertNotSame(access, grants.capture("iris"))
                assertSame(other, grants.capture("lily"))
                assertNull(PhoneComputerAccess.lookup("account", "iris"))
                assertNull(issuer.execution(scope, detail) { true })
                assertTrue(runCatching { request.run(get) }.exceptionOrNull() is SecurityException)
            } finally {
                subscription.dispose()
                issuer.close()
            }
        }

    @Test fun numbersBelongToTheExactScreenAndCoordinatesUseTheSentImage() {
        val button = PhoneElement("0.1", PhoneRole.Button, "规格", "20 140 180 240")
        val checkBox = PhoneElement("0.2", PhoneRole.Button, "开启声音", "20 260 180 340", checkable = true, checked = true)
        val frame = PhoneFrame(17, 0, 0, listOf(button, checkBox), packageName = "shop")
        val pixels = PhonePixels(GuideVisualBox(20, 40, 420, 840), 200, 400, "hash", emptyList())
        val first = PhoneComputerView(frame, 2, pixels = pixels)
        val next = PhoneComputerView(frame, 2)
        val token = first.elementToken(1)
        assertSame(button, first.locate(1, token))
        assertNull(first.locate(2, token))
        assertNull(first.locate(1, null))
        assertNull(next.locate(1, token))
        assertEquals(GuideVisualBox(0, 50, 80, 100), pixels.inImage(requireNotNull(button.box())))
        assertEquals(101 to 191, pixels.fromImage(40, 75))
        assertNull(pixels.fromImage(200, 75))
        assertNull(pixels.fromImage(40, -1))
        val encodedJson = first.encode("shop", null, "ax")
        assertFalse(encodedJson.optBoolean("truncated", false))
        val encoded = encodedJson.getJSONArray("elements")
        assertEquals("AXButton", encoded.getJSONObject(0).getString("role"))
        assertEquals("AXCheckBox", encoded.getJSONObject(1).getString("role"))
        assertTrue(encoded.getJSONObject(1).getBoolean("checked"))
        val truncatedView = PhoneComputerView(frame.copy(truncated = true), 2, pixels = pixels)
        assertTrue(truncatedView.encode("shop", null, "ax").getBoolean("truncated"))
    }

    @Test fun tileRegionMatchesIgnoresChangesOutsideTheTargetBox() {
        val area = GuideVisualBox(0, 0, 1081, 2399)
        val tilesA = MutableList(VISUAL_TILE_COLS * VISUAL_TILE_ROWS) { "t$it" }
        val tilesB = tilesA.toMutableList()
        // Mutate top row (streaming message area) only.
        tilesB[0] = "changed-top"
        tilesB[1] = "changed-top-2"
        val pixelsA = PhonePixels(area, 540, 1199, "digest-a", emptyList(), tilesA)
        val pixelsB = PhonePixels(area, 540, 1199, "digest-b", emptyList(), tilesB)
        val bottomTarget = GuideVisualBox(100, 1950, 300, 2100)
        val topTarget = GuideVisualBox(10, 10, 180, 80)
        assertTrue(pixelsA.regionMatches(pixelsB, bottomTarget))
        assertFalse(pixelsA.regionMatches(pixelsB, topTarget))

        // Exact tile boundary check on non-divisible width using shared tileBounds().
        val colBounds = tileBounds(area.width, VISUAL_TILE_COLS)
        val boundaryTiles = tilesA.toMutableList()
        boundaryTiles[2] = "mutated-col-2"
        val pixelsC = PhonePixels(area, 540, 1199, "digest-c", emptyList(), boundaryTiles)
        val leftOfCol2 = GuideVisualBox(colBounds[1], 0, colBounds[2], 100)
        val touchesCol2 = GuideVisualBox(colBounds[2], 0, colBounds[2] + 1, 100)
        assertTrue(pixelsA.regionMatches(pixelsC, leftOfCol2))
        assertFalse(pixelsA.regionMatches(pixelsC, touchesCol2))

        // Without tile digests, fallback compares full digest.
        val noTilesA = PhonePixels(area, 540, 1199, "digest-a", emptyList())
        val noTilesB = PhonePixels(area, 540, 1199, "digest-b", emptyList())
        assertTrue(noTilesA.regionMatches(noTilesA, bottomTarget))
        assertFalse(noTilesA.regionMatches(noTilesB, bottomTarget))
    }

    @Test fun supportsUpstreamKeysHorizontalScrollLongPressDoubleClickAndDrag() =
        runBlocking {
            // Discovery lists new driver tools.
            val discoveryCall =
                requireNotNull(phoneComputerExecution("""{"action":"capture"}""", { true }) { JSONObject() })
            val toolsCmd = "source snapshot\neval 'cua-driver mcp --socket $socket\n\n__hermes_rc=0'\nexit 0"
            val toolsJson =
                JSONObject(discoveryCall.execute(toolsCmd, null, """{"method":"tools/list"}""", 10).getString("output"))
                    .getJSONObject("result")
                    .getJSONArray("tools")
            val toolNames = (0 until toolsJson.length()).map { toolsJson.getJSONObject(it).getString("name") }.toSet()
            assertTrue("right_click" in toolNames)
            assertTrue("double_click" in toolNames)
            assertTrue("drag" in toolNames)

            // Keys: home, recents, overview, enter, return, back, esc.
            for (key in listOf("home", "recents", "overview", "enter", "return", "back", "escape", "esc")) {
                var seenKey: String? = null
                val call =
                    requireNotNull(
                        phoneComputerExecution("""{"action":"key","keys":"$key"}""", { true }) {
                            seenKey = it.args.getString("key")
                            JSONObject().put("ok", true)
                        },
                    )
                call.run(script("press_key", """{"session":"hermes-0123456789ab","key":"$key"}"""))
                assertEquals(key, seenKey)
            }

            // Scroll directions + amount bounds.
            for (dir in listOf("up", "down", "left", "right")) {
                var seenDir: String? = null
                val call =
                    requireNotNull(
                        phoneComputerExecution("""{"action":"scroll","direction":"$dir","amount":3}""", { true }) {
                            seenDir = it.args.getString("direction")
                            JSONObject().put("ok", true)
                        },
                    )
                call.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"$dir","amount":3}"""))
                assertEquals(dir, seenDir)
            }
            assertNull(phoneComputerExecution("""{"action":"scroll","direction":"left","amount":12}""", { true }) { JSONObject() })
            assertNull(phoneComputerExecution("""{"action":"scroll","direction":"left","amount":0}""", { true }) { JSONObject() })
            var badAmountCalls = 0
            val inRangeScroll =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"left","amount":10}""", { true }) {
                        badAmountCalls++
                        JSONObject().put("ok", true)
                    },
                )
            inRangeScroll.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"left","amount":12}"""))
            assertEquals(0, badAmountCalls)
            inRangeScroll.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"left","amount":10}"""))
            assertEquals(1, badAmountCalls)

            // When request specifies amount, omitting amount in driver payload must be rejected.
            var omittedAmountCalls = 0
            val reqWithAmount =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"down","amount":3}""", { true }) {
                        omittedAmountCalls++
                        JSONObject()
                    },
                )
            reqWithAmount.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down"}"""))
            assertEquals(0, omittedAmountCalls)

            // When request omits amount, only omitted or amount=1 or 3 is allowed in driver payload.
            var defaultScrollCalls = 0
            val reqWithoutAmount =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"down"}""", { true }) {
                        defaultScrollCalls++
                        JSONObject().put("ok", true)
                    },
                )
            reqWithoutAmount.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":0}"""))
            reqWithoutAmount.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":2}"""))
            reqWithoutAmount.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":4}"""))
            assertEquals(0, defaultScrollCalls)
            reqWithoutAmount.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":1}"""))
            assertEquals(1, defaultScrollCalls)
            val reqWithoutAmount2 =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"down"}""", { true }) {
                        defaultScrollCalls++
                        JSONObject().put("ok", true)
                    },
                )
            reqWithoutAmount2.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down","amount":3}"""))
            assertEquals(2, defaultScrollCalls)
            val reqWithoutAmount3 =
                requireNotNull(
                    phoneComputerExecution("""{"action":"scroll","direction":"down"}""", { true }) {
                        defaultScrollCalls++
                        JSONObject().put("ok", true)
                    },
                )
            reqWithoutAmount3.run(script("scroll", """{"session":"hermes-0123456789ab","direction":"down"}"""))
            assertEquals(3, defaultScrollCalls)

            // right_click & click(button="right") & double_click.
            var rightClickCalls = 0
            val rightClick =
                requireNotNull(
                    phoneComputerExecution("""{"action":"right_click","element":2}""", { true }) {
                        rightClickCalls++
                        JSONObject().put("ok", true)
                    },
                )
            rightClick.run(script("right_click", """{"session":"hermes-0123456789ab","element_index":2}"""))
            assertEquals(1, rightClickCalls)

            var clickRightCalls = 0
            val clickRight =
                requireNotNull(
                    phoneComputerExecution("""{"action":"click","element":2,"button":"right"}""", { true }) {
                        clickRightCalls++
                        JSONObject().put("ok", true)
                    },
                )
            clickRight.run(script("click", """{"session":"hermes-0123456789ab","element_index":2,"button":"right"}"""))
            assertEquals(1, clickRightCalls)

            var doubleClickCalls = 0
            val doubleClick =
                requireNotNull(
                    phoneComputerExecution("""{"action":"double_click","coordinate":[40,80]}""", { true }) {
                        doubleClickCalls++
                        JSONObject().put("ok", true)
                    },
                )
            doubleClick.run(script("double_click", """{"session":"hermes-0123456789ab","x":40,"y":80}"""))
            assertEquals(1, doubleClickCalls)

            // drag by elements and by coordinates; mismatched coordinates rejected.
            var dragElCalls = 0
            val dragEl =
                requireNotNull(
                    phoneComputerExecution("""{"action":"drag","from_element":1,"to_element":3}""", { true }) {
                        dragElCalls++
                        JSONObject().put("ok", true)
                    },
                )
            dragEl.run(script("drag", """{"session":"hermes-0123456789ab","from_element":1,"to_element":3}"""))
            assertEquals(1, dragElCalls)
            // Mixed element drag carrying an invalid/mismatched coordinate key must be rejected.
            dragEl.run(script("drag", """{"session":"hermes-0123456789ab","from_element":1,"to_element":3,"from_x":"bad"}"""))
            dragEl.run(script("drag", """{"session":"hermes-0123456789ab","from_element":1,"to_element":3,"from_x":10}"""))
            assertEquals(1, dragElCalls)
            // Malformed non-integer from_element alongside valid coords must also be rejected.
            var mixedBadElCalls = 0
            val dragCoordForElTest =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"drag","from_x":10,"from_y":20,"to_x":200,"to_y":300}""",
                        { true },
                    ) {
                        mixedBadElCalls++
                        JSONObject().put("ok", true)
                    },
                )
            dragCoordForElTest.run(
                script("drag", """{"session":"hermes-0123456789ab","from_element":"bad","from_x":10,"from_y":20,"to_x":200,"to_y":300}"""),
            )
            assertEquals(0, mixedBadElCalls)

            var dragCoordCalls = 0
            val dragCoord =
                requireNotNull(
                    phoneComputerExecution(
                        """{"action":"drag","from_x":10,"from_y":20,"to_x":200,"to_y":300}""",
                        { true },
                    ) {
                        dragCoordCalls++
                        JSONObject().put("ok", true)
                    },
                )
            dragCoord.run(script("drag", """{"session":"hermes-0123456789ab","from_x":10,"from_y":20,"to_x":201,"to_y":300}"""))
            assertEquals(0, dragCoordCalls)
            dragCoord.run(script("drag", """{"session":"hermes-0123456789ab","from_x":10,"from_y":20,"to_x":200,"to_y":300}"""))
            assertEquals(1, dragCoordCalls)
        }

    @Test fun noConsentForUnknownCommandsOrCoordinateMismatch() =
        runBlocking {
            var calls = 0
            val call =
                requireNotNull(
                    phoneComputerExecution("""{"action":"click","element":1}""", { true }) {
                        calls++
                        JSONObject()
                    },
                )
            call.run(click.replace("index\":1", "index\":2"))
            call.run(click.replace("call click", "call type_text"))
            call.run(click.replace(" --socket", " && foo --socket"))
            call.run("echo " + click.replace("\n", " "))
            assertEquals(0, calls)
        }
}
