package app.hermes.android.runtime

/**
 * Release backend factory — unconditionally fail-closed.
 *
 * Synthetic gateway test fixtures are excluded from the `release` sourceSet at compile time so
 * release builds of `:runtime` cannot compile, instantiate, or respond to simulated gateway
 * requests. Returns `null` (`gateway_engine_unconfigured`) until the real Hermes engine is wired
 * without duplicating upstream.
 */
internal object RuntimeGatewayBackends {
    fun create(
        home: String,
        ticketValidator: (token: String, requireSocket: Boolean) -> AuthenticatedTicket?,
    ): RuntimeGatewayBackend? = null
}
