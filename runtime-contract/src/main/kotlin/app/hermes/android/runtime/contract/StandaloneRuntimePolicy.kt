package app.hermes.android.runtime.contract

/** Typed authorization result returned by [StandaloneRuntimePolicy.authorizeCaller]. */
sealed interface CallerAuthDecision {
    data object Allowed : CallerAuthDecision

    data class Denied(
        val reason: String,
    ) : CallerAuthDecision
}

/**
 * Pure-JVM fail-closed caller authorization policy for the dual-UID standalone runtime.
 * Explicitly rejects same-UID callers so dual-UID separation cannot be silently bypassed.
 */
object StandaloneRuntimePolicy {
    fun authorizeCaller(
        serviceUid: Int,
        callingUid: Int,
        hasSignaturePermission: Boolean,
        callerCertDigests: Set<String>,
        pinnedCertDigests: Set<String>,
        grant: RuntimeIpcGrant,
        op: RuntimeOperation,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        nowEpochMs: Long,
        activeMinGeneration: Long,
        revokedGrantIds: Set<String> = emptySet(),
    ): CallerAuthDecision {
        if (serviceUid <= 0 || callingUid <= 0) {
            return CallerAuthDecision.Denied("invalid_uid")
        }
        if (callingUid == serviceUid) {
            return CallerAuthDecision.Denied("same_uid_forbidden")
        }
        if (!hasSignaturePermission) {
            return CallerAuthDecision.Denied("missing_signature_permission")
        }
        if (pinnedCertDigests.isEmpty()) {
            return CallerAuthDecision.Denied("missing_cert_pins")
        }
        if (callerCertDigests.isEmpty()) {
            return CallerAuthDecision.Denied("missing_caller_certs")
        }
        if (!SigningCertPin.matchesAnyPinnedCert(callerCertDigests, pinnedCertDigests)) {
            return CallerAuthDecision.Denied("cert_pin_mismatch")
        }
        val grantDenial =
            StandaloneRuntimeGrantAuthorizer.evaluateGrantScope(
                grant = grant,
                op = op,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                nowEpochMs = nowEpochMs,
                activeMinGeneration = activeMinGeneration,
                revokedGrantIds = revokedGrantIds,
            )
        return if (grantDenial == null) {
            CallerAuthDecision.Allowed
        } else {
            CallerAuthDecision.Denied(grantDenial)
        }
    }
}
