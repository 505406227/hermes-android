package app.hermes.android

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HealthConnectUiWiringTest {
    private val stepsReadPermission = HealthPermission.getReadPermission(StepsRecord::class)

    @Test
    fun evaluateHealthPermissionsExposesConnectedAppsActionWithoutBlockingReadiness() {
        val snapshot =
            MobileGrantOsPermissionSnapshot(
                healthConnectAvailability = HealthConnectAvailability.Available,
                healthConnectGrantedPermissions = setOf(stepsReadPermission),
                healthConnectPermissionsLoaded = true,
                localConnectedHealthSources = listOf("Samsung Health", "com.example.watch"),
                localConnectedHealthSourcesLoaded = true,
            )
        val items =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.HEALTH,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                allowBackground = false,
                snapshot = snapshot,
            )
        val connected = items.first { it.id == "health.connected_apps" }
        assertEquals("已连接的健康应用", connected.title)
        assertEquals("连接健康应用", connected.actionLabel)
        assertEquals("2 个来源", connected.statusLabel)
        assertFalse(connected.requiredForSelectedConfig)
        assertEquals(RuntimePermissionState.GRANTED, connected.state)
        assertTrue(connected.detail.contains("Samsung Health"))
        assertTrue(connected.detail.contains("com.example.watch"))
        assertTrue(connected.detail.contains("不会发给 Bot"))
        assertEquals(
            GrantPermissionActionKind.OpenSystemSettings(
                SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_CONNECTED_APPS),
            ),
            connected.action,
        )

        val grant =
            MobileCapabilityGrant(
                subject = MobileGrantSubject("https://h.example", "acct", "dev", "bot"),
                capability = MobileCapability.HEALTH,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = 1_000L,
            )
        // Optional connected-apps entry must never mark readiness as missing even with zero sources.
        val emptySourcesSnapshot =
            snapshot.copy(
                localConnectedHealthSources = emptyList(),
                localConnectedHealthSourcesLoaded = true,
            )
        assertNull(summarizeCapabilityOsReadiness(MobileCapability.HEALTH, grant, emptySourcesSnapshot))
    }

    @Test
    fun connectedAppsCopyCoversUngrantedEmptyLoadingAndErrorStates() {
        val base =
            MobileGrantOsPermissionSnapshot(
                healthConnectAvailability = HealthConnectAvailability.Available,
            )
        val cases =
            listOf(
                base to "正在检查",
                base.copy(healthConnectLoadError = "perm failed") to "读取失败",
                base.copy(healthConnectPermissionsLoaded = true) to "正在检查",
                base.copy(
                    healthConnectPermissionsLoaded = true,
                    localConnectedHealthSourcesError = "src failed",
                ) to "读取失败",
                base.copy(
                    healthConnectPermissionsLoaded = true,
                    localConnectedHealthSourcesLoaded = true,
                ) to "未授权读取",
                base.copy(
                    healthConnectPermissionsLoaded = true,
                    healthConnectGrantedPermissions = setOf(stepsReadPermission),
                    localConnectedHealthSourcesLoaded = true,
                ) to "暂无来源",
            )
        for ((snapshot, expectedStatus) in cases) {
            val connected =
                evaluateCapabilityPermissionItems(
                    capability = MobileCapability.HEALTH,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                    allowBackground = false,
                    snapshot = snapshot,
                ).first { it.id == "health.connected_apps" }
            assertEquals(expectedStatus, connected.statusLabel)
            assertEquals("连接健康应用", connected.actionLabel)
            assertFalse(connected.requiredForSelectedConfig)
        }
    }

    @Test
    fun readHealthConnectUiStateRefreshesSourcesSkipsUngrantedAndPreservesCancellation() =
        runTest {
            var sourceCalls = 0
            val ungrantedState =
                readHealthConnectUiState(
                    sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
                    grantedPermissionsProvider = { emptySet() },
                    localSourcesProvider = {
                        sourceCalls++
                        listOf("com.example.hidden")
                    },
                )
            assertEquals(0, sourceCalls)
            assertTrue(ungrantedState.permissionsLoaded)
            assertTrue(ungrantedState.localConnectedSourcesLoaded)
            assertTrue(ungrantedState.localConnectedSources.isEmpty())

            val grantedState =
                readHealthConnectUiState(
                    sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
                    grantedPermissionsProvider = { setOf(stepsReadPermission) },
                    localSourcesProvider = { listOf("com.example.watch", "com.example.phone", "com.example.watch") },
                    labelResolver = { pkg -> if (pkg == "com.example.watch") "My Watch" else null },
                )
            assertEquals(listOf("My Watch", "com.example.phone"), grantedState.localConnectedSources)
            assertTrue(grantedState.localConnectedSourcesLoaded)
            assertNull(grantedState.localConnectedSourcesError)

            val sourceFailureState =
                readHealthConnectUiState(
                    sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
                    grantedPermissionsProvider = { setOf(stepsReadPermission) },
                    localSourcesProvider = { error("provider boom") },
                )
            assertTrue(sourceFailureState.permissionsLoaded)
            assertFalse(sourceFailureState.localConnectedSourcesLoaded)
            assertTrue(sourceFailureState.localConnectedSources.isEmpty())
            assertTrue(sourceFailureState.localConnectedSourcesError?.isNotBlank() == true)

            val unavailableState =
                readHealthConnectUiState(
                    sdkStatusProvider = { HealthConnectClient.SDK_UNAVAILABLE },
                    grantedPermissionsProvider = { error("must not call") },
                    localSourcesProvider = { error("must not call") },
                )
            assertTrue(unavailableState.permissionsLoaded)
            assertTrue(unavailableState.localConnectedSourcesLoaded)
            assertTrue(unavailableState.localConnectedSources.isEmpty())

            try {
                readHealthConnectUiState(
                    sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
                    grantedPermissionsProvider = { setOf(stepsReadPermission) },
                    localSourcesProvider = { throw CancellationException("cancelled") },
                )
                fail("Expected CancellationException to propagate")
            } catch (_: CancellationException) {
            }
        }

    @Test
    fun wireRegistrationNeverIncludesLocalConnectedHealthPackageNames() {
        val pkgName = "com.example.privatehealthsource"
        val grant =
            MobileCapabilityGrant(
                subject = MobileGrantSubject("https://h.example", "acct", "dev", "bot"),
                capability = MobileCapability.HEALTH,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = 1_000L,
            )
        val wireJson =
            ConnectorWireRegistration
                .fromActiveGrants(listOf(grant))
                .toJson(token = "t".repeat(32))
                .toString()
        assertFalse(wireJson.contains(pkgName))
        assertFalse(grant.toJson().toString().contains(pkgName))
    }

    @Test
    fun connectedAppsDestinationPlanUsesHealthPermissionsAndManageDataFallback() {
        val plan =
            SystemPermissionRouter.planIntents(
                packageName = "app.hermes.android",
                request = SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_CONNECTED_APPS),
            )
        val actions = plan.candidates.map { it.action }
        assertEquals(SystemPermissionRouter.ACTION_MANAGE_HEALTH_PERMISSIONS, actions.first())
        assertTrue(
            plan.candidates
                .first()
                .stringExtras
                .isEmpty(),
        )
        assertTrue(SystemPermissionRouter.ACTION_MANAGE_HEALTH_DATA in actions)
    }
}
