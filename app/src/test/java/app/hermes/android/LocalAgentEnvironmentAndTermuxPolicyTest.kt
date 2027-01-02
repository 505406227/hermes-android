package app.hermes.android

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAgentEnvironmentAndTermuxPolicyTest {
    @Test
    fun localAgentEnvironmentsShareNativeProtocolAndEnforceInvariants() {
        val all = LocalAgentEnvironments.all
        assertEquals(4, all.size)
        assertEquals(LocalAgentEnvironmentKind.entries.toSet(), all.map { it.kind }.toSet())
        assertTrue(all.all { it.nativeProtocol == HERMES_NATIVE_GATEWAY_PROTOCOL })

        assertEquals(EnvironmentIsolationLevel.SAME_UID_CONVENIENCE, LocalAgentEnvironments.embeddedProot.isolation)
        assertEquals(EnvironmentSupportStatus.SUPPORTED, LocalAgentEnvironments.embeddedProot.supportStatus)
        assertFalse(LocalAgentEnvironments.embeddedProot.claimsAndroidPermissionIsolation)
        assertFalse(LocalAgentEnvironments.embeddedProot.requiresRunCommandPermission)

        assertEquals(EnvironmentIsolationLevel.SEPARATE_UID_IPC, LocalAgentEnvironments.standaloneRuntime.isolation)
        assertEquals(EnvironmentSupportStatus.IN_DEVELOPMENT, LocalAgentEnvironments.standaloneRuntime.supportStatus)
        assertTrue(LocalAgentEnvironments.standaloneRuntime.claimsAndroidPermissionIsolation)

        assertEquals(EnvironmentIsolationLevel.EXTERNAL_COMPANION_APP, LocalAgentEnvironments.companionTermux.isolation)
        assertEquals(EnvironmentSupportStatus.IN_DEVELOPMENT, LocalAgentEnvironments.companionTermux.supportStatus)
        assertFalse(LocalAgentEnvironments.companionTermux.requiresRunCommandPermission)

        assertEquals(
            EnvironmentIsolationLevel.HARDWARE_VM_EXPERIMENTAL,
            LocalAgentEnvironments.avfExperimental.isolation,
        )
        assertEquals(
            EnvironmentSupportStatus.EXPERIMENTAL_UNSUPPORTED,
            LocalAgentEnvironments.avfExperimental.supportStatus,
        )
        assertFalse(LocalAgentEnvironments.avfExperimental.releaseBlocking)

        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentEnvironmentSpec(
                kind = LocalAgentEnvironmentKind.EMBEDDED_PROOT,
                isolation = EnvironmentIsolationLevel.SAME_UID_CONVENIENCE,
                supportStatus = EnvironmentSupportStatus.SUPPORTED,
                claimsAndroidPermissionIsolation = true,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentEnvironmentSpec(
                kind = LocalAgentEnvironmentKind.COMPANION_TERMUX,
                isolation = EnvironmentIsolationLevel.EXTERNAL_COMPANION_APP,
                supportStatus = EnvironmentSupportStatus.IN_DEVELOPMENT,
                claimsAndroidPermissionIsolation = true,
                requiresRunCommandPermission = true,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentEnvironmentSpec(
                kind = LocalAgentEnvironmentKind.AVF_EXPERIMENTAL,
                isolation = EnvironmentIsolationLevel.HARDWARE_VM_EXPERIMENTAL,
                supportStatus = EnvironmentSupportStatus.EXPERIMENTAL_UNSUPPORTED,
                claimsAndroidPermissionIsolation = true,
                releaseBlocking = true,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalAgentEnvironmentSpec(
                kind = LocalAgentEnvironmentKind.STANDALONE_RUNTIME,
                isolation = EnvironmentIsolationLevel.SEPARATE_UID_IPC,
                supportStatus = EnvironmentSupportStatus.IN_DEVELOPMENT,
                nativeProtocol = "   ",
                claimsAndroidPermissionIsolation = true,
            )
        }
    }

    @Test
    fun globalDashboardParserStillRejectsCleartextLoopbackHttp() {
        for (url in listOf("http://127.0.0.1:8642/", "http://localhost:8642/", "http://[::1]:8642/")) {
            val result = parseDashboardServer(url, allowConfirmedPrivateHttp = true)
            assertTrue("Expected global rejection for $url", result is DashboardServerInput.Invalid)
            val invalid = result as DashboardServerInput.Invalid
            assertFalse(invalid.requiresHttpConfirmation)
            assertNull(invalid.suggestion)
        }
        assertFalse(isAllowedDashboardOrigin("http://127.0.0.1:8642/".toHttpUrl()))
    }

    @Test
    fun termuxLoopbackValidatorAcceptsOnlyCanonicalAuthenticatedEndpoints() {
        val validCases =
            listOf(
                "http://127.0.0.1:8642/" to "http://127.0.0.1:8642/",
                "https://127.0.0.1:8642/" to "https://127.0.0.1:8642/",
                "http://127.0.0.1:8642" to "http://127.0.0.1:8642/",
                "HTTP://127.0.0.1:1024/" to "http://127.0.0.1:1024/",
                "https://127.0.0.1:65535/" to "https://127.0.0.1:65535/",
            )
        for ((raw, expectedOrigin) in validCases) {
            val result =
                validateTermuxLoopbackEndpoint(
                    rawUrl = raw,
                    hasExplicitEndpointAuth = true,
                    authConfiguredForOrigin = true,
                )
            assertTrue("Expected $raw to be accepted", result is TermuxEndpointValidation.Accepted)
            val accepted = result as TermuxEndpointValidation.Accepted
            assertEquals(expectedOrigin, accepted.origin.toString())
            assertTrue(accepted.requiresEndpointAuth)
        }

        val authFailures =
            listOf(
                false to true,
                true to false,
                false to false,
            )
        for ((explicitAuth, configuredForOrigin) in authFailures) {
            val result =
                validateTermuxLoopbackEndpoint(
                    rawUrl = "http://127.0.0.1:8642/",
                    hasExplicitEndpointAuth = explicitAuth,
                    authConfiguredForOrigin = configuredForOrigin,
                )
            assertEquals(
                TermuxEndpointValidation.Rejected(TermuxEndpointRejection.MISSING_EXPLICIT_AUTH),
                result,
            )
        }

        val rejectedCases =
            listOf(
                "" to TermuxEndpointRejection.EMPTY,
                "ws://127.0.0.1:8642/" to TermuxEndpointRejection.UNSUPPORTED_SCHEME,
                "wss://127.0.0.1:8642/" to TermuxEndpointRejection.UNSUPPORTED_SCHEME,
                "file:///etc/passwd" to TermuxEndpointRejection.UNSUPPORTED_SCHEME,
                "ftp://127.0.0.1:8642/" to TermuxEndpointRejection.UNSUPPORTED_SCHEME,
                "http://0.0.0.0:8642/" to TermuxEndpointRejection.NON_LOOPBACK_HOST,
                "http://localhost:8642/" to TermuxEndpointRejection.NON_LOOPBACK_HOST,
                "http://192.168.1.10:8642/" to TermuxEndpointRejection.NON_LOOPBACK_HOST,
                "http://example.com:8642/" to TermuxEndpointRejection.NON_LOOPBACK_HOST,
                "http://127.0.0.2:8642/" to TermuxEndpointRejection.NON_LOOPBACK_HOST,
                "http://[::1]:8642/" to TermuxEndpointRejection.NON_LOOPBACK_HOST,
                "http://127.0.0.1.:8642/" to TermuxEndpointRejection.NON_LOOPBACK_HOST,
                "http://2130706433:8642/" to TermuxEndpointRejection.NON_LOOPBACK_HOST,
                "http://127.0.0.1/" to TermuxEndpointRejection.INVALID_PORT,
                "http://127.0.0.1" to TermuxEndpointRejection.INVALID_PORT,
                "http://127.0.0.1:/" to TermuxEndpointRejection.INVALID_PORT,
                "http://127.0.0.1:0/" to TermuxEndpointRejection.INVALID_PORT,
                "http://127.0.0.1:80/" to TermuxEndpointRejection.INVALID_PORT,
                "http://127.0.0.1:1023/" to TermuxEndpointRejection.INVALID_PORT,
                "http://127.0.0.1:65536/" to TermuxEndpointRejection.INVALID_PORT,
                "http://127.0.0.1:08642/" to TermuxEndpointRejection.INVALID_PORT,
                "http://127.0.0.1:abc/" to TermuxEndpointRejection.INVALID_PORT,
                "http://user@127.0.0.1:8642/" to TermuxEndpointRejection.CREDENTIALS_IN_URL,
                "http://user:pass@127.0.0.1:8642/" to TermuxEndpointRejection.CREDENTIALS_IN_URL,
                "http://127.0.0.1:8642/?token=test" to TermuxEndpointRejection.QUERY_OR_FRAGMENT,
                "http://127.0.0.1:8642/#frag" to TermuxEndpointRejection.QUERY_OR_FRAGMENT,
                "http://127.0.0.1:8642/api?a=1" to TermuxEndpointRejection.QUERY_OR_FRAGMENT,
                "http://127.0.0.1:8642/api" to TermuxEndpointRejection.NON_ROOT_PATH,
                "http://127.0.0.1:8642//" to TermuxEndpointRejection.NON_ROOT_PATH,
                "http://127.0.0.1:8642/a/.." to TermuxEndpointRejection.NON_ROOT_PATH,
                "http://127.0.0.1:8642/%2e" to TermuxEndpointRejection.NON_ROOT_PATH,
                "http://127.0.0.1:8642\\" to TermuxEndpointRejection.INVALID_URL,
                "http://127.0.0.1:8642/ " to TermuxEndpointRejection.INVALID_URL,
                "http://127.0.0.1:8642/\n" to TermuxEndpointRejection.INVALID_URL,
                "http://127.0.0.1:8642/\u200b" to TermuxEndpointRejection.INVALID_URL,
                "127.0.0.1:8642" to TermuxEndpointRejection.INVALID_URL,
                "http://127.0.0.1:8642:8642/" to TermuxEndpointRejection.INVALID_URL,
                "http://[::1:8642/" to TermuxEndpointRejection.INVALID_URL,
            )
        for ((raw, expectedReason) in rejectedCases) {
            val result =
                validateTermuxLoopbackEndpoint(
                    rawUrl = raw,
                    hasExplicitEndpointAuth = true,
                    authConfiguredForOrigin = true,
                )
            assertEquals("Unexpected result for $raw", TermuxEndpointValidation.Rejected(expectedReason), result)
        }

        assertThrows(IllegalArgumentException::class.java) {
            TermuxEndpointValidation.Accepted(
                origin = "http://127.0.0.1:8642/".toHttpUrl(),
                requiresEndpointAuth = false,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            TermuxEndpointValidation.Accepted(
                origin = "http://192.168.1.10:8642/".toHttpUrl(),
                requiresEndpointAuth = true,
            )
        }
    }

    @Test
    fun termuxLaunchPolicyFailsClosedAndAllowsOnlyFixedLifecycleArgs() {
        val now = 1_000_000L
        val origin = "http://127.0.0.1:8642/".toHttpUrl()
        val otherPortOrigin = "http://127.0.0.1:9000/".toHttpUrl()
        val otherSchemeOrigin = "https://127.0.0.1:8642/".toHttpUrl()
        val device = "device-1"

        fun makeGrant(
            userId: String = "user-1",
            botScope: String = "bot-main",
            deviceId: String = device,
            targetOrigin: HttpUrl = origin,
            allowedActions: Set<TermuxGatewayAction> =
                setOf(TermuxGatewayAction.START_GATEWAY, TermuxGatewayAction.CHECK_STATUS),
            expiresAtEpochMs: Long = now + 60_000L,
            userOptedIn: Boolean = true,
            revoked: Boolean = false,
        ) = TermuxRunCommandGrant(
            userId = userId,
            botScope = botScope,
            deviceId = deviceId,
            targetOrigin = targetOrigin,
            allowedActions = allowedActions,
            expiresAtEpochMs = expiresAtEpochMs,
            userOptedIn = userOptedIn,
            revoked = revoked,
        )

        val defaultOptInGrant =
            TermuxRunCommandGrant(
                userId = "user-1",
                botScope = "bot-main",
                deviceId = device,
                targetOrigin = origin,
                allowedActions = setOf(TermuxGatewayAction.CHECK_STATUS),
                expiresAtEpochMs = now + 60_000L,
            )
        assertFalse(defaultOptInGrant.userOptedIn)
        assertEquals(
            TermuxLaunchDecision.Denied(TermuxLaunchDenial.NOT_OPTED_IN),
            TermuxGatewayLaunchPolicy.authorize(
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = defaultOptInGrant,
                userId = "user-1",
                botScope = "bot-main",
                deviceId = device,
                targetOrigin = origin,
                nowEpochMs = now,
            ),
        )

        assertThrows(IllegalArgumentException::class.java) {
            makeGrant(targetOrigin = "http://192.168.1.10:8642/".toHttpUrl())
        }
        assertThrows(IllegalArgumentException::class.java) {
            makeGrant(targetOrigin = "http://127.0.0.1:8642/api".toHttpUrl())
        }

        val validGrant = makeGrant()

        assertEquals(
            TermuxLaunchDecision.Denied(TermuxLaunchDenial.GRANT_MISSING),
            TermuxGatewayLaunchPolicy.authorize(
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = null,
                userId = "user-1",
                botScope = "bot-main",
                deviceId = device,
                targetOrigin = origin,
                nowEpochMs = now,
            ),
        )
        assertEquals(
            TermuxLaunchDecision.Denied(TermuxLaunchDenial.NOT_OPTED_IN),
            TermuxGatewayLaunchPolicy.authorize(
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = makeGrant(userOptedIn = false),
                userId = "user-1",
                botScope = "bot-main",
                deviceId = device,
                targetOrigin = origin,
                nowEpochMs = now,
            ),
        )

        val revokedGrant = validGrant.revoke()
        assertFalse(revokedGrant.allows(TermuxGatewayAction.START_GATEWAY, "user-1", "bot-main", device, origin, now))
        assertEquals(
            TermuxLaunchDecision.Denied(TermuxLaunchDenial.GRANT_REVOKED),
            TermuxGatewayLaunchPolicy.authorize(
                action = TermuxGatewayAction.START_GATEWAY,
                grant = revokedGrant,
                userId = "user-1",
                botScope = "bot-main",
                deviceId = device,
                targetOrigin = origin,
                nowEpochMs = now,
            ),
        )

        for (expiredAt in listOf(validGrant.expiresAtEpochMs, validGrant.expiresAtEpochMs + 1L)) {
            assertFalse(
                validGrant.allows(
                    TermuxGatewayAction.CHECK_STATUS,
                    "user-1",
                    "bot-main",
                    device,
                    origin,
                    expiredAt,
                ),
            )
            assertEquals(
                TermuxLaunchDecision.Denied(TermuxLaunchDenial.GRANT_EXPIRED),
                TermuxGatewayLaunchPolicy.authorize(
                    action = TermuxGatewayAction.CHECK_STATUS,
                    grant = validGrant,
                    userId = "user-1",
                    botScope = "bot-main",
                    deviceId = device,
                    targetOrigin = origin,
                    nowEpochMs = expiredAt,
                ),
            )
        }

        val scopeMismatches =
            listOf(
                listOf(validGrant, "user-2", "bot-main", device, origin),
                listOf(validGrant, "user-1", "bot-other", device, origin),
                listOf(validGrant, "user-1", "bot-main", "device-2", origin),
                listOf(validGrant, "user-1", "bot-main", device, otherPortOrigin),
                listOf(validGrant, "user-1", "bot-main", device, otherSchemeOrigin),
                listOf(validGrant, "user-1", "bot-main", device, "http://127.0.0.1:8642/api".toHttpUrl()),
                listOf(validGrant, "   ", "bot-main", device, origin),
                listOf(validGrant, "user-1", "", device, origin),
                listOf(validGrant, "user-1", "bot-main", "  ", origin),
                listOf(makeGrant(userId = ""), "", "bot-main", device, origin),
                listOf(makeGrant(botScope = " "), "user-1", " ", device, origin),
                listOf(makeGrant(deviceId = ""), "user-1", "bot-main", "", origin),
            )
        for (entry in scopeMismatches) {
            val grant = entry[0] as TermuxRunCommandGrant
            val userId = entry[1] as String
            val botScope = entry[2] as String
            val deviceId = entry[3] as String
            val targetOrigin = entry[4] as HttpUrl
            assertFalse(grant.allows(TermuxGatewayAction.CHECK_STATUS, userId, botScope, deviceId, targetOrigin, now))
            assertEquals(
                TermuxLaunchDecision.Denied(TermuxLaunchDenial.SCOPE_MISMATCH),
                TermuxGatewayLaunchPolicy.authorize(
                    action = TermuxGatewayAction.CHECK_STATUS,
                    grant = grant,
                    userId = userId,
                    botScope = botScope,
                    deviceId = deviceId,
                    targetOrigin = targetOrigin,
                    nowEpochMs = now,
                ),
            )
        }

        assertEquals(
            setOf(TermuxGatewayAction.START_GATEWAY, TermuxGatewayAction.CHECK_STATUS),
            TermuxGatewayAction.entries.toSet(),
        )
        val statusOnlyGrant = makeGrant(allowedActions = setOf(TermuxGatewayAction.CHECK_STATUS))
        assertFalse(statusOnlyGrant.allows(TermuxGatewayAction.START_GATEWAY, "user-1", "bot-main", device, origin, now))
        assertEquals(
            TermuxLaunchDecision.Denied(TermuxLaunchDenial.ACTION_NOT_ALLOWED),
            TermuxGatewayLaunchPolicy.authorize(
                action = TermuxGatewayAction.START_GATEWAY,
                grant = statusOnlyGrant,
                userId = "user-1",
                botScope = "bot-main",
                deviceId = device,
                targetOrigin = origin,
                nowEpochMs = now,
            ),
        )

        for (override in listOf("", "rm -rf /", "hermes && id", "hermes gateway status")) {
            assertEquals(
                TermuxLaunchDecision.Denied(TermuxLaunchDenial.ARBITRARY_COMMAND_REJECTED),
                TermuxGatewayLaunchPolicy.authorize(
                    action = TermuxGatewayAction.CHECK_STATUS,
                    grant = validGrant,
                    userId = "user-1",
                    botScope = "bot-main",
                    deviceId = device,
                    targetOrigin = origin,
                    nowEpochMs = now,
                    rawCommandOverride = override,
                ),
            )
            assertEquals(
                TermuxLaunchDecision.Denied(TermuxLaunchDenial.ARBITRARY_COMMAND_REJECTED),
                TermuxGatewayLaunchPolicy.authorize(
                    action = TermuxGatewayAction.CHECK_STATUS,
                    grant = null,
                    userId = "user-1",
                    botScope = "bot-main",
                    deviceId = device,
                    targetOrigin = origin,
                    nowEpochMs = now,
                    rawCommandOverride = override,
                ),
            )
        }

        val mutableSource = mutableSetOf(TermuxGatewayAction.CHECK_STATUS)
        val isolatedGrant = makeGrant(allowedActions = mutableSource)
        mutableSource.add(TermuxGatewayAction.START_GATEWAY)
        assertFalse(isolatedGrant.allows(TermuxGatewayAction.START_GATEWAY, "user-1", "bot-main", device, origin, now))
        assertThrows(UnsupportedOperationException::class.java) {
            (isolatedGrant.allowedActions as MutableSet<TermuxGatewayAction>).add(TermuxGatewayAction.START_GATEWAY)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TermuxLaunchDecision.Permitted(TermuxGatewayAction.CHECK_STATUS, "sh", listOf("-c", "id"))
        }

        val allActionsGrant = makeGrant(allowedActions = TermuxGatewayAction.entries.toSet())
        val expectedArgs =
            mapOf(
                TermuxGatewayAction.START_GATEWAY to listOf("gateway", "start"),
                TermuxGatewayAction.CHECK_STATUS to listOf("gateway", "status"),
            )
        for ((action, args) in expectedArgs) {
            assertTrue(allActionsGrant.allows(action, "user-1", "bot-main", device, origin, now))
            val decision =
                TermuxGatewayLaunchPolicy.authorize(
                    action = action,
                    grant = allActionsGrant,
                    userId = "user-1",
                    botScope = "bot-main",
                    deviceId = device,
                    targetOrigin = origin,
                    nowEpochMs = now,
                )
            assertTrue(decision is TermuxLaunchDecision.Permitted)
            val permitted = decision as TermuxLaunchDecision.Permitted
            assertEquals(action, permitted.action)
            assertEquals("hermes", permitted.executable)
            assertEquals(args, permitted.arguments)
            assertFalse(permitted.arguments.contains("-c"))
            assertFalse(permitted.executable in setOf("sh", "/bin/sh", "bash"))
            assertThrows(UnsupportedOperationException::class.java) {
                (permitted.arguments as MutableList<String>).add("--evil")
            }
        }
    }
}
