package app.hermes.android

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import app.hermes.android.gateway.LocalCalendarBridgeProtocol
import app.hermes.android.gateway.LocalCalendarConfirmationHub
import app.hermes.android.gateway.LocalCalendarConfirmationRequest
import app.hermes.android.gateway.LocalCalendarConfirmationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal val LocalMobileActions = staticCompositionLocalOf<MobileActionChat?> { null }

internal fun MobileCapabilityGrant.coversActionScope(scope: MobileActionScope): Boolean {
    if (capability != scope.requiredCapability()) return false
    val targetCal = scope.calendar
    return if (targetCal != null) {
        MobileOperationType.CREATE in allowedOperations &&
            (dataScope.allCalendars || targetCal.id.toString() in dataScope.calendarIds)
    } else {
        MobileOperationType.READ in allowedOperations &&
            MobileOperationType.CREATE in allowedOperations &&
            MobileOperationType.DELETE in allowedOperations &&
            dataScope.allReminders
    }
}

/** Resolves effective [MobileWindowPolicy] from persisted V.2 grants, falling back to legacy 5-min foreground mode. */
internal fun resolveActionWindowPolicy(
    store: MobileGrantStore?,
    subject: MobileGrantSubject?,
    nowWallMs: Long = System.currentTimeMillis(),
    scope: MobileActionScope? = null,
): MobileWindowPolicy {
    if (store == null || subject == null) return MobileWindowPolicy.legacyForegroundFiveMinutes()
    val active = store.activeGrantsFor(subject, nowWallMs)
    val denied = active.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
    val permitting =
        active.filter {
            it.isPermittingAt(nowWallMs) &&
                it.capability !in denied &&
                (scope == null || it.coversActionScope(scope))
        }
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

internal fun shouldAutoReceiveForegroundGrants(
    store: MobileGrantStore?,
    subject: MobileGrantSubject?,
    inPrivateChatForeground: Boolean,
    screenUnlocked: Boolean,
    registered: Boolean,
    paused: Boolean,
    withdrawnOrPending: Boolean,
    retired: Boolean,
    hasPendingReceiptsOrUnconfirmedEffects: Boolean,
    hasExplicitActionChatSession: Boolean,
    bgRuntimeActiveForSubject: Boolean,
    nowWallMs: Long = System.currentTimeMillis(),
    hasForegroundHandoff: Boolean = false,
): Boolean {
    if (store == null || subject == null) return false
    if (!inPrivateChatForeground || !screenUnlocked) return false
    if (!registered || paused || withdrawnOrPending || retired) return false
    if (hasPendingReceiptsOrUnconfirmedEffects || hasExplicitActionChatSession) return false
    if (store.isRetired(subject) || store.activeSessionScopeCap(subject) != null) return false
    val active = store.activeGrantsFor(subject, nowWallMs)
    val denied = active.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
    val permitting = active.filter { it.isPermittingAt(nowWallMs) && it.capability !in denied }
    if (permitting.isEmpty()) return false
    if (bgRuntimeActiveForSubject && !hasForegroundHandoff) {
        return permitting.any {
            !it.allowBackground || it.hasAnyAlwaysAskOperation()
        }
    }
    return true
}

/**
 * Splits "may start receiving new requests" from "may finish the already-started in-flight turn" (#1029).
 * Natural ONCE depletion or a newly prepared receipt during POST must NOT cancel the active turn,
 * while explicit pause, revocation, retirement, lock, leaving chat, or a session cap stops immediately.
 */
internal fun shouldKeepForegroundGrantReceiverAlive(
    store: MobileGrantStore?,
    coordinator: MobileExecutionCoordinator?,
    subject: MobileGrantSubject?,
    inPrivateChatForeground: Boolean,
    screenUnlocked: Boolean,
    registered: Boolean,
    paused: Boolean,
    withdrawnOrPending: Boolean,
    retired: Boolean,
    hasPendingReceiptsOrUnconfirmedEffects: Boolean,
    hasExplicitActionChatSession: Boolean,
    bgRuntimeActiveForSubject: Boolean,
    ownedRequestIds: Set<String> = emptySet(),
    nowWallMs: Long = System.currentTimeMillis(),
    hasForegroundHandoff: Boolean = false,
): Boolean {
    if (shouldAutoReceiveForegroundGrants(
            store = store,
            subject = subject,
            inPrivateChatForeground = inPrivateChatForeground,
            screenUnlocked = screenUnlocked,
            registered = registered,
            paused = paused,
            withdrawnOrPending = withdrawnOrPending,
            retired = retired,
            hasPendingReceiptsOrUnconfirmedEffects = hasPendingReceiptsOrUnconfirmedEffects,
            hasExplicitActionChatSession = hasExplicitActionChatSession,
            bgRuntimeActiveForSubject = bgRuntimeActiveForSubject,
            hasForegroundHandoff = hasForegroundHandoff,
            nowWallMs = nowWallMs,
        )
    ) {
        return true
    }
    if (store == null || coordinator == null || subject == null || ownedRequestIds.isEmpty()) return false
    if (!inPrivateChatForeground || !screenUnlocked) return false
    if (!registered || paused || withdrawnOrPending || retired) return false
    if (hasExplicitActionChatSession) return false
    if (store.isRetired(subject) || store.activeSessionScopeCap(subject) != null) return false
    return ownedRequestIds.any { requestId ->
        coordinator.hasValidActiveRequest(subject, requestId, nowWallMs, screenUnlocked = true)
    }
}

internal fun isChatGrantSessionAlive(
    store: MobileGrantStore?,
    coordinator: MobileExecutionCoordinator?,
    subject: MobileGrantSubject?,
    nowWallMs: Long = System.currentTimeMillis(),
    screenUnlocked: Boolean? = null,
    scope: MobileActionScope? = null,
): Boolean {
    if (store == null || subject == null || store.isRetired(subject)) return false
    if (hasAnyPermittingGrant(store, subject, scope = scope, nowWallMs = nowWallMs)) return true
    return coordinator?.hasValidActiveOrDeliveringForSubject(subject, nowWallMs, screenUnlocked) == true
}

internal fun hasAnyPermittingGrant(
    store: MobileGrantStore?,
    subject: MobileGrantSubject?,
    nowWallMs: Long = System.currentTimeMillis(),
    scope: MobileActionScope? = null,
): Boolean {
    if (store == null || subject == null || store.isRetired(subject)) return false
    val active = store.activeGrantsFor(subject, nowWallMs)
    val denied = active.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
    return active.any { grant ->
        grant.isPermittingAt(nowWallMs) &&
            grant.capability !in denied &&
            (scope == null || grant.coversActionScope(scope))
    }
}

internal fun hasPersistentGrant(
    store: MobileGrantStore?,
    subject: MobileGrantSubject?,
    nowWallMs: Long = System.currentTimeMillis(),
    scope: MobileActionScope? = null,
): Boolean {
    if (store == null || subject == null) return false
    val active = store.activeGrantsFor(subject, nowWallMs)
    val denied = active.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
    return active.any { grant ->
        grant.isPermittingAt(nowWallMs) &&
            grant.capability !in denied &&
            grant.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED &&
            (scope == null || grant.coversActionScope(scope))
    }
}

internal fun hasPersistentBackgroundGrant(
    store: MobileGrantStore?,
    subject: MobileGrantSubject?,
    nowWallMs: Long = System.currentTimeMillis(),
    scope: MobileActionScope? = null,
): Boolean {
    if (store == null || subject == null) return false
    val active = store.activeGrantsFor(subject, nowWallMs)
    val denied = active.filter { it.duration == MobileGrantDuration.DENY }.mapTo(mutableSetOf()) { it.capability }
    return active.any { grant ->
        grant.isPermittingAt(nowWallMs) &&
            grant.capability !in denied &&
            grant.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED &&
            grant.allowBackground &&
            (scope == null || grant.coversActionScope(scope))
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

internal class ChatForegroundActionConsent(
    val request: MobileClaimedRequest,
    val requireConfirmation: MobileGrantDecision.RequireConfirmation,
    val decision: CompletableDeferred<MobileForegroundActionDecision> = CompletableDeferred(),
)

@Composable
internal fun MobileForegroundActionConfirmDialog(
    host: String,
    profile: String,
    request: MobileClaimedRequest,
    requireConfirmation: MobileGrantDecision.RequireConfirmation,
    properties: DialogProperties,
    onDecision: (MobileForegroundActionDecision) -> Unit,
) {
    MobileForegroundActionConfirmDialog(host, profile, request.id, request.operation, requireConfirmation, properties, onDecision)
}

@Composable
private fun MobileForegroundActionConfirmDialog(
    host: String,
    profile: String,
    requestId: String,
    operation: String,
    requireConfirmation: MobileGrantDecision.RequireConfirmation,
    properties: DialogProperties,
    onDecision: (MobileForegroundActionDecision) -> Unit,
    weeklyReminder: Boolean = false,
) {
    SelfAppControlGuard.ProtectScreen()
    val detailBody = requireConfirmation.review?.let { "${it.title}\n${it.details}" } ?: requireConfirmation.detail
    val targets = requireConfirmation.review?.calendarTargets.orEmpty()
    val requiresSelection = targets.size > 1
    var selectedCalendarId by remember(requestId, targets) {
        mutableStateOf(requireConfirmation.review?.preselectedCalendarId)
    }
    val selectedTarget = targets.firstOrNull { it.id == selectedCalendarId }
    val topBody =
        if (requiresSelection && requireConfirmation.review?.baseDetailsWithoutTarget != null) {
            val targetSummary =
                if (selectedTarget != null) {
                    "已选目标日历 · ${selectedTarget.displayLabel}\n同步说明 · ${selectedTarget.syncConsequence}"
                } else {
                    "目标日历 · 请在下方选择要写入的日历（共 ${targets.size} 个可写日历）"
                }
            "${requireConfirmation.review.title}\n${requireConfirmation.review.baseDetailsWithoutTarget}\n$targetSummary"
        } else {
            detailBody
        }
    SettingsConfirmDialog(
        title =
            if (weeklyReminder) {
                stringResource(R.string.parity_approval_title)
            } else {
                "确认 $profile 执行「${describeMobileOperation(operation)}」？"
            },
        confirmLabel = if (weeklyReminder) stringResource(R.string.parity_approval_allow_once) else "仅允许本次",
        cancelLabel = if (weeklyReminder) stringResource(R.string.parity_approval_deny) else "拒绝",
        confirmEnabled = !requiresSelection || selectedCalendarId != null,
        properties = properties,
        body = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("$host · $profile\n\n$topBody")
                if (requiresSelection) {
                    targets.forEach { target ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = selectedCalendarId == target.id,
                                        role = Role.RadioButton,
                                        onClick = { selectedCalendarId = target.id },
                                    ).padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = selectedCalendarId == target.id,
                                onClick = null,
                            )
                            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                                Text(target.displayLabel, style = MaterialTheme.typography.bodyMedium)
                                Text(target.syncConsequence, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
        onConfirm = {
            onDecision(
                MobileForegroundActionDecision(
                    approved = true,
                    selectedCalendarId =
                        if (requiresSelection) selectedCalendarId else requireConfirmation.review?.preselectedCalendarId,
                ),
            )
        },
        onDismiss = { onDecision(MobileForegroundActionDecision(approved = false)) },
    )
}

internal class ChatResultDeliveryPrompt(
    val capability: MobileCapability,
    val choice: CompletableDeferred<ResultDeliveryChoice> = CompletableDeferred(),
)

internal class MobileTemporarySendOwnership(
    val controller: MobileActionChat,
    val request: MobileActionChat.Request,
    val session: SessionState,
    val submitKey: String,
    val plan: MobileChatPlan,
    val owner: DashboardAccount,
    val profile: String,
) {
    fun verifyBeforeSlotMove(activeAccount: DashboardAccount?): Boolean =
        activeAccount === owner &&
            controller.current === request &&
            !request.explicitlyStopped &&
            request.isReceiverReady &&
            request.plan === plan &&
            request.chat.session === session &&
            plan.owner === owner &&
            plan.profile == profile &&
            session.botProfile == profile &&
            plan.access.current &&
            request.window.isActive(SystemClock.elapsedRealtime()) &&
            request.chat.visible()

    fun verifyForTurn(
        currentSession: SessionState,
        currentSubmitKey: String,
        activeAccount: DashboardAccount?,
    ): Boolean =
        currentSession === session &&
            currentSubmitKey == submitKey &&
            session.lastCreateKey == submitKey &&
            verifyBeforeSlotMove(activeAccount)
}

internal enum class TemporaryFirstSendWaitResult { NOT_APPLICABLE, READY, UNAVAILABLE }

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
    ) {
        val consent = MobileActionConsent()
        val finished = CompletableDeferred<Unit>()
        val receiverReady = CompletableDeferred<Boolean>()
        val temporaryHolderToken = UUID.randomUUID().toString()
        var entered by mutableStateOf(false)
        var status by mutableStateOf<String?>(null)
        var registeredAt by mutableStateOf<Long?>(null)
        var isReceiverReady by mutableStateOf(false)
            private set
        var explicitlyStopped by mutableStateOf(false)
        var pendingAction by mutableStateOf<ChatForegroundActionConsent?>(null)
        var pendingDelivery by mutableStateOf<ChatResultDeliveryPrompt?>(null)

        internal fun markReceiverReady(at: Long = SystemClock.elapsedRealtime()) {
            if (registeredAt == null) registeredAt = at
            isReceiverReady = true
            receiverReady.complete(true)
        }

        internal fun cancelReceiverReady() {
            receiverReady.complete(false)
        }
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

    internal fun temporaryNewChatRequest(session: SessionState): Request? =
        current?.takeIf {
            !it.persistentRegistration &&
                it.plan.newChat &&
                it.chat.session === session &&
                session.sessionId == null
        }

    internal suspend fun awaitTemporaryFirstSendReady(
        request: Request,
        session: SessionState,
    ): TemporaryFirstSendWaitResult {
        fun stillValid(): Boolean =
            current === request &&
                !request.explicitlyStopped &&
                request.chat.session === session &&
                request.plan.access.current &&
                request.window.isActive(SystemClock.elapsedRealtime())

        if (!stillValid()) return TemporaryFirstSendWaitResult.UNAVAILABLE
        if (request.isReceiverReady) return TemporaryFirstSendWaitResult.READY
        val becameReady = request.receiverReady.await()
        return if (becameReady && request.isReceiverReady && stillValid()) {
            TemporaryFirstSendWaitResult.READY
        } else {
            TemporaryFirstSendWaitResult.UNAVAILABLE
        }
    }

    fun start(
        plan: MobileChatPlan,
        scope: MobileActionScope,
        windowPolicy: MobileWindowPolicy = MobileWindowPolicy.legacyForegroundFiveMinutes(),
        unlocked: () -> Boolean = { true },
        revocationCheck: () -> Boolean = { true },
        persistentRegistration: Boolean = windowPolicy.isIndefinite,
    ): Boolean {
        val accepted = SystemClock.elapsedRealtime()
        if (current != null || !foreground()) return false
        if (windowPolicy.duration == MobileGrantDuration.DENY || !unlocked() || !revocationCheck()) return false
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
        current = Request(plan, chat, scope, window, persistentRegistration)
        return true
    }

    fun stop(
        request: Request,
        explicitUserStop: Boolean = false,
    ) {
        if (explicitUserStop) {
            request.explicitlyStopped = true
        }
        MobileRegistration.releaseTemporaryOwnerByToken(request.temporaryHolderToken)
        // Close first. A concurrent response or positive button click cannot revive a revoked window.
        request.window.close()
        request.cancelReceiverReady()
        request.consent.stop()
        request.pendingAction?.decision?.complete(MobileForegroundActionDecision(approved = false))
        request.pendingAction = null
        request.pendingDelivery?.choice?.complete(ResultDeliveryChoice.CANCEL)
        request.pendingDelivery = null
        if (current === request) current = null
    }

    suspend fun stopAndWait(profile: String) {
        val active = current ?: return
        if (active.plan.profile != profile) return
        stop(active, explicitUserStop = true)
        withTimeoutOrNull(2_000L) { active.finished.await() }
    }

    @Composable
    @NonRestartableComposable
    fun Banner(
        session: SessionState,
        visible: Boolean,
        suppressBanner: Boolean = false,
    ) {
        val request = current ?: return
        if (!visible || request.chat.session !== session) return
        if (!request.window.isActive(SystemClock.elapsedRealtime())) {
            LaunchedEffect(request) { stop(request) }
            return
        }
        LaunchedEffect(request) {
            while (true) {
                if (!request.window.isActive(SystemClock.elapsedRealtime())) {
                    stop(request)
                    break
                }
                delay(150L)
            }
        }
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
            val reg = MobileRegistration(context, account.storage, request.plan.profile, false)
            when {
                request.persistentRegistration -> {
                    reg.setPaused(true)
                    stop(request, explicitUserStop = true)
                    context.stopMobileProfile(account, request.plan.profile, clearPersisted = false)
                }
                reg.registered -> {
                    // Scoped temporary action chat overlaid on an existing persistent Bot registration:
                    // end ONLY this temporary chat session; never pause or stop unrelated daily receiving.
                    stop(request, explicitUserStop = true)
                }
                else -> {
                    stop(request, explicitUserStop = true)
                    context.stopMobileProfile(account, request.plan.profile)
                }
            }
        }
        val seconds = if (request.window.isIndefinite) 0L else secondsRemaining(request.window.expires)
        val secureProps = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
        val host =
            account.api.origin
                .toString()
                .removeSuffix("/")
        if (!suppressBanner) {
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
                            "${request.plan.profile} · 手机能力接收中",
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(request.scope.label, style = MaterialTheme.typography.bodySmall)
                        Text(
                            mobileDiscoveryNotice(
                                persistentRegistration = request.persistentRegistration,
                                receiverReady = request.isReceiverReady,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        request.status?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                    Column {
                        val stopLabel =
                            when {
                                request.window.isIndefinite && request.window.policy.allowBackground -> "暂停 · 后台运行"
                                request.window.isIndefinite -> "暂停 · 持续生效"
                                else -> "停止 · $seconds 秒"
                            }
                        val stopActionDesc =
                            if (request.window.isIndefinite) {
                                "暂停 ${request.plan.profile} 的手机操作接收"
                            } else {
                                "停止 ${request.plan.profile} 的手机操作接收"
                            }
                        TextButton(
                            onClick = ::stopExplicitly,
                            modifier = Modifier.semantics { contentDescription = stopActionDesc },
                        ) { Text(stopLabel) }
                    }
                }
            }
        }
        request.consent.Dialog(host, request.plan.profile)
        request.pendingAction?.let { fg ->
            MobileForegroundActionConfirmDialog(
                host = host,
                profile = request.plan.profile,
                request = fg.request,
                requireConfirmation = fg.requireConfirmation,
                properties = secureProps,
                onDecision = { fg.decision.complete(it) },
            )
        }
        request.pendingDelivery?.let { prompt ->
            SelfAppControlGuard.ProtectScreen()
            SettingsConfirmDialog(
                title = "服务器尚未确认操作结果",
                confirmLabel = "发送原结果",
                cancelLabel = "关闭",
                properties = secureProps,
                body = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text("$host · ${request.plan.profile} · ${prompt.capability.label}")
                        Text("手机操作已完成。再次发送原结果不会重做操作，关闭后只能核对回执。")
                        TextButton(onClick = { prompt.choice.complete(ResultDeliveryChoice.CHECK) }) { Text("仅核对") }
                    }
                },
                onConfirm = { prompt.choice.complete(ResultDeliveryChoice.RESUBMIT) },
                onDismiss = { prompt.choice.complete(ResultDeliveryChoice.CANCEL) },
            )
        }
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
    val registrationRevision by MobileRegistration.revision.collectAsState()
    var grantRevision by remember(request) { mutableIntStateOf(0) }
    val deliveryWindow = remember(request) { AtomicLong() }

    fun currentSubject(): MobileGrantSubject? =
        registration.activeDeviceId?.let { deviceId ->
            MobileGrantSubject(
                serverOrigin =
                    account.api.origin
                        .toString()
                        .removeSuffix("/"),
                accountIdentity = account.storage.identity,
                deviceId = deviceId,
                botProfile = profile,
            )
        }
    DisposableEffect(request, grantStore) {
        val sub =
            grantStore.addListener { changed ->
                val subject = currentSubject()
                if (changed == null || subject == null || changed.matches(subject)) {
                    grantRevision++
                }
            }
        onDispose { sub.close() }
    }
    LaunchedEffect(request, registrationRevision, grantRevision) {
        val subject = currentSubject()
        val holderToken = request.temporaryHolderToken.takeUnless { request.persistentRegistration }
        val revokedByGrants =
            request.persistentRegistration &&
                !isChatGrantSessionAlive(
                    grantStore,
                    grantCoordinator,
                    subject,
                    screenUnlocked = phone.unlocked(),
                    scope = request.scope,
                )
        val deniedCapability = isCapabilityExplicitlyDenied(grantStore, subject, request.scope.requiredCapability())
        val revokedByWindow = request.entered && !request.window.isActive(SystemClock.elapsedRealtime())
        if (registration.retired ||
            registration.withdrawn ||
            registration.isWithdrawalPendingForHolder(holderToken) ||
            registration.paused ||
            deniedCapability ||
            revokedByGrants ||
            revokedByWindow
        ) {
            controller.stop(request)
        }
    }
    DisposableEffect(request, lifecycle) {
        fun stopAll() {
            controller.stop(request, explicitUserStop = true)
            context.stopMobileProfile(account, profile)
        }
        val detach = account.attachView(::stopAll)
        val lock =
            phone.observe {
                if (!phone.unlocked()) {
                    deliveryWindow.incrementAndGet()
                    request.pendingDelivery?.choice?.complete(ResultDeliveryChoice.CANCEL)
                    request.pendingDelivery = null
                }
                if (!request.persistentRegistration ||
                    shouldTeardownConnectorOnScreenLock(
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
                    deliveryWindow.incrementAndGet()
                    request.pendingDelivery?.choice?.complete(ResultDeliveryChoice.CANCEL)
                    request.pendingDelivery = null
                    val handoff =
                        request.persistentRegistration &&
                            !registration.paused &&
                            shouldHandoffToBackgroundService(
                                explicitlyStopped = request.explicitlyStopped,
                                windowActive = request.window.isActive(SystemClock.elapsedRealtime()),
                                windowAllowBackground = request.window.policy.allowBackground,
                                store = grantStore,
                                subject = currentSubject(),
                            )
                    if (handoff) {
                        currentSubject()?.let {
                            runCatching { MobileConnectorBackgroundService.startIfEligible(context, it) }
                        }
                    }
                    controller.stop(request)
                }
            }
        lifecycle.addObserver(observer)
        onDispose {
            deliveryWindow.incrementAndGet()
            lifecycle.removeObserver(observer)
            lock.close()
            detach()
            val handoff =
                request.persistentRegistration &&
                    !registration.paused &&
                    shouldHandoffToBackgroundService(
                        explicitlyStopped = request.explicitlyStopped,
                        windowActive = request.window.isActive(SystemClock.elapsedRealtime()),
                        windowAllowBackground = request.window.policy.allowBackground,
                        store = grantStore,
                        subject = currentSubject(),
                    )
            if (handoff) {
                currentSubject()?.let {
                    runCatching { MobileConnectorBackgroundService.startIfEligible(context, it) }
                }
            }
            controller.stop(request)
        }
    }
    LaunchedEffect(request) {
        request.plan.access.awaitRevocation()
        context.stopMobileProfile(account, profile)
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
        val activeWindow = deliveryWindow.get()
        var failure: String? = null
        val holderToken = request.temporaryHolderToken.takeUnless { request.persistentRegistration }
        try {
            // Do not publish a device until the exact conversation and stop control are both on screen.
            val visible =
                withTimeoutOrNull(4_000L) { snapshotFlow { request.entered }.first { it } } == true
            check(visible && request.window.remaining(SystemClock.elapsedRealtime()) > 0L)
            check(
                !registration.isWithdrawalPendingForHolder(holderToken) &&
                    !registration.retired &&
                    !registration.withdrawn &&
                    !registration.paused &&
                    effects.unconfirmed == null,
            )
            check(!isCapabilityExplicitlyDenied(grantStore, currentSubject(), request.scope.requiredCapability()))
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
                    },
                    onReceiverReady = {
                        request.markReceiverReady()
                    },
                    actionWindow = request.window,
                    phone = phone,
                    grantStore = grantStore,
                    grantCoordinator = grantCoordinator,
                    allowBackground = request.window.policy.allowBackground,
                    allowScreenLocked = request.window.policy.allowScreenLocked,
                    wasExplicitlyStopped = { request.explicitlyStopped },
                    temporaryHolderToken = holderToken,
                    inForegroundActive = {
                        deliveryWindow.get() == activeWindow &&
                            lifecycle.currentState == Lifecycle.State.RESUMED
                    },
                    deliveryInForeground = {
                        deliveryWindow.get() == activeWindow &&
                            phone.unlocked() &&
                            lifecycle.currentState == Lifecycle.State.RESUMED
                    },
                    reviewDelivery = { capability ->
                        if (lifecycle.currentState != Lifecycle.State.RESUMED || deliveryWindow.get() != activeWindow) {
                            ResultDeliveryChoice.CANCEL
                        } else {
                            val prompt = ChatResultDeliveryPrompt(capability)
                            val subject = currentSubject()
                            val revoke =
                                grantStore.addListener { changed ->
                                    if ((changed == null || subject == null || changed.matches(subject)) &&
                                        !isChatGrantSessionAlive(
                                            grantStore,
                                            grantCoordinator,
                                            subject,
                                            screenUnlocked = phone.unlocked(),
                                        )
                                    ) {
                                        prompt.choice.complete(ResultDeliveryChoice.CANCEL)
                                    }
                                }
                            request.pendingDelivery = prompt
                            try {
                                prompt.choice.await()
                            } finally {
                                revoke.close()
                                if (request.pendingDelivery === prompt) request.pendingDelivery = null
                            }
                        }
                    },
                    confirmForegroundActionChoice = { req, requireConfirm ->
                        if (lifecycle.currentState != Lifecycle.State.RESUMED) {
                            MobileForegroundActionDecision(approved = false)
                        } else {
                            val consentRequest = ChatForegroundActionConsent(req, requireConfirm)
                            request.pendingAction = consentRequest
                            try {
                                consentRequest.decision.await()
                            } finally {
                                if (request.pendingAction === consentRequest) request.pendingAction = null
                            }
                        }
                    },
                )
            session.run(status = {}) { false }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            failure =
                when {
                    error is MobileSetupProblem -> error.explanation.ifBlank { error.availability.problem ?: "当前无法接收手机操作。" }
                    error.message == "已有共享任务正在处理" -> "另一个页面正在处理手机共享，请先停止该操作后再试。"
                    else ->
                        when (sharingAvailabilityFailure(error)) {
                            SharingAvailability.LoginRequired -> "登录已失效，请重新登录。本机权限配置已保留。"
                            SharingAvailability.Denied -> "当前账号无权使用此 Bot，或配对已失效，请在手机授权页检查。"
                            SharingAvailability.Offline -> "网络暂时断开，本机授权未变化。联网后可手动重连。"
                            else -> "接收已停止，请检查连接、系统权限和当前私聊。"
                        }
                }
        } finally {
            request.cancelReceiverReady()
            MobileRegistration.releaseTemporaryOwnerByToken(request.temporaryHolderToken)
            controller.stop(request)
            request.finished.complete(Unit)
            if (dashboard.account === account && controller.current == null) {
                val message =
                    when {
                        effects.unconfirmed != null -> "操作或回执未确认，请先在手机核对，勿重复创建。"
                        registration.permanentWithdrawalPending -> "本机已停止接收；服务器撤销尚未确认，请到手机授权页面重试。"
                        registration.temporaryCleanupPending -> "本机已停止接收；临时登记尚未确认撤销，请到手机授权页面重试。"
                        failure != null -> failure
                        registration.withdrawn -> "已停止接收并撤销临时登记。"
                        !request.persistentRegistration && !registration.registered && !registration.withdrawalPending ->
                            "已停止接收并撤销临时登记。"
                        !request.persistentRegistration && registration.registered && !registration.paused ->
                            "已停止本次临时操作接收，原持续授权设置已保留。"
                        request.persistentRegistration && registration.paused -> "已暂停接收，授权设置已保留，可随时恢复。"
                        request.persistentRegistration -> "已暂离前台，授权设置仍按配置生效。"
                        else -> "已停止接收。"
                    }
                announce(message)
            }
        }
    }
    return controller
}

