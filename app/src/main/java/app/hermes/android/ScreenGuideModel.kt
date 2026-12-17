package app.hermes.android

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Lives only as long as a user-started task. No ordinary chat turn or tool dispatch. */
internal class ScreenGuideModel(
    account: DashboardAccount,
    private val profile: String,
) {
    private val gateway = account.api.nativeGateway
    private val authentication = gateway.authenticationGeneration
    private val client = account.api.sessionControl(account.storage.key, GatewayCapabilityCache(), SessionWriteCoordinator())
    // prompt.btw also notifies other subscribers. Never attach the screen to an existing chat.
    private var session: String? = null
    private val createId = Api.newIdempotencyKey()

    suspend fun ask(
        input: String,
        stillAllowed: () -> Boolean,
    ): String? = coroutineScope {
        val context = currentCoroutineContext()
        fun guard() {
            context.ensureActive()
            check(authentication == gateway.authenticationGeneration && stillAllowed())
        }
        guard()
        check(profile in gateway.profileDirectory().profiles)
        val route = gateway.withProfile(profile)
        guard()
        val connection = route.open(expectedAuthentication = authentication, receivePrompts = session == null, allowSessionControl = true)
        try {
            check(connection.contract == NativeChatContract.SessionAuthority)
            val sid = attachNative(connection, session, createId, beforeSend = ::guard).sessionId
            session = sid
            val generation = route.currentConnectionGeneration
            val correlator = BtwCorrelator()
            val events = launch(start = CoroutineStart.UNDISPATCHED) {
                route.btwEvents.collect { event ->
                    if (event.profile == profile && event.sessionId == sid && event.connectionGeneration == generation) {
                        correlator.onNotification(authentication, event)
                    }
                }
            }
            try {
                val result = client.submitBtw(
                    connection, profile, sid, generation, input, correlator,
                    timeoutMillis = 35_000L, beforeSend = ::guard,
                )
                guard()
                result.answer?.takeIf { !result.pending && result.error == null }
            } finally {
                events.cancel()
            }
        } finally {
            connection.close()
        }
    }
}
