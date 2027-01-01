package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootGroupRoomRefreshCoordinatorTest {
    @Test
    fun refreshAllCoalescesOverlappingCallsAcrossRemountAndClearsFetchingRooms() =
        runTest(UnconfinedTestDispatcher()) {
            val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
            val gate = CompletableDeferred<Unit>()
            val visited = mutableListOf<String>()
            val coordinator =
                RootGroupRoomRefreshCoordinator(
                    scope = scope,
                    expectedAuth = 3,
                    refreshProfileRooms = { profile, manual ->
                        visited += "$profile:$manual"
                        gate.await()
                    },
                )

            assertFalse(coordinator.fetchingRooms)
            val first =
                coordinator.refreshAll(
                    verifiedRoutes = listOf("alpha", "beta"),
                    isLogged = { true },
                    currentAuth = { 3 },
                    canDisplayProfile = { true },
                    onUnauthorized = {},
                )
            assertTrue(first)
            assertTrue(coordinator.fetchingRooms)
            assertEquals(listOf("alpha:true"), visited)

            val second =
                coordinator.refreshAll(
                    verifiedRoutes = listOf("alpha", "beta"),
                    isLogged = { true },
                    currentAuth = { 3 },
                    canDisplayProfile = { true },
                    onUnauthorized = {},
                )
            assertFalse(second)
            assertEquals(listOf("alpha:true"), visited)

            gate.complete(Unit)
            assertFalse(coordinator.fetchingRooms)
            assertEquals(listOf("alpha:true", "beta:true"), visited)
            scope.cancel()
        }

    @Test
    fun refreshAllStopsOn401AndSkipsNon401ErrorsAndAuthMismatch() =
        runTest(UnconfinedTestDispatcher()) {
            val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
            val visited = mutableListOf<String>()
            val unauthorized = mutableListOf<Int>()
            val coordinator =
                RootGroupRoomRefreshCoordinator(
                    scope = scope,
                    expectedAuth = 5,
                    refreshProfileRooms = { profile, _ ->
                        visited += profile
                        when (profile) {
                            "transient" -> throw RuntimeException("network")
                            "denied" -> throw ApiException("unauthorized", httpCode = 401)
                        }
                    },
                )

            assertFalse(
                coordinator.refreshAll(
                    verifiedRoutes = listOf("alpha"),
                    isLogged = { true },
                    currentAuth = { 6 },
                    canDisplayProfile = { true },
                    onUnauthorized = { unauthorized += it },
                ),
            )
            assertFalse(coordinator.fetchingRooms)
            assertTrue(visited.isEmpty())

            assertTrue(
                coordinator.refreshAll(
                    verifiedRoutes = listOf("hidden", "transient", "denied", "after"),
                    isLogged = { true },
                    currentAuth = { 5 },
                    canDisplayProfile = { it != "hidden" },
                    onUnauthorized = { unauthorized += it },
                ),
            )
            assertFalse(coordinator.fetchingRooms)
            assertEquals(listOf("transient", "denied"), visited)
            assertEquals(listOf(5), unauthorized)
            scope.cancel()
        }

    @Test
    fun cancelClearsFetchingRoomsAndAllowsFreshRefresh() =
        runTest(UnconfinedTestDispatcher()) {
            val scope = TestScope(UnconfinedTestDispatcher(testScheduler))
            val gate = CompletableDeferred<Unit>()
            var cancelledSeen = false
            var calls = 0
            val coordinator =
                RootGroupRoomRefreshCoordinator(
                    scope = scope,
                    expectedAuth = 1,
                    refreshProfileRooms = { _, _ ->
                        calls++
                        if (calls == 1) {
                            try {
                                gate.await()
                            } catch (cancelled: CancellationException) {
                                cancelledSeen = true
                                throw cancelled
                            }
                        }
                    },
                )

            assertTrue(
                coordinator.refreshAll(
                    verifiedRoutes = listOf("alpha"),
                    isLogged = { true },
                    currentAuth = { 1 },
                    canDisplayProfile = { true },
                    onUnauthorized = {},
                ),
            )
            assertTrue(coordinator.fetchingRooms)

            coordinator.cancel()
            assertFalse(coordinator.fetchingRooms)
            assertTrue(cancelledSeen)

            assertTrue(
                coordinator.refreshAll(
                    verifiedRoutes = listOf("alpha"),
                    isLogged = { true },
                    currentAuth = { 1 },
                    canDisplayProfile = { true },
                    onUnauthorized = {},
                ),
            )
            assertFalse(coordinator.fetchingRooms)
            assertEquals(2, calls)

            val visited = mutableListOf<String>()
            val revokedCoordinator =
                RootGroupRoomRefreshCoordinator(
                    scope = scope,
                    expectedAuth = 1,
                    refreshProfileRooms = { profile, _ ->
                        visited += profile
                        if (profile == "alpha") {
                            throw NativeGatewayRpcException(4003, "permission_denied")
                        }
                    },
                )
            assertTrue(
                revokedCoordinator.refreshAll(
                    verifiedRoutes = listOf("alpha", "beta"),
                    isLogged = { true },
                    currentAuth = { 1 },
                    canDisplayProfile = { true },
                    onUnauthorized = {},
                ),
            )
            assertFalse(revokedCoordinator.fetchingRooms)
            assertEquals(listOf("alpha", "beta"), visited)
            scope.cancel()
        }
}
