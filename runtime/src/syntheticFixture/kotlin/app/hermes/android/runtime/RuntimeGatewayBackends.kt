package app.hermes.android.runtime

/**
 * Debug-only fixture backend factory for dual-UID IPC, revocation, and stop verification.
 *
 * Wired solely into the `debug` sourceSet when `-PenableStandaloneRuntimeSyntheticFixture=true` is
 * explicitly passed, and double-guarded by [BuildConfig.DEBUG]. Never compiled into `main` or
 * `release`.
 */
internal object RuntimeGatewayBackends {
    fun create(
        home: String,
        ticketValidator: (token: String, requireSocket: Boolean) -> AuthenticatedTicket?,
    ): RuntimeGatewayBackend? =
        if (BuildConfig.DEBUG) {
            LoopbackNativeGatewayHost(home, ticketValidator)
        } else {
            null
        }
}
