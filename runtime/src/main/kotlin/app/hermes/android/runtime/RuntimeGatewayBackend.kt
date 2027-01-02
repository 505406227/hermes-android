package app.hermes.android.runtime

/** Authenticated ticket identity bound to a grant and generation inside `:runtime`. */
internal data class AuthenticatedTicket(
    val grantId: String,
    val generation: Long,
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
 * Production (`release`) and default `debug` builds bind a fail-closed stub until the real Hermes
 * engine is wired without duplicating upstream. Only explicit debug fixture builds supply a test
 * fixture for dual-UID IPC, revocation, and stop verification.
 */
internal interface RuntimeGatewayBackend {
    val home: String

    fun isRunning(): Boolean

    fun start(): Int

    fun stats(): GatewayRuntimeStats

    fun revokeConnections(
        targetGrantId: String,
        minGeneration: Long,
        enforceMinGeneration: Boolean,
    )

    fun stopAndAwait(): GatewayRuntimeStats
}
