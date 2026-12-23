package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Match the actual room RPC on the wire. Checking a possible disband is a distinct read. */
internal fun ServiceAvailability.groupTarget(
    method: String,
    profile: String,
    params: JSONObject,
): ServiceTarget {
    val room = (params.opt("room_id") as? String)?.takeIf { it.isNotBlank() }
    val normal = rpc(method, profile, room)
    return if (method == "groups.state" && params.optBoolean("include_disbanded") && room != null) {
        normal.copy(subject = ServiceScope.of(room, "include_disbanded"))
    } else {
        normal
    }
}

/** Never apply this to a state check in the middle of a user-authorized write. */
internal class RoomReadAccess(
    private val services: ServiceAvailability,
    private val profile: String,
    private val grant: PhoneProfileAccess,
    private val manual: Boolean,
) {
    private val socket = services.socket(profile)
    private val epoch = services.epochFor(socket)

    private fun verify() {
        if (!grant.current || !services.isCurrent(socket)) throw CancellationException("群聊的访问权限已更改")
        if (epoch != services.epochFor(socket)) throw ServiceReadDeferred(ServiceIssue.INTERRUPTED, null)
    }

    fun beforeOpen(rooms: Set<String>?) {
        verify()
        services.gatewayReads(profile).forEach { services.requireRead(it, manual) }
        if (rooms == null) {
            services.requireRead(services.rpc("groups.list", profile), manual)
        } else if (rooms.isNotEmpty() && rooms.none { services.mayRead(services.rpc("groups.state", profile, it), manual) }) {
            services.requireRead(services.rpc("groups.state", profile, rooms.first()), manual)
        }
    }

    fun restrict(read: GroupRpc): GroupRpc =
        { method, params ->
            check(method == "groups.list" || method == "groups.state" || method == "groups.log")
            verify()
            services.requireRead(services.groupTarget(method, profile, params), manual)
            read(method, params).also { verify() }
        }
}

/** Notify live chats immediately. Union queued unopened room IDs instead of dropping the last
 * distinct room in a burst, or cancelling an older request that already has a live subscriber.
 */
internal suspend fun Flow<GroupChangeHint>.collectRoomRefreshes(
    profile: String,
    notify: (GroupChangeHint) -> Unit,
    refresh: suspend (Set<String>) -> Unit,
) = coroutineScope {
    val wake = Channel<Unit>(Channel.CONFLATED)
    val rooms = linkedSetOf<String>()
    var entireList = false
    val worker =
        launch {
            for (signal in wake) {
                delay(100)
                val (full, ids) =
                    synchronized(rooms) {
                        val batch = entireList to rooms.toSet()
                        entireList = false
                        rooms.clear()
                        batch
                    }
                if (full) refresh(emptySet())
                if (ids.isNotEmpty()) refresh(ids)
            }
        }
    try {
        collect { hint ->
            if (hint.profile != profile) return@collect
            notify(hint)
            synchronized(rooms) {
                if (hint.roomIds.isEmpty()) entireList = true
                for (room in hint.roomIds) {
                    if (rooms.size >= 512) {
                        entireList = true
                        break
                    }
                    rooms.add(room)
                }
            }
            wake.trySend(Unit)
        }
    } finally {
        wake.close()
    }
    worker.join()
}
