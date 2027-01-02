package app.hermes.android

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class TermuxRunCommandLauncherTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class InMemoryPrefs : SharedPreferences {
        private val values = linkedMapOf<String, Any?>()

        fun seedRaw(
            key: String,
            value: Any?,
        ) {
            values[key] = value
        }

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? =
            when (val raw = values[key]) {
                null -> defValue
                is String -> raw
                else -> throw ClassCastException("Expected String for $key")
            }

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = defValues

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean =
            when (val raw = values[key]) {
                null -> defValue
                is Boolean -> raw
                else -> throw ClassCastException("Expected Boolean for $key")
            }

        override fun contains(key: String?): Boolean = values.containsKey(key)

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = linkedMapOf<String, Any?>()
                private val removals = linkedSetOf<String>()
                private var clearAll = false

                override fun putString(
                    key: String?,
                    value: String?,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            removals.remove(key)
                            pending[key] = value
                        }
                    }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ): SharedPreferences.Editor = this

                override fun putInt(
                    key: String?,
                    value: Int,
                ): SharedPreferences.Editor = this

                override fun putLong(
                    key: String?,
                    value: Long,
                ): SharedPreferences.Editor = this

                override fun putFloat(
                    key: String?,
                    value: Float,
                ): SharedPreferences.Editor = this

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            removals.remove(key)
                            pending[key] = value
                        }
                    }

                override fun remove(key: String?): SharedPreferences.Editor =
                    apply {
                        if (key != null) {
                            pending.remove(key)
                            removals.add(key)
                        }
                    }

                override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

                override fun commit(): Boolean {
                    apply()
                    return true
                }

                override fun apply() {
                    if (clearAll) values.clear()
                    removals.forEach { values.remove(it) }
                    values.putAll(pending)
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    @Test
    fun termuxCompanionStorePersistsOptInAndResetsOnClearEndpointChangeAndCorruption() {
        val prefs = InMemoryPrefs()
        val store = TermuxCompanionStore(prefs)

        assertFalse(store.read().launchManagementOptIn)

        store.setLaunchManagementOptIn(true)
        assertTrue(store.read().launchManagementOptIn)
        assertNull(store.read().endpointUrl)

        val port8642 =
            validateTermuxLoopbackEndpoint("http://127.0.0.1:8642/", true, true) as TermuxEndpointValidation.Accepted
        val port9000 =
            validateTermuxLoopbackEndpoint("http://127.0.0.1:9000/", true, true) as TermuxEndpointValidation.Accepted

        store.save(port8642, enabled = true, explicitAuthConfirmed = true)
        assertTrue(store.read().launchManagementOptIn)
        assertEquals("http://127.0.0.1:8642/", store.read().endpointUrl)

        // Re-saving the same endpoint keeps the user's explicit choice.
        store.save(port8642, enabled = true, explicitAuthConfirmed = true)
        assertTrue(store.read().launchManagementOptIn)

        // Changing to a different endpoint resets opt-in so consent cannot silently carry over.
        store.save(port9000, enabled = true, explicitAuthConfirmed = true)
        assertFalse(store.read().launchManagementOptIn)

        store.setLaunchManagementOptIn(true)
        assertTrue(store.read().launchManagementOptIn)
        store.clear()
        val cleared = store.read()
        assertNull(cleared.endpointUrl)
        assertFalse(cleared.enabled)
        assertFalse(cleared.explicitAuthConfirmed)
        assertFalse(cleared.launchManagementOptIn)

        // Corrupted non-loopback endpoint purges stored state including opt-in.
        store.setLaunchManagementOptIn(true)
        prefs.seedRaw("endpoint", "http://example.com:8642/")
        prefs.seedRaw("enabled", true)
        prefs.seedRaw("explicit_auth_confirmed", true)
        val purged = store.read()
        assertNull(purged.endpointUrl)
        assertFalse(purged.enabled)
        assertFalse(purged.explicitAuthConfirmed)
        assertFalse(purged.launchManagementOptIn)

        // Wrong preference type degrades safely to false.
        prefs.seedRaw("launch_management_opt_in", "yes")
        assertFalse(store.read().launchManagementOptIn)

        val keys = prefs.all.keys
        assertTrue(
            keys.none { key ->
                val lower = key.lowercase()
                "grant" in lower || "token" in lower || "password" in lower || "secret" in lower || "expire" in lower
            },
        )
    }

    @Test
    fun termuxGatewayActionOmitsGlobalStop() {
        assertEquals(
            setOf(TermuxGatewayAction.START_GATEWAY, TermuxGatewayAction.CHECK_STATUS),
            TermuxGatewayAction.entries.toSet(),
        )
        assertTrue(TermuxGatewayAction.entries.none { "STOP" in it.name })
    }

    @Test
    fun buildTermuxRunCommandIntentSpecUsesOnlyFixedBinaryAndAllowlistedArgs() {
        val cases =
            listOf(
                Triple(
                    TermuxGatewayAction.CHECK_STATUS,
                    listOf("gateway", "status"),
                    "hermes gateway status",
                ),
                Triple(
                    TermuxGatewayAction.START_GATEWAY,
                    listOf("gateway", "start"),
                    "hermes gateway start",
                ),
            )
        for ((action, expectedArgs, expectedDisplay) in cases) {
            val permitted = TermuxLaunchDecision.Permitted(action, "hermes", expectedArgs)
            val spec = buildTermuxRunCommandIntentSpec(permitted)
            assertEquals("com.termux.RUN_COMMAND", spec.action)
            assertEquals("com.termux", spec.targetPackage)
            assertEquals("com.termux.app.RunCommandService", spec.targetService)
            assertEquals("/data/data/com.termux/files/usr/bin/hermes", spec.commandPath)
            assertEquals(expectedArgs, spec.arguments)
            assertTrue(spec.background)
            assertEquals(expectedDisplay, formatTermuxGatewayCommand(action))
        }
    }

    @Test
    fun dispatchTermuxGatewayActionFailsClosedAcrossAllGuardsAndNeverRetries() {
        val device = DeliveryPersistenceTest.Device(temp.newFolder())
        val origin = "http://127.0.0.1:8642/".toHttpUrl()
        val otherOrigin = "http://127.0.0.1:9000/".toHttpUrl()
        val now = 10_000_000L
        val validCap = TermuxRunCommandCapability(termuxInstalled = true, hasRunCommandPermission = true)

        fun grant(
            optedIn: Boolean = true,
            revoked: Boolean = false,
            expiresAt: Long = now + TERMUX_RUN_COMMAND_GRANT_TTL_MS,
            actions: Set<TermuxGatewayAction> = TermuxGatewayAction.entries.toSet(),
        ) = TermuxRunCommandGrant(
            userId = "user-1",
            botScope = "default",
            deviceId = "dev-1",
            targetOrigin = origin,
            allowedActions = actions,
            expiresAtEpochMs = expiresAt,
            userOptedIn = optedIn,
            revoked = revoked,
        )

        val starts = AtomicInteger(0)
        val starter: (Intent) -> Boolean = {
            starts.incrementAndGet()
            true
        }

        assertEquals(
            TermuxRunCommandDispatchResult.Denied(TermuxLaunchDenial.GRANT_MISSING),
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = null,
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = origin,
                nowEpochMs = now,
                capabilityProvider = { validCap },
                serviceStarter = starter,
            ),
        )
        assertEquals(
            TermuxRunCommandDispatchResult.Denied(TermuxLaunchDenial.NOT_OPTED_IN),
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = grant(optedIn = false),
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = origin,
                nowEpochMs = now,
                capabilityProvider = { validCap },
                serviceStarter = starter,
            ),
        )
        assertEquals(
            TermuxRunCommandDispatchResult.Denied(TermuxLaunchDenial.GRANT_REVOKED),
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.START_GATEWAY,
                grant = grant(revoked = true),
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = origin,
                nowEpochMs = now,
                capabilityProvider = { validCap },
                serviceStarter = starter,
            ),
        )
        assertEquals(
            TermuxRunCommandDispatchResult.Denied(TermuxLaunchDenial.GRANT_EXPIRED),
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.START_GATEWAY,
                grant = grant(expiresAt = now),
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = origin,
                nowEpochMs = now,
                capabilityProvider = { validCap },
                serviceStarter = starter,
            ),
        )
        assertEquals(
            TermuxRunCommandDispatchResult.Denied(TermuxLaunchDenial.SCOPE_MISMATCH),
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.START_GATEWAY,
                grant = grant(),
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = otherOrigin,
                nowEpochMs = now,
                capabilityProvider = { validCap },
                serviceStarter = starter,
            ),
        )
        assertEquals(
            TermuxRunCommandDispatchResult.Denied(TermuxLaunchDenial.ACTION_NOT_ALLOWED),
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.START_GATEWAY,
                grant = grant(actions = setOf(TermuxGatewayAction.CHECK_STATUS)),
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = origin,
                nowEpochMs = now,
                capabilityProvider = { validCap },
                serviceStarter = starter,
            ),
        )
        assertEquals(
            TermuxRunCommandDispatchResult.TermuxNotInstalled,
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = grant(),
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = origin,
                nowEpochMs = now,
                capabilityProvider = {
                    TermuxRunCommandCapability(termuxInstalled = false, hasRunCommandPermission = true)
                },
                serviceStarter = starter,
            ),
        )
        assertEquals(
            TermuxRunCommandDispatchResult.PermissionRequired,
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = grant(),
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = origin,
                nowEpochMs = now,
                capabilityProvider = {
                    TermuxRunCommandCapability(termuxInstalled = true, hasRunCommandPermission = false)
                },
                serviceStarter = starter,
            ),
        )
        assertEquals(0, starts.get())

        val securityAttempts = AtomicInteger(0)
        assertEquals(
            TermuxRunCommandDispatchResult.ExternalAppsOrBackgroundBlocked("allow-external-apps disabled"),
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.START_GATEWAY,
                grant = grant(),
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = origin,
                nowEpochMs = now,
                capabilityProvider = { validCap },
                serviceStarter = {
                    securityAttempts.incrementAndGet()
                    throw SecurityException("allow-external-apps disabled")
                },
            ),
        )
        assertEquals(1, securityAttempts.get())

        val backgroundAttempts = AtomicInteger(0)
        assertEquals(
            TermuxRunCommandDispatchResult.ExternalAppsOrBackgroundBlocked("background start blocked"),
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = grant(),
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = origin,
                nowEpochMs = now,
                capabilityProvider = { validCap },
                serviceStarter = {
                    backgroundAttempts.incrementAndGet()
                    throw IllegalStateException("background start blocked")
                },
            ),
        )
        assertEquals(1, backgroundAttempts.get())

        val nullStartAttempts = AtomicInteger(0)
        val nullStartResult =
            dispatchTermuxGatewayAction(
                context = device,
                action = TermuxGatewayAction.CHECK_STATUS,
                grant = grant(),
                userId = "user-1",
                botScope = "default",
                deviceId = "dev-1",
                targetOrigin = origin,
                nowEpochMs = now,
                capabilityProvider = { validCap },
                serviceStarter = {
                    nullStartAttempts.incrementAndGet()
                    false
                },
            )
        assertEquals(
            TermuxRunCommandDispatchResult.ExternalAppsOrBackgroundBlocked("termux_service_unavailable"),
            nullStartResult,
        )
        assertEquals(1, nullStartAttempts.get())
        assertEquals(0, starts.get())

        for (action in TermuxGatewayAction.entries) {
            val result =
                dispatchTermuxGatewayAction(
                    context = device,
                    action = action,
                    grant = grant(actions = setOf(action)),
                    userId = "user-1",
                    botScope = "default",
                    deviceId = "dev-1",
                    targetOrigin = origin,
                    nowEpochMs = now,
                    capabilityProvider = { validCap },
                    serviceStarter = starter,
                )
            assertEquals(TermuxRunCommandDispatchResult.Dispatched(action), result)
        }
        assertEquals(2, starts.get())
    }

    @Test
    fun dashboardOptInAndLifecycleActionsNeverAutoDispatchRunCommand() {
        val device = DeliveryPersistenceTest.Device(temp.newFolder())
        val resources = TestXmlResources.resourcesFor(HermesLocale.EN)
        val dashboard =
            DashboardSessions(
                context = device,
                discoveryTransport = OkHttpClient(),
                resourcesProvider = { resources },
            )
        val starts = AtomicInteger(0)
        val ready = TermuxRunCommandCapability(termuxInstalled = true, hasRunCommandPermission = true)

        assertFalse(dashboard.companionTermux.launchManagementOptIn)

        assertEquals(
            TermuxRunCommandDispatchResult.Denied(TermuxLaunchDenial.NOT_OPTED_IN),
            dashboard.runCompanionTermuxGatewayAction(
                action = TermuxGatewayAction.CHECK_STATUS,
                rawUrl = "http://127.0.0.1:8642/",
                capabilityProvider = { ready },
                serviceStarter = {
                    starts.incrementAndGet()
                    true
                },
            ),
        )
        assertEquals(
            TermuxRunCommandDispatchResult.InvalidEndpoint(TermuxEndpointRejection.NON_LOOPBACK_HOST),
            dashboard.runCompanionTermuxGatewayAction(
                action = TermuxGatewayAction.START_GATEWAY,
                rawUrl = "http://example.com:8642/",
                capabilityProvider = { ready },
                serviceStarter = {
                    starts.incrementAndGet()
                    true
                },
            ),
        )
        assertEquals(0, starts.get())

        dashboard.setCompanionTermuxLaunchOptIn(true)
        assertTrue(dashboard.companionTermux.launchManagementOptIn)

        val dispatched =
            dashboard.runCompanionTermuxGatewayAction(
                action = TermuxGatewayAction.CHECK_STATUS,
                rawUrl = "http://127.0.0.1:8642",
                capabilityProvider = { ready },
                serviceStarter = {
                    starts.incrementAndGet()
                    true
                },
            )
        assertEquals(TermuxRunCommandDispatchResult.Dispatched(TermuxGatewayAction.CHECK_STATUS), dispatched)
        assertFalse(dashboard.isCompanionTermuxConnected)
        assertNull(dashboard.account)
        assertFalse(dashboard.companionTermux.enabled)
        assertEquals(1, starts.get())

        val started =
            dashboard.runCompanionTermuxGatewayAction(
                action = TermuxGatewayAction.START_GATEWAY,
                rawUrl = "http://127.0.0.1:8642/",
                capabilityProvider = { ready },
                serviceStarter = {
                    starts.incrementAndGet()
                    true
                },
            )
        assertEquals(TermuxRunCommandDispatchResult.Dispatched(TermuxGatewayAction.START_GATEWAY), started)
        assertFalse(dashboard.isCompanionTermuxConnected)
        assertNull(dashboard.account)
        assertFalse(dashboard.companionTermux.enabled)
        assertEquals(2, starts.get())

        // No grant or secret may be persisted in TermuxCompanionStore preferences.
        val storedPrefs = device.getSharedPreferences(TERMUX_COMPANION_PREFS, Context.MODE_PRIVATE)
        assertTrue(
            storedPrefs.all.keys.none { key ->
                val lower = key.lowercase()
                "grant" in lower || "token" in lower || "password" in lower || "secret" in lower || "expire" in lower
            },
        )

        // Opt-out clears transient result and never dispatches RUN_COMMAND.
        dashboard.setCompanionTermuxLaunchOptIn(false)
        assertFalse(dashboard.companionTermux.launchManagementOptIn)
        assertNull(dashboard.companionTermuxLaunchResult)
        assertEquals(2, starts.get())

        // Disconnect and disable clear transient result and never dispatch RUN_COMMAND.
        dashboard.setCompanionTermuxLaunchOptIn(true)
        dashboard.runCompanionTermuxGatewayAction(
            action = TermuxGatewayAction.CHECK_STATUS,
            rawUrl = "http://127.0.0.1:8642/",
            capabilityProvider = { ready },
            serviceStarter = {
                starts.incrementAndGet()
                true
            },
        )
        assertEquals(3, starts.get())

        dashboard.disconnectCompanionTermux(clearCredentials = false)
        assertNull(dashboard.companionTermuxLaunchResult)
        assertEquals(3, starts.get())

        dashboard.runCompanionTermuxGatewayAction(
            action = TermuxGatewayAction.CHECK_STATUS,
            rawUrl = "http://127.0.0.1:8642/",
            capabilityProvider = { ready },
            serviceStarter = {
                starts.incrementAndGet()
                true
            },
        )
        assertEquals(4, starts.get())

        dashboard.disableCompanionTermux(clearCredentials = false)
        assertFalse(dashboard.companionTermux.enabled)
        assertFalse(dashboard.companionTermux.launchManagementOptIn)
        assertNull(dashboard.companionTermuxLaunchResult)
        assertEquals(4, starts.get())
    }

    @Test
    fun localizedTermuxLaunchResultUsesNeutralToneForDispatchedActions() {
        val resources = TestXmlResources.resourcesFor(HermesLocale.EN)
        for (action in listOf(TermuxGatewayAction.START_GATEWAY, TermuxGatewayAction.CHECK_STATUS)) {
            val (message, tone) =
                localizedTermuxLaunchResult(
                    TermuxRunCommandDispatchResult.Dispatched(action),
                    resources,
                )
            assertEquals(HermesBadgeTone.Neutral, tone)
            assertEquals(
                resources.getString(R.string.termux_launch_result_dispatched, formatTermuxGatewayCommand(action)),
                message,
            )
        }
    }
}
