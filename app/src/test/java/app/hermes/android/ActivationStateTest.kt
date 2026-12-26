package app.hermes.android

import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivationStateTest {
    @Test
    fun remoteChoiceSurvivesAnEmptyServerListWithoutTakingOverAnAccount() {
        assertTrue(resumePhoneSetup(false, null, null, true))
        assertFalse(resumePhoneSetup(false, null, false, true))
        assertTrue(resumePhoneSetup(false, null, true, false))
        assertTrue(resumePhoneSetup(false, "selected", false, false))
        assertFalse(resumePhoneSetup(true, "selected", true, true))
    }

    @Test
    fun restoreOnlyAnExplicitDestinationWithCurrentGrantsAndItsOwnEditor() {
        val item =
            SavedSession(
                "session",
                historySid = "origin",
                confirmedSid = "continued",
                botProfile = "bot",
                sourceChannel = "local",
            )

        fun visible(
            saved: SavedSession = item,
            allowed: Set<String> = setOf("bot"),
            editor: String? = null,
            initial: String? = null,
            room: String? = null,
            denied: String? = null,
            directory: Boolean = false,
            current: String? = saved.localSlot,
        ) = phoneResumeDestination(
            allowed,
            initial,
            editor,
            room,
            current,
            listOf(saved),
            { directory },
            { it == denied },
        )
        val result = requireNotNull(visible())
        assertTrue(result.editable)
        assertEquals(item.localSlot, result.slot)
        assertEquals(profileSessionKey("bot", "origin"), result.historyKey)
        assertNull(visible(allowed = emptySet()))
        assertNull(visible(current = "other"))
        assertNull(visible(directory = true))
        assertNull(visible(room = "team"))
        for (raw in listOf("session", "origin", "continued")) assertNull(visible(denied = profileSessionKey("bot", raw)))
        assertFalse(requireNotNull(visible(item.copy(sourceChannel = "external"))).editable)
        assertFalse(requireNotNull(visible(item.copy(pendingText = "pending"))).editable)
        assertFalse(requireNotNull(visible(item.copy(legacyUnattachable = true))).editable)
        assertNull(visible(item.copy(localArchive = true)))
        assertNull(visible(editor = newComposerSlot("different")))
        assertNull(visible(editor = "foreign"))
        assertEquals(newComposerSlot("bot"), visible(editor = newComposerSlot("bot"))?.slot)
        assertEquals("new", visible(editor = newComposerSlot("bot"), initial = "bot")?.slot)
    }

    @Test
    fun firstQuestionCannotReplaceRealSharesOrAConcurrentEdit() {
        val share = SharedContentBatch("received", emptyList(), "User text")
        val empty = SharedContentLedger(listOf(share))
        assertNull(empty.reviseQuestion(share, "new value"))
        assertNull(empty.reviseQuestion(null, "  "))
        val first = requireNotNull(empty.reviseQuestion(null, share.text))
        val old = first.batches.single { it.isFirstQuestion }
        val revised = requireNotNull(first.reviseQuestion(old, "revised"))
        assertEquals(share, revised.batches.first())
        assertEquals("revised", revised.batches.last().text)
        assertNull(revised.reviseQuestion(old, "stale"))
        val restored = SharedContentLedger.decode(revised.encode())
        assertEquals(revised.batches, restored.batches)
        assertTrue(restored.handled(old.id))
    }

    @Test
    fun setupSnapshotExcludesMalformedAddressesAndOnlyRetainsRecognizedSteps() {
        for (badUrl in listOf("https://user:secret@catalog.invalid/api", "https://catalog.invalid/api?key=secret")) {
            val collapsed =
                PhoneEntryDraft(
                    PhoneSetupForm(
                        active = "a".repeat(32),
                        label = "Example",
                        base = badUrl,
                        model = "sample",
                        mode = Provider.API_MODE_CODEX_RESPONSES,
                        details = false,
                    ),
                )
            assertTrue(badUrl, collapsed.snapshot().isEmpty())

            val expanded = PhoneEntryDraft(requireNotNull(collapsed.form).copy(details = true))
            val sanitized = expanded.snapshot()
            assertEquals(
                badUrl,
                listOf("", "", "", "", Provider.API_MODE_CODEX_RESPONSES, "true", "false", "false"),
                sanitized,
            )
            assertTrue(badUrl, sanitized.none { it.contains("secret") || it.contains("catalog.invalid") })
            val restored = requireNotNull(PhoneEntryDraft.restore(sanitized).form)
            assertEquals(badUrl, PhoneSetupForm(mode = Provider.API_MODE_CODEX_RESPONSES, details = true), restored)
        }

        val step =
            PhoneEntryDraft(
                PhoneSetupForm(
                    label = "Example",
                    base = "https://catalog.invalid/v1/chat/completions",
                    model = "sample",
                    mode = Provider.API_MODE_CODEX_RESPONSES,
                    details = true,
                ),
            )
        assertEquals(
            listOf("", "Example", "https://catalog.invalid/v1", "sample", Provider.API_MODE_CODEX_RESPONSES, "true", "false", "false"),
            step.snapshot(),
        )
        val legacy = listOf("", "Example", "https://catalog.invalid/v1", "sample", Provider.API_MODE_CODEX_RESPONSES, "true")
        assertEquals(
            PhoneSetupForm(
                label = "Example",
                base = "https://catalog.invalid/v1",
                model = "sample",
                mode = Provider.API_MODE_CODEX_RESPONSES,
                details = true,
                manualModel = true,
                manualLabel = true,
            ),
            PhoneEntryDraft.restore(legacy).form,
        )
        val root = PhoneProtocol.endpoint(PhoneProtocol.OLLAMA)
        assertEquals("ollama.com", root?.host)
        assertTrue(phoneAddressProblem(root, "", false)?.contains("Ollama Cloud") == true)
        assertNull(phoneAddressProblem(root, "", true))
        assertNull(phoneAddressProblem(root, "synthetic", false))
        assertEquals(PhoneStartupPhase.UNPACK, phoneStartupPhase(PhoneProtocol.UNPACKING))
        assertEquals(PhoneStartupPhase.START, phoneStartupPhase(PhoneProtocol.STARTING))
        assertFalse(PhoneStartupPhase.CONFIGURE.canCancel)
        assertTrue(PhoneStartupPhase.VERIFY.canCancel)
        val catalog = catalogTarget("id", root, Provider.API_MODE_CHAT_COMPLETIONS)
        assertNotEquals(catalog, catalogTarget("other", root, Provider.API_MODE_CHAT_COMPLETIONS))
        assertNotEquals(catalog, catalogTarget("id", root, Provider.API_MODE_CODEX_RESPONSES))
        assertNotEquals(catalog, catalogTarget("id", step.form?.base?.toHttpUrl(), Provider.API_MODE_CHAT_COMPLETIONS))
    }

    @Test
    fun authenticatedLoopbackRemainsLocalWhileNumericHostPrefixesDoNot() {
        for (url in listOf("https://localhost/", "https://127.0.0.1:8211/", "https://[::1]/")) {
            val server = DashboardServer(url.toHttpUrl())
            assertEquals(ServicePath.LOOPBACK, server.loginTarget(ServiceAction.DISCOVER).path)
            assertEquals(ServicePath.LOOPBACK, ServiceTarget.health(server).path)
        }
        val remote = DashboardServer("https://127.example.invalid/".toHttpUrl())
        assertEquals(ServicePath.GATEWAY, remote.networkPath)
        assertTrue(parseDashboardServer("http://localhost/") is DashboardServerInput.Invalid)
        assertEquals("", restorableServerAddress("https://example.invalid/?token=synthetic"))
        assertEquals("", restorableServerAddress("https://user:test@example.invalid/"))
        assertEquals("https://localhost:8443", restorableServerAddress("https://localhost:8443"))
    }

    @Test
    fun serverQualityAndGatewayStateAreIndependent() {
        val degraded = JSONObject().put("gateway_running", true).put("overall", "degraded").put("ok", false)
        assertEquals(ServerHealthState.DEGRADED, projectServerHealth("site", degraded, 1L).state)
        assertEquals(ServerHealthState.GATEWAY_STOPPED, projectServerHealth("site", degraded.put("gateway_running", false), 1L).state)
        assertEquals(ServerHealthState.UNKNOWN, projectServerHealth("site", JSONObject(), 1L).state)
        assertEquals(ServerHealthState.DEGRADED, projectServerHealth("site", JSONObject().put("gateway_state", "error"), 1L).state)
        val conflict = JSONObject().put("gateway_running", true).put("gateway_state", "stopped")
        assertEquals(ServerHealthState.DEGRADED, projectServerHealth("site", conflict, 1L).state)
        val paused = projectServerHealth("site", JSONObject().put("gateway_state", "stopped"), 1L)
        assertEquals(ServerHealthState.GATEWAY_STOPPED, paused.state)
        assertEquals("网关服务已停止", paused.state.label)
        assertEquals(paused.state.label, serverConnectionText(paused))
        assertEquals(paused.state.label, formatSidebarServerHealthSubtitle(paused))
        assertNull(serverRetryHint(90_000L, 90_000L))
        assertEquals("1 秒后重试", serverRetryHint(90_000L, 89_002L))
    }

    @Test
    fun noSensitiveOperationDuringOfflineRateLimitRecoveryOrHttpDiscovery() =
        runTest {
            val routes = MutableStateFlow(NetworkEnvironment(RouteKind.NONE))
            var now = 10L
            val services = ServiceAvailability(routes = routes, elapsed = { now })
            val server = DashboardServer("https://example.invalid/".toHttpUrl())
            val lan = DashboardServer("http://192.168.1.12/".toHttpUrl())
            var requests = 0
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor {
                        requests++
                        error("No external request")
                    }.build()
            val login = LoginRequests(client, services)
            var sends = 0
            try {
                val discovery = runCatching { login.discover(lan) }.exceptionOrNull()
                assertEquals(HTTPS_LOGIN_REQUIRED, discovery?.message)
                assertEquals(
                    HTTPS_LOGIN_REQUIRED,
                    login.signIn(lan) {
                        sends++
                        null
                    },
                )
                assertTrue(
                    login.signIn(server) {
                        sends++
                        null
                    } != null,
                )
                assertEquals(0, sends)
                routes.value =
                    routes.value.transition(NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false), true)
                assertEquals(0, sends)
                login.signIn(server) { report ->
                    sends++
                    report(NativeSignInException("limited", 429, retryAfterMs = 15_000L))
                    "limited"
                }
                assertTrue(
                    login.signIn(server) {
                        sends++
                        null
                    } != null,
                )
                assertEquals(1, sends)
                now += 100_000
                assertEquals(1, sends)
                assertNull(
                    login.signIn(server) {
                        sends++
                        null
                    },
                )
                assertEquals(2, sends)
                assertEquals(0, requests)
            } finally {
                login.close()
            }
        }
}
