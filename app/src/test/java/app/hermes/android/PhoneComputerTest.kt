package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PhoneComputerTest {
    private val socket = "/tmp/hcua-0123456789.sock"
    private fun script(name: String, payload: String): String {
        val quote = "'\\''"
        val inner = "touch $socket.alive; cua-driver call $name '" + payload.replace("'", "'\"'\"'") + "' --socket $socket"
        return "source snapshot\neval '" + inner.replace("'", quote) + "\n\n__hermes_rc=0'\nexit 0"
    }
    private val get = script("get_window_state", """{"session":"hermes-0123456789ab","window_id":2,"pid":3}""")
    private val click = script("click", """{"session":"hermes-0123456789ab","window_id":2,"pid":3,"element_index":1,"button":"left"}""")
    private suspend fun PhoneExecution.run(command: String) = execute(command, null, null, 20)

    @Test fun acceptsUpstreamTransportButOnlyTheGrantedActionOnce() = runBlocking {
        val seen = mutableListOf<String>()
        val call = requireNotNull(phoneComputerExecution("""{"action":"click","element":1,"capture_after":true}""", { true }) {
            seen += it.name
            JSONObject().put("ok", true)
        })
        assertFalse(call.run(click).getString("output").contains("isError"))
        call.run(click)
        call.run(get)
        call.run(get)
        assertEquals(listOf("click", "get_window_state"), seen)
    }

    @Test fun quotedChineseInputNeverReachesAShellOrChangesTheRequest() = runBlocking {
        val text = "It’s John's 茶"
        val detail = JSONObject().put("action", "set_value").put("element", 1).put("value", text)
        var value: String? = null
        val call = requireNotNull(phoneComputerExecution(detail.toString(), { true }) {
            value = it.args.getString("value")
            JSONObject()
        })
        val payload = JSONObject().put("session", "hermes-0123456789ab").put("element_index", 1)
        call.run(script("set_value", payload.put("value", "other").toString()))
        assertNull(value)
        call.run(script("set_value", payload.put("value", text).toString()))
        assertEquals(text, value)
    }

    @Test fun captureOnlyNeverActsAndRevokingStopsFurtherReads() = runBlocking {
        var active = true
        val modes = mutableListOf<String>()
        val call = requireNotNull(phoneComputerExecution("""{"action":"capture","mode":"ax"}""", { active }) {
            modes += it.mode
            JSONObject()
        })
        call.run(click)
        call.run("other")
        call.run(get)
        active = false
        assertTrue(runCatching { call.run(get) }.isFailure)
        assertEquals(listOf("ax"), modes)
        assertNull(phoneComputerExecution("""{"action":"terminal"}""", { true }) { JSONObject() })
        assertNull(phoneComputerExecution("""{"action":"capture","mode":"who"}""", { true }) { JSONObject() })
    }

    @Test fun openingAnotherGrantDoesNotReviveAnEarlierRequest() = runBlocking {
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
        val frame = PhoneFrame(17, 0, 0, listOf(button), packageName = "shop")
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
    }

    @Test fun noConsentForUnknownCommandsOrCoordinateMismatch() = runBlocking {
        var calls = 0
        val call = requireNotNull(phoneComputerExecution("""{"action":"click","element":1}""", { true }) {
            calls++
            JSONObject()
        })
        call.run(click.replace("index\":1", "index\":2"))
        call.run(click.replace("call click", "call type_text"))
        call.run(click.replace(" --socket", " && foo --socket"))
        call.run("echo " + click.replace("\n", " "))
        assertEquals(0, calls)
    }
}
