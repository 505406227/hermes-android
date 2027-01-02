package app.hermes.android.runtime

import android.content.Context
import app.hermes.android.runtime.contract.RuntimeStartConfig

/**
 * Debug-only fixture backend factory for dual-UID IPC, revocation, and stop verification.
 *
 * Wired solely into the `debug` sourceSet when `-PenableStandaloneRuntimeSyntheticFixture=true` is
 * explicitly passed, and double-guarded by [BuildConfig.DEBUG]. Never compiled into `main` or
 * `release`.
 */
internal object RuntimeGatewayBackends {
    fun create(
        @Suppress("UNUSED_PARAMETER")
        context: Context,
        home: String,
        @Suppress("UNUSED_PARAMETER")
        startConfig: RuntimeStartConfig?,
        ticketValidator: (token: String, requireSocket: Boolean) -> AuthenticatedTicket?,
        @Suppress("UNUSED_PARAMETER")
        ticketConsumer: (token: String, requireSocket: Boolean) -> ConsumedTicket?,
        @Suppress("UNUSED_PARAMETER")
        authActiveCheck: (AuthenticatedTicket) -> Boolean,
    ): RuntimeGatewayBackend? =
        if (BuildConfig.DEBUG) {
            LoopbackNativeGatewayHost(home, ticketValidator)
        } else {
            null
        }
}
