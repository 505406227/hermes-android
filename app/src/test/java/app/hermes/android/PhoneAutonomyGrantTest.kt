package app.hermes.android

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for autonomous APK Shell (`FILES + EXECUTE`), persisted natural-language
 * screen & self-app control (`DEVICE_EXECUTION`), hard-security package exclusion, and
 * `SelfAppControlGuard` anti-self-escalation protection.
 */
class PhoneAutonomyGrantTest {
    private val baseWallMs = 1_776_000_000_000L

    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://hermes.local",
            accountIdentity = "acct-auto-1",
            deviceId = "dev-auto-1",
            botProfile = "default",
        )

    private val selfPkg = "app.hermes.android"
    private val systemUiPkgs = setOf("android", "com.android.systemui", "com.android.settings", "com.google.android.apps.nexuslauncher")

    private fun newFixture(): Pair<MobileGrantStore, MobileExecutionCoordinator> {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        return store to coordinator
    }

    @After
    fun tearDown() {
        SelfAppControlGuard.resetForTest()
        PhonePermissions.bindPolicyProvider(null)
        PhoneAssistService.clearStoppedAutonomousGrants(null)
    }

    @Test
    fun autonomousFilesExecuteGrantRunsShellWithZeroPromptsAndStopsImmediatelyOnRevocation() {
        val (store, coordinator) = newFixture()
        val engine = MobileGrantPolicyEngine(store, coordinator)
        val folderRoot = "content://tree/work-repo"
        store.upsert(
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope =
                    MobileDataScope(
                        fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                        fileRoots = setOf(folderRoot),
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        var cancelledId: String? = null
        var onCancelFired = false
        val policyContext =
            PhoneFilePolicyContext(
                subject = subject,
                policyEngine = engine,
                coordinator = coordinator,
                taskId = { "turn-1" },
                sessionId = { "sess-1" },
                nowWallMs = { baseWallMs },
                onCancelActive = { cancelledId = it },
                store = store,
            )

        val decision =
            evaluatePhoneFileAccess(
                folderRoot = folderRoot,
                folderEditable = false,
                access = requireNotNull(PhoneFileRequest.parse("terminal", "git status", "git status", false)),
                policyContext = policyContext,
                requestId = "req-shell-1",
                onCancel = { onCancelFired = true },
            )
        assertTrue(decision is PhoneFileAccessDecision.AllowAutonomous)
        val allowed = decision as PhoneFileAccessDecision.AllowAutonomous
        assertTrue(coordinator.isHandleValid(allowed.handle, baseWallMs))

        // Revoking via coordinator immediately cancels the active shell handle and blocks subsequent shell runs.
        coordinator.revokeCapability(subject, MobileCapability.FILES, baseWallMs + 10L)
        assertFalse(coordinator.isHandleValid(allowed.handle, baseWallMs + 10L))
        assertTrue(onCancelFired)
        assertEquals("req-shell-1", cancelledId)

        val afterRevoke =
            evaluatePhoneFileAccess(
                folderRoot = folderRoot,
                folderEditable = false,
                access = requireNotNull(PhoneFileRequest.parse("terminal", "ls", "ls", false)),
                policyContext = policyContext,
                requestId = "req-shell-2",
            )
        assertFalse(afterRevoke is PhoneFileAccessDecision.AllowAutonomous)
    }

    @Test
    fun sessionBoundFilesGrantAuthorizesSameSessionShellAndRejectsOtherSessions() {
        val (store, coordinator) = newFixture()
        val engine = MobileGrantPolicyEngine(store, coordinator)
        val folderRoot = "content://tree/apk-shell"
        store.upsert(
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope =
                    MobileDataScope(
                        fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                        fileRoots = setOf(folderRoot),
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "$SESSION_BOUND_TASK_PREFIX" + "sess-alpha",
                boundSessionId = "sess-alpha",
                createdAtWallMs = baseWallMs,
            ),
        )
        var currentSession = "sess-alpha"
        val policyContext =
            PhoneFilePolicyContext(
                subject = subject,
                policyEngine = engine,
                coordinator = coordinator,
                sessionId = { currentSession },
                nowWallMs = { baseWallMs },
                store = store,
            )

        val sameSessionDecision =
            evaluatePhoneFileAccess(
                folderRoot = folderRoot,
                folderEditable = true,
                access = requireNotNull(PhoneFileRequest.parse("terminal", "pwd", "pwd", true)),
                policyContext = policyContext,
                requestId = "req-sess-ok",
            )
        assertTrue(sameSessionDecision is PhoneFileAccessDecision.AllowAutonomous)

        currentSession = "sess-beta"
        val otherSessionDecision =
            evaluatePhoneFileAccess(
                folderRoot = folderRoot,
                folderEditable = true,
                access = requireNotNull(PhoneFileRequest.parse("terminal", "pwd", "pwd", true)),
                policyContext = policyContext,
                requestId = "req-sess-other",
            )
        assertTrue(otherSessionDecision is PhoneFileAccessDecision.PromptUser)
    }

    @Test
    fun screenControlDataScopeRoundTripsJsonAndSanitizerStripsHardSecurityPackages() {
        val original =
            MobileDataScope(
                screenReadAll = false,
                screenControlAll = false,
                screenAllowedApps =
                    setOf(
                        "com.example.notes",
                        "com.android.permissioncontroller",
                        "com.google.android.packageinstaller",
                    ),
                allowSelfAppControl = true,
                allowSystemUiControl = true,
                screenAllowTextInput = true,
            )
        val restored = MobileDataScope.fromJson(original.toJson())
        assertEquals(original, restored)

        // Legacy JSON without new screen fields deserializes safely with false/empty defaults.
        val legacy = MobileDataScope.fromJson(org.json.JSONObject("""{"all_calendars":true}"""))
        assertFalse(legacy.screenReadAll)
        assertFalse(legacy.screenControlAll)
        assertTrue(legacy.screenAllowedApps.isEmpty())
        assertFalse(legacy.allowSelfAppControl)
        assertFalse(legacy.allowSystemUiControl)

        val sanitized =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subject,
                    capability = MobileCapability.DEVICE_EXECUTION,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                    dataScope = original,
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    allowBackground = true,
                    allowScreenLocked = true,
                    nowWallMs = baseWallMs,
                ),
            )
        assertEquals(setOf("com.example.notes"), sanitized.dataScope.screenAllowedApps)
        assertTrue(sanitized.dataScope.allowSelfAppControl)
        assertTrue(sanitized.dataScope.allowSystemUiControl)
        assertFalse(sanitized.allowBackground)
        assertFalse(sanitized.allowScreenLocked)
    }

    @Test
    fun persistedScreenControlGrantMapsToAutonomousGuideAndEnforcesSelfAppGuardAndHardSecurityFloor() {
        val (store, _) = newFixture()
        store.upsert(
            MobileCapabilityGrant(
                subject = subject,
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
                createdAtWallMs = baseWallMs,
            ),
        )

        val resolved = activeAutonomousGuideGrant(store, subject, baseWallMs)
        assertNotNull(resolved)
        val guide = requireNotNull(resolved).second
        assertTrue(guide.readAll)
        assertTrue(guide.controlAll)
        assertTrue(guide.allowSelfApp)
        assertTrue(guide.allowSelfAppControl)
        assertTrue(guide.allowSystemUi)
        assertTrue(guide.allowSystemUiControl)

        // 1. Self-app (Hermes Android) is readable & controllable outside protected grant screens.
        val selfNormal =
            evaluateScreenPackageAccess(
                pkg = selfPkg,
                grant = guide,
                selfPackage = selfPkg,
                systemUiPackages = systemUiPkgs,
                selfAppProtectedScreenActive = false,
            )
        assertTrue(selfNormal.canRead)
        assertTrue(selfNormal.canControl)

        // 2. SelfAppControlGuard blocks ALL self-app reads/clicks while grant editor is active!
        SelfAppControlGuard.enter().use {
            assertTrue(SelfAppControlGuard.isProtected)
            val selfProtected =
                evaluateScreenPackageAccess(
                    pkg = selfPkg,
                    grant = guide,
                    selfPackage = selfPkg,
                    systemUiPackages = systemUiPkgs,
                )
            assertFalse(selfProtected.canRead)
            assertFalse(selfProtected.canControl)
            assertEquals("self_app_protected_screen", selfProtected.blockedReason)
        }
        assertFalse(SelfAppControlGuard.isProtected)

        // 3. System Settings & System UI are ALWAYS hard-blocked even when allowSystemUi == true!
        for (blockedOsPkg in listOf("android", "com.android.settings", "com.android.systemui", "com.android.vpndialogs")) {
            val osAccess =
                evaluateScreenPackageAccess(
                    pkg = blockedOsPkg,
                    grant = guide,
                    selfPackage = selfPkg,
                    systemUiPackages = systemUiPkgs,
                )
            assertFalse("Expected $blockedOsPkg read blocked", osAccess.canRead)
            assertFalse("Expected $blockedOsPkg control blocked", osAccess.canControl)
            assertEquals("hard_security_package", osAccess.blockedReason)
        }
        // Ordinary home launcher stays allowed when allowSystemUi == true.
        val launcherAccess =
            evaluateScreenPackageAccess(
                pkg = "com.google.android.apps.nexuslauncher",
                grant = guide,
                selfPackage = selfPkg,
                systemUiPackages = systemUiPkgs,
            )
        assertTrue(launcherAccess.canRead)
        assertTrue(launcherAccess.canControl)

        // 4. Hard-security packages are ALWAYS blocked even with readAll + controlAll + allowSelfApp + allowSystemUi!
        for (hardPkg in phoneAssistHardSecurityPackages()) {
            val hardDecision =
                evaluateScreenPackageAccess(
                    pkg = hardPkg,
                    grant = guide,
                    selfPackage = selfPkg,
                    systemUiPackages = systemUiPkgs,
                    selfAppProtectedScreenActive = false,
                )
            assertFalse("Expected $hardPkg read blocked", hardDecision.canRead)
            assertFalse("Expected $hardPkg control blocked", hardDecision.canControl)
            assertEquals("hard_security_package", hardDecision.blockedReason)
        }

        // 5. Revocation immediately clears activeAutonomousGuideGrant.
        store.revokeCapability(subject, MobileCapability.DEVICE_EXECUTION, baseWallMs + 50L)
        assertNull(activeAutonomousGuideGrant(store, subject, baseWallMs + 50L))
    }

    @Test
    fun alwaysAskScreenGrantDoesNotAutoRegisterAutonomousGuide() {
        val (store, _) = newFixture()
        store.upsert(
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope = MobileDataScope(screenReadAll = true, screenControlAll = true, allowSelfAppControl = true),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        assertNull(activeAutonomousGuideGrant(store, subject, baseWallMs))
    }

    @Test
    fun deviceExecutionRejectsOnceDurationEnforcesDuringTaskScopeAndRequiresReadOperation() {
        // #2: buildSanitizedEditorGrant & GuideGrant.fromMobileGrant reject ONCE for DEVICE_EXECUTION.
        assertNull(
            buildSanitizedEditorGrant(
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                duration = MobileGrantDuration.ONCE,
                selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope = MobileDataScope(screenReadAll = true, screenControlAll = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                nowWallMs = baseWallMs,
            ),
        )
        val legacyOnce =
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope = MobileDataScope(screenReadAll = true, screenControlAll = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.ONCE,
                createdAtWallMs = baseWallMs,
            )
        assertNull(GuideGrant.fromMobileGrant(legacyOnce, nowWallMs = baseWallMs))

        // #2: DURING_TASK strictly matches active (taskId, sessionId).
        val (store, _) = newFixture()
        store.upsert(
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                dataScope = MobileDataScope(screenReadAll = true, screenControlAll = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "task-42",
                boundSessionId = "sess-42",
                createdAtWallMs = baseWallMs,
            ),
        )
        assertNull(activeAutonomousGuideGrant(store, subject, baseWallMs, activeTaskId = null, activeSessionId = null))
        assertNull(activeAutonomousGuideGrant(store, subject, baseWallMs, activeTaskId = "task-99", activeSessionId = "sess-42"))
        assertNotNull(activeAutonomousGuideGrant(store, subject, baseWallMs, activeTaskId = "task-42", activeSessionId = "sess-42"))

        // #5a: EXECUTE without READ cannot create a GuideGrant.
        val executeOnly =
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.DEVICE_EXECUTION,
                allowedOperations = setOf(MobileOperationType.EXECUTE),
                dataScope = MobileDataScope(screenReadAll = true, screenControlAll = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            )
        assertNull(GuideGrant.fromMobileGrant(executeOnly, nowWallMs = baseWallMs))

        // #5c: DEVICE_EXECUTION does not expose an unused background toggle.
        assertFalse(backgroundPolicyFor(MobileCapability.DEVICE_EXECUTION).supportsBackground)
    }

    @Test
    fun readAllControlAllNeverBypassesExplicitSelfAppOrSystemUiControlFlags() {
        val readOnlySelfAndSystem =
            GuideGrant(
                readAll = true,
                controlAll = true,
                allowSelfApp = true,
                allowSystemUi = true,
                allowSelfAppControl = false,
                allowSystemUiControl = false,
            )
        val selfDecision =
            evaluateScreenPackageAccess(
                pkg = selfPkg,
                grant = readOnlySelfAndSystem,
                selfPackage = selfPkg,
                systemUiPackages = systemUiPkgs,
                selfAppProtectedScreenActive = false,
            )
        assertTrue(selfDecision.canRead)
        assertFalse(selfDecision.canControl)

        // Launcher respects read-only allowSystemUi=true / allowSystemUiControl=false.
        val launcherDecision =
            evaluateScreenPackageAccess(
                pkg = "com.google.android.apps.nexuslauncher",
                grant = readOnlySelfAndSystem,
                selfPackage = selfPkg,
                systemUiPackages = systemUiPkgs,
                selfAppProtectedScreenActive = false,
            )
        assertTrue(launcherDecision.canRead)
        assertFalse(launcherDecision.canControl)

        // Android Settings is always hard-blocked for both read and control.
        val sysDecision =
            evaluateScreenPackageAccess(
                pkg = "com.android.settings",
                grant = readOnlySelfAndSystem,
                selfPackage = selfPkg,
                systemUiPackages = systemUiPkgs,
                selfAppProtectedScreenActive = false,
            )
        assertFalse(sysDecision.canRead)
        assertFalse(sysDecision.canControl)
        assertEquals("hard_security_package", sysDecision.blockedReason)
    }

    @Test
    fun stoppedAutonomousKeysSurviveBotSwitchAndReconnectAndClearPerAccountOnSignOut() {
        val guide = GuideGrant(readAll = true, controlAll = true, allowSelfApp = true, allowSelfAppControl = true)
        val keyA =
            autonomousGuideStopKey(
                accountIdentity = "acct-A",
                profile = "bot-1",
                grant = guide,
                grantId = "g-1",
                expiresAtWallMs = null,
                grantCreatedAtWallMs = baseWallMs,
            )
        val keyB =
            autonomousGuideStopKey(
                accountIdentity = "acct-B",
                profile = "bot-1",
                grant = guide,
                grantId = "g-2",
                expiresAtWallMs = null,
                grantCreatedAtWallMs = baseWallMs,
            )
        PhoneAssistService.markAutonomousStopKey(keyA)
        PhoneAssistService.markAutonomousStopKey(keyB)

        // Switching bots / clearing active autonomous desire must NOT wipe user-stopped keys.
        PhoneAssistService.clearAutonomousGuideGrant()
        assertTrue(PhoneAssistService.isAutonomousStopKeyRecorded(keyA))
        assertTrue(PhoneAssistService.isAutonomousStopKeyRecorded(keyB))

        // Re-granting with a new grantId or createdAt produces a distinct key so explicit re-enable works.
        val keyAEdited =
            autonomousGuideStopKey(
                accountIdentity = "acct-A",
                profile = "bot-1",
                grant = guide,
                grantId = "g-1",
                expiresAtWallMs = null,
                grantCreatedAtWallMs = baseWallMs + 5000L,
            )
        assertFalse(PhoneAssistService.isAutonomousStopKeyRecorded(keyAEdited))

        // Signing out acct-A clears only acct-A's stopped keys, preserving acct-B.
        PhoneAssistService.clearStoppedAutonomousGrants("acct-A")
        assertFalse(PhoneAssistService.isAutonomousStopKeyRecorded(keyA))
        assertTrue(PhoneAssistService.isAutonomousStopKeyRecorded(keyB))
    }

    @Test
    fun approvedOperationsScopePromptPersistenceStrictlyAndHandOverBlocksSensitiveLabels() {
        // #3b: read_file never grants EXECUTE/UPDATE/DELETE; terminal grants EXECUTE only.
        assertEquals(setOf(MobileOperationType.READ), approvedOperationsForAccess("read_file", folderEditable = true))
        assertEquals(setOf(MobileOperationType.READ), approvedOperationsForAccess("search_files", folderEditable = true))
        assertEquals(setOf(MobileOperationType.EXECUTE), approvedOperationsForAccess("terminal", folderEditable = true))
        assertEquals(
            setOf(MobileOperationType.CREATE),
            approvedOperationsForAccess("write_file", folderEditable = true, targetExists = false),
        )
        assertEquals(
            setOf(MobileOperationType.UPDATE),
            approvedOperationsForAccess("write_file", folderEditable = true, targetExists = true),
        )
        assertEquals(
            emptySet<MobileOperationType>(),
            approvedOperationsForAccess("write_file", folderEditable = true, targetExists = null),
        )
        assertEquals(
            setOf(MobileOperationType.UPDATE),
            approvedOperationsForAccess("patch", folderEditable = true),
        )

        // #1: handOver regex blocks truly irreversible actions (pairing, payment, delete, install, bind, withdraw, grant, reset)
        // while allowing everyday reversible actions (skip, enable, save, share, confirm).
        for (blocked in listOf("立即配对本机手机", "确认支付", "删除会话", "安装应用", "绑定设备", "提现到银行卡", "授权访问", "允许安装", "重置设置")) {
            assertFalse("Expected $blocked blocked by mayClickGuideLabel", mayClickGuideLabel(blocked))
        }
        for (allowed in listOf("启用服务", "跳过", "保存", "分享", "确认", "发送", "下一步", "完成")) {
            assertTrue("Expected $allowed allowed by mayClickGuideLabel", mayClickGuideLabel(allowed))
        }

        // Multiple OEM Settings packages resolved via settings intents are always hard-blocked.
        val oemSettings = "com.oem.customsettings"
        val oemSecurity = "com.oem.securitysettings"
        val fullGrant =
            GuideGrant(
                readAll = true,
                controlAll = true,
                fill = true,
                allowSelfApp = true,
                allowSelfAppControl = true,
                allowSystemUi = true,
                allowSystemUiControl = true,
            )
        for (blockedPkg in listOf(oemSettings, oemSecurity)) {
            val oemDecision =
                evaluateScreenPackageAccess(
                    pkg = blockedPkg,
                    grant = fullGrant,
                    selfPackage = selfPkg,
                    systemUiPackages = systemUiPkgs + oemSettings + oemSecurity,
                    imePackage = "com.example.ime",
                    selfAppProtectedScreenActive = false,
                    settingsPackages = setOf(oemSettings, oemSecurity),
                )
            assertFalse("Expected $blockedPkg read blocked", oemDecision.canRead)
            assertFalse("Expected $blockedPkg control blocked", oemDecision.canControl)
            assertEquals("hard_security_package", oemDecision.blockedReason)
        }
    }
}
