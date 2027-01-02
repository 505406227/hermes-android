package app.hermes.android

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantPermissionNoticeTest {
    private fun items(
        capability: MobileCapability,
        snapshot: MobileGrantOsPermissionSnapshot,
        scope: MobileDataScope = MobileDataScope(),
    ) = evaluateCapabilityPermissionItems(
        capability = capability,
        selectedOperations = setOf(MobileOperationType.READ),
        dataScope = scope,
        allowBackground = false,
        snapshot = snapshot,
        context = TestXmlResources.contextFor(HermesLocale.ZH_CN),
    )

    @Test fun returningFromExactAlarmsUsesTheNewRowsEvenWhenNotificationAccessIsMissing() {
        val before = MobileGrantOsPermissionSnapshot()
        val rows = items(MobileCapability.REMINDERS, before)
        val alarm = rows.single { it.id == "reminders.exact_alarm" }
        val destination = (alarm.action as GrantPermissionActionKind.OpenSystemSettings).request.destination
        assertEquals(SystemPermissionDestination.EXACT_ALARM, destination)
        val launched = SystemPermissionLaunchResult.Launched(destination, SystemIntentSpec("settings"), usedFallback = false)
        assertNull(alarm.launchNotice(launched))
        assertNull(alarm.launchNotice(launched.copy(usedFallback = true)))

        val failed = requireNotNull(alarm.launchNotice(SystemPermissionLaunchResult.Failed(destination, "找不到设置入口")))
        assertEquals("找不到设置入口", failed.messageFor(rows))
        val after = before.copy(exactAlarmGranted = true)
        val updated = items(MobileCapability.REMINDERS, after)
        assertEquals(RuntimePermissionState.GRANTED, updated.single { it.id == alarm.id }.state)
        assertTrue(updated.single { it.id == "reminders.notifications" }.action is GrantPermissionActionKind.RequestRuntimePermissions)
        assertNull(failed.messageFor(updated))
        assertNull(failed.messageFor(items(MobileCapability.LOCATION, after)))
    }

    @Test fun locationFailureEndsWhenTheSourceIsOnOrTheAccuracyChoiceChanges() {
        val disabled = MobileGrantOsPermissionSnapshot(locationServiceEnabled = false)
        val location = items(MobileCapability.LOCATION, disabled)
        val source = location.single { it.action == GrantPermissionActionKind.OpenLocationSettings }
        val failure = GrantPermissionNotice.LaunchFailure(source, "定位设置不可用")
        assertEquals("定位设置不可用", failure.messageFor(location))
        val denied =
            disabled.copy(
                locationServiceEnabled = true,
                requestedPermissions = setOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
            )
        val coarse = items(MobileCapability.LOCATION, denied)
        assertNull(failure.messageFor(coarse))
        val precise = items(MobileCapability.LOCATION, denied, MobileDataScope(locationPrecision = LocationScopePrecision.PRECISE))
        val deniedItem = precise.single()
        assertEquals(RuntimePermissionState.PERMANENTLY_DENIED, deniedItem.state)
        assertEquals(coarse.single().id, deniedItem.id)
        val blocked = GrantPermissionNotice.LaunchFailure(deniedItem, "应用设置不可用")
        assertEquals("应用设置不可用", blocked.messageFor(precise))
        assertNull(blocked.messageFor(coarse))
        assertNull(blocked.messageFor(items(MobileCapability.CONTACTS, denied)))
    }

    @Test fun healthProbeFailureStaysInHealthRowsUntilARefreshSucceeds() {
        val failed = MobileGrantOsPermissionSnapshot(healthConnectLoadError = "无法检测健康状态")
        assertEquals("无法检测健康状态", items(MobileCapability.HEALTH, failed).single().detail)
        val available = failed.copy(healthConnectAvailability = HealthConnectAvailability.Available)
        val app = items(MobileCapability.HEALTH, available).single { it.id == "health.connected_apps" }
        assertEquals("无法检测健康状态", app.detail)
        val restored =
            available.copy(
                healthConnectLoadError = null,
                healthConnectPermissionsLoaded = true,
                localHealthSources = LocalHealthSources(emptySet()),
            )
        assertTrue(items(MobileCapability.HEALTH, restored).none { it.detail == app.detail })
        assertTrue(items(MobileCapability.LOCATION, failed).none { it.detail == app.detail })
    }

    @Test fun folderFailureIsVisibleEvenWithNoMissingPermissionsAndNeverFollowsTheNextStep() {
        val error = GrantPermissionNotice.Folder("无法持久化该文件夹权限，请重新选择。")
        assertEquals(error.message, error.messageFor(emptyList(), folderPickerVisible = true))
        assertNull(error.messageFor(emptyList()))
        assertNull(error.messageFor(items(MobileCapability.LOCATION, MobileGrantOsPermissionSnapshot())))
        val folders = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS)
        assertEquals(error.message, error.messageFor(items(MobileCapability.FILES, MobileGrantOsPermissionSnapshot(), folders)))
    }
}
