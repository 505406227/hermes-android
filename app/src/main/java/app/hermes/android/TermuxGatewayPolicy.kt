package app.hermes.android

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Collections
import java.util.EnumSet
import java.util.Locale

private const val TERMUX_LOOPBACK_HOST = "127.0.0.1"
private const val TERMUX_MIN_PORT = 1024
private const val TERMUX_MAX_PORT = 65535
private const val HERMES_EXECUTABLE = "hermes"

private val START_GATEWAY_ARGS: List<String> = java.util.List.of("gateway", "start")
private val STOP_GATEWAY_ARGS: List<String> = java.util.List.of("gateway", "stop")
private val CHECK_STATUS_ARGS: List<String> = java.util.List.of("gateway", "status")

private fun isCanonicalTermuxLoopbackOrigin(origin: HttpUrl): Boolean =
    (origin.scheme == "http" || origin.scheme == "https") &&
        origin.host == TERMUX_LOOPBACK_HOST &&
        origin.port in TERMUX_MIN_PORT..TERMUX_MAX_PORT &&
        origin.encodedUsername.isEmpty() &&
        origin.encodedPassword.isEmpty() &&
        origin.encodedPath == "/" &&
        origin.query == null &&
        origin.fragment == null

/**
 * Validates a REST client origin while keeping standard callers strictly HTTPS-only.
 *
 * Cleartext loopback `http://127.0.0.1:<port>` is accepted only when paired with a matching
 * validated [TermuxEndpointValidation.Accepted] instance.
 */
internal fun requireAllowedClientOrigin(
    origin: HttpUrl,
    termuxEndpoint: TermuxEndpointValidation.Accepted? = null,
) {
    val allowedSchemeAndOrigin =
        if (termuxEndpoint == null) {
            origin.isHttps
        } else {
            termuxEndpoint.requiresEndpointAuth &&
                termuxEndpoint.origin == origin &&
                isCanonicalTermuxLoopbackOrigin(origin)
        }
    require(
        allowedSchemeAndOrigin &&
            origin.encodedPath == "/" &&
            origin.query == null &&
            origin.fragment == null,
    )
    require(origin.username.isEmpty() && origin.password.isEmpty())
}

/**
 * Result of validating a Companion Termux native Hermes Gateway loopback endpoint.
 *
 * This policy is intentionally isolated from global [parseDashboardServer] and
 * [DashboardServerStore], which continue rejecting cleartext loopback `http://127.0.0.1`
 * addresses globally. Connecting to an accepted endpoint requires zero `RUN_COMMAND` permission.
 */
internal sealed interface TermuxEndpointValidation {
    data class Accepted(
        val origin: HttpUrl,
        val requiresEndpointAuth: Boolean = true,
    ) : TermuxEndpointValidation {
        init {
            require(requiresEndpointAuth) {
                "Companion Termux loopback endpoints require explicit endpoint auth"
            }
            require(isCanonicalTermuxLoopbackOrigin(origin)) {
                "Accepted Termux endpoint must be a root-path 127.0.0.1 origin with an unprivileged port"
            }
        }
    }

    data class Rejected(
        val reason: TermuxEndpointRejection,
    ) : TermuxEndpointValidation
}

internal enum class TermuxEndpointRejection {
    EMPTY,
    INVALID_URL,
    UNSUPPORTED_SCHEME,
    NON_LOOPBACK_HOST,
    INVALID_PORT,
    CREDENTIALS_IN_URL,
    QUERY_OR_FRAGMENT,
    MISSING_EXPLICIT_AUTH,
    NON_ROOT_PATH,
}

/**
 * Validates a Companion Termux Hermes Gateway endpoint without relaxing global HTTPS enforcement.
 *
 * Only canonical `http://127.0.0.1:<port>` or `https://127.0.0.1:<port>` (with optional trailing
 * `/`, port in `1024..65535`, no userinfo/query/fragment/non-root path) is eligible, and explicit
 * endpoint authentication must already be enabled and configured for that origin.
 */
