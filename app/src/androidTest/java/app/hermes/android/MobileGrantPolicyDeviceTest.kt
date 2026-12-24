package app.hermes.android

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android 14+ instrumented Compose tests for scoped mobile capability authorization UX.
 * Uses strictly synthetic subjects, calendars, folders, and permission snapshots (zero real
 * Health Connect data, contacts, accounts, or device credentials).
 */
@RunWith(AndroidJUnit4::class)
class MobileGrantPolicyDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val baseWallMs = 1_775_000_000_000L

    private fun syntheticSubject(bot: String = "planner") =
        MobileGrantSubject(
            serverOrigin = "https://synth-grants.invalid",
            accountIdentity = "acct-synth-01",
            deviceId = "dev-synth-01",
            botProfile = bot,
        )

    private fun newFixture(): Pair<MobileGrantStore, MobileExecutionCoordinator> {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
        return store to coordinator
    }

    @Test
    fun overviewIdentifiesPartnerPreservesLocalFilesWithoutV2AndBlocksUnavailableCapabilities() {
        val subject = syntheticSubject("planner")
        val (store, coordinator) = newFixture()
        // Pre-seed a legacy NOTIFICATIONS rule to verify user can inspect & revoke it, never save new ones.
        store.upsert(
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.NOTIFICATIONS,
                allowedOperations = setOf(MobileOperationType.SEND),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )

        ui.setContent {
            HermesTheme {
                Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    MobileGrantPolicyOverview(
                        subject = subject,
                        store = store,
                        coordinator = coordinator,
                        availableFolderRoots = listOf("content://tree/synth-docs"),
                        nowWallMs = { baseWallMs },
                        connectorAvailability = SharingAvailability.NotSupported,
                        osPermissionSnapshotOverride = MobileGrantOsPermissionSnapshot(),
                    )
                }
            }
        }

        ui.onNodeWithText("planner").assertIsDisplayed()
        ui.onNodeWithTag("mobile-grants-active-section").assertIsDisplayed()
        ui.onNodeWithTag("mobile-grants-available-section").assertIsDisplayed()
        ui.onNodeWithText("能力授权与自主执行", substring = true).assertDoesNotExist()
        ui.onNodeWithText("未授权 · 触发时按需询问").assertDoesNotExist()

        // Legacy unavailable capability appears in active grants only so user can revoke it, never save new ones.
        ui.onNodeWithText(MobileCapability.NOTIFICATIONS.label).performScrollTo().performClick()
        ui.onNodeWithText("配置「${MobileCapability.NOTIFICATIONS.label}」授权").assertIsDisplayed()
        ui.onNodeWithText("保存授权").assertIsNotEnabled()
        ui.onNodeWithText("撤销").performClick()
        ui.runOnIdle {
            assertTrue(store.activeGrantsFor(subject, baseWallMs).none { it.capability == MobileCapability.NOTIFICATIONS })
        }
        // Once revoked, unavailable NOTIFICATIONS stays completely hidden from the capability list.
        ui.onAllNodesWithText(MobileCapability.NOTIFICATIONS.label).fetchSemanticsNodes().let { nodes ->
            assertTrue(nodes.isEmpty())
        }

        // Local FILES remains fully configurable even when server does not support Connector V2.
        ui.onNodeWithText(MobileCapability.FILES.label).performScrollTo().performClick()
        ui.onNodeWithText("配置「${MobileCapability.FILES.label}」授权").assertIsDisplayed()
        ui.onNodeWithText("保存授权").assertIsEnabled().performClick()
        ui.runOnIdle {
            val saved = store.activeGrantsFor(subject, baseWallMs).single { it.capability == MobileCapability.FILES }
            assertEquals(FileAccessTier.SPECIFIC_FOLDERS, saved.dataScope.fileAccessTier)
            assertFalse(saved.allowBackground)
            assertFalse(saved.allowScreenLocked)
        }
    }

    @Test
    fun onDemandSingleItemPermissionsAvoidBatchStartupPromptsAndRecoverFromPermanentDenial() {
        val subject = syntheticSubject("assistant")
        val (store, coordinator) = newFixture()
        var snapshot by mutableStateOf(
            MobileGrantOsPermissionSnapshot(
                contactsReadGranted = false,
                healthConnectAvailability = HealthConnectAvailability.Unavailable,
                locationServiceEnabled = false,
            ),
        )
        val dispatched = mutableListOf<GrantPermissionItem>()

        ui.setContent {
            HermesTheme {
                Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    MobileGrantPolicyOverview(
                        subject = subject,
                        store = store,
                        coordinator = coordinator,
                        nowWallMs = { baseWallMs },
                        osPermissionSnapshotOverride = snapshot,
                        onPermissionActionOverride = { dispatched += it },
                    )
                }
            }
        }

        // Opening the screen must NOT batch-request any OS permissions.
        ui.runOnIdle { assertTrue(dispatched.isEmpty()) }

        // Contacts: single-item request -> permanent denial recovery -> granted refresh.
        ui.onNodeWithText(MobileCapability.CONTACTS.label).performScrollTo().performClick()
        ui
            .onNodeWithText("申请通讯录权限")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.runOnIdle {
            assertEquals(1, dispatched.size)
            assertEquals(
                GrantPermissionActionKind.RequestRuntimePermissions(listOf(Manifest.permission.READ_CONTACTS)),
                dispatched.single().action,
            )
            snapshot = snapshot.copy(requestedPermissions = setOf(Manifest.permission.READ_CONTACTS))
        }
        ui
            .onNodeWithText("前往系统设置恢复")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.runOnIdle {
            assertEquals(2, dispatched.size)
            assertEquals(
                GrantPermissionActionKind.OpenSystemSettings(SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS)),
                dispatched.last().action,
            )
            snapshot = snapshot.copy(contactsReadGranted = true, requestedPermissions = emptySet())
        }
        ui.onNodeWithText("已授予").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("前往系统设置恢复").assertDoesNotExist()
        ui.onNodeWithText("取消").performClick()

        // Health Connect unavailable displays explicit status and practical alternative.
        ui.onNodeWithText(MobileCapability.HEALTH.label).performScrollTo().performClick()
        ui.onNodeWithText("系统不可用").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("手动告知", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("取消").performClick()
    }

    @Test
    fun denyStateNeverInheritsPreviousBroadSelectionsWhenSavedOrReEnabled() {
        val subject = syntheticSubject("calendar-bot")
        val (store, coordinator) = newFixture()
        val calInfos =
            listOf(
                MobileCalendarInfo("cal-1", 1L, "合成日程", "", "", writable = true),
                MobileCalendarInfo("cal-2", 2L, "合成副日历", "", "", writable = true),
            )
        store.upsert(
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.CALENDAR,
                allowedOperations =
                    setOf(
                        MobileOperationType.READ,
                        MobileOperationType.CREATE,
                        MobileOperationType.DELETE,
                    ),
                dataScope =
                    MobileDataScope(
                        allCalendars = true,
                        calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = true,
                allowScreenLocked = true,
                createdAtWallMs = baseWallMs,
            ),
        )

        ui.setContent {
            HermesTheme {
                Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    MobileGrantPolicyOverview(
                        subject = subject,
                        store = store,
                        coordinator = coordinator,
                        calendarInfos = calInfos,
                        nowWallMs = { baseWallMs },
                        osPermissionSnapshotOverride =
                            MobileGrantOsPermissionSnapshot(calendarReadGranted = true, calendarWriteGranted = true),
                    )
                }
            }
        }

        // Step 1: Switch existing broad grant to DENY and save -> all stale fields cleared.
        ui.onNodeWithText(MobileCapability.CALENDAR.label).performScrollTo().performClick()
        ui.onNodeWithText(MobileGrantDuration.DENY.label).performScrollTo().performClick()
        ui.onNodeWithText("保存授权").performClick()
        ui.runOnIdle {
            val savedDeny = store.activeGrantsFor(subject, baseWallMs).single()
            assertEquals(MobileGrantDuration.DENY, savedDeny.duration)
            assertTrue(savedDeny.allowedOperations.isEmpty())
            assertFalse(savedDeny.dataScope.allCalendars)
            assertFalse(savedDeny.allowBackground)
            assertFalse(savedDeny.allowScreenLocked)
            assertEquals(MobileConfirmationMode.ALWAYS_ASK, savedDeny.confirmationMode)
        }

        // Step 2: Re-open from DENY and switch back to PERSISTENT_UNTIL_REVOKED -> starts from minimal safe defaults!
        ui.onNodeWithText(MobileCapability.CALENDAR.label).performScrollTo().performClick()
        ui.onNodeWithText(MobileGrantDuration.PERSISTENT_UNTIL_REVOKED.label).performScrollTo().performClick()
        ui.onNodeWithText("保存授权").performClick()
        ui.runOnIdle {
            val reEnabled = store.activeGrantsFor(subject, baseWallMs).single()
            assertEquals(MobileGrantDuration.PERSISTENT_UNTIL_REVOKED, reEnabled.duration)
            assertEquals(MobileConfirmationMode.ALWAYS_ASK, reEnabled.confirmationMode)
            assertEquals(setOf(MobileOperationType.READ), reEnabled.allowedOperations)
            assertFalse(reEnabled.dataScope.allCalendars)
            assertEquals(CalendarDetailLevel.BUSY_ONLY, reEnabled.dataScope.calendarDetailLevel)
            assertFalse(reEnabled.allowBackground)
            assertFalse(reEnabled.allowScreenLocked)
        }
    }

    @Test
    fun backgroundLockDependencyReadOnlyCalendarAndLocationRestrictionsAreEnforcedInUi() {
        val subject = syntheticSubject("scope-bot")
        val (store, coordinator) = newFixture()
        val calInfos =
            listOf(
                MobileCalendarInfo("ro-1", 1L, "节假日", "", "", writable = false),
                MobileCalendarInfo("rw-2", 2L, "工作日程", "", "", writable = true),
            )

        ui.setContent {
            HermesTheme {
                Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    MobileGrantPolicyOverview(
                        subject = subject,
                        store = store,
                        coordinator = coordinator,
                        calendarInfos = calInfos,
                        activeTaskId = "task-99",
                        nowWallMs = { baseWallMs },
                        osPermissionSnapshotOverride =
                            MobileGrantOsPermissionSnapshot(
                                calendarReadGranted = true,
                                calendarWriteGranted = true,
                                locationServiceEnabled = true,
                                locationCoarseGranted = true,
                            ),
                    )
                }
            }
        }

        // Calendar: DURING_TASK disabled, read-only badge visible, turning off background clears lockscreen.
        ui.onNodeWithText(MobileCapability.CALENDAR.label).performScrollTo().performClick()
        ui.onNodeWithText(MobileGrantDuration.DURING_TASK.label).performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("节假日（只读）").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("需先开启「允许在后台继续执行」", substring = true).performScrollTo().assertIsDisplayed()

        // Enable background -> enable lockscreen -> disable background -> re-enable background -> lockscreen stays OFF!
        ui.onNodeWithText("允许在后台继续执行").performScrollTo().performClick()
        ui.onNodeWithText("允许锁屏时继续执行").performScrollTo().performClick()
        ui.onNodeWithText("允许在后台继续执行").performScrollTo().performClick()
        ui.onNodeWithText("允许在后台继续执行").performScrollTo().performClick()
        ui.onNodeWithText("保存授权").performClick()
        ui.runOnIdle {
            val saved = store.activeGrantsFor(subject, baseWallMs).single { it.capability == MobileCapability.CALENDAR }
            assertTrue(saved.allowBackground)
            assertFalse(saved.allowScreenLocked)
        }

        // Location: background & lockscreen disabled due to Android 14+ OS restrictions.
        ui.onNodeWithText(MobileCapability.LOCATION.label).performScrollTo().performClick()
        ui.onNodeWithText("Android 14+ 后台定位需要后台定位权限", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("保存授权").performClick()
        ui.runOnIdle {
            val savedLoc = store.activeGrantsFor(subject, baseWallMs).single { it.capability == MobileCapability.LOCATION }
            assertFalse(savedLoc.allowBackground)
            assertFalse(savedLoc.allowScreenLocked)
        }
    }

    @Test
    fun connectorDuringTaskIsNeverAutoReplacedWithPermanentWhileVerifiedLocalFilesAllowsIt() {
        val subject = syntheticSubject("task-bot")
        val legacyDuringTask =
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(calendarIds = setOf("rw-1")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "old-task",
                createdAtWallMs = baseWallMs,
            )
        var mode by mutableStateOf("connector")
        var savedGrant by mutableStateOf<MobileCapabilityGrant?>(null)

        ui.setContent {
            HermesTheme {
                if (mode == "connector") {
                    MobileGrantEditorDialog(
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        existing = legacyDuringTask,
                        calendarInfos = listOf(MobileCalendarInfo("rw-1", 1L, "工作日程", "", "", writable = true)),
                        activeTaskId = "live-task-1",
                        nowWallMs = baseWallMs,
                        onDismiss = {},
                        onSave = { savedGrant = it },
                        onRevoke = {},
                        duringTaskSupported = true,
                        osPermissionSnapshot = MobileGrantOsPermissionSnapshot(calendarReadGranted = true),
                    )
                } else {
                    MobileGrantEditorDialog(
                        subject = subject,
                        capability = MobileCapability.FILES,
                        existing = null,
                        availableFolderRoots = listOf("content://tree/synth-work"),
                        activeTaskId = "turn-77",
                        activeSessionId = "sess-77",
                        nowWallMs = baseWallMs,
                        onDismiss = {},
                        onSave = { savedGrant = it },
                        onRevoke = {},
                        duringTaskSupported = true,
                        osPermissionSnapshot = MobileGrantOsPermissionSnapshot(),
                    )
                }
            }
        }

        // Connector capability with legacy DURING_TASK refuses save instead of silently converting to permanent.
        ui.onNodeWithText("不会自动改为永久授权", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("保存授权").assertIsNotEnabled()

        // Local FILES with verified host task lifecycle allows DURING_TASK binding cleanly.
        ui.runOnIdle { mode = "files" }
        ui
            .onNodeWithText(MobileGrantDuration.DURING_TASK.label)
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        ui.onNodeWithText("保存授权").assertIsEnabled().performClick()
        ui.runOnIdle {
            val saved = requireNotNull(savedGrant)
            assertEquals(MobileCapability.FILES, saved.capability)
            assertEquals(MobileGrantDuration.DURING_TASK, saved.duration)
            assertEquals("turn-77", saved.boundTaskId)
            assertEquals("sess-77", saved.boundSessionId)
        }
    }

    @Test
    fun screenControlGrantEditorActivatesSelfAppGuardPersistsAutonomousGuideAndUsesTwoStageRevoke() {
        SelfAppControlGuard.resetForTest()
        val subject = syntheticSubject("screen-bot")
        val (store, coordinator) = newFixture()
        var showOverview by mutableStateOf(true)
        val dispatched = mutableListOf<GrantPermissionItem>()

        try {
            ui.setContent {
                HermesTheme {
                    if (showOverview) {
                        Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            MobileGrantPolicyOverview(
                                subject = subject,
                                store = store,
                                coordinator = coordinator,
                                nowWallMs = { baseWallMs },
                                osPermissionSnapshotOverride =
                                    MobileGrantOsPermissionSnapshot(accessibilityServiceEnabled = false),
                                onPermissionActionOverride = { dispatched += it },
                                botDisplayName = "日常助手",
                            )
                        }
                    }
                }
            }

            // SelfAppControlGuard is active while grant overview is on screen.
            ui.runOnIdle { assertTrue(SelfAppControlGuard.isProtected) }
            ui.onNodeWithText("日常助手").assertIsDisplayed()
            ui.onNodeWithText(MobileCapability.NOTIFICATIONS.label).assertDoesNotExist()
            ui.onNodeWithText(MobileCapability.DEVICE_EXECUTION.label).performScrollTo().performClick()

            // Screen control editor exposes one-tap Accessibility settings + self-app & system-UI toggles.
            ui
                .onNodeWithText("去开启无障碍服务")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            ui.runOnIdle {
                assertEquals(1, dispatched.size)
                assertEquals(
                    GrantPermissionActionKind.OpenSystemSettings(
                        SystemPermissionRequest(SystemPermissionDestination.ACCESSIBILITY),
                    ),
                    dispatched.single().action,
                )
            }
            ui.onNodeWithText(MobileConfirmationMode.AUTO_IN_SCOPE.label).performScrollTo().performClick()
            ui.onNodeWithText(MobileOperationType.EXECUTE.label).performScrollTo().performClick()
            ui.onNodeWithText("允许操控本应用自身界面").performScrollTo().performClick()
            ui.onNodeWithText("允许查看与操作桌面及系统设置").performScrollTo().performClick()
            ui.onNodeWithText("保存授权").performClick()

            ui.runOnIdle {
                val active = activeAutonomousGuideGrant(store, subject, baseWallMs)
                assertTrue(active != null)
                val (saved, guide) = requireNotNull(active)
                assertEquals(MobileCapability.DEVICE_EXECUTION, saved.capability)
                assertTrue(guide.allowSelfApp)
                assertTrue(guide.allowSelfAppControl)
                assertTrue(guide.allowSystemUi)
                assertTrue(guide.allowSystemUiControl)
            }

            // Bottom red revoke button requires two-stage in-place confirmation without a modal.
            ui.onNodeWithTag("mobile-grants-revoke-all").performScrollTo().performClick()
            ui.onNodeWithText("确定撤销全部？").assertIsDisplayed()
            ui.runOnIdle { assertEquals(1, store.activeGrantsFor(subject, baseWallMs).size) }
            ui.onNodeWithTag("mobile-grants-revoke-all").performClick()
            ui.runOnIdle {
                assertTrue(store.activeGrantsFor(subject, baseWallMs).isEmpty())
                assertTrue(activeAutonomousGuideGrant(store, subject, baseWallMs) == null)
            }

            // Leaving the grant editor drops SelfAppControlGuard immediately.
            ui.runOnIdle { showOverview = false }
            ui.runOnIdle { assertFalse(SelfAppControlGuard.isProtected) }
        } finally {
            SelfAppControlGuard.resetForTest()
        }
    }

    @Test
    fun phonePermissionsThreeChoicePromptPersistsPersistentShellGrantAndEliminatesRepeatDialogs() {
        SelfAppControlGuard.resetForTest()
        val subject = syntheticSubject("shell-bot")
        val (store, coordinator) = newFixture()
        val folderRoot = "content://tree/apk-shell-device"
        val folder =
            PhoneFolder(
                owner = subject.accountIdentity,
                profile = subject.botProfile,
                uri = Uri.parse(folderRoot),
                label = "工作目录",
                deviceId = subject.deviceId,
                edit = true,
                revision = "rev-1",
                siteKey = "site-1",
            )
        val binding =
            PhonePermissions.bindSubjectPolicy(
                store = store,
                coordinator = coordinator,
                subjectForFolder = { folderTarget -> if (folderTarget.owner == subject.accountIdentity) subject else null },
                sessionId = { "sess-device-1" },
                nowWallMs = { baseWallMs },
            )
        try {
            ui.setContent {
                HermesTheme {
                    PhonePermissions.Present(owner = subject.accountIdentity, host = "本机")
                }
            }

            // First shell command with no grant -> shows 3-choice prompt + activates SelfAppControlGuard.
            val firstDeferred =
                CoroutineScope(Dispatchers.IO).async {
                    PhonePermissions.beginAccess(
                        folder = folder,
                        access = requireNotNull(PhoneFileRequest.parse("terminal", "git status", "git status", true)),
                        deadline = SystemClock.elapsedRealtime() + 30_000L,
                        requestId = "req-dev-shell-1",
                        sessionId = "sess-device-1",
                    )
                }

            ui.waitUntil(5_000L) {
                ui.onAllNodesWithText("持续允许").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("允许一次").assertIsDisplayed()
            ui.onNodeWithText("本会话允许").assertIsDisplayed()
            ui.onNodeWithText("持续允许").assertIsDisplayed()
            ui.onNodeWithText("拒绝").assertIsDisplayed()
            ui.runOnIdle { assertTrue(SelfAppControlGuard.isProtected) }

            // User taps "持续允许" -> first shell run succeeds and persists autonomous FILES + EXECUTE grant.
            ui.onNodeWithText("持续允许").performClick()
            val firstLease = runBlocking { firstDeferred.await() }
            assertTrue(firstLease.allowed)
            firstLease.finish(succeeded = true, summary = "ok")

            // Second shell command executes immediately with 0 dialogs!
            val secondLease =
                runBlocking {
                    PhonePermissions.beginAccess(
                        folder = folder,
                        access = requireNotNull(PhoneFileRequest.parse("terminal", "ls -la", "ls -la", true)),
                        deadline = SystemClock.elapsedRealtime() + 30_000L,
                        requestId = "req-dev-shell-2",
                        sessionId = "sess-device-2",
                    )
                }
            assertTrue(secondLease.allowed)
            assertTrue(secondLease.autonomous)
            assertTrue(secondLease.isStillValid())

            // Revoking immediately invalidates the live shell lease!
            coordinator.revokeCapability(subject, MobileCapability.FILES, baseWallMs + 100L)
            assertFalse(secondLease.isStillValid())
            secondLease.finish(succeeded = false, error = "revoked")
        } finally {
            binding.close()
            PhonePermissions.dismiss(folder)
            SelfAppControlGuard.resetForTest()
        }
    }

    @Test
    fun readFilePersistentPromptNeverEscalatesToExecuteAndUnpairedHidesPersistentChoice() {
        SelfAppControlGuard.resetForTest()
        val subject = syntheticSubject("scoped-shell-bot")
        val (store, coordinator) = newFixture()
        val folderRoot = "content://tree/scoped-files-device"
        val folder =
            PhoneFolder(
                owner = subject.accountIdentity,
                profile = subject.botProfile,
                uri = Uri.parse(folderRoot),
                label = "只读核对",
                deviceId = subject.deviceId,
                edit = true,
                revision = "rev-1",
                siteKey = "site-1",
            )
        var persistentAllowed = false
        val binding =
            PhonePermissions.bindSubjectPolicy(
                store = store,
                coordinator = coordinator,
                subjectForFolder = { target -> if (target.owner == subject.accountIdentity) subject else null },
                sessionId = { "sess-scope-1" },
                nowWallMs = { baseWallMs },
                allowPersistentPrompt = { persistentAllowed },
            )
        try {
            ui.setContent {
                HermesTheme {
                    PhonePermissions.Present(owner = subject.accountIdentity, host = "本机")
                }
            }

            // 1. Unpaired (allowPersistentPrompt == false) hides "持续允许" and cleans up on cancellation.
            val cancelledJob =
                CoroutineScope(Dispatchers.IO).async {
                    PhonePermissions.beginAccess(
                        folder = folder,
                        access = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", true)),
                        deadline = SystemClock.elapsedRealtime() + 30_000L,
                        requestId = "req-cancel-1",
                        sessionId = "sess-scope-1",
                    )
                }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithText("允许一次").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("持续允许").assertDoesNotExist()
            runBlocking { cancelledJob.cancelAndJoin() }
            ui.waitForIdle()
            val stuckAwaiting =
                coordinator.ledgerFlow.value.any {
                    it.requestId == "req-cancel-1" && it.status == MobileExecutionStatus.AWAITING_CONFIRMATION
                }
            assertFalse("Cancelled prompt must not leak AWAITING_CONFIRMATION", stuckAwaiting)

            // 2. Paired read_file "持续允许" persists READ ONLY — never silently grants EXECUTE!
            persistentAllowed = true
            val readJob =
                CoroutineScope(Dispatchers.IO).async {
                    PhonePermissions.beginAccess(
                        folder = folder,
                        access = requireNotNull(PhoneFileRequest.parse("read_file", "Read notes.md", "notes.md", true)),
                        deadline = SystemClock.elapsedRealtime() + 30_000L,
                        requestId = "req-read-persist",
                        sessionId = "sess-scope-1",
                    )
                }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithText("持续允许").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("持续允许").performClick()
            val readLease = runBlocking { readJob.await() }
            assertTrue(readLease.allowed)
            readLease.finish(succeeded = true, summary = "read ok")

            val savedGrant = store.activeGrantsFor(subject, baseWallMs).single { it.capability == MobileCapability.FILES }
            assertEquals(setOf(MobileOperationType.READ), savedGrant.allowedOperations)
            assertFalse(MobileOperationType.EXECUTE in savedGrant.allowedOperations)

            // Subsequent terminal call STILL prompts (never auto-executes from a read_file approval).
            val shellJob =
                CoroutineScope(Dispatchers.IO).async {
                    PhonePermissions.beginAccess(
                        folder = folder,
                        access = requireNotNull(PhoneFileRequest.parse("terminal", "rm -rf", "rm -rf", true)),
                        deadline = SystemClock.elapsedRealtime() + 30_000L,
                        requestId = "req-shell-blocked",
                        sessionId = "sess-scope-1",
                    )
                }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithText("拒绝").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("拒绝").performClick()
            val shellLease = runBlocking { shellJob.await() }
            assertFalse(shellLease.allowed)
        } finally {
            binding.close()
            PhonePermissions.dismiss(folder)
            SelfAppControlGuard.resetForTest()
        }
    }

    @Test
    fun selfAppControlGuardProtectsApprovalAndServerRequestDialogsAndUpdaterHandlesBalAndTimeout() {
        SelfAppControlGuard.resetForTest()
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        var showApproval by mutableStateOf(true)
        try {
            ui.setContent {
                HermesTheme {
                    if (showApproval) {
                        ApprovalMorphContent(
                            p = LocalPalette.current,
                            part =
                                Part.Approval(
                                    requestId = "guard-appr-1",
                                    command = "git status",
                                    description = "检查仓库状态",
                                    choices = listOf("deny", "once"),
                                ),
                            busy = false,
                            available = true,
                            onSubmit = {},
                        )
                    }
                }
            }
            ui.runOnIdle { assertTrue(SelfAppControlGuard.isProtected) }
            ui.runOnIdle { showApproval = false }
            ui.runOnIdle { assertFalse(SelfAppControlGuard.isProtected) }

            // Updater #7: backgrounded BAL falls back to user-tappable notification instead of silently dropping.
            var startedActivity = false
            var postedNotification = false
            val handledBg =
                AndroidUpdates.handlePendingUserActionInstall(
                    context = ctx,
                    confirmIntent = Intent("app.hermes.test.CONFIRM_INSTALL"),
                    target = null,
                    updates = null,
                    isForeground = false,
                    startConfirmActivity = { startedActivity = true },
                    postFallbackNotification = {
                        postedNotification = true
                        true
                    },
                )
            assertTrue(handledBg)
            assertFalse(startedActivity)
            assertTrue(postedNotification)

            // Updater #7: FGS onTimeout invokes registered pause hook so background ticks stop looping.
            var pauseCalled = false
            AndroidUpdates.registerDownloadPauseHook { pauseCalled = true }
            try {
                AndroidUpdates.handleDownloadServiceTimeout(ctx)
                assertTrue(pauseCalled)
            } finally {
                AndroidUpdates.registerDownloadPauseHook(null)
            }
        } finally {
            SelfAppControlGuard.resetForTest()
        }
    }
}
