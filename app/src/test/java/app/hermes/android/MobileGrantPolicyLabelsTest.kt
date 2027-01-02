package app.hermes.android

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileGrantPolicyLabelsTest {
    private val cjk = Regex("[\\u4e00-\\u9fff]")

    private fun labels(locale: HermesLocale): MobileGrantPolicyLabels =
        MobileGrantPolicyLabels(locale, TestXmlResources.resourcesFor(locale))

    @Test
    fun partnerQuickActionAndRouteTitleLocalizeAcrossZhEnAr() {
        assertEquals("打开伙伴快捷操作", labels(HermesLocale.ZH_CN).openPartnerQuickActions)
        assertEquals("Open partner quick actions", labels(HermesLocale.EN).openPartnerQuickActions)
        assertEquals("فتح الإجراءات السريعة للشريك", labels(HermesLocale.AR).openPartnerQuickActions)

        assertEquals("手机能力授权与执行账本", labels(HermesLocale.ZH_CN).screenTitle)
        assertEquals("Phone capabilities & execution log", labels(HermesLocale.EN).screenTitle)
        assertEquals("صلاحيات الهاتف وسجل التنفيذ", labels(HermesLocale.AR).screenTitle)
    }

    @Test
    fun nonCjkLocalesContainNoStrayChineseCharacters() {
        val nonCjkLocales =
            listOf(
                HermesLocale.EN,
                HermesLocale.AR,
                HermesLocale.DE,
                HermesLocale.ES,
                HermesLocale.FR,
                HermesLocale.KO,
                HermesLocale.PT_BR,
            )
        for (locale in nonCjkLocales) {
            val l = labels(locale)
            val samples =
                listOf(
                    l.openPartnerQuickActions,
                    l.screenTitle,
                    l.calendarMigrationError,
                    l.hidePairingPanel,
                    l.managePairingPanel,
                    l.refreshPairingStatus,
                    l.pairThisPhoneNow,
                    l.pairingDoneManageGrants,
                    l.unpairedWithLocalCalendarNotice("BotA"),
                    l.unpairedNotice("BotA"),
                    l.storeCorruptedBanner,
                    l.serverReadOnlyBanner,
                    l.serverNoSyncBanner,
                    l.availableSectionHeader,
                    l.activeSectionHeader(2),
                    l.badgeBlocked,
                    l.badgeLegacy,
                    l.badgeEnableAccessibility,
                    l.badgeGrant,
                    l.badgeEnabled,
                    l.badgeAskEveryTime,
                    l.notAuthorized,
                    l.denied,
                    l.revoked,
                    l.consumedOnce,
                    l.expired,
                    l.legacyRevokeHint,
                    l.autoExecuteShort,
                    l.confirmExecuteShort,
                    l.confirmRevokeAll,
                    l.revokeAllGrants,
                    l.revokeAllCalendarGrants,
                    l.localCalendarSectionHeader(1),
                    l.localCalendarSectionHeader(2),
                    l.configureGrantTitle("Calendar"),
                    l.durationHeading,
                    l.confirmationHeading,
                    l.allowedOperationsHeading,
                    l.scopeHeading,
                    l.allowAllVisibleCalendars,
                    l.grantCalendarReadFirstHint,
                    l.selectedCalendarsReadOnlyNotice,
                    l.switchToWritableCalendar("Main"),
                    l.noWritableCalendarNotice,
                    l.allowRecurringReminders,
                    l.healthReadHeader(2, 5),
                    l.healthWriteHeader(1, 3),
                    l.clearAll,
                    l.selectAll,
                    l.addOrChangeFolder,
                    l.pickFolderTitle,
                    l.pickFolderStatus,
                    l.pickFolderDetail,
                    l.systemPermissionsHeading,
                    l.backgroundHeading,
                    l.allowBackground,
                    l.allowScreenLocked,
                    l.requireBackgroundFirst,
                    l.revoke,
                    l.cancel,
                    l.saveGrant,
                    l.ledgerHeader(10, 20),
                    l.ledgerHeader(5, 5),
                    l.ledgerEmpty,
                    l.ledgerStop,
                    l.ledgerRevoke,
                    l.ledgerStopDesc("Calendar", "Read"),
                    l.ledgerRevokeDesc("Calendar", "Read"),
                    l.ledgerLoadMore(10),
                    l.done,
                    l.calendarReadTitle,
                    l.calendarWriteTitle,
                    l.calendarReadFallback,
                    l.calendarWriteFallback,
                    l.folderSyncFailed,
                    l.autoRollbackFailed,
                    l.savedButFolderSyncFailed,
                    l.localCalendarCorrupted,
                    l.saveCalendarFailed,
                    l.revokeCorrupted,
                    l.revokeFailedFallback,
                    l.revokeFailedWithReason("disk full"),
                    l.unavailableCapabilityNotice,
                    l.serverReadOnlySyncNotice,
                    l.serverNoSyncSaveLocalNotice,
                    l.deviceNoOnceNotice,
                    l.duringTaskUnavailableNotice,
                    l.denyAllRequestsNotice("Calendar"),
                    l.customDurationLabel,
                    l.legacyOpsOnlyNotice,
                    l.confirmReminderCancelSeparately,
                    l.confirmDeleteSeparately,
                    l.autoReminderCancelNotice,
                    l.autoDeleteNotice,
                    l.noOperationSelected,
                    l.listSeparator,
                    l.readOnlySuffix("Docs"),
                    l.remainingShort(120_000L, 0L),
                    l.presetMinutesLabel(60L),
                    l.presetMinutesLabel(1_440L),
                    l.presetMinutesLabel(15L),
                    l.scopeSummary(
                        MobileCapability.CALENDAR,
                        MobileDataScope(calendarIds = setOf("1")),
                    ),
                    l.scopeSummary(
                        MobileCapability.FILES,
                        MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf("r1")),
                    ),
                    l.scopeSummary(
                        MobileCapability.DEVICE_EXECUTION,
                        MobileDataScope(screenReadAll = false, screenAllowedApps = setOf("pkg")),
                    ),
                ) +
                    MobileCapability.entries
                        .filter { it != MobileCapability.NOTIFICATIONS }
                        .map { l.capabilityHint(it, localCalendarHandlerEnabled = true) } +
                    MobileCapability.entries
                        .filter { it != MobileCapability.NOTIFICATIONS }
                        .map { l.capabilityHint(it, localCalendarHandlerEnabled = false) } +
                    MobileGrantDuration.entries.map { l.durationLabel(it) } +
                    MobileConfirmationMode.entries.map { l.confirmationModeLabel(it) } +
                    MobileOperationType.entries.map { l.operationTypeLabel(it) } +
                    MobileOperationType.entries.map { l.operationLabelFor(MobileCapability.REMINDERS, it) } +
                    CalendarDetailLevel.entries.map { l.calendarDetailLabel(it) } +
                    LocationScopePrecision.entries.map { l.locationPrecisionLabel(it) } +
                    FileAccessTier.entries.map { l.fileAccessTierLabel(it) } +
                    RuntimePermissionState.entries.map { l.runtimeStatus(it) } +
                    RuntimePermissionState.entries.map { l.calendarReadDetail(it) } +
                    RuntimePermissionState.entries.map { l.calendarWriteDetail(it) } +
                    RuntimePermissionState.entries.mapNotNull { l.calendarReadAction(it) } +
                    RuntimePermissionState.entries.mapNotNull { l.calendarWriteAction(it) } +
                    listOf("ALL", "ACTIVE", "SUCCEEDED", "ISSUES").map { l.ledgerFilterLabel(it) } +
                    listOf("phone", "email", "birthday", "address").map { l.contactFieldLabel(it) } +
                    listOf("steps", "heart_rate", "sleep", "water").map { l.healthMetricLabel(it) }

            for (s in samples) {
                assertFalse("Unexpected CJK in $locale: $s", cjk.containsMatchIn(s))
                assertTrue("Blank string in $locale", s.isNotBlank())
            }
        }
    }

    @Test
    fun arabicRevokeAndCancelAreDistinct() {
        val ar = labels(HermesLocale.AR)
        assertTrue(ar.revoke != ar.cancel)
        assertTrue(ar.ledgerRevoke != ar.cancel)
    }

    @Test
    fun arabicBidiIsolatesDynamicBotAndCalendarNames() {
        val ar = labels(HermesLocale.AR)
        val notice = ar.unpairedNotice("MyBot")
        assertTrue(notice.contains("\u2068MyBot\u2069") || notice.contains("\u2066MyBot\u2069"))
        val cal1 =
            MobileCalendarInfo(
                id = "ro-1",
                providerId = 1L,
                title = "Work",
                accountName = "local",
                accountType = "LOCAL",
                writable = false,
                primary = true,
            )
        val cal2 = cal1.copy(id = "ro-2", providerId = 2L, primary = false)
        val label = ar.calendarTargetLabel(cal1, listOf(cal1, cal2))
        assertTrue(label.contains("\u2068Work\u2069") || label.contains("\u2066Work\u2069"))
        assertTrue(label.contains("\u2068#ro-1\u2069") || label.contains("\u2066#ro-1\u2069"))
        assertFalse(cjk.containsMatchIn(label))
    }

    @Test
    fun defaultLocaleHelpersPreserveChineseDefaults() {
        val zhContext = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        assertEquals("未授权", formatGrantStatusBadge(null, 0L, context = zhContext))
        assertEquals("未选择操作", formatOperationSummary(emptySet(), context = zhContext))
        assertEquals(
            "取消应用闹钟或倒计时",
            operationLabelFor(MobileCapability.REMINDERS, MobileOperationType.DELETE, context = zhContext),
        )
        val detail =
            buildGrantConfirmationDetail(
                zhContext,
                MobileGrantDecision.RequireConfirmation(
                    reason = ConfirmationReason.USER_ALWAYS_ASK,
                    grant = null,
                    detail = "d",
                ),
                MobileActionAccessRequest(
                    subject = MobileGrantSubject("https://x.invalid", "a", "d", "b"),
                    capability = MobileCapability.CALENDAR,
                    operation = MobileOperationType.CREATE,
                    actionName = "calendar.create",
                    requestId = "req-1",
                    nowWallMs = 1_000L,
                ),
            )
        assertTrue(detail.startsWith("日历 · 创建（calendar.create）"))
    }

    @Test
    fun notificationsCapabilityHasEmptyHintAndLocalizedUnavailableBadge() {
        val expectedBadges =
            listOf(
                HermesLocale.ZH_CN to "未开放",
                HermesLocale.EN to "Unavailable",
                HermesLocale.AR to "غير متاح",
            )
        for ((locale, badge) in expectedBadges) {
            val labels = labels(locale)
            assertEquals("", labels.capabilityHint(MobileCapability.NOTIFICATIONS, localCalendarHandlerEnabled = true))
            assertEquals("", labels.capabilityHint(MobileCapability.NOTIFICATIONS, localCalendarHandlerEnabled = false))
            assertEquals(badge, labels.scopeSummary(MobileCapability.NOTIFICATIONS, MobileDataScope()))
        }
    }

    @Test
    fun allSevenCapabilitiesAndReadinessContainNoStrayChineseAcrossNonCjkLocales() {
        val nonCjkLocales =
            listOf(
                HermesLocale.EN,
                HermesLocale.AR,
                HermesLocale.DE,
                HermesLocale.ES,
                HermesLocale.FR,
                HermesLocale.KO,
                HermesLocale.PT_BR,
            )
        val subject = MobileGrantSubject("https://synth.invalid", "acct-1", "dev-1", "default")
        val stepsRead = HealthConnectPermissionCatalog.requiredReadPermissions(listOf("steps"))
        val heartRead = HealthConnectPermissionCatalog.requiredReadPermissions(listOf("heart_rate"))
        val waterWrite = HealthConnectPermissionCatalog.requiredWritePermissions(listOf("water"))
        val bgPerm = HealthConnectPermissionCatalog.backgroundReadPermission
        val histPerm = HealthConnectPermissionCatalog.historyReadPermission

        fun assertClean(
            locale: HermesLocale,
            label: String,
            items: List<GrantPermissionItem>,
        ) {
            assertTrue("Expected non-empty items for $locale/$label", items.isNotEmpty())
            for (item in items) {
                val texts =
                    listOfNotNull(
                        item.title,
                        item.statusLabel,
                        item.detail,
                        item.actionLabel,
                        item.fallbackGuidance,
                    )
                for (text in texts) {
                    assertFalse("Unexpected CJK in $locale/$label/${item.id}: $text", cjk.containsMatchIn(text))
                    assertTrue("Blank text in $locale/$label/${item.id}", text.isNotBlank())
                }
            }
        }

        for (locale in nonCjkLocales) {
            val ctx = TestXmlResources.contextFor(locale)
            val calScope = MobileDataScope(allCalendars = true)
            val contactsScope = MobileDataScope(contactFields = setOf("phone", "email"))
            val preciseScope = MobileDataScope(locationPrecision = LocationScopePrecision.PRECISE)
            val coarseScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE)
            val remScope = MobileDataScope(allReminders = true)
            val healthScope =
                MobileDataScope(
                    healthReadMetrics = setOf("steps", "heart_rate"),
                    healthWriteMetrics = setOf("water"),
                )
            val allFilesScope = MobileDataScope(fileAccessTier = FileAccessTier.ALL_FILES)
            val emptyFolderScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS)
            val roFolderScope =
                MobileDataScope(
                    fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                    fileRoots = setOf("content://synth/docs"),
                )

            val cases =
                listOf(
                    "calendar-missing" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.CALENDAR,
                            selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                            dataScope = calScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(),
                            locale = locale,
                            context = ctx,
                        ),
                    "contacts-granted" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.CONTACTS,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = contactsScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(contactsReadGranted = true),
                            locale = locale,
                            context = ctx,
                        ),
                    "contacts-retryable" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.CONTACTS,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = contactsScope,
                            allowBackground = false,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    rationalePermissions = setOf(Manifest.permission.READ_CONTACTS),
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "contacts-perm-denied" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.CONTACTS,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = contactsScope,
                            allowBackground = false,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    requestedPermissions = setOf(Manifest.permission.READ_CONTACTS),
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "contacts-default" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.CONTACTS,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = contactsScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(),
                            locale = locale,
                            context = ctx,
                        ),
                    "location-service-off-coarse" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.LOCATION,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = coarseScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(locationServiceEnabled = false),
                            locale = locale,
                            context = ctx,
                        ),
                    "location-coarse-granted" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.LOCATION,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = coarseScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(locationCoarseGranted = true),
                            locale = locale,
                            context = ctx,
                        ),
                    "location-coarse-perm-denied" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.LOCATION,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = coarseScope,
                            allowBackground = false,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    requestedPermissions = setOf(Manifest.permission.ACCESS_COARSE_LOCATION),
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "location-coarse-retryable" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.LOCATION,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = coarseScope,
                            allowBackground = false,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    rationalePermissions = setOf(Manifest.permission.ACCESS_COARSE_LOCATION),
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "location-precise-granted" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.LOCATION,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = preciseScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(locationFineGranted = true),
                            locale = locale,
                            context = ctx,
                        ),
                    "location-precise-partial" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.LOCATION,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = preciseScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(locationCoarseGranted = true),
                            locale = locale,
                            context = ctx,
                        ),
                    "location-precise-partial-perm-denied" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.LOCATION,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = preciseScope,
                            allowBackground = false,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    locationCoarseGranted = true,
                                    requestedPermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "location-precise-perm-denied" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.LOCATION,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = preciseScope,
                            allowBackground = false,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    requestedPermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "location-precise-retryable" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.LOCATION,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = preciseScope,
                            allowBackground = false,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    rationalePermissions = setOf(Manifest.permission.ACCESS_FINE_LOCATION),
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "location-precise-default" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.LOCATION,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = preciseScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(),
                            locale = locale,
                            context = ctx,
                        ),
                    "reminders-default" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.REMINDERS,
                            selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                            dataScope = remScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(),
                            locale = locale,
                            context = ctx,
                        ),
                    "reminders-channel-blocked" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.REMINDERS,
                            selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                            dataScope = remScope,
                            allowBackground = false,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    postNotificationsGranted = true,
                                    reminderChannelEnabled = false,
                                    exactAlarmGranted = false,
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "reminders-perm-denied" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.REMINDERS,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = remScope,
                            allowBackground = false,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    requestedPermissions = setOf(Manifest.permission.POST_NOTIFICATIONS),
                                    exactAlarmGranted = true,
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "reminders-granted" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.REMINDERS,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = remScope,
                            allowBackground = false,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    postNotificationsGranted = true,
                                    reminderChannelEnabled = true,
                                    exactAlarmGranted = true,
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "health-partial-and-missing" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.HEALTH,
                            selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                            dataScope = healthScope,
                            allowBackground = true,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    healthConnectAvailability = HealthConnectAvailability.Available,
                                    healthConnectPermissionsLoaded = true,
                                    healthConnectGrantedPermissions = stepsRead,
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "health-perm-denied" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.HEALTH,
                            selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                            dataScope = healthScope,
                            allowBackground = true,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    healthConnectAvailability = HealthConnectAvailability.Available,
                                    healthConnectPermissionsLoaded = true,
                                    requestedPermissions = heartRead + stepsRead + waterWrite + bgPerm + histPerm,
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "health-all-granted" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.HEALTH,
                            selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                            dataScope = healthScope,
                            allowBackground = true,
                            snapshot =
                                MobileGrantOsPermissionSnapshot(
                                    healthConnectAvailability = HealthConnectAvailability.Available,
                                    healthConnectPermissionsLoaded = true,
                                    healthConnectGrantedPermissions =
                                        stepsRead + heartRead + waterWrite + bgPerm + histPerm,
                                ),
                            locale = locale,
                            context = ctx,
                        ),
                    "files-all-off" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.FILES,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = allFilesScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(allFilesAccessGranted = false),
                            locale = locale,
                            context = ctx,
                        ),
                    "files-all-on" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.FILES,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = allFilesScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(allFilesAccessGranted = true),
                            locale = locale,
                            context = ctx,
                        ),
                    "files-folders-empty" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.FILES,
                            selectedOperations = setOf(MobileOperationType.READ),
                            dataScope = emptyFolderScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(),
                            availableFolderRootsCount = 0,
                            locale = locale,
                            context = ctx,
                        ),
                    "files-folders-readonly-named" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.FILES,
                            selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                            dataScope = roFolderScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(),
                            availableFolderRootsCount = 1,
                            selectedFolderWritable = false,
                            nonWritableFolderLabels = listOf("Docs"),
                            locale = locale,
                            context = ctx,
                        ),
                    "files-folders-readonly-generic" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.FILES,
                            selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                            dataScope = roFolderScope,
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(),
                            availableFolderRootsCount = 1,
                            selectedFolderWritable = false,
                            locale = locale,
                            context = ctx,
                        ),
                    "device-off" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.DEVICE_EXECUTION,
                            selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                            dataScope = MobileDataScope(),
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(accessibilityServiceEnabled = false),
                            locale = locale,
                            context = ctx,
                        ),
                    "device-on" to
                        evaluateCapabilityPermissionItems(
                            capability = MobileCapability.DEVICE_EXECUTION,
                            selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.EXECUTE),
                            dataScope = MobileDataScope(),
                            allowBackground = false,
                            snapshot = MobileGrantOsPermissionSnapshot(accessibilityServiceEnabled = true),
                            locale = locale,
                            context = ctx,
                        ),
                )
            for ((label, items) in cases) {
                assertClean(locale, label, items)
            }

            val oneMissing =
                summarizeCapabilityOsReadiness(
                    capability = MobileCapability.CONTACTS,
                    grant =
                        MobileCapabilityGrant(
                            subject = subject,
                            capability = MobileCapability.CONTACTS,
                            allowedOperations = setOf(MobileOperationType.READ),
                            dataScope = contactsScope,
                            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                            allowBackground = false,
                            createdAtWallMs = 1_000L,
                        ),
                    snapshot = MobileGrantOsPermissionSnapshot(contactsReadGranted = false),
                    locale = locale,
                    context = ctx,
                )
            assertNotNull("Expected 1-missing readiness summary for $locale", oneMissing)
            assertFalse("Unexpected CJK in $locale 1-missing readiness: $oneMissing", cjk.containsMatchIn(oneMissing!!))
            if (locale == HermesLocale.AR) {
                assertTrue(oneMissing.contains("\u2068") && oneMissing.contains("\u2069"))
            }

            val twoMissing =
                summarizeCapabilityOsReadiness(
                    capability = MobileCapability.REMINDERS,
                    grant =
                        MobileCapabilityGrant(
                            subject = subject,
                            capability = MobileCapability.REMINDERS,
                            allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                            dataScope = remScope,
                            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                            allowBackground = false,
                            createdAtWallMs = 1_000L,
                        ),
                    snapshot =
                        MobileGrantOsPermissionSnapshot(
                            postNotificationsGranted = false,
                            exactAlarmGranted = false,
                        ),
                    locale = locale,
                    context = ctx,
                )
            assertNotNull("Expected 2-missing readiness summary for $locale", twoMissing)
            assertFalse("Unexpected CJK in $locale 2-missing readiness: $twoMissing", cjk.containsMatchIn(twoMissing!!))
        }
    }

    @Test
    fun chineseDefaultsAndUntitledCalendarCollisionArePreserved() {
        val zhContext = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val partial =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.LOCATION,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.PRECISE),
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(locationCoarseGranted = true),
                locale = HermesLocale.ZH_CN,
                context = zhContext,
            ).single()
        assertEquals("仅获大致位置", partial.statusLabel)

        val calBlank = MobileCalendarInfo("1", 1L, "", "local", "LOCAL", writable = true, primary = true)
        val calUntitled = MobileCalendarInfo("2", 2L, "未命名日历", "local", "LOCAL", writable = true)
        assertEquals(emptySet<String>(), defaultInitialCalendarSelection(listOf(calBlank, calUntitled), "未命名日历"))
    }

    @Test
    fun summariesAndSafFolderPlaceholdersLocalizeAcrossNonCjkLocalesWithoutStrayHan() {
        val nonCjkLocales =
            listOf(
                HermesLocale.EN,
                HermesLocale.AR,
                HermesLocale.DE,
                HermesLocale.ES,
                HermesLocale.FR,
                HermesLocale.KO,
                HermesLocale.PT_BR,
            )
        val allMetrics =
            listOf(
                "steps",
                "walking_running_distance",
                "cycling_distance",
                "flights_climbed",
                "active_energy",
                "resting_energy",
                "exercise_minutes",
                "stand_minutes",
                "heart_rate",
                "resting_heart_rate",
                "walking_heart_rate",
                "heart_rate_variability",
                "vo2_max",
                "respiratory_rate",
                "blood_oxygen",
                "blood_pressure",
                "blood_glucose",
                "wrist_temperature",
                "weight",
                "body_fat",
                "lean_body_mass",
                "body_mass_index",
                "height",
                "sleep",
                "mindful_minutes",
                "workouts",
                "dietary_energy",
                "protein",
                "carbohydrates",
                "fat",
                "sugar",
                "fiber",
                "sodium",
                "caffeine",
                "water",
            )
        for (locale in nonCjkLocales) {
            val res = TestXmlResources.resourcesFor(locale)
            val healthSamples =
                listOf(
                    formatHealthMetricsSummary(emptyList(), locale, res),
                    formatHealthMetricsSummary(allMetrics, locale, res),
                )
            val contactSamples =
                listOf(
                    formatContactSearchSummary(1, emptySet(), locale, res),
                    formatContactSearchSummary(1, setOf("phone"), locale, res),
                    formatContactSearchSummary(5, setOf("name", "phone", "email", "birthday", "address"), locale, res),
                )
            val folderPlaceholders =
                listOf(
                    formatSafFolderLabel("content://com.android.externalstorage.documents/tree/primary%3A", res),
                    formatSafFolderLabel("primary:", res),
                    formatSafFolderLabel("primary:/", res),
                    formatSafFolderLabel("primary", res),
                    formatSafFolderLabel("", res),
                )
            for (sample in healthSamples + contactSamples + folderPlaceholders) {
                assertTrue("Blank localized string in $locale", sample.isNotBlank())
                assertFalse("Unexpected Han in $locale: $sample", cjk.containsMatchIn(sample))
            }
            if (locale == HermesLocale.FR || locale == HermesLocale.PT_BR || locale == HermesLocale.EN) {
                assertTrue(
                    "Expected numeric 1 in $locale singular contact summary",
                    formatContactSearchSummary(1, setOf("phone"), locale, res).contains("1"),
                )
            }
            assertEquals(
                "Documents",
                formatSafFolderLabel("content://com.android.externalstorage.documents/tree/primary%3ADocuments", res),
            )
            assertEquals(
                "my-repo",
                formatSafFolderLabel(
                    "content://com.android.externalstorage.documents/tree/primary%3AProjects%2Fmy-repo",
                    res,
                ),
            )
            assertEquals(
                "primary",
                formatSafFolderLabel(
                    "content://com.android.externalstorage.documents/tree/primary%3AProjects%2Fprimary",
                    res,
                ),
            )
            assertEquals(
                "primary",
                formatSafFolderLabel(
                    "content://com.android.externalstorage.documents/tree/primary%3Aprimary",
                    res,
                ),
            )
        }

        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        assertEquals("按当前授权指标", formatHealthMetricsSummary(emptyList(), HermesLocale.ZH_CN, zhRes))
        assertEquals("步数、睡眠", formatHealthMetricsSummary(listOf("steps", "sleep"), HermesLocale.ZH_CN, zhRes))
        assertEquals("最多 3 人，姓名", formatContactSearchSummary(3, emptySet(), HermesLocale.ZH_CN, zhRes))
        assertEquals(
            "最多 5 人，姓名、电话、邮箱、生日和地址",
            formatContactSearchSummary(
                5,
                setOf("name", "phone", "email", "birthday", "address"),
                HermesLocale.ZH_CN,
                zhRes,
            ),
        )
        assertEquals(
            "内部存储",
            formatSafFolderLabel("content://com.android.externalstorage.documents/tree/primary%3A", zhRes),
        )
        assertEquals("内部存储", formatSafFolderLabel("primary:/", zhRes))
        assertEquals(
            "primary",
            formatSafFolderLabel(
                "content://com.android.externalstorage.documents/tree/primary%3AProjects%2Fprimary",
                zhRes,
            ),
        )
        assertEquals(
            "primary",
            formatSafFolderLabel("content://com.android.externalstorage.documents/tree/primary%3Aprimary", zhRes),
        )
        assertEquals("授权文件夹", formatSafFolderLabel("", zhRes))
        assertEquals(
            "Documents",
            formatSafFolderLabel("content://com.android.externalstorage.documents/tree/primary%3ADocuments", zhRes),
        )
    }

    @Test
    fun persistedSafFolderPlaceholdersReLocalizeWithoutOverwritingRealOrCustomNames() {
        val multiCtx = TestXmlResources.multiLocaleContext()
        val rootUri = "content://com.android.externalstorage.documents/tree/primary%3A"
        val docsUri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments"
        val realPrimarySub =
            "content://com.android.externalstorage.documents/tree/primary%3AProjects%2Fprimary"

        assertEquals("primary", persistedSafFolderLabel(rootUri))
        assertEquals("primary", persistedSafFolderLabel("primary:/"))
        assertEquals("folder", persistedSafFolderLabel(""))
        assertEquals("Documents", persistedSafFolderLabel(docsUri))
        assertEquals("primary", persistedSafFolderLabel(realPrimarySub))

        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)

        for (stored in listOf("内部存储", "Interner Speicher", "primary", "")) {
            assertEquals(
                "Internal storage",
                formatPersistedFolderDisplayLabel(rootUri, stored, multiCtx, enRes),
            )
            assertEquals(
                "التخزين الداخلي",
                formatPersistedFolderDisplayLabel(rootUri, stored, multiCtx, arRes),
            )
            assertEquals(
                "内部存储",
                formatPersistedFolderDisplayLabel(rootUri, stored, multiCtx, zhRes),
            )
        }
        assertEquals(
            "MyWorkDrive",
            formatPersistedFolderDisplayLabel(rootUri, "MyWorkDrive", multiCtx, enRes),
        )
        assertEquals(
            "LegacyDocs",
            formatPersistedFolderDisplayLabel(docsUri, "LegacyDocs", multiCtx, enRes),
        )
        assertEquals(
            "Authorized folder",
            formatPersistedFolderDisplayLabel("", "授权文件夹", multiCtx, enRes),
        )
        assertEquals(
            "primary",
            formatPersistedFolderDisplayLabel(realPrimarySub, "primary", multiCtx, enRes),
        )
        assertEquals(
            "primary",
            formatPersistedFolderDisplayLabel(realPrimarySub, "primary", multiCtx, arRes),
        )
        assertEquals(
            "primary",
            formatPersistedFolderDisplayLabel(realPrimarySub, "primary", multiCtx, zhRes),
        )
    }
}
