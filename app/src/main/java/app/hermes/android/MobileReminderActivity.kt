package app.hermes.android

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId

/** The notification passes only a random id. Never reveal the label before verifying the original Bot. */
class MobileReminderActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val id = MobileReminderNotifications.reviewId(intent) ?: return finish()
        val dashboard = DashboardSessions.get(this)
        val owner = dashboard.account
        val phone = AndroidPhoneLock(this)
        val reminders = MobileReminders(this)
        setContent {
            ProvideActivityHermesLocale {
                HermesAppTheme(remember { HermesThemePreferences.create(applicationContext) }) {
                    var retry by remember { mutableIntStateOf(0) }
                    var message by remember(retry) { mutableStateOf("正在核对原账号和 Bot…") }
                    var details by remember(retry) { mutableStateOf<String?>(null) }
                    DisposableEffect(Unit) {
                        val detach = owner?.attachView(::finish)
                        val lock = phone.observe(::finish)
                        onDispose {
                            detach?.invoke()
                            lock.close()
                        }
                    }
                    LaunchedEffect(retry) {
                        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                            try {
                                check(owner != null && dashboard.account === owner && phone.unlocked())
                                val record =
                                    requireNotNull(withContext(Dispatchers.IO) { reminders.review(id) })
                                val profile = requireNotNull(record.item.profile)
                                check(record.item.owner == mobileReminderOwner(owner, profile))
                                val grant = owner.verifyReminderBot(profile)
                                val now = System.currentTimeMillis()
                                check(
                                    record.recent(now) &&
                                        grant.current &&
                                        dashboard.account === owner &&
                                        phone.unlocked(),
                                )
                                details =
                                    "${owner.api.origin} · $profile\n\n${record.summary(
                                        ZoneId.systemDefault(),
                                    )}"
                                withTimeoutOrNull(record.closedAt + MOBILE_REMINDER_RETENTION - now) {
                                    grant.awaitRevocation()
                                }
                                message = "提醒已过期或权限已变化。"
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                message = "无法核对这条提醒。请在原账号中检查 Bot 权限和网络，或到“日历、位置与提醒”查看最近 24 小时的记录。"
                            } finally {
                                details = null
                            }
                        }
                    }
                    AlertDialog(
                        onDismissRequest = ::finish,
                        title = { Text("应用提醒") },
                        text = {
                            Text(
                                details ?: message,
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                            )
                        },
                        confirmButton = { TextButton(onClick = ::finish) { Text("关闭") } },
                        dismissButton = {
                            if (details == null && owner != null) {
                                TextButton(onClick = { retry++ }) { Text("重新核对") }
                            }
                        },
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
