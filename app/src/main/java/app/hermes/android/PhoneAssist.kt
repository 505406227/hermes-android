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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DisposableHandle
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal data class PhoneAssistDraft(
    val appLabel: String,
    val text: String,
    val truncated: Boolean = false,
    val pages: Int = 1,
    val action: PageTask = PageTask.Excerpt,
)

/**
 * Revocable origin binding for manual reply fill (#1764 / #1765).
 * Holds no Activity, Compose state, or SessionState strong reference.
 */
internal class PhoneAssistReplySource(
    val account: DashboardAccount,
    val profile: String,
    val sessionKey: String,
    val messageServerId: Long?,
    val reply: String,
    val authentication: Long = account.api.nativeGateway.authenticationGeneration,
    val profileAccess: PhoneProfileAccess = account.api.nativeGateway.phoneProfileAccess(profile),
    private val messageRef: WeakReference<ChatMsg>? = null,
    val allowWorkgroupBody: Boolean = false,
    private val sessionRef: WeakReference<SessionState>? = null,
    private val expectedHistoryEpoch: Long? = null,
    private val expectedAccessRevision: Long? = null,
    val physicalSessionAliases: Set<String> = emptySet(),
) {
    private val revoked = AtomicBoolean(false)
    private val ended = CompletableDeferred<Unit>()
    val isRevoked: Boolean get() = revoked.get()

    fun revoke() {
        if (revoked.compareAndSet(false, true)) ended.complete(Unit)
    }

    suspend fun awaitRevocation() = ended.await()

    fun onRevoked(action: () -> Unit): DisposableHandle = ended.invokeOnCompletion { action() }

    fun matchesChat(
        currentAccount: DashboardAccount?,
        currentProfile: String?,
        currentSessionKey: String,
    ): Boolean = currentAccount === account && currentProfile == profile && currentSessionKey == sessionKey

    fun matchesMessage(displayed: List<ChatMsg>): Boolean =
        displayed.any { candidate ->
            if (candidate.role != "assistant") return@any false
            val sameIdentity =
                if (messageServerId != null) {
                    candidate.serverId == messageServerId
                } else {
                    candidate === messageRef?.get()
                }
            if (!sameIdentity) return@any false
            val body = candidate.replyBodyForActions() ?: return@any false
            val readable =
                if (allowWorkgroupBody && "mo-workroom" in body) {
                    candidate.workgroupMessageAction()?.readableBody ?: body
                } else {
                    body
                }
            readable == reply
        }

    fun matchesPhysicalSession(
        targetProfile: String,
        rawSessionId: String,
    ): Boolean {
        if (profile != targetProfile || rawSessionId.isBlank()) return false
        if (rawSessionId in physicalSessionAliases) return true
        if (sessionKey.rawSessionId() == rawSessionId || sessionKey == profileSessionKey(targetProfile, rawSessionId)) {
            return true
        }
        val session = sessionRef?.get() ?: return false
        return session.sessionId?.rawSessionId() == rawSessionId ||
            session.storedSessionId?.rawSessionId() == rawSessionId ||
            session.confirmedRealSid?.rawSessionId() == rawSessionId
    }

    private fun isSessionStillReadable(): Boolean {
        val session = sessionRef?.get() ?: return true
        return session.botProfile == profile &&
            !session.previewUnavailable &&
            (expectedHistoryEpoch == null || session.historyEpoch == expectedHistoryEpoch) &&
            (expectedAccessRevision == null || session.accessRevision == expectedAccessRevision) &&
            !session.directoryViewOnly &&
            !session.directoryLegacy &&
            !session.showingPreview &&
            session.hostedRoomKey == null &&
            matchesMessage(session.displayHistory)
    }

    fun isAuthorized(
        currentAccount: DashboardAccount?,
        policy: PhoneAssistPolicy,
    ): Boolean {
        val known = account.api.nativeGateway.knownDirectory
        return !revoked.get() &&
            profile.isNotBlank() &&
            policy.canFill &&
            currentAccount === account &&
            account.api.hasSession() &&
            account.api.nativeGateway.authenticationGeneration == authentication &&
            profileAccess.current &&
            (known == null || profile in known.profiles) &&
            isSessionStillReadable()
    }
}

