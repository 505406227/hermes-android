package app.hermes.android

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests covering the unified zero-extra-window `允许操控手机` inline switch:
 * (a) unpaired local/remote subject resolution & activation without V2 pairing,
 * (b) full `GuideGrant` permissions created by the switch,
 * (c) `evaluateScreenPackageAccess` self-app / protected-screen / OS floor enforcement,
 * (d) manual session replacement without `PhoneComputerAccess` collision,
 * (e) OFF revocation across both V2 and local subjects + stopped-key clearing on explicit ON,
 * (f) `FILES` `PickSharedFolder` action & SAF URI label decoding.
 */
class PhoneControlUnifiedTest {
    private val baseWallMs = 1_776_100_000_000L
    private val selfPkg = "app.hermes.android"
    private val systemUiPkgs =
        setOf("android", "com.android.systemui", "com.android.settings", "com.google.android.apps.nexuslauncher")

    private fun newFixture(): Pair<MobileGrantStore, MobileExecutionCoordinator> {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        return store to coordinator
    }

    @After
    fun tearDown() {
        SelfAppControlGuard.resetForTest()
        PhoneAssistService.clearStoppedAutonomousGrants(null)
    }

    @Test
    fun unpairedLocalAndRemoteSubjectResolutionActivatesWithoutV2Pairing() {
        val (store, coordinator) = newFixture()
        var allocatedCalls = 0
        val localRemote =
            primaryScreenControlSubject(
                serverOrigin = "https://remote.hermes.example/",
                accountIdentity = "acct-remote-1",
                profile = "coder",
                activeV2DeviceId = null,
                localDeviceIdProvider = {
                    allocatedCalls++
                    "local-uuid-remote-1"
                },
            )
        assertEquals("https://remote.hermes.example", localRemote.normalizedOrigin)
        assertEquals("local-uuid-remote-1", localRemote.deviceId)
        assertEquals("coder", localRemote.botProfile)
        assertEquals(1, allocatedCalls)

        // Same helper works for loopback/local mode without V2 pairing.
        val localOnly =
            primaryScreenControlSubject(
                serverOrigin = "http://127.0.0.1:8642/",
                accountIdentity = "acct-local-1",
                profile = "default",
                activeV2DeviceId = "   ",
                localDeviceIdProvider = { "local-uuid-1" },
            )
        assertEquals("local-uuid-1", localOnly.deviceId)

        // Once V2 is paired, primaryScreenControlSubject prefers V2 without allocating a local UUID.
        val paired =
            primaryScreenControlSubject(
                serverOrigin = "https://remote.hermes.example",
                accountIdentity = "acct-remote-1",
                profile = "coder",
                activeV2DeviceId = "v2-paired-9",
                localDeviceIdProvider = {
                    allocatedCalls++
                    "should-not-allocate"
                },
            )
        assertEquals("v2-paired-9", paired.deviceId)
        assertEquals(1, allocatedCalls)

        // Activation works immediately on unpaired local subject.
        enableUnifiedPhoneControl(
            store = store,
            coordinator = coordinator,
            primarySubject = localRemote,
            allSubjects = listOf(localRemote),
            nowWallMs = baseWallMs,
            grantId = "grant-local-1",
        )
        assertTrue(hasActivePhoneControlGrant(store, listOf(localRemote), baseWallMs))
        assertEquals(
            PhoneControlSwitchState(
                checked = true,
                subtitleRes = R.string.parity_control_active,
                grantActive = true,
                accessibilityEnabled = true,
            ),
            computePhoneControlSwitchState(
                grantActive = true,
                accessibilityEnabled = true,
                returnedWithoutAccessibility = false,
            ),
        )
        assertEquals(
            PhoneControlSwitchState(
                checked = false,
                subtitleRes = R.string.parity_control_need_access,
                grantActive = true,
                accessibilityEnabled = false,
            ),
            computePhoneControlSwitchState(
                grantActive = true,
                accessibilityEnabled = false,
                returnedWithoutAccessibility = false,
            ),
        )
        assertEquals(
            PhoneControlSwitchState(
                checked = false,
                subtitleRes = R.string.parity_control_off,
                grantActive = false,
                accessibilityEnabled = false,
            ),
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = false,
                returnedWithoutAccessibility = false,
            ),
        )
        assertEquals(
            PhoneControlResumeAction(clearAwaiting = true, autoEnableNow = true, returnedWithoutAccessibility = false),
            resolvePhoneControlResume(awaitingAccessibility = true, accessibilityEnabled = true),
        )
        assertEquals(
            PhoneControlResumeAction(clearAwaiting = true, autoEnableNow = false, returnedWithoutAccessibility = true),
            resolvePhoneControlResume(awaitingAccessibility = true, accessibilityEnabled = false),
        )
        assertEquals(
            PhoneControlResumeAction(clearAwaiting = false, autoEnableNow = false, returnedWithoutAccessibility = false),
            resolvePhoneControlResume(awaitingAccessibility = false, accessibilityEnabled = true),
        )
    }

    @Test
    fun switchGrantCreatesFullGuideGrantWithSelfAppSystemUiAndTextInput() {
        val (store, coordinator) = newFixture()
        val subject =
            MobileGrantSubject(
                serverOrigin = "https://hermes.example",
                accountIdentity = "acct-1",
                deviceId = "local-dev-1",
                botProfile = "default",
            )
        val (saved, guide) =
            enableUnifiedPhoneControl(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = listOf(subject),
                nowWallMs = baseWallMs,
                grantId = "grant-unified-1",
            )
        assertEquals(MobileCapability.DEVICE_EXECUTION, saved.capability)
        assertEquals(setOf(MobileOperationType.READ, MobileOperationType.EXECUTE), saved.allowedOperations)
        assertEquals(MobileConfirmationMode.AUTO_IN_SCOPE, saved.confirmationMode)
        assertEquals(MobileGrantDuration.PERSISTENT_UNTIL_REVOKED, saved.duration)
        assertFalse(saved.allowBackground)
        assertFalse(saved.allowScreenLocked)
        assertTrue(guide.valid)
        assertTrue(guide.readAll)
        assertTrue(guide.controlAll)
        assertTrue(guide.allowSelfApp)
        assertTrue(guide.allowSelfAppControl)
        assertFalse(guide.allowSystemUi)
        assertFalse(guide.allowSystemUiControl)
        assertTrue(guide.fill)

        // Normal Hermes screens allowed; protected grant/settings screens blocked; hard OS floor always blocked.
        val normalSelf =
            evaluateScreenPackageAccess(
                pkg = selfPkg,
                grant = guide,
                selfPackage = selfPkg,
                systemUiPackages = systemUiPkgs,
                imePackage = "com.google.android.inputmethod.latin",
                selfAppProtectedScreenActive = false,
            )
        assertTrue(normalSelf.canRead)
        assertTrue(normalSelf.canControl)

        SelfAppControlGuard.enter().use {
            val protectedSelf =
                evaluateScreenPackageAccess(
                    pkg = selfPkg,
                    grant = guide,
                    selfPackage = selfPkg,
                    systemUiPackages = systemUiPkgs,
                    imePackage = "com.google.android.inputmethod.latin",
                )
            assertFalse(protectedSelf.canRead)
            assertFalse(protectedSelf.canControl)
            assertEquals("self_app_protected_screen", protectedSelf.blockedReason)
        }

        val imeBlocked =
            evaluateScreenPackageAccess(
                pkg = "com.google.android.inputmethod.latin",
                grant = guide,
                selfPackage = selfPkg,
                systemUiPackages = systemUiPkgs,
                imePackage = "com.google.android.inputmethod.latin",
            )
        assertFalse(imeBlocked.canRead)
        assertFalse(imeBlocked.canControl)
        assertEquals("hard_security_package", imeBlocked.blockedReason)

        for (hardPkg in phoneAssistHardSecurityPackages()) {
            val hardDecision =
                evaluateScreenPackageAccess(
                    pkg = hardPkg,
                    grant = guide,
                    selfPackage = selfPkg,
                    systemUiPackages = systemUiPkgs,
                    selfAppProtectedScreenActive = false,
                )
            assertFalse(hardDecision.canRead)
            assertFalse(hardDecision.canControl)
            assertEquals("hard_security_package", hardDecision.blockedReason)
        }
        // Expired awaitingAccessibility intent does not auto-enable on late resume.
        assertEquals(
            PhoneControlResumeAction(clearAwaiting = true, autoEnableNow = false, returnedWithoutAccessibility = false),
            resolvePhoneControlResume(
                awaitingAccessibility = true,
                accessibilityEnabled = true,
                awaitingStartedAtWallMs = baseWallMs,
                nowWallMs = baseWallMs + AWAITING_ACCESSIBILITY_TTL_MS + 1L,
            ),
        )
        // Fresh awaitingAccessibility intent auto-enables cleanly on prompt return.
        assertEquals(
            PhoneControlResumeAction(clearAwaiting = true, autoEnableNow = true, returnedWithoutAccessibility = false),
            resolvePhoneControlResume(
                awaitingAccessibility = true,
                accessibilityEnabled = true,
                awaitingStartedAtWallMs = baseWallMs,
                nowWallMs = baseWallMs + 30_000L,
            ),
        )
    }

    @Test
    fun autonomousSyncReplacesManualSessionWithoutPhoneComputerAccessCollision() {
        assertTrue(shouldReplaceTaskForAutonomous(existingAutonomous = false, unchanged = false))
        assertTrue(shouldReplaceTaskForAutonomous(existingAutonomous = false, unchanged = true))
        assertTrue(shouldReplaceTaskForAutonomous(existingAutonomous = true, unchanged = false))
        assertFalse(shouldReplaceTaskForAutonomous(existingAutonomous = true, unchanged = true))

        // Close-before-register mirrors PhoneAssistService.applyAutonomousDesired() teardown before begin().
        val manualAccess =
            PhoneComputerAccess("acct-1", "default", "manual-dev", PhoneProfileAccess()) { _, _, _, _ ->
                JSONObject()
            }
        manualAccess.register()
        assertNotNull(PhoneComputerAccess.lookup("acct-1", "default"))

        // Tearing down the manual session clears PhoneComputerAccess.current before autonomous registers.
        manualAccess.close()
        assertNull(PhoneComputerAccess.lookup("acct-1", "default"))

        val autoAccess =
            PhoneComputerAccess("acct-1", "default", "auto-dev", PhoneProfileAccess()) { _, _, _, _ ->
                JSONObject()
            }
        autoAccess.register()
        try {
            assertEquals("auto-dev", PhoneComputerAccess.lookup("acct-1", "default")?.deviceId)
        } finally {
            autoAccess.close()
        }
        assertNull(PhoneComputerAccess.lookup("acct-1", "default"))
    }

    @Test
    fun offRevokesBothV2AndLocalSubjectsAndExplicitOnClearsStoppedKey() {
        val (store, coordinator) = newFixture()
        val pair =
            resolveScreenControlSubjectPair(
                serverOrigin = "https://hermes.example",
                accountIdentity = "acct-dual",
                profile = "default",
                activeV2DeviceId = "v2-dev-1",
                localDeviceId = "local-dev-1",
            )
        assertEquals(2, pair.size)
        val v2Subject = pair[0]
        val localSubject = pair[1]

        // Seed active grants on BOTH V2 and local fallback subjects.
        val (localGrant, localGuide) =
            enableUnifiedPhoneControl(
                store = store,
                coordinator = coordinator,
                primarySubject = localSubject,
                allSubjects = listOf(localSubject),
                nowWallMs = baseWallMs,
                grantId = "local-g1",
            )
        store.upsert(
            buildUnifiedPhoneControlGrant(v2Subject, nowWallMs = baseWallMs + 10L, grantId = "v2-g1"),
        )
        assertTrue(hasActivePhoneControlGrant(store, pair, baseWallMs + 10L))

        // Record a stopped key for the local grant, then clear it via explicit helper without touching acct-other.
        val stoppedLocal =
            autonomousGuideStopKey(
                accountIdentity = "acct-dual",
                profile = "default",
                grant = localGuide,
                grantId = localGrant.grantId,
                expiresAtWallMs = localGrant.expiresAtWallMs,
                grantCreatedAtWallMs = localGrant.createdAtWallMs,
            )
        val stoppedOther =
            autonomousGuideStopKey(
                accountIdentity = "acct-other",
                profile = "default",
                grant = localGuide,
                grantId = "other-g1",
                expiresAtWallMs = null,
                grantCreatedAtWallMs = baseWallMs,
            )
        PhoneAssistService.markAutonomousStopKey(stoppedLocal)
        PhoneAssistService.markAutonomousStopKey(stoppedOther)
        PhoneAssistService.clearStoppedAutonomousGrantFor(
            accountIdentity = "acct-dual",
            profile = "default",
            grant = localGuide,
            grantId = localGrant.grantId,
            expiresAtWallMs = localGrant.expiresAtWallMs,
            grantCreatedAtWallMs = localGrant.createdAtWallMs,
        )
        assertFalse(PhoneAssistService.isAutonomousStopKeyRecorded(stoppedLocal))
        assertTrue(PhoneAssistService.isAutonomousStopKeyRecorded(stoppedOther))

        // Flip OFF revokes BOTH V2 and local subjects cleanly.
        val events = mutableListOf<String>()
        disableUnifiedPhoneControl(
            coordinator = coordinator,
            allSubjects = pair,
            nowWallMs = baseWallMs + 50L,
            onClearAutonomous = { events += "clear" },
            onFinishService = { events += "finish" },
        )
        assertEquals(listOf("finish", "clear"), events)
        assertFalse(hasActivePhoneControlGrant(store, listOf(v2Subject), baseWallMs + 50L))
        assertFalse(hasActivePhoneControlGrant(store, listOf(localSubject), baseWallMs + 50L))
        assertNull(activeAutonomousGuideGrant(store, pair, baseWallMs + 50L))
    }

    @Test
    fun filesSpecificFoldersUsesDirectSafPickerAndDecodesUriLabel() {
        val items =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.FILES,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = emptySet()),
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(),
                availableFolderRootsCount = 0,
                context = TestXmlResources.contextFor(HermesLocale.ZH_CN),
            )
        val folderItem = items.single()
        assertEquals(GrantPermissionActionKind.PickSharedFolder, folderItem.action)
        assertEquals("选择共享文件夹", folderItem.actionLabel)

        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        assertEquals(
            "Documents",
            formatSafFolderLabel("content://com.android.externalstorage.documents/tree/primary%3ADocuments", zhRes),
        )
        assertEquals(
            "my-repo",
            formatSafFolderLabel(
                "content://com.android.externalstorage.documents/tree/primary%3AProjects%2Fmy-repo",
                zhRes,
            ),
        )
        assertEquals(
            "内部存储",
            formatSafFolderLabel("content://com.android.externalstorage.documents/tree/primary%3A", zhRes),
        )
    }

    @Test
    fun legacyRestrictedNarrowWhitelistNeverReportsCheckedOrSilentlyWidens() {
        val (store, coordinator) = newFixture()
        val subject =
            MobileGrantSubject(
                serverOrigin = "https://hermes.example",
                accountIdentity = "acct-legacy-1",
                deviceId = "local-dev-legacy",
                botProfile = "default",
            )
        val narrowLegacy =
            MobileCapabilityGrant(
                grantId = "legacy-narrow-1",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope =
                    MobileDataScope(
                        screenReadAll = false,
                        screenControlAll = false,
                        screenAllowedApps = setOf("com.example.notes"),
                        allowSelfAppControl = false,
                        allowSystemUiControl = true,
                        screenAllowTextInput = false,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = false,
                allowScreenLocked = false,
                createdAtWallMs = baseWallMs,
            )
        store.upsert(narrowLegacy)

        assertFalse(isFullUnifiedPhoneControlGrant(narrowLegacy, baseWallMs))
        assertFalse(hasActivePhoneControlGrant(store, listOf(subject), baseWallMs))

        val eval = evaluateScreenControlHealth(store, listOf(subject), baseWallMs)
        assertEquals(PhoneControlGrantHealth.LegacyRestricted, eval.health)
        assertEquals("legacy-narrow-1", eval.activeGrant?.grantId)

        val switchOnAccessibility =
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = true,
                returnedWithoutAccessibility = false,
                grantHealth = eval.health,
            )
        assertFalse(switchOnAccessibility.checked)
        assertEquals(R.string.parity_control_legacy, switchOnAccessibility.subtitleRes)

        val switchNoAccessibility =
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = false,
                returnedWithoutAccessibility = false,
                grantHealth = eval.health,
            )
        assertFalse(switchNoAccessibility.checked)
        assertEquals(R.string.parity_control_need_limited, switchNoAccessibility.subtitleRes)

        // Reconciliation never silently widens narrow legacy grants or toggles allowSystemUiControl on them.
        val reconciled =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = listOf(subject),
                nowWallMs = baseWallMs + 10L,
            )
        assertEquals(PhoneControlGrantHealth.LegacyRestricted, reconciled.health)
        assertFalse(reconciled.tightenedLegacySystemUi)
        assertEquals(0, reconciled.removedStaleDenies)
        assertEquals(0, reconciled.revokedDuplicates)
        val preserved = requireNotNull(store.grantById(subject, "legacy-narrow-1"))
        assertFalse(preserved.dataScope.screenReadAll)
        assertFalse(preserved.dataScope.allowSelfAppControl)
        assertTrue(preserved.dataScope.allowSystemUiControl)
        assertFalse(preserved.dataScope.screenAllowTextInput)

        // READ-only grant missing EXECUTE is also LegacyRestricted, never FullActive.
        val (readStore, _) = newFixture()
        readStore.upsert(
            MobileCapabilityGrant(
                grantId = "legacy-read-only",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope =
                    MobileDataScope(
                        screenReadAll = true,
                        screenControlAll = false,
                        allowSelfAppControl = true,
                        allowSystemUiControl = false,
                        screenAllowTextInput = false,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        assertEquals(
            PhoneControlGrantHealth.LegacyRestricted,
            evaluateScreenControlHealth(readStore, listOf(subject), baseWallMs).health,
        )

        // Matching DURING_TASK grant is also not misclassified as full persistent unified grant.
        val (taskStore, _) = newFixture()
        val taskGrant =
            MobileCapabilityGrant(
                grantId = "during-task-1",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope =
                    MobileDataScope(
                        screenReadAll = true,
                        screenControlAll = true,
                        allowSelfAppControl = true,
                        allowSystemUiControl = false,
                        screenAllowTextInput = true,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "task-1",
                boundSessionId = "sess-1",
                createdAtWallMs = baseWallMs,
            )
        taskStore.upsert(taskGrant)
        assertFalse(isFullUnifiedPhoneControlGrant(taskGrant, baseWallMs))
        assertEquals(
            PhoneControlGrantHealth.LegacyRestricted,
            evaluateScreenControlHealth(taskStore, listOf(subject), baseWallMs, activeTaskId = "task-1", activeSessionId = "sess-1").health,
        )
        assertEquals(
            PhoneControlGrantHealth.Inactive,
            evaluateScreenControlHealth(
                taskStore,
                listOf(subject),
                baseWallMs,
                activeTaskId = "task-other",
                activeSessionId = "sess-other",
            ).health,
        )

        // Explicit user toggle ON replaces the restricted legacy grant with the unified full grant.
        val (upgraded, upgradedGuide) =
            enableUnifiedPhoneControl(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = listOf(subject),
                nowWallMs = baseWallMs + 20L,
                grantId = "unified-upgraded-1",
            )
        assertTrue(store.grantById(subject, "legacy-narrow-1")?.isRevoked == true)
        assertTrue(isFullUnifiedPhoneControlGrant(upgraded, baseWallMs + 20L))
        assertTrue(upgradedGuide.readAll && upgradedGuide.controlAll && upgradedGuide.allowSelfAppControl && upgradedGuide.fill)
        assertFalse(upgradedGuide.allowSystemUiControl)
    }

    @Test
    fun staleSiblingDenyVsStandaloneAndNewerDenyArbitration() {
        val v2Subject =
            MobileGrantSubject("https://hermes.example", "acct-deny", "v2-dev", "default")
        val localSubject =
            MobileGrantSubject("https://hermes.example", "acct-deny", "local-dev", "default")
        val subjects = listOf(v2Subject, localSubject)

        // Sub-case A: Standalone DENY remains Inactive and untouched.
        val (storeA, coordA) = newFixture()
        storeA.upsert(
            MobileCapabilityGrant(
                grantId = "deny-solo",
                subject = localSubject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs,
            ),
        )
        val resA = reconcileScreenControlGrants(storeA, coordA, v2Subject, subjects, baseWallMs + 10L)
        assertEquals(PhoneControlGrantHealth.Inactive, resA.health)
        assertEquals(0, resA.removedStaleDenies)
        assertEquals(0, resA.revokedDuplicates)
        assertTrue(storeA.grantById(localSubject, "deny-solo")?.isActiveAt(baseWallMs + 10L) == true)
        assertNull(activeAutonomousGuideGrant(storeA, subjects, baseWallMs + 10L))

        // Sub-case B: Stale older DENY on sibling is cleared by strictly newer permitting grant.
        val (storeB, coordB) = newFixture()
        storeB.upsert(
            MobileCapabilityGrant(
                grantId = "deny-stale",
                subject = localSubject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs,
            ),
        )
        storeB.upsert(buildUnifiedPhoneControlGrant(v2Subject, nowWallMs = baseWallMs + 100L, grantId = "permit-newer"))
        // Even before reconciliation, GuideGrant cross-subject arbitration honors the strictly newer sibling grant.
        assertEquals("permit-newer", activeAutonomousGuideGrant(storeB, subjects, baseWallMs + 110L)?.first?.grantId)
        val resB = reconcileScreenControlGrants(storeB, coordB, v2Subject, subjects, baseWallMs + 110L)
        assertEquals(PhoneControlGrantHealth.FullActive, resB.health)
        assertEquals("permit-newer", resB.activeGrant?.grantId)
        assertEquals(1, resB.removedStaleDenies)
        assertEquals(0, resB.revokedDuplicates)
        assertTrue(storeB.grantById(localSubject, "deny-stale")?.isRevoked == true)
        // Second call is a pure no-op.
        val resB2 = reconcileScreenControlGrants(storeB, coordB, v2Subject, subjects, baseWallMs + 120L)
        assertEquals(PhoneControlGrantHealth.FullActive, resB2.health)
        assertEquals(0, resB2.removedStaleDenies)
        assertEquals(0, resB2.revokedDuplicates)

        // Sub-case C: Newer DENY or same-millisecond tie conservatively wins and revokes older permitting grant.
        val (storeC, coordC) = newFixture()
        storeC.upsert(buildUnifiedPhoneControlGrant(v2Subject, nowWallMs = baseWallMs + 50L, grantId = "permit-older"))
        storeC.upsert(
            MobileCapabilityGrant(
                grantId = "deny-tie",
                subject = localSubject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs + 50L,
            ),
        )
        assertNull(activeAutonomousGuideGrant(storeC, subjects, baseWallMs + 60L))
        val resC = reconcileScreenControlGrants(storeC, coordC, v2Subject, subjects, baseWallMs + 60L)
        assertEquals(PhoneControlGrantHealth.Inactive, resC.health)
        assertEquals(1, resC.revokedDuplicates)
        assertTrue(storeC.grantById(v2Subject, "permit-older")?.isRevoked == true)
        assertTrue(storeC.grantById(localSubject, "deny-tie")?.isActiveAt(baseWallMs + 60L) == true)

        // Sub-case D: Same-subject DENY always blocks permitting grant on that same subject regardless of timestamp.
        val (storeD, coordD) = newFixture()
        storeD.upsert(
            MobileCapabilityGrant(
                grantId = "deny-same-subj",
                subject = v2Subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs,
            ),
        )
        storeD.upsert(buildUnifiedPhoneControlGrant(v2Subject, nowWallMs = baseWallMs + 500L, grantId = "permit-same-subj"))
        assertNull(activeAutonomousGuideGrant(storeD, listOf(v2Subject), baseWallMs + 510L))
        val resD = reconcileScreenControlGrants(storeD, coordD, v2Subject, listOf(v2Subject), baseWallMs + 510L)
        assertEquals(PhoneControlGrantHealth.Inactive, resD.health)
        assertEquals(0, resD.removedStaleDenies)
        assertTrue(storeD.grantById(v2Subject, "deny-same-subj")?.isActiveAt(baseWallMs + 510L) == true)
    }

    @Test
    fun dualSubjectActiveGrantsConvergeToPrimaryAndSecondPassIsIdempotent() {
        val (store, coordinator) = newFixture()
        val v2Subject =
            MobileGrantSubject("https://hermes.example", "acct-dual-conv", "v2-dev", "default")
        val localSubject =
            MobileGrantSubject("https://hermes.example", "acct-dual-conv", "local-dev", "default")
        val subjects = listOf(v2Subject, localSubject)

        // Older full grant on primary V2, newer full grant on sibling local UUID.
        store.upsert(buildUnifiedPhoneControlGrant(v2Subject, nowWallMs = baseWallMs, grantId = "v2-older"))
        store.upsert(buildUnifiedPhoneControlGrant(localSubject, nowWallMs = baseWallMs + 200L, grantId = "local-newer"))

        val first =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = v2Subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 210L,
            )
        assertEquals(PhoneControlGrantHealth.FullActive, first.health)
        assertEquals(v2Subject, first.activeGrant?.subject)
        assertEquals("local-newer", first.activeGrant?.grantId)
        assertEquals(baseWallMs + 200L, first.activeGrant?.createdAtWallMs)
        assertFalse(first.tightenedLegacySystemUi)
        assertEquals(0, first.removedStaleDenies)
        assertEquals(2, first.revokedDuplicates)
        assertEquals(1, store.activeGrantsFor(v2Subject, baseWallMs + 210L).size)
        assertTrue(store.activeGrantsFor(localSubject, baseWallMs + 210L).isEmpty())

        // Second reconciliation is strictly idempotent.
        val second =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = v2Subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 220L,
            )
        assertEquals(PhoneControlGrantHealth.FullActive, second.health)
        assertEquals("local-newer", second.activeGrant?.grantId)
        assertFalse(second.tightenedLegacySystemUi)
        assertEquals(0, second.removedStaleDenies)
        assertEquals(0, second.revokedDuplicates)
    }

    @Test
    fun cleanOffStateNeverAutoEnables() {
        val (store, coordinator) = newFixture()
        val subject =
            MobileGrantSubject("https://hermes.example", "acct-clean", "local-clean", "default")
        val result =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = listOf(subject),
                nowWallMs = baseWallMs,
            )
        assertEquals(PhoneControlGrantHealth.Inactive, result.health)
        assertNull(result.activeGrant)
        assertNull(result.activeGuide)
        assertFalse(result.tightenedLegacySystemUi)
        assertEquals(0, result.removedStaleDenies)
        assertEquals(0, result.revokedDuplicates)
        assertTrue(store.activeGrantsFor(subject, baseWallMs).isEmpty())
        assertFalse(hasActivePhoneControlGrant(store, listOf(subject), baseWallMs))
        val offState =
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = true,
                returnedWithoutAccessibility = false,
                grantHealth = result.health,
            )
        assertFalse(offState.checked)
        assertEquals(R.string.parity_control_off, offState.subtitleRes)
    }

    @Test
    fun v49FullGrantWithSystemUiTrueAutoTightensIdempotentlyAndPreservesStoppedState() {
        val (store, coordinator) = newFixture()
        val v2Subject =
            MobileGrantSubject("https://hermes.example", "acct-v49", "v2-v49", "default")
        val localSubject =
            MobileGrantSubject("https://hermes.example", "acct-v49", "local-v49", "default")
        val v49Grant =
            MobileCapabilityGrant(
                grantId = "v49-grant-1",
                subject = localSubject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope =
                    MobileDataScope(
                        screenReadAll = true,
                        screenControlAll = true,
                        allowSelfAppControl = true,
                        allowSystemUiControl = true,
                        screenAllowTextInput = true,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = false,
                allowScreenLocked = false,
                createdAtWallMs = baseWallMs,
            )
        val v49Guide = requireNotNull(GuideGrant.fromMobileGrant(v49Grant, nowWallMs = baseWallMs))
        store.upsert(v49Grant)
        // Mark the old v49 grant as stopped by user before migration runs.
        markScreenControlGrantStopped("acct-v49", "default", v49Grant, v49Guide)

        var revokedBeforeUpsert = false
        val listener =
            store.addListener { changed ->
                if (changed != null && changed.matches(v2Subject)) {
                    revokedBeforeUpsert = store.grantById(localSubject, "v49-grant-1")?.isRevoked == true
                }
            }
        val tightened =
            try {
                reconcileScreenControlGrants(
                    store = store,
                    coordinator = coordinator,
                    primarySubject = v2Subject,
                    allSubjects = listOf(v2Subject, localSubject),
                    nowWallMs = baseWallMs + 50L,
                    grantIdProvider = { "v49-tightened-1" },
                    stoppedKeyCheck = { grant, guide ->
                        isScreenControlGrantStopped("acct-v49", "default", grant, guide)
                    },
                    onPreserveStopped = { _, _, newGrant, newGuide ->
                        markScreenControlGrantStopped("acct-v49", "default", newGrant, newGuide)
                        isScreenControlGrantStopped("acct-v49", "default", newGrant, newGuide)
                    },
                )
            } finally {
                listener.close()
            }
        assertTrue(revokedBeforeUpsert)
        assertTrue(tightened.tightenedLegacySystemUi)
        assertEquals(PhoneControlGrantHealth.StoppedByUser, tightened.health)
        assertEquals("v49-tightened-1", tightened.activeGrant?.grantId)
        assertEquals(v2Subject, tightened.activeGrant?.subject)
        assertEquals(baseWallMs, tightened.activeGrant?.createdAtWallMs)
        assertFalse(requireNotNull(tightened.activeGrant).dataScope.allowSystemUiControl)
        assertTrue(isFullUnifiedPhoneControlGrant(requireNotNull(tightened.activeGrant), baseWallMs + 50L))
        assertTrue(store.grantById(localSubject, "v49-grant-1")?.isRevoked == true)
        assertTrue(
            isScreenControlGrantStopped(
                "acct-v49",
                "default",
                requireNotNull(tightened.activeGrant),
                requireNotNull(tightened.activeGuide),
            ),
        )

        // Second pass is strictly idempotent and preserves StoppedByUser.
        val second =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = v2Subject,
                allSubjects = listOf(v2Subject, localSubject),
                nowWallMs = baseWallMs + 60L,
                stoppedKeyCheck = { grant, guide ->
                    isScreenControlGrantStopped("acct-v49", "default", grant, guide)
                },
                onPreserveStopped = { _, _, newGrant, newGuide ->
                    markScreenControlGrantStopped("acct-v49", "default", newGrant, newGuide)
                    isScreenControlGrantStopped("acct-v49", "default", newGrant, newGuide)
                },
            )
        assertFalse(second.tightenedLegacySystemUi)
        assertEquals(0, second.removedStaleDenies)
        assertEquals(0, second.revokedDuplicates)
        assertEquals(PhoneControlGrantHealth.StoppedByUser, second.health)
    }

    @Test
    fun stoppedByUserShowsPausedAndReenableRestoresFullActive() {
        val (store, coordinator) = newFixture()
        val subject =
            MobileGrantSubject("https://hermes.example", "acct-stop", "dev-stop", "default")
        val (grant, guide) =
            enableUnifiedPhoneControl(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = listOf(subject),
                nowWallMs = baseWallMs,
                grantId = "stop-g1",
            )
        markScreenControlGrantStopped("acct-stop", "default", grant, guide)

        val evalPaused =
            evaluateScreenControlHealth(
                store = store,
                subjects = listOf(subject),
                nowWallMs = baseWallMs + 10L,
                stoppedKeyCheck = { g, gg -> isScreenControlGrantStopped("acct-stop", "default", g, gg) },
            )
        assertEquals(PhoneControlGrantHealth.StoppedByUser, evalPaused.health)
        val pausedSwitch =
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = true,
                returnedWithoutAccessibility = false,
                grantHealth = evalPaused.health,
            )
        assertFalse(pausedSwitch.checked)
        assertEquals(R.string.parity_control_paused, pausedSwitch.subtitleRes)

        // User taps ON again -> creates fresh grant & clears paused state immediately.
        val (reopened, reopenedGuide) =
            enableUnifiedPhoneControl(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = listOf(subject),
                nowWallMs = baseWallMs + 100L,
                grantId = "stop-g2",
                onClearStopped = { g, gg ->
                    PhoneAssistService.clearStoppedAutonomousGrantFor(
                        accountIdentity = "acct-stop",
                        profile = "default",
                        grant = gg,
                        grantId = g.grantId,
                        expiresAtWallMs = g.expiresAtWallMs,
                        grantCreatedAtWallMs = g.createdAtWallMs,
                    )
                },
            )
        assertTrue(store.grantById(subject, "stop-g1")?.isRevoked == true)
        assertFalse(isScreenControlGrantStopped("acct-stop", "default", reopened, reopenedGuide))
        val evalActive =
            evaluateScreenControlHealth(
                store = store,
                subjects = listOf(subject),
                nowWallMs = baseWallMs + 110L,
                stoppedKeyCheck = { g, gg -> isScreenControlGrantStopped("acct-stop", "default", g, gg) },
            )
        assertEquals(PhoneControlGrantHealth.FullActive, evalActive.health)
        val activeSwitch =
            computePhoneControlSwitchState(
                grantActive = true,
                accessibilityEnabled = true,
                returnedWithoutAccessibility = false,
                grantHealth = evalActive.health,
            )
        assertTrue(activeSwitch.checked)
        assertEquals(R.string.parity_control_active, activeSwitch.subtitleRes)
    }

    @Test
    fun retiredPrimarySubjectDoesNotCrashOrRevokeSiblingGrants() {
        val v2Subject =
            MobileGrantSubject("https://hermes.example", "acct-retired", "v2-retired", "default")
        val localSubject =
            MobileGrantSubject("https://hermes.example", "acct-retired", "local-active", "default")
        val subjects = listOf(v2Subject, localSubject)

        // Sub-case 1: v49 grant on live sibling while primarySubject is retired.
        val (storeV49, coordV49) = newFixture()
        storeV49.upsert(
            MobileCapabilityGrant(
                grantId = "v49-sibling-live",
                subject = localSubject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope =
                    MobileDataScope(
                        screenReadAll = true,
                        screenControlAll = true,
                        allowSelfAppControl = true,
                        allowSystemUiControl = true,
                        screenAllowTextInput = true,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = false,
                allowScreenLocked = false,
                createdAtWallMs = baseWallMs,
            ),
        )
        coordV49.retireSubject(v2Subject, baseWallMs + 10L)

        assertEquals(
            PhoneControlGrantHealth.Inactive,
            evaluateScreenControlHealth(
                store = storeV49,
                subjects = subjects,
                nowWallMs = baseWallMs + 20L,
                primarySubject = v2Subject,
            ).health,
        )
        val resV49 =
            reconcileScreenControlGrants(
                store = storeV49,
                coordinator = coordV49,
                primarySubject = v2Subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 20L,
            )
        assertEquals(PhoneControlGrantHealth.Inactive, resV49.health)
        assertFalse(resV49.tightenedLegacySystemUi)
        assertEquals(0, resV49.removedStaleDenies)
        assertEquals(0, resV49.revokedDuplicates)
        assertTrue(storeV49.grantById(localSubject, "v49-sibling-live")?.isActiveAt(baseWallMs + 20L) == true)

        // Sub-case 2: full grant on live sibling while primarySubject is retired.
        val (storeFull, coordFull) = newFixture()
        storeFull.upsert(buildUnifiedPhoneControlGrant(localSubject, nowWallMs = baseWallMs, grantId = "full-sibling-live"))
        coordFull.retireSubject(v2Subject, baseWallMs + 10L)

        assertEquals(
            PhoneControlGrantHealth.Inactive,
            evaluateScreenControlHealth(
                store = storeFull,
                subjects = subjects,
                nowWallMs = baseWallMs + 20L,
                primarySubject = v2Subject,
            ).health,
        )
        val resFull =
            reconcileScreenControlGrants(
                store = storeFull,
                coordinator = coordFull,
                primarySubject = v2Subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 20L,
            )
        assertEquals(PhoneControlGrantHealth.Inactive, resFull.health)
        assertFalse(resFull.tightenedLegacySystemUi)
        assertEquals(0, resFull.removedStaleDenies)
        assertEquals(0, resFull.revokedDuplicates)
        assertTrue(storeFull.grantById(localSubject, "full-sibling-live")?.isActiveAt(baseWallMs + 20L) == true)
    }

    @Test
    fun narrowDuringTaskGrantNeverRevokesPersistentFullGrant() {
        val (store, coordinator) = newFixture()
        val subject =
            MobileGrantSubject("https://hermes.example", "acct-during-task", "dev-1", "default")
        val sibling =
            MobileGrantSubject("https://hermes.example", "acct-during-task", "dev-sibling", "default")
        val subjects = listOf(subject, sibling)

        store.upsert(buildUnifiedPhoneControlGrant(subject, nowWallMs = baseWallMs, grantId = "full-persist-1"))
        store.upsert(
            MobileCapabilityGrant(
                grantId = "deny-older-sibling",
                subject = sibling,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs - 10L,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "task-narrow-old",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope =
                    MobileDataScope(
                        screenReadAll = false,
                        screenControlAll = false,
                        screenAllowedApps = setOf("com.example.old"),
                        allowSelfAppControl = false,
                        allowSystemUiControl = false,
                        screenAllowTextInput = false,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "task-active",
                boundSessionId = "sess-active",
                createdAtWallMs = baseWallMs + 50L,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "task-narrow-new",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope =
                    MobileDataScope(
                        screenReadAll = false,
                        screenControlAll = false,
                        screenAllowedApps = setOf("com.example.notes"),
                        allowSelfAppControl = false,
                        allowSystemUiControl = false,
                        screenAllowTextInput = false,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "task-active",
                boundSessionId = "sess-active",
                createdAtWallMs = baseWallMs + 100L,
            ),
        )

        val duringTask =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 110L,
                activeTaskId = "task-active",
                activeSessionId = "sess-active",
            )
        assertEquals(PhoneControlGrantHealth.LegacyRestricted, duringTask.health)
        assertEquals("task-narrow-new", duringTask.activeGrant?.grantId)
        assertEquals(0, duringTask.removedStaleDenies)
        assertEquals(0, duringTask.revokedDuplicates)
        // Temporary DURING_TASK grant never permanently revokes sibling DENY, task-bound, or persistent grants.
        assertTrue(store.grantById(subject, "task-narrow-old")?.isActiveAt(baseWallMs + 110L) == true)
        assertTrue(store.grantById(sibling, "deny-older-sibling")?.isActiveAt(baseWallMs + 110L) == true)
        assertTrue(store.grantById(subject, "full-persist-1")?.isActiveAt(baseWallMs + 110L) == true)

        // Once the temporary task ends, the persistent full grant seamlessly resumes as FullActive.
        val afterTask =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 120L,
                activeTaskId = null,
                activeSessionId = null,
            )
        assertEquals(PhoneControlGrantHealth.FullActive, afterTask.health)
        assertEquals("full-persist-1", afterTask.activeGrant?.grantId)
        assertEquals(1, afterTask.removedStaleDenies)
        assertEquals(0, afterTask.revokedDuplicates)
        assertTrue(store.grantById(sibling, "deny-older-sibling")?.isRevoked == true)
    }

    @Test
    fun narrowTimedCustomGrantNeverRevokesSiblingDenyOrPersistentFullGrant() {
        val (store, coordinator) = newFixture()
        val subject =
            MobileGrantSubject("https://hermes.example", "acct-timed-narrow", "dev-1", "default")
        val sibling =
            MobileGrantSubject("https://hermes.example", "acct-timed-narrow", "dev-sibling", "default")
        val subjects = listOf(subject, sibling)

        store.upsert(buildUnifiedPhoneControlGrant(subject, nowWallMs = baseWallMs, grantId = "full-persist-timed"))
        store.upsert(
            MobileCapabilityGrant(
                grantId = "deny-older-timed",
                subject = sibling,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs - 10L,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "timed-narrow-old",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope =
                    MobileDataScope(
                        screenReadAll = false,
                        screenControlAll = false,
                        screenAllowedApps = setOf("com.example.old"),
                        allowSelfAppControl = false,
                        allowSystemUiControl = false,
                        screenAllowTextInput = false,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.TIMED_CUSTOM,
                createdAtWallMs = baseWallMs + 50L,
                expiresAtWallMs = baseWallMs + 60_000L,
                customDurationMs = 59_950L,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "timed-narrow-new",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope =
                    MobileDataScope(
                        screenReadAll = false,
                        screenControlAll = false,
                        screenAllowedApps = setOf("com.example.notes"),
                        allowSelfAppControl = false,
                        allowSystemUiControl = false,
                        screenAllowTextInput = false,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.TIMED_CUSTOM,
                createdAtWallMs = baseWallMs + 100L,
                expiresAtWallMs = baseWallMs + 60_000L,
                customDurationMs = 59_900L,
            ),
        )

        val duringTimed =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 110L,
            )
        assertEquals(PhoneControlGrantHealth.LegacyRestricted, duringTimed.health)
        assertEquals("timed-narrow-new", duringTimed.activeGrant?.grantId)
        assertEquals(0, duringTimed.removedStaleDenies)
        assertEquals(1, duringTimed.revokedDuplicates)
        assertTrue(store.grantById(subject, "timed-narrow-old")?.isRevoked == true)
        assertTrue(store.grantById(sibling, "deny-older-timed")?.isActiveAt(baseWallMs + 110L) == true)
        assertTrue(store.grantById(subject, "full-persist-timed")?.isActiveAt(baseWallMs + 110L) == true)

        // Once the temporary timed grant expires, the persistent full grant resumes and clears the stale deny.
        val afterExpiry =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 60_001L,
            )
        assertEquals(PhoneControlGrantHealth.FullActive, afterExpiry.health)
        assertEquals("full-persist-timed", afterExpiry.activeGrant?.grantId)
        assertEquals(1, afterExpiry.removedStaleDenies)
        assertEquals(0, afterExpiry.revokedDuplicates)
        assertTrue(store.grantById(sibling, "deny-older-timed")?.isRevoked == true)
    }

    @Test
    fun fullScopeTimedCustomIsLegacyRestrictedAndPreservesDenyAndPersistent() {
        val (store, coordinator) = newFixture()
        val subject =
            MobileGrantSubject("https://hermes.example", "acct-timed-full", "dev-1", "default")
        val sibling =
            MobileGrantSubject("https://hermes.example", "acct-timed-full", "dev-sibling", "default")
        val subjects = listOf(subject, sibling)

        store.upsert(buildUnifiedPhoneControlGrant(subject, nowWallMs = baseWallMs, grantId = "persist-full-base"))
        store.upsert(
            MobileCapabilityGrant(
                grantId = "deny-sibling-base",
                subject = sibling,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs - 10L,
            ),
        )
        val timedFull =
            MobileCapabilityGrant(
                grantId = "timed-full-1",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope =
                    MobileDataScope(
                        screenReadAll = true,
                        screenControlAll = true,
                        allowSelfAppControl = true,
                        allowSystemUiControl = false,
                        screenAllowTextInput = true,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.TIMED_CUSTOM,
                allowBackground = false,
                allowScreenLocked = false,
                createdAtWallMs = baseWallMs + 100L,
                expiresAtWallMs = baseWallMs + 60_000L,
                customDurationMs = 59_900L,
            )
        store.upsert(timedFull)

        assertFalse(isFullUnifiedPhoneControlGrant(timedFull, baseWallMs + 110L))
        val duringTimed =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 110L,
            )
        assertEquals(PhoneControlGrantHealth.LegacyRestricted, duringTimed.health)
        assertEquals("timed-full-1", duringTimed.activeGrant?.grantId)
        assertFalse(duringTimed.tightenedLegacySystemUi)
        assertEquals(0, duringTimed.removedStaleDenies)
        assertEquals(0, duringTimed.revokedDuplicates)
        assertTrue(store.grantById(sibling, "deny-sibling-base")?.isActiveAt(baseWallMs + 110L) == true)
        assertTrue(store.grantById(subject, "persist-full-base")?.isActiveAt(baseWallMs + 110L) == true)

        val afterExpiry =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 60_001L,
            )
        assertEquals(PhoneControlGrantHealth.FullActive, afterExpiry.health)
        assertEquals("persist-full-base", afterExpiry.activeGrant?.grantId)
        assertEquals(1, afterExpiry.removedStaleDenies)
        assertEquals(0, afterExpiry.revokedDuplicates)
        assertTrue(store.grantById(sibling, "deny-sibling-base")?.isRevoked == true)
    }

    @Test
    fun narrowTimedCustomGrantNeverRevokesOlderDuringTaskGrant() {
        val (store, coordinator) = newFixture()
        val subject =
            MobileGrantSubject("https://hermes.example", "acct-timed-vs-task", "dev-1", "default")
        val sibling =
            MobileGrantSubject("https://hermes.example", "acct-timed-vs-task", "dev-sibling", "default")
        val subjects = listOf(subject, sibling)

        store.upsert(
            MobileCapabilityGrant(
                grantId = "deny-before-task",
                subject = sibling,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs - 10L,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "task-active-1",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope =
                    MobileDataScope(
                        screenReadAll = false,
                        screenControlAll = false,
                        screenAllowedApps = setOf("com.example.task"),
                        allowSelfAppControl = false,
                        allowSystemUiControl = false,
                        screenAllowTextInput = false,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "task-1",
                boundSessionId = "sess-1",
                createdAtWallMs = baseWallMs + 20L,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "timed-after-task",
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope =
                    MobileDataScope(
                        screenReadAll = false,
                        screenControlAll = false,
                        screenAllowedApps = setOf("com.example.notes"),
                        allowSelfAppControl = false,
                        allowSystemUiControl = false,
                        screenAllowTextInput = false,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.TIMED_CUSTOM,
                createdAtWallMs = baseWallMs + 100L,
                expiresAtWallMs = baseWallMs + 60_000L,
                customDurationMs = 59_900L,
            ),
        )

        val result =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = subject,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 110L,
                activeTaskId = "task-1",
                activeSessionId = "sess-1",
            )
        assertEquals(PhoneControlGrantHealth.LegacyRestricted, result.health)
        assertEquals("timed-after-task", result.activeGrant?.grantId)
        assertEquals(0, result.removedStaleDenies)
        assertEquals(0, result.revokedDuplicates)
        assertTrue(store.grantById(sibling, "deny-before-task")?.isActiveAt(baseWallMs + 110L) == true)
        assertTrue(store.grantById(subject, "task-active-1")?.isActiveAt(baseWallMs + 110L) == true)
    }

    @Test
    fun retiredPrimaryBlocksHasActiveAndAutonomousGuideAndTieBreaksDeterministically() {
        val (store, coordinator) = newFixture()
        val v2Subject =
            MobileGrantSubject("https://hermes.example", "acct-guide-tie", "v2-dev", "default")
        val localSubject =
            MobileGrantSubject("https://hermes.example", "acct-guide-tie", "local-dev", "default")
        val subjects = listOf(localSubject, v2Subject)

        // Same-millisecond tie: primarySubject wins even with a lexicographically smaller grantId.
        store.upsert(buildUnifiedPhoneControlGrant(v2Subject, nowWallMs = baseWallMs, grantId = "grant-a"))
        store.upsert(buildUnifiedPhoneControlGrant(localSubject, nowWallMs = baseWallMs, grantId = "grant-z"))

        assertEquals(
            "grant-a",
            activeAutonomousGuideGrant(
                store = store,
                subjects = subjects,
                nowWallMs = baseWallMs + 10L,
                primarySubject = v2Subject,
            )?.first?.grantId,
        )
        assertEquals(
            "grant-z",
            activeAutonomousGuideGrant(
                store = store,
                subjects = subjects,
                nowWallMs = baseWallMs + 10L,
                primarySubject = null,
            )?.first?.grantId,
        )

        // Once primarySubject is retired, both helpers fail closed even while sibling holds an active grant.
        coordinator.retireSubject(v2Subject, baseWallMs + 20L)
        assertFalse(
            hasActivePhoneControlGrant(
                store = store,
                subjects = subjects,
                nowWallMs = baseWallMs + 30L,
                primarySubject = v2Subject,
            ),
        )
        assertNull(
            activeAutonomousGuideGrant(
                store = store,
                subjects = subjects,
                nowWallMs = baseWallMs + 30L,
                primarySubject = v2Subject,
            ),
        )
    }

    @Test
    fun reconcileRetiredPrimaryReturnsInactiveWithoutRevokingSiblingDenyOrLegacyGrant() {
        val (store, coordinator) = newFixture()
        val retiredPrimary =
            MobileGrantSubject("https://hermes.example", "acct-ret-legacy", "v2-retired", "default")
        val siblingLegacy =
            MobileGrantSubject("https://hermes.example", "acct-ret-legacy", "local-legacy", "default")
        val siblingDeny =
            MobileGrantSubject("https://hermes.example", "acct-ret-legacy", "local-deny", "default")
        val subjects = listOf(retiredPrimary, siblingLegacy, siblingDeny)

        store.upsert(
            MobileCapabilityGrant(
                grantId = "deny-sibling-older",
                subject = siblingDeny,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                grantId = "legacy-sibling-1",
                subject = siblingLegacy,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope =
                    MobileDataScope(
                        screenReadAll = false,
                        screenControlAll = false,
                        screenAllowedApps = setOf("com.example.notes"),
                        allowSelfAppControl = false,
                        allowSystemUiControl = false,
                        screenAllowTextInput = false,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs + 100L,
            ),
        )
        coordinator.retireSubject(retiredPrimary, baseWallMs + 50L)

        val result =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = retiredPrimary,
                allSubjects = subjects,
                nowWallMs = baseWallMs + 110L,
            )
        assertEquals(PhoneControlGrantHealth.Inactive, result.health)
        assertNull(result.activeGrant)
        assertNull(result.activeGuide)
        assertFalse(result.tightenedLegacySystemUi)
        assertEquals(0, result.removedStaleDenies)
        assertEquals(0, result.revokedDuplicates)
        assertTrue(store.grantById(siblingLegacy, "legacy-sibling-1")?.isActiveAt(baseWallMs + 110L) == true)
        assertTrue(store.grantById(siblingDeny, "deny-sibling-older")?.isActiveAt(baseWallMs + 110L) == true)
    }

    @Test
    fun stoppedAutonomousRevisionIncrementsOnMarkAndClear() {
        val r0 = PhoneAssistService.stoppedAutonomousRevision
        PhoneAssistService.markAutonomousStopKey("acct-rev\u0000key-1")
        val r1 = PhoneAssistService.stoppedAutonomousRevision
        assertEquals(r0 + 1, r1)

        // Marking the same key again is a no-op and does not bump revision.
        PhoneAssistService.markAutonomousStopKey("acct-rev\u0000key-1")
        assertEquals(r1, PhoneAssistService.stoppedAutonomousRevision)

        // Clearing an unrelated account is a no-op and does not bump revision.
        PhoneAssistService.clearStoppedAutonomousGrants("acct-other")
        assertEquals(r1, PhoneAssistService.stoppedAutonomousRevision)

        // Clearing matching account keys bumps revision once.
        PhoneAssistService.clearStoppedAutonomousGrants("acct-rev")
        val r2 = PhoneAssistService.stoppedAutonomousRevision
        assertEquals(r1 + 1, r2)

        // Clearing when already empty does not bump revision.
        PhoneAssistService.clearStoppedAutonomousGrants(null)
        assertEquals(r2, PhoneAssistService.stoppedAutonomousRevision)
    }

    @Test
    fun resolveAutonomousSyncedGrantRespectsScopeDurationAndStoppedState() {
        val subject = MobileGrantSubject("https://hermes.example", "acct-sync", "dev-sync", "default")
        val fullGrant = buildUnifiedPhoneControlGrant(subject, nowWallMs = baseWallMs, grantId = "full-1")
        val fullGuide = requireNotNull(GuideGrant.fromMobileGrant(fullGrant, nowWallMs = baseWallMs))
        val fullActive =
            ScreenControlReconcileResult(
                health = PhoneControlGrantHealth.FullActive,
                activeGrant = fullGrant,
                activeGuide = fullGuide,
                tightenedLegacySystemUi = false,
                removedStaleDenies = 0,
                revokedDuplicates = 0,
            )
        assertEquals(fullGrant to fullGuide, resolveAutonomousSyncedGrant(fullActive) { _, _ -> false })
        assertNull(resolveAutonomousSyncedGrant(fullActive.copy(health = PhoneControlGrantHealth.StoppedByUser)) { _, _ -> false })
        assertNull(resolveAutonomousSyncedGrant(fullActive.copy(health = PhoneControlGrantHealth.Inactive)) { _, _ -> false })

        val duringTask =
            fullGrant.copy(
                grantId = "task-1",
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "t-1",
            )
        val duringGuide = requireNotNull(GuideGrant.fromMobileGrant(duringTask, nowWallMs = baseWallMs))
        val legacyTask =
            fullActive.copy(
                health = PhoneControlGrantHealth.LegacyRestricted,
                activeGrant = duringTask,
                activeGuide = duringGuide,
            )
        assertEquals(duringTask to duringGuide, resolveAutonomousSyncedGrant(legacyTask) { _, _ -> false })
        assertNull(resolveAutonomousSyncedGrant(legacyTask) { _, _ -> true })

        val timed =
            fullGrant.copy(
                grantId = "timed-1",
                duration = MobileGrantDuration.TIMED_CUSTOM,
                expiresAtWallMs = baseWallMs + 60_000L,
            )
        val timedGuide = requireNotNull(GuideGrant.fromMobileGrant(timed, nowWallMs = baseWallMs))
        val legacyTimed =
            fullActive.copy(
                health = PhoneControlGrantHealth.LegacyRestricted,
                activeGrant = timed,
                activeGuide = timedGuide,
            )
        assertEquals(timed to timedGuide, resolveAutonomousSyncedGrant(legacyTimed) { _, _ -> false })

        val narrowSysUi =
            fullGrant.copy(
                grantId = "narrow-sysui",
                dataScope = fullGrant.dataScope.copy(screenControlAll = false, allowSystemUiControl = true),
            )
        val narrowSysUiGuide = requireNotNull(GuideGrant.fromMobileGrant(narrowSysUi, nowWallMs = baseWallMs))
        val legacySysUi =
            fullActive.copy(
                health = PhoneControlGrantHealth.LegacyRestricted,
                activeGrant = narrowSysUi,
                activeGuide = narrowSysUiGuide,
            )
        assertNull(resolveAutonomousSyncedGrant(legacySysUi) { _, _ -> false })
        val liveScopedState =
            computePhoneControlSwitchState(
                grantActive = false,
                accessibilityEnabled = true,
                returnedWithoutAccessibility = false,
                grantHealth = PhoneControlGrantHealth.LegacyRestricted,
                activeScopedHint = true,
            )
        assertFalse(liveScopedState.checked)
        assertEquals(R.string.parity_control_limited, liveScopedState.subtitleRes)
    }

    @Test
    fun legacyRestrictedSysUiWinnerNeverRevokesOlderValidGrant() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs + 200L }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs + 200L }
        val olderSubject = MobileGrantSubject("https://hermes.example", "acct-mig", "dev-old", "default")
        val denySubject = MobileGrantSubject("https://hermes.example", "acct-mig", "dev-deny", "default")
        val newerSubject = MobileGrantSubject("https://hermes.example", "acct-mig", "dev-new", "default")
        val olderDeny =
            MobileCapabilityGrant(
                grantId = "older-deny",
                subject = denySubject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = emptySet(),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs - 10L,
            )
        val olderValid =
            buildUnifiedPhoneControlGrant(olderSubject, nowWallMs = baseWallMs, grantId = "older-valid").copy(
                duration = MobileGrantDuration.TIMED_CUSTOM,
                expiresAtWallMs = baseWallMs + 60_000L,
                dataScope =
                    MobileDataScope(
                        screenReadAll = true,
                        screenControlAll = true,
                        allowSelfAppControl = false,
                        allowSystemUiControl = false,
                        screenAllowTextInput = true,
                    ),
            )
        val newerIneligible =
            buildUnifiedPhoneControlGrant(newerSubject, nowWallMs = baseWallMs + 50L, grantId = "newer-sysui-narrow").copy(
                dataScope =
                    MobileDataScope(
                        screenReadAll = false,
                        screenControlAll = false,
                        screenAllowedApps = setOf("com.example.notes"),
                        allowSelfAppControl = false,
                        allowSystemUiControl = true,
                        screenAllowTextInput = false,
                    ),
            )
        store.upsert(olderDeny)
        store.upsert(olderValid)
        store.upsert(newerIneligible)

        val result =
            reconcileScreenControlGrants(
                store = store,
                coordinator = coordinator,
                primarySubject = newerSubject,
                allSubjects = listOf(newerSubject, olderSubject, denySubject),
                nowWallMs = baseWallMs + 200L,
            )
        assertEquals(PhoneControlGrantHealth.LegacyRestricted, result.health)
        assertEquals(0, result.revokedDuplicates)
        assertEquals(0, result.removedStaleDenies)
        assertTrue(store.grantById(denySubject, "older-deny")?.isActiveAt(baseWallMs + 200L) == true)
        assertTrue(store.grantById(olderSubject, "older-valid")?.isActiveAt(baseWallMs + 200L) == true)
    }

    @Test
    fun aLimitedGrantNeverLooksLikeNoGrantWhenTheSystemServiceIsMissing() {
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            for (available in listOf(true, false)) {
                for (scoped in listOf(true, false)) {
                    val state =
                        computePhoneControlSwitchState(
                            false,
                            available,
                            false,
                            PhoneControlGrantHealth.LegacyRestricted,
                            activeScopedHint = scoped,
                        )
                    val expected =
                        when {
                            !available -> R.string.parity_control_need_limited
                            scoped -> R.string.parity_control_limited
                            else -> R.string.parity_control_legacy
                        }
                    assertEquals(expected, state.subtitleRes)
                    assertTrue(TestXmlResources.getString(locale, state.subtitleRes).isNotBlank())
                    assertFalse(state.checked)
                    assertFalse(state.grantActive)
                    val scope = TestXmlResources.getString(locale, R.string.parity_control_scope, "writer")
                    assertTrue(scope.contains("writer"))
                    assertFalse(scope.contains("%1"))
                }
            }
        }
    }
}
