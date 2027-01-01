package app.hermes.android

import android.content.Context
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId

internal fun mobileReminderMatchesLocalPreCheck(
    record: MobileReminderRecord?,
    expectedLogin: PhoneReminderLogin,
    now: Long,
    permitsRoster: (owner: String, id: String) -> Boolean?,
    needsCancellationReview: Boolean = false,
): Boolean {
    if (needsCancellationReview) return false
    if (record == null || !record.recent(now)) return false
    val profile = record.item.profile ?: return false
    if (record.item.owner != mobileReminderOwner(expectedLogin.identity, profile)) return false
    if (record.item.phoneLogin != expectedLogin.epoch) return false
    return permitsRoster(record.item.owner, record.item.id) != false
}

internal fun mobileReminderLoginEpochAllowed(
    itemPhoneLogin: String?,
    isLocalPhone: Boolean,
    publishedEpoch: String?,
    expectedColdEpoch: String? = null,
): Boolean {
    if (expectedColdEpoch != null && publishedEpoch != expectedColdEpoch) return false
    if (itemPhoneLogin != null) {
        return isLocalPhone && publishedEpoch == itemPhoneLogin
    }
    // Local phone accounts must pin every reminder to a specific login epoch.
    // Remote accounts keep phoneLogin == null and continue working.
    return !isLocalPhone
}

@Composable
internal fun MobileReminderReviewDialog(
    id: String,
    dashboard: DashboardSessions,
    phone: PhoneLock,
    reminders: MobileReminders,
    context: Context,
    onFinish: () -> Unit,
    recover: suspend (PhoneReminderLogin, (PhoneStartupPhase) -> Unit) -> Boolean = { login, onPhase ->
        recoverSavedPhoneLogin(context, dashboard, login, onPhase)
    },
) {
    var retry by remember { mutableIntStateOf(0) }
    var message by remember(retry) { mutableStateOf("正在核对原账号和 Bot…") }
    var details by remember(retry) { mutableStateOf<String?>(null) }
    var activeAccount by remember { mutableStateOf(dashboard.account) }
    var canRetryColdRecovery by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(retry, details, dashboard.account) {
        canRetryColdRecovery =
            if (details == null && dashboard.account == null) {
                withContext(Dispatchers.IO) { dashboard.coldReminderRecoveryLogin() != null }
            } else {
                false
            }
    }
    DisposableEffect(phone, onFinish) {
        val lock = phone.observe(onFinish)
        onDispose { lock.close() }
    }
    DisposableEffect(activeAccount, onFinish) {
        val detach = activeAccount?.attachView(onFinish)
        onDispose { detach?.invoke() }
    }
    LaunchedEffect(retry) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                if (!phone.unlocked()) {
                    onFinish()
                    return@repeatOnLifecycle
                }
                var expectedColdLogin: PhoneReminderLogin? = null
                val initialAccount = dashboard.account
                val current =
                    if (initialAccount != null) {
                        activeAccount = initialAccount
                        initialAccount
                    } else {
                        val expectedLogin =
                            dashboard.coldReminderRecoveryLogin()
                                ?: throw IllegalStateException("cold_ineligible")
                        expectedColdLogin = expectedLogin
                        val preCheckNow = System.currentTimeMillis()
                        val preAllowed =
                            withContext(Dispatchers.IO) {
                                val preRecord = reminders.review(id)
                                val preRoster = MobileReminderRoster(context, expectedLogin.identity)
                                mobileReminderMatchesLocalPreCheck(
                                    record = preRecord,
                                    expectedLogin = expectedLogin,
                                    now = preCheckNow,
                                    needsCancellationReview = preRoster.needsCancellationReview(),
                                    permitsRoster = { owner, reminderId ->
                                        preRoster.permits(owner, reminderId)
                                    },
                                )
                            }
                        if (!phone.unlocked()) {
                            onFinish()
                            return@repeatOnLifecycle
                        }
                        check(preAllowed)
                        try {
                            recover(expectedLogin) { phase ->
                                message = phase.label
                            }
                        } catch (failure: GatewayIssue) {
                            if (failure.reason != "changed") throw failure
                        }
                        if (!phone.unlocked()) {
                            onFinish()
                            return@repeatOnLifecycle
                        }
                        val recovered = dashboard.account
                        check(
                            recovered != null &&
                                recovered.api.phone != null &&
                                recovered.storage.identity == expectedLogin.identity &&
                                dashboard.livePhoneReminderLogin() === expectedLogin,
                        )
                        activeAccount = recovered
                        recovered
                    }
                check(dashboard.account === current && phone.unlocked())
                val record = requireNotNull(withContext(Dispatchers.IO) { reminders.review(id) })
                val profile = requireNotNull(record.item.profile)
                check(record.item.owner == mobileReminderOwner(current, profile))
                check(
                    mobileReminderLoginEpochAllowed(
                        itemPhoneLogin = record.item.phoneLogin,
                        isLocalPhone = current.api.phone != null,
                        publishedEpoch = dashboard.livePhoneReminderLogin()?.epoch,
                        expectedColdEpoch = expectedColdLogin?.epoch,
                    ),
                )
                val grant = current.verifyReminderBot(profile)
                val rosterAllowed =
                    withContext(Dispatchers.IO) {
                        val roster = MobileReminderRoster(context, current.storage.identity)
                        !roster.needsCancellationReview() &&
                            roster.permits(record.item.owner, record.item.id) != false
                    }
                check(rosterAllowed)
                val now = System.currentTimeMillis()
                check(
                    record.recent(now) &&
                        grant.current &&
                        dashboard.account === current &&
                        phone.unlocked() &&
                        mobileReminderLoginEpochAllowed(
                            itemPhoneLogin = record.item.phoneLogin,
                            isLocalPhone = current.api.phone != null,
                            publishedEpoch = dashboard.livePhoneReminderLogin()?.epoch,
                            expectedColdEpoch = expectedColdLogin?.epoch,
                        ),
                )
                details =
                    "${current.api.origin} · $profile\n\n${record.summary(
                        ZoneId.systemDefault(),
                    )}"
                withTimeoutOrNull(record.closedAt + MOBILE_REMINDER_RETENTION - now) {
                    grant.awaitRevocation()
                }
                message = "提醒已过期或权限已变化。"
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message =
                    "无法核对这条提醒。请在原账号中检查 Bot 权限和网络，" +
                    "或到“日历、位置与提醒”查看最近 24 小时的记录。"
            } finally {
                details = null
            }
        }
    }
    AlertDialog(
        onDismissRequest = onFinish,
        title = { Text("应用提醒") },
        text = {
            Text(
                details ?: message,
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = { TextButton(onClick = onFinish) { Text("关闭") } },
        dismissButton = {
            if (details == null && (dashboard.account != null || canRetryColdRecovery)) {
                TextButton(onClick = { retry++ }) { Text("重新核对") }
            }
        },
    )
}

/** The notification passes only a random id. Never reveal the label before verifying the original Bot. */
class MobileReminderActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val id = MobileReminderNotifications.reviewId(intent) ?: return finish()
        val phone = AndroidPhoneLock(this)
        if (!phone.unlocked()) return finish()
        val dashboard = DashboardSessions.get(this)
        val reminders = MobileReminders(this)
        setContent {
            ProvideActivityHermesLocale {
                HermesAppTheme(remember { HermesThemePreferences.create(applicationContext) }) {
                    MobileReminderReviewDialog(
                        id = id,
                        dashboard = dashboard,
                        phone = phone,
                        reminders = reminders,
                        context = applicationContext,
                        onFinish = ::finish,
                    )
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        finish()
    }
}
