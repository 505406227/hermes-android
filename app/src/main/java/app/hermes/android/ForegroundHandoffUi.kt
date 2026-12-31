package app.hermes.android

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesStateBanner
import app.hermes.android.designsystem.HermesStateTone
import kotlinx.coroutines.delay

internal enum class ForegroundHandoffDestination { CURRENT_CHAT, PRIVATE_HISTORY }

internal class HandoffRecovery(
    val message: String,
    val label: String,
    val action: (() -> Unit)?,
) {
    fun guarded(allowed: () -> Boolean): HandoffRecovery {
        val run = action ?: return this
        return HandoffRecovery(message, label) { if (allowed()) run() }
    }
}

internal fun ForegroundHandoffRetry.recovery(review: () -> Unit): HandoffRecovery {
    val explanation =
        when (reason) {
            ForegroundHandoffRetryReason.NETWORK -> "暂时无法连接，请检查网络"
            ForegroundHandoffRetryReason.SERVER_BUSY -> "服务暂时不可用"
            ForegroundHandoffRetryReason.LOGIN -> "请检查登录和本机配对状态"
            ForegroundHandoffRetryReason.ACCESS -> "请检查当前 Bot 的访问权限和本机配对状态"
            ForegroundHandoffRetryReason.REVIEW_RECEIPT -> return HandoffRecovery("上次操作的结果尚未确认", "核对上次结果", review)
            ForegroundHandoffRetryReason.UNAVAILABLE -> "暂时无法接收手机请求"
        }
    val message = if (remainingSeconds > 0) "$explanation。还需等待 $remainingSeconds 秒" else explanation
    return HandoffRecovery(message, "重试接收", retry.takeIf { remainingSeconds <= 0 })
}

/** Navigation carries no request content, lease, session guess, or approval. */
internal data class ForegroundHandoffItem(
    val subject: MobileGrantSubject,
    val sessionEpoch: Long,
    val count: Int,
    val nextExpiryWallMs: Long,
    val revision: Long,
) {
    fun destination(
        expected: MobileGrantSubject,
        expectedSessionEpoch: Long,
        currentProfile: String?,
        livePrivate: Boolean,
        nowWallMs: Long,
        displayed: ForegroundHandoffItem? = null,
    ): ForegroundHandoffDestination? =
        when {
            displayed != null && displayed != this -> null
            !subject.matches(expected) || sessionEpoch != expectedSessionEpoch || count <= 0 || nowWallMs >= nextExpiryWallMs -> null
            livePrivate && currentProfile == subject.botProfile -> ForegroundHandoffDestination.CURRENT_CHAT
            else -> ForegroundHandoffDestination.PRIVATE_HISTORY
        }

    fun includesConversation(
        profile: String?,
        isRoom: Boolean,
    ): Boolean = !isRoom && profile == subject.botProfile
}

/** Resume and unlock can arrive in either order, with no intervening queue change. */
internal fun observeHandoffVisibility(
    lifecycle: Lifecycle,
    phone: PhoneLock,
    observeUserPresent: (() -> Unit) -> AutoCloseable,
    visible: (Boolean) -> Unit,
): AutoCloseable {
    fun refresh() = visible(lifecycle.currentState == Lifecycle.State.RESUMED && phone.unlocked())

    val observer = LifecycleEventObserver { _, _ -> refresh() }
    val lock = phone.observe { visible(false) }
    val unlock = observeUserPresent(::refresh)
    lifecycle.addObserver(observer)
    refresh()
    return AutoCloseable {
        lifecycle.removeObserver(observer)
        unlock.close()
        lock.close()
    }
}

internal fun readForegroundHandoff(
    context: Context,
    account: DashboardAccount,
    profile: String,
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator,
): ForegroundHandoffItem? =
    runCatching {
        val subject = resolveActiveMobileGrantSubject(context, account.api, account, profile) ?: return null
        val registry = MobileConnectorBackgroundRegistry
        if (!registry.hasForegroundHandoff(subject)) return null
        val registration = MobileRegistration(context, account.storage, profile, previous = false)
        if (registration.activeDeviceId != subject.deviceId || registration.paused || store.isRetired(subject)) return null
        val epoch = store.sessionEpochFor(subject) + registration.sessionEpoch
        val revision = registry.foregroundHandoffRevision.value
        val summary = registry.foregroundHandoffSummary(subject, epoch, coordinator) ?: return null
        if (registry.foregroundHandoffRevision.value != revision) return null
        ForegroundHandoffItem(subject, epoch, summary.count, summary.nextExpiryWallMs, revision)
    }.getOrNull()

@Composable
internal fun rememberHandoffVisibility(phone: AndroidPhoneLock): Boolean {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var unlocked by remember(lifecycle, phone) { mutableStateOf(lifecycle.currentState == Lifecycle.State.RESUMED && phone.unlocked()) }
    DisposableEffect(lifecycle, phone) {
        val watch = observeHandoffVisibility(lifecycle, phone, phone::observeUserPresent) { unlocked = it }
        onDispose { watch.close() }
    }
    return unlocked
}

