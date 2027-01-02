package app.hermes.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId

internal class MobileActionConsent {
    private class Request(
        val review: MobileActionReview,
        val decision: CompletableDeferred<Boolean> = CompletableDeferred(),
    )

    private var pending by mutableStateOf<Request?>(null)

    fun stop() {
        pending?.decision?.complete(false)
        pending = null
    }

    suspend fun confirm(review: MobileActionReview): Boolean {
        check(pending == null)
        val request = Request(review)
        pending = request
        return try {
            request.decision.await()
        } finally {
            if (pending === request) pending = null
        }
    }

    @Composable
    fun Dialog(
        host: String,
        profile: String,
    ) {
        val request = pending ?: return
        SelfAppControlGuard.ProtectScreen()
        val context = LocalContext.current
        val locale = LocalHermesLocale.current
        val config = LocalConfiguration.current
        val localized = remember(context, locale, config) { context.forHermesLocale(locale) }
        val seconds = secondsRemaining(request.review.deadline)
        SettingsConfirmDialog(
            title = request.review.title,
            confirmLabel = localized.getString(R.string.sharing_action_allow_once_countdown, seconds),
            cancelLabel = localized.getString(R.string.sharing_action_deny),
            confirmEnabled = seconds > 0L,
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            body = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    val otherChats = localized.getString(R.string.sharing_action_other_chats_notice)
                    Text("$host · $profile\n$otherChats\n${request.review.details}")
                }
            },
            onConfirm = { request.decision.complete(true) },
            onDismiss = { request.decision.complete(false) },
        )
    }
}

@Composable
internal fun MobileActionControls(
    enabled: Boolean,
    checking: Boolean = false,
    select: (MobileActionScope) -> Unit,
) {
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val config = LocalConfiguration.current
    val localized = remember(context, locale, config) { context.forHermesLocale(locale) }
    val resume = rememberProfileResumeRevision()
    val scope = rememberCoroutineScope()
    val reminders = remember(context) { MobileReminders(context) }
    var message by remember { mutableStateOf<String?>(null) }
    var calendars by remember(resume, enabled) {
        mutableStateOf<List<WritableCalendar>>(emptyList())
    }
    var reading by remember(resume, enabled) { mutableStateOf(false) }
    var readAfterGrant by remember { mutableStateOf(false) }
    var permissionsChanged by remember { mutableIntStateOf(0) }
    val notifications =
        remember(resume, permissionsChanged) {
            notificationAvailable(context, MOBILE_REMINDER_CHANNEL)
        }
    val precise = remember(resume, permissionsChanged) { reminders.exactAllowed() }

    fun load() {
        if (reading || !enabled) return
        reading = true
        scope.launch {
            try {
                calendars = withContext(Dispatchers.IO) { context.writableMobileCalendars() }
                message =
                    if (calendars.isEmpty()) {
                        localized.getString(R.string.sharing_writable_calendar_none)
                    } else {
                        null
                    }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = localized.getString(R.string.sharing_writable_calendar_check_failed)
            } finally {
                reading = false
            }
        }
    }
    val calendarRequest =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (context.canWriteMobileCalendar()) {
                readAfterGrant = true
            } else {
                message = localized.getString(R.string.sharing_writable_calendar_permission_denied)
            }
        }
    LaunchedEffect(readAfterGrant, enabled, checking) {
        if (readAfterGrant && !checking) {
            readAfterGrant = false
            if (enabled && context.canWriteMobileCalendar()) load()
        }
    }
    val notificationRequest =
        rememberNotificationRequest(MOBILE_REMINDER_CHANNEL) {
            permissionsChanged++
            message =
                localized.getString(
                    if (it) {
                        R.string.sharing_reminder_notification_allowed
                    } else {
                        R.string.sharing_reminder_notification_denied
                    },
                )
        }
    SettingsSectionHeader(localized.getString(R.string.sharing_per_action_section_title))
    if (enabled) {
        Text(
            localized.getString(R.string.sharing_per_action_section_hint),
            style = MaterialTheme.typography.bodySmall,
        )
    }
    OutlinedButton(enabled = enabled && !reading, onClick = {
        if (context.canWriteMobileCalendar()) {
            load()
        } else {
            calendarRequest.launch(
                arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
            )
        }
    }) { Text(localized.getString(R.string.sharing_select_writable_calendar)) }
    for (calendar in calendars) {
        OutlinedButton(enabled = enabled, onClick = {
            select(MobileActionScope(calendar))
        }) { Text(calendar.label) }
    }
    Text(
        localized.getString(R.string.sharing_reminder_app_notice),
        style = MaterialTheme.typography.bodySmall,
    )
    Text(
        localized.getString(R.string.sharing_reminder_account_notice),
        style = MaterialTheme.typography.bodySmall,
    )
    if (enabled && !notifications) {
        TextButton(onClick = {
            reminders.prepareChannel()
            notificationRequest()
        }) { Text(localized.getString(R.string.sharing_reminder_allow_notifications)) }
    } else if (enabled && !precise) {
        TextButton(onClick = {
            try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.parse("package:${context.packageName}"),
                    ),
                )
            } catch (_: Exception) {
                message = localized.getString(R.string.sharing_exact_alarm_settings_unavailable)
            }
        }) { Text(localized.getString(R.string.sharing_reminder_check_exact_alarm)) }
    }
    OutlinedButton(enabled = enabled && notifications && precise, onClick = {
        reminders.prepareChannel()
        if (reminders.permitted()) {
            select(MobileActionScope())
        } else {
            message = localized.getString(R.string.sharing_reminder_unavailable_retry)
        }
    }) { Text(localized.getString(R.string.sharing_receive_reminders_and_timers)) }
    if (enabled && (!notifications || !precise)) {
        TextButton(onClick = {
            try {
                context.startActivity(Intent(AlarmClock.ACTION_SHOW_TIMERS))
            } catch (_: Exception) {
                message = localized.getString(R.string.sharing_system_timer_unavailable)
            }
        }) { Text(localized.getString(R.string.sharing_set_in_system_clock)) }
    }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

