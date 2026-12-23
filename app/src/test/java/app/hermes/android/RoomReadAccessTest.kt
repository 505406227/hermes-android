package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomReadAccessTest {
    private val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
    private val routes = MutableStateFlow(wifi)
    private val owner = ServiceAvailability(routes = routes)
    private val alpha = PhoneProfileAccess()
    private val first = JSONObject().put("room_id", "first")
    private val second = JSONObject().put("room_id", "second")

    @Test
    fun sameNamedRoomsInOtherAccountsAndOtherBotsDoNotInheritAServerWait() =
        runTest {
            val blocked = owner.groupTarget("groups.state", "a", first)
            owner.begin(blocked).failure(ServiceIssue.SERVER, 120_000)
            val other = ServiceAvailability(routes = routes)
            val calls = mutableListOf<String>()

            fun reader(
                forOwner: ServiceAvailability,
                profile: String,
                manual: Boolean = false,
            ) = RoomReadAccess(forOwner, profile, alpha, manual).restrict { method, _ ->
                calls += method
                JSONObject()
            }
            val auto = reader(owner, "a")
            assertTrue(runCatching { auto("groups.state", first) }.exceptionOrNull() is ServiceReadDeferred)
            assertTrue(runCatching { reader(owner, "a", true)("groups.state", first) }.exceptionOrNull() is ServiceReadDeferred)
            auto("groups.state", second)
            auto("groups.log", first)
            reader(other, "a")("groups.state", first)
            reader(owner, "b")("groups.state", first)
            val confirmation = JSONObject().put("room_id", "first").put("include_disbanded", true)
            assertNotEquals(blocked, owner.groupTarget("groups.state", "a", confirmation))
            auto("groups.state", confirmation)
            assertTrue(runCatching { auto("groups.send", first) }.isFailure)
            assertEquals(listOf("groups.state", "groups.log", "groups.state", "groups.state", "groups.state"), calls)
        }

    @Test
    fun revocationOrNetworkChangesWhileWaitingCannotPublishALateRoom() =
        runTest {
            val access = RoomReadAccess(owner, "a", alpha, manual = false)
            val afterRevoke =
                access.restrict { _, _ ->
                    alpha.revoke()
                    JSONObject()
                }
            assertTrue(runCatching { afterRevoke("groups.state", first) }.exceptionOrNull() is CancellationException)
            assertTrue(runCatching { access.beforeOpen(null) }.exceptionOrNull() is CancellationException)
            val active = RoomReadAccess(owner, "a", PhoneProfileAccess(), manual = false)
            val afterHandoff =
                active.restrict { _, _ ->
                    routes.value = wifi.transition(NetworkEnvironment(RouteKind.MOBILE), true)
                    JSONObject()
                }
            assertTrue(runCatching { afterHandoff("groups.log", first) }.exceptionOrNull() is ServiceReadDeferred)
            routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), true)
            val local = ServiceAvailability(local = true, routes = routes)
            RoomReadAccess(local, "a", PhoneProfileAccess(), manual = false).beforeOpen(setOf("first"))
            assertFalse(owner.mayRead(owner.groupTarget("groups.state", "a", first)))
        }

    @Test
    fun hintsKeepDistinctRoomsAndNewChangesDuringAnActiveRefresh() =
        runTest {
            val seen = mutableListOf<String?>()
            val reads = mutableListOf<Set<String>>()
            flow {
                emit(GroupChangeHint("b", 1, "foreign", setOf("first")))
                emit(GroupChangeHint("a", 1, "1", setOf("first")))
                emit(GroupChangeHint("a", 1, "2", setOf("first", "second")))
                emit(GroupChangeHint("a", 1, "3", setOf("second")))
                delay(200)
                emit(GroupChangeHint("a", 1, "4", emptySet()))
                emit(GroupChangeHint("a", 1, "5", setOf("second")))
            }.collectRoomRefreshes("a", { seen += it.broadcastId }) {
                reads += it
                delay(350)
            }
            assertEquals(listOf("1", "2", "3", "4", "5"), seen)
            assertEquals(listOf(setOf("first", "second"), emptySet(), setOf("second")), reads)
        }
}
