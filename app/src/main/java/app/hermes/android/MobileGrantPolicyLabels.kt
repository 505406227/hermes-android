package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

/**
 * Localized copy for phone capability authorization, execution ledger,
 * calendar grant configuration, and partner quick-action accessibility labels.
 *
 * Resolves all strings directly from `strings_grants.xml` through the supplied
 * non-null [Resources] across all 9 supported locales.
 *
 * Strictly presentation-only: never alters grant policy evaluation or permissions.
 */
internal class MobileGrantPolicyLabels(
    val locale: HermesLocale,
    private val resources: Resources,
) {
    constructor(locale: HermesLocale, context: Context) : this(locale, context.forHermesLocale(locale).resources)

    // MainActivity partner quick-action accessibility label
    val openPartnerQuickActions: String = resources.getString(R.string.grants_open_partner_quick_actions)

    // ParityOpsRoutes screen title, notices, and pairing actions
    val screenTitle: String = resources.getString(R.string.grants_screen_title)
    val calendarMigrationError: String = resources.getString(R.string.grants_calendar_migration_error)
    val hidePairingPanel: String = resources.getString(R.string.grants_hide_pairing_panel)
    val managePairingPanel: String = resources.getString(R.string.grants_manage_pairing_panel)
    val refreshPairingStatus: String = resources.getString(R.string.grants_refresh_pairing_status)
    val pairThisPhoneNow: String = resources.getString(R.string.grants_pair_this_phone_now)
    val pairingDoneManageGrants: String = resources.getString(R.string.grants_pairing_done_manage)

    fun unpairedWithLocalCalendarNotice(botLabel: String): String {
        val bot = locale.isolateTitle(botLabel)
        return resources.getString(R.string.grants_unpaired_with_local_calendar_notice, bot)
    }

    fun unpairedNotice(botLabel: String): String {
        val bot = locale.isolateTitle(botLabel)
        return resources.getString(R.string.grants_unpaired_notice, bot)
    }

    // Overview headers, notices, and badges
    val storeCorruptedBanner: String = resources.getString(R.string.grants_store_corrupted_banner)
    val serverReadOnlyBanner: String = resources.getString(R.string.grants_server_read_only_banner)
    val serverNoSyncBanner: String = resources.getString(R.string.grants_server_no_sync_banner)
    val availableSectionHeader: String = resources.getString(R.string.grants_available_section_header)

    fun activeSectionHeader(count: Int): String = resources.getString(R.string.grants_active_section_header, count)

    val badgeBlocked: String = resources.getString(R.string.grants_badge_blocked)
    val badgeLegacy: String = resources.getString(R.string.grants_badge_legacy)
    val badgeEnableAccessibility: String = resources.getString(R.string.grants_badge_enable_accessibility)
    val badgeGrant: String = resources.getString(R.string.grants_badge_grant)
    val badgeEnabled: String = resources.getString(R.string.grants_badge_enabled)
    val badgeAskEveryTime: String = resources.getString(R.string.grants_badge_ask_every_time)
    val notAuthorized: String = resources.getString(R.string.grants_not_authorized)
    val denied: String = resources.getString(R.string.grants_denied)
    val revoked: String = resources.getString(R.string.grants_revoked)
    val consumedOnce: String = resources.getString(R.string.grants_consumed_once)
    val expired: String = resources.getString(R.string.grants_expired)
    val legacyRevokeHint: String = resources.getString(R.string.grants_legacy_revoke_hint)
    val autoExecuteShort: String = resources.getString(R.string.grants_auto_execute_short)
    val confirmExecuteShort: String = resources.getString(R.string.grants_confirm_execute_short)
    val folderSyncFailed: String = resources.getString(R.string.grants_folder_sync_failed)
    val autoRollbackFailed: String = resources.getString(R.string.grants_auto_rollback_failed)
    val savedButFolderSyncFailed: String = resources.getString(R.string.grants_saved_but_folder_sync_failed)
    val confirmRevokeAll: String = resources.getString(R.string.grants_confirm_revoke_all)
    val revokeAllGrants: String = resources.getString(R.string.grants_revoke_all)
    val revokeAllCalendarGrants: String = resources.getString(R.string.grants_revoke_all_calendar)
    val localCalendarCorrupted: String = resources.getString(R.string.grants_local_calendar_corrupted)
    val saveCalendarFailed: String = resources.getString(R.string.grants_save_calendar_failed)
    val revokeCorrupted: String = resources.getString(R.string.grants_revoke_corrupted)
    val revokeFailedFallback: String = resources.getString(R.string.grants_revoke_failed_fallback)

    fun revokeFailedWithReason(reason: String): String {
        val safe = locale.isolateTitle(reason)
        return resources.getString(R.string.grants_revoke_failed_with_reason, safe)
    }

    fun localCalendarSectionHeader(count: Int): String =
        if (count > 1) {
            resources.getString(R.string.grants_local_calendar_section_header_count, count)
        } else {
            resources.getString(R.string.grants_local_calendar_section_header)
        }

    // Durations & remaining time
    fun durationLabel(duration: MobileGrantDuration): String =
        when (duration) {
            MobileGrantDuration.DENY -> resources.getString(R.string.grants_duration_deny)
            MobileGrantDuration.ONCE -> resources.getString(R.string.grants_duration_once)
            MobileGrantDuration.DURING_TASK -> resources.getString(R.string.grants_duration_during_task)
            MobileGrantDuration.TIMED_CUSTOM -> resources.getString(R.string.grants_duration_timed_custom)
            MobileGrantDuration.PERSISTENT_UNTIL_REVOKED -> resources.getString(R.string.grants_duration_persistent)
        }

    fun durationSummary(
        grant: MobileCapabilityGrant,
        nowWallMs: Long,
    ): String =
        when {
            grant.isRevoked -> revoked
            grant.isConsumed -> consumedOnce
            grant.isExpired(nowWallMs) -> expired
            grant.duration == MobileGrantDuration.DENY -> denied
            grant.duration == MobileGrantDuration.ONCE -> durationLabel(MobileGrantDuration.ONCE)
            grant.duration == MobileGrantDuration.DURING_TASK -> resources.getString(R.string.grants_duration_current_task)
            grant.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED ->
                durationLabel(MobileGrantDuration.PERSISTENT_UNTIL_REVOKED)
            grant.duration == MobileGrantDuration.TIMED_CUSTOM -> {
                val remaining = remainingShort(grant.expiresAtWallMs, nowWallMs)
                resources.getString(R.string.grants_duration_timed_summary, remaining)
            }
            else -> durationLabel(grant.duration)
        }

    fun compactDurationTag(
        grant: MobileCapabilityGrant,
        nowWallMs: Long,
    ): String? =
        when (grant.duration) {
            MobileGrantDuration.ONCE -> durationLabel(MobileGrantDuration.ONCE)
            MobileGrantDuration.DURING_TASK -> durationLabel(MobileGrantDuration.DURING_TASK)
            MobileGrantDuration.TIMED_CUSTOM -> remainingShort(grant.expiresAtWallMs, nowWallMs)
            else -> null
        }

    fun remainingShort(
        expiresAtWallMs: Long?,
        nowWallMs: Long,
    ): String {
        val sec = (((expiresAtWallMs ?: nowWallMs) - nowWallMs) / 1_000L).coerceAtLeast(0L)
        return when {
            sec >= 86_400L -> resources.getString(R.string.grants_remaining_days, sec / 86_400L)
            sec >= 3_600L -> resources.getString(R.string.grants_remaining_hours, sec / 3_600L)
            sec >= 60L -> resources.getString(R.string.grants_remaining_minutes, (sec + 59L) / 60L)
            else -> resources.getString(R.string.grants_remaining_seconds, sec)
        }
    }

    fun presetMinutesLabel(minutes: Long): String =
        when {
            minutes >= 1_440L -> resources.getString(R.string.grants_preset_days, minutes / 1_440L)
            minutes >= 60L -> resources.getString(R.string.grants_preset_hours, minutes / 60L)
            else -> resources.getString(R.string.grants_preset_minutes, minutes)
        }

    // Confirmation modes & operations
    fun confirmationModeLabel(mode: MobileConfirmationMode): String =
        when (mode) {
            MobileConfirmationMode.ALWAYS_ASK -> resources.getString(R.string.grants_confirmation_always_ask)
            MobileConfirmationMode.AUTO_IN_SCOPE -> resources.getString(R.string.grants_confirmation_auto_in_scope)
        }

    fun operationTypeLabel(op: MobileOperationType): String =
        when (op) {
            MobileOperationType.READ -> resources.getString(R.string.grants_op_read)
            MobileOperationType.CREATE -> resources.getString(R.string.grants_op_create)
            MobileOperationType.UPDATE -> resources.getString(R.string.grants_op_update)
            MobileOperationType.DELETE -> resources.getString(R.string.grants_op_delete)
            MobileOperationType.SEND -> resources.getString(R.string.grants_op_send)
            MobileOperationType.EXECUTE -> resources.getString(R.string.grants_op_execute)
        }

    fun operationLabelFor(
        capability: MobileCapability,
        op: MobileOperationType,
    ): String =
        if (capability == MobileCapability.REMINDERS && op == MobileOperationType.DELETE) {
            resources.getString(R.string.grants_op_reminders_cancel)
        } else {
            operationTypeLabel(op)
        }

    val noOperationSelected: String = resources.getString(R.string.grants_no_operation_selected)
    val listSeparator: String = resources.getString(R.string.grants_list_pair, "", "")

    // Capabilities hints & scope labels
    fun capabilityHint(
        capability: MobileCapability,
        localCalendarHandlerEnabled: Boolean = false,
    ): String =
        when (capability) {
            MobileCapability.CALENDAR ->
                if (localCalendarHandlerEnabled) {
                    resources.getString(R.string.grants_capability_hint_calendar_full)
                } else {
                    resources.getString(R.string.grants_capability_hint_calendar_basic)
                }
            MobileCapability.REMINDERS -> resources.getString(R.string.grants_capability_hint_reminders)
            MobileCapability.LOCATION -> resources.getString(R.string.grants_capability_hint_location)
            MobileCapability.CONTACTS -> resources.getString(R.string.grants_capability_hint_contacts)
            MobileCapability.HEALTH -> resources.getString(R.string.grants_capability_hint_health)
            MobileCapability.FILES -> resources.getString(R.string.grants_capability_hint_files)
            MobileCapability.DEVICE_EXECUTION -> resources.getString(R.string.grants_capability_hint_device)
            MobileCapability.NOTIFICATIONS -> ""
        }

    fun calendarDetailLabel(level: CalendarDetailLevel): String =
        when (level) {
            CalendarDetailLevel.BUSY_ONLY -> resources.getString(R.string.grants_calendar_detail_busy_only)
            CalendarDetailLevel.FULL_DETAILS -> resources.getString(R.string.grants_calendar_detail_full)
        }

    fun locationPrecisionLabel(precision: LocationScopePrecision): String =
        when (precision) {
            LocationScopePrecision.NONE -> resources.getString(R.string.grants_location_none)
            LocationScopePrecision.APPROXIMATE -> resources.getString(R.string.grants_location_approximate)
            LocationScopePrecision.PRECISE -> resources.getString(R.string.grants_location_precise)
        }

    fun fileAccessTierLabel(tier: FileAccessTier): String =
        when (tier) {
            FileAccessTier.DENIED -> resources.getString(R.string.grants_file_tier_denied)
            FileAccessTier.SPECIFIC_FOLDERS -> resources.getString(R.string.grants_file_tier_specific)
            FileAccessTier.ALL_FILES -> resources.getString(R.string.grants_file_tier_all)
        }

    fun contactFieldLabel(field: String): String =
        when (field.trim().lowercase()) {
            "phone" -> resources.getString(R.string.grants_contact_field_phone)
            "email" -> resources.getString(R.string.grants_contact_field_email)
            "birthday" -> resources.getString(R.string.grants_contact_field_birthday)
            "address" -> resources.getString(R.string.grants_contact_field_address)
            else -> field
        }

    fun healthMetricLabel(metric: String): String =
        when (metric.trim().lowercase()) {
            "steps" -> resources.getString(R.string.grants_health_metric_steps)
            "walking_running_distance" -> resources.getString(R.string.grants_health_metric_walking_running_distance)
            "cycling_distance" -> resources.getString(R.string.grants_health_metric_cycling_distance)
            "flights_climbed" -> resources.getString(R.string.grants_health_metric_flights_climbed)
            "active_energy" -> resources.getString(R.string.grants_health_metric_active_energy)
            "resting_energy" -> resources.getString(R.string.grants_health_metric_resting_energy)
            "exercise_minutes" -> resources.getString(R.string.grants_health_metric_exercise_minutes)
            "stand_minutes" -> resources.getString(R.string.grants_health_metric_stand_minutes)
            "heart_rate" -> resources.getString(R.string.grants_health_metric_heart_rate)
            "resting_heart_rate" -> resources.getString(R.string.grants_health_metric_resting_heart_rate)
            "walking_heart_rate" -> resources.getString(R.string.grants_health_metric_walking_heart_rate)
            "heart_rate_variability" -> resources.getString(R.string.grants_health_metric_hrv)
            "vo2_max" -> resources.getString(R.string.grants_health_metric_vo2_max)
            "respiratory_rate" -> resources.getString(R.string.grants_health_metric_respiratory_rate)
            "blood_oxygen" -> resources.getString(R.string.grants_health_metric_blood_oxygen)
            "blood_pressure" -> resources.getString(R.string.grants_health_metric_blood_pressure)
            "blood_glucose" -> resources.getString(R.string.grants_health_metric_blood_glucose)
            "wrist_temperature" -> resources.getString(R.string.grants_health_metric_wrist_temperature)
            "weight" -> resources.getString(R.string.grants_health_metric_weight)
            "body_fat" -> resources.getString(R.string.grants_health_metric_body_fat)
            "lean_body_mass" -> resources.getString(R.string.grants_health_metric_lean_body_mass)
            "body_mass_index" -> resources.getString(R.string.grants_health_metric_bmi)
            "height" -> resources.getString(R.string.grants_health_metric_height)
            "sleep" -> resources.getString(R.string.grants_health_metric_sleep)
            "mindful_minutes" -> resources.getString(R.string.grants_health_metric_mindful_minutes)
            "workouts" -> resources.getString(R.string.grants_health_metric_workouts)
            "dietary_energy" -> resources.getString(R.string.grants_health_metric_dietary_energy)
            "protein" -> resources.getString(R.string.grants_health_metric_protein)
            "carbohydrates" -> resources.getString(R.string.grants_health_metric_carbohydrates)
            "fat" -> resources.getString(R.string.grants_health_metric_fat)
            "sugar" -> resources.getString(R.string.grants_health_metric_sugar)
            "fiber" -> resources.getString(R.string.grants_health_metric_fiber)
            "sodium" -> resources.getString(R.string.grants_health_metric_sodium)
            "caffeine" -> resources.getString(R.string.grants_health_metric_caffeine)
            "water" -> resources.getString(R.string.grants_health_metric_water)
            else -> metric
        }

    fun calendarTargetLabel(
        info: MobileCalendarInfo,
        allCalendars: List<MobileCalendarInfo>,
    ): String {
        val unnamed = resources.getString(R.string.grants_calendar_unnamed)
        val localAcct = resources.getString(R.string.grants_calendar_local_account)
        val title = locale.isolateTitle(info.title.ifBlank { unnamed })
        val acct = locale.isolateTitle(info.accountName.ifBlank { localAcct })
        val duplicateTitle =
            allCalendars.count {
                it.title.ifBlank { unnamed }.equals(info.title.ifBlank { unnamed }, ignoreCase = true)
            } > 1
        val multipleLocal = info.accountName.isBlank() && allCalendars.count { it.accountName.isBlank() } > 1
        val primary =
            if (info.primary) {
                " · ${resources.getString(R.string.grants_calendar_primary_label)}"
            } else {
                ""
            }
        val idToken = locale.isolateTitle("#${info.id}")
        val meta = if (duplicateTitle || multipleLocal) "$acct · $idToken$primary" else "$acct$primary"
        return resources.getString(R.string.grants_calendar_target_format, title, meta)
    }

    fun readOnlySuffix(base: String): String {
        val safe = locale.isolateTitle(base)
        return resources.getString(R.string.grants_read_only_suffix, safe)
    }

    fun scopeSummary(
        capability: MobileCapability,
        scope: MobileDataScope,
    ): String =
        when (capability) {
            MobileCapability.CALENDAR -> {
                val target =
                    when {
                        scope.allCalendars -> resources.getString(R.string.grants_scope_all_calendars)
                        scope.calendarIds.isEmpty() -> resources.getString(R.string.grants_scope_no_calendar)
                        else -> {
                            val n = scope.calendarIds.size
                            resources.getQuantityString(R.plurals.grants_scope_calendar_count, n, n)
                        }
                    }
                val window =
                    scope.calendarMaxWindowDays?.let {
                        resources.getString(R.string.grants_scope_calendar_window_days, it)
                    } ?: resources.getString(R.string.grants_scope_calendar_window_any)
                "$target · ${calendarDetailLabel(scope.calendarDetailLevel)} · $window"
            }
            MobileCapability.REMINDERS -> {
                val parts =
                    buildList {
                        add(
                            if (scope.allReminders) {
                                resources.getString(R.string.grants_scope_all_reminders)
                            } else {
                                val n = scope.reminderListIds.size
                                resources.getQuantityString(R.plurals.grants_scope_reminder_list_count, n, n)
                            },
                        )
                        if (scope.allowRecurringReminders) {
                            add(resources.getString(R.string.grants_scope_recurring))
                        }
                    }
                parts.joinToString(" · ")
            }
            MobileCapability.LOCATION -> locationPrecisionLabel(scope.locationPrecision)
            MobileCapability.CONTACTS ->
                if (scope.contactFields.isEmpty()) {
                    resources.getString(R.string.grants_scope_no_fields)
                } else {
                    scope.contactFields.sorted().joinToString(listSeparator) { contactFieldLabel(it) }
                }
            MobileCapability.HEALTH ->
                resources.getString(
                    R.string.grants_scope_health_summary,
                    scope.healthReadMetrics.size,
                    scope.healthWriteMetrics.size,
                )
            MobileCapability.FILES ->
                when (scope.fileAccessTier) {
                    FileAccessTier.DENIED -> fileAccessTierLabel(FileAccessTier.DENIED)
                    FileAccessTier.SPECIFIC_FOLDERS ->
                        resources.getString(R.string.grants_scope_selected_folders, scope.fileRoots.size)
                    FileAccessTier.ALL_FILES -> fileAccessTierLabel(FileAccessTier.ALL_FILES)
                }
            MobileCapability.DEVICE_EXECUTION -> {
                val parts =
                    buildList {
                        when {
                            scope.screenReadAll -> add(resources.getString(R.string.grants_scope_all_apps))
                            scope.screenAllowedApps.isNotEmpty() -> {
                                val n = scope.screenAllowedApps.size
                                add(resources.getQuantityString(R.plurals.grants_scope_app_count, n, n))
                            }
                        }
                        if (scope.allowSelfAppControl) {
                            add(resources.getString(R.string.grants_scope_incl_this_app))
                        }
                        if (scope.allowSystemUiControl) {
                            add(resources.getString(R.string.grants_scope_incl_system_ui))
                        }
                    }
                parts
                    .ifEmpty { listOf(resources.getString(R.string.grants_scope_empty)) }
                    .joinToString(" · ")
            }
            MobileCapability.NOTIFICATIONS -> resources.getString(R.string.grants_scope_unavailable)
        }

    // Execution ledger
    fun ledgerFilterLabel(key: String): String =
        when (key) {
            "ALL" -> resources.getString(R.string.grants_ledger_filter_all)
            "ACTIVE" -> resources.getString(R.string.grants_ledger_filter_active)
            "SUCCEEDED" -> resources.getString(R.string.grants_ledger_filter_succeeded)
            else -> resources.getString(R.string.grants_ledger_filter_issues)
        }

    fun ledgerHeader(
        displayed: Int,
        total: Int,
    ): String =
        if (displayed < total) {
            resources.getString(R.string.grants_ledger_header_partial, displayed, total)
        } else {
            resources.getString(R.string.grants_ledger_header_total, total)
        }

    val ledgerEmpty: String = resources.getString(R.string.grants_ledger_empty)
    val ledgerStop: String = resources.getString(R.string.grants_ledger_stop)
    val ledgerRevoke: String = resources.getString(R.string.grants_ledger_revoke)

    fun ledgerStopDesc(
        capability: String,
        op: String,
    ): String = resources.getString(R.string.grants_ledger_stop_desc, capability, op)

    fun ledgerRevokeDesc(
        capability: String,
        op: String,
    ): String = resources.getString(R.string.grants_ledger_revoke_desc, capability, op)

    fun ledgerLoadMore(remaining: Int): String = resources.getString(R.string.grants_ledger_load_more, remaining)

    val done: String = resources.getString(R.string.grants_done)

    // Grant editor sheet
    fun configureGrantTitle(capabilityLabel: String): String =
        resources.getString(R.string.grants_configure_title, capabilityLabel)

    val unavailableCapabilityNotice: String = resources.getString(R.string.grants_unavailable_capability_notice)
    val serverReadOnlySyncNotice: String = resources.getString(R.string.grants_server_read_only_sync_notice)
    val serverNoSyncSaveLocalNotice: String = resources.getString(R.string.grants_server_no_sync_save_local_notice)
    val durationHeading: String = resources.getString(R.string.grants_duration_heading)
    val deviceNoOnceNotice: String = resources.getString(R.string.grants_device_no_once_notice)
    val duringTaskUnavailableNotice: String = resources.getString(R.string.grants_during_task_unavailable_notice)

    fun denyAllRequestsNotice(capabilityLabel: String): String =
        resources.getString(R.string.grants_deny_all_requests_notice, capabilityLabel)

    val customDurationLabel: String = resources.getString(R.string.grants_custom_duration_label)
    val confirmationHeading: String = resources.getString(R.string.grants_confirmation_heading)
    val allowedOperationsHeading: String = resources.getString(R.string.grants_allowed_operations_heading)
    val legacyOpsOnlyNotice: String = resources.getString(R.string.grants_legacy_ops_only_notice)
    val confirmReminderCancelSeparately: String =
        resources.getString(R.string.grants_confirm_reminder_cancel_separately)
    val confirmDeleteSeparately: String = resources.getString(R.string.grants_confirm_delete_separately)
    val autoReminderCancelNotice: String = resources.getString(R.string.grants_auto_reminder_cancel_notice)
    val autoDeleteNotice: String = resources.getString(R.string.grants_auto_delete_notice)
    val scopeHeading: String = resources.getString(R.string.grants_scope_heading)
    val allowAllVisibleCalendars: String = resources.getString(R.string.grants_allow_all_visible_calendars)
    val grantCalendarReadFirstHint: String = resources.getString(R.string.grants_grant_calendar_read_first_hint)
    val selectedCalendarsReadOnlyNotice: String =
        resources.getString(R.string.grants_selected_calendars_read_only_notice)

    fun switchToWritableCalendar(label: String): String =
        resources.getString(R.string.grants_switch_to_writable_calendar, label)

    val noWritableCalendarNotice: String = resources.getString(R.string.grants_no_writable_calendar_notice)
    val allowRecurringReminders: String = resources.getString(R.string.grants_allow_recurring_reminders)

    fun healthReadHeader(
        selected: Int,
        total: Int,
    ): String = resources.getString(R.string.grants_health_read_header, selected, total)

    fun healthWriteHeader(
        selected: Int,
        total: Int,
    ): String = resources.getString(R.string.grants_health_write_header, selected, total)

    val clearAll: String = resources.getString(R.string.grants_clear_all)
    val selectAll: String = resources.getString(R.string.grants_select_all)
    val addOrChangeFolder: String = resources.getString(R.string.grants_add_or_change_folder)
    val pickFolderTitle: String = resources.getString(R.string.grants_pick_folder_title)
    val pickFolderStatus: String = resources.getString(R.string.grants_pick_folder_status)
    val pickFolderDetail: String = resources.getString(R.string.grants_pick_folder_detail)
    val systemPermissionsHeading: String = resources.getString(R.string.grants_system_permissions_heading)
    val backgroundHeading: String = resources.getString(R.string.grants_background_heading)
    val allowBackground: String = resources.getString(R.string.grants_allow_background)
    val allowScreenLocked: String = resources.getString(R.string.grants_allow_screen_locked)
    val requireBackgroundFirst: String = resources.getString(R.string.grants_require_background_first)
    val revoke: String = resources.getString(R.string.grants_revoke)
    val cancel: String = resources.getString(R.string.grants_cancel)
    val saveGrant: String = resources.getString(R.string.grants_save_grant)

    // Runtime permission status & Calendar OS permission items
    fun runtimeStatus(state: RuntimePermissionState): String =
        when (state) {
            RuntimePermissionState.GRANTED -> resources.getString(R.string.grants_runtime_granted)
            RuntimePermissionState.NOT_REQUESTED -> resources.getString(R.string.grants_runtime_not_requested)
            RuntimePermissionState.DENIED_RETRYABLE -> resources.getString(R.string.grants_runtime_denied_retryable)
            RuntimePermissionState.PERMANENTLY_DENIED -> resources.getString(R.string.grants_runtime_permanently_denied)
            RuntimePermissionState.UNAVAILABLE -> resources.getString(R.string.grants_runtime_unavailable)
        }

    val calendarReadTitle: String = resources.getString(R.string.grants_calendar_read_title)
    val calendarWriteTitle: String = resources.getString(R.string.grants_calendar_write_title)

    fun calendarReadDetail(state: RuntimePermissionState): String =
        when (state) {
            RuntimePermissionState.GRANTED -> resources.getString(R.string.grants_calendar_read_detail_granted)
            RuntimePermissionState.PERMANENTLY_DENIED ->
                resources.getString(R.string.grants_calendar_read_detail_perm_denied)
            RuntimePermissionState.DENIED_RETRYABLE ->
                resources.getString(R.string.grants_calendar_read_detail_retryable)
            else -> resources.getString(R.string.grants_calendar_read_detail_default)
        }

    fun calendarReadAction(state: RuntimePermissionState): String? =
        when (state) {
            RuntimePermissionState.GRANTED -> null
            RuntimePermissionState.PERMANENTLY_DENIED ->
                resources.getString(R.string.grants_calendar_read_action_settings)
            RuntimePermissionState.DENIED_RETRYABLE ->
                resources.getString(R.string.grants_calendar_read_action_retryable)
            else -> resources.getString(R.string.grants_calendar_read_action_default)
        }

    val calendarReadFallback: String = resources.getString(R.string.grants_calendar_read_fallback)

    fun calendarWriteDetail(state: RuntimePermissionState): String =
        when (state) {
            RuntimePermissionState.GRANTED -> resources.getString(R.string.grants_calendar_write_detail_granted)
            RuntimePermissionState.PERMANENTLY_DENIED ->
                resources.getString(R.string.grants_calendar_write_detail_perm_denied)
            RuntimePermissionState.DENIED_RETRYABLE ->
                resources.getString(R.string.grants_calendar_write_detail_retryable)
            else -> resources.getString(R.string.grants_calendar_write_detail_default)
        }

    fun calendarWriteAction(state: RuntimePermissionState): String? =
        when (state) {
            RuntimePermissionState.GRANTED -> null
            RuntimePermissionState.PERMANENTLY_DENIED ->
                resources.getString(R.string.grants_calendar_write_action_settings)
            RuntimePermissionState.DENIED_RETRYABLE ->
                resources.getString(R.string.grants_calendar_write_action_retryable)
            else -> resources.getString(R.string.grants_calendar_write_action_default)
        }

    val calendarWriteFallback: String = resources.getString(R.string.grants_calendar_write_fallback)
}

internal val HermesLocale.mobileGrantLabels: MobileGrantPolicyLabels
    @Composable get() {
        val localizedContext = LocalLocalizedContext.current
        val localized =
            if (this == LocalHermesLocale.current && localizedContext != null) {
                localizedContext.resources
            } else {
                val baseContext = LocalContext.current
                val config = LocalConfiguration.current
                remember(baseContext, this, config) { baseContext.forHermesLocale(this).resources }
            }
        return remember(this, localized) { MobileGrantPolicyLabels(this, localized) }
    }

internal fun HermesLocale.mobileGrantLabels(context: Context): MobileGrantPolicyLabels =
    MobileGrantPolicyLabels(this, context)