internal sealed interface PhoneAssistPage {
    data class Pick(
        val reply: String?,
        val action: PageTask = PageTask.Excerpt,
        val guide: GuideSource? = null,
        val replySource: PhoneAssistReplySource? = null,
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

    @Synchronized
    fun issue(value: PhoneAssistPage): String {
        val previous = (page as? PhoneAssistPage.Pick)?.replySource
        val next = (value as? PhoneAssistPage.Pick)?.replySource
        if (previous != null && previous !== next) previous.revoke()
        return UUID.randomUUID().toString().also {
            token = it
            page = value
            expires = elapsed() + 10 * 60_000L
        }
    }

    @Synchronized
    fun get(id: String?): PhoneAssistPage? {
        if (elapsed() >= expires) clear()
        return if (id != null && id == token) page else null
    }

    @Synchronized
    fun forget(id: String?) {
        if (id == token) {
            page = null
            token = null
            expires = 0L
        }
    }

    @Synchronized
    fun revokeReplyFill(source: PhoneAssistReplySource) {
        source.revoke()
        if ((page as? PhoneAssistPage.Pick)?.replySource === source) clear()
    }

    @Synchronized
    fun restrict(policy: PhoneAssistPolicy) {
        if (page?.let(policy::permits) == false) clear()
    }

    @Synchronized
    fun clear() {
        (page as? PhoneAssistPage.Pick)?.replySource?.revoke()
        page = null
        token = null
        expires = 0L
    }
}

internal const val PHONE_ASSIST_TOKEN = "app.hermes.android.PHONE_ASSIST_TOKEN"
private const val DRAFT_ACTION = "app.hermes.android.PHONE_ASSIST_DRAFT"

internal object PhoneAssist {
    private val tickets = PhoneAssistTickets(SystemClock::elapsedRealtime)

    @Volatile
    private var activeReplyFill: PhoneAssistReplySource? = null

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
        if (!next.canFill) {
            activeReplyFill?.let(::revokeReplyFill)
        }
        tickets.restrict(next)
        PhoneAssistService.active?.restrict(next)
        if (!next.save(prefs)) {
            notice(context, "未能保存协助设置，请检查手机存储后重试")
        }
    }

    fun revokeReplyFill(source: PhoneAssistReplySource) {
        if (activeReplyFill === source) activeReplyFill = null
        tickets.revokeReplyFill(source)
        PhoneAssistService.active?.restrictReplyFill(source)
    }

    fun finishReplyFill(source: PhoneAssistReplySource) {
        if (activeReplyFill === source) activeReplyFill = null
    }

    fun revokeReplyFillForSession(
        profile: String?,
        sessionKey: String,
    ) {
        val current = activeReplyFill ?: return
        if (current.profile == profile && current.sessionKey == sessionKey) {
            revokeReplyFill(current)
        }
    }

    fun revokeReplyFillForPhysicalSession(
        profile: String,
        rawSessionId: String,
    ) {
        val current = activeReplyFill ?: return
        if (current.matchesPhysicalSession(profile, rawSessionId)) {
            revokeReplyFill(current)
        }
    }

    fun syncActiveReplyChat(
        account: DashboardAccount?,
        profile: String?,
        sessionKey: String,
        displayed: List<ChatMsg>,
    ) {
        val current = activeReplyFill ?: return
        if (!current.matchesChat(account, profile, sessionKey) || !current.matchesMessage(displayed)) {
            revokeReplyFill(current)
        }
    }

