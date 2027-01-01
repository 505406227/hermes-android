package app.hermes.android

import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.TimeUnit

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
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val settings = SettingsServerEntry("site", "Lab", "https://site.invalid", health = paused)
        val quick = SidebarServerQuickOption("site", "Lab", health = paused)
        assertEquals(paused.state.label, settings.connectionStatus(zhRes).text)
        assertEquals(paused.state.label, quick.connectionStatus(zhRes).text)
        assertNull(serverRetryHint(zhRes, 90_000L, 90_000L))
        assertEquals("1 秒后重试", serverRetryHint(zhRes, 90_000L, 89_002L))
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

    @Test
    fun settingsAndQuickSwitchGiveTheSameAnswerForEveryObservedState() {
        val tones =
            mapOf(
                ServerHealthState.CHECKING to HermesStateTone.Neutral,
                ServerHealthState.UNKNOWN to HermesStateTone.Neutral,
                ServerHealthState.HEALTHY to HermesStateTone.Ok,
                ServerHealthState.DEGRADED to HermesStateTone.Warn,
                ServerHealthState.GATEWAY_STOPPED to HermesStateTone.Warn,
                ServerHealthState.UNREACHABLE to HermesStateTone.Error,
            )
        val settings = SettingsServerEntry("a", "Cloud", "https://a.invalid")
        val quick = SidebarServerQuickOption("a", "Cloud")
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        for (state in ServerHealthState.entries) {
            val sample = ServerHealthSnapshot("a", state, latencyMs = 23L, checkedAt = 1L)
            for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
                val res = TestXmlResources.resourcesFor(locale)
                val actual = settings.copy(health = sample).connectionStatus(res)
                assertEquals(actual, quick.copy(health = sample).connectionStatus(res))
                assertEquals(tones.getValue(state), actual.tone)
                assertEquals(state == ServerHealthState.HEALTHY, actual.text.contains("23") || actual.text.contains("٢٣"))
            }
        }
        val online = ServerHealthSnapshot("a", ServerHealthState.HEALTHY, latencyMs = 0L)
        assertEquals("Online · 0 ms", quick.copy(health = online).connectionStatus(enRes).text)
        assertEquals("Online", quick.copy(health = online.copy(latencyMs = -1L)).connectionStatus(enRes).text)

        val webappOnly = projectServerHealth("a", JSONObject().put("ok", true).put("gateway_running", false), 5L)
        assertEquals(ServerHealthState.GATEWAY_STOPPED, webappOnly.state)
        assertTrue(webappOnly.webappConnected)
        val webappStatusEn = quick.copy(health = webappOnly).connectionStatus(enRes)
        assertEquals(HermesStateTone.Neutral, webappStatusEn.tone)
        assertEquals("Connected · gateway off", webappStatusEn.text)
        val webappStatusZh = settings.copy(health = webappOnly).connectionStatus(zhRes)
        assertEquals(HermesStateTone.Neutral, webappStatusZh.tone)
        assertEquals("已连接 · 后台网关未运行", webappStatusZh.text)
        val webappStatusAr = settings.copy(health = webappOnly).connectionStatus(arRes)
        assertEquals(HermesStateTone.Neutral, webappStatusAr.tone)
        assertFalse(webappStatusAr.text.isBlank())

        val degradedWhileOff =
            projectServerHealth(
                "a",
                JSONObject().put("ok", true).put("gateway_running", false).put("overall", "degraded"),
                5L,
            )
        assertFalse(degradedWhileOff.webappConnected)
        assertEquals(HermesStateTone.Warn, quick.copy(health = degradedWhileOff).connectionStatus(enRes).tone)

        val errorStateWhileOff =
            projectServerHealth(
                "a",
                JSONObject().put("ok", true).put("gateway_running", false).put("gateway_state", "error"),
                5L,
            )
        assertFalse(errorStateWhileOff.webappConnected)

        val explicitStopped =
            projectServerHealth(
                "a",
                JSONObject().put("ok", true).put("gateway_running", false).put("gateway_state", "stopped"),
                5L,
            )
        assertFalse(explicitStopped.webappConnected)
        assertEquals(HermesStateTone.Warn, quick.copy(health = explicitStopped).connectionStatus(enRes).tone)

        val trulyStopped = projectServerHealth("a", JSONObject().put("ok", false).put("gateway_running", false), 5L)
        assertEquals(ServerHealthState.GATEWAY_STOPPED, trulyStopped.state)
        assertFalse(trulyStopped.webappConnected)
        assertEquals(HermesStateTone.Warn, quick.copy(health = trulyStopped).connectionStatus(enRes).tone)
        assertEquals("Gateway stopped", quick.copy(health = trulyStopped).connectionStatus(enRes).text)
    }

    @Test
    fun theCurrentCheckTakesPriorityOverLastKnownOnline() {
        val sample = ServerHealthSnapshot("a", ServerHealthState.HEALTHY, latencyMs = 23L, checkedAt = 1L)
        val settings = SettingsServerEntry("a", "Lab", "https://a.invalid", health = sample, isCurrent = true)
        val quick = SidebarServerQuickOption("a", "Lab", health = sample, isCurrent = true)
        val failed = ServerCheck(issue = ServiceIssue.TIMEOUT)
        val checking = ServerCheck(checking = true)
        val fresh = ServerCheck()
        val english = TestXmlResources.resourcesFor(HermesLocale.EN)
        for (check in listOf(checking, failed, fresh)) {
            assertEquals(
                settings.copy(healthCheck = check).connectionStatus(english),
                quick.copy(healthCheck = check).connectionStatus(english),
            )
        }
        assertEquals(
            ServerConnectionStatus("Checking · Last check — Online", HermesStateTone.Neutral),
            quick.copy(healthCheck = checking).connectionStatus(english),
        )
        assertEquals(
            ServerConnectionStatus("Check failed · Last check — Online", HermesStateTone.Warn),
            quick.copy(healthCheck = failed).connectionStatus(english),
        )
        assertEquals(
            "检查失败 · 上次检测为在线",
            settings.copy(healthCheck = failed).connectionStatus(TestXmlResources.resourcesFor(HermesLocale.ZH_CN)).text,
        )
        assertEquals(
            "تعذر التحقق · آخر تحقق — متصل",
            settings.copy(healthCheck = failed).connectionStatus(TestXmlResources.resourcesFor(HermesLocale.AR)).text,
        )
        assertEquals("Online · 23 ms", quick.copy(healthCheck = fresh).connectionStatus(english).text)
    }

    @Test
    fun unknownForeignAndLocalSamplesNeverMasqueradeAsAHealthyRemote() {
        val locale = TestXmlResources.resourcesFor(HermesLocale.EN)
        val unknown = ServerConnectionStatus("Not checked", HermesStateTone.Neutral)
        val quick = SidebarServerQuickOption("a", "Same")
        val old = ServerHealthSnapshot("b", ServerHealthState.HEALTHY, checkedAt = 1L)
        val failed = ServerCheck(issue = ServiceIssue.OFFLINE)
        assertEquals(unknown, quick.connectionStatus(locale))
        assertEquals(unknown, quick.copy(health = old).connectionStatus(locale))
        val stale = quick.copy(healthCheck = failed)
        assertEquals("Check failed", stale.copy(health = old).connectionStatus(locale).text)
        assertEquals("Check failed", stale.copy(health = old.copy(originKey = "a", checkedAt = null)).connectionStatus(locale).text)
        val local = quick.copy(isLocal = true, health = old, healthCheck = failed)
        assertEquals(HermesStateTone.Neutral, local.connectionStatus(locale).tone)
        assertEquals(
            ServerConnectionStatus("Running on this phone", HermesStateTone.Live),
            local.copy(isCurrent = true).connectionStatus(locale),
        )
    }

    @Test
    fun drawerFallbackServerNeverAdoptsForeignHealthOrigin() {
        val foreignHealth = ServerHealthSnapshot("https://b.invalid", ServerHealthState.HEALTHY, checkedAt = 1L)
        val failedCheck = ServerCheck(issue = ServiceIssue.TIMEOUT)
        val fallback =
            resolveEffectiveSidebarServers(
                savedServers = emptyList(),
                serverName = "Lab",
                serverHealth = foreignHealth,
                currentServerOriginKey = "https://a.invalid",
                serverHealthCheck = failedCheck,
            ).single()
        assertEquals("https://a.invalid", fallback.originKey)
        assertEquals(null, fallback.health)
        assertEquals("Check failed", fallback.connectionStatus(TestXmlResources.resourcesFor(HermesLocale.EN)).text)
    }

    @Test
    fun discoverPassesExactOriginToPerOriginTransportFactory() =
        runTest {
            val loopback = InetAddress.getByName("127.0.0.1")
            val cert =
                HeldCertificate
                    .Builder()
                    .addSubjectAlternativeName("127.0.0.1")
                    .build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val trustedClient =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .build()
            val untrustedClient = OkHttpClient()
            val seenOrigins = mutableListOf<HttpUrl>()
            try {
                MockWebServer().use { mockServer ->
                    mockServer.useHttps(serverKeys.sslSocketFactory(), false)
                    val body = """{"providers":[{"name":"local","display_name":"Local","supports_password":true}]}"""
                    mockServer.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody(body),
                    )
                    mockServer.start(loopback, 0)
                    val target = DashboardServer("https://127.0.0.1:${mockServer.port}/".toHttpUrl())
                    val login =
                        LoginRequests(
                            transportForOrigin = { origin ->
                                seenOrigins.add(origin)
                                if (origin == target.origin) trustedClient else untrustedClient
                            },
                            services =
                                ServiceAvailability(
                                    routes = MutableStateFlow(NetworkEnvironment(RouteKind.NONE)),
                                ),
                        )
                    try {
                        val providers = login.discover(target)
                        assertEquals(listOf(target.origin), seenOrigins)
                        assertEquals(listOf(DashboardAuthProviderOption("local", "Local", true)), providers)
                        assertEquals("/api/auth/providers", mockServer.takeRequest(5, TimeUnit.SECONDS)?.path)
                    } finally {
                        login.close()
                    }
                }
            } finally {
                trustedClient.dispatcher.executorService.shutdown()
                trustedClient.connectionPool.evictAll()
                untrustedClient.dispatcher.executorService.shutdown()
                untrustedClient.connectionPool.evictAll()
            }
        }

    @Test
    fun loginRequestsLocalizeRawIssueNamesAndCooldownAndPreserveServerMessages() =
        runTest {
            val now = 1_000L
            val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
            val routes =
                MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false))
            val services = ServiceAvailability(routes = routes, elapsed = { now })
            val server = DashboardServer("https://example.invalid/".toHttpUrl())
            val login =
                LoginRequests(
                    transportForOrigin = { OkHttpClient() },
                    services = services,
                    resources = { enRes },
                )
            try {
                val dnsError =
                    login.signIn(server) { report ->
                        report(NativeSignInException("DNS", issue = ServiceIssue.DNS))
                        "DNS"
                    }
                assertEquals(enRes.getString(R.string.parity_guide_dns), dnsError)
                assertNotEquals("DNS", dnsError)

                val timeoutError =
                    login.signIn(server) { report ->
                        report(NativeSignInException("TIMEOUT", issue = ServiceIssue.TIMEOUT))
                        "TIMEOUT"
                    }
                assertEquals(enRes.getString(R.string.parity_guide_timeout), timeoutError)
                assertNotEquals("TIMEOUT", timeoutError)

                val serverMessage =
                    login.signIn(server) { report ->
                        report(
                            NativeSignInException(
                                "Invalid credentials",
                                httpCode = 401,
                                issue = ServiceIssue.AUTHENTICATION,
                            ),
                        )
                        "Invalid credentials"
                    }
                assertEquals("Invalid credentials", serverMessage)

                login.forget(server)
                val limited =
                    login.signIn(server) { report ->
                        report(
                            NativeSignInException(
                                "limited",
                                httpCode = 429,
                                issue = ServiceIssue.RATE_LIMITED,
                                retryAfterMs = 12_000L,
                            ),
                        )
                        "limited"
                    }
                assertEquals("limited", limited)
                val cooldown = login.signIn(server) { error("Must stay blocked by cooldown") }
                assertTrue("Expected Retry in 12 s, got: $cooldown", cooldown?.contains("Retry in 12 s") == true)
                assertFalse(
                    "Unexpected CJK in English cooldown: $cooldown",
                    cooldown.orEmpty().any { it in '\u4e00'..'\u9fff' },
                )
            } finally {
                login.close()
            }
        }

    @Test
    fun serviceReadDeferredLocalizedMessageFormatsRetryHintWithoutRawEnumOrCjk() {
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val deferred = ServiceReadDeferred(ServiceIssue.RATE_LIMITED, retryAtMs = 13_000L)
        val message = deferred.localizedMessage(enRes, now = 1_000L)
        assertTrue("Expected Retry in 12 s, got: $message", "Retry in 12 s" in message)
        assertFalse("Unexpected raw enum in message: $message", "RATE_LIMITED" in message)
        assertFalse("Unexpected CJK in English message: $message", message.any { it in '\u4e00'..'\u9fff' })
    }
}
