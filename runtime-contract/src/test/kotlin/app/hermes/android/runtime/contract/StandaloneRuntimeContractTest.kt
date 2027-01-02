package app.hermes.android.runtime.contract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StandaloneRuntimeContractTest {
    private val pinA = "a".repeat(64)
    private val pinB = "b".repeat(64)
    private val pinC = "c".repeat(64)
    private val now = 1_700_000_000_000L

    private fun validGrant(
        grantId: String = "grant-1",
        userId: String = "user-1",
        deviceId: String = "device-1",
        botScope: String = "bot-1",
        allowedOps: Collection<RuntimeOperation> =
            listOf(RuntimeOperation.PING, RuntimeOperation.ISSUE_TICKET),
        expiresAtEpochMs: Long = now + 60_000L,
        revocationGeneration: Long = 1L,
        revoked: Boolean = false,
    ): RuntimeIpcGrant =
        RuntimeIpcGrant.create(
            grantId = grantId,
            userId = userId,
            deviceId = deviceId,
            botScope = botScope,
            allowedOps = allowedOps,
            expiresAtEpochMs = expiresAtEpochMs,
            revocationGeneration = revocationGeneration,
            revoked = revoked,
        )

    @Test
    fun canonicalJsonRoundTripAndDeterministicOrdering() {
        val grant =
            validGrant(
                allowedOps = listOf(RuntimeOperation.STOP, RuntimeOperation.PING, RuntimeOperation.ISSUE_TICKET),
            )
        val json = grant.toJsonString()
        val expected =
            """{"allowedOps":["ISSUE_TICKET","PING","STOP"],"botScope":"bot-1","deviceId":"device-1",""" +
                """"expiresAtEpochMs":${now + 60_000L},"grantId":"grant-1","revocationGeneration":1,""" +
                """"revoked":false,"userId":"user-1"}"""
        assertEquals(expected, json)
        assertEquals(grant, RuntimeIpcGrant.fromJsonString(json))
    }

    @Test
    fun fromJsonRejectsMalformedDuplicateNonCanonicalAndBadBounds() {
        val valid = validGrant().toJsonString()
        val invalidPayloads =
            listOf(
                "",
                "   ",
                "{}",
                " $valid",
                "$valid ",
                "$valid{}",
                valid.replace("\"revoked\":false", "\"revoked\":false,\"revoked\":false"),
                valid.replace("\"revoked\":false", "\"revoked\":false,\"extra\":\"x\""),
                valid.replace("\"ISSUE_TICKET\",\"PING\"", "\"PING\",\"ISSUE_TICKET\""),
                valid.replace("\"ISSUE_TICKET\",\"PING\"", "\"PING\",\"PING\""),
                valid.replace("\"ISSUE_TICKET\"", "\"UNKNOWN_OP\""),
                valid.replace("\"grant-1\"", "\"\""),
                valid.replace("\"grant-1\"", "\"grant with spaces\""),
                valid.replace("\"grant-1\"", "\"${"g".repeat(StandaloneRuntimeProtocol.MAX_ID_LENGTH + 1)}\""),
                valid.replace("\"expiresAtEpochMs\":${now + 60_000L}", "\"expiresAtEpochMs\":0"),
                valid.replace("\"expiresAtEpochMs\":${now + 60_000L}", "\"expiresAtEpochMs\":-5"),
                valid.replace("\"revocationGeneration\":1", "\"revocationGeneration\":-1"),
                valid.replace("\"revocationGeneration\":1", "\"revocationGeneration\":1.0"),
                valid.replace("\"revocationGeneration\":1", "\"revocationGeneration\":\"1\""),
                valid.replace("\"revoked\":false", "\"revoked\":0"),
                "a".repeat(StandaloneRuntimeProtocol.MAX_GRANT_JSON_LENGTH + 1),
            )
        for (payload in invalidPayloads) {
            try {
                RuntimeIpcGrant.fromJsonString(payload)
                fail("Expected IllegalArgumentException/IllegalStateException for payload: $payload")
            } catch (_: IllegalArgumentException) {
                // Expected fail-closed rejection.
            } catch (_: IllegalStateException) {
                // Expected fail-closed rejection.
            }
        }
    }

    @Test
    fun allowedOpsIsDefensivelyCopiedAndUnmodifiable() {
        val mutable = mutableSetOf(RuntimeOperation.PING)
        val grant = validGrant(allowedOps = mutable)
        mutable.add(RuntimeOperation.STOP)
        assertEquals(setOf(RuntimeOperation.PING), grant.allowedOps)
        try {
            @Suppress("UNCHECKED_CAST")
            (grant.allowedOps as MutableSet<RuntimeOperation>).add(RuntimeOperation.ISSUE_TICKET)
            fail("Expected UnsupportedOperationException when mutating allowedOps")
        } catch (_: UnsupportedOperationException) {
            // Expected defensive immutability.
        }
    }

    @Test
    fun authorizerEnforcesExpiryRevokeGenerationBumpAndScope() {
        val authorizer = StandaloneRuntimeGrantAuthorizer(initialMinGeneration = 1L)
        val grant = validGrant()

        assertNull(authorizer.evaluate(grant, RuntimeOperation.ISSUE_TICKET, "user-1", "device-1", "bot-1", now))
        assertEquals(
            "grant_expired",
            authorizer.evaluate(grant, RuntimeOperation.ISSUE_TICKET, "user-1", "device-1", "bot-1", now + 60_000L),
        )
        assertEquals(
            "user_scope_mismatch",
            authorizer.evaluate(grant, RuntimeOperation.ISSUE_TICKET, "user-2", "device-1", "bot-1", now),
        )
        assertEquals(
            "device_scope_mismatch",
            authorizer.evaluate(grant, RuntimeOperation.ISSUE_TICKET, "user-1", "device-2", "bot-1", now),
        )
        assertEquals(
            "bot_scope_mismatch",
            authorizer.evaluate(grant, RuntimeOperation.ISSUE_TICKET, "user-1", "device-1", "bot-2", now),
        )
        assertEquals(
            "operation_not_allowed",
            authorizer.evaluate(grant, RuntimeOperation.STOP, "user-1", "device-1", "bot-1", now),
        )
        assertEquals(
            "grant_revoked",
            authorizer.evaluate(
                grant.copy(revoked = true),
                RuntimeOperation.ISSUE_TICKET,
                "user-1",
                "device-1",
                "bot-1",
                now,
            ),
        )

        assertTrue(authorizer.revoke("grant-1"))
        assertFalse(authorizer.revoke("grant-1"))
        assertEquals(
            "grant_revoked",
            authorizer.evaluate(grant, RuntimeOperation.ISSUE_TICKET, "user-1", "device-1", "bot-1", now),
        )

        val grant2 = validGrant(grantId = "grant-2", revocationGeneration = 1L)
        assertNull(authorizer.evaluate(grant2, RuntimeOperation.PING, "user-1", "device-1", "bot-1", now))
        assertEquals(2L, authorizer.bumpGeneration())
        assertEquals(
            "generation_revoked",
            authorizer.evaluate(grant2, RuntimeOperation.PING, "user-1", "device-1", "bot-1", now),
        )
        val grantGen2 = validGrant(grantId = "grant-3", revocationGeneration = 2L)
        assertNull(authorizer.evaluate(grantGen2, RuntimeOperation.PING, "user-1", "device-1", "bot-1", now))
    }

    @Test
    fun certPinVerificationIsStrictAndFailClosed() {
        val colonPin = pinA.chunked(2).joinToString(":").uppercase()
        assertEquals(pinA, SigningCertPin.normalizeDigest(colonPin))
        assertNull(SigningCertPin.normalizeDigest("abcd"))
        assertEquals(setOf(pinA, pinB), SigningCertPin.parsePinnedDigests("$colonPin, $pinB"))
        assertTrue(SigningCertPin.parsePinnedDigests("").isEmpty())
        assertTrue(SigningCertPin.parsePinnedDigests("$pinA, invalid").isEmpty())

        assertTrue(SigningCertPin.matchesAnyPinnedCert(setOf(colonPin), setOf(pinB, pinA)))
        assertFalse(SigningCertPin.matchesAnyPinnedCert(emptySet(), setOf(pinA)))
        assertFalse(SigningCertPin.matchesAnyPinnedCert(setOf(pinA), emptySet()))
        assertFalse(SigningCertPin.matchesAnyPinnedCert(setOf(pinC), setOf(pinA, pinB)))
        assertFalse(SigningCertPin.matchesAnyPinnedCert(setOf("not-hex"), setOf(pinA)))
    }

    @Test
    fun policyRejectsSameUidMissingPermissionCertMismatchAndAllowsValidDualUid() {
        val grant = validGrant()
        val allowed =
            StandaloneRuntimePolicy.authorizeCaller(
                serviceUid = 10_201,
                callingUid = 10_200,
                hasSignaturePermission = true,
                callerCertDigests = setOf(pinA),
                pinnedCertDigests = setOf(pinA, pinB),
                grant = grant,
                op = RuntimeOperation.ISSUE_TICKET,
                expectedUserId = "user-1",
                expectedDeviceId = "device-1",
                expectedBotScope = "bot-1",
                nowEpochMs = now,
                activeMinGeneration = 1L,
            )
        assertEquals(CallerAuthDecision.Allowed, allowed)

        assertEquals(
            CallerAuthDecision.Denied("same_uid_forbidden"),
            StandaloneRuntimePolicy.authorizeCaller(
                serviceUid = 10_200,
                callingUid = 10_200,
                hasSignaturePermission = true,
                callerCertDigests = setOf(pinA),
                pinnedCertDigests = setOf(pinA),
                grant = grant,
                op = RuntimeOperation.ISSUE_TICKET,
                expectedUserId = "user-1",
                expectedDeviceId = "device-1",
                expectedBotScope = "bot-1",
                nowEpochMs = now,
                activeMinGeneration = 1L,
            ),
        )
        assertEquals(
            CallerAuthDecision.Denied("missing_signature_permission"),
            StandaloneRuntimePolicy.authorizeCaller(
                serviceUid = 10_201,
                callingUid = 10_200,
                hasSignaturePermission = false,
                callerCertDigests = setOf(pinA),
                pinnedCertDigests = setOf(pinA),
                grant = grant,
                op = RuntimeOperation.ISSUE_TICKET,
                expectedUserId = "user-1",
                expectedDeviceId = "device-1",
                expectedBotScope = "bot-1",
                nowEpochMs = now,
                activeMinGeneration = 1L,
            ),
        )
        assertEquals(
            CallerAuthDecision.Denied("missing_cert_pins"),
            StandaloneRuntimePolicy.authorizeCaller(
                serviceUid = 10_201,
                callingUid = 10_200,
                hasSignaturePermission = true,
                callerCertDigests = setOf(pinA),
                pinnedCertDigests = emptySet(),
                grant = grant,
                op = RuntimeOperation.ISSUE_TICKET,
                expectedUserId = "user-1",
                expectedDeviceId = "device-1",
                expectedBotScope = "bot-1",
                nowEpochMs = now,
                activeMinGeneration = 1L,
            ),
        )
        assertEquals(
            CallerAuthDecision.Denied("cert_pin_mismatch"),
            StandaloneRuntimePolicy.authorizeCaller(
                serviceUid = 10_201,
                callingUid = 10_200,
                hasSignaturePermission = true,
                callerCertDigests = setOf(pinC),
                pinnedCertDigests = setOf(pinA),
                grant = grant,
                op = RuntimeOperation.ISSUE_TICKET,
                expectedUserId = "user-1",
                expectedDeviceId = "device-1",
                expectedBotScope = "bot-1",
                nowEpochMs = now,
                activeMinGeneration = 1L,
            ),
        )
        assertNotNull(
            RuntimePingResponse.fromJsonString(
                RuntimePingResponse(10_201, 10_200, false, 1L, 0).toJsonString(),
            ),
        )
    }
}
