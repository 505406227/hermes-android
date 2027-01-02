package app.hermes.android

import android.content.Context
import java.io.IOException

/** Snapshot of the opt-in standalone runtime availability and provider readiness. */
internal data class StandaloneRuntimeStatus(
    val packageInstalled: Boolean,
    val signatureTrusted: Boolean,
    val optInEnabled: Boolean,
    val active: Boolean,
    val hasApiKeyProvider: Boolean,
    val oauthOnlyProviders: Boolean,
)

/** Typed failure raised when the standalone runtime cannot be started. */
internal class StandaloneRuntimeStartFailure(
    val reason: String,
    cause: Throwable? = null,
) : IOException(reason, cause) {
    companion object {
        const val REASON_NOT_OPTED_IN = "not_opted_in"
        const val REASON_RUNTIME_NOT_INSTALLED = "runtime_not_installed"
        const val REASON_SIGNATURE_UNTRUSTED = "signature_untrusted"
        const val REASON_NO_API_KEY_PROVIDER = "no_api_key_provider"
        const val REASON_OAUTH_ONLY_UNSUPPORTED = "oauth_only_unsupported"
        const val REASON_CONNECT_FAILED = "connect_failed"
        const val REASON_START_FAILED = "start_failed"
        const val REASON_STALE_SESSION = "stale_session"
    }
}

/** Contract exposed to `:app` UI without leaking `:runtime-contract` into default builds. */
internal interface StandaloneRuntimeLauncher {
    fun status(context: Context): StandaloneRuntimeStatus

    fun currentOptInGeneration(): Long

    fun setOptIn(
        context: Context,
        enabled: Boolean,
    )

    suspend fun startAndOpenAccess(
        context: Context,
        expectedOptInGeneration: Long? = null,
        onPhase: (PhoneStartupPhase) -> Unit,
    ): PhoneAccess

    fun stopActive(context: Context)

    fun stopSessionForAccess(
        context: Context,
        access: PhoneAccess,
    )
}
