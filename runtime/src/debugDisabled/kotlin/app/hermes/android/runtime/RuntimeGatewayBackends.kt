package app.hermes.android.runtime

/**
 * Default debug backend factory — fail-closed when the synthetic fixture flag is not enabled.
 *
 * Ensures normal flags such as `-PenableStandaloneRuntime=true` never compile or start a
 * synthetic gateway instance. Returns `null` (`gateway_engine_unconfigured`) until the real Hermes
 * engine is wired without duplicating upstream.
 */
internal object RuntimeGatewayBackends {
    fun create(
        home: String,
        ticketValidator: (token: String, requireSocket: Boolean) -> AuthenticatedTicket?,
    ): RuntimeGatewayBackend? = null
}