/** A retry checks the on-device cancellation log. It never signs in, renews a reminder or restores access. */
internal fun retryReminderCancellation(
    current: () -> Boolean,
    retry: (() -> Unit) -> Boolean,
    needsReview: () -> Boolean,
): Boolean =
    withReminderStorageCheck {
        check(current())
        var verified = false
        val saved =
            retry {
                check(current())
                verified = true
            }
        saved && verified && current() && !needsReview() && current()
    } == true

internal fun reminderRetryFailed(
    context: Context,
    locale: HermesLocale,
): String = context.forHermesLocale(locale).getString(R.string.sharing_reminder_retry_failed)

internal fun otherAccountReminderWarning(
    context: Context,
    locale: HermesLocale,
): String = context.forHermesLocale(locale).getString(R.string.sharing_other_account_reminder_warning)

private fun reminderReviewUnavailable(
    context: Context,
    locale: HermesLocale,
): String = context.forHermesLocale(locale).getString(R.string.sharing_reminder_review_unavailable)

@Composable
private fun ReminderReviewNotice(text: String) {
    SettingsNoticeCard(
        text = text,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        tone = HermesBadgeTone.Warning,
    )
}

@Composable
internal fun MobileReminderCancellationReview(
    account: DashboardAccount? = null,
    includeExit: Boolean = false,
) {
    if (DashboardSessions.publishedReminderAccount !== account || account?.signedInForReminders() == false) return
    val identity = account?.storage?.identity
    val exits = if (includeExit) DashboardSessions.pendingReminderExits else null
    val exit = exits?.forOwner(identity)
    val other = exits?.hasOther(identity) == true
    val locale = LocalHermesLocale.current
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val localized = remember(context, locale, config) { context.forHermesLocale(locale) }
    val owner = identity ?: exit?.identity
    if (owner == null) {
        if (other) ReminderReviewNotice(otherAccountReminderWarning(context, locale))
        return
    }
    val dashboard = remember(context) { DashboardSessions.get(context) }
    val phone = remember(context) { AndroidPhoneLock(context) }
    val resume = rememberProfileResumeRevision()
    key(account, exit) {
        val scope = rememberCoroutineScope()
        var review by remember { mutableStateOf(exit?.unconfirmed == true) }
        var retrying by remember { mutableStateOf(false) }
        var failed by remember { mutableStateOf(false) }
        var revision by remember { mutableIntStateOf(0) }
        val roster = remember(context, resume) { withReminderStorageCheck { MobileReminderRoster(context, owner) } }

        fun current() =
            dashboard.account === account &&
                account?.signedInForReminders() != false &&
                (!includeExit || DashboardSessions.pendingReminderExits?.forOwner(identity) === exit)

        DisposableEffect(roster) {
            val observer = withReminderStorageCheck { roster?.observeCancellations { revision++ } }
            onDispose { observer?.close() }
        }
        LaunchedEffect(resume, revision) {
            if (!current()) return@LaunchedEffect
            val pending = withContext(Dispatchers.IO) { roster?.needsCancellationReview() != false }
            if (!current()) return@LaunchedEffect
            review = pending || exit?.unconfirmed == true || retrying || failed
        }
        if (current() && review) {
            ReminderReviewNotice(
                when {
                    failed -> reminderRetryFailed(context, locale)
                    roster == null && exit == null -> reminderReviewUnavailable(context, locale)
                    else -> reminderCancellationWarning(context, locale)
                },
            )
            TextButton(
                enabled = !retrying,
                onClick = {
                    if (retrying || !current()) return@TextButton
                    retrying = true
                    scope.launch {
                        try {
                            val saved =
                                withContext(Dispatchers.IO) {
                                    val target =
                                        roster ?: withReminderStorageCheck { MobileReminderRoster(context, owner) }
                                            ?: return@withContext false
                                    retryReminderCancellation(
                                        current = { current() && phone.unlocked() },
                                        retry = { verify -> MobileReminders(context).retryCancellationReview(target, verify) },
                                        needsReview = target::needsCancellationReview,
                                    )
                                }
                            if (current()) {
                                failed = !saved
                                review = !saved
                                if (exit != null) dashboard.finishReminderExit(exit, saved)
                            }
                        } finally {
                            retrying = false
                        }
                    }
                },
            ) { Text(localized.getString(R.string.parity_action_retry)) }
        } else if (other && current()) {
            ReminderReviewNotice(otherAccountReminderWarning(context, locale))
        }
    }
}

