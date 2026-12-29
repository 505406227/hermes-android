package app.hermes.android

import android.Manifest
import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class FirstLaunchNotificationOptInTest {
    private val hanRegex = Regex("[\\u4e00-\\u9fff]")

    @Test
    fun allowBranchArmsPendingOnceAppliesToFirstAccountAndPreservesSubsequentOptOuts() {
        val introPrefs = FakeSharedPreferences()
        val intro = ProjectIntroduction(introPrefs, upgraded = false)
        val caps = firstLaunchSelectableCapabilities(includeUnknownAppSources = false)
        val selected = setOf(FirstLaunchSelectableCapability.NOTIFICATIONS.id)

        val queue = FirstLaunchPermissionQueue()
        val step =
            queue.start(
                selectedIds = selected,
                snapshot = FirstLaunchPermissionSnapshot(healthLoaded = true),
                availableCapabilities = caps,
            )
        assertTrue(step is FirstLaunchQueueStep.RuntimeBatch)
        assertNull(queue.onRuntimeResult(mapOf(Manifest.permission.POST_NOTIFICATIONS to true)))
        assertEquals(
            FirstLaunchStepResolution.GRANTED,
            queue.outcomeFor(FirstLaunchSelectableCapability.NOTIFICATIONS.id),
        )

        intro.completePermissionsSetup(
            selectedIds = selected,
            attemptedIds = queue.attemptedIds,
            skipped = false,
            notificationsGranted = true,
        )
        assertEquals(FirstLaunchNotificationOptInState.PENDING, intro.notificationOptInState)
        assertEquals("pending", introPrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null))

        // Finishing the welcome connection choice must preserve the armed one-shot opt-in.
        intro.finish()
        assertEquals(FirstLaunchNotificationOptInState.PENDING, intro.notificationOptInState)
        assertEquals("pending", introPrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null))

        // Simulate Account 1 logging in with active session and available channels.
        val account1Result = FakeSharedPreferences()
        val account1Prompt = FakeSharedPreferences()
        val firstApply =
            applyFirstLaunchNotificationOptInIfPending(
                introPrefs = introPrefs,
                upgraded = false,
                hasActiveSession = true,
                resultChannelAvailable = true,
                promptChannelAvailable = true,
                hasExistingResultSetting = account1Result.contains("completion_notifications"),
                hasExistingPromptSetting = account1Prompt.contains("enabled"),
                enableResultReminders = {
                    account1Result.edit().putBoolean("completion_notifications", true).commit()
                },
                enablePromptReminders = {
                    account1Prompt.edit().putBoolean("enabled", true).commit()
                },
            )
        assertTrue(firstApply.attempted)
        assertTrue(firstApply.consumed)
        assertTrue(firstApply.enabledResultReminders)
        assertTrue(firstApply.enabledPromptReminders)
        assertTrue(account1Result.getBoolean("completion_notifications", false))
        assertTrue(account1Prompt.getBoolean("enabled", false))
        assertEquals("consumed", introPrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null))

        // Account 1 opts out of both toggles; subsequent launches must NEVER re-enable them.
        account1Result.edit().putBoolean("completion_notifications", false).commit()
        account1Prompt.edit().putBoolean("enabled", false).commit()
        val afterOptOut =
            applyFirstLaunchNotificationOptInIfPending(
                introPrefs = introPrefs,
                upgraded = false,
                hasActiveSession = true,
                resultChannelAvailable = true,
                promptChannelAvailable = true,
                hasExistingResultSetting = account1Result.contains("completion_notifications"),
                hasExistingPromptSetting = account1Prompt.contains("enabled"),
                enableResultReminders = {
                    account1Result.edit().putBoolean("completion_notifications", true).commit()
                },
                enablePromptReminders = {
                    account1Prompt.edit().putBoolean("enabled", true).commit()
                },
            )
        assertFalse(afterOptOut.attempted)
        assertFalse(afterOptOut.consumed)
        assertFalse(account1Result.getBoolean("completion_notifications", true))
        assertFalse(account1Prompt.getBoolean("enabled", true))

        // Account 2 logs in next; it must remain default off.
        val account2Result = FakeSharedPreferences()
        val account2Prompt = FakeSharedPreferences()
        val secondAccountApply =
            applyFirstLaunchNotificationOptInIfPending(
                introPrefs = introPrefs,
                upgraded = false,
                hasActiveSession = true,
                resultChannelAvailable = true,
                promptChannelAvailable = true,
                hasExistingResultSetting = false,
                hasExistingPromptSetting = false,
                enableResultReminders = {
                    account2Result.edit().putBoolean("completion_notifications", true).commit()
                },
                enablePromptReminders = {
                    account2Prompt.edit().putBoolean("enabled", true).commit()
                },
            )
        assertFalse(secondAccountApply.attempted)
        assertFalse(secondAccountApply.enabledResultReminders)
        assertFalse(secondAccountApply.enabledPromptReminders)
        assertFalse(account2Result.contains("completion_notifications"))
        assertFalse(account2Prompt.contains("enabled"))
    }

    @Test
    fun deniedSkippedUnselectedAndUpgradedNeverAutoEnable() {
        // 1. Denied POST_NOTIFICATIONS
        val deniedPrefs = FakeSharedPreferences()
        val deniedIntro = ProjectIntroduction(deniedPrefs, upgraded = false)
        deniedIntro.completePermissionsSetup(
            selectedIds = setOf(FirstLaunchSelectableCapability.NOTIFICATIONS.id),
            attemptedIds = setOf(FirstLaunchSelectableCapability.NOTIFICATIONS.id),
            skipped = false,
            notificationsGranted = false,
        )
        assertEquals(FirstLaunchNotificationOptInState.DECLINED, deniedIntro.notificationOptInState)
        assertNeverApplies(deniedPrefs, upgraded = false)

        // 2. Skipped even if OS permission happened to be granted
        val skippedPrefs = FakeSharedPreferences()
        val skippedIntro = ProjectIntroduction(skippedPrefs, upgraded = false)
        skippedIntro.completePermissionsSetup(
            selectedIds = setOf(FirstLaunchSelectableCapability.NOTIFICATIONS.id),
            attemptedIds = emptySet(),
            skipped = true,
            notificationsGranted = true,
        )
        assertEquals(FirstLaunchNotificationOptInState.DECLINED, skippedIntro.notificationOptInState)
        assertNeverApplies(skippedPrefs, upgraded = false)

        // 3. Notifications not selected in welcome checklist (OS-only grant)
        val unselectedPrefs = FakeSharedPreferences()
        val unselectedIntro = ProjectIntroduction(unselectedPrefs, upgraded = false)
        unselectedIntro.completePermissionsSetup(
            selectedIds = setOf(FirstLaunchSelectableCapability.MICROPHONE.id),
            attemptedIds = setOf(FirstLaunchSelectableCapability.MICROPHONE.id),
            skipped = false,
            notificationsGranted = true,
        )
        assertEquals(FirstLaunchNotificationOptInState.DECLINED, unselectedIntro.notificationOptInState)
        assertNeverApplies(unselectedPrefs, upgraded = false)

        // 4. Direct welcome exit without running permission queue leaves prefs minimal
        val directExitPrefs = FakeSharedPreferences()
        val directExitIntro = ProjectIntroduction(directExitPrefs, upgraded = false)
        directExitIntro.finish()
        assertEquals(mapOf(ProjectIntroduction.KEY_CONTINUED to true), directExitPrefs.all)
        assertNeverApplies(directExitPrefs, upgraded = false)

        // 5. Upgraded install never arms and consumes stale pending without enabling
        val upgradePrefs = FakeSharedPreferences()
        val upgradeIntro = ProjectIntroduction(upgradePrefs, upgraded = true)
        assertEquals(FirstLaunchNotificationOptInState.CONSUMED, upgradeIntro.notificationOptInState)
        assertTrue(upgradePrefs.all.isEmpty())
        upgradeIntro.completePermissionsSetup(
            selectedIds = setOf(FirstLaunchSelectableCapability.NOTIFICATIONS.id),
            attemptedIds = emptySet(),
            skipped = false,
            notificationsGranted = true,
        )
        assertFalse(upgradePrefs.contains(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE))

        upgradePrefs.edit().putString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, "pending").commit()
        var called = false
        val upgradeResult =
            applyFirstLaunchNotificationOptInIfPending(
                introPrefs = upgradePrefs,
                upgraded = true,
                hasActiveSession = true,
                resultChannelAvailable = true,
                promptChannelAvailable = true,
                hasExistingResultSetting = false,
                hasExistingPromptSetting = false,
                enableResultReminders = {
                    called = true
                    true
                },
                enablePromptReminders = {
                    called = true
                    true
                },
            )
        assertFalse(called)
        assertTrue(upgradeResult.consumed)
        assertFalse(upgradeResult.attempted)
        assertEquals("consumed", upgradePrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null))
    }

    @Test
    fun revokedBeforeLoginInactiveSessionExistingToggleAndPartialChannelAreHandledSafely() {
        // Inactive session must not consume PENDING early.
        val inactivePrefs = FakeSharedPreferences()
        inactivePrefs.edit().putString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, "pending").commit()
        val deferred =
            applyFirstLaunchNotificationOptInIfPending(
                introPrefs = inactivePrefs,
                upgraded = false,
                hasActiveSession = false,
                resultChannelAvailable = true,
                promptChannelAvailable = true,
                hasExistingResultSetting = false,
                hasExistingPromptSetting = false,
                enableResultReminders = { error("Must not run without session") },
                enablePromptReminders = { error("Must not run without session") },
            )
        assertFalse(deferred.consumed)
        assertEquals("pending", inactivePrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null))

        // Revoked in OS Settings before first login consumes without enabling so later OS-only grant stays off.
        val revokedPrefs = FakeSharedPreferences()
        revokedPrefs.edit().putString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, "pending").commit()
        val revoked =
            applyFirstLaunchNotificationOptInIfPending(
                introPrefs = revokedPrefs,
                upgraded = false,
                hasActiveSession = true,
                resultChannelAvailable = false,
                promptChannelAvailable = false,
                hasExistingResultSetting = false,
                hasExistingPromptSetting = false,
                enableResultReminders = { error("Must not enable when channel blocked") },
                enablePromptReminders = { error("Must not enable when channel blocked") },
            )
        assertTrue(revoked.consumed)
        assertFalse(revoked.enabledResultReminders)
        assertFalse(revoked.enabledPromptReminders)
        assertEquals("consumed", revokedPrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null))
        assertNeverApplies(revokedPrefs, upgraded = false)

        // Pre-existing explicit per-toggle choice and one blocked channel are honored independently.
        val partialPrefs = FakeSharedPreferences()
        partialPrefs.edit().putString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, "pending").commit()
        var resultCalls = 0
        var promptCalls = 0
        val partial =
            applyFirstLaunchNotificationOptInIfPending(
                introPrefs = partialPrefs,
                upgraded = false,
                hasActiveSession = true,
                resultChannelAvailable = true,
                promptChannelAvailable = true,
                hasExistingResultSetting = true,
                hasExistingPromptSetting = false,
                enableResultReminders = {
                    resultCalls++
                    true
                },
                enablePromptReminders = {
                    promptCalls++
                    true
                },
            )
        assertEquals(0, resultCalls)
        assertEquals(1, promptCalls)
        assertFalse(partial.enabledResultReminders)
        assertTrue(partial.enabledPromptReminders)

        // Existing account history consumes without enabling either toggle.
        val historyPrefs = FakeSharedPreferences()
        historyPrefs.edit().putString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, "pending").commit()
        val historyResult =
            applyFirstLaunchNotificationOptInIfPending(
                introPrefs = historyPrefs,
                upgraded = false,
                hasActiveSession = true,
                hasExistingAccountHistory = true,
                resultChannelAvailable = true,
                promptChannelAvailable = true,
                hasExistingResultSetting = false,
                hasExistingPromptSetting = false,
                enableResultReminders = { error("Must not run with existing history") },
                enablePromptReminders = { error("Must not run with existing history") },
            )
        assertTrue(historyResult.consumed)
        assertFalse(historyResult.attempted)
        assertEquals("consumed", historyPrefs.getString(ProjectIntroduction.KEY_NOTIF_OPT_IN_STATE, null))
    }

    @Test
    fun midQueueGrantedFlagPersistsAcrossOverlayStepAndClearsOnFinishOrSkip() {
        val prefs = FakeSharedPreferences()
        val intro = ProjectIntroduction(prefs, upgraded = false)
        val overlayStep =
            FirstLaunchQueueStep.SpecialSetting(
                capability = FirstLaunchSelectableCapability.OVERLAY,
                destination = SystemPermissionDestination.OVERLAY,
            )
        intro.saveActiveQueueState(
            selectedIds = setOf(FirstLaunchSelectableCapability.NOTIFICATIONS.id, FirstLaunchSelectableCapability.OVERLAY.id),
            stepState = overlayStep.toPersistedState(),
            attemptedIds = setOf(FirstLaunchSelectableCapability.NOTIFICATIONS.id, Manifest.permission.POST_NOTIFICATIONS),
            notificationsGranted = true,
        )
        val recreated = ProjectIntroduction(prefs, upgraded = false)
        assertTrue(recreated.notificationsGrantedInQueue)
        assertTrue(prefs.getBoolean(ProjectIntroduction.KEY_NOTIF_GRANTED_IN_QUEUE, false))

        recreated.completePermissionsSetup(
            selectedIds = recreated.selectedCapabilityIds,
            attemptedIds = recreated.attemptedPermissionIds,
            skipped = false,
            notificationsGranted = recreated.notificationsGrantedInQueue,
        )
        assertFalse(recreated.notificationsGrantedInQueue)
        assertFalse(prefs.contains(ProjectIntroduction.KEY_NOTIF_GRANTED_IN_QUEUE))
        assertEquals(FirstLaunchNotificationOptInState.PENDING, recreated.notificationOptInState)

        assertEquals(
            FirstLaunchNotificationOptInState.NONE,
            FirstLaunchNotificationOptInState.fromPersisted("unexpected_value"),
        )
    }

    @Test
    fun firstLaunchCatalogAndUiStringsAreConsistentInEnglishAndChineseWithoutContinueCopy() {
        val en = HermesLocale.EN
        val zh = HermesLocale.ZH_CN

        val enUi = firstLaunchUiStrings(en)
        val zhUi = firstLaunchUiStrings(zh)
        val enUiValues =
            listOf(
                enUi.cardTitle,
                enUi.selectAll,
                enUi.clearAll,
                enUi.osVsBotHint,
                enUi.notificationsOptInHint,
                enUi.skipStep,
                enUi.skipAll,
                enUi.skipForNow,
                enUi.skippedNotice,
                enUi.showDetails,
                enUi.hideDetails,
                enUi.progressStep(1, 3, "Notifications"),
                enUi.startSelected(0),
                enUi.startSelected(3),
                enUi.categoryHeading("Common", 9),
                firstLaunchReleaseUpdateNote(en, includeUnknownAppSources = false),
                firstLaunchReleaseUpdateNote(en, includeUnknownAppSources = true),
            )
        enUiValues.forEach { text ->
            assertFalse("Unexpected Han text in EN UI string: $text", hanRegex.containsMatchIn(text))
            assertFalse("Misleading 'and continue' copy in EN UI string: $text", text.contains("and continue", ignoreCase = true))
        }
        assertFalse(zhUi.startSelected(0).contains("并继续"))
        assertFalse(zhUi.startSelected(3).contains("并继续"))
        assertTrue(zhUi.notificationsOptInHint.contains("首个登录账号"))
        assertTrue(zhUi.notificationsOptInHint.contains("待处理审批/追问提醒"))
        assertTrue(enUi.notificationsOptInHint.contains("first signed-in account"))
        assertTrue(enUi.notificationsOptInHint.contains("pending approval/question alerts"))
        assertTrue(FirstLaunchSelectableCapability.NOTIFICATIONS.summaryZh.contains("首个登录账号"))
        assertTrue(FirstLaunchSelectableCapability.NOTIFICATIONS.summaryFor(en).contains("first signed-in account"))

        // Shared post-login catalog entries must stay OS-permission-scoped (no first-account auto-enable promise).
        val notifGroup = FirstLaunchPermissionGroup.NOTIFICATIONS
        assertFalse(notifGroup.descriptionZh.contains("首个登录账号"))
        assertFalse(notifGroup.descriptionFor(en).contains("first signed-in account"))
        val notifEntry = FirstLaunchPermissionsCatalog.allEntries.single { it.id == "runtime.post_notifications" }
        assertFalse(notifEntry.purposeZh.contains("首个登录账号"))
        assertFalse(notifEntry.purposeFor(en).contains("first signed-in account"))

        FirstLaunchPermissionCategory.entries.forEach { category ->
            assertFalse(hanRegex.containsMatchIn(category.titleFor(en)))
            assertFalse(hanRegex.containsMatchIn(category.summaryFor(en)))
        }
        FirstLaunchPermissionGroup.entries.forEach { group ->
            assertFalse(hanRegex.containsMatchIn(group.titleFor(en)))
            assertFalse(hanRegex.containsMatchIn(group.descriptionFor(en)))
        }
        FirstLaunchPermissionItemStatus.entries.forEach { status ->
            assertFalse(hanRegex.containsMatchIn(status.labelFor(en)))
        }
        FirstLaunchPermissionsCatalog.allEntries.forEach { entry ->
            assertFalse("Entry ${entry.id} leaked Han in EN label", hanRegex.containsMatchIn(entry.labelFor(en)))
            assertFalse("Entry ${entry.id} leaked Han in EN purpose", hanRegex.containsMatchIn(entry.purposeFor(en)))
            assertFalse(entry.grantsBotAccess)
        }
        FirstLaunchSelectableCapability.entries.forEach { capability ->
            assertFalse("Capability ${capability.id} leaked Han in EN title", hanRegex.containsMatchIn(capability.titleFor(en)))
            assertFalse("Capability ${capability.id} leaked Han in EN summary", hanRegex.containsMatchIn(capability.summaryFor(en)))
            val badgeEn =
                firstLaunchCapabilityBadge(
                    capability = capability,
                    snapshot = FirstLaunchPermissionSnapshot(healthLoaded = false),
                    attemptedIds = setOf(capability.id),
                    showHealthLoading = true,
                    locale = en,
                )
            if (badgeEn != null) {
                assertFalse("Badge leaked Han in EN: $badgeEn", hanRegex.containsMatchIn(badgeEn))
            }
        }
        val snapshot = FirstLaunchPermissionSnapshot(healthAvailability = HealthConnectAvailability.Available, healthLoaded = true)
        FirstLaunchPermissionGroup.entries.forEach { group ->
            val summary = FirstLaunchPermissionsCatalog.evaluateGroupSummary(group, snapshot)
            assertFalse(
                "Group summary ${group.id} leaked Han in EN: ${summary.statusTextFor(en)}",
                hanRegex.containsMatchIn(summary.statusTextFor(en)),
            )
        }
        val queue = FirstLaunchPermissionQueue()
        val runtime =
            queue.start(
                selectedIds = setOf(FirstLaunchSelectableCapability.NOTIFICATIONS.id),
                snapshot = FirstLaunchPermissionSnapshot(healthLoaded = true),
                availableCapabilities = firstLaunchSelectableCapabilities(includeUnknownAppSources = false),
            )
        assertFalse(hanRegex.containsMatchIn(requireNotNull(runtime).labelFor(en)))
        queue.skipCurrent()
        assertFalse(hanRegex.containsMatchIn(queue.summary().noticeFor(en)))
    }

    @Test
    fun hasOtherPersistedAccountHistoryDistinguishesFirstAccountFromExistingUsers() {
        val id1 = "acct-1"
        val key1 = "site-a:$id1"
        val uuid1 = UUID.nameUUIDFromBytes(key1.encodeToByteArray()).toString()
        val uuid2 = UUID.nameUUIDFromBytes("site-a:acct-2".encodeToByteArray()).toString()

        assertFalse(hasOtherPersistedAccountHistory(emptyMap<String, Any?>(), emptySet(), id1, key1))
        assertFalse(
            hasOtherPersistedAccountHistory(
                localSpaceEntries = mapOf(id1 to "primary"),
                preferenceFileNames =
                    setOf(
                        "project_introduction.xml",
                        "hermes_app_locale.xml",
                        "mo.results.$uuid1.xml",
                        "mo.private_prompt_notices.$uuid1.xml.bak",
                    ),
                currentIdentity = id1,
                currentStorageKey = key1,
            ),
        )
        assertTrue(hasOtherPersistedAccountHistory(mapOf(id1 to "primary", "acct-2" to "primary"), emptySet(), id1, key1))
        assertTrue(hasOtherPersistedAccountHistory(mapOf(id1 to "recovered"), emptySet(), id1, key1))
        assertTrue(hasOtherPersistedAccountHistory(mapOf(id1 to "imported"), emptySet(), id1, key1))
        assertTrue(hasOtherPersistedAccountHistory(mapOf("previous-owner:old" to id1), emptySet(), id1, key1))
        assertTrue(hasOtherPersistedAccountHistory(emptyMap<String, Any?>(), setOf("mo.results.$uuid2.xml"), id1, key1))
        assertTrue(hasOtherPersistedAccountHistory(emptyMap<String, Any?>(), setOf("mo.private_prompt_notices.$uuid2.xml.bak"), id1, key1))
    }

    private fun assertNeverApplies(
        prefs: SharedPreferences,
        upgraded: Boolean,
    ) {
        var ran = false
        val result =
            applyFirstLaunchNotificationOptInIfPending(
                introPrefs = prefs,
                upgraded = upgraded,
                hasActiveSession = true,
                resultChannelAvailable = true,
                promptChannelAvailable = true,
                hasExistingResultSetting = false,
                hasExistingPromptSetting = false,
                enableResultReminders = {
                    ran = true
                    true
                },
                enablePromptReminders = {
                    ran = true
                    true
                },
            )
        assertFalse(ran)
        assertFalse(result.attempted)
        assertFalse(result.enabledResultReminders)
        assertFalse(result.enabledPromptReminders)
    }

    private class FakeSharedPreferences : SharedPreferences {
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
