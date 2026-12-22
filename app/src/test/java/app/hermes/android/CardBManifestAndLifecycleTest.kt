package app.hermes.android

import android.annotation.SuppressLint
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory

class CardBManifestAndLifecycleTest {
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://hermes.example.com",
            accountIdentity = "acct-1",
            deviceId = "dev_phone_1",
            botProfile = "default",
        )

    private class FakePhoneLock(
        initialUnlocked: Boolean = true,
    ) : PhoneLock {
        @Volatile
        var isUnlocked: Boolean = initialUnlocked
        private val listeners = CopyOnWriteArrayList<() -> Unit>()

        override fun unlocked(): Boolean = isUnlocked

        override fun observe(onLock: () -> Unit): AutoCloseable {
            listeners.add(onLock)
            return AutoCloseable { listeners.remove(onLock) }
        }

        fun lockScreen() {
            isUnlocked = false
            listeners.forEach { it() }
        }
    }

    private class RecordingWorkScheduler : RelayWorkScheduler {
        val periodicCalls = mutableListOf<Triple<String, ExistingPeriodicWorkPolicy, PeriodicWorkRequest>>()
        val oneTimeCalls = mutableListOf<Triple<String, ExistingWorkPolicy, OneTimeWorkRequest>>()
        val cancelled = mutableListOf<String>()

        override fun enqueueUniquePeriodic(
            uniqueWorkName: String,
            policy: ExistingPeriodicWorkPolicy,
            request: PeriodicWorkRequest,
        ) {
            periodicCalls += Triple(uniqueWorkName, policy, request)
        }

        override fun enqueueUniqueOneTime(
            uniqueWorkName: String,
            policy: ExistingWorkPolicy,
            request: OneTimeWorkRequest,
        ) {
            oneTimeCalls += Triple(uniqueWorkName, policy, request)
        }

        override fun cancelUniqueWork(uniqueWorkName: String) {
            cancelled += uniqueWorkName
        }
    }

    private fun grant(
        id: String,
        capability: MobileCapability,
        duration: MobileGrantDuration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        allowBackground: Boolean = false,
        allowScreenLocked: Boolean = false,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            grantId = id,
            subject = subject,
            capability = capability,
            allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
            dataScope =
                MobileDataScope(
                    calendarIds = setOf("cal-work"),
                    allReminders = true,
                    locationPrecision = LocationScopePrecision.APPROXIMATE,
                    contactFields = setOf("phone", "email"),
                    healthReadMetrics = setOf("steps", "heart_rate"),
                    healthWriteMetrics = setOf("weight", "water"),
                ),
            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
            duration = duration,
            allowBackground = allowBackground,
            allowScreenLocked = allowScreenLocked,
            createdAtWallMs = 1_000L,
        )

    private fun manifestFile(): File {
        val candidates =
            listOf(
                File("src/main/AndroidManifest.xml"),
                File("app/src/main/AndroidManifest.xml"),
            )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate AndroidManifest.xml from ${File(".").absolutePath}")
    }

    private fun Element.androidAttr(name: String): String =
        getAttributeNS("http://schemas.android.com/apk/res/android", name).ifEmpty {
            getAttribute("android:$name")
        }

    private fun Element.childElements(tag: String): List<Element> {
        val list = getElementsByTagName(tag)
        return List(list.length) { list.item(it) as Element }
    }

    @Test
    fun androidManifestDeclaresLocaleConfigPermissionsHealthConnectComponentsAndDeepLinks() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(manifestFile())
        val manifest = doc.documentElement

        // Permissions
        val permissions =
            manifest.childElements("uses-permission").mapTo(mutableSetOf()) { it.androidAttr("name") }
        assertTrue("android.permission.READ_CONTACTS" in permissions)
        assertTrue("android.permission.WAKE_LOCK" in permissions)
        assertTrue("android.permission.FOREGROUND_SERVICE" in permissions)
        assertTrue("android.permission.FOREGROUND_SERVICE_DATA_SYNC" in permissions)
        assertTrue("android.permission.MANAGE_EXTERNAL_STORAGE" in permissions)

        val expectedHealthPermissions =
            HealthConnectPermissionCatalog.requiredReadPermissions(HEALTH_ANDROID_SUPPORTED_METRICS) +
                HealthConnectPermissionCatalog.requiredWritePermissions(UPSTREAM_HEALTH_WRITE_METRICS) +
                HealthConnectPermissionCatalog.backgroundReadPermission +
                HealthConnectPermissionCatalog.historyReadPermission
        val missingHealth = expectedHealthPermissions - permissions
        assertTrue("Missing Health Connect manifest permissions: $missingHealth", missingHealth.isEmpty())

        // Queries includes Health Connect provider package
        val queriedPackages = manifest.childElements("package").mapTo(mutableSetOf()) { it.androidAttr("name") }
        assertTrue("com.google.android.apps.healthdata" in queriedPackages)

        // Application localeConfig + RTL
        val application = manifest.childElements("application").single()
        assertEquals("@xml/locales_config", application.androidAttr("localeConfig"))
        assertEquals("true", application.androidAttr("supportsRtl"))

        // Services
        val services = application.childElements("service").associateBy { it.androidAttr("name") }
        val bgService = requireNotNull(services[".MobileConnectorBackgroundService"])
        assertEquals("false", bgService.androidAttr("exported"))
        assertEquals("dataSync", bgService.androidAttr("foregroundServiceType"))

        val qsTile = requireNotNull(services[".HermesQuickTileService"])
        assertEquals("true", qsTile.androidAttr("exported"))
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", qsTile.androidAttr("permission"))
        assertTrue(
            qsTile.childElements("action").any {
                it.androidAttr("name") == "android.service.quicksettings.action.QS_TILE"
            },
        )

        // Receivers
        val receivers = application.childElements("receiver").associateBy { it.androidAttr("name") }
        assertEquals("false", requireNotNull(receivers[".MobileConnectorWakeReceiver"]).androidAttr("exported"))
        assertEquals("false", requireNotNull(receivers[".NotificationQuickReplyReceiver"]).androidAttr("exported"))
        val bootReceiver = requireNotNull(receivers[".MobileRemindersBootReceiver"])
        val bootActions = bootReceiver.childElements("action").mapTo(mutableSetOf()) { it.androidAttr("name") }
        assertTrue("android.intent.action.BOOT_COMPLETED" in bootActions)
        assertTrue("android.intent.action.MY_PACKAGE_REPLACED" in bootActions)

        // Activities & Health Connect activity-alias
        val activities = application.childElements("activity").associateBy { it.androidAttr("name") }
        val processText = requireNotNull(activities[".ProcessTextActivity"])
        assertEquals("true", processText.androidAttr("exported"))
        val processActions = processText.childElements("action").mapTo(mutableSetOf()) { it.androidAttr("name") }
        assertTrue("android.intent.action.PROCESS_TEXT" in processActions)
        assertTrue("android.intent.action.ASSIST" in processActions)

        val mainActivity = requireNotNull(activities[".MainActivity"])
        val mainActions = mainActivity.childElements("action").mapTo(mutableSetOf()) { it.androidAttr("name") }
        assertTrue("androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE" in mainActions)
        val hermesHosts =
            mainActivity
                .childElements("data")
                .filter { it.androidAttr("scheme") == "hermes" }
                .mapTo(mutableSetOf()) { it.androidAttr("host") }
        assertEquals(setOf("launch", "plugin", "skill", "blueprint", "connections"), hermesHosts)

        val aliases = application.childElements("activity-alias").associateBy { it.androidAttr("name") }
        val healthAlias = requireNotNull(aliases[".ViewPermissionUsageActivity"])
        assertEquals(".MainActivity", healthAlias.androidAttr("targetActivity"))
        assertEquals("android.permission.START_VIEW_PERMISSION_USAGE", healthAlias.androidAttr("permission"))
        assertTrue(
            healthAlias.childElements("action").any {
                it.androidAttr("name") == "android.intent.action.VIEW_PERMISSION_USAGE"
            },
        )
        assertTrue(
            healthAlias.childElements("category").any {
                it.androidAttr("name") == "android.intent.category.HEALTH_PERMISSIONS"
            },
        )
    }

    @Test
    fun phoneLockRespectsAllowScreenLockedAndStillPausesUnlockedOnlyCapabilities() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
        val lock = FakePhoneLock(initialUnlocked = true)
        val pausedCaps = mutableListOf<Set<MobileCapability>>()
        val stopCount = AtomicInteger(0)

        // 1. Unlocked-only grants -> screen off MUST stop session
        store.upsert(grant("cal-unlocked", MobileCapability.CALENDAR, allowBackground = true, allowScreenLocked = false))
        val sub1 =
            lock.observeWithGrantPolicy(
                store = store,
                subject = subject,
                clockWallMs = { 2_000L },
                onPauseCapabilities = { pausedCaps += it },
                onStopSession = { stopCount.incrementAndGet() },
            )
        lock.lockScreen()
        assertEquals(1, stopCount.get())
        assertEquals(listOf(setOf(MobileCapability.CALENDAR)), pausedCaps)
        assertFalse(lock.permitsExecutionFor(store, subject, MobileCapability.CALENDAR, nowWallMs = 2_000L))
        sub1.close()

        // 2. Mixed grants: REMINDERS allows screen-locked while CALENDAR is unlocked-only
        lock.isUnlocked = true
        pausedCaps.clear()
        stopCount.set(0)
        store.upsert(grant("rem-locked", MobileCapability.REMINDERS, allowBackground = true, allowScreenLocked = true))
        val sub2 =
            lock.observeWithGrantPolicy(
                store = store,
                subject = subject,
                clockWallMs = { 2_000L },
                onPauseCapabilities = { pausedCaps += it },
                onStopSession = { stopCount.incrementAndGet() },
            )
        lock.lockScreen()
        assertEquals(0, stopCount.get())
        assertEquals(listOf(setOf(MobileCapability.CALENDAR)), pausedCaps)
        assertTrue(lock.permitsExecutionFor(store, subject, MobileCapability.REMINDERS, nowWallMs = 2_000L))
        assertFalse(lock.permitsExecutionFor(store, subject, MobileCapability.CALENDAR, nowWallMs = 2_000L))

        // 3. Explicit DENY on REMINDERS revokes lock-screen execution immediately
        store.upsert(grant("deny-rem", MobileCapability.REMINDERS, duration = MobileGrantDuration.DENY))
        lock.lockScreen()
        assertEquals(1, stopCount.get())
        assertFalse(lock.permitsExecutionFor(store, subject, MobileCapability.REMINDERS, nowWallMs = 2_000L))
        sub2.close()
    }

    @Test
    fun lifecycleHelpersPreserveBackgroundSessionsOnPauseAndRemove30sHoldForPersistentGrants() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }

        // Default with no V.2 grants: legacy 5-min foreground-only, tears down on pause & screen lock
        val defaultPolicy = resolveActionWindowPolicy(store, subject, nowWallMs = 2_000L)
        assertFalse(defaultPolicy.allowBackground)
        assertFalse(defaultPolicy.allowScreenLocked)
        assertFalse(defaultPolicy.isIndefinite)
        assertTrue(shouldTeardownConnectorOnPause(defaultPolicy.allowBackground, store, subject, nowWallMs = 2_000L))
        assertTrue(shouldTeardownConnectorOnScreenLock(defaultPolicy.allowScreenLocked, store, subject, nowWallMs = 2_000L))
        assertFalse(hasPersistentBackgroundGrant(store, subject, nowWallMs = 2_000L))

        // Persistent background grant: survives ON_PAUSE and !chat.visible(), removes 30s cold-wait hold
        store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true, allowScreenLocked = false))
        val bgPolicy = resolveActionWindowPolicy(store, subject, nowWallMs = 2_000L)
        assertTrue(bgPolicy.allowBackground)
        assertFalse(bgPolicy.allowScreenLocked)
        assertTrue(bgPolicy.isIndefinite)
        assertTrue(hasPersistentBackgroundGrant(store, subject, nowWallMs = 2_000L))
        assertFalse(shouldTeardownConnectorOnPause(bgPolicy.allowBackground, store, subject, nowWallMs = 2_000L))
        assertTrue(shouldTeardownConnectorOnScreenLock(bgPolicy.allowScreenLocked, store, subject, nowWallMs = 2_000L))

        // No forced 30s hold when persistentRegistration is active
        assertNull(
            mobileFirstSendHold(
                newChat = true,
                registeredAt = 10_000L,
                now = 10_500L,
                persistentRegistration = true,
            ),
        )
        assertTrue(
            mobileDiscoveryNotice(
                newChat = true,
                registeredAt = 10_000L,
                now = 10_500L,
                persistentRegistration = true,
            ).contains("持续登记"),
        )

        // Window survives !present() (leaving chat / ON_PAUSE) when allowBackground == true
        var chatVisible = true
        val access = PhoneProfileAccess()
        val window =
            MobileActionWindow(
                grant = access,
                accepted = 10_000L,
                present = { chatVisible },
                policy = bgPolicy,
                unlocked = { true },
            )
        chatVisible = false
        assertTrue(window.isActive(20_000L))

        // Revoking grant flips live ON_PAUSE guard back to fail-closed teardown
        store.revokeSubject(subject, nowWallMs = 3_000L)
        assertTrue(shouldTeardownConnectorOnPause(windowAllowBackground = true, store = store, subject = subject, nowWallMs = 3_000L))
        access.revoke()
        assertFalse(window.isActive(21_000L))
    }

    @Test
    fun mobileConnectorClientWiresProtocolV2MultiGrantsZeroScopeChurnAndNoVersionWall() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("dev_phone_1", "k".repeat(43))

                // 1. protocol_version == 2 accepts plugin_version 2.1.0 & 3.5.0 without 2.0.4 ceiling
                server.enqueue(
                    jsonResponse("""{"protocol_version":2,"plugin_version":"2.1.0","state":"ready","profiles":["lab"]}"""),
                )
                val info210 = client.setupV2()
                assertEquals("2.1.0", info210.pluginVersion)
                assertTrue(supportsMobileActions(info210))

                server.enqueue(
                    jsonResponse("""{"protocol_version":2,"plugin_version":"3.5.0","state":"ready","profiles":["lab"]}"""),
                )
                assertEquals(SharingAvailability.Ready, probeMobileSharingV2(client::setupV2))

                server.enqueue(
                    jsonResponse("""{"protocol_version":2,"plugin_version":"2.0.2","state":"ready","profiles":["lab"]}"""),
                )
                assertEquals(SharingAvailability.ReadOnly, probeMobileSharingV2(client::setupV2))

                server.enqueue(
                    jsonResponse("""{"protocol_version":1,"plugin_version":"2.1.0","state":"ready","profiles":["lab"]}"""),
                )
                assertEquals(SharingAvailability.Incompatible, probeMobileSharingV2(client::setupV2))
                repeat(4) { server.takeRequest() }

                // 2. Simultaneous multi-grants + real health/contacts/features in ONE PUT + zero-scope-churn on repeat
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
                store.upsert(grant("g-cal", MobileCapability.CALENDAR, allowBackground = true))
                store.upsert(grant("g-rem", MobileCapability.REMINDERS, allowBackground = true))
                store.upsert(grant("g-loc", MobileCapability.LOCATION, allowBackground = true))
                store.upsert(grant("g-con", MobileCapability.CONTACTS, allowBackground = true))
                store.upsert(grant("g-hlt", MobileCapability.HEALTH, allowBackground = true))
                val wire = ConnectorWireRegistration.fromActiveGrants(store.activeGrantsFor(subject, 2_000L))

                server.enqueue(jsonResponse("""{"status":"registered"}"""))
                val fp1 = client.register(binding, wire)
                val putReq = server.takeRequest()
                assertEquals("PUT", putReq.method)
                assertTrue(putReq.path!!.endsWith("/devices/dev_phone_1?profile=lab"))
                val body = JSONObject(putReq.body.readUtf8())
                val sentGrants = jsonStringSet(body.getJSONArray("grants"))
                assertTrue("calendar.read" in sentGrants)
                assertTrue("calendar.write" in sentGrants)
                assertTrue("reminders.read" in sentGrants)
                assertTrue("reminders.write" in sentGrants)
                assertTrue("alarms.manage" in sentGrants)
                assertTrue("location.read" in sentGrants)
                assertTrue("contacts.read" in sentGrants)
                assertTrue("health.read" in sentGrants)
                assertTrue("health.write" in sentGrants)
                val sentFeatures = jsonStringSet(body.getJSONArray("features"))
                assertEquals(setOf("reminders.query", "reminders.update"), sentFeatures)
                val scopeJson = body.getJSONObject("scope")
                assertEquals(setOf("heart_rate", "steps"), jsonStringSet(scopeJson.getJSONArray("health_metrics")))
                assertEquals(setOf("water", "weight"), jsonStringSet(scopeJson.getJSONArray("health_write_metrics")))
                assertEquals(setOf("email", "phone"), jsonStringSet(scopeJson.getJSONArray("contact_fields")))

                // Repeating identical registration emits 0 HTTP calls (#41 zero-scope-churn)
                val countBeforeRepeat = server.requestCount
                val fp2 = client.register(binding, wire)
                assertEquals(fp1, fp2)
                assertEquals(countBeforeRepeat, server.requestCount)

                // 3. Background transport separates 403 token rejection from 401 auth expiry
                val transport = client.asBackgroundTransport(binding) { _, _ -> ConnectorBackgroundExecResult.Completed }
                server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"token rejected"}"""))
                val err403 = runCatching { transport.claimPending() }.exceptionOrNull()
                assertTrue(err403 is MobileDeviceTokenRejectedException)
                server.takeRequest()

                // 4. unpairV2 clears cached fingerprint and sends empty grants
                server.enqueue(jsonResponse("""{"status":"registered"}"""))
                client.unpairV2(binding)
                val unpairReq = server.takeRequest()
                assertEquals(0, JSONObject(unpairReq.body.readUtf8()).getJSONArray("grants").length())
            }
        }

    @Test
    fun relayFcmRouterRoutesSyncAndWakeAndRejectsUnauthorizedOrNotificationPayloads() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
        val coordinator = MobileExecutionCoordinator(store) { 2_000L }
        val lock = FakePhoneLock(initialUnlocked = true)
        val noopTransport =
            object : ConnectorBackgroundTransport {
                override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                override suspend fun claimPending(): List<MobileClaimedRequest> = emptyList()

                override suspend fun executeAndSubmit(
                    request: MobileClaimedRequest,
                    screenUnlocked: Boolean,
                ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
            }
        val binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, noopTransport, lock)
        val scheduler = RecordingWorkScheduler()
        val syncDispatches = AtomicInteger(0)

        fun dispatchWake(
            data: Map<String, String>,
            senderAuthorized: Boolean,
        ): ConnectorWakeDispatchOutcome {
            if (!senderAuthorized) return ConnectorWakeDispatchOutcome.IgnoredUnauthorizedSender
            val payload = parseConnectorWakePayload(data) ?: return ConnectorWakeDispatchOutcome.IgnoredInvalidPayload
            return MobileConnectorWakeHandler.dispatch(
                payload = payload,
                scheduler = scheduler,
                bindingProvider = { binding },
                nudgeRunningService = { false },
                clockWallMs = { 2_000L },
            )
        }

        // 1. Authorized hermes_sync=1 -> DispatchedRelaySync
        val syncOut =
            routeRelayFcmMessage(
                hasNotification = false,
                senderId = "1234567890",
                expectedSenderId = "1234567890",
                data = mapOf("hermes_sync" to "1"),
                relayAuthorized = true,
                onRelaySync = { syncDispatches.incrementAndGet() },
                onConnectorWake = ::dispatchWake,
            )
        assertEquals(RelayFcmRouteOutcome.DispatchedRelaySync, syncOut)
        assertEquals(1, syncDispatches.get())

        // 2. Authorized hermes_wake=1 without background grant -> IgnoredNotEligible
        val wakeIneligible =
            routeRelayFcmMessage(
                hasNotification = false,
                senderId = "1234567890",
                expectedSenderId = "1234567890",
                data = mapOf("hermes_wake" to "1", "device_id" to "dev_phone_1", "profile" to "default"),
                relayAuthorized = true,
                onRelaySync = { syncDispatches.incrementAndGet() },
                onConnectorWake = ::dispatchWake,
            )
        assertEquals(
            RelayFcmRouteOutcome.DispatchedConnectorWake(ConnectorWakeDispatchOutcome.IgnoredNotEligible),
            wakeIneligible,
        )
        assertTrue(scheduler.oneTimeCalls.isEmpty())

        // 3. Grant allowBackground -> hermes_wake=1 enqueues expedited MobileConnectorWakeWorker
        store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true))
        val wakeEligible =
            routeRelayFcmMessage(
                hasNotification = false,
                senderId = "1234567890",
                expectedSenderId = "1234567890",
                data = mapOf("hermes_wake" to "1", "device_id" to "dev_phone_1", "profile" to "default"),
                relayAuthorized = true,
                onRelaySync = { syncDispatches.incrementAndGet() },
                onConnectorWake = ::dispatchWake,
            )
        assertEquals(
            RelayFcmRouteOutcome.DispatchedConnectorWake(
                ConnectorWakeDispatchOutcome.EnqueuedExpeditedWorker("hermes.connector.wake.dev_phone_1"),
            ),
            wakeEligible,
        )
        assertEquals(1, scheduler.oneTimeCalls.size)

        // 4. Rejects mismatched sender, unauthorized relay, or notification payload
        assertEquals(
            RelayFcmRouteOutcome.Ignored,
            routeRelayFcmMessage(
                hasNotification = false,
                senderId = "wrong-sender",
                expectedSenderId = "1234567890",
                data = mapOf("hermes_wake" to "1", "device_id" to "dev_phone_1"),
                relayAuthorized = true,
                onRelaySync = { syncDispatches.incrementAndGet() },
                onConnectorWake = ::dispatchWake,
            ),
        )
        assertEquals(
            RelayFcmRouteOutcome.Ignored,
            routeRelayFcmMessage(
                hasNotification = true,
                senderId = "1234567890",
                expectedSenderId = "1234567890",
                data = mapOf("hermes_sync" to "1"),
                relayAuthorized = true,
                onRelaySync = { syncDispatches.incrementAndGet() },
                onConnectorWake = ::dispatchWake,
            ),
        )
        assertEquals(
            RelayFcmRouteOutcome.Ignored,
            routeRelayFcmMessage(
                hasNotification = false,
                senderId = "1234567890",
                expectedSenderId = "1234567890",
                data = mapOf("hermes_wake" to "1", "device_id" to "dev_phone_1"),
                relayAuthorized = false,
                onRelaySync = { syncDispatches.incrementAndGet() },
                onConnectorWake = ::dispatchWake,
            ),
        )
        assertEquals(1, syncDispatches.get())
        assertEquals(1, scheduler.oneTimeCalls.size)
    }

    @SuppressLint("RestrictedApi")
    @Test
    fun relayJobsAndAndroidUpdatesDelegateToWorkManagerWithOneTimeLegacyJobCleanup() {
        val scheduler = RecordingWorkScheduler()
        val cancelledLegacy = mutableListOf<Int>()
        var migrated = false
        val canceller =
            object : LegacyJobCanceller {
                override fun cancelJob(jobId: Int) {
                    cancelledLegacy += jobId
                }
            }
        val flagStore =
            object : MigrationFlagStore {
                override fun isMigrated(): Boolean = migrated

                override fun markMigrated() {
                    migrated = true
                }
            }

        // RelayJobs delegates to WorkManager & cancels all 4 legacy JobScheduler IDs once
        RelayJobs.requestWithScheduler(
            hasActiveWork = true,
            urgent = true,
            scheduler = scheduler,
            legacyCanceller = canceller,
            flagStore = flagStore,
        )
        assertEquals(listOf(710282, 710283, 710284, 710285), cancelledLegacy)
        assertEquals(WORK_RELAY_PERIODIC, scheduler.periodicCalls.single().first)
        assertEquals(ExistingPeriodicWorkPolicy.KEEP, scheduler.periodicCalls.single().second)
        assertEquals(WORK_RELAY_IMMEDIATE, scheduler.oneTimeCalls.single().first)
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, scheduler.oneTimeCalls.single().second)
        assertTrue(scheduler.oneTimeCalls.single().third.workSpec.expedited)

        // AndroidUpdates delegates periodic check & unmetered fetch to WorkManager without re-cancelling legacy jobs
        AndroidUpdates.scheduleUpdatesViaWorkManager(
            automaticDownload = true,
            scheduler = scheduler,
            legacyCanceller = canceller,
            flagStore = flagStore,
        )
        assertEquals(4, cancelledLegacy.size)
        assertEquals(WORK_UPDATE_CHECK_PERIODIC, scheduler.periodicCalls.last().first)
        assertEquals(WORK_UPDATE_FETCH, scheduler.oneTimeCalls.last().first)
        assertEquals(
            NetworkType.UNMETERED,
            scheduler.oneTimeCalls.last().third.workSpec.constraints.requiredNetworkType,
        )
        assertTrue(scheduler.oneTimeCalls.last().third.workSpec.constraints.requiresStorageNotLow())

        AndroidUpdates.scheduleUpdatesViaWorkManager(
            automaticDownload = false,
            scheduler = scheduler,
            legacyCanceller = canceller,
            flagStore = flagStore,
        )
        assertEquals(WORK_UPDATE_FETCH, scheduler.cancelled.last())
    }

    @Test
    fun sharingAvailabilityFailureClassifiesProtocolV2HttpStatusCodesAccurately() =
        runBlocking {
            assertEquals(
                SharingAvailability.LoginRequired,
                sharingAvailabilityFailure(MobileDeviceTokenRequiredException()),
            )
            assertEquals(
                SharingAvailability.Denied,
                sharingAvailabilityFailure(MobileDeviceTokenRejectedException()),
            )
            assertEquals(
                SharingAvailability.NotSupported,
                sharingAvailabilityFailure(MobileConnectorRequestException(404, "not found")),
            )
            assertEquals(
                SharingAvailability.NotSupported,
                sharingAvailabilityFailure(MobileConnectorRequestException(405, "method not allowed")),
            )
            assertEquals(
                SharingAvailability.NotSupported,
                sharingAvailabilityFailure(MobileConnectorRequestException(501, "not implemented")),
            )
            assertEquals(
                SharingAvailability.Offline,
                sharingAvailabilityFailure(MobileConnectorBusyException()),
            )

            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                // 403 -> Denied
                server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"forbidden"}"""))
                assertEquals(SharingAvailability.Denied, probeMobileSharingV2(client::setupV2))
                // 404 -> NotSupported
                server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"missing"}"""))
                assertEquals(SharingAvailability.NotSupported, probeMobileSharingV2(client::setupV2))
                // 401 -> LoginRequired LAST (unrecoverable 401 expires the shared test Api auth session)
                server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"expired"}"""))
                server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"expired"}"""))
                assertEquals(SharingAvailability.LoginRequired, probeMobileSharingV2(client::setupV2))
            }
        }

    @Test
    fun explicitStopPreventsBackgroundHandoffAndDistinguishesForegroundVsBackgroundPersistentGrants() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }

        // Foreground-only persistent grant must NOT claim background capability
        store.upsert(grant("fg-persist", MobileCapability.REMINDERS, allowBackground = false, allowScreenLocked = false))
        assertTrue(hasPersistentGrant(store, subject, nowWallMs = 2_000L))
        assertFalse(hasPersistentBackgroundGrant(store, subject, nowWallMs = 2_000L))
        assertFalse(
            shouldHandoffToBackgroundService(
                explicitlyStopped = false,
                windowActive = true,
                windowAllowBackground = false,
                store = store,
                subject = subject,
                nowWallMs = 2_000L,
            ),
        )

        // Background persistent grant permits handoff ONLY when not explicitly stopped and window is still active
        store.upsert(grant("bg-persist", MobileCapability.REMINDERS, allowBackground = true, allowScreenLocked = false))
        assertTrue(hasPersistentGrant(store, subject, nowWallMs = 2_000L))
        assertTrue(hasPersistentBackgroundGrant(store, subject, nowWallMs = 2_000L))
        assertTrue(
            shouldHandoffToBackgroundService(
                explicitlyStopped = false,
                windowActive = true,
                windowAllowBackground = true,
                store = store,
                subject = subject,
                nowWallMs = 2_000L,
            ),
        )
        // Explicit user Stop must NEVER restart MobileConnectorBackgroundService on dispose/pause
        assertFalse(
            shouldHandoffToBackgroundService(
                explicitlyStopped = true,
                windowActive = true,
                windowAllowBackground = true,
                store = store,
                subject = subject,
                nowWallMs = 2_000L,
            ),
        )
        // Closed/revoked window must NEVER hand off
        assertFalse(
            shouldHandoffToBackgroundService(
                explicitlyStopped = false,
                windowActive = false,
                windowAllowBackground = true,
                store = store,
                subject = subject,
                nowWallMs = 2_000L,
            ),
        )
    }

    @Test
    fun backgroundDispatcherExecutesRealRemindersSubmitsSucceededAndFailsClosedWhenIneligible() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
                val coordinator = MobileExecutionCoordinator(store) { 2_000L }
                val bgSubject = subject.copy(botProfile = "lab")
                store.upsert(
                    grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true, allowScreenLocked = false)
                        .copy(subject = bgSubject),
                )
                // Also verify allCalendars=true wires real availableCalendarIds into ConnectorWireRegistration
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "all-cals",
                        subject = bgSubject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.READ),
                        dataScope = MobileDataScope(allCalendars = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = true,
                        allowScreenLocked = false,
                        createdAtWallMs = 1_000L,
                    ),
                )
                val eligibility =
                    evaluateConnectorBackgroundEligibility(
                        store = store,
                        subject = bgSubject,
                        screenUnlocked = true,
                        nowWallMs = 2_000L,
                        availableCalendarIds = setOf("cal-device-1"),
                        calendarAliasResolver = { id, writable ->
                            ConnectorCalendarAlias(id = id, title = "工作日程", writable = writable)
                        },
                    )
                assertTrue("calendar.read" in eligibility.wireRegistration.grants)
                assertEquals(listOf("cal-device-1"), eligibility.wireRegistration.calendarAliases.map { it.id })
                assertEquals("工作日程", eligibility.wireRegistration.calendarAliases.single().title)

                val remindersStore = InMemoryMobileRemindersStore()
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = bgSubject,
                        store = store,
                        coordinator = coordinator,
                        calendarExecutor = MobileCalendarExecutor(stubCalendarBackend()),
                        remindersExecutor = MobileRemindersExecutor(remindersStore),
                        contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                        locationSource = stubLocationSource(),
                        calendarReadPermitted = { false },
                        calendarWritePermitted = { false },
                        contactsReadPermitted = { false },
                        availableCalendarIds = { setOf("cal-device-1") },
                        clockWallMs = { 2_000L },
                    )
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("dev_phone_1", "m".repeat(43))
                val transport = dispatcher.asBackgroundTransport(client, binding)

                val createReq =
                    MobileClaimedRequest(
                        id = "req-bg-create",
                        profile = "lab",
                        deviceId = "dev_phone_1",
                        operation = "reminders.create",
                        arguments = JSONObject().put("title", "后台提交报告"),
                        status = "running",
                        createdAt = 1.0,
                        expiresAt = 300.0,
                        lease = "1".repeat(32),
                    )
                // Execute directly and verify real reminder creation + succeeded payload
                val createPayload = dispatcher.execute(createReq, screenUnlocked = true)
                assertEquals("succeeded", createPayload.status)
                assertEquals(1, remindersStore.allItems().size)
                assertEquals("后台提交报告", remindersStore.allItems().single().title)

                // Now verify transport submits real succeeded result for reminders.list via POST /results/{id}
                val listReq =
                    MobileClaimedRequest(
                        id = "req-bg-list",
                        profile = "lab",
                        deviceId = "dev_phone_1",
                        operation = "reminders.list",
                        arguments = JSONObject().put("status", "incomplete"),
                        status = "running",
                        createdAt = 2.0,
                        expiresAt = 300.0,
                        lease = "2".repeat(32),
                    )
                val expectedListData = dispatcher.execute(listReq, screenUnlocked = true)
                assertEquals("succeeded", expectedListData.status)
                val listDataObj = expectedListData.data as JSONObject
                assertEquals(1, listDataObj.getInt("total"))
                assertEquals(1, listDataObj.getJSONArray("reminders").length())

                server.dispatcher =
                    object : okhttp3.mockwebserver.Dispatcher() {
                        override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                            val reqBody = JSONObject(request.body.readUtf8())
                            val postedResult = reqBody.getJSONObject("result")
                            val record =
                                JSONObject()
                                    .put("id", listReq.id)
                                    .put("profile", "lab")
                                    .put("device_id", binding.id)
                                    .put("operation", listReq.operation)
                                    .put("arguments", listReq.arguments)
                                    .put("status", postedResult.getString("status"))
                                    .put("created_at", 2.0)
                                    .put("expires_at", 300.0)
                                    .put("result", postedResult)
                            return jsonResponse(record.toString())
                        }
                    }
                val execOutcome = transport.executeAndSubmit(listReq, screenUnlocked = true)
                assertEquals(ConnectorBackgroundExecResult.Completed, execOutcome)
                val posted = server.takeRequest()
                assertEquals("POST", posted.method)
                assertTrue(posted.path!!.endsWith("/devices/dev_phone_1/results/req-bg-list?profile=lab"))
                val postedJson = JSONObject(posted.body.readUtf8()).getJSONObject("result")
                assertEquals("succeeded", postedJson.getString("status"))
                assertEquals(1, postedJson.getJSONObject("data").getInt("total"))
                assertEquals(1, postedJson.getJSONObject("data").getJSONArray("reminders").length())

                // Locked screen without allowScreenLocked fails closed with status="unavailable"
                val lockedPayload = dispatcher.execute(listReq.copy(id = "req-bg-locked"), screenUnlocked = false)
                assertEquals("unavailable", lockedPayload.status)
            }
        }

    private fun stubCalendarBackend(): CalendarProviderBackend =
        object : CalendarProviderBackend {
            override fun hasReadPermission(): Boolean = false

            override fun hasWritePermission(): Boolean = false

            override fun listCalendars(includeReadOnly: Boolean): List<MobileCalendarInfo> = emptyList()

            override fun queryEvents(
                calendarIds: Set<String>,
                start: Instant,
                end: Instant,
                zone: ZoneId,
            ): List<MobileCalendarEventRecord> = emptyList()

            override fun getEventById(eventId: String): MobileCalendarEventRecord? = null

            override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord =
                error("not used")

            override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord =
                error("not used")

            override fun deleteEvent(eventId: String): Boolean = false
        }

    private fun stubContactsBackend(): ContactsProviderBackend =
        object : ContactsProviderBackend {
            override fun hasReadPermission(): Boolean = false

            override fun searchContacts(
                query: String,
                limit: Int,
                fields: Set<String>,
            ): List<ContactRecord> = emptyList()
        }

    private fun stubHealthBackend(): HealthConnectBackend =
        object : HealthConnectBackend {
            override fun availability(): HealthConnectAvailability = HealthConnectAvailability.Unavailable

            override suspend fun grantedPermissions(): Set<String> = emptySet()

            override suspend fun readSummedIntervals(
                metric: String,
                start: Instant,
                end: Instant,
            ): List<HealthIntervalSample> = emptyList()

            override suspend fun readMeasuredPoints(
                metric: String,
                start: Instant,
                end: Instant,
            ): List<HealthPointSample> = emptyList()

            override suspend fun readBloodPressure(
                start: Instant,
                end: Instant,
            ): List<HealthBloodPressureSample> = emptyList()

            override suspend fun readSleepNights(
                start: Instant,
                end: Instant,
            ): List<HealthSleepNightRecord> = emptyList()

            override suspend fun readMindfulnessIntervals(
                start: Instant,
                end: Instant,
            ): List<HealthIntervalSample> = emptyList()

            override suspend fun readWorkouts(
                start: Instant,
                end: Instant,
            ): List<HealthWorkoutRecord> = emptyList()

            override suspend fun writeEntries(entries: List<HealthLogEntry>): List<HealthLoggedRecord> = emptyList()
        }

    private fun stubLocationSource(): MobileLocationSource =
        object : MobileLocationSource {
            override fun permission(): PhoneLocationPrecision? = null

            override suspend fun sample(precision: PhoneLocationPrecision): MobilePlace? = null
        }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun jsonStringSet(array: org.json.JSONArray): Set<String> =
        buildSet {
            for (i in 0 until array.length()) {
                add(array.getString(i))
            }
        }
}
