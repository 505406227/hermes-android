package app.hermes.android

import app.hermes.android.gateway.CatalogFailure
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneCatalogTest {
    private val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
    private val routes = MutableStateFlow(wifi)
    private val target = catalogTarget("sample", PhoneProtocol.endpoint(PhoneProtocol.OLLAMA), Provider.API_MODE_CHAT_COMPLETIONS)
    private var elapsed = 10L
    private val services = ServiceAvailability(routes = routes, elapsed = { elapsed })

    @Test
    fun oneExplicitReadKeepsProviderOrderDeduplicatesAndRelocalizesWithoutSendingAgain() {
        var reads = 0
        val result =
            runBlocking {
                readPhoneCatalog(services, target, services.routeEpoch) {
                    reads++
                    listOf("z", "a", "z", "A")
                }
            }
        val names = listOf("z", "a", "A")
        assertEquals(names, requireNotNull(result).choicesAfter(listOf("obsolete")))
        assertEquals(
            "已读取 3 个可选模型",
            result.message(TestXmlResources.contextFor(HermesLocale.ZH_CN), HermesLocale.ZH_CN),
        )
        assertEquals(
            "Available models (3)",
            result.message(TestXmlResources.contextFor(HermesLocale.EN), HermesLocale.EN),
        )
        assertTrue(
            result
                .message(TestXmlResources.contextFor(HermesLocale.AR), HermesLocale.AR)
                .contains("النماذج المتاحة"),
        )
        assertEquals(1, reads)
        assertEquals(ServiceStatus.AVAILABLE, services.state(target).status)
    }

    @Test
    fun aReplacedRouteInvalidatesBothTypedFailuresAndUnclassifiedReplies() {
        var reads = 0
        for (index in 0..2) {
            val start = services.routeEpoch
            val result =
                runBlocking {
                    readPhoneCatalog(services, target, start) {
                        reads++
                        routes.value = routes.value.transition(wifi, changedRoute = true)
                        when (index) {
                            0 -> listOf("old-model")
                            1 -> throw CatalogFailure(ServiceIssue.AUTHENTICATION)
                            else -> error("synthetic")
                        }
                    }
                }
            assertEquals(PhoneCatalogResult.RouteChanged, result)
            assertEquals(ServiceState(), services.state(target))
            assertEquals(index + 1, reads)
            val stale =
                runBlocking {
                    readPhoneCatalog(services, target, start) {
                        reads++
                        emptyList()
                    }
                }
            assertEquals(PhoneCatalogResult.RouteChanged, stale)
            assertEquals(index + 1, reads)
        }
    }

    @Test
    fun cancellationAndRetirementIgnoreNonCancellableLateSuccessAndFailure() {
        for (fail in listOf(false, true)) {
            for (retire in listOf(false, true)) {
                val owner = ServiceAvailability(routes = routes)
                val release = CompletableDeferred<Unit>()
                runBlocking {
                    val pending =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            readPhoneCatalog(owner, target, owner.routeEpoch) {
                                withContext(NonCancellable) { release.await() }
                                if (fail) throw CatalogFailure(ServiceIssue.PERMISSION)
                                listOf("late")
                            }
                        }
                    if (retire) owner.retire() else pending.cancel()
                    release.complete(Unit)
                    pending.join()
                    if (retire) assertNull(pending.await()) else assertTrue(pending.isCancelled)
                }
                assertEquals(ServiceState(), owner.state(target))
            }
        }
    }

    @Test
    fun emptyAndAccessFailuresClearChoicesWithoutTreatingEveryNetworkErrorAsRevocation() {
        val previous = listOf("earlier")
        val empty = runBlocking { readPhoneCatalog(services, target, services.routeEpoch) { emptyList() } }
        assertTrue(requireNotNull(empty).choicesAfter(previous).isEmpty())
        assertEquals(
            "No models found. Enter a model name.",
            empty.message(TestXmlResources.contextFor(HermesLocale.EN), HermesLocale.EN),
        )
        assertEquals(ServiceStatus.PARTIAL, services.state(target).status)
        for (issue in ServiceIssue.entries) {
            val owner = ServiceAvailability(routes = routes)
            val failed =
                runBlocking {
                    readPhoneCatalog(owner, target, owner.routeEpoch) { throw CatalogFailure(issue) }
                }
            assertEquals(PhoneCatalogResult.Failed(issue), failed)
            assertEquals(issue, owner.state(target).issue)
            val denied = issue == ServiceIssue.AUTHENTICATION || issue == ServiceIssue.PERMISSION
            assertEquals(if (denied) emptyList() else previous, requireNotNull(failed).choicesAfter(previous))
            for (locale in HermesLocale.explicitLocales) {
                val message = failed.message(TestXmlResources.contextFor(locale), locale)
                assertTrue(message, message.isNotBlank())
                assertFalse(message, message.contains(previous.single()))
                if (locale != HermesLocale.ZH_CN) {
                    assertNotEquals(
                        failed.message(TestXmlResources.contextFor(HermesLocale.ZH_CN), HermesLocale.ZH_CN),
                        message,
                    )
                }
            }
        }
    }

    @Test
    fun rateLimitAndOfflineBlockAllReadsUntilExplicitRetryOnEligibleRoute() {
        var reads = 0

        fun read() =
            runBlocking {
                readPhoneCatalog(services, target, services.routeEpoch) {
                    reads++
                    if (reads == 1) throw CatalogFailure(ServiceIssue.RATE_LIMITED, 61_000L)
                    listOf("ok")
                }
            }
        assertEquals(PhoneCatalogResult.Failed(ServiceIssue.RATE_LIMITED), read())
        assertEquals(61_010L, services.state(target).retryAtMs)
        assertNull(read())
        routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), changedRoute = true)
        routes.value = routes.value.transition(wifi, changedRoute = true)
        elapsed = 61_009L
        assertNull(read())
        routes.value = routes.value.transition(NetworkEnvironment(RouteKind.NONE), changedRoute = true)
        elapsed++
        assertNull(read())
        routes.value = routes.value.transition(wifi, changedRoute = true)
        assertEquals(1, reads)
        assertEquals(PhoneCatalogResult.Loaded(listOf("ok")), read())
        assertEquals(2, reads)
    }

    @Test
    fun editingTheTitleOrModelKeepsTheCatalogButReplacingTheProviderDoesNot() {
        val item = SavedService("id", "Label", PhoneProtocol.OLLAMA, "custom", true)
        val saved = ProviderSummary("fixture", listOf(item))
        val displayed = PhoneSetupForm().pickSaved(item)
        assertTrue(
            displayed
                .editModel("other")
                .editLabel("Renamed")
                .toggleDetails()
                .matchesCatalog(displayed, item, saved),
        )
        assertFalse(displayed.copy(active = "other").matchesCatalog(displayed, item, saved))
        assertFalse(displayed.copy(base = "https://other.invalid/v1").matchesCatalog(displayed, item, saved))
        assertFalse(displayed.editMode(Provider.API_MODE_CODEX_RESPONSES).matchesCatalog(displayed, item, saved))
        val replacement = SavedService("id", "Label", PhoneProtocol.OLLAMA, "custom", true)
        assertFalse(displayed.matchesCatalog(displayed, item, ProviderSummary("fixture", listOf(replacement))))
        assertFalse(displayed.matchesCatalog(displayed, item, null))
        val template = PhoneSetupForm().pickTemplate()
        assertTrue(template.matchesCatalog(template, null, saved))
    }

    @Test
    fun staleFormCannotStartAReadOrApplyAnOldResultToAnUpdatedConfiguration() {
        var calls = 0
        val baseline = services.state(target)
        for (mode in 0..2) {
            var current = mode > 0
            val answer =
                runBlocking {
                    readPhoneCatalog(services, target, services.routeEpoch, isCurrent = { current }) {
                        calls++
                        current = false
                        if (mode == 2) throw CatalogFailure(ServiceIssue.AUTHENTICATION)
                        listOf("previous")
                    }
                }
            assertNull(answer)
            assertEquals(baseline, services.state(target))
        }
        assertEquals(2, calls)
    }

    @Test
    fun aNewerObservationOrAnExplicitForgetDiscardsBothOldNamesAndOldFailures() {
        for (forget in listOf(false, true)) {
            for (failing in listOf(false, true)) {
                val owner = ServiceAvailability(routes = routes)
                val late =
                    runBlocking {
                        readPhoneCatalog(owner, target, owner.routeEpoch) {
                            if (forget) owner.forget(target) else owner.begin(target).success()
                            if (failing) throw CatalogFailure(ServiceIssue.AUTHENTICATION)
                            listOf("old")
                        }
                    }
                assertNull(late)
                val expected = if (forget) ServiceStatus.UNKNOWN else ServiceStatus.AVAILABLE
                assertEquals(expected, owner.state(target).status)
                assertNull(owner.state(target).issue)
            }
        }
    }

    @Test
    fun aStaleRouteCannotPublishToAFormThatWasAlreadyReplaced() {
        val old = services.routeEpoch
        routes.value = routes.value.transition(wifi, changedRoute = true)
        val result =
            runBlocking {
                readPhoneCatalog(services, target, old, isCurrent = { false }) { error("Retired form") }
            }
        assertNull(result)
    }
}
