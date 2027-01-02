package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/** This chat action is scoped to a single original result, even when another item arrives. */
internal class MobileReceiptFocus(
    val row: ReviewableReceipt,
    val subject: MobileGrantSubject,
    private val authentication: Long,
    private val grantEpoch: Long,
    private val visible: suspend () -> Boolean = { true },
    private val ownerAvailable: () -> Boolean,
) {
    suspend fun checkVisible() = check(visible())

    fun current(
        live: MobileGrantSubject,
        auth: Long,
        epoch: Long?,
    ): Boolean =
        subject.matches(live) &&
            row.deviceId == live.deviceId &&
            row.profile == live.botProfile &&
            auth == authentication &&
            epoch == grantEpoch &&
            ownerAvailable()

    fun result(report: MobileReceiptVerificationReport): MobileReceiptVerificationStatus {
        val item = report.items.single()
        check(report.deviceId == row.deviceId && item.deviceId == row.deviceId && item.receiptId == row.id)
        return item.status
    }
}

internal enum class ReceiptPrompt { Pending, Checking, Retry, Login, Denied, Unverified, Confirm, Closing, Checked, Closed, Partial }

internal fun HermesLocale.receiptText(
    zh: String,
    en: String,
    ar: String,
): String =
    when (this) {
        HermesLocale.ZH_CN -> zh
        HermesLocale.AR -> ar
        else -> en
    }

@StringRes
internal fun receiptStatusRes(stage: ReceiptPrompt): Int =
    when (stage) {
        ReceiptPrompt.Pending -> R.string.chat_misc_receipt_pending
        ReceiptPrompt.Checking -> R.string.chat_misc_receipt_checking
        ReceiptPrompt.Retry -> R.string.chat_misc_receipt_retry
        ReceiptPrompt.Login -> R.string.chat_misc_receipt_login
        ReceiptPrompt.Denied -> R.string.chat_misc_receipt_denied
        ReceiptPrompt.Unverified, ReceiptPrompt.Confirm -> R.string.chat_misc_receipt_unverified
        ReceiptPrompt.Closing -> R.string.chat_misc_receipt_closing
        ReceiptPrompt.Checked -> R.string.chat_misc_receipt_checked
        ReceiptPrompt.Closed -> R.string.chat_misc_receipt_closed
        ReceiptPrompt.Partial -> R.string.chat_misc_receipt_partial
    }

internal fun receiptStatus(
    resources: Resources,
    stage: ReceiptPrompt,
): String = resources.getString(receiptStatusRes(stage))

internal fun receiptTitle(
    context: Context,
    locale: HermesLocale,
    label: String,
    focus: MobileReceiptFocus,
    entries: List<MobileExecutionLedgerEntry>,
    position: Int,
    count: Int,
): String {
    val entry = entries.singleOrNull { it.subject.matches(focus.subject) && it.requestId == focus.row.id && it.status.terminal }
    val language = locale.toJavaLocale() ?: Locale.getDefault()
    return buildList {
        add(locale.isolateTitle(sanitizeBubbleApprovalText(label).replace('\n', ' ')))
        if (entry != null) {
            add(localizedMobileOperation(context, entry.actionName, locale))
            val instant = Instant.ofEpochMilli(entry.startedAtWallMs).atZone(ZoneId.systemDefault())
            add(locale.isolateTitle(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(language).format(instant)))
        }
        if (count > 1) add(locale.isolateTitle(String.format(language, "%d/%d", position, count)))
    }.joinToString(" · ")
}

private suspend fun dismissChatReceipt(
    context: Context,
    account: DashboardAccount,
    store: MobileGrantStore,
    focus: MobileReceiptFocus,
): ReceiptPrompt =
    withContext(Dispatchers.IO) {
        val subject = focus.subject
        val profile = subject.botProfile
        val binding = existingMobileBinding(account.storage, profile, previous = false)
        val log = MobileReceiptLog(context, account.storage, profile)
        currentCoroutineContext().ensureActive()
        val live = MobileGrantSubject(account.api.origin.toString(), account.storage.identity, binding.id, profile)
        focus.checkVisible()
        check(focus.current(live, account.api.nativeGateway.authenticationGeneration, store.sessionEpochFor(live)))
        check(log.dismissReviewed(binding, focus.row))
        // Preserve the manual dismissal fence and only resolve the corresponding device write.
        var recorded = true
        try {
            store.recordRevokedRequests(subject, listOf(focus.row.id))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            recorded = false
        }
        val ledger = MobileEffectLedger(context, account.storage, profile)
        val key = binding.effectKeyForRequestId(profile, focus.row.id)
        if (ledger.unconfirmed == key) {
            if (ledger.settle(key)) MobileRegistration.notifyChanged() else recorded = false
        }
        if (recorded) ReceiptPrompt.Closed else ReceiptPrompt.Partial
    }

