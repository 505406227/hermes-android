package app.hermes.android.runtime

import android.content.Context
import app.hermes.android.runtime.contract.RuntimeStartConfig

/**
 * Release backend factory instantiating the real PRoot + Hermes engine backend.
 *
 * Fails closed with `missing_start_config` when `TX_START_GATEWAY` omits [startConfig]. Synthetic
 * fixtures are excluded from the `release` sourceSet at compile time.
 */
internal object RuntimeGatewayBackends {
    fun create(
        context: Context,
        home: String,
        startConfig: RuntimeStartConfig?,
        @Suppress("UNUSED_PARAMETER")
        ticketValidator: (token: String, requireSocket: Boolean) -> AuthenticatedTicket?,
        ticketConsumer: (token: String, requireSocket: Boolean) -> ConsumedTicket?,
        authActiveCheck: (AuthenticatedTicket) -> Boolean,
    ): RuntimeGatewayBackend? {
        val config =
            startConfig
                ?: throw SecurityException("Standalone runtime denied: missing_start_config")
        return ProotRuntimeGatewayBackend(
            appContext = context.applicationContext,
            home = home,
            startConfig = config,
            ticketConsumer = ticketConsumer,
            authActiveCheck = authActiveCheck,
        )
    }
}
