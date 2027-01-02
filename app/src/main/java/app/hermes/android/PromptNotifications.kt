package app.hermes.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationCompat
import androidx.core.util.Consumer
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

internal const val PROMPT_NOTICE_CHANNEL = "hermes_private_prompts"
private const val PROMPT_NOTICE_ID = 710282
private const val PROMPT_NOTICE_ACTION = "app.hermes.android.OPEN_PRIVATE_PROMPT"
private const val PROMPT_NOTICE_DISMISSED_ACTION = "app.hermes.android.DISMISS_PRIVATE_PROMPT"
private const val MOBILE_HANDOFF_NOTICE_ID = 710286
private const val MOBILE_HANDOFF_NOTICE_ACTION = "app.hermes.android.OPEN_MOBILE_HANDOFF"
private const val ENABLED = "enabled"

/** The notification contains only a random single-use handle, never a server or conversation id. */
internal class PromptNotifications(
    context: Context,
    private val channel: String = PROMPT_NOTICE_CHANNEL,
    private val handoff: Boolean = false,
) {
    private val action = if (handoff) MOBILE_HANDOFF_NOTICE_ACTION else PROMPT_NOTICE_ACTION
    private val app = context.applicationContext
    private val manager = app.getSystemService(NotificationManager::class.java)

    private fun uri(token: String) =
        Uri
            .Builder()
            .scheme(if (handoff) "hermes-handoff" else "hermes-prompt")
            .authority("open")
            .appendPath(token)
            .build()

    fun intent(token: String): Intent =
        Intent(app, MainActivity::class.java)
            .setAction(action)
            .setData(uri(token))
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun consume(intent: Intent): String? {
        if (intent.action != action) return null
        val data = intent.data
        intent.action = null
        intent.data = null
        val token = data?.pathSegments?.singleOrNull() ?: return null
        if (runCatching { UUID.fromString(token).toString() }.getOrNull() != token) return null
        return token.takeIf { data == uri(it) }
    }

    private fun deleteIntent(token: String): Intent =
        Intent(PROMPT_NOTICE_DISMISSED_ACTION)
            .setPackage(app.packageName)
            .setData(uri(token))

    private fun deleteHandle(
        token: String,
        flag: Int,
    ): PendingIntent? =
        PendingIntent.getBroadcast(
            app,
            0,
            deleteIntent(token),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or flag,
        )

    private fun handle(
        token: String,
        flag: Int,
    ): PendingIntent? =
        PendingIntent.getActivity(
            app,
            0,
            intent(token),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or flag,
        )

    fun notification(
        token: String,
        timeoutMs: Long = 0L,
        silent: Boolean = false,
    ): Notification =
        NotificationCompat
            .Builder(app, channel)
            .setSmallIcon(R.drawable.ic_comment)
            .setContentTitle(app.getString(R.string.app_name))
            .setContentText(if (handoff) "有请求待查看" else "有新的私聊请求待处理")
            .apply {
                if (handoff) {
                    require(timeoutMs > 0L)
                    setTimeoutAfter(timeoutMs)
                    setOnlyAlertOnce(true)
                }
                if (silent) {
                    setSilent(true)
                    setOnlyAlertOnce(true)
                }
                if (!handoff) {
                    setDeleteIntent(checkNotNull(deleteHandle(token, PendingIntent.FLAG_CANCEL_CURRENT)))
                }
            }.setContentIntent(checkNotNull(handle(token, PendingIntent.FLAG_CANCEL_CURRENT)))
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setAutoCancel(true)
            .build()

    fun publish(
        token: String,
        timeoutMs: Long = 0L,
        silent: Boolean = false,
    ): Boolean {
        if (!notificationAvailable(app, channel)) return false
        return runCatching {
            manager.createNotificationChannel(
                NotificationChannel(
                    channel,
                    "私聊审批与追问",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { lockscreenVisibility = Notification.VISIBILITY_SECRET },
            )
            if (handoff) {
                manager.notify(MOBILE_HANDOFF_NOTICE_ID, notification(token, timeoutMs, silent))
            } else {
                manager.notify(token, PROMPT_NOTICE_ID, notification(token, silent = silent))
            }
        }.isSuccess
    }

    fun isPosted(token: String): Boolean? {
        if (handoff) return false
        val posted = runCatching { manager.activeNotifications }.getOrNull() ?: return null
        return posted.any {
            it.id == PROMPT_NOTICE_ID &&
                it.tag == token &&
                it.notification.channelId == channel
        }
    }

    fun release(token: String) {
        runCatching { handle(token, PendingIntent.FLAG_NO_CREATE)?.cancel() }
        if (!handoff) runCatching { deleteHandle(token, PendingIntent.FLAG_NO_CREATE)?.cancel() }
    }

    fun cancel(token: String) {
        if (handoff) {
            clearOrphans()
        } else {
            runCatching { manager.cancel(token, PROMPT_NOTICE_ID) }
        }
        release(token)
    }

    fun clearOrphans() {
        if (handoff) {
            runCatching { manager.cancel(MOBILE_HANDOFF_NOTICE_ID) }
            return
        }
        val posted = runCatching { manager.activeNotifications }.getOrNull() ?: return
        for (entry in posted) {
            if (entry.id == PROMPT_NOTICE_ID &&
                entry.notification.channelId == channel
            ) {
                entry.tag?.let(::cancel)
            }
        }
    }
}

internal fun parseDismissedPromptToken(
    action: String?,
    dataString: String?,
): String? {
    if (action != PROMPT_NOTICE_DISMISSED_ACTION || dataString == null) return null
    val prefix = "hermes-prompt://open/"
    if (!dataString.startsWith(prefix)) return null
    val token = dataString.removePrefix(prefix)
    if (token.isEmpty() || token.any { it == '/' || it == '?' || it == '#' }) return null
    return token.takeIf { runCatching { UUID.fromString(it).toString() }.getOrNull() == it }
}

internal data class PromptNoticeSessionScope(
    val storageKey: String,
    val chatAuthGeneration: Int,
    val gatewayAuthGeneration: Long,
)

internal object PromptNoticeSessionRegistry {
    data class Binding(
        val queue: PromptNoticeQueue,
        val rebound: Boolean,
        val bindingId: Long,
        val observingSinceSeq: Long,
    )

    private var activeScope: PromptNoticeSessionScope? = null
    private var activeQueue: PromptNoticeQueue? = null
    private var nextBindingId = 0L
    private var activeBindingId = 0L
    private var activeObservingSinceSeq = 0L
    private var dismissReceiverRegistered = false

    fun ensureDismissReceiver(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            if (dismissReceiverRegistered) return
            val filter =
                IntentFilter(PROMPT_NOTICE_DISMISSED_ACTION).apply {
                    addDataScheme("hermes-prompt")
                }
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        ctx: Context?,
                        intent: Intent?,
                    ) {
                        intent?.let { parseDismissedPromptToken(it.action, it.data?.toString()) }?.let(::markDismissed)
                    }
                }
            val ok =
                runCatching {
                    app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                }.isSuccess
            if (ok) dismissReceiverRegistered = true
        }
    }

    fun markDismissed(token: String) {
        val queue = synchronized(this) { activeQueue }
        queue?.markDismissed(token)
    }

    fun acquireOrRebind(
        scope: PromptNoticeSessionScope,
        publish: (String, PrivatePromptNotice) -> Boolean,
        cancel: (String) -> Unit,
    ): Binding {
        val replaced: PromptNoticeQueue?
        val binding =
            synchronized(this) {
                val id = ++nextBindingId
                val existing = activeQueue
                if (existing != null && activeScope == scope) {
                    existing.rebind(publish, cancel)
                    activeBindingId = id
                    replaced = null
                    Binding(existing, rebound = true, bindingId = id, observingSinceSeq = activeObservingSinceSeq)
                } else {
                    replaced = existing
                    val created = PromptNoticeQueue(publish, cancel)
                    val since = PromptArrivalClock.current()
                    activeScope = scope
                    activeQueue = created
                    activeBindingId = id
                    activeObservingSinceSeq = since
                    Binding(created, rebound = false, bindingId = id, observingSinceSeq = since)
                }
            }
        replaced?.clear()
        return binding
    }

    fun unbind(
        scope: PromptNoticeSessionScope,
        bindingId: Long,
        detachedCancel: (String) -> Unit,
    ): Boolean =
        synchronized(this) {
            if (activeScope != scope || activeBindingId != bindingId) return false
            activeQueue?.rebind(publish = { _, _ -> false }, cancel = detachedCancel)
            true
        }

    fun clear(
        scope: PromptNoticeSessionScope? = null,
        bindingId: Long? = null,
    ): Boolean {
        val removed =
            synchronized(this) {
                if (scope != null && activeScope != scope) return false
                if (bindingId != null && activeBindingId != bindingId) return false
                val existing = activeQueue
                activeQueue = null
                activeScope = null
                activeBindingId = 0L
                activeObservingSinceSeq = 0L
                existing
            }
        removed?.clear()
        return true
    }
}

