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
                valid.replace("\"grant-1\"", "\"\\u+004\""),
                valid.replace("\"grant-1\"", "\"\\u-004\""),
                valid.replace("\"grant-1\"", "\"\\u004g\""),
                valid.replace("\"grant-1\"", "\"\\ud800\""),
                valid.replace("\"grant-1\"", "\"\\ud800\\u0041\""),
                valid.replace("\"grant-1\"", "\"\\udc00\""),
                valid.replace("\"grant-1\"", "\"${'\uD800'}\""),
                valid.replace("\"grant-1\"", "\"${'\uDC00'}\""),
                valid.replace("\"grant-1\"", "\"${"g".repeat(StandaloneRuntimeProtocol.MAX_ID_LENGTH + 1)}\""),
                valid.replace("\"expiresAtEpochMs\":${now + 60_000L}", "\"expiresAtEpochMs\":0"),
                valid.replace("\"expiresAtEpochMs\":${now + 60_000L}", "\"expiresAtEpochMs\":-0"),
                valid.replace("\"expiresAtEpochMs\":${now + 60_000L}", "\"expiresAtEpochMs\":-5"),
                valid.replace("\"revocationGeneration\":1", "\"revocationGeneration\":-0"),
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
    fun advanceMinGenerationAboveCoversEqualAboveBelowNegativeAndMax() {
        val authorizer = StandaloneRuntimeGrantAuthorizer(initialMinGeneration = 2L)
        assertEquals(3L, authorizer.advanceMinGenerationAbove(2L))
        assertEquals(11L, authorizer.advanceMinGenerationAbove(10L))
        assertEquals(12L, authorizer.advanceMinGenerationAbove(4L))

        try {
            authorizer.advanceMinGenerationAbove(-1L)
            fail("Expected IllegalArgumentException for negative floorGeneration")
        } catch (_: IllegalArgumentException) {
            assertEquals(12L, authorizer.minActiveGeneration())
        }

        try {
            authorizer.advanceMinGenerationAbove(Long.MAX_VALUE)
            fail("Expected IllegalStateException when floorGeneration is Long.MAX_VALUE")
        } catch (_: IllegalStateException) {
            assertEquals(12L, authorizer.minActiveGeneration())
        }

        val exhausted = StandaloneRuntimeGrantAuthorizer(initialMinGeneration = Long.MAX_VALUE)
        try {
            exhausted.advanceMinGenerationAbove(0L)
            fail("Expected IllegalStateException when minActiveGeneration is Long.MAX_VALUE")
        } catch (_: IllegalStateException) {
            assertEquals(Long.MAX_VALUE, exhausted.minActiveGeneration())
        }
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

    @Test
    fun authorizerCompactsAtMaxRevokedCapAndPreservesSnapshotRoundTrip() {
        val authorizer = StandaloneRuntimeGrantAuthorizer(initialMinGeneration = 0L, maxRevokedGrantIds = 2)
        val first = authorizer.applyRevocation(targetGrantId = "grant-b")
        assertTrue(first.newlyRevoked)
        assertFalse(first.compacted)
        assertEquals(0L, first.minActiveGeneration)

        val second = authorizer.applyRevocation(targetGrantId = "grant-a")
        assertTrue(second.newlyRevoked)
        assertFalse(second.compacted)
        assertEquals(0L, second.minActiveGeneration)

        val encodedFull = authorizer.snapshot().encode(maxRevokedGrantIds = 2)
        assertEquals("0\ngrant-a\ngrant-b", encodedFull)

        // Adding a 3rd distinct ID hits cap 2: bumps generation to 1, clears old IDs, keeps grant-c.
        val compacted = authorizer.applyRevocation(targetGrantId = "grant-c")
        assertTrue(compacted.newlyRevoked)
        assertTrue(compacted.compacted)
        assertEquals(1L, compacted.minActiveGeneration)
        assertEquals(setOf("grant-c"), authorizer.revokedSnapshot())

        assertEquals(
            "generation_revoked",
            authorizer.evaluate(
                validGrant(grantId = "grant-a", revocationGeneration = 0L),
                RuntimeOperation.PING,
                "user-1",
                "device-1",
                "bot-1",
                now,
            ),
        )
        assertEquals(
            "grant_revoked",
            authorizer.evaluate(
                validGrant(grantId = "grant-c", revocationGeneration = 1L),
                RuntimeOperation.PING,
                "user-1",
                "device-1",
                "bot-1",
                now,
            ),
        )
        assertNull(
            authorizer.evaluate(
                validGrant(grantId = "grant-d", revocationGeneration = 1L),
                RuntimeOperation.PING,
                "user-1",
                "device-1",
                "bot-1",
                now,
            ),
        )

        // Combined revoke + bumpGeneration at cap compacts once without double-bumping.
        authorizer.applyRevocation(targetGrantId = "grant-d")
        val combined = authorizer.applyRevocation(targetGrantId = "grant-e", bumpGeneration = true)
        assertTrue(combined.compacted)
        assertEquals(2L, combined.minActiveGeneration)
        assertEquals(setOf("grant-e"), authorizer.revokedSnapshot())

        // Snapshot encode/decode + restore round-trip on a fresh authorizer.
        val encoded = authorizer.snapshot().encode(maxRevokedGrantIds = 2)
        val decoded = RevocationStateSnapshot.decode(encoded, maxRevokedGrantIds = 2)
        val restored = StandaloneRuntimeGrantAuthorizer(maxRevokedGrantIds = 2)
        restored.restore(decoded)
        assertEquals(authorizer.snapshot(), restored.snapshot())

        // Empty snapshot round-trip.
        val emptyEncoded = RevocationStateSnapshot(3L, emptySet()).encode(maxRevokedGrantIds = 2)
        assertEquals("3", emptyEncoded)
        assertEquals(
            RevocationStateSnapshot(3L, emptySet()),
            RevocationStateSnapshot.decode(emptyEncoded, maxRevokedGrantIds = 2),
        )

        // Exhausted generation at cap fails closed without dropping existing revoked IDs.
        val exhausted =
            StandaloneRuntimeGrantAuthorizer(
                initialMinGeneration = Long.MAX_VALUE,
                initialRevokedGrantIds = setOf("grant-x"),
                maxRevokedGrantIds = 1,
            )
        try {
            exhausted.applyRevocation(targetGrantId = "grant-y")
            fail("Expected IllegalStateException when generation is exhausted")
        } catch (_: IllegalStateException) {
            assertEquals(Long.MAX_VALUE, exhausted.minActiveGeneration())
            assertEquals(setOf("grant-x"), exhausted.revokedSnapshot())
        }
    }

    @Test
    fun revocationSnapshotDecodeRejectsMalformedAndOversizedPayloads() {
        val invalidSnapshots =
            listOf(
                "",
                "0\n",
                "-0",
                "-1",
                "01",
                "abc",
                "1\ngrant-a\ngrant-a",
                "1\nbad id",
                "1\ngrant-a\ngrant-b\ngrant-c",
            )
        for (raw in invalidSnapshots) {
            try {
                RevocationStateSnapshot.decode(raw, maxRevokedGrantIds = 2)
                fail("Expected IllegalArgumentException/IllegalStateException for snapshot: $raw")
            } catch (_: IllegalArgumentException) {
                // Expected fail-closed rejection.
            } catch (_: IllegalStateException) {
                // Expected fail-closed rejection.
            }
        }
    }

    @Test
    fun gatewayOperationsAndResponseDtosRoundTripAndValidateBounds() {
        assertEquals(5, StandaloneRuntimeProtocol.TX_START_GATEWAY)
        assertEquals(6, StandaloneRuntimeProtocol.TX_GATEWAY_STATS)
        val grant =
            validGrant(
                allowedOps = listOf(RuntimeOperation.START_GATEWAY, RuntimeOperation.GATEWAY_STATS),
            )
        assertEquals(grant, RuntimeIpcGrant.fromJsonString(grant.toJsonString()))

        val ticket =
            RuntimeTicketResponse(
                ticketId = "a".repeat(64),
                grantId = "grant-1",
                generation = 2L,
                expiresAtEpochMs = now + 60_000L,
                serviceUid = 10_201,
                callingUid = 10_200,
                socket = true,
            )
        assertEquals(ticket, RuntimeTicketResponse.fromJsonString(ticket.toJsonString()))
        val legacyTicketJson = ticket.toJsonString().replace(",\"socket\":true", "")
        assertFalse(RuntimeTicketResponse.fromJsonString(legacyTicketJson).socket)

        val start =
            RuntimeGatewayStartResponse(
                port = 41234,
                home = "0123456789abcdef0123456789abcdef",
                serviceUid = 10_201,
                gatewayRunning = true,
                activeTurnCount = 0,
            )
        assertEquals(start, RuntimeGatewayStartResponse.fromJsonString(start.toJsonString()))

        val stats =
            RuntimeGatewayStatsResponse(
                gatewayRunning = false,
                activeTurnCount = 0,
                cancelledTurnCount = 1,
                completedTurnCount = 2,
                revokedTicketRejects = 3,
                stopped = true,
                minGeneration = 4L,
            )
        assertEquals(stats, RuntimeGatewayStatsResponse.fromJsonString(stats.toJsonString()))

        val invalidDtos =
            listOf(
                { RuntimeGatewayStartResponse.fromJsonString(start.toJsonString().replace("41234", "0")) },
                { RuntimeGatewayStartResponse.fromJsonString(start.toJsonString().replace("41234", "70000")) },
                {
                    RuntimeGatewayStartResponse.fromJsonString(
                        start.toJsonString().replace("0123456789abcdef0123456789abcdef", "bad home"),
                    )
                },
                {
                    RuntimeGatewayStartResponse.fromJsonString(
                        start.toJsonString().replace("\"activeTurnCount\":0", "\"activeTurnCount\":-1"),
                    )
                },
                {
                    RuntimeGatewayStatsResponse.fromJsonString(
                        stats.toJsonString().replace("\"cancelledTurnCount\":1", "\"cancelledTurnCount\":-1"),
                    )
                },
                {
                    RuntimeGatewayStatsResponse.fromJsonString(
                        stats.toJsonString().replace("\"revokedTicketRejects\":3", "\"revokedTicketRejects\":-1"),
                    )
                },
                {
                    RuntimeGatewayStatsResponse.fromJsonString(
                        stats.toJsonString().replace("\"minGeneration\":4", "\"minGeneration\":-1"),
                    )
                },
            )
        for (attempt in invalidDtos) {
            try {
                attempt()
                fail("Expected IllegalArgumentException for invalid gateway DTO payload")
            } catch (_: IllegalArgumentException) {
                // Expected fail-closed rejection.
            }
        }
    }

    @Test
    fun startConfigRoundTripsAndRejectsSecretsRemoteUrlsBadPortsAndOversizedPayloads() {
        assertEquals(32 * 1024, StandaloneRuntimeProtocol.MAX_PARCEL_BYTES)
        assertEquals(16 * 1024, StandaloneRuntimeProtocol.MAX_START_CONFIG_JSON_LENGTH)
        val grantHex = "a".repeat(64)
        val ownerHex = "b".repeat(64)
        val profileId = "c".repeat(32)
        val profile =
            RuntimeStartProfile(
                id = profileId,
                label = "Loopback Relay",
                host = "127.0.0.1",
                port = 18080,
                grant = grantHex,
                model = "deepseek-v4.1-flash:1214",
                apiMode = RuntimeStartConfig.API_MODE_CHAT_COMPLETIONS,
            )
        val config =
            RuntimeStartConfig(
                port = 18080,
                grant = grantHex,
                exportOwner = ownerHex,
                profiles = listOf(profile),
                zone = "UTC",
                login = null,
                model = "deepseek-v4.1-flash:1214",
                apiMode = RuntimeStartConfig.API_MODE_CHAT_COMPLETIONS,
                applyModel = true,
                hosts = listOf(RuntimeHostEntry("api.example.com", "203.0.113.10")),
            )
        val encoded = config.toJsonString()
        assertEquals(config, RuntimeStartConfig.fromJsonString(encoded))

        val oauthConfig =
            config.copy(
                login = "nous",
                apiMode = null,
                profiles = emptyList(),
                hosts = emptyList(),
            )
        assertEquals(oauthConfig, RuntimeStartConfig.fromJsonString(oauthConfig.toJsonString()))

        val invalidPayloads =
            listOf(
                "",
                "{}",
                " $encoded",
                "$encoded{}",
                encoded.replace("\"zone\":\"UTC\"", "\"zone\":\"UTC\",\"apiKey\":\"sk-secret\""),
                encoded.replace("\"zone\":\"UTC\"", "\"zone\":\"UTC\",\"api_key\":\"sk-secret\""),
                encoded.replace("\"zone\":\"UTC\"", "\"zone\":\"UTC\",\"baseUrl\":\"https://api.openai.com/v1\""),
                encoded.replace("\"zone\":\"UTC\"", "\"zone\":\"UTC\",\"url\":\"https://api.openai.com/v1\""),
                encoded.replace("\"port\":18080,", "\"port\":18080,\"port\":18081,"),
                encoded.replace(
                    "\"host\":\"127.0.0.1\"",
                    "\"host\":\"127.0.0.1\",\"apiKey\":\"sk-secret\"",
                ),
                encoded.replace("\"host\":\"127.0.0.1\"", "\"host\":\"localhost\""),
                encoded.replace("\"host\":\"127.0.0.1\"", "\"host\":\"::1\""),
                encoded.replace("\"host\":\"127.0.0.1\"", "\"host\":\"10.0.0.1\""),
                encoded.replace("\"host\":\"127.0.0.1\"", "\"host\":\"https://api.openai.com\""),
                encoded.replace("\"port\":18080", "\"port\":80"),
                encoded.replace("\"port\":18080", "\"port\":1023"),
                encoded.replace("\"port\":18080", "\"port\":65536"),
                encoded.replace("\"port\":18080", "\"port\":\"18080\""),
                encoded.replace("\"port\":18080", "\"port\":18080.0"),
                encoded.replace("\"grant\":\"$grantHex\"", "\"grant\":\"short\""),
                encoded.replace("\"grant\":\"$grantHex\"", "\"grant\":\"${"A".repeat(64)}\""),
                encoded.replace("\"exportOwner\":\"$ownerHex\"", "\"exportOwner\":\"invalid\""),
                encoded.replace("\"model\":\"deepseek-v4.1-flash:1214\"", "\"model\":\"https://evil.example/v1\""),
                encoded.replace("\"label\":\"Loopback Relay\"", "\"label\":\"https://evil.example\""),
                encoded.replace("\"ip\":\"203.0.113.10\"", "\"ip\":\"not-an-ip\""),
                encoded.replace("\"host\":\"api.example.com\"", "\"host\":\"https://api.example.com\""),
                encoded.replace("\"login\":null", "\"login\":\"unknown-provider\""),
                encoded.replace("\"apiMode\":\"chat_completions\"", "\"apiMode\":null"),
                encoded.replace("\"zone\":\"UTC\"", "\"zone\":\"/UTC\""),
                "a".repeat(StandaloneRuntimeProtocol.MAX_START_CONFIG_JSON_LENGTH + 1),
            )
        for (payload in invalidPayloads) {
            try {
                RuntimeStartConfig.fromJsonString(payload)
                fail("Expected rejection for invalid start config payload: $payload")
            } catch (_: IllegalArgumentException) {
                // Expected fail-closed rejection.
            } catch (_: IllegalStateException) {
                // Expected fail-closed rejection.
            }
        }

        // Direct constructor validation rejects unpaired surrogates and duplicate profile/host entries.
        val validEmojiProfile = profile.copy(label = "Loopback \uD83D\uDE00")
        assertEquals(
            validEmojiProfile,
            RuntimeStartConfig
                .fromJsonString(config.copy(profiles = listOf(validEmojiProfile)).toJsonString())
                .profiles
                .single(),
        )
        val invalidConfigs =
            listOf(
                { profile.copy(label = "bad\uD800label") },
                { profile.copy(label = "bad\uDC00label") },
                { profile.copy(label = "bad\uD800") },
                { profile.copy(label = "\uDC00\uD800") },
                { config.copy(profiles = listOf(profile, profile.copy(port = 18081))) },
                { config.copy(profiles = listOf(profile, profile.copy(id = "d".repeat(32)))) },
                {
                    config.copy(
                        hosts =
                            listOf(
                                RuntimeHostEntry("api.example.com", "203.0.113.10"),
                                RuntimeHostEntry("api.example.com", "203.0.113.11"),
                            ),
                    )
                },
            )
        for (attempt in invalidConfigs) {
            try {
                attempt()
                fail("Expected IllegalArgumentException for invalid RuntimeStartConfig/Profile")
            } catch (_: IllegalArgumentException) {
                // Expected fail-closed rejection.
            }
        }
    }
}
