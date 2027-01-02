package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

internal const val TERMUX_COMPANION_PREFS = "termux_companion_gateway"
internal const val TERMUX_COMPANION_CREDENTIAL_PREFS = "termux_companion_credentials"

/**
 * Persisted opt-in configuration for a user-managed Companion Termux Hermes Gateway.
 *
 * Strictly isolated from [DashboardServerStore]. Never stores passwords, access tokens,
 * refresh tokens, or Termux `RUN_COMMAND` grants.
 */
internal data class TermuxCompanionConfig(
    val endpointUrl: String? = null,
    val enabled: Boolean = false,
    val explicitAuthConfirmed: Boolean = false,
    val launchManagementOptIn: Boolean = false,
)

internal class TermuxCompanionStore internal constructor(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(TERMUX_COMPANION_PREFS, Context.MODE_PRIVATE),
    )

    private fun safeString(key: String): String? =
        try {
            prefs.getString(key, null)
        } catch (_: ClassCastException) {
            null
        }

    private fun safeBoolean(key: String): Boolean =
        try {
            prefs.getBoolean(key, false)
        } catch (_: ClassCastException) {
            false
        }

    fun read(): TermuxCompanionConfig =
        synchronized(prefs) {
            val rawEndpoint = safeString(KEY_ENDPOINT)
            val validated =
                rawEndpoint?.let { raw ->
                    validateTermuxLoopbackEndpoint(
                        rawUrl = raw,
                        hasExplicitEndpointAuth = true,
                        authConfiguredForOrigin = true,
                    ) as? TermuxEndpointValidation.Accepted
                }
            if (rawEndpoint != null && validated == null) {
                prefs.edit {
                    remove(KEY_ENDPOINT)
                    putBoolean(KEY_ENABLED, false)
                    putBoolean(KEY_AUTH_CONFIRMED, false)
                    putBoolean(KEY_LAUNCH_OPT_IN, false)
                }
                return@synchronized TermuxCompanionConfig()
            }
            val canonical = validated?.origin?.toString()
            TermuxCompanionConfig(
                endpointUrl = canonical,
                enabled = canonical != null && safeBoolean(KEY_ENABLED),
                explicitAuthConfirmed = canonical != null && safeBoolean(KEY_AUTH_CONFIRMED),
                launchManagementOptIn = safeBoolean(KEY_LAUNCH_OPT_IN),
            )
        }

    fun save(
        accepted: TermuxEndpointValidation.Accepted,
        enabled: Boolean,
        explicitAuthConfirmed: Boolean,
    ) {
        synchronized(prefs) {
            val previousEndpoint = safeString(KEY_ENDPOINT)
            val newEndpoint = accepted.origin.toString()
            prefs.edit(commit = true) {
                putString(KEY_ENDPOINT, newEndpoint)
                putBoolean(KEY_ENABLED, enabled)
                putBoolean(KEY_AUTH_CONFIRMED, explicitAuthConfirmed)
                if (previousEndpoint != null && previousEndpoint != newEndpoint) {
                    putBoolean(KEY_LAUNCH_OPT_IN, false)
                }
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        synchronized(prefs) {
            prefs.edit(commit = true) {
                putBoolean(KEY_ENABLED, enabled)
            }
        }
    }

    fun setLaunchManagementOptIn(optIn: Boolean) {
        synchronized(prefs) {
            prefs.edit(commit = true) {
                putBoolean(KEY_LAUNCH_OPT_IN, optIn)
            }
        }
    }

    fun clear() {
        synchronized(prefs) {
            prefs.edit(commit = true) {
                remove(KEY_ENDPOINT)
                putBoolean(KEY_ENABLED, false)
                putBoolean(KEY_AUTH_CONFIRMED, false)
                putBoolean(KEY_LAUNCH_OPT_IN, false)
            }
        }
    }

    private companion object {
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_ENABLED = "enabled"
        const val KEY_AUTH_CONFIRMED = "explicit_auth_confirmed"
        const val KEY_LAUNCH_OPT_IN = "launch_management_opt_in"
    }
}
