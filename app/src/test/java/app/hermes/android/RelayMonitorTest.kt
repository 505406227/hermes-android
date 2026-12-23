package app.hermes.android

import app.hermes.android.gateway.Provider
import app.hermes.android.gateway.RelayEvidence
import app.hermes.android.gateway.RelayReply
import app.hermes.android.gateway.relaySubject
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RelayMonitorTest {
    private val providerA = "a".repeat(32)
    private val providerB = "b".repeat(32)
    private val bot = "work"
    private val model = "nimbus/alpha:3"
    private val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false)
    private val routes = MutableStateFlow(wifi)
    private var now = 0L
    private val services = ServiceAvailability(local = true, routes = routes, elapsed = { now })
    private val grant = PhoneProfileAccess()
    private var current = true
    private var worker = RelayEvidence(providerA) { now }
    private var samples = 0

    private fun TestScope.monitor() =
        RelayMonitor(
            services,
            worker.generation,
            { subject, cursor ->
                samples++
                worker.sample(subject, cursor)
            },
            { now },
            StandardTestDispatcher(testScheduler),
        )

    private fun TestScope.begin(
        monitor: RelayMonitor,
        id: String = providerA,
        name: String = model,
    ): RelayWindow {
        val window = checkNotNull(monitor.begin(this, bot, "phone-$id", name, grant) { current })
        runCurrent()
        return window
    }

    private fun RelayMonitor.state(
        id: String = providerA,
        name: String = model,
    ): ServiceState = services.state(checkNotNull(target(bot, "phone-$id", name)))

    @Test
    fun exactProviderModelAndGenerationAreBoundWithoutExportingIdentifiers() =
        runTest {
            val monitor = monitor()
            val one = begin(monitor)
            val two = begin(monitor, providerB)
            val third = begin(monitor, name = "another")
            worker.begin(providerB, model)!!.failure(ServiceIssue.RATE_LIMITED, 92_000)
            worker.begin(providerA, model)!!.success()
            worker.begin(providerA, "another")!!.failure(ServiceIssue.PERMISSION)
            listOf(third, one, two).forEach {
                it.admitted()
                it.finish()
                it.finish()
            }
            runCurrent()
            assertEquals(6, samples)
            assertEquals(ServiceStatus.AVAILABLE, monitor.state().status)
            assertEquals(ServiceIssue.RATE_LIMITED, monitor.state(providerB).issue)
            assertEquals(ServiceIssue.PERMISSION, monitor.state(name = "another").issue)
            assertEquals(92_000L, monitor.state(providerB).retryAtMs)
            assertEquals(ServiceStatus.UNKNOWN, monitor.state(name = "Nimbus/alpha:3").status)
            val alias = checkNotNull(relaySubject(worker.generation, "custom", model))
            val raw = worker.sample(alias, 0L).toString()
            assertTrue(raw.contains("success"))
            assertFalse(raw.contains(providerA) || raw.contains(model) || raw.contains(bot))
            assertNull(monitor.target(bot, "another", model))
            assertNull(monitor.target(bot, "phone-$providerA", "invalid value"))
            assertEquals(monitor.target(bot, "phone-$providerA", model), monitor.target(bot, "custom:phone-$providerA", model))
            assertTrue(monitor.state(providerB).inferenceNotice()!!.contains("稍后"))
            assertNull(ServiceState().inferenceNotice())
        }

    @Test
    fun aReplacementWorkerCannotPublishToAnOlderObservation() =
        runTest {
            val first = monitor()
            val active = begin(first)
            val previous = worker
            previous.begin(providerA, model)!!.success()
            worker = RelayEvidence(providerA) { now }
            assertNotEquals(previous.generation, worker.generation)
            val second = monitor()
            assertNotEquals(first.target(bot, "phone-$providerA", model), second.target(bot, "phone-$providerA", model))
            val fresh = begin(second)
            worker.begin(providerA, model)!!.failure(ServiceIssue.AUTHENTICATION)
            fresh.admitted()
            fresh.finish()
            active.admitted()
            active.finish()
            runCurrent()
            assertEquals(ServiceStatus.UNKNOWN, first.state().status)
            assertEquals(ServiceIssue.AUTHENTICATION, second.state().issue)
            previous.retire()
            assertNull(previous.begin(providerA, model))
            assertTrue(runCatching { previous.sample("0".repeat(64), null) }.isFailure)
        }

    @Test
    fun simultaneousSessionsAndOverlappingResponsesAreInconclusive() =
        runTest {
            val monitor = monitor()
            val first = begin(monitor)
            val also = begin(monitor)
            worker.begin(providerA, model)!!.success()
            first.admitted()
            also.admitted()
            first.finish()
            also.finish()
            runCurrent()
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            val another = begin(monitor)
            val earlier = worker.begin(providerA, model)!!
            val latest = worker.begin(providerA, model)!!
            latest.failure(ServiceIssue.TIMEOUT)
            earlier.success()
            another.admitted()
            another.finish()
            runCurrent()
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            val only = begin(monitor)
            val completion = worker.begin(providerA, model)!!
            completion.failure(ServiceIssue.DNS)
            completion.success()
            only.admitted()
            only.finish()
            runCurrent()
            assertEquals(ServiceIssue.DNS, monitor.state().issue)
        }

    @Test
    fun evictedWindowsCannotMaskMultipleCallsOrKeepShowingOlderSuccess() =
        runTest {
            val monitor = monitor()
            val initial = begin(monitor)
            worker.begin(providerA, model)!!.success()
            initial.admitted()
            initial.finish()
            runCurrent()
            assertEquals(ServiceStatus.AVAILABLE, monitor.state().status)
            val lost = begin(monitor)
            worker.begin(providerA, model)!!.failure(ServiceIssue.TIMEOUT)
            repeat(150) { worker.begin(providerB, "m-$it")!!.success() }
            worker.begin(providerA, model)!!.success()
            lost.admitted()
            lost.finish()
            runCurrent()
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
        }

    @Test
    fun anUnidentifiedInputInvalidatesOnlyTheOpenWindow() =
        runTest {
            val monitor = monitor()
            val unknown = begin(monitor)
            worker.begin(providerA, model)!!.success()
            worker.unattributed()
            unknown.admitted()
            unknown.finish()
            runCurrent()
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            val next = begin(monitor)
            worker.begin(providerA, model)!!.success()
            next.admitted()
            next.finish()
            runCurrent()
            assertEquals(ServiceStatus.AVAILABLE, monitor.state().status)
        }

    @Test
    fun noAdmissionNoTrafficOrNoPermissionCannotProvidePositiveEvidence() =
        runTest {
            val monitor = monitor()
            val notSent = begin(monitor)
            worker.begin(providerA, model)!!.success()
            notSent.finish()
            runCurrent()
            assertEquals(1, samples)
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            val noRequest = begin(monitor)
            noRequest.admitted()
            noRequest.finish()
            runCurrent()
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            val revoked = begin(monitor)
            worker.begin(providerA, model)!!.success()
            revoked.admitted()
            grant.revoke()
            revoked.finish()
            runCurrent()
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            assertNull(monitor.begin(this, bot, "phone-$providerA", model, grant) { true })
        }

    @Test
    fun networkChangeOrRetiredOwnerDropsLateReports() =
        runTest {
            val monitor = monitor()
            val moved = begin(monitor)
            worker.begin(providerA, model)!!.success()
            routes.value = wifi.transition(wifi, true)
            moved.admitted()
            moved.finish()
            runCurrent()
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            val stale = begin(monitor)
            worker.begin(providerA, model)!!.failure(ServiceIssue.AUTHENTICATION)
            current = false
            stale.admitted()
            stale.finish()
            runCurrent()
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            services.retire()
            assertNull(monitor.begin(this, bot, "phone-$providerA", model, PhoneProfileAccess()) { true })
        }

    @Test
    fun lastMillisecondAndRetryAfterKeepOriginalExpiryWithoutRenewal() =
        runTest {
            val monitor = monitor()
            val stale = begin(monitor)
            worker.begin(providerA, model)!!.success()
            now = 60_000
            stale.admitted()
            stale.finish()
            runCurrent()
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            val current = begin(monitor)
            worker.begin(providerA, model)!!.success()
            now += 59_999
            current.admitted()
            current.finish()
            runCurrent()
            assertEquals(ServiceStatus.AVAILABLE, monitor.state().status)
            now++
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            val limited = begin(monitor)
            val start = now
            worker.begin(providerA, model)!!.failure(ServiceIssue.RATE_LIMITED, 180_000)
            now += 5_000
            limited.admitted()
            limited.finish()
            runCurrent()
            assertEquals(start + 180_000, monitor.state().retryAtMs)
            now = start + 180_000
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            val target = checkNotNull(monitor.target(bot, "phone-$providerA", model))
            services.beginRelayResult(target) { 0L }.success()
            assertEquals(ServiceStatus.UNKNOWN, monitor.state().status)
            assertTrue(runCatching { services.beginRelayResult(services.rest("/api/profiles")) { 1L } }.isFailure)
        }

    private fun received(
        mode: String,
        stream: Boolean,
        body: String,
    ): Boolean {
        val parsed = RelayReply(mode, stream)
        val bytes = body.toByteArray()
        val sent = Buffer()
        var start = 0
        while (start < bytes.size) {
            val length = minOf(bytes.size - start, if (bytes.size < 4096) 3 else 8192)
            val block = Buffer().write(bytes, start, length)
            parsed.read(block)
            sent.writeAll(block)
            start += length
        }
        assertEquals(body, sent.readUtf8())
        return parsed.confirmed()
    }

    @Test
    fun streamingRequiresBothAssistantOutputAndCompletionAndPreservesExactBytes() {
        val chat = Provider.API_MODE_CHAT_COMPLETIONS
        val start = """data: {"choices":[{"delta":{"role":"assistant","content":"你好"}}]}""" + "\r\n\r\n"
        val stop = """data: {"choices":[{"finish_reason":"stop","delta":{}}]}""" + "\n\n"
        val done = "data: [DONE]\n\n"
        assertFalse(received(chat, true, start))
        assertFalse(received(chat, true, stop + done))
        assertFalse(received(chat, true, done))
        assertTrue(received(chat, true, start + stop + done))
        assertFalse(received(chat, true, start + stop + "data: {\"error\":{}}\n\n"))
        assertFalse(received(chat, true, "data: " + "a".repeat(160_000) + "\n" + start + stop))
        val messages =
            listOf(
                """{"type":"message_start","message":{"role":"assistant"}}""",
                """{"type":"content_block_delta","delta":{"text":"ok"}}""",
                """{"type":"message_stop"}""",
            ).joinToString("") { "data: $it\n\n" }
        assertTrue(received(Provider.API_MODE_ANTHROPIC_MESSAGES, true, messages))
        assertFalse(received(Provider.API_MODE_ANTHROPIC_MESSAGES, true, messages.substringAfter("\n\n")))
        val responses =
            """data: {"type":"response.completed","response":{"status":"completed","output":""" +
                """[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}]}}""" +
                "\n\n"
        assertTrue(received(Provider.API_MODE_CODEX_RESPONSES, true, responses))
        assertFalse(received(Provider.API_MODE_CODEX_RESPONSES, true, responses.replace("completed", "failed")))
    }

    @Test
    fun reportsAndModelCatalogsCannotMasqueradeAsInference() {
        val chat = Provider.API_MODE_CHAT_COMPLETIONS
        listOf("{}", """{"models":["m"]}""", """{"ok":true}""", "<html/>", """{"choices":[],"choices":[]}""").forEach {
            assertFalse(received(chat, false, it))
        }
        val message = """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
        assertTrue(received(chat, false, message))
        assertFalse(received(chat, false, message.replace("assistant", "user")))
        assertFalse(received(chat, false, message.replace("\"role\":\"assistant\",", "")))
        assertFalse(
            received(
                Provider.API_MODE_CODEX_RESPONSES,
                false,
                """{"status":"completed","output":[{},{"type":"message","role":"assistant","content":[]}]}""",
            ),
        )
        assertFalse(
            received(
                Provider.API_MODE_ANTHROPIC_MESSAGES,
                false,
                """{"role":"assistant","content":[{}],"stop_reason":"end_turn"}""",
            ),
        )
        assertTrue(
            received(
                Provider.API_MODE_ANTHROPIC_MESSAGES,
                false,
                """{"role":"assistant","content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn"}""",
            ),
        )
        assertTrue(
            received(
                Provider.API_MODE_CODEX_RESPONSES,
                false,
                """{"status":"completed","output":[{"type":"function_call","name":"status"}]}""",
            ),
        )
    }
}
