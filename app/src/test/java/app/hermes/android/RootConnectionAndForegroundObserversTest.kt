package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootConnectionAndForegroundObserversTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val drafts = ComposerDraftStore(prefs)
    private lateinit var state: ChatState
    private lateinit var routes: MutableStateFlow<NetworkEnvironment>

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        state =
            ChatState(drafts).apply {
                logged = true
                authGeneration = 3
            }
        routes =
            MutableStateFlow(
                NetworkEnvironment(
                    kind = RouteKind.WIFI,
                    epoch = 10L,
                    revision = 1,
                ),
            )
    }

    @After
    fun tearDown() {
        state.appScope.cancel()
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun localServices(epochRoutes: MutableStateFlow<NetworkEnvironment> = routes): ServiceAvailability =
        ServiceAvailability(
            local = true,
            loopback = false,
            routes = epochRoutes,
        )

    @Test
    fun refreshForegroundAccountInfoUpdatesAccountAndHealthWhenGuardsMatch() =
        runTest(dispatcher) {
            val services = localServices()
            val expected = AuthAccountInfo(authenticated = true, displayName = "Alice")
            var observedInfo: AuthAccountInfo? = null
            var observedStatus: ServerHealthState = ServerHealthState.CHECKING
            var unauthorizedCount = 0

            refreshForegroundAccountInfo(
                state = state,
                auth = 3,
                readServices = services,
                currentServices = { services },
                fetchAccountInfo = { expected },
                onAccountInfo = { observedInfo = it },
                onConnectionStatus = { observedStatus = it },
                onUnauthorized = { unauthorizedCount++ },
            )

            assertEquals(expected, observedInfo)
            assertEquals(ServerHealthState.HEALTHY, observedStatus)
            assertEquals(0, unauthorizedCount)
        }

    @Test
    fun refreshForegroundAccountInfoNullInfoDoesNotOverwriteConnectionStatus() =
        runTest(dispatcher) {
            val services = localServices()
            var observedInfo: AuthAccountInfo? = AuthAccountInfo(authenticated = true, displayName = "Stale")
            var statusUpdates = 0

            refreshForegroundAccountInfo(
                state = state,
                auth = 3,
                readServices = services,
                currentServices = { services },
                fetchAccountInfo = { null },
                onAccountInfo = { observedInfo = it },
                onConnectionStatus = { statusUpdates++ },
                onUnauthorized = {},
            )

            assertNull(observedInfo)
            assertEquals(0, statusUpdates)
        }

    @Test
    fun refreshForegroundAccountInfoDropsLateResponseAfterAuthOrEpochOrServiceChange() =
        runTest(dispatcher) {
            val services = localServices()
            val replacementServices = localServices()
            var infoUpdates = 0
            var statusUpdates = 0

            // Auth generation changed while request was in flight.
            refreshForegroundAccountInfo(
                state = state,
                auth = 3,
                readServices = services,
                currentServices = { services },
                fetchAccountInfo = {
                    state.authGeneration = 4
                    AuthAccountInfo(authenticated = true, displayName = "Old")
                },
                onAccountInfo = { infoUpdates++ },
                onConnectionStatus = { statusUpdates++ },
                onUnauthorized = {},
            )
            assertEquals(0, infoUpdates)
            assertEquals(0, statusUpdates)

            // Route epoch changed while request was in flight.
            state.authGeneration = 3
            refreshForegroundAccountInfo(
                state = state,
                auth = 3,
                readServices = services,
                currentServices = { services },
                fetchAccountInfo = {
                    routes.value = routes.value.copy(epoch = 11L, revision = 2)
                    AuthAccountInfo(authenticated = true, displayName = "OldRoute")
                },
                onAccountInfo = { infoUpdates++ },
                onConnectionStatus = { statusUpdates++ },
                onUnauthorized = {},
            )
            assertEquals(0, infoUpdates)
            assertEquals(0, statusUpdates)

            // api.services instance replaced while request was in flight.
            refreshForegroundAccountInfo(
                state = state,
                auth = 3,
                readServices = services,
                currentServices = { replacementServices },
                fetchAccountInfo = { AuthAccountInfo(authenticated = true, displayName = "OldServer") },
                onAccountInfo = { infoUpdates++ },
                onConnectionStatus = { statusUpdates++ },
                onUnauthorized = {},
            )
            assertEquals(0, infoUpdates)
            assertEquals(0, statusUpdates)
        }

    @Test
    fun refreshForegroundAccountInfoHandles401ApiExceptionAndGenericException() =
        runTest(dispatcher) {
            val services = localServices()
            val unauthorizedAuths = mutableListOf<Int>()
            val statuses = mutableListOf<ServerHealthState>()

            refreshForegroundAccountInfo(
                state = state,
                auth = 3,
                readServices = services,
                currentServices = { services },
                fetchAccountInfo = { throw ApiException("unauthorized", 401) },
                onAccountInfo = {},
                onConnectionStatus = { statuses += it },
                onUnauthorized = { unauthorizedAuths += it },
            )
            assertEquals(listOf(3), unauthorizedAuths)
            assertTrue(statuses.isEmpty())

            // Stale 401 must not trigger onUnauthorized for a newer auth generation.
            refreshForegroundAccountInfo(
                state = state,
                auth = 3,
                readServices = services,
                currentServices = { services },
                fetchAccountInfo = {
                    state.authGeneration = 4
                    throw ApiException("stale unauthorized", 401)
                },
                onAccountInfo = {},
                onConnectionStatus = { statuses += it },
                onUnauthorized = { unauthorizedAuths += it },
            )
            assertEquals(listOf(3), unauthorizedAuths)
            assertTrue(statuses.isEmpty())
            state.authGeneration = 3

            // Non-401 ApiException marks UNKNOWN only while logged and auth matches.
            refreshForegroundAccountInfo(
                state = state,
                auth = 3,
                readServices = services,
                currentServices = { services },
                fetchAccountInfo = { throw ApiException("bad gateway", 502) },
                onAccountInfo = {},
                onConnectionStatus = { statuses += it },
                onUnauthorized = { unauthorizedAuths += it },
            )
            assertEquals(listOf(ServerHealthState.UNKNOWN), statuses)

            // Generic exception marks UNREACHABLE only while logged and auth matches.
            refreshForegroundAccountInfo(
                state = state,
                auth = 3,
                readServices = services,
                currentServices = { services },
                fetchAccountInfo = { throw IllegalStateException("offline") },
                onAccountInfo = {},
                onConnectionStatus = { statuses += it },
                onUnauthorized = { unauthorizedAuths += it },
            )
            assertEquals(listOf(ServerHealthState.UNKNOWN, ServerHealthState.UNREACHABLE), statuses)

            // Stale auth failure must not clobber newer connection status.
            refreshForegroundAccountInfo(
                state = state,
                auth = 3,
                readServices = services,
                currentServices = { services },
                fetchAccountInfo = {
                    state.authGeneration = 9
                    throw IllegalStateException("late failure")
                },
                onAccountInfo = {},
                onConnectionStatus = { statuses += it },
                onUnauthorized = { unauthorizedAuths += it },
            )
            assertEquals(listOf(ServerHealthState.UNKNOWN, ServerHealthState.UNREACHABLE), statuses)
        }

    @Test
    fun refreshForegroundAccountInfoRethrowsCancellationWithoutMarkingUnreachable() =
        runTest(dispatcher) {
            val services = localServices()
            val statuses = mutableListOf<ServerHealthState>()

            try {
                refreshForegroundAccountInfo(
                    state = state,
                    auth = 3,
                    readServices = services,
                    currentServices = { services },
                    fetchAccountInfo = { throw CancellationException("stopped") },
                    onAccountInfo = {},
                    onConnectionStatus = { statuses += it },
                    onUnauthorized = {},
                )
                fail("Expected CancellationException to be rethrown")
            } catch (_: CancellationException) {
                // Expected.
            }
            assertTrue(statuses.isEmpty())
        }

    @Test
    fun resolveRootNetworkRouteDistinguishesLoopbackRemoteAndLoggedState() {
        val loopbackServices = ServiceAvailability(local = true, loopback = true, routes = routes)
        val remoteServices = ServiceAvailability(local = false, loopback = false, routes = routes)
        val offline = NetworkEnvironment(kind = RouteKind.NONE, revision = 5)
        val restricted = NetworkEnvironment(kind = RouteKind.WIFI, blocked = true, revision = 7)
        val online = NetworkEnvironment(kind = RouteKind.WIFI, revision = 9)

        assertEquals(
            RootNetworkRouteState(
                instanceUsesRoute = false,
                networkOnline = true,
                networkRestricted = false,
                networkRevision = 5,
            ),
            resolveRootNetworkRoute(loopbackServices, offline, logged = true),
        )
        assertEquals(
            RootNetworkRouteState(
                instanceUsesRoute = false,
                networkOnline = true,
                networkRestricted = false,
                networkRevision = 0,
            ),
            resolveRootNetworkRoute(loopbackServices, restricted, logged = false),
        )
        assertEquals(
            RootNetworkRouteState(
                instanceUsesRoute = true,
                networkOnline = false,
                networkRestricted = false,
                networkRevision = 5,
            ),
            resolveRootNetworkRoute(remoteServices, offline, logged = true),
        )
        assertEquals(
            RootNetworkRouteState(
                instanceUsesRoute = true,
                networkOnline = false,
                networkRestricted = true,
                networkRevision = 7,
            ),
            resolveRootNetworkRoute(remoteServices, restricted, logged = true),
        )
        assertEquals(
            RootNetworkRouteState(
                instanceUsesRoute = true,
                networkOnline = true,
                networkRestricted = false,
                networkRevision = 0,
            ),
            resolveRootNetworkRoute(remoteServices, online, logged = false),
        )
        assertFalse(resolveRootNetworkRoute(loopbackServices, restricted, logged = true).networkRestricted)
    }
}
