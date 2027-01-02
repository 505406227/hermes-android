package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
