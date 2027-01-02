package app.hermes.android

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.feature.ExperimentalMindfulnessSessionApi
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.HeartRateRecord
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
    private val heartReadPermission = HealthPermission.getReadPermission(HeartRateRecord::class)
    private val steps = setOf("steps")

    private fun sourceItem(
        snapshot: MobileGrantOsPermissionSnapshot,
        metrics: Set<String> = steps,
        operations: Set<MobileOperationType> = setOf(MobileOperationType.READ),
        locale: HermesLocale = HermesLocale.ZH_CN,
    ) = evaluateCapabilityPermissionItems(
        capability = MobileCapability.HEALTH,
        selectedOperations = operations,
        dataScope = MobileDataScope(healthReadMetrics = metrics),
        allowBackground = false,
        snapshot = snapshot,
        locale = locale,
        context = TestXmlResources.contextFor(locale),
    ).single { it.id == "health.connected_apps" }

    @Test
    fun evaluateHealthPermissionsExposesConnectedAppsActionWithoutBlockingReadiness() {
        val snapshot =
            MobileGrantOsPermissionSnapshot(
                healthConnectAvailability = HealthConnectAvailability.Available,
                healthConnectGrantedPermissions = setOf(stepsReadPermission),
                healthConnectPermissionsLoaded = true,
                localHealthSources = LocalHealthSources(steps, listOf("Samsung Health", "com.example.watch")),
            )
        val items =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.HEALTH,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                allowBackground = false,
                snapshot = snapshot,
                context = TestXmlResources.contextFor(HermesLocale.ZH_CN),
            )
        val connected = items.first { it.id == "health.connected_apps" }
        assertEquals("健康记录来源", connected.title)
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
        val emptySourcesSnapshot = snapshot.copy(localHealthSources = LocalHealthSources(steps))
        assertNull(
            summarizeCapabilityOsReadiness(
                MobileCapability.HEALTH,
                grant,
                emptySourcesSnapshot,
                context = TestXmlResources.contextFor(HermesLocale.ZH_CN),
            ),
        )
    }

    @Test
    fun sourceStatusRequiresReadAccessAndAnExactMatchForTheCurrentMetrics() {
        val base = MobileGrantOsPermissionSnapshot(healthConnectAvailability = HealthConnectAvailability.Available)
        val loaded = base.copy(healthConnectPermissionsLoaded = true)
        val permitted = loaded.copy(healthConnectGrantedPermissions = setOf(stepsReadPermission, heartReadPermission))
        val old = LocalHealthSources(setOf("heart_rate"), listOf("Heart Watch"))
        val cases =
            listOf(
                base to "正在检查",
                base.copy(healthConnectLoadError = "perm failed") to "读取失败",
                loaded.copy(localHealthSources = old) to "未授权读取",
                loaded.copy(healthConnectGrantedPermissions = setOf(heartReadPermission), localHealthSources = old) to "未授权读取",
                permitted.copy(localHealthSources = old) to "正在检查",
                permitted.copy(localHealthSources = LocalHealthSources(steps, failed = true)) to "读取失败",
                permitted.copy(localHealthSources = LocalHealthSources(steps)) to "暂无记录",
            )
        for ((snapshot, expected) in cases) {
            val item = sourceItem(snapshot)
            assertEquals(expected, item.statusLabel)
            assertFalse(item.detail.contains("Heart Watch"))
            assertEquals(RuntimePermissionState.NOT_REQUESTED, item.state)
            assertEquals("连接健康应用", item.actionLabel)
            assertFalse(item.requiredForSelectedConfig)
        }
        val withSteps = permitted.copy(localHealthSources = LocalHealthSources(steps, listOf("Pedometer")))
        for (item in listOf(
            sourceItem(withSteps, metrics = emptySet()),
            sourceItem(withSteps, operations = setOf(MobileOperationType.CREATE)),
        )) {
            assertEquals("未选择读取指标", item.statusLabel)
            assertFalse(item.detail.contains("Pedometer"))
            assertEquals("连接健康应用", item.actionLabel)
        }
    }

    @Test
    fun partialReadAccessReportsTheVisibleScopeInAllThreeUiLanguages() {
        val snapshot =
            MobileGrantOsPermissionSnapshot(
                healthConnectAvailability = HealthConnectAvailability.Available,
                healthConnectPermissionsLoaded = true,
                healthConnectGrantedPermissions = setOf(stepsReadPermission),
                localHealthSources = LocalHealthSources(steps, listOf("Pedometer")),
            )
        val metrics = setOf("steps", "heart_rate")
        for ((locale, expected) in listOf(
            HermesLocale.ZH_CN to "部分可见",
            HermesLocale.EN to "Partial access",
            HermesLocale.AR to "وصول جزئي",
        )) {
            val item = sourceItem(snapshot, metrics, locale = locale)
            assertEquals(expected, item.statusLabel)
            assertTrue("1/2" in item.detail && "Pedometer" in item.detail)
            assertFalse(item.requiredForSelectedConfig)
        }
        val empty = sourceItem(snapshot.copy(localHealthSources = LocalHealthSources(steps)), metrics)
        assertEquals("部分可见", empty.statusLabel)
        assertTrue("未查到" in empty.detail)
    }

    @Test
    fun refreshingPermissionsDoesNotReadRecordsAndTheEditorPropagatesCancellation() =
        runTest {
            val available = { HealthConnectClient.SDK_AVAILABLE }
            val ungranted = readHealthConnectUiState(available) { emptySet() }
            assertTrue(ungranted.permissionsLoaded)
            assertTrue(ungranted.grantedPermissions.isEmpty())
            val granted = readHealthConnectUiState(available) { setOf(stepsReadPermission) }
            assertEquals(setOf(stepsReadPermission), granted.grantedPermissions)
            val unavailable = readHealthConnectUiState({ HealthConnectClient.SDK_UNAVAILABLE }) { error("Unexpected permission read") }
            assertTrue(unavailable.permissionsLoaded)
            assertTrue(unavailable.grantedPermissions.isEmpty())
            val denied = readHealthConnectUiState(available) { error("Permission lookup failed") }
            assertFalse(denied.permissionsLoaded)
            assertTrue(denied.loadError != null)
            var calls = 0
            readLocalHealthSources(emptySet(), {
                calls++
                emptyList()
            })
            assertEquals(0, calls)
            val visible =
                readLocalHealthSources(
                    steps,
                    localSourcesProvider = { requested ->
                        assertEquals(steps, requested)
                        listOf("com.example.watch", "com.example.phone", "com.example.watch")
                    },
                    labelResolver = { pkg -> if (pkg == "com.example.watch") "My Watch" else null },
                )
            assertEquals(listOf("My Watch", "com.example.phone"), visible.labels)
            assertFalse(visible.failed)
            val failed = readLocalHealthSources(steps, { error("Provider failed") })
            assertTrue(failed.failed)
            assertTrue(failed.labels.isEmpty())
            try {
                readLocalHealthSources(steps, { throw CancellationException("cancelled") })
                fail("Expected CancellationException to propagate")
            } catch (_: CancellationException) {
            }
        }

    @Test
    fun revokeDuringLabelLookupDiscardsAllResolvedNames() =
        runTest {
            var readable = true
            val result =
                readLocalHealthSources(
                    steps,
                    localSourcesProvider = { listOf("watch.synthetic") },
                    labelResolver = {
                        readable = false
                        "Watch"
                    },
                    accessStillValid = { readable },
                )
            assertTrue(result.failed)
            assertTrue(result.labels.isEmpty())
        }

    @Test
    fun sourceLabelsAreIsolatedInArabicAndProbeFailuresExplainWhatCouldNotBeChecked() {
        val loaded =
            MobileGrantOsPermissionSnapshot(
                healthConnectAvailability = HealthConnectAvailability.Available,
                healthConnectPermissionsLoaded = true,
                healthConnectGrantedPermissions = setOf(stepsReadPermission),
                localHealthSources = LocalHealthSources(steps, listOf("Watch 1", "Watch 2")),
            )
        val detail = sourceItem(loaded, locale = HermesLocale.AR).detail
        assertTrue("\u2068Watch 1\u2069" in detail && "\u2068Watch 2\u2069" in detail)
        val failure = loaded.copy(healthConnectLoadError = "系统权限检测失败")
        for (locale in listOf(HermesLocale.EN, HermesLocale.AR)) {
            val permissions = sourceItem(failure, locale = locale)
            val sdk =
                evaluateCapabilityPermissionItems(
                    capability = MobileCapability.HEALTH,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(healthReadMetrics = steps),
                    allowBackground = false,
                    snapshot = failure.copy(healthConnectAvailability = HealthConnectAvailability.Unavailable),
                    locale = locale,
                    context = TestXmlResources.contextFor(locale),
                ).first { it.id == "health.sdk" }
            assertTrue("Health Connect" in sdk.detail && "Health Connect" in permissions.detail)
            assertFalse(sdk.detail == permissions.detail || "系统" in sdk.detail || "Watch" in permissions.detail)
        }
    }

    @OptIn(ExperimentalMindfulnessSessionApi::class)
    @Test
    fun editorOnlyRequestsSupportedItemsAndKeepsTheSelectionAfterDeviceChanges() {
        val scope = MobileDataScope(healthReadMetrics = ANDROID_HEALTH_CONNECT_METRICS, healthWriteMetrics = UPSTREAM_HEALTH_WRITE_METRICS)
        val support =
            readHealthPermissionSupport { feature ->
                when (feature) {
                    HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE,
                    HealthConnectFeatures.FEATURE_MINDFULNESS_SESSION,
                    -> HealthConnectFeatures.FEATURE_STATUS_UNAVAILABLE
                    else -> HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
                }
            }
        val catalog = HealthConnectPermissionCatalog
        val read = catalog.missingReadPermissions(scope.healthReadMetrics, emptySet())
        val write = catalog.requiredWritePermissions(scope.healthWriteMetrics)
        val granted = (read + write + catalog.backgroundReadPermission + catalog.historyReadPermission) - support.unavailable
        val snapshot =
            MobileGrantOsPermissionSnapshot(
                healthConnectAvailability = HealthConnectAvailability.Available,
                healthConnectGrantedPermissions = granted,
                healthConnectPermissionsLoaded = true,
                healthSupport = support,
            )

        fun items(state: MobileGrantOsPermissionSnapshot) =
            evaluateCapabilityPermissionItems(
                MobileCapability.HEALTH,
                setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                scope,
                allowBackground = true,
                snapshot = state,
                context = TestXmlResources.contextFor(HermesLocale.ZH_CN),
            )

        assertEquals(23, read.size)
        assertEquals(21, (read intersect granted).size)
        assertEquals(5, write.size)
        assertEquals(4, (write intersect granted).size)
        val limited = items(snapshot)
        assertTrue(limited.none { it.action is GrantPermissionActionKind.RequestHealthConnectPermissions })
        val unavailable = limited.single { it.id == "health.unavailable" }
        assertEquals(GrantPermissionActionKind.None, unavailable.action)
        assertTrue("正念" in unavailable.title && "皮肤温度" in unavailable.title)
        assertEquals("部分不可用", unavailable.statusLabel)
        assertTrue(limited.any { it.id == "health.connected_apps" && it.action is GrantPermissionActionKind.OpenSystemSettings })
        val upgraded = items(snapshot.copy(healthSupport = HealthPermissionSupport()))
        val requests = upgraded.mapNotNull { it.action as? GrantPermissionActionKind.RequestHealthConnectPermissions }
        assertEquals(support.unavailable, requests.flatMap { it.permissions }.toSet())
        assertEquals(ANDROID_HEALTH_CONNECT_METRICS, scope.healthReadMetrics)
        assertEquals(UPSTREAM_HEALTH_WRITE_METRICS, scope.healthWriteMetrics)
    }

    @Test
    fun supportLabelsAreIsolatedAndLoadingErrorsUseTheCurrentLanguage() {
        val metrics = setOf("wrist_temperature", "mindful_minutes")
        val unavailable = HealthConnectPermissionCatalog.requiredReadPermissions(metrics)
        val loaded =
            MobileGrantOsPermissionSnapshot(
                healthConnectAvailability = HealthConnectAvailability.Available,
                healthConnectPermissionsLoaded = true,
                healthSupport = HealthPermissionSupport(unavailable = unavailable),
            )

        fun items(
            snapshot: MobileGrantOsPermissionSnapshot,
            locale: HermesLocale,
        ) = evaluateCapabilityPermissionItems(
            MobileCapability.HEALTH,
            setOf(MobileOperationType.READ),
            MobileDataScope(healthReadMetrics = metrics),
            allowBackground = false,
            snapshot = snapshot,
            locale = locale,
            context = TestXmlResources.contextFor(locale),
        )

        val arabic = items(loaded, HermesLocale.AR).single { it.id == "health.unavailable" }
        assertTrue("\u2069، \u2068" in arabic.title)
        assertEquals(2, arabic.title.count { it == '\u2068' })
        assertTrue("手腕皮肤温度" in items(loaded, HermesLocale.ZH_CN).first { it.id == "health.unavailable" }.title)
        assertTrue("Wrist skin temperature" in items(loaded, HermesLocale.EN).first { it.id == "health.unavailable" }.title)
        val unread = loaded.copy(healthConnectPermissionsLoaded = false)
        val failed = unread.copy(healthConnectLoadError = "检测失败")
        for (locale in listOf(HermesLocale.EN, HermesLocale.AR)) {
            val sdk = failed.copy(healthConnectAvailability = HealthConnectAvailability.Unavailable)
            val update = loaded.copy(healthConnectAvailability = HealthConnectAvailability.ProviderUpdateRequired)
            for (snapshot in listOf(unread, failed, sdk, update, sdk.copy(healthConnectLoadError = null))) {
                for (item in items(snapshot, locale)) {
                    val labels = listOfNotNull(item.title, item.statusLabel, item.detail, item.actionLabel, item.fallbackGuidance)
                    assertFalse(labels.any { Regex("[一-鿿]").containsMatchIn(it) })
                }
            }
            assertEquals(GrantPermissionActionKind.RefreshHealth, items(failed, locale).first().action)
        }
    }

    @Test
    fun aFeatureLookupFailureIsNeitherAnOsDenialNorAReasonToRequestOtherFeatures() =
        runTest {
            val state =
                readHealthConnectUiState(
                    sdkStatusProvider = { HealthConnectClient.SDK_AVAILABLE },
                    featureStatus = {
                        when (it) {
                            HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE -> error("Could not check wrist temperature")
                            HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY -> 99
                            HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND -> HealthConnectFeatures.FEATURE_STATUS_UNAVAILABLE
                            else -> HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
                        }
                    },
                    grantedPermissionsProvider = { setOf(stepsReadPermission) },
                )
            val support = state.support
            assertTrue(state.permissionsLoaded)
            assertEquals(setOf(HealthConnectPermissionCatalog.backgroundReadPermission), support.unavailable)
            assertEquals(2, support.unverified.size)
            val snapshot =
                MobileGrantOsPermissionSnapshot(
                    healthConnectAvailability = state.availability,
                    healthConnectPermissionsLoaded = true,
                    healthConnectGrantedPermissions = state.grantedPermissions,
                    healthSupport = support,
                )
            val items =
                evaluateCapabilityPermissionItems(
                    MobileCapability.HEALTH,
                    setOf(MobileOperationType.READ),
                    MobileDataScope(healthReadMetrics = steps + "wrist_temperature"),
                    allowBackground = true,
                    snapshot = snapshot,
                    context = TestXmlResources.contextFor(HermesLocale.ZH_CN),
                )
            assertTrue(items.none { it.action is GrantPermissionActionKind.RequestHealthConnectPermissions })
            assertTrue(items.any { it.id == "health.unverified" && it.action == GrantPermissionActionKind.RefreshHealth })
            assertEquals("暂不可读取", sourceItem(snapshot, setOf("wrist_temperature")).statusLabel)
            try {
                readHealthPermissionSupport { throw CancellationException("closed") }
                fail("Cancellation should propagate")
            } catch (_: CancellationException) {
            }
        }

    @Test
    fun backgroundReadChoicesPreserveOldGrantsButDoNotOfferUnsupportedNewAccess() {
        val permission = HealthConnectPermissionCatalog.backgroundReadPermission
        val snapshot =
            MobileGrantOsPermissionSnapshot(
                healthConnectAvailability = HealthConnectAvailability.Available,
                healthConnectPermissionsLoaded = true,
                healthConnectGrantedPermissions = setOf(stepsReadPermission),
                healthSupport = HealthPermissionSupport(unavailable = setOf(permission)),
            )
        val read = setOf(MobileOperationType.READ)
        val write = setOf(MobileOperationType.CREATE)
        val expectedReadOnly =
            mapOf(
                HermesLocale.ZH_CN to "前台",
                HermesLocale.EN to "open",
                HermesLocale.AR to "مفتوح",
            )
        val expectedMixed =
            mapOf(
                HermesLocale.ZH_CN to "读取仅限前台",
                HermesLocale.EN to "app to be open",
                HermesLocale.AR to "فتح التطبيق",
            )
        val forbiddenWriteRead =
            mapOf(
                HermesLocale.ZH_CN to "读",
                HermesLocale.EN to "read",
                HermesLocale.AR to "قراء",
            )
        val expectedWrite =
            mapOf(
                HermesLocale.ZH_CN to "写",
                HermesLocale.EN to "writ",
                HermesLocale.AR to "كتاب",
            )
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            val ctx = TestXmlResources.contextFor(locale)
            val readOnly = healthBackgroundOption(read, snapshot, locale, ctx)
            assertFalse(readOnly.canEnable)
            assertNull(readOnly.choice(requested = null, originalScope = true))
            assertEquals(false, readOnly.choice(requested = false, originalScope = true))
            assertEquals(false, readOnly.choice(requested = null, originalScope = false))
            // A new mixed choice cannot reappear when returning to read only and refreshing permissions.
            val cleared = readOnly.choice(requested = true, originalScope = true)
            assertEquals(false, cleared)
            val checking = healthBackgroundOption(read, MobileGrantOsPermissionSnapshot(healthSourceRefresh = 1), locale, ctx)
            assertEquals(false, checking.choice(cleared, originalScope = true))
            val mixed = healthBackgroundOption(read + write, snapshot, locale, ctx)
            val writeOnly = healthBackgroundOption(write, snapshot, locale, ctx)
            assertTrue(mixed.canEnable && writeOnly.canEnable)
            assertTrue(readOnly.detail.contains(expectedReadOnly.getValue(locale)))
            assertTrue(mixed.detail.contains(expectedMixed.getValue(locale)))
            assertFalse(writeOnly.detail.contains(forbiddenWriteRead.getValue(locale)))
            assertTrue(writeOnly.detail.contains(expectedWrite.getValue(locale)))
        }
    }

    @Test
    fun healthBackgroundUsesTheExistingPermissionActionAndTracksRefresh() {
        val permission = HealthConnectPermissionCatalog.backgroundReadPermission
        val read = setOf(MobileOperationType.READ)
        val initial =
            MobileGrantOsPermissionSnapshot(
                healthConnectAvailability = HealthConnectAvailability.Available,
                healthConnectPermissionsLoaded = true,
                healthConnectGrantedPermissions = setOf(stepsReadPermission),
            )

        val enCtx = TestXmlResources.contextFor(HermesLocale.EN)

        fun background(snapshot: MobileGrantOsPermissionSnapshot) =
            evaluateCapabilityPermissionItems(
                MobileCapability.HEALTH,
                read,
                MobileDataScope(healthReadMetrics = steps),
                allowBackground = true,
                snapshot = snapshot,
                locale = HermesLocale.EN,
                context = enCtx,
            ).singleOrNull { it.id == "health.background" }

        val missing = healthBackgroundOption(read, initial, HermesLocale.EN, enCtx)
        assertTrue(missing.canEnable)
        assertEquals(GrantPermissionActionKind.RequestHealthConnectPermissions(setOf(permission)), background(initial)?.action)
        val denied = initial.copy(requestedPermissions = setOf(permission))
        assertEquals(
            GrantPermissionActionKind.OpenSystemSettings(SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS)),
            background(denied)?.action,
        )
        val refreshed = initial.copy(healthConnectGrantedPermissions = setOf(stepsReadPermission, permission))
        assertEquals(GrantPermissionActionKind.None, background(refreshed)?.action)
        assertTrue(healthBackgroundOption(read, refreshed, HermesLocale.EN, enCtx).detail != missing.detail)
        val unknown = initial.copy(healthSupport = HealthPermissionSupport(unverified = setOf(permission)))
        for (pending in listOf(unknown, MobileGrantOsPermissionSnapshot(healthSourceRefresh = 0))) {
            assertNull(background(pending))
            val option = healthBackgroundOption(read, pending, HermesLocale.EN, enCtx)
            assertTrue(option.canEnable && option.detail.contains("check", ignoreCase = true))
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
