package app.hermes.android

import kotlinx.coroutines.CancellationException

internal enum class CapabilitySupport {
    UNKNOWN,
    SUPPORTED,
    UNSUPPORTED,
}

internal enum class CapabilityErrorDisposition {
    Unsupported,
    ResourceNotFound,
    PermissionDenied,
    Unauthorized,
    ConflictOrBusy,
    Transient,
}

internal data class GatewayCapabilityKey(
    val dashboardOrigin: String,
    val accountKey: String,
    val authGeneration: Long,
    val canonicalProfile: String,
    val connectionGeneration: Long,
    val methodOrEndpoint: String,
    val configKey: String? = null,
    val sessionId: String? = null,
    val currentModel: String? = null,
)

internal data class CachedServiceTierState(
    val value: String?,
    val options: List<String>,
) {
    val canToggleFast: Boolean get() = "fast" in options
}

internal sealed interface CachedProbeResult<out T> {
    data class Available<T>(
        val value: T,
    ) : CachedProbeResult<T>

    data object Unsupported : CachedProbeResult<Nothing>

    data class ResourceUnavailable(
        val reason: String,
    ) : CachedProbeResult<Nothing>

    data class Denied(
        val reason: String,
    ) : CachedProbeResult<Nothing>

    data class TransientFailure(
        val error: Exception,
    ) : CachedProbeResult<Nothing>
}

/**
 * Low-overhead capability cache scoped by origin, account, auth generation, canonical profile,
 * physical connection generation, method/endpoint, and optional config/session/model keys.
 */
internal class GatewayCapabilityCache {
    private val lock = Any()
    private val entries = LinkedHashMap<GatewayCapabilityKey, CapabilitySupport>()
    private val serviceTierEntries = LinkedHashMap<GatewayCapabilityKey, CachedServiceTierState>()

    fun support(key: GatewayCapabilityKey): CapabilitySupport = synchronized(lock) { entries[key] ?: CapabilitySupport.UNKNOWN }

    fun markSupported(key: GatewayCapabilityKey) {
        synchronized(lock) {
            evictIfFull(entries)
            entries[key] = CapabilitySupport.SUPPORTED
        }
    }

    fun markUnsupported(key: GatewayCapabilityKey) {
        synchronized(lock) {
            evictIfFull(entries)
            entries[key] = CapabilitySupport.UNSUPPORTED
        }
    }

    fun recordServiceTier(
        key: GatewayCapabilityKey,
        state: CachedServiceTierState,
    ) {
        synchronized(lock) {
            evictIfFull(entries)
            evictIfFull(serviceTierEntries)
            entries[key] = CapabilitySupport.SUPPORTED
            serviceTierEntries[key] = state
        }
    }

    fun cachedServiceTier(key: GatewayCapabilityKey): CachedServiceTierState? = synchronized(lock) { serviceTierEntries[key] }

    fun invalidateSessionModel(
        dashboardOrigin: String,
        accountKey: String,
        authGeneration: Long,
        canonicalProfile: String,
        sessionId: String,
    ) {
        synchronized(lock) {
            entries.keys.removeAll { key ->
                key.dashboardOrigin == dashboardOrigin &&
                    key.accountKey == accountKey &&
                    key.authGeneration == authGeneration &&
                    key.canonicalProfile == canonicalProfile &&
                    key.sessionId == sessionId &&
                    key.configKey == "service_tier"
            }
            serviceTierEntries.keys.removeAll { key ->
                key.dashboardOrigin == dashboardOrigin &&
                    key.accountKey == accountKey &&
                    key.authGeneration == authGeneration &&
                    key.canonicalProfile == canonicalProfile &&
                    key.sessionId == sessionId
            }
        }
    }

    fun invalidateConnection(
        canonicalProfile: String,
        connectionGeneration: Long,
    ) {
        synchronized(lock) {
            entries.keys.removeAll { it.canonicalProfile == canonicalProfile && it.connectionGeneration == connectionGeneration }
            serviceTierEntries.keys.removeAll {
                it.canonicalProfile == canonicalProfile && it.connectionGeneration == connectionGeneration
            }
        }
    }