@Composable
internal fun MobileChatReceiptBanner(
    account: DashboardAccount,
    profile: String,
    label: String,
    store: MobileGrantStore,
    phone: PhoneLock,
    entries: List<MobileExecutionLedgerEntry>,
    reviewScope: CoroutineScope,
    visible: () -> Boolean,
    notice: (String) -> Unit,
) {
    if (!visible() || !account.api.hasSession()) return
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val locale = LocalHermesLocale.current
    val localizedResources = remember(context, locale, configuration) { context.forHermesLocale(locale).resources }
    val revision by MobileRegistration.revision.collectAsState()
    val log = remember(account, profile, revision) { MobileReceiptLog(context, account.storage, profile) }
    val rows = remember(log) { log.reviewable() }
    if (rows.isEmpty()) return
    var chosen by remember(account, profile) { mutableStateOf<ReviewableReceipt?>(null) }
    val displayed = chosen
    val index = rows.indexOfFirst { it == displayed }.coerceAtLeast(0)
    val row = rows[index]
    val subject = MobileGrantSubject(account.api.origin.toString(), account.storage.identity, row.deviceId, profile)
    var grants by remember(store, subject) { mutableLongStateOf(0L) }
    DisposableEffect(store, subject) {
        val handle =
            store.addListener { changed ->
                if (changed == null || changed.matches(subject)) grants++
            }
        onDispose { handle.close() }
    }
    val epoch = remember(store, subject, grants, revision) { store.sessionEpochFor(subject) }
    val gateway = account.api.nativeGateway
    val auth = gateway.authenticationGeneration
    val access = gateway.phoneProfileAccess(profile)
    if (!access.current || DashboardSessions.currentAccount() !== account || store.isRetired(subject)) return
    key(account, row, epoch, auth, access, reviewScope) {
        val card = rememberCoroutineScope()
        val activeChat by rememberUpdatedState(visible)

        fun visibleNow() = lifecycle.currentState == Lifecycle.State.RESUMED && activeChat()
        val focus =
            remember {
                MobileReceiptFocus(row, subject, auth, epoch, visible = {
                    withContext(Dispatchers.Main.immediate) { visibleNow() }
                }) {
                    reviewScope.isActive &&
                        phone.unlocked() &&
                        DashboardSessions.currentAccount() === account &&
                        account.api.hasSession() &&
                        access.current &&
                        !store.isRetired(subject)
                }
            }
        var stage by remember { mutableStateOf(ReceiptPrompt.Pending) }
        val shown = stage
        val busy = stage == ReceiptPrompt.Checking || stage == ReceiptPrompt.Closing
        val canCheck = !busy && stage != ReceiptPrompt.Confirm

        fun current() = visibleNow() && focus.current(subject, gateway.authenticationGeneration, store.sessionEpochFor(subject))

        fun canAct() = card.isActive && shown == stage && displayed == chosen && current() && rows == log.reviewable()

        fun submit(close: Boolean) {
            if (busy || close != (shown == ReceiptPrompt.Confirm) || !canAct()) return
            stage = if (close) ReceiptPrompt.Closing else ReceiptPrompt.Checking
            reviewScope.launch {
                val result =
                    try {
                        if (close) {
                            dismissChatReceipt(context, account, store, focus)
                        } else {
                            val session =
                                MobileSharingSession(
                                    context = context,
                                    account = account,
                                    profile = profile,
                                    calendar = null,
                                    source = LocalCalendarSource(context),
                                    phone = phone,
                                    grantStore = store,
                                )
                            when (focus.result(session.verifyPending(focus))) {
                                MobileReceiptVerificationStatus.VERIFIED_SETTLED -> ReceiptPrompt.Checked
                                MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE -> ReceiptPrompt.Unverified
                                MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED -> ReceiptPrompt.Retry
                            }
                        }
                    } catch (cancel: CancellationException) {
                        if (current()) stage = ReceiptPrompt.Retry
                        throw cancel
                    } catch (error: Exception) {
                        when (sharingAvailabilityFailure(error)) {
                            SharingAvailability.LoginRequired -> ReceiptPrompt.Login
                            SharingAvailability.Denied -> ReceiptPrompt.Denied
                            else -> ReceiptPrompt.Retry
                        }
                    }
                if (!current()) return@launch
                when (result) {
                    ReceiptPrompt.Checked, ReceiptPrompt.Closed, ReceiptPrompt.Partial -> notice(receiptStatus(localizedResources, result))
                    else -> if (row in log.reviewable()) stage = result
                }
            }
        }
        val title = receiptTitle(context, locale, label, focus, entries, index + 1, rows.size)
        val closeLabel = localizedResources.getString(R.string.chat_misc_receipt_dismiss_action)
        HermesStateBanner(
            title = title,
            subtitle = receiptStatus(localizedResources, stage),
            icon = HermesIcon.Phone,
            tone = HermesStateTone.Warn,
            modifier = Modifier.testTag("mobile-chat-receipt").semantics { liveRegion = LiveRegionMode.Polite },
            actions =
                buildList {
                    val checkLabel = localizedResources.getString(R.string.chat_misc_receipt_check_action)
                    add(HermesBannerAction(checkLabel, enabled = canCheck) { submit(false) })
                    if (stage == ReceiptPrompt.Unverified) {
                        val reviewed = localizedResources.getString(R.string.chat_misc_receipt_reviewed_action)
                        add(HermesBannerAction(reviewed) { if (canAct()) stage = ReceiptPrompt.Confirm })
                    }
                    if (rows.size > 1) {
                        val next = localizedResources.getString(R.string.chat_misc_receipt_next_action)
                        add(
                            HermesBannerAction(next, enabled = canCheck) {
                                if (canCheck && canAct()) chosen = rows[(index + 1) % rows.size]
                            },
                        )
                    }
                },
        )
        if (stage == ReceiptPrompt.Confirm) {
            SelfAppControlGuard.ProtectScreen()
            val impact = localizedResources.getString(R.string.chat_misc_receipt_confirm_impact)
            SettingsConfirmDialog(
                title = localizedResources.getString(R.string.chat_misc_receipt_confirm_title),
                impact = "$title\n\n$impact",
                confirmLabel = closeLabel,
                cancelLabel = localizedResources.getString(R.string.chat_misc_receipt_cancel),
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                onConfirm = { submit(true) },
                onDismiss = { if (stage == ReceiptPrompt.Confirm) stage = ReceiptPrompt.Unverified },
            )
        }
    }
}
