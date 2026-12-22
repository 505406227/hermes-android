package app.hermes.android

import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal val LocalMobileActions = staticCompositionLocalOf<MobileActionChat?> { null }

/** Resolves effective [MobileWindowPolicy] from persisted V.2 grants, falling back to legacy 5-min foreground mode. */
internal fun resolveActionWindowPolicy(
    store: MobileGrantStore?,
    subject: MobileGrantSubject?,
    nowWallMs: Long = System.currentTimeMillis(),
): MobileWindowPolicy {
    if (store == null || subject == null) return MobileWindowPolicy.legacyForegroundFiveMinutes()
    val active = store.activeGrantsFor(subject, nowWallMs)
    val denied = active.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
    val permitting = active.filter { it.isPermittingAt(nowWallMs) && it.capability !in denied }
    if (permitting.isEmpty()) return MobileWindowPolicy.legacyForegroundFiveMinutes()
    val allowBg = permitting.any { it.allowBackground }
    val allowLocked = permitting.any { it.allowBackground && it.allowScreenLocked }
    if (permitting.any { it.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED }) {
        return MobileWindowPolicy.persistent(allowBackground = allowBg, allowScreenLocked = allowLocked)
    }
    if (permitting.any { it.duration == MobileGrantDuration.DURING_TASK }) {
        return MobileWindowPolicy.duringTask(allowBackground = allowBg, allowScreenLocked = allowLocked)
    }
    val longestTimed =
        permitting
            .filter { it.duration == MobileGrantDuration.TIMED_CUSTOM }
            .mapNotNull { grant -> ((grant.expiresAtWallMs ?: nowWallMs) - nowWallMs).takeIf { it > 0L } }
            .maxOrNull()
    if (longestTimed != null) {
        return MobileWindowPolicy.customTimed(
            durationMs = longestTimed,
            allowBackground = allowBg,
            allowScreenLocked = allowLocked,
            renewable = true,
        )
    }
    return MobileWindowPolicy(
        duration = MobileGrantDuration.ONCE,
        allowBackground = allowBg,
        allowScreenLocked = allowLocked,
        renewable = false,
    )
}

internal fun hasPersistentGrant(
    store: MobileGrantStore?,
    subject: MobileGrantSubject?,
    nowWallMs: Long = System.currentTimeMillis(),
): Boolean {
    if (store == null || subject == null) return false
    val active = store.activeGrantsFor(subject, nowWallMs)
    val denied = active.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
    return active.any { grant ->
        grant.isPermittingAt(nowWallMs) &&
            grant.capability !in denied &&
            grant.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED
    }
}

internal fun hasPersistentBackgroundGrant(
    store: MobileGrantStore?,
    subject: MobileGrantSubject?,
    nowWallMs: Long = System.currentTimeMillis(),
): Boolean {
    if (store == null || subject == null) return false
    val active = store.activeGrantsFor(subject, nowWallMs)
    val denied = active.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
    return active.any { grant ->
        grant.isPermittingAt(nowWallMs) &&
            grant.capability !in denied &&
            grant.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED &&
            grant.allowBackground
    }
}

/**
 * Pure handoff guard ensuring an explicit user Stop or already-closed/revoked window NEVER
 * restarts [MobileConnectorBackgroundService] during `ON_PAUSE` or `DisposableEffect.onDispose`.
 */
internal fun shouldHandoffToBackgroundService(
    explicitlyStopped: Boolean,
    windowActive: Boolean,
    windowAllowBackground: Boolean,
    store: MobileGrantStore? = null,
    subject: MobileGrantSubject? = null,
    nowWallMs: Long = System.currentTimeMillis(),
): Boolean {
    if (explicitlyStopped || !windowActive) return false
    return !shouldTeardownConnectorOnPause(
        windowAllowBackground = windowAllowBackground,
        store = store,
        subject = subject,
        nowWallMs = nowWallMs,
    )
}

/**
 * Returns `true` when `ON_PAUSE` / `!chat.visible()` MUST tear down the connector session, and
 * `false` when live `MobileGrantPolicy` explicitly grants `allowBackground`.
 */
