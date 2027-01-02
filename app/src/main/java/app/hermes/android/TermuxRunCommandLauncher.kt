package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.core.content.ContextCompat
import okhttp3.HttpUrl

internal const val TERMUX_PACKAGE = "com.termux"
internal const val TERMUX_RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"
internal const val TERMUX_RUN_COMMAND_ACTION = "com.termux.RUN_COMMAND"
internal const val TERMUX_RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
internal const val TERMUX_USR_BIN_PREFIX = "/data/data/com.termux/files/usr/bin/"
internal const val TERMUX_EXTRA_RUN_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
internal const val TERMUX_EXTRA_RUN_COMMAND_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
internal const val TERMUX_EXTRA_RUN_COMMAND_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
internal const val TERMUX_RUN_COMMAND_GRANT_TTL_MS = 60_000L

internal data class TermuxRunCommandCapability(
    val termuxInstalled: Boolean,
    val hasRunCommandPermission: Boolean,
)

internal data class TermuxRunCommandScope(
    val userId: String,
    val botScope: String,
    val deviceId: String,
)

internal data class TermuxRunCommandIntentSpec(
    val action: String,
    val targetPackage: String,
    val targetService: String,
    val commandPath: String,
    val arguments: List<String>,
    val background: Boolean,
)

internal sealed interface TermuxRunCommandDispatchResult {
    /** Hand-off to Termux `RunCommandService` succeeded; does not report exit status or verify connectivity. */
    data class Dispatched(
        val action: TermuxGatewayAction,
    ) : TermuxRunCommandDispatchResult

    data class Denied(
        val reason: TermuxLaunchDenial,
    ) : TermuxRunCommandDispatchResult

    data class InvalidEndpoint(
        val reason: TermuxEndpointRejection,
    ) : TermuxRunCommandDispatchResult

    data object TermuxNotInstalled : TermuxRunCommandDispatchResult

    data object PermissionRequired : TermuxRunCommandDispatchResult

    data class ExternalAppsOrBackgroundBlocked(
        val detail: String?,
    ) : TermuxRunCommandDispatchResult
}

internal fun inspectTermuxRunCommandCapability(context: Context): TermuxRunCommandCapability {
    val termuxInstalled =
        try {
            context.packageManager.getPackageInfo(
                TERMUX_PACKAGE,
                PackageManager.PackageInfoFlags.of(0L),
            )
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    val hasRunCommandPermission =
        ContextCompat.checkSelfPermission(
            context,
            TERMUX_RUN_COMMAND_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED
    return TermuxRunCommandCapability(
        termuxInstalled = termuxInstalled,
        hasRunCommandPermission = hasRunCommandPermission,
    )
}

internal fun buildAppDetailsSettingsIntent(context: Context): Intent =
    Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    )

internal fun formatTermuxGatewayCommand(action: TermuxGatewayAction): String =
    when (action) {
        TermuxGatewayAction.START_GATEWAY -> "hermes gateway start"
        TermuxGatewayAction.CHECK_STATUS -> "hermes gateway status"
    }

internal fun buildTermuxRunCommandIntentSpec(decision: TermuxLaunchDecision.Permitted): TermuxRunCommandIntentSpec =
    TermuxRunCommandIntentSpec(
        action = TERMUX_RUN_COMMAND_ACTION,
        targetPackage = TERMUX_PACKAGE,
        targetService = TERMUX_RUN_COMMAND_SERVICE,
        commandPath = "$TERMUX_USR_BIN_PREFIX${decision.executable}",
        arguments = decision.arguments,
        background = true,
    )

internal fun buildTermuxRunCommandIntent(decision: TermuxLaunchDecision.Permitted): Intent {
    val spec = buildTermuxRunCommandIntentSpec(decision)
    return Intent(spec.action).apply {
        component = ComponentName(spec.targetPackage, spec.targetService)
        putExtra(TERMUX_EXTRA_RUN_COMMAND_PATH, spec.commandPath)
        putExtra(TERMUX_EXTRA_RUN_COMMAND_ARGUMENTS, spec.arguments.toTypedArray())
        putExtra(TERMUX_EXTRA_RUN_COMMAND_BACKGROUND, spec.background)
    }
}

/**
 * Dispatches an allowlisted Companion Termux lifecycle command through `RUN_COMMAND`.
 *
 * Authorization is always delegated to [TermuxGatewayLaunchPolicy.authorize]. Fails closed when
 * denied, Termux is missing, permission is missing, or Termux/OS blocks background execution.
 * Never accepts raw shell strings and never retries automatically. Returning
 * [TermuxRunCommandDispatchResult.Dispatched] only confirms hand-off to Termux `RunCommandService`
 * in the background; it does not report exit status or verify connectivity.
 */
internal fun dispatchTermuxGatewayAction(
    context: Context,
    action: TermuxGatewayAction,
    grant: TermuxRunCommandGrant?,
    userId: String,
    botScope: String,
    deviceId: String,
    targetOrigin: HttpUrl,
    nowEpochMs: Long,
    capabilityProvider: () -> TermuxRunCommandCapability = { inspectTermuxRunCommandCapability(context) },
    serviceStarter: (Intent) -> Boolean = { context.startService(it) != null },
): TermuxRunCommandDispatchResult {
    val decision =
        TermuxGatewayLaunchPolicy.authorize(
            action = action,
            grant = grant,
            userId = userId,
            botScope = botScope,
            deviceId = deviceId,
            targetOrigin = targetOrigin,
            nowEpochMs = nowEpochMs,
        )
    val permitted =
        when (decision) {
            is TermuxLaunchDecision.Denied -> return TermuxRunCommandDispatchResult.Denied(decision.reason)
            is TermuxLaunchDecision.Permitted -> decision
        }
    val capability = capabilityProvider()
    if (!capability.termuxInstalled) {
        return TermuxRunCommandDispatchResult.TermuxNotInstalled
    }
    if (!capability.hasRunCommandPermission) {
        return TermuxRunCommandDispatchResult.PermissionRequired
    }
    val intent = buildTermuxRunCommandIntent(permitted)
    return try {
        if (serviceStarter(intent)) {
            TermuxRunCommandDispatchResult.Dispatched(permitted.action)
        } else {
            TermuxRunCommandDispatchResult.ExternalAppsOrBackgroundBlocked("termux_service_unavailable")
        }
    } catch (err: SecurityException) {
        TermuxRunCommandDispatchResult.ExternalAppsOrBackgroundBlocked(err.message)
    } catch (err: IllegalStateException) {
        TermuxRunCommandDispatchResult.ExternalAppsOrBackgroundBlocked(err.message)
    }
}