/** Manual cancellation remains local and available even without a working connector. */
@Composable
internal fun MobileReminderList(
    account: DashboardAccount,
    profile: String,
    verified: PhoneProfileAccess?,
) {
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val config = LocalConfiguration.current
    val localized = remember(context, locale, config) { context.forHermesLocale(locale) }
    val owner = remember(account, profile) { mobileReminderOwner(account, profile) }
    val reminders = remember(context) { MobileReminders(context) }
    val scope = rememberCoroutineScope()
    val resume = rememberProfileResumeRevision()
    val dashboard = remember(context) { DashboardSessions.get(context) }
    val phone = remember(context) { AndroidPhoneLock(context) }
    val roster = remember(account, resume) { withReminderStorageCheck { MobileReminderRoster(context, account.storage.identity) } }
    var snapshot by remember(owner, resume) { mutableStateOf(MobileReminderSnapshot()) }
    var readFailed by remember(owner, resume) { mutableStateOf(false) }
    var access by remember(owner, resume, verified) { mutableStateOf(verified) }
    var checking by remember(owner, resume, verified) { mutableStateOf(false) }
    var selected by remember(owner, resume) { mutableStateOf<String?>(null) }
    var revision by remember(owner) { mutableIntStateOf(0) }
    var problem by remember(owner) { mutableStateOf<String?>(null) }

    fun current() = dashboard.account === account && account.signedInForReminders()
    DisposableEffect(reminders, roster, owner) {
        val observer = reminders.observe { revision++ }
        val cancellations = withReminderStorageCheck { roster?.observeCancellations { revision++ } }
        val lock =
            phone.observe {
                access = null
                selected = null
            }
        onDispose {
            observer.close()
            cancellations?.close()
            lock.close()
        }
    }
    LaunchedEffect(access) {
        val grant = access ?: return@LaunchedEffect
        grant.awaitRevocation()
        if (access === grant) {
            access = null
            selected = null
        }
    }
    LaunchedEffect(owner, resume, revision) {
        while (current()) {
            try {
                snapshot = withContext(Dispatchers.IO) { reminders.snapshot(owner) }
                readFailed = false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                snapshot = MobileReminderSnapshot()
                selected = null
                readFailed = true
                break
            }
            val now = System.currentTimeMillis()
            val elapsed = SystemClock.elapsedRealtime()
            val next =
                listOfNotNull(
                    snapshot.active.minOfOrNull { it.atMillis(now, elapsed) },
                    snapshot.awaitingDelivery.minOfOrNull { it.atMillis(now, elapsed) + MOBILE_REMINDER_RETENTION },
                    snapshot.recent.minOfOrNull { it.closedAt + MOBILE_REMINDER_RETENTION },
                ).minOrNull() ?: break
            delay((next - now).coerceIn(1_000L, 60_000L))
        }
    }
    if (!current()) return
    if (readFailed) {
        Text(reminderReviewUnavailable(context, locale), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { revision++ }) { Text(localized.getString(R.string.parity_action_retry)) }
        return
    }
    problem?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (snapshot.cancellable.isEmpty() && snapshot.recent.isEmpty()) return
    SettingsSectionHeader(localized.getString(R.string.sharing_local_reminders_header, profile))
    Text(account.api.origin.toString(), style = MaterialTheme.typography.bodySmall)
    val reveal = access?.current == true && phone.unlocked()
    if (!reveal) {
        Text(localized.getString(R.string.sharing_reminder_verify_hint))
        TextButton(enabled = !checking, onClick = {
            checking = true
            scope.launch {
                try {
                    check(current() && phone.unlocked())
                    val grant = account.verifyReminderBot(profile)
                    check(current() && phone.unlocked() && grant.current)
                    access = grant
                    problem = null
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    problem = localized.getString(R.string.sharing_reminder_verify_failed)
                } finally {
                    checking = false
                }
            }
        }) {
            Text(
                localized.getString(
                    if (checking) {
                        R.string.sharing_reminder_verifying
                    } else {
                        R.string.sharing_reminder_verify_button
                    },
                ),
            )
        }
    }
    for (item in snapshot.cancellable) {
        val presentation =
            item.cancelPresentation(
                revealed = reveal,
                unverified = item in snapshot.unverified,
                zone = ZoneId.systemDefault(),
                now = System.currentTimeMillis(),
                elapsed = SystemClock.elapsedRealtime(),
            )
        Text(presentation.rowText)
        TextButton(onClick = { selected = item.id }) { Text(presentation.buttonLabel) }
        if (selected == item.id) {
            SettingsConfirmDialog(
                title = presentation.dialogTitle,
                impact = presentation.dialogImpact,
                confirmLabel = localized.getString(R.string.sharing_reminder_confirm_cancel),
                cancelLabel = localized.getString(R.string.sharing_reminder_keep),
                destructive = true,
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                onConfirm = {
                    selected = null
                    scope.launch {
                        val cancelled =
                            try {
                                withContext(Dispatchers.IO) {
                                    val review = roster ?: MobileReminderRoster(context, account.storage.identity)
                                    reminders.cancelFromList(owner, item.id, review) {
                                        check(
                                            current() && phone.unlocked(),
                                        )
                                    }
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                false
                            }
                        problem =
                            if (cancelled) {
                                null
                            } else {
                                localized.getString(R.string.sharing_reminder_cancel_unconfirmed)
                            }
                        revision++
                    }
                },
                onDismiss = { selected = null },
            )
        }
    }
    if (reveal && snapshot.recent.isNotEmpty()) {
        SettingsSectionHeader(localized.getString(R.string.sharing_reminder_recent_header))
        for (row in snapshot.recent) {
            if (row.recent(System.currentTimeMillis())) Text(row.summary(ZoneId.systemDefault()))
        }
    }
}
