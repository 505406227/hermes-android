package app.hermes.android.runtime

/** Authenticated ticket identity bound to a grant and generation inside `:runtime`. */
internal data class AuthenticatedTicket(
    val grantId: String,
    val generation: Long,
)

/** Single-use ticket consumption result pairing client identity with the private upstream ticket. */
internal data class ConsumedTicket(
    val auth: AuthenticatedTicket,
    val upstreamTicket: String,
)

/** Snapshot of standalone runtime gateway execution and rejection counters. */
internal data class GatewayRuntimeStats(
    val gatewayRunning: Boolean,
    val activeTurnCount: Int,
    val cancelledTurnCount: Int,
    val completedTurnCount: Int,
    val revokedTicketRejects: Int,
)

/**
 * Contract for the gateway backend hosted inside `:runtime`.
 *
 * Production (`release`) and default `debug` builds bind [ProotRuntimeGatewayBackend] running the
 * real PRoot + Hermes `v1.1.2` engine behind [LoopbackTicketGatekeeper]. Only explicit debug
 * fixture builds supply the synthetic fixture for Slice 2 IPC verification.
 */
internal interface RuntimeGatewayBackend {
    val home: String

    val requiresUpstreamTicketMinting: Boolean
        get() = false

    fun isRunning(): Boolean

    fun start(): Int

    fun mintUpstreamTicket(socket: Boolean): String =
        throw UnsupportedOperationException("Upstream ticket minting is not supported")

    fun stats(): GatewayRuntimeStats

    fun revokeConnections(
        targetGrantId: String,
        minGeneration: Long,
        enforceMinGeneration: Boolean,
    )

    fun stopAndAwait(): GatewayRuntimeStats
}
