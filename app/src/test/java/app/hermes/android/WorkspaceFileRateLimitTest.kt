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
                    assertNotNull(firstDeferred.retryAtMs)
                    assertNull(controller.deferredProblemPrefix)
                    val zhProblem = requireNotNull(controller.problem)
                    assertFalse(zhProblem.contains("RATE_LIMITED"))
                    assertTrue(zhProblem.contains(connectionProblem(zhRes, ServiceIssue.RATE_LIMITED)))
                    assertTrue(zhProblem.contains(localizedHint(HermesLocale.ZH_CN, firstDeferred, baseNow)))

                    // 2. Refresh during cooldown hits local gate -> 0 extra HTTP requests, same localized wait.
                    controller.refresh()
                    controller.awaitIdle()
                    assertEquals(1, server.requestCount)
                    val cooledDeferred = requireNotNull(controller.deferredProblem)
                    assertEquals(ServiceIssue.RATE_LIMITED, cooledDeferred.issue)
                    assertEquals(firstDeferred.retryAtMs, cooledDeferred.retryAtMs)
                    val cooledProblem = requireNotNull(controller.problem)
                    assertFalse(cooledProblem.contains("RATE_LIMITED"))
                    assertTrue(cooledProblem.contains(connectionProblem(zhRes, ServiceIssue.RATE_LIMITED)))
                    assertTrue(cooledProblem.contains(localizedHint(HermesLocale.ZH_CN, cooledDeferred, baseNow)))

                    // 3. Switching Resources locale updates rendered output dynamically with 0 extra HTTP requests.
                    val enRendered = cooledDeferred.localizedMessage(enRes, baseNow)
                    val arRendered = cooledDeferred.localizedMessage(arRes, baseNow)
                    assertFalse(enRendered.contains("RATE_LIMITED"))
                    assertFalse(arRendered.contains("RATE_LIMITED"))
                    assertTrue(enRendered.contains(connectionProblem(enRes, ServiceIssue.RATE_LIMITED)))
                    assertTrue(enRendered.contains(localizedHint(HermesLocale.EN, cooledDeferred, baseNow)))
                    assertTrue(arRendered.contains(connectionProblem(arRes, ServiceIssue.RATE_LIMITED)))
                    assertTrue(arRendered.contains(localizedHint(HermesLocale.AR, cooledDeferred, baseNow)))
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

                    // Non-deferred problem clears deferredProblem and deferredProblemPrefix.
                    allowed = false
                    controller.refresh()
                    assertNull(controller.deferredProblem)
                    assertNull(controller.deferredProblemPrefix)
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
}
