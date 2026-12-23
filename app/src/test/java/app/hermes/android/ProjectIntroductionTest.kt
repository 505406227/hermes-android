package app.hermes.android

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectIntroductionTest {
    @Test
    fun unsupportedHeadKeepsTheListingUnknownAndDoesNotPoisonWebNavigation() {
        val services = ServiceAvailability(routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI)))
        try {
            val target = OfficialHermesPlay.target

            fun response(code: Int) =
                Response
                    .Builder()
                    .request(OfficialHermesPlay.request())
                    .message("test")
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .build()
            for (code in listOf(405, 501)) {
                OfficialHermesPlay.record(response(code), services.begin(target))
                assertEquals(ServiceStatus.UNKNOWN, services.state(target).status)
                assertTrue(services.shouldCheck(target, manual = true))
            }
            OfficialHermesPlay.record(response(429), services.begin(target))
            assertEquals(ServiceIssue.RATE_LIMITED, services.state(target).issue)
            assertFalse(services.shouldCheck(target, manual = true))
            assertFalse(OfficialHermesPlay.allowed(NetworkEnvironment(RouteKind.WIFI, blocked = true), manual = true))
        } finally {
            services.retire()
        }
    }

    @Test
    fun retryHasOneReaderNoQueuedDuplicatesAndNoReplayAfterCancellation() =
        runTest {
            val starts = mutableListOf<Boolean>()
            val cancelled = mutableListOf<Boolean>()
            val reads =
                OfficialPlayReads { manual ->
                    starts += manual
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled += manual
                    }
                }
            reads.retry()
            val first = launch { reads.observe() }
            testScheduler.runCurrent()
            assertEquals(listOf(false), starts)
            reads.retry()
            reads.retry()
            testScheduler.runCurrent()
            assertTrue(reads.checking)
            assertEquals(listOf(false, true), starts)
            first.cancelAndJoin()
            assertEquals(listOf(false, true), cancelled.sorted())
            assertFalse(reads.checking)
            reads.retry()
            val second = launch { reads.observe() }
            testScheduler.runCurrent()
            assertEquals(listOf(false, true, false), starts)
            second.cancelAndJoin()
        }

    @Test
    fun leavingForPlayOrReadingAboutNeverCompletesSetup() {
        val prefs = SectionGhFakeSharedPreferences()
        val first = ProjectIntroduction(prefs, upgraded = false)
        assertTrue(first.pending)
        assertTrue(prefs.all.isEmpty())
        val returning = ProjectIntroduction(prefs, upgraded = false)
        assertTrue(returning.pending)
        returning.finish()
        returning.finish()
        assertFalse(returning.pending)
        assertEquals(mapOf("continued" to true), prefs.all)
        assertFalse(ProjectIntroduction(prefs, upgraded = false).pending)
        assertFalse(ProjectIntroduction(prefs, upgraded = true).pending)
    }

    @Test
    fun installationPredatingThisScreenDoesNotGetAnUpgradeInterstitial() {
        val prefs = SectionGhFakeSharedPreferences()
        assertFalse(ProjectIntroduction(prefs, upgraded = true).pending)
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun upstreamApplicationAndThisClientRemainSeparatePublicDestinations() {
        assertEquals("Hermes Agent", OfficialHermesPlay.TITLE)
        assertEquals("Nous Research Inc.", OfficialHermesPlay.DEVELOPER)
        assertEquals("https://play.google.com/store/apps/details?id=ai.nousresearch.hermes.mobile", OfficialHermesPlay.URL)
        assertEquals(OfficialHermesPlay.target, projectLinkTarget(OfficialHermesPlay.URL))
        val client = "https://github.com/505406227/hermes-android"
        val upstream = projectLinkTarget("https://github.com/NousResearch/hermes-agent")
        val repo = projectLinkTarget(client)
        val issues = projectLinkTarget("$client/issues")
        val latest = projectLinkTarget("$client/releases/latest")
        val nous = projectLinkTarget("https://nousresearch.com/")
        val ml = projectLinkTarget("https://developers.google.com/ml-kit/terms")
        val firefox = projectLinkTarget("https://archive.mozilla.org/pub/firefox/releases/162.0.2/source/")
        val targets = listOf(upstream, repo, issues, latest, nous, ml, firefox, OfficialHermesPlay.target)
        assertEquals(targets.size, targets.distinct().size)
        assertEquals(ServiceId.LINK_GITHUB_COM, repo.service)
        assertEquals(ServiceId.LINK_NOUSRESEARCH_COM, nous.service)
        assertNotEquals(OfficialHermesPlay.target, projectLinkTarget("https://play.google.com/store/apps/details?id=another"))
        assertTrue(targets.all { it.path == ServicePath.PHONE && it.action == ServiceAction.OPEN })
        val routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI))
        val services = ServiceAvailability(routes = routes)
        try {
            services.begin(issues).failure(ServiceIssue.TIMEOUT)
            services.begin(OfficialHermesPlay.target).failure(ServiceIssue.DNS)
            assertEquals(ServiceIssue.TIMEOUT, services.state(issues).issue)
            assertEquals(ServiceIssue.DNS, services.state(OfficialHermesPlay.target).issue)
            for (other in targets - issues - OfficialHermesPlay.target) {
                assertEquals(ServiceStatus.UNKNOWN, services.state(other).status)
            }
            routes.value = NetworkEnvironment(kind = RouteKind.NONE, epoch = 1)
            assertTrue(targets.all { services.state(it).issue == ServiceIssue.OFFLINE })
            routes.value = NetworkEnvironment(kind = RouteKind.MOBILE, epoch = 2)
            assertTrue(targets.all { services.state(it).status == ServiceStatus.UNKNOWN })
        } finally {
            services.retire()
        }
    }
}
