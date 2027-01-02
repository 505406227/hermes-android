package app.hermes.android

import android.content.pm.PackageManager
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class TermuxRunCommandDeviceTest {
    @Test
    fun manifestDeclaresTermuxRunCommandPermission() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val info =
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
            )
        val requested = info.requestedPermissions?.toSet().orEmpty()
        assertTrue(
            "Expected $TERMUX_RUN_COMMAND_PERMISSION in requestedPermissions",
            TERMUX_RUN_COMMAND_PERMISSION in requested,
        )
    }

    @Test
    fun capabilityCheckAndDispatchFailClosedWhenTermuxAbsent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val capability = inspectTermuxRunCommandCapability(context)
        assertFalse("Clean API 34 AVD should not have Termux installed", capability.termuxInstalled)
        assertFalse(
            "RUN_COMMAND permission must not be granted when Termux is absent",
            capability.hasRunCommandPermission,
        )

        val origin = "http://127.0.0.1:8642/".toHttpUrl()
        val now = System.currentTimeMillis()
        val grant =
            TermuxRunCommandGrant(
                userId = "device-test-user",
                botScope = "default",
                deviceId = "device-test-id",
                targetOrigin = origin,
                allowedActions = setOf(TermuxGatewayAction.CHECK_STATUS),
                expiresAtEpochMs = now + TERMUX_RUN_COMMAND_GRANT_TTL_MS,
                userOptedIn = true,
            )
        val starts = AtomicInteger(0)
        val result =
            dispatchTermuxGatewayAction(
                context = context,
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = grant,
                userId = "device-test-user",
                botScope = "default",
                deviceId = "device-test-id",
                targetOrigin = origin,
                nowEpochMs = now,
                serviceStarter = {
                    starts.incrementAndGet()
                    true
                },
            )
        assertEquals(TermuxRunCommandDispatchResult.TermuxNotInstalled, result)
        assertEquals(0, starts.get())
    }

    @Test
    fun intentBuildersProduceExpectedExplicitRunCommandAndAppSettingsIntents() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals(
            setOf("START_GATEWAY", "CHECK_STATUS"),
            TermuxGatewayAction.entries.map { it.name }.toSet(),
        )
        val cases =
            listOf(
                TermuxGatewayAction.CHECK_STATUS to arrayOf("gateway", "status"),
                TermuxGatewayAction.START_GATEWAY to arrayOf("gateway", "start"),
            )
        for ((action, expectedArgs) in cases) {
            val permitted = TermuxLaunchDecision.Permitted(action, "hermes", expectedArgs.toList())
            val intent = buildTermuxRunCommandIntent(permitted)
            assertEquals(TERMUX_RUN_COMMAND_ACTION, intent.action)
            assertEquals(TERMUX_PACKAGE, intent.component?.packageName)
            assertEquals(TERMUX_RUN_COMMAND_SERVICE, intent.component?.className)
            assertEquals(
                "${TERMUX_USR_BIN_PREFIX}hermes",
                intent.getStringExtra(TERMUX_EXTRA_RUN_COMMAND_PATH),
            )
            assertArrayEquals(
                expectedArgs,
                intent.getStringArrayExtra(TERMUX_EXTRA_RUN_COMMAND_ARGUMENTS),
            )
            assertTrue(intent.getBooleanExtra(TERMUX_EXTRA_RUN_COMMAND_BACKGROUND, false))
        }

        val settingsIntent = buildAppDetailsSettingsIntent(context)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settingsIntent.action)
        assertEquals("package:${context.packageName}", settingsIntent.dataString)
    }
}
