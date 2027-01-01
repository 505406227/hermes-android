package app.hermes.android

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceFileRateLimitTest {
    private suspend fun WorkspaceFileController.awaitIdle() {
        withTimeout(5_000L) {
            while (busy) delay(5L)
        }
    }

    private fun localizedHint(
        locale: HermesLocale,
        deferred: ServiceReadDeferred,
        now: Long,
    ): String {
        val res = TestXmlResources.resourcesFor(locale)
        return requireNotNull(serverRetryHint(res, deferred.retryAtMs, now))
    }

    @Test
    fun first429LocalizesReasonAndWaitCoolsDownWithoutExtraRequestsAndFollowsLocaleSwitch() =
        runBlocking {
            val baseNow = System.nanoTime() / 1_000_000L
            val services = ServiceAvailability(elapsed = { baseNow })
            val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
            val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
            val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
            var activeResources = zhRes
            MockWebServer().use { server ->
                server.start()
                val origin = server.url("/")
                val http =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain -> services.observeHermes(chain, origin) }
                        .build()
                try {
                    val owner = TaskOwner(origin.toString().trimEnd('/'), "rl-acct", 1, 1L, "rose", 2L, 1L to 1L)
                    val tracker =
                        ArtifactDiscoveryTracker(
                            ChatReadingPositionStoreTest.InMemoryReadingPrefs(),
                            owner.account,
                        )
                    val records = mutableMapOf<String, String?>()
                    val ledger =
                        ReportLedger(records::get) { key, value ->
                            records[key] = value
                            true
                        }
                    val client =
                        WorkspaceFileClient(
                            origin = origin,
                            authenticatedClient = http,
                            serverLabel = "synthetic",
                            services = services,
                            resources = { activeResources },
                        )
                    val operations =
                        WorkspaceFileOperations(
                            client = client,
                            owner = owner,
                            serverLabel = "synthetic",
                            reports = ledger,
                        ) { _, _, _, _ -> ExpandedMessageResult.NotFound }
                    var allowed = true
                    val controller =
                        WorkspaceFileController(
                            scope = this,
                            owner = owner,
                            profileLabel = "Rose",
                            serverLabel = "synthetic",
                            source = null,
                            tracker = tracker,
                            operations = operations,
                            permitted = { allowed },
                            epoch = { 1L },
                            external = { true },
                            insertDraft = { true },
                            leave = {},
                            resources = { activeResources },
                        )

                    // 1. First 429 with Retry-After surfaces ServiceReadDeferred and localized reason + wait.
                    server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
                    controller.start(null)
                    controller.awaitIdle()
                    assertEquals(1, server.requestCount)
                    val firstDeferred = requireNotNull(controller.deferredProblem)
                    assertEquals(ServiceIssue.RATE_LIMITED, firstDeferred.issue)
                    val retryAtMs = requireNotNull(firstDeferred.retryAtMs)
                    assertTrue(retryAtMs in (baseNow + 115_000L)..(baseNow + 120_000L))
                    assertNull(controller.deferredProblemPrefixRes)
                    val checkNow = System.nanoTime() / 1_000_000L
                    val zhProblem = requireNotNull(controller.problem)
                    assertFalse(zhProblem.contains("RATE_LIMITED"))
                    assertTrue(zhProblem.contains(connectionProblem(zhRes, ServiceIssue.RATE_LIMITED)))
                    assertTrue(zhProblem.contains(localizedHint(HermesLocale.ZH_CN, firstDeferred, checkNow)))

                    // 2. Refresh during cooldown hits local gate -> 0 extra HTTP requests, same localized wait.
                    controller.refresh()
                    controller.awaitIdle()
                    assertEquals(1, server.requestCount)
                    val cooledDeferred = requireNotNull(controller.deferredProblem)
                    assertEquals(ServiceIssue.RATE_LIMITED, cooledDeferred.issue)
                    assertEquals(firstDeferred.retryAtMs, cooledDeferred.retryAtMs)
                    val cooledNow = System.nanoTime() / 1_000_000L
                    val cooledProblem = requireNotNull(controller.problem)
                    assertFalse(cooledProblem.contains("RATE_LIMITED"))
                    assertTrue(cooledProblem.contains(connectionProblem(zhRes, ServiceIssue.RATE_LIMITED)))
                    assertTrue(cooledProblem.contains(localizedHint(HermesLocale.ZH_CN, cooledDeferred, cooledNow)))

                    // 3. Switching Resources locale updates rendered output dynamically with 0 extra HTTP requests.
                    val enRendered = cooledDeferred.localizedMessage(enRes, cooledNow)
                    val arRendered = cooledDeferred.localizedMessage(arRes, cooledNow)
                    assertFalse(enRendered.contains("RATE_LIMITED"))
                    assertFalse(arRendered.contains("RATE_LIMITED"))
                    assertTrue(enRendered.contains(connectionProblem(enRes, ServiceIssue.RATE_LIMITED)))
                    assertTrue(enRendered.contains(localizedHint(HermesLocale.EN, cooledDeferred, cooledNow)))
                    assertTrue(arRendered.contains(connectionProblem(arRes, ServiceIssue.RATE_LIMITED)))
                    assertTrue(arRendered.contains(localizedHint(HermesLocale.AR, cooledDeferred, cooledNow)))
                    assertEquals(1, server.requestCount)

                    activeResources = enRes
                    controller.refresh()
                    controller.awaitIdle()
                    assertEquals(1, server.requestCount)
                    assertEquals(enRendered, controller.problem)

                    activeResources = arRes
                    controller.refresh()
                    controller.awaitIdle()
                    assertEquals(1, server.requestCount)
                    assertEquals(arRendered, controller.problem)

                    // Non-deferred problem clears deferredProblem and deferredProblemPrefixRes.
                    allowed = false
                    controller.refresh()
                    assertNull(controller.deferredProblem)
                    assertNull(controller.deferredProblemPrefixRes)
                    assertEquals(FILE_SOURCE_CHANGED, controller.problem)
                    controller.dispose()
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun first429WithoutServiceAvailabilityStillThrowsLocalizedServiceReadDeferred() =
        runBlocking {
            MockWebServer().use { server ->
                server.start()
                val http = OkHttpClient.Builder().build()
                try {
                    val client =
                        WorkspaceFileClient(
                            origin = server.url("/"),
                            authenticatedClient = http,
                            services = null,
                        )
                    server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "90"))
                    val failure = runCatching { client.readText("alpha", "/work/a.md") }.exceptionOrNull()
                    assertTrue(failure is ServiceReadDeferred)
                    val deferred = failure as ServiceReadDeferred
                    assertEquals(ServiceIssue.RATE_LIMITED, deferred.issue)
                    assertNotNull(deferred.retryAtMs)
                    for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
                        val res = TestXmlResources.resourcesFor(locale)
                        val rendered = workspaceOperationIssue(deferred, res)
                        assertEquals(deferred.localizedMessage(res), rendered)
                        assertFalse(rendered.contains("RATE_LIMITED"))
                        assertTrue(rendered.contains(connectionProblem(res, ServiceIssue.RATE_LIMITED)))
                    }
                    assertEquals(1, server.requestCount)
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun verifySelectionTracksAndClearsDeferredFailuresAcrossLocales() =
        runBlocking {
            val baseNow = System.nanoTime() / 1_000_000L
            val services = ServiceAvailability(elapsed = { baseNow })
            val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
            val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
            val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
            MockWebServer().use { server ->
                server.start()
                val origin = server.url("/")
                val http =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain -> services.observeHermes(chain, origin) }
                        .build()
                try {
                    val owner = TaskOwner(origin.toString().trimEnd('/'), "rl-sel", 1, 1L, "rose", 2L, 1L to 1L)
                    val tracker =
                        ArtifactDiscoveryTracker(
                            ChatReadingPositionStoreTest.InMemoryReadingPrefs(),
                            owner.account,
                        )
                    val records = mutableMapOf<String, String?>()
                    val ledger =
                        ReportLedger(records::get) { key, value ->
                            records[key] = value
                            true
                        }
                    val client =
                        WorkspaceFileClient(
                            origin = origin,
                            authenticatedClient = http,
                            serverLabel = "synthetic",
                            services = services,
                            resources = { zhRes },
                        )
                    val operations =
                        WorkspaceFileOperations(
                            client = client,
                            owner = owner,
                            serverLabel = "synthetic",
                            reports = ledger,
                        ) { _, _, _, _ -> ExpandedMessageResult.NotFound }
                    val controller =
                        WorkspaceFileController(
                            scope = this,
                            owner = owner,
                            profileLabel = "Rose",
                            serverLabel = "synthetic",
                            source = null,
                            tracker = tracker,
                            operations = operations,
                            permitted = { true },
                            epoch = { 1L },
                            external = { true },
                            insertDraft = { true },
                            leave = {},
                            resources = { zhRes },
                        )
                    server.enqueue(MockResponse().setBody(sampleManaged("/work", sampleEntry(SAMPLE_FILE, 3))))
                    controller.choose(FileArea.Managed)
                    controller.awaitIdle()
                    val entry = controller.folder.listing!!.entries.single()
                    controller.startSelection(entry)
                    server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
                    controller.verifySelection()
                    controller.awaitIdle()
                    val deferred = requireNotNull(controller.deferredFailures[entry.path])
                    assertEquals(ServiceIssue.RATE_LIMITED, deferred.issue)
                    assertFalse(controller.failures[entry.path].orEmpty().contains("RATE_LIMITED"))
                    assertTrue(
                        deferred
                            .localizedMessage(enRes, baseNow)
                            .contains(connectionProblem(enRes, ServiceIssue.RATE_LIMITED)),
                    )
                    assertTrue(
                        deferred
                            .localizedMessage(arRes, baseNow)
                            .contains(connectionProblem(arRes, ServiceIssue.RATE_LIMITED)),
                    )
                    controller.unselect(entry.path)
                    assertTrue(controller.deferredFailures.isEmpty())
                    assertTrue(controller.failures.isEmpty())
                    controller.dispose()
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun coldOpenDefaultCwdCachesAcross429CooldownWithoutAffectingOtherRoute() =
        runBlocking {
            val baseNow = System.nanoTime() / 1_000_000L
            val services = ServiceAvailability(elapsed = { baseNow })
            val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
            var currentEpoch = 1L
            MockWebServer().use { server ->
                server.start()
                val origin = server.url("/")
                val http =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain -> services.observeHermes(chain, origin) }
                        .build()
                try {
                    val ownerA = TaskOwner(origin.toString().trimEnd('/'), "rl-cwd-a", 1, 1L, "rose", 2L, 1L to 1L)
                    val ownerB = TaskOwner(origin.toString().trimEnd('/'), "rl-cwd-b", 1, 1L, "bob", 2L, 1L to 1L)
                    val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                    val records = mutableMapOf<String, String?>()
                    val ledger =
                        ReportLedger(records::get) { key, value ->
                            records[key] = value
                            true
                        }
                    val client =
                        WorkspaceFileClient(
                            origin = origin,
                            authenticatedClient = http,
                            serverLabel = "synthetic",
                            services = services,
                            resources = { enRes },
                        )
                    val opsA =
                        WorkspaceFileOperations(
                            client = client,
                            owner = ownerA,
                            label = "synthetic",
                            ledger = ledger,
                            routeEpoch = { currentEpoch },
                        ) { _, _, _, _ -> ExpandedMessageResult.NotFound }
                    val controllerA =
                        WorkspaceFileController(
                            scope = this,
                            owner = ownerA,
                            profileLabel = "Rose",
                            serverLabel = "synthetic",
                            source = null,
                            tracker = ArtifactDiscoveryTracker(prefs, ownerA.account),
                            operations = opsA,
                            permitted = { true },
                            epoch = { currentEpoch },
                            external = { true },
                            insertDraft = { true },
                            leave = {},
                            resources = { enRes },
                        )
                    val opsB =
                        WorkspaceFileOperations(
                            client = client,
                            owner = ownerB,
                            label = "synthetic",
                            ledger = ledger,
                            routeEpoch = { currentEpoch },
                        ) { _, _, _, _ -> ExpandedMessageResult.NotFound }
                    val controllerB =
                        WorkspaceFileController(
                            scope = this,
                            owner = ownerB,
                            profileLabel = "Bob",
                            serverLabel = "synthetic",
                            source = null,
                            tracker = ArtifactDiscoveryTracker(prefs, ownerB.account),
                            operations = opsB,
                            permitted = { true },
                            epoch = { currentEpoch },
                            external = { true },
                            insertDraft = { true },
                            leave = {},
                            resources = { enRes },
                        )

                    // Cold open: default-cwd (#1) succeeds, list(/workspace/a) (#2) returns 429.
                    server.enqueue(MockResponse().setBody("""{"cwd":"/workspace/a"}"""))
                    server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
                    controllerA.start(null)
                    controllerA.awaitIdle()
                    assertEquals(2, server.requestCount)
                    val first = requireNotNull(controllerA.deferredProblem)
                    assertEquals(ServiceIssue.RATE_LIMITED, first.issue)
                    assertFalse(controllerA.problem.orEmpty().contains("RATE_LIMITED"))

                    // Refresh during cooldown reuses cached defaultCwd -> 0 extra requests (2 -> 2).
                    controllerA.refresh()
                    controllerA.awaitIdle()
                    assertEquals(2, server.requestCount)
                    assertEquals(first.retryAtMs, controllerA.deferredProblem?.retryAtMs)

                    // Separate route/owner is NOT blocked by rose's /workspace/a cooldown.
                    server.enqueue(MockResponse().setBody("""{"cwd":"/workspace/b"}"""))
                    server.enqueue(MockResponse().setBody(sampleDirectory("/workspace/b")))
                    controllerB.start(null)
                    controllerB.awaitIdle()
                    assertEquals(4, server.requestCount)
                    assertEquals("/workspace/b", controllerB.folder.listing?.path)
                    assertNull(controllerB.deferredProblem)

                    // Route epoch change invalidates cached defaultCwd.
                    currentEpoch = 2L
                    server.enqueue(MockResponse().setBody("""{"cwd":"/workspace/a2"}"""))
                    server.enqueue(MockResponse().setResponseCode(404))
                    controllerA.refresh()
                    controllerA.awaitIdle()
                    assertEquals(6, server.requestCount)

                    // 404 clears cached defaultCwd so next open re-queries default-cwd.
                    server.enqueue(MockResponse().setBody("""{"cwd":"/workspace/a3"}"""))
                    server.enqueue(MockResponse().setBody(sampleDirectory("/workspace/a3")))
                    controllerA.refresh()
                    controllerA.awaitIdle()
                    assertEquals(8, server.requestCount)
                    assertEquals("/workspace/a3", controllerA.folder.listing?.path)

                    controllerA.dispose()
                    controllerB.dispose()
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun updateFolder429LocalizesPrefixAcrossZhEnArWithZeroChineseInEnAndAr() =
        runBlocking {
            val baseNow = System.nanoTime() / 1_000_000L
            val services = ServiceAvailability(elapsed = { baseNow })
            val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
            val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
            val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
            var activeResources = enRes
            val cjk = Regex("[\\u4e00-\\u9fff]")
            MockWebServer().use { server ->
                server.start()
                val origin = server.url("/")
                val http =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain -> services.observeHermes(chain, origin) }
                        .build()
                try {
                    val owner = TaskOwner(origin.toString().trimEnd('/'), "rl-upd", 1, 1L, "rose", 2L, 1L to 1L)
                    val records = mutableMapOf<String, String?>()
                    val ledger =
                        ReportLedger(records::get) { key, value ->
                            records[key] = value
                            true
                        }
                    val client =
                        WorkspaceFileClient(
                            origin = origin,
                            authenticatedClient = http,
                            serverLabel = "synthetic",
                            services = services,
                            resources = { activeResources },
                        )
                    val ops =
                        WorkspaceFileOperations(
                            client = client,
                            owner = owner,
                            label = "synthetic",
                            ledger = ledger,
                        ) { _, _, _, _ -> ExpandedMessageResult.NotFound }
                    val controller =
                        WorkspaceFileController(
                            scope = this,
                            owner = owner,
                            profileLabel = "Rose",
                            serverLabel = "synthetic",
                            source = null,
                            tracker =
                                ArtifactDiscoveryTracker(
                                    ChatReadingPositionStoreTest.InMemoryReadingPrefs(),
                                    owner.account,
                                ),
                            operations = ops,
                            permitted = { true },
                            epoch = { 1L },
                            external = { true },
                            insertDraft = { true },
                            leave = {},
                            resources = { activeResources },
                        )

                    server.enqueue(MockResponse().setBody(sampleManaged("/work")))
                    controller.choose(FileArea.Managed)
                    controller.awaitIdle()

                    val mkdirEntry =
                        """{"profile":"rose","path":"/work/docs","name":"docs","is_directory":true}"""
                    server.enqueue(MockResponse().setBody(sampleManaged("/work")))
                    server.enqueue(MockResponse().setBody("""{"ok":true,"path":"/work/docs","entry":$mkdirEntry}"""))
                    server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
                    controller.create("docs")
                    controller.awaitIdle()

                    val prefixRes = requireNotNull(controller.deferredProblemPrefixRes)
                    assertEquals(R.string.workspace_folder_not_updated, prefixRes)
                    val deferred = requireNotNull(controller.deferredProblem)
                    assertEquals(ServiceIssue.RATE_LIMITED, deferred.issue)

                    val now = System.nanoTime() / 1_000_000L
                    val zhRendered = joinLocalizedPrefix(zhRes, prefixRes, deferred.localizedMessage(zhRes, now))
                    val enRendered = joinLocalizedPrefix(enRes, prefixRes, deferred.localizedMessage(enRes, now))
                    val arRendered = joinLocalizedPrefix(arRes, prefixRes, deferred.localizedMessage(arRes, now))

                    assertTrue(zhRendered.startsWith(zhRes.getString(R.string.workspace_folder_not_updated)))
                    assertTrue(enRendered.startsWith(enRes.getString(R.string.workspace_folder_not_updated)))
                    assertTrue(arRendered.startsWith(arRes.getString(R.string.workspace_folder_not_updated)))
                    assertFalse(zhRendered.contains("RATE_LIMITED"))
                    assertFalse(enRendered.contains("RATE_LIMITED"))
                    assertFalse(arRendered.contains("RATE_LIMITED"))
                    assertFalse("EN must not contain CJK: $enRendered", cjk.containsMatchIn(enRendered))
                    assertFalse("AR must not contain CJK: $arRendered", cjk.containsMatchIn(arRendered))
                    assertEquals(enRendered, controller.problem)

                    activeResources = arRes
                    controller.refresh()
                    controller.awaitIdle()
                    assertFalse(controller.problem.orEmpty().contains("RATE_LIMITED"))
                    assertFalse(
                        "AR controller problem must not contain CJK",
                        cjk.containsMatchIn(controller.problem.orEmpty()),
                    )
                    controller.dispose()
                } finally {
                    http.dispatcher.executorService.shutdown()
                    http.connectionPool.evictAll()
                }
            }
        }
}