    @Composable
    fun rememberReplyFiller(
        account: DashboardAccount?,
        profile: String?,
        sessionKey: String,
        session: SessionState? = null,
    ): ((ChatMsg, String, Boolean) -> Unit)? {
        val context = LocalContext.current
        if (account == null || profile.isNullOrBlank() || DashboardSessions.get(context).account !== account) {
            return null
        }
        val prefs = remember(context, account) { account.storage.chatPreferences(context) }
        val capturedAuth =
            remember(account, profile, sessionKey) {
                account.api.nativeGateway.authenticationGeneration
            }
        val capturedAccess =
            remember(account, profile, sessionKey) {
                account.api.nativeGateway.phoneProfileAccess(profile)
            }
        val capturedHistoryEpoch = session?.historyEpoch
        val capturedAccessRevision = session?.accessRevision
        val capturedAliases = session?.physicalAliases().orEmpty()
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
        return remember(
            context,
            account,
            profile,
            sessionKey,
            session,
            capturedAuth,
            capturedAccess,
            capturedHistoryEpoch,
            capturedAccessRevision,
            capturedAliases,
        ) {
            { message: ChatMsg, body: String, allowWorkgroupBody: Boolean ->
                val aliases = capturedAliases + session?.physicalAliases().orEmpty()
                val source =
                    PhoneAssistReplySource(
                        account = account,
                        profile = profile,
                        sessionKey = sessionKey,
                        messageServerId = message.serverId,
                        reply = body,
                        authentication = capturedAuth,
                        profileAccess = capturedAccess,
                        messageRef = WeakReference(message),
                        allowWorkgroupBody = allowWorkgroupBody,
                        sessionRef = session?.let(::WeakReference),
                        expectedHistoryEpoch = capturedHistoryEpoch,
                        expectedAccessRevision = capturedAccessRevision,
                        physicalSessionAliases = aliases,
                    )
                fill(context, source)
                Unit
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
        source: PhoneAssistReplySource,
    ): Boolean {
        if (source.reply.isBlank()) return false
        if (source.reply.length > 64_000) {
            notice(context, "回复较长，请复制需要填入的段落")
            return false
        }
        val currentPolicy = policy(context)
        if (!source.isAuthorized(DashboardSessions.get(context).account, currentPolicy)) {
            notice(context, context.getString(R.string.reply_fill_source_changed))
            return false
        }
        val previous = activeReplyFill
        if (previous != null && previous !== source) revokeReplyFill(previous)
        activeReplyFill = source
        val opened = open(context, PhoneAssistPage.Pick(source.reply, replySource = source))
        if (!opened && activeReplyFill === source) {
            activeReplyFill = null
            source.revoke()
        }
        return opened
    }

    fun stop() {
        val previous = activeReplyFill
        activeReplyFill = null
        previous?.revoke()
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
        if (activeReplyFill?.isRevoked == true) activeReplyFill = null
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
    ): Boolean {
        if (!policy(context).permits(page)) {
            notice(context, "请先在「自动化」允许本次操作")
            return false
        }
        val service = PhoneAssistService.active
        if (service?.guiding == true) {
            if (page !is PhoneAssistPage.Pick || page.guide == null) {
                notice(context, "请先停止手机操作")
                return false
            }
        } else {
            service?.finishSession()
        }
        val incomingSource = (page as? PhoneAssistPage.Pick)?.replySource
        activeReplyFill?.takeIf { it !== incomingSource }?.let {
            activeReplyFill = null
            it.revoke()
        }
        val token = tickets.issue(page)
        val intent =
            Intent(context, PhoneAssistActivity::class.java)
                .putExtra(PHONE_ASSIST_TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (!launch(context, intent)) {
            tickets.forget(token)
            return false
        }
        return true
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

internal fun SessionState.physicalAliases(): Set<String> =
    listOfNotNull(historySessionId, sessionId, storedSessionId, confirmedRealSid)
        .map { it.rawSessionId() }
        .filterTo(LinkedHashSet(), String::isNotBlank)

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
internal fun rememberPhoneAssistEnabled(resumeRevision: Int = rememberProfileResumeRevision()): Boolean {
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