private enum class ForegroundIntake { IDLE, POLL, FINISH }

private class LocalCalendarPendingPrompt(
    val request: LocalCalendarConfirmationRequest,
    val isCancelled: () -> Boolean,
    val decision: CompletableDeferred<LocalCalendarConfirmationResult> = CompletableDeferred(),
)

/**
 * Keeps foreground-only or ALWAYS_ASK paired grants active while the user is inside an ordinary
 * private chat with that Bot, without forcing an extra trip to Settings. Never overrides explicit
 * Pause, withdrawal, group rooms, active [MobileActionChat] sessions, or [MobileSessionScopeCap].
 */
@Composable
internal fun ForegroundMobileGrantReceiver(
    account: DashboardAccount?,
    profile: String?,
    inPrivateChatForeground: Boolean,
    hasExplicitActionChatSession: Boolean,
    activeSessionId: String? = null,
    receiptNotice: @Composable (DashboardAccount, String, CoroutineScope) -> Unit = { _, _, _ -> },
    pendingNotice: @Composable (MobileGrantSubject, ForegroundHandoffRetry?) -> Unit = { _, _ -> },
) {
    if (account == null || profile.isNullOrBlank()) return
    val context = LocalContext.current
    val lifecycle = (LocalActivity.current as? LifecycleOwner)?.lifecycle ?: return
    val phone = remember(context) { AndroidPhoneLock(context) }
    val grantStore = remember(context) { MobileGrantStore.forContext(context) }
    val grantCoordinator = remember(grantStore) { MobileExecutionCoordinator(grantStore) }
    val registration = remember(account, profile) { MobileRegistration(context, account.storage, profile, false) }
    val receipts = remember(account, profile) { MobileReceiptLog(context, account.storage, profile) }
    val effects = remember(account, profile) { MobileEffectLedger(context, account.storage, profile) }
    val registrationRevision by MobileRegistration.revision.collectAsState()
    val bgSubject by MobileConnectorBackgroundRegistry.activeRuntimeSubject.collectAsState()
    var grantRevision by remember(account, profile) { mutableIntStateOf(0) }
    var lifecycleResumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState == Lifecycle.State.RESUMED) }
    var screenUnlocked by remember(phone) { mutableStateOf(phone.unlocked()) }
    var pendingAction by remember(account, profile) { mutableStateOf<ChatForegroundActionConsent?>(null) }
    var pendingDelivery by remember(account, profile) { mutableStateOf<ChatResultDeliveryPrompt?>(null) }
    var pendingLocalCalendar by remember(account, profile) { mutableStateOf<LocalCalendarPendingPrompt?>(null) }
    val subject =
        remember(account, profile, registrationRevision) {
            registration.activeDeviceId?.let { deviceId ->
                MobileGrantSubject(
                    serverOrigin =
                        account.api.origin
                            .toString()
                            .removeSuffix("/"),
                    accountIdentity = account.storage.identity,
                    deviceId = deviceId,
                    botProfile = profile,
                )
            }
        }
    val ownedRequestIds = remember(account, profile, subject) { ConcurrentHashMap.newKeySet<String>() }
    var ownedRevision by remember(account, profile, subject) { mutableIntStateOf(0) }
    val deliveryWindow = remember(account, profile) { AtomicLong() }
    val currentHasExplicitActionChat by rememberUpdatedState(hasExplicitActionChatSession)
    val currentActiveSessionId by rememberUpdatedState(activeSessionId)

    fun maybeHandoffToBackground() {
        val activeSubject = subject ?: return
        if (currentHasExplicitActionChat ||
            registration.paused ||
            registration.withdrawn ||
            registration.withdrawalPending ||
            registration.retired ||
            receipts.hasPending ||
            effects.unconfirmed != null ||
            grantStore.isRetired(activeSubject)
        ) {
            return
        }
        if (shouldHandoffToBackgroundService(
                explicitlyStopped = false,
                windowActive = true,
                windowAllowBackground = false,
                store = grantStore,
                subject = activeSubject,
            )
        ) {
            if (!MobileConnectorBackgroundRegistry.nudgeRunningRuntimeFor(activeSubject)) {
                runCatching { MobileConnectorBackgroundService.startIfEligible(context, activeSubject) }
            }
        }
    }

    DisposableEffect(account, profile, inPrivateChatForeground, lifecycle, phone, grantStore) {
        val mainHandler = Handler(Looper.getMainLooper())
        val runOnMain: (() -> Unit) -> Unit = { action ->
            if (Looper.myLooper() == Looper.getMainLooper()) action() else mainHandler.post(action)
        }
        val cancelLocalPrompt: (String) -> Unit = { reason ->
            runOnMain {
                pendingLocalCalendar?.decision?.complete(
                    LocalCalendarConfirmationResult(approved = false, reasonCode = reason),
                )
                pendingLocalCalendar = null
            }
        }
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                    cancelLocalPrompt("confirmation_unavailable")
                }
            }
        val lock =
            phone.observe {
                if (!phone.unlocked()) cancelLocalPrompt("confirmation_unavailable")
            }
        val grantSub =
            grantStore.addListener { changed ->
                runOnMain {
                    val active = pendingLocalCalendar ?: return@runOnMain
                    val targetSubject = active.request.ownership.subject
                    val targetGrantId =
                        active.request.requireConfirmation.grant
                            ?.grantId
                    if (changed != null && !changed.matches(targetSubject)) return@runOnMain
                    val stillActive =
                        !grantStore.isRetired(targetSubject) &&
                            (
                                targetGrantId == null ||
                                    grantStore.isGrantStillActive(
                                        targetSubject,
                                        targetGrantId,
                                        localCalendarHandlerEnabled =
                                            active.request.ownership.channel == LocalCalendarBridgeProtocol.CHANNEL,
                                    )
                            )
                    if (!stillActive) {
                        cancelLocalPrompt("confirmation_unavailable")
                    }
                }
            }
        lifecycle.addObserver(observer)
        val reg =
            LocalCalendarConfirmationHub.registerHost(
                accountIdentity = account.storage.identity,
                profile = profile,
                isActive = {
                    inPrivateChatForeground &&
                        lifecycle.currentState == Lifecycle.State.RESUMED &&
                        phone.unlocked()
                },
                activeSessionIdProvider = { currentActiveSessionId },
            ) { req, isCancelled ->
                val reqSession = req.ownership.sessionId
                val matchesSession = reqSession.isBlank() || currentActiveSessionId == reqSession
                if (!inPrivateChatForeground ||
                    lifecycle.currentState != Lifecycle.State.RESUMED ||
                    !phone.unlocked() ||
                    !matchesSession
                ) {
                    LocalCalendarConfirmationResult(approved = false, reasonCode = "confirmation_unavailable")
                } else if (isCancelled()) {
                    LocalCalendarConfirmationResult(approved = false, reasonCode = "cancelled")
                } else {
                    val prompt = LocalCalendarPendingPrompt(req, isCancelled)
                    runOnMain { pendingLocalCalendar = prompt }
                    try {
                        prompt.decision.await()
                    } finally {
                        runOnMain {
                            if (pendingLocalCalendar === prompt) pendingLocalCalendar = null
                        }
                    }
                }
            }
        onDispose {
            reg.close()
            grantSub.close()
            lock.close()
            lifecycle.removeObserver(observer)
            cancelLocalPrompt("confirmation_unavailable")
        }
    }
    LaunchedEffect(pendingLocalCalendar, activeSessionId) {
        val active = pendingLocalCalendar ?: return@LaunchedEffect
        val requiredSession = active.request.ownership.sessionId
        if (requiredSession.isNotBlank() && activeSessionId != requiredSession) {
            active.decision.complete(LocalCalendarConfirmationResult(approved = false, reasonCode = "confirmation_unavailable"))
            return@LaunchedEffect
        }
        while (!active.decision.isCompleted) {
            if (active.isCancelled()) {
                active.decision.complete(LocalCalendarConfirmationResult(approved = false, reasonCode = "cancelled"))
                break
            }
            delay(100L)
        }
    }
    DisposableEffect(grantStore, subject) {
        val sub =
            grantStore.addListener { changed ->
                if (changed == null || subject == null || changed.matches(subject)) {
                    grantRevision++
                }
            }
        onDispose { sub.close() }
    }
    DisposableEffect(lifecycle, phone, account, profile, subject, registration, grantStore) {
        val observer =
            LifecycleEventObserver { _, event ->
                lifecycleResumed = lifecycle.currentState == Lifecycle.State.RESUMED
                // PhoneLock only broadcasts screen-OFF, so always re-read live unlock state on resume (#1030 ①).
                screenUnlocked = phone.unlocked()
                if (event == Lifecycle.Event.ON_PAUSE) {
                    deliveryWindow.incrementAndGet()
                    pendingDelivery?.choice?.complete(ResultDeliveryChoice.CANCEL)
                    pendingDelivery = null
                    pendingAction?.decision?.complete(MobileForegroundActionDecision(approved = false))
                    pendingAction = null
                    maybeHandoffToBackground()
                }
            }
        val lock =
            phone.observe {
                val unlocked = phone.unlocked()
                screenUnlocked = unlocked
                if (!unlocked) {
                    deliveryWindow.incrementAndGet()
                    pendingDelivery?.choice?.complete(ResultDeliveryChoice.CANCEL)
                    pendingDelivery = null
                    pendingAction?.decision?.complete(MobileForegroundActionDecision(approved = false))
                    pendingAction = null
                }
            }
        // Some unlocks deliver RESUMED while keyguard is still locked, without a second resume.
        val present =
            phone.observeUserPresent {
                if (lifecycle.currentState == Lifecycle.State.RESUMED) screenUnlocked = phone.unlocked()
            }
        lifecycle.addObserver(observer)
        onDispose {
            deliveryWindow.incrementAndGet()
            lifecycle.removeObserver(observer)
            present.close()
            lock.close()
            pendingDelivery?.choice?.complete(ResultDeliveryChoice.CANCEL)
            pendingDelivery = null
            pendingAction?.decision?.complete(MobileForegroundActionDecision(approved = false))
            pendingAction = null
            maybeHandoffToBackground()
        }
    }
    val bgActiveForSubject = subject != null && bgSubject?.matches(subject) == true
    val hasPendingReceiptsOrUnconfirmed = receipts.hasPending || effects.unconfirmed != null
    val registry = MobileConnectorBackgroundRegistry
    val handoffRevision by registry.foregroundHandoffRevision.collectAsState()
    val privateChat by rememberUpdatedState(inPrivateChatForeground)

    fun currentTicket(): ForegroundHandoffTicket? {
        if (subject == null || !registry.hasForegroundHandoff(subject)) return null
        return registry.foregroundHandoffTicket(subject, grantStore.sessionEpochFor(subject) + registration.sessionEpoch, grantCoordinator)
    }
    var failure by remember(account, profile, subject) { mutableStateOf<ForegroundHandoffFailure?>(null) }
    // Removing the last item must not cancel this effect before the receipt reservation takes ownership.
    var drainingHandoff by remember(account, profile, subject) { mutableStateOf(false) }
    var handoffRelease by remember(account, profile, subject) { mutableIntStateOf(0) }
    val intake =
        remember(
            subject,
            handoffRevision,
            handoffRelease,
            drainingHandoff,
            inPrivateChatForeground,
            lifecycleResumed,
            screenUnlocked,
            registrationRevision,
            grantRevision,
            ownedRevision,
            hasExplicitActionChatSession,
            bgActiveForSubject,
            hasPendingReceiptsOrUnconfirmed,
        ) {
            fun canReceive(
                handoff: Boolean,
                finishOwned: Boolean = true,
            ) = shouldKeepForegroundGrantReceiverAlive(
                store = grantStore,
                coordinator = grantCoordinator,
                subject = subject,
                inPrivateChatForeground = inPrivateChatForeground && lifecycleResumed,
                screenUnlocked = screenUnlocked,
                registered = registration.registered,
                paused = registration.paused,
                withdrawnOrPending = registration.withdrawn || registration.withdrawalPending,
                retired = registration.retired,
                hasPendingReceiptsOrUnconfirmedEffects = hasPendingReceiptsOrUnconfirmed,
                hasExplicitActionChatSession = hasExplicitActionChatSession,
                bgRuntimeActiveForSubject = bgActiveForSubject,
                hasForegroundHandoff = handoff,
                ownedRequestIds = if (finishOwned) ownedRequestIds.toSet() else emptySet(),
            )
            when {
                canReceive(false, finishOwned = false) -> ForegroundIntake.POLL
                ownedRequestIds.isNotEmpty() && canReceive(false) -> ForegroundIntake.FINISH
                subject != null &&
                    bgActiveForSubject &&
                    (drainingHandoff || MobileConnectorBackgroundRegistry.hasForegroundHandoff(subject)) &&
                    canReceive(true) &&
                    (
                        drainingHandoff ||
                            MobileConnectorBackgroundRegistry.foregroundHandoffSummary(
                                subject,
                                grantStore.sessionEpochFor(subject) + registration.sessionEpoch,
                                grantCoordinator,
                            ) != null
                    ) -> ForegroundIntake.FINISH
                else -> ForegroundIntake.IDLE
            }
        }
    val shouldRun = intake != ForegroundIntake.IDLE
    val allowClaim by rememberUpdatedState(intake == ForegroundIntake.POLL)
    val retries =
        key(account, profile, subject) {
            rememberForegroundHandoffRetryWindow(
                shouldRun = shouldRun,
                privateChat = inPrivateChatForeground,
                resumed = lifecycleResumed,
                unlocked = screenUnlocked,
                explicitSession = hasExplicitActionChatSession,
                awaitingReceipt = hasPendingReceiptsOrUnconfirmed,
            )
        }
    LaunchedEffect(shouldRun, account, profile, subject, handoffRelease) {
        var yieldedToBackground = false
        val retry = retries.take()
        if (!shouldRun || subject == null || hasExplicitActionChatSession) return@LaunchedEffect
        // Recomposition, a second claim or the end of a server wait is not a retry.
        val ticket = currentTicket()
        if (retry == null && ticket != null && (ticket.failure != null || failure != null)) {
            failure = ticket.failure ?: failure
            return@LaunchedEffect
        }
        if (retry != null && !retry.start()) {
            failure =
                retry.ticket.failure ?: ForegroundHandoffFailure(ForegroundHandoffRetryReason.UNAVAILABLE, System.nanoTime() / 1_000_000L)
            return@LaunchedEffect
        }
        failure = null
        val activeWindow = deliveryWindow.get()
        // Never stop an active background runtime here (#1030 ② / #1031): let single-flight claim fencing coordinate safely.
        val livePolicy = resolveActionWindowPolicy(grantStore, subject)
        val session =
            MobileSharingSession(
                context = context,
                account = account,
                profile = profile,
                calendar = null,
                source = LocalCalendarSource(context),
                phone = phone,
                grantStore = grantStore,
                grantCoordinator = grantCoordinator,
                grantDrivenListening = true,
                retryHandoff = retry,
                onHandoffDraining = { drainingHandoff = it },
                allowForegroundClaim = {
                    if (!allowClaim) yieldedToBackground = true
                    !yieldedToBackground
                },
                allowBackground = livePolicy.allowBackground,
                allowScreenLocked = livePolicy.allowScreenLocked,
                onOwnedRequestChanged = { reqId, active ->
                    if (active) ownedRequestIds.add(reqId) else ownedRequestIds.remove(reqId)
                    ownedRevision++
                },
                inForegroundActive = {
                    deliveryWindow.get() == activeWindow &&
                        lifecycle.currentState == Lifecycle.State.RESUMED
                },
                deliveryInForeground = {
                    deliveryWindow.get() == activeWindow &&
                        phone.unlocked() &&
                        lifecycle.currentState == Lifecycle.State.RESUMED
                },
                reviewDelivery = { capability ->
                    if (lifecycle.currentState != Lifecycle.State.RESUMED || deliveryWindow.get() != activeWindow) {
                        ResultDeliveryChoice.CANCEL
                    } else {
                        val prompt = ChatResultDeliveryPrompt(capability)
                        val revoke =
                            grantStore.addListener { changed ->
                                if ((changed == null || changed.matches(subject)) &&
                                    !isChatGrantSessionAlive(
                                        grantStore,
                                        grantCoordinator,
                                        subject,
                                        screenUnlocked = phone.unlocked(),
                                    )
                                ) {
                                    prompt.choice.complete(ResultDeliveryChoice.CANCEL)
                                }
                            }
                        pendingDelivery = prompt
                        try {
                            prompt.choice.await()
                        } finally {
                            revoke.close()
                            if (pendingDelivery === prompt) pendingDelivery = null
                        }
                    }
                },
                confirmForegroundActionChoice = { req, requireConfirm ->
                    if (lifecycle.currentState != Lifecycle.State.RESUMED || deliveryWindow.get() != activeWindow) {
                        MobileForegroundActionDecision(approved = false)
                    } else {
                        val consentRequest = ChatForegroundActionConsent(req, requireConfirm)
                        pendingAction = consentRequest
                        try {
                            consentRequest.decision.await()
                        } finally {
                            if (pendingAction === consentRequest) pendingAction = null
                        }
                    }
                },
            )
        try {
            session.run(status = {}) { false }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            // Keep only a safe reason. Even if a handoff arrives later, this listener has exited.
            val stopped = foregroundHandoffFailure(error, System.nanoTime() / 1_000_000L)
            currentTicket()?.failure = stopped
            failure = stopped
        } finally {
            drainingHandoff = false
            // Re-evaluate even if a new handoff arrives between the last take and unregister.
            if (yieldedToBackground) handoffRelease++
            pendingAction?.decision?.complete(MobileForegroundActionDecision(approved = false))
            pendingAction = null
            pendingDelivery?.choice?.complete(ResultDeliveryChoice.CANCEL)
            pendingDelivery = null
        }
    }
    val secureProps = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn)
    val host =
        account.api.origin
            .toString()
            .removeSuffix("/")
    val canShowNotice =
        pendingAction == null &&
            pendingDelivery == null &&
            pendingLocalCalendar == null &&
            !hasExplicitActionChatSession &&
            inPrivateChatForeground &&
            lifecycleResumed &&
            screenUnlocked
    // Keep the outcome alive after its row disappears, but never past this visible chat.
    val reviewScope = key(account, profile, activeSessionId, deliveryWindow.get(), canShowNotice) { rememberCoroutineScope() }
    if (canShowNotice && receipts.hasPending) {
        // A receipt can outlive a handoff or temporary registration. Never interrupt its POST.
        if (ownedRequestIds.isEmpty()) receiptNotice(account, profile, reviewScope)
    } else if (canShowNotice && subject != null) {
        val failed = failure
        val retry =
            when {
                hasPendingReceiptsOrUnconfirmed ->
                    ForegroundHandoffRetry(ForegroundHandoffRetryReason.REVIEW_RECEIPT, 0L, null)
                failed != null && shouldRun && registry.hasForegroundHandoff(subject) -> {
                    val auth = account.api.nativeGateway.authenticationGeneration
                    val services = account.api.services
                    val window = deliveryWindow.get()
                    val epoch = grantStore.sessionEpochFor(subject) + registration.sessionEpoch
                    val ticket = registry.foregroundHandoffTicket(subject, epoch, grantCoordinator)
                    if (ticket == null) {
                        null
                    } else {
                        val entryFailure = ticket.failure
                        val problem = remember(failed, entryFailure) { entryFailure ?: failed.forAnotherRequest() }

                        fun currentWait() = problem.waitMs(System.nanoTime() / 1_000_000L, services.handoffWaitMs(subject))
                        val wait by remember(services, subject, problem) {
                            services.observeHandoffWaitMs(subject, problem)
                        }.collectAsState(initial = currentWait())
                        val current = {
                            deliveryWindow.get() == window &&
                                lifecycle.currentState == Lifecycle.State.RESUMED &&
                                phone.unlocked() &&
                                privateChat &&
                                !currentHasExplicitActionChat &&
                                DashboardSessions.get(context).account === account &&
                                account.api.hasSession() &&
                                account.api.services === services &&
                                auth == account.api.nativeGateway.authenticationGeneration &&
                                registration.activeDeviceId == subject.deviceId &&
                                registration.registered &&
                                !registration.paused &&
                                !registration.withdrawn &&
                                !registration.withdrawalPending &&
                                !registration.retired &&
                                !receipts.hasPending &&
                                effects.unconfirmed == null &&
                                !grantStore.isRetired(subject) &&
                                grantStore.activeSessionScopeCap(subject) == null &&
                                epoch == grantStore.sessionEpochFor(subject) + registration.sessionEpoch &&
                                ticket === registry.foregroundHandoffTicket(subject, epoch, grantCoordinator) &&
                                currentWait() == 0L
                        }
                        problem.notice(wait) {
                            if (failure === failed && retries.request(ticket, problem, current)) {
                                failure = null
                                handoffRelease++
                            }
                        }
                    }
                }
                else -> null
            }
        pendingNotice(subject, retry)
    }
    pendingLocalCalendar?.let { prompt ->
        val req = prompt.request
        MobileForegroundActionConfirmDialog(
            host = host,
            profile = profile,
            requestId = req.id,
            operation = req.action,
            weeklyReminder = req.ownership.channel == WeeklyReminderProtocol.CHANNEL,
            requireConfirmation = req.requireConfirmation,
            properties = secureProps,
            onDecision = { decision ->
                prompt.decision.complete(
                    LocalCalendarConfirmationResult(
                        approved = decision.approved,
                        selectedCalendarId = decision.selectedCalendarId,
                        reasonCode = if (decision.approved) null else "user_cancelled",
                    ),
                )
            },
        )
    }
    pendingAction?.let { fg ->
        MobileForegroundActionConfirmDialog(
            host = host,
            profile = profile,
            request = fg.request,
            requireConfirmation = fg.requireConfirmation,
            properties = secureProps,
            onDecision = { fg.decision.complete(it) },
        )
    }
    pendingDelivery?.let { prompt ->
        SelfAppControlGuard.ProtectScreen()
        SettingsConfirmDialog(
            title = "服务器尚未确认操作结果",
            confirmLabel = "发送原结果",
            cancelLabel = "关闭",
            properties = secureProps,
            body = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("$host · $profile · ${prompt.capability.label}")
                    Text("手机操作已完成。再次发送原结果不会重做操作，关闭后只能核对回执。")
                    TextButton(onClick = { prompt.choice.complete(ResultDeliveryChoice.CHECK) }) { Text("仅核对") }
                }
            },
            onConfirm = { prompt.choice.complete(ResultDeliveryChoice.RESUBMIT) },
            onDismiss = { prompt.choice.complete(ResultDeliveryChoice.CANCEL) },
        )
    }
}
