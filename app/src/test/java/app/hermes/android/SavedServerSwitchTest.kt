package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import kotlin.coroutines.ContinuationInterceptor

class SavedServerSwitchTest {
    private val first = DashboardServer("https://a.invalid/".toHttpUrl())
    private val second = DashboardServer("https://b.invalid/".toHttpUrl())
    private val third = DashboardServer("https://c.invalid/".toHttpUrl())

    private fun CoroutineScope.eventLoopScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + checkNotNull(coroutineContext[ContinuationInterceptor]))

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
            val scope = eventLoopScope()
            try {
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
                            DashboardSwitchOutcome(null)
                        },
                        showPhone = {},
                        onFailureHint = hints::add,
                    )
                coordinator.switchDashboard(second)
                val job =
                    scope.coroutineContext.job.children
                        .single()
                withTimeout(5_000) { job.join() }

                assertFalse(coordinator.isSwitching)
                assertNull(coordinator.pendingSwitch)
                assertNull(coordinator.serverNotice)
                assertTrue(switched.isEmpty())
                assertTrue(openedLogins.isEmpty())
                assertTrue(hints.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun lateSwitchCompletionDoesNotClearNewerPendingSwitch() =
        runBlocking {
            val scope = eventLoopScope()
            val releaseSecond = CountDownLatch(1)
            val releaseThird = CountDownLatch(1)
            try {
                val enteredSecond = CompletableDeferred<Unit>()
                val enteredThird = CompletableDeferred<Unit>()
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
                                    enteredSecond.complete(Unit)
                                    assertTrue(releaseSecond.await(5, TimeUnit.SECONDS))
                                    "user-2"
                                }
                                third -> {
                                    enteredThird.complete(Unit)
                                    assertTrue(releaseThird.await(5, TimeUnit.SECONDS))
                                    "user-3"
                                }
                                else -> null
                            }
                        },
                        openServerLogin = openedLogins::add,
                        switchTo = {
                            switched.add(it)
                            DashboardSwitchOutcome(null)
                        },
                        showPhone = {},
                        onFailureHint = {},
                    )

                coordinator.switchDashboard(second)
                val jobSecond =
                    scope.coroutineContext.job.children
                        .single()
                val requestSecond = coordinator.pendingSwitch
                assertTrue(coordinator.isSwitching)
                withTimeout(5_000) { enteredSecond.await() }

                coordinator.selectSavedServer(third.originKey)
                val jobThird =
                    scope.coroutineContext.job.children
                        .single { it !== jobSecond }
                val requestThird = coordinator.pendingSwitch
                assertNotSame(requestSecond, requestThird)
                withTimeout(5_000) { enteredThird.await() }

                releaseSecond.countDown()
                withTimeout(5_000) { jobSecond.join() }

                assertTrue(coordinator.isSwitching)
                assertSame(requestThird, coordinator.pendingSwitch)
                assertTrue(switched.isEmpty())
                assertTrue(openedLogins.isEmpty())

                releaseThird.countDown()
                withTimeout(5_000) { jobThird.join() }

                assertFalse(coordinator.isSwitching)
                assertNull(coordinator.pendingSwitch)
                assertEquals(listOf(third), switched)
            } finally {
                releaseSecond.countDown()
                releaseThird.countDown()
                scope.cancel()
            }
        }

    @Test
    fun cancellationMidSwitchReleasesPendingSwitchWithoutSideEffects() =
        runBlocking {
            val scope = eventLoopScope()
            val releaseRead = CountDownLatch(1)
            try {
                val enteredRead = CompletableDeferred<Unit>()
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
                            enteredRead.complete(Unit)
                            releaseRead.await(5, TimeUnit.SECONDS)
                            "user-2"
                        },
                        openServerLogin = openedLogins::add,
                        switchTo = {
                            switched.add(it)
                            DashboardSwitchOutcome(null)
                        },
                        showPhone = {},
                        onFailureHint = {},
                    )

                coordinator.switchDashboard(second)
                val job =
                    scope.coroutineContext.job.children
                        .single()
                assertTrue(coordinator.isSwitching)
                withTimeout(5_000) { enteredRead.await() }

                job.cancel()
                releaseRead.countDown()
                withTimeout(5_000) { job.cancelAndJoin() }

                assertFalse(coordinator.isSwitching)
                assertNull(coordinator.pendingSwitch)
                assertNull(coordinator.serverNotice)
                assertTrue(switched.isEmpty())
                assertTrue(openedLogins.isEmpty())
            } finally {
                releaseRead.countDown()
                scope.cancel()
            }
        }

    @Test
    fun unsignedServerClearsPendingAndNoticeThenOpensServerLogin() =
        runBlocking {
            val scope = eventLoopScope()
            try {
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
                            DashboardSwitchOutcome(null)
                        },
                        showPhone = {},
                        onFailureHint = {},
                    )
                coordinator.serverNotice = "stale error"
                coordinator.switchDashboard(second)
                val job =
                    scope.coroutineContext.job.children
                        .single()
                withTimeout(5_000) { job.join() }

                assertFalse(coordinator.isSwitching)
                assertNull(coordinator.pendingSwitch)
                assertNull(coordinator.serverNotice)
                assertEquals(listOf(second.originKey), openedLogins)
                assertTrue(switched.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun switchFailureSetsNoticeAndHintOnlyWhenAuthGenerationUnchanged() =
        runBlocking {
            val scope = eventLoopScope()
            try {
                val logged = AtomicReference(true)
                val generation = AtomicInteger(2)
                val hints = mutableListOf<String>()
                val firstEntered = CompletableDeferred<Unit>()
                val firstGate = CompletableDeferred<DashboardSwitchOutcome>()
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
                        switchTo = {
                            firstEntered.complete(Unit)
                            firstGate.await()
                        },
                        showPhone = {},
                        onFailureHint = hints::add,
                    )

                coordinator.switchDashboard(second)
                val firstJob =
                    scope.coroutineContext.job.children
                        .single()
                withTimeout(5_000) { firstEntered.await() }
                firstGate.complete(DashboardSwitchOutcome("switch failed"))
                withTimeout(5_000) { firstJob.join() }

                assertFalse(coordinator.isSwitching)
                assertEquals("switch failed", coordinator.serverNotice)
                assertEquals(listOf("switch failed"), hints)

                coordinator.serverNotice = null
                hints.clear()
                val secondEntered = CompletableDeferred<Unit>()
                val secondGate = CompletableDeferred<DashboardSwitchOutcome>()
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
                            secondEntered.complete(Unit)
                            secondGate.await()
                        },
                        showPhone = {},
                        onFailureHint = hints::add,
                    )

                staleCoordinator.switchDashboard(second)
                val secondJob =
                    scope.coroutineContext.job.children
                        .single()
                withTimeout(5_000) { secondEntered.await() }
                generation.incrementAndGet()
                secondGate.complete(DashboardSwitchOutcome("late failure"))
                withTimeout(5_000) { secondJob.join() }

                assertFalse(staleCoordinator.isSwitching)
                assertNull(staleCoordinator.serverNotice)
                assertTrue(hints.isEmpty())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun staleSwitchFailureAfterCredentialRevisionTargetRemovalOrAccountChangePreservesNewerNotice() =
        runBlocking {
            val cases =
                listOf(
                    "credentialRevision",
                    "targetRemoved",
                    "accountChanged",
                    "successResult",
                )
            for (case in cases) {
                val scope = eventLoopScope()
                try {
                    val revision = AtomicInteger(1)
                    val servers = AtomicReference(listOf(first, second))
                    val accountCurrent = AtomicReference(true)
                    val hints = mutableListOf<String>()
                    val entered = CompletableDeferred<Unit>()
                    val gate = CompletableDeferred<String?>()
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
                            servers = servers::get,
                            isAccountCurrent = accountCurrent::get,
                            savedServerCredentialUserId = { "user-2" },
                            openServerLogin = {},
                            switchTo = {
                                entered.complete(Unit)
                                DashboardSwitchOutcome(gate.await())
                            },
                            showPhone = {},
                            onFailureHint = hints::add,
                        )

                    coordinator.switchDashboard(second)
                    val job =
                        scope.coroutineContext.job.children
                            .single()
                    withTimeout(5_000) { entered.await() }

                    coordinator.serverNotice = "newer notice"
                    when (case) {
                        "credentialRevision" -> {
                            revision.incrementAndGet()
                            gate.complete("stale rev failure")
                        }
                        "targetRemoved" -> {
                            servers.set(listOf(first))
                            gate.complete("stale removed failure")
                        }
                        "accountChanged" -> {
                            accountCurrent.set(false)
                            gate.complete("stale account failure")
                        }
                        "successResult" -> gate.complete(null)
                    }
                    withTimeout(5_000) { job.join() }

                    assertFalse(case, coordinator.isSwitching)
                    assertNull(case, coordinator.pendingSwitch)
                    assertEquals(case, "newer notice", coordinator.serverNotice)
                    assertTrue(case, hints.isEmpty())
                } finally {
                    scope.cancel()
                }
            }
        }

    @Test
    fun switchOutcome401OwnClearShowsNoticeOnlyWhenBeforeAndAfterRevisionMatch() =
        runBlocking {
            data class Case(
                val name: String,
                val externalBefore: Int,
                val externalAfter: Int,
                val ownClear: Boolean,
                val errorText: String,
                val expectShown: Boolean,
            )
            val cases =
                listOf(
                    Case("ownClearSuccess", 0, 0, true, "目标站登录已失效，请重新登录。", true),
                    Case("ownClearFailure", 0, 0, true, "目标站登录已失效，暂时无法清除本机凭据。", true),
                    Case("externalBeforeOwnClear", 1, 0, true, "目标站登录已失效，请重新登录。", false),
                    Case("externalAfterOwnClear", 0, 1, true, "目标站登录已失效，请重新登录。", false),
                    Case("non401ExternalIncrement", 0, 1, false, "暂时无法验证目标服务器，已保留当前会话。", false),
                )
            for (case in cases) {
                val scope = eventLoopScope()
                try {
                    val revision = AtomicInteger(5)
                    val hints = mutableListOf<String>()
                    val entered = CompletableDeferred<Unit>()
                    val gate = CompletableDeferred<DashboardSwitchOutcome>()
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
                            savedServerCredentialUserId = { "user-2" },
                            openServerLogin = {},
                            switchTo = {
                                entered.complete(Unit)
                                gate.await()
                            },
                            showPhone = {},
                            onFailureHint = hints::add,
                        )
                    coordinator.switchDashboard(second)
                    val job =
                        scope.coroutineContext.job.children
                            .single()
                    withTimeout(5_000) { entered.await() }
                    // Inject newer notice AFTER switchDashboard cleared serverNotice at launch.
                    coordinator.serverNotice = "newer notice"
                    val outcome =
                        if (case.ownClear) {
                            revision.addAndGet(case.externalBefore)
                            val before = revision.get()
                            val after = revision.incrementAndGet()
                            revision.addAndGet(case.externalAfter)
                            DashboardSwitchOutcome(
                                error = case.errorText,
                                credentialRevisionBeforeOwnClear = before,
                                credentialRevisionAfterOwnClear = after,
                            )
                        } else {
                            revision.addAndGet(case.externalAfter)
                            DashboardSwitchOutcome(error = case.errorText)
                        }
                    gate.complete(outcome)
                    withTimeout(5_000) { job.join() }

                    assertFalse(case.name, coordinator.isSwitching)
                    if (case.expectShown) {
                        assertEquals(case.name, case.errorText, coordinator.serverNotice)
                        assertEquals(case.name, listOf(case.errorText), hints)
                    } else {
                        assertEquals(case.name, "newer notice", coordinator.serverNotice)
                        assertTrue(case.name, hints.isEmpty())
                    }
                } finally {
                    scope.cancel()
                }
            }
        }
}