internal fun shouldTeardownConnectorOnPause(
    windowAllowBackground: Boolean,
    store: MobileGrantStore? = null,
    subject: MobileGrantSubject? = null,
    nowWallMs: Long = System.currentTimeMillis(),
): Boolean {
    if (store != null && subject != null) {
        val active = store.activeGrantsFor(subject, nowWallMs)
        val denied = active.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
        val hasLiveBg =
            active.any { grant ->
                grant.isPermittingAt(nowWallMs) && grant.capability !in denied && grant.allowBackground
            }
        return !hasLiveBg
    }
    return !windowAllowBackground
}

/**
 * Returns `true` when `ACTION_SCREEN_OFF` MUST tear down the connector session, and `false` when
 * live `MobileGrantPolicy` explicitly grants `allowScreenLocked`.
 */
internal fun shouldTeardownConnectorOnScreenLock(
    windowAllowScreenLocked: Boolean,
    store: MobileGrantStore? = null,
    subject: MobileGrantSubject? = null,
    nowWallMs: Long = System.currentTimeMillis(),
): Boolean {
    if (store != null && subject != null) {
        return evaluateScreenLockPolicy(store, subject, nowWallMs).shouldStopSession
    }
    return !windowAllowScreenLocked
}

/** Owned by the signed-in activity; honors V.2 persistent/background/lockscreen grants when configured. */
internal class MobileActionChat(
    private val account: DashboardAccount,
    private val foreground: () -> Boolean,
    private val destination: (String, Boolean) -> MobileChatPlan?,
) {
    class Request(
        val plan: MobileChatPlan,
        val chat: MobileChatDestination,
        val scope: MobileActionScope,
        val window: MobileActionWindow,
        val persistentRegistration: Boolean = false,
        initialToolsVerified: Boolean = false,
    ) {
        val consent = MobileActionConsent()
        var entered by mutableStateOf(false)
        var status by mutableStateOf<String?>(null)
        var registeredAt by mutableStateOf<Long?>(null)
        var toolsVerified by mutableStateOf(initialToolsVerified)
        var explicitlyStopped by mutableStateOf(false)
    }

    var current by mutableStateOf<Request?>(null)
        private set

    fun prepare(
        owner: DashboardAccount,
        profile: String,
        newChat: Boolean = false,
    ): MobileChatPlan? {
        if (owner !== account || current != null || !foreground()) return null
        return destination(profile, newChat)?.takeIf {
            it.owner === owner && it.profile == profile && it.newChat == newChat && it.available()
        }
    }

    fun holdFirstSend(session: SessionState): String? {
        val active = current ?: return null
        if (active.chat.session !== session || session.sessionId != null) return null
        return mobileFirstSendHold(
            newChat = active.plan.newChat,
            registeredAt = active.registeredAt,
            now = SystemClock.elapsedRealtime(),
            persistentRegistration = active.persistentRegistration,
            toolsVerified = active.toolsVerified,
        )
    }

    fun start(
        plan: MobileChatPlan,
        scope: MobileActionScope,
        windowPolicy: MobileWindowPolicy = MobileWindowPolicy.legacyForegroundFiveMinutes(),
        unlocked: () -> Boolean = { true },
        revocationCheck: () -> Boolean = { true },
        persistentRegistration: Boolean = windowPolicy.isIndefinite,
        toolsVerified: Boolean = false,
    ): Boolean {
        val accepted = SystemClock.elapsedRealtime()
        if (current != null || !foreground()) return false
        val chat = plan.open(account) ?: return false
        val window =
            MobileActionWindow(
                grant = plan.access,
                accepted = accepted,
                present = { foreground() && chat.visible() },
                policy = windowPolicy,
                unlocked = unlocked,
                revocationCheck = revocationCheck,
            )
        if (window.remaining(SystemClock.elapsedRealtime()) == 0L) return false
        current = Request(plan, chat, scope, window, persistentRegistration, toolsVerified)
        return true
    }

    fun stop(
        request: Request,
        explicitUserStop: Boolean = false,
    ) {
        if (explicitUserStop) {
            request.explicitlyStopped = true
        }
        // Close first. A concurrent response or positive button click cannot revive a revoked window.
        request.window.close()
        request.consent.stop()
        if (current === request) current = null
    }

    @Composable
    fun Banner(
        session: SessionState,
        visible: Boolean,
    ) {
        val request = current ?: return
        if (!visible || request.chat.session !== session) return
        val context = LocalContext.current
        DisposableEffect(request) {
            request.entered = true
            onDispose {
                if (!request.window.policy.allowBackground) {
                    stop(request)
                }
            }
        }
        fun stopExplicitly() {
            stop(request, explicitUserStop = true)
            MobileConnectorBackgroundRegistry.clearBinding()
            MobileConnectorBackgroundService.stop(context)
        }
        val seconds = if (request.window.isIndefinite) 0L else secondsRemaining(request.window.expires)
        val host =
            account.api.origin
                .toString()
                .removeSuffix("/")
        var help by remember(request) { mutableStateOf(false) }
        Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
            Row(
                Modifier.fillMaxWidth().padding(
                    start = 12.dp,
                    end = 4.dp,
                    top = 4.dp,
                    bottom = 4.dp,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "${request.plan.profile} · $host",
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(request.scope.label, style = MaterialTheme.typography.bodySmall)
                    Text(
                        mobileDiscoveryNotice(
                            newChat = request.plan.newChat,
                            registeredAt = request.registeredAt,
                            now = SystemClock.elapsedRealtime(),
                            persistentRegistration = request.persistentRegistration,
                            toolsVerified = request.toolsVerified,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    request.status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                Column {
                    val stopLabel =
                        when {
                            request.window.isIndefinite && request.window.policy.allowBackground -> "停止 · 后台运行"
                            request.window.isIndefinite -> "停止 · 持续生效"
                            else -> "停止 · $seconds 秒"
                        }
                    TextButton(onClick = ::stopExplicitly) { Text(stopLabel) }
                    TextButton(onClick = { help = true }) { Text("未找到工具？") }
                }
            }
        }
        if (help) {
            AlertDialog(
                title = { Text("为什么没有收到申请？") },
                text = {
                    val message =
                        if (request.persistentRegistration) {
                            "手机已按当前授权持续登记，无需等待 30 秒或重新新建私聊。" +
                                "请先确认 Bot 已启用 mobile_device 工具集；若仍未看到工具，可在当前会话中请它查找手机工具或检查授权范围。"
                        } else {
                            "登记只允许这个 Bot 向手机申请。原私聊可能沿用旧工具列表，等待也不一定更新。" +
                                "请先确认 Bot 已启用 mobile_device 工具集。如支持工具搜索，可以在此私聊中请它查找手机工具。\n\n" +
                                "仍找不到时，先停止接收，再到设置重新授权并选「新私聊」。等待后请自行发送，不会自动重发或修改工具配置。" +
                                "若之前的操作结果未知，请先核对手机。"
                        }
                    Text(message)
                },
                onDismissRequest = { help = false },
                confirmButton = { TextButton(onClick = { help = false }) { Text("返回私聊") } },
                dismissButton = { TextButton(onClick = ::stopExplicitly) { Text("停止接收") } },
            )
        }
        request.consent.Dialog(host, request.plan.profile)
    }
}

@Composable
internal fun rememberMobileActionChat(
    account: DashboardAccount?,
    notice: (String) -> Unit,
    plan: (String, Boolean) -> MobileChatPlan?,
): MobileActionChat? {
    if (account == null) return null
    val context = LocalContext.current
    val lifecycle = (LocalActivity.current as? LifecycleOwner)?.lifecycle ?: return null
    val phone = remember(context) { AndroidPhoneLock(context) }
    val grantStore = remember(context) { MobileGrantStore.forContext(context) }
    val grantCoordinator = remember(grantStore) { MobileExecutionCoordinator(grantStore) }
    val currentPlan by rememberUpdatedState(plan)
    val announce by rememberUpdatedState(notice)
    val dashboard = remember(context) { DashboardSessions.get(context) }
    val controller =
        remember(account, lifecycle, phone) {
            MobileActionChat(
                account,
                foreground = {
                    lifecycle.currentState == Lifecycle.State.RESUMED &&
                        phone.unlocked() &&
                        dashboard.account === account &&
                        account.api.reminderOwner(account.storage.key) == account.reminderOwner
                },
                destination = { profile, newChat -> currentPlan(profile, newChat) },
            )
        }
    val request = controller.current ?: return controller
    val profile = request.plan.profile
    val registration = remember(account, profile) { MobileRegistration(context, account.storage, profile, false) }
    fun currentSubject(): MobileGrantSubject? =
        registration.deviceId?.let { deviceId ->
            MobileGrantSubject(
                serverOrigin = account.api.origin.toString().removeSuffix("/"),
                accountIdentity = account.storage.identity,
                deviceId = deviceId,
                botProfile = profile,
            )
        }
    DisposableEffect(request, lifecycle) {
        fun stopAll() {
            controller.stop(request, explicitUserStop = true)
            MobileConnectorBackgroundRegistry.clearBinding(currentSubject())
            MobileConnectorBackgroundService.stop(context)
        }
        val detach = account.attachView(::stopAll)
        val lock =
            phone.observe {
                if (shouldTeardownConnectorOnScreenLock(
                        windowAllowScreenLocked = request.window.policy.allowScreenLocked,
                        store = grantStore,
                        subject = currentSubject(),
                    )
                ) {
                    controller.stop(request)
                }
            }
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) {
                    val handoff =
                        shouldHandoffToBackgroundService(
                            explicitlyStopped = request.explicitlyStopped,
                            windowActive = request.window.isActive(SystemClock.elapsedRealtime()),
                            windowAllowBackground = request.window.policy.allowBackground,
                            store = grantStore,
                            subject = currentSubject(),
                        )
                    if (handoff) {
                        runCatching { MobileConnectorBackgroundService.startIfEligible(context) }
                    } else {
                        controller.stop(request)
                    }
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            lock.close()
            detach()
            val handoff =
                shouldHandoffToBackgroundService(
                    explicitlyStopped = request.explicitlyStopped,
                    windowActive = request.window.isActive(SystemClock.elapsedRealtime()),
                    windowAllowBackground = request.window.policy.allowBackground,
                    store = grantStore,
                    subject = currentSubject(),
                )
            if (handoff) {
                runCatching { MobileConnectorBackgroundService.startIfEligible(context) }
            } else {
                controller.stop(request)
            }
        }
    }
    LaunchedEffect(request) {
        request.plan.access.awaitRevocation()
        MobileConnectorBackgroundRegistry.clearBinding(currentSubject())
        MobileConnectorBackgroundService.stop(context)
        controller.stop(request)
    }
    LaunchedEffect(request) {
        if (request.window.isIndefinite) return@LaunchedEffect
        while (true) {
            val remaining = request.window.remaining(SystemClock.elapsedRealtime())
            if (remaining <= 0L) break
            delay(remaining)
        }
        controller.stop(request)
    }
    LaunchedEffect(request) {
        val effects = MobileEffectLedger(context, account.storage, profile)
        var failure: String? = null
        try {
            // Do not publish a device until the exact conversation and stop control are both on screen.
            val visible =
                withTimeoutOrNull(4_000L) { snapshotFlow { request.entered }.first { it } } == true
            check(visible && request.window.remaining(SystemClock.elapsedRealtime()) > 0L)
            check(!registration.withdrawalPending && effects.unconfirmed == null)
            val session =
                MobileSharingSession(
                    context = context,
                    account = account,
                    profile = profile,
                    calendar = null,
                    source = LocalCalendarSource(context),
                    actionScope = request.scope,
                    confirmAction = request.consent::confirm,
                    actionStatus = { request.status = it },
                    onRegistered = { registeredAt ->
                        request.registeredAt = registeredAt
                        if (request.persistentRegistration) {
                            request.toolsVerified = true
                        }
                    },
                    actionWindow = request.window,
                    phone = phone,
                    grantStore = grantStore,
                    grantCoordinator = grantCoordinator,
                    allowBackground = request.window.policy.allowBackground,
                    allowScreenLocked = request.window.policy.allowScreenLocked,
                )
            session.run(status = {}) { false }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            failure =
                (error as? MobileSetupProblem)?.availability?.problem ?: "接收已停止，请检查连接、权限和当前私聊。"
        } finally {
            controller.stop(request)
            if (dashboard.account === account && controller.current == null) {
                val message =
                    when {
                        effects.unconfirmed != null -> "操作或回执未确认，请先在手机核对，勿重复创建。"
                        registration.withdrawalPending -> "已停止接收。撤销尚未确认，请回到日历、位置与提醒重试。"
                        failure != null -> failure
                        registration.withdrawn -> "已停止接收并撤销临时登记。"
                        request.persistentRegistration -> "已停止前台接收，持续授权仍按配置生效。"
                        else -> "已停止接收。"
                    }
                announce(message)
            }
        }
    }
    return controller
}