    fun invalidateProfile(canonicalProfile: String) {
        synchronized(lock) {
            entries.keys.removeAll { it.canonicalProfile == canonicalProfile }
            serviceTierEntries.keys.removeAll { it.canonicalProfile == canonicalProfile }
        }
    }

    fun invalidateAuthGeneration(authGeneration: Long) {
        synchronized(lock) {
            entries.keys.removeAll { it.authGeneration != authGeneration }
            serviceTierEntries.keys.removeAll { it.authGeneration != authGeneration }
        }
    }

    fun invalidateAccount(accountKey: String) {
        synchronized(lock) {
            entries.keys.removeAll { it.accountKey == accountKey }
            serviceTierEntries.keys.removeAll { it.accountKey == accountKey }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            entries.clear()
            serviceTierEntries.clear()
        }
    }

    suspend fun <T> probeWsOnce(
        key: GatewayCapabilityKey,
        contract: NativeChatContract,
        operation: String? = null,
        call: suspend () -> T,
    ): CachedProbeResult<T> {
        if (!isContractPermitted(contract, key.methodOrEndpoint)) {
            return CachedProbeResult.Unsupported
        }
        if (support(key) == CapabilitySupport.UNSUPPORTED) {
            return CachedProbeResult.Unsupported
        }
        return try {
            val value = call()
            markSupported(key)
            CachedProbeResult.Available(value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NativeGatewayRpcException) {
            when (classifyWsError(key.methodOrEndpoint, error, key.configKey, operation)) {
                CapabilityErrorDisposition.Unsupported -> {
                    markUnsupported(key)
                    CachedProbeResult.Unsupported
                }
                CapabilityErrorDisposition.ResourceNotFound ->
                    CachedProbeResult.ResourceUnavailable(error.reason.ifBlank { "not_found" })
                CapabilityErrorDisposition.PermissionDenied ->
                    CachedProbeResult.Denied(error.reason.ifBlank { "permission_denied" })
                CapabilityErrorDisposition.Unauthorized,
                CapabilityErrorDisposition.ConflictOrBusy,
                CapabilityErrorDisposition.Transient,
                -> CachedProbeResult.TransientFailure(error)
            }
        } catch (error: ApiException) {
            when (error.httpCode) {
                401 -> throw error
                403 -> CachedProbeResult.Denied(error.message.orEmpty().ifBlank { "permission_denied" })
                else -> CachedProbeResult.TransientFailure(error)
            }
        } catch (error: Exception) {
            CachedProbeResult.TransientFailure(error)
        }
    }

    suspend fun <T> probeHttpOnce(
        key: GatewayCapabilityKey,
        resourceScoped: Boolean,
        call: suspend () -> T,
    ): CachedProbeResult<T> {
        if (support(key) == CapabilitySupport.UNSUPPORTED) {
            return CachedProbeResult.Unsupported
        }
        return try {
            val value = call()
            markSupported(key)
            CachedProbeResult.Available(value)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            when (classifyHttpError(error.httpCode, resourceScoped)) {
                CapabilityErrorDisposition.Unsupported -> {
                    markUnsupported(key)
                    CachedProbeResult.Unsupported
                }
                CapabilityErrorDisposition.ResourceNotFound ->
                    CachedProbeResult.ResourceUnavailable(error.message.orEmpty().ifBlank { "资源不存在" })
                CapabilityErrorDisposition.PermissionDenied ->
                    CachedProbeResult.Denied(error.message.orEmpty().ifBlank { "没有权限" })
                CapabilityErrorDisposition.Unauthorized -> throw error
                CapabilityErrorDisposition.ConflictOrBusy,
                CapabilityErrorDisposition.Transient,
                -> CachedProbeResult.TransientFailure(error)
            }
        } catch (error: Exception) {
            CachedProbeResult.TransientFailure(error)
        }
    }

    private fun evictIfFull(map: LinkedHashMap<GatewayCapabilityKey, *>) {
        if (map.size >= MAX_CACHE_ENTRIES) {
            val iterator = map.entries.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    companion object {
        private const val MAX_CACHE_ENTRIES = 512

        private val neverStartupProbe =
            setOf(
                "inbox.read",
                "prompt.btw",
                "groups.continue",
                "groups.members.update",
                "groups.context",
                "session.mutate",
                "config.set",
                "prompt.resume_queue",
                "POST /api/cron/jobs/{id}/cancel",
                "PATCH /api/sessions/{id}",
                "DELETE /api/sessions/{id}",
            )

        private val authorityOnlyMethods =
            setOf(
                "session.mutate",
                "config.get",
                "config.set",
                "prompt.btw",
                "session.context_breakdown",
                "session.stats",
                "prompt.resume_queue",
                "inbox.list",
                "inbox.read",
                "session.worktrees",
                "subagent.roster",
                "bot_delivery.list",
            )

        fun isStartupProbeSafe(methodOrEndpoint: String): Boolean =
            methodOrEndpoint !in neverStartupProbe &&
                !methodOrEndpoint.startsWith("POST ") &&
                !methodOrEndpoint.startsWith("PUT ") &&
                !methodOrEndpoint.startsWith("PATCH ") &&
                !methodOrEndpoint.startsWith("DELETE ")

        fun isContractPermitted(
            contract: NativeChatContract,
            method: String,
        ): Boolean {
            if (contract == NativeChatContract.SessionAuthority) return true
            return method !in authorityOnlyMethods && !method.startsWith("groups.")
        }

        fun classifyWsError(
            method: String,
            error: NativeGatewayRpcException,
            configKey: String? = null,
            operation: String? = null,
        ): CapabilityErrorDisposition {
            if (error.code == -32601 || error.reason in setOf("method_not_found", "unknown_method")) {
                return CapabilityErrorDisposition.Unsupported
            }
            if (error.code == 4003 || error.reason in setOf("permission_denied", "profile_mismatch", "profile_not_found")) {
                return CapabilityErrorDisposition.PermissionDenied
            }
            if (method == "config.get" && configKey in setOf("service_tier", "reasoning") && error.reason == "invalid_params") {
                return CapabilityErrorDisposition.Unsupported
            }
            if (method == "session.mutate" && operation == "rewind" && error.reason in setOf("invalid_params", "compacted")) {
                return CapabilityErrorDisposition.ResourceNotFound
            }
            if (error.reason in setOf("revision_conflict", "stale_generation", "session_busy")) {
                return CapabilityErrorDisposition.ConflictOrBusy
            }
            if (error.reason == "not_found") {
                return CapabilityErrorDisposition.ResourceNotFound
            }
            return CapabilityErrorDisposition.Transient
        }

        fun classifyWsException(
            method: String,
            error: Exception,
            configKey: String? = null,
            operation: String? = null,
        ): CachedProbeResult<Nothing> =
            when (error) {
                is CancellationException -> throw error
                is ApiException ->
                    when (error.httpCode) {
                        401 -> throw error
                        403 -> CachedProbeResult.Denied(error.message.orEmpty().ifBlank { "permission_denied" })
                        else -> CachedProbeResult.TransientFailure(error)
                    }
                is NativeGatewayRpcException ->
                    when (classifyWsError(method, error, configKey, operation)) {
                        CapabilityErrorDisposition.Unsupported -> CachedProbeResult.Unsupported
                        CapabilityErrorDisposition.ResourceNotFound ->
                            CachedProbeResult.ResourceUnavailable(error.reason.ifBlank { "not_found" })
                        CapabilityErrorDisposition.PermissionDenied ->
                            CachedProbeResult.Denied(error.reason.ifBlank { "permission_denied" })
                        CapabilityErrorDisposition.Unauthorized,
                        CapabilityErrorDisposition.ConflictOrBusy,
                        CapabilityErrorDisposition.Transient,
                        -> CachedProbeResult.TransientFailure(error)
                    }
                else -> CachedProbeResult.TransientFailure(error)
            }

        fun classifyHttpError(
            httpCode: Int,
            resourceScoped: Boolean,
        ): CapabilityErrorDisposition =
            when (httpCode) {
                401 -> CapabilityErrorDisposition.Unauthorized
                403 -> CapabilityErrorDisposition.PermissionDenied
                405, 501 -> CapabilityErrorDisposition.Unsupported
                404 ->
                    if (resourceScoped) {
                        CapabilityErrorDisposition.ResourceNotFound
                    } else {
                        CapabilityErrorDisposition.Unsupported
                    }
                409 -> CapabilityErrorDisposition.ConflictOrBusy
                else -> CapabilityErrorDisposition.Transient
            }
    }
}
