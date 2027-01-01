package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServerDiscoveryReadsTest {
    private val server = DashboardServer("https://one.invalid/".toHttpUrl())
    private val other = DashboardServer("https://two.invalid/".toHttpUrl())
    private val password = DashboardAuthProviderOption("password", "Password", true)
    private val machine = CloudMachineItem("vm", "测试", "active", false, null, false)
    private var now = 100L
    private var auth = 1
    private var generation = 10L

    private fun CoroutineScope.fixture(
        health: suspend (DashboardServer) -> ServerHealthSnapshot = { throw AssertionError("unexpected health request") },
        cloud: suspend (Boolean, () -> Unit) -> CloudMachinesSnapshot = { _, _ -> throw AssertionError("unexpected cloud request") },
        services: (() -> ServiceAvailability)? = null,
    ) = ServerDiscoveryReads(
        this,
        server.originKey,
        { auth == it },
        { generation },
        health,
        cloud,
        { now },
        services,
        { TestXmlResources.resourcesFor(HermesLocale.ZH_CN) },
    )

    @Test fun aReopenedOriginRechecksItsVersionAndRejectsTheOlderReply() =
        runTest {
            var calls = 0
            val release = CompletableDeferred<Unit>()
            val cache =
                fixture(health = {
                    val version =
                        when (++calls) {
                            1 -> {
                                withContext(NonCancellable) { release.await() }
                                "1.0.8"
                            }
                            2 -> "1.0.0"
                            else -> "1.0.8"
                        }
                    ServerHealthSnapshot(it.originKey, ServerHealthState.HEALTHY, version = version)
                })
            cache.health(listOf(server), auth, false)
            runCurrent()
            cache.reconnect(server, auth)
            assertEquals(ServerHealthState.CHECKING, cache.health.getValue(server.originKey).state)
            runCurrent()
            release.complete(Unit)
            runCurrent()
            val old = HermesFeatures.parse(cache.health.getValue(server.originKey).version)
            assertFalse(old.mediaInput || old.structuredReply || old.goalEdit)
            cache.reconnect(server, auth)
            runCurrent()
            val upgraded = HermesFeatures.parse(cache.health.getValue(server.originKey).version)
            assertTrue(upgraded.mediaInput && upgraded.structuredReply && upgraded.goalEdit)
            assertEquals(3, calls)
        }

    @Test fun healthReadsCoalescePerOriginAndLeaveUsableResultsVisibleOnFailure() =
        runTest {
            val reads = mutableListOf<String>()
            val first = CompletableDeferred<Unit>()
            var status = 200
            val cache =
                fixture(health = {
                    reads += it.originKey
                    if (it == server) first.await()
                    if (status != 200) throw ApiException("server", status)
                    ServerHealthSnapshot(it.originKey, ServerHealthState.HEALTHY, latencyMs = 7)
                })
            cache.health(listOf(server, other, server), auth, false)
            cache.health(listOf(server), auth, true)
            runCurrent()
            assertEquals(listOf(server.originKey, other.originKey), reads)
            assertEquals(ServerHealthState.HEALTHY, cache.health[other.originKey]?.state)
            first.complete(Unit)
            runCurrent()
            val stable = requireNotNull(cache.health[server.originKey])
            now += 59_999
            cache.health(listOf(server), auth, false)
            runCurrent()
            assertEquals(2, reads.size)
            now++
            status = 503
            cache.health(listOf(server), auth, false)
            assertSame(stable, cache.health[server.originKey])
            assertTrue(cache.healthChecks.getValue(server.originKey).checking)
            runCurrent()
            assertEquals(ServiceIssue.SERVER, cache.healthChecks.getValue(server.originKey).issue)
            assertFalse(cache.healthChecks.getValue(server.originKey).checking)
            assertEquals(3, reads.size)
            assertSame(stable, cache.health[server.originKey])
            status = 404
            cache.health(listOf(server), auth, true)
            runCurrent()
            assertNull(cache.health[server.originKey])
            assertNotNull(cache.health[other.originKey])
        }

    @Test fun loginMethodsStayVisibleThroughTransientErrorsAndDisappearOnDenial() =
        runTest {
            val cache = fixture()
            var reads = 0
            var status = 200

            fun check(force: Boolean = false) =
                cache.login(other, auth, force, { true }) {
                    reads++
                    if (status != 200) throw NativeSignInException("private response", status)
                    listOf(password)
                }
            check()
            check(true)
            runCurrent()
            check()
            runCurrent()
            assertEquals(1, reads)
            status = 500
            check(true)
            assertEquals(listOf(password), cache.providers[other.originKey])
            assertTrue(cache.loginChecks.getValue(other.originKey).checking)
            runCurrent()
            assertEquals(ServiceIssue.SERVER, cache.loginChecks.getValue(other.originKey).issue)
            assertFalse(cache.loginChecks.getValue(other.originKey).checking)
            assertEquals(listOf(password), cache.providers[other.originKey])
            assertTrue(cache.loginErrors.isEmpty())
            status = 403
            check(true)
            runCurrent()
            assertEquals(emptyList<DashboardAuthProviderOption>(), cache.providers[other.originKey])
            assertFalse(requireNotNull(cache.loginErrors[other.originKey]).contains("private"))
            assertEquals(ServiceIssue.PERMISSION, cache.loginChecks.getValue(other.originKey).issue)
            cache.forget(other.originKey)
            assertNull(cache.loginChecks[other.originKey])
            assertNull(cache.providers[other.originKey])
            assertTrue(cache.loginErrors.isEmpty())
        }

    @Test fun removingThenReaddingAnOriginRejectsTheOldReplyEvenIfItIgnoresCancellation() =
        runTest {
            val cache = fixture()
            val release = CompletableDeferred<Unit>()
            cache.login(other, auth, false, { true }) {
                withContext(NonCancellable) { release.await() }
                listOf(password)
            }
            runCurrent()
            cache.forget(other.originKey)
            val newer = listOf(password.copy(name = "next"))
            cache.login(other, auth, false, { true }) { newer }
            runCurrent()
            release.complete(Unit)
            runCurrent()
            assertEquals(newer, cache.providers[other.originKey])
            cache.clear()
            assertTrue(cache.providers.isEmpty())
        }

    private val rows = CloudMachinesSnapshot(supported = true, machines = listOf(machine))
    private val agent = CloudAgentItem("vm", "测试", "active", null)
    private val agents = CloudAgentsSnapshot(supported = true, agents = listOf(agent))

    @Test fun cloudPageTracksBothCompletionOrdersAndKeepsTheLastAuthorizedRows() =
        runTest {
            val machines = CompletableDeferred<Unit>()
            val instances = CompletableDeferred<Unit>()
            var fail = false
            val cache =
                fixture(cloud = { _, guard ->
                    guard()
                    machines.await()
                    if (fail) throw ApiException("timeout", 504)
                    rows
                })
            val page =
                cache.CloudPage(auth, { true }, {}) { guard ->
                    guard()
                    if (fail) {
                        instances.await()
                        throw ApiException("timeout", 504)
                    }
                    agents
                }
            page.refresh(true)
            runCurrent()
            assertTrue(page.loading && page.canStop)
            assertEquals(agents, page.instances)
            machines.complete(Unit)
            runCurrent()
            assertFalse(page.loading)
            assertSame(cache.cloud, page.machines)
            fail = true
            page.refresh(true)
            runCurrent()
            assertFalse(page.machines.loading)
            assertTrue(page.loading && page.canStop)
            assertEquals(listOf(machine), page.machines.machines)
            assertEquals(agents, page.instances)
            instances.complete(Unit)
            runCurrent()
            assertFalse(page.loading || page.canStop)
            assertNotNull(page.instances.error)
            assertNotNull(page.machines.error)
            assertEquals(listOf(agent), page.instances.agents)
        }

    @Test fun stoppingCloudRefreshRetiresBothJobsBeforeAReplacementCanPublish() =
        runTest {
            val late = CompletableDeferred<Unit>()
            var old = true
            val cache =
                fixture(cloud = { _, _ ->
                    if (old) {
                        withContext(NonCancellable) { late.await() }
                        CloudMachinesSnapshot()
                    } else {
                        rows
                    }
                })
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    if (old) {
                        withContext(NonCancellable) { late.await() }
                        CloudAgentsSnapshot()
                    } else {
                        agents
                    }
                }
            page.refresh(true)
            runCurrent()
            page.stop()
            assertTrue(page.stopped)
            assertFalse(page.loading || page.canStop)
            old = false
            page.refresh(true)
            runCurrent()
            late.complete(Unit)
            runCurrent()
            assertEquals(rows, page.machines)
            assertEquals(agents, page.instances)
            assertFalse(page.stopped)
        }

    @Test fun cloudPageDoesNotCancelAnExistingMachineReadOrLeakItToANewLogin() =
        runTest {
            val done = CompletableDeferred<Unit>()
            val cache =
                fixture(cloud = { _, _ ->
                    done.await()
                    rows
                })
            cache.cloud(false, auth, false) {}
            val page = cache.CloudPage(auth, { true }, {}) { agents }
            page.refresh(true)
            runCurrent()
            assertTrue(page.loading)
            assertFalse(page.canStop)
            page.close()
            done.complete(Unit)
            runCurrent()
            assertEquals(rows, cache.cloud)
            assertTrue(page.machines.machines.isEmpty())
            val active = cache.CloudPage(auth, { true }, {}) { agents }
            assertEquals(agents, active.instances)
            generation++
            val next = cache.CloudPage(auth, { true }, {}) { CloudAgentsSnapshot() }
            for (view in listOf(active, next)) {
                assertTrue(view.machines.machines.isEmpty())
                assertTrue(view.instances.agents.isEmpty())
            }
            active.refresh(true)
            assertFalse(cache.cloud.loading)
        }

    @Test fun cloudDenialRetiresBothListsAndTheLateSibling() =
        runTest {
            for (deniedByMachines in listOf(false, true)) {
                val late = CompletableDeferred<Unit>()
                val rejected = mutableListOf<Int>()
                var reject = false
                val cache =
                    fixture(cloud = { _, _ ->
                        if (reject && deniedByMachines) throw ApiException("denied", 403)
                        if (reject) withContext(NonCancellable) { late.await() }
                        rows
                    })
                val page =
                    cache.CloudPage(auth, { true }, { rejected += it }) {
                        if (reject && !deniedByMachines) throw ApiException("denied", 401)
                        if (reject) withContext(NonCancellable) { late.await() }
                        agents
                    }
                page.refresh(true)
                runCurrent()
                reject = true
                page.refresh(true)
                runCurrent()
                late.complete(Unit)
                runCurrent()
                assertTrue(page.machines.machines.isEmpty())
                assertTrue(page.instances.agents.isEmpty())
                assertFalse(page.loading)
                assertNotNull(page.machines.error)
                assertEquals(if (deniedByMachines) emptyList() else listOf(auth), rejected)
            }
        }

    @Test fun cloudAgentTimeoutIsNotAnUnsupportedServiceAndFallbackDoesNotPost() =
        runTest {
            val calls = mutableListOf<Boolean>()
            var code = 504
            val cache =
                fixture(cloud = { post, _ ->
                    calls += post
                    rows
                })
            val page = cache.CloudPage(auth, { true }, {}) { throw ApiException("failed", code) }
            page.refresh(false)
            runCurrent()
            assertNotNull(page.instances.error)
            assertTrue(calls.isEmpty())
            code = 404
            page.refresh(false)
            runCurrent()
            assertEquals(listOf(false), calls)
            assertNull(page.instances.error)
            assertEquals(rows, page.machines)
        }

    @Test fun stoppingOneCloudReadLeavesTheSharedResultVisible() =
        runTest {
            val done = CompletableDeferred<Unit>()
            val cache =
                fixture(cloud = { _, _ ->
                    done.await()
                    throw ApiException("denied", 403)
                })
            cache.cloud(false, auth, false) {}
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    done.await()
                    agents
                }
            page.refresh(true)
            runCurrent()
            page.stop()
            assertTrue(page.loading)
            assertFalse(page.stopped || page.canStop)
            done.complete(Unit)
            runCurrent()
            assertFalse(page.loading || page.stopped)
            assertNotNull(page.machines.error)
            assertTrue(page.instances.agents.isEmpty())
        }

    @Test fun immediateMachineDenialDoesNotLaunchTheOtherCloudRead() =
        runTest {
            val scope = CoroutineScope(coroutineContext + kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler))
            val cache = scope.fixture(cloud = { _, _ -> throw ApiException("denied", 403) })
            var called = false
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    called = true
                    agents
                }
            page.refresh(true)
            runCurrent()
            assertFalse(called || page.loading)
            assertTrue(page.instances.agents.isEmpty())
            assertNotNull(page.machines.error)
        }

    @Test fun explicitCloudRefusalsAreDistinctFromUnconfirmedWrites() =
        runTest {
            val page = fixture().CloudPage(auth, { true }, {}) { agents }
            page.refresh(false)
            runCurrent()
            val denied = org.json.JSONObject().put("ok", false)
            val wake =
                page.perform(CloudOperation.Wake, "vm", null, CloudAgentActionResult::ok) {
                    projectCloudAgentAction("vm", denied)
                }
            val connect =
                page.perform(CloudOperation.Connect, "vm", null, CloudAgentConnectResult::ok) {
                    projectCloudAgentConnect("vm", denied)
                }
            for (error in listOf(wake.exceptionOrNull(), connect.exceptionOrNull())) {
                assertTrue(error is ApiException && !error.maybeAccepted && error.message.orEmpty().contains("未接受"))
            }
            var writes = 0
            val unknown =
                page
                    .perform(CloudOperation.Wake, "vm", null, CloudAgentActionResult::ok) { guard ->
                        guard()
                        writes++
                        throw ApiException("timeout", 504)
                    }.exceptionOrNull()
            assertTrue(unknown is ApiException && unknown.maybeAccepted && unknown.message.orEmpty().contains("未收到"))
            assertEquals(1, writes)
        }

    @Test fun cloudActionRequiresTheSameAccountAndSwitchBeforeSendAndAfterTheReply() =
        runTest {
            val page = fixture().CloudPage(auth, { true }, {}) { agents.copy(agents = listOf(agent.copy(accountId = "a"))) }
            page.refresh(false)
            runCurrent()
            var selected = true
            var sent = 0

            suspend fun connect(
                accountId: String,
                staleBeforeWrite: Boolean,
            ) = runCatching {
                page.perform(CloudOperation.Connect, "vm", accountId, CloudAgentConnectResult::ok, { selected }) { guard ->
                    if (staleBeforeWrite) selected = false
                    guard()
                    sent++
                    selected = false
                    CloudAgentConnectResult("vm", true, "https://one.invalid")
                }
            }.exceptionOrNull()

            assertTrue(connect("b", false) is kotlinx.coroutines.CancellationException)
            assertTrue(connect("a", true) is kotlinx.coroutines.CancellationException)
            assertEquals(0, sent)
            selected = true
            assertTrue(connect("a", false) is kotlinx.coroutines.CancellationException)
            assertEquals(1, sent)
        }

    @Test fun cloudActionRefreshSupersedesAnOlderSleepingListWithoutRepeatingThePost() =
        runTest {
            val late = CompletableDeferred<Unit>()
            var reads = 0
            val cache = fixture()
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    when (++reads) {
                        1 -> agents.copy(agents = listOf(agent.copy(asleep = true)))
                        2 -> {
                            withContext(NonCancellable) { late.await() }
                            agents.copy(agents = listOf(agent.copy(asleep = true)))
                        }
                        else -> agents
                    }
                }
            page.refresh(false)
            runCurrent()
            page.refresh(false)
            runCurrent()
            val result =
                page.perform(CloudOperation.Wake, "vm", null, CloudAgentActionResult::ok) {
                    CloudAgentActionResult("vm", true, "starting")
                }
            result.onSuccess { page.refresh(includeMachines = false, afterAction = true) }
            runCurrent()
            late.complete(Unit)
            runCurrent()
            assertEquals(3, reads)
            assertFalse(
                page.instances.agents
                    .single()
                    .asleep,
            )
            page.perform(CloudOperation.Wake, "vm", null, CloudAgentActionResult::ok) { throw ApiException("denied", 403) }
            assertTrue(page.instances.agents.isEmpty())
            assertNotNull(page.machines.error)
        }

    @Test fun actionChecksMachinesAfterAnOlderReadWithoutRepeatingOrCancellingAnotherPagesWork() =
        runTest {
            for (sharedPost in listOf(false, true, null)) {
                val borrowed = sharedPost != null
                val late = CompletableDeferred<Unit>()
                val calls = mutableListOf<Boolean>()
                var finished = false
                val sleeping = rows.copy(machines = listOf(machine.copy(asleep = true)))
                val cache =
                    fixture(cloud = { post, guard ->
                        calls += post
                        when (calls.size) {
                            1 -> sleeping
                            2 -> {
                                late.await()
                                guard()
                                finished = true
                                sleeping
                            }
                            else -> rows
                        }
                    })
                val page = cache.CloudPage(auth, { true }, {}) { throw ApiException("unsupported", 404) }
                page.refresh(false)
                runCurrent()
                now += 60_001L
                if (sharedPost != null) cache.cloud(sharedPost, auth, false) {} else page.refresh(true)
                runCurrent()
                assertEquals(sleeping.machines, page.machines.machines)
                val wake =
                    page.perform(CloudOperation.Wake, "vm", null, CloudAgentActionResult::ok) {
                        CloudAgentActionResult("vm", true, "starting")
                    }
                wake.onSuccess { page.refresh(includeMachines = false, afterAction = true) }
                runCurrent()
                if (borrowed) assertTrue(page.loading)
                late.complete(Unit)
                runCurrent()
                assertEquals(listOf(false, sharedPost ?: true, false), calls)
                assertEquals(borrowed, finished)
                assertEquals(rows, page.machines)
                assertFalse(page.loading)
            }
        }

    @Test fun temporaryAgentFailureCannotSubstituteOlderMachinesOrDropAnAcceptedAction() =
        runTest {
            val older = rows.copy(machines = listOf(machine.copy(id = "old")))
            var status = 200
            val cache = fixture(cloud = { _, _ -> older })
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    when (status) {
                        200 -> agents
                        204 -> CloudAgentsSnapshot(supported = true)
                        else -> throw ApiException("busy", status)
                    }
                }
            for (operation in CloudOperation.entries) {
                status = 200
                page.refresh(true)
                runCurrent()
                val release = CompletableDeferred<Unit>()
                val submitted =
                    async {
                        page.perform(operation, agent.id, null, { it }) { guard ->
                            guard()
                            release.await()
                            true
                        }
                    }
                runCurrent()
                status = 503
                page.refresh(false)
                runCurrent()
                assertEquals(agents.agents, hostedCloudItems(page.machines, page.instances))
                assertNotNull(page.instances.error)
                release.complete(Unit)
                assertTrue(submitted.await().getOrThrow())
            }
            status = 204
            page.refresh(false)
            runCurrent()
            assertTrue(hostedCloudItems(page.machines, page.instances).isEmpty())
        }

    @Test fun removedTargetBlocksANewSendButDoesNotEraseAReceiptAlreadyOnTheWay() =
        runTest {
            var next = agents
            val page = fixture().CloudPage(auth, { true }, {}) { next }
            page.refresh(false)
            runCurrent()
            val done = CompletableDeferred<Unit>()
            val result =
                async {
                    page.perform(CloudOperation.Connect, agent.id, null, { it }) { guard ->
                        guard()
                        done.await()
                        true
                    }
                }
            runCurrent()
            next = CloudAgentsSnapshot(supported = true)
            page.refresh(false)
            runCurrent()
            done.complete(Unit)
            assertTrue(result.await().getOrThrow())
            assertFalse(page.stillListed(agent.id, null))
        }

    @Test fun cloudActionsPreserveDeferralsAndRequireValidIdsBeforeSubmission() =
        runTest {
            val page = fixture().CloudPage(auth, { true }, {}) { agents }
            page.refresh(false)
            runCurrent()
            var sent = false
            val invalid =
                page.perform(CloudOperation.Wake, "../vm", null, { it }) {
                    sent = true
                    true
                }
            assertFalse(sent)
            val idError = invalid.exceptionOrNull()
            assertTrue(idError is ApiException && !idError.maybeAccepted)
            val deferred = ServiceReadDeferred(ServiceIssue.RATE_LIMITED, now + 9_000L)
            val backoff = AuthRefreshBackoffException(503, 42_000L)
            for (failure in listOf(deferred, backoff, AuthRefreshBackoffApiException(backoff), ApiException("unsupported", 501))) {
                val error = page.perform<Boolean>(CloudOperation.Connect, "vm", null, { it }) { throw failure }.exceptionOrNull()
                assertTrue(error is ApiException && !error.maybeAccepted)
                if (failure === deferred) assertSame(deferred, error)
                if (failure === backoff) {
                    assertEquals(42_000L, (error as AuthRefreshBackoffApiException).retryAfterMs)
                    val notice = error.cloudActionProblem(TestXmlResources.resourcesFor(HermesLocale.ZH_CN), CloudOperation.Connect, now)
                    assertTrue(notice.contains("登录") && notice.contains("42 秒") && notice.contains("未发送连接请求"))
                }
            }
            val outcome =
                page.perform<Boolean>(CloudOperation.Wake, "vm", null, { it }) {
                    throw ApiException("busy", 503, retryAfterHeader = "45")
                }
            val error = outcome.exceptionOrNull()
            assertTrue(error is ApiException && error.maybeAccepted && error.retryAfterHeader == "45")
        }

    @Test fun cloudWritesKeepTheServerWaitAndOutcomeAcrossPagesWithoutResubmitting() =
        runTest {
            for (status in listOf(503, 502, 504, 409)) {
                val routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI))
                val services = ServiceAvailability(routes = routes, elapsed = { now })
                val cache = fixture(services = { services })
                val page = cache.CloudPage(auth, { true }, {}) { agents }
                page.refresh(false)
                runCurrent()
                var writes = 0

                suspend fun wake(source: ServerDiscoveryReads.CloudPage) =
                    source.perform<Boolean>(CloudOperation.Wake, "vm", null, { it }) { guard ->
                        guard()
                        writes++
                        if (writes == 1) throw ApiException("操作冲突", status, retryAfterHeader = "45")
                        true
                    }
                val failure = requireNotNull(wake(page).exceptionOrNull())
                val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
                val message = failure.cloudActionProblem(zhRes, CloudOperation.Wake, now)
                assertTrue(message, message.contains("45 秒"))
                assertTrue(message, message.contains(if (status == 409) "操作冲突" else "未收到云端唤醒结果"))
                assertEquals(status != 409, (failure as ApiException).maybeAccepted)
                routes.value = routes.value.transition(NetworkEnvironment(RouteKind.MOBILE), true)
                now += 10_000L
                val reopened = cache.CloudPage(auth, { true }, {}) { agents }
                val held = requireNotNull(wake(reopened).exceptionOrNull())
                assertTrue(held is ServiceReadDeferred)
                assertTrue(held.cloudActionProblem(zhRes, CloudOperation.Wake, now).contains("35 秒"))
                assertTrue(reopened.perform(CloudOperation.Connect, "vm", null, { it }) { true }.getOrThrow())
                now += 35_001L
                runCurrent()
                assertEquals(1, writes)
                assertTrue(wake(reopened).getOrThrow())
                assertEquals(2, writes)
            }
        }

    @Test fun failedRefreshKeepsConfirmedMissingCloudUntilAReadableListReturns() =
        runTest {
            for (status in listOf(404, 405, 501, 503, 504)) {
                val requests = mutableListOf<Boolean>()
                var ready = false
                val cache =
                    fixture(cloud = { post, _ ->
                        requests += post
                        if (post) throw ApiException("failed", status, retryAfterHeader = if (status == 503) "17" else null)
                        if (!ready) throw ApiException("missing", 404)
                        rows
                    })
                val page = cache.CloudPage(auth, { true }, {}) { throw ApiException("missing", 404) }
                page.refresh(false)
                runCurrent()
                assertTrue(cache.cloudChecked && !cache.cloud.supported)
                page.refresh(false)
                runCurrent()
                assertEquals(listOf(false), requests)
                page.refresh(true)
                runCurrent()
                assertEquals(listOf(false, true), requests)
                assertTrue("status=$status", cache.cloudChecked && !page.machines.supported && !page.instances.supported)
                if (status in listOf(404, 405, 501)) {
                    assertNull(page.machines.error)
                } else {
                    val message = requireNotNull(page.machines.error)
                    assertTrue(message, message.contains("未启用"))
                    if (status == 503) assertTrue(message, message.contains("17 秒"))
                }
                ready = true
                page.refresh(false)
                runCurrent()
                assertEquals(listOf(false, true, false), requests)
                assertEquals(rows, page.machines)
                assertTrue(page.stillListed("vm", null))
            }
        }

    @Test fun anExplicitRefreshCanDiscoverNewCloudSupportAfterARefusedPost() =
        runTest {
            val requests = mutableListOf<Boolean>()
            val cache =
                fixture(cloud = { post, _ ->
                    requests += post
                    if (requests.size < 3) throw ApiException("missing", 405)
                    rows
                })
            val page = cache.CloudPage(auth, { true }, {}) { throw ApiException("missing", 404) }
            page.refresh(false)
            runCurrent()
            page.refresh(true)
            runCurrent()
            assertTrue(cache.cloudChecked && !page.machines.supported)
            page.refresh(true)
            runCurrent()
            assertEquals(listOf(false, true, true), requests)
            assertEquals(rows, page.machines)
            assertTrue(page.stillListed("vm", null))
        }

    @Test fun twoTemporaryCloudFailuresKeepBothWaitsAndTheLastKnownCapability() =
        runTest {
            val cache =
                fixture(cloud = { post, _ ->
                    if (post) throw ApiException("busy", 503, retryAfterHeader = "17")
                    throw ApiException("missing", 404)
                })
            var busy = false
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    if (busy) throw ApiException("limited", 429, retryAfterHeader = "35")
                    throw ApiException("missing", 404)
                }
            page.refresh(false)
            runCurrent()
            busy = true
            page.refresh(true)
            runCurrent()
            val message = requireNotNull(page.instances.error)
            assertTrue(message, message.contains("未启用") && message.contains("17 秒") && message.contains("35 秒"))
            assertTrue(cache.cloudChecked && !cache.cloud.supported)
        }

    @Test fun aReadableListKeepsBothWaitsWhenBothEndpointsFailTogether() =
        runTest {
            var busy = false
            val cache =
                fixture(cloud = { post, _ ->
                    if (post) throw ApiException("busy", 503, retryAfterHeader = "45")
                    rows
                })
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    if (busy) throw ApiException("busy", 429, retryAfterHeader = "21")
                    throw ApiException("missing", 404)
                }
            page.refresh(false)
            runCurrent()
            busy = true
            page.refresh(true)
            runCurrent()
            assertTrue(page.stillListed("vm", null))
            val message = requireNotNull(page.instances.error)
            assertTrue(message, message.contains("21 秒") && message.contains("45 秒"))
        }

    @Test fun newlySupportedAgentsSupersedeTheOldAbsenceButKeepThisRefreshProblem() =
        runTest {
            for (lateAgents in listOf(false, true)) {
                val release = CompletableDeferred<Unit>()
                var enabled = false
                val cache =
                    fixture(cloud = { post, _ ->
                        if (!post) throw ApiException("missing", 404)
                        if (!lateAgents) release.await()
                        throw ApiException("busy", 503, retryAfterHeader = "45")
                    })
                val page =
                    cache.CloudPage(auth, { true }, {}) {
                        if (!enabled) throw ApiException("missing", 404)
                        if (lateAgents) release.await()
                        CloudAgentsSnapshot(supported = true)
                    }
                page.refresh(false)
                runCurrent()
                enabled = true
                page.refresh(true)
                runCurrent()
                release.complete(Unit)
                runCurrent()
                assertTrue(page.instances.supported && page.instances.agents.isEmpty())
                val message = requireNotNull(page.instances.error ?: page.machines.error)
                assertTrue(message, message.contains("暂无") && message.contains("45 秒") && !message.contains("未启用"))
                now += 70_000L
                page.refresh(false)
                runCurrent()
                assertNull(page.instances.error ?: page.machines.error)
            }
        }

    @Test fun aTimedMissingAgentsRouteStillReadsMachinesWithoutRepeatingTheProbe() =
        runTest {
            for (code in listOf(404, 405, 501)) {
                val services = ServiceAvailability(routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI)), elapsed = { now })
                val target = services.rest("/api/cloud/agents")
                var probes = 0
                var lists = 0
                val cache =
                    fixture(
                        services = { services },
                        cloud = { post, _ ->
                            assertFalse(post)
                            if (++lists == 1) throw ApiException("timeout", 504)
                            rows
                        },
                    )
                val page =
                    cache.CloudPage(auth, { true }, {}) {
                        probes++
                        throw ApiException("missing", code, retryAfterHeader = "30")
                    }
                page.refresh(false)
                runCurrent()
                now += 1_000L
                page.refresh(false)
                runCurrent()
                assertTrue("HTTP $code", page.stillListed("vm", null))
                assertEquals(1, probes)
                assertEquals(2, lists)
                assertEquals(httpIssue(code), services.state(target).issue)
                assertEquals(29_000L, services.remainingRetryAfterMs(target))
                now += 30_000L
                page.refresh(false)
                runCurrent()
                assertEquals(2, probes)
            }
        }

    @Test fun theSelectedCloudAccountMatchesTheTransportWaitAfterAnAccountChange() =
        runBlocking {
            for (code in listOf(429, 503, 409, 500, 502, 504)) {
                val services = ServiceAvailability(routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI)), elapsed = { now })
                val sent = mutableListOf<String?>()
                val client =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { services.observeHermes(it, server.origin) }
                        .addInterceptor { chain ->
                            val request = chain.request()
                            sent += request.url.queryParameter("account")
                            val network =
                                Response
                                    .Builder()
                                    .request(request)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(if (sent.size == 1) code else 200)
                                    .message("synthetic")
                                    .build()
                            network
                                .newBuilder()
                                .networkResponse(network)
                                .header("Retry-After", "4")
                                .body("{}".toResponseBody())
                                .build()
                        }.build()
                try {
                    val cloud = MultiServerAndCloudClient(server.origin, client)
                    val cache = fixture(services = { services })
                    var selected: String? = "install/a+1"
                    val page =
                        cache.CloudPage(auth, { true }, {}) {
                            agents.copy(agents = listOf(agent.copy(accountId = selected)))
                        }

                    suspend fun wake() =
                        page.perform(CloudOperation.Wake, agent.id, selected, CloudAgentActionResult::ok) { guard ->
                            cloud.startCloudAgent(agent.id, selected, guard)
                        }
                    page.refresh(false)
                    page.awaitRefresh()
                    assertEquals(code, (wake().exceptionOrNull() as ApiException).httpCode)
                    val route = "/api/cloud/agents/vm/start"
                    val bound = services.rest(route, "POST", subject = ServiceScope.of(selected))
                    assertEquals(4_000L, services.remainingRetryAfterMs(bound))
                    assertNull(services.remainingRetryAfterMs(services.rest(route, "POST")))
                    assertTrue(wake().exceptionOrNull() is ServiceReadDeferred)
                    for (account in listOf("install/b", null)) {
                        selected = account
                        page.refresh(false)
                        page.awaitRefresh()
                        assertTrue(wake().getOrThrow().ok)
                    }
                    assertEquals(listOf("install/a+1", "install/b", null), sent)
                } finally {
                    client.dispatcher.executorService.shutdown()
                    client.connectionPool.evictAll()
                }
            }
        }

    @Test fun unknownInstallAccountIsNotAMissingAgentsRoute() =
        runBlocking {
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(404)
                            .message("not found")
                            .body("""{"detail":{"code":"unknown_account","message":"private"}}""".toResponseBody())
                            .build()
                    }.build()
            try {
                var machines = 0
                val cloud = MultiServerAndCloudClient(server.origin, client)
                val cache =
                    fixture(cloud = { _, _ ->
                        machines++
                        rows
                    })
                val page = cache.CloudPage(auth, { true }, {}) { cloud.fetchCloudAgents(account = "former", beforeSend = it) }
                page.refresh(false)
                page.awaitRefresh()
                assertEquals(0, machines)
                val message = requireNotNull(page.instances.error)
                assertTrue(message.contains("账号") && !message.contains("private"))
                val refusal = runCatching { cloud.connectCloudAgent("vm", "former") }.exceptionOrNull()
                assertTrue(refusal is ApiException && refusal.httpCode == 404 && !refusal.maybeAccepted)
                assertTrue(requireNotNull(refusal?.message).contains("账号"))
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

    @Test fun expiredCloudActionsReportUnconfirmedResultsWhileCancellationAndErrorsPropagate() =
        runTest {
            val page = fixture().CloudPage(auth, { true }, {}) { agents }
            page.refresh(false)
            runCurrent()
            val outcome =
                page.perform<Boolean>(CloudOperation.Wake, agent.id, null, { it }) {
                    kotlinx.coroutines.withTimeout(10L) { kotlinx.coroutines.awaitCancellation() }
                }
            assertTrue((outcome.exceptionOrNull() as ApiException).maybeAccepted)
            for (signal in listOf(CancellationException("stopped"), AssertionError("fatal"))) {
                val failure =
                    runCatching {
                        page.perform<Boolean>(CloudOperation.Connect, agent.id, null, { it }) { throw signal }
                    }.exceptionOrNull()
                assertSame(signal, failure)
            }
            val error = ApiException("暂时无法连接。", 409, retryAfterHeader = "15")
            assertEquals(
                "暂时无法连接。15 秒后重试",
                error.cloudActionProblem(TestXmlResources.resourcesFor(HermesLocale.ZH_CN), CloudOperation.Connect, now),
            )
        }

    @Test fun perEndpointCooldownAppliesToManualReadsAndActionsWithoutSchedulingARetry() =
        runTest {
            val route = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
            val routes = kotlinx.coroutines.flow.MutableStateFlow(route)
            val services = ServiceAvailability(routes = routes, elapsed = { now })
            val calls = mutableListOf<String>()
            val cache =
                ServerDiscoveryReads(
                    this,
                    server.originKey,
                    { auth == it },
                    { generation },
                    { error("unexpected health") },
                    { post, _ ->
                        calls += if (post) "refresh" else "machines"
                        rows
                    },
                    { now },
                    { services },
                    { TestXmlResources.resourcesFor(HermesLocale.ZH_CN) },
                )
            var busy = false
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    calls += "agents"
                    if (busy) throw ApiException("busy", 429, retryAfterHeader = "90")
                    agents
                }
            page.refresh(false)
            runCurrent()
            busy = true
            page.refresh(false, afterAction = true)
            runCurrent()
            services.begin(services.rest("/api/cloud/machines/refresh", "POST")).failure(ServiceIssue.SERVER, 90_000L)
            services.begin(services.rest("/api/cloud/machines")).failure(ServiceIssue.RATE_LIMITED, 90_000L)
            cache.cloud(false, auth, true) {}
            page.refresh(true)
            runCurrent()
            assertEquals(listOf("agents", "agents"), calls)
            assertEquals(agents.agents, page.instances.agents)
            assertNotNull(page.instances.error)

            suspend fun wake() =
                page.perform(CloudOperation.Wake, "vm", null, { accepted: Boolean -> accepted }) {
                    calls += "wake"
                    if (busy) throw ApiException("slow down", 429, retryAfterHeader = "90")
                    true
                }
            val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
            val first = wake().exceptionOrNull()
            assertTrue(first is ApiException && first.retryAfterHeader == "90" && !first.maybeAccepted)
            assertTrue(requireNotNull(first).cloudActionProblem(zhRes, CloudOperation.Wake, now).contains("2 分钟"))
            val paused = requireNotNull(wake().exceptionOrNull())
            assertTrue(paused is ServiceReadDeferred)
            assertTrue(paused.cloudActionProblem(zhRes, CloudOperation.Wake, now).contains("未发送唤醒请求"))
            assertTrue(paused.cloudActionProblem(zhRes, CloudOperation.Wake, now).contains("2 分钟"))
            now += 90_001L
            runCurrent()
            assertEquals(listOf("agents", "agents", "wake"), calls)
            busy = false
            page.refresh(true)
            runCurrent()
            assertTrue(wake().getOrThrow())
            assertEquals(listOf("agents", "agents", "wake", "refresh", "agents", "wake"), calls)
            routes.value = route.transition(NetworkEnvironment(RouteKind.NONE), true)
            page.refresh(true)
            runCurrent()
            assertEquals(6, calls.size)
            assertEquals(agents, page.instances.copy(error = null))
        }

    @Test fun loginRenewalWaitDoesNotLockAnUnrelatedCloudEndpoint() =
        runTest {
            for (status in listOf(429, 503)) {
                val routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI))
                val services = ServiceAvailability(routes = routes, elapsed = { now })
                val backoff = AuthRefreshBackoffException(status, 17_000L)
                var paused = false
                val cache =
                    fixture(
                        services = { services },
                        cloud = { _, _ -> if (paused) throw backoff else rows },
                    )
                val page =
                    cache.CloudPage(auth, { true }, {}) {
                        if (paused) throw AuthRefreshBackoffApiException(backoff)
                        agents
                    }
                page.refresh(true)
                runCurrent()

                suspend fun wake() =
                    page.perform(CloudOperation.Wake, agent.id, null, { it }) {
                        if (paused) throw AuthRefreshBackoffApiException(backoff)
                        true
                    }
                paused = true
                page.refresh(true)
                runCurrent()
                assertTrue(wake().exceptionOrNull() is AuthRefreshBackoffApiException)
                assertTrue(requireNotNull(page.instances.error).contains("17 秒"))
                assertTrue(requireNotNull(page.machines.error).contains("登录"))
                assertNull(services.remainingRetryAfterMs(services.rest("/api/cloud/agents")))
                assertNull(services.remainingRetryAfterMs(services.rest("/api/cloud/machines/refresh", "POST")))
                assertNull(services.remainingRetryAfterMs(services.rest("/api/cloud/agents/vm/start", "POST")))
                routes.value = routes.value.transition(NetworkEnvironment(RouteKind.MOBILE), true)
                paused = false
                page.refresh(true)
                runCurrent()
                assertEquals(agents, page.instances)
                assertEquals(rows, page.machines)
                assertTrue(wake().getOrThrow())
            }
        }

    @Test fun aDeferredOrFailedSettingsReadStillAllowsMachineDiscoveryOnReconnect() =
        runTest {
            for (offline in listOf(true, false)) {
                val routes = MutableStateFlow(NetworkEnvironment(if (offline) RouteKind.NONE else RouteKind.WIFI))
                val services = ServiceAvailability(routes = routes, elapsed = { now })
                var ready = false
                var calls = 0
                val cache =
                    fixture(
                        services = { services },
                        cloud = { post, _ ->
                            assertFalse(post)
                            calls++
                            if (!ready) throw ApiException("timeout", 504)
                            rows
                        },
                    )
                cache.cloud(false, auth, false) {}
                runCurrent()
                assertFalse(cache.cloudChecked)
                assertNotNull(cache.cloud.error)
                assertEquals(if (offline) 0 else 1, calls)
                ready = true
                routes.value = routes.value.transition(NetworkEnvironment(RouteKind.WIFI), true)
                val page = cache.CloudPage(auth, { true }, {}) { throw ApiException("missing", 404) }
                page.refresh(false)
                runCurrent()
                assertTrue(cache.cloudChecked && page.stillListed("vm", null))
                assertEquals(rows, page.machines)
                assertEquals(if (offline) 1 else 2, calls)
            }
        }

    @Test fun anUnsupportedRefreshCommandCannotHideAReadableMachineList() =
        runTest {
            for (status in listOf(404, 405, 501)) {
                val posts = mutableListOf<Boolean>()
                val cache =
                    fixture(cloud = { post, _ ->
                        posts += post
                        if (post) throw ApiException("unsupported", status)
                        rows
                    })
                val page = cache.CloudPage(auth, { true }, {}) { throw ApiException("missing", 404) }
                page.refresh(false)
                runCurrent()
                page.refresh(true)
                runCurrent()
                assertEquals(listOf(false, true), posts)
                assertTrue(page.stillListed("vm", null))
                assertNotNull(page.machines.error)
                page.refresh(false)
                runCurrent()
                assertEquals(listOf(false, true, false), posts)
                assertEquals(rows, page.machines)
            }
        }

    @Test fun aRejectedRequestCannotBorrowThePreviousMissingRouteCooldown() =
        runTest {
            val services = ServiceAvailability(routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI)), elapsed = { now })
            val reads = mutableListOf<Boolean>()
            val cache =
                fixture(
                    services = { services },
                    cloud = { post, _ ->
                        reads += post
                        rows
                    },
                )
            var status = 404
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    services.begin(services.rest("/api/cloud/agents")).failure(httpIssue(status))
                    throw ApiException("rejected", status)
                }
            page.refresh(false)
            runCurrent()
            page.refresh(false, afterAction = true)
            runCurrent()
            assertEquals(listOf(false, false), reads)
            assertNull(page.instances.error)
            for (code in listOf(400, 422)) {
                status = code
                now += 60_001L
                page.refresh(false)
                runCurrent()
                page.refresh(false, afterAction = true)
                runCurrent()
                assertNotNull(page.instances.error)
                assertEquals(listOf(false, false), reads)
            }
        }

    @Test fun stopOrSupersedeTheLocalWaitWithoutCancellingTheOtherPagesRead() =
        runTest {
            for (stop in listOf(true, false)) {
                val cache = fixture()
                val release = CompletableDeferred<Unit>()
                val otherPage =
                    cache.CloudPage(auth, { true }, {}) {
                        release.await()
                        agents
                    }
                var extraReads = 0
                val page =
                    cache.CloudPage(auth, { true }, {}) {
                        extraReads++
                        agents
                    }
                otherPage.refresh(false)
                runCurrent()
                page.refresh(false, afterAction = true)
                val settled = async { page.awaitRefresh() }
                runCurrent()
                assertTrue(page.canStop)
                if (stop) page.stop() else page.refresh(false)
                runCurrent()
                assertTrue(settled.isCompleted)
                assertTrue(page.sharedLoading && !page.canStop && otherPage.canStop)
                assertTrue(cloudRefreshMessage(page.loading, page.sharedLoading, page.stopped, false, null).orEmpty().contains("其他页面"))
                release.complete(Unit)
                runCurrent()
                assertEquals(0, extraReads)
                assertEquals(agents, page.instances)
            }
        }

    @Test fun retiredServiceAndCancelledReadDoNotPublishATemporaryFailure() =
        runTest {
            for (retire in listOf(true, false)) {
                val services = ServiceAvailability(routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI)), elapsed = { now })
                var sent = false
                val cache =
                    fixture(
                        services = { services },
                        cloud = { _, guard ->
                            if (retire) services.retire() else auth++
                            try {
                                guard()
                            } finally {
                                if (!retire) auth--
                            }
                            sent = true
                            rows
                        },
                    )
                val job = requireNotNull(cache.cloud(false, auth, true) {})
                runCurrent()
                assertFalse(sent || cache.cloud.loading || cache.cloudChecked)
                assertTrue(job.isCancelled)
                assertNull(cache.cloud.error)
            }
        }

    @Test fun explicitCancellationRemainsDistinctFromAnExpiredRequest() =
        runTest {
            var stop = true
            val cache =
                fixture(cloud = { _, _ ->
                    if (stop) throw CancellationException("stopped")
                    kotlinx.coroutines.withTimeout(10L) { kotlinx.coroutines.awaitCancellation() }
                })
            val cancelled = requireNotNull(cache.cloud(false, auth, true) {})
            cancelled.join()
            assertTrue(cancelled.isCancelled)
            assertNull(cache.cloud.error)
            stop = false
            val timedOut = requireNotNull(cache.cloud(false, auth, true) {})
            timedOut.join()
            assertFalse(timedOut.isCancelled || cache.cloudChecked || cache.cloud.loading)
            assertNotNull(cache.cloud.error)
        }

    @Test fun theLastActionGuardRechecksLoginEvenIfTheServiceAndNativeSessionAreUnchanged() =
        runTest {
            val page = fixture().CloudPage(auth, { true }, {}) { agents }
            page.refresh(false)
            runCurrent()
            var sent = false
            val failure =
                runCatching {
                    page.perform(CloudOperation.Connect, agent.id, null, { it }) { guard ->
                        auth++
                        try {
                            guard()
                        } finally {
                            auth--
                        }
                        sent = true
                        true
                    }
                }.exceptionOrNull()
            assertFalse(sent)
            assertTrue(failure is CancellationException)
        }

    @Test fun stoppedRefreshTakesPrecedenceOverThePreviousError() =
        runTest {
            var fail = true
            val cache = fixture()
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    if (fail) throw ApiException("timeout", 504)
                    CompletableDeferred<Unit>().await()
                    agents
                }
            page.refresh(false)
            runCurrent()
            assertNotNull(page.instances.error)
            fail = false
            page.refresh(false)
            runCurrent()
            page.stop()
            assertEquals("已停止刷新", cloudRefreshMessage(page.loading, page.sharedLoading, page.stopped, false, page.instances.error))
            val otherPage = cache.CloudPage(auth, { true }, {}) { throw ApiException("denied", 403) }
            otherPage.refresh(false)
            runCurrent()
            assertFalse(page.stopped)
            val denial = requireNotNull(page.machines.error)
            assertEquals(denial, cloudRefreshMessage(page.loading, page.sharedLoading, page.stopped, false, denial))
        }

    @Test fun afterActionWaitsForAnotherPagesAgentsWithoutCancellingItOrRetryingViaMachines() =
        runTest {
            for (status in listOf(200, 429, 503)) {
                val cache = fixture()
                val release = CompletableDeferred<Unit>()
                val done = CompletableDeferred<Unit>()
                val older =
                    cache.CloudPage(auth, { true }, {}) {
                        release.await()
                        done.complete(Unit)
                        agents.copy(agents = listOf(agent.copy(asleep = true)))
                    }
                val reads = mutableListOf<Int>()
                val page =
                    cache.CloudPage(auth, { true }, {}) {
                        reads += status
                        if (status != 200) throw ApiException("busy", status, retryAfterHeader = "45")
                        agents
                    }
                older.refresh(false)
                runCurrent()
                page.refresh(false, afterAction = true)
                val settled = async { page.awaitRefresh() }
                runCurrent()
                assertFalse(done.isCompleted || settled.isCompleted)
                assertTrue(reads.isEmpty())
                release.complete(Unit)
                runCurrent()
                assertTrue(done.isCompleted && settled.isCompleted)
                assertEquals(listOf(status), reads)
                val item = page.instances.agents.single()
                assertEquals(status != 200, item.asleep)
                assertEquals(status != 200, page.instances.error != null)
            }
        }

    @Test fun cloudTransportRetainsRetryAfterAndTypedLoginCooldown() =
        runBlocking {
            var busy = true
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        if (!busy) throw AuthRefreshBackoffIOException(AuthRefreshBackoffException(503, 17_000L))
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(429)
                            .message("busy")
                            .header("Date", "Wed, 21 Oct 2015 07:28:00 GMT")
                            .header("Retry-After", "Wed, 21 Oct 2015 07:29:30 GMT")
                            .body("{}".toResponseBody())
                            .build()
                    }.build()
            try {
                val cloud = MultiServerAndCloudClient(server.origin, client)
                val limited = runCatching { cloud.fetchCloudAgents() }.exceptionOrNull()
                assertTrue(limited is ApiException && limited.retryAfterHeader == "90" && !limited.maybeAccepted)
                busy = false
                val rejected = runCatching { cloud.startCloudAgent("vm") }.exceptionOrNull()
                assertTrue(rejected is AuthRefreshBackoffApiException && rejected.retryAfterMs == 17_000L && !rejected.maybeAccepted)
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

    @Test fun confirmedMachineSourceSurvivesTransientAgentFailureUntilAgentsAreSupported() =
        runTest {
            var status = 503
            val cache =
                fixture(cloud = { post, _ ->
                    if (post) rows.copy(machines = listOf(machine.copy(id = "fresh"))) else rows
                })
            val page =
                cache.CloudPage(auth, { true }, {}) {
                    if (status == 200) CloudAgentsSnapshot(supported = true) else throw ApiException("unavailable", status)
                }
            cache.cloud(false, auth, true) {}
            page.refresh(false)
            runCurrent()
            assertTrue(hostedCloudItems(page.machines, page.instances).isEmpty())
            status = 404
            page.refresh(false)
            runCurrent()
            assertTrue(page.stillListed("vm", null))
            status = 503
            page.refresh(false)
            runCurrent()
            assertTrue(page.stillListed("vm", null))
            assertNotNull(page.instances.error)
            page.refresh(true)
            runCurrent()
            assertTrue(page.stillListed("fresh", null))
            status = 200
            page.refresh(false)
            runCurrent()
            assertFalse(page.stillListed("fresh", null))
            assertNull(page.instances.error)
        }

    @Test fun replacingAStatusReadDoesNotReleaseTheFirstActionEarly() =
        runTest {
            val release = CompletableDeferred<Unit>()
            var calls = 0
            val page =
                fixture().CloudPage(auth, { true }, {}) {
                    calls++
                    release.await()
                    agents
                }
            page.refresh(false, afterAction = true)
            val first = async { page.awaitRefresh() }
            runCurrent()
            page.refresh(false, afterAction = true)
            val second = async { page.awaitRefresh() }
            runCurrent()
            assertEquals(2, calls)
            assertFalse(first.isCompleted || second.isCompleted)
            release.complete(Unit)
            runCurrent()
            assertTrue(first.isCompleted && second.isCompleted)
            assertEquals(agents, page.instances)
        }

    @Test fun cloudCoalescesReadsAndOnlyAnExplicitRefreshRequestsAPost() =
        runTest {
            val methods = mutableListOf<Boolean>()
            val blocked = CompletableDeferred<Unit>()
            val rejected = mutableListOf<Int>()
            var status = 200
            val cache =
                fixture(cloud = { post, guard ->
                    guard()
                    methods += post
                    blocked.await()
                    if (status != 200) throw ApiException("ignored", status)
                    CloudMachinesSnapshot(supported = true, machines = listOf(machine))
                })
            assertFalse(cache.cloudChecked)

            fun read(
                post: Boolean = false,
                force: Boolean = false,
            ) = cache.cloud(post, auth, force) { rejected += it }
            read()
            read(force = true)
            runCurrent()
            assertEquals(listOf(false), methods)
            blocked.complete(Unit)
            runCurrent()
            assertTrue(cache.cloudChecked)
            read()
            runCurrent()
            assertEquals(listOf(false), methods)
            status = 503
            read(post = true)
            read(post = true)
            assertEquals(listOf(machine), cache.cloud.machines)
            runCurrent()
            assertEquals(listOf(false, true), methods)
            assertFalse(cache.cloud.loading)
            assertEquals(listOf(machine), cache.cloud.machines)
            for (code in listOf(403, 404, 401)) {
                status = code
                read(force = true)
                runCurrent()
                assertTrue(cache.cloud.machines.isEmpty())
                status = 200
                read(force = true)
                runCurrent()
                assertEquals(listOf(machine), cache.cloud.machines)
            }
            assertEquals(listOf(auth), rejected)
            cache.clear()
            assertFalse(cache.cloudChecked)
            assertTrue(cache.cloud.machines.isEmpty())
        }

    @Test fun credentialsOrAuthorizationChangingInFlightInvalidateCloudAndLoginResults() =
        runTest {
            val old = CompletableDeferred<Unit>()
            val cache =
                fixture(cloud = { _, _ ->
                    old.await()
                    CloudMachinesSnapshot(supported = true, machines = listOf(machine))
                })
            cache.login(other, auth, false, { true }) { listOf(password) }
            cache.cloud(false, auth, false) { throw AssertionError("retired account") }
            runCurrent()
            assertTrue(cache.cloud.loading)
            generation++
            old.complete(Unit)
            runCurrent()
            assertTrue(cache.cloud.machines.isEmpty())
            assertFalse(cache.cloud.loading)
            assertTrue(cache.providers.isEmpty())
            var active = true
            val response = CompletableDeferred<Unit>()
            cache.login(other, auth, false, { active }) {
                response.await()
                listOf(password)
            }
            runCurrent()
            active = false
            response.complete(Unit)
            runCurrent()
            assertTrue(cache.providers.isEmpty())
            val previous = auth++
            cache.login(other, previous, true, { true }) { throw AssertionError("stale authorization") }
            runCurrent()
            assertTrue(cache.providers.isEmpty())
        }

    @Test
    fun cooldownAndOfflineCannotOverwriteTheLastAuthorizedResult() =
        runTest {
            val route = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false)
            val routes = kotlinx.coroutines.flow.MutableStateFlow(route)
            val services = ServiceAvailability(routes = routes, elapsed = { now })
            var calls = 0
            val target = ServiceTarget.health(server)
            val cache =
                ServerDiscoveryReads(
                    this,
                    server.originKey,
                    { it == auth },
                    { generation },
                    {
                        val read = services.begin(target)
                        when (++calls) {
                            1 -> read.success()
                            2 -> {
                                read.failure(ServiceIssue.RATE_LIMITED, 9_000L)
                                throw ApiException("limited", 429)
                            }
                            else -> {
                                read.failure(ServiceIssue.TIMEOUT)
                                throw java.net.SocketTimeoutException()
                            }
                        }
                        ServerHealthSnapshot(server.originKey, ServerHealthState.HEALTHY)
                    },
                    { _, _ -> error("No cloud read") },
                    { now },
                    { services },
                    { TestXmlResources.resourcesFor(HermesLocale.ZH_CN) },
                )

            fun check() = cache.health(listOf(server), auth, true)
            check()
            runCurrent()
            val cached = cache.health.getValue(server.originKey)
            check()
            runCurrent()
            val restricted = cache.healthChecks.getValue(server.originKey)
            assertEquals(ServiceIssue.RATE_LIMITED, restricted.issue)
            assertTrue(requireNotNull(restricted.retryAtMs) >= now + 9_000L)
            check()
            runCurrent()
            assertEquals(2, calls)
            assertSame(cached, cache.health[server.originKey])
            now = requireNotNull(restricted.retryAtMs) + 1
            routes.value = route.transition(NetworkEnvironment(RouteKind.NONE), true)
            check()
            runCurrent()
            assertEquals(2, calls)
            assertEquals(ServiceIssue.OFFLINE, cache.healthChecks.getValue(server.originKey).issue)
            routes.value = routes.value.transition(route, true)
            check()
            runCurrent()
            assertEquals(3, calls)
            assertEquals(ServiceIssue.TIMEOUT, cache.healthChecks.getValue(server.originKey).issue)
            assertSame(cached, cache.health[server.originKey])
            cache.forget(server.originKey)
            assertNull(cache.healthChecks[server.originKey])
            assertNull(cache.health[server.originKey])
        }
}