@Composable
internal fun rememberForegroundHandoffs(
    account: DashboardAccount?,
    verifiedProfiles: List<String>,
    canShow: (String) -> Boolean,
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator,
    phone: AndroidPhoneLock,
): List<ForegroundHandoffItem> {
    val revision by MobileConnectorBackgroundRegistry.foregroundHandoffRevision.collectAsState()
    if (account == null || verifiedProfiles.isEmpty() || revision == 0L) return emptyList()
    val context = LocalContext.current
    val registrationRevision by MobileRegistration.revision.collectAsState()
    // Check known registrations against the in-memory queue before reading any per-Bot grant snapshots.
    val candidates =
        remember(context, account, verifiedProfiles, revision, registrationRevision) {
            verifiedProfiles.filter { profile ->
                val subject = resolveActiveMobileGrantSubject(context, account.api, account, profile)
                subject != null && MobileConnectorBackgroundRegistry.hasForegroundHandoff(subject)
            }
        }
    val allowedProfiles = candidates.filter(canShow)
    if (allowedProfiles.isEmpty() || !rememberHandoffVisibility(phone)) return emptyList()
    var refresh by remember { mutableLongStateOf(0L) }
    val items =
        remember(context, account, allowedProfiles, store, coordinator, revision, registrationRevision, refresh) {
            allowedProfiles.mapNotNull { readForegroundHandoff(context, account, it, store, coordinator) }
        }
    val expiry = items.minOfOrNull { it.nextExpiryWallMs }
    LaunchedEffect(expiry) {
        if (expiry != null) {
            delay((expiry - System.currentTimeMillis()).coerceAtLeast(1L))
            refresh++
        }
    }
    return items
}

internal fun ForegroundHandoffItem.botLabel(bots: List<SidebarBotFilterOption>): String {
    val profile = subject.botProfile
    val label = bots.firstOrNull { it.profile == profile }?.label?.takeIf { it.isNotBlank() } ?: return profile
    return if (label != profile && bots.any { it.profile != profile && it.label == label }) "$label ($profile)" else label
}

internal fun ForegroundHandoffItem.privateRows(rows: List<MessageFeedRow>): List<MessageFeedRow> =
    rows.filter {
        val entry = it.item.directoryEntry
        val local = it.local
        !it.archived &&
            !it.item.isQuarantined &&
            !it.item.isExternalChannelItem() &&
            !it.item.hasUnknownSourceChannel() &&
            (entry == null || (!entry.archived && isVerifiedDirectSource(entry.source))) &&
            includesConversation(it.profile, it.room != null) &&
            (if (local == null) entry != null else local.botProfile == subject.botProfile && local.canReceiveHandoff())
    }

internal fun SessionState.canHostForegroundHandoff(currentComposer: Boolean): Boolean =
    (currentComposer || !historySessionId.isNullOrBlank()) && canReceiveHandoff()

private fun SessionState.canReceiveHandoff(): Boolean =
    !botProfile.isNullOrBlank() &&
        hostedRoomKey == null &&
        !placeholderSid &&
        !archivedKnown &&
        !directoryLegacy &&
        !directoryViewOnly &&
        !stale &&
        !previewUnavailable &&
        !showingPreview &&
        forkPreview.isEmpty() &&
        !isExternalChannelSource(sourceChannel)

@Composable
internal fun HandoffReceiptReview(
    target: RouteFocus.MobileReceipt,
    account: DashboardAccount?,
    profile: String,
    label: String,
    store: MobileGrantStore,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val phone = remember(context) { AndroidPhoneLock(context) }
    val visible = rememberHandoffVisibility(phone)
    val revision by MobileRegistration.revision.collectAsState()
    var grants by remember(store, target) { mutableLongStateOf(0L) }
    DisposableEffect(store, target) {
        val watch = store.addListener { changed -> if (changed == null || changed.matches(target.subject)) grants++ }
        onDispose { watch.close() }
    }
    val permitted =
        remember(target, account, profile, store, visible, revision, grants) {
            if (!visible || account == null || account !== DashboardSessions.get(context).account) return@remember false
            val subject = resolveActiveMobileGrantSubject(context, account.api, account, profile) ?: return@remember false
            if (!subject.matches(target.subject)) return@remember false
            runCatching {
                val registration = MobileRegistration(context, account.storage, profile, previous = false)
                !registration.paused &&
                    !store.isRetired(subject) &&
                    store.sessionEpochFor(subject) + registration.sessionEpoch == target.sessionEpoch
            }.getOrDefault(false)
        }
    if (permitted) {
        ProfileSettingsLayout("核对上次结果 · $label", onBack) { MobileSharingPanel(profile) }
    } else if (visible) {
        ProfileSettingsLayout("无法继续", onBack) {
            SettingsNoticeCard(text = CHANGED_ROUTE_OWNER, tone = HermesBadgeTone.Neutral)
        }
    }
}

@Composable
internal fun HandoffHistoryFilter(
    label: String?,
    clear: () -> Unit,
) {
    HermesStateBanner(
        title = label?.let { "$it 的私聊" } ?: "已筛选私聊",
        tone = HermesStateTone.Neutral,
        actions = listOf(HermesBannerAction("全部会话", onClick = clear)),
    )
}

@Composable
internal fun ForegroundHandoffBanner(
    item: ForegroundHandoffItem,
    label: String,
    historyFilter: Boolean = false,
    openDraft: (() -> Unit)? = null,
    recovery: HandoffRecovery? = null,
    onClick: (() -> Unit)? = null,
) {
    HermesStateBanner(
        title = "$label · ${item.count} 项手机请求待处理",
        subtitle = recovery?.message ?: if (historyFilter && openDraft == null) "选择此 Bot 的私聊查看请求" else null,
        icon = HermesIcon.Phone,
        tone = HermesStateTone.Warn,
        modifier = Modifier.testTag("mobile-handoff"),
        actions =
            buildList {
                if (recovery != null) {
                    add(HermesBannerAction(recovery.label, enabled = recovery.action != null, onClick = recovery.action ?: {}))
                }
                if (openDraft != null) add(HermesBannerAction("打开 $label 的私聊", onClick = openDraft))
                if (onClick != null) add(HermesBannerAction(if (historyFilter) "全部会话" else "去私聊查看", onClick = onClick))
            },
    )
}