internal fun Context.promptNoticePrefs(account: DashboardAccount) =
    applicationContext.accountPreferences("private_prompt_notices", account.storage.key)

internal fun Context.promptNoticesEnabled(account: DashboardAccount): Boolean = promptNoticePrefs(account).getBoolean(ENABLED, false)

internal fun Context.hasPromptNoticesSetting(account: DashboardAccount): Boolean = promptNoticePrefs(account).contains(ENABLED)

internal fun Context.setPromptNoticesEnabled(
    account: DashboardAccount,
    enabled: Boolean,
    channel: String = PROMPT_NOTICE_CHANNEL,
): Boolean {
    if (DashboardSessions.get(this).account !== account || !account.api.hasSession()) return false
    if (enabled && !notificationAvailable(this, channel)) return false
    val saved = promptNoticePrefs(account).commitOrRestore(mapOf(ENABLED to enabled))
    if (saved) {
        if (!enabled) {
            PromptNoticeSessionRegistry.clear()
            PromptNotifications(this, channel).clearOrphans()
        }
        PushRelayCoordinator.refreshFlags(this, account)
    }
    return saved
}

@Composable
private fun rememberPromptNoticesEnabled(prefs: SharedPreferences): Boolean {
    var enabled by remember(prefs) { mutableStateOf(prefs.getBoolean(ENABLED, false)) }
    DisposableEffect(prefs) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { storage, key ->
                if (key == ENABLED || key == null) enabled = storage.getBoolean(ENABLED, false)
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return enabled
}

@Composable
internal fun PromptReminderSettings(
    account: DashboardAccount,
    channel: String = PROMPT_NOTICE_CHANNEL,
) {
    val context = LocalContext.current
    val prefs = remember(account) { context.promptNoticePrefs(account) }
    val enabled = rememberPromptNoticesEnabled(prefs)
    val resume = rememberProfileResumeRevision()
    var failed by remember(account) { mutableStateOf(false) }
    val blocked =
        remember(enabled, resume, channel) {
            enabled && !notificationAvailable(context, channel)
        }

    fun save(value: Boolean) {
        if (DashboardSessions.get(context).account !== account || !account.api.hasSession()) return
        if (value && !notificationAvailable(context, channel)) return
        failed = !context.setPromptNoticesEnabled(account, value, channel)
    }
    val request = rememberNotificationRequest(channel) { if (it) save(true) }
    SettingsControlSection("待处理通知") {
        ProfileSettingSwitch(
            "私聊审批与追问提醒",
            enabled,
            onCheckedChange = { if (it) request() else save(false) },
            supporting =
                when {
                    failed -> "未能保存，请重试。"
                    blocked -> "系统已关闭通知"
                    else -> "在线时提醒审批、追问和手机请求。通知隐藏内容，点开不会授权。私聊可另行登记后台补收。"
                },
            accessory =
                if (blocked) {
                    { TextButton(onClick = request) { Text("去开启") } }
                } else {
                    null
                },
        )
    }
}

/** Observe already-connected private turns. No polling, service or remote grant is started. */
@Composable
internal fun BindPromptNotifications(
    activity: MainActivity,
    account: DashboardAccount?,
    state: ChatState,
    markers: MessageReadState,
    openings: NoticeOpenings,
    allowed: (String?) -> Boolean,
    denied: (String?, String?) -> Boolean,
    snapshot: (SessionState) -> UnreadSnapshot,
    snapshotReady: () -> Boolean = { true },
    reattachingSessionRevisions: () -> Map<String, Long> = { emptyMap() },
    onOpen: (InboxTarget.Prompt, ConversationReads.Entry) -> Unit,
) {
    if (account == null) {
        LaunchedEffect(activity) {
            PromptNoticeSessionRegistry.clear()
            PromptNotifications(activity).clearOrphans()
        }
        return
    }
    val prefs = remember(account) { activity.promptNoticePrefs(account) }
    val enabled = rememberPromptNoticesEnabled(prefs)
    val scope = rememberCoroutineScope()
    val currentAllowed by rememberUpdatedState(allowed)
    val currentDenied by rememberUpdatedState(denied)
    val currentSnapshotReady by rememberUpdatedState(snapshotReady)
    val currentReattaching by rememberUpdatedState(reattachingSessionRevisions)
    val capture by rememberUpdatedState(snapshot)
    val open by rememberUpdatedState(onOpen)
    val generation = state.authGeneration
    DisposableEffect(activity, account, state, generation, enabled, markers, openings) {
        val system = PromptNotifications(activity)
        val appSystem = PromptNotifications(activity.applicationContext)
        if (!enabled) {
            PromptNoticeSessionRegistry.clear()
            system.clearOrphans()
            return@DisposableEffect onDispose {}
        }
        PromptNoticeSessionRegistry.ensureDismissReceiver(activity)
        val gateway = account.api.nativeGateway
        val auth = gateway.authenticationGeneration
        val scopeKey = PromptNoticeSessionScope(account.storage.key, generation, auth)
        var stopped = false
        var opening: Job? = null

        fun valid() =
            !stopped &&
                state.logged &&
                state.authGeneration == generation &&
                prefs.getBoolean(ENABLED, false) &&
                gateway.authenticationGeneration == auth &&
                DashboardSessions.get(activity).account === account &&
                account.api.reminderOwner(account.storage.key) == account.reminderOwner

        fun pending(): Set<PrivatePromptNotice> {
            if (!valid()) return emptySet()
            val sessions = (state.sessions.values + state.composer).distinctBy { it.key }
            return privatePromptNotices(sessions, currentAllowed, currentDenied, markers::hasRead, gateway::phoneProfileAccess)
        }
        val releaseViewer =
            RelayQuestions.attach(account) { profile, sessionId ->
                if (!valid() || !currentAllowed(profile) || currentDenied(profile, sessionId)) return@attach null
                val session =
                    (state.sessions.values + state.composer)
                        .distinctBy { it.key }
                        .singleOrNull { it.botProfile == profile && it.sessionId == sessionId }
                        ?: return@attach null
                val turn = session.pendingInboxTurn(currentDenied, currentAllowed) ?: return@attach null
                if (turn.native?.connection == null || isExternalChannelSource(session.sourceChannel)) return@attach null
                session
                    .messageRequests()
                    .map { it.section }
                    .filter { it.startsWith("clarify:") }
                    .asReversed()
            }
        val publishNotice: (String, PrivatePromptNotice) -> Boolean = { token, request ->
            if (!valid() ||
                !notificationAvailable(activity, PROMPT_NOTICE_CHANNEL) ||
                !account.permitsNotice(activity, request.profile)
            ) {
                false
            } else if (PushRelayStore(activity).enabled(account, request.profile) != null) {
                RelayJobs.request(activity, urgent = true)
                false
            } else {
                system.publish(token)
            }
        }
        val binding = PromptNoticeSessionRegistry.acquireOrRebind(scopeKey, publishNotice, system::cancel)
        val queue = binding.queue

        fun freshKeys(): Set<String> {
            if (!valid()) return emptySet()
            val sessions = (state.sessions.values + state.composer).distinctBy { it.key }
            return freshPrivatePromptKeys(
                sessions,
                currentAllowed,
                currentDenied,
                markers::hasRead,
                binding.observingSinceSeq,
            )
        }
        if (!binding.rebound) system.clearOrphans()
        var needsRestore = binding.rebound
        val observe =
            scope.launch {
                combine(
                    snapshotFlow { pending() },
                    activity.lifecycle.currentStateFlow
                        .map { !it.isAtLeast(Lifecycle.State.STARTED) }
                        .distinctUntilChanged(),
                    snapshotFlow {
                        SessionBubbleHost.visibleSessionKey
                            ?.takeIf { SessionBubbleHost.current?.isAvailable() == true }
                            ?.let(::setOf)
                            ?: emptySet()
                    }.distinctUntilChanged(),
                    snapshotFlow { currentSnapshotReady() }.distinctUntilChanged(),
                    snapshotFlow { currentReattaching() }.distinctUntilChanged(),
                ) { active, background, visibleSessions, ready, reattaching ->
                    PromptObserveFrame(active, background, visibleSessions, ready, reattaching)
                }.collect { (active, background, _, ready, reattaching) ->
                    val isValid = valid()
                    val canNotify = isValid && notificationAvailable(activity, PROMPT_NOTICE_CHANNEL)
                    val itemBg = background && isValid
                    val liveVisibleSessions =
                        SessionBubbleHost.visibleSessionKey
                            ?.takeIf { SessionBubbleHost.current?.isAvailable() == true }
                            ?.let(::setOf)
                            ?: emptySet()
                    val activeReattaching = if (needsRestore) reattaching else emptyMap()
                    if (needsRestore) {
                        val hasUnchecked =
                            queue.restoreMissingVisible(
                                now = active,
                                background = itemBg,
                                visibleSessionKeys = liveVisibleSessions,
                                canNotify = canNotify,
                                snapshotReady = ready,
                                reattachingSessionRevisions = activeReattaching,
                                isStillPosted = system::isPosted,
                                republishSilent = { token, request ->
                                    if (!valid() ||
                                        !notificationAvailable(activity, PROMPT_NOTICE_CHANNEL) ||
                                        !account.permitsNotice(activity, request.profile)
                                    ) {
                                        false
                                    } else if (PushRelayStore(activity).enabled(account, request.profile) != null) {
                                        false
                                    } else {
                                        system.publish(token, silent = true)
                                    }
                                },
                            )
                        if (ready && !hasUnchecked && !queue.hasPostedMatchingReattach(activeReattaching)) {
                            needsRestore = false
                        }
                    }
                    queue.refresh(
                        now = active,
                        background = itemBg,
                        visibleSessionKeys = liveVisibleSessions,
                        canNotify = canNotify,
                        snapshotReady = ready,
                        reattachingSessionRevisions = if (needsRestore) activeReattaching else emptyMap(),
                        freshRequestKeys = freshKeys(),
                    )
                }
            }
        val listener =
            Consumer<Intent> { intent ->
                val token = system.consume(intent) ?: return@Consumer
                val tap = queue.captureTap(token)
                if (tap == null) {
                    if (valid()) state.hint = "这项请求已处理或提醒已失效"
                    return@Consumer
                }
                val targetKey = tap.notice.target.sessionKey
                val targetRev = tap.notice.accessRevision
                val selected = openings.begin()
                opening?.cancel()
                opening =
                    scope.launch {
                        val readyNow =
                            currentSnapshotReady() && currentReattaching()[targetKey] != targetRev
                        val waitResult =
                            if (!readyNow) {
                                withTimeoutOrNull(5_000L) {
                                    snapshotFlow {
                                        !valid() ||
                                            (
                                                currentSnapshotReady() &&
                                                    currentReattaching()[targetKey] != targetRev
                                            )
                                    }.first { it }
                                }
                            } else {
                                true
                            }
                        if (!selected() || !valid()) return@launch
                        if (waitResult == null &&
                            (!currentSnapshotReady() || currentReattaching()[targetKey] == targetRev)
                        ) {
                            state.hint = "会话仍在恢复，请稍后在动态查看"
                            return@launch
                        }
                        val notice = queue.takeMatching(token, tap, pending())
                        if (notice == null ||
                            !valid() ||
                            !account.permitsNotice(activity, notice.profile) ||
                            !notificationAvailable(activity, PROMPT_NOTICE_CHANNEL)
                        ) {
                            if (valid()) state.hint = "这项请求已处理或提醒已失效"
                            return@launch
                        }
                        // Directory permission can take time. Do not consume newer arrivals during that wait.
                        val key = notice.target.sessionKey
                        val session = state.sessions[key] ?: state.composer.takeIf { it.key == key } ?: return@launch
                        val entry = ConversationReads.Entry(session, capture(session))
                        val grant = notice.route?.takeIf { it.current } ?: return@launch
                        val permitted =
                            try {
                                notice.profile in gateway.profileDirectory().profiles
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                false
                            }
                        ensureActive()
                        if (!selected() || !valid()) return@launch
                        if (!permitted ||
                            !grant.current ||
                            !account.permitsNotice(activity, notice.profile) ||
                            notice !in pending() ||
                            !notificationAvailable(activity, PROMPT_NOTICE_CHANNEL) ||
                            !AndroidPhoneLock(activity).unlocked()
                        ) {
                            state.hint = "无法核实原请求，请回到消息列表查看"
                            return@launch
                        }
                        open(notice.target, entry)
                    }
            }

        fun stop(
            clearSession: Boolean,
            requireBindingOwner: Boolean,
        ) {
            if (!stopped) {
                stopped = true
                releaseViewer()
                opening?.cancel()
                observe.cancel()
                activity.removeOnNewIntentListener(listener)
            }
            if (clearSession) {
                val ownerId = if (requireBindingOwner) binding.bindingId else null
                if (PromptNoticeSessionRegistry.clear(scopeKey, bindingId = ownerId)) {
                    appSystem.clearOrphans()
                }
            } else {
                PromptNoticeSessionRegistry.unbind(scopeKey, binding.bindingId, appSystem::cancel)
            }
        }
        val detach = account.attachView { stop(clearSession = true, requireBindingOwner = false) }
        activity.intent?.let(listener::accept)
        activity.addOnNewIntentListener(listener)
        onDispose {
            detach()
            val keepForRecreate =
                valid() && (activity.isChangingConfigurations || (!activity.isFinishing && !activity.isDestroyed))
            stop(clearSession = !keepForRecreate, requireBindingOwner = true)
        }
    }
}

private data class PromptObserveFrame(
    val active: Set<PrivatePromptNotice>,
    val background: Boolean,
    val visibleSessions: Set<String>,
    val ready: Boolean,
    val reattaching: Map<String, Long>,
)
