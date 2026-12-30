package app.hermes.android

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.util.UUID

internal data class PhoneAssistDraft(
    val appLabel: String,
    val text: String,
    val truncated: Boolean = false,
    val pages: Int = 1,
    val action: PageTask = PageTask.Excerpt,
)

internal sealed interface PhoneAssistPage {
    data class Pick(
        val reply: String?,
        val action: PageTask = PageTask.Excerpt,
        val guide: GuideSource? = null,
    ) : PhoneAssistPage

    data class Preview(
        val draft: PhoneAssistDraft,
    ) : PhoneAssistPage {
        var edited: String = draft.text
        var action = draft.action
    }

    data class Return(
        val draft: PhoneAssistDraft,
    ) : PhoneAssistPage
}

internal class PhoneAssistTickets(
    private val elapsed: () -> Long,
) {
    private var token by mutableStateOf<String?>(null)
    private var page: PhoneAssistPage? = null
    private var expires = 0L

    fun issue(value: PhoneAssistPage): String =
        UUID.randomUUID().toString().also {
            token = it
            page = value
            expires = elapsed() + 10 * 60_000L
        }

    fun get(id: String?): PhoneAssistPage? {
        if (elapsed() >= expires) clear()
        return if (id != null && id == token) page else null
    }

    fun forget(id: String?) {
        if (id == token) clear()
    }

    fun restrict(policy: PhoneAssistPolicy) {
        if (page?.let(policy::permits) == false) clear()
    }

    fun clear() {
        page = null
        token = null
        expires = 0L
    }
}

internal const val PHONE_ASSIST_TOKEN = "app.hermes.android.PHONE_ASSIST_TOKEN"
private const val DRAFT_ACTION = "app.hermes.android.PHONE_ASSIST_DRAFT"

internal object PhoneAssist {
    private val tickets = PhoneAssistTickets(SystemClock::elapsedRealtime)

    fun policy(context: Context): PhoneAssistPolicy {
        val account = DashboardSessions.get(context).account
        return if (account != null && account.api.hasSession()) {
            PhoneAssistPolicy.load(account.storage.chatPreferences(context))
        } else {
            PhoneAssistPolicy()
        }
    }

    fun isServerAllowed(context: Context): Boolean = policy(context).enabled

    fun setServerAllowed(
        context: Context,
        enabled: Boolean,
    ) {
        val account = DashboardSessions.get(context).account ?: return
        update(context, account) { it.copy(enabled = enabled) }
    }

    fun update(
        context: Context,
        owner: DashboardAccount,
        change: (PhoneAssistPolicy) -> PhoneAssistPolicy,
    ) {
        if (DashboardSessions.get(context).account !== owner || !owner.api.hasSession()) return
        val prefs = owner.storage.chatPreferences(context)
        val next = change(PhoneAssistPolicy.load(prefs))
        tickets.restrict(next)
        PhoneAssistService.active?.restrict(next)
        if (!next.save(prefs)) {
            notice(context, "未能保存协助设置，请检查手机存储后重试")
        }
    }

    @Composable
    fun rememberReplyFiller(account: DashboardAccount?): ((String) -> Unit)? {
        val context = LocalContext.current
        if (account == null || DashboardSessions.get(context).account !== account) return null
        val prefs = remember(context, account) { account.storage.chatPreferences(context) }
        var allowed by remember(prefs) { mutableStateOf(policy(context).canFill) }
        DisposableEffect(prefs) {
            val listener =
                SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (PhoneAssistPolicy.affectsFill(key)) allowed = policy(context).canFill
                }
            prefs.registerOnSharedPreferenceChangeListener(listener)
            allowed = policy(context).canFill
            onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        if (!allowed) return null
        return remember(context, account) {
            { body: String ->
                if (DashboardSessions.get(context).account === account) fill(context, body)
            }
        }
    }

    fun isEnabled(context: Context): Boolean {
        val component = ComponentName(context, PhoneAssistService::class.java)
        val manager = context.getSystemService(AccessibilityManager::class.java) ?: return false
        return manager
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any {
                val service = it.resolveInfo?.serviceInfo ?: return@any false
                ComponentName(service.packageName, service.name) == component
            }
    }

