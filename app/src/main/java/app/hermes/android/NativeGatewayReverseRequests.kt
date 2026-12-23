package app.hermes.android

internal data class NativeGatewayReverseIdentity(
    val sessionId: String,
    val execution: NativeAdmission,
)

/** Necessary for restoring a known open batch after the same Dashboard login reconnects. */
internal class NativeGatewayReverseRequests {
    private val lock = Any()
    private val requests = LinkedHashMap<String, NativeGatewayReverseIdentity>()

    fun remember(
        requestId: String,
        identity: NativeGatewayReverseIdentity,
    ): Boolean = rememberAll(listOf(requestId), identity)

    /** Never evict an open owner or partly install a conflicting replay batch. */
    fun rememberAll(
        requestIds: List<String>,
        identity: NativeGatewayReverseIdentity,
    ): Boolean {
        if (identity.sessionId.isBlank() || requestIds.any(String::isBlank) || requestIds.distinct().size != requestIds.size) {
            return false
        }
        return synchronized(lock) {
            if (requestIds.any { id -> requests[id]?.let { it != identity } == true }) return false
            if (requests.size + requestIds.count { it !in requests } > 256) return false
            requestIds.forEach { requests[it] = identity }
            true
        }
    }

    fun matches(
        requestId: String,
        identity: NativeGatewayReverseIdentity,
    ): Boolean = synchronized(lock) { requests[requestId] == identity }

    fun complete(
        requestId: String,
        sessionId: String,
    ) {
        synchronized(lock) {
            if (requests[requestId]?.sessionId == sessionId) requests.remove(requestId)
        }
    }

    fun completeExecution(
        sessionId: String,
        execution: NativeAdmission,
    ) {
        synchronized(lock) {
            requests.entries.removeAll { (_, identity) -> identity.sessionId == sessionId && identity.execution == execution }
        }
    }
}

/** Keeps discarded cursors recognizable when a physical socket is replaced. */
internal class NativeGatewayReplayEpochs {
    private val lock = Any()
    private val epochs = LinkedHashMap<String, List<String>>()

    fun adopt(
        sessionId: String,
        epoch: String,
    ): List<String> =
        synchronized(lock) {
            val retired =
                epochs
                    .remove(sessionId)
                    .orEmpty()
                    .filterNot { it == epoch }
                    .takeLast(8)
            if (epochs.size >= 256) epochs.remove(epochs.keys.first())
            epochs[sessionId] = retired + epoch
            retired
        }
}
