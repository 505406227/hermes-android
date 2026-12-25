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
                subtitle = "已开启 · 可帮你点击和滑动屏幕",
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
                subtitle = "需要开启系统无障碍",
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
                subtitle = "关闭 · 不会自动操作屏幕",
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
            PhoneComputerAccess("acct-1", "default", "manual-dev", PhoneProfileAccess()) { _, _, _ ->
                JSONObject()
            }
        manualAccess.register()
        assertNotNull(PhoneComputerAccess.lookup("acct-1", "default"))

        // Tearing down the manual session clears PhoneComputerAccess.current before autonomous registers.
        manualAccess.close()
        assertNull(PhoneComputerAccess.lookup("acct-1", "default"))

        val autoAccess =
            PhoneComputerAccess("acct-1", "default", "auto-dev", PhoneProfileAccess()) { _, _, _ ->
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
        var clearedAutonomous = false
        var finishedService = false
        disableUnifiedPhoneControl(
            coordinator = coordinator,
            allSubjects = pair,
            nowWallMs = baseWallMs + 50L,
            onClearAutonomous = { clearedAutonomous = true },
            onFinishService = { finishedService = true },
        )
        assertTrue(clearedAutonomous)
        assertTrue(finishedService)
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
            )
        val folderItem = items.single()
        assertEquals(GrantPermissionActionKind.PickSharedFolder, folderItem.action)
        assertEquals("选择共享文件夹", folderItem.actionLabel)

        assertEquals(
            "Documents",
            formatSafFolderLabel("content://com.android.externalstorage.documents/tree/primary%3ADocuments"),
        )
        assertEquals(
            "my-repo",
            formatSafFolderLabel("content://com.android.externalstorage.documents/tree/primary%3AProjects%2Fmy-repo"),
        )
        assertEquals(
            "内部存储",
            formatSafFolderLabel("content://com.android.externalstorage.documents/tree/primary%3A"),
        )
    }
}
