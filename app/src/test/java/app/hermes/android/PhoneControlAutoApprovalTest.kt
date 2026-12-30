package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneControlAutoApprovalTest {
    private val baseWallMs = 1_750_000_000_000L

    private val defaultSubject =
        MobileGrantSubject(
            serverOrigin = "https://example.test",
            accountIdentity = "acct-1",
            deviceId = "dev-1",
            botProfile = "default",
        )

    private fun openCuaTool(
        callId: String = "call-1",
        status: String = "started",
        device: ToolDevice? = ToolDevice.User,
    ): Part.Tool =
        Part.Tool(
            callId = callId,
            name = "computer_use",
            status = status,
            preview = "",
            result = "",
            durationMs = 0L,
            failed = false,
            device = device,
        )

    private fun cuaApproval(
        action: String,
        command: String = "computer_use: $action(target=\"btn\")",
        description: String = "Allow computer_use to perform `$action`?",
        choices: List<String> = listOf("once", "deny"),
        resolved: String? = null,
        edit: ApprovalEditPreview? = null,
        editUnavailable: Boolean = false,
        expiresAt: Long? = baseWallMs + 60_000L,
        kind: String? = null,
        path: String? = null,
        host: String? = null,
        toolName: String? = "computer_use",
        runsOn: String? = null,
        boundary: ApprovalBoundary? = null,
        effect: ApprovalEffect? = null,
        jobs: List<ApprovalJobInfo> = emptyList(),
        jobsUnavailable: Boolean = false,
    ): Part.Approval =
        Part.Approval(
            requestId = "req-$action",
            command = command,
            description = description,
            choices = choices,
            resolved = resolved,
            edit = edit,
            editUnavailable = editUnavailable,
            expiresAt = expiresAt,
            kind = kind,
            path = path,
            host = host,
            toolName = toolName,
            runsOn = runsOn,
            boundary = boundary,
            effect = effect,
            jobs = jobs,
            jobsUnavailable = jobsUnavailable,
        )

    private fun eval(
        approval: Part.Approval,
        turnParts: List<Part> = listOf(openCuaTool()),
        activeGuideAccountIdentity: String? = "acct-1",
        activeGuideProfile: String? = "default",
        turnAccountIdentity: String? = "acct-1",
        turnProfile: String? = "default",
        guideActiveAndUnpaused: Boolean = true,
        guideGrant: GuideGrant? = GuideGrant(readAll = true, controlAll = true, fill = true),
        mobileGrantAutoInScope: Boolean = true,
        phoneUnlocked: Boolean = true,
        selfAppProtectedScreenActive: Boolean = false,
        nowWallMs: Long = baseWallMs,
    ): Boolean =
        evaluatePhoneControlAutoApproval(
            approval = approval,
            turnParts = turnParts,
            activeGuideAccountIdentity = activeGuideAccountIdentity,
            activeGuideProfile = activeGuideProfile,
            turnAccountIdentity = turnAccountIdentity,
            turnProfile = turnProfile,
            guideActiveAndUnpaused = guideActiveAndUnpaused,
            guideGrant = guideGrant,
            mobileGrantAutoInScope = mobileGrantAutoInScope,
            phoneUnlocked = phoneUnlocked,
            selfAppProtectedScreenActive = selfAppProtectedScreenActive,
            nowWallMs = nowWallMs,
        )

    private fun grantStore(): Pair<MobileGrantStore, MobileExecutionCoordinator> {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        return store to MobileExecutionCoordinator(store)
    }

    private fun phoneControlGrant(
        subject: MobileGrantSubject = defaultSubject,
        grantId: String = "g-1",
        allowedOperations: Set<MobileOperationType> = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
        confirmationMode: MobileConfirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
        overrides: Map<MobileOperationType, MobileConfirmationMode> = emptyMap(),
        duration: MobileGrantDuration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        createdAtWallMs: Long = baseWallMs,
        expiresAtWallMs: Long? = null,
        boundTaskId: String? = null,
        boundSessionId: String? = null,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            grantId = grantId,
            subject = subject,
            capability = MobileCapability.DEVICE_EXECUTION,
            allowedOperations = allowedOperations,
            dataScope =
                MobileDataScope(
                    screenReadAll = true,
                    screenControlAll = duration != MobileGrantDuration.DENY,
                    screenAllowTextInput = true,
                ),
            confirmationMode = confirmationMode,
            operationConfirmationOverrides = overrides,
            duration = duration,
            createdAtWallMs = createdAtWallMs,
            expiresAtWallMs = expiresAtWallMs,
            boundTaskId = boundTaskId,
            boundSessionId = boundSessionId,
        )

    @Test
    fun allowsInScopePointerAndAppActionsWithUserDeviceProof() {
        for (action in listOf("focus_app", "click", "scroll", "drag")) {
            assertTrue("Expected $action to auto-approve", eval(cuaApproval(action)))
        }
        assertTrue(eval(cuaApproval("click", toolName = null)))
        assertTrue(
            eval(
                cuaApproval("click"),
                guideGrant = GuideGrant(apps = setOf("com.android.chrome"), controls = setOf("com.android.chrome"), fill = false),
            ),
        )
    }

    @Test
    fun textInputActionsRequireGuideGrantFill() {
        val noFill = GuideGrant(readAll = true, controlAll = true, fill = false)
        val withFill = GuideGrant(readAll = true, controlAll = true, fill = true)
        for (action in listOf("type", "set_value", "key")) {
            assertTrue("Expected $action with fill=true to auto-approve", eval(cuaApproval(action), guideGrant = withFill))
            assertFalse("Expected $action with fill=false to require manual approval", eval(cuaApproval(action), guideGrant = noFill))
        }
    }

    @Test
    fun failsClosedForRemoteMixedOrNonComputerUseCalls() {
        assertFalse(eval(cuaApproval("click"), turnParts = listOf(openCuaTool(device = null))))
        assertFalse(eval(cuaApproval("click"), turnParts = listOf(openCuaTool(device = ToolDevice.Phone))))
        assertFalse(
            eval(
                cuaApproval("click"),
                turnParts = listOf(openCuaTool("c1", device = ToolDevice.User), openCuaTool("c2", device = null)),
            ),
        )
        assertFalse(eval(cuaApproval("click"), turnParts = listOf(openCuaTool(status = "completed", device = ToolDevice.User))))
        assertFalse(eval(cuaApproval("click"), turnParts = emptyList()))
        assertFalse(eval(cuaApproval("click", runsOn = "host")))
        assertFalse(
            eval(
                cuaApproval(
                    "click",
                    edit = ApprovalEditPreview(path = "a.kt", paths = listOf("a.kt"), oldText = "x", newText = "y", isPatch = false),
                ),
            ),
        )
        assertFalse(eval(cuaApproval("click", editUnavailable = true)))
        assertFalse(eval(cuaApproval("click", kind = "access", path = "/tmp/x")))
        assertFalse(eval(cuaApproval("click", kind = "network", host = "example.com")))
        assertFalse(eval(cuaApproval("click", jobs = listOf(ApprovalJobInfo(index = 1, name = "job")))))
        assertFalse(eval(cuaApproval("click", jobsUnavailable = true)))
        assertFalse(
            eval(
                cuaApproval(
                    "click",
                    boundary =
                        ApprovalBoundary(
                            host = "tool_host",
                            availability = "verified",
                            mounts = ApprovalBoundaryMounts("host", "verified"),
                            network = ApprovalBoundaryNetwork("off", "verified"),
                        ),
                ),
            ),
        )
        assertFalse(eval(cuaApproval("click", effect = ApprovalEffect(action = "send", recipients = listOf("a@b.c")))))
        assertFalse(eval(cuaApproval("program")))
        assertFalse(eval(cuaApproval("host_call")))
        assertFalse(eval(cuaApproval("unknown_action")))
        assertFalse(eval(cuaApproval("click", toolName = "terminal")))
        assertFalse(eval(cuaApproval("click", command = "terminal: ls")))
        assertFalse(eval(cuaApproval("click", description = "Allow computer_use to perform `click`?\n")))
    }

    @Test
    fun failsClosedOnPausedLockedProtectedMismatchOrPromptState() {
        assertFalse(eval(cuaApproval("click"), guideActiveAndUnpaused = false))
        assertFalse(eval(cuaApproval("click"), phoneUnlocked = false))
        assertFalse(eval(cuaApproval("click"), selfAppProtectedScreenActive = true))
        assertFalse(eval(cuaApproval("click"), mobileGrantAutoInScope = false))
        assertFalse(eval(cuaApproval("click"), activeGuideProfile = "other"))
        assertFalse(eval(cuaApproval("click"), turnProfile = ""))
        assertFalse(eval(cuaApproval("click"), activeGuideAccountIdentity = "acct-2"))
        assertFalse(eval(cuaApproval("click"), turnAccountIdentity = null))
        assertFalse(eval(cuaApproval("click"), guideGrant = null))
        assertFalse(eval(cuaApproval("click"), guideGrant = GuideGrant(readAll = true, controlAll = false, controls = emptySet())))
        assertFalse(eval(cuaApproval("click", expiresAt = baseWallMs - 1L)))
        assertFalse(eval(cuaApproval("click", resolved = "once")))
        assertFalse(eval(cuaApproval("click", choices = listOf("deny"))))
    }

    @Test
    fun checksActiveAutoInScopePhoneControlGrantStoreRules() {
        val (store, coordinator) = grantStore()
        assertFalse(hasActiveAutoInScopePhoneControlGrant(store, listOf(defaultSubject), baseWallMs))

        coordinator.updateGrant(phoneControlGrant(), baseWallMs)
        assertTrue(hasActiveAutoInScopePhoneControlGrant(store, listOf(defaultSubject), baseWallMs))

        // ALWAYS_ASK never qualifies.
        coordinator.revokeCapability(defaultSubject, MobileCapability.DEVICE_EXECUTION, baseWallMs)
        coordinator.updateGrant(phoneControlGrant(grantId = "g-ask", confirmationMode = MobileConfirmationMode.ALWAYS_ASK), baseWallMs)
        assertFalse(hasActiveAutoInScopePhoneControlGrant(store, listOf(defaultSubject), baseWallMs))

        // EXECUTE override set to ALWAYS_ASK never qualifies.
        coordinator.revokeCapability(defaultSubject, MobileCapability.DEVICE_EXECUTION, baseWallMs)
        coordinator.updateGrant(
            phoneControlGrant(
                grantId = "g-override",
                overrides = mapOf(MobileOperationType.EXECUTE to MobileConfirmationMode.ALWAYS_ASK),
            ),
            baseWallMs,
        )
        assertFalse(hasActiveAutoInScopePhoneControlGrant(store, listOf(defaultSubject), baseWallMs))

        // READ-only without EXECUTE never qualifies.
        coordinator.revokeCapability(defaultSubject, MobileCapability.DEVICE_EXECUTION, baseWallMs)
        coordinator.updateGrant(phoneControlGrant(grantId = "g-read", allowedOperations = setOf(MobileOperationType.READ)), baseWallMs)
        assertFalse(hasActiveAutoInScopePhoneControlGrant(store, listOf(defaultSubject), baseWallMs))

        // Expired timed grant never qualifies.
        coordinator.revokeCapability(defaultSubject, MobileCapability.DEVICE_EXECUTION, baseWallMs)
        coordinator.updateGrant(
            phoneControlGrant(
                grantId = "g-timed",
                duration = MobileGrantDuration.TIMED_CUSTOM,
                createdAtWallMs = baseWallMs,
                expiresAtWallMs = baseWallMs + 10_000L,
            ),
            baseWallMs,
        )
        assertTrue(hasActiveAutoInScopePhoneControlGrant(store, listOf(defaultSubject), baseWallMs + 9_999L))
        assertFalse(hasActiveAutoInScopePhoneControlGrant(store, listOf(defaultSubject), baseWallMs + 10_000L))

        // Newer DENY overrides an older AUTO_IN_SCOPE sibling grant.
        val sibling = defaultSubject.copy(deviceId = "dev-2")
        coordinator.updateGrant(phoneControlGrant(subject = defaultSubject, grantId = "g-allow", createdAtWallMs = baseWallMs), baseWallMs)
        coordinator.updateGrant(
            phoneControlGrant(
                subject = sibling,
                grantId = "g-deny",
                duration = MobileGrantDuration.DENY,
                createdAtWallMs = baseWallMs + 1L,
            ),
            baseWallMs + 1L,
        )
        assertFalse(hasActiveAutoInScopePhoneControlGrant(store, listOf(defaultSubject, sibling), baseWallMs + 2L))

        // DURING_TASK matches only when bound task/session matches.
        val taskStorePair = grantStore()
        taskStorePair.second.updateGrant(
            phoneControlGrant(
                grantId = "g-task",
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "task-42",
                boundSessionId = "sess-7",
            ),
            baseWallMs,
        )
        assertFalse(hasActiveAutoInScopePhoneControlGrant(taskStorePair.first, listOf(defaultSubject), baseWallMs))
        assertTrue(
            hasActiveAutoInScopePhoneControlGrant(
                taskStorePair.first,
                listOf(defaultSubject),
                baseWallMs,
                activeTaskId = "task-42",
                activeSessionId = "sess-7",
            ),
        )
    }

    @Test
    fun failsClosedWhenAnySiblingSubjectGrantRecordIsUnreadable() {
        val storage = InMemoryMobileGrantStorage()
        val initialStore = MobileGrantStore(storage) { baseWallMs }
        MobileExecutionCoordinator(initialStore).updateGrant(phoneControlGrant(grantId = "g-healthy"), baseWallMs)
        val unreadableSibling = defaultSubject.copy(deviceId = "dev-corrupt")
        val corruptRaw = JSONObject().put("schema_version", 2).put("grants", "corrupted").toString()
        storage.write(unreadableSibling.storageKey(), corruptRaw)

        val reopened = MobileGrantStore(storage) { baseWallMs }
        assertTrue(reopened.isUnreadable(unreadableSibling))
        assertTrue(hasActiveAutoInScopePhoneControlGrant(reopened, listOf(defaultSubject), baseWallMs))
        assertFalse(hasActiveAutoInScopePhoneControlGrant(reopened, listOf(defaultSubject, unreadableSibling), baseWallMs))
    }

    @Test
    fun inAppPromptGuardHandlesNestingDoubleCloseAndReset() {
        val guard = InAppPromptGuard()
        var entered = 0
        var exited = 0

        assertFalse(guard.isActive)
        assertEquals(0, guard.currentDepth)

        val outer = guard.enter(onEntered = { entered++ }, onExited = { exited++ })
        assertTrue(guard.isActive)
        assertEquals(1, guard.currentDepth)
        assertEquals(1, entered)
        assertEquals(0, exited)

        val inner = guard.enter(onEntered = { entered++ }, onExited = { exited++ })
        assertTrue(guard.isActive)
        assertEquals(2, guard.currentDepth)
        assertEquals(1, entered)
        assertEquals(0, exited)

        inner.close()
        assertTrue(guard.isActive)
        assertEquals(1, guard.currentDepth)
        assertEquals(0, exited)

        inner.close()
        assertTrue(guard.isActive)
        assertEquals(1, guard.currentDepth)
        assertEquals(0, exited)

        outer.close()
        assertFalse(guard.isActive)
        assertEquals(0, guard.currentDepth)
        assertEquals(1, exited)

        outer.close()
        assertFalse(guard.isActive)
        assertEquals(0, guard.currentDepth)
        assertEquals(1, exited)

        val afterReset = guard.enter()
        guard.resetForTest()
        assertFalse(guard.isActive)
        afterReset.close()
        assertEquals(0, guard.currentDepth)
    }

    @Test
    fun pauseBannerAndReasonsAreLocalizedWithoutHanInEnOrAr() {
        val keys =
            listOf(
                AppStringKey.PHONE_CONTROL_PAUSED_BANNER,
                AppStringKey.PHONE_CONTROL_RESUME,
                AppStringKey.PHONE_CONTROL_STOP,
                AppStringKey.PHONE_CONTROL_PAUSE_REASON_MANUAL,
                AppStringKey.PHONE_CONTROL_PAUSE_REASON_USER_TOUCH,
                AppStringKey.PHONE_CONTROL_PAUSE_REASON_USER_INTERACTION,
                AppStringKey.PHONE_CONTROL_PAUSE_REASON_GESTURE_CANCELLED,
            )
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            for (reason in GuidePauseReason.entries) {
                val reasonLabel = reason.localizedLabel(locale)
                val banner = AppStrings.resolve(locale, AppStringKey.PHONE_CONTROL_PAUSED_BANNER, reasonLabel)
                assertTrue(reasonLabel.isNotBlank())
                assertTrue(reasonLabel in banner)
                assertFalse(banner.contains('%'))
                if (locale != HermesLocale.ZH_CN) {
                    assertFalse(
                        "$locale $reason reason contains Han: $reasonLabel",
                        reasonLabel.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                    )
                    assertFalse(
                        "$locale $reason banner contains Han: $banner",
                        banner.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                    )
                }
            }
            for (key in keys) {
                val value = AppStrings.resolve(locale, key)
                assertTrue(value.isNotBlank())
                if (locale != HermesLocale.ZH_CN) {
                    assertFalse(
                        "$locale $key contains Han: $value",
                        value.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                    )
                }
            }
        }
    }
}