    fun openSettings(context: Context): Boolean =
        launch(context, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    fun guide(
        context: Context,
        source: GuideSource,
    ) {
        if (DashboardSessions.get(context).account !== source.account || !source.account.api.hasSession()) return
        open(context, PhoneAssistPage.Pick(null, guide = source))
    }

    fun read(
        context: Context,
        action: PageTask = PageTask.Excerpt,
    ) {
        open(context, PhoneAssistPage.Pick(null, action))
    }

    fun fill(
        context: Context,
        text: String,
    ) {
        if (text.isBlank()) return
        if (text.length > 64_000) {
            notice(context, "回复较长，请复制需要填入的段落")
            return
        }
        open(context, PhoneAssistPage.Pick(text))
    }

    fun stop() {
        tickets.clear()
        PhoneAssistService.active?.finishSession()
    }

    fun page(intent: Intent): PhoneAssistPage? = tickets.get(intent.getStringExtra(PHONE_ASSIST_TOKEN))

    fun dismiss(intent: Intent) = tickets.forget(intent.getStringExtra(PHONE_ASSIST_TOKEN))

    fun preview(
        context: Context,
        draft: PhoneAssistDraft,
    ) {
        open(context, PhoneAssistPage.Preview(draft))
    }

    fun returnToChat(
        context: Context,
        request: Intent,
        text: String,
    ): Boolean {
        if (!policy(context).canRead) return false
        val selection = page(request) as? PhoneAssistPage.Preview ?: return false
        if (text.isBlank()) return false
        val token = tickets.issue(PhoneAssistPage.Return(selection.draft.copy(text = text, action = selection.action)))
        val intent =
            Intent(context, MainActivity::class.java)
                .setAction(DRAFT_ACTION)
                .putExtra(PHONE_ASSIST_TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return launch(context, intent)
    }

    fun takeDraft(intent: Intent?): PhoneAssistDraft? {
        if (intent?.action != DRAFT_ACTION) return null
        val value = page(intent) as? PhoneAssistPage.Return ?: return null
        dismiss(intent)
        return value.draft
    }

    private fun open(
        context: Context,
        page: PhoneAssistPage,
    ) {
        if (!policy(context).permits(page)) {
            notice(context, "请先在「自动化」允许本次操作")
            return
        }
        val service = PhoneAssistService.active
        if (service?.guiding == true) {
            if (page !is PhoneAssistPage.Pick || page.guide == null) {
                notice(context, "请先停止手机操作")
                return
            }
        } else {
            service?.finishSession()
        }
        val token = tickets.issue(page)
        val intent =
            Intent(context, PhoneAssistActivity::class.java)
                .putExtra(PHONE_ASSIST_TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (!launch(context, intent)) tickets.forget(token)
    }

    private fun launch(
        context: Context,
        intent: Intent,
    ): Boolean =
        try {
            context.startActivity(intent)
            true
        } catch (_: android.content.ActivityNotFoundException) {
            notice(context, "此操作在当前系统上不可用")
            false
        } catch (_: SecurityException) {
            notice(context, "系统未允许打开此页面")
            false
        }

    fun notice(
        context: Context,
        message: String,
    ) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}

internal fun observeAccessibilityServicesState(
    registerListener: (onChanged: () -> Unit) -> AutoCloseable?,
    onStateChanged: () -> Unit,
): AutoCloseable {
    val handle = registerListener(onStateChanged)
    // Re-check once after subscribing to close the race between initial read and registration.
    if (handle != null) onStateChanged()
    return AutoCloseable { handle?.close() }
}

@Composable
internal fun rememberPhoneAssistEnabled(
    resumeRevision: Int = rememberProfileResumeRevision(),
): Boolean {
    val context = LocalContext.current
    val activeRevision = PhoneAssistService.activeRevision
    var serviceChangeRevision by remember(context) { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val handle =
            observeAccessibilityServicesState(
                registerListener = { notify ->
                    val manager = context.getSystemService(AccessibilityManager::class.java)
                    if (manager == null) {
                        null
                    } else {
                        val listener =
                            AccessibilityManager.AccessibilityServicesStateChangeListener {
                                notify()
                            }
                        manager.addAccessibilityServicesStateChangeListener(
                            context.mainExecutor,
                            listener,
                        )
                        AutoCloseable {
                            manager.removeAccessibilityServicesStateChangeListener(listener)
                        }
                    }
                },
                onStateChanged = { serviceChangeRevision++ },
            )
        onDispose { handle.close() }
    }
    return remember(context, resumeRevision, activeRevision, serviceChangeRevision) {
        PhoneAssist.isEnabled(context)
    }
}