internal fun validateTermuxLoopbackEndpoint(
    rawUrl: String,
    hasExplicitEndpointAuth: Boolean,
    authConfiguredForOrigin: Boolean,
): TermuxEndpointValidation {
    if (rawUrl.isEmpty()) return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.EMPTY)
    if (rawUrl.any { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT } || '\\' in rawUrl) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_URL)
    }

    val schemeSeparator = rawUrl.indexOf("://")
    if (schemeSeparator <= 0) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_URL)
    }
    val scheme = rawUrl.substring(0, schemeSeparator).lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.UNSUPPORTED_SCHEME)
    }

    val afterScheme = rawUrl.substring(schemeSeparator + 3)
    if (afterScheme.isEmpty()) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_URL)
    }

    val rawAuthority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    if (rawAuthority.isEmpty()) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_URL)
    }
    if ('@' in rawAuthority) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.CREDENTIALS_IN_URL)
    }
    if ('?' in rawUrl || '#' in rawUrl) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.QUERY_OR_FRAGMENT)
    }

    // Validate the raw path before HttpUrl normalization collapses segments such as /a/.. or /%2e.
    val rawPath = afterScheme.substring(rawAuthority.length)
    if (rawPath.isNotEmpty() && rawPath != "/") {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.NON_ROOT_PATH)
    }

    if (rawAuthority.startsWith("[")) {
        val closeBracket = rawAuthority.indexOf(']')
        if (closeBracket <= 0 || (closeBracket + 1 < rawAuthority.length && rawAuthority[closeBracket + 1] != ':')) {
            return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_URL)
        }
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.NON_LOOPBACK_HOST)
    }

    val hostPort = rawAuthority.split(':')
    if (hostPort.size > 2) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_URL)
    }
    if (hostPort[0] != TERMUX_LOOPBACK_HOST) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.NON_LOOPBACK_HOST)
    }
    if (hostPort.size != 2) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_PORT)
    }

    val portText = hostPort[1]
    val port =
        if (portText.isNotEmpty() && portText.all { it in '0'..'9' } && !portText.startsWith('0')) {
            portText.toIntOrNull()
        } else {
            null
        }
    if (port == null || port !in TERMUX_MIN_PORT..TERMUX_MAX_PORT) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_PORT)
    }

    val origin =
        "$scheme://$TERMUX_LOOPBACK_HOST:$port/".toHttpUrlOrNull()
            ?: return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_URL)
    if (origin.host != TERMUX_LOOPBACK_HOST ||
        origin.port != port ||
        origin.encodedUsername.isNotEmpty() ||
        origin.encodedPassword.isNotEmpty() ||
        origin.encodedPath != "/" ||
        origin.query != null ||
        origin.fragment != null
    ) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.INVALID_URL)
    }

    if (!hasExplicitEndpointAuth || !authConfiguredForOrigin) {
        return TermuxEndpointValidation.Rejected(TermuxEndpointRejection.MISSING_EXPLICIT_AUTH)
    }

    return TermuxEndpointValidation.Accepted(origin = origin, requiresEndpointAuth = true)
}

/** Fixed lifecycle actions eligible for strictly opt-in Termux `RUN_COMMAND` launch management. */
internal enum class TermuxGatewayAction {
    START_GATEWAY,
    STOP_GATEWAY,
    CHECK_STATUS,
}

/** Scoped, revocable, expiring opt-in grant for Termux `RUN_COMMAND` gateway lifecycle actions. */
internal class TermuxRunCommandGrant(
    val userId: String,
    val botScope: String,
    val deviceId: String,
    val targetOrigin: HttpUrl,
    allowedActions: Set<TermuxGatewayAction>,
    val expiresAtEpochMs: Long,
    val userOptedIn: Boolean = false,
    val revoked: Boolean = false,
) {
    init {
        require(
            validateTermuxLoopbackEndpoint(
                rawUrl = targetOrigin.toString(),
                hasExplicitEndpointAuth = true,
                authConfiguredForOrigin = true,
            ) is TermuxEndpointValidation.Accepted,
        ) {
            "TermuxRunCommandGrant targetOrigin must be a canonical 127.0.0.1 unprivileged root origin"
        }
    }

    val allowedActions: Set<TermuxGatewayAction> =
        if (allowedActions.isEmpty()) {
            emptySet()
        } else {
            Collections.unmodifiableSet(EnumSet.copyOf(allowedActions))
        }

    fun allows(
        action: TermuxGatewayAction,
        userId: String,
        botScope: String,
        deviceId: String,
        targetOrigin: HttpUrl,
        nowEpochMs: Long,
    ): Boolean =
        userOptedIn &&
            !revoked &&
            nowEpochMs < expiresAtEpochMs &&
            userId.isNotBlank() &&
            botScope.isNotBlank() &&
            deviceId.isNotBlank() &&
            isCanonicalTermuxLoopbackOrigin(targetOrigin) &&
            this.userId == userId &&
            this.botScope == botScope &&
            this.deviceId == deviceId &&
            this.targetOrigin == targetOrigin &&
            action in allowedActions

    fun revoke(): TermuxRunCommandGrant =
        TermuxRunCommandGrant(
            userId = userId,
            botScope = botScope,
            deviceId = deviceId,
            targetOrigin = targetOrigin,
            allowedActions = allowedActions,
            expiresAtEpochMs = expiresAtEpochMs,
            userOptedIn = userOptedIn,
            revoked = true,
        )
}

