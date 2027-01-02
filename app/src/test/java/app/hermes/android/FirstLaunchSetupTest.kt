package app.hermes.android

import android.Manifest
import android.content.SharedPreferences
import androidx.lifecycle.Lifecycle
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class FirstLaunchSetupTest {
    private fun findManifest(relativePath: String): File {
        val candidates =
            listOf(
                File(relativePath),
                File("app/$relativePath"),
                File("../$relativePath"),
            )
        return candidates.firstOrNull(File::isFile)
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun Element.androidAttr(name: String): String =
        getAttributeNS("http://schemas.android.com/apk/res/android", name).ifEmpty {
            getAttribute("android:$name")
        }

    private fun Element.childElements(tag: String): List<Element> {
        val list = getElementsByTagName(tag)
        return List(list.length) { list.item(it) as Element }
    }

    private fun parseManifestDocument(relativePath: String): Element {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(findManifest(relativePath))
        return doc.documentElement
    }

    @Test
    fun catalogMatchesMainManifestCountsAndExactPermissionNames() {
        val manifest = parseManifestDocument("src/main/AndroidManifest.xml")
        val manifestUsesPermissions =
            manifest.childElements("uses-permission").map { it.androidAttr("name") }
        val manifestUniquePermissions = manifestUsesPermissions.toSet()

        assertEquals("Main manifest should contain no duplicate uses-permission tags", 53, manifestUsesPermissions.size)
        assertEquals(53, manifestUniquePermissions.size)

        val application = manifest.childElements("application").single()
        val hasAccessibilityService =
            application.childElements("service").any { service ->
                service.androidAttr("name") == ".PhoneAssistService" &&
                    service.androidAttr("permission") == Manifest.permission.BIND_ACCESSIBILITY_SERVICE
            }
        assertTrue("Manifest must bind .PhoneAssistService with BIND_ACCESSIBILITY_SERVICE", hasAccessibilityService)

        val counts = FirstLaunchPermissionsCatalog.counts
        assertEquals(9, counts.runtimeBatch)
        assertEquals(4, counts.specialOs)
        assertEquals(31, counts.healthConnect)
        assertEquals(9, counts.installTime)
        assertEquals(53, counts.total)

        val allIds = FirstLaunchPermissionsCatalog.allEntries.map(FirstLaunchPermissionEntry::id)
        val allNames = FirstLaunchPermissionsCatalog.allEntries.map(FirstLaunchPermissionEntry::permissionName)
        assertEquals("Catalog IDs must be unique", allIds.size, allIds.toSet().size)
        assertEquals("Catalog permission names must be unique", allNames.size, allNames.toSet().size)

        val catalogUsesPermissions =
            allNames.toSet() - Manifest.permission.BIND_ACCESSIBILITY_SERVICE
        assertEquals(manifestUniquePermissions - TERMUX_RUN_COMMAND_PERMISSION, catalogUsesPermissions)
        assertTrue(TERMUX_RUN_COMMAND_PERMISSION in manifestUniquePermissions)
        assertFalse(TERMUX_RUN_COMMAND_PERMISSION in catalogUsesPermissions)

        val expectedHealthPermissions =
            HealthConnectPermissionCatalog.requiredReadPermissions(HEALTH_ANDROID_SUPPORTED_METRICS) +
                HealthConnectPermissionCatalog.requiredWritePermissions(UPSTREAM_HEALTH_WRITE_METRICS) +
                HealthConnectPermissionCatalog.backgroundReadPermission +
                HealthConnectPermissionCatalog.historyReadPermission
        assertEquals(31, expectedHealthPermissions.size)
        assertEquals(expectedHealthPermissions, FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames)
        assertEquals(24, FirstLaunchPermissionsCatalog.entriesForGroup(FirstLaunchPermissionGroup.HEALTH_READ).size)
        assertEquals(5, FirstLaunchPermissionsCatalog.entriesForGroup(FirstLaunchPermissionGroup.HEALTH_WRITE).size)
        assertEquals(2, FirstLaunchPermissionsCatalog.entriesForGroup(FirstLaunchPermissionGroup.HEALTH_EXTENDED).size)

        val releaseManifest = parseManifestDocument("src/release/AndroidManifest.xml")
        val releasePermissions =
            releaseManifest.childElements("uses-permission").mapTo(mutableSetOf()) { it.androidAttr("name") }
        assertTrue(FIRST_LAUNCH_RELEASE_INSTALL_PACKAGES_PERMISSION in releasePermissions)
        assertFalse(FIRST_LAUNCH_RELEASE_INSTALL_PACKAGES_PERMISSION in catalogUsesPermissions)
    }

    @Test
    fun everySpecialEntryTargetsDistinctSystemPermissionRouterPageAndLabelsStayPlainChinese() {
        val destinations =
            FirstLaunchPermissionsCatalog.specialOsEntries.map { entry ->
                assertNotNull("Special entry ${entry.id} must link a SystemPermissionDestination", entry.specialDestination)
                requireNotNull(entry.specialDestination)
            }
        assertEquals(4, destinations.toSet().size)
        destinations.forEach { destination ->
            val plan =
                SystemPermissionRouter.planIntents(
                    packageName = "app.hermes.android",
                    request = SystemPermissionRequest(destination),
                )
            assertTrue("Intent plan for $destination must not be empty", plan.candidates.isNotEmpty())
        }

        FirstLaunchPermissionsCatalog.allEntries.forEach { entry ->
            assertTrue("labelZh blank for ${entry.id}", entry.labelZh.isNotBlank())
            assertTrue("purposeZh blank for ${entry.id}", entry.purposeZh.isNotBlank())
            assertFalse("Raw permission leaked in labelZh for ${entry.id}", entry.labelZh.contains("android.permission."))
            assertFalse("Raw permission leaked in purposeZh for ${entry.id}", entry.purposeZh.contains("android.permission."))
        }
    }

    @Test
    fun osPermissionsAreStrictlySeparatedFromBotGrantsEvenWhenAllGranted() {
        assertTrue(FirstLaunchPermissionsCatalog.allEntries.all { !it.grantsBotAccess })
        val allRuntime = FirstLaunchPermissionsCatalog.allBatchableRuntimePermissions.associateWith { true }
        val allSpecial =
            FirstLaunchPermissionsCatalog.specialOsEntries
                .mapNotNull(FirstLaunchPermissionEntry::specialDestination)
                .associateWith { SystemPermissionStatus.GRANTED }
        val snapshot =
            FirstLaunchPermissionSnapshot(
                runtimeGranted = allRuntime,
                specialStatuses = allSpecial,
                healthAvailability = HealthConnectAvailability.Available,
                healthGranted = FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames,
                healthLoaded = true,
            )
        assertFalse(snapshot.grantsBotAccess)
        val summary = FirstLaunchPermissionsCatalog.summarize(snapshot)
        assertEquals(9, summary.runtimeGrantedCount)
        assertEquals(4, summary.specialGrantedCount)
        assertEquals(31, summary.healthGrantedCount)
        assertEquals(9, summary.installTimeCount)
        assertEquals(53, summary.totalEntries)
        assertFalse(summary.grantsBotAccess)

        val prefs = InMemoryFirstLaunchPrefs()
        val store = OnboardingStore(prefs, "site-a:user-1")
        assertFalse(
            "Under #1260, per-account OnboardingStore must not auto-prompt post-login",
            store.state.value.shouldShowFirstLaunchSetup,
        )
        store.markFirstLaunchSetupCompleted(nowMillis = 1234L)
        val storedJson = JSONObject(requireNotNull(prefs.getString("onboarding_state_v1:site-a:user-1", null)))
        assertFalse(storedJson.has("botGrants"))
        assertFalse(storedJson.has("mobileGrants"))
        assertFalse(storedJson.has("grants"))
    }

    @Test
    fun skippingGroupsAndCompletingNeverBlocksAndPersistsCleanly() {
        val snapshot =
            FirstLaunchPermissionSnapshot(
                runtimeGranted = mapOf(Manifest.permission.RECORD_AUDIO to true),
                skippedGroupIds =
                    setOf(
                        FirstLaunchPermissionGroup.MEDIA.id,
                        FirstLaunchPermissionGroup.CONTACTS.id,
                        FirstLaunchPermissionGroup.SPECIAL_OVERLAY.id,
                        FirstLaunchPermissionGroup.HEALTH_EXTENDED.id,
                    ),
                healthAvailability = HealthConnectAvailability.Available,
                healthGranted = emptySet(),
                healthLoaded = true,
            )

        val pendingRuntime = FirstLaunchPermissionsCatalog.pendingRuntimePermissions(snapshot)
        assertFalse(Manifest.permission.RECORD_AUDIO in pendingRuntime)
        assertFalse(Manifest.permission.READ_MEDIA_IMAGES in pendingRuntime)
        assertFalse(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED in pendingRuntime)
        assertFalse(Manifest.permission.READ_CONTACTS in pendingRuntime)
        assertTrue(Manifest.permission.READ_CALENDAR in pendingRuntime)
        assertEquals(5, pendingRuntime.size)

        val pendingHealth = FirstLaunchPermissionsCatalog.pendingHealthPermissions(snapshot)
        assertEquals(29, pendingHealth.size)
        assertFalse(HealthConnectPermissionCatalog.backgroundReadPermission in pendingHealth)
        assertFalse(HealthConnectPermissionCatalog.historyReadPermission in pendingHealth)

        val mediaSummary = FirstLaunchPermissionsCatalog.evaluateGroupSummary(FirstLaunchPermissionGroup.MEDIA, snapshot)
        assertTrue(mediaSummary.skipped)
        assertEquals("已跳过", mediaSummary.statusTextZh)

        val prefs = InMemoryFirstLaunchPrefs()
        val store = OnboardingStore(prefs, "fresh-user")
        assertFalse(store.state.value.shouldShowFirstLaunchSetup)
        store.setFirstLaunchGroupSkipped(FirstLaunchPermissionGroup.CONTACTS.id, true)
        assertFalse(store.state.value.shouldShowFirstLaunchSetup)
        assertEquals(setOf("contacts"), store.state.value.firstLaunchSkippedGroupIds)

        store.setFirstLaunchGroupSkipped(FirstLaunchPermissionGroup.CONTACTS.id, false)
        assertTrue(
            store.state.value.firstLaunchSkippedGroupIds
                .isEmpty(),
        )

        store.markFirstLaunchSetupSkipped(
            skippedGroupIds = setOf("media", "health_read"),
            nowMillis = 999L,
        )
        val reloaded = OnboardingStore(prefs, "fresh-user")
        assertEquals(FirstLaunchSetupStatus.SKIPPED, reloaded.state.value.firstLaunchSetupStatus)
        assertFalse(reloaded.state.value.shouldShowFirstLaunchSetup)
        assertEquals(setOf("media", "health_read"), reloaded.state.value.firstLaunchSkippedGroupIds)
        assertEquals(999L, reloaded.state.value.firstLaunchSetupCompletedAtMillis)
    }

    @Test
    fun partialMediaAndHealthStatesEvaluateAccurately() {
        val partialSnapshot =
            FirstLaunchPermissionSnapshot(
                runtimeGranted =
                    mapOf(
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED to true,
                        Manifest.permission.READ_MEDIA_IMAGES to false,
                    ),
                healthAvailability = HealthConnectAvailability.Available,
                healthGranted = FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames.take(10).toSet(),
                healthLoaded = true,
            )
        val mediaSummary = FirstLaunchPermissionsCatalog.evaluateGroupSummary(FirstLaunchPermissionGroup.MEDIA, partialSnapshot)
        assertTrue(mediaSummary.partialMediaAccess)
        assertEquals(1, mediaSummary.grantedCount)
        assertEquals("已允许所选图片", mediaSummary.statusTextZh)
        assertEquals(21, FirstLaunchPermissionsCatalog.pendingHealthPermissions(partialSnapshot).size)
        assertEquals(10, FirstLaunchPermissionsCatalog.summarize(partialSnapshot).healthGrantedCount)

        val unavailableHealth =
            FirstLaunchPermissionSnapshot(
                healthAvailability = HealthConnectAvailability.Unavailable,
                healthLoaded = true,
            )
        assertTrue(FirstLaunchPermissionsCatalog.pendingHealthPermissions(unavailableHealth).isEmpty())
        val readUnavailable =
            FirstLaunchPermissionsCatalog.evaluateGroupSummary(FirstLaunchPermissionGroup.HEALTH_READ, unavailableHealth)
        assertTrue(readUnavailable.unavailable)
        assertEquals("设备未提供", readUnavailable.statusTextZh)

        val unloadedHealth =
            FirstLaunchPermissionSnapshot(
                healthAvailability = HealthConnectAvailability.Available,
                healthLoaded = false,
            )
        val readUnloaded =
            FirstLaunchPermissionsCatalog.evaluateGroupSummary(FirstLaunchPermissionGroup.HEALTH_READ, unloadedHealth)
        assertEquals("待检测", readUnloaded.statusTextZh)

        // [M2] Empty pendingHealth (all granted or skipped) or unavailable must open settings instead of re-prompting.
        assertEquals(
            FirstLaunchHealthAction.OpenSettings,
            resolveHealthLaunchAction(HealthConnectAvailability.Available, emptySet()),
        )
        assertEquals(
            FirstLaunchHealthAction.OpenSettings,
            resolveHealthLaunchAction(HealthConnectAvailability.Unavailable, setOf("perm")),
        )
        val pendingSet = setOf(HealthConnectPermissionCatalog.historyReadPermission)
        assertEquals(
            FirstLaunchHealthAction.RequestPermissions(pendingSet),
            resolveHealthLaunchAction(HealthConnectAvailability.Available, pendingSet),
        )

        // [L2] Partial photo access status banner clarifies selected-photos-only access.
        assertEquals(
            "已仅允许所选照片，未开放全部相册。",
            formatRuntimeRequestResultNoticeZh(
                mapOf(
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED to true,
                    Manifest.permission.READ_MEDIA_IMAGES to false,
                ),
            ),
        )
        assertEquals(
            "已允许所选照片及其他所选权限（未开放全部相册）。",
            formatRuntimeRequestResultNoticeZh(
                mapOf(
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED to true,
                    Manifest.permission.READ_MEDIA_IMAGES to false,
                    Manifest.permission.RECORD_AUDIO to true,
                ),
            ),
        )
        assertEquals(
            "已仅允许所选照片；另开启 1 项，仍有 1 项未开启。",
            formatRuntimeRequestResultNoticeZh(
                mapOf(
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED to true,
                    Manifest.permission.READ_MEDIA_IMAGES to false,
                    Manifest.permission.RECORD_AUDIO to true,
                    Manifest.permission.READ_CONTACTS to false,
                ),
            ),
        )
    }

    @Test
    fun setupAndReviewUseTheSameSupportedHealthPermissionsWithoutChangingTheCatalog() {
        val catalog = FirstLaunchPermissionsCatalog
        val capability = FirstLaunchSelectableCapability.HEALTH_CONNECT
        val selected = setOf(capability.id)
        val queue = FirstLaunchPermissionQueue()
        val unsupported = catalog.healthConnectEntries.filter { it.group == FirstLaunchPermissionGroup.HEALTH_EXTENDED }
        val support = HealthPermissionSupport(unavailable = unsupported.mapTo(linkedSetOf()) { it.permissionName })
        val snapshot =
            FirstLaunchPermissionSnapshot().withHealth(
                HealthConnectUiProbeState(
                    permissionsLoaded = true,
                    availability = HealthConnectAvailability.Available,
                    support = support,
                ),
            )
        val step = queue.start(selected, snapshot, listOf(capability)) as FirstLaunchQueueStep.HealthConnectBatch
        assertEquals(31, catalog.allHealthConnectPermissionNames.size)
        assertEquals(catalog.allHealthConnectPermissionNames - support.unavailable, step.permissions)
        assertEquals(step.permissions, catalog.pendingHealthPermissions(snapshot))
        val allowed = snapshot.copy(healthGranted = step.permissions)
        assertTrue(catalog.pendingHealthPermissions(allowed).isEmpty())
        assertNull(queue.start(selected, allowed, listOf(capability)))
        assertEquals(step.permissions.size, catalog.summarize(allowed).healthTotalCount)
        assertEquals("可用项已开启", firstLaunchCapabilityBadge(capability, allowed, emptySet()))
        unsupported.forEach { assertEquals(FirstLaunchPermissionItemStatus.UNAVAILABLE, catalog.evaluateEntryStatus(it, allowed)) }
        val updated = allowed.copy(healthSupport = HealthPermissionSupport())
        assertEquals(support.unavailable, catalog.pendingHealthPermissions(updated))
    }

    @Test
    fun noSupportedHealthItemsNeverLookGrantedAtStartOrAfterRecreation() {
        val catalog = FirstLaunchPermissionsCatalog
        val health = FirstLaunchSelectableCapability.HEALTH_CONNECT
        val all = catalog.allHealthConnectPermissionNames
        val snapshot =
            FirstLaunchPermissionSnapshot(
                healthAvailability = HealthConnectAvailability.Available,
                healthGranted = all,
                healthLoaded = true,
                healthSupport = HealthPermissionSupport(unavailable = all),
            )
        val queue = FirstLaunchPermissionQueue()
        val selected = setOf(health.id)
        val capabilities = listOf(health)
        val previous = FirstLaunchQueueStep.HealthConnectBatch(all).toPersistedState()
        assertNull(queue.start(selected, snapshot, capabilities))
        assertEquals(FirstLaunchStepResolution.UNAVAILABLE, queue.outcomeFor(health.id))
        assertEquals(0, queue.summary().grantedCount)
        assertEquals("设备未提供", firstLaunchCapabilityBadge(health, snapshot, emptySet()))
        assertEquals("Unavailable", firstLaunchCapabilityBadge(health, snapshot, selected, locale = HermesLocale.EN))
        assertEquals("غير متاح", firstLaunchCapabilityBadge(health, snapshot, selected, locale = HermesLocale.AR))
        assertEquals("设备未提供", catalog.summarize(snapshot).healthProgressZh)
        assertNull(queue.reconcileAndResume(previous, selected, snapshot, capabilities))
        assertEquals(FirstLaunchStepResolution.UNAVAILABLE, queue.outcomeFor(health.id))
        val unchecked = snapshot.copy(healthSupport = HealthPermissionSupport(unverified = all))
        assertNull(queue.start(selected, unchecked, capabilities))
        assertEquals(FirstLaunchStepResolution.UNVERIFIED, queue.outcomeFor(health.id))
        assertEquals("待核实", catalog.summarize(unchecked).healthProgressZh)
        val detail = catalog.evaluateEntryStatus(catalog.healthConnectEntries.first(), unchecked)
        assertEquals("待核实", detail.labelZh)
        assertEquals("Not checked", detail.labelFor(HermesLocale.EN))
        assertEquals("لم يُتحقق بعد", detail.labelFor(HermesLocale.AR))
        assertNull(queue.reconcileAndResume(previous, selected, unchecked, capabilities))
        assertEquals(FirstLaunchStepResolution.UNVERIFIED, queue.outcomeFor(health.id))
        assertEquals("待核实", firstLaunchCapabilityBadge(health, unchecked, selected))
    }

    @Test
    fun unverifiedFeaturesAreNotRequestedOrReportedAsGrantedWhenOtherItemsSucceed() {
        val catalog = FirstLaunchPermissionsCatalog
        val capability = FirstLaunchSelectableCapability.HEALTH_CONNECT
        val selected = setOf(capability.id)
        val queue = FirstLaunchPermissionQueue()
        val pending = HealthConnectPermissionCatalog.historyReadPermission
        val snapshot =
            FirstLaunchPermissionSnapshot(
                healthAvailability = HealthConnectAvailability.Available,
                healthLoaded = true,
                healthSupport = HealthPermissionSupport(unverified = setOf(pending)),
            )
        val step = queue.start(selected, snapshot, listOf(capability)) as FirstLaunchQueueStep.HealthConnectBatch
        assertFalse(pending in step.permissions)
        assertNull(queue.onHealthResult(step.permissions, step.permissions))
        assertEquals(FirstLaunchStepResolution.UNVERIFIED, queue.outcomeFor(capability.id))
        assertTrue("待核实" in queue.summary().statusNoticeZh)
        assertEquals("待核实", firstLaunchCapabilityBadge(capability, snapshot, emptySet()))
        val error = snapshot.withHealth(HealthConnectUiProbeState(loadError = "offline"))
        assertTrue(catalog.pendingHealthPermissions(error).isEmpty())
        assertNull(queue.start(selected, error, listOf(capability)))
        assertEquals(FirstLaunchStepResolution.UNVERIFIED, queue.outcomeFor(capability.id))
    }

    @Test
    fun onResumeStateMachineDetectsGrantsAndRevocationsWithoutFalseInitialEvents() {
        val probeStatuses =
            mutableMapOf(
                SystemPermissionDestination.OVERLAY to SystemPermissionStatus.DENIED,
                SystemPermissionDestination.ACCESSIBILITY to SystemPermissionStatus.DENIED,
            )
        val coordinator =
            SystemPermissionReturnCoordinator(
                packageName = "app.hermes.android",
                probe =
                    object : SystemPermissionProbe {
                        override fun check(request: SystemPermissionRequest): SystemPermissionStatus =
                            probeStatuses[request.destination] ?: SystemPermissionStatus.DENIED
                    },
                launcher =
                    object : SystemPermissionLauncher {
                        override fun launch(plan: SystemPermissionIntentPlan): SystemPermissionLaunchResult =
                            SystemPermissionLaunchResult.Launched(
                                destination = plan.destination,
                                matchedSpec = plan.primary,
                                usedFallback = false,
                            )
                    },
                nowProvider = { 1000L },
            )
        coordinator.watch(FirstLaunchPermissionsCatalog.specialPermissionRequests)
        val tracker = FirstLaunchResumeRefreshState()

        // Sticky initial ON_RESUME without prior ON_PAUSE must not emit a return notice or bump refreshCount.
        assertNull(coordinator.onLifecycleEvent(Lifecycle.Event.ON_RESUME))
        assertFalse(tracker.onLifecycleEvent(Lifecycle.Event.ON_RESUME, null))
        assertEquals(0, tracker.refreshCount)

        // Launch OVERLAY -> ON_PAUSE -> grant -> ON_RESUME -> GrantedNow.
        val overlayReq = SystemPermissionRequest(SystemPermissionDestination.OVERLAY)
        assertTrue(coordinator.launch(overlayReq) is SystemPermissionLaunchResult.Launched)
        assertNull(coordinator.onLifecycleEvent(Lifecycle.Event.ON_PAUSE))
        assertFalse(tracker.onLifecycleEvent(Lifecycle.Event.ON_PAUSE))
        probeStatuses[SystemPermissionDestination.OVERLAY] = SystemPermissionStatus.GRANTED
        val grantOutcome = coordinator.onLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(SystemPermissionReturnOutcome.GrantedNow(SystemPermissionDestination.OVERLAY), grantOutcome)
        assertTrue(tracker.onLifecycleEvent(Lifecycle.Event.ON_RESUME, grantOutcome))
        assertEquals(1, tracker.refreshCount)
        assertEquals("已检测到「悬浮窗权限」已开启。", tracker.lastReturnNoticeZh)

        // Revoke OVERLAY -> ON_PAUSE -> ON_RESUME -> RevokedNow.
        assertTrue(coordinator.launch(overlayReq) is SystemPermissionLaunchResult.Launched)
        coordinator.onLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        tracker.onLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        probeStatuses[SystemPermissionDestination.OVERLAY] = SystemPermissionStatus.DENIED
        val revokeOutcome = coordinator.onLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(SystemPermissionReturnOutcome.RevokedNow(SystemPermissionDestination.OVERLAY), revokeOutcome)
        assertTrue(tracker.onLifecycleEvent(Lifecycle.Event.ON_RESUME, revokeOutcome))
        assertEquals("已检测到「悬浮窗权限」被关闭。", tracker.lastReturnNoticeZh)

        // Pending cancelled invalidates subsequent return outcome.
        assertTrue(coordinator.launch(overlayReq) is SystemPermissionLaunchResult.Launched)
        coordinator.cancelPending()
        coordinator.onLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        assertNull(coordinator.onLifecycleEvent(Lifecycle.Event.ON_RESUME))

        // Accessibility stays denied -> StillDenied.
        val a11yReq = SystemPermissionRequest(SystemPermissionDestination.ACCESSIBILITY)
        assertTrue(coordinator.launch(a11yReq) is SystemPermissionLaunchResult.Launched)
        coordinator.onLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        val deniedOutcome = coordinator.onLifecycleEvent(Lifecycle.Event.ON_RESUME)
        assertEquals(SystemPermissionReturnOutcome.StillDenied(SystemPermissionDestination.ACCESSIBILITY), deniedOutcome)

        // [L1] Observer order reversal must still refresh exactly once per ON_PAUSE -> ON_RESUME cycle.
        val beforeReverse = tracker.refreshCount
        tracker.onLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        assertTrue(tracker.onLifecycleEvent(Lifecycle.Event.ON_RESUME))
        assertFalse(tracker.onLifecycleEvent(Lifecycle.Event.ON_RESUME, grantOutcome))
        assertEquals(beforeReverse + 1, tracker.refreshCount)
        assertEquals("已检测到「悬浮窗权限」已开启。", tracker.lastReturnNoticeZh)
    }

    @Test
    fun upgradeCompatibilityPreservesExistingUsersAndIsolatesFreshAccounts() {
        val prefs = InMemoryFirstLaunchPrefs()

        // Existing upgraded user record without firstLaunchSetupStatus stays exempt and unmutated.
        val legacyRecord =
            JSONObject()
                .put("selectedAgentName", "研究")
                .put("skipped", true)
                .put("seenCueIds", JSONArray().put("tip_unread_drag"))
                .put("lastSeenVersionCode", 47)
        prefs.edit().putString("onboarding_state_v1:legacy", legacyRecord.toString()).apply()
        val legacyStore = OnboardingStore(prefs, "legacy")
        assertEquals(FirstLaunchSetupStatus.LEGACY_EXEMPT, legacyStore.state.value.firstLaunchSetupStatus)
        assertFalse(legacyStore.state.value.shouldShowFirstLaunchSetup)
        legacyStore.markWhatsNewSeen(120)
        val legacyAfter = JSONObject(requireNotNull(prefs.getString("onboarding_state_v1:legacy", null)))
        assertFalse(
            "Legacy record must not have firstLaunchSetupStatus injected by unrelated update",
            legacyAfter.has("firstLaunchSetupStatus"),
        )
        assertEquals("研究", legacyAfter.getString("selectedAgentName"))
        assertEquals(120, legacyAfter.getInt("lastSeenVersionCode"))

        // Upgraded install without a stored record for a new account stays exempt when flag is true.
        val upgradedNoRecord = OnboardingStore(prefs, "upgraded-new-account", existingInstallWithoutRecord = true)
        assertEquals(FirstLaunchSetupStatus.LEGACY_EXEMPT, upgradedNoRecord.state.value.firstLaunchSetupStatus)
        assertFalse(upgradedNoRecord.state.value.shouldShowFirstLaunchSetup)

        // Brand-new per-account OnboardingStore stays exempt post-login (#1260 moved first-install prompt to ProjectIntroduction).
        val freshStore = OnboardingStore(prefs, "site-a:fresh")
        assertEquals(FirstLaunchSetupStatus.LEGACY_EXEMPT, freshStore.state.value.firstLaunchSetupStatus)
        assertFalse(freshStore.state.value.shouldShowFirstLaunchSetup)
        freshStore.setHintsEnabled(false)
        val freshReloaded = OnboardingStore(prefs, "site-a:fresh")
        assertEquals(FirstLaunchSetupStatus.LEGACY_EXEMPT, freshReloaded.state.value.firstLaunchSetupStatus)
        assertFalse(freshReloaded.state.value.shouldShowFirstLaunchSetup)
        assertFalse(freshReloaded.state.value.hintsEnabled)

        // Completing manual review on site-a never alters site-b review preferences.
        freshReloaded.markFirstLaunchSetupCompleted(skippedGroupIds = setOf("media"), nowMillis = 555L)
        assertEquals(
            setOf("media"),
            OnboardingStore(prefs, "site-a:fresh")
                .state.value.firstLaunchSkippedGroupIds,
        )
        assertTrue(
            OnboardingStore(prefs, "site-b:fresh")
                .state.value.firstLaunchSkippedGroupIds
                .isEmpty(),
        )

        // Damaged record never forces setup, stays untouched, and [L3] does not mutate skipped groups in memory.
        prefs.edit().putString("onboarding_state_v1:broken", "{not-json").apply()
        val brokenStore = OnboardingStore(prefs, "broken")
        assertFalse(brokenStore.state.value.hintsEnabled)
        assertFalse(brokenStore.state.value.shouldShowFirstLaunchSetup)
        assertFalse(brokenStore.setFirstLaunchGroupSkipped(FirstLaunchPermissionGroup.MEDIA.id, true))
        assertTrue(
            brokenStore.state.value.firstLaunchSkippedGroupIds
                .isEmpty(),
        )
        brokenStore.markWhatsNewSeen(99)
        assertEquals("{not-json", prefs.getString("onboarding_state_v1:broken", null))

        // Unknown future status value stays exempt and untouched by unrelated writes.
        val futureRecord = JSONObject().put("firstLaunchSetupStatus", "v2_done").put("hintsEnabled", true)
        prefs.edit().putString("onboarding_state_v1:future", futureRecord.toString()).apply()
        val futureStore = OnboardingStore(prefs, "future")
        assertEquals(FirstLaunchSetupStatus.LEGACY_EXEMPT, futureStore.state.value.firstLaunchSetupStatus)
        assertFalse(futureStore.state.value.shouldShowFirstLaunchSetup)
        futureStore.markWhatsNewSeen(200)
        val futureAfter = JSONObject(requireNotNull(prefs.getString("onboarding_state_v1:future", null)))
        assertEquals("v2_done", futureAfter.getString("firstLaunchSetupStatus"))
    }

    @Test
    fun installationWideProjectIntroductionAndSequentialQueueWorkEndToEnd() {
        val prefs = InMemoryFirstLaunchPrefs()
        val mainCaps = firstLaunchSelectableCapabilities(includeUnknownAppSources = false)
        val releaseCaps = firstLaunchSelectableCapabilities(includeUnknownAppSources = true)
        assertEquals(11, mainCaps.size)
        assertEquals(12, releaseCaps.size)
        assertFalse(mainCaps.any { it == FirstLaunchSelectableCapability.UNKNOWN_APP_SOURCES })
        assertTrue(releaseCaps.any { it == FirstLaunchSelectableCapability.UNKNOWN_APP_SOURCES })
        val installPermNames = FirstLaunchPermissionsCatalog.installTimeEntries.mapTo(mutableSetOf()) { it.permissionName }
        assertTrue(releaseCaps.all { cap -> cap.runtimePermissions.none { it in installPermNames } })

        // Upgrade stays completely exempt and leaves prefs empty.
        val upgraded = ProjectIntroduction(prefs, upgraded = true)
        assertFalse(upgraded.pending)
        assertTrue(upgraded.permissionsSetupDone)
        assertTrue(prefs.all.isEmpty())

        // Fresh install queues runtime batch -> Health Connect -> special OS pages in order.
        val fresh = ProjectIntroduction(prefs, upgraded = false)
        assertTrue(fresh.pending)
        assertFalse(fresh.permissionsSetupDone)
        val queue = FirstLaunchPermissionQueue()
        val selected =
            setOf(
                FirstLaunchSelectableCapability.NOTIFICATIONS.id,
                FirstLaunchSelectableCapability.MEDIA.id,
                FirstLaunchSelectableCapability.CONTACTS.id,
                FirstLaunchSelectableCapability.HEALTH_CONNECT.id,
                FirstLaunchSelectableCapability.OVERLAY.id,
                FirstLaunchSelectableCapability.EXACT_ALARM.id,
            )
        val initialSnapshot =
            FirstLaunchPermissionSnapshot(
                runtimeGranted = mapOf(Manifest.permission.POST_NOTIFICATIONS to true),
                specialStatuses =
                    mapOf(
                        SystemPermissionDestination.OVERLAY to SystemPermissionStatus.DENIED,
                        SystemPermissionDestination.EXACT_ALARM to SystemPermissionStatus.GRANTED,
                    ),
                healthAvailability = HealthConnectAvailability.Available,
                healthGranted = emptySet(),
                healthLoaded = true,
            )

        // Step 1: Runtime batch excludes already-granted POST_NOTIFICATIONS.
        val step1 = queue.start(selected, initialSnapshot, mainCaps)
        assertTrue(step1 is FirstLaunchQueueStep.RuntimeBatch)
        val runtimeStep = step1 as FirstLaunchQueueStep.RuntimeBatch
        assertFalse(Manifest.permission.POST_NOTIFICATIONS in runtimeStep.permissions)
        assertTrue(Manifest.permission.READ_MEDIA_IMAGES in runtimeStep.permissions)
        assertTrue(Manifest.permission.READ_CONTACTS in runtimeStep.permissions)
        assertEquals(3, queue.totalSteps)
        assertEquals(1, queue.stepIndex)

        // Partial media grant + contacts denied -> advances to Health Connect; stale duplicate callback is ignored.
        val step2 =
            queue.onRuntimeResult(
                mapOf(
                    Manifest.permission.READ_MEDIA_IMAGES to false,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED to true,
                    Manifest.permission.READ_CONTACTS to false,
                ),
            )
        assertTrue(step2 is FirstLaunchQueueStep.HealthConnectBatch)
        assertEquals(2, queue.stepIndex)
        assertEquals(step2, queue.onRuntimeResult(mapOf(Manifest.permission.READ_CONTACTS to true)))

        // Step 2: Partial Health Connect grant -> advances to OVERLAY (EXACT_ALARM was already granted).
        val healthStep = step2 as FirstLaunchQueueStep.HealthConnectBatch
        val step3 = queue.onHealthResult(healthStep.permissions.take(5).toSet(), healthStep.permissions)
        assertTrue(step3 is FirstLaunchQueueStep.SpecialSetting)
        assertEquals(SystemPermissionDestination.OVERLAY, (step3 as FirstLaunchQueueStep.SpecialSetting).destination)
        assertEquals(3, queue.stepIndex)

        // Step 3: Special denied -> queue finishes immediately with honest summary.
        assertNull(queue.onSpecialReturn(SystemPermissionStatus.DENIED))
        assertTrue(queue.isFinished)
        val summary = queue.summary()
        assertEquals(2, summary.grantedCount) // NOTIFICATIONS + EXACT_ALARM
        assertEquals(2, summary.partialCount) // MEDIA + HEALTH_CONNECT
        assertEquals(2, summary.deniedCount) // CONTACTS + OVERLAY
        assertEquals(0, summary.skippedCount)

        // Persist attempted IDs and verify process recreation never re-prompts denied items.
        fresh.completePermissionsSetup(selected, summary.attemptedIds, skipped = false)
        val recreated = ProjectIntroduction(prefs, upgraded = false)
        assertTrue(recreated.permissionsSetupDone)
        assertTrue(recreated.pending) // connection choice not made yet
        val retryQueue = FirstLaunchPermissionQueue()
        assertNull(retryQueue.start(selected, initialSnapshot, mainCaps, recreated.attemptedPermissionIds))

        // Finishing connection mode writes `continued = true` so subsequent launches / account switches never re-pop.
        recreated.finish()
        val afterSwitch = ProjectIntroduction(prefs, upgraded = false)
        assertFalse(afterSwitch.pending)
        assertTrue(afterSwitch.permissionsSetupDone)
    }

    @Test
    fun queueHandlesUnavailableHealthConnectSkipCurrentAndSkipAllCleanly() {
        val mainCaps = firstLaunchSelectableCapabilities(includeUnknownAppSources = false)
        val unavailableSnapshot =
            FirstLaunchPermissionSnapshot(
                healthAvailability = HealthConnectAvailability.Unavailable,
                specialStatuses =
                    mapOf(
                        SystemPermissionDestination.OVERLAY to SystemPermissionStatus.DENIED,
                        SystemPermissionDestination.ACCESSIBILITY to SystemPermissionStatus.DENIED,
                    ),
            )
        val queue = FirstLaunchPermissionQueue()
        val step1 =
            queue.start(
                selectedIds =
                    setOf(
                        FirstLaunchSelectableCapability.HEALTH_CONNECT.id,
                        FirstLaunchSelectableCapability.OVERLAY.id,
                        FirstLaunchSelectableCapability.ACCESSIBILITY.id,
                    ),
                snapshot = unavailableSnapshot,
                availableCapabilities = mainCaps,
            )
        // Unavailable Health Connect is not queued; first step jumps directly to OVERLAY.
        assertTrue(step1 is FirstLaunchQueueStep.SpecialSetting)
        assertEquals(SystemPermissionDestination.OVERLAY, (step1 as FirstLaunchQueueStep.SpecialSetting).destination)
        assertEquals(2, queue.totalSteps)

        val step2 = queue.skipCurrent()
        assertTrue(step2 is FirstLaunchQueueStep.SpecialSetting)
        assertEquals(SystemPermissionDestination.ACCESSIBILITY, (step2 as FirstLaunchQueueStep.SpecialSetting).destination)

        val summary = queue.skipAll()
        assertTrue(summary.completed)
        assertTrue(summary.cancelledByUser)
        assertEquals(1, summary.unavailableCount)
        assertEquals(2, summary.skippedCount)
        assertTrue(FirstLaunchSelectableCapability.OVERLAY.id in summary.attemptedIds)
        assertTrue(FirstLaunchSelectableCapability.ACCESSIBILITY.id in summary.attemptedIds)
        assertTrue(FirstLaunchSelectableCapability.HEALTH_CONNECT.id in summary.attemptedIds)

        // [L1] Unloaded Health Connect shows "检测中" instead of falsely showing "设备未提供".
        assertEquals(
            "检测中",
            firstLaunchCapabilityBadge(
                capability = FirstLaunchSelectableCapability.HEALTH_CONNECT,
                snapshot = FirstLaunchPermissionSnapshot(healthLoaded = false),
                attemptedIds = emptySet(),
                showHealthLoading = true,
            ),
        )
        assertEquals(
            "设备未提供",
            firstLaunchCapabilityBadge(
                capability = FirstLaunchSelectableCapability.HEALTH_CONNECT,
                snapshot =
                    FirstLaunchPermissionSnapshot(
                        healthAvailability = HealthConnectAvailability.Unavailable,
                        healthLoaded = true,
                    ),
                attemptedIds = emptySet(),
                showHealthLoading = true,
            ),
        )

        // [L2] Partial photo grant shows "已允许所选图片" instead of generic "已处理".
        assertEquals(
            "已允许所选图片",
            firstLaunchCapabilityBadge(
                capability = FirstLaunchSelectableCapability.MEDIA,
                snapshot =
                    FirstLaunchPermissionSnapshot(
                        runtimeGranted =
                            mapOf(
                                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED to true,
                                Manifest.permission.READ_MEDIA_IMAGES to false,
                            ),
                    ),
                attemptedIds = setOf(FirstLaunchSelectableCapability.MEDIA.id),
            ),
        )
    }

    @Test
    fun midQueueProcessDeathReconcilesInFlightStepAndResumesRemainingWithoutReprompting() {
        val prefs = InMemoryFirstLaunchPrefs()
        val mainCaps = firstLaunchSelectableCapabilities(includeUnknownAppSources = false)
        val selected =
            setOf(
                FirstLaunchSelectableCapability.NOTIFICATIONS.id,
                FirstLaunchSelectableCapability.MICROPHONE.id,
                FirstLaunchSelectableCapability.HEALTH_CONNECT.id,
                FirstLaunchSelectableCapability.OVERLAY.id,
                FirstLaunchSelectableCapability.EXACT_ALARM.id,
            )

        // Scenario A: Killed during RuntimeBatch -> NOTIFICATIONS granted, MICROPHONE denied -> resumes Health Connect & specials.
        val introRuntime = ProjectIntroduction(prefs, upgraded = false)
        val initialQueue = FirstLaunchPermissionQueue()
        val initialStep =
            requireNotNull(
                initialQueue.start(
                    selectedIds = selected,
                    snapshot = FirstLaunchPermissionSnapshot(healthAvailability = HealthConnectAvailability.Available),
                    availableCapabilities = mainCaps,
                ),
            )
        assertTrue(initialStep is FirstLaunchQueueStep.RuntimeBatch)
        introRuntime.saveActiveQueueState(selected, initialStep.toPersistedState(), emptySet())

        val recreatedAfterRuntime = ProjectIntroduction(prefs, upgraded = false)
        assertTrue(recreatedAfterRuntime.queueActive)
        assertEquals(
            FirstLaunchQueueStep.KIND_RUNTIME_BATCH,
            recreatedAfterRuntime.persistedQueueState.currentStepKind,
        )
        val resumedFromRuntime = FirstLaunchPermissionQueue()
        val afterRuntimeNext =
            resumedFromRuntime.reconcileAndResume(
                persistedState = recreatedAfterRuntime.persistedQueueState,
                selectedIds = recreatedAfterRuntime.selectedCapabilityIds,
                snapshot =
                    FirstLaunchPermissionSnapshot(
                        runtimeGranted =
                            mapOf(
                                Manifest.permission.POST_NOTIFICATIONS to true,
                                Manifest.permission.RECORD_AUDIO to false,
                            ),
                        healthAvailability = HealthConnectAvailability.Available,
                        healthGranted = emptySet(),
                        healthLoaded = true,
                    ),
                availableCapabilities = mainCaps,
                previouslyAttemptedIds = recreatedAfterRuntime.attemptedPermissionIds,
            )
        assertTrue(afterRuntimeNext is FirstLaunchQueueStep.HealthConnectBatch)
        assertTrue(FirstLaunchSelectableCapability.NOTIFICATIONS.id in resumedFromRuntime.attemptedIds)
        assertTrue(FirstLaunchSelectableCapability.MICROPHONE.id in resumedFromRuntime.attemptedIds)

        // Scenario B: Killed during HealthConnectBatch -> partial grant -> resumes OVERLAY & EXACT_ALARM.
        recreatedAfterRuntime.saveActiveQueueState(
            selectedIds = selected,
            stepState = requireNotNull(afterRuntimeNext).toPersistedState(),
            attemptedIds = resumedFromRuntime.attemptedIds,
        )
        val recreatedAfterHealth = ProjectIntroduction(prefs, upgraded = false)
        val resumedFromHealth = FirstLaunchPermissionQueue()
        val partialHealthGranted = FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames.take(4).toSet()
        val afterHealthNext =
            resumedFromHealth.reconcileAndResume(
                persistedState = recreatedAfterHealth.persistedQueueState,
                selectedIds = recreatedAfterHealth.selectedCapabilityIds,
                snapshot =
                    FirstLaunchPermissionSnapshot(
                        healthAvailability = HealthConnectAvailability.Available,
                        healthGranted = partialHealthGranted,
                        healthLoaded = true,
                    ),
                availableCapabilities = mainCaps,
                previouslyAttemptedIds = recreatedAfterHealth.attemptedPermissionIds,
            )
        assertTrue(afterHealthNext is FirstLaunchQueueStep.SpecialSetting)
        assertEquals(SystemPermissionDestination.OVERLAY, (afterHealthNext as FirstLaunchQueueStep.SpecialSetting).destination)
        assertTrue(FirstLaunchSelectableCapability.HEALTH_CONNECT.id in resumedFromHealth.attemptedIds)

        // Scenario C: Killed inside OVERLAY settings page (user left it DENIED) -> resumes EXACT_ALARM only.
        recreatedAfterHealth.saveActiveQueueState(
            selectedIds = selected,
            stepState = afterHealthNext.toPersistedState(),
            attemptedIds = resumedFromHealth.attemptedIds,
        )
        val recreatedAfterOverlay = ProjectIntroduction(prefs, upgraded = false)
        val resumedFromOverlay = FirstLaunchPermissionQueue()
        val afterOverlayNext =
            resumedFromOverlay.reconcileAndResume(
                persistedState = recreatedAfterOverlay.persistedQueueState,
                selectedIds = recreatedAfterOverlay.selectedCapabilityIds,
                snapshot =
                    FirstLaunchPermissionSnapshot(
                        specialStatuses =
                            mapOf(
                                SystemPermissionDestination.OVERLAY to SystemPermissionStatus.DENIED,
                                SystemPermissionDestination.EXACT_ALARM to SystemPermissionStatus.DENIED,
                            ),
                    ),
                availableCapabilities = mainCaps,
                previouslyAttemptedIds = recreatedAfterOverlay.attemptedPermissionIds,
            )
        assertTrue(afterOverlayNext is FirstLaunchQueueStep.SpecialSetting)
        assertEquals(SystemPermissionDestination.EXACT_ALARM, (afterOverlayNext as FirstLaunchQueueStep.SpecialSetting).destination)
        assertTrue(FirstLaunchSelectableCapability.OVERLAY.id in resumedFromOverlay.attemptedIds)

        // Completing final step clears queue_active and stale callbacks remain harmless no-ops.
        assertNull(resumedFromOverlay.onSpecialReturn(SystemPermissionStatus.GRANTED))
        recreatedAfterOverlay.completePermissionsSetup(
            selectedIds = selected,
            attemptedIds = resumedFromOverlay.attemptedIds,
            skipped = false,
        )
        assertFalse(recreatedAfterOverlay.queueActive)
        assertFalse(prefs.contains(ProjectIntroduction.KEY_QUEUE_ACTIVE))
        assertNull(resumedFromOverlay.onRuntimeResult(mapOf(Manifest.permission.RECORD_AUDIO to true)))
        assertNull(resumedFromOverlay.onHealthResult(FirstLaunchPermissionsCatalog.allHealthConnectPermissionNames, emptySet()))
        assertNull(resumedFromOverlay.onSpecialReturn(SystemPermissionStatus.GRANTED))

        // Scenario D: Skipping clears queue_active so recreation never resumes any prompt.
        val skipPrefs = InMemoryFirstLaunchPrefs()
        val skipIntro = ProjectIntroduction(skipPrefs, upgraded = false)
        skipIntro.saveActiveQueueState(selected, afterOverlayNext.toPersistedState(), setOf("overlay"))
        assertTrue(skipIntro.queueActive)
        skipIntro.completePermissionsSetup(selected, setOf("overlay"), skipped = true)
        val afterSkipRestart = ProjectIntroduction(skipPrefs, upgraded = false)
        assertFalse(afterSkipRestart.queueActive)
        assertTrue(afterSkipRestart.permissionsSetupDone)
        assertFalse(afterSkipRestart.persistedQueueState.active)
    }

    @Test
    fun finishClearsActiveQueueWithoutDirtyingUnusedLegacyInstall() {
        val cleanPrefs = InMemoryFirstLaunchPrefs()
        val cleanIntro = ProjectIntroduction(cleanPrefs, upgraded = false)
        cleanIntro.finish()
        assertEquals(mapOf(ProjectIntroduction.KEY_CONTINUED to true), cleanPrefs.all)

        val activePrefs = InMemoryFirstLaunchPrefs()
        val activeIntro = ProjectIntroduction(activePrefs, upgraded = false)
        val step =
            FirstLaunchQueueStep.SpecialSetting(
                capability = FirstLaunchSelectableCapability.OVERLAY,
                destination = SystemPermissionDestination.OVERLAY,
            )
        activeIntro.saveActiveQueueState(setOf("special_overlay"), step.toPersistedState(), emptySet())
        assertTrue(activePrefs.contains(ProjectIntroduction.KEY_QUEUE_ACTIVE))
        activeIntro.finish()
        assertFalse(activeIntro.pending)
        assertFalse(activeIntro.queueActive)
        assertFalse(activePrefs.contains(ProjectIntroduction.KEY_QUEUE_ACTIVE))
    }

    private class InMemoryFirstLaunchPrefs : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = data[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = data[key] as? MutableSet<String> ?: defValues

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = data[key] as? Int ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = data[key] as? Long ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = data[key] as? Float ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = data[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = key in data

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = linkedMapOf<String, Any?>()
                private val removals = mutableSetOf<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { if (key != null) pending[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = apply { if (key != null) pending[key] = values }

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { if (key != null) pending[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { if (key != null) pending[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { if (key != null) pending[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { if (key != null) pending[key] = value }

                override fun remove(key: String?) = apply { if (key != null) removals.add(key) }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    if (cleared) data.clear()
                    removals.forEach(data::remove)
                    data.putAll(pending)
                    return true
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
