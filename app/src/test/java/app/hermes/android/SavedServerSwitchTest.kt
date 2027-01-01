package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SavedServerSwitchTest {
    private val first = DashboardServer("https://a.invalid/".toHttpUrl())
    private val second = DashboardServer("https://b.invalid/".toHttpUrl())
    private val third = DashboardServer("https://c.invalid/".toHttpUrl())

    @Test
    fun loginCompletionUsesNewCredentialsBeforeTheListRecomposes() =
        runBlocking {
            val caller = Thread.currentThread()
            val saved = mutableMapOf(first to "first")
            val displayed = saved.keys.toSet()
            val request =
                SavedServerSwitch(second) { site ->
                    assertNotSame(caller, Thread.currentThread())
                    assertEquals(second, site)
                    saved[site]
                }
            saved[second] = "second"
            assertFalse(second in displayed)
            assertEquals(true, request.signedInIfCurrent { true })
        }

    @Test
    fun signOutIsRespectedEvenWhileTheListStillShowsAnAccount() =
        runBlocking {
            val saved = mutableMapOf(first to "first", second to "second")
            val displayed = saved.keys.toSet()
            val request = SavedServerSwitch(second, saved::get)
            saved.remove(second)
            assertTrue(second in displayed)
            assertEquals(false, request.signedInIfCurrent { true })
        }

    @Test
    fun replacingTheSameSelectionOrRevokingAccessDiscardsLateResults() =
        runBlocking {
            val pending = AtomicReference<SavedServerSwitch>()
            val replacement = SavedServerSwitch(second) { "new" }
            val original =
                SavedServerSwitch(second) {
                    pending.set(replacement)
                    "old"
                }
            pending.set(original)
            assertNull(original.signedInIfCurrent { pending.get() === original })
            assertEquals(true, replacement.signedInIfCurrent { pending.get() === replacement })

            val revision = AtomicInteger()
            val revoked =
                SavedServerSwitch(second) {
                    revision.incrementAndGet()
                    "old"
                }
            assertNull(revoked.signedInIfCurrent { revision.get() == 0 })
            val abandoned = SavedServerSwitch(second) { error("Must not read an abandoned selection") }
            assertNull(abandoned.signedInIfCurrent { false })
        }

    @Test
    fun credentialRevisionChangeMidSwitchReleasesPendingSwitchAndSkipsSideEffects() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val revision = AtomicInteger(0)
            val switched = mutableListOf<DashboardServer>()
            val openedLogins = mutableListOf<String>()
            val hints = mutableListOf<String>()
            val coordinator =
                RootAccountSwitchCoordinator(
                    scope = scope,
                    currentOrigin = first.origin,
                    phoneOrigin = phoneOrigin,
                    isLogged = { true },
                    authGeneration = { 1 },
                    credentialRevision = revision::get,
                    selectedServer = { first },
                    switchingServer = { null },
                    servers = { listOf(first, second) },
                    isAccountCurrent = { true },
                    savedServerCredentialUserId = {
                        revision.incrementAndGet()
                        "user-2"
                    },
                    openServerLogin = openedLogins::add,
                    switchTo = {
                        switched.add(it)
                        null
                    },
                    showPhone = {},
                    onFailureHint = hints::add,
                )
            coordinator.switchDashboard(second)
            val job =
                scope.coroutineContext.job.children
                    .single()
            job.join()

            assertFalse(coordinator.isSwitching)
            assertNull(coordinator.pendingSwitch)
            assertNull(coordinator.serverNotice)
            assertTrue(switched.isEmpty())
            assertTrue(openedLogins.isEmpty())
            assertTrue(hints.isEmpty())
        }

    @Test
    fun lateSwitchCompletionDoesNotClearNewerPendingSwitch() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val enteredSecond = CountDownLatch(1)
            val enteredThird = CountDownLatch(1)
            val releaseSecond = CountDownLatch(1)
            val releaseThird = CountDownLatch(1)
            val switched = mutableListOf<DashboardServer>()
            val openedLogins = mutableListOf<String>()
            val coordinator =
                RootAccountSwitchCoordinator(
                    scope = scope,
                    currentOrigin = first.origin,
                    phoneOrigin = phoneOrigin,
                    isLogged = { true },
                    authGeneration = { 1 },
                    credentialRevision = { 0 },
                    selectedServer = { first },
                    switchingServer = { null },
                    servers = { listOf(first, second, third) },
                    isAccountCurrent = { true },
                    savedServerCredentialUserId = { server ->
                        when (server) {
                            second -> {
                                enteredSecond.countDown()
                                assertTrue(releaseSecond.await(5, TimeUnit.SECONDS))
                                "user-2"
                            }
                            third -> {
                                enteredThird.countDown()
                                assertTrue(releaseThird.await(5, TimeUnit.SECONDS))
                                "user-3"
                            }
                            else -> null
                        }
                    },
                    openServerLogin = openedLogins::add,
                    switchTo = {
                        switched.add(it)
                        null
                    },
                    showPhone = {},
                    onFailureHint = {},
                )

            coordinator.switchDashboard(second)
            val jobSecond =
                scope.coroutineContext.job.children
                    .single()
            assertTrue(enteredSecond.await(5, TimeUnit.SECONDS))
            val requestSecond = coordinator.pendingSwitch
            assertTrue(coordinator.isSwitching)

            coordinator.selectSavedServer(third.originKey)
            val jobThird =
                scope.coroutineContext.job.children
                    .single { it !== jobSecond }
            assertTrue(enteredThird.await(5, TimeUnit.SECONDS))
            val requestThird = coordinator.pendingSwitch
            assertNotSame(requestSecond, requestThird)

            releaseSecond.countDown()
            jobSecond.join()

            assertTrue(coordinator.isSwitching)
            assertSame(requestThird, coordinator.pendingSwitch)
            assertTrue(switched.isEmpty())
            assertTrue(openedLogins.isEmpty())

            releaseThird.countDown()
            jobThird.join()

            assertFalse(coordinator.isSwitching)
            assertNull(coordinator.pendingSwitch)
            assertEquals(listOf(third), switched)
        }

    @Test
    fun cancellationMidSwitchReleasesPendingSwitchWithoutSideEffects() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val enteredRead = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val switched = mutableListOf<DashboardServer>()
            val openedLogins = mutableListOf<String>()
            val coordinator =
                RootAccountSwitchCoordinator(
                    scope = scope,
                    currentOrigin = first.origin,
                    phoneOrigin = phoneOrigin,
                    isLogged = { true },
                    authGeneration = { 1 },
                    credentialRevision = { 0 },
                    selectedServer = { first },
                    switchingServer = { null },
                    servers = { listOf(first, second) },
                    isAccountCurrent = { true },
                    savedServerCredentialUserId = {
                        enteredRead.countDown()
                        releaseRead.await(5, TimeUnit.SECONDS)
                        "user-2"
                    },
                    openServerLogin = openedLogins::add,
                    switchTo = {
                        switched.add(it)
                        null
                    },
                    showPhone = {},
                    onFailureHint = {},
                )

            coordinator.switchDashboard(second)
            val job =
                scope.coroutineContext.job.children
                    .single()
            assertTrue(enteredRead.await(5, TimeUnit.SECONDS))
            assertTrue(coordinator.isSwitching)

            job.cancel()
            releaseRead.countDown()
            job.cancelAndJoin()

            assertFalse(coordinator.isSwitching)
            assertNull(coordinator.pendingSwitch)
            assertNull(coordinator.serverNotice)
            assertTrue(switched.isEmpty())
            assertTrue(openedLogins.isEmpty())
        }

    @Test
    fun unsignedServerClearsPendingAndNoticeThenOpensServerLogin() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val openedLogins = mutableListOf<String>()
            val switched = mutableListOf<DashboardServer>()
            val coordinator =
                RootAccountSwitchCoordinator(
                    scope = scope,
                    currentOrigin = first.origin,
                    phoneOrigin = phoneOrigin,
                    isLogged = { true },
                    authGeneration = { 1 },
                    credentialRevision = { 0 },
                    selectedServer = { first },
                    switchingServer = { null },
                    servers = { listOf(first, second) },
                    isAccountCurrent = { true },
                    savedServerCredentialUserId = { null },
                    openServerLogin = openedLogins::add,
                    switchTo = {
                        switched.add(it)
                        null
                    },
                    showPhone = {},
                    onFailureHint = {},
                )
            coordinator.serverNotice = "stale error"
            coordinator.switchDashboard(second)
            scope.coroutineContext.job.children
                .single()
                .join()

            assertFalse(coordinator.isSwitching)
            assertNull(coordinator.pendingSwitch)
            assertNull(coordinator.serverNotice)
            assertEquals(listOf(second.originKey), openedLogins)
            assertTrue(switched.isEmpty())
        }

    @Test
    fun switchFailureSetsNoticeAndHintOnlyWhenAuthGenerationUnchanged() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val logged = AtomicReference(true)
            val generation = AtomicInteger(2)
            val hints = mutableListOf<String>()
            val switchGate = CompletableDeferred<String?>()
            val coordinator =
                RootAccountSwitchCoordinator(
                    scope = scope,
                    currentOrigin = first.origin,
                    phoneOrigin = phoneOrigin,
                    isLogged = logged::get,
                    authGeneration = generation::get,
                    credentialRevision = { 0 },
                    selectedServer = { first },
                    switchingServer = { null },
                    servers = { listOf(first, second) },
                    isAccountCurrent = { true },
                    savedServerCredentialUserId = { "user-2" },
                    openServerLogin = {},
                    switchTo = { switchGate.await() },
                    showPhone = {},
                    onFailureHint = hints::add,
                )

            coordinator.switchDashboard(second)
            val firstJob =
                scope.coroutineContext.job.children
                    .single()
            switchGate.complete("switch failed")
            firstJob.join()

            assertFalse(coordinator.isSwitching)
            assertEquals("switch failed", coordinator.serverNotice)
            assertEquals(listOf("switch failed"), hints)

            coordinator.serverNotice = null
            hints.clear()
            val secondGate = CompletableDeferred<String?>()
            val staleCoordinator =
                RootAccountSwitchCoordinator(
                    scope = scope,
                    currentOrigin = first.origin,
                    phoneOrigin = phoneOrigin,
                    isLogged = logged::get,
                    authGeneration = generation::get,
                    credentialRevision = { 0 },
                    selectedServer = { first },
                    switchingServer = { null },
                    servers = { listOf(first, second) },
                    isAccountCurrent = { true },
                    savedServerCredentialUserId = { "user-2" },
                    openServerLogin = {},
                    switchTo = {
                        generation.incrementAndGet()
                        secondGate.await()
                    },
                    showPhone = {},
                    onFailureHint = hints::add,
                )

            staleCoordinator.switchDashboard(second)
            val secondJob =
                scope.coroutineContext.job.children
                    .single { it !== firstJob }
            secondGate.complete("late failure")
            secondJob.join()

            assertFalse(staleCoordinator.isSwitching)
            assertNull(staleCoordinator.serverNotice)
            assertTrue(hints.isEmpty())
        }
}
