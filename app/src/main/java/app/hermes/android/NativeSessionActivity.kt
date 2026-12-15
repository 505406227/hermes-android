package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal enum class NativeSessionActivity {
    Starting,
    Working,
    Waiting,
    Idle,
}

internal data class NativeSessionActivitySnapshot(
    val states: Map<String, NativeSessionActivity>,
    val changeEvents: Boolean,
)

/** One foreground lease and one serial reader for the profile's activity snapshot. */
internal suspend fun NativeGateway.watchSessionActivity(
    expectedAuthentication: Long = authenticationGeneration,
    isRelevant: (String) -> Boolean = { true },
    onSnapshot: (NativeSessionActivitySnapshot?) -> Unit,
) {
    var delayAfterFailure = 1_000L
    while (expectedAuthentication == authenticationGeneration) {
        try {
            val connection = open(expectedAuthentication, receivePrompts = false)
            try {
                coroutineScope {
                    // Changes for the directory go through directoryChanges; the lease never keeps an unread inbox.
                    val draining = launch { connection.events.consumeEach {} }
                    try {
                        while (expectedAuthentication == authenticationGeneration) {
                            val payload = connection.call("session.active_list", JSONObject())
                            val snapshot = readActivitySnapshot(payload, connection.capabilities.changeEvents)
                            if (expectedAuthentication != authenticationGeneration) break
                            onSnapshot(snapshot)
                            delayAfterFailure = 1_000L
                            connection.waitForActivityRefresh(snapshot, isRelevant)
                        }
                    } catch (failure: NativeGatewayRpcException) {
                        if (failure.code != -32601 && failure.reason !in setOf("unknown_method", "permission_denied")) throw failure
                        if (expectedAuthentication == authenticationGeneration) onSnapshot(null)
                        // Keep the socket and its directory notifications, then probe on a new connection.
                        throw connection.ended.await()
                    } finally {
                        draining.cancel()
                    }
                }
            } finally {
                connection.close()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (expectedAuthentication != authenticationGeneration) return
            if (failure is ApiException && failure.httpCode == 401) throw failure
            onSnapshot(null)
            delay(delayAfterFailure)
            delayAfterFailure = (delayAfterFailure * 2L).coerceAtMost(30_000L)
        }
    }
}

private suspend fun NativeGatewayConnection.waitForActivityRefresh(
    snapshot: NativeSessionActivitySnapshot,
    isRelevant: (String) -> Boolean,
) {
    val busy =
        snapshot.states.any { (sessionId, state) ->
            (state == NativeSessionActivity.Starting || state == NativeSessionActivity.Working) && isRelevant(sessionId)
        }
    val interval =
        when {
            snapshot.changeEvents -> 30_000L
            busy -> 5_000L
            else -> 15_000L
        }
    val hint = withTimeoutOrNull(interval) { activity.receiveCatching() } ?: return
    if (hint.isClosed) throw ended.await()
    delay(400L)
    if (activity.tryReceive().isClosed) throw ended.await()
}

internal fun readActivitySnapshot(
    payload: JSONObject,
    changeEvents: Boolean,
): NativeSessionActivitySnapshot {
    val rows = payload.optJSONArray("sessions") ?: throw invalidActivitySnapshot()
    val states =
        buildMap {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: throw invalidActivitySnapshot()
                val sessionId = (row.opt("id") as? String)?.takeIf(String::isNotBlank) ?: throw invalidActivitySnapshot()
                val state =
                    when (row.opt("status")) {
                        "starting" -> NativeSessionActivity.Starting
                        "working" -> NativeSessionActivity.Working
                        "waiting" -> NativeSessionActivity.Waiting
                        "idle" -> NativeSessionActivity.Idle
                        else -> throw invalidActivitySnapshot()
                    }
                if (containsKey(sessionId)) throw invalidActivitySnapshot()
                put(sessionId, state)
            }
        }
    return NativeSessionActivitySnapshot(states, changeEvents)
}

private fun invalidActivitySnapshot() = ApiException("会话状态格式不对", retryable = true)
