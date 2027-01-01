package app.hermes.android

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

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
                            label = "synthetic",
                            ledger = ledger,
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
                    val entry =
                        controller.folder.listing!!
                            .entries
                            .single()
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
            val startNow = System.nanoTime() / 1_000_000L
            var clockNow = startNow
            val services = ServiceAvailability(elapsed = { clockNow })
            val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
            var currentEpoch = 1L
            var roseDefaultCwd = "/workspace/a"
            var roseListAResponse = MockResponse().setResponseCode(429).setHeader("Retry-After", "120")
            val roseRequests = CopyOnWriteArrayList<String>()
            val bobRequests = CopyOnWriteArrayList<String>()
            val unexpected = CopyOnWriteArrayList<String>()
            MockWebServer().use { server ->
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val url = request.requestUrl
                            val profile = url?.queryParameter("profile")
                            val path = url?.encodedPath
                            val fsPath = url?.queryParameter("path")
                            val summary = "${request.method} ${request.path}"
                            return when {
                                profile == "rose" && path == "/api/fs/default-cwd" -> {
                                    roseRequests.add(summary)
                                    MockResponse().setBody("""{"cwd":"$roseDefaultCwd"}""")
                                }
                                profile == "rose" && path == "/api/fs/list" && fsPath == "/workspace/a" -> {
                                    roseRequests.add(summary)
                                    roseListAResponse.clone()
                                }
                                profile == "rose" && path == "/api/fs/list" && fsPath == "/workspace/b" -> {
                                    roseRequests.add(summary)
                                    MockResponse().setBody(sampleDirectory("/workspace/b"))
                                }
                                profile == "rose" && path == "/api/fs/list" && fsPath == "/workspace/c" -> {
                                    roseRequests.add(summary)
                                    MockResponse().setResponseCode(429).setHeader("Retry-After", "120")
                                }
                                profile == "rose" && path == "/api/fs/list" && fsPath == "/workspace/d" -> {
                                    roseRequests.add(summary)
                                    MockResponse().setResponseCode(404)
                                }
                                profile == "rose" && path == "/api/fs/list" && fsPath == "/workspace/e" -> {
                                    roseRequests.add(summary)
                                    MockResponse().setBody(sampleDirectory("/workspace/e"))
                                }
                                profile == "bob" && path == "/api/fs/default-cwd" -> {
                                    bobRequests.add(summary)
                                    MockResponse().setBody("""{"cwd":"/workspace/bob"}""")
                                }
                                profile == "bob" && path == "/api/fs/list" && fsPath == "/workspace/bob" -> {
                                    bobRequests.add(summary)
                                    MockResponse().setBody(sampleDirectory("/workspace/bob"))
                                }
                                else -> {
                                    unexpected.add(summary)
                                    MockResponse().setResponseCode(599).setBody("Unexpected request: $summary")
                                }
                            }
                        }
                    }
                server.start()
                val origin = server.url("/")
                val http =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain ->
                            val response = chain.proceed(chain.request())
                            if (response.code == 429) clockNow += 500L
                            response
                        }.addInterceptor { chain -> services.observeHermes(chain, origin) }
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
                            nowMs = { clockNow },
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
                            nowMs = { clockNow },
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

                    // 1. Cold open: default-cwd (#1) succeeds, list(/workspace/a) (#2) returns 429.
                    //    Outer interceptor advanced clockNow by +500ms AFTER ServiceTransport recorded t=0 deadline.
                    controllerA.start(null)
                    controllerA.awaitIdle()
                    assertEquals(2, roseRequests.size)
                    val first = requireNotNull(controllerA.deferredProblem)
                    assertEquals(ServiceIssue.RATE_LIMITED, first.issue)
                    assertFalse(controllerA.problem.orEmpty().contains("RATE_LIMITED"))
                    val listATarget =
                        services.rest(
                            "/api/fs/list",
                            profile = "rose",
                            subject = ServiceScope.of("/workspace/a", null),
                        )
                    val serviceDeadline = requireNotNull(services.state(listATarget).retryAtMs)
                    assertEquals(startNow + 120_000L, serviceDeadline)
                    assertEquals(serviceDeadline, first.retryAtMs)

                    // 2. Refresh during cooldown reuses cached defaultCwd -> 0 extra requests (2 -> 2).
                    controllerA.refresh()
                    controllerA.awaitIdle()
                    assertEquals(2, roseRequests.size)
                    assertEquals(serviceDeadline, controllerA.deferredProblem?.retryAtMs)

                    // 3. Separate route/owner is NOT blocked during rose's active cooldown.
                    controllerB.start(null)
                    controllerB.awaitIdle()
                    assertEquals(2, bobRequests.size)
                    assertEquals(2, roseRequests.size)
                    assertEquals("/workspace/bob", controllerB.folder.listing?.path)
                    assertNull(controllerB.deferredProblem)

                    // 4. After cooldown expires (serviceDeadline + 1), same account/auth re-queries default-cwd
                    //    (2 -> 4) and switches to /workspace/b even while /workspace/a remains readable.
                    clockNow = serviceDeadline + 1L
                    roseDefaultCwd = "/workspace/b"
                    roseListAResponse = MockResponse().setBody(sampleDirectory("/workspace/a"))
                    controllerA.refresh()
                    controllerA.awaitIdle()
                    assertEquals(4, roseRequests.size)
                    assertEquals("/workspace/b", controllerA.folder.listing?.path)
                    assertNull(controllerA.deferredProblem)

                    // 5. Route epoch change invalidates deferred defaultCwd cache, and 404 clears it.
                    roseDefaultCwd = "/workspace/c"
                    val opsC =
                        WorkspaceFileOperations(
                            client = client,
                            owner = ownerA,
                            label = "synthetic",
                            ledger = ledger,
                            routeEpoch = { currentEpoch },
                            nowMs = { clockNow },
                        ) { _, _, _, _ -> ExpandedMessageResult.NotFound }
                    val controllerC =
                        WorkspaceFileController(
                            scope = this,
                            owner = ownerA,
                            profileLabel = "Rose",
                            serverLabel = "synthetic",
                            source = null,
                            tracker = ArtifactDiscoveryTracker(prefs, ownerA.account),
                            operations = opsC,
                            permitted = { true },
                            epoch = { currentEpoch },
                            external = { true },
                            insertDraft = { true },
                            leave = {},
                            resources = { enRes },
                        )
                    controllerC.start(null)
                    controllerC.awaitIdle()
                    assertEquals(6, roseRequests.size)
                    assertEquals(ServiceIssue.RATE_LIMITED, controllerC.deferredProblem?.issue)

                    currentEpoch = 2L
                    roseDefaultCwd = "/workspace/d"
                    controllerC.refresh()
                    controllerC.awaitIdle()
                    assertEquals(8, roseRequests.size)

                    roseDefaultCwd = "/workspace/e"
                    controllerC.refresh()
                    controllerC.awaitIdle()
                    assertEquals(10, roseRequests.size)
                    assertEquals("/workspace/e", controllerC.folder.listing?.path)
                    assertTrue("Unexpected extra HTTP requests: $unexpected", unexpected.isEmpty())

                    controllerC.dispose()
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
