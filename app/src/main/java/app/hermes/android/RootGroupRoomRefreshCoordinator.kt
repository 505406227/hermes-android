package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch

/**
 * Root-scoped coordinator for full `groups.list` room refreshes.
 * Lives above `if (showFeed)` so navigating Messages -> Chat -> Messages never resets
 * [fetchingRooms] or launches an overlapping refresh loop.
 */
@Stable
internal class RootGroupRoomRefreshCoordinator(
    private val scope: CoroutineScope,
    private val expectedAuth: Int,
    private val refreshProfileRooms: suspend (profile: String, manual: Boolean) -> Unit,
) {
    var fetchingRooms by mutableStateOf(false)
        private set

    private var activeJob: Job? = null

    fun refreshAll(
        verifiedRoutes: List<String>,
        isLogged: () -> Boolean,
        currentAuth: () -> Int,
        canDisplayProfile: (String) -> Boolean,
        onUnauthorized: (Int) -> Unit,
    ): Boolean {
        if (activeJob?.isActive == true || verifiedRoutes.isEmpty()) return false
        if (!isLogged() || currentAuth() != expectedAuth) return false
        val routes = verifiedRoutes.toList()
        fetchingRooms = true
        val launched =
            scope.launch(start = CoroutineStart.LAZY) {
                val job = currentCoroutineContext()[Job]
                try {
                    for (host in routes) {
                        if (!isLogged() || currentAuth() != expectedAuth) break
                        if (!canDisplayProfile(host)) continue
                        try {
                            refreshProfileRooms(host, true)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            // Other profiles can still refresh. The room store handles revoked access.
                            if (failure is ApiException && failure.httpCode == 401) {
                                onUnauthorized(expectedAuth)
                                break
                            }
                        }
                    }
                } finally {
                    if (activeJob === job) {
                        activeJob = null
                        fetchingRooms = false
                    }
                }
            }
        activeJob = launched
        launched.start()
        return true
    }

    fun cancel() {
        val job = activeJob
        activeJob = null
        fetchingRooms = false
        job?.cancel()
    }
}

/**
 * Handles opening a group room and requesting its management sheet only when the room
 * is readable and actually became the active session.
 */
internal class GroupRoomActions(
    private val groups: HostedGroups,
    private val currentAuth: () -> Int,
    private val canDisplayProfile: (String?) -> Boolean,
    private val openRoom: (HostedGroupRoom) -> Boolean,
    private val requestGroupManage: (
        roomKey: String,
        profile: String,
        authGeneration: Int,
        canRead: () -> Boolean,
    ) -> Unit,
    private val clearPendingGroupManage: () -> Unit,
) {
    fun open(room: HostedGroupRoom): Boolean = openRoom(room)

    fun settings(room: HostedGroupRoom): Boolean {
        if (!room.created || !groups.canReadRoom(room) || !canDisplayProfile(room.profile)) {
            clearPendingGroupManage()
            return false
        }
        val read = groups.captureRoomRead(room)
        val auth = currentAuth()
        val opened = openRoom(room)
        if (opened) {
            requestGroupManage(room.key, room.profile, auth, read)
        } else {
            clearPendingGroupManage()
        }
        return opened
    }
}

@Composable
internal fun rememberRootGroupRoomRefreshCoordinator(
    groups: HostedGroups,
    authGeneration: Int,
): RootGroupRoomRefreshCoordinator {
    val scope = rememberCoroutineScope()
    val coordinator =
        remember(groups, authGeneration) {
            RootGroupRoomRefreshCoordinator(
                scope = scope,
                expectedAuth = authGeneration,
                refreshProfileRooms = { profile, manual ->
                    groups.refreshRooms(profile, manual = manual)
                },
            )
        }
    DisposableEffect(coordinator) {
        onDispose { coordinator.cancel() }
    }
    return coordinator
}