internal sealed interface TermuxLaunchDecision {
    data class Permitted(
        val action: TermuxGatewayAction,
        val executable: String,
        val arguments: List<String>,
    ) : TermuxLaunchDecision {
        init {
            require(executable == HERMES_EXECUTABLE) { "Executable must be fixed hermes binary" }
            val expectedArgs =
                when (action) {
                    TermuxGatewayAction.START_GATEWAY -> START_GATEWAY_ARGS
                    TermuxGatewayAction.STOP_GATEWAY -> STOP_GATEWAY_ARGS
                    TermuxGatewayAction.CHECK_STATUS -> CHECK_STATUS_ARGS
                }
            require(arguments == expectedArgs) { "Arguments must match allowlisted lifecycle args" }
        }
    }

    data class Denied(
        val reason: TermuxLaunchDenial,
    ) : TermuxLaunchDecision
}

internal enum class TermuxLaunchDenial {
    NOT_OPTED_IN,
    GRANT_MISSING,
    GRANT_REVOKED,
    GRANT_EXPIRED,
    SCOPE_MISMATCH,
    ACTION_NOT_ALLOWED,
    ARBITRARY_COMMAND_REJECTED,
}

/**
 * Fail-closed policy for optional Companion Termux `RUN_COMMAND` launch management.
 *
 * Only fixed argument arrays for [TermuxGatewayAction] are ever returned. Arbitrary shell text
 * passed via `rawCommandOverride` is unconditionally rejected.
 */
internal object TermuxGatewayLaunchPolicy {
    fun authorize(
        action: TermuxGatewayAction,
        grant: TermuxRunCommandGrant?,
        userId: String,
        botScope: String,
        deviceId: String,
        targetOrigin: HttpUrl,
        nowEpochMs: Long,
        rawCommandOverride: String? = null,
    ): TermuxLaunchDecision {
        if (rawCommandOverride != null) {
            return TermuxLaunchDecision.Denied(TermuxLaunchDenial.ARBITRARY_COMMAND_REJECTED)
        }
        if (grant == null) {
            return TermuxLaunchDecision.Denied(TermuxLaunchDenial.GRANT_MISSING)
        }
        if (!grant.userOptedIn) {
            return TermuxLaunchDecision.Denied(TermuxLaunchDenial.NOT_OPTED_IN)
        }
        if (grant.revoked) {
            return TermuxLaunchDecision.Denied(TermuxLaunchDenial.GRANT_REVOKED)
        }
        if (nowEpochMs >= grant.expiresAtEpochMs) {
            return TermuxLaunchDecision.Denied(TermuxLaunchDenial.GRANT_EXPIRED)
        }
        if (userId.isBlank() ||
            botScope.isBlank() ||
            deviceId.isBlank() ||
            !isCanonicalTermuxLoopbackOrigin(targetOrigin) ||
            grant.userId != userId ||
            grant.botScope != botScope ||
            grant.deviceId != deviceId ||
            grant.targetOrigin != targetOrigin
        ) {
            return TermuxLaunchDecision.Denied(TermuxLaunchDenial.SCOPE_MISMATCH)
        }
        if (action !in grant.allowedActions) {
            return TermuxLaunchDecision.Denied(TermuxLaunchDenial.ACTION_NOT_ALLOWED)
        }
        val arguments =
            when (action) {
                TermuxGatewayAction.START_GATEWAY -> START_GATEWAY_ARGS
                TermuxGatewayAction.STOP_GATEWAY -> STOP_GATEWAY_ARGS
                TermuxGatewayAction.CHECK_STATUS -> CHECK_STATUS_ARGS
            }
        return TermuxLaunchDecision.Permitted(
            action = action,
            executable = HERMES_EXECUTABLE,
            arguments = arguments,
        )
    }
}
